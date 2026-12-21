import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import sylph.core.Snes;
import sylph.debug.exec.CpuState;
import sylph.debug.exec.ExecSession;
import sylph.debug.exec.InterruptTracker;
import sylph.debug.exec.RunResult;
import sylph.debug.exec.RunSpec;
import sylph.debug.exec.StopReason;
import sylph.debug.exec.WriteJournal;

/**
 * Standalone differential-verification harness on {@code sylph.debug.exec} (no server needed).
 *
 * <p>For every save state it stops before each of the next N executions of an opcode (default
 * 0x02 = COP), captures the inputs (registers, signature byte, WRAM), steps over the handler and
 * captures the outputs (net main-context WRAM change, exit registers, continue/yield). Out of the
 * box it prints a per-signature survey; plug your re-implementation into {@link #verify}.
 *
 * <pre>
 * cd sylph && ./build.sh
 * javac -cp build/sylph.jar -d /tmp/ph .agents/skills/sylph-exec-probe/examples/ProbeHarness.java
 * java -cp build/sylph.jar:/tmp/ph ProbeHarness roms/game.sfc kb/game/states/*.state --count 200
 * </pre>
 */
public final class ProbeHarness {

  /** Inputs and ROM-observed outputs of one handler window. */
  record Window(int pc24, int signature, CpuState in, byte[] wramBefore, RunResult ret,
      Map<Integer, int[]> net, int ioReads, int ioWrites) {
    String kind() {
      if (ret.reason() != StopReason.RETURNED) {
        return "budget"; // still running: a multi-frame handler or a missing return
      }
      int delta = ret.cpu().sp() - ret.entrySp();
      return delta == 0 ? "continue" : delta == 3 ? "yield" : String.format("sp%+d", delta);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println("usage: ProbeHarness <rom.sfc> <state>... [--count N] [--opcode 02] [--max-frames 60]");
      System.exit(2);
    }
    int count = 100;
    int opcode = 0x02;
    int maxFrames = 60;
    List<Path> states = new ArrayList<>();
    for (int i = 1; i < args.length; i++) {
      switch (args[i]) {
        case "--count" -> count = Integer.parseInt(args[++i]);
        case "--opcode" -> opcode = Integer.parseInt(args[++i], 16);
        case "--max-frames" -> maxFrames = Integer.parseInt(args[++i]);
        default -> states.add(Path.of(args[i]));
      }
    }
    Snes rom = new Snes();
    rom.loadRom(Files.readAllBytes(Path.of(args[0])));

    Map<Integer, Map<String, Integer>> survey = new TreeMap<>();
    int windows = 0;
    int mismatches = 0;
    for (Path state : states) {
      try (ExecSession s = ExecSession.fromState(rom, Files.readAllBytes(state))) {
        s.setJournaling(true);
        for (int i = 0; i < count; i++) {
          RunResult at = s.run(RunSpec.create().atOpcode(opcode).maxFrames(maxFrames));
          if (at.reason() != StopReason.OPCODE) {
            break; // opcode not executed within maxFrames
          }
          int pc = at.pc24();
          int sig = s.peek((pc & 0xFF0000) | ((pc + 1) & 0xFFFF));
          byte[] wramBefore = s.readWram(0, 0x20000);
          s.journal().clear();
          RunResult ret = s.run(RunSpec.create().stepOver().maxInstructions(500_000));
          Map<Integer, int[]> net = s.journal().netWramChanges(
              e -> e.context() == InterruptTracker.Context.MAIN, ret.minSp() + 1, ret.entrySp());
          int ioReads = 0;
          int ioWrites = 0;
          for (WriteJournal.Event e : s.journal().events()) {
            if (e.context() != InterruptTracker.Context.MAIN) {
              continue;
            }
            if (e.kind() == WriteJournal.Kind.IO_READ) {
              ioReads++;
            } else if (e.kind() == WriteJournal.Kind.IO_WRITE) {
              ioWrites++;
            }
          }
          Window w = new Window(pc, sig, at.cpu(), wramBefore, ret, net, ioReads, ioWrites);
          windows++;
          if (!verify(w)) {
            mismatches++;
          }
          Map<String, Integer> row = survey.computeIfAbsent(sig, k -> new TreeMap<>());
          row.merge(w.kind(), 1, Integer::sum);
          if (ioReads + ioWrites > 0) {
            row.merge("io", 1, Integer::sum);
          }
          if (ret.reason() != StopReason.RETURNED) {
            break; // the fork is now mid-handler; move on to the next state
          }
        }
      }
    }
    System.out.printf("%d windows from %d states, %d distinct signatures, %d mismatches%n",
        windows, states.size(), survey.size(), mismatches);
    survey.forEach((sig, row) -> System.out.printf("  $%02X %s%n", sig, row));
  }

  /**
   * Compare your re-implementation against the ROM here. Run your model on {@code w.in()},
   * {@code w.signature()} and {@code w.wramBefore()}, then compare its WRAM writes with
   * {@code w.net()} (index -> {old, new}), its exit registers with {@code w.ret().cpu()}, and its
   * continue/yield decision with {@code w.kind()}. Whitelist engine scratch bytes explicitly.
   */
  static boolean verify(Window w) {
    return true;
  }
}
