package sylph.debug.exec;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * What {@link ExecSession#run(RunSpec)} should run until. All conditions are combined (first one
 * wins); a run always executes at least one CPU step before a breakpoint can fire, so repeated
 * {@code run(atOpcode(0x02))} calls make progress from one {@code COP} to the next.
 *
 * <ul>
 *   <li>{@link #atPc} / {@link #atOpcode}: stop <em>before</em> executing a matching instruction.
 *   <li>{@link #stepOver}: if the next instruction is a call ({@code JSR}, {@code JSL},
 *       {@code COP}, {@code BRK}) run until it returns: a return instruction ({@code RTI},
 *       {@code RTS}, {@code RTL}) leaves SP at or above the SP the call started with. This covers
 *       both a normal {@code RTI}/{@code RTS} and the "pop the frame, then {@code RTL} out of the
 *       coroutine" yield idiom ({@code PLA; PLA; RTL}). For any other instruction it single-steps.
 *   <li>{@link #stepOut}: run until a return instruction lifts SP above the starting SP.
 *   <li>{@link #untilReturn}: step-over when the next instruction is a call, else step-out.
 * </ul>
 *
 * Returns inside interrupts that were entered during the run are ignored.
 */
public final class RunSpec {

  /** Return-tracking mode. */
  public enum ReturnMode {
    NONE,
    AUTO,
    OVER,
    OUT
  }

  private final Set<Integer> pcs = new LinkedHashSet<>();
  private final Set<Integer> opcodes = new LinkedHashSet<>();
  private ReturnMode returnMode = ReturnMode.NONE;
  private long maxInstructions;
  private int maxFrames;
  private Integer joypad1;
  private Integer joypad2;
  private BooleanSupplier cancel;
  private boolean step;

  private RunSpec() {}

  public static RunSpec create() {
    return new RunSpec();
  }

  /** Executes exactly {@code n} CPU steps (an interrupt entry counts as one step). */
  public static RunSpec instructions(long n) {
    RunSpec s = new RunSpec();
    s.maxInstructions = Math.max(1, n);
    s.step = true;
    return s;
  }

  /** Runs exactly {@code n} frames (frame boundaries as defined by {@code Snes.runFrame()}). */
  public static RunSpec frames(int n) {
    return new RunSpec().maxFrames(Math.max(1, n));
  }

  public RunSpec atPc(int... pc24s) {
    for (int p : pc24s) {
      pcs.add(p & 0xFFFFFF);
    }
    return this;
  }

  public RunSpec atOpcode(int... ops) {
    for (int o : ops) {
      opcodes.add(o & 0xFF);
    }
    return this;
  }

  public RunSpec untilReturn() {
    returnMode = ReturnMode.AUTO;
    return this;
  }

  public RunSpec stepOver() {
    returnMode = ReturnMode.OVER;
    return this;
  }

  public RunSpec stepOut() {
    returnMode = ReturnMode.OUT;
    return this;
  }

  public RunSpec returnMode(ReturnMode mode) {
    returnMode = mode == null ? ReturnMode.NONE : mode;
    return this;
  }

  /** Instruction budget (0 = {@link ExecSession#DEFAULT_SAFETY_INSTRUCTIONS}). */
  public RunSpec maxInstructions(long n) {
    maxInstructions = Math.max(0, n);
    return this;
  }

  /** Frame budget (0 = unlimited). */
  public RunSpec maxFrames(int n) {
    maxFrames = Math.max(0, n);
    return this;
  }

  /**
   * Controller 1 mask held for the run and afterwards, in {@link sylph.core.Snes#setControllerMask}
   * layout: bit {@code sylph.core.Input.buttonBitIndex(name)} per button (B=0, Y=1, Select=2,
   * Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11).
   */
  public RunSpec joypad(int p1Mask) {
    joypad1 = p1Mask & 0xFFFF;
    return this;
  }

  public RunSpec joypad2(int p2Mask) {
    joypad2 = p2Mask & 0xFFFF;
    return this;
  }

  public RunSpec cancel(BooleanSupplier cancelled) {
    cancel = cancelled;
    return this;
  }

  public Set<Integer> pcs() {
    return Collections.unmodifiableSet(pcs);
  }

  public Set<Integer> opcodes() {
    return Collections.unmodifiableSet(opcodes);
  }

  public ReturnMode returnMode() {
    return returnMode;
  }

  public long maxInstructions() {
    return maxInstructions;
  }

  public int maxFrames() {
    return maxFrames;
  }

  public Integer joypad1() {
    return joypad1;
  }

  public Integer joypad2() {
    return joypad2;
  }

  public BooleanSupplier cancel() {
    return cancel;
  }

  /** True for {@link #instructions(long)} runs (an exhausted budget reports {@link StopReason#STEPPED}). */
  public boolean isStep() {
    return step;
  }
}
