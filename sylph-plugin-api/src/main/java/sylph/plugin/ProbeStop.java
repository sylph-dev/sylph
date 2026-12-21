package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stop conditions for {@link ProbeSession#run(ProbeStop)} (the plugin-side mirror of
 * {@code sylph_probe op=run}). Conditions combine; the first one reached wins. A run always executes
 * at least one CPU step, so repeated {@code run(ProbeStop.create().atOpcode(0x02))} walks from one
 * {@code COP} to the next.
 *
 * <ul>
 *   <li>{@link #atPc} / {@link #atOpcode}: stop <em>before</em> executing a matching instruction.
 *   <li>{@link #stepOver}: if the next instruction is a call ({@code JSR}, {@code JSL}, {@code COP},
 *       {@code BRK}) run until a return instruction ({@code RTI}/{@code RTS}/{@code RTL}) leaves SP at
 *       or above the starting SP. That includes the coroutine-yield idiom {@code PLA; PLA; RTL}
 *       (ends 3 bytes above). Any other instruction is single-stepped.
 *   <li>{@link #stepOut}: run until a return instruction lifts SP above the starting SP.
 *   <li>{@link #untilReturn}: step-over for calls, step-out otherwise.
 * </ul>
 * Returns executed inside NMI/IRQ handlers entered during the run are ignored.
 */
public final class ProbeStop {

  private final Set<Integer> pcs = new LinkedHashSet<>();
  private final Set<Integer> opcodes = new LinkedHashSet<>();
  private String until = "none";
  private long maxInstructions;
  private int maxFrames;
  private Integer joypad;

  private ProbeStop() {}

  public static ProbeStop create() {
    return new ProbeStop();
  }

  public ProbeStop atPc(int... pc24s) {
    for (int p : pc24s) {
      pcs.add(p & 0xFFFFFF);
    }
    return this;
  }

  public ProbeStop atOpcode(int... ops) {
    for (int o : ops) {
      opcodes.add(o & 0xFF);
    }
    return this;
  }

  public ProbeStop untilReturn() {
    until = "return";
    return this;
  }

  public ProbeStop stepOver() {
    until = "step_over";
    return this;
  }

  public ProbeStop stepOut() {
    until = "step_out";
    return this;
  }

  /** Instruction budget (0 = server safety cap). */
  public ProbeStop maxInstructions(long n) {
    maxInstructions = Math.max(0, n);
    return this;
  }

  /** Frame budget (0 = unlimited). */
  public ProbeStop maxFrames(int n) {
    maxFrames = Math.max(0, n);
    return this;
  }

  /**
   * Controller-1 mask held during and after the run: bit per button with B=0, Y=1, Select=2,
   * Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11 (the same layout timelines use).
   */
  public ProbeStop joypad(int p1Mask) {
    joypad = p1Mask & 0xFFFF;
    return this;
  }

  public Set<Integer> pcs() {
    return Collections.unmodifiableSet(pcs);
  }

  public Set<Integer> opcodes() {
    return Collections.unmodifiableSet(opcodes);
  }

  /** {@code none | return | step_over | step_out}. */
  public String until() {
    return until;
  }

  public long maxInstructions() {
    return maxInstructions;
  }

  public int maxFrames() {
    return maxFrames;
  }

  public Integer joypad() {
    return joypad;
  }

  /** Equivalent {@code sylph_probe op=run} arguments (without {@code handle}). */
  public Map<String, Object> toArgs() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("op", "run");
    if (!pcs.isEmpty()) {
      m.put("at_pc", List.copyOf(pcs));
    }
    if (!opcodes.isEmpty()) {
      m.put("at_opcode", List.copyOf(opcodes));
    }
    if (!"none".equals(until)) {
      m.put("until", until);
    }
    if (maxInstructions > 0) {
      m.put("max_instructions", maxInstructions);
    }
    if (maxFrames > 0) {
      m.put("max_frames", maxFrames);
    }
    if (joypad != null) {
      m.put("joypad", joypad);
    }
    return m;
  }
}
