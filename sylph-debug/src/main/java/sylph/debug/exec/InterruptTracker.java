package sylph.debug.exec;

/**
 * Tracks hardware interrupt nesting (NMI / IRQ) for an {@link ExecSession} so every journaled
 * memory access can be attributed to the code context that performed it.
 *
 * <p>The session tells the tracker when a CPU step services an interrupt (it can see
 * {@code Cpu65816.intWanted} before the step) and after every instruction. A context ends when an
 * {@code RTI} lifts the stack pointer above the SP recorded right after the interrupt push.
 * Contexts that were already active when the session started are unknown and reported as
 * {@link Context#MAIN}.
 */
public final class InterruptTracker {

  /** Code context of a CPU step. */
  public enum Context {
    MAIN,
    NMI,
    IRQ;

    public String id() {
      return name().toLowerCase(java.util.Locale.ROOT);
    }
  }

  private static final int MAX_DEPTH = 32;

  private final Context[] stack = new Context[MAX_DEPTH];
  private final int[] entrySp = new int[MAX_DEPTH];
  private int depth;
  private Context pending;

  /** Context of the step currently executing (the interrupt being entered counts as that interrupt). */
  public Context current() {
    if (pending != null) {
      return pending;
    }
    return depth == 0 ? Context.MAIN : stack[depth - 1];
  }

  /** Number of interrupt contexts entered since tracking started that have not returned yet. */
  public int depth() {
    return depth;
  }

  public void reset() {
    depth = 0;
    pending = null;
  }

  /** Called before a CPU step that will service an interrupt instead of fetching an opcode. */
  void beginEntry(Context c) {
    pending = c;
  }

  /** Called after the interrupt-entry step, with SP after PB/PC/P were pushed. */
  void enter(Context c, int spAfterPush) {
    pending = null;
    if (depth < MAX_DEPTH) {
      stack[depth] = c;
      entrySp[depth] = spAfterPush & 0xFFFF;
      depth++;
    }
  }

  /**
   * Called after every executed instruction. Returns true when the instruction was an {@code RTI}
   * that closed a tracked interrupt context.
   */
  boolean afterInstruction(int sp, int opcode) {
    if (depth == 0 || opcode != 0x40) {
      return false;
    }
    boolean closed = false;
    while (depth > 0 && (sp & 0xFFFF) > entrySp[depth - 1]) {
      depth--;
      closed = true;
    }
    return closed;
  }

  /** Immutable copy used by snapshots. */
  State save() {
    Context[] c = new Context[depth];
    int[] s = new int[depth];
    System.arraycopy(stack, 0, c, 0, depth);
    System.arraycopy(entrySp, 0, s, 0, depth);
    return new State(c, s);
  }

  void restore(State st) {
    reset();
    if (st == null) {
      return;
    }
    for (int i = 0; i < st.contexts.length && i < MAX_DEPTH; i++) {
      stack[i] = st.contexts[i];
      entrySp[i] = st.entrySp[i];
    }
    depth = Math.min(st.contexts.length, MAX_DEPTH);
  }

  record State(Context[] contexts, int[] entrySp) {}
}
