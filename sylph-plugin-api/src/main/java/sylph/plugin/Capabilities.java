package sylph.plugin;

/** Capability names a plugin may request via {@link SylphPlugin#capabilities()}. */
public final class Capabilities {
  /** Read memory / symbols / observations (always granted). */
  public static final String READ = "read";
  /** Advance emulation: sylph_step, sylph_run_until, sylph_sim, sylph_plan, sylph_perf set. */
  public static final String STEP = "step";
  /** Save / load / rewind / scrub / fork checkpoints (sylph_state). */
  public static final String STATE = "state";
  /** Write knowledge-base facts and ROM-map annotations (sylph_kb, sylph_rom_map, sylph_text configure, exports). */
  public static final String KB = "kb";
  /** Memory writes / debugger (sylph_poke, sylph_cmd, sylph_mode examine). TAINTS the session. */
  public static final String WRITE = "write";
  /**
   * Instruction-level execution probes on private forks of the machine ({@link PluginContext#openProbe},
   * {@code sylph_probe}): run to PC / opcode / call return, set registers and memory, journal every
   * write. Probes never touch or taint the live session.
   */
  public static final String PROBE = "probe";

  private Capabilities() {}
}
