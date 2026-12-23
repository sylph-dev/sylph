package sylph.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import sylph.agent.AgentSession;
import sylph.core.CartHeader;
import sylph.core.DebugHooks;
import sylph.core.SaveState;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.debug.HookBus;
import sylph.debug.exec.CpuState;
import sylph.debug.exec.ExecSession;
import sylph.debug.exec.InterruptTracker;
import sylph.debug.exec.RunResult;
import sylph.debug.exec.RunSpec;
import sylph.debug.exec.WriteJournal;
import sylph.discovery.KnowledgeBase;

/**
 * First-class, zero-dependency, pure-Java 17 in-process SNES Mod Unit & Scenario Testing Harness.
 *
 * <p>Provides three complementary verification tiers on a deterministic headless {@link Snes}:
 * <ol>
 *   <li><b>Level 1 — Millisecond Micro-Unit Probes:</b> instruction-level breakpoints, step-over /
 *       step-out (with {@code PLA;PLA;RTL} coroutine awareness), direct subroutine calls, and
 *       lossless WRAM/I/O/VRAM write journaling via {@link ExecSession}.
 *   <li><b>Level 2 — Fast Scenario Stepping & Assertions:</b> controller timelines, conditional
 *       {@code until} stepping, direct WRAM/VRAM/CGRAM reads, NMI-hang detection, state-hash
 *       determinism checks, and PNG screenshot capture.
 *   <li><b>Level 3 — Parallel Invariant Sweeps:</b> multi-threaded headless branch fan-out via
 *       {@code SimEngine} v2 ({@link #sweep(SweepSpec)}).
 * </ol>
 *
 * <p>Has zero JUnit/TestNG dependency: all built-in assertions throw standard {@link AssertionError}
 * with detailed hex diagnostics, so callers can embed it in JUnit 5, TestNG, or plain {@code main()}.
 */
public final class SylphTestHarness implements AutoCloseable {

  /** Immutable harness configuration. */
  public static final class Config {
    private final AgentSession.RenderPolicy renderPolicy;
    private final Path kbDir;
    private final boolean traceEnabled;
    private final boolean allowRomMismatch;

    private Config(Builder b) {
      this.renderPolicy = b.renderPolicy;
      this.kbDir = b.kbDir;
      this.traceEnabled = b.traceEnabled;
      this.allowRomMismatch = b.allowRomMismatch;
    }

    public static Config defaults() {
      return builder().build();
    }

    public static Builder builder() {
      return new Builder();
    }

    public AgentSession.RenderPolicy renderPolicy() {
      return renderPolicy;
    }

    public Path kbDir() {
      return kbDir;
    }

    public boolean traceEnabled() {
      return traceEnabled;
    }

    public boolean allowRomMismatch() {
      return allowRomMismatch;
    }

    public static final class Builder {
      private AgentSession.RenderPolicy renderPolicy = AgentSession.RenderPolicy.AUTO;
      private Path kbDir;
      private boolean traceEnabled = true;
      private boolean allowRomMismatch = false;

      private Builder() {}

      /** PPU rendering policy (default {@link AgentSession.RenderPolicy#AUTO} turbo). */
      public Builder renderPolicy(AgentSession.RenderPolicy policy) {
        this.renderPolicy = Objects.requireNonNull(policy, "renderPolicy");
        return this;
      }

      /** Optional Knowledge Base directory (if set, KB symbols work in {@code stepUntil} / {@code sweep}). */
      public Builder kbDir(Path kbDir) {
        this.kbDir = kbDir;
        return this;
      }

      /** Whether to keep {@link DebugTracer} attached during stepping (default {@code true}). */
      public Builder traceEnabled(boolean traceEnabled) {
        this.traceEnabled = traceEnabled;
        return this;
      }

      /** Allow loading save states created on a vanilla/different-size ROM onto this ROM. */
      public Builder allowRomMismatch(boolean allowRomMismatch) {
        this.allowRomMismatch = allowRomMismatch;
        return this;
      }

      public Config build() {
        return new Config(this);
      }
    }
  }

  /** Lightweight HookBus listener that counts hardware NMI handler entries with minimal overhead. */
  private final class NmiMonitor implements DebugHooks {
    private final int nativeNmiVec;
    private final int emuNmiVec;
    private long count;

    NmiMonitor(Snes s) {
      int nat = (s.peek(0x00FFEA) & 0xFF) | ((s.peek(0x00FFEB) & 0xFF) << 8);
      int emu = (s.peek(0x00FFFA) & 0xFF) | ((s.peek(0x00FFFB) & 0xFF) << 8);
      this.nativeNmiVec = (nat == 0x0000 || nat == 0xFFFF) ? -1 : nat;
      this.emuNmiVec = (emu == 0x0000 || emu == 0xFFFF) ? -1 : emu;
    }

    @Override
    public void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag) {
      if (bank == 0 && (pc == nativeNmiVec || pc == emuNmiVec)) {
        count++;
      }
    }

    @Override
    public void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr) {}

    @Override
    public void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr) {}

    @Override
    public void onDmaTransfer(
        int channel, boolean hdma, boolean fromB, int aBank, int aAddr, int bAddr,
        int byteCount, int vramAddr, int cgramAddr, int oamAddr) {}

    @Override
    public void onPpuModeChange(int oldMode, int newMode, int frame, int vPos) {}

    @Override
    public void onBrightnessChange(int oldBrightness, int newBrightness, boolean forcedBlank, int frame) {}
  }

  private final Snes snes;
  private final DebugTracer tracer;
  private final KnowledgeBase kb;
  private final AgentSession session;
  private final Config config;
  private final ConcurrentHashMap<String, byte[]> checkpoints;
  private final HookBus hookBus;
  private final NmiMonitor nmiMonitor;
  private boolean closed;

  private SylphTestHarness(
      Snes snes,
      DebugTracer tracer,
      KnowledgeBase kb,
      Config config,
      ConcurrentHashMap<String, byte[]> checkpoints) {
    this.snes = snes;
    this.tracer = tracer;
    this.kb = kb;
    this.config = config;
    this.checkpoints = checkpoints;
    this.session = new AgentSession(snes, tracer, kb);
    this.session.setRenderPolicy(config.renderPolicy());
    this.session.setTraceLevel(config.traceEnabled() ? "full" : "off");
    this.hookBus = HookBus.attach(snes);
    this.nmiMonitor = new NmiMonitor(snes);
    this.hookBus.add(this.nmiMonitor);
  }

  /** Opens a headless test harness for the SNES ROM at {@code romPath} using default turbo config. */
  public static SylphTestHarness open(Path romPath) throws IOException {
    return open(romPath, Config.defaults());
  }

  /** Opens a headless test harness for the SNES ROM at {@code romPath} with custom {@link Config}. */
  public static SylphTestHarness open(Path romPath, Config config) throws IOException {
    Objects.requireNonNull(romPath, "romPath");
    byte[] romBytes = Files.readAllBytes(romPath);
    String stem = romPath.getFileName().toString().replaceAll("\\.[^.]+$", "");
    SylphTestHarness h = create(romBytes, stem, config == null ? Config.defaults() : config);
    h.session.setCurrentRomPath(romPath);
    return h;
  }

  /** Opens a headless test harness directly from an in-memory ROM byte array. */
  public static SylphTestHarness fromRomBytes(byte[] romBytes) {
    return fromRomBytes(romBytes, Config.defaults());
  }

  /** Opens a headless test harness directly from an in-memory ROM byte array with custom config. */
  public static SylphTestHarness fromRomBytes(byte[] romBytes, Config config) {
    return create(romBytes, "in-memory-rom", config == null ? Config.defaults() : config);
  }

  private static SylphTestHarness create(byte[] romBytes, String slug, Config config) {
    Objects.requireNonNull(romBytes, "romBytes");
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = null;
    if (config.kbDir() != null) {
      String mapper = switch (snes.cart.type) {
        case CartHeader.TYPE_LOROM -> "LoROM";
        case CartHeader.TYPE_EXHIROM -> "ExHiROM";
        default -> "HiROM";
      };
      String title = snes.cart.header != null && snes.cart.header.name != null
          ? snes.cart.header.name
          : slug;
      kb = new KnowledgeBase(config.kbDir(), slug, title, "", "", mapper);
    }
    return new SylphTestHarness(snes, tracer, kb, config, new ConcurrentHashMap<>());
  }

  // ---------------------------------------------------------------------------
  // Checkpoints & Instant In-Memory Forking (<1 ms)
  // ---------------------------------------------------------------------------

  /** Captures the exact emulator state into an in-memory checkpoint shared with forks. */
  public SylphTestHarness saveCheckpoint(String name) {
    ensureOpen();
    Objects.requireNonNull(name, "checkpoint name");
    checkpoints.put(name, SaveState.save(snes));
    return this;
  }

  /** Restores this harness to a previously saved in-memory checkpoint. */
  public SylphTestHarness loadCheckpoint(String name) {
    ensureOpen();
    byte[] bytes = requireCheckpoint(name);
    SaveState.load(snes, bytes, config.allowRomMismatch());
    snes.setControllerMask(1, 0);
    snes.setControllerMask(2, 0);
    return this;
  }

  /** Returns true if a named checkpoint exists in this harness's checkpoint cache. */
  public boolean hasCheckpoint(String name) {
    return name != null && checkpoints.containsKey(name);
  }

  /** Unmodifiable set of checkpoint names stored in this harness. */
  public Set<String> checkpointNames() {
    return Collections.unmodifiableSet(checkpoints.keySet());
  }

  /** Loads a {@code .state} save-state file from disk into this harness. */
  public SylphTestHarness loadStateFile(Path stateFile) throws IOException {
    ensureOpen();
    byte[] bytes = Files.readAllBytes(Objects.requireNonNull(stateFile, "stateFile"));
    SaveState.load(snes, bytes, config.allowRomMismatch());
    snes.setControllerMask(1, 0);
    snes.setControllerMask(2, 0);
    return this;
  }

  /** Saves the current emulator state to a {@code .state} file on disk. */
  public SylphTestHarness saveStateFile(Path stateFile) throws IOException {
    ensureOpen();
    Objects.requireNonNull(stateFile, "stateFile");
    if (stateFile.getParent() != null) {
      Files.createDirectories(stateFile.getParent());
    }
    Files.write(stateFile, SaveState.save(snes));
    return this;
  }

  /**
   * Creates an independent, isolated harness forked from this harness's exact current state
   * (shares the immutable ROM image and checkpoint cache; mutations never affect the parent).
   */
  public SylphTestHarness fork() {
    ensureOpen();
    return forkFromStateBytes(SaveState.save(snes));
  }

  /**
   * Creates an independent, isolated harness loaded directly from a named checkpoint in {@code <1 ms},
   * sharing the immutable ROM image and checkpoint cache.
   */
  public SylphTestHarness forkFromCheckpoint(String name) {
    ensureOpen();
    return forkFromStateBytes(requireCheckpoint(name));
  }

  private SylphTestHarness forkFromStateBytes(byte[] stateBytes) {
    Snes cloned = Snes.forkFrom(snes);
    SaveState.load(cloned, stateBytes, config.allowRomMismatch());
    cloned.setControllerMask(1, 0);
    cloned.setControllerMask(2, 0);
    DebugTracer clonedTracer = new DebugTracer(cloned);
    return new SylphTestHarness(cloned, clonedTracer, kb, config, checkpoints);
  }

  // ---------------------------------------------------------------------------
  // Level 1 — Millisecond Micro-Unit Execution Probes (ExecSession)
  // ---------------------------------------------------------------------------

  /** Opens a low-level {@link ExecSession} on a private fork of this harness's current state. */
  public ExecSession openExecSession() {
    ensureOpen();
    return ExecSession.fork(snes);
  }

  /** Runs this harness's CPU until {@code snesPc} (24-bit) is reached, journaling all writes. */
  public ProbeResult runUntilPc(int snesPc, long maxInstructions) {
    return runOnLiveExec(RunSpec.create().atPc(snesPc).maxInstructions(maxInstructions));
  }

  /** Runs this harness's CPU until {@code opcode} (0x00..0xFF) is fetched, journaling all writes. */
  public ProbeResult runUntilOpcode(int opcode, long maxInstructions) {
    return runOnLiveExec(RunSpec.create().atOpcode(opcode).maxInstructions(maxInstructions));
  }

  /**
   * Steps over the next instruction (if it is {@code JSR}/{@code JSL}/{@code COP}/{@code BRK}, runs
   * until it returns, including {@code PLA;PLA;RTL} coroutine yields), journaling all writes.
   */
  public ProbeResult stepOver(long maxInstructions) {
    return runOnLiveExec(RunSpec.create().stepOver().maxInstructions(maxInstructions));
  }

  /** Runs until the current subroutine returns ({@code RTS}/{@code RTL}/{@code RTI}), journaling writes. */
  public ProbeResult stepOut(long maxInstructions) {
    return runOnLiveExec(RunSpec.create().stepOut().maxInstructions(maxInstructions));
  }

  /**
   * Forks a private {@link ExecSession} from {@code checkpoint} (never mutating this harness),
   * runs optional {@code setup}, clears the journal, executes {@code spec}, and returns {@link ProbeResult}.
   */
  public ProbeResult probeAt(String checkpoint, Consumer<ExecSession> setup, RunSpec spec) {
    ensureOpen();
    byte[] state = requireCheckpoint(checkpoint);
    Objects.requireNonNull(spec, "spec");
    try (ExecSession exec = ExecSession.fromState(snes, state, config.allowRomMismatch())) {
      if (setup != null) {
        setup.accept(exec);
      }
      return executeJournaled(exec, spec);
    }
  }

  /**
   * Calls a near 65C816 subroutine ({@code RTS}) at {@code snesPc} on a private fork of the current
   * state, running optional {@code setup} (registers / WRAM) first, and returns the journaled {@link ProbeResult}.
   */
  public ProbeResult callSubroutine(int snesPc, Consumer<ExecSession> setup, long maxInstructions) {
    return invokeSubroutine(snesPc, false, setup, maxInstructions);
  }

  /**
   * Calls a far 65C816 subroutine ({@code RTL}) at {@code snesPc} on a private fork of the current
   * state, running optional {@code setup} (registers / WRAM) first, and returns the journaled {@link ProbeResult}.
   */
  public ProbeResult callLongSubroutine(int snesPc, Consumer<ExecSession> setup, long maxInstructions) {
    return invokeSubroutine(snesPc, true, setup, maxInstructions);
  }

  private ProbeResult invokeSubroutine(
      int snesPc, boolean longCall, Consumer<ExecSession> setup, long maxInstructions) {
    ensureOpen();
    try (ExecSession exec = ExecSession.fork(snes)) {
      if (setup != null) {
        setup.accept(exec);
      }
      Snes fs = exec.snes();
      int retBank = fs.cpu.k & 0xFF;
      int retAddr = (fs.cpu.pc - 1) & 0xFFFF;
      int sp = fs.cpu.sp & 0xFFFF;
      if (longCall) {
        fs.ram[sp & 0x1FFF] = (byte) retBank;
        sp = (sp - 1) & 0xFFFF;
      }
      fs.ram[sp & 0x1FFF] = (byte) ((retAddr >>> 8) & 0xFF);
      sp = (sp - 1) & 0xFFFF;
      fs.ram[sp & 0x1FFF] = (byte) (retAddr & 0xFF);
      sp = (sp - 1) & 0xFFFF;
      fs.cpu.sp = sp;
      fs.cpu.k = (snesPc >>> 16) & 0xFF;
      fs.cpu.pc = snesPc & 0xFFFF;
      fs.cpu.waiting = false;
      fs.cpu.stopped = false;
      return executeJournaled(exec, RunSpec.create().stepOut().maxInstructions(maxInstructions));
    }
  }

  private ProbeResult runOnLiveExec(RunSpec spec) {
    ensureOpen();
    try (ExecSession exec = ExecSession.wrap(snes)) {
      return executeJournaled(exec, spec);
    }
  }

  private static ProbeResult executeJournaled(ExecSession exec, RunSpec spec) {
    exec.setJournaling(true);
    exec.journal().clear();
    long cyclesBefore = exec.snes().cycles;
    RunResult rr = exec.run(spec);
    long cyclesDelta = exec.snes().cycles - cyclesBefore;

    int excludeLo = rr.minSp() + 1;
    int excludeHi = rr.entrySp();
    Map<Integer, int[]> netWram = exec.journal().netWramChanges(
        ev -> ev.context() == InterruptTracker.Context.MAIN, excludeLo, excludeHi);

    List<WriteJournal.Event> ioWrites = new ArrayList<>();
    List<WriteJournal.Event> vramWrites = new ArrayList<>();
    List<WriteJournal.Event> dmaEvents = new ArrayList<>();
    for (WriteJournal.Event ev : exec.journal().events()) {
      if (ev.kind() == WriteJournal.Kind.IO_WRITE) {
        ioWrites.add(ev);
        int reg = ev.address() & 0xFFFF;
        if (reg == 0x2118 || reg == 0x2119) {
          vramWrites.add(ev);
        }
      } else if (ev.kind() == WriteJournal.Kind.DMA) {
        dmaEvents.add(ev);
        int bReg = ev.address() & 0xFF;
        if (bReg == 0x18 || bReg == 0x19) {
          vramWrites.add(ev);
        }
      }
    }
    return new ProbeResult(rr, cyclesDelta, netWram, ioWrites, vramWrites, dmaEvents);
  }

  // ---------------------------------------------------------------------------
  // Level 2 — Fast Scenario Stepping, Direct Reads & Built-in Assertions
  // ---------------------------------------------------------------------------

  /** Executes a controller timeline string (e.g. {@code "Start^1, -*10, Right*16, A^1"}). */
  public StepResult step(String timeline) {
    ensureOpen();
    Objects.requireNonNull(timeline, "timeline");
    int startFrame = snes.frames;
    long t0 = System.nanoTime();
    Map<String, Object> raw = session.step(0, timeline, "none", false, 0, null);
    long elapsed = System.nanoTime() - t0;
    return new StepResult(
        startFrame, snes.frames, snes.frames - startFrame, false, snes.stateHashHex(), elapsed, raw);
  }

  /** Advances {@code frames} frames with no buttons pressed. */
  public StepResult stepFrames(int frames) {
    ensureOpen();
    if (frames < 0) throw new IllegalArgumentException("frames must be >= 0");
    int startFrame = snes.frames;
    long t0 = System.nanoTime();
    Map<String, Object> raw = session.step(frames, null, "none", false, 0, null);
    long elapsed = System.nanoTime() - t0;
    return new StepResult(
        startFrame, snes.frames, snes.frames - startFrame, false, snes.stateHashHex(), elapsed, raw);
  }

  /**
   * Advances up to {@code maxFrames} frames (optionally executing {@code timeline}) until
   * expression {@code expr} evaluates true (supports {@code ram8(0x7E...)}, {@code ram16(...)},
   * {@code bus8(...)}, KB symbols, boolean/arithmetic operators).
   */
  public StepResult stepUntil(String timeline, String expr, int maxFrames) {
    ensureOpen();
    Objects.requireNonNull(expr, "expr");
    if (maxFrames <= 0) throw new IllegalArgumentException("maxFrames must be > 0");
    int startFrame = snes.frames;
    long t0 = System.nanoTime();
    Map<String, Object> raw = session.step(maxFrames, timeline, "none", false, 0, expr);
    long elapsed = System.nanoTime() - t0;
    boolean matched = Boolean.TRUE.equals(raw.get("until_matched"));
    return new StepResult(
        startFrame, snes.frames, snes.frames - startFrame, matched, snes.stateHashHex(), elapsed, raw);
  }

  /** Reads an unsigned byte from 128 KB WRAM ({@code 0x0000..0x1FFFF} or {@code $7E/$7F:xxxx}). */
  public int readWram8(int addr) {
    return snes.ram[normalizeWramOffset(addr)] & 0xFF;
  }

  /** Reads an unsigned 16-bit little-endian word from WRAM. */
  public int readWram16(int addr) {
    int idx = normalizeWramOffset(addr);
    return (snes.ram[idx] & 0xFF) | ((snes.ram[(idx + 1) & 0x1FFFF] & 0xFF) << 8);
  }

  /** Reads {@code len} contiguous bytes from WRAM. */
  public byte[] readWram(int addr, int len) {
    if (len < 0) throw new IllegalArgumentException("len must be >= 0");
    int idx = normalizeWramOffset(addr);
    byte[] out = new byte[len];
    for (int i = 0; i < len; i++) {
      out[i] = snes.ram[(idx + i) & 0x1FFFF];
    }
    return out;
  }

  /** Writes a byte directly to WRAM (for unit test setup). */
  public SylphTestHarness writeWram8(int addr, int value) {
    ensureOpen();
    snes.ram[normalizeWramOffset(addr)] = (byte) (value & 0xFF);
    return this;
  }

  /** Writes a 16-bit little-endian word directly to WRAM (for unit test setup). */
  public SylphTestHarness writeWram16(int addr, int value) {
    ensureOpen();
    int idx = normalizeWramOffset(addr);
    snes.ram[idx] = (byte) (value & 0xFF);
    snes.ram[(idx + 1) & 0x1FFFF] = (byte) ((value >>> 8) & 0xFF);
    return this;
  }

  /** Writes a byte array directly to WRAM (for unit test setup). */
  public SylphTestHarness writeWram(int addr, byte[] data) {
    ensureOpen();
    int idx = normalizeWramOffset(addr);
    for (int i = 0; i < data.length; i++) {
      snes.ram[(idx + i) & 0x1FFFF] = data[i];
    }
    return this;
  }

  /** Reads a 16-bit word from PPU VRAM ({@code wordAddr} in {@code 0x0000..0x7FFF}). */
  public int readVramWord(int wordAddr) {
    return snes.ppu.vram[wordAddr & 0x7FFF] & 0xFFFF;
  }

  /** Reads {@code words} consecutive 16-bit words from PPU VRAM. */
  public int[] readVram(int wordAddr, int words) {
    if (words < 0) throw new IllegalArgumentException("words must be >= 0");
    int[] out = new int[words];
    for (int i = 0; i < words; i++) {
      out[i] = snes.ppu.vram[(wordAddr + i) & 0x7FFF] & 0xFFFF;
    }
    return out;
  }

  /** Reads a 15-bit BGR555 color from PPU CGRAM ({@code index} in {@code 0..255}). */
  public int readCgram(int index) {
    return snes.ppu.cgram[index & 0xFF] & 0x7FFF;
  }

  /** Side-effect-free 8-bit read from the 24-bit SNES CPU bus. */
  public int readBus8(int addr24) {
    return snes.peek(addr24 & 0xFFFFFF) & 0xFF;
  }

  /** Side-effect-free 16-bit little-endian read from the 24-bit SNES CPU bus. */
  public int readBus16(int addr24) {
    int bank = addr24 & 0xFF0000;
    return readBus8(addr24) | (readBus8(bank | ((addr24 + 1) & 0xFFFF)) << 8);
  }

  public int frameCount() {
    return snes.frames;
  }

  /** Total hardware NMI handler entries observed on this harness. */
  public long nmiCount() {
    return nmiMonitor.count;
  }

  public long cycles() {
    return snes.cycles;
  }

  /** Bit-exact deterministic 64-bit hex state hash covering CPU, WRAM, VRAM, CGRAM, OAM, PPU, APU. */
  public String stateHash() {
    return snes.stateHashHex();
  }

  public CpuState cpu() {
    return CpuState.capture(snes.cpu);
  }

  // --- Built-in Assertions (zero external dependencies) ---

  public SylphTestHarness assertWram8(int addr, int expected) {
    int exp = expected & 0xFF;
    int act = readWram8(addr);
    if (act != exp) {
      throw new AssertionError(String.format(
          "WRAM8 mismatch at 0x%06X (frame %d): expected 0x%02X (%d), actual 0x%02X (%d)",
          addr, snes.frames, exp, exp, act, act));
    }
    return this;
  }

  public SylphTestHarness assertWram16(int addr, int expected) {
    int exp = expected & 0xFFFF;
    int act = readWram16(addr);
    if (act != exp) {
      throw new AssertionError(String.format(
          "WRAM16 mismatch at 0x%06X (frame %d): expected 0x%04X (%d), actual 0x%04X (%d)",
          addr, snes.frames, exp, exp, act, act));
    }
    return this;
  }

  /**
   * Advances {@code frames} frames and verifies the CPU did not hit {@code STP} and hardware NMI
   * fired at least once (proving the game did not hang with NMIs disabled or stuck in an infinite
   * NMI handler).
   */
  public SylphTestHarness assertNoNmiHang(int frames) {
    ensureOpen();
    if (frames <= 0) throw new IllegalArgumentException("frames must be > 0");
    long nmiBefore = nmiMonitor.count;
    int frameBefore = snes.frames;
    String prevTrace = session.traceLevel();
    if (!"full".equals(prevTrace)) {
      session.setTraceLevel("full");
    }
    try {
      stepFrames(frames);
    } finally {
      if (!"full".equals(prevTrace)) {
        session.setTraceLevel(prevTrace);
      }
    }
    if (snes.cpu.stopped) {
      throw new AssertionError(String.format(
          "CPU halted (STP) during assertNoNmiHang(%d) at PC=%s (frame %d)",
          frames, CpuState.formatPc24(((snes.cpu.k & 0xFF) << 16) | (snes.cpu.pc & 0xFFFF)),
          snes.frames));
    }
    int advanced = snes.frames - frameBefore;
    if (advanced < frames) {
      throw new AssertionError(String.format(
          "Frame counter failed to advance by %d (advanced %d, frame %d)",
          frames, advanced, snes.frames));
    }
    long nmiDelta = nmiMonitor.count - nmiBefore;
    if (nmiDelta <= 0) {
      throw new AssertionError(String.format(
          "NMI hang detected over %d frames: NMI count stayed at %d (nmiEnabled=%s, PC=%s, frame=%d)",
          frames, nmiMonitor.count, snes.nmiEnabled,
          CpuState.formatPc24(((snes.cpu.k & 0xFF) << 16) | (snes.cpu.pc & 0xFFFF)),
          snes.frames));
    }
    return this;
  }

  public SylphTestHarness assertVramRegionEquals(int wordAddr, int[] expected) {
    Objects.requireNonNull(expected, "expected");
    for (int i = 0; i < expected.length; i++) {
      int wAddr = (wordAddr + i) & 0x7FFF;
      int exp = expected[i] & 0xFFFF;
      int act = snes.ppu.vram[wAddr] & 0xFFFF;
      if (act != exp) {
        throw new AssertionError(String.format(
            "VRAM mismatch at word 0x%04X (offset +%d, frame %d): expected 0x%04X, actual 0x%04X",
            wAddr, i, snes.frames, exp, act));
      }
    }
    return this;
  }

  public SylphTestHarness assertVramRegionZero(int wordAddr, int words) {
    if (words < 0) throw new IllegalArgumentException("words must be >= 0");
    for (int i = 0; i < words; i++) {
      int wAddr = (wordAddr + i) & 0x7FFF;
      int act = snes.ppu.vram[wAddr] & 0xFFFF;
      if (act != 0) {
        throw new AssertionError(String.format(
            "VRAM expected zero at word 0x%04X (offset +%d of %d, frame %d), actual 0x%04X",
            wAddr, i, words, snes.frames, act));
      }
    }
    return this;
  }

  public SylphTestHarness assertStateHashEquals(String expectedHash) {
    Objects.requireNonNull(expectedHash, "expectedHash");
    String act = stateHash();
    if (!expectedHash.equalsIgnoreCase(act)) {
      throw new AssertionError(String.format(
          "State hash mismatch at frame %d: expected %s, actual %s",
          snes.frames, expectedHash, act));
    }
    return this;
  }

  /** Renders and writes the current 256x224 framebuffer as a PNG image to {@code pngPath}. */
  public SylphTestHarness saveScreenshot(Path pngPath) throws IOException {
    ensureOpen();
    Objects.requireNonNull(pngPath, "pngPath");
    if (pngPath.getParent() != null) {
      Files.createDirectories(pngPath.getParent());
    }
    session.screenshot(1, false, pngPath);
    return this;
  }

  // ---------------------------------------------------------------------------
  // Level 3 — Parallel Invariant Sweeps (SimEngine v2)
  // ---------------------------------------------------------------------------

  /**
   * Fans out all branches in {@code spec} across parallel headless worker machines cloned from
   * this harness's current state without mutating or tainting this harness.
   */
  @SuppressWarnings("unchecked")
  public SweepResult sweep(SweepSpec spec) {
    ensureOpen();
    Objects.requireNonNull(spec, "spec");
    long t0 = System.nanoTime();
    Map<String, Object> out = session.simulateV2(spec.toArgs());
    long elapsed = System.nanoTime() - t0;

    List<SweepResult.Branch> branches = new ArrayList<>();
    int abortedCount = 0;
    Object rawCands = out.get("candidates");
    if (rawCands instanceof List<?> list) {
      for (Object item : list) {
        if (!(item instanceof Map<?, ?> m)) continue;
        boolean aborted = Boolean.TRUE.equals(m.get("aborted"));
        if (aborted) abortedCount++;
        Object scoreObj = m.get("score");
        branches.add(new SweepResult.Branch(
            m.get("index") instanceof Number n ? n.intValue() : branches.size(),
            m.get("timeline") != null ? String.valueOf(m.get("timeline")) : "",
            m.get("frames_run") instanceof Number n ? n.intValue() : 0,
            Boolean.TRUE.equals(m.get("matched")),
            aborted,
            Boolean.TRUE.equals(m.get("accepted")),
            scoreObj instanceof Number n ? n.doubleValue() : null,
            m.get("state_hash") != null ? String.valueOf(m.get("state_hash")) : "",
            m.get("probes") instanceof Map<?, ?> pm ? (Map<String, Object>) pm : Map.of()));
      }
    }
    int evaluated = out.get("evaluated") instanceof Number n ? n.intValue() : branches.size();
    int acceptedCount = out.get("accepted_count") instanceof Number n ? n.intValue() : 0;
    Integer bestIdx = out.get("best_index") instanceof Number n ? n.intValue() : null;
    return new SweepResult(branches, evaluated, acceptedCount, abortedCount, bestIdx, elapsed, out);
  }

  // ---------------------------------------------------------------------------
  // Escape hatches & lifecycle
  // ---------------------------------------------------------------------------

  public Snes snes() {
    return snes;
  }

  public AgentSession session() {
    return session;
  }

  public DebugTracer tracer() {
    return tracer;
  }

  public Config config() {
    return config;
  }

  @Override
  public void close() {
    if (!closed) {
      hookBus.remove(nmiMonitor);
      closed = true;
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("SylphTestHarness is closed");
    }
  }

  private byte[] requireCheckpoint(String name) {
    Objects.requireNonNull(name, "checkpoint name");
    byte[] bytes = checkpoints.get(name);
    if (bytes == null) {
      throw new IllegalArgumentException(
          "Unknown checkpoint '" + name + "' (available: " + checkpoints.keySet() + ")");
    }
    return bytes;
  }

  private static int normalizeWramOffset(int addr) {
    if (addr >= 0x7E0000 && addr <= 0x7FFFFF) {
      return addr - 0x7E0000;
    }
    return addr & 0x1FFFF;
  }
}
