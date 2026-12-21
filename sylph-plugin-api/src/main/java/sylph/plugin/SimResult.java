package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable result of {@link PluginContext#simulate}. {@link #raw()} is the full JSON-shaped map
 * that the {@code sylph_sim} tool returns (handy for logging or returning from a plugin tool).
 *
 * @param branches evaluated branches (respecting {@code top} / auto-report truncation)
 * @param evaluated number of branches run
 * @param acceptedCount count of accepted branches
 * @param bestIndex selected best branch index under the scoring/acceptance policy, or null
 * @param committedIndex committed branch index, or null when nothing was committed
 * @param commitVerified true when live session state hash after commit matched the branch hash
 * @param frame live emulator frame after {@code simulate} returns
 * @param raw full JSON-shaped response map returned by {@code sylph_sim}
 */
public record SimResult(
    List<SimBranch> branches,
    int evaluated,
    int acceptedCount,
    Integer bestIndex,
    Integer committedIndex,
    boolean commitVerified,
    int frame,
    Map<String, Object> raw) {

  public SimResult {
    branches = branches == null ? List.of() : List.copyOf(branches);
    raw = raw == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(raw));
  }

  /** The committed branch, or null when nothing was committed. */
  public SimBranch committed() {
    return committedIndex == null ? null : byIndex(committedIndex);
  }

  /** The selected best branch (whether or not it was committed), or null. */
  public SimBranch best() {
    return bestIndex == null ? null : byIndex(bestIndex);
  }

  /** Branch by candidate index, or null when it was skipped/filtered. */
  public SimBranch byIndex(int index) {
    for (SimBranch b : branches) {
      if (b.index() == index) {
        return b;
      }
    }
    return null;
  }

  static long toLong(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Number n) {
      return n.longValue();
    }
    String s = String.valueOf(v).trim();
    int open = s.lastIndexOf('(');
    if (open >= 0 && s.endsWith(")")) {
      s = s.substring(open + 1, s.length() - 1).trim();
    }
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("probe value is not numeric: " + v);
    }
  }
}
