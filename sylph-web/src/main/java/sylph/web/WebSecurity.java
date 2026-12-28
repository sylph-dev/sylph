package sylph.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Bind-address validation, Host/Origin ingress enforcement, and per-process salted HMAC-SHA256
 * authentication helpers for {@link WebServer}.
 */
final class WebSecurity {

  static final String DEFAULT_HOST = "127.0.0.1";
  static final String AUTH_COOKIE_NAME = "sylph_auth";
  static final long AUTH_TTL_SECONDS = 7L * 24 * 60 * 60;
  static final int MAX_LOGIN_BODY_BYTES = 8192;

  private final String password;
  private final byte[] signingKey;
  private final String publicOrigin;
  private final Set<String> localInterfaceHosts;

  WebSecurity(String password, String publicOrigin, boolean wildcardBound) {
    this.password = password;
    this.publicOrigin = publicOrigin;
    this.signingKey = password == null ? null : deriveSigningKey(password);
    this.localInterfaceHosts =
        (wildcardBound && publicOrigin == null) ? enumerateLocalInterfaceHosts() : Set.of();
  }

  private static byte[] deriveSigningKey(String password) {
    byte[] salt = new byte[32];
    new SecureRandom().nextBytes(salt);
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      md.update("sylph-web-auth:".getBytes(StandardCharsets.UTF_8));
      md.update(salt);
      md.update((byte) ':');
      md.update(password.getBytes(StandardCharsets.UTF_8));
      return md.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static Set<String> enumerateLocalInterfaceHosts() {
    Set<String> hosts = new HashSet<>();
    hosts.add("127.0.0.1");
    hosts.add("localhost");
    hosts.add("[::1]");
    try {
      Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
      if (nics != null) {
        while (nics.hasMoreElements()) {
          NetworkInterface nic = nics.nextElement();
          Enumeration<InetAddress> addrs = nic.getInetAddresses();
          while (addrs.hasMoreElements()) {
            hosts.add(formatHostAddress(addrs.nextElement()).toLowerCase(Locale.ROOT));
          }
        }
      }
    } catch (SocketException ignored) {
      // Loopback entries remain allowed.
    }
    return Collections.unmodifiableSet(hosts);
  }

  static String normalizeHost(String host) {
    return (host == null || host.isBlank()) ? DEFAULT_HOST : host.trim();
  }

  static boolean isWildcardHost(String host) {
    if (host == null || host.isBlank()) {
      return false;
    }
    String h = host.trim();
    return "*".equals(h) || "0.0.0.0".equals(h) || "::".equals(h) || "[::]".equals(h);
  }

  static String normalizePassword(String raw) {
    if (raw == null || raw.isEmpty()) {
      return null;
    }
    if (raw.isBlank()) {
      throw new IllegalArgumentException("Web server password cannot be blank whitespace");
    }
    return raw;
  }

  /**
   * Validates an external HTTPS reverse-proxy origin ({@code https://host[:port]} without path,
   * query, fragment, or userinfo) and normalizes explicit port {@code :443}.
   */
  static String validatePublicOrigin(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String origin = raw.trim();
    URI uri;
    try {
      uri = URI.create(origin);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid --public-origin: " + origin);
    }
    if (uri.getHost() == null
        || uri.getPort() == 0
        || uri.getPort() > 65535
        || !origin.equals(
            "https://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort()))) {
      throw new IllegalArgumentException(
          "--public-origin must be https://host[:port] without a path, query, fragment, or userinfo");
    }
    return uri.getPort() == 443 ? "https://" + uri.getHost() : origin;
  }

  static InetSocketAddress resolveAndValidateBind(
      String host, int port, String password, String publicOrigin) {
    if (port < 0 || port > 65535) {
      throw new IllegalArgumentException("Port out of range [0..65535]: " + port);
    }
    if (publicOrigin != null && password == null) {
      throw new IllegalArgumentException("--public-origin requires --password");
    }
    String effectiveHost = normalizeHost(host);
    InetSocketAddress addr =
        isWildcardHost(effectiveHost)
            ? new InetSocketAddress(port)
            : new InetSocketAddress(effectiveHost, port);
    if (addr.isUnresolved() || addr.getAddress() == null) {
      throw new IllegalArgumentException("Unable to resolve bind address: " + effectiveHost);
    }
    if (!addr.getAddress().isLoopbackAddress() && password == null) {
      throw new IllegalArgumentException(
          "Refusing to bind non-loopback address '"
              + effectiveHost
              + "' without --password");
    }
    return addr;
  }

  boolean isPasswordProtected() {
    return password != null;
  }

  String publicOrigin() {
    return publicOrigin;
  }

  void applySecurityHeaders(HttpExchange ex) {
    Headers resp = ex.getResponseHeaders();
    if (!resp.containsKey("Referrer-Policy")) {
      resp.set("Referrer-Policy", "same-origin");
    }
    if (!resp.containsKey("X-Frame-Options")) {
      resp.set("X-Frame-Options", "SAMEORIGIN");
    }
  }

  /**
   * Validates {@code Host} (DNS-rebinding protection, even without a password) and {@code Origin} /
   * {@code Sec-Fetch-Site} on state-changing requests.
   */
  boolean isValidRequest(HttpExchange ex) {
    Headers headers = ex.getRequestHeaders();
    List<String> hostHeaders = headers.getOrDefault("Host", List.of());
    if (hostHeaders.size() != 1) {
      return false;
    }
    String host = hostHeaders.get(0).trim();
    if (host.isEmpty()) {
      return false;
    }

    String expectedOrigin;
    if (publicOrigin != null) {
      if (!publicOrigin.equalsIgnoreCase("https://" + host)) {
        return false;
      }
      expectedOrigin = publicOrigin;
    } else {
      InetSocketAddress localSock = ex.getLocalAddress();
      InetAddress localAddr = localSock.getAddress();
      int port = localSock.getPort();
      String suffix = port == 80 ? "" : ":" + port;
      if (!isAllowedLocalHost(host, localAddr, suffix)) {
        return false;
      }
      expectedOrigin = "http://" + host;
    }

    String method = ex.getRequestMethod();
    if ("GET".equalsIgnoreCase(method)
        || "HEAD".equalsIgnoreCase(method)
        || "OPTIONS".equalsIgnoreCase(method)) {
      return true;
    }

    String site = headers.getFirst("Sec-Fetch-Site");
    if (site != null && !"same-origin".equals(site)) {
      return false;
    }
    List<String> origins = headers.get("Origin");
    if (origins != null) {
      return origins.size() == 1 && expectedOrigin.equalsIgnoreCase(origins.get(0));
    }
    // Local non-browser tooling (and loopback reverse proxies) may omit Origin.
    InetSocketAddress remote = ex.getRemoteAddress();
    return publicOrigin == null
        && site == null
        && !headers.containsKey("Referer")
        && remote != null
        && remote.getAddress() != null
        && remote.getAddress().isLoopbackAddress();
  }

  private boolean isAllowedLocalHost(String host, InetAddress localAddr, String portSuffix) {
    String hostLower = host.toLowerCase(Locale.ROOT);
    String localFormatted = formatHostAddress(localAddr).toLowerCase(Locale.ROOT);
    if ((localFormatted + portSuffix).equals(hostLower)) {
      return true;
    }
    if (localAddr.isLoopbackAddress()) {
      return ("localhost" + portSuffix).equals(hostLower)
          || ("127.0.0.1" + portSuffix).equals(hostLower)
          || ("[::1]" + portSuffix).equals(hostLower);
    }
    if (localAddr.isAnyLocalAddress()) {
      for (String iface : localInterfaceHosts) {
        if ((iface + portSuffix).equals(hostLower)) {
          return true;
        }
      }
    }
    return false;
  }

  static String formatHostAddress(InetAddress addr) {
    String raw = addr.getHostAddress();
    int pct = raw.indexOf('%');
    if (pct >= 0) {
      raw = raw.substring(0, pct);
    }
    if ("0:0:0:0:0:0:0:1".equals(raw)) {
      return "[::1]";
    }
    return raw.contains(":") ? "[" + raw + "]" : raw;
  }

  boolean isSecureRequest(HttpExchange ex) {
    if (publicOrigin != null) {
      return true;
    }
    String forwardedProto = ex.getRequestHeaders().getFirst("X-Forwarded-Proto");
    return forwardedProto != null && "https".equalsIgnoreCase(forwardedProto.trim());
  }

  String buildAuthCookie(HttpExchange ex, String token, long maxAgeSeconds) {
    return AUTH_COOKIE_NAME
        + "="
        + token
        + "; Max-Age="
        + maxAgeSeconds
        + "; Path=/; HttpOnly; SameSite=Strict"
        + (isSecureRequest(ex) ? "; Secure" : "");
  }

  String issueAuthToken(long expiresEpochSec) {
    if (signingKey == null) {
      throw new IllegalStateException("Cannot issue auth token when no password is configured");
    }
    return expiresEpochSec + "." + signExpiry(expiresEpochSec);
  }

  private String signExpiry(long expiresEpochSec) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
      byte[] sig = mac.doFinal(String.valueOf(expiresEpochSec).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(sig);
    } catch (Exception e) {
      throw new IllegalStateException("HMAC-SHA256 unavailable", e);
    }
  }

  boolean verifyToken(String token) {
    if (token == null || password == null) {
      return false;
    }
    int dot = token.indexOf('.');
    if (dot <= 0 || dot >= token.length() - 1) {
      return false;
    }
    long exp;
    try {
      exp = Long.parseLong(token.substring(0, dot));
    } catch (NumberFormatException e) {
      return false;
    }
    long now = Instant.now().getEpochSecond();
    if (now > exp || exp > now + AUTH_TTL_SECONDS + 300) {
      return false;
    }
    String expected = signExpiry(exp);
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8),
        token.substring(dot + 1).getBytes(StandardCharsets.UTF_8));
  }

  boolean matchesPassword(String candidate) {
    if (candidate == null || password == null) {
      return false;
    }
    return MessageDigest.isEqual(
        password.getBytes(StandardCharsets.UTF_8),
        candidate.getBytes(StandardCharsets.UTF_8));
  }

  boolean hasValidAuthCookie(HttpExchange ex) {
    List<String> cookies = ex.getRequestHeaders().get("Cookie");
    if (cookies != null) {
      String prefix = AUTH_COOKIE_NAME + "=";
      for (String header : cookies) {
        for (String part : header.split(";")) {
          String kv = part.trim();
          if (kv.startsWith(prefix)) {
            if (verifyToken(kv.substring(prefix.length()).trim())) {
              return true;
            }
          }
        }
      }
    }
    return false;
  }

  boolean isAuthenticated(HttpExchange ex) {
    if (password == null) {
      return true;
    }
    String hdrPw = ex.getRequestHeaders().getFirst("X-Sylph-Password");
    if (matchesPassword(hdrPw)) {
      return true;
    }
    String authHdr = ex.getRequestHeaders().getFirst("Authorization");
    if (authHdr != null && authHdr.startsWith("Bearer ")) {
      String bearer = authHdr.substring(7).trim();
      if (matchesPassword(bearer) || verifyToken(bearer)) {
        return true;
      }
    }
    return hasValidAuthCookie(ex);
  }
}
