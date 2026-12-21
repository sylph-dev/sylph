package sylph.plugin;

import java.nio.file.Path;
import java.util.Map;

/**
 * The plugin's handle on the running Sylph session. Everything a plugin does to the emulator goes
 * through here, so play-mode/taint rules and capability checks are enforced by the core.
 */
public interface PluginContext {

  String pluginId();

  /** KB slug of the loaded game (e.g. {@code seventh_saga}). */
  String gameSlug();

  /** Internal ROM header title. */
  String romTitle();

  /** SHA-256 of the (header-stripped) ROM image. */
  String romSha256();

  /** Persistent per-plugin storage: {@code kb/<slug>/plugins/<id>/data/} (created on demand). */
  Path dataDir();

  /**
   * Invokes any Sylph tool in-process with the same semantics as HTTP / MCP (no JSON round trip),
   * e.g. {@code call("sylph_step", Map.of("timeline", "Right*16", "until", "hero.x >= 64"))}.
   * Plugin tools of other plugins can be called too ({@code plugin_<id>_<tool>}).
   *
   * @throws SecurityException if the tool needs a capability the plugin did not request, or if
   *     called from a (read-only) panel renderer with a mutating tool
   * @throws PluginCancelledException if the call was cancelled ({@code POST /api/cancel}) or timed out
   */
  Map<String, Object> call(String tool, Map<String, Object> args);

  /** Current emulator frame counter. */
  int frame();

  /** Side-effect-free 8-bit bus read (e.g. {@code read8(0x7E1DD5)}). */
  int read8(int busAddr);

  /** Side-effect-free little-endian 16-bit bus read. */
  int read16(int busAddr);

  /** Side-effect-free little-endian 24-bit bus read. */
  int read24(int busAddr);

  /** Copy of {@code length} WRAM bytes starting at WRAM offset {@code offset} (0..0x1FFFF). */
  byte[] readWram(int offset, int length);

  /** Copy of physical ROM bytes (no mirror banks) starting at linear offset {@code romOffset}. */
  byte[] readRom(int romOffset, int length);

  /** Size of the physical ROM dump in bytes. */
  int physicalRomSize();

  /** Maps a SNES bus address (e.g. {@code 0xC733C2}) to a linear physical ROM offset, or -1. */
  int romOffsetOf(int busAddr);

  /** Current values of all scalar knowledge-base symbols (name -> value). */
  Map<String, Integer> symbols();

  /** Evaluates a Sylph condition expression (same grammar as {@code until}) against live state. */
  boolean evaluate(String condition);

  /**
   * Numeric value of a Sylph expression against live state (e.g. {@code "ram16(0x7E1DD5) - 3"},
   * {@code "max(hero.hp, 1)"}).
   */
  default long value(String expr) {
    throw new UnsupportedOperationException("value() requires Sylph core 2026-11-16 or newer");
  }

  /**
   * Typed {@code sylph_sim} v2: evaluates many input branches from the live state (or a slot /
   * handle) on parallel headless workers, with probes, Java or expression accept/score selection
   * and an optional commit. Requires the {@code step} capability (plus {@code state} when using
   * {@code fromSlot}). Honors cancellation and the caller's {@code _timeout_s}.
   */
  default SimResult simulate(SimRequest request) {
    throw new UnsupportedOperationException("simulate() requires Sylph core 2026-11-16 or newer");
  }

  /**
   * Opens an instruction-level {@link ProbeSession} on a private fork of the live machine's current
   * state. Requires the {@link Capabilities#PROBE} capability; never touches or taints the live
   * session. Call from a tool handler (not a panel renderer).
   */
  default ProbeSession openProbe() {
    throw new UnsupportedOperationException("openProbe() requires Sylph core 2026-12-16 or newer");
  }

  /**
   * Opens a {@link ProbeSession} on a private machine loaded from saved slot {@code slot} (persistent
   * or {@code tmp:} slots). Requires {@link Capabilities#PROBE}.
   */
  default ProbeSession openProbe(String slot) {
    throw new UnsupportedOperationException("openProbe(slot) requires Sylph core 2026-12-16 or newer");
  }

  /** True when the session has been tainted by memory writes. */
  boolean tainted();

  /** Appends to the plugin log ({@code sylph_plugin(op="logs")}, {@code GET /api/plugins/logs}). */
  void log(String message);

  /** True if the current tool call was cancelled or exceeded its {@code _timeout_s}. */
  boolean isCancelled();

  /** Throws {@link PluginCancelledException} when {@link #isCancelled()}. Call it inside long loops. */
  void checkCancelled();

  /** Encodes 0xAARRGGBB pixels as a base64 PNG (for {@link Panels#image}). */
  String encodePng(int[] argb, int width, int height);
}
