package sylph.debug.exec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import sylph.core.DebugHooks;
import sylph.core.Snes;
import sylph.debug.DebugTracer;

/**
 * Lossless, ordered record of what a machine did inside an {@link ExecSession} window: every WRAM
 * write, every CPU write to I/O registers ({@code $2100-$21FF}, {@code $4016/$4017},
 * {@code $4200-$43FF}), optional I/O reads with the value returned, cartridge (SRAM/ROM-space)
 * writes and DMA/HDMA transfers. Each event carries the writing instruction's PC and the
 * {@link InterruptTracker.Context} it ran in.
 *
 * <p>Unlike {@link DebugTracer} (cumulative, lossy session statistics) the journal keeps every
 * event, old and new values and their order, so it can be diffed exactly against a reference
 * implementation.
 */
public final class WriteJournal implements DebugHooks {

  /** Event kinds. */
  public enum Kind {
    WRAM_WRITE,
    IO_WRITE,
    IO_READ,
    CART_WRITE,
    DMA;

    public String id() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * One journaled access. {@code wramIndex} is the 128 KB WRAM offset (or -1), {@code oldValue} is
   * the byte before a write (or -1 for reads/DMA), {@code value} the byte written / read (or the
   * DMA byte count), {@code pc24} the instruction that caused it.
   */
  public record Event(
      long seq,
      Kind kind,
      int address,
      int wramIndex,
      int oldValue,
      int value,
      int pc24,
      InterruptTracker.Context context,
      int frame,
      String detail) {}

  public static final int DEFAULT_MAX_EVENTS = 1_000_000;

  private final Snes snes;
  private final InterruptTracker interrupts;
  private final ArrayList<Event> events = new ArrayList<>();
  private int maxEvents = DEFAULT_MAX_EVENTS;
  private boolean ioReads = true;
  private boolean overflowed;
  private long seq;

  public WriteJournal(Snes snes, InterruptTracker interrupts) {
    this.snes = snes;
    this.interrupts = interrupts;
  }

  public static boolean isIoAddress(int fullAddress) {
    int bank = (fullAddress >>> 16) & 0xFF;
    int off = fullAddress & 0xFFFF;
    if (bank >= 0x40 && (bank < 0x80 || bank >= 0xC0)) {
      return false;
    }
    return (off >= 0x2100 && off < 0x2200)
        || off == 0x4016
        || off == 0x4017
        || (off >= 0x4200 && off < 0x4400);
  }

  public void setMaxEvents(int max) {
    this.maxEvents = Math.max(1, max);
  }

  public int maxEvents() {
    return maxEvents;
  }

  /** Whether I/O register reads (e.g. multiply/divide results, joypad) are journaled. */
  public void setIoReads(boolean ioReads) {
    this.ioReads = ioReads;
  }

  public boolean ioReads() {
    return ioReads;
  }

  public boolean overflowed() {
    return overflowed;
  }

  public int size() {
    return events.size();
  }

  public void clear() {
    events.clear();
    overflowed = false;
  }

  /** Unmodifiable live view (do not keep across further execution). */
  public List<Event> events() {
    return Collections.unmodifiableList(events);
  }

  /** Copy of the events matching {@code filter} (all when null), starting at {@code offset}. */
  public List<Event> select(Predicate<Event> filter, int offset, int limit) {
    List<Event> out = new ArrayList<>();
    int skipped = 0;
    for (Event e : events) {
      if (filter != null && !filter.test(e)) {
        continue;
      }
      if (skipped++ < offset) {
        continue;
      }
      if (out.size() >= limit) {
        break;
      }
      out.add(e);
    }
    return out;
  }

  /**
   * Net WRAM effect of the journaled writes: {@code wramIndex -> {oldest old value, newest value}},
   * dropping bytes that ended where they started. Writes inside {@code [excludeLo, excludeHi]}
   * (bank-$00 stack scratch, pass -1 to disable) and events rejected by {@code filter} are ignored.
   */
  public Map<Integer, int[]> netWramChanges(Predicate<Event> filter, int excludeLo, int excludeHi) {
    Map<Integer, int[]> net = new TreeMap<>();
    for (Event e : events) {
      if (e.kind != Kind.WRAM_WRITE || (filter != null && !filter.test(e))) {
        continue;
      }
      int idx = e.wramIndex;
      if (excludeLo >= 0 && idx < 0x2000 && idx >= excludeLo && idx <= excludeHi) {
        continue;
      }
      int[] cur = net.get(idx);
      if (cur == null) {
        net.put(idx, new int[] {e.oldValue, e.value});
      } else {
        cur[1] = e.value;
      }
    }
    net.values().removeIf(v -> v[0] == v[1]);
    return net;
  }

  private void add(Kind kind, int address, int wramIndex, int oldValue, int value, int pc24, String detail) {
    if (events.size() >= maxEvents) {
      overflowed = true;
      return;
    }
    events.add(new Event(++seq, kind, address & 0xFFFFFF, wramIndex, oldValue, value, pc24,
        interrupts.current(), snes.frames, detail));
  }

  @Override
  public void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag) {}

  @Override
  public void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr) {
    if (ioReads && isIoAddress(fullAddress)) {
      add(Kind.IO_READ, fullAddress, -1, -1, value & 0xFF, ((pcBank & 0xFF) << 16) | (pcAddr & 0xFFFF), null);
    }
  }

  @Override
  public void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr) {
    int pc24 = ((pcBank & 0xFF) << 16) | (pcAddr & 0xFFFF);
    int idx = DebugTracer.toWramIndex(fullAddress);
    if (idx >= 0) {
      add(Kind.WRAM_WRITE, fullAddress, idx, oldValue & 0xFF, newValue & 0xFF, pc24, null);
    } else if (isIoAddress(fullAddress)) {
      add(Kind.IO_WRITE, fullAddress, -1, oldValue & 0xFF, newValue & 0xFF, pc24, null);
    } else {
      add(Kind.CART_WRITE, fullAddress, -1, oldValue & 0xFF, newValue & 0xFF, pc24, null);
    }
  }

  @Override
  public void onDmaTransfer(
      int channel,
      boolean hdma,
      boolean fromB,
      int aBank,
      int aAddr,
      int bAddr,
      int byteCount,
      int vramAddr,
      int cgramAddr,
      int oamAddr) {
    String detail = String.format(Locale.ROOT,
        "ch=%d hdma=%b fromB=%b a=%02X:%04X b=$21%02X vram=%04X cgram=%03X oam=%03X",
        channel, hdma, fromB, aBank & 0xFF, aAddr & 0xFFFF, bAddr & 0xFF, vramAddr & 0xFFFF,
        cgramAddr & 0x1FF, oamAddr & 0x3FF);
    add(Kind.DMA, ((aBank & 0xFF) << 16) | (aAddr & 0xFFFF), DebugTracer.toWramIndex(((aBank & 0xFF) << 16) | (aAddr & 0xFFFF)),
        -1, byteCount, (snes.cpu.lastOpcodeBank << 16) | (snes.cpu.lastOpcodePc & 0xFFFF), detail);
  }

  @Override
  public void onPpuModeChange(int oldMode, int newMode, int frame, int vPos) {}

  @Override
  public void onBrightnessChange(int oldBrightness, int newBrightness, boolean forcedBlank, int frame) {}
}
