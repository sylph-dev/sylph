package sylph.plugins.hello;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.plugin.Capabilities;
import sylph.plugin.Panels;
import sylph.plugin.PluginContext;
import sylph.plugin.PluginPanel;
import sylph.plugin.PluginTool;
import sylph.plugin.Schema;
import sylph.plugin.SylphPlugin;

/**
 * Minimal reference plugin. Build + hot-load into a running Sylph:
 * copy this directory into sylph/plugins/ (or kb/&lt;slug&gt;/plugins/) and call
 * {@code sylph_plugin(op="build", dir="hello")}. Tools: plugin_hello_ping, plugin_hello_wait_until.
 */
public final class HelloPlugin implements SylphPlugin {
  private PluginContext ctx;

  @Override
  public String id() {
    return "hello";
  }

  @Override
  public String version() {
    return "1.0.0";
  }

  @Override
  public String description() {
    return "Reference plugin: ping, in-process wait_until loop, a HUD panel and an opt-in symbols card";
  }

  @Override
  public Set<String> capabilities() {
    return Set.of(Capabilities.READ, Capabilities.STEP);
  }

  @Override
  public void onLoad(PluginContext ctx) {
    this.ctx = ctx;
    ctx.log("hello plugin loaded for " + ctx.romTitle());
  }

  @Override
  public List<PluginTool> tools() {
    return List.of(
        PluginTool.of("ping", "Returns frame, ROM title, game slug and taint flag",
            args -> {
              Map<String, Object> m = new LinkedHashMap<>();
              m.put("pong", true);
              m.put("frame", ctx.frame());
              m.put("title", ctx.romTitle());
              m.put("slug", ctx.gameSlug());
              m.put("tainted", ctx.tainted());
              m.put("version", version());
              return m;
            }),
        PluginTool.of("wait_until",
            "Steps idle frames in-process (no HTTP round trips) until a Sylph condition is true",
            Schema.object(
                "condition", Schema.prop("string", "Sylph condition, e.g. 'hero.hp < 10' or 'ram8(0x7E0010) >= 3'"),
                "max_frames", Schema.prop("integer", 600, "Give up after this many frames"),
                "chunk", Schema.prop("integer", 30, "Frames per in-process sylph_step call")),
            args -> {
              String cond = String.valueOf(args.get("condition"));
              int max = ((Number) args.getOrDefault("max_frames", 600)).intValue();
              int chunk = Math.max(1, ((Number) args.getOrDefault("chunk", 30)).intValue());
              int start = ctx.frame();
              boolean matched = ctx.evaluate(cond);
              while (!matched && ctx.frame() - start < max) {
                ctx.checkCancelled();
                Map<String, Object> r = ctx.call("sylph_step",
                    Map.of("frames", Math.min(chunk, max - (ctx.frame() - start)), "until", cond));
                matched = Boolean.TRUE.equals(r.get("until_matched"));
              }
              return Map.of("matched", matched, "frames", ctx.frame() - start);
            }));
  }

  @Override
  public List<PluginPanel> panels() {
    return List.of(
        PluginPanel.hud("status", "Hello", () -> Panels.panel(
            Panels.kv("Frame", ctx.frame(), "Tainted", ctx.tainted()))),
        PluginPanel.card("symbols", "KB symbols", () -> {
          List<List<Object>> rows = new ArrayList<>();
          ctx.symbols().forEach((k, v) -> rows.add(List.of(k, v)));
          return Panels.panel(Panels.table(List.of("Symbol", "Value"), rows));
        }));
  }
}
