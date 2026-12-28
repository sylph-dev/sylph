package sylph.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import javax.imageio.ImageIO;
import sylph.agent.JsonUtil;

/**
 * Low-Priority Embedded HTTP + SSE Live Browser Viewer & Interactive ROM/Sprite/State Workbench.
 * Game-agnostic SNES research UI with declarative per-game UI extension protocol
 * (`kb/<slug>/ui/workbench.json`), static 8/16-bit 65C816 width analyzer, built-in ISA docs,
 * Cartridge Boot/Vector chain inspector, and universal hover reference tooltips.
 */
public final class WebServer implements AutoCloseable {

  /** Default bind address (loopback-only unless {@code --host} is supplied). */
  public static final String DEFAULT_HOST = WebSecurity.DEFAULT_HOST;
  /** Access token / cookie TTL when `--password` is configured: 7 days (604,800 seconds). */
  public static final long AUTH_TTL_SECONDS = WebSecurity.AUTH_TTL_SECONDS;
  public static final String AUTH_COOKIE_NAME = WebSecurity.AUTH_COOKIE_NAME;
  /** Bounded HTTP worker pool limits (at most half reserved for long-lived streams). */
  public static final int MAX_HTTP_WORKERS = 64;
  public static final int MAX_HTTP_QUEUE = 256;
  public static final int MAX_STREAM_CLIENTS = 32;
  private static final int MAX_SMALL_JSON_BYTES = 65536;
  private static final int MAX_ROM_SWAP_JSON_BYTES = 24 * 1024 * 1024;

  private final HttpServer server;
  private final ExecutorService executor;
  private final ViewerTap tap;
  private final sylph.agent.AgentSession session;
  private final String bindHost;
  private final int port;
  private final WebSecurity security;
  private final AtomicInteger activeStreamClients = new AtomicInteger(0);

  public WebServer(ViewerTap tap, int requestedPort) throws IOException {
    this(tap, null, DEFAULT_HOST, requestedPort, null, null);
  }

  public WebServer(ViewerTap tap, sylph.agent.AgentSession session, int requestedPort) throws IOException {
    this(tap, session, DEFAULT_HOST, requestedPort, null, null);
  }

  public WebServer(ViewerTap tap, sylph.agent.AgentSession session, int requestedPort, String password)
      throws IOException {
    this(tap, session, DEFAULT_HOST, requestedPort, password, null);
  }

  public WebServer(
      ViewerTap tap,
      sylph.agent.AgentSession session,
      String host,
      int requestedPort,
      String password,
      String publicOrigin)
      throws IOException {
    this.tap = tap;
    this.session = session;
    String normalizedHost = WebSecurity.normalizeHost(host);
    String normalizedPassword = WebSecurity.normalizePassword(password);
    String normalizedOrigin = WebSecurity.validatePublicOrigin(publicOrigin);
    InetSocketAddress bindAddr =
        WebSecurity.resolveAndValidateBind(
            normalizedHost, requestedPort, normalizedPassword, normalizedOrigin);
    boolean wildcardBound = WebSecurity.isWildcardHost(normalizedHost);
    if (!bindAddr.getAddress().isLoopbackAddress() && normalizedOrigin == null) {
      System.err.println(
          "[sylph-web] WARNING: Binding non-loopback address '"
              + normalizedHost
              + "' without --public-origin; only requests matching a local interface Host header "
              + "are accepted. Pass --public-origin https://... behind an HTTPS reverse proxy.");
    }
    this.bindHost = normalizedHost;
    this.security = new WebSecurity(normalizedPassword, normalizedOrigin, wildcardBound);
    this.server = HttpServer.create(bindAddr, 0);
    AtomicInteger workerSeq = new AtomicInteger();
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            MAX_HTTP_WORKERS,
            MAX_HTTP_WORKERS,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(MAX_HTTP_QUEUE),
            r -> {
              Thread t = new Thread(r, "sylph-web-worker-" + workerSeq.incrementAndGet());
              t.setDaemon(true);
              return t;
            },
            (r, exec) ->
                System.err.println(
                    "[sylph-web] Rejected HTTP request: worker pool and queue saturated"));
    pool.allowCoreThreadTimeOut(true);
    this.executor = pool;
    this.server.setExecutor(this.executor);
    this.port = server.getAddress().getPort();

    this.server.createContext("/login", protectIngress(this::handleLogin));
    this.server.createContext("/api/login", protectIngress(this::handleLogin));
    this.server.createContext("/api/logout", protectIngress(this::handleLogout));
    this.server.createContext("/", guard(this::handleIndex, true));
    this.server.createContext("/events", guard(this::handleSse, false));
    this.server.createContext("/frame.png", guard(this::handleFramePng, false));
    this.server.createContext("/api/sessions", guard(this::handleSessionsApi, false));
    this.server.createContext("/api/tool", guard(this::handleToolApi, false));
    this.server.createContext("/api/help", guard(this::handleHelpApi, false));
    this.server.createContext("/api/inspect", guard(this::handleInspectApi, false));
    this.server.createContext("/api/cancel", guard(this::handleCancelApi, false));
    this.server.createContext("/api/status", guard(this::handleStatusApi, false));
    this.server.createContext("/api/panels", guard(this::handlePanelsApi, false));
    this.server.createContext("/api/plugins/logs", guard(this::handlePluginLogsApi, false));
    this.server.createContext("/api/play/control", guard(this::handlePlayControlApi, false));
    this.server.createContext("/api/play/input", guard(this::handlePlayInputApi, false));
    this.server.createContext("/api/play/stream", guard(this::handlePlayStream, false));
    this.server.createContext("/api/rom/swap", guard(this::handleRomSwapApi, false));
  }

  private HttpHandler protectIngress(HttpHandler delegate) {
    return ex -> {
      security.applySecurityHeaders(ex);
      if (!security.isValidRequest(ex)) {
        sendJson(ex, 403, Map.of("ok", false, "error", "Forbidden: Host or Origin not allowed"));
        return;
      }
      delegate.handle(ex);
    };
  }

  private HttpHandler guard(HttpHandler delegate, boolean htmlLoginFallback) {
    return protectIngress(ex -> {
      if (!security.isPasswordProtected()) {
        delegate.handle(ex);
        return;
      }
      if (security.isAuthenticated(ex)) {
        if (htmlLoginFallback && !security.hasValidAuthCookie(ex)) {
          String tok = security.issueAuthToken(Instant.now().getEpochSecond() + AUTH_TTL_SECONDS);
          ex.getResponseHeaders().add(
              "Set-Cookie", security.buildAuthCookie(ex, tok, AUTH_TTL_SECONDS));
        }
        delegate.handle(ex);
        return;
      }
      if (htmlLoginFallback && "GET".equalsIgnoreCase(ex.getRequestMethod())) {
        sendLoginPage(ex, null, 200);
      } else {
        sendJson(ex, 401, Map.of("ok", false, "error", "Unauthorized: password required"));
      }
    });
  }

  public boolean isPasswordProtected() {
    return security.isPasswordProtected();
  }

  public String host() {
    return bindHost;
  }

  public String publicOrigin() {
    return security.publicOrigin();
  }

  public InetSocketAddress bindAddress() {
    return server.getAddress();
  }

  public String issueAuthToken(long expiresEpochSec) {
    return security.issueAuthToken(expiresEpochSec);
  }

  private void handleLogin(HttpExchange ex) throws IOException {
    if (!security.isPasswordProtected()) {
      ex.getResponseHeaders().set("Location", "/");
      ex.sendResponseHeaders(302, -1);
      ex.close();
      return;
    }
    String rawQuery = ex.getRequestURI().getRawQuery();
    if (rawQuery != null && !rawQuery.isEmpty()) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Login does not accept query parameters"));
      return;
    }
    if ("GET".equalsIgnoreCase(ex.getRequestMethod())) {
      if (security.isAuthenticated(ex)) {
        ex.getResponseHeaders().set("Location", "/");
        ex.sendResponseHeaders(302, -1);
        ex.close();
      } else {
        sendLoginPage(ex, null, 200);
      }
      return;
    }
    if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
      sendJson(ex, 405, Map.of("ok", false, "error", "Method not allowed"));
      return;
    }
    byte[] rawBody = ex.getRequestBody().readNBytes(WebSecurity.MAX_LOGIN_BODY_BYTES + 1);
    if (rawBody.length > WebSecurity.MAX_LOGIN_BODY_BYTES) {
      ex.getResponseHeaders().set("Connection", "close");
      sendJson(ex, 413, Map.of("ok", false, "error",
          "Login payload too large (max " + WebSecurity.MAX_LOGIN_BODY_BYTES + " bytes)"));
      return;
    }
    String body = new String(rawBody, StandardCharsets.UTF_8);
    String ct = String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")).toLowerCase();
    boolean wantsJson = ex.getRequestURI().getPath().startsWith("/api/") || ct.contains("application/json");
    String submitted = null;
    if (ct.contains("application/json") || body.trim().startsWith("{")) {
      try {
        Map<String, Object> m = JsonUtil.parseObject(body);
        if (m.get("password") != null) submitted = String.valueOf(m.get("password"));
      } catch (Exception ignored) {
        // fall through
      }
    }
    if (submitted == null) {
      for (String kv : body.split("&")) {
        if (kv.startsWith("password=")) {
          try {
            submitted = URLDecoder.decode(kv.substring(9), StandardCharsets.UTF_8);
          } catch (IllegalArgumentException ignored) {
            submitted = null;
          }
          break;
        }
      }
    }
    if (!security.matchesPassword(submitted)) {
      if (wantsJson) {
        sendJson(ex, 401, Map.of("ok", false, "error", "Invalid password"));
      } else {
        sendLoginPage(ex, "Invalid password. Please try again.", 401);
      }
      return;
    }
    long exp = Instant.now().getEpochSecond() + AUTH_TTL_SECONDS;
    String token = security.issueAuthToken(exp);
    ex.getResponseHeaders().add("Set-Cookie", security.buildAuthCookie(ex, token, AUTH_TTL_SECONDS));
    if (wantsJson) {
      Map<String, Object> res = new LinkedHashMap<>();
      res.put("ok", true);
      res.put("token", token);
      res.put("expires_in_seconds", AUTH_TTL_SECONDS);
      res.put("expires_at_epoch", exp);
      sendJson(ex, 200, res);
    } else {
      ex.getResponseHeaders().set("Location", "/");
      ex.sendResponseHeaders(303, -1);
      ex.close();
    }
  }

  private void handleLogout(HttpExchange ex) throws IOException {
    if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
      ex.getResponseHeaders().set("Allow", "POST");
      sendJson(ex, 405, Map.of("ok", false, "error", "Method not allowed"));
      return;
    }
    ex.getResponseHeaders().add("Set-Cookie", security.buildAuthCookie(ex, "", 0));
    sendJson(ex, 200, Map.of("ok", true));
  }

  private void sendLoginPage(HttpExchange ex, String errorMsg, int status) throws IOException {
    String errHtml = (errorMsg == null || errorMsg.isBlank())
        ? ""
        : "<div class=\"err\">" + errorMsg + "</div>";
    String html = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width,initial-scale=1">
          <title>Sylph Console — Sign In</title>
          <style>
            :root { color-scheme: dark; }
            body {
              margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
              background: #0b0f17; color: #e2e8f0; font-family: system-ui, -apple-system, sans-serif;
            }
            .card {
              width: 340px; padding: 28px 26px; border-radius: 12px;
              background: #131b29; border: 1px solid #24324a; box-shadow: 0 12px 32px rgba(0,0,0,0.45);
            }
            h1 { margin: 0 0 6px 0; font-size: 18px; font-weight: 600; color: #f8fafc; }
            p { margin: 0 0 18px 0; font-size: 13px; color: #94a3b8; }
            label { display: block; font-size: 12px; color: #cbd5e1; margin-bottom: 6px; }
            input[type="password"] {
              width: 100%; box-sizing: border-box; padding: 10px 12px; border-radius: 8px;
              border: 1px solid #334155; background: #0b0f17; color: #f8fafc; font-size: 14px;
              margin-bottom: 14px; outline: none;
            }
            input[type="password"]:focus { border-color: #38bdf8; }
            button {
              width: 100%; padding: 10px 14px; border-radius: 8px; border: 0;
              background: #0284c7; color: #fff; font-weight: 600; font-size: 14px; cursor: pointer;
            }
            button:hover { background: #0369a1; }
            .err {
              margin-bottom: 14px; padding: 8px 10px; border-radius: 6px;
              background: rgba(239,68,68,0.15); border: 1px solid rgba(239,68,68,0.4);
              color: #fca5a5; font-size: 12px;
            }
          </style>
        </head>
        <body>
          <form class="card" method="POST" action="/login">
            <h1>🔒 Sylph Web Console</h1>
            <p>Enter the server password to unlock access for 7 days.</p>
            %ERR%
            <label for="pw">Password</label>
            <input id="pw" name="password" type="password" autofocus required placeholder="Password">
            <button type="submit">Unlock Console</button>
          </form>
          <script>
            window.addEventListener('message', async (ev) => {
              const d = ev.data;
              if (!d || d.type !== 'sylph:auth' || typeof d.password !== 'string') return;
              try {
                const r = await fetch('/api/login', {
                  method: 'POST',
                  headers: { 'Content-Type': 'application/json' },
                  body: JSON.stringify({ password: d.password })
                });
                const ok = r.ok;
                if (ev.source && ev.source.postMessage) {
                  ev.source.postMessage({ type: 'sylph:auth:ack', ok }, '*');
                }
                if (ok) location.reload();
              } catch (e) { /* ignore */ }
            });
            if (window.parent && window.parent !== window) {
              window.parent.postMessage({ type: 'sylph:auth:required' }, '*');
            }
          </script>
        </body>
        </html>
        """.replace("%ERR%", errHtml);
    byte[] out = html.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(status, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  private final java.util.concurrent.atomic.AtomicInteger toolsInFlight = new java.util.concurrent.atomic.AtomicInteger();

  // Lock-free view of the tool currently holding the session lock (GET /api/status, "wait": false).
  private volatile String currentTool;
  private volatile long currentToolStartMs;
  private volatile long currentCallSeq;
  private final java.util.concurrent.atomic.AtomicLong callSeq = new java.util.concurrent.atomic.AtomicLong();
  private final java.util.concurrent.ScheduledExecutorService watchdog =
      Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sylph-tool-watchdog");
        t.setDaemon(true);
        return t;
      });

  private void sendJson(HttpExchange ex, int status, Object payload) throws IOException {
    byte[] out = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(status, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  // Heavy workbench fields (ROM map over the whole cart, call graph, struct detector, 80k+ asset
  // transfers) are cached for a few seconds: an open Workbench tab used to recompute ~27 MB of JSON
  // several times per second under the session lock, starving the agent.
  private static final long HEAVY_TTL_NANOS = 8_000_000_000L;
  private static final int MAX_INSPECT_ASSET_TRANSFERS = 3000;
  private Map<String, Object> heavyCache;
  private long heavyCacheNanos;

  @SuppressWarnings("unchecked")
  private Map<String, Object> heavyWorkbenchFields() throws IOException {
    long now = System.nanoTime();
    if (heavyCache != null && now - heavyCacheNanos < HEAVY_TTL_NANOS) {
      return heavyCache;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("rom_map", session.romMap(Map.of()));
    m.put("functions", session.functions(Map.of("limit", 90)));
    m.put("structs", session.structs(Map.of()));
    Map<String, Object> assets = new LinkedHashMap<>(session.assets());
    if (assets.get("transfers") instanceof List<?> tr && tr.size() > MAX_INSPECT_ASSET_TRANSFERS) {
      assets.put("transfers", new ArrayList<>(tr.subList(tr.size() - MAX_INSPECT_ASSET_TRANSFERS, tr.size())));
      assets.put("transfers_truncated_for_ui", tr.size());
    }
    m.put("assets", assets);
    heavyCache = m;
    heavyCacheNanos = now;
    return m;
  }

  /**
   * GET  /api/panels          -> {panels:[{key,plugin,id,title,slot,default_visible,refresh_ms}], visible:[...]}
   * POST /api/panels {visible:[keys]} -> sets which plugin panels the console shows (hidden = never rendered).
   * Lock-free; when no agent call is running the new selection is rendered + pushed immediately.
   */
  @SuppressWarnings("unchecked")
  private void handlePanelsApi(HttpExchange ex) throws IOException {
    Map<String, Object> payload = new LinkedHashMap<>();
    sylph.agent.PluginManager pm = session == null ? null : session.pluginsIfPresent();
    if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
      byte[] rawBody;
      try {
        rawBody = readBoundedBytes(ex.getRequestBody(), MAX_SMALL_JSON_BYTES);
      } catch (IllegalArgumentException e) {
        sendJson(ex, 413, Map.of("ok", false, "error", e.getMessage()));
        return;
      }
      String body = new String(rawBody, StandardCharsets.UTF_8);
      Map<String, Object> req = body.isBlank() ? Map.of() : JsonUtil.parseObject(body);
      if (pm != null && req.get("visible") instanceof List<?> vis) {
        List<String> keys = new ArrayList<>();
        for (Object o : vis) keys.add(String.valueOf(o));
        pm.setVisiblePanels(keys);
        if (toolsInFlight.get() == 0) {
          synchronized (session) {
            tap.onFrameCompleted(session, true);
          }
        }
      }
    }
    payload.put("panels", pm == null ? List.of() : pm.listPanels());
    payload.put("visible", pm == null ? List.of() : List.copyOf(pm.visiblePanels()));
    if (session != null && session.snes().cart.header != null) {
      payload.put("rom_title", session.snes().cart.header.name);
    }
    sendJson(ex, 200, payload);
  }

  /** GET /api/plugins/logs?since=N&plugin=id (lock-free). */
  private void handlePluginLogsApi(HttpExchange ex) throws IOException {
    long since = 0;
    String plugin = null;
    String q = ex.getRequestURI().getQuery();
    if (q != null) {
      for (String kv : q.split("&")) {
        if (kv.startsWith("since=")) {
          try {
            since = Long.parseLong(kv.substring(6));
          } catch (NumberFormatException ignored) {
            // default
          }
        } else if (kv.startsWith("plugin=")) {
          String raw = URLDecoder.decode(kv.substring(7), StandardCharsets.UTF_8).trim();
          plugin = raw.isEmpty() ? null : raw;
        }
      }
    }
    sylph.agent.PluginManager pm = session == null ? null : session.pluginsIfPresent();
    sendJson(ex, 200, pm == null ? Map.of("last_seq", 0, "lines", List.of()) : pm.logs(since, 500, plugin));
  }

  /**
   * Lock-free cooperative cancel: flags the session so a long-running sylph_step / run_until /
   * sim / plugin call stops at its next frame or call boundary (does NOT take the session lock).
   */
  private void handleCancelApi(HttpExchange ex) throws IOException {
    if (session != null) {
      session.requestCancel();
    }
    byte[] out = "{\"ok\":true,\"cancel_requested\":true}".getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.sendResponseHeaders(200, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  /**
   * GET /api/status (lock-free): which tool holds the session, for how long, how many requests
   * are queued behind it, and the latest published frame. Never blocks behind a long tool call.
   */
  private void handleStatusApi(HttpExchange ex) throws IOException {
    Map<String, Object> st = new LinkedHashMap<>();
    String tool = currentTool;
    st.put("busy", tool != null);
    st.put("running_tool", tool);
    st.put("elapsed_ms", tool != null ? System.currentTimeMillis() - currentToolStartMs : 0);
    st.put("queued", Math.max(0, toolsInFlight.get() - (tool != null ? 1 : 0)));
    st.put("cancel_requested", session != null && session.isCancelRequested());
    ViewerTap.Snapshot snap = tap.latestSnapshot();
    if (snap != null) {
      st.put("frame", snap.frameNumber);
      st.put("mode", snap.mode);
      st.put("tainted", snap.tainted);
      st.put("last_input", snap.lastInputSummary);
    }
    if (session != null) {
      st.put("rom_name", session.currentRomName());
      String unsup = session.unsupportedCoprocessor();
      if (unsup != null) {
        st.put("unsupported_coprocessor", unsup);
        st.put("coprocessor_warning", session.coprocessorWarning());
      }
    }
    sylph.agent.PluginManager pm = session == null ? null : session.pluginsIfPresent();
    if (pm != null) {
      Object lastSeq = pm.logs(Long.MAX_VALUE, 1, null).get("last_seq");
      st.put("plugin_log_last_seq", lastSeq);
    }
    sendJson(ex, 200, st);
  }

  public void start() {
    server.start();
  }

  public int port() {
    return port;
  }

  public String url() {
    if (security.publicOrigin() != null) {
      return security.publicOrigin() + "/";
    }
    String displayHost = WebSecurity.isWildcardHost(bindHost) ? "127.0.0.1" : bindHost;
    if (displayHost.contains(":") && !displayHost.startsWith("[")) {
      displayHost = "[" + displayHost + "]";
    }
    return "http://" + displayHost + ":" + port + "/";
  }

  @Override
  public void close() {
    closed = true;
    stopPlayLoop();
    server.stop(0);
    executor.shutdownNow();
    watchdog.shutdownNow();
  }

  private static String loadWebResource(String fileName) throws IOException {
    Path devPath = Path.of("sylph-web/src/main/resources/sylph/web", fileName);
    if (Files.isRegularFile(devPath)) {
      return Files.readString(devPath, StandardCharsets.UTF_8);
    }
    try (InputStream is = WebServer.class.getResourceAsStream("/sylph/web/" + fileName)) {
      if (is != null) {
        return new String(is.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    return "";
  }

  private void handleIndex(HttpExchange ex) throws IOException {
    String tpl = loadWebResource("workbench.html");
    String css = loadWebResource("workbench.css");
    String js = loadWebResource("workbench.js");
    String merged = tpl.replace("/*{{WORKBENCH_CSS}}*/", css).replace("/*{{WORKBENCH_JS}}*/", js);
    byte[] html = merged.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(200, html.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(html);
    }
  }

  private void handleFramePng(HttpExchange ex) throws IOException {
    ViewerTap.Snapshot snap = tap.latestSnapshot();
    byte[] png = encodePng(snap != null ? snap.argbPixels : new int[256 * 224], 256, 224);
    ex.getResponseHeaders().set("Content-Type", "image/png");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(200, png.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(png);
    }
  }

  private void handleSessionsApi(HttpExchange ex) throws IOException {
    ViewerTap.Snapshot snap = tap.latestSnapshot();
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("connected_clients", tap.connectedClients());
    payload.put("published_frames", tap.publishedFrames());
    payload.put("skipped_frames", tap.skippedFrames());
    if (snap != null) {
      payload.put("frame", snap.frameNumber);
      payload.put("session", snap.sessionName);
      payload.put("mode", snap.mode);
      payload.put("tainted", snap.tainted);
      payload.put("last_input", snap.lastInputSummary);
      payload.put("observation", snap.observation);
    }
    byte[] body = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.sendResponseHeaders(200, body.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(body);
    }
  }

  private void handleHelpApi(HttpExchange ex) throws IOException {
    Map<String, Object> qArgs = new LinkedHashMap<>();
    String query = ex.getRequestURI().getQuery();
    if (query != null) {
      for (String kv : query.split("&")) {
        int eq = kv.indexOf('=');
        if (eq > 0) {
          String k = java.net.URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8);
          String v = java.net.URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8);
          qArgs.put(k, v);
        }
      }
    }
    byte[] out = JsonUtil.toJson(sylph.agent.ToolCatalog.helpPayload(qArgs)).getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(200, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  private static boolean isCommittingSimArgs(Map<String, Object> args) {
    if (Boolean.TRUE.equals(args.get("auto_commit")) || args.get("commit_index") != null) {
      return true;
    }
    if (args.get("commit_handle") != null && !String.valueOf(args.get("commit_handle")).isBlank()) {
      return true;
    }
    Object commit = args.get("commit");
    if (commit == null) return false;
    if (commit instanceof Boolean b) return b;
    if (commit instanceof Number) return true;
    String s = String.valueOf(commit).trim().toLowerCase();
    return !s.isEmpty() && !"none".equals(s) && !"false".equals(s);
  }

  @SuppressWarnings("unchecked")
  private static boolean shouldPausePlayForTool(String toolName, Map<String, Object> req) {
    if (toolName == null) return false;
    String norm = toolName.trim().toLowerCase();
    if (!norm.startsWith("sylph_")) {
      norm = "sylph_" + norm;
    }
    Map<String, Object> args = (req != null && req.get("args") instanceof Map<?, ?> m)
        ? (Map<String, Object>) m
        : (req != null ? req : Map.of());
    return switch (norm) {
      case "sylph_step" -> {
        if (Boolean.TRUE.equals(args.get("dry_run"))) yield false;
        if (args.get("candidates") instanceof List<?> || args.get("branches") instanceof List<?>) {
          yield isCommittingSimArgs(args);
        }
        yield true;
      }
      case "sylph_sim", "sylph_simulate" -> isCommittingSimArgs(args);
      case "sylph_run_until", "sylph_plan", "sylph_reach" -> true;
      case "sylph_state" -> {
        String op = String.valueOf(args.getOrDefault("op", "save")).trim().toLowerCase();
        yield switch (op) {
          case "load", "import", "switch_session", "switch", "rewind", "scrub" -> true;
          default -> false;
        };
      }
      case "sylph_poke", "sylph_freeze", "sylph_mem" -> {
        if (Boolean.TRUE.equals(args.get("keep_playing"))) yield false;
        String sp = String.valueOf(args.getOrDefault("space", args.getOrDefault("region", "wram"))).trim().toLowerCase();
        if ("cgram".equals(sp) || "vram".equals(sp)) yield false;
        String op = String.valueOf(args.getOrDefault("op", "poke")).trim().toLowerCase();
        yield !"list".equals(op) && !"get".equals(op) && !"read".equals(op);
      }
      case "sylph_reload_rom" -> {
        String m = String.valueOf(args.getOrDefault("mode", "")).trim().toLowerCase(java.util.Locale.ROOT);
        yield "load_state".equals(m);
      }
      case "sylph_cmd" -> {
        String cmd = String.valueOf(args.getOrDefault("command", "")).trim().toLowerCase();
        yield cmd.startsWith("write");
      }
      case "sylph_mode" -> {
        String m = String.valueOf(args.getOrDefault("mode", "play")).trim().toLowerCase();
        yield "examine".equals(m);
      }
      default -> false;
    };
  }

  private void handleToolApi(HttpExchange ex) throws IOException {
    if (session == null) {
      byte[] err = "{\"ok\":false,\"error\":\"No AgentSession bound\"}".getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
      ex.getResponseHeaders().set("Cache-Control", "no-store");
      ex.sendResponseHeaders(500, err.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(err);
      }
      return;
    }
    String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String respJson = null;
    String toolName = "?";
    Map<String, Object> parsedReq = null;
    boolean noWait = false;
    long timeoutMs = 0;
    try {
      parsedReq = JsonUtil.parseObject(reqBody);
      toolName = String.valueOf(parsedReq.getOrDefault("tool", parsedReq.getOrDefault("cmd", "sylph_observe")));
      noWait = Boolean.FALSE.equals(parsedReq.get("wait"));
      if (parsedReq.get("timeout_ms") instanceof Number n) {
        timeoutMs = n.longValue();
      }
    } catch (RuntimeException ignored) {
      // handleJsonLine reports the parse error
    }
    boolean pausePlay = shouldPausePlayForTool(toolName, parsedReq);
    String busyTool = currentTool;
    if (noWait && busyTool != null) {
      Map<String, Object> busy = new LinkedHashMap<>();
      busy.put("ok", false);
      busy.put("busy", true);
      busy.put("error", "session busy: " + busyTool + " running for "
          + (System.currentTimeMillis() - currentToolStartMs) + " ms (POST /api/cancel to stop it)");
      busy.put("running_tool", busyTool);
      busy.put("elapsed_ms", System.currentTimeMillis() - currentToolStartMs);
      busy.put("queued", Math.max(0, toolsInFlight.get() - 1));
      respJson = JsonUtil.toJson(busy);
    } else {
      toolsInFlight.incrementAndGet();
      try {
        // Pause real-time Play Mode BEFORE taking the session lock whenever an agent/tool
        // mutates the live timeline (step, state load/import/rewind/scrub, poke, etc.) so
        // runPlayLoop() can never interleave frames or run away past an agent-parked state.
        if (pausePlay && playRunning) {
          stopPlayLoop();
        }
        synchronized (session) {
          long seq = callSeq.incrementAndGet();
          currentCallSeq = seq;
          currentTool = toolName;
          currentToolStartMs = System.currentTimeMillis();
          java.util.concurrent.ScheduledFuture<?> timer = null;
          java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
          if (timeoutMs > 0) {
            timer = watchdog.schedule(() -> {
              if (currentCallSeq == seq && currentTool != null) {
                fired.set(true);
                session.requestCancel();
              }
            }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
          }
          try {
            respJson = sylph.agent.JsonLinesCli.handleJsonLine(session, reqBody);
            if ("sylph_reload_rom".equalsIgnoreCase(toolName) || "reload_rom".equalsIgnoreCase(toolName)) {
              heavyCache = null;
              heavyCacheNanos = 0L;
            }
            if (!playRunning) {
              tap.onFrameCompleted(session, true);
              publishStaticPlayPacketFromSession();
            } else if (tap.connectedClients() > 0) {
              tap.onFrameCompleted(session, true);
            }
          } finally {
            if (timer != null) {
              timer.cancel(false);
            }
            currentTool = null;
          }
          if (fired.get()) {
            String trimmed = respJson.trim();
            if ("{}".equals(trimmed)) {
              respJson = "{\"timeout_ms_reached\":true}";
            } else {
              respJson = respJson.replaceFirst("^\\{", "{\"timeout_ms_reached\":true,");
            }
          }
        }
      } finally {
        toolsInFlight.decrementAndGet();
      }
    }
    byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.sendResponseHeaders(200, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  @SuppressWarnings("unchecked")
  private void handleInspectApi(HttpExchange ex) throws IOException {
    Map<String, Object> payload = new LinkedHashMap<>();
    int palIdx = 0;
    boolean fastMode = false;
    Integer clickX = null;
    Integer clickY = null;
    String query = ex.getRequestURI().getQuery();
    if (query != null) {
      for (String kv : query.split("&")) {
        if (kv.startsWith("palette=")) {
          try {
            palIdx = Math.max(0, Math.min(7, Integer.parseInt(kv.substring(8).trim())));
          } catch (NumberFormatException ignored) {}
        } else if ("fast=1".equals(kv) || "fast=true".equalsIgnoreCase(kv)) {
          fastMode = true;
        } else if (kv.startsWith("x=")) {
          try {
            clickX = Integer.parseInt(kv.substring(2).trim());
          } catch (NumberFormatException ignored) {}
        } else if (kv.startsWith("y=")) {
          try {
            clickY = Integer.parseInt(kv.substring(2).trim());
          } catch (NumberFormatException ignored) {}
        }
      }
    }

    if (session != null && clickX != null && clickY != null) {
      Map<String, Object> pt;
      synchronized (session) {
        pt = session.inspectPoint(clickX, clickY);
      }
      byte[] out = JsonUtil.toJson(pt).getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
      ex.getResponseHeaders().set("Cache-Control", "no-store");
      ex.sendResponseHeaders(200, out.length);
      try (OutputStream os = ex.getResponseBody()) {
        os.write(out);
      }
      return;
    }

    payload.put("selected_palette", palIdx);

    if (session != null) {
      synchronized (session) {
        sylph.core.Ppu ppu = session.snes().ppu;
        payload.put("frame", session.snes().frames);
        payload.put("session", session.currentSessionName());
        payload.put("mode", session.mode());
        payload.put("tainted", session.isTainted());
        payload.put("last_input", session.lastInputSummary());
        payload.put("active_slot", session.activeSlotName());
        payload.put("saved_slots", session.listSavedSlots());
        payload.put("cpu", session.getCpuStateMap());
        if (!fastMode) {
          payload.put("cart_boot", session.getCartridgeAndBootMap());
        }
        payload.put("ppu_hw", session.getPpuHardwareMap());
        payload.put("ui_extension", session.getUiExtensionPayload());
        payload.put("enums", session.getEnumsMap());
        payload.put("symbols_meta", session.getAllSymbolsMeta());
        payload.put(
            "frame_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.argbFrameBuffer, 256, 224)));
        payload.put(
            "sprite_layer_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpriteLayerArgb(), 256, 224)));
        payload.put(
            "bg1_layer_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderBgLayerArgb(0), 256, 224)));
        payload.put(
            "bg2_layer_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderBgLayerArgb(1), 256, 224)));
        payload.put(
            "bg3_layer_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderBgLayerArgb(2), 256, 224)));
        payload.put(
            "sprite_p3_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpritePriorityLayerArgb(3), 256, 224)));
        payload.put(
            "sprite_p2_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpritePriorityLayerArgb(2), 256, 224)));
        payload.put(
            "sprite_p1_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpritePriorityLayerArgb(1), 256, 224)));
        payload.put(
            "sprite_p0_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpritePriorityLayerArgb(0), 256, 224)));
        payload.put(
            "sprite_p01_png_b64",
            Base64.getEncoder().encodeToString(encodePng(ppu.renderSpritePriorityRangeArgb(0, 1), 256, 224)));
        if (!fastMode) {
          payload.put(
              "vram_obj_sheet_png_b64",
              Base64.getEncoder().encodeToString(encodePng(ppu.renderObjVramSheetArgb(palIdx), 128, 256)));
        }

        Map<String, Object> oamRes = session.oam(true);
        List<Map<String, Object>> rawSprites = (List<Map<String, Object>>) oamRes.get("sprites");
        List<Map<String, Object>> enrichedSprites = new ArrayList<>();
        if (rawSprites != null) {
          for (Map<String, Object> sp : rawSprites) {
            Map<String, Object> copy = new LinkedHashMap<>(sp);
            if (!fastMode) {
              int idx = ((Number) sp.get("oam_index")).intValue();
              int dim = sp.get("size") instanceof Number n ? n.intValue() : 8;
              int[] thumbArgb = ppu.renderSingleSpriteArgb(idx);
              copy.put(
                  "thumb_png_b64",
                  Base64.getEncoder().encodeToString(encodePng(thumbArgb, dim, dim)));
            }
            enrichedSprites.add(copy);
          }
        }
        payload.put("sprites", enrichedSprites);
        payload.put("oam_shadow", oamRes.get("oam_shadow_wram"));

        if (!fastMode) {
          List<List<String>> palettes = new ArrayList<>(16);
          for (int row = 0; row < 16; row++) {
            List<String> colors = new ArrayList<>(16);
            for (int col = 0; col < 16; col++) {
              int argb = ppu.cgramToArgb(row * 16 + col);
              colors.add(String.format("#%06X", argb & 0xFFFFFF));
            }
            palettes.add(colors);
          }
          payload.put("cgram_palettes", palettes);
        }

        payload.put("map", session.map("auto", null, 32, 24, 0x40, true));
        if (!fastMode) {
          payload.putAll(heavyWorkbenchFields());
        }
        payload.put("timetravel", session.getTimeTravelAndTrajectoryMap());
        payload.put("audio_dsp", session.getAudioDspSnapshot());
        payload.put("observation", session.observe("full"));
        payload.put("fast_mode", fastMode);
      }
    } else {
      ViewerTap.Snapshot snap = tap.latestSnapshot();
      if (snap != null) {
        payload.put("frame", snap.frameNumber);
        payload.put("observation", snap.observation);
      }
    }

    byte[] out = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(200, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  private boolean tryAcquireStreamSlot(HttpExchange ex) throws IOException {
    int cur = activeStreamClients.incrementAndGet();
    if (cur > MAX_STREAM_CLIENTS) {
      activeStreamClients.decrementAndGet();
      sendJson(ex, 503, Map.of("ok", false, "error",
          "Too many concurrent streaming clients (max " + MAX_STREAM_CLIENTS + ")"));
      return false;
    }
    return true;
  }

  private void handleSse(HttpExchange ex) throws IOException {
    String onceParam = ex.getRequestURI().getQuery();
    boolean singleShot = onceParam != null && onceParam.contains("once=1");
    if (!singleShot && !tryAcquireStreamSlot(ex)) {
      return;
    }

    ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.getResponseHeaders().set("X-Accel-Buffering", "no");
    ex.getResponseHeaders().set("Connection", "keep-alive");
    ex.sendResponseHeaders(200, 0);

    tap.onClientConnected();
    try (OutputStream os = ex.getResponseBody()) {
      long lastSentSeq = -1L;
      Map<String, Long> sentPanelRevs = new java.util.HashMap<>();
      while (!Thread.currentThread().isInterrupted()) {
        ViewerTap.Snapshot snap = tap.latestSnapshot();
        if (snap != null && (snap.publishSeq != lastSentSeq || singleShot)) {
          lastSentSeq = snap.publishSeq;
          String eventJson = buildSsePayload(snap, sentPanelRevs);
          String msg = "event: state\ndata: " + eventJson + "\n\n";
          os.write(msg.getBytes(StandardCharsets.UTF_8));
          os.flush();
          if (singleShot) {
            break;
          }
        }
        Thread.sleep(100);
      }
    } catch (IOException | InterruptedException ignored) {
      // Client disconnected
    } finally {
      tap.onClientDisconnected();
      if (!singleShot) {
        activeStreamClients.decrementAndGet();
      }
    }
  }

  @SuppressWarnings("unchecked")
  private String buildSsePayload(ViewerTap.Snapshot snap, Map<String, Long> sentPanelRevs) {
    Map<String, Object> data = new LinkedHashMap<>();
    // Plugin panels: only send panels whose revision changed for this connection (lean SSE).
    Map<String, Object> panels = snap.panels;
    if (panels != null && !panels.isEmpty()) {
      Map<String, Object> changed = new LinkedHashMap<>();
      for (Map.Entry<String, Object> e : panels.entrySet()) {
        if (!(e.getValue() instanceof Map<?, ?> env)) continue;
        long rev = env.get("rev") instanceof Number n ? n.longValue() : -1L;
        Long prev = sentPanelRevs.get(e.getKey());
        if (prev == null || prev != rev) {
          changed.put(e.getKey(), env);
          sentPanelRevs.put(e.getKey(), rev);
        }
      }
      if (!changed.isEmpty()) {
        data.put("panels", changed);
      }
    }
    data.put("frame", snap.frameNumber);
    data.put("session", snap.sessionName);
    data.put("mode", snap.mode);
    data.put("tainted", snap.tainted);
    data.put("last_input", snap.lastInputSummary);
    data.put("observation", snap.observation);
    data.put("perf", snap.perf);
    data.put("frame_png_b64", Base64.getEncoder().encodeToString(encodePng(snap.argbPixels, 256, 224)));
    return JsonUtil.toJson(data);
  }

  private static byte[] encodePng(int[] argbPixels, int width, int height) {
    BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    img.setRGB(0, 0, width, height, argbPixels, 0, width);
    try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
      ImageIO.write(img, "png", baos);
      return baos.toByteArray();
    } catch (IOException e) {
      return new byte[0];
    }
  }

  // =====================================================================================
  // Real-time 60 FPS Human Play Mode (/api/play/control, /api/play/input, /api/play/stream)
  // =====================================================================================

  private static final int PLAY_MAGIC = 0x504C5953; // "SYLP" little-endian
  private static final int FRAME_WIDTH = 256;
  private static final int FRAME_HEIGHT = 224;
  private static final int FRAME_PIXELS = FRAME_WIDTH * FRAME_HEIGHT;
  public static final int CODEC_RGB555_RLE = 0;
  public static final int CODEC_IDX_LZ4 = 1;
  public static final int CODEC_IDX_XOR_LZ4 = 2;
  public static final int CODEC_RGB555_LZ4 = 3;
  public static final int CODEC_NO_CHANGE = 4;
  /** Header word-2 bit indicating the server's live 60 FPS Play Mode loop is running. */
  public static final int FLAG_PLAY_RUNNING = 1 << 20;

  private static final int PLAY_RING_SIZE = 16;

  private static int argbToRgb555(int argb) {
    return (((argb >>> 19) & 0x1F) << 10)
        | (((argb >>> 11) & 0x1F) << 5)
        | ((argb >>> 3) & 0x1F);
  }

  private static final class LiveFrame {
    final long seq;
    final int frameNumber;
    final int p1Mask;
    final int[] argbPixels;
    final short[] pcmStereo;
    final boolean running;

    LiveFrame(
        long seq, int frameNumber, int p1Mask, int[] argbPixels, short[] pcmStereo, boolean running) {
      this.seq = seq;
      this.frameNumber = frameNumber;
      this.p1Mask = p1Mask;
      this.argbPixels = argbPixels;
      this.pcmStereo = pcmStereo;
      this.running = running;
    }
  }

  private final Object playLifecycleLock = new Object();
  private final Object playFrameLock = new Object();
  private volatile boolean closed = false;
  private volatile boolean playRunning = false;
  private volatile long playGeneration = 0L;
  private volatile int playTargetFps = 60;
  private volatile boolean playAudioEnabled = true;
  private volatile int playP1Mask = 0;
  private volatile int playP2Mask = 0;
  private final AtomicInteger playStreamClients = new AtomicInteger(0);
  private volatile long playLastClientMs = 0L;
  private final LiveFrame[] playRing = new LiveFrame[PLAY_RING_SIZE];
  private volatile LiveFrame latestPlayFrame = null;
  private final AtomicLong playFrameSeq = new AtomicLong(0);
  private Thread playLoopThread = null;

  /**
   * Password-guarded on-demand ROM reload/swap endpoint (`POST /api/rom/swap`).
   * Supports:
   * 1) `application/json`: `{ path?, mode?, slot?, keep_state?, allow_rom_mismatch? }`
   * 2) `application/octet-stream`: raw ROM upload (32 KiB..16 MiB) with headers
   *    `X-Sylph-Rom-Name`, `X-Sylph-Reload-Mode`, `X-Sylph-Slot`, `X-Sylph-Allow-Rom-Mismatch`.
   */
  private void handleRomSwapApi(HttpExchange ex) throws IOException {
    if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
      sendJson(ex, 405, Map.of("ok", false, "error", "Method not allowed"));
      return;
    }
    if (session == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }

    String ct = String.valueOf(ex.getRequestHeaders().getFirst("Content-Type"))
        .trim().toLowerCase(java.util.Locale.ROOT);
    boolean isBinary = ct.startsWith("application/octet-stream");

    try {
      Map<String, Object> reloadRes;
      if (isBinary) {
        String safeName = sanitizeUploadRomName(ex.getRequestHeaders().getFirst("X-Sylph-Rom-Name"));
        String mode = parseSwapModeHeader(ex.getRequestHeaders().getFirst("X-Sylph-Reload-Mode"));
        String rawSlot = ex.getRequestHeaders().getFirst("X-Sylph-Slot");
        boolean allowRomMismatch = parseBooleanHeader(
            ex.getRequestHeaders().getFirst("X-Sylph-Allow-Rom-Mismatch"), true);

        String contentLenHdr = ex.getRequestHeaders().getFirst("Content-Length");
        if (contentLenHdr != null && !contentLenHdr.isBlank()) {
          try {
            long declaredLen = Long.parseLong(contentLenHdr.trim());
            if (declaredLen > sylph.agent.AgentSession.MAX_ROM_BYTES) {
              throw new IllegalArgumentException(
                  "ROM exceeds maximum size of 16 MiB (" + sylph.agent.AgentSession.MAX_ROM_BYTES + " bytes)");
            }
          } catch (NumberFormatException ignored) {
            // rely on streaming bound check below
          }
        }

        byte[] rawBytes = readBoundedBytes(ex.getRequestBody(), sylph.agent.AgentSession.MAX_ROM_BYTES);
        if (rawBytes.length < sylph.agent.AgentSession.MIN_ROM_BYTES) {
          throw new IllegalArgumentException(
              "Uploaded ROM too small (" + rawBytes.length + " bytes; min "
                  + sylph.agent.AgentSession.MIN_ROM_BYTES + ")");
        }

        Map<String, Object> swapArgs = new LinkedHashMap<>();
        swapArgs.put("mode", mode);
        swapArgs.put("allow_rom_mismatch", allowRomMismatch);
        if (rawSlot != null && !rawSlot.isBlank()) {
          swapArgs.put("slot", rawSlot.trim());
        }

        Path rawSwappedDir = (session.kb() != null && session.kb().rootDir() != null)
            ? session.kb().rootDir().resolve("swapped")
            : Path.of(System.getProperty("java.io.tmpdir"), "sylph-swapped");
        final Path swappedDir = rawSwappedDir.toAbsolutePath().normalize();
        Path targetPath = swappedDir.resolve(safeName).normalize();
        if (!targetPath.startsWith(swappedDir)) {
          throw new IllegalArgumentException("Invalid upload target path");
        }

        reloadRes = runSerializedRomSwap(mode, () -> {
          session.validateReloadBytes(rawBytes, swapArgs);
          writeBytesAtomically(swappedDir, targetPath, rawBytes);
          return session.reloadRomBytes(rawBytes, targetPath, swapArgs);
        });
      } else {
        byte[] jsonBytes = readBoundedBytes(ex.getRequestBody(), MAX_ROM_SWAP_JSON_BYTES);
        String body = new String(jsonBytes, StandardCharsets.UTF_8);
        Map<String, Object> req;
        try {
          req = body.isBlank() ? Map.of() : JsonUtil.parseObject(body);
        } catch (RuntimeException e) {
          throw new IllegalArgumentException("Invalid JSON body: " + e.getMessage());
        }
        String mode = sylph.agent.AgentSession.resolveReloadMode(req);
        Object rawPath = req.get("path");
        Path resolvedPath;
        if (rawPath == null || String.valueOf(rawPath).isBlank()) {
          resolvedPath = session.currentRomPath();
          if (resolvedPath == null) {
            throw new IllegalArgumentException("No current ROM path tracked; provide 'path' or upload a ROM");
          }
        } else {
          resolvedPath = Path.of(String.valueOf(rawPath).trim()).toAbsolutePath().normalize();
        }
        validateRomExtensionAndFile(resolvedPath);

        Map<String, Object> normalizedReq = new LinkedHashMap<>(req);
        normalizedReq.put("path", resolvedPath.toString());
        reloadRes = runSerializedRomSwap(mode, () -> session.reloadRom(normalizedReq));
      }

      Map<String, Object> resp = new LinkedHashMap<>();
      resp.put("ok", true);
      resp.putAll(reloadRes);
      sendJson(ex, 200, resp);
    } catch (IllegalArgumentException e) {
      ex.getResponseHeaders().set("Connection", "close");
      sendJson(ex, 400, Map.of("ok", false, "error", e.getMessage() != null ? e.getMessage() : "Bad request"));
    } catch (IOException e) {
      ex.getResponseHeaders().set("Connection", "close");
      sendJson(ex, 500, Map.of("ok", false, "error", "ROM swap I/O error: " + e.getMessage()));
    } catch (RuntimeException e) {
      ex.getResponseHeaders().set("Connection", "close");
      sendJson(ex, 500, Map.of("ok", false, "error", "ROM swap failed: " + e.getMessage()));
    }
  }

  @FunctionalInterface
  private interface RomSwapAction {
    Map<String, Object> run() throws IOException;
  }

  private Map<String, Object> runSerializedRomSwap(String mode, RomSwapAction action) throws IOException {
    toolsInFlight.incrementAndGet();
    try {
      if ("load_state".equals(mode) && playRunning) {
        stopPlayLoop();
      }
      synchronized (session) {
        currentTool = "sylph_reload_rom";
        currentToolStartMs = System.currentTimeMillis();
        try {
          Map<String, Object> res = action.run();
          heavyCache = null;
          heavyCacheNanos = 0L;
          if (!playRunning) {
            tap.onFrameCompleted(session, true);
            publishStaticPlayPacketFromSession();
          } else if (tap.connectedClients() > 0) {
            tap.onFrameCompleted(session, true);
          }
          return res;
        } finally {
          currentTool = null;
        }
      }
    } finally {
      toolsInFlight.decrementAndGet();
    }
  }

  private static void validateRomExtensionAndFile(Path romPath) throws IOException {
    String fn = romPath.getFileName() != null
        ? romPath.getFileName().toString().toLowerCase(java.util.Locale.ROOT)
        : "";
    if (!fn.endsWith(".sfc") && !fn.endsWith(".smc")) {
      throw new IllegalArgumentException("ROM path must end with .sfc or .smc: " + romPath.getFileName());
    }
    if (!Files.isRegularFile(romPath) || !Files.isReadable(romPath)) {
      throw new IllegalArgumentException("ROM file not found or unreadable: " + romPath);
    }
    long size = Files.size(romPath);
    if (size < sylph.agent.AgentSession.MIN_ROM_BYTES) {
      throw new IllegalArgumentException(
          "ROM file too small (" + size + " bytes; min " + sylph.agent.AgentSession.MIN_ROM_BYTES + ")");
    }
    if (size > sylph.agent.AgentSession.MAX_ROM_BYTES) {
      throw new IllegalArgumentException(
          "ROM exceeds maximum size of 16 MiB (" + sylph.agent.AgentSession.MAX_ROM_BYTES + " bytes)");
    }
  }

  private static String parseSwapModeHeader(String raw) {
    if (raw == null || raw.isBlank()) {
      return "keep_state";
    }
    String norm = raw.trim().toLowerCase(java.util.Locale.ROOT);
    return switch (norm) {
      case "keep_state", "load_state", "cold_boot" -> norm;
      default -> throw new IllegalArgumentException(
          "Invalid X-Sylph-Reload-Mode: '" + raw + "'. Expected keep_state, load_state, or cold_boot");
    };
  }

  private static boolean parseBooleanHeader(String raw, boolean defaultVal) {
    if (raw == null || raw.isBlank()) {
      return defaultVal;
    }
    String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
    if ("true".equals(s) || "1".equals(s)) return true;
    if ("false".equals(s) || "0".equals(s)) return false;
    throw new IllegalArgumentException("Invalid boolean header value: '" + raw + "'");
  }

  private static byte[] readBoundedBytes(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[16384];
    int total = 0;
    int n;
    while ((n = in.read(buf)) >= 0) {
      if (n == 0) continue;
      total += n;
      if (total > maxBytes) {
        throw new IllegalArgumentException(
            "Payload exceeds maximum allowed size (" + maxBytes + " bytes)");
      }
      out.write(buf, 0, n);
    }
    return out.toByteArray();
  }

  private static void writeBytesAtomically(Path dir, Path target, byte[] data) throws IOException {
    Files.createDirectories(dir);
    Path tmp = Files.createTempFile(dir, ".swap-", ".tmp");
    try {
      Files.write(tmp, data);
      try {
        Files.move(
            tmp,
            target,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      } catch (java.nio.file.AtomicMoveNotSupportedException e) {
        Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // best-effort cleanup
      }
    }
  }

  static String sanitizeUploadRomName(String raw) {
    if (raw == null) {
      return "swapped.sfc";
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      throw new IllegalArgumentException("Invalid X-Sylph-Rom-Name: filename is empty");
    }
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        throw new IllegalArgumentException("Invalid X-Sylph-Rom-Name: control characters not allowed");
      }
    }
    if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
      throw new IllegalArgumentException(
          "Invalid X-Sylph-Rom-Name: path separators or traversal not allowed");
    }
    StringBuilder sb = new StringBuilder(trimmed.length());
    for (int i = 0; i < trimmed.length(); i++) {
      char c = trimmed.charAt(i);
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '.' || c == '_' || c == '-') {
        sb.append(c);
      } else {
        sb.append('_');
      }
    }
    String clean = sb.toString();
    if (clean.isEmpty() || clean.startsWith(".")) {
      throw new IllegalArgumentException(
          "Invalid X-Sylph-Rom-Name: filename cannot be empty or start with '.'");
    }
    String lower = clean.toLowerCase(java.util.Locale.ROOT);
    String stem;
    String ext;
    int lastDot = clean.lastIndexOf('.');
    if (lastDot < 0) {
      stem = clean;
      ext = ".sfc";
    } else {
      String rawExt = lower.substring(lastDot);
      if (!".sfc".equals(rawExt) && !".smc".equals(rawExt)) {
        throw new IllegalArgumentException(
            "Invalid X-Sylph-Rom-Name: extension must be .sfc or .smc (got '" + rawExt + "')");
      }
      stem = clean.substring(0, lastDot);
      ext = rawExt;
    }
    boolean hasAlphaNum = false;
    for (int i = 0; i < stem.length(); i++) {
      char c = stem.charAt(i);
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
        hasAlphaNum = true;
        break;
      }
    }
    if (!hasAlphaNum) {
      throw new IllegalArgumentException(
          "Invalid X-Sylph-Rom-Name: filename stem must contain alphanumeric characters");
    }
    if (stem.length() > 120) {
      stem = stem.substring(0, 120);
    }
    return stem + ext;
  }

  /**
   * Lock-free live joypad state update for human Play Mode (`POST /api/play/input`).
   * Never blocks on `synchronized (session)` so keyboard presses register in sub-millisecond time.
   */
  private void handlePlayInputApi(HttpExchange ex) throws IOException {
    if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
      byte[] raw;
      try {
        raw = readBoundedBytes(ex.getRequestBody(), MAX_SMALL_JSON_BYTES);
      } catch (IllegalArgumentException e) {
        sendJson(ex, 413, Map.of("ok", false, "error", e.getMessage()));
        return;
      }
      String body = new String(raw, StandardCharsets.UTF_8);
      if (!body.isBlank()) {
        try {
          Map<String, Object> req = JsonUtil.parseObject(body);
          if (req.get("p1_mask") instanceof Number n) {
            playP1Mask = n.intValue() & 0x0FFF;
          }
          if (req.get("p2_mask") instanceof Number n) {
            playP2Mask = n.intValue() & 0x0FFF;
          }
          playLastClientMs = System.currentTimeMillis();
        } catch (RuntimeException e) {
          sendJson(ex, 400, Map.of("ok", false, "error", "Invalid input JSON: " + e.getMessage()));
          return;
        }
      }
    }
    sendJson(ex, 200, Map.of("ok", true, "p1_mask", playP1Mask, "p2_mask", playP2Mask));
  }

  /**
   * Start/pause/configure real-time 60 FPS Play Mode (`GET` / `POST /api/play/control`).
   */
  private void handlePlayControlApi(HttpExchange ex) throws IOException {
    if (session == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }
    if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
      byte[] raw;
      try {
        raw = readBoundedBytes(ex.getRequestBody(), MAX_SMALL_JSON_BYTES);
      } catch (IllegalArgumentException e) {
        sendJson(ex, 413, Map.of("ok", false, "error", e.getMessage()));
        return;
      }
      String body = new String(raw, StandardCharsets.UTF_8);
      Map<String, Object> req = body.isBlank() ? Map.of() : JsonUtil.parseObject(body);
      playLastClientMs = System.currentTimeMillis();
      if (req.get("fps") instanceof Number n) {
        playTargetFps = Math.max(15, Math.min(120, n.intValue()));
      } else if (req.get("speed") instanceof Number n) {
        int fps = (int) Math.round(60.0 * n.doubleValue());
        playTargetFps = Math.max(15, Math.min(120, fps));
      }
      if (req.get("audio") instanceof Boolean b) {
        playAudioEnabled = b;
      }
      if (req.get("p1_mask") instanceof Number n) {
        playP1Mask = n.intValue() & 0x0FFF;
      }
      if (req.get("p2_mask") instanceof Number n) {
        playP2Mask = n.intValue() & 0x0FFF;
      }
      if (req.get("running") instanceof Boolean b) {
        if (b) {
          startPlayLoop();
        } else {
          stopPlayLoop();
        }
      }
    }
    Map<String, Object> st = new LinkedHashMap<>();
    st.put("ok", true);
    st.put("running", playRunning);
    st.put("fps", playTargetFps);
    st.put("audio", playAudioEnabled);
    st.put("p1_mask", playP1Mask);
    st.put("clients", playStreamClients.get());
    if (session != null) {
      st.put("rom_name", session.currentRomName());
      String unsup = session.unsupportedCoprocessor();
      if (unsup != null) {
        st.put("unsupported_coprocessor", unsup);
        st.put("coprocessor_warning", session.coprocessorWarning());
      }
    }
    LiveFrame lf = latestPlayFrame;
    ViewerTap.Snapshot snap = tap.latestSnapshot();
    st.put("frame", lf != null ? lf.frameNumber : (snap != null ? snap.frameNumber : 0));
    sendJson(ex, 200, st);
  }

  private void startPlayLoop() {
    Thread prev;
    synchronized (playLifecycleLock) {
      if (closed || session == null) return;
      playLastClientMs = System.currentTimeMillis();
      if (playRunning && playLoopThread != null && playLoopThread.isAlive()) {
        return;
      }
      prev = playLoopThread;
      long gen = ++playGeneration;
      playRunning = true;
      Thread t = new Thread(() -> runPlayLoop(gen), "sylph-live-play");
      t.setDaemon(true);
      playLoopThread = t;
      t.start();
    }
    if (prev != null && prev.isAlive() && prev != Thread.currentThread()) {
      LockSupport.unpark(prev);
    }
  }

  private void stopPlayLoop() {
    Thread t;
    synchronized (playLifecycleLock) {
      playGeneration++;
      playRunning = false;
      playP1Mask = 0;
      playP2Mask = 0;
      t = playLoopThread;
    }
    if (t != null && t != Thread.currentThread()) {
      LockSupport.unpark(t);
      try {
        t.join(2000);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    }
    synchronized (playFrameLock) {
      playFrameLock.notifyAll();
    }
  }

  private void publishLiveFrame(
      int frameNo, int p1, int[] argbPixels, short[] pcm, boolean running) {
    long seq = playFrameSeq.incrementAndGet();
    LiveFrame lf = new LiveFrame(seq, frameNo, p1, argbPixels, pcm, running);
    playRing[(int) (seq & (PLAY_RING_SIZE - 1))] = lf;
    latestPlayFrame = lf;
    synchronized (playFrameLock) {
      playFrameLock.notifyAll();
    }
  }

  private void runPlayLoop(long myGen) {
    long nextTickNs = System.nanoTime();
    int rewindTick = 0;
    try {
      while (playRunning && !closed && playGeneration == myGen) {
        // Auto-pause if all Play Mode tabs disconnected for > 5 seconds.
        if (playStreamClients.get() == 0
            && (System.currentTimeMillis() - playLastClientMs) > 5_000L) {
          synchronized (playLifecycleLock) {
            if (playGeneration == myGen) {
              playRunning = false;
              playP1Mask = 0;
              playP2Mask = 0;
            }
          }
          break;
        }
        // Yield politely to agent / save-state / workbench tool requests.
        if (toolsInFlight.get() > 0) {
          LockSupport.parkNanos(5_000_000L);
          nextTickNs = System.nanoTime();
          continue;
        }

        int p1 = playP1Mask;
        int p2 = playP2Mask;
        boolean wantAudio = playAudioEnabled && playStreamClients.get() > 0;
        boolean doRewind = (rewindTick++ % 15) == 0;
        short[] pcm;
        int frameNo;
        int[] argbCopy = new int[FRAME_PIXELS];
        synchronized (session) {
          if (!playRunning || closed || playGeneration != myGen) break;
          pcm = session.stepLivePlayFrame(p1, p2, wantAudio, doRewind);
          frameNo = session.snes().frames;
          System.arraycopy(session.snes().ppu.argbFrameBuffer, 0, argbCopy, 0, argbCopy.length);
        }

        publishLiveFrame(frameNo, p1, argbCopy, pcm, true);

        int fps = playTargetFps;
        long frameNs = (fps == 60) ? 16_639_266L : (1_000_000_000L / Math.max(15, Math.min(120, fps)));
        nextTickNs += frameNs;
        long nowNs = System.nanoTime();
        long waitNs = nextTickNs - nowNs;
        if (waitNs > 100_000L) {
          LockSupport.parkNanos(waitNs);
        } else if (waitNs < -frameNs * 3L) {
          nextTickNs = nowNs;
        }
      }
    } catch (Throwable e) {
      synchronized (playLifecycleLock) {
        if (playGeneration == myGen) {
          playRunning = false;
          playP1Mask = 0;
          playP2Mask = 0;
        }
      }
      if (!(e instanceof InterruptedException)) {
        System.err.println("[sylph-play] live loop stopped due to error: " + e);
      }
    } finally {
      // Sync Workbench / SSE snapshot once when pausing Play Mode (zero SSE churn during play).
      if (!closed && session != null && !playRunning && toolsInFlight.get() == 0) {
        synchronized (session) {
          if (!playRunning) {
            tap.onFrameCompleted(session, true);
            publishStaticPlayPacketFromSession();
          }
        }
      }
    }
  }

  /** Publishes the current PPU framebuffer (with no audio) to Play Mode stream subscribers. */
  private void publishStaticPlayPacketFromSession() {
    if (session == null) return;
    int[] pixels = new int[FRAME_PIXELS];
    System.arraycopy(session.snes().ppu.argbFrameBuffer, 0, pixels, 0, pixels.length);
    int frameNo = session.snes().frames;
    int p1 = session.snes().input1.currentState & 0x0FFF;
    publishLiveFrame(frameNo, p1, pixels, null, playRunning);
  }

  /**
   * Per-client low-latency lossless encoder: persistent-palette 8-bit indexed + XOR-delta + LZ4
   * (typically 1.5-15 KB/frame, 5-15x smaller than RGB555+RLE) with automatic RGB555+LZ4 fallback
   * for >256-color color-math frames and zero-byte NO_CHANGE packets.
   */
  private static final class PlayStreamEncoder {
    private static final int PIXELS = FRAME_PIXELS;
    private final int[] colorToIdx = new int[32768];
    private final int[] palette = new int[256];
    private int palSize = 0;
    private byte[] prevIdx = new byte[PIXELS];
    private byte[] curIdx = new byte[PIXELS];
    private final byte[] xorBuf = new byte[PIXELS];
    private final byte[] rgb555Buf = new byte[PIXELS * 2];
    private final int[] lz4Hash = new int[16384];
    private final byte[] lz4Out = new byte[131072];
    private final byte[] lz4Alt = new byte[131072];
    private boolean hasPrevIdx = false;
    private int framesSinceKey = 0;

    PlayStreamEncoder() {
      Arrays.fill(colorToIdx, -1);
    }

    private void resetPalette() {
      for (int k = 0; k < palSize; k++) {
        colorToIdx[palette[k]] = -1;
      }
      palSize = 0;
      hasPrevIdx = false;
      framesSinceKey = 0;
    }

    private boolean mapToPalette(int[] argb) {
      for (int i = 0; i < PIXELS; i++) {
        int px = argbToRgb555(argb[i]);
        int idx = colorToIdx[px];
        if (idx < 0) {
          if (palSize >= 256) {
            return false;
          }
          idx = palSize++;
          palette[idx] = px;
          colorToIdx[px] = idx;
        }
        curIdx[i] = (byte) idx;
      }
      return true;
    }

    byte[] encodePacket(
        int frameNumber,
        int p1Mask,
        int[] argb,
        short[] mergedAudio,
        boolean forceKey,
        boolean running) {
      if (forceKey || framesSinceKey >= 240) {
        resetPalette();
      }
      boolean fits256 = mapToPalette(argb);
      if (!fits256 && hasPrevIdx) {
        // Palette grew past 256 across room transitions: clear stale colors and re-index cleanly.
        resetPalette();
        fits256 = mapToPalette(argb);
      }

      int codec;
      byte[] vidData;
      int vidLen;

      if (fits256) {
        if (hasPrevIdx) {
          int changed = 0;
          for (int i = 0; i < PIXELS; i++) {
            int x = (curIdx[i] ^ prevIdx[i]) & 0xFF;
            xorBuf[i] = (byte) x;
            if (x != 0) changed++;
          }
          if (changed == 0) {
            codec = CODEC_NO_CHANGE;
            vidData = null;
            vidLen = 0;
          } else {
            int xorCompLen = lz4Compress(xorBuf, PIXELS, lz4Hash, lz4Out);
            if (changed > 20000) {
              int keyCompLen = lz4Compress(curIdx, PIXELS, lz4Hash, lz4Alt);
              if (keyCompLen < xorCompLen) {
                codec = CODEC_IDX_LZ4;
                vidData = lz4Alt;
                vidLen = keyCompLen;
                framesSinceKey = 0;
              } else {
                codec = CODEC_IDX_XOR_LZ4;
                vidData = lz4Out;
                vidLen = xorCompLen;
              }
            } else {
              codec = CODEC_IDX_XOR_LZ4;
              vidData = lz4Out;
              vidLen = xorCompLen;
            }
          }
        } else {
          codec = CODEC_IDX_LZ4;
          vidLen = lz4Compress(curIdx, PIXELS, lz4Hash, lz4Out);
          vidData = lz4Out;
          framesSinceKey = 0;
        }
        byte[] tmp = prevIdx;
        prevIdx = curIdx;
        curIdx = tmp;
        hasPrevIdx = true;
        framesSinceKey++;
      } else {
        resetPalette();
        for (int i = 0; i < PIXELS; i++) {
          int px = argbToRgb555(argb[i]);
          rgb555Buf[i * 2] = (byte) (px & 0xFF);
          rgb555Buf[i * 2 + 1] = (byte) ((px >>> 8) & 0xFF);
        }
        codec = CODEC_RGB555_LZ4;
        vidLen = lz4Compress(rgb555Buf, PIXELS * 2, lz4Hash, lz4Out);
        vidData = lz4Out;
      }

      int palHeaderBytes = (codec == CODEC_IDX_LZ4 || codec == CODEC_IDX_XOR_LZ4) ? (2 + palSize * 2) : 0;
      int totalVideoBytes = palHeaderBytes + vidLen;
      int audioBytes = (mergedAudio != null && mergedAudio.length > 0) ? (mergedAudio.length * 2) : 0;

      byte[] pkt = new byte[20 + totalVideoBytes + audioBytes];
      putLe32(pkt, 0, PLAY_MAGIC);
      putLe32(pkt, 4, frameNumber);
      putLe32(
          pkt,
          8,
          (p1Mask & 0x0FFF) | ((codec & 0x0F) << 16) | (running ? FLAG_PLAY_RUNNING : 0));
      putLe32(pkt, 12, totalVideoBytes);
      putLe32(pkt, 16, audioBytes);

      int off = 20;
      if (palHeaderBytes > 0) {
        pkt[off++] = (byte) (palSize & 0xFF);
        pkt[off++] = (byte) ((palSize >>> 8) & 0xFF);
        for (int k = 0; k < palSize; k++) {
          int px = palette[k];
          pkt[off++] = (byte) (px & 0xFF);
          pkt[off++] = (byte) ((px >>> 8) & 0xFF);
        }
      }
      if (vidLen > 0 && vidData != null) {
        System.arraycopy(vidData, 0, pkt, off, vidLen);
        off += vidLen;
      }
      if (audioBytes > 0) {
        for (int i = 0; i < mergedAudio.length; i++) {
          int s = mergedAudio[i];
          pkt[off++] = (byte) (s & 0xFF);
          pkt[off++] = (byte) ((s >>> 8) & 0xFF);
        }
      }
      return pkt;
    }
  }

  private short[] collectAudioSince(long lastSentSeq, long curSeq) {
    if (lastSentSeq < 0 || curSeq <= lastSentSeq) {
      LiveFrame cur = playRing[(int) (curSeq & (PLAY_RING_SIZE - 1))];
      return (cur != null && cur.seq == curSeq) ? cur.pcmStereo : null;
    }
    long from = Math.max(lastSentSeq + 1, curSeq - 3);
    if (from == curSeq) {
      LiveFrame cur = playRing[(int) (curSeq & (PLAY_RING_SIZE - 1))];
      return (cur != null && cur.seq == curSeq) ? cur.pcmStereo : null;
    }
    int totalLen = 0;
    for (long s = from; s <= curSeq; s++) {
      LiveFrame f = playRing[(int) (s & (PLAY_RING_SIZE - 1))];
      if (f != null && f.seq == s && f.pcmStereo != null) {
        totalLen += f.pcmStereo.length;
      }
    }
    if (totalLen == 0) return null;
    short[] merged = new short[totalLen];
    int pos = 0;
    for (long s = from; s <= curSeq; s++) {
      LiveFrame f = playRing[(int) (s & (PLAY_RING_SIZE - 1))];
      if (f != null && f.seq == s && f.pcmStereo != null) {
        System.arraycopy(f.pcmStereo, 0, merged, pos, f.pcmStereo.length);
        pos += f.pcmStereo.length;
      }
    }
    return merged;
  }

  /**
   * Chunked binary 60 FPS video (Indexed-8bit + persistent-palette XOR-delta + LZ4) + continuous
   * 32,040 Hz stereo PCM16 audio stream with automatic TCP backpressure pacing.
   */
  private void handlePlayStream(HttpExchange ex) throws IOException {
    int maxVideoFps = 60;
    String query = ex.getRequestURI().getQuery();
    if (query != null) {
      for (String kv : query.split("&")) {
        if (kv.startsWith("vfps=")) {
          try {
            maxVideoFps = Math.max(10, Math.min(60, Integer.parseInt(kv.substring(5).trim())));
          } catch (NumberFormatException ignored) {
            // default 60
          }
        }
      }
    }
    if (!tryAcquireStreamSlot(ex)) {
      return;
    }
    long minVideoIntervalNs = (maxVideoFps >= 60) ? 0L : (1_000_000_000L / maxVideoFps);

    ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.getResponseHeaders().set("X-Accel-Buffering", "no");
    ex.sendResponseHeaders(200, 0);

    playStreamClients.incrementAndGet();
    playLastClientMs = System.currentTimeMillis();
    PlayStreamEncoder encoder = new PlayStreamEncoder();
    try (OutputStream os = ex.getResponseBody()) {
      // Ensure the browser paints the current frame immediately upon connecting (even if paused).
      if (latestPlayFrame == null && session != null) {
        ViewerTap.Snapshot snap = tap.latestSnapshot();
        if (snap != null) {
          int[] pxCopy = Arrays.copyOf(snap.argbPixels, snap.argbPixels.length);
          publishLiveFrame(snap.frameNumber, snap.p1Mask & 0x0FFF, pxCopy, null, playRunning);
        }
      }
      long lastSentSeq = -1L;
      long lastSentTapSeq = -1L;
      long lastWriteDoneNs = 0L;
      int backpressureSkips = 0;
      while (!closed && !Thread.currentThread().isInterrupted()) {
        LiveFrame lf = latestPlayFrame;
        if (lf != null && lf.seq != lastSentSeq) {
          long nowNs = System.nanoTime();
          boolean isFirst = (lastSentSeq < 0);
          // Respect optional client vfps cap (e.g. 30fps Lite) or TCP backpressure skip while running.
          // Never skip static/paused frames so external tool state loads render immediately.
          if (!isFirst && lf.running && playRunning) {
            if (backpressureSkips > 0 && (lf.seq - lastSentSeq) <= backpressureSkips) {
              synchronized (playFrameLock) {
                playFrameLock.wait(20);
              }
              continue;
            }
            if (minVideoIntervalNs > 0L && (nowNs - lastWriteDoneNs) < (minVideoIntervalNs - 2_000_000L)) {
              synchronized (playFrameLock) {
                playFrameLock.wait(8);
              }
              continue;
            }
          }
          short[] audio = collectAudioSince(lastSentSeq, lf.seq);
          byte[] pkt =
              encoder.encodePacket(
                  lf.frameNumber, lf.p1Mask, lf.argbPixels, audio, isFirst, lf.running);
          lastSentSeq = lf.seq;
          lastSentTapSeq = Math.max(lastSentTapSeq, tap.publishedFrames());
          playLastClientMs = System.currentTimeMillis();
          long t0 = System.nanoTime();
          os.write(pkt);
          os.flush();
          long writeNs = System.nanoTime() - t0;
          lastWriteDoneNs = System.nanoTime();
          // Adaptive TCP backpressure: if a write blocks >15ms, skip 1 video frame (keeping audio continuous).
          if (writeNs > 15_000_000L) {
            backpressureSkips = Math.min(3, backpressureSkips + 1);
          } else if (backpressureSkips > 0 && writeNs < 8_000_000L) {
            backpressureSkips--;
          }
          continue;
        }
        // When paused, also forward out-of-band ViewerTap updates (e.g. stdio CLI/MCP with --web).
        if (!playRunning) {
          ViewerTap.Snapshot snap = tap.latestSnapshot();
          if (snap != null && snap.publishSeq > lastSentTapSeq) {
            boolean isFirst = (lastSentSeq < 0 && lastSentTapSeq < 0);
            byte[] pkt =
                encoder.encodePacket(
                    snap.frameNumber, snap.p1Mask & 0x0FFF, snap.argbPixels, null, isFirst, false);
            lastSentTapSeq = snap.publishSeq;
            playLastClientMs = System.currentTimeMillis();
            os.write(pkt);
            os.flush();
            lastWriteDoneNs = System.nanoTime();
            continue;
          }
        }
        synchronized (playFrameLock) {
          if (latestPlayFrame != null && latestPlayFrame.seq != lastSentSeq) {
            continue;
          }
          playFrameLock.wait(250);
        }
      }
    } catch (IOException | InterruptedException ignored) {
      // Client disconnected
    } finally {
      activeStreamClients.decrementAndGet();
      if (playStreamClients.updateAndGet(v -> Math.max(0, v - 1)) == 0) {
        playP1Mask = 0;
        playP2Mask = 0;
      }
      playLastClientMs = System.currentTimeMillis();
    }
  }

  /** Fast standard LZ4 raw block compressor (zero allocations when caller supplies scratch buffers). */
  public static int lz4Compress(byte[] src, int srcLen, int[] hashTable, byte[] dst) {
    Arrays.fill(hashTable, -1);
    int ip = 0;
    int anchor = 0;
    int op = 0;
    int mflimit = srcLen - 12;
    int matchlimit = srcLen - 5;
    while (ip < mflimit) {
      int v =
          (src[ip] & 0xFF)
              | ((src[ip + 1] & 0xFF) << 8)
              | ((src[ip + 2] & 0xFF) << 16)
              | ((src[ip + 3] & 0xFF) << 24);
      int h = ((v * 0x9E3779B1) >>> 18) & 0x3FFF;
      int ref = hashTable[h];
      hashTable[h] = ip;
      if (ref < 0
          || ip - ref > 65535
          || src[ref] != src[ip]
          || src[ref + 1] != src[ip + 1]
          || src[ref + 2] != src[ip + 2]
          || src[ref + 3] != src[ip + 3]) {
        ip++;
        continue;
      }
      int litLen = ip - anchor;
      int tokenPos = op++;
      if (litLen >= 15) {
        dst[tokenPos] = (byte) 0xF0;
        op = writeLz4ExtraLength(dst, op, litLen - 15);
      } else {
        dst[tokenPos] = (byte) (litLen << 4);
      }
      System.arraycopy(src, anchor, dst, op, litLen);
      op += litLen;

      int offset = ip - ref;
      dst[op++] = (byte) (offset & 0xFF);
      dst[op++] = (byte) ((offset >>> 8) & 0xFF);

      int matchStart = ip + 4;
      int refCur = ref + 4;
      while (matchStart < matchlimit && src[matchStart] == src[refCur]) {
        matchStart++;
        refCur++;
      }
      int matchLen = (matchStart - ip) - 4;
      if (matchLen >= 15) {
        dst[tokenPos] |= 0x0F;
        op = writeLz4ExtraLength(dst, op, matchLen - 15);
      } else {
        dst[tokenPos] |= (byte) matchLen;
      }
      ip = matchStart;
      anchor = ip;
    }
    int lastLit = srcLen - anchor;
    int tokenPos = op++;
    if (lastLit >= 15) {
      dst[tokenPos] = (byte) 0xF0;
      op = writeLz4ExtraLength(dst, op, lastLit - 15);
    } else {
      dst[tokenPos] = (byte) (lastLit << 4);
    }
    System.arraycopy(src, anchor, dst, op, lastLit);
    op += lastLit;
    return op;
  }

  private static int writeLz4ExtraLength(byte[] dst, int op, int rem) {
    while (rem >= 255) {
      dst[op++] = (byte) 255;
      rem -= 255;
    }
    dst[op++] = (byte) rem;
    return op;
  }

  private static void putLe32(byte[] buf, int off, int v) {
    buf[off] = (byte) (v & 0xFF);
    buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
    buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
    buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
  }

  /**
   * Legacy lossless 15-bit SNES RGB555 + RLE encoder (retained for compatibility).
   */
  public static byte[] encodeRgb555Rle(int[] argb) {
    int n = argb.length;
    byte[] buf = new byte[n * 2];
    int out = 0;
    int i = 0;
    while (i < n) {
      int px = argbToRgb555(argb[i]);
      int run = 1;
      while (i + run < n && run < 0x7FFF && argbToRgb555(argb[i + run]) == px) {
        run++;
      }
      if (run >= 3) {
        int hdr = 0x8000 | run;
        buf[out++] = (byte) (hdr & 0xFF);
        buf[out++] = (byte) ((hdr >>> 8) & 0xFF);
        buf[out++] = (byte) (px & 0xFF);
        buf[out++] = (byte) ((px >>> 8) & 0xFF);
      } else {
        for (int k = 0; k < run; k++) {
          buf[out++] = (byte) (px & 0xFF);
          buf[out++] = (byte) ((px >>> 8) & 0xFF);
        }
      }
      i += run;
    }
    return Arrays.copyOf(buf, out);
  }
}
