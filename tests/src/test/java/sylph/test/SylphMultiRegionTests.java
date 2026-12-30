package sylph.test;

import static sylph.test.SylphTestSuite.assertEquals;
import static sylph.test.SylphTestSuite.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.JsonUtil;
import sylph.agent.McpServer;
import sylph.agent.RegionRegistry;
import sylph.core.CartHeader;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.KnowledgeBase;
import sylph.homebrew.HomebrewRomBuilder;
import sylph.tools.SylphMain;
import sylph.web.ViewerTap;
import sylph.web.WebServer;

/**
 * End-to-end verification tests for multi-ROM / multi-region targeting and {@code sylph_lockstep}
 * (Suites 29–32). Uses synthetic homebrew ROM variants only.
 */
final class SylphMultiRegionTests {

  private SylphMultiRegionTests() {}

  static int runAll(Path workDir) throws Exception {
    Path mrDir = workDir.resolve("multi-region");
    Files.createDirectories(mrDir);
    int passed = 0;
    test29MultiRegionRegistryAndCliParsing(mrDir);
    passed++;
    test30HttpMultiRegionTargetingAndLockstepApi(mrDir);
    passed++;
    test31SylphLockstepTool(mrDir);
    passed++;
    test32DeadlockSafetyLockFreeAndMcpCliRouting(mrDir);
    passed++;
    return passed;
  }

  private static byte[] buildVariantRomBytes(
      String title21, int regionCode, int revision, int backdropBgr555, String dialogue) {
    byte[] rom = HomebrewRomBuilder.buildRomBytes();
    int hdr = 0x7FC0;
    String padded = String.format("%-21s", title21);
    if (padded.length() > 21) padded = padded.substring(0, 21);
    System.arraycopy(padded.getBytes(StandardCharsets.US_ASCII), 0, rom, hdr, 21);
    rom[hdr + 0x19] = (byte) (regionCode & 0xFF);
    rom[hdr + 0x1B] = (byte) (revision & 0xFF);

    int palOff = HomebrewRomBuilder.PC_PALETTE_DATA - 0x8000;
    rom[palOff] = (byte) (backdropBgr555 & 0xFF);
    rom[palOff + 1] = (byte) ((backdropBgr555 >>> 8) & 0xFF);

    int dlgOff = HomebrewRomBuilder.PC_DIALOGUE_TEXT - 0x8000;
    Arrays.fill(rom, dlgOff, dlgOff + 16, (byte) 0xFF);
    for (int i = 0; i < Math.min(15, dialogue.length()); i++) {
      char c = Character.toUpperCase(dialogue.charAt(i));
      rom[dlgOff + i] = (byte) (c == ' ' ? 0x1F : (0x20 + (c - 'A')));
    }

    // Recompute SNES checksum & complement.
    rom[0x7FDC] = (byte) 0xFF;
    rom[0x7FDD] = (byte) 0xFF;
    rom[0x7FDE] = 0x00;
    rom[0x7FDF] = 0x00;
    int sum = 0;
    for (byte b : rom) {
      sum = (sum + (b & 0xFF)) & 0xFFFF;
    }
    int comp = sum ^ 0xFFFF;
    rom[0x7FDC] = (byte) (comp & 0xFF);
    rom[0x7FDD] = (byte) ((comp >>> 8) & 0xFF);
    rom[0x7FDE] = (byte) (sum & 0xFF);
    rom[0x7FDF] = (byte) ((sum >>> 8) & 0xFF);

    assertTrue(CartHeader.parse(rom).isChecksumValid(), "Variant homebrew ROM checksum is valid");
    return rom;
  }

  private static AgentSession createSession(byte[] romBytes, Path romPath, Path kbDir, String slug)
      throws Exception {
    if (romPath != null) {
      if (romPath.getParent() != null) Files.createDirectories(romPath.getParent());
      Files.write(romPath, romBytes);
    }
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = kbDir == null ? null : new KnowledgeBase(
        kbDir,
        slug,
        snes.cart.header.name,
        snes.cart.header.sha256,
        snes.cart.header.crc32,
        snes.cart.header.mappingName());
    if (kb != null) kb.loadIfExists();
    AgentSession session = new AgentSession(snes, tracer, kb);
    if (romPath != null) session.setCurrentRomPath(romPath);
    return session;
  }

  private static void assertThrowsIae(Runnable r, String label) {
    try {
      r.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void test29MultiRegionRegistryAndCliParsing(Path mrDir) throws Exception {
    System.out.println("[Test 29/32] Multi-Region Registry, Slug Validation & CLI Parsing...");

    // Valid & normalized slugs
    assertEquals("us", RegionRegistry.normalizeRegionId("US"), "uppercase normalized");
    assertEquals("jp-rev_1", RegionRegistry.normalizeRegionId(" jp-rev_1 "), "trimmed slug");
    assertEquals("a".repeat(32), RegionRegistry.normalizeRegionId("a".repeat(32)), "32-char slug ok");

    // Invalid & reserved slugs
    for (String bad : List.of(
        "", "   ", "-us", "_jp", "us.1", "us/jp", "../etc", "a b",
        "a".repeat(33), "lockstep", "all", "ALL", "Lockstep")) {
      assertThrowsIae(() -> RegionRegistry.normalizeRegionId(bad), "reject slug '" + bad + "'");
    }

    byte[] romUs = buildVariantRomBytes("SYLPH HOMEBREW US", 0x01, 0, 0x2842, "HELLO");
    byte[] romJp = buildVariantRomBytes("SYLPH HOMEBREW JP", 0x00, 1, 0x001F, "KONNICHIWA");
    AgentSession sUs = createSession(romUs, mrDir.resolve("c29/us.sfc"), mrDir.resolve("kb29-us"), "us");
    AgentSession sJp = createSession(romJp, mrDir.resolve("c29/jp.sfc"), mrDir.resolve("kb29-jp"), "jp");

    // Duplicate (case-insensitive) rejected
    Map<String, AgentSession> dupMap = new LinkedHashMap<>();
    dupMap.put("us", sUs);
    dupMap.put("US", sJp);
    assertThrowsIae(() -> new RegionRegistry("us", dupMap), "duplicate case-insensitive region ID");

    // Valid registry + 404 vs 400 exception distinction
    Map<String, AgentSession> okMap = new LinkedHashMap<>();
    okMap.put("US", sUs);
    okMap.put("JP", sJp);
    RegionRegistry reg = new RegionRegistry("us", okMap);
    assertEquals("us", reg.primaryId(), "primary normalized to us");
    assertEquals(2, reg.size(), "registry has 2 regions");
    assertTrue(reg.isMultiRegion(), "isMultiRegion true");
    boolean sawNotFound = false;
    try {
      reg.require("eu");
    } catch (RegionRegistry.RegionNotFoundException e) {
      sawNotFound = true;
    }
    assertTrue(sawNotFound, "unknown valid slug throws RegionNotFoundException");

    // CLI parsing: default single region
    Path dir1 = mrDir.resolve("cli/d1");
    Path dir2 = mrDir.resolve("cli/d2");
    Files.createDirectories(dir1);
    Files.createDirectories(dir2);
    Path sameA = dir1.resolve("samegame.sfc");
    Path sameB = dir2.resolve("samegame.sfc");
    Path patchUs = mrDir.resolve("cli/us.ips");
    Path patchJp = mrDir.resolve("cli/jp.ips");
    Files.write(sameA, romUs);
    Files.write(sameB, romJp);

    SylphMain.LaunchConfig defCfg = SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString()}, sameA);
    assertEquals("main", defCfg.primaryId(), "default primary ID is main");
    assertEquals(1, defCfg.regions().size(), "default single region");

    // Same-basename ROMs get strictly non-colliding KB dirs and SRAM sidecars
    SylphMain.LaunchConfig multiCfg = SylphMain.parseRegionLaunchConfig(
        new String[] {
          "serve", sameA.toString(),
          "--region", "US",
          "--region-rom", "JP=" + sameB,
          "--patch", patchUs.toString(),
          "--region-patch", "jp=" + patchJp,
          "--persist-sram"
        },
        sameA);
    assertEquals("us", multiCfg.primaryId(), "primary us");
    assertEquals(2, multiCfg.regions().size(), "2 regions parsed");
    SylphMain.RegionLaunchSpec r0 = multiCfg.regions().get(0);
    SylphMain.RegionLaunchSpec r1 = multiCfg.regions().get(1);
    assertTrue(!r0.kbDir().toAbsolutePath().normalize().equals(r1.kbDir().toAbsolutePath().normalize()),
        "same-basename ROMs never share a KB dir");
    assertTrue(r1.kbDir().getFileName().toString().equals("samegame-jp"),
        "secondary KB dir disambiguated to samegame-jp (got " + r1.kbDir() + ")");
    assertEquals(patchUs.toAbsolutePath().normalize(), r0.patchPath().toAbsolutePath().normalize(),
        "primary patch mapped");
    assertEquals(patchJp.toAbsolutePath().normalize(), r1.patchPath().toAbsolutePath().normalize(),
        "secondary --region-patch mapped");

    // Shared ROM path with --persist-sram disambiguates .srm
    SylphMain.LaunchConfig sharedRomCfg = SylphMain.parseRegionLaunchConfig(
        new String[] {
          "serve", sameA.toString(),
          "--region", "orig",
          "--region-rom", "mod=" + sameA,
          "--persist-sram"
        },
        sameA);
    assertTrue(!sharedRomCfg.regions().get(0).sramPath().equals(sharedRomCfg.regions().get(1).sramPath()),
        "--persist-sram disambiguates .srm when two regions share a ROM path");

    // Rejection cases: duplicate, invalid slug, explicit KB collision, unknown target, malformed
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region", "us", "--region-rom", "US=" + sameB}, sameA),
        "duplicate with primary");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region-rom", "bad!=" + sameB}, sameA),
        "invalid slug in --region-rom");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region-rom", "noequals"}, sameA),
        "missing '=' in --region-rom");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region-rom"}, sameA),
        "dangling --region-rom");
    Path sharedKb = mrDir.resolve("cli/shared-kb");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {
          "serve", sameA.toString(),
          "--kb-dir", sharedKb.toString(),
          "--region-rom", "jp=" + sameB,
          "--region-kb", "jp=" + sharedKb
        }, sameA),
        "explicit KB collision rejected");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region-kb", "ghost=" + sharedKb}, sameA),
        "--region-kb unknown region rejected");
    assertThrowsIae(() -> SylphMain.parseRegionLaunchConfig(
        new String[] {"serve", sameA.toString(), "--region-patch", "ghost=" + patchJp}, sameA),
        "--region-patch unknown region rejected");

    System.out.println("  -> PASS (slug validation, duplicate/collision rejection, non-colliding KB & SRAM)");
  }

  @SuppressWarnings("unchecked")
  private static void test30HttpMultiRegionTargetingAndLockstepApi(Path mrDir) throws Exception {
    System.out.println("[Test 30/32] HTTP Multi-Region Targeting, No Path Leaks, Play Broadcast & /api/lockstep...");
    byte[] romUs = buildVariantRomBytes("SYLPH HOMEBREW US", 0x01, 0, 0x2842, "HELLO SYLPH");
    byte[] romJp = buildVariantRomBytes("SYLPH HOMEBREW JP", 0x00, 1, 0x001F, "KONNICHIWA");
    byte[] romEu = buildVariantRomBytes("SYLPH HOMEBREW EU", 0x02, 2, 0x03E0, "BONJOUR");

    Path usPath = mrDir.resolve("http/roms/sample_us.sfc");
    Path jpPath = mrDir.resolve("http/roms/sample_jp.sfc");
    Path euPath = mrDir.resolve("http/roms/sample_eu.sfc");
    Files.createDirectories(euPath.getParent());
    Files.write(euPath, romEu);

    AgentSession sUs = createSession(romUs, usPath, mrDir.resolve("http/kb-us"), "sample_us");
    AgentSession sJp = createSession(romJp, jpPath, mrDir.resolve("http/kb-jp"), "sample_jp");
    sUs.step(2, null, "none", false);
    sJp.step(2, null, "none", false);
    int usInitFrame = sUs.snes().frames;
    int jpInitFrame = sJp.snes().frames;
    assertEquals(1, usInitFrame, "us frame after 2 initial runFrames from reset");
    assertEquals(1, jpInitFrame, "jp frame after 2 initial runFrames from reset");

    Map<String, AgentSession> sessions = new LinkedHashMap<>();
    sessions.put("us", sUs);
    sessions.put("jp", sJp);
    RegionRegistry registry = new RegionRegistry("us", sessions);

    ViewerTap tapUs = new ViewerTap(10);
    ViewerTap tapJp = new ViewerTap(10);
    sUs.setFrameListener(tapUs::onFrameCompleted);
    sJp.setFrameListener(tapJp::onFrameCompleted);
    tapUs.onFrameCompleted(sUs, true);
    tapJp.onFrameCompleted(sJp, true);

    String authSecret = "unit-token-" + System.nanoTime();
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    try (WebServer ws = new WebServer(
        registry, Map.of("us", tapUs, "jp", tapJp), "127.0.0.1", 0, authSecret, null)) {
      ws.start();
      String base = "http://127.0.0.1:" + ws.port();

      // Auth & Origin enforcement
      assertEquals(401, http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/regions")).GET().build(),
          HttpResponse.BodyHandlers.ofString()).statusCode(), "/api/regions requires auth");
      assertEquals(401, http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/lockstep")).GET().build(),
          HttpResponse.BodyHandlers.ofString()).statusCode(), "/api/lockstep requires auth");
      assertEquals(403, http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/lockstep"))
              .header("Authorization", "Bearer " + authSecret)
              .header("Origin", "https://evil.example")
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"enabled\":false}"))
              .build(),
          HttpResponse.BodyHandlers.ofString()).statusCode(), "cross-origin POST /api/lockstep rejected");

      // GET /api/regions metadata & zero leaked filesystem paths
      HttpResponse<String> regResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/regions"))
              .header("Authorization", "Bearer " + authSecret).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, regResp.statusCode(), "GET /api/regions returns 200");
      String regBody = regResp.body();
      assertTrue(!regBody.contains(mrDir.toAbsolutePath().toString()), "no workDir path in /api/regions");
      assertTrue(!regBody.contains("/"), "no raw filesystem separators in /api/regions");
      Map<String, Object> regJson = JsonUtil.parseObject(regBody);
      assertEquals(Boolean.TRUE, regJson.get("ok"), "/api/regions ok=true");
      assertEquals("us", regJson.get("primary_region"), "primary_region is us");
      List<Map<String, Object>> regList = (List<Map<String, Object>>) regJson.get("regions");
      assertEquals(2, regList.size(), "2 regions listed");
      assertEquals("sample_us.sfc", regList.get(0).get("rom_name"), "us basename");
      assertEquals(Boolean.TRUE, regList.get(0).get("primary"), "us primary=true");
      assertEquals("USA (NTSC)", regList.get(0).get("header_region"), "us header_region");
      assertEquals(0, ((Number) regList.get(0).get("revision")).intValue(), "us revision 0");
      assertEquals("sample_jp.sfc", regList.get(1).get("rom_name"), "jp basename");
      assertEquals(Boolean.FALSE, regList.get(1).get("primary"), "jp primary=false");
      assertEquals("Japan (NTSC)", regList.get(1).get("header_region"), "jp header_region");
      assertEquals(1, ((Number) regList.get(1).get("revision")).intValue(), "jp revision 1");
      assertEquals(32768, ((Number) regList.get(1).get("physical_rom_bytes")).intValue(), "jp physical bytes");
      assertEquals("LoROM", regList.get(1).get("mapper"), "jp mapper");

      // Invalid (400) and unknown (404) region targeting
      assertEquals(400, authGet(http, base + "/api/status?region=bad!", authSecret).statusCode(),
          "invalid slug returns 400");
      assertEquals(400, authGet(http, base + "/api/status?region=", authSecret).statusCode(),
          "empty region returns 400");
      assertEquals(404, authGet(http, base + "/api/status?region=eu", authSecret).statusCode(),
          "unknown slug returns 404");
      assertEquals(404, authGet(http, base + "/frame.png?region=eu", authSecret).statusCode(),
          "/frame.png unknown slug returns 404");
      assertEquals(404, authGet(http, base + "/?view=play&embed=1&region=eu", authSecret).statusCode(),
          "GET / unknown slug returns 404");
      assertEquals(404, authPost(http, base + "/api/tool", authSecret,
          "{\"tool\":\"sylph_cpu\",\"region\":\"eu\",\"args\":{}}").statusCode(),
          "POST /api/tool unknown region returns 404");
      assertEquals(400, authPost(http, base + "/api/tool", authSecret,
          "{\"tool\":\"sylph_cpu\",\"region\":\"../x\",\"args\":{}}").statusCode(),
          "POST /api/tool invalid region returns 400");

      // POST /api/tool targets jp only and echoes region
      HttpResponse<String> stepJp = authPost(http, base + "/api/tool", authSecret,
          "{\"id\":99,\"tool\":\"sylph_step\",\"region\":\"JP\",\"args\":{\"frames\":2}}");
      assertEquals(200, stepJp.statusCode(), "POST /api/tool jp step 200");
      Map<String, Object> stepJpJson = JsonUtil.parseObject(stepJp.body());
      assertEquals(Boolean.TRUE, stepJpJson.get("ok"), "step ok");
      assertEquals("jp", stepJpJson.get("region"), "region echoed lowercase");
      assertEquals(99, ((Number) stepJpJson.get("id")).intValue(), "id echoed");
      assertEquals(usInitFrame, sUs.snes().frames, "us untouched at initial frame");
      assertEquals(jpInitFrame + 2, sJp.snes().frames, "jp advanced by 2 frames");

      // GET /api/status & /api/sessions additive fields + targeted frame
      HttpResponse<String> stJpResp = authGet(http, base + "/api/status?region=jp", authSecret);
      assertTrue(!stJpResp.body().contains(mrDir.toAbsolutePath().toString()), "no path leak in /api/status");
      Map<String, Object> stJp = JsonUtil.parseObject(stJpResp.body());
      assertEquals(jpInitFrame + 2, ((Number) stJp.get("frame")).intValue(), "status jp frame");
      assertEquals("sample_jp.sfc", stJp.get("rom_name"), "status jp rom_name");
      assertEquals("us", stJp.get("primary_region"), "status includes primary_region");
      assertEquals(2, ((List<?>) stJp.get("regions")).size(), "status includes regions");

      Map<String, Object> sessJp = JsonUtil.parseObject(
          authGet(http, base + "/api/sessions?region=jp", authSecret).body());
      assertEquals(jpInitFrame + 2, ((Number) sessJp.get("frame")).intValue(), "sessions jp frame");
      assertEquals("us", sessJp.get("primary_region"), "sessions includes primary_region");

      // GET /frame.png?region=... returns distinct PNG images (blue vs red backdrop)
      byte[] pngUs = http.send(
          HttpRequest.newBuilder(URI.create(base + "/frame.png?region=us"))
              .header("Authorization", "Bearer " + authSecret).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()).body();
      byte[] pngJp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/frame.png?region=jp"))
              .header("Authorization", "Bearer " + authSecret).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()).body();
      BufferedImage imgUs = ImageIO.read(new ByteArrayInputStream(pngUs));
      BufferedImage imgJp = ImageIO.read(new ByteArrayInputStream(pngJp));
      assertEquals(256, imgUs.getWidth(), "us PNG width");
      assertEquals(256, imgJp.getWidth(), "jp PNG width");
      assertTrue(!Arrays.equals(pngUs, pngJp), "us and jp PNGs differ visually");

      // GET /events?once=1&region=jp, /api/inspect, /api/panels, /api/plugins/logs, /api/cancel
      String sseJp = authGet(http, base + "/events?once=1&region=jp", authSecret).body();
      assertTrue(sseJp.contains("\"frame\":" + (jpInitFrame + 2)), "SSE jp reports updated frame");
      Map<String, Object> inspJp = JsonUtil.parseObject(
          authGet(http, base + "/api/inspect?region=jp&fast=1", authSecret).body());
      assertEquals(jpInitFrame + 2, ((Number) inspJp.get("frame")).intValue(), "inspect jp frame");
      Map<String, Object> panJp = JsonUtil.parseObject(
          authGet(http, base + "/api/panels?region=jp", authSecret).body());
      assertEquals("SYLPH HOMEBREW JP", panJp.get("rom_title"), "panels jp rom_title");
      assertEquals(200, authGet(http, base + "/api/plugins/logs?region=jp", authSecret).statusCode(),
          "plugins/logs jp 200");
      sUs.clearCancel();
      sJp.clearCancel();
      assertEquals(200, authPost(http, base + "/api/cancel?region=jp", authSecret, "").statusCode(),
          "cancel jp 200");
      assertTrue(sJp.isCancelRequested() && !sUs.isCancelRequested(), "cancel targets jp only");
      sJp.clearCancel();

      // Embed HTML serves cleanly for ?region=jp&muted=1
      HttpResponse<String> embedResp = authGet(
          http, base + "/?view=play&embed=1&region=jp&muted=1", authSecret);
      assertEquals(200, embedResp.statusCode(), "embed HTML 200");
      assertTrue(embedResp.body().contains("withRegionQuery"), "embed JS contains withRegionQuery");

      // POST /api/lockstep validation
      assertEquals(400, authPost(http, base + "/api/lockstep", authSecret,
          "{\"enabled\":true}").statusCode(), "enable without members -> 400");
      assertEquals(400, authPost(http, base + "/api/lockstep", authSecret,
          "{\"enabled\":true,\"members\":[\"us\"]}").statusCode(), "enable with 1 member -> 400");
      assertEquals(400, authPost(http, base + "/api/lockstep", authSecret,
          "{\"enabled\":true,\"members\":[\"us\",\"us\"]}").statusCode(), "enable with duplicate -> 400");
      assertEquals(400, authPost(http, base + "/api/lockstep", authSecret,
          "{\"enabled\":true,\"members\":[\"us\",\"eu\"]}").statusCode(), "enable with unknown -> 400");
      assertEquals(400, authPost(http, base + "/api/play/input?region=lockstep", authSecret,
          "{\"p1_mask\":16}").statusCode(), "input?region=lockstep before enable -> 400");

      // Enable lockstep
      HttpResponse<String> lsResp = authPost(http, base + "/api/lockstep", authSecret,
          "{\"enabled\":true,\"members\":[\"us\",\"jp\"],\"offsets\":{\"us\":0,\"jp\":2},\"broadcast_input\":true}");
      assertEquals(200, lsResp.statusCode(), "enable lockstep 200");
      assertTrue(!lsResp.body().contains("/"), "no path leak in /api/lockstep");
      Map<String, Object> lsJson = JsonUtil.parseObject(lsResp.body());
      assertEquals(Boolean.TRUE, lsJson.get("enabled"), "lockstep enabled");
      assertEquals(List.of("us", "jp"), lsJson.get("members"), "lockstep members");

      // Play input broadcast & mirroring (lock-free)
      authPost(http, base + "/api/play/input?region=us", authSecret, "{\"p1_mask\":256}");
      Map<String, Object> inJp = JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=jp", authSecret).body());
      assertEquals(256, ((Number) inJp.get("p1_mask")).intValue(), "input mirrored from us to jp");

      authPost(http, base + "/api/play/input?region=lockstep", authSecret, "{\"p1_mask\":128}");
      Map<String, Object> inLs = JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=lockstep", authSecret).body());
      Map<String, Object> masks = (Map<String, Object>) inLs.get("masks");
      assertEquals(128, ((Number) ((Map<String, Object>) masks.get("us")).get("p1_mask")).intValue(), "us 128");
      assertEquals(128, ((Number) ((Map<String, Object>) masks.get("jp")).get("p1_mask")).intValue(), "jp 128");

      authPost(http, base + "/api/play/input?region=all", authSecret, "{\"p1_mask\":64}");
      assertEquals(64, ((Number) JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=jp", authSecret).body()).get("p1_mask")).intValue(),
          "region=all updated jp");

      authPost(http, base + "/api/play/input", authSecret, "{\"p1_mask\":32,\"lockstep\":true}");
      assertEquals(32, ((Number) JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=jp", authSecret).body()).get("p1_mask")).intValue(),
          "JSON lockstep=true updated jp");

      // Disable broadcast_input -> single-region input stays local
      authPost(http, base + "/api/lockstep", authSecret, "{\"broadcast_input\":false}");
      authPost(http, base + "/api/play/input?region=us", authSecret, "{\"p1_mask\":16}");
      assertEquals(16, ((Number) JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=us", authSecret).body()).get("p1_mask")).intValue(), "us 16");
      assertEquals(32, ((Number) JsonUtil.parseObject(
          authGet(http, base + "/api/play/input?region=jp", authSecret).body()).get("p1_mask")).intValue(),
          "jp stayed 32 when broadcast_input=false");

      // Synchronized lockstep Play Mode loop preserves frame delta (jp - us == 2)
      int usBefore = sUs.snes().frames;
      int jpBefore = sJp.snes().frames;
      assertEquals(200, authPost(http, base + "/api/play/control?region=lockstep", authSecret,
          "{\"running\":true,\"fps\":120}").statusCode(), "start lockstep play");
      long deadline = System.currentTimeMillis() + 3000;
      while (System.currentTimeMillis() < deadline && sUs.snes().frames < usBefore + 3) {
        Thread.sleep(15);
      }
      assertEquals(200, authPost(http, base + "/api/play/control?region=lockstep", authSecret,
          "{\"running\":false}").statusCode(), "stop lockstep play");
      int usAfter = sUs.snes().frames;
      int jpAfter = sJp.snes().frames;
      assertTrue(usAfter > usBefore, "lockstep play advanced us (" + usBefore + " -> " + usAfter + ")");
      assertEquals(jpBefore - usBefore, jpAfter - usAfter,
          "lockstep play preserved exact frame delta between us and jp");

      // Per-region audio stays local in lockstep so a muted embed pane never mutes its peer
      authPost(http, base + "/api/play/control?region=us", authSecret, "{\"audio\":true}");
      authPost(http, base + "/api/play/control?region=jp", authSecret, "{\"audio\":false}");
      assertEquals(Boolean.TRUE, JsonUtil.parseObject(
          authGet(http, base + "/api/play/control?region=us", authSecret).body()).get("audio"),
          "us audio stays true after muting jp");
      assertEquals(Boolean.FALSE, JsonUtil.parseObject(
          authGet(http, base + "/api/play/control?region=jp", authSecret).body()).get("audio"),
          "jp audio is false");

      // POST /api/tool sylph_lockstep over HTTP advances both members and auto-pauses lockstep play
      authPost(http, base + "/api/play/control?region=us", authSecret, "{\"running\":true,\"fps\":60}");
      HttpResponse<String> httpLsStep = authPost(http, base + "/api/tool", authSecret,
          "{\"id\":\"ls1\",\"tool\":\"sylph_lockstep\",\"args\":{\"op\":\"step\",\"frames\":2}}");
      assertEquals(200, httpLsStep.statusCode(), "HTTP sylph_lockstep step 200");
      Map<String, Object> httpLsStepJson = JsonUtil.parseObject(httpLsStep.body());
      assertEquals(Boolean.TRUE, httpLsStepJson.get("ok"), "HTTP sylph_lockstep step ok");
      assertEquals("ls1", httpLsStepJson.get("id"), "HTTP sylph_lockstep echoes id");
      assertTrue(!httpLsStepJson.containsKey("region"),
          "HTTP sylph_lockstep omits single-region echo when unspecified");
      assertEquals(Boolean.FALSE, JsonUtil.parseObject(
          authGet(http, base + "/api/play/control?region=us", authSecret).body()).get("running"),
          "HTTP sylph_lockstep step auto-paused lockstep play");
      usAfter = sUs.snes().frames;
      jpAfter = sJp.snes().frames;

      // GET /api/play/stream?region=jp emits valid SYLP packet with jp's frame
      HttpResponse<InputStream> streamResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/stream?region=jp"))
              .header("Authorization", "Bearer " + authSecret).GET().build(),
          HttpResponse.BodyHandlers.ofInputStream());
      assertEquals(200, streamResp.statusCode(), "play stream jp 200");
      try (InputStream is = streamResp.body()) {
        byte[] hdr = is.readNBytes(20);
        assertEquals(20, hdr.length, "read 20-byte SYLP header");
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(0x504C5953, bb.getInt(0), "SYLP magic");
        assertEquals(jpAfter, bb.getInt(4), "SYLP packet carries jp frame");
      }

      // POST /api/rom/swap?region=jp swaps jp only without affecting us
      String usShaBefore = sUs.snes().cart.header.sha256;
      String swapBody = JsonUtil.toJson(Map.of("path", euPath.toString(), "mode", "cold_boot"));
      HttpResponse<String> swapResp = authPost(
          http, base + "/api/rom/swap?region=jp", authSecret, swapBody);
      assertEquals(200, swapResp.statusCode(), "rom swap jp 200");
      assertEquals(usShaBefore, sUs.snes().cart.header.sha256, "us ROM untouched by jp swap");
      assertEquals("sample_eu.sfc", sJp.currentRomName(), "jp ROM swapped to sample_eu.sfc");
      assertEquals(0, sJp.snes().frames, "jp cold-booted to frame 0");
      assertEquals(usAfter, sUs.snes().frames, "us frame untouched");
    }

    System.out.println("  -> PASS (regions/lockstep HTTP, auth/Origin, zero path leaks, broadcast, stream, swap)");
  }

  @SuppressWarnings("unchecked")
  private static void test31SylphLockstepTool(Path mrDir) throws Exception {
    System.out.println("[Test 31/32] sylph_lockstep Tool (step, offsets, atomic pairs, 4 diff modes)...");
    byte[] romSame = buildVariantRomBytes("SYLPH HOMEBREW US", 0x01, 0, 0x2842, "HELLO SYLPH");
    Path kbA = mrDir.resolve("tool/kb-a");
    Path kbB = mrDir.resolve("tool/kb-b");
    AgentSession sA = createSession(romSame, mrDir.resolve("tool/a.sfc"), kbA, "a");
    AgentSession sB = createSession(romSame, mrDir.resolve("tool/b.sfc"), kbB, "b");
    Map<String, AgentSession> pairMap = new LinkedHashMap<>();
    pairMap.put("a", sA);
    pairMap.put("b", sB);
    RegionRegistry pairReg = new RegionRegistry("a", pairMap);

    // configure + identical step
    pairReg.dispatchLockstep(Map.of("op", "configure", "enabled", true, "members", List.of("a", "b")));
    Map<String, Object> stSame = pairReg.dispatchLockstep(
        Map.of("op", "step", "timeline", "-*2, Start^1, Right*8"));
    assertEquals(Boolean.TRUE, stSame.get("screen_identical"), "identical ROMs have identical screens");
    assertTrue(((List<?>) stSame.get("divergences")).isEmpty(), "no divergences on identical step");
    assertTrue(!sA.isTainted() && !sB.isTainted(), "lockstep step does not taint");

    // Divergent step with per_region_timeline
    Map<String, Object> stDiv = pairReg.dispatchLockstep(Map.of(
        "op", "step",
        "per_region_timeline", Map.of("a", "Right*16", "b", "-*16")));
    assertEquals(Boolean.FALSE, stDiv.get("screen_identical"), "divergent input changes screen");
    List<Map<String, Object>> divs = (List<Map<String, Object>>) stDiv.get("divergences");
    assertTrue(divs.stream().anyMatch(d -> "screen".equals(d.get("kind"))), "screen divergence reported");

    // sync_offsets
    pairReg.dispatchLockstep(Map.of("op", "configure", "offsets", Map.of("a", 0, "b", 5)));
    pairReg.dispatchLockstep(Map.of("op", "step", "frames", 2, "sync_offsets", true));
    assertEquals(sA.snes().frames + 5, sB.snes().frames, "sync_offsets aligned b to a + 5");

    // save_pair / list_pairs / atomic load_pair / delete_pair + taint preservation
    int savedAFrame = sA.snes().frames;
    int savedBFrame = sB.snes().frames;
    String savedAHash = sA.snes().stateHashHex();
    String savedBHash = sB.snes().stateHashHex();
    pairReg.dispatchLockstep(Map.of("op", "save_pair", "slot", "cp_pair", "title", "Aligned Pair"));
    pairReg.dispatchLockstep(Map.of("op", "save_pair", "slot", "tmp:ephem"));
    sA.stateOp(Map.of("op", "save", "slot", "only_a"));
    pairReg.dispatchLockstep(Map.of("op", "step", "frames", 4));

    Map<String, Object> listed = pairReg.dispatchLockstep(Map.of("op", "list_pairs"));
    List<Map<String, Object>> complete = (List<Map<String, Object>>) listed.get("pairs");
    List<Map<String, Object>> partial = (List<Map<String, Object>>) listed.get("partial_pairs");
    assertTrue(complete.stream().anyMatch(p -> "cp_pair".equals(p.get("slot"))), "cp_pair complete");
    assertTrue(complete.stream().anyMatch(p -> "tmp:ephem".equals(p.get("slot"))), "tmp:ephem complete");
    assertTrue(partial.stream().anyMatch(p -> "only_a".equals(p.get("slot"))), "only_a partial");

    // Atomic load_pair rejects missing slot on 'b' without mutating 'a' or 'b'
    int preFailA = sA.snes().frames;
    String preFailHashA = sA.snes().stateHashHex();
    boolean rejectedMissing = false;
    try {
      pairReg.dispatchLockstep(Map.of("op", "load_pair", "slot", "only_a"));
    } catch (IllegalArgumentException e) {
      rejectedMissing = e.getMessage().contains("b");
    }
    assertTrue(rejectedMissing, "load_pair rejects slot missing on b");
    assertEquals(preFailA, sA.snes().frames, "a frame unchanged after rejected load_pair");
    assertEquals(preFailHashA, sA.snes().stateHashHex(), "a hash unchanged after rejected load_pair");

    // Taint preservation
    sA.setMode("examine");
    sA.cmd("write u8 0x7E0014 77");
    assertTrue(sA.isTainted(), "examine write tainted a");
    pairReg.dispatchLockstep(Map.of("op", "save_pair", "slot", "tmp:tainted"));
    pairReg.dispatchLockstep(Map.of("op", "load_pair", "slot", "cp_pair"));
    assertEquals(savedAFrame, sA.snes().frames, "a restored frame");
    assertEquals(savedBFrame, sB.snes().frames, "b restored frame");
    assertEquals(savedAHash, sA.snes().stateHashHex(), "a restored hash");
    assertEquals(savedBHash, sB.snes().stateHashHex(), "b restored hash");
    assertTrue(!sA.isTainted() && !sB.isTainted(), "loading clean pair restores untainted state");

    pairReg.dispatchLockstep(Map.of("op", "load_pair", "slot", "tmp:tainted"));
    assertTrue(sA.isTainted() && !sB.isTainted(), "loading tainted pair preserves per-member taint");
    pairReg.dispatchLockstep(Map.of("op", "load_pair", "slot", "cp_pair"));

    // delete_pair removes persistent .state files and tmp:* slots
    pairReg.dispatchLockstep(Map.of("op", "delete_pair", "slot", "cp_pair"));
    assertTrue(!sA.hasSlot("cp_pair") && !sB.hasSlot("cp_pair"), "cp_pair removed from memory");
    assertTrue(!Files.exists(kbA.resolve("states/cp_pair.state")), "cp_pair .state removed from kbA");
    assertTrue(!Files.exists(kbB.resolve("states/cp_pair.state")), "cp_pair .state removed from kbB");
    pairReg.dispatchLockstep(Map.of("op", "delete_pair", "slot", "tmp:*"));
    assertTrue(!sA.hasSlot("tmp:ephem") && !sB.hasSlot("tmp:ephem"), "tmp:* cleared");

    // 4 diff modes on distinct US/JP homebrew ROMs
    byte[] romJp = buildVariantRomBytes("SYLPH HOMEBREW JP", 0x00, 1, 0x001F, "KONNICHIWA");
    AgentSession sUs = createSession(romSame, mrDir.resolve("tool/us.sfc"), mrDir.resolve("tool/kb-us"), "us");
    AgentSession sJp = createSession(romJp, mrDir.resolve("tool/jp.sfc"), mrDir.resolve("tool/kb-jp"), "jp");
    Map<String, AgentSession> diffMap = new LinkedHashMap<>();
    diffMap.put("us", sUs);
    diffMap.put("jp", sJp);
    RegionRegistry diffReg = new RegionRegistry("us", diffMap);
    diffReg.dispatchLockstep(Map.of("op", "step", "members", List.of("us", "jp"), "frames", 2));

    // screen diff
    Map<String, Object> dScreen = diffReg.dispatchLockstep(
        Map.of("op", "diff", "mode", "screen", "region_a", "us", "region_b", "jp"));
    assertEquals(Boolean.FALSE, dScreen.get("identical"), "US/JP screens differ");
    assertEquals(57344, ((Number) dScreen.get("total_pixels")).intValue(), "total_pixels 57344");
    assertTrue(((Number) dScreen.get("mismatch_pixels")).intValue() > 0, "mismatch_pixels > 0");
    assertEquals(List.of(0, 0, 255, 223), dScreen.get("bbox"), "full-screen backdrop bbox");

    // rom diff + truncation + 128 KiB cap
    int dlgOff = HomebrewRomBuilder.PC_DIALOGUE_TEXT - 0x8000;
    Map<String, Object> dRom = diffReg.dispatchLockstep(Map.of(
        "op", "diff", "mode", "rom", "region_a", "us", "region_b", "jp",
        "offset_a", dlgOff, "length", 16, "max_diffs", 2));
    assertTrue(((Number) dRom.get("diff_count")).intValue() > 2, "rom dialogue differs > 2 bytes");
    assertEquals(Boolean.TRUE, dRom.get("truncated"), "rom diff truncated at max_diffs=2");
    assertEquals(2, ((List<?>) dRom.get("diffs")).size(), "2 diff entries returned");
    boolean capRejected = false;
    try {
      diffReg.dispatchLockstep(Map.of(
          "op", "diff", "mode", "wram", "region_a", "us", "region_b", "jp", "length", 131073));
    } catch (IllegalArgumentException e) {
      capRejected = true;
    }
    assertTrue(capRejected, "diff length > 131072 rejected");
    assertTrue(!sUs.isTainted() && !sJp.isTainted(), "diff does not taint");

    // wram diff with distinct offset_a / offset_b
    sUs.snes().ram[0x0100] = 0x42;
    sUs.snes().ram[0x0101] = 0x10;
    sJp.snes().ram[0x0110] = 0x42;
    sJp.snes().ram[0x0111] = (byte) 0x99;
    Map<String, Object> dWram = diffReg.dispatchLockstep(Map.of(
        "op", "diff", "mode", "wram", "region_a", "us", "region_b", "jp",
        "offset_a", "0x0100", "offset_b", "0x0110", "length", 4));
    assertEquals(1, ((Number) dWram.get("diff_count")).intValue(), "1 wram byte differs");
    List<Map<String, Object>> wDiffs = (List<Map<String, Object>>) dWram.get("diffs");
    assertEquals(0x0101, ((Number) wDiffs.get(0).get("offset_a")).intValue(), "offset_a 0x0101");
    assertEquals(0x0111, ((Number) wDiffs.get(0).get("offset_b")).intValue(), "offset_b 0x0111");
    assertEquals(0x10, ((Number) wDiffs.get(0).get("a")).intValue(), "byte a 0x10");
    assertEquals(0x99, ((Number) wDiffs.get(0).get("b")).intValue(), "byte b 0x99");

    // symbols diff with explicit symbol_map (including i8, u16, u32)
    sUs.snes().ram[0x0120] = (byte) 0xFE; // i8 = -2
    sJp.snes().ram[0x0130] = (byte) 0xFE; // i8 = -2
    sUs.snes().ram[0x0124] = 0x01; sUs.snes().ram[0x0125] = 0x02;
    sUs.snes().ram[0x0126] = 0x03; sUs.snes().ram[0x0127] = (byte) 0x80; // u32 = 0x80030201
    sJp.snes().ram[0x0134] = 0x01; sJp.snes().ram[0x0135] = 0x02;
    sJp.snes().ram[0x0136] = 0x03; sJp.snes().ram[0x0137] = (byte) 0x81; // u32 = 0x81030201
    Map<String, Object> dSymMap = diffReg.dispatchLockstep(Map.of(
        "op", "diff", "mode", "symbols",
        "symbol_map", List.of(
            Map.of("name", "signed_byte", "type", "i8",
                "addresses", Map.of("us", "wram:000120", "jp", "wram:000130")),
            Map.of("name", "big_u32", "type", "u32",
                "addresses", Map.of("us", "wram:000124", "jp", "wram:000134")))));
    assertEquals(1, ((Number) dSymMap.get("matched_count")).intValue(), "signed_byte matched");
    assertEquals(1, ((Number) dSymMap.get("diff_count")).intValue(), "big_u32 differed");
    Map<String, Object> symDiff0 = ((List<Map<String, Object>>) dSymMap.get("diffs")).get(0);
    Map<String, Object> symVals = (Map<String, Object>) symDiff0.get("values");
    assertEquals(0x80030201L, ((Number) symVals.get("us")).longValue(), "unsigned u32 us value");

    // symbols diff matching KB symbol names automatically
    sUs.kbOp("annotate_symbol", Map.of("address", "wram:000100", "name", "shared.ok", "type", "u8"));
    sJp.kbOp("annotate_symbol", Map.of("address", "wram:000110", "name", "shared.ok", "type", "u8"));
    sUs.kbOp("annotate_symbol", Map.of("address", "wram:000101", "name", "shared.diff", "type", "u8"));
    sJp.kbOp("annotate_symbol", Map.of("address", "wram:000111", "name", "shared.diff", "type", "u8"));
    Map<String, Object> dSymKb = diffReg.dispatchLockstep(Map.of(
        "op", "diff", "mode", "symbols", "region_a", "us", "region_b", "jp"));
    assertEquals(1, ((Number) dSymKb.get("matched_count")).intValue(), "KB symbol matched_count=1");
    assertEquals(1, ((Number) dSymKb.get("diff_count")).intValue(), "KB symbol diff_count=1");

    System.out.println("  -> PASS (configure, step, sync_offsets, atomic pairs, screen/wram/rom/symbols diff)");
  }

  @SuppressWarnings("unchecked")
  private static void test32DeadlockSafetyLockFreeAndMcpCliRouting(Path mrDir) throws Exception {
    System.out.println("[Test 32/32] Deadlock Safety, Lock-Free HTTP, MCP/CLI Routing & Single-ROM Compat...");
    byte[] romUs = buildVariantRomBytes("SYLPH HOMEBREW US", 0x01, 0, 0x2842, "HELLO");
    byte[] romJp = buildVariantRomBytes("SYLPH HOMEBREW JP", 0x00, 1, 0x001F, "WORLD");
    AgentSession sUs = createSession(romUs, mrDir.resolve("conc/us.sfc"), mrDir.resolve("conc/kb-us"), "us");
    AgentSession sJp = createSession(romJp, mrDir.resolve("conc/jp.sfc"), mrDir.resolve("conc/kb-jp"), "jp");
    Map<String, AgentSession> map = new LinkedHashMap<>();
    map.put("us", sUs);
    map.put("jp", sJp);
    RegionRegistry reg = new RegionRegistry("us", map);
    reg.dispatchLockstep(Map.of("op", "configure", "enabled", true, "members", List.of("us", "jp")));
    reg.dispatchLockstep(Map.of("op", "step", "frames", 2));
    int concStartUs = sUs.snes().frames;
    int concStartJp = sJp.snes().frames;

    // 1. Concurrent opposite-order step & diff (must not deadlock)
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      CountDownLatch start = new CountDownLatch(1);
      int iters = 30;
      Future<?> f1 = pool.submit(() -> {
        try {
          start.await();
          for (int i = 0; i < iters; i++) {
            reg.dispatchLockstep(Map.of("op", "step", "members", List.of("us", "jp"), "frames", 1));
            reg.dispatchLockstep(Map.of("op", "diff", "mode", "wram", "region_a", "us", "region_b", "jp", "length", 32));
          }
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      });
      Future<?> f2 = pool.submit(() -> {
        try {
          start.await();
          for (int i = 0; i < iters; i++) {
            reg.dispatchLockstep(Map.of("op", "step", "members", List.of("jp", "us"), "frames", 1));
            reg.dispatchLockstep(Map.of("op", "diff", "mode", "wram", "region_a", "jp", "region_b", "us", "length", 32));
          }
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      });
      start.countDown();
      f1.get(15, TimeUnit.SECONDS);
      f2.get(15, TimeUnit.SECONDS);
      assertEquals(concStartUs + iters * 2, sUs.snes().frames, "us ran all 60 concurrent lockstep frames");
      assertEquals(concStartJp + iters * 2, sJp.snes().frames, "jp ran all 60 concurrent lockstep frames");
    } finally {
      pool.shutdownNow();
    }

    // 2. Lock-free HTTP endpoints & independent region execution while us.session monitor is held
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    try (WebServer ws = new WebServer(reg, Map.of(), 0)) {
      ws.start();
      String base = "http://127.0.0.1:" + ws.port();
      CountDownLatch locked = new CountDownLatch(1);
      CountDownLatch release = new CountDownLatch(1);
      Thread holder = new Thread(() -> {
        synchronized (sUs) {
          locked.countDown();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
        }
      }, "test-lock-holder");
      holder.setDaemon(true);
      holder.start();
      assertTrue(locked.await(5, TimeUnit.SECONDS), "holder acquired us lock");
      try {
        HttpRequest.Builder reqB = HttpRequest.newBuilder().timeout(Duration.ofSeconds(2));
        assertEquals(200, http.send(reqB.copy().uri(URI.create(base + "/api/regions")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode(), "GET /api/regions lock-free while us locked");
        assertEquals(200, http.send(reqB.copy().uri(URI.create(base + "/api/lockstep")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode(), "GET /api/lockstep lock-free while us locked");
        assertEquals(200, http.send(reqB.copy().uri(URI.create(base + "/api/status?region=us")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).statusCode(), "GET /api/status lock-free while us locked");
        assertEquals(200, http.send(reqB.copy().uri(URI.create(base + "/api/play/input?region=lockstep"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"p1_mask\":8}")).build(),
            HttpResponse.BodyHandlers.ofString()).statusCode(), "POST /api/play/input lock-free while us locked");
        HttpResponse<String> jpTool = http.send(reqB.copy().uri(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"tool\":\"sylph_step\",\"region\":\"jp\",\"args\":{\"frames\":1}}")).build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, jpTool.statusCode(), "POST /api/tool on jp does not block on us lock");
      } finally {
        release.countDown();
        holder.join(3000);
      }
    }

    // 3. McpServer region routing & memory-space preservation
    sUs.snes().ram[0x0140] = 0x11;
    sJp.snes().ram[0x0140] = 0x22;
    int jpF = sJp.snes().frames;
    int usF = sUs.snes().frames;

    Map<String, Object> mcpList = JsonUtil.parseObject(McpServer.handleJsonRpcLine(
        reg, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}"));
    List<Map<String, Object>> tools =
        (List<Map<String, Object>>) ((Map<String, Object>) mcpList.get("result")).get("tools");
    assertEquals(36, tools.size(), "MCP tools/list exposes all 36 built-in tools");

    McpServer.handleJsonRpcLine(reg,
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_step\",\"region\":\"jp\",\"arguments\":{\"frames\":1}}}");
    assertEquals(jpF + 1, sJp.snes().frames, "MCP params.region routed to jp");
    assertEquals(usF, sUs.snes().frames, "MCP params.region left us untouched");

    McpServer.handleJsonRpcLine(reg,
        "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_step\",\"arguments\":{\"region\":\"jp\",\"frames\":1}}}");
    assertEquals(jpF + 2, sJp.snes().frames, "MCP arguments.region routed to jp and stripped");

    Map<String, Object> mcpReadJp = JsonUtil.parseObject(McpServer.handleJsonRpcLine(reg,
        "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_read\",\"region\":\"jp\","
            + "\"arguments\":{\"region\":\"wram\",\"address\":\"0x0140\",\"length\":1}}}"));
    Map<String, Object> scJp = (Map<String, Object>) ((Map<String, Object>) mcpReadJp.get("result"))
        .get("structuredContent");
    assertEquals(0x22, ((Number) ((List<?>) scJp.get("values")).get(0)).intValue(),
        "MCP params.region=jp + arguments.region=wram reads jp WRAM");

    Map<String, Object> mcpReadDefault = JsonUtil.parseObject(McpServer.handleJsonRpcLine(reg,
        "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_read\","
            + "\"arguments\":{\"region\":\"wram\",\"address\":\"0x0140\",\"length\":1}}}"));
    Map<String, Object> scDef = (Map<String, Object>) ((Map<String, Object>) mcpReadDefault.get("result"))
        .get("structuredContent");
    assertEquals(0x11, ((Number) ((List<?>) scDef.get("values")).get(0)).intValue(),
        "MCP arguments.region=wram without params.region reads primary WRAM");

    Map<String, Object> mcpLs = JsonUtil.parseObject(McpServer.handleJsonRpcLine(reg,
        "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_lockstep\",\"arguments\":{\"op\":\"regions\"}}}"));
    Map<String, Object> scLs = (Map<String, Object>) ((Map<String, Object>) mcpLs.get("result"))
        .get("structuredContent");
    assertEquals(2, ((Number) scLs.get("count")).intValue(), "MCP sylph_lockstep regions count=2");

    // 4. JsonLinesCli region routing & inline sylph_read preservation
    Map<String, Object> cliJp = JsonUtil.parseObject(JsonLinesCli.handleJsonLine(
        reg, "{\"id\":7,\"region\":\"jp\",\"tool\":\"sylph_step\",\"args\":{\"frames\":1}}"));
    assertEquals(7, ((Number) cliJp.get("id")).intValue(), "CLI echoes id");
    assertEquals("jp", cliJp.get("region"), "CLI echoes region");
    assertEquals(jpF + 3, sJp.snes().frames, "CLI routed to jp");

    Map<String, Object> cliRead = JsonUtil.parseObject(JsonLinesCli.handleJsonLine(
        reg, "{\"id\":\"r1\",\"tool\":\"sylph_read\",\"region\":\"wram\",\"address\":\"0x0140\",\"length\":1}"));
    assertEquals(Boolean.TRUE, cliRead.get("ok"), "CLI inline sylph_read region=wram succeeds");
    assertEquals(0x11, ((Number) ((List<?>) ((Map<String, Object>) cliRead.get("result")).get("values")).get(0)).intValue(),
        "CLI inline sylph_read reads primary WRAM");

    Map<String, Object> cliErr = JsonUtil.parseObject(JsonLinesCli.handleJsonLine(
        reg, "{\"id\":\"e1\",\"region\":\"nope\",\"tool\":\"sylph_cpu\",\"args\":{}}"));
    assertEquals(Boolean.FALSE, cliErr.get("ok"), "CLI unknown region returns ok=false");
    assertEquals("e1", cliErr.get("id"), "CLI unknown region echoes id");

    // 5. Single-ROM backwards compatibility
    AgentSession single = createSession(romUs, null, null, "single");
    ViewerTap singleTap = new ViewerTap(10);
    singleTap.onFrameCompleted(single, true);
    try (WebServer sws = new WebServer(singleTap, single, 0)) {
      sws.start();
      String sBase = "http://127.0.0.1:" + sws.port();
      Map<String, Object> singleTool = JsonUtil.parseObject(http.send(
          HttpRequest.newBuilder(URI.create(sBase + "/api/tool"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_cpu\",\"args\":{}}")).build(),
          HttpResponse.BodyHandlers.ofString()).body());
      assertEquals(Boolean.TRUE, singleTool.get("ok"), "single-ROM /api/tool ok");
      assertTrue(!singleTool.containsKey("region"),
          "single-ROM /api/tool omits region when not specified");
      Map<String, Object> singleRegs = JsonUtil.parseObject(http.send(
          HttpRequest.newBuilder(URI.create(sBase + "/api/regions")).GET().build(),
          HttpResponse.BodyHandlers.ofString()).body());
      assertEquals("main", singleRegs.get("primary_region"), "single-ROM primary_region=main");
      assertEquals(1, ((List<?>) singleRegs.get("regions")).size(), "single-ROM 1 region");
    }

    System.out.println("  -> PASS (deadlock-free concurrency, lock-free HTTP, MCP/CLI routing, single-ROM compat)");
  }

  private static HttpResponse<String> authGet(HttpClient http, String url, String token) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token)
            .GET().build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static HttpResponse<String> authPost(
      HttpClient http, String url, String token, String body) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }
}
