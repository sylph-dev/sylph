package sylph.harness;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Specification for a Level 3 parallel invariant sweep ({@link SylphTestHarness#sweep(SweepSpec)}),
 * backed by Sylph's parallel headless {@code SimEngine} v2 workers.
 *
 * <p>Example:
 * <pre>{@code
 * SweepSpec spec = SweepSpec.builder()
 *     .generate("-*{w}, Right*24", Map.of("w", "0..15"))
 *     .maxFrames(60)
 *     .abortIf("ram8(0x7E0016) == 0")
 *     .accept("ram16(0x7E0010) > 120")
 *     .probe("hero_x", "ram16(0x7E0010)")
 *     .build();
 * }</pre>
 */
public final class SweepSpec {

  private final List<String> candidates;
  private final String generateTemplate;
  private final Map<String, Object> generateVars;
  private final String until;
  private final String abortIf;
  private final String then;
  private final String accept;
  private final String score;
  private final int maxFrames;
  private final Map<String, String> probes;
  private final int workers;
  private final boolean lean;
  private final boolean dedupe;

  private SweepSpec(Builder b) {
    this.candidates = List.copyOf(b.candidates);
    this.generateTemplate = b.generateTemplate;
    this.generateVars = b.generateVars == null
        ? Map.of()
        : Collections.unmodifiableMap(new LinkedHashMap<>(b.generateVars));
    this.until = b.until;
    this.abortIf = b.abortIf;
    this.then = b.then;
    this.accept = b.accept;
    this.score = b.score;
    this.maxFrames = b.maxFrames;
    this.probes = Collections.unmodifiableMap(new LinkedHashMap<>(b.probes));
    this.workers = b.workers;
    this.lean = b.lean;
    this.dedupe = b.dedupe;
  }

  public static Builder builder() {
    return new Builder();
  }

  Map<String, Object> toArgs() {
    Map<String, Object> args = new LinkedHashMap<>();
    if (!candidates.isEmpty()) {
      args.put("candidates", candidates);
    }
    if (generateTemplate != null && !generateTemplate.isBlank()) {
      Map<String, Object> gen = new LinkedHashMap<>();
      gen.put("template", generateTemplate);
      gen.put("vars", generateVars);
      args.put("generate", gen);
    }
    if (until != null && !until.isBlank()) args.put("until", until);
    if (abortIf != null && !abortIf.isBlank()) args.put("abort_if", abortIf);
    if (then != null && !then.isBlank()) args.put("then", then);
    if (accept != null && !accept.isBlank()) args.put("accept", accept);
    if (score != null && !score.isBlank()) args.put("score", score);
    if (maxFrames > 0) args.put("max_frames", maxFrames);
    if (!probes.isEmpty()) args.put("probes", probes);
    if (workers > 0) args.put("workers", workers);
    args.put("lean", lean);
    args.put("dedupe", dedupe);
    // Force SimEngine v2 even when only candidates + maxFrames are provided
    args.put("engine", "v2");
    return args;
  }

  public static final class Builder {
    private final List<String> candidates = new ArrayList<>();
    private String generateTemplate;
    private Map<String, Object> generateVars;
    private String until;
    private String abortIf;
    private String then;
    private String accept;
    private String score;
    private int maxFrames;
    private final Map<String, String> probes = new LinkedHashMap<>();
    private int workers;
    private boolean lean;
    private boolean dedupe = true;

    private Builder() {}

    public Builder candidate(String timeline) {
      if (timeline != null) candidates.add(timeline);
      return this;
    }

    public Builder candidates(List<String> timelines) {
      if (timelines != null) candidates.addAll(timelines);
      return this;
    }

    /** Parametric candidate generator, e.g. {@code template = "-*{w}, A^1", vars = Map.of("w", "0..15")}. */
    public Builder generate(String template, Map<String, Object> vars) {
      this.generateTemplate = template;
      this.generateVars = vars == null ? Map.of() : new LinkedHashMap<>(vars);
      return this;
    }

    public Builder until(String expr) {
      this.until = expr;
      return this;
    }

    /** Early-abort invariant violation expression ({@code abort_if}). */
    public Builder abortIf(String expr) {
      this.abortIf = expr;
      return this;
    }

    /** Alias for {@link #abortIf(String)}. */
    public Builder avoid(String expr) {
      return abortIf(expr);
    }

    /** Extra timeline segment executed after {@code until} matches. */
    public Builder then(String timeline) {
      this.then = timeline;
      return this;
    }

    /** End-of-branch acceptance expression. */
    public Builder accept(String expr) {
      this.accept = expr;
      return this;
    }

    /** End-of-branch numeric scoring expression (higher is better). */
    public Builder score(String expr) {
      this.score = expr;
      return this;
    }

    public Builder maxFrames(int maxFrames) {
      this.maxFrames = Math.max(0, maxFrames);
      return this;
    }

    public Builder probe(String name, String expr) {
      if (name != null && !name.isBlank() && expr != null && !expr.isBlank()) {
        probes.put(name, expr);
      }
      return this;
    }

    public Builder workers(int workers) {
      this.workers = Math.max(0, workers);
      return this;
    }

    public Builder lean(boolean lean) {
      this.lean = lean;
      return this;
    }

    public Builder dedupe(boolean dedupe) {
      this.dedupe = dedupe;
      return this;
    }

    public SweepSpec build() {
      if (candidates.isEmpty() && (generateTemplate == null || generateTemplate.isBlank())) {
        throw new IllegalArgumentException(
            "SweepSpec requires at least one candidate timeline or generate(template, vars)");
      }
      return new SweepSpec(this);
    }
  }
}
