package sylph.plugin;

/** Thrown inside plugin code when the running call is cancelled or times out. */
public class PluginCancelledException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public PluginCancelledException(String message) {
    super(message);
  }
}
