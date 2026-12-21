package sylph.plugin;

import java.util.List;
import java.util.Map;

/**
 * Instruction-level execution probe on a <b>private fork</b> of the machine, opened with
 * {@link PluginContext#openProbe()} (live state) or {@link PluginContext#openProbe(String)} (a saved
 * slot). Requires the {@link Capabilities#PROBE} capability. Nothing done here touches or taints the
 * live session; close the session when finished (it is also closed when the plugin unloads).
 *
 * <p>Typical differential-verification loop (e.g. checking a re-implemented script VM):
 *
 * <pre>{@code
 * try (ProbeSession p = ctx.openProbe("07_town")) {
 *   p.setJournal(true, true);
 *   for (int i = 0; i < 1000; i++) {
 *     ProbeResult at = p.run(ProbeStop.create().atOpcode(0x02).maxFrames(60)); // stop before a COP
 *     if (!"opcode".equals(at.reason())) break;
 *     byte[] before = p.readWram(0, 0x20000);
 *     Map<String, Object> regs = p.cpu();
 *     p.clearJournal();
 *     ProbeResult ret = p.run(ProbeStop.create().stepOver());              // run the handler
 *     Map<Integer, int[]> net = p.netWramChanges(true);                  // stack scratch excluded
 *     // ... run your implementation on (before, regs) and compare with net / p.cpu() ...
 *   }
 * }
 * }</pre>
 *
 * <p>Sessions are not thread-safe; independent sessions may be driven from different threads.
 */
public interface ProbeSession extends AutoCloseable {

  /** Where the fork came from ({@code live} or {@code slot:<name>}). */
  String label();

  /** Emulator frame counter of the fork. */
  int frame();

  /** CPU steps executed by this session so far. */
  long instructions();

  /** Registers: {@code a x y sp pc pc24 pb db dp p e flags m8 x8}. */
  Map<String, Object> cpu();

  /** Sets any subset of {@code a x y sp pc pb db dp p e} ({@code pc} may be 24-bit). */
  void setCpu(Map<String, ?> registers);

  int read8(int busAddr);

  int read16(int busAddr);

  /** Copy of {@code length} WRAM bytes from offset {@code 0..0x1FFFF}. */
  byte[] readWram(int offset, int length);

  /** Writes WRAM / SRAM of the fork (I/O registers are not writable). */
  void write8(int busAddr, int value);

  void writeWram(int offset, byte[] data);

  /** Runs until a {@link ProbeStop} condition is met. */
  ProbeResult run(ProbeStop stop);

  /** Executes exactly {@code instructions} CPU steps. */
  ProbeResult step(int instructions);

  /** Runs {@code frames} whole frames. */
  ProbeResult runFrames(int frames);

  /** Enables/disables the write journal; {@code ioReads} also records I/O register reads. */
  void setJournal(boolean enabled, boolean ioReads);

  /** Copy of the journal (oldest first). */
  List<ProbeEvent> journal();

  void clearJournal();

  boolean journalOverflowed();

  /**
   * Net WRAM effect of main-context journal writes since the last {@link #clearJournal()}:
   * {@code wramIndex -> {old, new}} for bytes that changed. With {@code excludeStack} the bank-$00
   * stack scratch of the most recent run ({@code [minSp + 1, entrySp]}) is ignored.
   */
  Map<Integer, int[]> netWramChanges(boolean excludeStack);

  ProbeSnapshot snapshot();

  void restore(ProbeSnapshot snapshot);

  /** Deterministic 64-bit hash of the whole machine state. */
  String stateHash();

  /** Disassembly lines starting at {@code busAddr} (current M/X widths). */
  List<String> disassemble(int busAddr, int count);

  @Override
  void close();
}
