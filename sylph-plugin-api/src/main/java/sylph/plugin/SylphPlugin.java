package sylph.plugin;

import java.util.List;
import java.util.Set;

/**
 * A Sylph plugin: game-specific tools (callable by agents over HTTP / MCP / JSON-lines exactly like
 * built-in {@code sylph_*} tools) plus optional live web-console panels (HUD gauges, stats, items,
 * maps, ...).
 *
 * <p>Packaging: a plain jar dropped into {@code sylph/plugins/} (global) or
 * {@code sylph/kb/<game-slug>/plugins/} (per game) containing
 * {@code META-INF/services/sylph.plugin.SylphPlugin} that names the implementing class. Build one
 * with {@code ./sylph plugin new <id>} + {@code ./sylph plugin build <dir>} or the
 * {@code sylph_plugin(op="build")} tool.
 *
 * <p>Isolation: every jar gets its own class loader that can only see {@code sylph.plugin.*} and the
 * JDK. Plugins are TRUSTED local code (namespace isolation + crash containment, not a security
 * sandbox). All emulator interaction goes through {@link PluginContext}, so taint rules are
 * enforced exactly as for any other client: memory writes require the {@link Capabilities#WRITE}
 * capability and taint the session.
 */
public interface SylphPlugin {

  /** Unique plugin id: lowercase {@code [a-z0-9]{1,24}}. Tools are exposed as {@code plugin_<id>_<tool>}. */
  String id();

  default String version() {
    return "0.1.0";
  }

  default String description() {
    return "";
  }

  /** Requested capabilities (see {@link Capabilities}). {@code read} is always granted. */
  default Set<String> capabilities() {
    return Set.of(Capabilities.READ, Capabilities.STEP, Capabilities.STATE);
  }

  /** Called once after loading, before {@link #tools()} / {@link #panels()} are queried. */
  default void onLoad(PluginContext ctx) throws Exception {}

  /** Agent-callable tools. */
  List<PluginTool> tools();

  /** Optional live web-console panels (lean by default: only HUD panels are visible until enabled). */
  default List<PluginPanel> panels() {
    return List.of();
  }

  /** Called before the plugin's class loader is closed (unload / hot reload / shutdown). */
  default void onUnload() {}
}
