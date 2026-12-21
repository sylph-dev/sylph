package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outcome of {@link ProbeSession#run(ProbeStop)} / {@link ProbeSession#step(int)}.
 *
 * @param reason {@code pc | opcode | returned | stepped | frames | instructions | stopped | cancelled}
 * @param instructions CPU steps executed (an NMI/IRQ entry counts as one)
 * @param framesRun frame boundaries crossed
 * @param pc24 address of the next instruction (not executed yet)
 * @param opcode opcode byte at {@code pc24}
 * @param sp stack pointer at the stop point
 * @param entrySp stack pointer when the run started
 * @param minSp lowest SP seen; bank-$00 bytes {@code [minSp + 1, entrySp]} are stack scratch
 * @param returnOpcode {@code 0x40} RTI, {@code 0x60} RTS, {@code 0x6B} RTL when {@code reason ==
 *     "returned"}, else -1
 * @param interruptsEntered NMI/IRQ entries serviced during the run
 * @param cpu register map ({@code a x y sp pc pc24 pb db dp p e flags m8 x8})
 * @param elapsedNanos wall time
 */
public record ProbeResult(
    String reason,
    long instructions,
    int framesRun,
    int pc24,
    int opcode,
    int sp,
    int entrySp,
    int minSp,
    int returnOpcode,
    int interruptsEntered,
    Map<String, Object> cpu,
    long elapsedNanos) {

  public ProbeResult {
    cpu = cpu == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(cpu));
  }

  /** True when the stepped-over call returned with SP back at its starting value (e.g. {@code RTI}). */
  public boolean returnedInPlace() {
    return "returned".equals(reason) && sp == entrySp;
  }
}
