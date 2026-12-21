package sylph.debug.exec;

import java.util.Locale;

/** Why {@link ExecSession#run(RunSpec)} returned. */
public enum StopReason {
  /** The next instruction's 24-bit address is in {@link RunSpec#pcs()} (not executed yet). */
  PC,
  /** The next instruction's opcode byte is in {@link RunSpec#opcodes()} (not executed yet). */
  OPCODE,
  /** The call / interrupt frame being stepped over or out of returned. */
  RETURNED,
  /** A step-over of a non-call instruction (single step) or {@code step(n)} finished. */
  STEPPED,
  /** {@link RunSpec#maxFrames()} frame boundaries were crossed. */
  FRAMES,
  /** {@link RunSpec#maxInstructions()} instructions were executed. */
  INSTRUCTIONS,
  /** The CPU executed {@code STP}. */
  STOPPED,
  /** The cancellation supplier fired (POST /api/cancel, plugin timeout, ...). */
  CANCELLED;

  public String id() {
    return name().toLowerCase(Locale.ROOT);
  }
}
