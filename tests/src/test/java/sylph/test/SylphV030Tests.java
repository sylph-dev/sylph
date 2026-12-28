package sylph.test;

import static sylph.test.SylphTestSuite.assertEquals;
import static sylph.test.SylphTestSuite.assertTrue;
import static sylph.test.SylphTestSuite.resolveRepoFile;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.JsonUtil;
import sylph.agent.ProbeManager;
import sylph.core.CartHeader;
import sylph.core.Patcher;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.harness.LockstepSession;
import sylph.homebrew.HomebrewRomBuilder;
import sylph.tools.RomProbe;
import sylph.web.ViewerTap;
import sylph.web.WebServer;

/**
 * End-to-end verification tests for v0.3.0 features (Suites 25–28).
 */
final class SylphV030Tests {

  private SylphV030Tests() {}

  static int runAll(Path workDir) throws Exception {
    int passed = 0;
    test25WebSecurityAndReverseProxyHardening(workDir);
    passed++;
    test26PatcherSramAndCartHeaderCoprocessor(workDir);
    passed++;
    test27StepSamplingScatterReadProbeProfilerAndCliId();
    passed++;
    test28LockstepSessionContactSheetAndHeadlessCore(workDir);
    passed++;
    return passed;
  }

  private static void test25WebSecurityAndReverseProxyHardening(Path workDir) throws Exception {
    System.out.println("[Test 25/28] Web Security, Loopback Default, Host/Origin, Cookie & SSE Headers...");
    byte[] romBytes = HomebrewRomBuilder.buildRomBytes();
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);
    ViewerTap tap = new ViewerTap(5);
    tap.onFrameCompleted(session, true);
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    // 1. Default loopback bind + refuse non-loopback without password + invalid --public-origin
    try (WebServer def = new WebServer(tap, session, 0)) {
      def.start();
      assertEquals("127.0.0.1", def.host(), "Default host is 127.0.0.1");
      assertTrue(def.bindAddress().getAddress().isLoopbackAddress(), "Default bind is loopback");
      String base = "http://127.0.0.1:" + def.port();

      // Valid loopback GET sets security headers
      HttpResponse<String> ok = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/status")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, ok.statusCode(), "Loopback GET /api/status succeeds");
      assertEquals("same-origin", ok.headers().firstValue("Referrer-Policy").orElse(""),
          "Referrer-Policy: same-origin header set");
      assertEquals("SAMEORIGIN", ok.headers().firstValue("X-Frame-Options").orElse(""),
          "X-Frame-Options: SAMEORIGIN header set");

      // Valid loopback POST without Origin (local non-browser client / loopback proxy) succeeds
      HttpResponse<String> okPost = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/tool"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_cpu\",\"args\":{}}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, okPost.statusCode(), "Loopback POST without Origin succeeds");

      // Cross-origin POST is rejected with 403 even when no password is set
      HttpResponse<String> badOrigin = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/tool"))
              .header("Content-Type", "application/json")
              .header("Origin", "https://evil.example")
              .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_cpu\",\"args\":{}}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(403, badOrigin.statusCode(), "Cross-origin POST rejected with 403");

      // Spoofed Host header (DNS rebinding) rejected with 403
      String badHostResp = rawHttp(def.port(), "GET", "/api/status", "evil.example", null, null, null);
      assertTrue(badHostResp.startsWith("HTTP/1.1 403 "),
          "Spoofed Host rejected with 403 (got: " + firstLine(badHostResp) + ")");

      // SSE /events?once=1 emits X-Accel-Buffering: no and Cache-Control: no-store
      HttpResponse<String> sse = http.send(
          HttpRequest.newBuilder(URI.create(base + "/events?once=1")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, sse.statusCode(), "GET /events?once=1 returns 200");
      assertEquals("no", sse.headers().firstValue("X-Accel-Buffering").orElse(""),
          "/events sets X-Accel-Buffering: no");
      assertTrue(sse.headers().firstValue("Cache-Control").orElse("").contains("no-store"),
          "/events sets Cache-Control: no-store");

      // /api/play/stream emits X-Accel-Buffering: no and Cache-Control: no-store
      HttpResponse<InputStream> stream = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/stream"))
              .timeout(Duration.ofSeconds(5)).GET().build(),
          HttpResponse.BodyHandlers.ofInputStream());
      try (InputStream in = stream.body()) {
        assertTrue(in != null, "Stream body is non-null");
        assertEquals(200, stream.statusCode(), "GET /api/play/stream returns 200");
        assertEquals("no", stream.headers().firstValue("X-Accel-Buffering").orElse(""),
            "/api/play/stream sets X-Accel-Buffering: no");
        assertTrue(stream.headers().firstValue("Cache-Control").orElse("").contains("no-store"),
            "/api/play/stream sets Cache-Control: no-store");
      }
    }

    assertThrowsIae(() -> {
      try (WebServer ignored = new WebServer(tap, session, "0.0.0.0", 0, null, null)) {
        ignored.start();
      }
    }, "0.0.0.0 without password must fail");
    assertThrowsIae(() -> {
      try (WebServer ignored = new WebServer(tap, session, "*", 0, "", null)) {
        ignored.start();
      }
    }, "* without password must fail");
    assertThrowsIae(() -> {
      try (WebServer ignored = new WebServer(tap, session, "127.0.0.1", 0, null, "https://sylph.example.org")) {
        ignored.start();
      }
    }, "--public-origin without password must fail");
    for (String bad : List.of("http://sylph.example.org", "https://sylph.example.org/path",
        "https://user@sylph.example.org", "https://sylph.example.org?x=1", "*")) {
      assertThrowsIae(() -> {
        try (WebServer ignored = new WebServer(tap, session, "127.0.0.1", 0, "pw", bad)) {
          ignored.start();
        }
      }, "Invalid --public-origin rejected: " + bad);
    }

    // 2. Non-loopback bind WITH password succeeds and accepts loopback Host while blocking spoofed Host
    try (WebServer wild = new WebServer(tap, session, "0.0.0.0", 0, "sylph", null)) {
      wild.start();
      HttpResponse<String> ok = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + wild.port() + "/api/status"))
              .header("X-Sylph-Password", "sylph").GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, ok.statusCode(), "0.0.0.0 with password accepts local interface Host");
      String badHost = rawHttp(wild.port(), "GET", "/api/status", "evil.example", null,
          "X-Sylph-Password: sylph\r\n", null);
      assertTrue(badHost.startsWith("HTTP/1.1 403 "), "0.0.0.0 rejects spoofed Host");
    }

    // 3. Password auth: no ?password=, no query on /login, 8 KiB cap, SameSite=Strict, per-process salt
    try (WebServer s1 = new WebServer(tap, session, "127.0.0.1", 0, "secret", null);
         WebServer s2 = new WebServer(tap, session, "127.0.0.1", 0, "secret", null)) {
      s1.start();
      s2.start();
      String b1 = "http://127.0.0.1:" + s1.port();
      String b2 = "http://127.0.0.1:" + s2.port();

      // ?password= is NOT accepted
      HttpResponse<String> qPw = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/api/sessions?password=secret")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, qPw.statusCode(), "Plaintext ?password= query string is rejected with 401");

      HttpResponse<String> loginQ = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/login?password=secret")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(400, loginQ.statusCode(), "/login rejects query parameters with 400");

      // Oversized login body (> 8192 bytes) returns 413
      String huge = "{\"password\":\"" + "a".repeat(9000) + "\"}";
      String hugeResp = rawHttp(s1.port(), "POST", "/api/login", "127.0.0.1:" + s1.port(),
          null, "Content-Type: application/json\r\n", huge);
      assertTrue(hugeResp.startsWith("HTTP/1.1 413 "),
          "Oversized login body returns 413 (got: " + firstLine(hugeResp) + ")");

      // Valid login sets SameSite=Strict, HttpOnly, no Secure on plain HTTP
      HttpResponse<String> login = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/api/login"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"secret\"}")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, login.statusCode(), "POST /api/login succeeds");
      String cookie = login.headers().firstValue("Set-Cookie").orElse("");
      assertTrue(cookie.contains("HttpOnly"), "Cookie has HttpOnly");
      assertTrue(cookie.contains("SameSite=Strict"), "Cookie has SameSite=Strict");
      assertTrue(!cookie.contains("; Secure"), "Plain HTTP cookie omits Secure");
      String token = String.valueOf(JsonUtil.parseObject(login.body()).get("token"));

      // X-Forwarded-Proto: https adds Secure
      HttpResponse<String> xfpLogin = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/api/login"))
              .header("Content-Type", "application/json")
              .header("X-Forwarded-Proto", "https")
              .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"secret\"}")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, xfpLogin.statusCode(), "POST /api/login with X-Forwarded-Proto: https succeeds");
      assertTrue(xfpLogin.headers().firstValue("Set-Cookie").orElse("").contains("; Secure"),
          "X-Forwarded-Proto: https adds Secure flag to auth cookie");

      // Token from s1 is rejected by s2 (per-process random salt)
      HttpResponse<String> cross = http.send(
          HttpRequest.newBuilder(URI.create(b2 + "/api/sessions"))
              .header("Cookie", "sylph_auth=" + token).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, cross.statusCode(), "Token from separate process/instance is rejected");

      // GET /api/logout -> 405, POST /api/logout -> 200 clearing cookie
      HttpResponse<String> getLogout = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/api/logout")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(405, getLogout.statusCode(), "GET /api/logout rejected with 405");
      HttpResponse<String> postLogout = http.send(
          HttpRequest.newBuilder(URI.create(b1 + "/api/logout"))
              .POST(HttpRequest.BodyPublishers.noBody()).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, postLogout.statusCode(), "POST /api/logout returns 200");
      assertTrue(postLogout.headers().firstValue("Set-Cookie").orElse("").contains("Max-Age=0"),
          "POST /api/logout clears cookie");
    }

    // 4. --public-origin https://sylph.example.org:443 (normalized to omit :443)
    try (WebServer pub = new WebServer(tap, session, "127.0.0.1", 0, "secret",
        "https://sylph.example.org:443")) {
      pub.start();
      assertEquals("https://sylph.example.org", pub.publicOrigin(), ":443 stripped on publicOrigin");
      assertEquals("https://sylph.example.org/", pub.url(), "url() reflects publicOrigin");
      String body = "{\"password\":\"secret\"}";
      String ct = "Content-Type: application/json\r\n";

      assertTrue(rawHttp(pub.port(), "POST", "/api/login", "evil.example.org",
          "https://sylph.example.org", ct, body).startsWith("HTTP/1.1 403 "),
          "public-origin rejects mismatched Host");
      assertTrue(rawHttp(pub.port(), "POST", "/api/login", "127.0.0.1:" + pub.port(),
          null, ct, body).startsWith("HTTP/1.1 403 "),
          "public-origin rejects direct local Host");
      assertTrue(rawHttp(pub.port(), "POST", "/api/login", "sylph.example.org",
          null, ct, body).startsWith("HTTP/1.1 403 "),
          "public-origin rejects POST missing Origin");
      assertTrue(rawHttp(pub.port(), "POST", "/api/login", "sylph.example.org",
          "http://sylph.example.org", ct, body).startsWith("HTTP/1.1 403 "),
          "public-origin rejects http:// Origin");

      String ok = rawHttp(pub.port(), "POST", "/api/login", "sylph.example.org",
          "https://sylph.example.org", ct, body);
      assertTrue(ok.startsWith("HTTP/1.1 200 "),
          "public-origin accepts matching Host & Origin (got: " + firstLine(ok) + ")");
      assertTrue(ok.contains("SameSite=Strict") && ok.contains("; Secure"),
          "public-origin sets SameSite=Strict and Secure cookie");
    }

    System.out.println("  -> PASS (loopback default, --host, --public-origin, Host/Origin, cookie, salt, 8 KiB cap, SSE headers)");
  }

  private static void test26PatcherSramAndCartHeaderCoprocessor(Path workDir) throws Exception {
    System.out.println("[Test 26/28] BPS/IPS/IPS32 Patcher, .srm Persistence & CartHeader Coprocessors...");
    Path dir = workDir.resolve("v030-patch-sram");
    Files.createDirectories(dir);

    // 1. BPS1 exercising all 4 commands (SourceRead, TargetRead, SourceCopy, overlapping TargetCopy) + metadata
    byte[] src = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".getBytes(StandardCharsets.US_ASCII);
    byte[] srcSnap = src.clone();
    // Target: "ABCDE" (SourceRead 5) + "XYZ" (SourceCopy 3 from 23) + "xy" (TargetRead 2) + "xyxyxy" (TargetCopy 6 from 8)
    byte[] expected = "ABCDEXYZxyxyxyxy".getBytes(StandardCharsets.US_ASCII);
    byte[] bps = buildSampleBps(src, expected, "meta");
    assertEquals("bps", Patcher.detectFormat(bps), "detectFormat -> bps");
    byte[] actual = Patcher.apply(src, bps);
    assertTrue(Arrays.equals(expected, actual), "BPS1 round-trip matches across all 4 commands");
    assertTrue(Arrays.equals(srcSnap, src), "BPS1 does not mutate source array");

    // BPS1 CRC32 & size validation
    byte[] badPatchCrc = bps.clone();
    badPatchCrc[badPatchCrc.length - 1] ^= 0x01;
    assertThrowsIae(() -> Patcher.apply(src, badPatchCrc), "Corrupt BPS patch CRC32 rejected");

    byte[] wrongSrc = src.clone();
    wrongSrc[0] ^= 0x55;
    assertThrowsIae(() -> Patcher.apply(wrongSrc, bps), "Wrong BPS source CRC32 rejected");

    byte[] shortSrc = Arrays.copyOf(src, src.length - 1);
    assertThrowsIae(() -> Patcher.apply(shortSrc, bps), "Wrong BPS source size rejected");

    byte[] badTargetCrc = bps.clone();
    badTargetCrc[badTargetCrc.length - 5] = (byte) (badTargetCrc[badTargetCrc.length - 5] ^ 0xFF); // flip target CRC32
    long patchedCrc = crc32(badTargetCrc, 0, badTargetCrc.length - 4);
    writeLe32(badTargetCrc, badTargetCrc.length - 4, patchedCrc); // valid patch CRC32
    assertThrowsIae(() -> Patcher.apply(src, badTargetCrc), "Corrupt BPS target CRC32 rejected");

    // 2. IPS with normal record, RLE record, growth, and EOF truncation
    byte[] ipsSrc = new byte[16];
    Arrays.fill(ipsSrc, (byte) 0x11);
    ByteArrayOutputStream ipsOut = new ByteArrayOutputStream();
    ipsOut.write("PATCH".getBytes(StandardCharsets.US_ASCII));
    // offset 2, len 3, bytes AA BB CC
    ipsOut.write(new byte[] {0x00, 0x00, 0x02, 0x00, 0x03, (byte) 0xAA, (byte) 0xBB, (byte) 0xCC});
    // offset 14, RLE len 6, fill 0x5A (expands to 20 bytes)
    ipsOut.write(new byte[] {0x00, 0x00, 0x0E, 0x00, 0x00, 0x00, 0x06, 0x5A});
    ipsOut.write("EOF".getBytes(StandardCharsets.US_ASCII));
    // truncate to 18 bytes
    ipsOut.write(new byte[] {0x00, 0x00, 0x12});
    byte[] ipsRes = Patcher.apply(ipsSrc, ipsOut.toByteArray());
    assertEquals(18, ipsRes.length, "IPS EOF truncation applied");
    assertEquals(0xAA, ipsRes[2] & 0xFF, "IPS normal write");
    assertEquals(0xCC, ipsRes[4] & 0xFF, "IPS normal write end");
    assertEquals(0x5A, ipsRes[14] & 0xFF, "IPS RLE start");
    assertEquals(0x5A, ipsRes[17] & 0xFF, "IPS RLE end");

    // 3. IPS32 with 4-byte offset & EEOF truncation
    ByteArrayOutputStream ips32Out = new ByteArrayOutputStream();
    ips32Out.write("IPS32".getBytes(StandardCharsets.US_ASCII));
    ips32Out.write(new byte[] {0x00, 0x00, 0x00, 0x04, 0x00, 0x02, 0x7E, 0x7F});
    ips32Out.write("EEOF".getBytes(StandardCharsets.US_ASCII));
    ips32Out.write(new byte[] {0x00, 0x00, 0x00, 0x0A});
    byte[] ips32Res = Patcher.apply(ipsSrc, ips32Out.toByteArray());
    assertEquals(10, ips32Res.length, "IPS32 EEOF truncation applied");
    assertEquals(0x7E, ips32Res[4] & 0xFF, "IPS32 write byte 0");
    assertEquals(0x7F, ips32Res[5] & 0xFF, "IPS32 write byte 1");

    // 4. sylph_reload_rom & POST /api/rom/swap soft-patching (without mutating base ROM on disk)
    byte[] baseRom = HomebrewRomBuilder.buildRomBytes();
    byte[] baseDiskCopy = baseRom.clone();
    Path baseRomPath = dir.resolve("base.sfc");
    Files.write(baseRomPath, baseRom);
    int origByte = baseRom[0x7000] & 0xFF;
    int patchedVal = origByte ^ 0xA5;

    byte[] ipsPatch = buildSingleByteIps(0x7000, patchedVal);
    Path ipsPatchPath = dir.resolve("mod.ips");
    Files.write(ipsPatchPath, ipsPatch);

    Snes snes = new Snes();
    snes.loadRom(baseRom);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);
    session.setCurrentRomPath(baseRomPath);

    Map<String, Object> reloadRes = session.reloadRom(Map.of("patch", ipsPatchPath.toString(), "mode", "cold_boot"));
    assertEquals(Boolean.TRUE, reloadRes.get("patched"), "reloadRom marks patched=true");
    assertEquals("ips", reloadRes.get("patch_format"), "reloadRom reports patch_format=ips");
    assertEquals(patchedVal, snes.peek(0x00F000) & 0xFF, "Patched byte live in memory");
    assertTrue(Arrays.equals(baseDiskCopy, Files.readAllBytes(baseRomPath)),
        "Base ROM on disk is never mutated by soft-patch");

    // POST /api/rom/swap with patch_base64 (BPS1)
    int patchedVal2 = origByte ^ 0x3C;
    byte[] targetRom2 = baseRom.clone();
    targetRom2[0x7000] = (byte) patchedVal2;
    byte[] bpsPatch = buildSingleByteBps(baseRom, targetRom2, 0x7000);
    String bpsB64 = Base64.getEncoder().encodeToString(bpsPatch);
    ViewerTap tap = new ViewerTap(5);
    tap.onFrameCompleted(session, true);
    try (WebServer web = new WebServer(tap, session, "127.0.0.1", 0, "pw", null)) {
      web.start();
      HttpClient http = HttpClient.newHttpClient();
      String swapBody = JsonUtil.toJson(Map.of(
          "mode", "cold_boot",
          "patch_base64", bpsB64,
          "patch_name", "inline_mod.bps"));
      HttpResponse<String> resp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "pw")
              .POST(HttpRequest.BodyPublishers.ofString(swapBody)).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, resp.statusCode(), "POST /api/rom/swap with patch_base64 returns 200");
      Map<String, Object> rj = JsonUtil.parseObject(resp.body());
      assertEquals(Boolean.TRUE, rj.get("patched"), "/api/rom/swap reports patched=true");
      assertEquals("bps", rj.get("patch_format"), "/api/rom/swap reports patch_format=bps");
      assertEquals("inline_mod.bps", rj.get("patch_name"), "/api/rom/swap reports patch_name");
      assertEquals(patchedVal2, snes.peek(0x00F000) & 0xFF, "BPS-patched byte live in memory");
      assertTrue(Arrays.equals(baseDiskCopy, Files.readAllBytes(baseRomPath)),
          "Base ROM on disk remains untouched after base64 BPS swap");
    }

    // 5. .srm sidecar save/load persistence
    Map<String, Object> noSram = session.saveSramTo(dir.resolve("none.srm"));
    assertEquals(Boolean.FALSE, noSram.get("saved"), "ROM without SRAM reports saved=false");

    byte[] sramRom = baseRom.clone();
    sramRom[0x7FD6] = 0x02; // ROM + RAM + Battery
    sramRom[0x7FD8] = 0x03; // 8 KiB SRAM
    Snes sramSnes = new Snes();
    sramSnes.loadRom(sramRom);
    assertEquals(8192, sramSnes.cart.ram.length, "8 KiB SRAM allocated");
    AgentSession sramSess = new AgentSession(sramSnes, new DebugTracer(sramSnes), null);
    Path srmPath = dir.resolve("save.srm");
    sramSess.setSramPath(srmPath);
    sramSnes.cart.ram[0] = 0x42;
    sramSnes.cart.ram[123] = (byte) 0x9E;
    sramSnes.cart.ram[8191] = 0x17;
    Map<String, Object> saved = sramSess.stateOp(Map.of("op", "save_sram"));
    assertEquals(Boolean.TRUE, saved.get("saved"), "sylph_state op=save_sram succeeded");
    assertEquals(8192, ((Number) saved.get("bytes")).intValue(), "save_sram wrote 8192 bytes");

    Snes sramSnes2 = new Snes();
    sramSnes2.loadRom(sramRom);
    AgentSession sramSess2 = new AgentSession(sramSnes2, new DebugTracer(sramSnes2), null);
    Map<String, Object> loaded = sramSess2.stateOp(Map.of("op", "load_sram", "path", srmPath.toString()));
    assertEquals(Boolean.TRUE, loaded.get("loaded"), "sylph_state op=load_sram succeeded");
    assertEquals(0x42, sramSnes2.cart.ram[0] & 0xFF, "SRAM[0] restored");
    assertEquals(0x9E, sramSnes2.cart.ram[123] & 0xFF, "SRAM[123] restored");
    assertEquals(0x17, sramSnes2.cart.ram[8191] & 0xFF, "SRAM[8191] restored");

    // 6. CartHeader coprocessor naming + warnings across session/observe/status/RomProbe
    Map<int[], String> cases = new LinkedHashMap<>();
    cases.put(new int[] {0x00, 0x00, 0x00}, "None");
    cases.put(new int[] {0x02, 0x00, 0x00}, "None");
    cases.put(new int[] {0x03, 0x00, 0x00}, "DSP-1/2/3/4");
    cases.put(new int[] {0x05, 0x00, 0x00}, "DSP-1/2/3/4");
    cases.put(new int[] {0x14, 0x00, 0x00}, "SuperFX (GSU)");
    cases.put(new int[] {0x25, 0x00, 0x00}, "OBC1");
    cases.put(new int[] {0x35, 0x00, 0x00}, "SA-1");
    cases.put(new int[] {0x45, 0x00, 0x00}, "S-DD1");
    cases.put(new int[] {0x55, 0x00, 0x00}, "S-RTC");
    cases.put(new int[] {0xE3, 0x00, 0x00}, "Super Game Boy");
    cases.put(new int[] {0xE5, 0x00, 0x00}, "BS-X / Satellaview");
    cases.put(new int[] {0xF3, 0x33, 0x10}, "CX4");
    cases.put(new int[] {0xF5, 0x33, 0x00}, "SPC7110");
    cases.put(new int[] {0xF9, 0x33, 0x00}, "SPC7110 + RTC");
    cases.put(new int[] {0xF5, 0x33, 0x01}, "ST010/ST011");
    cases.put(new int[] {0xF5, 0x33, 0x02}, "ST018");
    for (Map.Entry<int[], String> e : cases.entrySet()) {
      byte[] r = baseRom.clone();
      r[0x7FD6] = (byte) e.getKey()[0];
      r[0x7FDA] = (byte) e.getKey()[1];
      r[0x7FBF] = (byte) e.getKey()[2];
      CartHeader h = CartHeader.parse(r);
      assertEquals(e.getValue(), h.coprocessorName(),
          String.format("chip=0x%02X maker=0x%02X sub=0x%02X", e.getKey()[0], e.getKey()[1], e.getKey()[2]));
      boolean expSup = "None".equals(e.getValue());
      assertEquals(expSup, h.isSupportedCoprocessor(), "isSupported for " + e.getValue());
      assertEquals(expSup, h.coprocessorWarning() == null, "warning null iff supported for " + e.getValue());
    }

    byte[] sa1Rom = baseRom.clone();
    sa1Rom[0x7FD6] = 0x35; // SA-1
    Path sa1Path = dir.resolve("sa1_test.sfc");
    Files.write(sa1Path, sa1Rom);
    assertTrue(RomProbe.probeRom(sa1Path).contains("SA-1") && RomProbe.probeRom(sa1Path).contains("WARNING"),
        "RomProbe displays SA-1 warning");
    Snes sa1Snes = new Snes();
    sa1Snes.loadRom(sa1Rom);
    AgentSession sa1Sess = new AgentSession(sa1Snes, new DebugTracer(sa1Snes), null);
    assertEquals("SA-1", sa1Sess.observe("compact").get("unsupported_coprocessor"),
        "observe() includes unsupported_coprocessor");
    assertEquals("SA-1", sa1Sess.getCartridgeAndBootMap().get("unsupported_coprocessor"),
        "getCartridgeAndBootMap() includes unsupported_coprocessor");
    ViewerTap sa1Tap = new ViewerTap(5);
    sa1Tap.onFrameCompleted(sa1Sess, true);
    try (WebServer web = new WebServer(sa1Tap, sa1Sess, 0)) {
      web.start();
      HttpResponse<String> st = HttpClient.newHttpClient().send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/status")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals("SA-1", JsonUtil.parseObject(st.body()).get("unsupported_coprocessor"),
          "GET /api/status includes unsupported_coprocessor");
    }

    System.out.println("  -> PASS (BPS1/IPS/IPS32, CRC32 validation, in-memory soft-patch, .srm sidecar, CartHeader coprocessors)");
  }

  @SuppressWarnings("unchecked")
  private static void test27StepSamplingScatterReadProbeProfilerAndCliId() throws Exception {
    System.out.println("[Test 27/28] Frame-Sampled Step, 128 KiB/Scatter Read, Probe Profiler & CLI id Echo...");
    // Build minimal synthetic LoROM executing:
    // $00:8000: SEI; CLC; XCE; SEP #$30
    // loop ($00:8005): INC $10; LDA $10; AND #$03; STA $11; BRA loop (-10 = 0xF6)
    byte[] rom = new byte[0x8000];
    int h = 0x7FC0;
    System.arraycopy("PROFILER TEST ROM    ".getBytes(StandardCharsets.US_ASCII), 0, rom, h, 21);
    rom[h + 0x15] = 0x20; // LoROM
    rom[h + 0x16] = 0x02; // ROM + RAM + Battery
    rom[h + 0x17] = 0x05; // 32 KiB
    rom[h + 0x18] = 0x01; // 2 KiB SRAM
    rom[h + 0x1C] = (byte) 0xFF;
    rom[h + 0x1D] = (byte) 0xFF;
    rom[h + 0x3C] = 0x00;
    rom[h + 0x3D] = (byte) 0x80; // RESET -> $8000
    int[] code = {
        0x78, 0x18, 0xFB, 0xE2, 0x30, // SEI; CLC; XCE; SEP #$30
        0xE6, 0x10,                   // $8005: INC $10 (2B)
        0xA5, 0x10,                   // $8007: LDA $10 (2B)
        0x29, 0x03,                   // $8009: AND #$03 (2B)
        0x85, 0x11,                   // $800B: STA $11 (2B)
        0x80, 0xF6                    // $800D: BRA $8005 (2B)
    };
    for (int i = 0; i < code.length; i++) {
      rom[i] = (byte) code[i];
    }

    Snes snes = new Snes();
    snes.loadRom(rom);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);

    // 1. Plain sylph_step omits 'samples'
    Map<String, Object> plain = JsonLinesCli.dispatchTool(session, "sylph_step", Map.of("frames", 2));
    assertTrue(!plain.containsKey("samples"), "sylph_step without sampling omits 'samples' key");
    int f0 = snes.frames;

    // 2. Frame-sampled sylph_step with sample_every, probes, and ranges
    snes.ram[0x20] = 0x11;
    snes.ram[0x21] = 0x22;
    snes.ram[0x22] = 0x33;
    snes.ram[0x23] = 0x44;
    Map<String, Object> sampled = JsonLinesCli.dispatchTool(session, "sylph_step", Map.of(
        "frames", 6,
        "sample_every", 2,
        "probes", Map.of("f", "frames", "fr", "frames_run", "tag", "ram16(0x7E0020)"),
        "ranges", List.of(Map.of("region", "wram", "offset", "0x20", "length", 4))));
    List<Map<String, Object>> samples = (List<Map<String, Object>>) sampled.get("samples");
    assertEquals(3, samples.size(), "6 frames with sample_every=2 yields 3 samples");
    assertEquals(f0 + 2, ((Number) samples.get(0).get("frame")).intValue(), "Sample 0 frame");
    assertEquals(f0 + 4, ((Number) samples.get(1).get("frame")).intValue(), "Sample 1 frame");
    assertEquals(f0 + 6, ((Number) samples.get(2).get("frame")).intValue(), "Sample 2 frame");
    Map<String, Object> p0 = (Map<String, Object>) samples.get(0).get("probes");
    assertEquals(2L, ((Number) p0.get("fr")).longValue(), "Sample 0 frames_run == 2");
    assertEquals(0x2211L, ((Number) p0.get("tag")).longValue(), "Sample 0 ram16 probe matches");
    List<Map<String, Object>> r0 = (List<Map<String, Object>>) samples.get(0).get("ranges");
    byte[] dec = Base64.getDecoder().decode(String.valueOf(r0.get(0).get("data")));
    assertTrue(Arrays.equals(new byte[] {0x11, 0x22, 0x33, 0x44}, dec), "Sample range base64 matches");

    assertThrowsIae(() -> JsonLinesCli.dispatchTool(session, "sylph_step", Map.of("frames", 2, "sample_every", 0)),
        "sample_every=0 rejected");
    assertThrowsIae(() -> JsonLinesCli.dispatchTool(session, "sylph_step",
        Map.of("frames", 2, "probes", Map.of("bad", "1 + *"))),
        "Invalid probe expression rejected");

    // 3. sylph_read 128 KiB WRAM, truncation at 128 KiB + 1, u32/i32, raw OAM, SRAM, scatter-gather
    snes.ram[0] = (byte) 0xEF;
    snes.ram[1] = (byte) 0xBE;
    snes.ram[2] = (byte) 0xAD;
    snes.ram[3] = (byte) 0xDE;
    snes.ram[0x1FFFF] = (byte) 0x7A;
    Map<String, Object> fullWram = JsonLinesCli.dispatchTool(session, "sylph_read",
        Map.of("region", "wram", "address", "0", "length", 131072, "format", "base64"));
    assertEquals(131072, ((Number) fullWram.get("length")).intValue(), "Full 128 KiB WRAM read length");
    assertTrue(!fullWram.containsKey("truncated"), "131072 bytes is not truncated");
    byte[] wramBytes = Base64.getDecoder().decode(String.valueOf(fullWram.get("data")));
    assertEquals(131072, wramBytes.length, "Decoded 128 KiB WRAM");
    assertEquals(0xEF, wramBytes[0] & 0xFF, "WRAM[0]");
    assertEquals(0x7A, wramBytes[0x1FFFF] & 0xFF, "WRAM[0x1FFFF]");

    Map<String, Object> trunc = session.read("wram", 0, 131073, "base64");
    assertEquals(Boolean.TRUE, trunc.get("truncated"), "131073 bytes sets truncated=true");

    Map<String, Object> u32 = session.read("wram", 0, 4, "u32");
    assertEquals(0xDEADBEEFL, ((Number) ((List<?>) u32.get("values")).get(0)).longValue(), "u32 unsigned value");
    Map<String, Object> i32 = session.read("wram", 0, 4, "i32");
    assertEquals(0xDEADBEEF, ((Number) ((List<?>) i32.get("values")).get(0)).intValue(), "i32 signed value");

    snes.ppu.oam[0] = 0x3412;
    snes.ppu.highOam[31] = 0x55;
    byte[] oamRaw = Base64.getDecoder().decode(
        String.valueOf(session.read("oam", 0, 544, "base64").get("data")));
    assertEquals(544, oamRaw.length, "Raw OAM base64 is 544 bytes");
    assertEquals(0x12, oamRaw[0] & 0xFF, "OAM low byte 0");
    assertEquals(0x34, oamRaw[1] & 0xFF, "OAM low byte 1");
    assertEquals(0x55, oamRaw[543] & 0xFF, "OAM high byte 31");

    snes.cart.ram[7] = (byte) 0xC3;
    Map<String, Object> scatter = JsonLinesCli.dispatchTool(session, "sylph_read", Map.of(
        "ranges", List.of(
            Map.of("label", "hdr", "region", "wram", "address", "0x7E0000", "length", 4, "format", "hex"),
            Map.of("label", "save", "region", "sram", "offset", 7, "length", 1, "format", "u8"))));
    assertEquals(2, ((Number) scatter.get("count")).intValue(), "Scatter-gather returns 2 ranges");
    List<Map<String, Object>> sRanges = (List<Map<String, Object>>) scatter.get("ranges");
    assertEquals("hdr", sRanges.get(0).get("label"), "Scatter range 0 label");
    assertEquals("efbeadde", sRanges.get(0).get("data"), "Scatter range 0 hex");
    assertEquals(0xC3, ((Number) ((List<?>) sRanges.get(1).get("values")).get(0)).intValue(), "Scatter SRAM byte");

    // 4. ProbeManager.MAX_READ_BYTES == 65536 + 64 KiB read + op=profile
    assertEquals(65536, ProbeManager.MAX_READ_BYTES, "ProbeManager.MAX_READ_BYTES raised to 65536");
    String hashBeforeProbe = snes.stateHashHex();
    Map<String, Object> opened = session.probes().op(Map.of("op", "open"));
    String handle = String.valueOf(opened.get("handle"));
    try {
      Map<String, Object> pr = session.probes().op(Map.of(
          "op", "read", "handle", handle, "region", "wram", "address", "0x00000",
          "length", 65536, "format", "base64"));
      assertEquals(65536, Base64.getDecoder().decode(String.valueOf(pr.get("data"))).length,
          "Probe read supports 65536 bytes");

      // Profile $00:800B (STA $11, right after AND #$03) grouped by A & 3
      Map<String, Object> prof = session.probes().op(Map.of(
          "op", "profile",
          "handle", handle,
          "at_pc", List.of("$00:800B"),
          "expr", "a & 3",
          "max_instructions", 200));
      assertEquals(4, ((Number) prof.get("unique_keys")).intValue(), "4 distinct A&3 buckets");
      long totalHits = ((Number) prof.get("total_hits")).longValue();
      assertTrue(totalHits >= 36 && totalHits <= 44, "Expected ~40 loop hits, got " + totalHits);
      Map<String, Object> counts = (Map<String, Object>) prof.get("counts");
      long sum = 0;
      for (Object v : counts.values()) {
        sum += ((Number) v).longValue();
      }
      assertEquals(totalHits, sum, "Histogram bucket counts sum to total_hits");

      // Profile by max_cycles + watch_wram
      Map<String, Object> wprof = session.probes().op(Map.of(
          "op", "histogram",
          "handle", handle,
          "watch_wram", List.of("0x7E0011"),
          "max_cycles", 1500));
      assertEquals("cycles", wprof.get("reason"), "Stopped on cycle budget");
      List<Map<String, Object>> wEntries = (List<Map<String, Object>>) wprof.get("entries");
      assertTrue(!wEntries.isEmpty(), "watch_wram captured STA $11 writes");
      List<String> writers = (List<String>) wEntries.get(0).get("writer_pcs");
      assertTrue(writers.contains("$00:800B"), "Writer PC is $00:800B (got: " + writers + ")");
    } finally {
      session.probes().op(Map.of("op", "close", "handle", handle));
    }
    assertEquals(hashBeforeProbe, snes.stateHashHex(), "sylph_probe does not mutate live session");
    assertEquals(false, session.isTainted(), "sylph_probe does not taint live session");

    // 5. JsonLinesCli echoes optional "id" verbatim on success and error
    Map<String, Object> rNum = JsonUtil.parseObject(
        JsonLinesCli.handleJsonLine(session, "{\"id\":42,\"tool\":\"sylph_cpu\",\"args\":{}}"));
    assertEquals(42, ((Number) rNum.get("id")).intValue(), "Numeric id echoed on success");
    assertEquals(Boolean.TRUE, rNum.get("ok"), "Numeric id call ok");

    Map<String, Object> rStr = JsonUtil.parseObject(
        JsonLinesCli.handleJsonLine(session, "{\"id\":\"req-7\",\"tool\":\"sylph_cpu\",\"args\":{}}"));
    assertEquals("req-7", rStr.get("id"), "String id echoed on success");

    Map<String, Object> rErr = JsonUtil.parseObject(
        JsonLinesCli.handleJsonLine(session, "{\"id\":\"err-9\",\"tool\":\"no_such_tool\",\"args\":{}}"));
    assertEquals("err-9", rErr.get("id"), "String id echoed on error");
    assertEquals(Boolean.FALSE, rErr.get("ok"), "Unknown tool returns ok=false");

    Map<String, Object> rNoId = JsonUtil.parseObject(
        JsonLinesCli.handleJsonLine(session, "{\"tool\":\"sylph_cpu\",\"args\":{}}"));
    assertTrue(!rNoId.containsKey("id"), "Omitted id stays omitted");

    System.out.println("  -> PASS (step sampling, 128 KiB/u32/i32/scatter read, 64 KiB probe read, profile histogram, CLI id echo)");
  }

  private static void test28LockstepSessionContactSheetAndHeadlessCore(Path workDir) throws Exception {
    System.out.println("[Test 28/28] LockstepSession, OAM Contact-Sheet PNG & Headless sylph-core...");
    Path dir = workDir.resolve("v030-lockstep");
    Files.createDirectories(dir);

    byte[] rom = HomebrewRomBuilder.buildRomBytes();
    rom[0x7FD6] = 0x02;
    rom[0x7FD8] = 0x01; // 2 KiB SRAM
    Path romPath = dir.resolve("ls.sfc");
    Files.write(romPath, rom);
    Path statePath = dir.resolve("cp.state");

    // 1. LockstepSession zero-copy views, render toggle determinism, state save/load, fork, patch
    Snes ref = new Snes();
    ref.loadRom(rom);
    try (LockstepSession ls = LockstepSession.open(romPath);
         LockstepSession lsRender = LockstepSession.open(romPath).setRenderEnabled(true)) {
      ls.stepFrames(5, 0);
      ls.stepFrame(1 << 3); // Start
      ls.stepFrames(4, 1 << 7); // Right
      lsRender.stepFrames(5, 0);
      lsRender.stepFrame(1 << 3);
      lsRender.stepFrames(4, 1 << 7);
      for (int i = 0; i < 5; i++) { ref.setControllerMask(1, 0); ref.runFrame(); }
      ref.setControllerMask(1, 1 << 3); ref.runFrame();
      for (int i = 0; i < 4; i++) { ref.setControllerMask(1, 1 << 7); ref.runFrame(); }

      // From hard reset, the first runFrame() stops at VBlank of frame 0; 10 calls reach frame 9.
      assertEquals(9, ls.frameCounter(), "LockstepSession frameCounter == 9 after 10 runFrame() calls from reset");
      assertEquals(ref.frames, ls.frameCounter(), "LockstepSession frameCounter matches Snes.frames");
      assertEquals(ref.stateHashHex(), ls.stateHash(), "LockstepSession matches Snes.runFrame()");
      assertEquals(ls.stateHash(), lsRender.stateHash(), "renderEnabled=false matches renderEnabled=true");
      assertTrue(ls.wram() == ls.snes().ram, "wram() is direct zero-copy view");
      assertTrue(ls.sram() == ls.snes().cart.ram, "sram() is direct zero-copy view");

      ls.snes().ppu.vram[0x0010] = 0xBEEF;
      ls.snes().ppu.cgram[0x05] = 0x7C1F;
      ls.snes().ppu.oam[0] = 0x2010;
      ls.snes().ppu.highOam[0] = 0x02;
      byte[] vram = new byte[LockstepSession.VRAM_BYTES];
      byte[] cgram = new byte[LockstepSession.CGRAM_BYTES];
      byte[] oam = new byte[LockstepSession.OAM_BYTES];
      ls.copyVramInto(vram);
      ls.copyCgramInto(cgram);
      ls.copyOamInto(oam);
      assertEquals(0xEF, vram[0x20] & 0xFF, "copyVramInto LE low");
      assertEquals(0xBE, vram[0x21] & 0xFF, "copyVramInto LE high");
      assertEquals(0x1F, cgram[0x0A] & 0xFF, "copyCgramInto LE low");
      assertEquals(0x7C, cgram[0x0B] & 0xFF, "copyCgramInto LE high");
      assertEquals(0x10, oam[0] & 0xFF, "copyOamInto low byte 0");
      assertEquals(0x20, oam[1] & 0xFF, "copyOamInto low byte 1");
      assertEquals(0x02, oam[512] & 0xFF, "copyOamInto high byte 0");

      ls.saveState(statePath);
      String savedHash = ls.stateHash();
      try (LockstepSession forked = ls.fork()) {
        ls.stepFrames(5, 0);
        assertEquals(savedHash, forked.stateHash(), "fork() is isolated from parent");
      }
      ls.loadState(statePath);
      assertEquals(9, ls.frameCounter(), "loadState restores frame");
      assertEquals(savedHash, ls.stateHash(), "loadState restores exact hash");
    }

    Path patchPath = dir.resolve("ls.ips");
    Files.write(patchPath, buildSingleByteIps(0x7000, 0x5E));
    try (LockstepSession patched = LockstepSession.open(romPath, patchPath)) {
      assertEquals(0x5E, patched.snes().peek(0x00F000) & 0xFF, "LockstepSession.open applies patch in memory");
    }

    // 2. Contact-sheet PNG export (sylph_screenshot op="strip")
    Snes snes = new Snes();
    snes.loadRom(rom);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);
    session.step(10, "Start^1, -*9", "none", false);
    int liveFrameBefore = snes.frames;
    String liveHashBefore = snes.stateHashHex();

    Path stripPath = dir.resolve("strip.png");
    Map<String, Object> strip = JsonLinesCli.dispatchTool(session, "sylph_screenshot", Map.of(
        "op", "strip",
        "timeline", "Right*6",
        "frames", 6,
        "every", 2,
        "unique", false,
        "scale", 1,
        "path", stripPath.toString()));
    assertEquals("strip", strip.get("op"), "op == strip");
    assertEquals(3, ((Number) strip.get("frames")).intValue(), "3 cells captured");
    assertEquals(3, ((List<?>) strip.get("frame_indices")).size(), "3 frame_indices returned");
    assertEquals(256, ((Number) strip.get("cell_w")).intValue(), "full-frame cell_w == 256");
    assertEquals(224, ((Number) strip.get("cell_h")).intValue(), "full-frame cell_h == 224");
    assertTrue(strip.get("bounds") instanceof Map<?, ?>, "bounds metadata present");
    assertTrue(Files.isRegularFile(stripPath), "strip PNG written to disk");
    BufferedImage img = ImageIO.read(stripPath.toFile());
    assertTrue(img != null, "strip PNG is a valid image");
    assertEquals(((Number) strip.get("width")).intValue(), img.getWidth(), "PNG width matches metadata");
    assertEquals(((Number) strip.get("height")).intValue(), img.getHeight(), "PNG height matches metadata");
    assertEquals(liveFrameBefore, snes.frames, "op=strip (default commit=false) does not advance live session");
    assertEquals(liveHashBefore, snes.stateHashHex(), "op=strip does not mutate live session hash");

    // OAM-cropped sprite_only strip returned as base64 with explicit commit=true
    snes.ppu.oam[0] = (80 << 8) | 60; // x=60, y=80
    snes.ppu.oam[1] = 0x0001;
    Map<String, Object> oamStrip = JsonLinesCli.dispatchTool(session, "sylph_screenshot", Map.of(
        "op", "oam_strip",
        "frames", 2,
        "unique", false,
        "oam_index", 0,
        "padding", 4,
        "sprite_only", true,
        "commit", true));
    byte[] oamPng = Base64.getDecoder().decode(String.valueOf(oamStrip.get("png_base64")));
    BufferedImage oamImg = ImageIO.read(new ByteArrayInputStream(oamPng));
    assertTrue(oamImg != null && oamImg.getWidth() > 0 && oamImg.getHeight() > 0, "OAM strip base64 PNG decodes");
    assertTrue(((Number) oamStrip.get("cell_w")).intValue() <= 256, "OAM strip cell_w cropped");
    assertEquals(liveFrameBefore + 2, snes.frames, "op=strip commit=true advances live session");

    // 3. Standalone headless sylph-core isolation check
    Path coreSrcDir = resolveRepoFile("sylph-core/src/main/java/sylph/core");
    List<String> forbidden = List.of(
        "java.awt", "javax.imageio", "javax.swing", "com.sun.net.httpserver",
        "sylph.debug", "sylph.agent", "sylph.web", "sylph.plugin");
    int checkedFiles = 0;
    try (var stream = Files.list(coreSrcDir)) {
      for (Path p : stream.filter(f -> f.toString().endsWith(".java")).toList()) {
        String content = Files.readString(p, StandardCharsets.UTF_8);
        String codeOnly = content.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        for (String bad : forbidden) {
          assertTrue(!codeOnly.contains(bad),
              "sylph-core file " + p.getFileName() + " must not reference " + bad);
        }
        checkedFiles++;
      }
    }
    assertTrue(checkedFiles >= 14, "Checked all sylph-core source files (" + checkedFiles + ")");

    Path coreJar = resolveRepoFile("build/sylph-core.jar");
    if (Files.isRegularFile(coreJar)) {
      boolean hasSnes = false;
      boolean hasVersion = false;
      try (JarFile jf = new JarFile(coreJar.toFile())) {
        var entries = jf.entries();
        while (entries.hasMoreElements()) {
          JarEntry je = entries.nextElement();
          String name = je.getName();
          assertTrue(name.startsWith("META-INF/") || name.startsWith("sylph/core/") || "sylph/VERSION".equals(name),
              "sylph-core.jar contains only core entries (unexpected: " + name + ")");
          if ("sylph/core/Snes.class".equals(name)) hasSnes = true;
          if ("sylph/VERSION".equals(name)) hasVersion = true;
        }
      }
      assertTrue(hasSnes && hasVersion, "sylph-core.jar includes Snes.class and sylph/VERSION");
    }

    System.out.println("  -> PASS (LockstepSession, OAM contact-sheet PNG, headless sylph-core)");
  }

  // ---- Helpers ----

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void assertThrowsIae(ThrowingRunnable r, String msg) {
    try {
      r.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception e) {
      throw new AssertionError(msg + " — expected IllegalArgumentException, got " + e, e);
    }
    throw new AssertionError(msg + " — expected IllegalArgumentException, nothing thrown");
  }

  private static String firstLine(String s) {
    int idx = s.indexOf("\r\n");
    return idx >= 0 ? s.substring(0, idx) : s;
  }

  private static String rawHttp(
      int port, String method, String path, String host, String origin, String extraHeaders, String body)
      throws IOException {
    byte[] bodyBytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
    StringBuilder sb = new StringBuilder();
    sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
    if (host != null) sb.append("Host: ").append(host).append("\r\n");
    if (origin != null) sb.append("Origin: ").append(origin).append("\r\n");
    if (extraHeaders != null) sb.append(extraHeaders);
    if (body != null) sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
    sb.append("Connection: close\r\n\r\n");
    try (Socket sock = new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(5000);
      sock.getOutputStream().write(sb.toString().getBytes(StandardCharsets.US_ASCII));
      if (bodyBytes.length > 0) {
        sock.getOutputStream().write(bodyBytes);
      }
      sock.getOutputStream().flush();
      return new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static byte[] buildSingleByteIps(int offset, int value) {
    return new byte[] {
        'P', 'A', 'T', 'C', 'H',
        (byte) ((offset >>> 16) & 0xFF), (byte) ((offset >>> 8) & 0xFF), (byte) (offset & 0xFF),
        0x00, 0x01, (byte) (value & 0xFF),
        'E', 'O', 'F'
    };
  }

  private static byte[] buildSingleByteBps(byte[] src, byte[] dst, int offset) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write("BPS1".getBytes(StandardCharsets.US_ASCII));
    writeVarInt(out, src.length);
    writeVarInt(out, dst.length);
    writeVarInt(out, 0);
    if (offset > 0) {
      writeVarInt(out, ((long) (offset - 1) << 2) | 0L); // SourceRead
    }
    writeVarInt(out, 1L); // TargetRead len 1
    out.write(dst[offset] & 0xFF);
    int tail = dst.length - offset - 1;
    if (tail > 0) {
      writeVarInt(out, ((long) (tail - 1) << 2) | 0L); // SourceRead
    }
    byte[] payload = out.toByteArray();
    byte[] full = Arrays.copyOf(payload, payload.length + 12);
    writeLe32(full, payload.length, crc32(src, 0, src.length));
    writeLe32(full, payload.length + 4, crc32(dst, 0, dst.length));
    writeLe32(full, payload.length + 8, crc32(full, 0, full.length - 4));
    return full;
  }

  private static byte[] buildSampleBps(byte[] src, byte[] expected, String meta) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write("BPS1".getBytes(StandardCharsets.US_ASCII));
    writeVarInt(out, src.length);
    writeVarInt(out, expected.length);
    byte[] metaBytes = meta.getBytes(StandardCharsets.UTF_8);
    writeVarInt(out, metaBytes.length);
    out.write(metaBytes);
    // 1. SourceRead 5 ("ABCDE") -> outputOffset = 5
    writeVarInt(out, (4L << 2) | 0L);
    // 2. SourceCopy 3 from offset 23 ("XYZ"), delta = +23 -> outputOffset = 8
    writeVarInt(out, (2L << 2) | 2L);
    writeVarInt(out, 23L << 1);
    // 3. TargetRead 2 ("xy") at 8..9 -> outputOffset = 10
    writeVarInt(out, (1L << 2) | 1L);
    out.write('x');
    out.write('y');
    // 4. TargetCopy 6 from offset 8 ("xyxyxy" overlapping), delta = +8 -> outputOffset = 16
    writeVarInt(out, (5L << 2) | 3L);
    writeVarInt(out, 8L << 1);

    byte[] payload = out.toByteArray();
    byte[] full = Arrays.copyOf(payload, payload.length + 12);
    writeLe32(full, payload.length, crc32(src, 0, src.length));
    writeLe32(full, payload.length + 4, crc32(expected, 0, expected.length));
    writeLe32(full, payload.length + 8, crc32(full, 0, full.length - 4));
    return full;
  }

  private static void writeVarInt(ByteArrayOutputStream out, long value) {
    long data = value;
    while (true) {
      long x = data & 0x7FL;
      data >>>= 7;
      if (data == 0) {
        out.write((int) (0x80L | x));
        return;
      }
      out.write((int) x);
      data--;
    }
  }

  private static void writeLe32(byte[] buf, int off, long val) {
    buf[off] = (byte) (val & 0xFF);
    buf[off + 1] = (byte) ((val >>> 8) & 0xFF);
    buf[off + 2] = (byte) ((val >>> 16) & 0xFF);
    buf[off + 3] = (byte) ((val >>> 24) & 0xFF);
  }

  private static long crc32(byte[] data, int off, int len) {
    CRC32 crc = new CRC32();
    crc.update(data, off, len);
    return crc.getValue();
  }
}
