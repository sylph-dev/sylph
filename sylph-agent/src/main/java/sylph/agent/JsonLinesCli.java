package sylph.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Interactive JSON-Lines CLI (`sylph cli <rom>`) and unified tool dispatcher
 * for the Sylph tools (`docs/07-sylph-io.md`).
 */
public final class JsonLinesCli {

  private JsonLinesCli() {}

  /** Parsed top-level {@code region} target and cleaned tool argument map. */
  public record ParsedRegionCall(String regionId, Map<String, Object> args, boolean regionExplicit) {}

  /**
   * Extracts an optional top-level {@code region} target from a JSON-Lines / HTTP {@code /api/tool}
   * request object while preserving the memory-space {@code region} argument of tools like
   * {@code sylph_read}, {@code sylph_probe}, and {@code sylph_poke}.
   */
  @SuppressWarnings("unchecked")
  public static ParsedRegionCall extractRegionCall(
      Map<String, Object> req, String toolName, RegionRegistry registry) {
    boolean hasArgsMap = req.containsKey("args") && req.get("args") instanceof Map<?, ?>;
    if (hasArgsMap) {
      Map<String, Object> args = (Map<String, Object>) req.get("args");
      Object rawRegion = req.get("region");
      if (rawRegion != null) {
        return new ParsedRegionCall(String.valueOf(rawRegion), args, true);
      }
      return new ParsedRegionCall(null, args, false);
    }
    return extractRegionFromFlatArgs(req, toolName, registry);
  }

  /**
   * Extracts and strips an optional {@code region} key from a flat argument map (inline CLI calls
   * or MCP {@code tools/call} {@code arguments}), leaving memory-space {@code region} intact for
   * memory tools.
   */
  public static ParsedRegionCall extractRegionFromFlatArgs(
      Map<String, Object> flatArgs, String toolName, RegionRegistry registry) {
    if (flatArgs == null || !flatArgs.containsKey("region") || flatArgs.get("region") == null) {
      return new ParsedRegionCall(null, flatArgs == null ? Map.of() : flatArgs, false);
    }
    String candidate = String.valueOf(flatArgs.get("region"));
    if (RegionRegistry.isMemorySpaceRegionTool(toolName)) {
      if (RegionRegistry.isMemorySpaceName(candidate)) {
        return new ParsedRegionCall(null, flatArgs, false);
      }
      if (registry == null || !registry.isMultiRegion() || !registry.hasNormalized(candidate)) {
        return new ParsedRegionCall(null, flatArgs, false);
      }
    }
    Map<String, Object> cleaned = new LinkedHashMap<>(flatArgs);
    cleaned.remove("region");
    return new ParsedRegionCall(candidate, cleaned, true);
  }

  public static void runInteractiveLoop(AgentSession session) throws IOException {
    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);

    String line;
    while ((line = reader.readLine()) != null) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) continue;
      if ("quit".equalsIgnoreCase(trimmed) || "exit".equalsIgnoreCase(trimmed)) {
        break;
      }
      String responseJson = handleJsonLine(session, trimmed);
      out.println(responseJson);
    }
  }

  public static void runInteractiveLoop(RegionRegistry registry) throws IOException {
    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);

    String line;
    while ((line = reader.readLine()) != null) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) continue;
      if ("quit".equalsIgnoreCase(trimmed) || "exit".equalsIgnoreCase(trimmed)) {
        break;
      }
      String responseJson = handleJsonLine(registry, trimmed);
      out.println(responseJson);
    }
  }

  public static String handleJsonLine(AgentSession session, String jsonLine) {
    Map<String, Object> response = new LinkedHashMap<>();
    boolean hasId = false;
    Object reqId = null;
    try {
      Map<String, Object> req = JsonUtil.parseObject(jsonLine);
      if (req.containsKey("id")) {
        hasId = true;
        reqId = req.get("id");
      }
      String tool = String.valueOf(req.getOrDefault("tool", req.getOrDefault("cmd", "sylph_observe")));
      ParsedRegionCall parsed = extractRegionCall(req, tool, null);
      if (parsed.regionExplicit()) {
        RegionRegistry.single(session).require(parsed.regionId());
      }
      session.clearCancel();
      Map<String, Object> result = dispatchTool(session, tool, parsed.args());
      if (hasId) {
        response.put("id", reqId);
      }
      response.put("ok", true);
      response.put("tool", tool);
      if (parsed.regionExplicit()) {
        response.put("region", RegionRegistry.DEFAULT_PRIMARY_REGION);
      }
      response.put("result", result);
    } catch (Exception e) {
      if (hasId) {
        response.put("id", reqId);
      }
      response.put("ok", false);
      response.put("error", e.getMessage());
    }
    return JsonUtil.toJson(response);
  }

  public static String handleJsonLine(RegionRegistry registry, String jsonLine) {
    Map<String, Object> response = new LinkedHashMap<>();
    boolean hasId = false;
    Object reqId = null;
    try {
      Map<String, Object> req = JsonUtil.parseObject(jsonLine);
      if (req.containsKey("id")) {
        hasId = true;
        reqId = req.get("id");
      }
      String tool = String.valueOf(req.getOrDefault("tool", req.getOrDefault("cmd", "sylph_observe")));
      ParsedRegionCall parsed = extractRegionCall(req, tool, registry);
      boolean isLockstep = RegionRegistry.isLockstepTool(tool);
      String resolvedRegion = null;
      Map<String, Object> result;
      if (isLockstep) {
        if (parsed.regionExplicit()) {
          resolvedRegion = registry.require(parsed.regionId()).id;
        }
        result = registry.dispatchLockstep(parsed.args());
      } else {
        RegionRegistry.RegionEntry target = parsed.regionExplicit()
            ? registry.require(parsed.regionId())
            : registry.primary();
        resolvedRegion = target.id;
        synchronized (target.session) {
          target.session.clearCancel();
          result = dispatchTool(target.session, tool, parsed.args());
          target.refreshFromSession(true);
        }
      }
      if (hasId) {
        response.put("id", reqId);
      }
      response.put("ok", true);
      response.put("tool", tool);
      if ((parsed.regionExplicit() || (registry.isMultiRegion() && !isLockstep))
          && resolvedRegion != null) {
        response.put("region", resolvedRegion);
      }
      response.put("result", result);
    } catch (Exception e) {
      if (hasId) {
        response.put("id", reqId);
      }
      response.put("ok", false);
      response.put("error", e.getMessage());
    }
    return JsonUtil.toJson(response);
  }

  public static Map<String, Object> dispatchTool(
      RegionRegistry registry,
      String regionId,
      String toolName,
      Map<String, Object> args) throws IOException {
    if (RegionRegistry.isLockstepTool(toolName)) {
      if (regionId != null) {
        registry.require(regionId);
      }
      return registry.dispatchLockstep(args);
    }
    RegionRegistry.RegionEntry target =
        regionId != null ? registry.require(regionId) : registry.primary();
    synchronized (target.session) {
      target.session.clearCancel();
      Map<String, Object> res = dispatchTool(target.session, toolName, args);
      target.refreshFromSession(true);
      return res;
    }
  }

  public static Map<String, Object> dispatchTool(
      AgentSession session,
      String toolName,
      Map<String, Object> args) throws IOException {
    if (toolName == null || toolName.isBlank()) {
      throw new IllegalArgumentException("Tool name cannot be empty. Call sylph_help for all available tools.");
    }
    Map<String, Object> safeArgs = args == null ? Map.of() : args;
    PluginManager pm = session.pluginsIfPresent();
    if (pm != null && pm.isPluginTool(toolName)) {
      return pm.invoke(toolName, safeArgs);
    }
    String norm = toolName.toLowerCase();
    if (!norm.startsWith("sylph_")) {
      norm = "sylph_" + norm;
    }

    return switch (norm) {
      case "sylph_help", "sylph_docs", "sylph_schema" -> helpWithPlugins(session, safeArgs);
      case "sylph_plugin", "sylph_plugins" -> {
        try {
          yield session.plugins().op(safeArgs);
        } catch (IOException | RuntimeException e) {
          throw e;
        } catch (Exception e) {
          throw new IllegalStateException(e.getMessage(), e);
        }
      }
      case "sylph_mode" -> {
        String m = String.valueOf(safeArgs.getOrDefault("mode", "play"));
        session.setMode(m);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("mode", session.mode());
        res.put("tainted", session.isTainted());
        yield res;
      }
      case "sylph_step" -> {
        if (safeArgs.get("candidates") instanceof List<?> candList) {
          yield dispatchSim(session, safeArgs, candList);
        }
        if (safeArgs.get("branches") instanceof List<?> branchList) {
          yield dispatchSim(session, safeArgs, branchList);
        }
        int frames = parseIntArg(safeArgs.get("frames"), 1);
        String timeline = safeArgs.containsKey("timeline")
            ? (safeArgs.get("timeline") == null ? null : String.valueOf(safeArgs.get("timeline")))
            : (safeArgs.containsKey("script") && safeArgs.get("script") != null
                ? String.valueOf(safeArgs.get("script"))
                : null);
        String obs = safeArgs.containsKey("observe") && safeArgs.get("observe") != null
            ? String.valueOf(safeArgs.get("observe"))
            : "compact";
        boolean scr = Boolean.TRUE.equals(safeArgs.get("screenshot"));
        int paceMs = parseIntArg(safeArgs.get("pace_ms"), 0);
        int repeat = parseIntArg(safeArgs.get("repeat"), 1);
        String until = safeArgs.containsKey("until") && safeArgs.get("until") != null
            ? String.valueOf(safeArgs.get("until"))
            : (safeArgs.containsKey("condition") && safeArgs.get("condition") != null
                ? String.valueOf(safeArgs.get("condition"))
                : null);
        if (Boolean.TRUE.equals(safeArgs.get("dry_run")) && timeline != null) {
          String effTl = repeat > 1 ? "(" + timeline + ")*" + repeat : timeline;
          yield session.simulate(List.of(effTl), until, null, false, 0);
        }
        StepSampler sampler = StepSampler.fromArgs(safeArgs);
        yield session.step(frames, timeline, obs, scr, paceMs, until, repeat, sampler);
      }
      case "sylph_sim", "sylph_simulate" -> {
        List<?> candList = safeArgs.get("candidates") instanceof List<?> l
            ? l
            : (safeArgs.get("branches") instanceof List<?> bl ? bl : List.of());
        yield dispatchSim(session, safeArgs, candList);
      }
      case "sylph_run_until" -> {
        Object untilArg = safeArgs.containsKey("until") ? safeArgs.get("until") : safeArgs.get("condition");
        String until = untilArg == null ? null : String.valueOf(untilArg);
        int maxFrames = parseIntArg(safeArgs.get("max_frames"), 600);
        String timeline = safeArgs.containsKey("timeline") && safeArgs.get("timeline") != null
            ? String.valueOf(safeArgs.get("timeline"))
            : (safeArgs.containsKey("script") && safeArgs.get("script") != null
                ? String.valueOf(safeArgs.get("script"))
                : null);
        String obs = safeArgs.containsKey("observe") && safeArgs.get("observe") != null
            ? String.valueOf(safeArgs.get("observe"))
            : "compact";
        yield session.runUntil(until, maxFrames, timeline, obs);
      }
      case "sylph_observe" -> {
        String detail = safeArgs.containsKey("detail") && safeArgs.get("detail") != null
            ? String.valueOf(safeArgs.get("detail"))
            : "compact";
        yield session.observe(detail);
      }
      case "sylph_assets" -> session.assets();
      case "sylph_perf", "sylph_turbo", "sylph_speed" -> session.perfOp(safeArgs);
      case "sylph_oam" -> {
        boolean visibleOnly = !Boolean.FALSE.equals(safeArgs.get("visible_only"));
        yield session.oam(visibleOnly);
      }
      case "sylph_map" -> session.map(safeArgs);
      case "sylph_text", "sylph_script", "sylph_strings" -> session.textOp(safeArgs);
      case "sylph_plan", "sylph_reach" -> session.plan(safeArgs);
      case "sylph_decompile", "sylph_decomp" -> session.decompile(safeArgs);
      case "sylph_structs", "sylph_arrays" -> session.structs(safeArgs);
      case "sylph_extract", "sylph_export_assets" -> session.extractAssets(safeArgs);
      case "sylph_export_java", "sylph_java_export" -> session.exportJavaEngine(safeArgs);
      case "sylph_poke", "sylph_freeze" -> session.pokeOrFreeze(safeArgs);
      case "sylph_mem" -> {
        String op = String.valueOf(safeArgs.getOrDefault("op", "")).trim().toLowerCase();
        boolean isWrite = "write".equals(op) || "poke".equals(op) || "set".equals(op)
            || safeArgs.containsKey("value") || safeArgs.containsKey("values")
            || safeArgs.containsKey("hex") || safeArgs.containsKey("base64");
        if (isWrite) {
          yield session.pokeOrFreeze(safeArgs);
        }
        String region = safeArgs.get("space") != null
            ? String.valueOf(safeArgs.get("space"))
            : (safeArgs.get("region") != null ? String.valueOf(safeArgs.get("region")) : "wram");
        int address = "wram".equalsIgnoreCase(region) && safeArgs.get("address") != null
            ? sylph.core.SnesAddress.parseWramOffset(safeArgs.get("address"))
            : parseIntArg(safeArgs.get("address"), 0);
        int length = parseIntArg(safeArgs.get("length"), 16);
        String fmt = safeArgs.get("format") != null ? String.valueOf(safeArgs.get("format")) : "u8";
        yield session.read(region, address, length, fmt);
      }
      case "sylph_reload_rom" -> session.reloadRom(safeArgs);
      case "sylph_audio", "sylph_dsp" -> session.getAudioDspSnapshot();
      case "sylph_timetravel", "sylph_trajectory" -> session.getTimeTravelAndTrajectoryMap();
      case "sylph_inspect_point" -> {
        int x = parseIntArg(safeArgs.get("x"), 0);
        int y = parseIntArg(safeArgs.get("y"), 0);
        yield session.inspectPoint(x, y);
      }
      case "sylph_disasm", "sylph_disassemble" -> {
        Object addrObj = safeArgs.getOrDefault("address", safeArgs.get("pc"));
        String addrStr = addrObj != null ? String.valueOf(addrObj) : null;
        int count = safeArgs.containsKey("count")
            ? parseIntArg(safeArgs.get("count"), 16)
            : (safeArgs.containsKey("lines") ? parseIntArg(safeArgs.get("lines"), 16) : 16);
        Boolean mOver = parseOptionalBool(safeArgs.containsKey("m_8bit") ? safeArgs.get("m_8bit") : safeArgs.get("m"));
        Boolean xOver = parseOptionalBool(safeArgs.containsKey("x_8bit") ? safeArgs.get("x_8bit") : safeArgs.get("x"));
        yield session.disassemble(addrStr, count, mOver, xOver);
      }
      case "sylph_xrefs", "sylph_xref" -> session.xrefs(safeArgs);
      case "sylph_functions", "sylph_funcs", "sylph_callgraph" -> session.functions(safeArgs);
      case "sylph_rom_map", "sylph_rommap" -> session.romMap(safeArgs);
      case "sylph_prescan", "sylph_static_scan" -> {
        Map<String, Object> merged = new LinkedHashMap<>(safeArgs);
        merged.put("op", "prescan");
        yield session.romMap(merged);
      }
      case "sylph_cpu" -> {
        @SuppressWarnings("unchecked")
        Map<String, Object> cpu = (Map<String, Object>) session.observe("full").get("cpu");
        yield cpu;
      }
      case "sylph_screenshot" -> {
        String op = safeArgs.get("op") != null
            ? String.valueOf(safeArgs.get("op")).trim().toLowerCase(java.util.Locale.ROOT)
            : "frame";
        if ("strip".equals(op) || "contact_sheet".equals(op) || "oam_strip".equals(op)) {
          yield ContactSheetExporter.export(session, safeArgs);
        }
        int scale = parseIntArg(safeArgs.get("scale"), 1);
        boolean grid = Boolean.TRUE.equals(safeArgs.get("grid"));
        Path outPath = safeArgs.get("path") != null ? Path.of(String.valueOf(safeArgs.get("path"))) : null;
        yield session.screenshot(scale, grid, outPath);
      }
      case "sylph_state" -> session.stateOp(safeArgs);
      case "sylph_probe", "sylph_exec" -> session.probes().op(safeArgs);
      case "sylph_read" -> {
        if (safeArgs.get("ranges") instanceof List<?> rangeList) {
          yield session.readRanges(rangeList, safeArgs);
        }
        String region = safeArgs.containsKey("region") && safeArgs.get("region") != null
            ? String.valueOf(safeArgs.get("region"))
            : "wram";
        int address = "wram".equalsIgnoreCase(region) && safeArgs.get("address") != null
            ? sylph.core.SnesAddress.parseWramOffset(safeArgs.get("address"))
            : parseIntArg(safeArgs.get("address"), 0);
        int length = parseIntArg(safeArgs.get("length"), 16);
        String format = safeArgs.containsKey("format") && safeArgs.get("format") != null
            ? String.valueOf(safeArgs.get("format"))
            : "u8";
        yield session.read(region, address, length, format);
      }
      case "sylph_diff" -> {
        String slotA = safeArgs.get("slot_a") == null ? null : String.valueOf(safeArgs.get("slot_a"));
        String slotB = safeArgs.get("slot_b") == null ? null : String.valueOf(safeArgs.get("slot_b"));
        String type = safeArgs.containsKey("type") && safeArgs.get("type") != null
            ? String.valueOf(safeArgs.get("type"))
            : "u8";
        Integer delta = safeArgs.get("expected_delta") != null
            ? parseIntArg(safeArgs.get("expected_delta"), 0)
            : null;
        yield session.diff(slotA, slotB, type, delta);
      }
      case "sylph_cmd" -> {
        String command = safeArgs.get("command") == null ? "" : String.valueOf(safeArgs.get("command"));
        yield session.cmd(command);
      }
      case "sylph_kb" -> {
        String op = String.valueOf(safeArgs.getOrDefault("op", "query"));
        yield session.kbOp(op, safeArgs);
      }
      case "sylph_lockstep", "sylph_regions" ->
          RegionRegistry.single(session).dispatchLockstep(safeArgs);
      default -> throw new IllegalArgumentException(
          "Unknown Sylph tool: '" + toolName + "'. Call sylph_help for all available tools and schemas.");
    };
  }

  /** sylph_help that also documents loaded plugin tools. */
  private static Map<String, Object> helpWithPlugins(AgentSession session, Map<String, Object> args) {
    PluginManager pm = session.pluginsIfPresent();
    Object toolQ = args == null ? null : args.get("tool");
    if (pm != null && toolQ != null) {
      Map<String, Object> ph = pm.toolHelp(String.valueOf(toolQ));
      if (ph != null) {
        return ph;
      }
    }
    Map<String, Object> base = ToolCatalog.helpPayload(args);
    if (pm != null && pm.hasPlugins() && (args == null || (args.get("tool") == null && args.get("topic") == null))) {
      Map<String, Object> out = new LinkedHashMap<>(base);
      List<Map<String, Object>> defs = pm.mcpToolDefinitions();
      List<Map<String, Object>> brief = new ArrayList<>();
      for (Map<String, Object> d : defs) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("name", d.get("name"));
        b.put("summary", d.get("description"));
        brief.add(b);
      }
      out.put("plugin_tools", brief);
      return out;
    }
    return base;
  }

  private static Map<String, Object> dispatchSim(
      AgentSession session,
      Map<String, Object> args,
      List<?> candList) {
    if (SimEngine.wantsV2(args)) {
      return session.simulateV2(args);
    }
    List<String> candidates = new ArrayList<>(candList.size());
    for (Object o : candList) {
      candidates.add(String.valueOf(o));
    }
    String until = args.containsKey("until")
        ? String.valueOf(args.get("until"))
        : (args.containsKey("condition") ? String.valueOf(args.get("condition")) : null);
    Integer commitIdx = args.containsKey("commit_index") && args.get("commit_index") != null
        ? parseIntArg(args.get("commit_index"), 0)
        : null;
    boolean autoCommit = Boolean.TRUE.equals(args.get("auto_commit"));
    int paceMs = parseIntArg(args.get("pace_ms"), 0);
    return session.simulate(candidates, until, commitIdx, autoCommit, paceMs);
  }

  private static Boolean parseOptionalBool(Object val) {
    if (val == null) return null;
    if (val instanceof Boolean b) return b;
    String s = String.valueOf(val).trim().toLowerCase(java.util.Locale.ROOT);
    if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return Boolean.TRUE;
    if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return Boolean.FALSE;
    throw new IllegalArgumentException("Expected boolean value, got: '" + val + "'");
  }

  private static int parseIntArg(Object val, int def) {
    if (val == null) return def;
    if (val instanceof Number n) return n.intValue();
    String s = String.valueOf(val).trim();
    if (s.isEmpty()) return def;
    if (s.toLowerCase().startsWith("wram:")) {
      return sylph.core.SnesAddress.parseWramOffset(s);
    }
    if (s.toLowerCase().startsWith("rom:") || s.contains(":")) {
      return sylph.core.SnesAddress.parseCpu24(s, 0);
    }
    try {
      if (s.toLowerCase().startsWith("0x")) return Integer.parseUnsignedInt(s.substring(2), 16);
      if (s.startsWith("$")) return Integer.parseUnsignedInt(s.substring(1), 16);
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Expected integer argument, got: '" + val + "'");
    }
  }
}
