package sylph.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * Typed builder for {@link PluginContext#simulate} (the in-process form of {@code sylph_sim} v2).
 *
 * <pre>{@code
 * SimResult r = ctx.simulate(SimRequest.candidates(List.of("-*0 A", "-*4 A", "-*8 A"))
 *     .until("sys.battle_mode == 2").maxFrames(900).then("-*30")
 *     .probe("e1", "ram8(0x7E1E81)")
 *     .acceptIf(b -> b.probe("e1") == 12)
 *     .commit("first_accepted").commitMode("load"));
 * }</pre>
 *
 * <p>Expression options (until, accept, score, probes) use the Sylph expression grammar; Java
 * callbacks ({@link #acceptIf}, {@link #scoreBy}) run on worker threads against a
 * {@link BranchView} and are combined with the expression forms (accept: AND; score: the callback
 * wins when both are set).
 */
public final class SimRequest {

  private final List<String> candidates = new ArrayList<>();
  private final List<Map<String, Object>> generate = new ArrayList<>();
  private final Map<String, Object> probes = new LinkedHashMap<>();
  private final Map<String, Object> extra = new LinkedHashMap<>();
  private String until;
  private String abortIf;
  private String then;
  private int maxFrames;
  private String accept;
  private String score;
  private boolean minimize;
  private String commit = "none";
  private Integer commitIndex;
  private String commitMode = "load";
  private boolean stopOnFirstAccept;
  private int workers;
  private boolean lean = true;
  private Object keepHandles;
  private String fromSlot;
  private String fromHandle;
  private int paceMs;
  private Predicate<BranchView> acceptFn;
  private ToDoubleFunction<BranchView> scoreFn;

  private SimRequest() {}

  public static SimRequest candidates(List<String> timelines) {
    Objects.requireNonNull(timelines, "timelines");
    SimRequest r = new SimRequest();
    for (String t : timelines) {
      r.candidates.add(Objects.requireNonNull(t, "candidate timeline"));
    }
    return r;
  }

  public static SimRequest candidates(String... timelines) {
    Objects.requireNonNull(timelines, "timelines");
    return candidates(List.of(timelines));
  }

  /** Empty request; add candidates with {@link #add} or {@link #generate}. */
  public static SimRequest create() {
    return new SimRequest();
  }

  public SimRequest add(String timeline) {
    candidates.add(Objects.requireNonNull(timeline, "timeline"));
    return this;
  }

  /**
   * Adds generated candidates: {@code template} with {@code {var}} / {@code {expr}} placeholders,
   * {@code vars} mapping names to lists or {@code "a..b [step s]"} ranges; {@code mode} is
   * {@code cartesian} (default), {@code zip} or {@code random} (with {@code count}, {@code seed}).
   */
  public SimRequest generate(String template, Map<String, Object> vars) {
    return generate(template, vars, "cartesian", 0, 1);
  }

  public SimRequest generate(String template, Map<String, Object> vars, String mode, int count, long seed) {
    if (template == null || template.isBlank()) {
      throw new IllegalArgumentException("generate template cannot be null or blank");
    }
    if (count < 0) {
      throw new IllegalArgumentException("generate count must be >= 0: " + count);
    }
    Map<String, Object> g = new LinkedHashMap<>();
    g.put("template", template);
    g.put("vars", vars == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(vars)));
    g.put("mode", (mode == null || mode.isBlank()) ? "cartesian" : mode);
    if (count > 0) {
      g.put("count", count);
    }
    g.put("seed", seed);
    generate.add(Collections.unmodifiableMap(g));
    return this;
  }

  /** Stop a branch's timeline part when this condition becomes true. */
  public SimRequest until(String condition) {
    this.until = condition;
    return this;
  }

  /** Reject a branch (and stop it) as soon as this condition becomes true. */
  public SimRequest abortIf(String condition) {
    this.abortIf = condition;
    return this;
  }

  /** Timeline appended after the timeline part (e.g. {@code "-*30"} to let a battle initialize). */
  public SimRequest then(String timeline) {
    this.then = timeline;
    return this;
  }

  /** Length of the timeline part (pads with neutral input / truncates the candidate). */
  public SimRequest maxFrames(int frames) {
    if (frames < 0) {
      throw new IllegalArgumentException("maxFrames must be >= 0: " + frames);
    }
    this.maxFrames = frames;
    return this;
  }

  /** End-of-branch probe: Sylph expression, value exposed as a variable to accept/score. */
  public SimRequest probe(String name, String expr) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("probe name cannot be null or blank");
    }
    Objects.requireNonNull(expr, "probe expr for " + name);
    probes.put(name, expr);
    return this;
  }

  /** End-of-branch raw byte read ({@code len} bytes from a 24-bit bus address). */
  public SimRequest probeBytes(String name, int busAddr, int len) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("probe name cannot be null or blank");
    }
    if (len <= 0) {
      throw new IllegalArgumentException("probeBytes len must be > 0: " + len);
    }
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("read", String.format("0x%06X", busAddr & 0xFFFFFF));
    p.put("len", len);
    probes.put(name, Collections.unmodifiableMap(p));
    return this;
  }

  /** Probe evaluated when the timeline part ends (at the until match), before {@code then}. */
  public SimRequest probeAtMatch(String name, String expr) {
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("probe name cannot be null or blank");
    }
    Objects.requireNonNull(expr, "probe expr for " + name);
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("expr", expr);
    p.put("at", "match");
    probes.put(name, Collections.unmodifiableMap(p));
    return this;
  }

  public SimRequest accept(String expr) {
    this.accept = expr;
    return this;
  }

  public SimRequest acceptIf(Predicate<BranchView> fn) {
    this.acceptFn = fn;
    return this;
  }

  /** Score expression (maximized unless {@link #minimize()}). */
  public SimRequest score(String expr) {
    this.score = expr;
    return this;
  }

  public SimRequest scoreBy(ToDoubleFunction<BranchView> fn) {
    this.scoreFn = fn;
    return this;
  }

  public SimRequest minimize() {
    this.minimize = true;
    return this;
  }

  /** {@code none} (default), {@code best}, {@code first_accepted}. */
  public SimRequest commit(String policy) {
    this.commit = Objects.requireNonNull(policy, "commit policy");
    return this;
  }

  public SimRequest commitIndex(int index) {
    if (index < 0) {
      throw new IllegalArgumentException("commitIndex must be >= 0: " + index);
    }
    this.commit = "index";
    this.commitIndex = index;
    return this;
  }

  /** {@code load} (default for plugins: exact end state, no re-run) or {@code replay}. */
  public SimRequest commitMode(String mode) {
    if (!"load".equalsIgnoreCase(mode) && !"replay".equalsIgnoreCase(mode)) {
      throw new IllegalArgumentException("commitMode must be 'load' or 'replay': " + mode);
    }
    this.commitMode = mode.toLowerCase(java.util.Locale.ROOT);
    return this;
  }

  public SimRequest stopOnFirstAccept() {
    this.stopOnFirstAccept = true;
    return this;
  }

  /** Worker threads (0 = auto). */
  public SimRequest workers(int n) {
    if (n < 0) {
      throw new IllegalArgumentException("workers must be >= 0: " + n);
    }
    this.workers = n;
    return this;
  }

  /** Include per-branch KB symbol snapshots in the raw result (off by default for plugins). */
  public SimRequest withSymbols() {
    this.lean = false;
    return this;
  }

  /** Keep end states of accepted branches as handles for tree search ({@code from_handle}). */
  public SimRequest keepHandles(int max) {
    if (max < 0) {
      throw new IllegalArgumentException("keepHandles max must be >= 0: " + max);
    }
    this.keepHandles = max;
    return this;
  }

  public SimRequest fromSlot(String slot) {
    this.fromSlot = slot;
    return this;
  }

  public SimRequest fromHandle(String handle) {
    this.fromHandle = handle;
    return this;
  }

  public SimRequest paceMs(int ms) {
    if (ms < 0) {
      throw new IllegalArgumentException("paceMs must be >= 0: " + ms);
    }
    this.paceMs = ms;
    return this;
  }

  /** Escape hatch for any other {@code sylph_sim} argument. */
  public SimRequest arg(String key, Object value) {
    if (key == null || key.isBlank()) {
      throw new IllegalArgumentException("arg key cannot be null or blank");
    }
    extra.put(key, value);
    return this;
  }

  public Predicate<BranchView> acceptFn() {
    return acceptFn;
  }

  public ToDoubleFunction<BranchView> scoreFn() {
    return scoreFn;
  }

  /** Immutable snapshot of the equivalent {@code sylph_sim} JSON arguments (Java callbacks excluded). */
  public Map<String, Object> toArgs() {
    Map<String, Object> a = new LinkedHashMap<>();
    a.put("candidates", List.copyOf(candidates));
    if (!generate.isEmpty()) {
      a.put("generate", List.copyOf(generate));
    }
    if (until != null) {
      a.put("until", until);
    }
    if (abortIf != null) {
      a.put("abort_if", abortIf);
    }
    if (then != null) {
      a.put("then", then);
    }
    if (maxFrames > 0) {
      a.put("max_frames", maxFrames);
    }
    if (!probes.isEmpty()) {
      a.put("probes", Collections.unmodifiableMap(new LinkedHashMap<>(probes)));
    }
    if (accept != null) {
      a.put("accept", accept);
    }
    if (score != null) {
      a.put("score", score);
    }
    if (minimize) {
      a.put("minimize", true);
    }
    a.put("commit", commit);
    if (commitIndex != null) {
      a.put("commit_index", commitIndex);
    }
    a.put("commit_mode", commitMode);
    if (stopOnFirstAccept) {
      a.put("stop_on_first_accept", true);
    }
    if (workers > 0) {
      a.put("workers", workers);
    }
    a.put("lean", lean);
    if (keepHandles != null) {
      a.put("keep_handles", keepHandles);
    }
    if (fromSlot != null) {
      a.put("from_slot", fromSlot);
    }
    if (fromHandle != null) {
      a.put("from_handle", fromHandle);
    }
    if (paceMs > 0) {
      a.put("pace_ms", paceMs);
    }
    a.putAll(extra);
    return Collections.unmodifiableMap(a);
  }
}
