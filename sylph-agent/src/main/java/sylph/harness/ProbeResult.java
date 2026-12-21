package sylph.harness;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.debug.exec.CpuState;
import sylph.debug.exec.RunResult;
import sylph.debug.exec.StopReason;
import sylph.debug.exec.WriteJournal;

/**
 * Immutable result of a Level 1 micro-unit execution probe ({@link SylphTestHarness#runUntilPc},
 * {@link SylphTestHarness#runUntilOpcode}, {@link SylphTestHarness#stepOver},
 * {@link SylphTestHarness#stepOut}, {@link SylphTestHarness#callSubroutine}, or
 * {@link SylphTestHarness#probeAt}).
 */
public final class ProbeResult {

  private final StopReason reason;
  private final long instructions;
  private final long cycles;
  private final int framesRun;
  private final int finalPc;
  private final CpuState regs;
  private final int returnOpcode;
  private final int entrySp;
  private final int minSp;
  private final int interruptsEntered;
  private final Map<Integer, int[]> netWramWrites;
  private final List<WriteJournal.Event> ioWrites;
  private final List<WriteJournal.Event> vramWrites;
  private final List<WriteJournal.Event> dmaEvents;
  private final long elapsedNanos;

  ProbeResult(
      RunResult run,
      long cycles,
      Map<Integer, int[]> netWramWrites,
      List<WriteJournal.Event> ioWrites,
      List<WriteJournal.Event> vramWrites,
      List<WriteJournal.Event> dmaEvents) {
    this.reason = run.reason();
    this.instructions = run.instructions();
    this.cycles = cycles;
    this.framesRun = run.framesRun();
    this.finalPc = run.pc24();
    this.regs = run.cpu();
    this.returnOpcode = run.returnOpcode();
    this.entrySp = run.entrySp();
    this.minSp = run.minSp();
    this.interruptsEntered = run.interruptsEntered();
    Map<Integer, int[]> wramCopy = new LinkedHashMap<>(netWramWrites.size());
    for (Map.Entry<Integer, int[]> e : netWramWrites.entrySet()) {
      wramCopy.put(e.getKey(), e.getValue().clone());
    }
    this.netWramWrites = Collections.unmodifiableMap(wramCopy);
    this.ioWrites = List.copyOf(ioWrites);
    this.vramWrites = List.copyOf(vramWrites);
    this.dmaEvents = List.copyOf(dmaEvents);
    this.elapsedNanos = run.elapsedNanos();
  }

  public StopReason reason() {
    return reason;
  }

  /** Number of 65C816 CPU steps executed. */
  public long instructions() {
    return instructions;
  }

  /** Master SNES clock cycles elapsed during the probe. */
  public long cycles() {
    return cycles;
  }

  public int framesRun() {
    return framesRun;
  }

  /** 24-bit SNES PC ({@code (PB << 16) | PC}) at the stop point (next instruction, not executed). */
  public int finalPc() {
    return finalPc;
  }

  /** Full 65C816 register file at the stop point. */
  public CpuState regs() {
    return regs;
  }

  /** Return opcode ({@code 0x40}=RTI, {@code 0x60}=RTS, {@code 0x6B}=RTL) when returned, else -1. */
  public int returnOpcode() {
    return returnOpcode;
  }

  public int entrySp() {
    return entrySp;
  }

  public int minSp() {
    return minSp;
  }

  public int interruptsEntered() {
    return interruptsEntered;
  }

  /**
   * Net WRAM byte changes (main context, stack scratch excluded): maps 128 KB WRAM offset
   * ({@code 0x00000..0x1FFFF}) to {@code {oldByte, newByte}}.
   */
  public Map<Integer, int[]> netWramWrites() {
    return netWramWrites;
  }

  /** Ordered CPU I/O register writes ({@code $2100-$21FF}, {@code $4016/$4017}, {@code $4200-$43FF}). */
  public List<WriteJournal.Event> ioWrites() {
    return ioWrites;
  }

  /** Ordered VRAM writes (direct CPU writes to {@code $2118/$2119} and VRAM DMA transfers). */
  public List<WriteJournal.Event> vramWrites() {
    return vramWrites;
  }

  /** Ordered DMA/HDMA transfers observed during the probe. */
  public List<WriteJournal.Event> dmaEvents() {
    return dmaEvents;
  }

  public long elapsedNanos() {
    return elapsedNanos;
  }

  public boolean returned() {
    return reason == StopReason.RETURNED;
  }

  public boolean hitBreakpoint() {
    return reason == StopReason.PC || reason == StopReason.OPCODE;
  }

  /** True when a coroutine handler yielded via {@code PLA; PLA; RTL} ({@code sp == entrySp + 3}). */
  public boolean yielded() {
    return returned() && regs.sp() == ((entrySp + 3) & 0xFFFF);
  }

  /** True if the given WRAM address ({@code 0x0000..0x1FFFF} or {@code $7E/$7F:xxxx}) had a net change. */
  public boolean wramChanged(int addr) {
    return netWramWrites.containsKey(normalizeWramOffset(addr));
  }

  /** Returns the new byte value for a changed WRAM address, or -1 if unchanged. */
  public int wramNewValue(int addr) {
    int[] pair = netWramWrites.get(normalizeWramOffset(addr));
    return pair != null ? pair[1] : -1;
  }

  /** Returns the old byte value for a changed WRAM address, or -1 if unchanged. */
  public int wramOldValue(int addr) {
    int[] pair = netWramWrites.get(normalizeWramOffset(addr));
    return pair != null ? pair[0] : -1;
  }

  private static int normalizeWramOffset(int addr) {
    if (addr >= 0x7E0000 && addr <= 0x7FFFFF) {
      return addr - 0x7E0000;
    }
    return addr & 0x1FFFF;
  }

  @Override
  public String toString() {
    return String.format(
        "ProbeResult[reason=%s, pc=%s, instr=%d, cycles=%d, wramWrites=%d, ioWrites=%d, vramWrites=%d]",
        reason, CpuState.formatPc24(finalPc), instructions, cycles,
        netWramWrites.size(), ioWrites.size(), vramWrites.size());
  }
}
