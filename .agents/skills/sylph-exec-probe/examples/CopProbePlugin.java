package sylph.plugins.copprobe;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import sylph.plugin.Capabilities;
import sylph.plugin.PluginContext;
import sylph.plugin.PluginTool;
import sylph.plugin.ProbeResult;
import sylph.plugin.ProbeSession;
import sylph.plugin.ProbeStop;
import sylph.plugin.Schema;
import sylph.plugin.SylphPlugin;

/**
 * Plugin template: survey (or verify) the next N executions of an opcode on a private probe fork.
 *
 * <p>Install: copy to {@code kb/<slug>/plugins/copprobe/src/sylph/plugins/copprobe/CopProbePlugin.java},
 * then {@code sylph_plugin {"op":"build","dir":"copprobe"}} and call
 * {@code plugin_copprobe_survey {"count":100,"from":"07_town"}}. Needs the {@code probe} capability.
 */
public final class CopProbePlugin implements SylphPlugin {
  private PluginContext ctx;

  @Override
  public String id() {
    return "copprobe";
  }

  @Override
  public Set<String> capabilities() {
    return Set.of(Capabilities.READ, Capabilities.PROBE);
  }

  @Override
  public void onLoad(PluginContext ctx) {
    this.ctx = ctx;
  }

  @Override
  public List<PluginTool> tools() {
    return List.of(PluginTool.of("survey", "Step over the next N executions of an opcode on a probe fork",
        Schema.object(
            "count", Schema.prop("integer", 50, "Handler windows to run"),
            "from", Schema.prop("string", "Saved slot to fork (default: live state)"),
            "opcode", Schema.prop("integer", 2, "Opcode byte to stop before (2 = COP)"),
            "max_frames", Schema.prop("integer", 60, "Give up when the opcode does not run within this many frames")),
        this::survey));
  }

  private Map<String, Object> survey(Map<String, Object> a) {
    int count = ((Number) a.getOrDefault("count", 50)).intValue();
    int opcode = ((Number) a.getOrDefault("opcode", 2)).intValue();
    int maxFrames = ((Number) a.getOrDefault("max_frames", 60)).intValue();
    Object from = a.get("from");
    Map<String, Map<String, Integer>> bySignature = new TreeMap<>();
    int windows = 0;
    int mismatches = 0;
    try (ProbeSession p = from == null ? ctx.openProbe() : ctx.openProbe(String.valueOf(from))) {
      p.setJournal(true, true);
      for (int i = 0; i < count; i++) {
        ProbeResult at = p.run(ProbeStop.create().atOpcode(opcode).maxFrames(maxFrames));
        if (!"opcode".equals(at.reason())) {
          break;
        }
        int sig = p.read8((at.pc24() & 0xFF0000) | ((at.pc24() + 1) & 0xFFFF));
        byte[] wramBefore = p.readWram(0, 0x20000);
        Map<String, Object> regsIn = p.cpu();
        p.clearJournal();
        ProbeResult ret = p.run(ProbeStop.create().stepOver().maxInstructions(500_000));
        Map<Integer, int[]> net = p.netWramChanges(true);
        String kind = !"returned".equals(ret.reason()) ? "budget"
            : ret.sp() == ret.entrySp() ? "continue"
            : ret.sp() == ret.entrySp() + 3 ? "yield" : "sp" + (ret.sp() - ret.entrySp());
        windows++;
        // Verification hook: run your model on (regsIn, sig, wramBefore) and compare with
        // (net, ret.cpu(), kind). Count disagreements in `mismatches`.
        bySignature.computeIfAbsent(String.format("$%02X", sig), k -> new TreeMap<>()).merge(kind, 1, Integer::sum);
        ctx.checkCancelled();
        if (!"returned".equals(ret.reason())) {
          break;
        }
      }
      return Map.of("from", p.label(), "windows", windows, "mismatches", mismatches, "by_signature", bySignature);
    }
  }
}
