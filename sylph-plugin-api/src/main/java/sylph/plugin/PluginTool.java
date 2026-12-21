package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * An agent-callable plugin tool. Exposed as {@code plugin_<pluginId>_<name>} (also accepted:
 * {@code <pluginId>.<name>} and {@code plugin.<pluginId>.<name>}) on every Sylph transport.
 *
 * @param name lowercase {@code [a-z0-9_]{1,40}}
 * @param summary one-line description shown in {@code sylph_help} / MCP {@code tools/list}
 * @param inputSchema immutable JSON-Schema object (build with {@link Schema#object})
 * @param handler receives the JSON arguments, returns a JSON-serializable map
 */
public record PluginTool(String name, String summary, Map<String, Object> inputSchema, Handler handler) {

  /** Tool implementation. Throw any exception to report {@code ok:false} with its message. */
  @FunctionalInterface
  public interface Handler {
    Map<String, Object> call(Map<String, Object> args) throws Exception;
  }

  public PluginTool {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(handler, "handler");
    if (!name.matches("[a-z0-9_]{1,40}")) {
      throw new IllegalArgumentException("Plugin tool name must match [a-z0-9_]{1,40}: " + name);
    }
    summary = summary == null ? "" : summary;
    inputSchema = inputSchema == null
        ? Schema.object()
        : Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
  }

  public static PluginTool of(String name, String summary, Handler handler) {
    return new PluginTool(name, summary, Schema.object(), handler);
  }

  public static PluginTool of(String name, String summary, Map<String, Object> inputSchema, Handler handler) {
    return new PluginTool(name, summary, inputSchema, handler);
  }
}
