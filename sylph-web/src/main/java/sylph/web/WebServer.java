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
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.JsonUtil;
import sylph.agent.RegionRegistry;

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
  private final RegionRegistry registry;
  private final Map<String, RegionSlot> regionSlots;
  private final RegionSlot primarySlot;
  private final String bindHost;
  private final int port;
  private final WebSecurity security;
  private final AtomicInteger activeStreamClients = new AtomicInteger(0);

  private static final class RegionSlot {
    final String id;
    final ViewerTap tap;
    final AgentSession session;
    final RegionRegistry.RegionEntry entry;

    final AtomicInteger toolsInFlight = new AtomicInteger();
    volatile String currentTool;
    volatile long currentToolStartMs;
    volatile long currentCallSeq;

    Map<String, Object> heavyCache;
    long heavyCacheNanos;

    final Object playLifecycleLock = new Object();
    final Object playFrameLock = new Object();
    volatile boolean playRunning = false;
    volatile long playGeneration = 0L;
    volatile int playTargetFps = 60;
    volatile boolean playAudioEnabled = true;
    volatile int playP1Mask = 0;
    volatile int playP2Mask = 0;
    final AtomicInteger playStreamClients = new AtomicInteger(0);
    volatile long playLastClientMs = 0L;
    final LiveFrame[] playRing = new LiveFrame[PLAY_RING_SIZE];
    volatile LiveFrame latestPlayFrame = null;
    final AtomicLong playFrameSeq = new AtomicLong(0);
    Thread playLoopThread = null;

    RegionSlot(String id, ViewerTap tap, AgentSession session, RegionRegistry.RegionEntry entry) {
      this.id = id;
      this.tap = tap;
      this.session = session;
      this.entry = entry;
    }
  }

  public WebServer(ViewerTap tap, int requestedPort) throws IOException {
    this(tap, null, DEFAULT_HOST, requestedPort, null, null);
  }

  public WebServer(ViewerTap tap, AgentSession session, int requestedPort) throws IOException {
    this(tap, session, DEFAULT_HOST, requestedPort, null, null);
  }

  public WebServer(ViewerTap tap, AgentSession session, int requestedPort, String password)
      throws IOException {
    this(tap, session, DEFAULT_HOST, requestedPort, password, null);
  }

  public WebServer(
      ViewerTap tap,
      AgentSession session,
      String host,
      int requestedPort,
      String password,
      String publicOrigin)
      throws IOException {
    this(
        session != null ? createSingleRegistryWithHashes(session) : null,
        Map.of(RegionRegistry.DEFAULT_PRIMARY_REGION, tap),
        host,
        requestedPort,
        password,
        publicOrigin);
  }

  public WebServer(
      RegionRegistry registry, Map<String, ViewerTap> taps, int requestedPort)
      throws IOException {
    this(registry, taps, DEFAULT_HOST, requestedPort, null, null);
  }

  public WebServer(
      RegionRegistry registry,
      Map<String, ViewerTap> taps,
      String host,
      int requestedPort,
      String password,
      String publicOrigin)
      throws IOException {
    this.registry = registry;
    Map<String, RegionSlot> slots = new LinkedHashMap<>();
    if (registry == null) {
      ViewerTap primaryTap =
          taps != null ? taps.get(RegionRegistry.DEFAULT_PRIMARY_REGION) : null;
      if (primaryTap == null) {
        primaryTap = new ViewerTap(10);
      }
      slots.put(
          RegionRegistry.DEFAULT_PRIMARY_REGION,
          new RegionSlot(RegionRegistry.DEFAULT_PRIMARY_REGION, primaryTap, null, null));
      this.regionSlots = Collections.unmodifiableMap(slots);
      this.primarySlot = slots.get(RegionRegistry.DEFAULT_PRIMARY_REGION);
    } else {
      for (RegionRegistry.RegionEntry entry : registry.entries()) {
        ViewerTap regionTap = taps != null ? taps.get(entry.id) : null;
        if (regionTap == null) {
          regionTap = new ViewerTap(10);
          synchronized (entry.session) {
            regionTap.onFrameCompleted(entry.session, true);
          }
        }
        synchronized (entry.session) {
          if (entry.snapshot().stateHash().isEmpty()) {
            entry.refreshFromSession(true);
          }
        }
        slots.put(entry.id, new RegionSlot(entry.id, regionTap, entry.session, entry));
      }
      this.regionSlots = Collections.unmodifiableMap(slots);
      this.primarySlot = slots.get(registry.primaryId());
    }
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
    this.server.createContext("/api/regions", guard(this::handleRegionsApi, false));
    this.server.createContext("/api/lockstep", guard(this::handleLockstepApi, false));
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

  private static RegionRegistry createSingleRegistryWithHashes(AgentSession session) {
    RegionRegistry reg = RegionRegistry.single(session);
    synchronized (session) {
      reg.primary().refreshFromSession(true);
    }
    return reg;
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

  private final AtomicLong callSeq = new AtomicLong();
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

  private static String queryParam(HttpExchange ex, String name) {
    String rawQuery = ex.getRequestURI().getRawQuery();
    if (rawQuery == null || rawQuery.isEmpty()) {
      return null;
    }
    for (String kv : rawQuery.split("&")) {
      int eq = kv.indexOf('=');
      String kRaw = eq >= 0 ? kv.substring(0, eq) : kv;
      String k = URLDecoder.decode(kRaw, StandardCharsets.UTF_8);
      if (name.equals(k)) {
        String vRaw = eq >= 0 ? kv.substring(eq + 1) : "";
        return URLDecoder.decode(vRaw, StandardCharsets.UTF_8);
      }
    }
    return null;
  }

  private RegionSlot resolveRegionByRawId(HttpExchange ex, String rawRegion) throws IOException {
    if (rawRegion == null) {
      return primarySlot;
    }
    if (rawRegion.isBlank()) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Invalid region ID: ''"));
      return null;
    }
    try {
      String norm = RegionRegistry.normalizeRegionId(rawRegion);
      RegionSlot slot = regionSlots.get(norm);
      if (slot == null) {
        sendJson(ex, 404, Map.of("ok", false, "error", "Unknown region: '" + norm + "'"));
        return null;
      }
      return slot;
    } catch (IllegalArgumentException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", e.getMessage()));
      return null;
    }
  }

  private RegionSlot resolveRegionSlot(HttpExchange ex) throws IOException {
    String raw;
    try {
      raw = queryParam(ex, "region");
    } catch (IllegalArgumentException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Invalid URL encoding in query string"));
      return null;
    }
    return resolveRegionByRawId(ex, raw);
  }

  private boolean isMultiRegion() {
    return registry != null && registry.isMultiRegion();
  }

  private boolean isSlotPlayRunning(RegionSlot slot) {
    if (slot == null) return false;
    return slot.playRunning || (lockstepPlayRunning && lockstepPlayMembers.contains(slot.id));
  }

  private RegionRegistry.RuntimeOverlay overlayFor(String regionId) {
    RegionSlot slot = regionSlots.get(regionId);
    if (slot == null) {
      return RegionRegistry.RuntimeOverlay.IDLE;
    }
    String tool = slot.currentTool;
    boolean running = isSlotPlayRunning(slot);
    Integer frameOv = null;
    String modeOv = null;
    Boolean taintedOv = null;
    if (running) {
      LiveFrame lf = slot.latestPlayFrame;
      if (lf != null) {
        frameOv = lf.frameNumber;
      }
    } else if (slot.tap != null) {
      ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
      RegionRegistry.RegionSnapshot es = slot.entry != null ? slot.entry.snapshot() : null;
      if (snap != null && (es == null || (snap.publishNanos - es.capturedNanos()) > 0L)) {
        frameOv = snap.frameNumber;
        modeOv = snap.mode;
        taintedOv = snap.tainted;
      }
    }
    return new RegionRegistry.RuntimeOverlay(
        tool != null, tool, running, frameOv, modeOv, taintedOv);
  }

  private List<Map<String, Object>> buildRegionsList() {
    if (registry == null) {
      return List.of();
    }
    return registry.buildRegionsList(this::overlayFor);
  }

  private void onRegionMutatedLocked(String regionId) {
    RegionSlot slot = regionSlots.get(regionId);
    if (slot == null || slot.session == null) return;
    slot.heavyCache = null;
    slot.heavyCacheNanos = 0L;
    if (slot.entry != null) {
      slot.entry.refreshFromSession(true);
    }
    if (!isSlotPlayRunning(slot)) {
      slot.tap.onFrameCompleted(slot.session, true);
      publishStaticPlayPacketFromSession(slot);
    } else if (slot.tap.connectedClients() > 0) {
      slot.tap.onFrameCompleted(slot.session, true);
    }
  }

  /** GET /api/regions (lock-free): lists all loaded regions without host filesystem paths. */
  private void handleRegionsApi(HttpExchange ex) throws IOException {
    if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
      ex.getResponseHeaders().set("Allow", "GET");
      sendJson(ex, 405, Map.of("ok", false, "error", "Method not allowed"));
      return;
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("primary_region", primarySlot.id);
    out.put("regions", buildRegionsList());
    sendJson(ex, 200, out);
  }

  /** GET (lock-free) / POST /api/lockstep: inspect or update multi-region lockstep config. */
  private void handleLockstepApi(HttpExchange ex) throws IOException {
    if (registry == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }
    String method = ex.getRequestMethod();
    if ("GET".equalsIgnoreCase(method)) {
      sendJson(ex, 200, registry.buildLockstepStatusPayload(this::overlayFor, false));
      return;
    }
    if (!"POST".equalsIgnoreCase(method)) {
      ex.getResponseHeaders().set("Allow", "GET, POST");
      sendJson(ex, 405, Map.of("ok", false, "error", "Method not allowed"));
      return;
    }
    byte[] raw;
    try {
      raw = readBoundedBytes(ex.getRequestBody(), MAX_SMALL_JSON_BYTES);
    } catch (IllegalArgumentException e) {
      sendJson(ex, 413, Map.of("ok", false, "error", e.getMessage()));
      return;
    }
    String body = new String(raw, StandardCharsets.UTF_8);
    Map<String, Object> req;
    try {
      req = body.isBlank() ? Map.of() : JsonUtil.parseObject(body);
    } catch (RuntimeException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Invalid JSON body: " + e.getMessage()));
      return;
    }
    try {
      RegionRegistry.LockstepConfig next = registry.configureLockstep(req);
      if (lockstepPlayRunning && (!next.enabled() || !next.members().equals(lockstepPlayMembers))) {
        stopLockstepPlayLoop();
      }
      sendJson(ex, 200, registry.buildLockstepStatusPayload(this::overlayFor, false));
    } catch (IllegalArgumentException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", e.getMessage()));
    }
  }

  // Heavy workbench fields (ROM map over the whole cart, call graph, struct detector, 80k+ asset
  // transfers) are cached for a few seconds per region: an open Workbench tab used to recompute
  // ~27 MB of JSON several times per second under the session lock, starving the agent.
  private static final long HEAVY_TTL_NANOS = 8_000_000_000L;
  private static final int MAX_INSPECT_ASSET_TRANSFERS = 3000;

  @SuppressWarnings("unchecked")
  private Map<String, Object> heavyWorkbenchFields(RegionSlot slot) throws IOException {
    long now = System.nanoTime();
    if (slot.heavyCache != null && now - slot.heavyCacheNanos < HEAVY_TTL_NANOS) {
      return slot.heavyCache;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("rom_map", slot.session.romMap(Map.of()));
    m.put("functions", slot.session.functions(Map.of("limit", 90)));
    m.put("structs", slot.session.structs(Map.of()));
    Map<String, Object> assets = new LinkedHashMap<>(slot.session.assets());
    if (assets.get("transfers") instanceof List<?> tr && tr.size() > MAX_INSPECT_ASSET_TRANSFERS) {
      assets.put("transfers", new ArrayList<>(tr.subList(tr.size() - MAX_INSPECT_ASSET_TRANSFERS, tr.size())));
      assets.put("transfers_truncated_for_ui", tr.size());
    }
    m.put("assets", assets);
    slot.heavyCache = m;
    slot.heavyCacheNanos = now;
    return m;
  }

  /**
   * GET  /api/panels[?region=<id>]          -> {panels:[...], visible:[...]}
   * POST /api/panels[?region=<id>] {visible:[keys]} -> sets visible plugin panels.
   * Lock-free; when no agent call is running the new selection is rendered + pushed immediately.
   */
  @SuppressWarnings("unchecked")
  private void handlePanelsApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    Map<String, Object> payload = new LinkedHashMap<>();
    sylph.agent.PluginManager pm = slot.session == null ? null : slot.session.pluginsIfPresent();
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
        if (slot.toolsInFlight.get() == 0) {
          synchronized (slot.session) {
            slot.tap.onFrameCompleted(slot.session, true);
          }
        }
      }
    }
    payload.put("panels", pm == null ? List.of() : pm.listPanels());
    payload.put("visible", pm == null ? List.of() : List.copyOf(pm.visiblePanels()));
    if (slot.session != null && slot.session.snes().cart.header != null) {
      payload.put("rom_title", slot.session.snes().cart.header.name);
    }
    sendJson(ex, 200, payload);
  }

  /** GET /api/plugins/logs?since=N&plugin=id&region=<id> (lock-free). */
  private void handlePluginLogsApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    long since = 0;
    String plugin = null;
    String q = ex.getRequestURI().getRawQuery();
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
    sylph.agent.PluginManager pm = slot.session == null ? null : slot.session.pluginsIfPresent();
    sendJson(ex, 200, pm == null ? Map.of("last_seq", 0, "lines", List.of()) : pm.logs(since, 500, plugin));
  }

  /**
   * Lock-free cooperative cancel: flags the targeted region's session so a long-running sylph_step
   * / run_until / sim / plugin call stops at its next boundary (does NOT take the session lock).
   */
  private void handleCancelApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    if (slot.session != null) {
      slot.session.requestCancel();
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("cancel_requested", true);
    if (isMultiRegion() || queryParam(ex, "region") != null) {
      out.put("region", slot.id);
    }
    sendJson(ex, 200, out);
  }

  /**
   * GET /api/status[?region=<id>] (lock-free): which tool holds the targeted session, for how long,
   * how many requests are queued behind it, and the latest published frame. Never blocks behind a
   * long tool call.
   */
  private void handleStatusApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    Map<String, Object> st = new LinkedHashMap<>();
    String tool = slot.currentTool;
    st.put("busy", tool != null);
    st.put("running_tool", tool);
    st.put("elapsed_ms", tool != null ? System.currentTimeMillis() - slot.currentToolStartMs : 0);
    st.put("queued", Math.max(0, slot.toolsInFlight.get() - (tool != null ? 1 : 0)));
    st.put("cancel_requested", slot.session != null && slot.session.isCancelRequested());
    ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
    if (snap != null) {
      st.put("frame", snap.frameNumber);
      st.put("mode", snap.mode);
      st.put("tainted", snap.tainted);
      st.put("last_input", snap.lastInputSummary);
    }
    if (slot.session != null) {
      st.put("rom_name", slot.session.currentRomName());
      String unsup = slot.session.unsupportedCoprocessor();
      if (unsup != null) {
        st.put("unsupported_coprocessor", unsup);
        st.put("coprocessor_warning", slot.session.coprocessorWarning());
      }
    }
    sylph.agent.PluginManager pm = slot.session == null ? null : slot.session.pluginsIfPresent();
    if (pm != null) {
      Object lastSeq = pm.logs(Long.MAX_VALUE, 1, null).get("last_seq");
      st.put("plugin_log_last_seq", lastSeq);
    }
    st.put("primary_region", primarySlot.id);
    st.put("regions", buildRegionsList());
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
    stopLockstepPlayLoop();
    for (RegionSlot slot : regionSlots.values()) {
      stopPlayLoop(slot);
    }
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
    if (resolveRegionSlot(ex) == null) return;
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
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
    byte[] png = encodePng(snap != null ? snap.argbPixels : new int[256 * 224], 256, 224);
    ex.getResponseHeaders().set("Content-Type", "image/png");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.sendResponseHeaders(200, png.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(png);
    }
  }

  private void handleSessionsApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("connected_clients", slot.tap.connectedClients());
    payload.put("published_frames", slot.tap.publishedFrames());
    payload.put("skipped_frames", slot.tap.skippedFrames());
    if (snap != null) {
      payload.put("frame", snap.frameNumber);
      payload.put("session", snap.sessionName);
      payload.put("mode", snap.mode);
      payload.put("tainted", snap.tainted);
      payload.put("last_input", snap.lastInputSummary);
      payload.put("observation", snap.observation);
    }
    payload.put("primary_region", primarySlot.id);
    payload.put("regions", buildRegionsList());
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
    if (primarySlot.session == null || registry == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }
    String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    String toolName = "?";
    Map<String, Object> parsedReq = null;
    boolean hasId = false;
    Object reqId = null;
    boolean noWait = false;
    long timeoutMs = 0;
    try {
      parsedReq = JsonUtil.parseObject(reqBody);
      if (parsedReq.containsKey("id")) {
        hasId = true;
        reqId = parsedReq.get("id");
      }
      toolName = String.valueOf(parsedReq.getOrDefault("tool", parsedReq.getOrDefault("cmd", "sylph_observe")));
      noWait = Boolean.FALSE.equals(parsedReq.get("wait"));
      if (parsedReq.get("timeout_ms") instanceof Number n) {
        timeoutMs = n.longValue();
      }
    } catch (RuntimeException e) {
      sendJson(ex, 200, Map.of("ok", false, "error", e.getMessage() != null ? e.getMessage() : "Invalid JSON"));
      return;
    }

    JsonLinesCli.ParsedRegionCall parsedCall =
        JsonLinesCli.extractRegionCall(parsedReq, toolName, registry);
    String rawRegion = parsedCall.regionExplicit() ? parsedCall.regionId() : null;
    boolean regionExplicit = parsedCall.regionExplicit();
    if (!regionExplicit) {
      try {
        String qRegion = queryParam(ex, "region");
        if (qRegion != null) {
          rawRegion = qRegion;
          regionExplicit = true;
        }
      } catch (IllegalArgumentException e) {
        sendJson(ex, 400, Map.of("ok", false, "error", "Invalid URL encoding in query string"));
        return;
      }
    }

    if (RegionRegistry.isLockstepTool(toolName)) {
      String explicitResolvedId = null;
      if (regionExplicit) {
        RegionSlot checkSlot = resolveRegionByRawId(ex, rawRegion);
        if (checkSlot == null) return;
        explicitResolvedId = checkSlot.id;
      }
      handleLockstepToolApi(
          ex, toolName, parsedCall.args(), hasId, reqId, explicitResolvedId, noWait, timeoutMs);
      return;
    }

    RegionSlot slot = regionExplicit ? resolveRegionByRawId(ex, rawRegion) : primarySlot;
    if (slot == null) return;

    boolean pausePlay = shouldPausePlayForTool(toolName, parsedReq);
    String busyTool = slot.currentTool;
    String respJson;
    if (noWait && busyTool != null) {
      Map<String, Object> busy = new LinkedHashMap<>();
      if (hasId) busy.put("id", reqId);
      busy.put("ok", false);
      busy.put("busy", true);
      busy.put("error", "session busy: " + busyTool + " running for "
          + (System.currentTimeMillis() - slot.currentToolStartMs) + " ms (POST /api/cancel to stop it)");
      busy.put("running_tool", busyTool);
      busy.put("elapsed_ms", System.currentTimeMillis() - slot.currentToolStartMs);
      busy.put("queued", Math.max(0, slot.toolsInFlight.get() - 1));
      if (regionExplicit || isMultiRegion()) {
        busy.put("region", slot.id);
      }
      respJson = JsonUtil.toJson(busy);
    } else {
      slot.toolsInFlight.incrementAndGet();
      try {
        // Pause real-time Play Mode BEFORE taking the session lock whenever an agent/tool
        // mutates the live timeline so runPlayLoop() / runLockstepPlayLoop() can never interleave.
        if (pausePlay) {
          if (lockstepPlayRunning && lockstepPlayMembers.contains(slot.id)) {
            stopLockstepPlayLoop();
          }
          if (slot.playRunning) {
            stopPlayLoop(slot);
          }
        }
        synchronized (slot.session) {
          long seq = callSeq.incrementAndGet();
          slot.currentCallSeq = seq;
          slot.currentTool = toolName;
          slot.currentToolStartMs = System.currentTimeMillis();
          java.util.concurrent.ScheduledFuture<?> timer = null;
          java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
          if (timeoutMs > 0) {
            timer = watchdog.schedule(() -> {
              if (slot.currentCallSeq == seq && slot.currentTool != null) {
                fired.set(true);
                slot.session.requestCancel();
              }
            }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
          }
          Map<String, Object> response = new LinkedHashMap<>();
          try {
            slot.session.clearCancel();
            Map<String, Object> result =
                JsonLinesCli.dispatchTool(slot.session, toolName, parsedCall.args());
            if ("sylph_reload_rom".equalsIgnoreCase(toolName) || "reload_rom".equalsIgnoreCase(toolName)) {
              slot.heavyCache = null;
              slot.heavyCacheNanos = 0L;
            }
            if (slot.entry != null) {
              slot.entry.refreshFromSession(true);
            }
            if (!isSlotPlayRunning(slot)) {
              slot.tap.onFrameCompleted(slot.session, true);
              publishStaticPlayPacketFromSession(slot);
            } else if (slot.tap.connectedClients() > 0) {
              slot.tap.onFrameCompleted(slot.session, true);
            }
            if (hasId) response.put("id", reqId);
            response.put("ok", true);
            response.put("tool", toolName);
            if (regionExplicit || isMultiRegion()) {
              response.put("region", slot.id);
            }
            response.put("result", result);
          } catch (Exception e) {
            if (hasId) response.put("id", reqId);
            response.put("ok", false);
            if (regionExplicit || isMultiRegion()) {
              response.put("region", slot.id);
            }
            response.put("error", e.getMessage());
          } finally {
            if (timer != null) {
              timer.cancel(false);
            }
            slot.currentTool = null;
          }
          if (fired.get()) {
            Map<String, Object> withTimeout = new LinkedHashMap<>();
            withTimeout.put("timeout_ms_reached", true);
            withTimeout.putAll(response);
            response = withTimeout;
          }
          respJson = JsonUtil.toJson(response);
        }
      } finally {
        slot.toolsInFlight.decrementAndGet();
      }
    }
    byte[] out = respJson.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    ex.sendResponseHeaders(200, out.length);
    try (OutputStream os = ex.getResponseBody()) {
      os.write(out);
    }
  }

  private void handleLockstepToolApi(
      HttpExchange ex,
      String toolName,
      Map<String, Object> args,
      boolean hasId,
      Object reqId,
      String explicitRegionId,
      boolean noWait,
      long timeoutMs) throws IOException {
    Map<String, Object> safeArgs = args == null ? Map.of() : args;
    String op = safeArgs.get("op") != null
        ? String.valueOf(safeArgs.get("op")).trim().toLowerCase(Locale.ROOT)
        : "status";
    if (op.isEmpty()) op = "status";

    List<RegionRegistry.RegionEntry> participants;
    try {
      participants = new ArrayList<>(registry.resolveLockstepParticipants(safeArgs));
    } catch (IllegalArgumentException e) {
      Map<String, Object> err = new LinkedHashMap<>();
      if (hasId) err.put("id", reqId);
      err.put("ok", false);
      if (explicitRegionId != null) err.put("region", explicitRegionId);
      err.put("error", e.getMessage());
      sendJson(ex, 200, err);
      return;
    }
    participants.sort(Comparator.comparing(e -> e.id));
    List<RegionSlot> partSlots = new ArrayList<>(participants.size());
    for (RegionRegistry.RegionEntry pe : participants) {
      RegionSlot ps = regionSlots.get(pe.id);
      if (ps != null) partSlots.add(ps);
    }

    if (noWait) {
      for (RegionSlot ps : partSlots) {
        String busyTool = ps.currentTool;
        if (busyTool != null) {
          Map<String, Object> busy = new LinkedHashMap<>();
          if (hasId) busy.put("id", reqId);
          busy.put("ok", false);
          busy.put("busy", true);
          busy.put("region", ps.id);
          busy.put("error", "region '" + ps.id + "' busy: " + busyTool + " running for "
              + (System.currentTimeMillis() - ps.currentToolStartMs) + " ms");
          busy.put("running_tool", busyTool);
          busy.put("elapsed_ms", System.currentTimeMillis() - ps.currentToolStartMs);
          busy.put("queued", Math.max(0, ps.toolsInFlight.get() - 1));
          sendJson(ex, 200, busy);
          return;
        }
      }
    }

    for (RegionSlot ps : partSlots) {
      ps.toolsInFlight.incrementAndGet();
    }
    Map<String, Object> response = new LinkedHashMap<>();
    try {
      if ("step".equals(op) || "load_pair".equals(op)) {
        if (lockstepPlayRunning) {
          stopLockstepPlayLoop();
        }
        for (RegionSlot ps : partSlots) {
          if (ps.playRunning) {
            stopPlayLoop(ps);
          }
        }
      }
      if ("configure".equals(op)) {
        try {
          RegionRegistry.LockstepConfig next = registry.configureLockstep(safeArgs);
          if (lockstepPlayRunning && (!next.enabled() || !next.members().equals(lockstepPlayMembers))) {
            stopLockstepPlayLoop();
          }
          RegionRegistry.withLocksVoid(registry.entries(), () -> {
            for (RegionRegistry.RegionEntry e : registry.entries()) {
              e.refreshFromSession(true);
            }
          });
          Map<String, Object> result = registry.buildLockstepStatusPayload(this::overlayFor, true);
          if (hasId) response.put("id", reqId);
          response.put("ok", true);
          response.put("tool", toolName);
          if (explicitRegionId != null) response.put("region", explicitRegionId);
          response.put("result", result);
        } catch (Exception e) {
          if (hasId) response.put("id", reqId);
          response.put("ok", false);
          if (explicitRegionId != null) response.put("region", explicitRegionId);
          response.put("error", e.getMessage());
        }
      } else {
        long seq = callSeq.incrementAndGet();
        java.util.concurrent.atomic.AtomicBoolean fired = new java.util.concurrent.atomic.AtomicBoolean();
        Map<String, Object> inner = RegionRegistry.withLocks(participants, () -> {
          long nowMs = System.currentTimeMillis();
          for (RegionSlot ps : partSlots) {
            ps.currentCallSeq = seq;
            ps.currentTool = toolName;
            ps.currentToolStartMs = nowMs;
          }
          java.util.concurrent.ScheduledFuture<?> timer = null;
          if (timeoutMs > 0 && !partSlots.isEmpty()) {
            timer = watchdog.schedule(() -> {
              fired.set(true);
              for (RegionSlot ps : partSlots) {
                if (ps.currentCallSeq == seq && ps.currentTool != null) {
                  ps.session.requestCancel();
                }
              }
            }, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
          }
          Map<String, Object> r = new LinkedHashMap<>();
          try {
            Map<String, Object> result =
                registry.dispatchLockstep(safeArgs, this::overlayFor, this::onRegionMutatedLocked);
            if (hasId) r.put("id", reqId);
            r.put("ok", true);
            r.put("tool", toolName);
            if (explicitRegionId != null) r.put("region", explicitRegionId);
            r.put("result", result);
          } catch (Exception e) {
            if (hasId) r.put("id", reqId);
            r.put("ok", false);
            if (explicitRegionId != null) r.put("region", explicitRegionId);
            r.put("error", e.getMessage());
          } finally {
            if (timer != null) {
              timer.cancel(false);
            }
            for (RegionSlot ps : partSlots) {
              ps.currentTool = null;
            }
          }
          return r;
        });
        if (fired.get()) {
          response.put("timeout_ms_reached", true);
        }
        response.putAll(inner);
      }
    } finally {
      for (RegionSlot ps : partSlots) {
        ps.toolsInFlight.decrementAndGet();
      }
    }
    sendJson(ex, 200, response);
  }

  @SuppressWarnings("unchecked")
  private void handleInspectApi(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    Map<String, Object> payload = new LinkedHashMap<>();
    int palIdx = 0;
    boolean fastMode = false;
    Integer clickX = null;
    Integer clickY = null;
    String query = ex.getRequestURI().getRawQuery();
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

    AgentSession session = slot.session;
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
          payload.putAll(heavyWorkbenchFields(slot));
        }
        payload.put("timetravel", session.getTimeTravelAndTrajectoryMap());
        payload.put("audio_dsp", session.getAudioDspSnapshot());
        payload.put("observation", session.observe("full"));
        payload.put("fast_mode", fastMode);
      }
    } else {
      ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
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
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    String onceParam = ex.getRequestURI().getRawQuery();
    boolean singleShot = onceParam != null && onceParam.contains("once=1");
    if (!singleShot && !tryAcquireStreamSlot(ex)) {
      return;
    }

    ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    ex.getResponseHeaders().set("X-Accel-Buffering", "no");
    ex.getResponseHeaders().set("Connection", "keep-alive");
    ex.sendResponseHeaders(200, 0);

    slot.tap.onClientConnected();
    try (OutputStream os = ex.getResponseBody()) {
      long lastSentSeq = -1L;
      Map<String, Long> sentPanelRevs = new java.util.HashMap<>();
      while (!Thread.currentThread().isInterrupted()) {
        ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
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
      slot.tap.onClientDisconnected();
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

  private volatile boolean closed = false;
  private final Object lockstepLifecycleLock = new Object();
  private volatile boolean lockstepPlayRunning = false;
  private volatile long lockstepPlayGeneration = 0L;
  private volatile List<String> lockstepPlayMembers = List.of();
  private volatile int lockstepPlayTargetFps = 60;
  private Thread lockstepPlayThread = null;

  /**
   * Password-guarded on-demand ROM reload/swap endpoint (`POST /api/rom/swap[?region=<id>]`).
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
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    AgentSession session = slot.session;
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
            : Path.of(System.getProperty("java.io.tmpdir"), "sylph-swapped-" + slot.id);
        final Path swappedDir = rawSwappedDir.toAbsolutePath().normalize();
        Path targetPath = swappedDir.resolve(safeName).normalize();
        if (!targetPath.startsWith(swappedDir)) {
          throw new IllegalArgumentException("Invalid upload target path");
        }

        reloadRes = runSerializedRomSwap(slot, mode, () -> {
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
        reloadRes = runSerializedRomSwap(slot, mode, () -> session.reloadRom(normalizedReq));
      }

      Map<String, Object> resp = new LinkedHashMap<>();
      resp.put("ok", true);
      if (isMultiRegion() || queryParam(ex, "region") != null) {
        resp.put("region", slot.id);
      }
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

  private Map<String, Object> runSerializedRomSwap(RegionSlot slot, String mode, RomSwapAction action)
      throws IOException {
    slot.toolsInFlight.incrementAndGet();
    try {
      if ("load_state".equals(mode)) {
        if (lockstepPlayRunning && lockstepPlayMembers.contains(slot.id)) {
          stopLockstepPlayLoop();
        }
        if (slot.playRunning) {
          stopPlayLoop(slot);
        }
      }
      synchronized (slot.session) {
        slot.currentTool = "sylph_reload_rom";
        slot.currentToolStartMs = System.currentTimeMillis();
        try {
          Map<String, Object> res = action.run();
          onRegionMutatedLocked(slot.id);
          return res;
        } finally {
          slot.currentTool = null;
        }
      }
    } finally {
      slot.toolsInFlight.decrementAndGet();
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

  private List<RegionSlot> resolveLockstepSlotsOrSendError(HttpExchange ex) throws IOException {
    if (registry == null) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Lockstep is not enabled"));
      return null;
    }
    RegionRegistry.LockstepConfig cfg = registry.lockstepConfig();
    if (!cfg.enabled() || cfg.members().size() < 2) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Lockstep is not enabled"));
      return null;
    }
    List<RegionSlot> out = new ArrayList<>(cfg.members().size());
    for (String id : cfg.members()) {
      RegionSlot s = regionSlots.get(id);
      if (s != null) out.add(s);
    }
    if (out.isEmpty()) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Lockstep has no active members"));
      return null;
    }
    return out;
  }

  /**
   * Lock-free live joypad state update for human Play Mode
   * (`GET` / `POST /api/play/input[?region=<id>|lockstep|all]`).
   * Never blocks on `synchronized (session)` so keyboard presses register in sub-millisecond time.
   */
  private void handlePlayInputApi(HttpExchange ex) throws IOException {
    String rawRegion;
    try {
      rawRegion = queryParam(ex, "region");
    } catch (IllegalArgumentException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Invalid URL encoding in query string"));
      return;
    }
    Map<String, Object> req = Map.of();
    boolean isPost = "POST".equalsIgnoreCase(ex.getRequestMethod());
    if (isPost) {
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
          req = JsonUtil.parseObject(body);
        } catch (RuntimeException e) {
          sendJson(ex, 400, Map.of("ok", false, "error", "Invalid input JSON: " + e.getMessage()));
          return;
        }
      }
    }

    String regionNorm = rawRegion == null ? null : rawRegion.trim().toLowerCase(Locale.ROOT);
    boolean wantAll = "all".equals(regionNorm);
    boolean wantLockstep = "lockstep".equals(regionNorm) || Boolean.TRUE.equals(req.get("lockstep"));

    List<RegionSlot> targets;
    boolean isBroadcast = false;
    RegionSlot singleSlot = null;
    if (wantAll) {
      targets = new ArrayList<>(regionSlots.values());
      isBroadcast = true;
    } else if (wantLockstep) {
      targets = resolveLockstepSlotsOrSendError(ex);
      if (targets == null) return;
      isBroadcast = true;
    } else {
      singleSlot = resolveRegionByRawId(ex, rawRegion);
      if (singleSlot == null) return;
      RegionRegistry.LockstepConfig cfg = registry != null ? registry.lockstepConfig() : null;
      if (isPost && cfg != null && cfg.enabled() && cfg.broadcastInput()
          && cfg.members().contains(singleSlot.id)) {
        targets = new ArrayList<>(cfg.members().size());
        for (String id : cfg.members()) {
          RegionSlot s = regionSlots.get(id);
          if (s != null) targets.add(s);
        }
        isBroadcast = targets.size() > 1;
      } else {
        targets = List.of(singleSlot);
      }
    }

    if (isPost) {
      Integer p1 = req.get("p1_mask") instanceof Number n ? (n.intValue() & 0x0FFF) : null;
      Integer p2 = req.get("p2_mask") instanceof Number n ? (n.intValue() & 0x0FFF) : null;
      long now = System.currentTimeMillis();
      for (RegionSlot t : targets) {
        if (p1 != null) t.playP1Mask = p1;
        if (p2 != null) t.playP2Mask = p2;
        t.playLastClientMs = now;
      }
    }

    RegionSlot rep = singleSlot != null ? singleSlot : targets.get(0);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("p1_mask", rep.playP1Mask);
    out.put("p2_mask", rep.playP2Mask);
    if (isBroadcast || wantAll || wantLockstep) {
      List<String> ids = new ArrayList<>(targets.size());
      Map<String, Object> masks = new LinkedHashMap<>();
      for (RegionSlot t : targets) {
        ids.add(t.id);
        masks.put(t.id, Map.of("p1_mask", t.playP1Mask, "p2_mask", t.playP2Mask));
      }
      out.put("broadcast", true);
      out.put("targets", ids);
      out.put("masks", masks);
    }
    sendJson(ex, 200, out);
  }

  /**
   * Start/pause/configure real-time 60 FPS Play Mode
   * (`GET` / `POST /api/play/control[?region=<id>|lockstep|all]`).
   */
  private void handlePlayControlApi(HttpExchange ex) throws IOException {
    if (primarySlot.session == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }
    String rawRegion;
    try {
      rawRegion = queryParam(ex, "region");
    } catch (IllegalArgumentException e) {
      sendJson(ex, 400, Map.of("ok", false, "error", "Invalid URL encoding in query string"));
      return;
    }
    Map<String, Object> req = Map.of();
    boolean isPost = "POST".equalsIgnoreCase(ex.getRequestMethod());
    if (isPost) {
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
          req = JsonUtil.parseObject(body);
        } catch (RuntimeException e) {
          sendJson(ex, 400, Map.of("ok", false, "error", "Invalid control JSON: " + e.getMessage()));
          return;
        }
      }
    }

    String regionNorm = rawRegion == null ? null : rawRegion.trim().toLowerCase(Locale.ROOT);
    boolean wantAll = "all".equals(regionNorm);
    boolean wantLockstep = "lockstep".equals(regionNorm) || Boolean.TRUE.equals(req.get("lockstep"));

    Integer newFps = null;
    if (req.get("fps") instanceof Number n) {
      newFps = Math.max(15, Math.min(120, n.intValue()));
    } else if (req.get("speed") instanceof Number n) {
      newFps = Math.max(15, Math.min(120, (int) Math.round(60.0 * n.doubleValue())));
    }
    Boolean newAudio = req.get("audio") instanceof Boolean b ? b : null;
    Integer newP1 = req.get("p1_mask") instanceof Number n ? (n.intValue() & 0x0FFF) : null;
    Integer newP2 = req.get("p2_mask") instanceof Number n ? (n.intValue() & 0x0FFF) : null;
    Boolean newRunning = req.get("running") instanceof Boolean b ? b : null;
    long now = System.currentTimeMillis();

    if (wantAll || wantLockstep) {
      List<RegionSlot> targets;
      if (wantAll) {
        targets = new ArrayList<>(regionSlots.values());
      } else {
        targets = resolveLockstepSlotsOrSendError(ex);
        if (targets == null) return;
      }
      if (isPost) {
        List<String> targetIdList = new ArrayList<>(targets.size());
        for (RegionSlot t : targets) {
          targetIdList.add(t.id);
          t.playLastClientMs = now;
          if (newFps != null) t.playTargetFps = newFps;
          if (newAudio != null) t.playAudioEnabled = newAudio;
          if (newP1 != null) t.playP1Mask = newP1;
          if (newP2 != null) t.playP2Mask = newP2;
        }
        if (newFps != null) {
          lockstepPlayTargetFps = newFps;
        }
        if (newRunning != null) {
          RegionRegistry.LockstepConfig cfg = registry != null ? registry.lockstepConfig() : null;
          if (wantLockstep) {
            if (newRunning) {
              startLockstepPlayLoop(targetIdList, newFps != null ? newFps : lockstepPlayTargetFps);
            } else {
              stopLockstepPlayLoop();
              for (RegionSlot t : targets) stopPlayLoop(t);
            }
          } else {
            if (newRunning) {
              if (cfg != null && cfg.enabled() && cfg.members().size() >= 2) {
                startLockstepPlayLoop(cfg.members(), newFps != null ? newFps : lockstepPlayTargetFps);
                for (RegionSlot t : targets) {
                  if (!cfg.members().contains(t.id)) {
                    startPlayLoop(t);
                  }
                }
              } else {
                for (RegionSlot t : targets) {
                  startPlayLoop(t);
                }
              }
            } else {
              stopLockstepPlayLoop();
              for (RegionSlot t : targets) {
                stopPlayLoop(t);
              }
            }
          }
        }
      }
      Map<String, Object> states = new LinkedHashMap<>();
      List<String> targetIds = new ArrayList<>(targets.size());
      boolean anyRunning = false;
      for (RegionSlot t : targets) {
        targetIds.add(t.id);
        boolean r = isSlotPlayRunning(t);
        if (r) anyRunning = true;
        LiveFrame lf = t.latestPlayFrame;
        ViewerTap.Snapshot snap = t.tap.latestSnapshot();
        Map<String, Object> sMap = new LinkedHashMap<>();
        sMap.put("running", r);
        sMap.put("fps", t.playTargetFps);
        sMap.put("audio", t.playAudioEnabled);
        sMap.put("p1_mask", t.playP1Mask);
        sMap.put("clients", t.playStreamClients.get());
        sMap.put("frame", lf != null ? lf.frameNumber : (snap != null ? snap.frameNumber : 0));
        states.put(t.id, sMap);
      }
      RegionSlot rep = targets.get(0);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("running", wantLockstep ? lockstepPlayRunning : anyRunning);
      out.put("fps", wantLockstep ? lockstepPlayTargetFps : rep.playTargetFps);
      out.put("audio", rep.playAudioEnabled);
      out.put("targets", targetIds);
      out.put("states", states);
      sendJson(ex, 200, out);
      return;
    }

    RegionSlot slot = resolveRegionByRawId(ex, rawRegion);
    if (slot == null) return;
    if (slot.session == null) {
      sendJson(ex, 500, Map.of("ok", false, "error", "No AgentSession bound"));
      return;
    }
    if (isPost) {
      slot.playLastClientMs = now;
      RegionRegistry.LockstepConfig cfg = registry != null ? registry.lockstepConfig() : null;
      boolean inLockstep =
          cfg != null && cfg.enabled() && cfg.members().size() >= 2 && cfg.members().contains(slot.id);
      if (newFps != null) {
        slot.playTargetFps = newFps;
        if (inLockstep) {
          lockstepPlayTargetFps = newFps;
          for (String id : cfg.members()) {
            RegionSlot ms = regionSlots.get(id);
            if (ms != null) ms.playTargetFps = newFps;
          }
        }
      }
      // Per-region audio stays local so an embedded muted=1 pane never mutes its paired pane.
      if (newAudio != null) {
        slot.playAudioEnabled = newAudio;
      }
      if (newP1 != null) {
        slot.playP1Mask = newP1;
        if (inLockstep && cfg.broadcastInput()) {
          for (String id : cfg.members()) {
            RegionSlot ms = regionSlots.get(id);
            if (ms != null) ms.playP1Mask = newP1;
          }
        }
      }
      if (newP2 != null) {
        slot.playP2Mask = newP2;
        if (inLockstep && cfg.broadcastInput()) {
          for (String id : cfg.members()) {
            RegionSlot ms = regionSlots.get(id);
            if (ms != null) ms.playP2Mask = newP2;
          }
        }
      }
      if (newRunning != null) {
        if (inLockstep) {
          if (newRunning) {
            startLockstepPlayLoop(cfg.members(), slot.playTargetFps);
          } else {
            stopLockstepPlayLoop();
            stopPlayLoop(slot);
          }
        } else if (newRunning) {
          startPlayLoop(slot);
        } else {
          stopPlayLoop(slot);
        }
      }
    }
    Map<String, Object> st = new LinkedHashMap<>();
    st.put("ok", true);
    st.put("running", isSlotPlayRunning(slot));
    st.put("fps", (lockstepPlayRunning && lockstepPlayMembers.contains(slot.id))
        ? lockstepPlayTargetFps : slot.playTargetFps);
    st.put("audio", slot.playAudioEnabled);
    st.put("p1_mask", slot.playP1Mask);
    st.put("clients", slot.playStreamClients.get());
    st.put("rom_name", slot.session.currentRomName());
    String unsup = slot.session.unsupportedCoprocessor();
    if (unsup != null) {
      st.put("unsupported_coprocessor", unsup);
      st.put("coprocessor_warning", slot.session.coprocessorWarning());
    }
    LiveFrame lf = slot.latestPlayFrame;
    ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
    st.put("frame", lf != null ? lf.frameNumber : (snap != null ? snap.frameNumber : 0));
    sendJson(ex, 200, st);
  }

  private void startPlayLoop(RegionSlot slot) {
    Thread prev;
    synchronized (slot.playLifecycleLock) {
      if (closed || slot.session == null) return;
      slot.playLastClientMs = System.currentTimeMillis();
      if (slot.playRunning && slot.playLoopThread != null && slot.playLoopThread.isAlive()) {
        return;
      }
      prev = slot.playLoopThread;
      long gen = ++slot.playGeneration;
      slot.playRunning = true;
      Thread t = new Thread(() -> runPlayLoop(slot, gen), "sylph-live-play-" + slot.id);
      t.setDaemon(true);
      slot.playLoopThread = t;
      t.start();
    }
    if (prev != null && prev.isAlive() && prev != Thread.currentThread()) {
      LockSupport.unpark(prev);
    }
  }

  private void stopPlayLoop(RegionSlot slot) {
    Thread t;
    synchronized (slot.playLifecycleLock) {
      slot.playGeneration++;
      slot.playRunning = false;
      slot.playP1Mask = 0;
      slot.playP2Mask = 0;
      t = slot.playLoopThread;
    }
    if (t != null && t != Thread.currentThread()) {
      LockSupport.unpark(t);
      try {
        t.join(2000);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    }
    synchronized (slot.playFrameLock) {
      slot.playFrameLock.notifyAll();
    }
  }

  private void startLockstepPlayLoop(List<String> memberIds, int fps) {
    if (closed || memberIds == null || memberIds.size() < 2) return;
    List<String> orderedIds = List.copyOf(memberIds);
    List<RegionSlot> sortedSlots = new ArrayList<>(orderedIds.size());
    for (String id : orderedIds) {
      RegionSlot s = regionSlots.get(id);
      if (s != null && s.session != null) sortedSlots.add(s);
    }
    if (sortedSlots.size() < 2) return;
    sortedSlots.sort(Comparator.comparing(s -> s.id));
    List<RegionRegistry.RegionEntry> sortedEntries = new ArrayList<>(sortedSlots.size());
    long now = System.currentTimeMillis();
    for (RegionSlot s : sortedSlots) {
      s.playLastClientMs = now;
      sortedEntries.add(s.entry);
    }

    // Stop any individual play loops on participating members BEFORE starting the shared loop.
    for (RegionSlot s : sortedSlots) {
      if (s.playRunning) {
        stopPlayLoop(s);
      }
    }

    Thread prev;
    synchronized (lockstepLifecycleLock) {
      if (closed) return;
      lockstepPlayTargetFps = Math.max(15, Math.min(120, fps));
      if (lockstepPlayRunning
          && orderedIds.equals(lockstepPlayMembers)
          && lockstepPlayThread != null
          && lockstepPlayThread.isAlive()) {
        return;
      }
      prev = lockstepPlayThread;
      long gen = ++lockstepPlayGeneration;
      lockstepPlayMembers = orderedIds;
      lockstepPlayRunning = true;
      Thread t = new Thread(
          () -> runLockstepPlayLoop(gen, sortedSlots, sortedEntries),
          "sylph-lockstep-play");
      t.setDaemon(true);
      lockstepPlayThread = t;
      t.start();
    }
    if (prev != null && prev.isAlive() && prev != Thread.currentThread()) {
      LockSupport.unpark(prev);
    }
  }

  private void stopLockstepPlayLoop() {
    Thread t;
    List<String> prevMembers;
    synchronized (lockstepLifecycleLock) {
      lockstepPlayGeneration++;
      lockstepPlayRunning = false;
      prevMembers = lockstepPlayMembers;
      lockstepPlayMembers = List.of();
      t = lockstepPlayThread;
    }
    for (String id : prevMembers) {
      RegionSlot s = regionSlots.get(id);
      if (s != null) {
        s.playP1Mask = 0;
        s.playP2Mask = 0;
      }
    }
    if (t != null && t != Thread.currentThread()) {
      LockSupport.unpark(t);
      try {
        t.join(2000);
      } catch (InterruptedException ignored) {
        Thread.currentThread().interrupt();
      }
    }
    for (String id : prevMembers) {
      RegionSlot s = regionSlots.get(id);
      if (s != null) {
        synchronized (s.playFrameLock) {
          s.playFrameLock.notifyAll();
        }
      }
    }
  }

  private void publishLiveFrame(
      RegionSlot slot, int frameNo, int p1, int[] argbPixels, short[] pcm, boolean running) {
    long seq = slot.playFrameSeq.incrementAndGet();
    LiveFrame lf = new LiveFrame(seq, frameNo, p1, argbPixels, pcm, running);
    slot.playRing[(int) (seq & (PLAY_RING_SIZE - 1))] = lf;
    slot.latestPlayFrame = lf;
    synchronized (slot.playFrameLock) {
      slot.playFrameLock.notifyAll();
    }
  }

  private void runPlayLoop(RegionSlot slot, long myGen) {
    long nextTickNs = System.nanoTime();
    int rewindTick = 0;
    try {
      while (slot.playRunning && !closed && slot.playGeneration == myGen) {
        // Auto-pause if all Play Mode tabs disconnected for > 5 seconds.
        if (slot.playStreamClients.get() == 0
            && (System.currentTimeMillis() - slot.playLastClientMs) > 5_000L) {
          synchronized (slot.playLifecycleLock) {
            if (slot.playGeneration == myGen) {
              slot.playRunning = false;
              slot.playP1Mask = 0;
              slot.playP2Mask = 0;
            }
          }
          break;
        }
        // Yield politely to agent / save-state / workbench tool requests.
        if (slot.toolsInFlight.get() > 0) {
          LockSupport.parkNanos(5_000_000L);
          nextTickNs = System.nanoTime();
          continue;
        }

        int p1 = slot.playP1Mask;
        int p2 = slot.playP2Mask;
        boolean wantAudio = slot.playAudioEnabled && slot.playStreamClients.get() > 0;
        boolean doRewind = (rewindTick++ % 15) == 0;
        short[] pcm;
        int frameNo;
        int[] argbCopy = new int[FRAME_PIXELS];
        synchronized (slot.session) {
          if (!slot.playRunning || closed || slot.playGeneration != myGen) break;
          pcm = slot.session.stepLivePlayFrame(p1, p2, wantAudio, doRewind);
          frameNo = slot.session.snes().frames;
          System.arraycopy(slot.session.snes().ppu.argbFrameBuffer, 0, argbCopy, 0, argbCopy.length);
          if (slot.entry != null) {
            slot.entry.refreshFromSession(doRewind);
          }
        }

        publishLiveFrame(slot, frameNo, p1, argbCopy, pcm, true);

        int fps = slot.playTargetFps;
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
      synchronized (slot.playLifecycleLock) {
        if (slot.playGeneration == myGen) {
          slot.playRunning = false;
          slot.playP1Mask = 0;
          slot.playP2Mask = 0;
        }
      }
      if (!(e instanceof InterruptedException)) {
        System.err.println("[sylph-play] live loop (" + slot.id + ") stopped due to error: " + e);
      }
    } finally {
      // Sync Workbench / SSE snapshot once when pausing Play Mode (zero SSE churn during play).
      if (!closed && slot.session != null && !isSlotPlayRunning(slot) && slot.toolsInFlight.get() == 0) {
        synchronized (slot.session) {
          if (!isSlotPlayRunning(slot)) {
            if (slot.entry != null) {
              slot.entry.refreshFromSession(true);
            }
            slot.tap.onFrameCompleted(slot.session, true);
            publishStaticPlayPacketFromSession(slot);
          }
        }
      }
    }
  }

  private void runLockstepPlayLoop(
      long myGen, List<RegionSlot> sortedSlots, List<RegionRegistry.RegionEntry> sortedEntries) {
    long nextTickNs = System.nanoTime();
    int rewindTick = 0;
    int n = sortedSlots.size();
    int[] frameNos = new int[n];
    int[] p1Masks = new int[n];
    short[][] pcms = new short[n][];
    int[][] frames = new int[n][];
    boolean[] stepped = new boolean[1];
    try {
      while (lockstepPlayRunning && !closed && lockstepPlayGeneration == myGen) {
        long nowMs = System.currentTimeMillis();
        boolean anyClient = false;
        boolean anyRecent = false;
        boolean anyTool = false;
        for (RegionSlot s : sortedSlots) {
          if (s.playStreamClients.get() > 0) anyClient = true;
          if ((nowMs - s.playLastClientMs) <= 5_000L) anyRecent = true;
          if (s.toolsInFlight.get() > 0) anyTool = true;
        }
        if (!anyClient && !anyRecent) {
          synchronized (lockstepLifecycleLock) {
            if (lockstepPlayGeneration == myGen) {
              lockstepPlayRunning = false;
              lockstepPlayMembers = List.of();
            }
          }
          for (RegionSlot s : sortedSlots) {
            s.playP1Mask = 0;
            s.playP2Mask = 0;
          }
          break;
        }
        if (anyTool) {
          LockSupport.parkNanos(5_000_000L);
          nextTickNs = System.nanoTime();
          continue;
        }

        boolean doRewind = (rewindTick++ % 15) == 0;
        stepped[0] = false;
        RegionRegistry.withLocksVoid(sortedEntries, () -> {
          if (!lockstepPlayRunning || closed || lockstepPlayGeneration != myGen) return;
          for (int i = 0; i < n; i++) {
            RegionSlot s = sortedSlots.get(i);
            int p1 = s.playP1Mask;
            int p2 = s.playP2Mask;
            boolean wantAudio = s.playAudioEnabled && s.playStreamClients.get() > 0;
            pcms[i] = s.session.stepLivePlayFrame(p1, p2, wantAudio, doRewind);
            frameNos[i] = s.session.snes().frames;
            p1Masks[i] = p1;
            int[] argbCopy = new int[FRAME_PIXELS];
            System.arraycopy(s.session.snes().ppu.argbFrameBuffer, 0, argbCopy, 0, FRAME_PIXELS);
            frames[i] = argbCopy;
            if (s.entry != null) {
              s.entry.refreshFromSession(doRewind);
            }
          }
          stepped[0] = true;
        });

        if (!stepped[0]) break;
        for (int i = 0; i < n; i++) {
          publishLiveFrame(sortedSlots.get(i), frameNos[i], p1Masks[i], frames[i], pcms[i], true);
          frames[i] = null;
          pcms[i] = null;
        }

        int fps = lockstepPlayTargetFps;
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
      synchronized (lockstepLifecycleLock) {
        if (lockstepPlayGeneration == myGen) {
          lockstepPlayRunning = false;
          lockstepPlayMembers = List.of();
        }
      }
      for (RegionSlot s : sortedSlots) {
        s.playP1Mask = 0;
        s.playP2Mask = 0;
      }
      if (!(e instanceof InterruptedException)) {
        System.err.println("[sylph-play] lockstep loop stopped due to error: " + e);
      }
    } finally {
      if (!closed) {
        for (RegionSlot s : sortedSlots) {
          if (s.session != null && !isSlotPlayRunning(s) && s.toolsInFlight.get() == 0) {
            synchronized (s.session) {
              if (!isSlotPlayRunning(s)) {
                if (s.entry != null) {
                  s.entry.refreshFromSession(true);
                }
                s.tap.onFrameCompleted(s.session, true);
                publishStaticPlayPacketFromSession(s);
              }
            }
          }
        }
      }
    }
  }

  /** Publishes the current PPU framebuffer (with no audio) to a region's Play Mode subscribers. */
  private void publishStaticPlayPacketFromSession(RegionSlot slot) {
    if (slot == null || slot.session == null) return;
    int[] pixels = new int[FRAME_PIXELS];
    System.arraycopy(slot.session.snes().ppu.argbFrameBuffer, 0, pixels, 0, pixels.length);
    int frameNo = slot.session.snes().frames;
    int p1 = slot.session.snes().input1.currentState & 0x0FFF;
    publishLiveFrame(slot, frameNo, p1, pixels, null, isSlotPlayRunning(slot));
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

  private short[] collectAudioSince(RegionSlot slot, long lastSentSeq, long curSeq) {
    LiveFrame[] ring = slot.playRing;
    if (lastSentSeq < 0 || curSeq <= lastSentSeq) {
      LiveFrame cur = ring[(int) (curSeq & (PLAY_RING_SIZE - 1))];
      return (cur != null && cur.seq == curSeq) ? cur.pcmStereo : null;
    }
    long from = Math.max(lastSentSeq + 1, curSeq - 3);
    if (from == curSeq) {
      LiveFrame cur = ring[(int) (curSeq & (PLAY_RING_SIZE - 1))];
      return (cur != null && cur.seq == curSeq) ? cur.pcmStereo : null;
    }
    int totalLen = 0;
    for (long s = from; s <= curSeq; s++) {
      LiveFrame f = ring[(int) (s & (PLAY_RING_SIZE - 1))];
      if (f != null && f.seq == s && f.pcmStereo != null) {
        totalLen += f.pcmStereo.length;
      }
    }
    if (totalLen == 0) return null;
    short[] merged = new short[totalLen];
    int pos = 0;
    for (long s = from; s <= curSeq; s++) {
      LiveFrame f = ring[(int) (s & (PLAY_RING_SIZE - 1))];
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
   * Shares {@link #MAX_STREAM_CLIENTS} across all regions so API endpoints stay responsive.
   */
  private void handlePlayStream(HttpExchange ex) throws IOException {
    RegionSlot slot = resolveRegionSlot(ex);
    if (slot == null) return;
    int maxVideoFps = 60;
    String query = ex.getRequestURI().getRawQuery();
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

    slot.playStreamClients.incrementAndGet();
    slot.playLastClientMs = System.currentTimeMillis();
    PlayStreamEncoder encoder = new PlayStreamEncoder();
    try (OutputStream os = ex.getResponseBody()) {
      // Ensure the browser paints the current frame immediately upon connecting (even if paused).
      if (slot.latestPlayFrame == null && slot.session != null) {
        ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
        if (snap != null) {
          int[] pxCopy = Arrays.copyOf(snap.argbPixels, snap.argbPixels.length);
          publishLiveFrame(
              slot, snap.frameNumber, snap.p1Mask & 0x0FFF, pxCopy, null, isSlotPlayRunning(slot));
        }
      }
      long lastSentSeq = -1L;
      long lastSentTapSeq = -1L;
      long lastWriteDoneNs = 0L;
      int backpressureSkips = 0;
      while (!closed && !Thread.currentThread().isInterrupted()) {
        LiveFrame lf = slot.latestPlayFrame;
        boolean runningNow = isSlotPlayRunning(slot);
        if (lf != null && lf.seq != lastSentSeq) {
          long nowNs = System.nanoTime();
          boolean isFirst = (lastSentSeq < 0);
          // Respect optional client vfps cap (e.g. 30fps Lite) or TCP backpressure skip while running.
          // Never skip static/paused frames so external tool state loads render immediately.
          if (!isFirst && lf.running && runningNow) {
            if (backpressureSkips > 0 && (lf.seq - lastSentSeq) <= backpressureSkips) {
              synchronized (slot.playFrameLock) {
                slot.playFrameLock.wait(20);
              }
              continue;
            }
            if (minVideoIntervalNs > 0L && (nowNs - lastWriteDoneNs) < (minVideoIntervalNs - 2_000_000L)) {
              synchronized (slot.playFrameLock) {
                slot.playFrameLock.wait(8);
              }
              continue;
            }
          }
          short[] audio = collectAudioSince(slot, lastSentSeq, lf.seq);
          byte[] pkt =
              encoder.encodePacket(
                  lf.frameNumber, lf.p1Mask, lf.argbPixels, audio, isFirst, lf.running);
          lastSentSeq = lf.seq;
          lastSentTapSeq = Math.max(lastSentTapSeq, slot.tap.publishedFrames());
          slot.playLastClientMs = System.currentTimeMillis();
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
        if (!runningNow) {
          ViewerTap.Snapshot snap = slot.tap.latestSnapshot();
          if (snap != null && snap.publishSeq > lastSentTapSeq) {
            boolean isFirst = (lastSentSeq < 0 && lastSentTapSeq < 0);
            byte[] pkt =
                encoder.encodePacket(
                    snap.frameNumber, snap.p1Mask & 0x0FFF, snap.argbPixels, null, isFirst, false);
            lastSentTapSeq = snap.publishSeq;
            slot.playLastClientMs = System.currentTimeMillis();
            os.write(pkt);
            os.flush();
            lastWriteDoneNs = System.nanoTime();
            continue;
          }
        }
        synchronized (slot.playFrameLock) {
          if (slot.latestPlayFrame != null && slot.latestPlayFrame.seq != lastSentSeq) {
            continue;
          }
          slot.playFrameLock.wait(250);
        }
      }
    } catch (IOException | InterruptedException ignored) {
      // Client disconnected
    } finally {
      activeStreamClients.decrementAndGet();
      if (slot.playStreamClients.updateAndGet(v -> Math.max(0, v - 1)) == 0) {
        slot.playP1Mask = 0;
        slot.playP2Mask = 0;
        if (lockstepPlayRunning && lockstepPlayMembers.contains(slot.id)) {
          boolean anyLeft = false;
          for (String id : lockstepPlayMembers) {
            RegionSlot ms = regionSlots.get(id);
            if (ms != null && ms.playStreamClients.get() > 0) {
              anyLeft = true;
              break;
            }
          }
          if (!anyLeft) {
            for (String id : lockstepPlayMembers) {
              RegionSlot ms = regionSlots.get(id);
              if (ms != null) {
                ms.playP1Mask = 0;
                ms.playP2Mask = 0;
              }
            }
          }
        }
      }
      slot.playLastClientMs = System.currentTimeMillis();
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
