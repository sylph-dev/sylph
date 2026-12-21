package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Tiny immutable JSON-Schema builder for {@link PluginTool#inputSchema()}. */
public final class Schema {
  private Schema() {}

  /**
   * {@code {"type":"object","properties":{...}}} from alternating name / property-spec pairs, e.g.
   * {@code Schema.object("level", Schema.prop("integer", 30, "Target level"))}.
   */
  public static Map<String, Object> object(Object... namePropPairs) {
    return object(List.of(), namePropPairs);
  }

  /**
   * {@code {"type":"object","properties":{...},"required":[...]}} from required field names and
   * alternating name / property-spec pairs.
   */
  public static Map<String, Object> object(List<String> required, Object... namePropPairs) {
    Objects.requireNonNull(namePropPairs, "namePropPairs");
    if ((namePropPairs.length & 1) != 0) {
      throw new IllegalArgumentException("Schema.object requires an even number of arguments (name, prop pairs)");
    }
    Map<String, Object> props = new LinkedHashMap<>();
    for (int i = 0; i < namePropPairs.length; i += 2) {
      String name = Objects.requireNonNull(namePropPairs[i], "property name").toString();
      Object spec = Objects.requireNonNull(namePropPairs[i + 1], "property schema for " + name);
      props.put(name, spec);
    }
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("type", "object");
    s.put("properties", Collections.unmodifiableMap(props));
    if (required != null && !required.isEmpty()) {
      s.put("required", List.copyOf(required));
    }
    return Collections.unmodifiableMap(s);
  }

  /** Builds a property schema map with {@code type} and {@code description}. */
  public static Map<String, Object> prop(String type, String description) {
    Objects.requireNonNull(type, "type");
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("type", type);
    p.put("description", description == null ? "" : description);
    return Collections.unmodifiableMap(p);
  }

  /** Builds a property schema map with {@code type}, optional {@code default}, and {@code description}. */
  public static Map<String, Object> prop(String type, Object defaultValue, String description) {
    Objects.requireNonNull(type, "type");
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("type", type);
    p.put("description", description == null ? "" : description);
    if (defaultValue != null) {
      p.put("default", defaultValue);
    }
    return Collections.unmodifiableMap(p);
  }
}
