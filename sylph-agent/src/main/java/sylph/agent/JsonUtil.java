package sylph.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight, zero-dependency JSON parser and serializer for Sylph CLI, MCP, and SSE payloads.
 */
public final class JsonUtil {

  private JsonUtil() {}

  public static String toJson(Object value) {
    if (value == null) {
      return "null";
    }
    if (value instanceof Boolean
        || value instanceof Byte
        || value instanceof Short
        || value instanceof Integer
        || value instanceof Long) {
      return value.toString();
    }
    if (value instanceof Double || value instanceof Float) {
      double d = ((Number) value).doubleValue();
      if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
      return String.format(java.util.Locale.ROOT, "%.4f", d)
          .replaceAll("0+$", "")
          .replaceAll("\\.$", ".0");
    }
    if (value instanceof String s) {
      return quote(s);
    }
    if (value instanceof Map<?, ?> map) {
      StringBuilder sb = new StringBuilder("{");
      boolean first = true;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        if (!first) sb.append(",");
        first = false;
        sb.append(quote(String.valueOf(entry.getKey()))).append(":").append(toJson(entry.getValue()));
      }
      sb.append("}");
      return sb.toString();
    }
    if (value instanceof Iterable<?> list) {
      StringBuilder sb = new StringBuilder("[");
      boolean first = true;
      for (Object item : list) {
        if (!first) sb.append(",");
        first = false;
        sb.append(toJson(item));
      }
      sb.append("]");
      return sb.toString();
    }
    return quote(String.valueOf(value));
  }

  public static String quote(String s) {
    if (s == null) return "null";
    StringBuilder sb = new StringBuilder("\"");
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    sb.append("\"");
    return sb.toString();
  }

  @SuppressWarnings("unchecked")
  public static Map<String, Object> parseObject(String json) {
    Parser parser = new Parser(json);
    Object parsed = parser.parseValue();
    parser.expectEnd();
    if (parsed instanceof Map<?, ?> m) {
      return (Map<String, Object>) m;
    }
    throw new IllegalArgumentException("Expected JSON object: " + json);
  }

  private static final class Parser {
    private final String src;
    private int pos = 0;

    Parser(String src) {
      this.src = src == null ? "" : src.trim();
    }

    void expectEnd() {
      skipWhitespace();
      if (pos < src.length()) {
        throw new IllegalArgumentException("Unexpected trailing JSON content at pos " + pos);
      }
    }

    Object parseValue() {
      skipWhitespace();
      if (pos >= src.length()) {
        throw new IllegalArgumentException("Unexpected end of JSON input at pos " + pos);
      }
      char c = src.charAt(pos);
      return switch (c) {
        case '{' -> parseMap();
        case '[' -> parseList();
        case '"' -> parseString();
        case 't', 'f' -> parseBoolean();
        case 'n' -> parseNull();
        default -> parseNumber();
      };
    }

    private Map<String, Object> parseMap() {
      Map<String, Object> map = new LinkedHashMap<>();
      pos++; // '{'
      skipWhitespace();
      if (pos < src.length() && src.charAt(pos) == '}') {
        pos++;
        return map;
      }
      while (pos < src.length()) {
        skipWhitespace();
        String key = parseString();
        skipWhitespace();
        if (pos >= src.length() || src.charAt(pos) != ':') {
          throw new IllegalArgumentException("Expected ':' after key '" + key + "' at pos " + pos);
        }
        pos++;
        Object val = parseValue();
        map.put(key, val);
        skipWhitespace();
        if (pos < src.length() && src.charAt(pos) == ',') {
          pos++;
        } else if (pos < src.length() && src.charAt(pos) == '}') {
          pos++;
          return map;
        } else {
          throw new IllegalArgumentException("Expected ',' or '}' at pos " + pos);
        }
      }
      throw new IllegalArgumentException("Unterminated JSON object");
    }

    private List<Object> parseList() {
      List<Object> list = new ArrayList<>();
      pos++; // '['
      skipWhitespace();
      if (pos < src.length() && src.charAt(pos) == ']') {
        pos++;
        return list;
      }
      while (pos < src.length()) {
        list.add(parseValue());
        skipWhitespace();
        if (pos < src.length() && src.charAt(pos) == ',') {
          pos++;
        } else if (pos < src.length() && src.charAt(pos) == ']') {
          pos++;
          return list;
        } else {
          throw new IllegalArgumentException("Expected ',' or ']' at pos " + pos);
        }
      }
      throw new IllegalArgumentException("Unterminated JSON array");
    }

    private String parseString() {
      if (pos >= src.length() || src.charAt(pos) != '"') {
        throw new IllegalArgumentException("Expected '\"' at pos " + pos);
      }
      pos++;
      StringBuilder sb = new StringBuilder();
      while (pos < src.length()) {
        char c = src.charAt(pos++);
        if (c == '"') {
          return sb.toString();
        }
        if (c == '\\') {
          if (pos >= src.length()) {
            throw new IllegalArgumentException("Unterminated string escape at pos " + pos);
          }
          char esc = src.charAt(pos++);
          switch (esc) {
            case '"' -> sb.append('"');
            case '\\' -> sb.append('\\');
            case '/' -> sb.append('/');
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'u' -> {
              if (pos + 4 > src.length()) {
                throw new IllegalArgumentException("Incomplete \\u escape at pos " + pos);
              }
              String hex = src.substring(pos, pos + 4);
              pos += 4;
              try {
                sb.append((char) Integer.parseInt(hex, 16));
              } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid \\u escape: " + hex);
              }
            }
            default -> sb.append(esc);
          }
        } else {
          sb.append(c);
        }
      }
      throw new IllegalArgumentException("Unterminated JSON string");
    }

    private Boolean parseBoolean() {
      if (src.startsWith("true", pos)) {
        pos += 4;
        return Boolean.TRUE;
      }
      if (src.startsWith("false", pos)) {
        pos += 5;
        return Boolean.FALSE;
      }
      throw new IllegalArgumentException("Invalid boolean literal at pos " + pos);
    }

    private Object parseNull() {
      if (src.startsWith("null", pos)) {
        pos += 4;
        return null;
      }
      throw new IllegalArgumentException("Invalid null literal at pos " + pos);
    }

    private Number parseNumber() {
      int start = pos;
      while (pos < src.length() && "-+0123456789.eE".indexOf(src.charAt(pos)) >= 0) {
        pos++;
      }
      String numStr = src.substring(start, pos);
      if (numStr.isEmpty()) {
        throw new IllegalArgumentException("Unexpected character '" + src.charAt(pos) + "' at pos " + pos);
      }
      try {
        if (numStr.contains(".") || numStr.contains("e") || numStr.contains("E")) {
          return Double.parseDouble(numStr);
        }
        long l = Long.parseLong(numStr);
        if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
          return (int) l;
        }
        return l;
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("Invalid JSON number '" + numStr + "' at pos " + start);
      }
    }

    private void skipWhitespace() {
      while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
        pos++;
      }
    }
  }
}
