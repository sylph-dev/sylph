package sylph.plugin;

/**
 * Read-only view of one {@code sylph_sim} branch at its end state, handed to Java accept/score
 * callbacks ({@link SimRequest#acceptIf}, {@link SimRequest#scoreBy}). Valid only during the
 * callback, which may run on a parallel worker thread: do not keep the view, do not call
 * {@link PluginContext} from it, and keep the callback pure (no shared mutable state).
 */
public interface BranchView {

  /** Candidate index (position in the expanded candidate list). */
  int index();

  /** The candidate input timeline. */
  String timeline();

  /** Frames emulated by this branch (timeline part + {@code then} part). */
  int framesRun();

  /** True when the {@code until} condition fired. */
  boolean matched();

  /** True when the {@code abort_if} condition fired. */
  boolean aborted();

  /** Numeric value of a probe by name. @throws IllegalArgumentException for unknown probes */
  long probe(String name);

  /** True when a probe with this name exists for the branch. */
  boolean hasProbe(String name);

  /** Side-effect-free 8-bit read of the branch's end state (24-bit bus address). */
  int read8(int busAddr);

  /** Little-endian 16-bit read of the branch's end state. */
  int read16(int busAddr);

  /** Evaluates a Sylph expression against the branch end state (probe names are variables). */
  boolean evaluate(String expr);

  /** Numeric value of a Sylph expression against the branch end state. */
  long value(String expr);
}
