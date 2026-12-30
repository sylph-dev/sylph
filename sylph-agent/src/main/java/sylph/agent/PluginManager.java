package sylph.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.regex.Pattern;
import sylph.plugin.Capabilities;
import sylph.plugin.PluginCancelledException;
import sylph.plugin.PluginContext;
import sylph.plugin.PluginPanel;
import sylph.plugin.PluginTool;
import sylph.plugin.SylphPlugin;

/**
 * Loads LLM-droppable plugin jars ({@code sylph/plugins/*.jar}, {@code kb/<slug>/plugins/*.jar}),
 * each in an isolated class loader that only sees {@code sylph.plugin.*} + the JDK, and exposes their
 * tools ({@code plugin_<id>_<tool>}) and web-console panels.
 *
 * <p>Threading: tool invocations and panel renders run on the calling (session-owning) thread;
 * registry mutation is synchronized; panel visibility and logs are lock-free so the web console can
 * read them while a long agent call holds the session.
 */
public final class PluginManager {

  public static final String TOOL_PREFIX = "plugin_";
  private static final Pattern ID_RE = Pattern.compile("[a-z0-9]{1,24}");
  private static final int MAX_LOG_LINES = 2000;
  private static final int MAX_CALL_DEPTH = 8;

  private final AgentSession session;
  private final Map<String, Loaded> plugins = new ConcurrentSkipListMap<>();
  private final Deque<Map<String, Object>> logs = new ArrayDeque<>();
  private long logSeq = 0;
  private volatile Set<String> visiblePanels = null; // null = use each panel's default visibility
  private final Map<String, PanelCache> panelCache = new java.util.concurrent.ConcurrentHashMap<>();
  private final ThreadLocal<CallFrame> currentCall = new ThreadLocal<>();

  static final class Loaded {
    final String id;
    final SylphPlugin plugin;
    final URLClassLoader loader;
    final Path sourceJar;
    final Path cachedJar;
    final Set<String> caps;
    final long loadedAtMillis = System.currentTimeMillis();
    final Map<String, PluginTool> tools = new LinkedHashMap<>();
    final Map<String, PluginPanel> panels = new LinkedHashMap<>();
    /** Open {@code ctx.openProbe()} sessions, closed automatically on unload / reload. */
    final List<ProbeManager.PluginProbe> probes = new ArrayList<>();
    ContextImpl ctx;

    Loaded(String id, SylphPlugin plugin, URLClassLoader loader, Path sourceJar, Path cachedJar, Set<String> caps) {
      this.id = id;
      this.plugin = plugin;
      this.loader = loader;
      this.sourceJar = sourceJar;
      this.cachedJar = cachedJar;
      this.caps = caps;
    }
  }

  private record CallFrame(Loaded plugin, long deadlineNanos, int depth, boolean readOnly) {}

  private static final class PanelCache {
    volatile long lastRenderNanos;
    volatile long rev;
    volatile String lastJson;
    volatile Map<String, Object> payload;
  }

  /** Parent loader for plugin jars: exposes ONLY the public plugin API + the JDK platform classes. */
  static final class ApiOnlyParentLoader extends ClassLoader {
    private final ClassLoader host;

    ApiOnlyParentLoader(ClassLoader host) {
      super("sylph-plugin-api", ClassLoader.getPlatformClassLoader());
      this.host = host;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (name.startsWith("sylph.plugin.")) {
        return host.loadClass(name);
      }
      return super.loadClass(name, resolve);
    }
  }

  PluginManager(AgentSession session) {
    this.session = session;
  }

  // ---------------------------------------------------------------------------------------------
  // Directories
  // ---------------------------------------------------------------------------------------------

  private static Path sylphRoot() {
    String root = System.getProperty("sylph.root");
    return (root != null && !root.isBlank()) ? Path.of(root) : Path.of(".");
  }

  public Path globalPluginDir() {
    return sylphRoot().resolve("plugins").toAbsolutePath().normalize();
  }

  public Path gamePluginDir() {
    if (session.kb() == null || session.kb().rootDir() == null) {
      return null;
    }
    return session.kb().rootDir().resolve("plugins").toAbsolutePath().normalize();
  }

  public List<Path> searchDirs() {
    List<Path> dirs = new ArrayList<>();
    dirs.add(globalPluginDir());
    Path g = gamePluginDir();
    if (g != null) {
      dirs.add(g);
    }
    return dirs;
  }

  private Path cacheDir() {
    return sylphRoot().resolve("build").resolve("plugin-cache").toAbsolutePath().normalize();
  }

  private boolean isAllowedLocation(Path p) {
    Path n = p.toAbsolutePath().normalize();
    for (Path d : searchDirs()) {
      if (n.startsWith(d)) {
        return true;
      }
    }
    return false;
  }

  /** Resolves a user-supplied jar/dir path: absolute, or relative to the game / global plugin dirs. */
  private Path resolveInPluginDirs(String raw, boolean mustExist) {
    Path p = Path.of(raw);
    if (p.isAbsolute()) {
      return p.normalize();
    }
    List<Path> candidates = new ArrayList<>();
    Path g = gamePluginDir();
    if (g != null) {
      candidates.add(g.resolve(raw));
    }
    candidates.add(globalPluginDir().resolve(raw));
    candidates.add(sylphRoot().resolve(raw));
    for (Path c : candidates) {
      if (Files.exists(c)) {
        return c.toAbsolutePath().normalize();
      }
    }
    if (mustExist) {
      throw new IllegalArgumentException("Not found in plugin dirs " + searchDirs() + ": " + raw);
    }
    return candidates.get(0).toAbsolutePath().normalize();
  }

  // ---------------------------------------------------------------------------------------------
  // Loading / unloading
  // ---------------------------------------------------------------------------------------------

  /** Loads every top-level {@code *.jar} in the plugin directories. Errors are collected, not thrown. */
  public synchronized Map<String, Object> loadAll() {
    List<Map<String, Object>> loaded = new ArrayList<>();
    List<Map<String, Object>> errors = new ArrayList<>();
    for (Path dir : searchDirs()) {
      if (!Files.isDirectory(dir)) {
        continue;
      }
      List<Path> jars;
      try (var s = Files.list(dir)) {
        jars = s.filter(p -> p.getFileName().toString().endsWith(".jar") && Files.isRegularFile(p)).sorted().toList();
      } catch (IOException e) {
        errors.add(Map.of("dir", dir.toString(), "error", String.valueOf(e.getMessage())));
        continue;
      }
      for (Path jar : jars) {
        try {
          loaded.addAll(loadJar(jar));
        } catch (Exception | LinkageError e) {
          String msg = describeThrowable(e);
          errors.add(Map.of("jar", jar.toString(), "error", msg));
          log("loader", "failed to load " + jar.getFileName() + ": " + msg);
        }
      }
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("loaded", loaded);
    out.put("errors", errors);
    out.put("search_dirs", searchDirs().stream().map(Path::toString).toList());
    return out;
  }

  /** Loads (or hot-reloads) every plugin provided by {@code jar}. */
  public synchronized List<Map<String, Object>> loadJar(Path jar) throws Exception {
    Path real = jar.toAbsolutePath().normalize();
    if (!Files.isRegularFile(real)) {
      throw new IllegalArgumentException("Plugin jar not found: " + real);
    }
    if (!isAllowedLocation(real)) {
      throw new SecurityException("Plugin jars may only be loaded from " + searchDirs() + " (got " + real + ")");
    }
    for (Loaded l : List.copyOf(plugins.values())) {
      if (l.sourceJar.equals(real)) {
        unloadInternal(l, "reload");
      }
    }
    Files.createDirectories(cacheDir());
    String base = real.getFileName().toString().replaceFirst("\\.jar$", "");
    Path cached = cacheDir().resolve(base + "-" + System.nanoTime() + ".jar");
    Files.copy(real, cached, StandardCopyOption.REPLACE_EXISTING);
    URLClassLoader cl = new URLClassLoader(
        "sylph-plugin:" + real.getFileName(),
        new URL[] {cached.toUri().toURL()},
        new ApiOnlyParentLoader(SylphPlugin.class.getClassLoader()));
    List<Map<String, Object>> out = new ArrayList<>();
    List<Loaded> added = new ArrayList<>();
    try {
      List<SylphPlugin> found = new ArrayList<>();
      for (SylphPlugin p : ServiceLoader.load(SylphPlugin.class, cl)) {
        found.add(p);
      }
      if (found.isEmpty()) {
        throw new IllegalArgumentException(
            "No provider in META-INF/services/sylph.plugin.SylphPlugin inside " + real.getFileName());
      }
      for (SylphPlugin p : found) {
        String id = String.valueOf(p.id());
        if (!ID_RE.matcher(id).matches()) {
          throw new IllegalArgumentException("Plugin id must match [a-z0-9]{1,24}: '" + id + "'");
        }
        if (plugins.containsKey(id)) {
          throw new IllegalStateException("Plugin id '" + id + "' is already loaded from " + plugins.get(id).sourceJar);
        }
        Loaded l = new Loaded(id, p, cl, real, cached, normalizeCaps(p.capabilities()));
        l.ctx = new ContextImpl(this, l);
        runContained(l, false, () -> {
          p.onLoad(l.ctx);
          return null;
        });
        List<PluginTool> tools = p.tools();
        if (tools != null) {
          for (PluginTool t : tools) {
            l.tools.put(t.name(), t);
          }
        }
        List<PluginPanel> panels = p.panels();
        if (panels != null) {
          for (PluginPanel pp : panels) {
            l.panels.put(pp.id(), pp);
          }
        }
        plugins.put(id, l);
        added.add(l);
        out.add(describe(l));
        log(id, "loaded v" + p.version() + " from " + real.getFileName() + " (" + l.tools.size() + " tools, "
            + l.panels.size() + " panels, caps=" + l.caps + ")");
      }
    } catch (Throwable e) {
      for (Loaded l : added) {
        plugins.remove(l.id);
      }
      closeQuietly(cl);
      deleteQuietly(cached);
      if (e instanceof Exception ex) {
        throw ex;
      }
      if (e instanceof OutOfMemoryError oom) {
        throw oom;
      }
      throw new IllegalStateException(
          (e instanceof java.util.ServiceConfigurationError ? "Invalid plugin service declaration: " : "")
              + describeThrowable(e), e);
    }
    return out;
  }

  public synchronized Map<String, Object> unload(String id) {
    Loaded l = plugins.get(id);
    if (l == null) {
      throw new IllegalArgumentException("Plugin not loaded: " + id);
    }
    unloadInternal(l, "unload");
    return Map.of("unloaded", id);
  }

  public synchronized Map<String, Object> reload(String id) throws Exception {
    Loaded l = plugins.get(id);
    if (l == null) {
      throw new IllegalArgumentException("Plugin not loaded: " + id);
    }
    List<Map<String, Object>> res = loadJar(l.sourceJar);
    return Map.of("reloaded", res);
  }

  public synchronized void unloadAll() {
    for (Loaded l : List.copyOf(plugins.values())) {
      unloadInternal(l, "shutdown");
    }
  }

  private void unloadInternal(Loaded l, String why) {
    try {
      runContained(l, false, () -> {
        l.plugin.onUnload();
        return null;
      });
    } catch (Exception e) {
      log(l.id, "onUnload failed: " + describeThrowable(e));
    }
    synchronized (l.probes) {
      for (ProbeManager.PluginProbe p : List.copyOf(l.probes)) {
        try {
          p.close();
        } catch (RuntimeException ignored) {
          // best effort
        }
      }
      l.probes.clear();
    }
    plugins.remove(l.id);
    panelCache.keySet().removeIf(k -> k.startsWith(l.id + "."));
    boolean loaderShared = plugins.values().stream().anyMatch(o -> o.loader == l.loader);
    if (!loaderShared) {
      closeQuietly(l.loader);
      deleteQuietly(l.cachedJar);
    }
    log(l.id, why + " (" + l.sourceJar.getFileName() + ")");
  }

  private static Set<String> normalizeCaps(Set<String> requested) {
    Set<String> caps = new LinkedHashSet<>();
    caps.add(Capabilities.READ);
    if (requested != null) {
      for (String c : requested) {
        if (c != null) {
          caps.add(c.trim().toLowerCase(Locale.ROOT));
        }
      }
    }
    return caps;
  }

  private static void closeQuietly(URLClassLoader cl) {
    try {
      cl.close();
    } catch (IOException ignored) {
      // best effort
    }
  }

  private static void deleteQuietly(Path p) {
    try {
      Files.deleteIfExists(p);
    } catch (IOException ignored) {
      // best effort
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Tool routing
  // ---------------------------------------------------------------------------------------------

  private record Resolved(Loaded plugin, PluginTool tool) {}

  private Resolved resolve(String name) {
    if (name == null || plugins.isEmpty()) {
      return null;
    }
    String n = name.trim();
    String id;
    String tool;
    if (n.startsWith(TOOL_PREFIX)) {
      String rest = n.substring(TOOL_PREFIX.length());
      int us = rest.indexOf('_');
      if (us <= 0) {
        return null;
      }
      id = rest.substring(0, us);
      tool = rest.substring(us + 1);
    } else if (n.startsWith("plugin.") || n.startsWith("plugin:")) {
      String rest = n.substring(7);
      int sep = indexOfSep(rest);
      if (sep <= 0) {
        return null;
      }
      id = rest.substring(0, sep);
      tool = rest.substring(sep + 1);
    } else {
      int sep = indexOfSep(n);
      if (sep <= 0) {
        return null;
      }
      id = n.substring(0, sep);
      tool = n.substring(sep + 1);
    }
    Loaded l = plugins.get(id);
    if (l == null) {
      return null;
    }
    PluginTool t = l.tools.get(tool);
    return t == null ? null : new Resolved(l, t);
  }

  private static int indexOfSep(String s) {
    int dot = s.indexOf('.');
    int colon = s.indexOf(':');
    if (dot < 0) return colon;
    if (colon < 0) return dot;
    return Math.min(dot, colon);
  }

  public boolean isPluginTool(String name) {
    return resolve(name) != null;
  }

  public static String toolName(String pluginId, String tool) {
    return TOOL_PREFIX + pluginId + "_" + tool;
  }

  /** Invokes a plugin tool with crash containment, cancellation and optional {@code _timeout_s}. */
  public Map<String, Object> invoke(String name, Map<String, Object> args) {
    Resolved r = resolve(name);
    if (r == null) {
      throw new IllegalArgumentException("Unknown plugin tool: " + name);
    }
    Map<String, Object> a = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
    Object to = a.remove("_timeout_s");
    long deadline = (to instanceof Number n && n.doubleValue() > 0)
        ? System.nanoTime() + (long) (n.doubleValue() * 1e9)
        : 0L;
    // Plugin log lines emitted during this call are attached to the result ("plugin_log", last N;
    // "_log": false disables, "_log": N sets N) and their tail is appended to error messages.
    Object logOpt = a.remove("_log");
    int logLines = Boolean.FALSE.equals(logOpt) ? 0 : (logOpt instanceof Number ln ? Math.max(0, ln.intValue()) : 40);
    long seq0;
    synchronized (logs) {
      seq0 = logSeq;
    }
    String pid = r.plugin().id;
    try {
      Map<String, Object> res = runContained(r.plugin(), false, deadline, () -> r.tool().handler().call(a));
      Map<String, Object> out = res == null ? new LinkedHashMap<>() : res;
      if (logLines > 0 && !out.containsKey("plugin_log")) {
        List<String> lines = logLinesSince(seq0, pid, logLines);
        if (!lines.isEmpty()) {
          try {
            out.put("plugin_log", lines);
          } catch (UnsupportedOperationException immutable) {
            out = new LinkedHashMap<>(out);
            out.put("plugin_log", lines);
          }
        }
      }
      return out;
    } catch (PluginCancelledException e) {
      throw new IllegalStateException(
          "plugin_" + pid + "_" + r.tool().name() + " cancelled: " + e.getMessage() + logTail(seq0, pid));
    } catch (SecurityException e) {
      throw e;
    } catch (IllegalArgumentException e) {
      String tail = logTail(seq0, pid);
      throw tail.isEmpty() ? e : new IllegalArgumentException(e.getMessage() + tail, e);
    } catch (RuntimeException e) {
      String tail = logTail(seq0, pid);
      throw tail.isEmpty() ? e : new IllegalStateException(e.getMessage() + tail, e);
    } catch (Exception e) {
      throw new IllegalStateException("plugin_" + pid + "_" + r.tool().name() + " failed: "
          + describeThrowable(e) + logTail(seq0, pid), e);
    }
  }

  /** Messages logged by {@code plugin} after sequence number {@code since} (last {@code max}). */
  List<String> logLinesSince(long since, String plugin, int max) {
    List<String> out = new ArrayList<>();
    synchronized (logs) {
      for (Map<String, Object> l : logs) {
        if (((Number) l.get("seq")).longValue() <= since || !plugin.equals(l.get("plugin"))) {
          continue;
        }
        out.add(String.valueOf(l.get("message")));
      }
    }
    return out.size() <= max ? out : new ArrayList<>(out.subList(out.size() - max, out.size()));
  }

  private String logTail(long since, String plugin) {
    List<String> lines = logLinesSince(since, plugin, 8);
    if (lines.isEmpty()) {
      return "";
    }
    return "\n[plugin log tail] " + String.join("\n  ", lines);
  }

  /** Deadline (System.nanoTime) of the current plugin call, or 0 when none. */
  long currentDeadlineNanos() {
    CallFrame f = currentCall.get();
    return f == null ? 0L : f.deadlineNanos();
  }

  private interface ContainedCall<T> {
    T run() throws Exception;
  }

  private <T> T runContained(Loaded l, boolean readOnly, ContainedCall<T> body) throws Exception {
    return runContained(l, readOnly, 0L, body);
  }

  private <T> T runContained(Loaded l, boolean readOnly, long deadline, ContainedCall<T> body) throws Exception {
    CallFrame parent = currentCall.get();
    int depth = parent == null ? 1 : parent.depth() + 1;
    if (depth > MAX_CALL_DEPTH) {
      throw new IllegalStateException("Plugin call depth exceeded (" + MAX_CALL_DEPTH + ")");
    }
    long effDeadline = deadline != 0L ? deadline : (parent != null ? parent.deadlineNanos() : 0L);
    boolean ro = readOnly || (parent != null && parent.readOnly());
    currentCall.set(new CallFrame(l, effDeadline, depth, ro));
    Thread t = Thread.currentThread();
    ClassLoader prevTccl = t.getContextClassLoader();
    t.setContextClassLoader(l.loader);
    try {
      return body.run();
    } catch (PluginCancelledException | SecurityException e) {
      throw e;
    } catch (OutOfMemoryError e) {
      throw e;
    } catch (Exception e) {
      log(l.id, "error: " + describeThrowable(e));
      throw e;
    } catch (Throwable e) {
      log(l.id, "fatal: " + describeThrowable(e));
      throw new IllegalStateException(describeThrowable(e), e);
    } finally {
      t.setContextClassLoader(prevTccl);
      if (parent == null) {
        currentCall.remove();
      } else {
        currentCall.set(parent);
      }
    }
  }

  boolean isCurrentCallCancelled() {
    if (session.isCancelRequested()) {
      return true;
    }
    CallFrame f = currentCall.get();
    return f != null && f.deadlineNanos() != 0L && System.nanoTime() > f.deadlineNanos();
  }

  boolean isCurrentCallReadOnly() {
    CallFrame f = currentCall.get();
    return f != null && f.readOnly();
  }

  /** Capability a built-in tool needs when called from plugin code. */
  static String requiredCapability(String tool, Map<String, Object> args) {
    String n = tool == null ? "" : tool.trim().toLowerCase(Locale.ROOT);
    if (n.startsWith(TOOL_PREFIX) || n.contains(".")) {
      return Capabilities.READ; // other plugin tools enforce their own capabilities
    }
    if (!n.startsWith("sylph_")) {
      n = "sylph_" + n;
    }
    String op = args != null && args.get("op") != null ? String.valueOf(args.get("op")).trim().toLowerCase(Locale.ROOT) : "";
    return switch (n) {
      case "sylph_poke", "sylph_freeze", "sylph_cmd" -> Capabilities.WRITE;
      case "sylph_mem" -> ("write".equals(op) || "poke".equals(op) || "set".equals(op)
          || (args != null && (args.containsKey("value") || args.containsKey("values")
              || args.containsKey("hex") || args.containsKey("base64"))))
          ? Capabilities.WRITE : Capabilities.READ;
      case "sylph_reload_rom" -> Capabilities.STATE;
      case "sylph_probe", "sylph_exec" -> Capabilities.PROBE;
      case "sylph_mode" -> "examine".equalsIgnoreCase(String.valueOf(args == null ? "" : args.get("mode")))
          ? Capabilities.WRITE : Capabilities.READ;
      case "sylph_step", "sylph_run_until", "sylph_sim", "sylph_simulate", "sylph_plan", "sylph_reach" ->
          Capabilities.STEP;
      case "sylph_perf", "sylph_turbo", "sylph_speed" ->
          (op.isEmpty() || "get".equals(op) || "status".equals(op)) ? Capabilities.READ : Capabilities.STEP;
      case "sylph_state" -> ("list".equals(op) || "list_slots".equals(op) || "list_sessions".equals(op))
          ? Capabilities.READ : Capabilities.STATE;
      case "sylph_kb" -> (op.isEmpty() || "query".equals(op) || "get_ui".equals(op) || "list_rom_labels".equals(op))
          ? Capabilities.READ : Capabilities.KB;
      case "sylph_rom_map", "sylph_rommap" -> (op.isEmpty() || "get".equals(op) || "list_manual".equals(op)
          || (("find_pointer_tables".equals(op) || "find_ptrs".equals(op) || "reverse_pointers".equals(op))
              && !Boolean.TRUE.equals(args == null ? null : args.get("apply"))))
          ? Capabilities.READ : Capabilities.KB;
      case "sylph_prescan", "sylph_static_scan", "sylph_extract", "sylph_export_assets", "sylph_export_java",
          "sylph_java_export" -> Capabilities.KB;
      case "sylph_text", "sylph_script", "sylph_strings" -> "configure".equals(op) ? Capabilities.KB : Capabilities.READ;
      case "sylph_plugin" -> ("list".equals(op) || "logs".equals(op) || "panels".equals(op) || op.isEmpty())
          ? Capabilities.READ : "forbidden";
      case "sylph_lockstep", "sylph_regions" ->
          (op.isEmpty() || "status".equals(op) || "get".equals(op) || "regions".equals(op))
              ? Capabilities.READ : "forbidden";
      default -> Capabilities.READ;
    };
  }

  // ---------------------------------------------------------------------------------------------
  // Panels
  // ---------------------------------------------------------------------------------------------

  public List<Map<String, Object>> listPanels() {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Loaded l : plugins.values()) {
      for (PluginPanel p : l.panels.values()) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", l.id + "." + p.id());
        m.put("plugin", l.id);
        m.put("id", p.id());
        m.put("title", p.title());
        m.put("slot", p.slot().name().toLowerCase(Locale.ROOT));
        m.put("default_visible", p.defaultVisible());
        m.put("refresh_ms", p.refreshMs());
        out.add(m);
      }
    }
    return out;
  }

  public Set<String> visiblePanels() {
    Set<String> v = visiblePanels;
    if (v != null) {
      return Set.copyOf(v);
    }
    Set<String> d = new LinkedHashSet<>();
    for (Loaded l : plugins.values()) {
      for (PluginPanel p : l.panels.values()) {
        if (p.defaultVisible()) {
          d.add(l.id + "." + p.id());
        }
      }
    }
    return d;
  }

  /** Set by the web console (lock-free). Hidden panels are never rendered. */
  public void setVisiblePanels(Collection<String> keys) {
    this.visiblePanels = keys == null ? null : java.util.Collections.unmodifiableSet(new LinkedHashSet<>(keys));
  }

  /**
   * Renders the visible panels whose refresh interval elapsed (cached otherwise). Called on the
   * emulation thread by the viewer when it publishes a sample. Returns key -> {rev, title, slot, data}.
   */
  public Map<String, Object> renderPanelsForViewer() {
    if (plugins.isEmpty()) {
      return Map.of();
    }
    Set<String> visible = visiblePanels();
    if (visible.isEmpty()) {
      return Map.of();
    }
    long now = System.nanoTime();
    Map<String, Object> out = new LinkedHashMap<>();
    for (Loaded l : plugins.values()) {
      for (PluginPanel p : l.panels.values()) {
        String key = l.id + "." + p.id();
        if (!visible.contains(key)) {
          continue;
        }
        PanelCache c = panelCache.computeIfAbsent(key, k -> new PanelCache());
        if (c.payload == null || now - c.lastRenderNanos >= p.refreshMs() * 1_000_000L) {
          refreshPanel(l, p, c, now);
        }
        out.put(key, panelEnvelope(l, p, c));
      }
    }
    return out;
  }

  private void refreshPanel(Loaded l, PluginPanel p, PanelCache c, long now) {
    Map<String, Object> data;
    try {
      data = runContained(l, true, p.renderer()::render);
      if (data == null) {
        data = Map.of("sections", List.of());
      }
    } catch (Exception e) {
      data = Map.of("error", describeThrowable(e));
    }
    c.lastRenderNanos = now;
    String json = JsonUtil.toJson(data);
    if (!json.equals(c.lastJson)) {
      c.lastJson = json;
      c.payload = data;
      c.rev++;
    }
  }

  private static Map<String, Object> panelEnvelope(Loaded l, PluginPanel p, PanelCache c) {
    Map<String, Object> e = new LinkedHashMap<>();
    e.put("rev", c.rev);
    e.put("title", p.title());
    e.put("slot", p.slot().name().toLowerCase(Locale.ROOT));
    e.put("data", c.payload);
    return e;
  }

  /** Makes every visible panel re-render at the next viewer sample (e.g. after a state load). */
  public void invalidatePanelTimers() {
    for (PanelCache c : panelCache.values()) {
      c.lastRenderNanos = 0L;
    }
  }

  /** Forces a render of one panel (agents / tests). */
  public Map<String, Object> renderPanelNow(String key) {
    int dot = key == null ? -1 : key.indexOf('.');
    if (dot <= 0) {
      throw new IllegalArgumentException("Panel key must be '<plugin>.<panel>'");
    }
    Loaded l = plugins.get(key.substring(0, dot));
    PluginPanel p = l == null ? null : l.panels.get(key.substring(dot + 1));
    if (p == null) {
      throw new IllegalArgumentException("Unknown panel: " + key);
    }
    PanelCache c = panelCache.computeIfAbsent(key, k -> new PanelCache());
    refreshPanel(l, p, c, System.nanoTime());
    return panelEnvelope(l, p, c);
  }

  // ---------------------------------------------------------------------------------------------
  // Introspection, logs, MCP
  // ---------------------------------------------------------------------------------------------

  public boolean hasPlugins() {
    return !plugins.isEmpty();
  }

  private Map<String, Object> describe(Loaded l) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("id", l.id);
    m.put("version", l.plugin.version());
    m.put("description", l.plugin.description());
    m.put("jar", l.sourceJar.toString());
    m.put("capabilities", List.copyOf(l.caps));
    List<String> toolNames = new ArrayList<>();
    for (String t : l.tools.keySet()) {
      toolNames.add(toolName(l.id, t));
    }
    m.put("tools", toolNames);
    m.put("panels", l.panels.keySet().stream().map(p -> l.id + "." + p).toList());
    m.put("loaded_at_ms", l.loadedAtMillis);
    return m;
  }

  public List<Map<String, Object>> mcpToolDefinitions() {
    List<Map<String, Object>> out = new ArrayList<>();
    for (Loaded l : plugins.values()) {
      for (PluginTool t : l.tools.values()) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", toolName(l.id, t.name()));
        def.put("description", "[plugin " + l.id + "] " + t.summary());
        def.put("inputSchema", t.inputSchema());
        out.add(def);
      }
    }
    return out;
  }

  public Map<String, Object> toolHelp(String name) {
    Resolved r = resolve(name);
    if (r == null) {
      return null;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("found", true);
    m.put("name", toolName(r.plugin().id, r.tool().name()));
    m.put("aliases", List.of(r.plugin().id + "." + r.tool().name(), "plugin." + r.plugin().id + "." + r.tool().name()));
    m.put("category", "Plugin (" + r.plugin().id + " v" + r.plugin().plugin.version() + ")");
    m.put("summary", r.tool().summary());
    m.put("input_schema", r.tool().inputSchema());
    m.put("capabilities", List.copyOf(r.plugin().caps));
    return m;
  }

  void log(String plugin, String message) {
    Map<String, Object> line = new LinkedHashMap<>();
    synchronized (logs) {
      line.put("seq", ++logSeq);
      line.put("ts_ms", System.currentTimeMillis());
      line.put("plugin", plugin);
      line.put("message", message);
      logs.addLast(line);
      while (logs.size() > MAX_LOG_LINES) {
        logs.removeFirst();
      }
    }
    System.err.println("[plugin:" + plugin + "] " + message);
  }

  /** Lock-free (w.r.t. the session) log tail. */
  public Map<String, Object> logs(long since, int limit, String pluginFilter) {
    List<Map<String, Object>> out = new ArrayList<>();
    long last;
    synchronized (logs) {
      last = logSeq;
      for (Map<String, Object> l : logs) {
        if (((Number) l.get("seq")).longValue() <= since) continue;
        if (pluginFilter != null && !pluginFilter.isBlank() && !pluginFilter.equals(l.get("plugin"))) continue;
        out.add(l);
      }
    }
    if (out.size() > limit) {
      out = new ArrayList<>(out.subList(out.size() - limit, out.size()));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("last_seq", last);
    m.put("lines", out);
    return m;
  }

  // ---------------------------------------------------------------------------------------------
  // `sylph_plugin` tool
  // ---------------------------------------------------------------------------------------------

  public Map<String, Object> op(Map<String, Object> args) throws Exception {
    String op = args.get("op") == null ? "list" : String.valueOf(args.get("op")).trim().toLowerCase(Locale.ROOT);
    switch (op) {
      case "list" -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("plugins", plugins.values().stream().map(this::describe).toList());
        List<Map<String, Object>> available = new ArrayList<>();
        for (Path d : searchDirs()) {
          if (!Files.isDirectory(d)) continue;
          try (var s = Files.list(d)) {
            for (Path p : s.sorted().toList()) {
              String fn = p.getFileName().toString();
              boolean loaded = plugins.values().stream().anyMatch(l -> l.sourceJar.equals(p.toAbsolutePath().normalize()));
              if (fn.endsWith(".jar")) {
                available.add(Map.of("jar", p.toString(), "loaded", loaded));
              } else if (Files.isDirectory(p) && (Files.exists(p.resolve("plugin.properties")) || Files.isDirectory(p.resolve("src")))) {
                available.add(Map.of("source_dir", p.toString(), "build_with", "sylph_plugin(op='build', dir='" + fn + "')"));
              }
            }
          }
        }
        m.put("available", available);
        m.put("search_dirs", searchDirs().stream().map(Path::toString).toList());
        m.put("panels", listPanels());
        return m;
      }
      case "load" -> {
        Object path = args.getOrDefault("path", args.get("jar"));
        if (path == null || "all".equalsIgnoreCase(String.valueOf(path))) {
          return loadAll();
        }
        return Map.of("loaded", loadJar(resolveInPluginDirs(String.valueOf(path), true)));
      }
      case "reload" -> {
        String id = String.valueOf(args.getOrDefault("id", args.get("plugin")));
        if ("all".equalsIgnoreCase(id) || "null".equals(id)) {
          unloadAll();
          return loadAll();
        }
        return reload(id);
      }
      case "unload" -> {
        return unload(String.valueOf(args.getOrDefault("id", args.get("plugin"))));
      }
      case "logs" -> {
        long since = args.get("since") instanceof Number n ? n.longValue() : 0L;
        int limit = args.get("limit") instanceof Number n ? Math.max(1, Math.min(2000, n.intValue())) : 200;
        return logs(since, limit, args.get("plugin") == null ? null : String.valueOf(args.get("plugin")));
      }
      case "panels" -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("panels", listPanels());
        m.put("visible", List.copyOf(visiblePanels()));
        return m;
      }
      case "render" -> {
        return renderPanelNow(String.valueOf(args.getOrDefault("panel", args.get("key"))));
      }
      case "new", "scaffold" -> {
        String id = String.valueOf(args.get("id"));
        boolean global = Boolean.TRUE.equals(args.get("global"));
        Path base = (global || gamePluginDir() == null) ? globalPluginDir() : gamePluginDir();
        Path dir = PluginBuilder.scaffold(base, id);
        return Map.of("created", dir.toString(), "next", "sylph_plugin(op='build', dir='" + id + "')");
      }
      case "build" -> {
        Object dirArg = args.getOrDefault("dir", args.get("path"));
        if (dirArg == null) {
          throw new IllegalArgumentException("build requires 'dir' (plugin source directory)");
        }
        Path dir = resolveInPluginDirs(String.valueOf(dirArg), true);
        if (!isAllowedLocation(dir)) {
          throw new SecurityException("Plugin sources must live under " + searchDirs());
        }
        Path outJar = dir.getParent().resolve(dir.getFileName() + ".jar");
        Map<String, Object> res = new LinkedHashMap<>(PluginBuilder.build(dir, outJar));
        if (!Boolean.FALSE.equals(args.get("load"))) {
          res.put("loaded", loadJar(outJar));
        }
        return res;
      }
      default -> throw new IllegalArgumentException(
          "Unknown sylph_plugin op '" + op + "'. Valid ops: list, load, reload, unload, logs, panels, render, new, build");
    }
  }

  static String describeThrowable(Throwable t) {
    Throwable root = t;
    while (root.getCause() != null && root.getCause() != root
        && (root instanceof java.lang.reflect.InvocationTargetException || root.getMessage() == null)) {
      root = root.getCause();
    }
    StringBuilder sb = new StringBuilder(root.getClass().getSimpleName());
    if (root.getMessage() != null) {
      sb.append(": ").append(root.getMessage());
    }
    StackTraceElement[] st = root.getStackTrace();
    int shown = 0;
    for (StackTraceElement e : st) {
      if (e.getClassName().startsWith("sylph.agent.") || e.getClassName().startsWith("java.")) continue;
      sb.append(shown == 0 ? " @ " : " <- ").append(e.getClassName()).append('.').append(e.getMethodName())
          .append(':').append(e.getLineNumber());
      if (++shown >= 3) break;
    }
    return sb.toString();
  }

  // ---------------------------------------------------------------------------------------------
  // PluginContext implementation
  // ---------------------------------------------------------------------------------------------

  static final class ContextImpl implements PluginContext {
    private final PluginManager mgr;
    private final Loaded loaded;

    ContextImpl(PluginManager mgr, Loaded loaded) {
      this.mgr = mgr;
      this.loaded = loaded;
    }

    private AgentSession s() {
      return mgr.session;
    }

    @Override
    public String pluginId() {
      return loaded.id;
    }

    @Override
    public String gameSlug() {
      return s().kb() != null ? s().kb().slug() : "";
    }

    @Override
    public String romTitle() {
      return s().snes().cart.header != null ? s().snes().cart.header.name : "";
    }

    @Override
    public String romSha256() {
      return s().snes().cart.header != null ? s().snes().cart.header.sha256 : "";
    }

    @Override
    public Path dataDir() {
      Path base = mgr.gamePluginDir() != null ? mgr.gamePluginDir() : mgr.globalPluginDir();
      Path d = base.resolve(loaded.id).resolve("data");
      try {
        Files.createDirectories(d);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      return d;
    }

    @Override
    public Map<String, Object> call(String tool, Map<String, Object> args) {
      checkCancelled();
      String need = requiredCapability(tool, args);
      if ("forbidden".equals(need)) {
        throw new SecurityException("Plugins may not call " + tool + " with these arguments");
      }
      if (mgr.isCurrentCallReadOnly() && !Capabilities.READ.equals(need)) {
        throw new SecurityException("Panel renderers are read-only; '" + tool + "' requires '" + need + "'");
      }
      if (!loaded.caps.contains(need)) {
        throw new SecurityException("Plugin '" + loaded.id + "' lacks capability '" + need + "' required by '" + tool
            + "' (declare it in capabilities())");
      }
      if (args != null && (args.get("from_slot") != null || args.get("commit_handle") != null)
          && tool != null && tool.toLowerCase(Locale.ROOT).contains("sim") && !loaded.caps.contains(Capabilities.STATE)) {
        throw new SecurityException("Plugin '" + loaded.id + "' needs capability 'state' for sylph_sim from_slot/commit_handle");
      }
      Map<String, Object> a = args == null ? new LinkedHashMap<>() : new LinkedHashMap<>(args);
      try {
        Map<String, Object> res = JsonLinesCli.dispatchTool(s(), tool, a);
        if (Boolean.TRUE.equals(res.get("cancelled"))) {
          throw new PluginCancelledException("cancel requested during " + tool);
        }
        return res;
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public int frame() {
      return s().snes().frames;
    }

    @Override
    public int read8(int busAddr) {
      return s().snes().peek(busAddr & 0xFFFFFF) & 0xFF;
    }

    @Override
    public int read16(int busAddr) {
      return read8(busAddr) | (read8(busAddr + 1) << 8);
    }

    @Override
    public int read24(int busAddr) {
      return read16(busAddr) | (read8(busAddr + 2) << 16);
    }

    @Override
    public byte[] readWram(int offset, int length) {
      byte[] ram = s().snes().ram;
      int len = Math.max(0, Math.min(length, 0x20000));
      byte[] out = new byte[len];
      for (int i = 0; i < len; i++) {
        out[i] = ram[(offset + i) & 0x1FFFF];
      }
      return out;
    }

    @Override
    public byte[] readRom(int romOffset, int length) {
      byte[] rom = s().snes().cart.physicalRom();
      int start = Math.max(0, Math.min(romOffset, rom.length));
      int end = Math.max(start, Math.min(rom.length, romOffset + Math.max(0, length)));
      return java.util.Arrays.copyOfRange(rom, start, end);
    }

    @Override
    public int physicalRomSize() {
      return s().snes().cart.physicalRomSize;
    }

    @Override
    public int romOffsetOf(int busAddr) {
      return s().snes().cart.toRomOffset((busAddr >>> 16) & 0xFF, busAddr & 0xFFFF);
    }

    @Override
    public Map<String, Integer> symbols() {
      return s().currentSymbolValues();
    }

    @Override
    public boolean evaluate(String condition) {
      return ConditionEvaluator.evaluate(condition, s().snes(), s().snes().ram, s().lastStepEvents(), s().kb());
    }

    @Override
    public long value(String expr) {
      return ConditionEvaluator.value(expr, s().snes(), s().kb());
    }

    @Override
    public sylph.plugin.SimResult simulate(sylph.plugin.SimRequest request) {
      checkCancelled();
      java.util.Objects.requireNonNull(request, "request");
      if (mgr.isCurrentCallReadOnly()) {
        throw new SecurityException("Panel renderers are read-only; simulate() requires '" + Capabilities.STEP + "'");
      }
      if (!loaded.caps.contains(Capabilities.STEP)) {
        throw new SecurityException("Plugin '" + loaded.id + "' lacks capability '" + Capabilities.STEP
            + "' required by simulate() (declare it in capabilities())");
      }
      Map<String, Object> args = request.toArgs();
      if ((args.get("from_slot") != null || args.get("commit_handle") != null)
          && !loaded.caps.contains(Capabilities.STATE)) {
        throw new SecurityException("Plugin '" + loaded.id + "' needs capability 'state' for simulate() fromSlot");
      }
      long deadline = mgr.currentDeadlineNanos();
      java.util.function.BooleanSupplier timedOut = deadline == 0L ? null : () -> System.nanoTime() > deadline;
      sylph.plugin.SimResult r = s().simulateTyped(request, timedOut);
      if (Boolean.TRUE.equals(r.raw().get("cancelled"))) {
        throw new PluginCancelledException(
            s().isCancelRequested() ? "cancel requested during simulate()" : "_timeout_s exceeded during simulate()");
      }
      return r;
    }

    @Override
    public boolean tainted() {
      return s().isTainted();
    }

    private static final int MAX_PLUGIN_PROBES = 16;

    @Override
    public sylph.plugin.ProbeSession openProbe() {
      return openProbeFrom("live");
    }

    @Override
    public sylph.plugin.ProbeSession openProbe(String slot) {
      if (slot == null || slot.isBlank()) {
        throw new IllegalArgumentException("openProbe(slot): slot name is required (use openProbe() for live state)");
      }
      return openProbeFrom("slot:" + slot.trim());
    }

    private sylph.plugin.ProbeSession openProbeFrom(String from) {
      checkCancelled();
      if (mgr.isCurrentCallReadOnly()) {
        throw new SecurityException("Panel renderers are read-only; openProbe() is not available");
      }
      if (!loaded.caps.contains(Capabilities.PROBE)) {
        throw new SecurityException("Plugin '" + loaded.id + "' lacks capability '" + Capabilities.PROBE
            + "' required by openProbe() (declare it in capabilities())");
      }
      synchronized (loaded.probes) {
        loaded.probes.removeIf(ProbeManager.PluginProbe::isClosed);
        if (loaded.probes.size() >= MAX_PLUGIN_PROBES) {
          throw new IllegalStateException("Plugin '" + loaded.id + "' already has " + loaded.probes.size()
              + " open ProbeSessions (max " + MAX_PLUGIN_PROBES + "); close() some first");
        }
      }
      ProbeManager pm = s().probes();
      sylph.debug.exec.ExecSession exec = pm.openExec(from);
      ProbeManager.PluginProbe[] holder = new ProbeManager.PluginProbe[1];
      ProbeManager.PluginProbe probe = new ProbeManager.PluginProbe(exec, ProbeManager.normalizeFrom(from),
          pm.cancelSupplier(), () -> {
            synchronized (loaded.probes) {
              loaded.probes.remove(holder[0]);
            }
          });
      holder[0] = probe;
      synchronized (loaded.probes) {
        loaded.probes.add(probe);
      }
      return probe;
    }

    @Override
    public void log(String message) {
      mgr.log(loaded.id, message);
    }

    @Override
    public boolean isCancelled() {
      return mgr.isCurrentCallCancelled();
    }

    @Override
    public void checkCancelled() {
      if (mgr.isCurrentCallCancelled()) {
        throw new PluginCancelledException(
            s().isCancelRequested() ? "cancel requested (POST /api/cancel)" : "_timeout_s exceeded");
      }
    }

    @Override
    public String encodePng(int[] argb, int width, int height) {
      java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(width, height,
          java.awt.image.BufferedImage.TYPE_INT_ARGB);
      img.setRGB(0, 0, width, height, argb, 0, width);
      try (java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream()) {
        javax.imageio.ImageIO.write(img, "png", baos);
        return java.util.Base64.getEncoder().encodeToString(baos.toByteArray());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
