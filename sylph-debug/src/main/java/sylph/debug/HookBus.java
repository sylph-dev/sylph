package sylph.debug;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import sylph.core.DebugHooks;
import sylph.core.Snes;

/**
 * Fan-out multiplexer for {@link Snes}'s single {@link DebugHooks} slot, so several independent
 * listeners (the session {@link DebugTracer}, {@code sylph.debug.exec} write journals, ...) can
 * observe one machine at the same time.
 *
 * <p>The bus keeps the hot path as cheap as before: with no enabled listener it installs
 * {@code null}, with exactly one it installs that listener directly, and only with two or more does
 * it install itself and dispatch. Listeners are invoked in registration order on the emulation
 * thread. Registration is not thread-safe and must happen on the thread that drives the machine.
 *
 * <p>The registry holds machines and buses weakly: a bus is kept alive by its owners (the
 * {@code AgentSession}, an {@code ExecSession}) or by being installed in the machine's hook slot,
 * and a forked machine plus its bus become collectable as soon as the fork is dropped.
 */
public final class HookBus implements DebugHooks {

  private static final DebugHooks[] EMPTY = new DebugHooks[0];
  /**
   * Values are weak too: a bus (and its listeners) strongly references its machine, so a strong value
   * would pin every machine that ever had a bus attached (one leaked fork per probe).
   */
  private static final Map<Snes, WeakReference<HookBus>> BUSES = new WeakHashMap<>();

  private final Snes snes;
  private final List<DebugHooks> registered = new ArrayList<>();
  private final List<Boolean> enabledFlags = new ArrayList<>();
  private DebugHooks[] active = EMPTY;

  private HookBus(Snes snes) {
    this.snes = snes;
  }

  /**
   * Returns the bus owning {@code snes}'s hook slot, creating it on first use. A listener that was
   * already installed directly via {@link Snes#setDebugHooks} becomes the bus's first listener.
   */
  public static HookBus attach(Snes snes) {
    synchronized (BUSES) {
      HookBus bus = lookup(snes);
      if (bus == null) {
        bus = new HookBus(snes);
        DebugHooks existing = snes.debugHooks;
        if (existing != null && !(existing instanceof HookBus)) {
          bus.registered.add(existing);
          bus.enabledFlags.add(Boolean.TRUE);
        }
        BUSES.put(snes, new WeakReference<>(bus));
        bus.install();
      }
      return bus;
    }
  }

  /** The bus for {@code snes} if one was attached, else {@code null}. */
  public static HookBus of(Snes snes) {
    synchronized (BUSES) {
      return lookup(snes);
    }
  }

  private static HookBus lookup(Snes snes) {
    WeakReference<HookBus> ref = BUSES.get(snes);
    return ref == null ? null : ref.get();
  }

  public Snes snes() {
    return snes;
  }

  /** Registers {@code hooks} (enabled). Registering the same instance twice is a no-op. */
  public void add(DebugHooks hooks) {
    if (hooks == null || hooks == this || registered.contains(hooks)) {
      return;
    }
    registered.add(hooks);
    enabledFlags.add(Boolean.TRUE);
    install();
  }

  /** Unregisters {@code hooks}; returns false if it was not registered. */
  public boolean remove(DebugHooks hooks) {
    int idx = registered.indexOf(hooks);
    if (idx < 0) {
      return false;
    }
    registered.remove(idx);
    enabledFlags.remove(idx);
    install();
    return true;
  }

  /** Temporarily detaches ({@code false}) or re-attaches ({@code true}) a registered listener. */
  public void setEnabled(DebugHooks hooks, boolean enabled) {
    int idx = registered.indexOf(hooks);
    if (idx < 0) {
      return;
    }
    if (enabledFlags.get(idx) != enabled) {
      enabledFlags.set(idx, enabled);
      install();
    }
  }

  public boolean isEnabled(DebugHooks hooks) {
    int idx = registered.indexOf(hooks);
    return idx >= 0 && enabledFlags.get(idx);
  }

  public boolean contains(DebugHooks hooks) {
    return registered.contains(hooks);
  }

  /** Number of registered listeners (enabled or not). */
  public int size() {
    return registered.size();
  }

  /** Number of currently enabled listeners. */
  public int activeCount() {
    return active.length;
  }

  /**
   * Re-installs the current listener set into the machine's hook slot. Call after code outside the
   * bus temporarily replaced {@link Snes#debugHooks}.
   */
  public void install() {
    List<DebugHooks> on = new ArrayList<>(registered.size());
    for (int i = 0; i < registered.size(); i++) {
      if (enabledFlags.get(i)) {
        on.add(registered.get(i));
      }
    }
    active = on.toArray(EMPTY);
    snes.setDebugHooks(active.length == 0 ? null : active.length == 1 ? active[0] : this);
  }

  @Override
  public void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag) {
    for (DebugHooks h : active) {
      h.onOpcodeFetch(bank, pc, opcode, mFlag, xFlag);
    }
  }

  @Override
  public void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr) {
    for (DebugHooks h : active) {
      h.onMemoryRead(fullAddress, value, pcBank, pcAddr);
    }
  }

  @Override
  public void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr) {
    for (DebugHooks h : active) {
      h.onMemoryWrite(fullAddress, oldValue, newValue, pcBank, pcAddr);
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
    for (DebugHooks h : active) {
      h.onDmaTransfer(channel, hdma, fromB, aBank, aAddr, bAddr, byteCount, vramAddr, cgramAddr, oamAddr);
    }
  }

  @Override
  public void onPpuModeChange(int oldMode, int newMode, int frame, int vPos) {
    for (DebugHooks h : active) {
      h.onPpuModeChange(oldMode, newMode, frame, vPos);
    }
  }

  @Override
  public void onBrightnessChange(int oldBrightness, int newBrightness, boolean forcedBlank, int frame) {
    for (DebugHooks h : active) {
      h.onBrightnessChange(oldBrightness, newBrightness, forcedBlank, frame);
    }
  }
}
