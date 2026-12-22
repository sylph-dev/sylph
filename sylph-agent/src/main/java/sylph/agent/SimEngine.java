package sylph.agent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import sylph.core.SaveState;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.KnowledgeBase;
import sylph.plugin.BranchView;

/**
 * {@code sylph_sim} v2 engine: evaluates many input branches from one base state on headless
 * worker machines (in parallel), with per-frame {@code until}/{@code abort_if}, a {@code then}
 * segment, end-of-branch probes, server-side accept/score selection, end-state dedupe and optional
 * end-state retention (handles) for tree search. Branches never touch the live machine; the
 * session commits the selected branch afterwards (see {@code AgentSession.simulateV2}).
 *
 * <p>Determinism: workers are {@link Snes#forkFrom} clones loaded from the same base save state,
 * run with rendering off (turbo keeps all hardware-visible side effects exact) and replicate the
 * live per-frame sequence (frozen-symbol pokes, controller masks, masks released at the end), so a
 * branch's end-state hash equals the hash the live session reaches by replaying its inputs.
 */
final class SimEngine {

  static final int MAX_CANDIDATES = 20000;
  static final int MAX_WORKERS = 64;
  static final int DEFAULT_MAX_HANDLES = 64;
  static final int MAX_BRANCH_FRAMES = 2_000_000;
  /** Requests with more candidates than this default to {@code lean: true}. */
  static final int AUTO_LEAN_ABOVE = 128;
  /** Without an explicit {@code top}, at most this many branches are reported (best first). */
  static final int AUTO_REPORT_LIMIT = 500;

  /** Argument keys that select the v2 engine; requests with only legacy keys keep the legacy path. */
  static final Set<String> V2_KEYS = Set.of(
      "probes", "then", "accept", "score", "minimize", "maximize", "generate", "workers", "lean",
      "abort_if", "max_frames", "keep_handles", "max_handles", "from_handle", "from_slot",
      "commit_handle", "stop_on_first_accept", "dedupe", "fields", "top", "commit_mode", "commit",
      "allow_rom_mismatch", "engine");

  static boolean wantsV2(Map<String, Object> args) {
    if (args == null) {
      return false;
    }
    if ("legacy".equalsIgnoreCase(String.valueOf(args.get("engine")))) {
      return false;
    }
    for (String k : args.keySet()) {
      if (V2_KEYS.contains(k)) {
        return true;
      }
    }
    return false;
  }

  // -----------------------------------------------------------------------------------------------
  // Request model
  // -----------------------------------------------------------------------------------------------

  enum CommitPolicy { NONE, BEST, FIRST_ACCEPTED, INDEX }

  /** One probe: an expression, or a raw byte read. */
  static final class Probe {
    final String name;
    final String expr;
    final ExprEvaluator.Node node;
    final int readAddr;
    final int readLen;
    final boolean atMatch;

    Probe(String name, String expr, int readAddr, int readLen, boolean atMatch) {
      this.name = name;
      this.expr = expr;
      this.node = expr == null ? null : ExprEvaluator.compile(expr);
      this.readAddr = readAddr;
      this.readLen = readLen;
      this.atMatch = atMatch;
    }
  }

  static final class Spec {
    final List<String> timelines = new ArrayList<>();
    final List<Map<String, Object>> varBindings = new ArrayList<>();
    final List<String> labels = new ArrayList<>();
    String until;
    String abortIf;
    String then;
    int maxFrames;
    final List<Probe> probes = new ArrayList<>();
    String accept;
    String score;
    boolean minimize;
    CommitPolicy commit = CommitPolicy.NONE;
    Integer commitIndex;
    String commitMode = "replay";
    boolean stopOnFirstAccept;
    int workers;
    boolean lean;
    boolean autoLean;
    List<String> fields;
    boolean dedupe = true;
    int top;
    boolean topExplicit;
    boolean keepHandles;
    int maxHandles = DEFAULT_MAX_HANDLES;
    int paceMs;
    String fromSlot;
    String fromHandle;
    boolean allowRomMismatch;
    Predicate<BranchView> acceptFn;
    ToDoubleFunction<BranchView> scoreFn;

    boolean needsEvents() {
      return mentionsEvent(until) || mentionsEvent(abortIf) || mentionsEvent(accept) || mentionsEvent(score)
          || probes.stream().anyMatch(p -> mentionsEvent(p.expr));
    }

    boolean captureLastFrameStart() {
      return "load".equals(commitMode) || keepHandles;
    }
  }

  static boolean mentionsEvent(String expr) {
    return expr != null && expr.matches("(?s).*\\bevent\\b.*");
  }

  /** Parses {@code sylph_sim} v2 arguments (candidates may be empty when {@code generate} is used). */
  @SuppressWarnings("unchecked")
  static Spec parse(Map<String, Object> a) {
    Spec s = new Spec();
    Object cands = a.containsKey("candidates") ? a.get("candidates") : a.get("branches");
    if (cands instanceof List<?> l) {
      for (Object o : l) {
        if (o instanceof Map<?, ?> m) {
          Object tl = m.get("timeline");
          s.timelines.add(tl == null ? "" : String.valueOf(tl));
          s.labels.add(m.get("label") == null ? null : String.valueOf(m.get("label")));
          s.varBindings.add(m.get("vars") instanceof Map<?, ?> vm ? (Map<String, Object>) vm : null);
        } else {
          s.timelines.add(o == null ? "" : String.valueOf(o));
          s.labels.add(null);
          s.varBindings.add(null);
        }
      }
    } else if (cands != null) {
      throw new IllegalArgumentException("'candidates' must be a list of timelines");
    }
    if (a.get("generate") != null) {
      generate(a.get("generate"), s.timelines, s.varBindings, s.labels);
    }
    if (s.timelines.size() > MAX_CANDIDATES) {
      throw new IllegalArgumentException("too many candidates: " + s.timelines.size() + " (max " + MAX_CANDIDATES + ")");
    }
    s.until = str(a.containsKey("until") ? a.get("until") : a.get("condition"));
    s.abortIf = str(a.get("abort_if"));
    s.then = str(a.get("then"));
    s.maxFrames = intOr(a.get("max_frames"), 0);
    if (s.maxFrames < 0 || s.maxFrames > MAX_BRANCH_FRAMES) {
      throw new IllegalArgumentException("max_frames must be 0.." + MAX_BRANCH_FRAMES);
    }
    parseProbes(a.get("probes"), s.probes);
    s.accept = str(a.get("accept"));
    s.score = str(a.get("score"));
    s.minimize = Boolean.TRUE.equals(a.get("minimize")) || Boolean.FALSE.equals(a.get("maximize"));
    Object commit = a.get("commit");
    Integer commitIndex = a.get("commit_index") instanceof Number n ? n.intValue() : null;
    if (commit instanceof Number n) {
      s.commit = CommitPolicy.INDEX;
      s.commitIndex = n.intValue();
    } else if (commit instanceof Boolean b) {
      s.commit = b ? CommitPolicy.BEST : CommitPolicy.NONE;
    } else if (commit != null) {
      String c = String.valueOf(commit).trim().toLowerCase(Locale.ROOT);
      s.commit = switch (c) {
        case "", "none", "no", "false" -> CommitPolicy.NONE;
        case "best", "true", "yes" -> CommitPolicy.BEST;
        case "first", "first_accepted", "first_match", "first_matched" -> CommitPolicy.FIRST_ACCEPTED;
        case "index" -> CommitPolicy.INDEX;
        default -> {
          try {
            s.commitIndex = Integer.parseInt(c);
            yield CommitPolicy.INDEX;
          } catch (NumberFormatException e) {
            throw new IllegalArgumentException("commit must be none|best|first_accepted|index|<n>, got '" + commit + "'");
          }
        }
      };
    } else if (commitIndex != null) {
      s.commit = CommitPolicy.INDEX;
    } else if (Boolean.TRUE.equals(a.get("auto_commit"))) {
      s.commit = CommitPolicy.FIRST_ACCEPTED;
    }
    if (s.commit == CommitPolicy.INDEX && s.commitIndex == null) {
      s.commitIndex = commitIndex;
      if (s.commitIndex == null) {
        throw new IllegalArgumentException("commit='index' needs commit_index");
      }
    }
    String mode = str(a.get("commit_mode"));
    if (mode != null) {
      mode = mode.trim().toLowerCase(Locale.ROOT);
      if (!mode.equals("replay") && !mode.equals("load")) {
        throw new IllegalArgumentException("commit_mode must be 'replay' or 'load'");
      }
      s.commitMode = mode;
    }
    s.stopOnFirstAccept = Boolean.TRUE.equals(a.get("stop_on_first_accept"));
    s.workers = intOr(a.get("workers"), 0);
    // Big sweeps default to lean output (no per-branch symbol snapshots) and a bounded branch list.
    s.lean = a.containsKey("lean") ? Boolean.TRUE.equals(a.get("lean")) : s.timelines.size() > AUTO_LEAN_ABOVE;
    s.autoLean = !a.containsKey("lean") && s.lean;
    if (a.get("fields") instanceof List<?> fl) {
      s.fields = new ArrayList<>();
      for (Object o : fl) {
        s.fields.add(String.valueOf(o));
      }
    }
    s.dedupe = !Boolean.FALSE.equals(a.get("dedupe"));
    s.top = intOr(a.get("top"), 0);
    s.topExplicit = a.containsKey("top");
    Object kh = a.get("keep_handles");
    if (kh instanceof Number n) {
      s.keepHandles = n.intValue() > 0;
      s.maxHandles = Math.max(1, Math.min(512, n.intValue()));
    } else {
      s.keepHandles = Boolean.TRUE.equals(kh);
    }
    if (a.get("max_handles") instanceof Number n) {
      s.maxHandles = Math.max(1, Math.min(512, n.intValue()));
    }
    s.paceMs = intOr(a.get("pace_ms"), 0);
    s.fromSlot = str(a.get("from_slot"));
    s.fromHandle = str(a.get("from_handle"));
    s.allowRomMismatch = Boolean.TRUE.equals(a.get("allow_rom_mismatch"));
    if (s.fromSlot != null && s.fromHandle != null) {
      throw new IllegalArgumentException("use either from_slot or from_handle, not both");
    }
    // Compile every expression up front: syntax errors fail fast with a clear message.
    for (String e : new String[] {s.until, s.abortIf, s.accept, s.score}) {
      if (e != null) {
        ExprEvaluator.compile(e);
      }
    }
    if (s.then != null && !s.then.isBlank()) {
      TimelineParser.parse(s.then);
    }
    return s;
  }

  @SuppressWarnings("unchecked")
  static void parseProbes(Object spec, List<Probe> out) {
    if (spec == null) {
      return;
    }
    if (spec instanceof Map<?, ?> m) {
      for (Map.Entry<?, ?> e : m.entrySet()) {
        out.add(probeFrom(String.valueOf(e.getKey()), e.getValue()));
      }
    } else if (spec instanceof List<?> l) {
      for (Object o : l) {
        if (o instanceof Map<?, ?> pm) {
          Object name = pm.get("name");
          String nm = name != null ? String.valueOf(name)
              : (pm.get("expr") != null ? String.valueOf(pm.get("expr")) : String.valueOf(pm.get("read")));
          out.add(probeFrom(nm, pm));
        } else {
          String e = String.valueOf(o);
          out.add(new Probe(e, e, 0, 0, false));
        }
      }
    } else {
      throw new IllegalArgumentException("'probes' must be an object {name: expr} or a list");
    }
    Set<String> seen = new HashSet<>();
    for (Probe p : out) {
      if (!seen.add(p.name)) {
        throw new IllegalArgumentException("duplicate probe name '" + p.name + "'");
      }
    }
  }

  private static Probe probeFrom(String name, Object v) {
    if (v instanceof Map<?, ?> pm) {
      boolean atMatch = "match".equalsIgnoreCase(String.valueOf(pm.get("at")));
      if (pm.get("read") != null) {
        int addr = parseBusAddress(String.valueOf(pm.get("read")));
        int len = Math.max(1, Math.min(4096, intOr(pm.get("len"), intOr(pm.get("length"), 1))));
        return new Probe(name, null, addr, len, atMatch);
      }
      Object e = pm.get("expr");
      if (e == null) {
        throw new IllegalArgumentException("probe '" + name + "' needs 'expr' or 'read'");
      }
      return new Probe(name, String.valueOf(e), 0, 0, atMatch);
    }
    return new Probe(name, String.valueOf(v), 0, 0, false);
  }

  /** {@code 0x7E1E81}, {@code $7E:1E81}, {@code wram:1E81} (WRAM offset) -> 24-bit bus address. */
  static int parseBusAddress(String raw) {
    String t = raw.trim().toLowerCase(Locale.ROOT);
    if (t.startsWith("wram:")) {
      return 0x7E0000 | (Integer.parseUnsignedInt(t.substring(5), 16) & 0x1FFFF);
    }
    try {
      return (int) (ExprEvaluator.parseNumber(t) & 0xFFFFFF);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("bad probe read address '" + raw + "'");
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Candidate generation
  // -----------------------------------------------------------------------------------------------

  /** Expands {@code generate} specs into timelines (+ per-candidate variable bindings). */
  static void generate(Object gen, List<String> outTl, List<Map<String, Object>> outVars, List<String> outLabels) {
    if (gen instanceof List<?> l) {
      for (Object o : l) {
        generate(o, outTl, outVars, outLabels);
      }
      return;
    }
    if (!(gen instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("'generate' must be an object or a list of objects");
    }
    String template = str(m.get("template"));
    if (template == null) {
      throw new IllegalArgumentException("generate.template is required, e.g. \"-*{w} A -*{d}\"");
    }
    List<String> names = new ArrayList<>();
    List<List<Object>> domains = new ArrayList<>();
    if (m.get("vars") instanceof Map<?, ?> vars) {
      for (Map.Entry<?, ?> e : vars.entrySet()) {
        names.add(String.valueOf(e.getKey()));
        domains.add(domain(String.valueOf(e.getKey()), e.getValue()));
      }
    }
    String mode = str(m.get("mode"));
    mode = mode == null ? "cartesian" : mode.toLowerCase(Locale.ROOT);
    int remaining = MAX_CANDIDATES - outTl.size();
    int limit = Math.min(remaining, intOr(m.get("limit"), remaining));
    List<Map<String, Object>> bindings = new ArrayList<>();
    switch (mode) {
      case "cartesian", "product", "grid" -> {
        long total = 1;
        for (List<Object> d : domains) {
          total *= d.size();
          if (total > limit) {
            throw new IllegalArgumentException("generate would produce more than " + limit
                + " candidates; narrow the ranges or use mode='random' with 'count'");
          }
        }
        int[] odo = new int[domains.size()];
        for (long i = 0; i < total; i++) {
          Map<String, Object> b = new LinkedHashMap<>();
          for (int k = 0; k < names.size(); k++) {
            b.put(names.get(k), domains.get(k).get(odo[k]));
          }
          bindings.add(b);
          for (int k = domains.size() - 1; k >= 0; k--) {
            if (++odo[k] < domains.get(k).size()) {
              break;
            }
            odo[k] = 0;
          }
        }
      }
      case "zip" -> {
        int len = Integer.MAX_VALUE;
        for (List<Object> d : domains) {
          len = Math.min(len, d.size());
        }
        if (domains.isEmpty()) {
          len = 1;
        }
        for (int i = 0; i < Math.min(len, limit); i++) {
          Map<String, Object> b = new LinkedHashMap<>();
          for (int k = 0; k < names.size(); k++) {
            b.put(names.get(k), domains.get(k).get(i));
          }
          bindings.add(b);
        }
      }
      case "random", "sample" -> {
        int count = Math.min(limit, intOr(m.get("count"), 100));
        long seed = m.get("seed") instanceof Number n ? n.longValue() : 1L;
        boolean unique = !Boolean.FALSE.equals(m.get("unique"));
        Random rnd = new Random(seed);
        Set<String> seen = new HashSet<>();
        int attempts = 0;
        while (bindings.size() < count && attempts < count * 20 + 100) {
          attempts++;
          Map<String, Object> b = new LinkedHashMap<>();
          for (int k = 0; k < names.size(); k++) {
            List<Object> d = domains.get(k);
            b.put(names.get(k), d.get(rnd.nextInt(d.size())));
          }
          if (!unique || seen.add(b.toString())) {
            bindings.add(b);
          }
        }
      }
      default -> throw new IllegalArgumentException("generate.mode must be cartesian|zip|random");
    }
    String label = str(m.get("label"));
    for (Map<String, Object> b : bindings) {
      outTl.add(expandTemplate(template, b));
      outVars.add(b);
      outLabels.add(label);
    }
  }

  private static List<Object> domain(String name, Object v) {
    List<Object> out = new ArrayList<>();
    if (v instanceof List<?> l) {
      out.addAll(l);
    } else if (v instanceof Number) {
      out.add(v);
    } else if (v != null) {
      String s = String.valueOf(v).trim();
      java.util.regex.Matcher rm = java.util.regex.Pattern
          .compile("^(-?\\d+)\\s*\\.\\.\\s*(-?\\d+)(?:\\s*(?:step|by)\\s*(\\d+))?$").matcher(s);
      if (rm.matches()) {
        long lo = Long.parseLong(rm.group(1));
        long hi = Long.parseLong(rm.group(2));
        long step = rm.group(3) != null ? Long.parseLong(rm.group(3)) : 1;
        if (step <= 0) {
          throw new IllegalArgumentException("generate var '" + name + "': step must be > 0");
        }
        if (lo <= hi) {
          for (long x = lo; x <= hi; x += step) {
            out.add(x);
            if (out.size() > MAX_CANDIDATES) {
              break;
            }
          }
        } else {
          for (long x = lo; x >= hi; x -= step) {
            out.add(x);
            if (out.size() > MAX_CANDIDATES) {
              break;
            }
          }
        }
      } else {
        out.add(s);
      }
    }
    if (out.isEmpty()) {
      throw new IllegalArgumentException("generate var '" + name + "' has an empty domain");
    }
    return out;
  }

  /** Replaces {@code {name}} with the bound value and {@code {expr}} with an integer expression of the vars. */
  static String expandTemplate(String template, Map<String, Object> vars) {
    StringBuilder sb = new StringBuilder();
    int i = 0;
    while (i < template.length()) {
      char c = template.charAt(i);
      if (c == '{') {
        int close = template.indexOf('}', i);
        if (close < 0) {
          throw new IllegalArgumentException("unclosed '{' in generate.template");
        }
        String key = template.substring(i + 1, close).trim();
        Object v = vars.get(key);
        if (v != null) {
          sb.append(v);
        } else {
          ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(null, null, null, null, 0);
          for (Map.Entry<String, Object> e : vars.entrySet()) {
            if (e.getValue() instanceof Number n) {
              ctx.vars.put(e.getKey(), n.longValue());
            }
          }
          sb.append(ExprEvaluator.value(key, ctx));
        }
        i = close + 1;
      } else {
        sb.append(c);
        i++;
      }
    }
    return sb.toString();
  }

  // -----------------------------------------------------------------------------------------------
  // Execution
  // -----------------------------------------------------------------------------------------------

  /** Outcome of one branch. */
  static final class Branch {
    final int index;
    final String timeline;
    Map<String, Object> vars;
    String label;
    int framesA;
    int framesB;
    int framesRun;
    int endFrame;
    boolean matched;
    Integer matchFrame;
    boolean aborted;
    Integer abortFrame;
    boolean cancelled;
    String stateHash;
    Integer sameAs;
    final Map<String, Object> probes = new LinkedHashMap<>();
    final Map<String, Long> probeNums = new HashMap<>();
    boolean accepted;
    Double score;
    Map<String, Object> symbols;
    String handle;

    Branch(int index, String timeline) {
      this.index = index;
      this.timeline = timeline;
    }
  }

  /** A retained branch end state (commit-by-load target or handle). */
  static final class Kept {
    final Branch branch;
    final byte[] endState;
    final byte[] lastFrameStart;
    final int lastP1;
    final int lastP2;

    Kept(Branch branch, byte[] endState, byte[] lastFrameStart, int lastP1, int lastP2) {
      this.branch = branch;
      this.endState = endState;
      this.lastFrameStart = lastFrameStart;
      this.lastP1 = lastP1;
      this.lastP2 = lastP2;
    }
  }

  static final class Result {
    Branch[] branches;
    int baseFrame;
    String baseHash;
    int evaluated;
    int skipped;
    int acceptedCount;
    Integer selectedIndex;
    Integer firstAcceptedIndex;
    int distinctEndStates;
    int workers;
    long framesEmulated;
    long elapsedNanos;
    boolean cancelled;
    boolean truncated;
    Kept commitTarget;
    final List<Kept> handles = new ArrayList<>();
  }

  /** Per-thread worker machine. */
  private static final class Worker {
    final Snes snes;
    final DebugTracer tracer;
    byte[] startBuf;
    int startLen = -1;
    int lastP1;
    int lastP2;

    Worker(Snes snes, boolean events) {
      this.snes = snes;
      this.tracer = events ? new DebugTracer(snes) : null;
    }

    void frame(int p1, int p2, int[][] frozen, boolean captureStart) {
      applyFrozen(snes, frozen);
      if (captureStart) {
        startLen = SaveState.saveInto(snes, startBuf);
        if (startLen < 0) {
          startBuf = SaveState.save(snes);
          startLen = startBuf.length;
          startBuf = Arrays.copyOf(startBuf, startLen + 4096);
        }
      }
      if (tracer != null) {
        tracer.beginFrame();
      }
      snes.setControllerMask(1, p1);
      snes.setControllerMask(2, p2);
      snes.runFrame();
      applyFrozen(snes, frozen);
      if (tracer != null) {
        tracer.endFrame();
      }
      lastP1 = p1;
      lastP2 = p2;
    }
  }

  static void applyFrozen(Snes s, int[][] frozen) {
    if (frozen == null) {
      return;
    }
    for (int[] f : frozen) {
      int busAddr = 0x7E0000 | (f[0] & 0x1FFFF);
      if (f[2] == 2) {
        s.poke16(busAddr, f[1] & 0xFFFF);
      } else {
        s.poke(busAddr, f[1] & 0xFF);
      }
    }
  }

  private final ConcurrentLinkedDeque<Snes> idle = new ConcurrentLinkedDeque<>();
  private volatile ExecutorService pool;

  /** Shared daemon thread pool (threads idle out after 60 s), so frequent plugin sims stay cheap. */
  private ExecutorService pool() {
    ExecutorService p = pool;
    if (p == null) {
      synchronized (this) {
        if (pool == null) {
          AtomicInteger n = new AtomicInteger();
          pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "sylph-sim-worker-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
          });
        }
        p = pool;
      }
    }
    return p;
  }
  private final AtomicInteger created = new AtomicInteger();

  private Snes acquire(Snes live) {
    Snes s;
    while ((s = idle.pollFirst()) != null) {
      if (s.sharesRomWith(live)) {
        return s;
      }
    }
    created.incrementAndGet();
    return Snes.forkFrom(live);
  }

  private void release(Snes s) {
    s.setDebugHooks(null);
    if (idle.size() < MAX_WORKERS) {
      idle.addFirst(s);
    }
  }

  int pooledWorkers() {
    return idle.size();
  }

  int workersCreated() {
    return created.get();
  }

  static int autoWorkers(int n) {
    int cores = Runtime.getRuntime().availableProcessors();
    return Math.max(1, Math.min(Math.min(n, MAX_WORKERS), Math.max(1, Math.min(32, cores - 2))));
  }

  /** Executes all branches. {@code frozen}: {wramOffset, value, byteSize} pokes applied around every frame. */
  Result run(Snes live, byte[] baseState, Spec spec, KnowledgeBase kb, int[][] frozen, BooleanSupplier cancel) {
    long t0 = System.nanoTime();
    int n = spec.timelines.size();
    Result res = new Result();
    res.branches = new Branch[n];
    if (n == 0) {
      res.elapsedNanos = System.nanoTime() - t0;
      return res;
    }
    final ExprEvaluator.Node until = spec.until == null ? null : ExprEvaluator.compile(spec.until);
    final ExprEvaluator.Node abortIf = spec.abortIf == null ? null : ExprEvaluator.compile(spec.abortIf);
    final ExprEvaluator.Node accept = spec.accept == null ? null : ExprEvaluator.compile(spec.accept);
    final ExprEvaluator.Node score = spec.score == null ? null : ExprEvaluator.compile(spec.score);
    final List<TimelineParser.FrameInput> thenInputs =
        spec.then == null || spec.then.isBlank() ? List.of() : TimelineParser.parse(spec.then);
    final boolean events = spec.needsEvents();
    final boolean capture = spec.captureLastFrameStart();
    final int stateLen = SaveState.save(live).length;

    // The base WRAM (for changed()) is the base state's WRAM: load it once into a scratch worker.
    final byte[] baseWram;
    Snes scratch = acquire(live);
    try {
      SaveState.load(scratch, baseState, spec.allowRomMismatch);
      baseWram = scratch.ram.clone();
      res.baseFrame = scratch.frames;
      res.baseHash = scratch.stateHashHex();
    } finally {
      release(scratch);
    }

    int workers = spec.workers > 0 ? Math.min(Math.min(spec.workers, MAX_WORKERS), n) : autoWorkers(n);
    res.workers = workers;
    AtomicInteger next = new AtomicInteger();
    AtomicInteger minAccepted = new AtomicInteger(Integer.MAX_VALUE);
    AtomicBoolean stop = new AtomicBoolean();
    AtomicBoolean cancelled = new AtomicBoolean();
    AtomicReference<Throwable> error = new AtomicReference<>();
    AtomicLong frames = new AtomicLong();
    Selector selector = new Selector(spec, res);

    Runnable loop = () -> {
      Snes ws = acquire(live);
      Worker wk = new Worker(ws, events);
      if (capture) {
        wk.startBuf = new byte[stateLen + 4096];
      }
      try {
        while (!stop.get()) {
          int idx = next.getAndIncrement();
          if (idx >= n) {
            break;
          }
          if (spec.stopOnFirstAccept && idx > minAccepted.get()
              && !(spec.commit == CommitPolicy.INDEX && spec.commitIndex != null && spec.commitIndex == idx)) {
            continue;
          }
          if (cancel.getAsBoolean()) {
            cancelled.set(true);
            stop.set(true);
            break;
          }
          Branch b = runBranch(wk, idx, spec, until, abortIf, accept, score, thenInputs, baseState, baseWram, kb,
              frozen, capture, cancel);
          frames.addAndGet(b.framesRun);
          if (b.cancelled) {
            cancelled.set(true);
            stop.set(true);
          }
          res.branches[idx] = b;
          if (b.accepted) {
            minAccepted.accumulateAndGet(idx, Math::min);
          }
          selector.offer(b, wk);
        }
      } catch (Throwable t) {
        error.compareAndSet(null, t);
        stop.set(true);
      } finally {
        release(ws);
      }
    };

    if (workers <= 1) {
      loop.run();
    } else {
      ExecutorService pool = pool();
      List<Future<?>> fs = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        fs.add(pool.submit(loop));
      }
      for (Future<?> f : fs) {
        try {
          f.get();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          stop.set(true);
        } catch (java.util.concurrent.ExecutionException e) {
          error.compareAndSet(null, e.getCause());
        }
      }
    }
    Throwable err = error.get();
    if (err != null) {
      if (err instanceof RuntimeException re) {
        throw re;
      }
      throw new IllegalStateException("sylph_sim worker failed: " + err, err);
    }

    // Deterministic stop_on_first_accept: drop results past the first accepted index.
    int firstAcc = minAccepted.get();
    if (spec.stopOnFirstAccept && firstAcc != Integer.MAX_VALUE) {
      for (int i = firstAcc + 1; i < n; i++) {
        if (spec.commit == CommitPolicy.INDEX && spec.commitIndex != null && spec.commitIndex == i) {
          continue;
        }
        res.branches[i] = null;
      }
    }

    // Stats, first-accepted, dedupe.
    Map<String, Integer> firstByHash = new HashMap<>();
    for (int i = 0; i < n; i++) {
      Branch b = res.branches[i];
      if (b == null) {
        res.skipped++;
        continue;
      }
      res.evaluated++;
      if (b.accepted) {
        res.acceptedCount++;
        if (res.firstAcceptedIndex == null) {
          res.firstAcceptedIndex = i;
        }
      }
      Integer first = firstByHash.putIfAbsent(b.stateHash, i);
      if (first != null && spec.dedupe) {
        b.sameAs = first;
      }
    }
    res.distinctEndStates = firstByHash.size();
    res.selectedIndex = selector.selectedIndex(res.branches);
    res.commitTarget = selector.commitTarget(res.selectedIndex);
    res.handles.addAll(selector.handles(res.branches));
    res.framesEmulated = frames.get();
    res.cancelled = cancelled.get();
    res.elapsedNanos = System.nanoTime() - t0;
    return res;
  }

  private Branch runBranch(
      Worker wk,
      int idx,
      Spec spec,
      ExprEvaluator.Node until,
      ExprEvaluator.Node abortIf,
      ExprEvaluator.Node accept,
      ExprEvaluator.Node score,
      List<TimelineParser.FrameInput> thenInputs,
      byte[] baseState,
      byte[] baseWram,
      KnowledgeBase kb,
      int[][] frozen,
      boolean capture,
      BooleanSupplier cancel) {
    Snes s = wk.snes;
    SaveState.load(s, baseState, spec.allowRomMismatch);
    s.ppu.renderEnabled = false;
    s.setDebugHooks(wk.tracer);
    if (wk.tracer != null) {
      wk.tracer.beginStep();
    }
    wk.startLen = -1;
    String tl = spec.timelines.get(idx);
    List<TimelineParser.FrameInput> in = tl == null || tl.isBlank() ? List.of() : TimelineParser.parse(tl);
    int lenA = spec.maxFrames > 0 ? spec.maxFrames : in.size();
    if (lenA > MAX_BRANCH_FRAMES) {
      throw new IllegalArgumentException("branch " + idx + " is longer than " + MAX_BRANCH_FRAMES + " frames");
    }
    ExprEvaluator.Ctx ctx = new ExprEvaluator.Ctx(s, baseWram, wk.tracer != null ? wk.tracer.stepEvents : null, kb, 0);
    ctx.vars.put("index", (long) idx);
    Branch b = new Branch(idx, tl);
    b.vars = spec.varBindings.get(idx);
    b.label = spec.labels.get(idx);
    int fr = 0;
    for (int i = 0; i < lenA; i++) {
      int p1 = 0;
      int p2 = 0;
      if (i < in.size()) {
        p1 = in.get(i).p1Mask();
        p2 = in.get(i).p2Mask();
      }
      wk.frame(p1, p2, frozen, capture);
      fr++;
      ctx.framesRun = fr;
      if (abortIf != null && ExprEvaluator.test(abortIf, ctx)) {
        b.aborted = true;
        b.abortFrame = fr;
        break;
      }
      if (until != null && ExprEvaluator.test(until, ctx)) {
        b.matched = true;
        b.matchFrame = fr;
        break;
      }
      if ((fr & 31) == 0 && cancel.getAsBoolean()) {
        b.cancelled = true;
        break;
      }
    }
    b.framesA = fr;
    for (Probe p : spec.probes) {
      if (p.atMatch) {
        evalProbe(p, ctx, b);
      }
    }
    if (!b.aborted && !b.cancelled && !thenInputs.isEmpty()) {
      for (TimelineParser.FrameInput fi : thenInputs) {
        wk.frame(fi.p1Mask(), fi.p2Mask(), frozen, capture);
        fr++;
        ctx.framesRun = fr;
        if (abortIf != null && ExprEvaluator.test(abortIf, ctx)) {
          b.aborted = true;
          b.abortFrame = fr;
          break;
        }
        if ((fr & 31) == 0 && cancel.getAsBoolean()) {
          b.cancelled = true;
          break;
        }
      }
    }
    b.framesB = fr - b.framesA;
    s.setControllerMask(1, 0);
    s.setControllerMask(2, 0);
    b.framesRun = fr;
    b.endFrame = s.frames;
    ctx.vars.put("matched", b.matched ? 1L : 0L);
    ctx.vars.put("aborted", b.aborted ? 1L : 0L);
    for (Probe p : spec.probes) {
      if (!p.atMatch) {
        evalProbe(p, ctx, b);
      }
    }
    BranchView view = (spec.acceptFn != null || spec.scoreFn != null) ? new View(b, ctx) : null;
    boolean acc = !b.aborted && !b.cancelled && (until == null || b.matched);
    if (acc && accept != null) {
      acc = ExprEvaluator.test(accept, ctx);
    }
    if (acc && spec.acceptFn != null) {
      acc = spec.acceptFn.test(view);
    }
    b.accepted = acc;
    if (!b.aborted && !b.cancelled) {
      if (spec.scoreFn != null) {
        b.score = spec.scoreFn.applyAsDouble(view);
      } else if (score != null) {
        b.score = (double) ExprEvaluator.value(score, ctx);
      }
    }
    b.stateHash = s.stateHashHex();
    if (!spec.lean) {
      b.symbols = symbolSnapshot(s, kb);
    }
    return b;
  }

  private static void evalProbe(Probe p, ExprEvaluator.Ctx ctx, Branch b) {
    if (p.node != null) {
      Object shown = ExprEvaluator.display(p.node, ctx);
      long v = ExprEvaluator.value(p.node, ctx);
      b.probes.put(p.name, shown);
      b.probeNums.put(p.name, v);
      ctx.vars.put(p.name, v);
    } else {
      List<Integer> bytes = new ArrayList<>(p.readLen);
      long le = 0;
      for (int i = 0; i < p.readLen; i++) {
        int v = ctx.snes.peek((p.readAddr + i) & 0xFFFFFF) & 0xFF;
        bytes.add(v);
        if (i < 4) {
          le |= ((long) v) << (8 * i);
        }
      }
      Object shown = p.readLen == 1 ? (Object) bytes.get(0) : bytes;
      b.probes.put(p.name, shown);
      b.probeNums.put(p.name, le);
      ctx.vars.put(p.name, le);
    }
  }

  /** Confirmed scalar KB symbols of a machine (enum labels formatted like sylph_observe). */
  static Map<String, Object> symbolSnapshot(Snes s, KnowledgeBase kb) {
    Map<String, Object> out = new LinkedHashMap<>();
    if (kb == null) {
      return out;
    }
    for (KnowledgeBase.SymbolEntry sym : kb.symbols().values()) {
      if (!"confirmed".equals(sym.status) || sym.isStructTable()) {
        continue;
      }
      int off = sym.wramOffset();
      if (off < 0 || sym.byteSize() > 4) {
        continue;
      }
      int val = ExprEvaluator.readSymbol(sym, s);
      if (sym.enumName != null && kb.enums().containsKey(sym.enumName)) {
        String label = kb.enums().get(sym.enumName).get(val);
        out.put(sym.name, label != null ? label + " (" + val + ")" : val);
      } else {
        out.put(sym.name, val);
      }
    }
    return out;
  }

  /** The exact per-frame inputs a branch executed (timeline part, padding, then part). */
  static List<TimelineParser.FrameInput> executedInputs(Spec spec, Branch b) {
    List<TimelineParser.FrameInput> in =
        b.timeline == null || b.timeline.isBlank() ? List.of() : TimelineParser.parse(b.timeline);
    List<TimelineParser.FrameInput> out = new ArrayList<>(b.framesRun);
    TimelineParser.FrameInput neutral = new TimelineParser.FrameInput(0, 0);
    for (int i = 0; i < b.framesA; i++) {
      out.add(i < in.size() ? in.get(i) : neutral);
    }
    if (b.framesB > 0) {
      List<TimelineParser.FrameInput> then = TimelineParser.parse(spec.then);
      for (int i = 0; i < b.framesB; i++) {
        out.add(then.get(i));
      }
    }
    return out;
  }

  /**
   * Runs an exact input sequence from a base state on a worker and returns the end state plus the
   * start-of-last-frame snapshot (for framebuffer regeneration). Used for handle commits.
   */
  Kept replayHeadless(
      Snes live, byte[] baseState, List<TimelineParser.FrameInput> inputs, int[][] frozen,
      boolean allowRomMismatch) {
    Snes ws = acquire(live);
    try {
      Worker wk = new Worker(ws, false);
      SaveState.load(ws, baseState, allowRomMismatch);
      ws.ppu.renderEnabled = false;
      ws.setDebugHooks(null);
      byte[] lastStart = null;
      for (int i = 0; i < inputs.size(); i++) {
        if (i == inputs.size() - 1) {
          applyFrozen(ws, frozen);
          lastStart = SaveState.save(ws);
          ws.setControllerMask(1, inputs.get(i).p1Mask());
          ws.setControllerMask(2, inputs.get(i).p2Mask());
          ws.runFrame();
          applyFrozen(ws, frozen);
          wk.lastP1 = inputs.get(i).p1Mask();
          wk.lastP2 = inputs.get(i).p2Mask();
        } else {
          wk.frame(inputs.get(i).p1Mask(), inputs.get(i).p2Mask(), frozen, false);
        }
      }
      ws.setControllerMask(1, 0);
      ws.setControllerMask(2, 0);
      Branch b = new Branch(-1, null);
      b.stateHash = ws.stateHashHex();
      b.framesRun = inputs.size();
      b.endFrame = ws.frames;
      return new Kept(b, SaveState.save(ws), lastStart, wk.lastP1, wk.lastP2);
    } finally {
      release(ws);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Selection and state retention
  // -----------------------------------------------------------------------------------------------

  /** Thread-safe incumbent tracking (commit target) and handle retention. */
  private static final class Selector {
    final Spec spec;
    final boolean keepCommit;
    Kept incumbent;
    final List<Kept> handles = new ArrayList<>();

    Selector(Spec spec, Result res) {
      this.spec = spec;
      this.keepCommit = spec.commit != CommitPolicy.NONE && "load".equals(spec.commitMode);
    }

    CommitPolicy effectivePolicy() {
      if (spec.commit == CommitPolicy.BEST && spec.stopOnFirstAccept) {
        return CommitPolicy.FIRST_ACCEPTED;
      }
      return spec.commit;
    }

    boolean qualifies(Branch b, CommitPolicy pol) {
      if (b == null) {
        return false;
      }
      if (pol == CommitPolicy.INDEX) {
        return spec.commitIndex != null && b.index == spec.commitIndex;
      }
      return b.accepted;
    }

    /** True when a is preferred over b under the best/first policy. */
    boolean beats(Branch a, Branch b, CommitPolicy pol) {
      if (b == null) {
        return true;
      }
      if (pol == CommitPolicy.BEST || pol == CommitPolicy.NONE) {
        if (a.score != null || b.score != null) {
          double sa = a.score == null ? (spec.minimize ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY) : a.score;
          double sb = b.score == null ? (spec.minimize ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY) : b.score;
          if (sa != sb) {
            return spec.minimize ? sa < sb : sa > sb;
          }
        }
      }
      return a.index < b.index;
    }

    synchronized void offer(Branch b, Worker wk) {
      CommitPolicy pol = effectivePolicy();
      if (keepCommit && qualifies(b, pol) && (incumbent == null || beats(b, incumbent.branch, pol))) {
        incumbent = keep(b, wk);
      }
      if (spec.keepHandles && b.accepted) {
        CommitPolicy hp = pol == CommitPolicy.INDEX || pol == CommitPolicy.NONE ? CommitPolicy.BEST : pol;
        if (handles.size() < spec.maxHandles) {
          handles.add(keep(b, wk));
        } else {
          int worst = 0;
          for (int i = 1; i < handles.size(); i++) {
            if (beats(handles.get(worst).branch, handles.get(i).branch, hp)) {
              worst = i;
            }
          }
          if (beats(b, handles.get(worst).branch, hp)) {
            handles.set(worst, keep(b, wk));
          }
        }
      }
    }

    private Kept keep(Branch b, Worker wk) {
      byte[] end = SaveState.save(wk.snes);
      byte[] start = wk.startLen > 0 ? Arrays.copyOf(wk.startBuf, wk.startLen) : null;
      return new Kept(b, end, start, wk.lastP1, wk.lastP2);
    }

    Integer selectedIndex(Branch[] all) {
      CommitPolicy pol = effectivePolicy();
      Branch best = null;
      for (Branch b : all) {
        if (b == null) {
          continue;
        }
        if (pol == CommitPolicy.INDEX) {
          if (qualifies(b, pol)) {
            return b.index;
          }
          continue;
        }
        if (b.accepted && (best == null || beats(b, best, pol == CommitPolicy.NONE ? CommitPolicy.BEST : pol))) {
          best = b;
        }
      }
      return best == null ? null : best.index;
    }

    Kept commitTarget(Integer selected) {
      if (selected == null || incumbent == null || incumbent.branch.index != selected) {
        return null;
      }
      return incumbent;
    }

    List<Kept> handles(Branch[] all) {
      List<Kept> out = new ArrayList<>();
      for (Kept k : handles) {
        if (all[k.branch.index] == k.branch) {
          out.add(k);
        }
      }
      out.sort((x, y) -> Integer.compare(x.branch.index, y.branch.index));
      return out;
    }
  }

  /** BranchView over a worker's end state. */
  private static final class View implements BranchView {
    final Branch b;
    final ExprEvaluator.Ctx ctx;

    View(Branch b, ExprEvaluator.Ctx ctx) {
      this.b = b;
      this.ctx = ctx;
    }

    @Override
    public int index() {
      return b.index;
    }

    @Override
    public String timeline() {
      return b.timeline;
    }

    @Override
    public int framesRun() {
      return b.framesRun;
    }

    @Override
    public boolean matched() {
      return b.matched;
    }

    @Override
    public boolean aborted() {
      return b.aborted;
    }

    @Override
    public long probe(String name) {
      Long v = b.probeNums.get(name);
      if (v == null) {
        throw new IllegalArgumentException("unknown probe '" + name + "'");
      }
      return v;
    }

    @Override
    public boolean hasProbe(String name) {
      return b.probeNums.containsKey(name);
    }

    @Override
    public int read8(int busAddr) {
      return ctx.snes.peek(busAddr & 0xFFFFFF) & 0xFF;
    }

    @Override
    public int read16(int busAddr) {
      return read8(busAddr) | (read8(busAddr + 1) << 8);
    }

    @Override
    public boolean evaluate(String expr) {
      return ExprEvaluator.test(expr, ctx);
    }

    @Override
    public long value(String expr) {
      return ExprEvaluator.value(expr, ctx);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Output
  // -----------------------------------------------------------------------------------------------

  static Map<String, Object> branchJson(Branch b, Spec spec) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("index", b.index);
    if (b.label != null) {
      m.put("label", b.label);
    }
    m.put("timeline", b.timeline);
    if (b.vars != null) {
      m.put("vars", b.vars);
    }
    m.put("frames_run", b.framesRun);
    m.put("end_frame", b.endFrame);
    if (spec.until != null) {
      m.put("matched", b.matched);
      if (b.matchFrame != null) {
        m.put("match_frame", b.matchFrame);
      }
    }
    if (spec.abortIf != null) {
      m.put("aborted", b.aborted);
      if (b.abortFrame != null) {
        m.put("abort_frame", b.abortFrame);
      }
    }
    if (b.cancelled) {
      m.put("cancelled", true);
    }
    m.put("state_hash", b.stateHash);
    if (b.sameAs != null) {
      m.put("same_as", b.sameAs);
    }
    if (!b.probes.isEmpty()) {
      m.put("probes", b.probes);
    }
    m.put("accepted", b.accepted);
    if (b.score != null) {
      m.put("score", b.score == Math.rint(b.score) && Math.abs(b.score) < 1e15 ? (Object) b.score.longValue() : b.score);
    }
    if (b.handle != null) {
      m.put("handle", b.handle);
    }
    if (b.symbols != null) {
      m.put("symbols", b.symbols);
    }
    if (spec.fields != null && !spec.fields.isEmpty()) {
      Map<String, Object> f = new LinkedHashMap<>();
      f.put("index", b.index);
      for (String k : spec.fields) {
        if (m.containsKey(k)) {
          f.put(k, m.get(k));
        }
      }
      return f;
    }
    return m;
  }

  /** Branch order for {@code top}: accepted first, then by the selection order. */
  static List<Branch> ordered(Result r, Spec spec) {
    List<Branch> list = new ArrayList<>();
    for (Branch b : r.branches) {
      if (b != null) {
        list.add(b);
      }
    }
    if (!spec.topExplicit && list.size() > AUTO_REPORT_LIMIT) {
      spec.top = AUTO_REPORT_LIMIT;
      r.truncated = true;
    }
    if (spec.top > 0) {
      list.sort((x, y) -> {
        if (x.accepted != y.accepted) {
          return x.accepted ? -1 : 1;
        }
        if (x.score != null || y.score != null) {
          double sx = x.score == null ? (spec.minimize ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY) : x.score;
          double sy = y.score == null ? (spec.minimize ? Double.POSITIVE_INFINITY : Double.NEGATIVE_INFINITY) : y.score;
          if (sx != sy) {
            return spec.minimize ? Double.compare(sx, sy) : Double.compare(sy, sx);
          }
        }
        return Integer.compare(x.index, y.index);
      });
      if (list.size() > spec.top) {
        list = new ArrayList<>(list.subList(0, spec.top));
      }
    }
    return list;
  }

  // -----------------------------------------------------------------------------------------------
  // Helpers
  // -----------------------------------------------------------------------------------------------

  static String str(Object o) {
    if (o == null) {
      return null;
    }
    String s = String.valueOf(o);
    return s.isBlank() ? null : s;
  }

  static int intOr(Object o, int def) {
    if (o instanceof Number n) {
      return n.intValue();
    }
    if (o != null) {
      try {
        return Integer.parseInt(String.valueOf(o).trim());
      } catch (NumberFormatException ignored) {
        // fall through
      }
    }
    return def;
  }
}
