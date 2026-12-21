package sylph.debug.exec;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Outcome of {@link ExecSession#run(RunSpec)}.
 *
 * @param reason why the run stopped
 * @param instructions CPU steps executed (an interrupt entry counts as one)
 * @param framesRun frame boundaries crossed
 * @param cpu registers at the stop point ({@code cpu.pc24()} is the next instruction, not executed)
 * @param nextOpcode opcode byte at {@code cpu.pc24()}
 * @param returnOpcode {@code 0x40/0x60/0x6B} when {@code reason == RETURNED}, else -1
 * @param entrySp SP when the run started (the "frame base" for return tracking)
 * @param minSp lowest SP observed during the run; {@code [minSp + 1, entrySp]} is stack scratch
 * @param interruptsEntered NMI/IRQ entries serviced during the run
 * @param journalEvents journal size at the stop point
 * @param elapsedNanos wall time
 */
public record RunResult(
    StopReason reason,
    long instructions,
    int framesRun,
    CpuState cpu,
    int nextOpcode,
    int returnOpcode,
    int entrySp,
    int minSp,
    int interruptsEntered,
    int journalEvents,
    long elapsedNanos) {

  public int pc24() {
    return cpu.pc24();
  }

  public static String returnMnemonic(int opcode) {
    return switch (opcode) {
      case 0x40 -> "RTI";
      case 0x60 -> "RTS";
      case 0x6B -> "RTL";
      default -> null;
    };
  }

  public Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("reason", reason.id());
    m.put("instructions", instructions);
    m.put("frames_run", framesRun);
    m.put("pc", CpuState.formatPc24(cpu.pc24()));
    m.put("pc24", cpu.pc24());
    m.put("opcode", String.format(Locale.ROOT, "0x%02X", nextOpcode & 0xFF));
    m.put("return", returnMnemonic(returnOpcode));
    m.put("sp", cpu.sp());
    m.put("entry_sp", entrySp);
    m.put("min_sp", minSp);
    m.put("interrupts_entered", interruptsEntered);
    m.put("journal_events", journalEvents);
    m.put("elapsed_ms", Math.round(elapsedNanos / 1e4) / 100.0);
    m.put("cpu", cpu.toMap());
    return m;
  }
}
