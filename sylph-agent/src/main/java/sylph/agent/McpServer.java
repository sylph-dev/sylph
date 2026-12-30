package sylph.agent;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stdio MCP (Model Context Protocol) JSON-RPC 2.0 Server (`sylph mcp <rom>`).
 * Exposes all self-documented Sylph LLM tools with complete JSON Schema `inputSchema`
 * definitions powered by {@link ToolCatalog}.
 */
public final class McpServer {

  private McpServer() {}

  public static void runStdioLoop(AgentSession session) throws IOException {
    runStdioLoop(RegionRegistry.single(session));
  }

  public static void runStdioLoop(RegionRegistry registry) throws IOException {
    BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);

    String line;
    while ((line = reader.readLine()) != null) {
      String trimmed = line.trim();
      if (trimmed.isEmpty()) continue;
      String reply = handleJsonRpcLine(registry, trimmed);
      if (reply != null) {
        out.println(reply);
      }
    }
  }

  public static String handleJsonRpcLine(AgentSession session, String jsonLine) {
    return handleJsonRpcLine(RegionRegistry.single(session), jsonLine);
  }

  @SuppressWarnings("unchecked")
  public static String handleJsonRpcLine(RegionRegistry registry, String jsonLine) {
    Map<String, Object> resp = new LinkedHashMap<>();
    resp.put("jsonrpc", "2.0");
    resp.put("id", null);

    try {
      Map<String, Object> req = JsonUtil.parseObject(jsonLine);
      Object id = req.get("id");
      resp.put("id", id);
      String method = req.get("method") == null ? "" : String.valueOf(req.get("method"));
      Map<String, Object> params = req.get("params") instanceof Map<?, ?> m
          ? (Map<String, Object>) m
          : Map.of();

      if (id == null && method.startsWith("notifications/")) {
        return null;
      }

      switch (method) {
        case "initialize" -> {
          Map<String, Object> res = new LinkedHashMap<>();
          res.put("protocolVersion", "2024-11-05");
          res.put("capabilities", Map.of("tools", Map.of()));
          res.put("serverInfo", Map.of("name", "sylph-mcp", "version", sylph.core.SylphVersion.current()));
          resp.put("result", res);
        }
        case "tools/list" -> {
          resp.put("result", Map.of("tools", toolDefinitions(registry)));
        }
        case "tools/call" -> {
          Object rawName = params.get("name");
          if (rawName == null || String.valueOf(rawName).isBlank()) {
            throw new IllegalArgumentException("tools/call requires non-empty params.name");
          }
          String toolName = String.valueOf(rawName).trim();
          Map<String, Object> rawArgs = params.get("arguments") instanceof Map<?, ?> a
              ? (Map<String, Object>) a
              : Map.of();
          String targetRegion;
          Map<String, Object> args;
          if (params.containsKey("region") && params.get("region") != null) {
            targetRegion = String.valueOf(params.get("region"));
            if (!RegionRegistry.isMemorySpaceRegionTool(toolName)
                && rawArgs.containsKey("region")) {
              Map<String, Object> cleaned = new LinkedHashMap<>(rawArgs);
              cleaned.remove("region");
              args = cleaned;
            } else {
              args = rawArgs;
            }
          } else {
            JsonLinesCli.ParsedRegionCall parsed =
                JsonLinesCli.extractRegionFromFlatArgs(rawArgs, toolName, registry);
            targetRegion = parsed.regionExplicit() ? parsed.regionId() : null;
            args = parsed.args();
          }
          Map<String, Object> toolResult =
              JsonLinesCli.dispatchTool(registry, targetRegion, toolName, args);
          Map<String, Object> contentItem = new LinkedHashMap<>();
          contentItem.put("type", "text");
          contentItem.put("text", JsonUtil.toJson(toolResult));
          resp.put("result", Map.of("content", List.of(contentItem), "structuredContent", toolResult));
        }
        default -> {
          if (method.isBlank()) {
            throw new IllegalArgumentException("Missing JSON-RPC 'method'");
          }
          // Direct tool call convenience fallback
          JsonLinesCli.ParsedRegionCall parsed =
              JsonLinesCli.extractRegionFromFlatArgs(params, method, registry);
          String targetRegion = parsed.regionExplicit() ? parsed.regionId() : null;
          Map<String, Object> toolResult =
              JsonLinesCli.dispatchTool(registry, targetRegion, method, parsed.args());
          resp.put("result", toolResult);
        }
      }
    } catch (Exception e) {
      Map<String, Object> err = new LinkedHashMap<>();
      err.put("code", -32000);
      err.put("message", e.getMessage());
      resp.put("error", err);
    }

    return JsonUtil.toJson(resp);
  }

  public static List<Map<String, Object>> toolDefinitions(AgentSession session) {
    List<Map<String, Object>> all = new java.util.ArrayList<>(toolDefinitions());
    PluginManager pm = session == null ? null : session.pluginsIfPresent();
    if (pm != null) {
      all.addAll(pm.mcpToolDefinitions());
    }
    return all;
  }

  public static List<Map<String, Object>> toolDefinitions(RegionRegistry registry) {
    if (registry == null) {
      return toolDefinitions();
    }
    Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
    for (Map<String, Object> def : toolDefinitions()) {
      byName.put(String.valueOf(def.get("name")), def);
    }
    for (RegionRegistry.RegionEntry entry : registry.entries()) {
      PluginManager pm = entry.session.pluginsIfPresent();
      if (pm != null) {
        for (Map<String, Object> def : pm.mcpToolDefinitions()) {
          byName.putIfAbsent(String.valueOf(def.get("name")), def);
        }
      }
    }
    return new java.util.ArrayList<>(byName.values());
  }

  public static List<Map<String, Object>> toolDefinitions() {
    return ToolCatalog.mcpToolDefinitions();
  }
}
