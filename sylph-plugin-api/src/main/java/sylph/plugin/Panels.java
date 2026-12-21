package sylph.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Builders for web-console panel payloads. A panel renders to {@code {"sections":[...]}} where each
 * section is one of the generic widget types below — plugins never ship HTML or JavaScript.
 *
 * <pre>{@code
 * return Panels.panel(
 *     Panels.bars(Panels.bar("HP", hp, maxHp, "green"), Panels.bar("MP", mp, maxMp, "blue")),
 *     Panels.kv("Level", lvl, "Gold", gold),
 *     Panels.table(List.of("Item", "Qty"), rows));
 * }</pre>
 */
public final class Panels {
  private Panels() {}

  /** Panel payload from sections. */
  public static Map<String, Object> panel(Object... sections) {
    Objects.requireNonNull(sections, "sections");
    List<Object> list = new ArrayList<>(sections.length);
    for (Object s : sections) {
      if (s != null) {
        list.add(s);
      }
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("sections", Collections.unmodifiableList(list));
    return Collections.unmodifiableMap(m);
  }

  /** Panel payload with a subtitle (shown next to the title). */
  public static Map<String, Object> panelWithSubtitle(String subtitle, Object... sections) {
    Map<String, Object> base = panel(sections);
    Map<String, Object> m = new LinkedHashMap<>(base);
    if (subtitle != null) {
      m.put("subtitle", subtitle);
    }
    return Collections.unmodifiableMap(m);
  }

  /** One gauge. {@code color}: green | blue | red | amber | cyan | teal | purple | gray | lime | orange or a CSS color. */
  public static Map<String, Object> bar(String label, long value, long max, String color) {
    Objects.requireNonNull(label, "label");
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("label", label);
    m.put("value", value);
    m.put("max", Math.max(1, max));
    m.put("color", color == null ? "green" : color);
    return Collections.unmodifiableMap(m);
  }

  /** Gauge group (HP / MP / EXP-to-next ...). */
  @SafeVarargs
  @SuppressWarnings("varargs")
  public static Map<String, Object> bars(Map<String, Object>... bars) {
    Objects.requireNonNull(bars, "bars");
    return bars(java.util.Arrays.asList(bars));
  }

  /** Gauge group from a list of bar maps. */
  public static Map<String, Object> bars(List<Map<String, Object>> bars) {
    Objects.requireNonNull(bars, "bars");
    return mapSection("bars", bars);
  }

  /** Key/value grid from alternating key, value arguments. */
  public static Map<String, Object> kv(Object... keyValuePairs) {
    Objects.requireNonNull(keyValuePairs, "keyValuePairs");
    if ((keyValuePairs.length & 1) != 0) {
      throw new IllegalArgumentException("Panels.kv requires an even number of arguments (key, value pairs)");
    }
    List<List<Object>> items = new ArrayList<>(keyValuePairs.length / 2);
    for (int i = 0; i < keyValuePairs.length; i += 2) {
      items.add(List.of(String.valueOf(keyValuePairs[i]), String.valueOf(keyValuePairs[i + 1])));
    }
    return section("kv", "items", Collections.unmodifiableList(items));
  }

  /** Key/value grid from an ordered map. */
  public static Map<String, Object> kv(Map<String, ?> values) {
    Objects.requireNonNull(values, "values");
    List<List<Object>> items = new ArrayList<>(values.size());
    for (Map.Entry<String, ?> e : values.entrySet()) {
      items.add(List.of(String.valueOf(e.getKey()), String.valueOf(e.getValue())));
    }
    return section("kv", "items", Collections.unmodifiableList(items));
  }

  /** Table with headers and rows (cells are stringified). */
  public static Map<String, Object> table(List<String> headers, List<? extends List<?>> rows) {
    Objects.requireNonNull(headers, "headers");
    Objects.requireNonNull(rows, "rows");
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "table");
    m.put("headers", List.copyOf(headers));
    List<List<String>> out = new ArrayList<>(rows.size());
    for (List<?> r : rows) {
      List<String> cells = new ArrayList<>(r == null ? 0 : r.size());
      if (r != null) {
        for (Object c : r) {
          cells.add(String.valueOf(c));
        }
      }
      out.add(Collections.unmodifiableList(cells));
    }
    m.put("rows", Collections.unmodifiableList(out));
    return Collections.unmodifiableMap(m);
  }

  /** Small colored chips (status effects, flags, quest items ...). */
  public static Map<String, Object> badges(Object... textColorPairs) {
    Objects.requireNonNull(textColorPairs, "textColorPairs");
    if ((textColorPairs.length & 1) != 0) {
      throw new IllegalArgumentException("Panels.badges requires an even number of arguments (text, color pairs)");
    }
    List<Map<String, Object>> items = new ArrayList<>(textColorPairs.length / 2);
    for (int i = 0; i < textColorPairs.length; i += 2) {
      Map<String, Object> b = new LinkedHashMap<>();
      b.put("text", String.valueOf(textColorPairs[i]));
      b.put("color", textColorPairs[i + 1] == null ? "gray" : String.valueOf(textColorPairs[i + 1]));
      items.add(Collections.unmodifiableMap(b));
    }
    return section("badges", "items", Collections.unmodifiableList(items));
  }

  /** Free text (monospace when {@code mono}). */
  public static Map<String, Object> text(String text, boolean mono) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "text");
    m.put("text", text == null ? "" : text);
    m.put("mono", mono);
    return Collections.unmodifiableMap(m);
  }

  public static Map<String, Object> text(String text) {
    return text(text, false);
  }

  /**
   * Image (e.g. a world map) from a base64 PNG — see {@link PluginContext#encodePng}. Optional
   * {@code markers}: list of {@code {x, y, label, color}} in image pixel coordinates.
   */
  public static Map<String, Object> image(String pngBase64, int width, int height, String caption,
      List<Map<String, Object>> markers) {
    Objects.requireNonNull(pngBase64, "pngBase64");
    if (width <= 0 || height <= 0) {
      throw new IllegalArgumentException("Image dimensions must be positive: " + width + "x" + height);
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", "image");
    m.put("png_base64", pngBase64);
    m.put("width", width);
    m.put("height", height);
    if (caption != null) {
      m.put("caption", caption);
    }
    if (markers != null && !markers.isEmpty()) {
      List<Map<String, Object>> copy = new ArrayList<>(markers.size());
      for (Map<String, Object> mk : markers) {
        if (mk != null) {
          copy.add(Collections.unmodifiableMap(new LinkedHashMap<>(mk)));
        }
      }
      m.put("markers", Collections.unmodifiableList(copy));
    }
    return Collections.unmodifiableMap(m);
  }

  public static Map<String, Object> marker(int x, int y, String label, String color) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("x", x);
    m.put("y", y);
    m.put("label", label == null ? "" : label);
    m.put("color", color == null ? "red" : color);
    return Collections.unmodifiableMap(m);
  }

  /** Buttons that invoke tools (usually this plugin's own tools) through {@code /api/tool}. */
  @SafeVarargs
  @SuppressWarnings("varargs")
  public static Map<String, Object> actions(Map<String, Object>... actions) {
    Objects.requireNonNull(actions, "actions");
    return actions(java.util.Arrays.asList(actions));
  }

  /** Action buttons from a list of action maps. */
  public static Map<String, Object> actions(List<Map<String, Object>> actions) {
    Objects.requireNonNull(actions, "actions");
    return mapSection("actions", actions);
  }

  public static Map<String, Object> action(String label, String tool, Map<String, Object> args) {
    Objects.requireNonNull(label, "label");
    Objects.requireNonNull(tool, "tool");
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("label", label);
    m.put("tool", tool);
    m.put("args", args == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(args)));
    return Collections.unmodifiableMap(m);
  }

  private static Map<String, Object> mapSection(String type, List<Map<String, Object>> raw) {
    List<Map<String, Object>> items = new ArrayList<>(raw.size());
    for (Map<String, Object> entry : raw) {
      if (entry != null) {
        items.add(Collections.unmodifiableMap(new LinkedHashMap<>(entry)));
      }
    }
    return section(type, "items", Collections.unmodifiableList(items));
  }

  private static Map<String, Object> section(String type, String key, Object value) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", type);
    m.put(key, value);
    return Collections.unmodifiableMap(m);
  }
}
