package sylph.plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One evaluated {@code sylph_sim} branch (see {@link SimResult#branches()}).
 *
 * @param index 0-based index in the expanded candidate list
 * @param timeline rendered input timeline string evaluated for this branch
 * @param framesRun number of frames emulated (candidate timeline + {@code then})
 * @param matched true when the {@code until} condition fired
 * @param aborted true when the {@code abort_if} condition fired
 * @param accepted true when the branch passed acceptance checks
 * @param score optional score value when {@code score} or {@code scoreBy} was supplied
 * @param stateHash 64-bit deterministic state hash hex of the branch end state
 * @param sameAs earliest branch index sharing the exact same end state hash, or null
 * @param handle retained handle ID when {@code keep_handles} was set, or null
 * @param probes immutable map of probe results evaluated for this branch
 */
public record SimBranch(
    int index,
    String timeline,
    int framesRun,
    boolean matched,
    boolean aborted,
    boolean accepted,
    Double score,
    String stateHash,
    Integer sameAs,
    String handle,
    Map<String, Object> probes) {

  public SimBranch {
    probes = probes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(probes));
  }

  /** True when a probe with {@code name} was captured on this branch. */
  public boolean hasProbe(String name) {
    return name != null && probes.containsKey(name);
  }

  /** Numeric probe value (numbers, {@code "label (n)"} enum strings, or the first byte of a raw read). */
  public long probe(String name) {
    Object v = name == null ? null : probes.get(name);
    if (v == null) {
      throw new IllegalArgumentException("unknown probe '" + name + "' on branch " + index);
    }
    return SimResult.toLong(v);
  }
}
