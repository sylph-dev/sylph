package sylph.plugin;

/**
 * Opaque machine snapshot taken by {@link ProbeSession#snapshot()}; restore it with
 * {@link ProbeSession#restore(ProbeSnapshot)} on the same session.
 */
public interface ProbeSnapshot {

  /** Emulator frame counter at snapshot time. */
  int frame();

  /** Address of the next instruction at snapshot time. */
  int pc24();

  /** Copy of the 128 KB WRAM image at snapshot time. */
  byte[] wram();

  /** Raw save-state bytes (same format as {@code kb/<slug>/states/*.state}). */
  byte[] stateBytes();
}
