package sylph.debug.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import sylph.core.Cpu65816;
import sylph.core.SaveState;
import sylph.core.Snes;
import sylph.debug.Disassembler;
import sylph.debug.HookBus;

/**
 * Instruction-level execution probe over a {@link Snes}: run until a PC / opcode / call return /
 * frame or instruction budget, read and set registers and memory, snapshot and restore, and
 * journal every memory effect with its interrupt context.
 *
 * <p>Typical use is a <b>forked</b> machine ({@link #fork} / {@link #fromState}), so experiments
 * never touch (or taint) the live session. {@link #wrap} drives a machine the caller owns (e.g. a
 * headless verification harness).
 *
 * <p>Stepping calls {@link Cpu65816#runOpcode()} directly, which advances PPU/APU/DMA timing per
 * memory access exactly like {@link Snes#runFrame()}; at every frame boundary the session calls
 * {@link Snes#catchupApu()} just as {@code runFrame()} does, so stepped execution is bit-identical
 * to frame-run execution.
 *
 * <p>Not thread-safe: drive each session from one thread. Independent sessions (separate forks)
 * may run on different threads.
 */
public final class ExecSession implements AutoCloseable {

  /** Instruction cap used when a {@link RunSpec} sets no explicit budget. */
  public static final long DEFAULT_SAFETY_INSTRUCTIONS = 200_000_000L;

  private static final int CANCEL_CHECK_MASK = 0xFFF;

  /** Machine state + bookkeeping captured by {@link #snapshot()}. */
  public static final class Snapshot {
    private final byte[] state;
    private final byte[] wram;
    private final CpuState cpu;
    private final InterruptTracker.State interrupts;
    private final int frame;
    private final long instructions;

    private Snapshot(byte[] state, byte[] wram, CpuState cpu, InterruptTracker.State interrupts,
        int frame, long instructions) {
      this.state = state;
      this.wram = wram;
      this.cpu = cpu;
      this.interrupts = interrupts;
      this.frame = frame;
      this.instructions = instructions;
    }

    /** Raw {@link SaveState} bytes (loadable into any machine running the same ROM). Do not modify. */
    public byte[] stateBytes() {
      return state;
    }

    /** Copy-free view of the 128 KB WRAM image at snapshot time. Do not modify. */
    public byte[] wram() {
      return wram;
    }

    public CpuState cpu() {
      return cpu;
    }

    public int frame() {
      return frame;
    }

    public long instructions() {
      return instructions;
    }
  }

  private final Snes snes;
  private final boolean owned;
  private final HookBus bus;
  private final InterruptTracker interrupts = new InterruptTracker();
  private final WriteJournal journal;
  private boolean journaling;
  private long instructions;
  private int framesCompleted;
  private RunResult lastRun;
  private boolean closed;

  private ExecSession(Snes snes, boolean owned) {
    this.snes = snes;
    this.owned = owned;
    this.bus = HookBus.attach(snes);
    this.journal = new WriteJournal(snes, interrupts);
  }

  /** Forks the live machine's exact current state into a private machine (live is untouched). */
  public static ExecSession fork(Snes live) {
    return fromState(live, SaveState.save(live));
  }

  /**
   * New private machine sharing {@code romSource}'s ROM image, loaded from {@code state} (e.g. a
   * saved slot). Controllers start released; set them with {@link RunSpec#joypad}.
   */
  public static ExecSession fromState(Snes romSource, byte[] state) {
    return fromState(romSource, state, false);
  }

  /**
   * Like {@link #fromState(Snes, byte[])}, passing {@code allowRomMismatch} through to
   * {@link SaveState#load(Snes, byte[], boolean)} so callers can load a vanilla state onto an
   * expanded or mapper-upgraded ROM when live pointers remain valid (SRAM size must still match).
   */
  public static ExecSession fromState(Snes romSource, byte[] state, boolean allowRomMismatch) {
    Snes s = Snes.forkFrom(romSource);
    SaveState.load(s, state, allowRomMismatch);
    s.setControllerMask(1, 0);
    s.setControllerMask(2, 0);
    return new ExecSession(s, true);
  }

  /** Drives a machine owned by the caller (no copy is made). */
  public static ExecSession wrap(Snes snes) {
    return new ExecSession(snes, false);
  }

  public Snes snes() {
    return snes;
  }

  /** True when this session created its machine ({@link #fork} / {@link #fromState}). */
  public boolean owned() {
    return owned;
  }

  public HookBus hookBus() {
    return bus;
  }

  public InterruptTracker interrupts() {
    return interrupts;
  }

  public WriteJournal journal() {
    return journal;
  }

  /** Attaches or detaches the {@link WriteJournal} (detached sessions run with zero hook overhead). */
  public void setJournaling(boolean on) {
    ensureOpen();
    if (on && !journaling) {
      bus.add(journal);
    } else if (!on && journaling) {
      bus.remove(journal);
    }
    journaling = on;
  }

  public boolean journaling() {
    return journaling;
  }

  /** CPU steps executed by this session so far. */
  public long instructions() {
    return instructions;
  }

  /** Frame boundaries crossed by this session so far. */
  public int framesCompleted() {
    return framesCompleted;
  }

  public int frame() {
    return snes.frames;
  }

  public RunResult lastRun() {
    return lastRun;
  }

  public CpuState cpu() {
    return CpuState.capture(snes.cpu);
  }

  /** Replaces the register file; also clears a pending WAI/STP so execution resumes at the new PC. */
  public void setCpu(CpuState state) {
    ensureOpen();
    state.applyTo(snes.cpu);
    snes.cpu.waiting = false;
    snes.cpu.stopped = false;
  }

  public int peek(int addr24) {
    return snes.peek(addr24 & 0xFFFFFF) & 0xFF;
  }

  public int peek16(int addr24) {
    return peek(addr24) | (peek((addr24 & 0xFF0000) | ((addr24 + 1) & 0xFFFF)) << 8);
  }

  /** Side-effect-free write to WRAM / SRAM (I/O registers are not written). */
  public void poke(int addr24, int value) {
    ensureOpen();
    snes.poke(addr24 & 0xFFFFFF, value & 0xFF);
  }

  public byte[] readWram(int offset, int length) {
    int len = Math.max(0, Math.min(length, 0x20000));
    byte[] out = new byte[len];
    for (int i = 0; i < len; i++) {
      out[i] = snes.ram[(offset + i) & 0x1FFFF];
    }
    return out;
  }

  public void writeWram(int offset, byte[] data) {
    ensureOpen();
    for (int i = 0; i < data.length; i++) {
      snes.ram[(offset + i) & 0x1FFFF] = data[i];
    }
  }

  public Snapshot snapshot() {
    ensureOpen();
    return new Snapshot(SaveState.save(snes), snes.ram.clone(), cpu(), interrupts.save(),
        snes.frames, instructions);
  }

  public void restore(Snapshot s) {
    ensureOpen();
    SaveState.load(snes, s.state);
    interrupts.restore(s.interrupts);
    instructions = s.instructions;
  }

  /** Loads raw {@link SaveState} bytes; interrupt tracking restarts at {@link InterruptTracker.Context#MAIN}. */
  public void restoreState(byte[] state) {
    restoreState(state, false);
  }

  /** Like {@link #restoreState(byte[])}, forwarding {@code allowRomMismatch} to {@link SaveState#load(Snes, byte[], boolean)}. */
  public void restoreState(byte[] state, boolean allowRomMismatch) {
    ensureOpen();
    SaveState.load(snes, state, allowRomMismatch);
    interrupts.reset();
  }

  public String stateHash() {
    return snes.stateHashHex();
  }

  /** Disassembles {@code count} instructions using the current M/X widths as the starting widths. */
  public List<String> disassemble(int addr24, int count) {
    CpuState c = cpu();
    List<String> out = new ArrayList<>();
    for (Disassembler.DisasmLine l : Disassembler.disassemble(snes, addr24 & 0xFFFFFF,
        Math.max(1, Math.min(count, 512)), c.m8(), c.x8())) {
      out.add(l.formatted());
    }
    return out;
  }

  /** Executes {@code n} CPU steps. */
  public RunResult step(long n) {
    return run(RunSpec.instructions(n));
  }

  /** Runs {@code n} whole frames. */
  public RunResult runFrames(int n) {
    return run(RunSpec.frames(n));
  }

  static boolean isCall(int op) {
    return op == 0x20 || op == 0xFC || op == 0x22 || op == 0x02 || op == 0x00;
  }

  static boolean isReturn(int op) {
    return op == 0x40 || op == 0x60 || op == 0x6B;
  }

  private int peekOpcode() {
    Cpu65816 c = snes.cpu;
    return snes.peek(((c.k & 0xFF) << 16) | (c.pc & 0xFFFF)) & 0xFF;
  }

  public RunResult run(RunSpec spec) {
    ensureOpen();
    long t0 = System.nanoTime();
    Cpu65816 c = snes.cpu;
    if (spec.joypad1() != null) {
      snes.setControllerMask(1, spec.joypad1());
    }
    if (spec.joypad2() != null) {
      snes.setControllerMask(2, spec.joypad2());
    }
    long budget = spec.maxInstructions() > 0 ? spec.maxInstructions() : DEFAULT_SAFETY_INSTRUCTIONS;
    int frameBudget = spec.maxFrames();
    int[] pcs = spec.pcs().stream().mapToInt(Integer::intValue).toArray();
    boolean[] ops = new boolean[256];
    boolean hasOps = false;
    for (int o : spec.opcodes()) {
      ops[o & 0xFF] = true;
      hasOps = true;
    }
    boolean hasPcs = pcs.length > 0;
    BooleanSupplier cancel = spec.cancel();

    int s0 = c.sp & 0xFFFF;
    int minSp = s0;
    int depth0 = interrupts.depth();
    int firstOp = peekOpcode();
    boolean over = false;
    boolean out = false;
    boolean single = false;
    switch (spec.returnMode()) {
      case AUTO -> {
        if (isCall(firstOp)) {
          over = true;
        } else {
          out = true;
        }
      }
      case OVER -> {
        if (isCall(firstOp)) {
          over = true;
        } else {
          single = true;
        }
      }
      case OUT -> out = true;
      default -> {}
    }

    long executed = 0;
    int framesRun = 0;
    int entered = 0;
    boolean callExecuted = false;
    StopReason reason;
    int returnOpcode = -1;
    while (true) {
      if (c.stopped) {
        reason = StopReason.STOPPED;
        break;
      }
      if (executed >= budget) {
        reason = spec.isStep() ? StopReason.STEPPED : StopReason.INSTRUCTIONS;
        break;
      }
      if (frameBudget > 0 && framesRun >= frameBudget) {
        reason = StopReason.FRAMES;
        break;
      }
      if (cancel != null && executed > 0 && (executed & CANCEL_CHECK_MASK) == 0 && cancel.getAsBoolean()) {
        reason = StopReason.CANCELLED;
        break;
      }

      // ---- one CPU step ----
      boolean waitStep = c.waiting;
      boolean intStep = !waitStep && c.intWanted;
      InterruptTracker.Context entering = null;
      if (intStep) {
        entering = c.nmiWanted ? InterruptTracker.Context.NMI : InterruptTracker.Context.IRQ;
        interrupts.beginEntry(entering);
      }
      int op = (intStep || waitStep) ? -1 : peekOpcode();
      int depthBefore = interrupts.depth();
      boolean wasVblank = snes.inVblank;
      int frameBefore = snes.frames;
      c.runOpcode();
      executed++;
      instructions++;
      int sp = c.sp & 0xFFFF;
      boolean closedInterrupt = false;
      if (intStep) {
        interrupts.enter(entering, sp);
        entered++;
      } else if (op >= 0) {
        closedInterrupt = interrupts.afterInstruction(sp, op);
      }
      if (!wasVblank && (snes.inVblank || snes.frames != frameBefore)) {
        snes.catchupApu();
        framesRun++;
        framesCompleted++;
      }
      if (sp < minSp) {
        minSp = sp;
      }

      // ---- return tracking (ignores code running inside interrupts entered during this run) ----
      boolean nestedReturn = closedInterrupt && depthBefore > depth0;
      boolean insideNested = interrupts.depth() > depth0;
      if (op >= 0 && !nestedReturn && !insideNested) {
        if (single) {
          reason = StopReason.STEPPED;
          break;
        }
        if (over) {
          if (!callExecuted) {
            callExecuted = true;
          } else if (isReturn(op) && sp >= s0) {
            reason = StopReason.RETURNED;
            returnOpcode = op;
            break;
          }
        }
        if (out && isReturn(op) && sp > s0) {
          reason = StopReason.RETURNED;
          returnOpcode = op;
          break;
        }
      }

      // ---- breakpoints: stop before the next instruction ----
      if (hasPcs) {
        int next = ((c.k & 0xFF) << 16) | (c.pc & 0xFFFF);
        boolean hit = false;
        for (int p : pcs) {
          if (p == next) {
            hit = true;
            break;
          }
        }
        if (hit) {
          reason = StopReason.PC;
          break;
        }
      }
      if (hasOps && ops[peekOpcode()]) {
        reason = StopReason.OPCODE;
        break;
      }
    }
    lastRun = new RunResult(reason, executed, framesRun, cpu(), peekOpcode(), returnOpcode, s0, minSp,
        entered, journal.size(), System.nanoTime() - t0);
    return lastRun;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("ExecSession is closed");
    }
  }

  public boolean isClosed() {
    return closed;
  }

  /** Detaches the journal. Owned machines become garbage; wrapped machines are left as they are. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    if (journaling) {
      bus.remove(journal);
      journaling = false;
    }
    closed = true;
  }
}
