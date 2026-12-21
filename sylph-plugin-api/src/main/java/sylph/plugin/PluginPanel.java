package sylph.plugin;

import java.util.Map;
import java.util.Objects;

/**
 * A live web-console panel contributed by a plugin.
 *
 * <p>Lean by design: the console only renders panels the user has switched on (persisted per
 * browser). {@link Slot#HUD} panels are compact gauges shown under the game screen and default to
 * visible; {@link Slot#CARD} panels (stats tables, inventories, maps, ...) default to hidden until
 * the user enables them from the "Panels" menu. Hidden panels cost nothing: they are never
 * rendered. Visible panels are rendered on the emulation thread at most every {@code refreshMs}
 * (only while the viewer samples frames) and streamed to the browser over SSE, so they stay live
 * during long-running agent steps.
 *
 * <p>Renderers must be fast and READ-ONLY: inside a render the {@link PluginContext} rejects any
 * tool that advances emulation or mutates state. Build the payload with {@link Panels}.
 *
 * @param id lowercase {@code [a-z0-9_]{1,32}}, unique within the plugin
 * @param title display title
 * @param slot HUD (compact strip) or CARD (dock card)
 * @param defaultVisible initial visibility before the user changes it
 * @param refreshMs minimum interval between renders while visible (clamped to &gt;= 200 ms)
 * @param renderer produces {@code {"sections":[...]}} (see {@link Panels#panel})
 */
public record PluginPanel(
    String id, String title, Slot slot, boolean defaultVisible, int refreshMs, Renderer renderer) {

  public enum Slot { HUD, CARD }

  @FunctionalInterface
  public interface Renderer {
    Map<String, Object> render() throws Exception;
  }

  public PluginPanel {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(renderer, "renderer");
    if (!id.matches("[a-z0-9_]{1,32}")) {
      throw new IllegalArgumentException("Panel id must match [a-z0-9_]{1,32}: " + id);
    }
    title = title == null ? id : title;
    slot = slot == null ? Slot.CARD : slot;
    refreshMs = Math.max(200, refreshMs);
  }

  /** Compact always-on gauge strip under the screen (visible by default, 500 ms refresh). */
  public static PluginPanel hud(String id, String title, Renderer renderer) {
    return new PluginPanel(id, title, Slot.HUD, true, 500, renderer);
  }

  /** Opt-in dock card (hidden until the user enables it, 1000 ms refresh). */
  public static PluginPanel card(String id, String title, Renderer renderer) {
    return new PluginPanel(id, title, Slot.CARD, false, 1000, renderer);
  }

  public PluginPanel withRefreshMs(int ms) {
    return new PluginPanel(id, title, slot, defaultVisible, ms, renderer);
  }

  public PluginPanel withDefaultVisible(boolean visible) {
    return new PluginPanel(id, title, slot, visible, refreshMs, renderer);
  }
}
