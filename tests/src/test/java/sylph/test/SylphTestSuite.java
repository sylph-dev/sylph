package sylph.test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.JsonUtil;
import sylph.agent.McpServer;
import sylph.core.CartHeader;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.DiscoveryPipeline;
import sylph.discovery.Grader;
import sylph.discovery.KnowledgeBase;
import sylph.homebrew.HomebrewRomBuilder;
import sylph.tools.RomProbe;
import sylph.web.ViewerTap;
import sylph.web.WebServer;

/**
 * End-to-End Verification Test Suite (`./sylph test`) covering core emulation,
 * determinism, discovery, agent tools, plugins, exec probes, and Play Mode streaming.
 */
public final class SylphTestSuite {

  private static final int TOTAL_TESTS = 32;
  private static int passedTests = 0;
  private static Path testWorkDir;

  private static Path resolveSylphPath(String p) {
    if (testWorkDir != null) {
      return testWorkDir.resolve(p);
    }
    Path direct = Path.of(p);
    if (direct.isAbsolute() || Files.exists(direct)) {
      return direct;
    }
    String root = System.getProperty("sylph.root");
    if (root != null && !root.isBlank()) {
      return Path.of(root).resolve(p);
    }
    return direct;
  }

  public static void main(String[] args) throws Exception {
    System.out.println("==================================================================");
    System.out.println("  SYLPH " + sylph.core.SylphVersion.current() + " — END-TO-END VERIFICATION SUITE");
    System.out.println("==================================================================\n");

    testWorkDir = Files.createTempDirectory("sylph-test-suite-");
    try {
      test1HomebrewRomBuildAndProbe();
      test2DeterministicBootAndGameplayTimeline();
      test3SaveLoadRewindAndSessionForkDeterminism();
      test4AgentToolsModeTaintAndMcpJsonRpc();
      test5AutonomousDiscoveryAndGrader();
      test6WebViewerHttpSseAndDeterminismGuarantee();
      test7AdvancedAgentAccelerationFeatures();
      test8CommercialScrollPlannerDecompilerAndWorkbench();
      test9StaticPrescanMultiCodecProvenanceAndSimTelemetry();
      test10DteScriptEngineApuProvenanceGridBfsAnd3DLayerSync();
      test11ShadowRomPhysicalMappingAndMirrorFolding();
      test12TurboRenderSkipDeterminism();
      test13PluginsIsolationToolsPanelsAndHotReload();
      test14ExpressionsAndParallelSimV2();
      test15PluginApiValidationJsonAndCliRobustness();
      test16ToolCatalogDocsCompleteness();
      test17StartupViewerDefaultsAndWebServerPortZero();
      test18InstructionLevelExecProbes();
      test19ExHiromAndSaveStateCartridgeCompat();
      test20PpuColorMathBrightnessAndApuClock();
      test21PlayModeStreamCodecAndVersion();
      test22ReversePointerTableFinder();
      test23ModUnitTestingHarness();
      test24EmbedModeReloadRomAndLiveCgramVramPoke();
      passedTests += SylphV030Tests.runAll(testWorkDir);
      passedTests += SylphMultiRegionTests.runAll(testWorkDir);
    } finally {
      try (var s = Files.walk(testWorkDir)) {
        s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        });
      }
    }

    System.out.println("\n==================================================================");
    System.out.println("  ALL " + passedTests + "/" + TOTAL_TESTS + " VERIFICATION SUITES PASSED!");
    System.out.println("==================================================================");
  }

  private static void test1HomebrewRomBuildAndProbe() throws Exception {
    System.out.println("[Test 01/32] Homebrew ROM Builder, SNES Checksum & Vector Probe...");
    Path homebrewDir = resolveSylphPath("homebrew");
    HomebrewRomBuilder.buildToDirectory(homebrewDir);

    Path romPath = homebrewDir.resolve("homebrew-quest.sfc");
    Path answerKeyPath = homebrewDir.resolve("answer-key.toml");
    assertTrue(Files.exists(romPath), "homebrew-quest.sfc exists");
    assertTrue(Files.exists(answerKeyPath), "answer-key.toml exists");

    byte[] romBytes = Files.readAllBytes(romPath);
    assertEquals(32768, romBytes.length, "ROM size is 32 KB");

    CartHeader header = CartHeader.parse(romBytes);
    assertEquals("SYLPH HOMEBREW QUEST", header.name, "Header title");
    assertEquals("LoROM", header.mappingName(), "LoROM mapper");
    assertTrue(header.isChecksumValid(), "SNES internal checksum + complement valid");
    assertEquals(0x8000, header.resetVector, "Reset vector $8000");
    assertEquals(0x8500, header.nmiVectorNative, "NMI vector $8500");

    String probeOutput = RomProbe.probeRom(romPath);
    assertTrue(probeOutput.contains("VALID"), "RomProbe reports VALID checksum");
    assertTrue(probeOutput.contains("XCE"), "RomProbe disassembles Reset vector XCE");
    System.out.println("  -> PASS (32 KB LoROM, checksum 0x"
        + Integer.toHexString(header.checksum).toUpperCase() + " VALID)");
    passedTests++;
  }

  private static void test2DeterministicBootAndGameplayTimeline() throws Exception {
    System.out.println("[Test 02/32] Deterministic Boot, Timeline ('Start^1, Right*16, A^1'), OAM & VRAM...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    AgentSession session = new AgentSession(snes, tracer, null);

    // Boot 2 frames -> Title screen (game_mode == 0, Hero X == 64, Y == 96, sprites hidden at Y=240)
    session.step(2, null, "compact", false);
    assertEquals(0, snes.peek(HomebrewRomBuilder.ADDR_GAME_MODE), "Initial game_mode == 0 (title)");
    assertEquals(64, snes.peek16(HomebrewRomBuilder.ADDR_HERO_X), "Initial hero.x == 64");
    assertEquals(96, snes.peek16(HomebrewRomBuilder.ADDR_HERO_Y), "Initial hero.y == 96");
    assertEquals(0xF0, snes.ppu.getSpriteEntry(0).y(), "Title screen hides OAM[0] at Y=0xF0");

    // Execute timeline: Start^1 (enter field), Right*16 (move Hero from X=64 to X=80), A^1 (talk to NPC)
    session.step(0, "Start^1, Right*16, A^1", "compact", false);
    assertEquals(2, snes.peek(HomebrewRomBuilder.ADDR_GAME_MODE), "game_mode == 2 (dialogue)");
    assertEquals(80, snes.peek16(HomebrewRomBuilder.ADDR_HERO_X), "hero.x == 80 after Right*16");
    assertEquals(80, snes.ppu.getSpriteEntry(0).x(), "Hardware OAM[0].x == 80");
    assertEquals(96, snes.ppu.getSpriteEntry(0).y(), "Hardware OAM[0].y == 96");

    // Verify "HELLO SYLPH" tiles were written into BG1 tilemap at VRAM word $1084
    assertEquals(0x2027, snes.ppu.vram[0x1084], "VRAM $1084 has 'H' (0x27) with attr 0x20");
    assertEquals(0x2024, snes.ppu.vram[0x1085], "VRAM $1085 has 'E' (0x24)");
    assertEquals(0x202B, snes.ppu.vram[0x1086], "VRAM $1086 has 'L' (0x2B)");

    // Press B^1 to close dialogue and return to field mode (game_mode == 1)
    session.step(0, "B^1", "compact", false);
    assertEquals(1, snes.peek(HomebrewRomBuilder.ADDR_GAME_MODE), "B^1 closes dialogue -> game_mode == 1");
    assertEquals(0x0000, snes.ppu.vram[0x1084], "Dialogue tiles cleared in VRAM $1084");
    System.out.println("  -> PASS (Title -> Field -> Dialogue -> Field verified across WRAM, OAM, VRAM)");
    passedTests++;
  }

  private static void test3SaveLoadRewindAndSessionForkDeterminism() throws Exception {
    System.out.println("[Test 03/32] Save/Load/Rewind & Session Fork 100% Bit-Exact Determinism...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    AgentSession session = new AgentSession(snes, tracer, null);

    session.step(2, null, "compact", false);
    session.step(0, "Start^1, Right*4", "compact", false);
    String checkpointHash = snes.stateHashHex();
    int checkpointFrame = snes.frames;

    // Save state to slot 'alpha'
    session.stateOp("save", "alpha", 0, null);

    // Fork into 'branch_dash' and run Right+B*10
    session.stateOp("fork_session", null, 0, "branch_dash");
    session.step(0, "Right+B*10", "compact", false);
    assertEquals(68 + 20, snes.peek16(HomebrewRomBuilder.ADDR_HERO_X), "Dash branch moved +20 px");
    String dashBranchHash = snes.stateHashHex();

    // Rewind 10 frames inside branch_dash -> must match checkpointHash bit-for-bit
    session.stateOp("rewind", null, 10, null);
    assertEquals(checkpointFrame, snes.frames, "Rewind restored exact frame number");
    assertEquals(checkpointHash, snes.stateHashHex(), "Rewind restored bit-exact stateHashHex");

    // Step Right+B*10 again -> must produce identical dashBranchHash
    session.step(0, "Right+B*10", "compact", false);
    assertEquals(dashBranchHash, snes.stateHashHex(), "Replay produced identical dashBranchHash");

    // Switch back to 'main' session -> must match checkpointHash
    session.stateOp("switch_session", null, 0, "main");
    assertEquals(checkpointHash, snes.stateHashHex(), "Switching back to 'main' restored exact state");
    System.out.println("  -> PASS (Bit-exact state hash " + checkpointHash + " across save/load/rewind/fork)");
    passedTests++;
  }

  private static void test4AgentToolsModeTaintAndMcpJsonRpc() throws Exception {
    System.out.println("[Test 04/32] Play vs. Examine Taint Enforcement, run_until, sylph_cmd & MCP JSON-RPC...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    AgentSession session = new AgentSession(snes, tracer, null);

    // Save clean initial state
    session.step(2, null, "compact", false);
    session.stateOp("save", "clean_boot", 0, null);

    // Verify sylph_run_until with condition
    Map<String, Object> runRes = session.runUntil("ram16(0x7E0010) >= 74", 100, "Start^1, Right*20", "compact");
    assertEquals(Boolean.TRUE, runRes.get("matched"), "run_until matched ram16(0x7E0010) >= 74");
    assertEquals(74, snes.peek16(HomebrewRomBuilder.ADDR_HERO_X), "Stopped at exact frame hero.x == 74");

    // Verify sylph_cmd is rejected in 'play' mode
    boolean rejectedInPlay = false;
    try {
      session.cmd("disasm 00:8000 5");
    } catch (IllegalStateException expected) {
      rejectedInPlay = true;
    }
    assertTrue(rejectedInPlay, "sylph_cmd rejected while in 'play' mode");

    // Switch to 'examine' mode, run disasm & write, verify taint blocks switching back to 'play'
    session.setMode("examine");
    Map<String, Object> disRes = session.cmd("disasm 00:8000 4");
    assertTrue(disRes.get("disassembly") instanceof List<?>, "disasm returned lines");

    session.cmd("write u16 0x0010 110");
    assertTrue(session.isTainted(), "Session marked tainted after memory write");

    boolean playBlockedByTaint = false;
    try {
      session.setMode("play");
    } catch (IllegalStateException expected) {
      playBlockedByTaint = true;
    }
    assertTrue(playBlockedByTaint, "Switching to 'play' blocked while tainted");

    // Load untainted state -> clears taint, allows returning to 'play' mode
    session.stateOp("load", "clean_boot", 0, null);
    assertTrue(!session.isTainted(), "Loading untainted state cleared taint flag");
    session.setMode("play");

    // Test MCP JSON-RPC 2.0 server tools/list and tools/call
    String listReply = McpServer.handleJsonRpcLine(
        session, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
    assertTrue(listReply.contains("sylph_step") && listReply.contains("sylph_kb"), "MCP tools/list exposes 9 tools");

    String callReply = McpServer.handleJsonRpcLine(
        session,
        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"sylph_observe\",\"arguments\":{\"detail\":\"full\"}}}");
    assertTrue(callReply.contains("\"structuredContent\""), "MCP tools/call returns structuredContent");

    // Test JSON-Lines CLI
    String cliReply = JsonLinesCli.handleJsonLine(
        session, "{\"tool\":\"sylph_screenshot\",\"args\":{\"scale\":1,\"grid\":true}}");
    assertTrue(cliReply.contains("\"png_base64\""), "JSON-Lines CLI screenshot returns PNG base64");
    System.out.println("  -> PASS (Play/Examine taint guard, run_until, sylph_cmd, CLI & MCP verified)");
    passedTests++;
  }

  private static void test5AutonomousDiscoveryAndGrader() throws Exception {
    System.out.println("[Test 05/32] Autonomous Scientific Discovery Pipeline & Ground-Truth Grader...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);

    Path kbDir = resolveSylphPath("kb/homebrew-quest");
    KnowledgeBase kb = DiscoveryPipeline.runAutomatedDiscovery(snes, tracer, kbDir, "homebrew-quest");

    // Verify KB files written on disk
    assertTrue(Files.exists(kbDir.resolve("game.toml")), "game.toml written");
    assertTrue(Files.exists(kbDir.resolve("state/memory.toml")), "state/memory.toml written");
    assertTrue(Files.exists(kbDir.resolve("state/enums.toml")), "state/enums.toml written");
    assertTrue(Files.exists(kbDir.resolve("text/tables.toml")), "text/tables.toml written");
    assertTrue(Files.exists(kbDir.resolve("experiments.jsonl")), "experiments.jsonl written");

    // Grade against homebrew/answer-key.toml
    Grader.GradeReport report = Grader.gradeAgainstAnswerKey(kb, resolveSylphPath("homebrew/answer-key.toml"));
    System.out.print(report.formatSummary());
    assertEquals(1.0, report.precision(), "100% Precision on confirmed symbols");
    assertEquals(1.0, report.recall(), "100% Recall on testable symbols");
    assertTrue(report.textTableMatched(), "Text table 'main_dialogue' ('HELLO SYLPH') matched");
    assertTrue(report.gameModeEnumMatched(), "Enum 'GameMode' {0=title, 1=field, 2=dialogue} matched");

    // Also verify that observe() with this KB attached decodes "HELLO SYLPH" on screen during dialogue!
    AgentSession session = new AgentSession(snes, tracer, kb);
    Map<String, Object> obs = session.observe("compact");
    @SuppressWarnings("unchecked")
    List<String> textOnScreen = (List<String>) obs.get("text_on_screen");
    assertTrue(textOnScreen.contains("HELLO SYLPH"), "observe() decoded 'HELLO SYLPH' from BG1 VRAM using KB table");
    System.out.println("  -> PASS (100% Precision, 100% Recall, 'HELLO SYLPH' decoded live in observe())");
    passedTests++;
  }

  private static void test6WebViewerHttpSseAndDeterminismGuarantee() throws Exception {
    System.out.println("[Test 06/32] Low-Priority Web Viewer (HTTP/SSE) & Zero-Determinism-Impact Check...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));

    // Run 1: Without ViewerTap attached
    Snes snesNoWeb = new Snes();
    snesNoWeb.loadRom(romBytes);
    AgentSession sessionNoWeb = new AgentSession(snesNoWeb, new DebugTracer(snesNoWeb), null);
    sessionNoWeb.step(2, null, "compact", false);
    sessionNoWeb.step(0, "Start^1, Right*16, A^1, B^1, Down*8", "compact", false);
    String hashWithoutWeb = snesNoWeb.stateHashHex();

    // Run 2: With ViewerTap + WebServer attached on ephemeral port (0)
    Snes snesWithWeb = new Snes();
    snesWithWeb.loadRom(romBytes);
    AgentSession sessionWithWeb = new AgentSession(snesWithWeb, new DebugTracer(snesWithWeb), null);
    ViewerTap tap = new ViewerTap(10);
    sessionWithWeb.setFrameListener(tap::onFrameCompleted);

    try (WebServer web = new WebServer(tap, sessionWithWeb, 0)) {
      web.start();
      sessionWithWeb.step(2, null, "compact", false);
      sessionWithWeb.step(0, "Start^1, Right*16, A^1, B^1, Down*8", "compact", false);
      tap.onFrameCompleted(sessionWithWeb, true);

      String hashWithWeb = snesWithWeb.stateHashHex();
      assertEquals(hashWithoutWeb, hashWithWeb, "Identical stateHashHex with vs. without WebViewer attached");

      HttpClient client = HttpClient.newHttpClient();
      String baseUrl = "http://127.0.0.1:" + web.port();

      // 1. GET /
      HttpResponse<String> indexResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, indexResp.statusCode(), "GET / returns 200");
      assertTrue(indexResp.body().contains("EventSource('/events')"), "GET / serves SSE viewer page");

      // 2. GET /frame.png
      HttpResponse<byte[]> pngResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/frame.png")).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, pngResp.statusCode(), "GET /frame.png returns 200");
      assertTrue(pngResp.body().length > 100 && pngResp.body()[1] == 'P' && pngResp.body()[2] == 'N',
          "GET /frame.png returns valid PNG bytes");

      // 3. GET /api/sessions
      HttpResponse<String> apiResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/api/sessions")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, apiResp.statusCode(), "GET /api/sessions returns 200");
      Map<String, Object> apiMap = JsonUtil.parseObject(apiResp.body());
      assertEquals(28, ((Number) apiMap.get("frame")).intValue(), "/api/sessions reports frame 28");

      // 4. GET /api/inspect (Sprite Layer, VRAM OBJ Sheet, Palettes, ROM Map)
      HttpResponse<String> inspectResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/api/inspect?palette=0")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, inspectResp.statusCode(), "GET /api/inspect returns 200");
      Map<String, Object> inspectMap = JsonUtil.parseObject(inspectResp.body());
      assertTrue(inspectMap.containsKey("sprite_layer_png_b64"), "/api/inspect includes sprite_layer_png_b64");
      assertTrue(inspectMap.containsKey("vram_obj_sheet_png_b64"), "/api/inspect includes vram_obj_sheet_png_b64");
      assertTrue(inspectMap.containsKey("rom_map"), "/api/inspect includes rom_map");
      assertEquals(hashWithoutWeb, snesWithWeb.stateHashHex(), "/api/inspect is strictly side-effect-free");

      // 4b. GET /api/status (lock-free) and a "wait": false tool call while idle
      HttpResponse<String> stResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/api/status")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, stResp.statusCode(), "GET /api/status returns 200");
      assertEquals(Boolean.FALSE, JsonUtil.parseObject(stResp.body()).get("busy"), "/api/status reports idle session");
      HttpResponse<String> nwResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/api/tool"))
              .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_observe\",\"wait\":false,\"timeout_ms\":5000,\"args\":{}}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(Boolean.TRUE, JsonUtil.parseObject(nwResp.body()).get("ok"), "wait:false tool call runs when idle");

      // 5. GET /events?once=1 (single-shot SSE frame verification)
      HttpResponse<String> sseResp = client.send(
          HttpRequest.newBuilder(URI.create(baseUrl + "/events?once=1")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, sseResp.statusCode(), "GET /events?once=1 returns 200");
      assertTrue(sseResp.body().startsWith("event: state\ndata: "), "SSE stream emits 'event: state'");
    }
    System.out.println("  -> PASS (HTTP /, /frame.png, /api/sessions, /events SSE & determinism verified)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test7AdvancedAgentAccelerationFeatures() throws Exception {
    System.out.println("[Test 07/32] DMA Asset Catalog, OAM->WRAM Causal Linker, ASCII Map, Sim, Extrema & Structs...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = DiscoveryPipeline.runAutomatedDiscovery(
        snes, tracer, resolveSylphPath("kb/homebrew-quest"), "homebrew-quest");

    // Reset and step into field gameplay with KB attached
    snes.reset(true);
    AgentSession session = new AgentSession(snes, tracer, kb);
    session.step(2, null, "compact", false);

    // 1. Verify sylph_assets catalogs DMA transfers (including OAM shadow DMA)
    Map<String, Object> assetsRes = JsonLinesCli.dispatchTool(session, "sylph_assets", Map.of());
    assertTrue(((Number) assetsRes.get("total_cataloged")).intValue() >= 1, "sylph_assets cataloged DMA transfers");

    // 2. Step Start^1, Right*12 and verify sub-step extrema & transitions in sylph_step
    Map<String, Object> stepRes = JsonLinesCli.dispatchTool(
        session, "sylph_step", Map.of("script", "Start^1, Right*12"));
    Map<String, Object> extrema = (Map<String, Object>) stepRes.get("extrema");
    assertTrue(extrema != null && extrema.containsKey("hero.x"), "sylph_step reports extrema for hero.x");
    List<Map<String, Object>> transitions = (List<Map<String, Object>>) stepRes.get("transitions");
    assertTrue(transitions != null && !transitions.isEmpty(), "sylph_step reports discrete game_mode transition");

    // 3. Verify OAM-to-WRAM Causal Linker in observe() and sylph_oam
    Map<String, Object> oamRes = JsonLinesCli.dispatchTool(session, "sylph_oam", Map.of());
    List<Map<String, Object>> sprites = (List<Map<String, Object>>) oamRes.get("sprites");
    assertTrue(!sprites.isEmpty(), "sylph_oam returns visible field sprites");
    Map<String, Object> sp0 = sprites.get(0);
    assertEquals("wram:000010", sp0.get("src_x"), "OAM[0].src_x causally linked to wram:000010");
    assertEquals("hero.x", sp0.get("src_x_sym"), "OAM[0].src_x_sym resolved to hero.x");
    assertEquals("wram:000012", sp0.get("src_y"), "OAM[0].src_y causally linked to wram:000012");
    assertEquals("hero.y", sp0.get("src_y_sym"), "OAM[0].src_y_sym resolved to hero.y");

    // 4. Verify sylph_map renders 2D ASCII map with 'P' (hero) and 'N' (npc) overlaid
    Map<String, Object> mapRes = JsonLinesCli.dispatchTool(session, "sylph_map", Map.of("width", 32, "height", 28));
    String ascii = String.valueOf(mapRes.get("ascii"));
    assertTrue(ascii.contains("P") && ascii.contains("N"), "sylph_map overlays 'P' (player) and 'N' (npc)");

    // 5. Verify sylph_sim multi-candidate dry-run branching with until + auto_commit
    Map<String, Object> simRes = JsonLinesCli.dispatchTool(
        session,
        "sylph_sim",
        Map.of(
            "candidates", List.of("Left*8", "Right*4, A^1"),
            "until", "sym('game_mode') == 'dialogue'",
            "auto_commit", true));
    assertEquals(1, simRes.get("committed_index"), "sylph_sim auto-committed candidate 1 (Right*4, A^1)");
    assertEquals(2, snes.peek(HomebrewRomBuilder.ADDR_GAME_MODE), "Live session advanced to dialogue mode");

    // 6. Verify struct[N] table decoding in KB and observe()
    KnowledgeBase memKb = new KnowledgeBase(null, "test", "TEST", "", "", "LoROM");
    session.setKb(memKb);
    snes.poke16(0x0180, 42);
    snes.poke16(0x0182, 84);
    snes.poke16(0x0190, 99);
    snes.poke16(0x0192, 111);
    JsonLinesCli.dispatchTool(
        session,
        "sylph_kb",
        Map.of(
            "op", "propose",
            "address", "wram:000180",
            "name", "test_entities",
            "type", "struct[2x16]",
            "count", 2,
            "stride", 16,
            "fields", Map.of("x", "0:u16", "y", "2:u16"),
            "confirm", true));
    Map<String, Object> obsWithStruct = session.observe("compact");
    Map<String, Object> entities = (Map<String, Object>) obsWithStruct.get("entities");
    assertTrue(entities != null && entities.containsKey("test_entities"), "observe() decoded struct[2x16] table");
    List<Map<String, Object>> rows = (List<Map<String, Object>>) entities.get("test_entities");
    assertEquals(42, rows.get(0).get("x"), "test_entities[0].x == 42");
    assertEquals(99, rows.get(1).get("x"), "test_entities[1].x == 99");
    assertEquals("test_entities[1].y", memKb.describeWramOffset(0x0192), "describeWramOffset resolves struct field");

    // 7. Verify sylph_disasm in Play mode, sylph_state export/import, and sylph_read >4096 & byte VRAM
    Map<String, Object> disRes = JsonLinesCli.dispatchTool(
        session, "sylph_disasm", Map.of("address", "00:8000", "count", 4));
    assertEquals(4, disRes.get("count"), "sylph_disasm works in Play mode");

    Path tmpState = Files.createTempFile("sylph-test-state-", ".bin");
    try {
      String beforeExportHash = snes.stateHashHex();
      JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "export", "path", tmpState.toString()));
      session.step(5, null, "compact", false);
      JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "import", "path", tmpState.toString()));
      assertEquals(beforeExportHash, snes.stateHashHex(), "sylph_state export/import restored bit-exact hash");
    } finally {
      Files.deleteIfExists(tmpState);
    }

    Map<String, Object> bigRead = JsonLinesCli.dispatchTool(
        session, "sylph_read", Map.of("region", "wram", "address", 0, "length", 8192));
    assertEquals(8192, bigRead.get("length"), "sylph_read supports >4096 bytes");

    // 8. Verify sylph_rom_map, sylph_xrefs, and sylph_functions
    session.setKb(kb);
    Map<String, Object> romMapRes = JsonLinesCli.dispatchTool(session, "sylph_rom_map", Map.of());
    Map<String, Object> cov = (Map<String, Object>) romMapRes.get("coverage");
    assertTrue(((Number) cov.get("active_coverage_pct")).doubleValue() > 10.0, "sylph_rom_map reports active ROM coverage");
    List<Map<String, Object>> banks = (List<Map<String, Object>>) romMapRes.get("banks");
    assertTrue(banks != null && !banks.isEmpty(), "sylph_rom_map returns per-bank segments");

    Map<String, Object> xrefRes = JsonLinesCli.dispatchTool(session, "sylph_xrefs", Map.of("symbol", "hero.x"));
    List<Map<String, Object>> writers = (List<Map<String, Object>>) xrefRes.get("writers");
    List<Map<String, Object>> readers = (List<Map<String, Object>>) xrefRes.get("readers");
    assertTrue(writers != null && !writers.isEmpty(), "sylph_xrefs tracks writer PCs for hero.x");
    assertTrue(readers != null && !readers.isEmpty(), "sylph_xrefs tracks reader PCs for hero.x");

    Map<String, Object> funcRes = JsonLinesCli.dispatchTool(session, "sylph_functions", Map.of());
    assertTrue(((Number) funcRes.get("total_discovered_functions")).intValue() >= 1,
        "sylph_functions auto-detects JSR/JSL subroutines");

    System.out.println("  -> PASS (All acceleration upgrades + ROM Map + Xrefs + Call Graph verified end-to-end)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test8CommercialScrollPlannerDecompilerAndWorkbench() throws Exception {
    System.out.println("[Test 08/32] Scroll-Aware Map, Compressed Provenance, Planner, Decompiler, Structs, Extract & Click-to-Inspect...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew/homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = DiscoveryPipeline.runAutomatedDiscovery(
        snes, tracer, resolveSylphPath("kb/homebrew-quest"), "homebrew-quest");

    snes.reset(true);
    AgentSession session = new AgentSession(snes, tracer, kb);
    session.step(2, null, "compact", false);
    session.step(0, "Start^1", "compact", false);

    // 1. Scroll-aware multi-layer sylph_map (bg1, bg2, tile_size=16)
    Map<String, Object> bg1Map = JsonLinesCli.dispatchTool(
        session, "sylph_map", Map.of("layer", "bg1", "width", 16, "height", 14, "tile_size", 16));
    assertEquals("bg1", bg1Map.get("layer"), "sylph_map supports layer=bg1");
    assertEquals(16, bg1Map.get("tile_size"), "sylph_map supports tile_size=16");
    assertTrue(bg1Map.containsKey("scroll_x") && bg1Map.containsKey("scroll_y"),
        "sylph_map reports scroll_x and scroll_y");
    assertTrue(String.valueOf(bg1Map.get("ascii")).contains("P"), "bg1 map overlays 'P' (hero)");

    // 2. Compressed asset provenance (ROM -> WRAM -> VRAM)
    for (int i = 0; i < 16; i++) {
      tracer.wramSourceRomOffset[0x1800 + i] = 0x002400 + i * 2;
    }
    tracer.onDmaTransfer(0, false, false, 0x7E, 0x1800, 0x18, 16, 0x3000, 0, 0);
    Map<String, Object> assetsRes = JsonLinesCli.dispatchTool(session, "sylph_assets", Map.of());
    List<Map<String, Object>> transfers = (List<Map<String, Object>>) assetsRes.get("transfers");
    boolean foundCompressed = false;
    for (Map<String, Object> t : transfers) {
      if (Boolean.TRUE.equals(t.get("compressed"))) {
        foundCompressed = true;
        assertEquals("0x002400", t.get("upstream_rom_offset"), "Compressed DMA resolves upstream ROM start");
      }
    }
    assertTrue(foundCompressed, "sylph_assets detects compressed ROM->WRAM->VRAM asset provenance");

    // 3. Goal-directed Best-First / Beam-Search planner (sylph_plan)
    Map<String, Object> planRes = JsonLinesCli.dispatchTool(
        session,
        "sylph_plan",
        Map.of(
            "target_x", 80,
            "target_y", 96,
            "tolerance", 2,
            "step_frames", 8,
            "max_depth", 6,
            "beam_width", 8,
            "commit", true));
    assertEquals(Boolean.TRUE, planRes.get("reached"), "sylph_plan reached target (80, 96)");
    assertEquals(Boolean.TRUE, planRes.get("committed"), "sylph_plan auto-committed winning path");
    assertTrue(Math.abs(snes.peek16(HomebrewRomBuilder.ADDR_HERO_X) - 80) <= 2,
        "Hero moved to target_x ~80 via planned timeline");

    // 4. Structured 65C816 -> Pseudo-C Decompiler (sylph_decompile)
    Map<String, Object> decRes = JsonLinesCli.dispatchTool(
        session, "sylph_decompile", Map.of("address", "00:8000", "max_instructions", 64));
    String pseudoC = String.valueOf(decRes.get("code"));
    assertTrue(pseudoC.contains("void ") && pseudoC.contains("{"), "sylph_decompile emits structured Pseudo-C function");
    List<String> lines = (List<String>) decRes.get("pseudo_c");
    assertTrue(lines != null && lines.size() > 3, "sylph_decompile returns pseudo_c lines array");

    // 5. Automated Struct / Entity Array Detector (sylph_structs)
    Map<String, Object> structsRes = JsonLinesCli.dispatchTool(session, "sylph_structs", Map.of());
    assertTrue(structsRes.containsKey("arrays"), "sylph_structs returns arrays list");

    // 6. One-Command Asset Exporter (sylph_extract)
    Path tmpExtractDir = Files.createTempDirectory("sylph-extract-test-");
    try {
      Map<String, Object> extRes = JsonLinesCli.dispatchTool(
          session, "sylph_extract", Map.of("output_dir", tmpExtractDir.toString(), "palette", 0));
      List<String> files = (List<String>) extRes.get("files");
      assertTrue(files != null && files.size() >= 6, "sylph_extract exports PNG sheets and JSON metadata");
      assertTrue(Files.exists(tmpExtractDir.resolve("obj_tiles.png")), "obj_tiles.png exported");
      assertTrue(Files.exists(tmpExtractDir.resolve("rom_transfers.json")), "rom_transfers.json exported");
    } finally {
      try (var s = Files.walk(tmpExtractDir)) {
        s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        });
      }
    }

    // 7. Web Workbench Click-to-Inspect (/api/inspect?x=80&y=96) & saved_slots
    session.stateOp("save", "test_checkpoint", 0, null);
    ViewerTap tap = new ViewerTap(10);
    try (WebServer web = new WebServer(tap, session, 0)) {
      web.start();
      HttpClient client = HttpClient.newHttpClient();
      HttpResponse<String> inspectFullResp = client.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/inspect?palette=0"))
              .GET()
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, inspectFullResp.statusCode(), "GET /api/inspect?palette=0 returns 200");
      Map<String, Object> inspectFullMap = JsonUtil.parseObject(inspectFullResp.body());
      assertTrue(inspectFullMap.containsKey("saved_slots"), "/api/inspect includes saved_slots");
      assertTrue(inspectFullMap.containsKey("structs"), "/api/inspect includes structs");

      HttpResponse<String> inspectPtResp = client.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/inspect?x=80&y=96"))
              .GET()
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, inspectPtResp.statusCode(), "GET /api/inspect?x=80&y=96 returns 200");
      Map<String, Object> pt = JsonUtil.parseObject(inspectPtResp.body());
      assertTrue(pt.containsKey("bg_tiles"), "/api/inspect?x=80&y=96 includes bg_tiles");
      List<Map<String, Object>> hitSprites = (List<Map<String, Object>>) pt.get("hit_sprites");
      assertTrue(hitSprites != null && !hitSprites.isEmpty(), "point_inspect at (80, 96) hits Hero sprite OAM[0]");
    }

    // 8. Custom ROM Mapping Labels, Overlap-Safe Trim/Split, Persistence & Container Auto-Scan
    Path tmpRomMapKbDir = Files.createTempDirectory("sylph-rommap-kb-");
    try {
      byte[] customRom = java.util.Arrays.copyOf(romBytes, 0x8000);
      // Populate non-padding unmapped active data at file offsets 0x2000..0x27FF (LoROM $00:A000..$00:A7FF)
      for (int i = 0x2000; i < 0x2800; i++) {
        customRom[i] = (byte) (((i * 37) ^ 0x5A) & 0xFF);
        if (customRom[i] == 0 || customRom[i] == (byte) 0xFF) customRom[i] = 0x42;
      }
      // Embed an 'LV' stage header at 0x2400 ($00:A400) pointing via 24-bit LoROM ptr ($00:A500) to an LZ4 frame at 0x2500
      customRom[0x2400] = 'L';
      customRom[0x2401] = 'V';
      java.util.Arrays.fill(customRom, 0x2402, 0x2412, (byte) 0);
      byte[] stageName = "helipad_3".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      System.arraycopy(stageName, 0, customRom, 0x2402, stageName.length);
      // 24-bit pointer to $00:A500 at +0x14: lo=0x00, hi=0xA5, bank=0x00
      customRom[0x2414] = 0x00;
      customRom[0x2415] = (byte) 0xA5;
      customRom[0x2416] = 0x00;
      // Valid RFC-8878 LZ4 frame at 0x2500 ($00:A500): magic 04 22 4D 18, FLG=0x64 (ver 01, B.Indep=1, C.Checksum=1),
      // BD=0x40, HC=0x73, 1 uncompressed block (len = 0x80000010 -> 16 literal bytes), end mark 00 00 00 00 + 4B xxHash32 (total 35 bytes)
      int lzOff = 0x2500;
      customRom[lzOff] = 0x04;
      customRom[lzOff + 1] = 0x22;
      customRom[lzOff + 2] = 0x4D;
      customRom[lzOff + 3] = 0x18;
      customRom[lzOff + 4] = 0x64;
      customRom[lzOff + 5] = 0x40;
      customRom[lzOff + 6] = 0x73;
      customRom[lzOff + 7] = 0x10;
      customRom[lzOff + 8] = 0x00;
      customRom[lzOff + 9] = 0x00;
      customRom[lzOff + 10] = (byte) 0x80; // uncompressed 16-byte block
      for (int b = 0; b < 16; b++) customRom[lzOff + 11 + b] = (byte) (0x11 + b);
      customRom[lzOff + 27] = 0x00;
      customRom[lzOff + 28] = 0x00;
      customRom[lzOff + 29] = 0x00;
      customRom[lzOff + 30] = 0x00;
      customRom[lzOff + 31] = (byte) 0xDE;
      customRom[lzOff + 32] = (byte) 0xAD;
      customRom[lzOff + 33] = (byte) 0xBE;
      customRom[lzOff + 34] = (byte) 0xEF;

      // Embed a 57-byte 'SP' sprite descriptor at 0x2540 and a 'PA' animated palette pack (2x32B = 76B) at 0x2580
      int spOff = 0x2540;
      customRom[spOff] = 'S';
      customRom[spOff + 1] = 'P';
      customRom[spOff + 10] = 0x00;
      customRom[spOff + 11] = 0x00; // nf = 0
      customRom[spOff + 14] = 0x02;
      customRom[spOff + 15] = 0x04; // 0x0402 (4bpp v2)
      customRom[spOff + 16] = 0x20;
      customRom[spOff + 17] = 0x00; // width = 32px
      customRom[spOff + 18] = 0x20;
      customRom[spOff + 19] = 0x00; // height = 32px
      customRom[spOff + 26] = 0x1C;
      customRom[spOff + 27] = 0x00; // firstRel = 0x001C

      int paOff = 0x2580;
      customRom[paOff] = 'P';
      customRom[paOff + 1] = 'A';
      customRom[paOff + 2] = 0x20;
      customRom[paOff + 3] = 0x00; // 32B per palette
      customRom[paOff + 4] = 0x02;
      customRom[paOff + 5] = 0x00; // 2 palettes
      customRom[paOff + 8] = 0x0C;
      customRom[paOff + 9] = 0x00; // expectedFirstOff = 8 + 2*2 = 12

      // Embed a 128-byte multi-word ASCII dialogue / exception block at 0x2600
      byte[] dlg = ("Alert: one of the prototype hardware cartridges escaped the test lab! "
          + "Unable to allocate color palette slot in active scene!!   ")
          .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      System.arraycopy(dlg, 0, customRom, 0x2600, Math.min(dlg.length, 128));

      Snes customSnes = new Snes();
      customSnes.loadRom(customRom);
      DebugTracer customTracer = new DebugTracer(customSnes);
      KnowledgeBase customKb =
          new KnowledgeBase(tmpRomMapKbDir, "rommap-test", "ROMMAP TEST", "00", "00000000", "LoROM");
      AgentSession customSession = new AgentSession(customSnes, customTracer, customKb);

      // Label $00:A000..$00:A1FF (512B) as "Compressed LV Map Data" and adjacent $00:A200..$00:A2FF (256B) as "Level Data"
      Map<String, Object> ann1 = JsonLinesCli.dispatchTool(
          customSession,
          "sylph_rom_map",
          Map.of(
              "op", "annotate",
              "snes_span", "00:A000..00:A1FF",
              "custom_label", "Compressed LV Map Data",
              "compression", "LZ4",
              "color", "#f0883e",
              "name", "Stage 3 Helipad Compressed Map",
              "description", "LZ4 metatile + collision map"));
      Map<String, Object> ann2 = JsonLinesCli.dispatchTool(
          customSession,
          "sylph_kb",
          Map.of(
              "op", "map_rom",
              "snes_address", "$00:A200",
              "size", 256,
              "kind", "Level Data",
              "name", "Stage 3 Entity Spawns"));
      assertTrue(ann1.containsKey("coverage") && ann2.containsKey("coverage"), "Custom ROM annotation returns updated map");
      Map<String, Object> cCov = (Map<String, Object>) ann2.get("coverage");
      assertEquals(768, ((Number) cCov.get("manual_mapped_bytes")).intValue(), "512 + 256 = 768 manual mapped bytes");
      assertEquals(2, ((Number) cCov.get("manual_regions_count")).intValue(), "Adjacent distinct manual regions stay separate");
      Map<String, Object> byLabel = (Map<String, Object>) cCov.get("by_label_bytes");
      assertEquals(512, ((Number) byLabel.get("Compressed LV Map Data")).intValue(), "by_label_bytes tracks custom display label");
      assertEquals(256, ((Number) byLabel.get("Level Data")).intValue(), "by_label_bytes tracks human-readable kind phrase");

      // Reload KB from disk and verify custom_label, compression, and color round-trip cleanly
      KnowledgeBase reloadedKb =
          new KnowledgeBase(tmpRomMapKbDir, "rommap-test", "ROMMAP TEST", "00", "00000000", "LoROM");
      reloadedKb.loadIfExists();
      KnowledgeBase.RomRegionEntry reloadedEntry = reloadedKb.romRegions().get(0x2000);
      assertTrue(reloadedEntry != null, "Manual ROM region persisted at offset 0x2000 in world/rom_map.toml");
      assertEquals("Compressed LV Map Data", reloadedEntry.customLabel, "custom_label round-trips through TOML");
      assertEquals("LZ4", reloadedEntry.compression, "compression round-trips through TOML");
      assertEquals("#f0883e", reloadedEntry.color, "color round-trips through TOML");
      assertEquals("manual", reloadedEntry.status, "status=manual round-trips through TOML");

      // Remove middle 256 bytes ($00:A080..$00:A17F) and verify overlap-safe splitting into two 128B manual regions + existing 256B = 3 regions
      Map<String, Object> remMid = JsonLinesCli.dispatchTool(
          customSession, "sylph_rom_map", Map.of("op", "remove", "snes_span", "00:A080..00:A17F"));
      Map<String, Object> remCov = (Map<String, Object>) remMid.get("coverage");
      assertEquals(512, ((Number) remCov.get("manual_mapped_bytes")).intValue(), "Middle slice unmap trims 768 -> 512 manual bytes");
      assertEquals(3, ((Number) remCov.get("manual_regions_count")).intValue(), "Middle slice unmap cleanly splits manual region");

      // Auto-scan embedded 'LV' header, LZ4 (+xxHash32), 'SP' sprite pack, 'PA' palette pack & ASCII dialogue text
      Map<String, Object> scanRes = JsonLinesCli.dispatchTool(
          customSession, "sylph_rom_map", Map.of("op", "scan_containers", "apply", true));
      List<Map<String, Object>> containers = (List<Map<String, Object>>) scanRes.get("scanned_containers");
      assertTrue(containers != null && containers.size() >= 5,
          "scan_containers detects LV, LZ4, SP, PA, and SCRIPT_TEXT blocks");
      boolean sawLinkedLz4 = false;
      boolean sawSp = false;
      boolean sawPa = false;
      boolean sawText = false;
      for (Map<String, Object> c : containers) {
        if ("LZ4".equals(c.get("compression"))
            && "Compressed LV Map Data".equals(c.get("custom_label"))
            && Integer.valueOf(35).equals(c.get("size_bytes"))) {
          sawLinkedLz4 = true;
        }
        if ("Sprite Animation Pack (SP)".equals(c.get("custom_label"))) sawSp = true;
        if ("Animated Palette Pack (PA)".equals(c.get("custom_label"))) sawPa = true;
        if ("SCRIPT_TEXT".equals(c.get("kind"))) sawText = true;
      }
      assertTrue(sawLinkedLz4, "scan_containers cross-references LV -> LZ4 and includes 4B xxHash32 trailer (35B)");
      assertTrue(sawSp && sawPa && sawText, "scan_containers detects SP sprite pack, PA palette pack, and SCRIPT_TEXT");
    } finally {
      try (var s = Files.walk(tmpRomMapKbDir)) {
        s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
          try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        });
      }
    }

    System.out.println("  -> PASS (Scroll Map, Compressed Provenance, Planner, Pseudo-C, Structs, Extract & Click-to-Inspect verified)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test9StaticPrescanMultiCodecProvenanceAndSimTelemetry() throws Exception {
    System.out.println("[Test 09/32] Frame-0 Static Pre-Scan, Multi-Codec (LZ77/LC_LZ2/LC_LZ5/Konami/Square/BRR), CPU->VRAM & Sim Telemetry...");
    Path kbDir = resolveSylphPath("kb-test9-prescan");
    Files.createDirectories(kbDir);

    // Build a 64 KB LoROM (2 x 32 KB banks) embedding:
    //  - Bank 0 ($00:8000): Reset vector + split 24-bit pointer table + pointer directory
    //  - 0x10 LZ77 stream @ 0x001000 (256B raw)
    //  - Nintendo LC_LZ2 stream @ 0x001400 (256B raw, pointer-referenced)
    //  - Nintendo LC_LZ5 stream @ 0x001800 (256B raw, cmd 6 negative relative repeat, pointer-referenced)
    //  - Konami LZKN1 stream @ 0x001C00 (256B raw, 16-bit compressed length header + 0xFF terminator)
    //  - Square LZSS stream @ 0x002000 (256B raw, 16-bit ulen + LSB flag ring-buffer backrefs)
    //  - S-DSP 9-byte BRR sample pool @ 0x002800 (6 samples x 6 blocks = 324B)
    byte[] rom = new byte[0x10000];
    // Internal LoROM header @ 0x007FC0
    byte[] title = "SYLPH MULTICODEC TEST".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, rom, 0x7FC0, title.length);
    rom[0x7FD5] = 0x20; // LoROM
    rom[0x7FD7] = 0x06; // 64 KB
    // Reset vector -> $8000, NMI -> $8040
    rom[0x7FFC] = 0x00; rom[0x7FFD] = (byte) 0x80;
    rom[0x7FEA] = 0x40; rom[0x7FEB] = (byte) 0x80;

    // $00:8000 (offset 0x000000): SEI; CLC; XCE; LDA $8200,Y; STA $10; LDA $8203,Y; STA $11; LDA $8206,Y; STA $12; JSR $8060; JMP $8000
    int[] bootCode = {
      0x78, 0x18, 0xFB,
      0xB9, 0x00, 0x82, 0x85, 0x10,
      0xB9, 0x03, 0x82, 0x85, 0x11,
      0xB9, 0x06, 0x82, 0x85, 0x12,
      0x20, 0x60, 0x80,
      0x4C, 0x00, 0x80
    };
    for (int i = 0; i < bootCode.length; i++) rom[i] = (byte) bootCode[i];
    rom[0x0040] = 0x40; // RTI at NMI $8040
    // $00:8060 APU uploader fingerprint: LDA #$AA; STA $2140; RTS
    int[] apuStub = {0xA9, 0xAA, 0x8D, 0x40, 0x21, 0x60};
    for (int i = 0; i < apuStub.length; i++) rom[0x0060 + i] = (byte) apuStub[i];

    // Split 24-bit pointer table at $00:8200 (offset 0x000200, 3 entries -> $00:9000, $00:9400, $00:9800)
    rom[0x0200] = 0x00; rom[0x0201] = 0x00; rom[0x0202] = 0x00; // lo[3]
    rom[0x0203] = (byte) 0x90; rom[0x0204] = (byte) 0x94; rom[0x0205] = (byte) 0x98; // hi[3]
    rom[0x0206] = (byte) 0x80; rom[0x0207] = (byte) 0x80; rom[0x0208] = (byte) 0x80; // bank[3]

    // Interleaved 24-bit pointer directory @ 0x000220 pointing to LC_LZ2 (0x1400->$80:9400), LC_LZ5 (0x1800->$80:9800), Square LZSS (0x2000->$80:A000)
    int[][] ptrs = {{0x00, 0x94, 0x80}, {0x00, 0x98, 0x80}, {0x00, 0xA0, 0x80}};
    for (int i = 0; i < ptrs.length; i++) {
      rom[0x0220 + i * 3] = (byte) ptrs[i][0];
      rom[0x0220 + i * 3 + 1] = (byte) ptrs[i][1];
      rom[0x0220 + i * 3 + 2] = (byte) ptrs[i][2];
    }

    // 1) Valid 0x10 LZ77 stream @ 0x001000 (ulen = 256): 8 literal seed bytes + 16 x 15-byte backrefs + 8 literals = 256B!
    int p = 0x1000;
    rom[p++] = 0x10; rom[p++] = 0x00; rom[p++] = 0x01; rom[p++] = 0x00; // ulen = 256
    rom[p++] = 0x00; // 8 literals (out = 8)
    for (int i = 0; i < 8; i++) rom[p++] = (byte) (0x11 + i);
    rom[p++] = (byte) 0xFF; // 8 backrefs of len=16 (0xD0 | 0x00, 0x07 -> disp=8, len=16 -> +128 -> out=136)
    for (int i = 0; i < 8; i++) { rom[p++] = (byte) 0xD0; rom[p++] = 0x07; }
    rom[p++] = (byte) 0xFE; // 7 backrefs of len=16 (+112 -> out=248) + 1 literal (out=249)
    for (int i = 0; i < 7; i++) { rom[p++] = (byte) 0xD0; rom[p++] = 0x07; }
    rom[p++] = 0x55;
    rom[p++] = 0x00; // 7 trailing literals -> out = 256 exact!
    for (int i = 0; i < 7; i++) rom[p++] = (byte) (0x20 + i);

    // 2) Valid Nintendo LC_LZ2 stream @ 0x001400 (256B raw: Direct 32B, ByteFill 32B, WordFill 32B, Repeat BE16 64B, Repeat BE16 64B, IncFill 32B, 0xFF)
    p = 0x1400;
    rom[p++] = 0x1F; // cmd 0 Direct Copy, len=32 (out=32)
    for (int i = 0; i < 32; i++) rom[p++] = (byte) (i * 3 + 1);
    rom[p++] = 0x3F; rom[p++] = 0x42; // cmd 1 Byte Fill, len=32 (out=64)
    rom[p++] = 0x5F; rom[p++] = 0x12; rom[p++] = 0x34; // cmd 2 Word Fill, len=32 (out=96)
    rom[p++] = (byte) 0x9F; rom[p++] = 0x00; rom[p++] = 0x00; // cmd 4 Repeat BE16 src=0x0000, len=32 (out=128)
    rom[p++] = (byte) 0x9F; rom[p++] = 0x00; rom[p++] = 0x20; // cmd 4 Repeat BE16 src=0x0020, len=32 (out=160)
    rom[p++] = (byte) 0x9F; rom[p++] = 0x00; rom[p++] = 0x40; // cmd 4 Repeat BE16 src=0x0040, len=32 (out=192)
    rom[p++] = (byte) 0x7F; rom[p++] = 0x01; // cmd 3 Inc Fill, len=32 (out=224)
    rom[p++] = (byte) 0x9F; rom[p++] = 0x00; rom[p++] = 0x10; // cmd 4 Repeat BE16 src=0x0010, len=32 (out=256)
    rom[p++] = (byte) 0xFF;

    // 3) Valid Nintendo LC_LZ5 stream @ 0x001800 using cmd 6 (1-byte negative relative offset!)
    p = 0x1800;
    rom[p++] = 0x1F; // cmd 0 Direct Copy, len=32 (out=32)
    for (int i = 0; i < 32; i++) rom[p++] = (byte) (0xA0 + i);
    rom[p++] = 0x3F; rom[p++] = 0x77; // cmd 1 Byte Fill, len=32 (out=64)
    rom[p++] = (byte) 0xDF; rom[p++] = 0x20; // cmd 6 Negative Repeat rel=32, len=32 (out=96)
    rom[p++] = (byte) 0xDF; rom[p++] = 0x40; // cmd 6 Negative Repeat rel=64, len=32 (out=128)
    rom[p++] = (byte) 0xDF; rom[p++] = 0x20; // cmd 6 Negative Repeat rel=32, len=32 (out=160)
    rom[p++] = (byte) 0xBF; rom[p++] = 0x00; rom[p++] = 0x00; // cmd 5 XOR Repeat LE16 src=0, len=32 (out=192)
    rom[p++] = (byte) 0xDF; rom[p++] = 0x40; // cmd 6 Negative Repeat rel=64, len=32 (out=224)
    rom[p++] = (byte) 0xDF; rom[p++] = 0x20; // cmd 6 Negative Repeat rel=32, len=32 (out=256)
    rom[p++] = (byte) 0xFF;

    // 4) Valid Konami LZKN1 stream @ 0x001C00 (u16 header = compLen >= 48B, hybrid RLE + LZ + 0xFF at exact compLen)
    p = 0x1C02;
    rom[p++] = (byte) 0x9E; // literal run of 30 bytes (out=30)
    for (int i = 0; i < 30; i++) rom[p++] = (byte) (i + 5);
    rom[p++] = (byte) 0x90; // literal run of 16 bytes (out=46)
    for (int i = 0; i < 16; i++) rom[p++] = (byte) (0x30 + i);
    rom[p++] = (byte) 0xDE; // zero-fill 32 bytes (out=78)
    rom[p++] = (byte) 0xFD; rom[p++] = 0x33; // byte-fill 31 bytes (out=109)
    rom[p++] = 0x7C; rom[p++] = 0x10; // LZ backref len=33, disp=16 (out=142)
    rom[p++] = 0x7C; rom[p++] = 0x20; // LZ backref len=33, disp=32 (out=175)
    rom[p++] = 0x7C; rom[p++] = 0x20; // LZ backref len=33, disp=32 (out=208)
    rom[p++] = 0x7C; rom[p++] = 0x20; // LZ backref len=33, disp=32 (out=241)
    rom[p++] = (byte) 0xCD; // zero-fill 15 bytes (out=256 exact!)
    rom[p++] = (byte) 0xFF;
    int konamiLen = p - 0x1C00;
    rom[0x1C00] = (byte) (konamiLen & 0xFF);
    rom[0x1C01] = (byte) ((konamiLen >>> 8) & 0x7F);

    // 5) Valid Square 2KB-Window LZSS stream @ 0x002000 (u16 ulen = 512, compLen >= 64B, LSB flags: 1=lit, 0=backref)
    p = 0x2000;
    rom[p++] = 0x00; rom[p++] = 0x02; // ulen = 512
    for (int blk = 0; blk < 6; blk++) { // 6 * 8 = 48 seed literals (54 bytes compressed, out = 48)
      rom[p++] = (byte) 0xFF;
      for (int i = 0; i < 8; i++) rom[p++] = (byte) (0x21 + blk * 8 + i);
    }
    // 14 backrefs of len=32 (14 * 32 = 448 -> out = 496) + 2 backrefs of len=8 (2 * 8 = 16 -> out = 512 exact!)
    rom[p++] = 0x00;
    for (int i = 0; i < 8; i++) {
      rom[p++] = (byte) 0xDE;
      rom[p++] = (byte) (0xE0 | 29); // winOff = 0x7DE, len = 29 + 3 = 32
    }
    rom[p++] = 0x00;
    for (int i = 0; i < 6; i++) {
      rom[p++] = (byte) 0xDE;
      rom[p++] = (byte) (0xE0 | 29); // len = 32
    }
    for (int i = 0; i < 2; i++) {
      rom[p++] = (byte) 0xDE;
      rom[p++] = (byte) (0xE0 | 5); // len = 5 + 3 = 8 -> 496 + 16 = 512 exact!
    }

    // 6) Valid S-DSP 9-byte BRR sample pool @ 0x002800 (6 samples x 6 blocks = 324B)
    p = 0x2800;
    for (int sIdx = 0; sIdx < 6; sIdx++) {
      for (int blk = 0; blk < 6; blk++) {
        boolean isEnd = (blk == 5);
        int hdr = (6 << 4) | (blk == 0 ? 0 : 0x04) | (isEnd ? 0x01 : 0x00);
        rom[p++] = (byte) hdr;
        for (int b = 0; b < 8; b++) {
          rom[p++] = (byte) (0x23 + ((sIdx + blk + b) * 17) % 180);
        }
      }
    }

    Snes snes = new Snes();
    snes.loadRom(rom);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = new KnowledgeBase(kbDir, "multicodec", "SYLPH MULTICODEC TEST", "sha", "crc", "LoROM");
    AgentSession session = new AgentSession(snes, tracer, kb);

    // Execute Frame-0 sylph_prescan BEFORE running a single frame!
    Map<String, Object> preRes = JsonLinesCli.dispatchTool(
        session, "sylph_prescan", Map.of("apply", true));
    assertTrue(Boolean.TRUE.equals(preRes.get("applied")), "sylph_prescan applies findings by default");
    Map<String, Object> psSummary = (Map<String, Object>) preRes.get("prescan_summary");
    Map<String, Object> codecCounts = (Map<String, Object>) psSummary.get("codec_counts");
    assertTrue(codecCounts.containsKey("LZ77"), "Pre-scan detects 0x10 LZ77 stream");
    assertTrue(codecCounts.containsKey("LC_LZ2"), "Pre-scan detects Nintendo LC_LZ2 stream");
    assertTrue(codecCounts.containsKey("LC_LZ5"), "Pre-scan detects Nintendo LC_LZ5 stream: " + codecCounts);
    assertTrue(codecCounts.containsKey("KONAMI_LZ"), "Pre-scan detects Konami LZKN1 stream");
    assertTrue(codecCounts.containsKey("SQUARE_LZSS"), "Pre-scan detects Square 2KB LZSS stream");
    assertTrue(codecCounts.containsKey("BRR"), "Pre-scan detects S-DSP 9-byte BRR sample bank");
    assertEquals(1, ((Number) psSummary.get("split_pointer_tables_found")).intValue(),
        "Pre-scan detects split 24-bit pointer table (lo/hi/bank)");
    assertTrue(!kb.routines().isEmpty(), "Pre-scan proposes fingerprinted hardware routines at Frame 0");

    // Step 4 frames, save ROM map (persisting world/cdl.bin), and verify reload into a fresh session
    session.step(4, null, "compact", false, 0);
    session.romMap(Map.of("op", "save"));
    assertTrue(Files.exists(kbDir.resolve("world/cdl.bin")), "world/cdl.bin persisted on save");

    Snes snesReload = new Snes();
    snesReload.loadRom(rom);
    DebugTracer tracerReload = new DebugTracer(snesReload);
    KnowledgeBase kbReload = new KnowledgeBase(kbDir, "multicodec", "SYLPH MULTICODEC TEST", "sha", "crc", "LoROM");
    kbReload.loadIfExists();
    AgentSession reloadedSession = new AgentSession(snesReload, tracerReload, kbReload);
    assertTrue(tracerReload.getCoverageStats().execBytes() > 0,
        "Fresh AgentSession automatically reloads persisted world/cdl.bin execution coverage");

    // Verify sylph_step(until=...) with bare KB symbol shorthand + sylph_sim symbol_min/symbol_max/events
    Path hbDir = resolveSylphPath("homebrew");
    byte[] hbRom = Files.readAllBytes(hbDir.resolve("homebrew-quest.sfc"));
    Snes hbSnes = new Snes();
    hbSnes.loadRom(hbRom);
    DebugTracer hbTracer = new DebugTracer(hbSnes);
    KnowledgeBase hbKb = new KnowledgeBase(kbDir.resolve("hb"), "hb", "HB", "s", "c", "LoROM");
    hbKb.proposeSymbol("wram:000010", "hero.x", "u16", "coord_x", "Hero X", 0.9);
    hbKb.proposeSymbol("wram:000012", "hero.y", "u16", "coord_y", "Hypothesis Hero Y", 0.7);
    AgentSession hbSession = new AgentSession(hbSnes, hbTracer, hbKb);
    hbSession.step(0, "-*2, Start^1, -*2", "compact", false, 0);
    int startX = hbSnes.peek16(0x7E0010);

    Map<String, Object> stepUntilRes = JsonLinesCli.dispatchTool(
        hbSession, "sylph_step", Map.of("timeline", "Right*60", "until", "hero.x >= " + (startX + 4)));
    assertTrue(Boolean.TRUE.equals(stepUntilRes.get("until_matched")),
        "sylph_step stops early on bare KB symbol condition ('hero.x >= N')");
    assertTrue(((Number) stepUntilRes.get("frames_run")).intValue() < 60,
        "sylph_step(until=...) halts immediately when condition fires (< 60 frames)");

    Map<String, Object> simRes = JsonLinesCli.dispatchTool(
        hbSession, "sylph_sim", Map.of("branches", List.of("Right*20", "Left*20")));
    List<Map<String, Object>> simCands = (List<Map<String, Object>>) simRes.get("candidates");
    assertTrue(simCands.get(0).containsKey("symbol_min") && simCands.get(0).containsKey("symbol_max"),
        "sylph_sim accepts 'branches' alias and returns per-candidate symbol_min and symbol_max");

    // Verify self-documenting MCP schemas, sylph_help, CLI help, and forgiving KB aliases
    List<Map<String, Object>> mcpDefs = McpServer.toolDefinitions();
    int catalogSize = sylph.agent.ToolCatalog.allTools().size();
    assertTrue(catalogSize >= 32, "ToolCatalog documents all built-in tools (incl. sylph_perf)");
    assertTrue(mcpDefs.size() >= catalogSize, "McpServer exposes every self-documented Sylph tool");
    Map<String, Object> romMapSchema = (Map<String, Object>) mcpDefs.stream()
        .filter(d -> "sylph_rom_map".equals(d.get("name")))
        .findFirst()
        .orElseThrow()
        .get("inputSchema");
    assertTrue(((Map<?, ?>) romMapSchema.get("properties")).containsKey("snes_span"),
        "MCP inputSchema for sylph_rom_map exposes full parameter properties");

    Map<String, Object> helpOverview = JsonLinesCli.dispatchTool(hbSession, "sylph_help", Map.of());
    assertEquals(catalogSize, ((List<?>) helpOverview.get("tools")).size(), "sylph_help lists every built-in tool");
    Map<String, Object> helpTool = JsonLinesCli.dispatchTool(
        hbSession, "sylph_help", Map.of("tool", "sylph_kb"));
    assertEquals(Boolean.TRUE, helpTool.get("found"), "sylph_help(tool='sylph_kb') returns schema");
    Map<String, Object> helpTopic = JsonLinesCli.dispatchTool(
        hbSession, "sylph_help", Map.of("topic", "quickstart"));
    assertTrue(String.valueOf(helpTopic.get("guide")).contains("sylph_prescan"),
        "sylph_help(topic='quickstart') returns workflow guide");
    assertTrue(sylph.agent.ToolCatalog.formatCliHelp("sylph_sim").contains("first_damage_frame"),
        "CLI './sylph help sylph_sim' documents return keys");

    Map<String, Object> kbAliasSym = JsonLinesCli.dispatchTool(
        hbSession,
        "sylph_kb",
        Map.of("op", "add_memory", "addr", "0x7E0048", "name", "boss.hp", "note", "Boss HP"));
    assertEquals("wram:000048", kbAliasSym.get("address"),
        "sylph_kb 'add_memory' + 'addr' + '0x7E0048' normalizes to wram:000048");
    assertEquals("confirmed", kbAliasSym.get("status"), "add_memory auto-confirms symbol");

    Map<String, Object> kbAliasEnum = JsonLinesCli.dispatchTool(
        hbSession,
        "sylph_kb",
        Map.of("op", "add_enum", "name", "GameMode", "values", Map.of("0", "title", "1", "play")));
    assertEquals(2, kbAliasEnum.get("entries_count"), "sylph_kb 'add_enum' saves enum entries");

    System.out.println("  -> PASS (Frame-0 Pre-Scan, 6 SNES Codecs + BRR, Self-Documented Tool Schemas & KB Aliases verified)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test10DteScriptEngineApuProvenanceGridBfsAnd3DLayerSync() throws Exception {
    System.out.println("[Test 10/32] Recursive DTE Text Engine, APU Stream Provenance, Prescan Hints, Grid BFS, Unified Addresses & 3D Stack Sync...");
    Path kbDir = resolveSylphPath("kb-test10-upgrades");
    Files.createDirectories(kbDir);

    // Construct a 64 KB LoROM testing:
    //  - Embedded GIF89a header at 0x000100 ($00:8100)
    //  - Bank 1 ($01:8000, offset 0x008000): Cross-bank JSL target + embedded 12-bit DTE dictionary & string pool
    //  - APU streaming loop reading 32 bytes from $01:9000 (offset 0x009000) -> $2141
    byte[] rom = new byte[0x10000];
    byte[] title = "SYLPH UPGRADE SUITE ".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, rom, 0x7FC0, title.length);
    rom[0x7FD5] = 0x20; // LoROM
    rom[0x7FD7] = 0x06; // 64 KB
    rom[0x7FFC] = 0x00; rom[0x7FFD] = (byte) 0x80; // RESET -> $8000
    rom[0x7FEA] = 0x40; rom[0x7FEB] = (byte) 0x80; // NMI -> $8040

    // $00:8000: SEI; CLC; XCE; SEP #$30; JSL $818000; JMP $800A (idle loop)
    int[] boot = {0x78, 0x18, 0xFB, 0xE2, 0x30, 0x22, 0x00, (byte) 0x80, (byte) 0x81, 0x4C, 0x09, (byte) 0x80};
    for (int i = 0; i < boot.length; i++) rom[i] = (byte) boot[i];
    rom[0x0040] = 0x40; // RTI

    // Embedded minimal valid GIF89a 2x2 image at 0x000100 ($00:8100): header(6) + LSD(7, no GCT) + ImageDesc(10) + LZW(4) + Trailer(0x3B) = 28B
    byte[] gif = {
      'G', 'I', 'F', '8', '9', 'a',
      0x02, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00,
      0x2C, 0x00, 0x00, 0x00, 0x00, 0x02, 0x00, 0x02, 0x00, 0x00,
      0x02, 0x02, 0x4C, 0x01, 0x00, 0x3B
    };
    System.arraycopy(gif, 0, rom, 0x0100, gif.length);

    // Bank $01 ($81:8000, offset 0x008000): LDX #$00; loop: LDA $819000,X; STA $2141; INX; CPX #$24; BNE loop; RTL
    int[] bank1Code = {
      0xA2, 0x00,
      0xBF, 0x00, (byte) 0x90, (byte) 0x81,
      0x8D, 0x41, 0x21,
      0xE8,
      0xE0, 0x24,
      0xD0, (byte) 0xF4,
      0x6B
    };
    for (int i = 0; i < bank1Code.length; i++) rom[0x8000 + i] = (byte) bank1Code[i];
    for (int i = 0; i < 0x24; i++) rom[0x9000 + i] = (byte) (0x31 + i); // APU stream payload at $01:9000 (0x009000..0x009023)

    // Populate 12-bit Recursive DTE Dictionary & Bilingual String Pool in Bank $01:
    //  - Dict pool @ 0x00A000 ($81:A000): [0]="Moon ", [1]="Prism", [2]={(byte)0x08, 0x00, (byte)0x08, 0x01} -> "Moon Prism" (recursive!)
    byte[] d0 = "Moon ".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    byte[] d1 = "Prism".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    byte[] d2 = {0x08, 0x00, 0x08, 0x01};
    System.arraycopy(d0, 0, rom, 0xA000, d0.length);
    System.arraycopy(d1, 0, rom, 0xA005, d1.length);
    System.arraycopy(d2, 0, rom, 0xA00A, d2.length);
    //  - Dict offset table @ 0x00A100 ($81:A100): [0]=0, [1]=5, [2]=10, [3]=14
    int[] dictOffs = {0, 5, 10, 14};
    for (int i = 0; i < dictOffs.length; i++) {
      rom[0xA100 + i * 2] = (byte) (dictOffs[i] & 0xFF);
      rom[0xA100 + i * 2 + 1] = 0;
    }
    //  - String pool @ 0x00A200 ($81:A200):
    //      str[0] (EN): "Buy " + dict[2] ("Moon Prism") + "!" -> "Buy Moon Prism!"
    //      str[1] (DE): "Mondprisma kaufen!"
    byte[] s0 = {'B', 'u', 'y', ' ', 0x08, 0x02, '!', 0x00};
    byte[] s1 = "Mondprisma kaufen!\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(s0, 0, rom, 0xA200, s0.length);
    System.arraycopy(s1, 0, rom, 0xA200 + s0.length, s1.length);
    //  - String offset table @ 0x00A300 ($81:A300): [0]=0, [1]=8, [2]=8+19
    int[] strOffs = {0, s0.length, s0.length + s1.length};
    for (int i = 0; i < strOffs.length; i++) {
      rom[0xA300 + i * 2] = (byte) (strOffs[i] & 0xFF);
      rom[0xA300 + i * 2 + 1] = 0;
    }
    //  - Bilingual ID table @ 0x00A400 ($81:A400, stride 4: +0=EN phys idx, +2=DE phys idx): id 0 -> (0, 1)
    rom[0xA400] = 0; rom[0xA401] = 0;
    rom[0xA402] = 1; rom[0xA403] = 0;

    Snes snes = new Snes();
    snes.loadRom(rom);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = new KnowledgeBase(kbDir, "upg", "SYLPH UPGRADE SUITE", "sha", "crc", "LoROM");
    AgentSession session = new AgentSession(snes, tracer, kb);

    // 1. Frame-0 prescan detects GIF89a & does NOT stamp Bank $01 as a single 32 KB manual blob
    Map<String, Object> pre = JsonLinesCli.dispatchTool(session, "sylph_prescan", Map.of("apply", true));
    Map<String, Object> ps = (Map<String, Object>) pre.get("prescan_summary");
    Map<String, Object> cCounts = (Map<String, Object>) ps.get("codec_counts");
    assertTrue(cCounts.containsKey("GIF"), "Frame-0 prescan detects embedded GIF89a container");

    // Step 2 frames so Bank $01 JSL executes and streams $01:9000..$01:9023 to $2141 (APU)
    session.step(2, null, "compact", false);
    Map<String, Object> rm = JsonLinesCli.dispatchTool(session, "sylph_rom_map", Map.of("op", "get"));
    List<Map<String, Object>> banks = (List<Map<String, Object>>) rm.get("banks");
    assertTrue(banks.get(0).get("mapped_pct") != null && banks.get(1).get("mapped_pct") != null,
        "Per-bank mapped_pct is populated (non-null) across all banks");
    List<Map<String, Object>> b1Segs = (List<Map<String, Object>>) banks.get(1).get("segments");
    boolean sawApuSegInBank1 = b1Segs.stream().anyMatch(s -> "AUDIO_SPC".equals(s.get("kind")));
    assertTrue(sawApuSegInBank1,
        "APU $2140..$2143 stream provenance carves AUDIO_SPC inside Bank $01 without whole-bank prescan masking");

    // 2. Unified SnesAddress parsing & fail-fast validation + hex/base64 bulk read
    Map<String, Object> disColon = JsonLinesCli.dispatchTool(
        session, "sylph_disasm", Map.of("address", "rom:80:8000", "count", 3));
    assertEquals(3, disColon.get("count"), "sylph_disasm accepts 'rom:80:8000' colon format");
    assertTrue(disColon.get("lines") instanceof List<?>, "sylph_disasm returns 'lines' alias alongside 'disassembly'");

    boolean rejectedBadDisasm = false;
    try {
      session.disassemble("rom:ZZ:9999", 4, null, null);
    } catch (IllegalArgumentException expected) {
      rejectedBadDisasm = true;
    }
    assertTrue(rejectedBadDisasm, "sylph_disasm fails fast on malformed hex address");

    snes.poke16(0x7F1680, 0xBEEF);
    Map<String, Object> hexRead = JsonLinesCli.dispatchTool(
        session, "sylph_read", Map.of("region", "wram", "address", "$7F:1680", "length", 2, "format", "hex"));
    assertEquals("efbe", hexRead.get("data"), "sylph_read accepts '$7F:1680' and returns compact hex string");
    Map<String, Object> b64Read = JsonLinesCli.dispatchTool(
        session, "sylph_read", Map.of("region", "wram", "address", "0x7F1680", "length", 2, "format", "base64"));
    assertEquals("774=", b64Read.get("data"), "sylph_read supports compact base64 bulk encoding");

    // 3. Recursive 12-bit DTE Script Engine (sylph_text configure + search EN & DE)
    JsonLinesCli.dispatchTool(
        session,
        "sylph_text",
        Map.ofEntries(
            Map.entry("op", "configure"),
            Map.entry("string_pool_offset", "$81:A200"),
            Map.entry("string_offset_table", "$81:A300"),
            Map.entry("string_count", 1),
            Map.entry("id_table_offset", "$81:A400"),
            Map.entry("id_stride", 4),
            Map.entry("lang_offset", 0),
            Map.entry("dict_pool_offset", "$81:A000"),
            Map.entry("dict_offset_table", "$81:A100"),
            Map.entry("dte_prefix_min", 8),
            Map.entry("dte_prefix_max", 15)));
    Map<String, Object> decEn = JsonLinesCli.dispatchTool(
        session, "sylph_text", Map.of("op", "search", "query", "Moon Prism"));
    List<Map<String, Object>> enHits = (List<Map<String, Object>>) decEn.get("strings");
    assertEquals(1, enHits.size(), "sylph_text searches recursive 12-bit DTE strings");
    assertEquals("Buy Moon Prism!", enHits.get(0).get("text"), "Recursive 12-bit DTE expands nested tokens");

    Map<String, Object> decDe = JsonLinesCli.dispatchTool(
        session, "sylph_text", Map.of("op", "decode", "id", 0, "lang_offset", 2));
    assertEquals("Mondprisma kaufen!", decDe.get("text"), "sylph_text switches bilingual indirection via lang_offset");

    // 4. sylph_step repeat + until AND parenthesized timeline group "(Right*2, -*1)*10"
    assertEquals(30, sylph.agent.TimelineParser.parse("(Right*2, -*1)*10").size(),
        "TimelineParser expands parenthesized repeat groups '(Right*2, -*1)*10' -> 30 frames");

    // 5. 128x128 u16 metatile grid + indirect $7E:BFFC collision table + 2x2 diagonal corner-safe BFS router
    snes.poke(0x7EBFFC + 1, 0x00); // tile 1 = walkable
    snes.poke(0x7EBFFC + 2, 0x01); // tile 2 = solid wall
    for (int ty = 0; ty < 10; ty++) {
      for (int tx = 0; tx < 10; tx++) {
        snes.poke16(0x7E2000 + ty * 256 + tx * 2, 1);
      }
    }
    // Place a vertical wall at x=4, rows 0..3 so route from (2,2) to (6,2) detours cleanly around row 4
    for (int ty = 0; ty < 4; ty++) {
      snes.poke16(0x7E2000 + ty * 256 + 4 * 2, 2);
    }
    Map<String, Object> bfsRes = JsonLinesCli.dispatchTool(
        session,
        "sylph_map",
        Map.ofEntries(
            Map.entry("source", "wram"),
            Map.entry("address", "$7E:2000"),
            Map.entry("width", 128),
            Map.entry("height", 16),
            Map.entry("stride", 256),
            Map.entry("entry_bytes", 2),
            Map.entry("tile_mask", 0x0FFF),
            Map.entry("collision_table", "$7E:BFFC"),
            Map.entry("start_tile", List.of(2, 2)),
            Map.entry("goal_tile", List.of(6, 2)),
            Map.entry("allow_diagonal", true),
            Map.entry("include_ascii", false)));
    assertEquals(Boolean.TRUE, bfsRes.get("path_found"), "sylph_map computes 128-wide u16 metatile BFS path");
    assertTrue(String.valueOf(bfsRes.get("timeline")).length() > 4, "sylph_map emits coalesced controller timeline");

    // 6. 3D Layer Stack: Mode 7 affine BG1 rendering, BG3 layer PNG, combined P0+P1 sprites, ?fast=1 & SSE publishSeq
    snes.ppu.forcedBlank = false;
    snes.ppu.mode = 7;
    snes.ppu.layer[0].mainScreenEnabled = true;
    snes.ppu.layer[4].mainScreenEnabled = true;
    snes.ppu.m7matrix[0] = 0x0100; // identity scale X
    snes.ppu.m7matrix[3] = 0x0100; // identity scale Y
    snes.ppu.vram[0] = 0x0001;     // Mode 7 tilemap (0,0) -> tile #1
    snes.ppu.vram[64] = 0x0500;    // Mode 7 tile #1 pixel (0,0) high byte -> color index 5
    snes.ppu.cgram[5] = 0x001F;    // pure red
    int[] m7Layer = snes.ppu.renderBgLayerArgb(0);
    assertTrue((m7Layer[0] & 0xFF000000) != 0, "Ppu.renderBgLayerArgb(0) renders affine Mode 7 pixels in 3D view");

    // Place a Priority 0 sprite at OAM[0] (x=16, y=16, tile=0, prio=0) and verify renderSpritePriorityRangeArgb(0, 1)
    snes.ppu.oam[0] = (16 << 8) | 16;
    snes.ppu.oam[1] = 0x0000; // prio = 0, pal = 0, tile = 0
    snes.ppu.vram[snes.ppu.objTileAdr1] = 0x0080; // leftmost pixel = 1
    snes.ppu.cgram[0x81] = 0x03E0; // green
    int[] p01 = snes.ppu.renderSpritePriorityRangeArgb(0, 1);
    assertTrue(p01[16 * 256 + 16] != 0, "renderSpritePriorityRangeArgb(0, 1) preserves Priority 0 sprites for 3D stack");

    ViewerTap tap = new ViewerTap(60);
    tap.onFrameCompleted(session, true);
    long seq1 = tap.latestSnapshot().publishSeq;
    tap.onFrameCompleted(session, true); // identical frameNumber, incremented publishSeq!
    long seq2 = tap.latestSnapshot().publishSeq;
    assertTrue(seq2 > seq1, "ViewerTap increments publishSeq even when frameNumber is unchanged (state load / poke)");

    try (WebServer web = new WebServer(tap, session, 0)) {
      web.start();
      HttpClient client = HttpClient.newHttpClient();
      HttpResponse<String> fastResp = client.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + web.port() + "/api/inspect?palette=0&fast=1"))
              .GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, fastResp.statusCode(), "GET /api/inspect?fast=1 returns 200");
      Map<String, Object> fastJson = JsonUtil.parseObject(fastResp.body());
      assertTrue(fastJson.containsKey("bg3_layer_png_b64"), "/api/inspect includes bg3_layer_png_b64 for 3D HUD/Text plane");
      assertTrue(fastJson.containsKey("sprite_p01_png_b64"), "/api/inspect includes combined sprite_p01_png_b64");
      assertEquals(Boolean.TRUE, fastJson.get("fast_mode"), "/api/inspect?fast=1 activates lightweight 3D sync mode");
    }

    try (WebServer pwWeb = new WebServer(tap, session, 0, "1234")) {
      pwWeb.start();
      HttpClient client = HttpClient.newHttpClient();
      String base = "http://127.0.0.1:" + pwWeb.port();
      HttpResponse<String> unauthApi = client.send(
          HttpRequest.newBuilder(URI.create(base + "/api/sessions")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, unauthApi.statusCode(), "--password rejects unauthenticated API requests with 401");
      HttpResponse<String> loginPage = client.send(
          HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, loginPage.statusCode(), "--password serves login HTML on unauthenticated GET /");
      assertTrue(loginPage.body().contains("Unlock Console"), "Login page renders password form");

      HttpResponse<String> badLogin = client.send(
          HttpRequest.newBuilder(URI.create(base + "/api/login"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"wrong\"}")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, badLogin.statusCode(), "POST /api/login rejects wrong password with 401");

      HttpResponse<String> okLogin = client.send(
          HttpRequest.newBuilder(URI.create(base + "/api/login"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"1234\"}")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, okLogin.statusCode(), "POST /api/login accepts correct password");
      Map<String, Object> loginJson = JsonUtil.parseObject(okLogin.body());
      assertEquals(604800L, ((Number) loginJson.get("expires_in_seconds")).longValue(), "Auth token TTL is 7 days (604800s)");
      String token = String.valueOf(loginJson.get("token"));
      String setCookie = okLogin.headers().firstValue("Set-Cookie").orElse("");
      assertTrue(setCookie.contains("Max-Age=604800"), "Set-Cookie has 7-day Max-Age=604800");

      HttpResponse<String> cookieApi = client.send(
          HttpRequest.newBuilder(URI.create(base + "/api/sessions"))
              .header("Cookie", "sylph_auth=" + token).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, cookieApi.statusCode(), "Valid 7-day sylph_auth cookie unlocks API");

      String expiredToken = pwWeb.issueAuthToken(java.time.Instant.now().getEpochSecond() - 10);
      HttpResponse<String> expApi = client.send(
          HttpRequest.newBuilder(URI.create(base + "/api/sessions"))
              .header("Cookie", "sylph_auth=" + expiredToken).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(401, expApi.statusCode(), "Expired sylph_auth cookie is rejected with 401");
    }

    System.out.println("  -> PASS (DTE Script Engine, APU Provenance, Prescan Hints, Grid BFS, Unified Addresses & 3D Stack Sync verified)");
    passedTests++;
  }

  private static byte[] buildSyntheticHiRom(int size, String titleText) {
    byte[] rom = new byte[size];
    int h = 0xFFC0;
    byte[] title = String.format("%-21s", titleText).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, rom, h, 21);
    rom[h + 0x15] = 0x31; // FastROM HiROM
    rom[h + 0x17] = 0x0B; // 2 MB class (12 Mbit dumps round up)
    rom[h + 0x19] = 0x01;
    rom[h + 0x1C] = (byte) 0xFF; // complement 0xFFFF + checksum 0x0000
    rom[h + 0x1D] = (byte) 0xFF;
    rom[h + 0x3C] = 0x00; // RESET -> $8000
    rom[h + 0x3D] = (byte) 0x80;
    rom[h + 0x2A] = 0x40; // native NMI -> $8040
    rom[h + 0x2B] = (byte) 0x80;
    // $C0:8000 (offset 0x8000): SEI; CLC; XCE; LDA $D0:1234 (long); STA $10; BRA -7 (loop to LDA)
    int[] code = {0x78, 0x18, 0xFB, 0xAF, 0x34, 0x12, 0xD0, 0x85, 0x10, 0x80, (byte) 0xF8 & 0xFF};
    for (int i = 0; i < code.length; i++) rom[0x8000 + i] = (byte) code[i];
    rom[0x8040] = 0x40; // RTI
    return rom;
  }

  private static void test11ShadowRomPhysicalMappingAndMirrorFolding() throws Exception {
    System.out.println("[Test 11/32] Shadow ROM: physical-size CDL / ROM map, mirror-bank folding & phantom KB migration...");
    byte[] rom = buildSyntheticHiRom(0x180000, "SYLPH SHADOW ROM TEST");
    rom[0x101234] = 0x5A; // marker in physical bank $D0
    Snes snes = new Snes();
    snes.loadRom(rom);
    assertEquals("HiROM", snes.cart.header.mappingName(), "synthetic 12 Mbit cart detected as HiROM");
    assertEquals(0x180000, snes.cart.physicalRomSize, "physicalRomSize == 1.5 MB dump");
    assertEquals(0x200000, snes.cart.romSize, "bus image stays power-of-two (save-state compatible)");
    assertEquals(0x101234, snes.cart.toRomOffset(0xD8, 0x1234), "$D8:1234 (mirror) folds to physical $D0:1234");
    assertEquals(0x101234, snes.cart.toRomOffset(0x58, 0x1234), "$58:1234 (LoROM-area mirror) folds too");
    assertEquals(0x181234, snes.cart.toBusRomOffset(0xD8, 0x1234), "raw bus offset still available");
    assertEquals(0x5A, snes.peek(0xD81234) & 0xFF, "mirror bank reads the physical byte");
    assertTrue(snes.cart.isMirrorOffset(0x1FFFFF) && !snes.cart.isMirrorOffset(0x17FFFF), "isMirrorOffset boundary");

    DebugTracer tracer = new DebugTracer(snes);
    assertEquals(0x180000, tracer.cdl.length, "CDL sized to the physical dump");
    byte[] legacyCdl = new byte[0x200000];
    legacyCdl[0x181234] = DebugTracer.CDL_READ_DATA;
    tracer.mergePersistedCdl(legacyCdl);
    assertTrue((tracer.cdl[0x101234] & DebugTracer.CDL_READ_DATA) != 0, "legacy 2 MB cdl.bin mirror bytes OR-fold onto physical");

    Path kbDir = resolveSylphPath("kb-test11-shadow");
    KnowledgeBase kb = new KnowledgeBase(kbDir, "shadow", "SHADOW", "0", "0", "HiROM");
    kb.putRomRegion(0x100000, 0x1000FF, null, "POINTER_TABLE", "scanned_24bit_ptr_table", "physical table",
        null, "RomPrescanner", "manual", "physical");
    kb.putRomRegion(0x180000, 0x1800FF, null, "POINTER_TABLE", "scanned_24bit_ptr_table", "phantom duplicate",
        null, "RomPrescanner", "manual", "duplicate of $D0:0000");
    kb.putRomRegion(0x1C0000, 0x1C003F, null, "PALETTE", "scanned_palette", "phantom unique",
        null, "RomPrescanner", "manual", "only recorded in the mirror");
    kb.save();
    AgentSession session = new AgentSession(snes, tracer, kb);
    boolean anyPhantom = kb.romRegions().values().stream().anyMatch(r -> r.endOffset >= 0x180000);
    assertTrue(!anyPhantom, "no KB ROM region remains in mirror banks after migration");
    assertTrue(kb.romRegions().containsKey(0x140000), "mirror-only region relocated onto its physical twin ($D4:0000)");
    assertTrue(Files.readString(kbDir.resolve("world/rom_map.toml")).contains("0x140000"), "migrated rom_map.toml persisted");

    JsonLinesCli.dispatchTool(session, "sylph_step", Map.of("frames", 4));
    assertTrue((tracer.cdl[0x101234] & DebugTracer.CDL_READ_DATA) != 0, "runtime CDL marks physical byte");
    Map<String, Object> romMap = session.romMap(Map.of("op", "get"));
    assertEquals(24, ((Number) romMap.get("bank_count")).intValue(), "ROM map has 24 physical banks (no $D8-$DF)");
    @SuppressWarnings("unchecked")
    Map<String, Object> cov = (Map<String, Object>) romMap.get("coverage");
    assertEquals(0x180000, ((Number) cov.get("rom_size_bytes")).intValue(), "coverage denominator is the physical size");
    assertEquals(0x80000, ((Number) cov.get("mirror_bytes_excluded")).intValue(), "512 KB of mirror banks excluded");
    Map<String, Object> boot = session.getCartridgeAndBootMap();
    assertEquals(0x180000, ((Number) boot.get("rom_size_bytes")).intValue(), "cart map reports physical size");
    System.out.println("  -> PASS (1.5 MB HiROM: 24 banks, mirror folding, legacy CDL fold & phantom region migration)");
    passedTests++;
  }

  private static void test12TurboRenderSkipDeterminism() throws Exception {
    System.out.println("[Test 12/32] Turbo render-skip: bit-identical state & final framebuffer vs every-frame rendering...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew").resolve("homebrew-quest.sfc"));
    AgentSession[] sessions = new AgentSession[2];
    for (int i = 0; i < 2; i++) {
      Snes snes = new Snes();
      snes.loadRom(romBytes);
      sessions[i] = new AgentSession(snes, new DebugTracer(snes), null);
    }
    AgentSession always = sessions[0];
    AgentSession turbo = sessions[1];
    always.setRenderPolicy(AgentSession.RenderPolicy.ALWAYS);
    turbo.setRenderPolicy(AgentSession.RenderPolicy.AUTO);
    String[][] plan = {
      {"-*120, Start^1, -*60", null},
      {"Right*90, Left*40", null},
      {"Right*200", "ram8(0x7E0010) >= 120"},
      {"(Down*8, Up*8)*6", null},
      {"Left*300", "changed(0x7E0010)"},
    };
    for (String[] st : plan) {
      Map<String, Object> args = new java.util.LinkedHashMap<>();
      args.put("timeline", st[0]);
      if (st[1] != null) args.put("until", st[1]);
      Map<String, Object> ra = JsonLinesCli.dispatchTool(always, "sylph_step", args);
      Map<String, Object> rb = JsonLinesCli.dispatchTool(turbo, "sylph_step", args);
      assertEquals(ra.get("frames_run"), rb.get("frames_run"), "same frames_run for '" + st[0] + "'");
      assertEquals(always.snes().stateHashHex(), turbo.snes().stateHashHex(), "identical state hash after '" + st[0] + "'");
      assertTrue(java.util.Arrays.equals(always.snes().ppu.argbFrameBuffer, turbo.snes().ppu.argbFrameBuffer),
          "identical final framebuffer after '" + st[0] + "'");
    }
    for (AgentSession s : sessions) {
      JsonLinesCli.dispatchTool(s, "sylph_state", Map.of("op", "rewind", "frames_back", 5));
    }
    assertTrue(java.util.Arrays.equals(always.snes().ppu.argbFrameBuffer, turbo.snes().ppu.argbFrameBuffer),
        "rewound framebuffer regenerated exactly by history replay");
    Map<String, Object> perf = JsonLinesCli.dispatchTool(turbo, "sylph_perf", Map.of("op", "get"));
    assertTrue(((Number) perf.get("frames_skipped")).longValue() > 0, "turbo actually skipped pixel composition");
    assertEquals(0L, ((Number) perf.get("replay_mismatches")).longValue(), "zero replay mismatches");
    byte[] a = sylph.core.SaveState.save(turbo.snes());
    sylph.core.SaveState.load(turbo.snes(), a);
    assertTrue(java.util.Arrays.equals(a, sylph.core.SaveState.save(turbo.snes())), "fast SaveState round-trip is byte-identical");
    Map<String, Object> bench = JsonLinesCli.dispatchTool(turbo, "sylph_perf", Map.of("op", "bench", "frames", 120));
    @SuppressWarnings("unchecked")
    List<Map<String, Object>> rows = (List<Map<String, Object>>) bench.get("results");
    assertEquals(rows.get(0).get("state_hash"), rows.get(1).get("state_hash"), "bench: render on/off identical hash");
    assertEquals(rows.get(1).get("state_hash"), rows.get(2).get("state_hash"), "bench: trace off identical hash");
    System.out.println("  -> PASS (render=auto == render=always: state, frames_run, framebuffer, rewind; bench "
        + rows.get(0).get("fps") + " -> " + rows.get(1).get("fps") + " -> " + rows.get(2).get("fps") + " fps)");
    passedTests++;
  }

  private static final String TEST_PLUGIN_SRC = """
      package sylph.plugins.t13;

      import java.util.List;
      import java.util.Map;
      import java.util.Set;
      import sylph.plugin.*;

      public final class T13Plugin implements SylphPlugin {
        private PluginContext ctx;
        public String id() { return "t13"; }
        public String version() { return "%VERSION%"; }
        public Set<String> capabilities() { return Set.of(Capabilities.READ, Capabilities.STEP); }
        public void onLoad(PluginContext ctx) { this.ctx = ctx; ctx.log("t13 onLoad %VERSION%"); }
        public List<PluginTool> tools() {
          return List.of(
              PluginTool.of("ping", "ping", a -> Map.of("frame", ctx.frame(), "version", version(),
                  "title", ctx.romTitle(), "isolated", isolated())),
              PluginTool.of("step", "step N frames in-process", Schema.object("frames", Schema.prop("integer", 10, "n")),
                  a -> ctx.call("sylph_step", Map.of("frames", ((Number) a.getOrDefault("frames", 10)).intValue()))),
              PluginTool.of("poke", "attempt a write without the capability",
                  a -> ctx.call("sylph_poke", Map.of("address", "wram:000010", "value", 1))),
              PluginTool.of("spin", "loop until cancelled", a -> {
                while (true) { ctx.call("sylph_step", Map.of("frames", 1)); }
              }),
              PluginTool.of("boom", "throws", a -> { throw new IllegalStateException("kaboom"); }),
              PluginTool.of("sim", "typed ctx.simulate", a -> {
                ctx.log("t13 sim start");
                SimResult r = ctx.simulate(SimRequest.candidates("-*4", "-*12", "-*8")
                    .probe("f", "frames_run").scoreBy(b -> b.probe("f")).commit("best"));
                return Map.of("best", r.bestIndex(), "verified", r.commitVerified(), "evaluated", r.evaluated(),
                    "value", ctx.value("2 + 3 * 4"));
              }));
        }
        public List<PluginPanel> panels() {
          return List.of(
              PluginPanel.hud("hud", "T13", () -> Panels.panel(
                  Panels.bars(Panels.bar("HP", 7, 10, "green")), Panels.kv("Frame", ctx.frame()))),
              PluginPanel.card("map", "T13 map", () -> Panels.panel(Panels.image(
                  ctx.encodePng(new int[16], 4, 4), 4, 4, "tiny", null))),
              PluginPanel.card("evil", "evil", () -> ctx.call("sylph_step", Map.of("frames", 1))));
        }
        private static boolean isolated() {
          try { Class.forName("sylph.core.Snes"); return false; } catch (ClassNotFoundException e) { return true; }
        }
      }
      """;

  @SuppressWarnings("unchecked")
  private static void test13PluginsIsolationToolsPanelsAndHotReload() throws Exception {
    System.out.println("[Test 13/32] Plugins: in-process build, isolated class loader, tools, capabilities, panels & hot reload...");
    byte[] romBytes = Files.readAllBytes(resolveSylphPath("homebrew").resolve("homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    Path kbDir = resolveSylphPath("kb-test13-plugins");
    KnowledgeBase kb = new KnowledgeBase(kbDir, "t13game", snes.cart.header.name, snes.cart.header.sha256,
        snes.cart.header.crc32, snes.cart.header.mappingName());
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), kb);
    Path src = kbDir.resolve("plugins/t13/src/sylph/plugins/t13");
    Files.createDirectories(src);
    Files.writeString(src.resolve("T13Plugin.java"), TEST_PLUGIN_SRC.replace("%VERSION%", "1.0"));

    Map<String, Object> built = JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "build", "dir", "t13"));
    assertTrue(Files.isRegularFile(kbDir.resolve("plugins/t13.jar")), "sylph_plugin build wrote kb/<slug>/plugins/t13.jar");
    assertTrue(String.valueOf(built.get("plugin_classes")).contains("T13Plugin"), "plugin class auto-detected");

    Map<String, Object> ping = JsonLinesCli.dispatchTool(session, "plugin_t13_ping", Map.of());
    assertEquals("1.0", ping.get("version"), "plugin tool callable as plugin_<id>_<tool>");
    assertEquals(Boolean.TRUE, ping.get("isolated"), "plugin class loader cannot see sylph.core internals");
    assertEquals("1.0", JsonLinesCli.dispatchTool(session, "t13.ping", Map.of()).get("version"), "alias <id>.<tool>");

    JsonLinesCli.dispatchTool(session, "sylph_step", Map.of("frames", 2)); // leave power-on frame 0
    int f0 = snes.frames;
    JsonLinesCli.dispatchTool(session, "plugin_t13_step", Map.of("frames", 12));
    assertEquals(f0 + 12, snes.frames, "plugin advanced emulation in-process via ctx.call");

    String pokeErr = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t13_poke", Map.of());
    } catch (RuntimeException e) {
      pokeErr = String.valueOf(e.getMessage());
    }
    assertTrue(pokeErr != null && pokeErr.contains("lacks capability 'write'"), "write without capability refused");
    assertTrue(!session.isTainted(), "refused write did not taint the session");

    String boom = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t13_boom", Map.of());
    } catch (RuntimeException e) {
      boom = String.valueOf(e.getMessage());
    }
    assertTrue(boom != null && boom.contains("kaboom"), "plugin exceptions are contained and reported");

    String timeout = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t13_spin", Map.of("_timeout_s", 0.2));
    } catch (RuntimeException e) {
      timeout = String.valueOf(e.getMessage());
    }
    assertTrue(timeout != null && timeout.contains("cancelled"), "_timeout_s cancels runaway plugin loops");
    session.requestCancel();
    String cancelled = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t13_spin", Map.of());
    } catch (RuntimeException e) {
      cancelled = String.valueOf(e.getMessage());
    }
    session.clearCancel();
    assertTrue(cancelled != null && cancelled.contains("cancel"), "POST /api/cancel semantics stop plugin loops");

    int fSim = snes.frames;
    Map<String, Object> simT = JsonLinesCli.dispatchTool(session, "plugin_t13_sim", Map.of());
    assertEquals(1, ((Number) simT.get("best")).intValue(), "ctx.simulate (typed SimRequest + scoreBy lambda) picks the best branch");
    assertEquals(Boolean.TRUE, simT.get("verified"), "ctx.simulate commit is verified by state hash");
    assertEquals(fSim + 12, snes.frames, "ctx.simulate committed the 12-frame branch");
    assertEquals(14L, ((Number) simT.get("value")).longValue(), "ctx.value evaluates arithmetic expressions");
    assertTrue(String.valueOf(simT.get("plugin_log")).contains("t13 sim start"), "plugin_log lines are attached to tool results");

    List<Map<String, Object>> mcp = McpServer.toolDefinitions(session);
    assertTrue(mcp.stream().anyMatch(d -> "plugin_t13_ping".equals(d.get("name"))), "MCP tools/list includes plugin tools");
    Map<String, Object> help = JsonLinesCli.dispatchTool(session, "sylph_help", Map.of("tool", "plugin_t13_step"));
    assertEquals(Boolean.TRUE, help.get("found"), "sylph_help documents plugin tools");

    Map<String, Object> panels = session.plugins().renderPanelsForViewer();
    assertTrue(panels.containsKey("t13.hud") && !panels.containsKey("t13.map"), "only default-visible (HUD) panels render");
    session.plugins().setVisiblePanels(List.of("t13.hud", "t13.map", "t13.evil"));
    panels = session.plugins().renderPanelsForViewer();
    Map<String, Object> mapEnv = (Map<String, Object>) panels.get("t13.map");
    assertTrue(String.valueOf(mapEnv.get("data")).contains("png_base64"), "opt-in card panel renders after enabling");
    Map<String, Object> evilEnv = (Map<String, Object>) panels.get("t13.evil");
    assertTrue(String.valueOf(((Map<String, Object>) evilEnv.get("data")).get("error")).contains("read-only"),
        "panel renderers cannot advance emulation");

    Files.writeString(src.resolve("T13Plugin.java"), TEST_PLUGIN_SRC.replace("%VERSION%", "2.0"));
    JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "build", "dir", "t13"));
    assertEquals("2.0", JsonLinesCli.dispatchTool(session, "plugin_t13_ping", Map.of()).get("version"),
        "rebuild hot-reloads the plugin (new class loader)");
    Map<String, Object> logs = JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "logs"));
    assertTrue(String.valueOf(logs.get("lines")).contains("t13 onLoad 2.0"), "plugin log captured");
    JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "unload", "id", "t13"));
    assertTrue(!session.plugins().isPluginTool("plugin_t13_ping"), "unload removes plugin tools");
    Map<String, Object> reloaded = session.plugins().loadAll();
    assertEquals(1, ((List<?>) reloaded.get("loaded")).size(), "loadAll discovers kb/<slug>/plugins/*.jar");
    session.plugins().unloadAll();
    System.out.println("  -> PASS (build, isolation, tools/aliases, capability guard, containment, timeout/cancel, MCP, "
        + "lean panels, read-only renderers, hot reload, logs)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test14ExpressionsAndParallelSimV2() throws Exception {
    System.out.println("[Test 14/32] Expression engine, sylph_sim v2 (parallel, probes, accept/score, commit, handles), tmp slots...");
    byte[] hbRom = Files.readAllBytes(resolveSylphPath("homebrew").resolve("homebrew-quest.sfc"));
    Snes snes = new Snes();
    snes.loadRom(hbRom);
    KnowledgeBase kb = new KnowledgeBase(resolveSylphPath("kb-test14-sim"), "t14", "HB", "s", "c", "LoROM");
    kb.proposeSymbol("wram:000010", "hero.x", "u16", "coord_x", "Hero X", 0.9);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), kb);
    session.step(0, "-*2, Start^1, -*2", "compact", false, 0);
    int x0 = snes.peek16(0x7E0010);

    // --- Expression grammar (ConditionEvaluator delegates to the compiled ExprEvaluator) ---
    java.util.function.Predicate<String> ev = e -> sylph.agent.ConditionEvaluator.evaluate(e, snes, snes.ram, null, kb);
    assertTrue(ev.test("1 + 2 * 3 == 7 && (1 + 2) * 3 == 9"), "arithmetic precedence");
    assertTrue(ev.test("(0x10 | 0x01) == 17 && 7 % 4 == 3 && (1 << 4) == 16 && (0xF0 & 0x3C) == 0x30 && ~0 == -1"), "bitwise ops");
    assertTrue(ev.test("hero.x in {" + x0 + ", 999}") && ev.test("hero.x in " + (x0 - 1) + ".." + (x0 + 1))
        && ev.test("hero.x not in [998, 999]") && ev.test("hero.x in {1, " + (x0 - 2) + ".." + (x0 + 2) + "}"),
        "set / range membership with KB symbols");
    assertTrue(ev.test("ram16(hero.x) == hero.x && ram16($7E:0010) == hero.x && ram16(0x7E0010) == hero.x"),
        "symbol addresses and $bank:addr literals");
    assertTrue(ev.test("!hero.x == 999") && ev.test("not hero.x == 999"), "legacy '!' precedence (applies to the comparison)");
    assertTrue(ev.test("max(3, 9, 4) == 9 && min(3, 9) == 3 && abs(-5) == 5 && bit(5, 2) == 1 && hi(0x1234) == 0x12 && lo(0x1234) == 0x34"),
        "math helpers");
    assertTrue(ev.test("(hero.x >= 0 ? 7 : 8) == 7 && bus16(0x7E0010) == hero.x && frames > 0"), "ternary, bus16, frames");
    assertEquals(10L, sylph.agent.ConditionEvaluator.value("ram8(0x10) * 0 + 10", snes, kb), "ConditionEvaluator.value");
    String unknownErr = null;
    try {
      ev.test("no_such_symbol > 3");
    } catch (IllegalArgumentException e) {
      unknownErr = e.getMessage();
    }
    assertTrue(unknownErr != null && unknownErr.contains("unknown symbol"), "unknown symbols are errors, not silently false");
    String syntaxErr = null;
    try {
      ev.test("hero.x = 3");
    } catch (IllegalArgumentException e) {
      syntaxErr = e.getMessage();
    }
    assertTrue(syntaxErr != null && syntaxErr.contains("=="), "'=' typo is a syntax error");

    // --- v2: probes + score + commit best by exact state load ---
    Map<String, Object> a = new java.util.LinkedHashMap<>();
    a.put("candidates", List.of("Right*10", "Right*50", "Left*10", "Right*30"));
    a.put("probes", Map.of("x", "hero.x"));
    a.put("score", "x");
    a.put("commit", "best");
    a.put("commit_mode", "load");
    a.put("lean", true);
    Map<String, Object> res = JsonLinesCli.dispatchTool(session, "sylph_sim", a);
    assertEquals("v2", res.get("engine"), "v2 keys route to the parallel engine");
    assertEquals(1, ((Number) res.get("best_index")).intValue(), "score='x' selects the branch that walked furthest right");
    assertEquals(Boolean.TRUE, res.get("commit_verified"), "commit_mode=load installs the exact simulated end state");
    List<Map<String, Object>> cands = (List<Map<String, Object>>) res.get("candidates");
    long bestX = ((Number) ((Map<String, Object>) cands.get(1).get("probes")).get("x")).longValue();
    assertEquals(bestX, (long) snes.peek16(0x7E0010), "live hero.x equals the committed branch's probe");
    assertTrue(!session.isTainted(), "commit-by-load keeps the session untainted");

    // --- generate + parallel workers produce exactly the sequential results ---
    Map<String, Object> gen = Map.of("template", "-*{w}, Right*{d}", "vars", Map.of("w", "0..5", "d", List.of(4, 12)));
    Map<String, Object> r1 = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of("generate", gen, "workers", 1, "lean", true));
    Map<String, Object> r8 = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of("generate", gen, "workers", 8, "lean", true));
    List<Map<String, Object>> c1 = (List<Map<String, Object>>) r1.get("candidates");
    List<Map<String, Object>> c8 = (List<Map<String, Object>>) r8.get("candidates");
    assertEquals(12, c1.size(), "cartesian generate expands 6 x 2 candidates");
    assertEquals("-*0, Right*4", c1.get(0).get("timeline"), "template expansion");
    for (int i = 0; i < c1.size(); i++) {
      assertEquals(c1.get(i).get("state_hash"), c8.get(i).get("state_hash"), "parallel branch " + i + " equals sequential");
    }
    assertEquals(8, ((Number) r8.get("workers")).intValue(), "8 worker threads used");

    // --- until + then + at-match probe + abort, commit first_accepted by verified live replay ---
    int xs = snes.peek16(0x7E0010);
    Map<String, Object> b = new java.util.LinkedHashMap<>();
    b.put("candidates", List.of("Left*60", "Right*60", "Right*60, Left*4"));
    b.put("until", "hero.x >= " + (xs + 4));
    b.put("then", "-*3");
    b.put("probes", List.of(Map.of("name", "fm", "expr", "frames_run", "at", "match"), "hero.x"));
    b.put("commit", "first_accepted");
    b.put("lean", true);
    Map<String, Object> rb = JsonLinesCli.dispatchTool(session, "sylph_sim", b);
    List<Map<String, Object>> cb = (List<Map<String, Object>>) rb.get("candidates");
    assertEquals(Boolean.FALSE, cb.get(0).get("matched"), "Left never reaches the target");
    assertEquals(Boolean.FALSE, cb.get(0).get("accepted"), "unmatched branches are not accepted when 'until' is set");
    assertEquals(Boolean.TRUE, cb.get(1).get("matched"), "Right reaches the target");
    int mf = ((Number) cb.get(1).get("match_frame")).intValue();
    assertEquals(mf + 3, ((Number) cb.get(1).get("frames_run")).intValue(), "'then' runs after the match");
    assertEquals((long) mf, ((Number) ((Map<String, Object>) cb.get(1).get("probes")).get("fm")).longValue(), "at-match probe");
    assertEquals(cb.get(1).get("state_hash"), cb.get(2).get("state_hash"), "identical executed inputs give identical end states");
    assertEquals(1, ((Number) cb.get(2).get("same_as")).intValue(), "dedupe marks same_as");
    assertEquals(1, ((Number) rb.get("committed_index")).intValue(), "first accepted branch committed");
    assertEquals("replay", rb.get("commit_mode"), "default commit mode is live replay");
    assertEquals(Boolean.TRUE, rb.get("commit_verified"), "live replay reproduces the simulated state hash");

    // --- stop_on_first_accept is deterministic with parallel workers ---
    int xr = snes.peek16(0x7E0010);
    Map<String, Object> st = new java.util.LinkedHashMap<>();
    st.put("candidates", List.of("Left*4", "Right*60", "Right*61", "Right*62", "Right*63"));
    st.put("until", "hero.x >= " + (xr + 4));
    st.put("stop_on_first_accept", true);
    st.put("workers", 4);
    st.put("lean", true);
    Map<String, Object> rs = JsonLinesCli.dispatchTool(session, "sylph_sim", st);
    assertEquals(1, ((Number) rs.get("first_accepted_index")).intValue(), "first accepted index");
    assertEquals(2, ((Number) rs.get("evaluated")).intValue(), "branches after the first accepted are dropped");

    // --- abort_if rejects branches ---
    Map<String, Object> ab = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of(
        "candidates", List.of("Right*60", "-*30"), "abort_if", "hero.x > " + (xr + 2), "lean", true));
    List<Map<String, Object>> ca = (List<Map<String, Object>>) ab.get("candidates");
    assertEquals(Boolean.TRUE, ca.get(0).get("aborted"), "abort_if stops the branch");
    assertEquals(Boolean.FALSE, ca.get(0).get("accepted"), "aborted branches are rejected");
    assertEquals(Boolean.TRUE, ca.get(1).get("accepted"), "non-aborted branch accepted");

    // --- handles: keep, branch from a handle, commit through the chain ---
    Map<String, Object> hk = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of(
        "candidates", List.of("Right*8", "Right*16"), "keep_handles", 4, "lean", true));
    List<Map<String, Object>> hs = (List<Map<String, Object>>) hk.get("handles");
    assertEquals(2, hs.size(), "accepted branches kept as handles");
    String h1 = String.valueOf(hs.get(1).get("handle"));
    Map<String, Object> hc = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of(
        "from_handle", h1, "candidates", List.of("Right*4", "Right*8"), "score", "hero.x", "commit", "best", "lean", true));
    assertEquals("handle:" + h1, hc.get("base"), "branches started from the handle");
    assertEquals(Boolean.TRUE, hc.get("commit_verified"), "commit through a handle chain replays root path + branch");
    Map<String, Object> hk2 = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of(
        "candidates", List.of("Right*2"), "keep_handles", true, "lean", true));
    String h2 = String.valueOf(((List<Map<String, Object>>) hk2.get("handles")).get(0).get("handle"));
    Map<String, Object> ch = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of("commit_handle", h2, "commit_mode", "load"));
    assertEquals(Boolean.TRUE, ch.get("commit_verified"), "commit_handle installs the handle state");
    String stale = null;
    try {
      JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of("commit_handle", h1));
    } catch (IllegalStateException e) {
      stale = e.getMessage();
    }
    assertTrue(stale != null && stale.contains("no longer matches"), "stale handle chains are refused");

    // --- typed API used by plugins ---
    sylph.plugin.SimResult tr = session.simulateTyped(sylph.plugin.SimRequest.candidates("Right*10", "Right*50", "Left*10")
        .probe("x", "hero.x").scoreBy(v -> v.probe("x")).acceptIf(v -> v.read16(0x7E0010) >= 0).commit("best"), null);
    assertEquals(1, tr.bestIndex().intValue(), "typed scoreBy lambda selects the best branch");
    assertTrue(tr.commitVerified() && tr.committed().probe("x") == snes.peek16(0x7E0010), "typed commit verified");

    // --- legacy calls keep the v1 output ---
    Map<String, Object> legacy = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of("candidates", List.of("Right*4", "-*4")));
    assertTrue(!legacy.containsKey("engine") && ((List<Map<String, Object>>) legacy.get("candidates")).get(0).containsKey("symbol_min"),
        "legacy-only arguments keep the sequential v1 engine and output");

    // --- ephemeral tmp: slots ---
    Map<String, Object> sv = JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "save", "slot", "tmp:probe"));
    assertEquals(Boolean.TRUE, sv.get("ephemeral"), "tmp: slots are ephemeral");
    assertTrue(!Files.exists(resolveSylphPath("kb-test14-sim").resolve("states/tmp:probe.state")), "tmp: slots are not written to disk");
    String hashSaved = String.valueOf(sv.get("state_hash"));
    session.step(5, null, "compact", false, 0);
    Map<String, Object> ld = JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "load", "slot", "tmp:probe"));
    assertEquals(hashSaved, ld.get("state_hash"), "tmp: slot load restores the state");
    Map<String, Object> fs = JsonLinesCli.dispatchTool(session, "sylph_sim", Map.of(
        "from_slot", "tmp:probe", "candidates", List.of("-*1"), "lean", true));
    assertEquals("slot:tmp:probe", fs.get("base"), "from_slot branches from a saved slot");
    Map<String, Object> del = JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "delete", "slot", "tmp:*"));
    assertEquals(1, ((Number) del.get("deleted")).intValue(), "op=delete clears tmp: slots");

    System.out.println("  -> PASS (grammar, errors, probes/score/commit load+replay, generate, parallel==sequential, "
        + "until/then/abort, stop_on_first_accept, dedupe, handles, typed API, legacy path, tmp slots)");
    passedTests++;
  }

  static Path resolveRepoFile(String relativePath) {
    String root = System.getProperty("sylph.root");
    if (root != null && !root.isBlank()) {
      Path candidate = Path.of(root).resolve(relativePath);
      if (Files.exists(candidate)) {
        return candidate;
      }
    }
    return Path.of(relativePath);
  }

  @SuppressWarnings("unchecked")
  private static void test15PluginApiValidationJsonAndCliRobustness() throws Exception {
    System.out.println("[Test 15/32] Plugin API Immutability/Validation, SaveState, JsonUtil, MCP & CLI...");

    // 1. sylph-plugin-api immutability & validation
    Map<String, Object> kvPanel = sylph.plugin.Panels.panelWithSubtitle(
        "sub",
        sylph.plugin.Panels.kv("A", 1, "B", null),
        sylph.plugin.Panels.bars(List.of(sylph.plugin.Panels.bar("HP", 10, 20, "green"))),
        sylph.plugin.Panels.actions(List.of(sylph.plugin.Panels.action("Go", "sylph_observe", null))));
    assertEquals("sub", kvPanel.get("subtitle"), "panelWithSubtitle preserves subtitle");
    boolean immutable = false;
    try {
      kvPanel.put("x", 1);
    } catch (UnsupportedOperationException e) {
      immutable = true;
    }
    assertTrue(immutable, "Panels.panel returns unmodifiable map");

    boolean oddKvRejected = false;
    try {
      sylph.plugin.Panels.kv("onlyKey");
    } catch (IllegalArgumentException e) {
      oddKvRejected = true;
    }
    assertTrue(oddKvRejected, "Panels.kv rejects odd key/value args");

    boolean badImgRejected = false;
    try {
      sylph.plugin.Panels.image("AAAA", 0, 10, null, null);
    } catch (IllegalArgumentException e) {
      badImgRejected = true;
    }
    assertTrue(badImgRejected, "Panels.image rejects non-positive dimensions");

    Map<String, Object> reqSchema = sylph.plugin.Schema.object(
        List.of("target"),
        "target", sylph.plugin.Schema.prop("string", "Target name"));
    assertEquals(List.of("target"), reqSchema.get("required"), "Schema.object preserves required list");

    sylph.plugin.SimRequest simReq = sylph.plugin.SimRequest.candidates("-*2", "Right*4")
        .probe("x", "frames")
        .commit("best")
        .commitMode("load");
    Map<String, Object> reqArgs = simReq.toArgs();
    boolean argsImmutable = false;
    try {
      reqArgs.put("x", 1);
    } catch (UnsupportedOperationException e) {
      argsImmutable = true;
    }
    assertTrue(argsImmutable, "SimRequest.toArgs returns unmodifiable map");

    boolean badCommitMode = false;
    try {
      sylph.plugin.SimRequest.create().commitMode("bogus");
    } catch (IllegalArgumentException e) {
      badCommitMode = true;
    }
    assertTrue(badCommitMode, "SimRequest.commitMode rejects unknown mode");

    sylph.plugin.SimBranch sb = new sylph.plugin.SimBranch(
        0, "-*1", 1, true, false, true, 5.0, "deadbeef", null, null, Map.of("p", 42));
    assertTrue(sb.hasProbe("p") && sb.probe("p") == 42L, "SimBranch.hasProbe/probe works");
    sylph.plugin.SimResult sr = new sylph.plugin.SimResult(List.of(sb), 1, 1, 0, 0, true, 1, Map.of("ok", true));
    assertEquals(sb, sr.committed(), "SimResult.committed resolves committed index");

    // 2. JsonUtil Byte/Short numeric serialization & strict parser errors
    String jsonNum = JsonUtil.toJson(Map.of("b", (byte) 7, "s", (short) 300));
    assertTrue(jsonNum.contains("\"b\":7") && jsonNum.contains("\"s\":300"),
        "JsonUtil serializes Byte and Short as JSON numbers: " + jsonNum);
    boolean badJsonCaught = false;
    try {
      JsonUtil.parseObject("{\"unterminated\": \"abc");
    } catch (IllegalArgumentException e) {
      badJsonCaught = true;
    }
    assertTrue(badJsonCaught, "JsonUtil.parseObject rejects unterminated string");

    // 3. SaveState.saveInto undersized buffer -> -1, invalid state -> IllegalArgumentException
    byte[] romBytes = HomebrewRomBuilder.buildRomBytes();
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    assertEquals(-1, sylph.core.SaveState.saveInto(snes, new byte[16]),
        "SaveState.saveInto returns -1 for undersized buffer");
    byte[] fullState = sylph.core.SaveState.save(snes);
    byte[] bigBuf = new byte[fullState.length];
    assertEquals(fullState.length, sylph.core.SaveState.saveInto(snes, bigBuf),
        "SaveState.saveInto returns exact state size");

    boolean badHeader = false;
    try {
      sylph.core.SaveState.load(snes, new byte[32]);
    } catch (IllegalArgumentException e) {
      badHeader = true;
    }
    assertTrue(badHeader, "SaveState.load rejects corrupt header");

    // 4. McpServer malformed JSON & missing tool name handling, plus JsonLinesCli disasm aliases + grid PNG
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);
    String mcpMalformed = McpServer.handleJsonRpcLine(session, "{not-json");
    Map<String, Object> mcpErr = JsonUtil.parseObject(mcpMalformed);
    assertTrue(mcpErr.containsKey("error"), "McpServer handles malformed JSON without crashing: " + mcpMalformed);

    String mcpMissingName = McpServer.handleJsonRpcLine(
        session, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{}}");
    assertTrue(JsonUtil.parseObject(mcpMissingName).containsKey("error"),
        "McpServer tools/call rejects missing params.name");

    Map<String, Object> disA = JsonLinesCli.dispatchTool(
        session, "sylph_disasm", Map.of("address", "00:8280", "count", "4", "m", true, "x", false));
    assertEquals("explicit_override", disA.get("width_source"), "sylph_disasm honors m/x boolean overrides");
    assertEquals(Boolean.TRUE, disA.get("m_8bit"), "disA m_8bit is true");
    assertEquals(Boolean.FALSE, disA.get("x_8bit"), "disA x_8bit is false");
    Map<String, Object> disB = JsonLinesCli.dispatchTool(
        session, "sylph_disasm", Map.of("address", "00:8280", "lines", 4, "m_8bit", false, "x_8bit", true));
    assertEquals("explicit_override", disB.get("width_source"), "sylph_disasm honors m_8bit/x_8bit overrides");
    assertEquals(Boolean.FALSE, disB.get("m_8bit"), "disB m_8bit is false");
    assertEquals(Boolean.TRUE, disB.get("x_8bit"), "disB x_8bit is true");

    session.step(2, null, "none", false);
    Map<String, Object> gridShot = JsonLinesCli.dispatchTool(
        session, "sylph_screenshot", Map.of("scale", 1, "grid", true));
    assertTrue(String.valueOf(gridShot.get("png_base64")).length() > 50,
        "sylph_screenshot with grid=true produces PNG");

    System.out.println("  -> PASS (plugin API immutability/validation, SaveState, JsonUtil, MCP error safety, CLI disasm/grid)");
    passedTests++;
  }

  private static void test16ToolCatalogDocsCompleteness() throws Exception {
    System.out.println("[Test 16/32] ToolCatalog Completeness & Markdown Docs Cross-Check...");
    List<sylph.agent.ToolCatalog.ToolSpec> specs = sylph.agent.ToolCatalog.allTools();
    assertEquals(36, specs.size(), "ToolCatalog registers all 36 built-in tools");

    Path doc11Path = resolveRepoFile("docs/11-tool-reference.md");
    Path agentsPath = resolveRepoFile("AGENTS.md");
    assertTrue(Files.exists(doc11Path), "docs/11-tool-reference.md exists at " + doc11Path);
    assertTrue(Files.exists(agentsPath), "AGENTS.md exists at " + agentsPath);

    String doc11 = Files.readString(doc11Path);
    String agentsMd = Files.readString(agentsPath);
    for (sylph.agent.ToolCatalog.ToolSpec spec : specs) {
      assertTrue(spec.name() != null && !spec.name().isBlank(), "ToolSpec has name");
      assertTrue(spec.summary() != null && !spec.summary().isBlank(), "ToolSpec has summary: " + spec.name());
      assertTrue(doc11.contains("#### `" + spec.name() + "`"),
          "docs/11-tool-reference.md documents tool section for " + spec.name());
      assertTrue(agentsMd.contains("`" + spec.name() + "`"),
          "AGENTS.md references tool " + spec.name());
    }
    // Verify sylph_help reports matching count
    Map<String, Object> help = sylph.agent.ToolCatalog.helpPayload(Map.of());
    assertEquals(36, ((List<?>) help.get("tools")).size(), "sylph_help returns all 36 tools");

    System.out.println("  -> PASS (36/36 ToolCatalog tools documented in docs/11-tool-reference.md and AGENTS.md)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test17StartupViewerDefaultsAndWebServerPortZero() throws Exception {
    System.out.println("[Test 17/32] Startup Viewer Defaults (composite, OAM OFF, trail OFF) on Port 0...");
    byte[] romBytes = HomebrewRomBuilder.buildRomBytes();
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    AgentSession session = new AgentSession(snes, new DebugTracer(snes), null);
    assertEquals(AgentSession.RenderPolicy.AUTO, session.renderPolicy(),
        "AgentSession defaults to RenderPolicy.AUTO");

    // Verify sylph_screenshot defaults grid=false, scale=1
    Map<String, Object> ssSchema = sylph.agent.ToolCatalog.findTool("sylph_screenshot").inputSchema();
    Map<String, Object> ssProps = (Map<String, Object>) ssSchema.get("properties");
    assertEquals(Boolean.FALSE, ((Map<String, Object>) ssProps.get("grid")).get("default"),
        "sylph_screenshot defaults grid=false");
    assertEquals(1, ((Map<String, Object>) ssProps.get("scale")).get("default"),
        "sylph_screenshot defaults scale=1");

    ViewerTap tap = new ViewerTap(10);
    session.step(2, null, "compact", false);
    tap.onFrameCompleted(session, true);

    try (WebServer ws = new WebServer(tap, session, 0)) {
      ws.start();
      int port = ws.port();
      assertTrue(port > 0 && port != 9999, "WebServer binds to ephemeral port 0 (got " + port + ")");
      HttpClient http = HttpClient.newHttpClient();

      HttpResponse<String> htmlResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, htmlResp.statusCode(), "GET / returns 200");
      String html = htmlResp.body();

      // Check composite button active, OAM boxes button inactive, Trail button inactive
      assertTrue(html.contains("id=\"btnModeComp\" class=\"btn sm active\""),
          "HTML startup keeps #btnModeComp active");
      assertTrue(html.contains("id=\"btnOverlay\" class=\"btn sm\""),
          "HTML startup removes active from #btnOverlay (OAM bounding boxes OFF)");
      assertTrue(html.contains("id=\"btnTrajArc\" class=\"btn sm\""),
          "HTML startup removes active from #btnTrajArc (motion trail OFF)");
      // Check JS backing startup state variables
      assertTrue(html.contains("let screenMode = 'composite';"),
          "JS startup screenMode is 'composite'");
      assertTrue(html.contains("let showHitboxOverlay = false;"),
          "JS startup showHitboxOverlay is false");
      assertTrue(html.contains("let showTrajectoryArc = false;"),
          "JS startup showTrajectoryArc is false");

      // Exercise /api/status, /api/help, /api/plugins/logs, /api/tool, /frame.png, /events?once=1
      HttpResponse<String> statusResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/status")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, statusResp.statusCode(), "GET /api/status returns 200");
      assertEquals(Boolean.FALSE, JsonUtil.parseObject(statusResp.body()).get("busy"), "idle busy=false");

      HttpResponse<String> logsResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/plugins/logs?since=0&plugin=hello")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, logsResp.statusCode(), "GET /api/plugins/logs returns 200");

      HttpResponse<String> toolResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/tool"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_help\",\"args\":{}}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, toolResp.statusCode(), "POST /api/tool returns 200");
      assertEquals(Boolean.TRUE, JsonUtil.parseObject(toolResp.body()).get("ok"), "POST /api/tool ok=true");

      HttpResponse<byte[]> pngResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/frame.png")).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(200, pngResp.statusCode(), "GET /frame.png returns 200");
      assertTrue(pngResp.body().length > 100 && pngResp.body()[1] == 'P' && pngResp.body()[2] == 'N' && pngResp.body()[3] == 'G',
          "GET /frame.png returns valid PNG header");

      HttpResponse<String> sseResp = http.send(
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/events?once=1")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, sseResp.statusCode(), "GET /events?once=1 returns 200");
      assertTrue(sseResp.body().contains("event: state"), "SSE stream emits event: state");
    }

    System.out.println("  -> PASS (composite default, OAM overlay OFF, trail OFF, ephemeral port 0 HTTP endpoints verified)");
    passedTests++;
  }

  // ---------------------------------------------------------------------------------------------
  // Test 18: instruction-level exec probes
  // ---------------------------------------------------------------------------------------------

  private static void putRomWord(byte[] rom, int off, int value) {
    rom[off] = (byte) value;
    rom[off + 1] = (byte) (value >>> 8);
  }

  private static void putCode(byte[] rom, int cpuAddr, int... bytes) {
    for (int i = 0; i < bytes.length; i++) {
      rom[cpuAddr - 0x8000 + i] = (byte) bytes[i];
    }
  }

  /**
   * 32 KB LoROM exercising every return shape: main loop COP (RTI continue), JSR/RTS, JSL with a
   * nested JSR, a JSL'd coroutine whose BRK handler yields with PLA;PLA;RTL, and an NMI handler that
   * writes WRAM and reads $4210.
   */
  private static java.lang.ref.WeakReference<Snes> openAndDropFork(Snes live) {
    try (sylph.debug.exec.ExecSession fork = sylph.debug.exec.ExecSession.fork(live)) {
      fork.setJournaling(true);
      fork.step(10);
      return new java.lang.ref.WeakReference<>(fork.snes());
    }
  }

  private static byte[] buildProbeTestRom() {
    byte[] rom = HomebrewRomBuilder.buildRomBytes();
    java.util.Arrays.fill(rom, 0, 0x7FB0, (byte) 0xEA);
    putCode(rom, 0x8000,
        0x78, 0x18, 0xFB,             // SEI; CLC; XCE (native)
        0xC2, 0x30,                   // REP #$30
        0xA2, 0xFF, 0x1F, 0x9A,       // LDX #$1FFF; TXS
        0xA9, 0x00, 0x00, 0x5B,       // LDA #$0000; TCD
        0xE2, 0x20, 0xA9, 0x80,       // SEP #$20; LDA #$80
        0x8D, 0x00, 0x42,             // STA $4200 (NMI on)
        0xC2, 0x20,                   // REP #$20
        // $8016 main loop
        0xA9, 0x34, 0x12,             // LDA #$1234
        0x02, 0x07,                   // COP #$07          -> $8100: INC $0202; RTI
        0x8D, 0x00, 0x02,             // STA $0200
        0x20, 0x40, 0x80,             // JSR $8040         -> INC $0208; RTS
        0x22, 0x50, 0x80, 0x00,       // JSL $008050       -> JSR $8040; RTL
        0x22, 0x60, 0x80, 0x00,       // JSL $008060       -> BRK #$01 (yield)
        0xCB,                         // WAI
        0x80, 0xEA);                  // BRA $8016
    putCode(rom, 0x8040, 0xEE, 0x08, 0x02, 0x60);                  // INC $0208; RTS
    putCode(rom, 0x8050, 0x20, 0x40, 0x80, 0x6B);                  // JSR $8040; RTL
    putCode(rom, 0x8060, 0x00, 0x01, 0x6B);                        // BRK #$01; RTL
    putCode(rom, 0x8100, 0xEE, 0x02, 0x02, 0x40);                  // COP: INC $0202; RTI
    putCode(rom, 0x8110, 0xEE, 0x04, 0x02, 0x68, 0x68, 0x6B);      // BRK: INC $0204; PLA; PLA; RTL
    putCode(rom, 0x8120, 0x48, 0xEE, 0x06, 0x02, 0xAD, 0x10, 0x42, 0x68, 0x40); // NMI: PHA; INC $0206; LDA $4210; PLA; RTI
    putCode(rom, 0x8130, 0x40);                                    // IRQ / emulation vectors: RTI
    putRomWord(rom, 0x7FE4, 0x8100); // native COP
    putRomWord(rom, 0x7FE6, 0x8110); // native BRK
    putRomWord(rom, 0x7FEA, 0x8120); // native NMI
    putRomWord(rom, 0x7FEE, 0x8130); // native IRQ
    putRomWord(rom, 0x7FF4, 0x8130); // emulation COP
    putRomWord(rom, 0x7FFA, 0x8130); // emulation NMI
    putRomWord(rom, 0x7FFC, 0x8000); // emulation RESET
    putRomWord(rom, 0x7FFE, 0x8130); // emulation IRQ/BRK
    putRomWord(rom, 0x7FDC, 0xFFFF);
    putRomWord(rom, 0x7FDE, 0x0000);
    int sum = 0;
    for (byte b : rom) {
      sum = (sum + (b & 0xFF)) & 0xFFFF;
    }
    putRomWord(rom, 0x7FDC, sum ^ 0xFFFF);
    putRomWord(rom, 0x7FDE, sum);
    return rom;
  }

  private static final String T18_PROBE_PLUGIN_SRC = """
      package sylph.plugins.t18;

      import java.util.List;
      import java.util.Map;
      import java.util.Set;
      import sylph.plugin.*;

      public final class T18Plugin implements SylphPlugin {
        private PluginContext ctx;
        public String id() { return "t18"; }
        public Set<String> capabilities() { return Set.of(Capabilities.READ, Capabilities.PROBE); }
        public void onLoad(PluginContext ctx) { this.ctx = ctx; }
        public List<PluginTool> tools() {
          return List.of(PluginTool.of("cops", "step over N COPs on a fork", a -> {
            int inPlace = 0, net202 = 0, journalEvents = 0;
            try (ProbeSession p = ctx.openProbe()) {
              p.setJournal(true, true);
              for (int i = 0; i < 3; i++) {
                ProbeResult at = p.run(ProbeStop.create().atOpcode(0x02).maxFrames(5));
                if (!"opcode".equals(at.reason())) break;
                p.clearJournal();
                ProbeResult ret = p.run(ProbeStop.create().stepOver());
                if (ret.returnedInPlace() && ret.returnOpcode() == 0x40) inPlace++;
                if (p.netWramChanges(true).containsKey(0x0202)) net202++;
                journalEvents += p.journal().size();
              }
              ProbeSnapshot s = p.snapshot();
              p.step(500);
              String h1 = p.stateHash();
              p.restore(s);
              p.step(500);
              boolean deterministic = h1.equals(p.stateHash());
              Object tool = ctx.call("sylph_probe", Map.of("op", "list")).get("count");
              return Map.of("in_place", inPlace, "net202", net202, "events", journalEvents,
                  "deterministic", deterministic, "label", p.label(), "tool_count", tool);
            }
          }));
        }
      }
      """;

  private static final String T18B_NO_PROBE_PLUGIN_SRC = """
      package sylph.plugins.t18b;

      import java.util.List;
      import java.util.Map;
      import java.util.Set;
      import sylph.plugin.*;

      public final class T18bPlugin implements SylphPlugin {
        private PluginContext ctx;
        public String id() { return "t18b"; }
        public Set<String> capabilities() { return Set.of(Capabilities.READ, Capabilities.STEP); }
        public void onLoad(PluginContext ctx) { this.ctx = ctx; }
        public List<PluginTool> tools() {
          return List.of(
              PluginTool.of("open", "openProbe without the capability", a -> { ctx.openProbe(); return Map.of(); }),
              PluginTool.of("tool", "sylph_probe without the capability",
                  a -> ctx.call("sylph_probe", Map.of("op", "list"))));
        }
      }
      """;

  @SuppressWarnings("unchecked")
  private static void test18InstructionLevelExecProbes() throws Exception {
    System.out.println("[Test 18/32] Instruction-level exec probes: HookBus, ExecSession, sylph_probe & plugin openProbe...");
    byte[] rom = buildProbeTestRom();
    Snes snes = new Snes();
    snes.loadRom(rom);
    Path kbDir = resolveSylphPath("kb-test18-probe");
    KnowledgeBase kb = new KnowledgeBase(kbDir, "t18game", snes.cart.header.name, snes.cart.header.sha256,
        snes.cart.header.crc32, snes.cart.header.mappingName());
    DebugTracer tracer = new DebugTracer(snes);
    AgentSession session = new AgentSession(snes, tracer, kb);
    session.step(3, null, "compact", false);

    // 1. HookBus: the tracer stays the directly-installed listener; extra listeners coexist with it.
    sylph.debug.HookBus bus = session.hookBus();
    assertTrue(snes.debugHooks == tracer, "HookBus installs a single listener directly (zero overhead)");
    sylph.debug.exec.WriteJournal side = new sylph.debug.exec.WriteJournal(snes, new sylph.debug.exec.InterruptTracker());
    bus.add(side);
    assertTrue(snes.debugHooks == bus, "HookBus dispatches once two listeners are registered");
    session.step(1, null, "compact", false);
    assertTrue(side.size() > 0, "second listener receives callbacks alongside the session tracer");
    bus.remove(side);
    assertTrue(snes.debugHooks == tracer, "removing the extra listener restores direct dispatch");

    // 2. ExecSession on a fork: breakpoints, step over/out for every return shape, journal, NMI context.
    String liveHash = snes.stateHashHex();
    try (sylph.debug.exec.ExecSession ex = sylph.debug.exec.ExecSession.fork(snes)) {
      sylph.debug.exec.RunResult atCop = ex.run(sylph.debug.exec.RunSpec.create().atPc(0x008019).maxFrames(3));
      assertEquals(sylph.debug.exec.StopReason.PC, atCop.reason(), "run atPc stops before $00:8019");
      assertEquals(0x02, atCop.nextOpcode(), "next opcode is COP");
      int incBefore = ex.peek16(0x000202);
      ex.setJournaling(true);
      sylph.debug.exec.RunResult cop = ex.run(sylph.debug.exec.RunSpec.create().stepOver());
      assertEquals(sylph.debug.exec.StopReason.RETURNED, cop.reason(), "step over COP returns");
      assertEquals(0x40, cop.returnOpcode(), "COP handler returned via RTI");
      assertEquals(0x00801B, cop.pc24(), "execution resumes after COP + signature byte");
      assertEquals(cop.entrySp(), cop.cpu().sp(), "RTI restores the starting SP");
      assertEquals(0x1234, cop.cpu().a(), "A preserved across the COP");
      assertEquals(incBefore + 1, ex.peek16(0x000202), "COP handler incremented $0202");
      java.util.Map<Integer, int[]> net = ex.journal().netWramChanges(
          e -> e.context() == sylph.debug.exec.InterruptTracker.Context.MAIN, cop.minSp() + 1, cop.entrySp());
      assertTrue(net.containsKey(0x0202), "net WRAM effect contains the handler write");
      assertTrue(!net.containsKey(cop.entrySp()) && !net.containsKey(cop.entrySp() - 3),
          "net WRAM effect excludes the interrupt frame (stack scratch)");
      ex.step(1); // STA $0200
      sylph.debug.exec.RunResult jsr = ex.run(sylph.debug.exec.RunSpec.create().stepOver());
      assertEquals(0x60, jsr.returnOpcode(), "JSR stepped over via RTS");
      assertEquals(0x008021, jsr.pc24(), "JSR step-over stops after the JSR");
      sylph.debug.exec.RunResult jsl = ex.run(sylph.debug.exec.RunSpec.create().stepOver());
      assertEquals(0x6B, jsl.returnOpcode(), "JSL stepped over via RTL (nested JSR/RTS ignored)");
      assertEquals(0x008025, jsl.pc24(), "JSL step-over stops after the JSL");
      ex.step(1); // JSL $008060
      assertEquals(0x008060, ex.cpu().pc24(), "stepped into the coroutine");
      sylph.debug.exec.RunResult yield = ex.run(sylph.debug.exec.RunSpec.create().stepOver());
      assertEquals(sylph.debug.exec.StopReason.RETURNED, yield.reason(), "step over BRK returns");
      assertEquals(0x6B, yield.returnOpcode(), "PLA;PLA;RTL yield exits via RTL");
      assertEquals(yield.entrySp() + 3, yield.cpu().sp(), "yield ends 3 bytes above the interrupt frame");
      assertEquals(0x008029, yield.pc24(), "yield returns to the JSL caller");
      sylph.debug.exec.RunResult inSub = ex.run(sylph.debug.exec.RunSpec.create().atPc(0x008040).maxFrames(3));
      assertEquals(sylph.debug.exec.StopReason.PC, inSub.reason(), "breakpoint inside SUB1");
      sylph.debug.exec.RunResult out = ex.run(sylph.debug.exec.RunSpec.create().stepOut());
      assertEquals(0x60, out.returnOpcode(), "step out of SUB1 via RTS");
      assertEquals(0x008021, out.pc24(), "step out returns to SUB1's caller");
      ex.journal().clear();
      sylph.debug.exec.RunResult fr = ex.runFrames(2);
      assertEquals(2, fr.framesRun(), "runFrames crosses exactly 2 frame boundaries");
      // A frame ends at vblank start (Snes.runFrame semantics): that frame's NMI is requested there and
      // serviced at the start of the next frame, so 2 boundaries from mid-frame service at least 1 NMI.
      assertTrue(fr.interruptsEntered() >= 1, "NMI serviced while running frames");
      assertTrue(ex.journal().events().stream().anyMatch(e -> e.context() == sylph.debug.exec.InterruptTracker.Context.NMI
          && e.wramIndex() == 0x0206), "NMI handler writes are tagged nmi");
      assertTrue(ex.journal().events().stream().anyMatch(e -> e.kind() == sylph.debug.exec.WriteJournal.Kind.IO_READ
          && (e.address() & 0xFFFF) == 0x4210 && e.context() == sylph.debug.exec.InterruptTracker.Context.NMI),
          "I/O reads are journaled with their context");
      assertTrue(ex.journal().events().stream().anyMatch(e -> e.context() == sylph.debug.exec.InterruptTracker.Context.MAIN
          && e.wramIndex() == 0x0202), "main-loop writes are tagged main");
      sylph.debug.exec.ExecSession.Snapshot snap = ex.snapshot();
      ex.step(777);
      String h1 = ex.stateHash();
      ex.restore(snap);
      ex.step(777);
      assertEquals(h1, ex.stateHash(), "mid-frame snapshot/restore replays bit-identically");
    }
    try (sylph.debug.exec.ExecSession a = sylph.debug.exec.ExecSession.fork(snes);
        sylph.debug.exec.ExecSession b = sylph.debug.exec.ExecSession.fork(snes)) {
      a.runFrames(4);
      for (int i = 0; i < 4; i++) {
        b.snes().runFrame();
      }
      assertEquals(b.stateHash(), a.stateHash(), "instruction-stepped frames are bit-identical to Snes.runFrame()");
    }
    assertEquals(liveHash, snes.stateHashHex(), "exec forks never touch the live machine");
    java.lang.ref.WeakReference<Snes> droppedFork = openAndDropFork(snes);
    for (int i = 0; i < 50 && droppedFork.get() != null; i++) {
      System.gc();
      Thread.sleep(10);
    }
    assertTrue(droppedFork.get() == null, "closed exec forks are collectable (the HookBus registry holds machines weakly)");

    // 3. sylph_probe built-in tool (handles, journal net, snapshot/diff/restore, memory, disasm).
    Map<String, Object> open = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "open", "journal", true));
    String h = String.valueOf(open.get("handle"));
    Map<String, Object> r1 = JsonLinesCli.dispatchTool(session, "sylph_probe",
        Map.of("op", "run", "handle", h, "at_opcode", List.of("02"), "max_frames", 3));
    assertEquals("opcode", r1.get("reason"), "sylph_probe run stops before a COP");
    assertTrue(String.valueOf(r1.get("next")).contains("COP"), "run reports the next instruction's disassembly");
    Map<String, Object> r2 = JsonLinesCli.dispatchTool(session, "sylph_probe",
        Map.of("op", "run", "handle", h, "until", "step_over"));
    assertEquals("returned", r2.get("reason"), "sylph_probe step_over returns");
    assertEquals("RTI", r2.get("return"), "sylph_probe reports the return instruction");
    Map<String, Object> netRes = JsonLinesCli.dispatchTool(session, "sylph_probe",
        Map.of("op", "journal", "handle", h, "action", "net"));
    assertTrue(((List<Map<String, Object>>) netRes.get("net")).stream()
        .anyMatch(r -> ((Number) r.get("index")).intValue() == 0x0202), "journal net lists the COP handler write");
    Map<String, Object> snapRes = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "snapshot", "handle", h));
    String sid = String.valueOf(snapRes.get("snapshot"));
    JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "frames", "handle", h, "count", 2));
    Map<String, Object> diff = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "diff", "handle", h, "snapshot", sid));
    assertTrue(((Number) diff.get("wram_changed")).intValue() > 0, "diff reports WRAM changed since the snapshot");
    Map<String, Object> rest = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "restore", "handle", h, "snapshot", sid));
    assertEquals(snapRes.get("pc"), ((Map<String, Object>) rest.get("cpu")).get("pc"), "restore returns to the snapshot PC");
    JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "write", "handle", h, "address", "$7E:0300", "hex", "DE AD"));
    Map<String, Object> rd = JsonLinesCli.dispatchTool(session, "sylph_probe",
        Map.of("op", "read", "handle", h, "address", "$7E:0300", "length", 2));
    assertEquals("DE AD", rd.get("hex"), "probe write/read round-trips on the fork");
    assertTrue(snes.peek(0x7E0300) != 0xDE, "probe writes do not reach the live machine");
    Map<String, Object> sc = JsonLinesCli.dispatchTool(session, "sylph_probe",
        Map.of("op", "set_cpu", "handle", h, "pc", "$00:8040", "a", "0x4321"));
    assertEquals("$00:8040", ((Map<String, Object>) sc.get("cpu")).get("pc"), "set_cpu moves PC");
    assertEquals(0x4321, ((Map<String, Object>) sc.get("cpu")).get("a"), "set_cpu sets A");
    Map<String, Object> dis = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "disasm", "handle", h, "count", 2));
    assertTrue(String.valueOf(dis.get("lines")).contains("INC $0208"), "probe disasm decodes the fork's code");
    JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "save", "slot", "tmp:t18"));
    Map<String, Object> fromSlot = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "open", "from", "tmp:t18"));
    assertEquals("slot:tmp:t18", fromSlot.get("from"), "probes open from saved slots");
    Map<String, Object> closed = JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "close_all"));
    assertEquals(2, closed.get("closed"), "close_all releases every handle");
    assertEquals(liveHash, snes.stateHashHex(), "sylph_probe never touches the live machine");
    assertTrue(!session.isTainted(), "sylph_probe never taints the live session");

    // 4. Plugins: openProbe with the 'probe' capability; refused without it.
    Path src = kbDir.resolve("plugins/t18/src/sylph/plugins/t18");
    Files.createDirectories(src);
    Files.writeString(src.resolve("T18Plugin.java"), T18_PROBE_PLUGIN_SRC);
    JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "build", "dir", "t18"));
    Map<String, Object> cops = JsonLinesCli.dispatchTool(session, "plugin_t18_cops", Map.of());
    assertEquals(3, cops.get("in_place"), "plugin stepped over 3 COPs that returned via RTI in place");
    assertEquals(3, cops.get("net202"), "plugin net WRAM changes include each COP's $0202 write");
    assertEquals(Boolean.TRUE, cops.get("deterministic"), "plugin ProbeSnapshot restore is deterministic");
    assertEquals("live", cops.get("label"), "ctx.openProbe() forks the live state");
    assertEquals(0, cops.get("tool_count"), "plugins with 'probe' may call sylph_probe");
    Path srcB = kbDir.resolve("plugins/t18b/src/sylph/plugins/t18b");
    Files.createDirectories(srcB);
    Files.writeString(srcB.resolve("T18bPlugin.java"), T18B_NO_PROBE_PLUGIN_SRC);
    JsonLinesCli.dispatchTool(session, "sylph_plugin", Map.of("op", "build", "dir", "t18b"));
    String err1 = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t18b_open", Map.of());
    } catch (RuntimeException e) {
      err1 = String.valueOf(e.getMessage());
    }
    assertTrue(err1 != null && err1.contains("lacks capability 'probe'"), "openProbe refused without the probe capability");
    String err2 = null;
    try {
      JsonLinesCli.dispatchTool(session, "plugin_t18b_tool", Map.of());
    } catch (RuntimeException e) {
      err2 = String.valueOf(e.getMessage());
    }
    assertTrue(err2 != null && err2.contains("lacks capability 'probe'"), "sylph_probe refused to plugins without 'probe'");
    session.plugins().unloadAll();
    assertEquals(liveHash, snes.stateHashHex(), "plugin probes never touch the live machine");

    System.out.println("  -> PASS (HookBus coexistence, COP/JSR/JSL/yield/step-out returns, NMI-tagged journal, "
        + "stepped == runFrame, mid-frame snapshots, sylph_probe tool, plugin openProbe + capability checks)");
    passedTests++;
  }

  private static byte[] buildSyntheticExHiRom(int size, int ramSizeShift, String titleText) {
    byte[] rom = new byte[size];
    int h = 0x40FFC0;
    byte[] title = String.format("%-21s", titleText).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    System.arraycopy(title, 0, rom, h, 21);
    rom[h + 0x15] = 0x35; // FastROM ExHiROM
    rom[h + 0x16] = 0x02; // ROM + RAM + battery
    rom[h + 0x17] = 0x0D; // 8 MB class (6 MiB dumps expand to 8 MiB)
    rom[h + 0x18] = (byte) ramSizeShift;
    rom[h + 0x19] = 0x01;
    rom[h + 0x3C] = 0x00; // RESET -> $8000 (bank $00 -> 0x408000)
    rom[h + 0x3D] = (byte) 0x80;
    rom[h + 0x2A] = 0x40;
    rom[h + 0x2B] = (byte) 0x80;
    rom[0x408000] = 0x78; // SEI
    rom[0x408001] = (byte) 0x80; // BRA -2
    rom[0x408002] = (byte) 0xFE;
    rom[0x408040] = 0x40; // RTI
    rom[h + 0x1C] = (byte) 0xFF;
    rom[h + 0x1D] = (byte) 0xFF;
    rom[h + 0x1E] = 0x00;
    rom[h + 0x1F] = 0x00;
    int sum = CartHeader.computeSnesChecksum(rom);
    int comp = sum ^ 0xFFFF;
    rom[h + 0x1C] = (byte) (comp & 0xFF);
    rom[h + 0x1D] = (byte) ((comp >>> 8) & 0xFF);
    rom[h + 0x1E] = (byte) (sum & 0xFF);
    rom[h + 0x1F] = (byte) ((sum >>> 8) & 0xFF);
    return rom;
  }

  private static byte[] buildSyntheticHiRomWithSram(int size, int ramSizeShift, String titleText) {
    byte[] rom = buildSyntheticHiRom(size, titleText);
    int h = 0xFFC0;
    rom[h + 0x16] = 0x02; // ROM + RAM + battery
    rom[h + 0x17] = (byte) (size >= 0x400000 ? 0x0C : 0x0B);
    rom[h + 0x18] = (byte) ramSizeShift;
    rom[h + 0x1C] = (byte) 0xFF;
    rom[h + 0x1D] = (byte) 0xFF;
    rom[h + 0x1E] = 0x00;
    rom[h + 0x1F] = 0x00;
    int sum = CartHeader.computeSnesChecksum(rom);
    int comp = sum ^ 0xFFFF;
    rom[h + 0x1C] = (byte) (comp & 0xFF);
    rom[h + 0x1D] = (byte) ((comp >>> 8) & 0xFF);
    rom[h + 0x1E] = (byte) (sum & 0xFF);
    rom[h + 0x1F] = (byte) ((sum >>> 8) & 0xFF);
    return rom;
  }

  private static void test19ExHiromAndSaveStateCartridgeCompat() throws Exception {
    System.out.println("[Test 19/32] ExHiROM SRAM & romOffsetToCpuAddress, plus SaveState.load allowRomMismatch...");

    // 1. ExHiROM 6 MiB with 8 KiB SRAM: SRAM is mapped ONLY in $80..$BF:$6000..$7FFF.
    byte[] ex6m = buildSyntheticExHiRom(0x600000, 0x03, "SYLPH EXHIROM TEST");
    ex6m[0x001234] = 0x11;
    ex6m[0x401234] = 0x22;
    ex6m[0x5F1234] = 0x33;
    Snes exSnes = new Snes();
    exSnes.loadRom(ex6m);
    assertEquals(CartHeader.TYPE_EXHIROM, exSnes.cart.type, "6 MiB ROM parsed as ExHiROM");
    assertEquals(8192, exSnes.cart.ramSize, "ExHiROM SRAM size is 8 KiB");
    assertEquals(0x800000, exSnes.cart.romSize, "ExHiROM 6 MiB expands to 8 MiB bus image");

    exSnes.cart.write(0xB0, 0x6000, 0xA5);
    exSnes.cart.write(0x80, 0x6001, 0x5A);
    exSnes.cart.write(0xBF, 0x7FFF, 0x3C);
    assertEquals(0xA5, exSnes.cart.read(0x80, 0x6000), "$80:6000 mirrors $B0:6000 SRAM");
    assertEquals(0x5A, exSnes.cart.read(0xB0, 0x6001), "$B0:6001 reads SRAM written at $80:6001");
    assertEquals(0x3C, exSnes.cart.read(0x80, 0x7FFF), "$80:7FFF mirrors $BF:7FFF SRAM");

    // $00..$3F:$6000..$7FFF must NOT reach SRAM in ExHiROM (writes ignored, reads open bus).
    exSnes.cart.write(0x30, 0x6000, 0xEE);
    exSnes.cart.write(0x00, 0x6001, 0xEE);
    exSnes.cart.write(0x3F, 0x7FFF, 0xEE);
    assertEquals(0xA5, exSnes.cart.read(0xB0, 0x6000), "$30:6000 write must not modify ExHiROM SRAM");
    assertEquals(0x5A, exSnes.cart.read(0x80, 0x6001), "$00:6001 write must not modify ExHiROM SRAM");
    assertEquals(0x3C, exSnes.cart.read(0xBF, 0x7FFF), "$3F:7FFF write must not modify ExHiROM SRAM");
    exSnes.openBus = 0x77;
    assertEquals(0x77, exSnes.cart.read(0x30, 0x6000), "$30:6000 read returns open bus in ExHiROM");
    assertEquals(0x77, exSnes.cart.read(0x00, 0x6000), "$00:6000 read returns open bus in ExHiROM");
    assertEquals(0x77, exSnes.cart.read(0x3F, 0x7FFF), "$3F:7FFF read returns open bus in ExHiROM");
    assertEquals(-1, exSnes.cart.toBusRomOffset(0xB0, 0x6000), "$B0:6000 is not ROM");
    assertEquals(-1, exSnes.cart.toBusRomOffset(0x30, 0x6000), "$30:6000 is not ROM");

    // 32 KiB ExHiROM SRAM splits across $B0..$B3 while leaving $30..$33 open bus.
    Snes ex32k = new Snes();
    ex32k.loadRom(buildSyntheticExHiRom(0x600000, 0x05, "SYLPH EXHIROM 32K"));
    ex32k.cart.write(0xB0, 0x6000, 0x12);
    ex32k.cart.write(0xB1, 0x6000, 0x34);
    assertEquals(0x12, ex32k.cart.read(0xB0, 0x6000), "32 KiB SRAM bank 0 at $B0:6000");
    assertEquals(0x34, ex32k.cart.read(0xB1, 0x6000), "32 KiB SRAM bank 1 at $B1:6000");
    ex32k.openBus = 0x66;
    assertEquals(0x66, ex32k.cart.read(0x31, 0x6000), "$31:6000 remains open bus with 32 KiB SRAM");

    // Standard HiROM still maps $30:6000 and $B0:6000 to SRAM.
    byte[] hi2m = buildSyntheticHiRomWithSram(0x200000, 0x03, "SYLPH HIROM 2M");
    Snes hiSnes = new Snes();
    hiSnes.loadRom(hi2m);
    assertEquals(CartHeader.TYPE_HIROM, hiSnes.cart.type, "2 MiB ROM parsed as HiROM");
    hiSnes.cart.write(0x30, 0x6000, 0xC3);
    assertEquals(0xC3, hiSnes.cart.read(0xB0, 0x6000), "HiROM $30:6000 mirrors $B0:6000 SRAM");

    // 2. ExHiROM romOffsetToCpuAddress for both halves and WRAM-shadowed $7E/$7F windows.
    int[][] exMappings = {
      {0x000000, 0xC00000},
      {0x001234, 0xC01234},
      {0x3FFFFF, 0xFFFFFF},
      {0x400000, 0x400000},
      {0x401234, 0x401234},
      {0x40FFC0, 0x40FFC0},
      {0x5F1234, 0x5F1234},
      {0x7DFFFF, 0x7DFFFF},
      {0x7E8000, 0x3E8000},
      {0x7EFFFF, 0x3EFFFF},
      {0x7F8000, 0x3F8000},
      {0x7FFFFF, 0x3FFFFF},
    };
    for (int[] pair : exMappings) {
      int off = pair[0];
      int expectedCpu = pair[1];
      int actualCpu = exSnes.cart.romOffsetToCpuAddress(off);
      assertEquals(expectedCpu, actualCpu,
          String.format("ExHiROM romOffsetToCpuAddress(0x%06X)", off));
      assertEquals(off, exSnes.cart.toBusRomOffset((actualCpu >>> 16) & 0xFF, actualCpu & 0xFFFF),
          String.format("ExHiROM round-trip toBusRomOffset(0x%06X)", actualCpu));
    }
    for (int shadowed : new int[] {0x7E0000, 0x7E7FFF, 0x7F0000, 0x7F7FFF}) {
      assertEquals(-1, exSnes.cart.romOffsetToCpuAddress(shadowed),
          String.format("ExHiROM WRAM-shadowed offset 0x%06X returns -1", shadowed));
    }
    assertEquals(0x11, exSnes.cart.read(0xC0, 0x1234), "ExHiROM lower-half marker");
    assertEquals(0x22, exSnes.cart.read(0x40, 0x1234), "ExHiROM upper-half marker $40:1234");
    assertEquals(0x33, exSnes.cart.read(0x5F, 0x1234), "ExHiROM upper-half marker $5F:1234");

    // 3. SaveState.load / ExecSession.fromState / sylph_state cartridge compatibility.
    hiSnes.reset(true);
    hiSnes.runFrame();
    hiSnes.poke(0x7E0200, 0x42);
    hiSnes.cart.write(0x30, 0x6005, 0x99);
    byte[] state2m = sylph.core.SaveState.save(hiSnes);

    // Same-size modified ROM loads under default strict mode.
    byte[] hi2mMod = hi2m.clone();
    hi2mMod[0x100000] = 0x55;
    Snes hi2mModSnes = new Snes();
    hi2mModSnes.loadRom(hi2mMod);
    sylph.core.SaveState.load(hi2mModSnes, state2m);
    assertEquals(0x42, hi2mModSnes.peek(0x7E0200), "same-size modified ROM loads state strictly");

    // Expanded 4 MiB HiROM: rejected strictly with clear diagnostics, accepted with allowRomMismatch=true.
    byte[] hi4m = buildSyntheticHiRomWithSram(0x400000, 0x03, "SYLPH HIROM 4M");
    hi4m[0x300000] = (byte) 0xAB;
    Snes hi4mSnes = new Snes();
    hi4mSnes.loadRom(hi4m);
    String strictErr = null;
    try {
      sylph.core.SaveState.load(hi4mSnes, state2m);
    } catch (IllegalArgumentException e) {
      strictErr = e.getMessage();
    }
    assertTrue(strictErr != null
        && strictErr.startsWith("Save state does not match loaded cartridge")
        && strictErr.contains("2097152") && strictErr.contains("4194304"),
        "strict SaveState.load rejects 2M->4M with saved/loaded romSize diagnostic: " + strictErr);

    sylph.core.SaveState.load(hi4mSnes, state2m, true);
    assertEquals(0x400000, hi4mSnes.cart.romSize, "allowRomMismatch preserves loaded 4 MiB romSize");
    assertEquals(CartHeader.TYPE_HIROM, hi4mSnes.cart.type, "allowRomMismatch preserves cartType");
    assertEquals(0x42, hi4mSnes.peek(0x7E0200), "allowRomMismatch restores WRAM");
    assertEquals(0x99, hi4mSnes.cart.read(0x30, 0x6005), "allowRomMismatch restores SRAM");

    // ExecSession.fromState / restoreState forward allowRomMismatch.
    boolean exStrictFailed = false;
    try (sylph.debug.exec.ExecSession exStrict = sylph.debug.exec.ExecSession.fromState(hi4mSnes, state2m)) {
      throw new AssertionError("Expected IllegalArgumentException, got " + exStrict);
    } catch (IllegalArgumentException e) {
      exStrictFailed = true;
    }
    assertTrue(exStrictFailed, "ExecSession.fromState rejects 2M->4M by default");
    try (sylph.debug.exec.ExecSession ex4m = sylph.debug.exec.ExecSession.fromState(hi4mSnes, state2m, true)) {
      assertEquals(0x42, ex4m.snes().peek(0x7E0200), "ExecSession.fromState(..., true) restores WRAM");
      assertEquals(0xAB, ex4m.snes().cart.read(0xF0, 0x0000), "ExecSession fork keeps expanded 4 MiB ROM");
      ex4m.snes().poke(0x7E0200, 0x00);
      ex4m.restoreState(state2m, true);
      assertEquals(0x42, ex4m.snes().peek(0x7E0200), "ExecSession.restoreState(..., true) restores WRAM");
    }

    // Mapper upgrade (2 MiB HiROM -> 6 MiB ExHiROM, same 8 KiB SRAM) works with allowRomMismatch=true.
    sylph.core.SaveState.load(exSnes, state2m, true);
    assertEquals(CartHeader.TYPE_EXHIROM, exSnes.cart.type, "HiROM->ExHiROM keeps ExHiROM cartType");
    assertEquals(0x800000, exSnes.cart.romSize, "HiROM->ExHiROM keeps 8 MiB bus romSize");
    assertEquals(0x99, exSnes.cart.read(0xB0, 0x6005), "HiROM->ExHiROM restores SRAM at $B0:6005");

    // SRAM size mismatch (8 KiB -> 32 KiB) is ALWAYS rejected even when allowRomMismatch=true.
    Snes hi2m32k = new Snes();
    hi2m32k.loadRom(buildSyntheticHiRomWithSram(0x200000, 0x05, "SYLPH HIROM 32K"));
    String sramErr = null;
    try {
      sylph.core.SaveState.load(hi2m32k, state2m, true);
    } catch (IllegalArgumentException e) {
      sramErr = e.getMessage();
    }
    assertTrue(sramErr != null && sramErr.contains("8192") && sramErr.contains("32768"),
        "SRAM size mismatch is rejected even with allowRomMismatch=true: " + sramErr);

    // sylph_state import honors allow_rom_mismatch (default false).
    Path stateFile = testWorkDir.resolve("t19_2m.state");
    Files.write(stateFile, state2m);
    AgentSession sess4m = new AgentSession(hi4mSnes, new DebugTracer(hi4mSnes), null);
    hi4mSnes.poke(0x7E0200, 0x00);
    boolean importStrictFailed = false;
    try {
      JsonLinesCli.dispatchTool(sess4m, "sylph_state", Map.of("op", "import", "path", stateFile.toString()));
    } catch (IllegalArgumentException e) {
      importStrictFailed = true;
    }
    assertTrue(importStrictFailed, "sylph_state import rejects 2M->4M by default");
    JsonLinesCli.dispatchTool(sess4m, "sylph_state",
        Map.of("op", "import", "path", stateFile.toString(), "allow_rom_mismatch", true));
    assertEquals(0x42, hi4mSnes.peek(0x7E0200), "sylph_state import with allow_rom_mismatch=true loads state");

    System.out.println("  -> PASS (ExHiROM SRAM $80..$BF only, romOffsetToCpuAddress >= 0x400000 + WRAM shadow, "
        + "SaveState/ExecSession/sylph_state allowRomMismatch + SRAM guard)");
    passedTests++;
  }

  private static void test20PpuColorMathBrightnessAndApuClock() {
    System.out.println("[Test 20/32] PPU color-math halfColor+clip, 5-bit brightness scaling, and APU clock ratio...");
    Snes snes = new Snes();
    snes.reset(true);
    sylph.core.Ppu ppu = snes.ppu;
    ppu.renderEnabled = true;

    // 1. Half-color math vs. CGWSEL clip-to-black on backdrop (mainLayer=5).
    // Backdrop = (10, 10, 10), fixed color = (20, 20, 30), brightness = 15, no BG/OBJ enabled.
    ppu.write(0x00, 0x0F); // INIDISP: br=15, forcedBlank=false
    ppu.write(0x2C, 0x00); // TM: no BG/OBJ on main screen -> backdrop (layer 5)
    ppu.write(0x2D, 0x00); // TS: no BG/OBJ on subscreen -> backdrop (layer 5)
    ppu.cgram[0] = (10 << 10) | (10 << 5) | 10;
    ppu.write(0x32, 0x20 | 20); // COLDATA R=20
    ppu.write(0x32, 0x40 | 20); // COLDATA G=20
    ppu.write(0x32, 0x80 | 30); // COLDATA B=30
    ppu.write(0x31, 0x40 | 0x20); // CGADSUB: add, halfColor=true, enable backdrop (bit 5)

    // Unclipped (clipMode=0), fixed color (addSubscreen=false): (10+20)/2=15, (10+30)/2=20 -> 0x7B7BA5.
    ppu.write(0x30, 0x00);
    ppu.runLine(1);
    assertEquals(0xFF7B7BA5, ppu.argbFrameBuffer[0], "unclipped half-color backdrop+fixed");

    // Always clipped (clipMode=3), fixed color: halving suppressed -> (0+20, 0+20, 0+30) -> 0xA5A5F7.
    ppu.write(0x30, 0xC0);
    ppu.runLine(1);
    assertEquals(0xFFA5A5F7, ppu.argbFrameBuffer[0], "clipped half-color must NOT divide by 2");

    // Windowed clip (clipMode=2 inside color window W1=[10..20]).
    ppu.write(0x25, 0x20); // WOBJSEL: enable W1 on color window (bits 4-5 = 10 -> bit 5)
    ppu.write(0x26, 10);   // WH0
    ppu.write(0x27, 20);   // WH1
    ppu.write(0x2B, 0x00); // WOBJLOG: OR
    ppu.write(0x30, 0x80); // clipMode=2 (clip inside color window)
    ppu.runLine(1);
    assertEquals(0xFF7B7BA5, ppu.argbFrameBuffer[5], "outside clip window stays halved");
    assertEquals(0xFFA5A5F7, ppu.argbFrameBuffer[15], "inside clip window suppresses half-color");

    // Clipped + math prevented (preventMathMode=3): pure black.
    ppu.write(0x30, 0xF0);
    ppu.runLine(1);
    assertEquals(0xFF000000, ppu.argbFrameBuffer[0], "clipped with math prevented is black");

    // Unclipped + addSubscreen=true with transparent subscreen backdrop (secondLayer=5): no halving, clamp to 31.
    ppu.write(0x30, 0x02);
    ppu.runLine(1);
    assertEquals(0xFFF7F7FF, ppu.argbFrameBuffer[0], "addSubscreen transparent backdrop skips halving");

    // 2. INIDISP 5-bit-first master brightness scaling: (c * br) / 15 then (c5 << 3) | (c5 >>> 2).
    ppu.write(0x30, 0x00);
    ppu.write(0x31, 0x00);
    ppu.cgram[0] = (31 << 10) | (19 << 5) | 10; // R=10, G=19, B=31
    for (int br = 0; br <= 15; br++) {
      ppu.write(0x00, br);
      ppu.runLine(1);
      int r5 = (10 * br) / 15;
      int g5 = (19 * br) / 15;
      int b5 = (31 * br) / 15;
      int exp = 0xFF000000
          | (((r5 << 3) | (r5 >>> 2)) << 16)
          | (((g5 << 3) | (g5 >>> 2)) << 8)
          | ((b5 << 3) | (b5 >>> 2));
      assertEquals(exp, ppu.argbFrameBuffer[0], "5-bit brightness scaling for br=" + br);
    }

    // 3. NTSC/PAL SPC700 master-clock ratio (using real 21,477,272 Hz and 21,281,370 Hz clocks).
    Snes ntsc = new Snes();
    ntsc.palTiming = false;
    ntsc.ppu.renderEnabled = false;
    ntsc.reset(true);
    ntsc.runCycles(1_000_000);
    double ntscExpected = ((32040.0 * 32.0) / 21_477_272.0) * ntsc.cycles;
    assertTrue(ntsc.cycles >= 1_000_000 && Math.abs(ntsc.apuCatchupCycles - ntscExpected) < 1.0,
        "NTSC APU cycles mismatch: got=" + ntsc.apuCatchupCycles + " exp=" + ntscExpected);

    Snes pal = new Snes();
    pal.palTiming = true;
    pal.ppu.renderEnabled = false;
    pal.reset(true);
    pal.runCycles(1_000_000);
    double palExpected = ((32040.0 * 32.0) / 21_281_370.0) * pal.cycles;
    assertTrue(pal.cycles >= 1_000_000 && Math.abs(pal.apuCatchupCycles - palExpected) < 1.0,
        "PAL APU cycles mismatch: got=" + pal.apuCatchupCycles + " exp=" + palExpected);

    System.out.println("  -> PASS (halfColor+clip suppressed, windowed clip, 5-bit brightness 0..15, NTSC/PAL APU ratio)");
    passedTests++;
  }

  private static void test21PlayModeStreamCodecAndVersion() throws Exception {
    System.out.println("[Test 21/32] Play Mode v2 (LZ4 Codec, /api/play/control, /api/play/input, /api/play/stream) & Version...");

    // 1. Version file matches embedded SylphVersion resource.
    String root = System.getProperty("sylph.root", ".");
    Path verFile = Path.of(root).resolve("VERSION");
    if (Files.isRegularFile(verFile)) {
      assertEquals(Files.readString(verFile).trim(), sylph.core.SylphVersion.current(), "SylphVersion matches VERSION file");
    }

    // 2. LZ4 compressor lossless round-trip across repetitive & pseudo-random tile data.
    byte[] src = new byte[256 * 224];
    for (int i = 0; i < src.length; i++) {
      src[i] = (i % 97 < 60) ? (byte) (i & 7) : (byte) ((i * 31 + 17) & 0xFF);
    }
    int[] hash = new int[16384];
    byte[] comp = new byte[src.length * 2];
    int compLen = WebServer.lz4Compress(src, src.length, hash, comp);
    assertTrue(compLen > 0 && compLen < src.length, "LZ4 compressed structured buffer: " + compLen);
    byte[] decoded = lz4DecompressTest(comp, compLen, src.length);
    assertTrue(java.util.Arrays.equals(src, decoded), "LZ4 round-trip must be 100% lossless");

    // 3. Live HTTP Play Mode stream + input + control endpoints on ephemeral port 0.
    byte[] rom = HomebrewRomBuilder.buildRomBytes();
    Snes snes = new Snes();
    snes.loadRom(rom);
    DebugTracer tracer = new DebugTracer(snes);
    KnowledgeBase kb = new KnowledgeBase(
        testWorkDir.resolve("kb-play-test"), "play-test",
        snes.cart.header.name, snes.cart.header.sha256, snes.cart.header.crc32, snes.cart.header.mappingName());
    AgentSession session = new AgentSession(snes, tracer, kb);
    session.step(0, "Start^1, -*10", null, false);

    ViewerTap tap = new ViewerTap(60);
    session.setFrameListener(tap::onFrameCompleted);
    session.setRenderDemand(tap::wantsFrame);
    tap.onFrameCompleted(session, true);

    try (WebServer web = new WebServer(tap, session, 0)) {
      web.start();
      String base = "http://127.0.0.1:" + web.port();
      HttpClient http = HttpClient.newHttpClient();

      // Update live joypad mask (lock-free endpoint).
      HttpResponse<String> inResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/input"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"p1_mask\":128,\"p2_mask\":0}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, inResp.statusCode(), "/api/play/input status");
      Map<String, Object> inMap = JsonUtil.parseObject(inResp.body());
      assertEquals(128, ((Number) inMap.get("p1_mask")).intValue(), "p1_mask updated");

      // Start Play Mode and read initial + live SYLP binary packets from /api/play/stream.
      HttpResponse<String> startResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/control"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"running\":true,\"fps\":60,\"audio\":true}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, startResp.statusCode(), "/api/play/control start status");
      assertEquals(Boolean.TRUE, JsonUtil.parseObject(startResp.body()).get("running"), "play loop started");

      HttpResponse<java.io.InputStream> streamResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/stream?vfps=60")).GET().build(),
          HttpResponse.BodyHandlers.ofInputStream());
      assertEquals(200, streamResp.statusCode(), "/api/play/stream status");
      int packetsRead = 0;
      boolean sawVideoPayload = false;
      boolean sawAudioPayload = false;
      boolean sawRunningFlag = false;
      try (java.io.InputStream is = streamResp.body()) {
        for (int p = 0; p < 4; p++) {
          byte[] hdr = is.readNBytes(20);
          assertEquals(20, hdr.length, "SYLP 20-byte packet header");
          int magic = le32(hdr, 0);
          assertEquals(0x504C5953, magic, "SYLP magic header");
          int flags = le32(hdr, 8);
          int codec = (flags >>> 16) & 0x0F;
          assertTrue(codec >= 0 && codec <= 4, "valid Play Mode codec=" + codec);
          if ((flags & WebServer.FLAG_PLAY_RUNNING) != 0) sawRunningFlag = true;
          int vidLen = le32(hdr, 12);
          int audLen = le32(hdr, 16);
          byte[] payload = is.readNBytes(vidLen + audLen);
          assertEquals(vidLen + audLen, payload.length, "SYLP packet payload bytes");
          if (vidLen > 0) sawVideoPayload = true;
          if (audLen > 0) sawAudioPayload = true;
          packetsRead++;
        }

        // Read-only /api/tool calls (e.g. sylph_state op=list) must NOT pause Play Mode.
        HttpResponse<String> listResp = http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_state\",\"args\":{\"op\":\"list\"}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listResp.statusCode(), "read-only tool status");
        Map<String, Object> ctrlDuring = JsonUtil.parseObject(http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/play/control")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(Boolean.TRUE, ctrlDuring.get("running"), "read-only tool keeps Play Mode running");

        // Save an earlier checkpoint while running, then advance a few frames and verify a
        // state-mutating /api/tool call (sylph_state op=load) pauses Play Mode, keeps the
        // parked frame frozen, clears stale rewind history, and emits a paused SYLP packet.
        http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_state\",\"args\":{\"op\":\"save\",\"slot\":\"tmp:play_park\"}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        Thread.sleep(60);

        HttpResponse<String> loadResp = http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_state\",\"args\":{\"op\":\"load\",\"slot\":\"tmp:play_park\"}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, loadResp.statusCode(), "sylph_state load status");
        Map<String, Object> loadJson = JsonUtil.parseObject(loadResp.body());
        assertEquals(Boolean.TRUE, loadJson.get("ok"), "sylph_state load ok");
        @SuppressWarnings("unchecked")
        int parkedFrame = ((Number) ((Map<String, Object>) loadJson.get("result")).get("frame")).intValue();

        Map<String, Object> ctrlAfterLoad = JsonUtil.parseObject(http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/play/control")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(Boolean.FALSE, ctrlAfterLoad.get("running"), "sylph_state load auto-pauses Play Mode");

        // Wait 80ms with stream STILL open: emulator must stay parked at exact loaded frame.
        Thread.sleep(80);
        Map<String, Object> statusAfterWait = JsonUtil.parseObject(http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/status")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(parkedFrame, ((Number) statusAfterWait.get("frame")).intValue(),
            "Play Mode stays parked at exact frame after sylph_state load");

        // Stale rewind/scrub history from before load must be cleared (scrub cannot jump back).
        Map<String, Object> scrubResp = JsonUtil.parseObject(http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_state\",\"args\":{\"op\":\"scrub\",\"delta\":-6}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(Boolean.FALSE, scrubResp.get("ok"), "scrub after load fails cleanly because stale history was cleared");

        // Drain queued stream packets until we observe the paused static packet (FLAG_PLAY_RUNNING == 0).
        boolean sawPausedPacket = false;
        for (int p = 0; p < 128; p++) {
          byte[] hdr = is.readNBytes(20);
          assertEquals(20, hdr.length, "SYLP drain header");
          int flags = le32(hdr, 8);
          int fNo = le32(hdr, 4);
          int vidLen = le32(hdr, 12);
          int audLen = le32(hdr, 16);
          is.readNBytes(vidLen + audLen);
          if ((flags & WebServer.FLAG_PLAY_RUNNING) == 0 && fNo == parkedFrame) {
            sawPausedPacket = true;
            break;
          }
        }
        assertTrue(sawPausedPacket, "Play Mode stream delivered paused packet with FLAG_PLAY_RUNNING=0 at parkedFrame");

        // Restart Play Mode, verify sylph_step also auto-pauses Play Mode cleanly.
        http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/play/control"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"running\":true}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        HttpResponse<String> stepResp = http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/tool"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"tool\":\"sylph_step\",\"args\":{\"timeline\":\"-*2\"}}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
        assertEquals(200, stepResp.statusCode(), "sylph_step status");
        Map<String, Object> ctrlAfterStep = JsonUtil.parseObject(http.send(
            HttpRequest.newBuilder(URI.create(base + "/api/play/control")).GET().build(),
            HttpResponse.BodyHandlers.ofString()).body());
        assertEquals(Boolean.FALSE, ctrlAfterStep.get("running"), "sylph_step auto-pauses Play Mode");
      }
      assertTrue(packetsRead >= 4 && sawVideoPayload && sawAudioPayload && sawRunningFlag,
          "expected >=4 SYLP packets with video, audio & FLAG_PLAY_RUNNING");

      // Disconnecting the last stream client must clear held input masks immediately.
      http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/input"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"p1_mask\":256}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      HttpResponse<java.io.InputStream> discStream = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/stream?vfps=60")).GET().build(),
          HttpResponse.BodyHandlers.ofInputStream());
      discStream.body().readNBytes(20);
      discStream.body().close();
      // Wait briefly for server handler finally block to observe client close (forced via stop).
      HttpResponse<String> stopResp = http.send(
          HttpRequest.newBuilder(URI.create(base + "/api/play/control"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString("{\"running\":false}"))
              .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(200, stopResp.statusCode(), "/api/play/control stop status");
      Map<String, Object> stopMap = JsonUtil.parseObject(stopResp.body());
      assertEquals(Boolean.FALSE, stopMap.get("running"), "play loop stopped");
      assertEquals(0, ((Number) stopMap.get("p1_mask")).intValue(), "p1_mask cleared on stop");

      // 4. Verify web UI Play Mode bundle uses server active_slot and does not bypass ROM checks.
      String html = http.send(
          HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
          HttpResponse.BodyHandlers.ofString()).body();
      assertTrue(html.contains("d.result.active_slot"), "Play Mode slot selector prefers server active_slot");
      assertTrue(!html.contains("allow_rom_mismatch: true"), "Play Mode Load must not blindly bypass ROM mismatch checks");
      assertTrue(html.contains("document.hidden") && html.contains("setLivePlayRunning(false)"),
          "Play Mode UI auto-pauses when browser tab is hidden");
    }

    // 5. Verify stepLivePlayFrame is bit-exact deterministic with sylph_step.
    Snes detA = new Snes();
    detA.loadRom(rom);
    AgentSession sessA = new AgentSession(detA, new DebugTracer(detA), null);
    Snes detB = new Snes();
    detB.loadRom(rom);
    AgentSession sessB = new AgentSession(detB, new DebugTracer(detB), null);
    sessA.step(0, "Start^1, -*5", null, false);
    sessB.step(0, "Start^1, -*5", null, false);
    for (int f = 0; f < 30; f++) {
      sessA.stepLivePlayFrame(0, 0, true, (f % 15) == 0);
      sessB.step(1, null, null, false);
    }
    assertEquals(detB.stateHashHex(), detA.stateHashHex(), "stepLivePlayFrame must be bit-identical to sylph_step");

    // 6. Verify V=Select / N=Start ergonomic keybinding swap & Gameplay Video/GIF Recorder UI+encoder hooks.
    String wbJs = Files.readString(resolveRepoFile("sylph-web/src/main/resources/sylph/web/workbench.js"));
    String wbHtml = Files.readString(resolveRepoFile("sylph-web/src/main/resources/sylph/web/workbench.html"));
    assertTrue(wbJs.contains("KeyV: 'Select'"), "workbench.js maps KeyV -> Select");
    assertTrue(wbJs.contains("KeyN: 'Start'"), "workbench.js maps KeyN -> Start");
    assertTrue(!wbJs.contains("KeyV: 'Start'") && !wbJs.contains("KeyN: 'Select'"),
        "workbench.js does not retain old V=Start / N=Select mapping");
    assertTrue(wbHtml.contains("<b>V</b> Select") && wbHtml.contains("<b>N</b> Start"),
        "workbench.html on-screen keycap legend shows V=Select and N=Start");
    assertTrue(wbHtml.contains("id=\"btnPlayRec\"") && wbHtml.contains("id=\"btnTopRec\"")
        && wbHtml.contains("id=\"recExportModal\""),
        "workbench.html exposes Rec buttons in Play Mode & Workbench plus export modal");
    assertTrue(wbJs.contains("SylphGifEncoder") && wbJs.contains("MediaRecorder")
        && wbJs.contains("function toggleRecording()") && wbJs.contains("function downloadRecordedVideo()")
        && wbJs.contains("async function exportRecordedGif()"),
        "workbench.js exposes Gameplay Recorder (.webm/.mp4 + pure-JS GIF89a)");

    System.out.println("  -> PASS (SylphVersion=" + sylph.core.SylphVersion.current()
        + ", LZ4 lossless, /api/play stream + FLAG_PLAY_RUNNING, V=Select/N=Start, Video/GIF89a recorder & determinism verified)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test22ReversePointerTableFinder() throws Exception {
    System.out.println("[Test 22/32] Reverse Pointer-Table Finder (abs24, bank16, split24, offset24, provenance & apply)...");

    // 1. Build a 2 MiB HiROM with valid header + all 4 pointer table formats
    int hiSize = 2 * 1024 * 1024;
    byte[] hiRom = new byte[hiSize];
    // Fill with non-zero, non-0xFF deterministic noise that won't accidentally form valid tables
    for (int i = 0; i < hiSize; i++) {
      hiRom[i] = (byte) ((i * 73 + 0x5A) & 0xFF);
    }
    // Clear padding sentinels around our test tables
    java.util.Arrays.fill(hiRom, 0x0101E0, 0x010240, (byte) 0x00);
    java.util.Arrays.fill(hiRom, 0x0200E0, 0x020140, (byte) 0x00);
    java.util.Arrays.fill(hiRom, 0x0303E0, 0x030440, (byte) 0x00);
    java.util.Arrays.fill(hiRom, 0x040000 - 32, 0x040040, (byte) 0x00);
    java.util.Arrays.fill(hiRom, 0x0500E0, 0x050140, (byte) 0x00);

    // Valid HiROM header at 0xFFC0
    int hdr = 0xFFC0;
    String title = "SYLPH PTR TEST HIROM ";
    for (int i = 0; i < 21; i++) hiRom[hdr + i] = (byte) title.charAt(i);
    hiRom[hdr + 0x15] = 0x31; // Fast HiROM
    hiRom[hdr + 0x16] = 0x00; // ROM only
    hiRom[hdr + 0x17] = 0x0B; // 2 MiB
    hiRom[hdr + 0x18] = 0x00; // 0 SRAM
    hiRom[hdr + 0x1C] = 0x00;
    hiRom[hdr + 0x1D] = 0x00;
    hiRom[hdr + 0x1E] = (byte) 0xFF;
    hiRom[hdr + 0x1F] = (byte) 0xFF;
    // Reset vector at 0xFFFC -> $8000, minimal STP/BRA loop at 0x8000
    hiRom[0xFFFC] = 0x00;
    hiRom[0xFFFD] = (byte) 0x80;
    hiRom[0x8000] = (byte) 0x80; // BRA -2
    hiRom[0x8001] = (byte) 0xFE;

    // Table A: abs24 at 0x010200 (8 entries -> 0x010200..0x010217) pointing into banks $C4..$C7
    int[] abs24Targets = {
      0x041000, 0x042400, 0x045800, 0x051200, 0x058000, 0x062000, 0x06A400, 0x071800
    };
    for (int i = 0; i < abs24Targets.length; i++) {
      int t = abs24Targets[i];
      int p = 0x010200 + i * 3;
      hiRom[p] = (byte) (t & 0xFF);
      hiRom[p + 1] = (byte) ((t >>> 8) & 0xFF);
      hiRom[p + 2] = (byte) (0xC0 | ((t >>> 16) & 0x3F));
    }

    // Table B: bank16 at 0x020100 (6 entries -> 0x020100..0x02010B) pointing into same bank $C2
    int[] bank16Targets = {
      0x021000, 0x022200, 0x023800, 0x025100, 0x027400, 0x029C00
    };
    for (int i = 0; i < bank16Targets.length; i++) {
      int t = bank16Targets[i];
      int p = 0x020100 + i * 2;
      hiRom[p] = (byte) (t & 0xFF);
      hiRom[p + 1] = (byte) ((t >>> 8) & 0xFF);
    }

    // Table C: split24 (lo[8], hi[8], bank[8]) at 0x030400..0x030417 pointing into banks $C6..$C7
    int[] split24Targets = {
      0x061010, 0x061820, 0x062430, 0x063840, 0x070450, 0x071260, 0x072870, 0x074080
    };
    for (int i = 0; i < split24Targets.length; i++) {
      int t = split24Targets[i];
      hiRom[0x030400 + i] = (byte) (t & 0xFF);
      hiRom[0x030408 + i] = (byte) ((t >>> 8) & 0xFF);
      hiRom[0x030410 + i] = (byte) (0xC0 | ((t >>> 16) & 0x3F));
    }

    // Table D: offset24 (table_start relative) at 0x040000..0x040011 (6 entries)
    int[] off24Rel = {0x000018, 0x000200, 0x000680, 0x000B40, 0x001300, 0x001E00};
    for (int i = 0; i < off24Rel.length; i++) {
      int v = off24Rel[i];
      int p = 0x040000 + i * 3;
      hiRom[p] = (byte) (v & 0xFF);
      hiRom[p + 1] = (byte) ((v >>> 8) & 0xFF);
      hiRom[p + 2] = (byte) ((v >>> 16) & 0xFF);
    }

    // Table E: offset24 (bank_start relative) at 0x050100..0x05010E (5 entries, base = 0x050000)
    int[] bankRel = {0x000400, 0x000900, 0x001100, 0x001A00, 0x002400};
    for (int i = 0; i < bankRel.length; i++) {
      int v = bankRel[i];
      int p = 0x050100 + i * 3;
      hiRom[p] = (byte) (v & 0xFF);
      hiRom[p + 1] = (byte) ((v >>> 8) & 0xFF);
      hiRom[p + 2] = (byte) ((v >>> 16) & 0xFF);
    }

    Snes hiSnes = new Snes();
    hiSnes.loadRom(hiRom);
    DebugTracer hiTracer = new DebugTracer(hiSnes);
    KnowledgeBase hiKbObj = new KnowledgeBase(
        testWorkDir.resolve("ptr-test-hirom-kb"), "ptr-test-hirom", "SYLPH PTR TEST HIROM", "00", "00000000", "HiROM");
    AgentSession hiSess = new AgentSession(hiSnes, hiTracer, hiKbObj);
    // Test abs24 via SNES address target ($C5:1200 -> 0x051200)
    Map<String, Object> rAbs = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables", "targets", List.of("$C5:1200", "0x06A400"), "formats", List.of("abs24")));
    List<Map<String, Object>> tAbs = (List<Map<String, Object>>) rAbs.get("tables");
    assertTrue(!tAbs.isEmpty(), "abs24 finds master 24-bit pointer table");
    assertEquals("abs24", tAbs.get(0).get("format"), "abs24 format");
    assertEquals("0x010200", tAbs.get(0).get("start_offset"), "abs24 start_offset");
    assertEquals("0x010217", tAbs.get(0).get("end_offset"), "abs24 inclusive end_offset");
    assertEquals(8, ((Number) tAbs.get(0).get("entry_count")).intValue(), "abs24 entry_count");
    assertEquals(3, ((Number) tAbs.get(0).get("stride")).intValue(), "abs24 stride");
    assertEquals(2, ((Number) tAbs.get(0).get("matched_targets")).intValue(), "abs24 matched_targets");
    assertEquals("0x041000", tAbs.get(0).get("target_min_offset"), "abs24 target_min_offset");
    assertEquals("0x071800", tAbs.get(0).get("target_max_offset"), "abs24 target_max_offset");

    // Test bank16
    Map<String, Object> rB16 = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables", "targets", List.of("$C2:3800", "$C2:7400"), "formats", List.of("bank16")));
    List<Map<String, Object>> tB16 = (List<Map<String, Object>>) rB16.get("tables");
    assertTrue(!tB16.isEmpty(), "bank16 finds 16-bit bank-local pointer table");
    assertEquals("bank16", tB16.get(0).get("format"), "bank16 format");
    assertEquals("0x020100", tB16.get(0).get("start_offset"), "bank16 start_offset");
    assertEquals("0x02010B", tB16.get(0).get("end_offset"), "bank16 inclusive end_offset");
    assertEquals(6, ((Number) tB16.get(0).get("entry_count")).intValue(), "bank16 entry_count");

    // Test split24
    Map<String, Object> rSplit = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables", "targets", List.of("$C6:2430", "$C7:1260"), "formats", List.of("split24")));
    List<Map<String, Object>> tSplit = (List<Map<String, Object>>) rSplit.get("tables");
    assertTrue(!tSplit.isEmpty(), "split24 finds parallel lo/hi/bank pointer table");
    assertEquals("split24", tSplit.get(0).get("format"), "split24 format");
    assertEquals("0x030400", tSplit.get(0).get("start_offset"), "split24 start_offset");
    assertEquals("0x030417", tSplit.get(0).get("end_offset"), "split24 inclusive end_offset");
    assertEquals(8, ((Number) tSplit.get(0).get("entry_count")).intValue(), "split24 entry_count");

    // Test offset24 (both table_start and bank_start)
    Map<String, Object> rOff = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables",
            "targets", List.of("0x040680", "0x041300", "0x050900", "0x051A00"),
            "formats", List.of("offset24")));
    List<Map<String, Object>> tOff = (List<Map<String, Object>>) rOff.get("tables");
    boolean foundTableRel = tOff.stream().anyMatch(m ->
        "0x040000".equals(m.get("start_offset")) && "0x040011".equals(m.get("end_offset"))
            && "table_start".equals(m.get("base_mode")));
    boolean foundBankRel = tOff.stream().anyMatch(m ->
        "0x050100".equals(m.get("start_offset")) && "0x05010E".equals(m.get("end_offset"))
            && "bank_start".equals(m.get("base_mode")));
    assertTrue(foundTableRel, "offset24 finds table_start-relative archive table");
    assertTrue(foundBankRel, "offset24 finds bank_start-relative archive table");

    // Test all-formats scan speed on 2 MiB ROM (< 1500 ms even on cold-JIT CI VMs)
    Map<String, Object> rAll = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables",
            "targets", List.of("$C5:1200", "$C2:3800", "$C6:2430", "0x040680")));
    double elapsedMs = ((Number) rAll.get("elapsed_ms")).doubleValue();
    assertTrue(elapsedMs < 1500.0, "2 MiB all-formats scan finishes in <1500ms (was " + elapsedMs + "ms)");

    // 2. Test live dynamic provenance auto-seeding (targets omitted)
    // Mark a 64-byte CDL_APU_SOURCE run at 0x051200 (targeted by abs24 table at 0x010200)
    for (int i = 0; i < 64; i++) {
      hiSess.tracer().cdl[0x051200 + i] |= sylph.debug.DebugTracer.CDL_APU_SOURCE;
    }
    Map<String, Object> rAuto = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables"));
    assertEquals("live_provenance", rAuto.get("seed_source"), "Auto-seeds from live provenance when targets omitted");
    assertTrue(((Number) rAuto.get("seed_count")).intValue() >= 1, "Live provenance collected >= 1 seed");
    List<Map<String, Object>> tAuto = (List<Map<String, Object>>) rAuto.get("tables");
    assertTrue(
        tAuto.stream().anyMatch(m -> "0x010200".equals(m.get("start_offset")) && "abs24".equals(m.get("format"))),
        "Live provenance auto-seeding discovers abs24 master table at 0x010200");

    // 3. Test apply=true non-overwrite guarantee against user-authored manual annotations
    JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "annotate",
            "start_offset", "0x010200",
            "end_offset", "0x010217",
            "kind", "CPU_DATA",
            "custom_label", "Protected Manual Table"));
    Map<String, Object> rApply = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables",
            "targets", List.of("$C5:1200", "$C2:3800"),
            "apply", true));
    assertTrue(Boolean.TRUE.equals(rApply.get("applied")), "apply=true reported");
    assertTrue(((Number) rApply.get("applied_count")).intValue() >= 1, "Non-overlapping table applied to KB");

    Map<String, Object> manualAfter = JsonLinesCli.dispatchTool(
        hiSess, "sylph_rom_map", Map.of("op", "list_manual"));
    List<Map<String, Object>> manualRegs = (List<Map<String, Object>>) manualAfter.get("manual_regions");
    boolean manualPreserved = manualRegs.stream().anyMatch(m ->
        "0x010200".equals(m.get("start_offset"))
            && "CPU_DATA".equals(m.get("kind"))
            && "Protected Manual Table".equals(m.get("custom_label")));
    boolean bank16Annotated = manualRegs.stream().anyMatch(m ->
        "0x020100".equals(m.get("start_offset"))
            && "POINTER_TABLE".equals(m.get("kind")));
    assertTrue(manualPreserved, "apply=true NEVER overwrites user-authored manual annotations");
    assertTrue(bank16Annotated, "apply=true annotates non-overlapping discovered pointer tables");

    // 4. Test LoROM bus translation (abs24 FastROM $82:9000 -> physical 0x011000)
    int loSize = 256 * 1024;
    byte[] loRom = new byte[loSize];
    for (int i = 0; i < loSize; i++) loRom[i] = (byte) ((i * 37 + 0x33) & 0xFF);
    java.util.Arrays.fill(loRom, 0x001000 - 32, 0x001040, (byte) 0x00);
    // Valid LoROM header at 0x7FC0
    int lhdr = 0x7FC0;
    String lTitle = "SYLPH PTR TEST LOROM ";
    for (int i = 0; i < 21; i++) loRom[lhdr + i] = (byte) lTitle.charAt(i);
    loRom[lhdr + 0x15] = 0x30; // Fast LoROM
    loRom[lhdr + 0x17] = 0x08; // 256 KB
    loRom[lhdr + 0x1E] = (byte) 0xFF;
    loRom[lhdr + 0x1F] = (byte) 0xFF;
    loRom[0x7FFC] = 0x00;
    loRom[0x7FFD] = (byte) 0x80;
    // 5 FastROM LoROM abs24 pointers at 0x001000..0x00100E ($82:9000, $82:A000, $83:8400, $83:B200, $84:C000)
    int[][] loPtrs = {{0x82, 0x9000}, {0x82, 0xA000}, {0x83, 0x8400}, {0x83, 0xB200}, {0x84, 0xC000}};
    for (int i = 0; i < loPtrs.length; i++) {
      int p = 0x001000 + i * 3;
      loRom[p] = (byte) (loPtrs[i][1] & 0xFF);
      loRom[p + 1] = (byte) ((loPtrs[i][1] >>> 8) & 0xFF);
      loRom[p + 2] = (byte) loPtrs[i][0];
    }
    Snes loSnes = new Snes();
    loSnes.loadRom(loRom);
    DebugTracer loTracer = new DebugTracer(loSnes);
    AgentSession loSess = new AgentSession(loSnes, loTracer, null);
    Map<String, Object> rLo = JsonLinesCli.dispatchTool(
        loSess, "sylph_rom_map",
        Map.of("op", "find_pointer_tables", "targets", List.of("$82:9000", "$83:B200"), "formats", List.of("abs24")));
    List<Map<String, Object>> tLo = (List<Map<String, Object>>) rLo.get("tables");
    assertTrue(!tLo.isEmpty(), "LoROM abs24 finds FastROM 24-bit pointer table");
    assertEquals("0x001000", tLo.get(0).get("start_offset"), "LoROM abs24 start_offset");
    assertEquals("0x00100E", tLo.get(0).get("end_offset"), "LoROM abs24 inclusive end_offset");
    assertEquals(5, ((Number) tLo.get(0).get("entry_count")).intValue(), "LoROM abs24 entry_count");

    // 5. Verify ToolCatalog / sylph_help documents find_pointer_tables
    String helpRomMap = sylph.agent.ToolCatalog.formatCliHelp("sylph_rom_map");
    assertTrue(helpRomMap.contains("find_pointer_tables"), "sylph_help documents find_pointer_tables");
    assertTrue(helpRomMap.contains("targets"), "sylph_help documents targets parameter");
    assertTrue(helpRomMap.contains("formats"), "sylph_help documents formats parameter");

    System.out.println("  -> PASS (abs24, bank16, split24, offset24 [table_start & bank_start], LoROM, live provenance, apply non-overwrite, 2 MiB in " + elapsedMs + "ms)");
    passedTests++;
  }

  private static void test23ModUnitTestingHarness() throws Exception {
    System.out.println("[Test 23/32] In-Process Mod Unit Testing Harness (sylph.harness Levels 1/2/3)...");
    Path romPath = resolveSylphPath("homebrew/homebrew-quest.sfc");

    try (sylph.harness.SylphTestHarness h = sylph.harness.SylphTestHarness.open(romPath)) {
      // Boot to title, save checkpoint, enter field, save checkpoint
      h.stepFrames(4);
      h.assertWram8(0x7E0016, 0); // title mode
      h.saveCheckpoint("title");

      h.step("Start^1, -*2");
      h.assertWram8(0x7E0016, 1); // field mode
      int startHeroX = h.readWram16(0x7E0010);
      h.saveCheckpoint("field");
      String fieldHash = h.stateHash();

      // 1. Checkpoint fork isolation & determinism
      long tFork = System.nanoTime();
      try (sylph.harness.SylphTestHarness forkA = h.forkFromCheckpoint("field");
           sylph.harness.SylphTestHarness forkB = h.forkFromCheckpoint("field")) {
        double forkMs = (System.nanoTime() - tFork) / 1_000_000.0;
        assertTrue(forkMs < 500.0, "Two checkpoint forks completed quickly (" + forkMs + "ms)");
        forkA.assertStateHashEquals(fieldHash);
        forkB.assertStateHashEquals(fieldHash);

        // Mutate forkA and step forkB independently
        forkA.writeWram16(0x7E0010, 0x0123);
        forkA.assertWram16(0x7E0010, 0x0123);
        forkB.assertWram16(0x7E0010, startHeroX); // forkB unaffected

        forkB.step("Right*12");
        assertTrue(forkB.readWram16(0x7E0010) > startHeroX, "forkB hero.x moved right");
        // Parent harness completely untouched
        h.assertStateHashEquals(fieldHash);
        h.assertWram16(0x7E0010, startHeroX);
      }

      // 2. Level 2 — Fast scenario stepping, direct reads, assertions & screenshot
      try (sylph.harness.SylphTestHarness scen = h.forkFromCheckpoint("field")) {
        sylph.harness.StepResult sr = scen.stepUntil(
            "Right*60", "ram16(0x7E0010) >= " + (startHeroX + 10), 60);
        assertTrue(sr.untilMatched(), "stepUntil matched hero.x threshold");
        assertTrue(sr.framesRun() > 0 && sr.framesRun() <= 60, "stepUntil stopped early");

        // NMI-hang check (passes on healthy homebrew ROM)
        long nmiBefore = scen.nmiCount();
        scen.assertNoNmiHang(6);
        assertTrue(scen.nmiCount() > nmiBefore, "nmiCount advanced across 6 frames");

        // VRAM & CGRAM reads + assertions
        int[] vramSample = scen.readVram(0x0000, 4);
        assertEquals(4, vramSample.length, "readVram returns requested word count");
        scen.assertVramRegionEquals(0x0000, vramSample);
        // Zero a small unused VRAM tail in fork and assertVramRegionZero
        for (int i = 0; i < 4; i++) scen.snes().ppu.vram[0x7F00 + i] = 0;
        scen.assertVramRegionZero(0x7F00, 4);
        assertTrue(scen.readCgram(0) >= 0, "readCgram returns valid BGR555");

        // Screenshot PNG write
        Path png = testWorkDir.resolve("harness-test.png");
        scen.saveScreenshot(png);
        byte[] pngBytes = Files.readAllBytes(png);
        assertTrue(pngBytes.length > 100 && pngBytes[0] == (byte) 0x89 && pngBytes[1] == (byte) 'P',
            "saveScreenshot writes valid PNG file");
      }

      // 3. Level 1 — Micro-unit probes on homebrew + synthetic RTS/RTL subroutines
      sylph.harness.ProbeResult pAt = h.probeAt(
          "field",
          exec -> exec.poke(0x7E0099, 0x42),
          sylph.debug.exec.RunSpec.frames(1));
      assertTrue(pAt.cycles() > 0 && pAt.instructions() > 0, "probeAt executes instructions & cycles");
      assertEquals(1, pAt.framesRun(), "probeAt ran 1 frame");
      // Parent harness was NOT touched by probeAt
      h.assertStateHashEquals(fieldHash);
      assertEquals(0, h.readWram8(0x7E0099), "probeAt did not mutate parent WRAM");

      // Run-until-opcode & stepOver on a fork
      try (sylph.harness.SylphTestHarness pFork = h.forkFromCheckpoint("field")) {
        sylph.harness.ProbeResult hitJsr = pFork.runUntilOpcode(0x20, 200_000); // JSR
        assertTrue(hitJsr.hitBreakpoint(), "runUntilOpcode stopped at JSR (0x20)");
        sylph.harness.ProbeResult over = pFork.stepOver(200_000);
        assertTrue(over.returned(), "stepOver returned from JSR");
      }

      // Synthetic 32 KB LoROM for callSubroutine (RTS), callLongSubroutine (RTL), and negative assertNoNmiHang (STP)
      byte[] synRom = new byte[32768];
      int lhdr = 0x7FC0;
      for (int i = 0; i < 21; i++) synRom[lhdr + i] = (byte) "SYLPH HARNESS TEST   ".charAt(i);
      synRom[lhdr + 0x15] = 0x20; // LoROM
      synRom[lhdr + 0x17] = 0x05; // 32 KB
      synRom[lhdr + 0x1E] = (byte) 0xFF;
      synRom[lhdr + 0x1F] = (byte) 0xFF;
      // Reset vector -> $00:8000: SEI; CLC; XCE; SEP #$30; STP ($DB)
      synRom[0x7FFC] = 0x00;
      synRom[0x7FFD] = (byte) 0x80;
      int pc = 0x0000;
      synRom[pc++] = 0x78; // SEI
      synRom[pc++] = 0x18; // CLC
      synRom[pc++] = (byte) 0xFB; // XCE (native mode)
      synRom[pc++] = (byte) 0xE2; synRom[pc++] = 0x30; // SEP #$30 (8-bit A/X/Y)
      synRom[pc++] = (byte) 0xDB; // STP (causes assertNoNmiHang to fail!)

      // Near subroutine at $00:8100 (offset 0x0100): LDA $0050; CLC; ADC #$05; STA $0051; RTS
      int subNear = 0x0100;
      synRom[subNear++] = (byte) 0xAD; synRom[subNear++] = 0x50; synRom[subNear++] = 0x00; // LDA $0050
      synRom[subNear++] = 0x18; // CLC
      synRom[subNear++] = 0x69; synRom[subNear++] = 0x05; // ADC #$05
      synRom[subNear++] = (byte) 0x8D; synRom[subNear++] = 0x51; synRom[subNear++] = 0x00; // STA $0051
      synRom[subNear++] = 0x60; // RTS

      // Far subroutine at $00:8200 (offset 0x0200): LDA #$77; STA $0052; RTL
      int subFar = 0x0200;
      synRom[subFar++] = (byte) 0xA9; synRom[subFar++] = 0x77; // LDA #$77
      synRom[subFar++] = (byte) 0x8D; synRom[subFar++] = 0x52; synRom[subFar++] = 0x00; // STA $0052
      synRom[subFar++] = 0x6B; // RTL

      try (sylph.harness.SylphTestHarness syn = sylph.harness.SylphTestHarness.fromRomBytes(synRom)) {
        // Boot past native-mode switch to STP
        syn.stepFrames(1);
        // Verify negative assertNoNmiHang catches STP halt
        boolean caughtHang = false;
        try {
          syn.assertNoNmiHang(2);
        } catch (AssertionError expected) {
          caughtHang = expected.getMessage().contains("STP") || expected.getMessage().contains("NMI hang");
        }
        assertTrue(caughtHang, "assertNoNmiHang throws AssertionError on STP/hang ROM");

        // Test callSubroutine (RTS) with WRAM setup + journal verification
        sylph.harness.ProbeResult rNear = syn.callSubroutine(
            0x008100, exec -> exec.poke(0x7E0050, 0x10), 1000);
        assertTrue(rNear.returned(), "callSubroutine (RTS) returned cleanly");
        assertEquals(0x60, rNear.returnOpcode(), "callSubroutine return opcode is RTS (0x60)");
        assertTrue(rNear.wramChanged(0x7E0051), "callSubroutine journaled WRAM write at $7E:0051");
        assertEquals(0x15, rNear.wramNewValue(0x7E0051), "0x10 + 0x05 == 0x15");
        assertEquals(0x15, rNear.regs().a() & 0xFF, "A register == 0x15 on return");

        // Test callLongSubroutine (RTL)
        sylph.harness.ProbeResult rFar = syn.callLongSubroutine(0x008200, null, 1000);
        assertTrue(rFar.returned(), "callLongSubroutine (RTL) returned cleanly");
        assertEquals(0x6B, rFar.returnOpcode(), "callLongSubroutine return opcode is RTL (0x6B)");
        assertEquals(0x77, rFar.wramNewValue(0x0052), "callLongSubroutine journaled WRAM write 0x77");
      }

      // 4. Level 3 — Parallel invariant sweep (SimEngine v2)
      sylph.harness.SweepResult sw = h.sweep(
          sylph.harness.SweepSpec.builder()
              .generate("-*{w}, Right*16", Map.of("w", "0..7"))
              .maxFrames(40)
              .abortIf("ram8(0x7E0016) == 0")
              .accept("ram16(0x7E0010) > " + startHeroX)
              .probe("hero_x", "ram16(0x7E0010)")
              .build());
      assertEquals(8, sw.evaluated(), "sweep evaluated all 8 parallel branches");
      sw.assertZeroViolations();
      sw.assertAllAccepted();
      // Sweep never mutates the parent harness
      h.assertStateHashEquals(fieldHash);
    }

    System.out.println("  -> PASS (Checkpoint forks, Level 1 probes/RTS/RTL/journal, Level 2 stepUntil/NMI/VRAM/PNG, Level 3 parallel sweep)");
    passedTests++;
  }

  @SuppressWarnings("unchecked")
  private static void test24EmbedModeReloadRomAndLiveCgramVramPoke() throws Exception {
    System.out.println("[Test 24/32] Embed Mode (?embed=1, postMessage), sylph_reload_rom & Live CGRAM/VRAM Poke...");
    Path origRomPath = resolveSylphPath("homebrew/homebrew-quest.sfc");
    byte[] origRom = Files.readAllBytes(origRomPath);

    // Create a patched copy of the ROM (change a safe unused byte at 0x007000)
    byte[] patchedRom = origRom.clone();
    patchedRom[0x7000] = (byte) 0xA5;
    patchedRom[0x7001] = (byte) 0x5A;
    Path patchedRomPath = testWorkDir.resolve("homebrew-patched.sfc");
    Files.write(patchedRomPath, patchedRom);

    Snes snes = new Snes();
    snes.loadRom(origRom);
    DebugTracer tracer = new DebugTracer(snes);
    Path test24KbDir = testWorkDir.resolve("kb-test24");
    Files.createDirectories(test24KbDir);
    KnowledgeBase test24Kb = new KnowledgeBase(
        test24KbDir, "test24", snes.cart.header.name, snes.cart.header.sha256,
        snes.cart.header.crc32, snes.cart.header.mappingName());
    AgentSession session = new AgentSession(snes, tracer, test24Kb);
    session.setCurrentRomPath(origRomPath);

    // Boot a few frames so frame > 0 and state is live
    session.step(8, null, "none", false);
    int frameBefore = snes.frames;
    assertTrue(frameBefore > 0, "Advanced past frame 0 before reload");

    // 1. Test sylph_reload_rom with legacy keep_state=true & allow_rom_mismatch=true
    Map<String, Object> relRes = JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom",
        Map.of("path", patchedRomPath.toString(), "keep_state", true, "allow_rom_mismatch", true));
    assertEquals(patchedRomPath.toAbsolutePath().toString(), relRes.get("reloaded_path"), "reloaded_path matches");
    assertEquals("homebrew-patched.sfc", relRes.get("rom_name"), "rom_name matches basename");
    assertEquals("keep_state", relRes.get("mode"), "legacy keep_state=true maps to mode=keep_state");
    assertEquals(Boolean.TRUE, relRes.get("keep_state"), "keep_state flag true");
    assertEquals(frameBefore, ((Number) relRes.get("frame")).intValue(), "frame preserved across keep_state=true reload");
    assertEquals(patchedRom.length, ((Number) relRes.get("bytes")).intValue(), "reloaded ROM byte count matches");
    assertTrue(relRes.get("state_hash") != null && !String.valueOf(relRes.get("state_hash")).isBlank(), "state_hash returned");
    assertEquals(0xA5, snes.peek(0x00F000) & 0xFF, "Patched ROM byte 0x7000 ($00:F000) live immediately after reload");
    assertEquals(0x5A, snes.peek(0x00F001) & 0xFF, "Patched ROM byte 0x7001 ($00:F001) live immediately after reload");

    // Save a checkpoint at frameBefore for load_state mode tests, then advance further
    JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "save", "slot", "swap_cp"));
    String cpHash = snes.stateHashHex();
    session.step(6, null, "none", false);
    int frameAfterStep = snes.frames;
    assertTrue(frameAfterStep > frameBefore, "Advanced past swap_cp frame");

    // 1b. Omit path / empty path reloads current ROM from disk with mode=keep_state
    byte[] patchedDiskV2 = patchedRom.clone();
    patchedDiskV2[0x7000] = (byte) 0x3C;
    Files.write(patchedRomPath, patchedDiskV2);
    Map<String, Object> reloadCurrentRes = JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom", Map.of("path", "", "mode", "keep_state"));
    assertEquals("homebrew-patched.sfc", reloadCurrentRes.get("rom_name"), "empty path reloads current ROM");
    assertEquals(frameAfterStep, ((Number) reloadCurrentRes.get("frame")).intValue(), "keep_state preserves frame on disk reload");
    assertEquals(0x3C, snes.peek(0x00F000) & 0xFF, "Updated disk byte live after reload with omitted/empty path");
    // Restore patchedRom bytes on disk for downstream checks
    Files.write(patchedRomPath, patchedRom);

    // 1c. mode=load_state restores named checkpoint onto swapped ROM
    Map<String, Object> loadStateRel = JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom",
        Map.of("path", patchedRomPath.toString(), "mode", "load_state", "slot", "swap_cp"));
    assertEquals("load_state", loadStateRel.get("mode"), "mode=load_state returned");
    assertEquals("swap_cp", loadStateRel.get("loaded_slot"), "loaded_slot matches swap_cp");
    assertEquals(Boolean.FALSE, loadStateRel.get("keep_state"), "keep_state is false for load_state mode");
    assertEquals(frameBefore, ((Number) loadStateRel.get("frame")).intValue(), "frame matches checkpoint slot");
    assertEquals(cpHash, String.valueOf(loadStateRel.get("state_hash")), "state_hash matches checkpoint slot");
    assertEquals(0xA5, snes.peek(0x00F000) & 0xFF, "Swapped ROM byte live after load_state reload");

    // 1d. mode=cold_boot resets cleanly to frame 0
    Map<String, Object> coldBootRel = JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom",
        Map.of("mode", "cold_boot"));
    assertEquals("cold_boot", coldBootRel.get("mode"), "mode=cold_boot returned");
    assertEquals(Boolean.FALSE, coldBootRel.get("keep_state"), "keep_state is false for cold_boot mode");
    assertEquals(0, ((Number) coldBootRel.get("frame")).intValue(), "cold_boot resets frame to 0");
    assertEquals(0, snes.frames, "snes.frames is 0 after cold_boot");
    // Step back up and reload swap_cp for downstream checks
    JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "load", "slot", "swap_cp"));

    // 2. Test live CGRAM poke via sylph_poke & bulk hex via sylph_mem
    Map<String, Object> cgSingle = JsonLinesCli.dispatchTool(
        session, "sylph_poke",
        Map.of("space", "cgram", "index", 5, "value", 0x03E0));
    assertEquals("cgram", cgSingle.get("space"), "CGRAM single poke space");
    assertEquals(0x03E0, snes.ppu.cgram[5] & 0x7FFF, "CGRAM[5] updated to 0x03E0");

    Map<String, Object> cgBulk = JsonLinesCli.dispatchTool(
        session, "sylph_mem",
        Map.of("op", "write", "space", "cgram", "address", "0x00", "hex", "1f00e003007c"));
    assertEquals(6, ((Number) cgBulk.get("bytes_written")).intValue(), "Bulk CGRAM wrote 6 bytes");
    assertEquals(0x001F, snes.ppu.cgram[0] & 0x7FFF, "CGRAM[0] == red (0x001F)");
    assertEquals(0x03E0, snes.ppu.cgram[1] & 0x7FFF, "CGRAM[1] == green (0x03E0)");
    assertEquals(0x7C00, snes.ppu.cgram[2] & 0x7FFF, "CGRAM[2] == blue (0x7C00)");

    Map<String, Object> cgRead = JsonLinesCli.dispatchTool(
        session, "sylph_mem",
        Map.of("op", "read", "space", "cgram", "address", 0, "length", 3, "format", "u16"));
    List<Number> cgVals = (List<Number>) cgRead.get("values");
    assertEquals(0x001F, cgVals.get(0).intValue(), "sylph_mem read CGRAM[0]");
    assertEquals(0x03E0, cgVals.get(1).intValue(), "sylph_mem read CGRAM[1]");
    assertEquals(0x7C00, cgVals.get(2).intValue(), "sylph_mem read CGRAM[2]");

    // 3. Test live VRAM poke via sylph_mem
    Map<String, Object> vrWrite = JsonLinesCli.dispatchTool(
        session, "sylph_mem",
        Map.of("op", "write", "space", "vram", "address", "0x1000", "values", List.of(0x1234, 0x5678)));
    assertEquals(2, ((Number) vrWrite.get("words_written")).intValue(), "VRAM wrote 2 words");
    assertEquals(0x1234, snes.ppu.vram[0x1000] & 0xFFFF, "VRAM[0x1000] == 0x1234");
    assertEquals(0x5678, snes.ppu.vram[0x1001] & 0xFFFF, "VRAM[0x1001] == 0x5678");

    // 4. Test password-protected ?view=play&embed=1&muted=1 route, cookie minting & postMessage bridge
    sylph.web.ViewerTap tap = new sylph.web.ViewerTap(2);
    try (sylph.web.WebServer server = new sylph.web.WebServer(tap, session, 0, "sylph")) {
      server.start();
      int port = server.port();
      java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();

      // Unauthenticated GET /?view=play&embed=1 must still show password login gate (with sylph:auth listener)
      var unauthResp = http.send(
          java.net.http.HttpRequest.newBuilder(
              java.net.URI.create("http://127.0.0.1:" + port + "/?view=play&embed=1")).GET().build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, unauthResp.statusCode(), "Unauth login page returns 200");
      assertTrue(unauthResp.body().contains("sylph:auth") && unauthResp.body().contains("Unlock Console"),
          "Unauthenticated embed request still enforces password login gate with postMessage sylph:auth");

      // Authenticated GET /?view=play&embed=1&muted=1 via X-Sylph-Password mints cookie and serves embed UI
      var authResp = http.send(
          java.net.http.HttpRequest.newBuilder(
                  java.net.URI.create("http://127.0.0.1:" + port + "/?view=play&embed=1&muted=1"))
              .header("X-Sylph-Password", "sylph")
              .GET().build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, authResp.statusCode(), "Auth embed GET returns 200");
      assertTrue(authResp.headers().allValues("Set-Cookie").stream().anyMatch(c -> c.startsWith("sylph_auth=")),
          "Authenticated GET / mints sylph_auth cookie for seamless iframe sub-requests");
      String body = authResp.body();
      assertTrue(body.contains("body.embed-mode") && body.contains("image-rendering: pixelated"),
          "Embed CSS hides chrome and sets pixelated full-bleed canvas");
      assertTrue(body.contains("sylph:joypad") && body.contains("sylph:key") && body.contains("sylph:control")
          && body.contains("sylph:release"),
          "Embed JS includes postMessage lockstep input, control & release bridge");
      assertTrue(body.contains("d.code === 'Space'") && body.contains("d.code === 'Tab'")
          && body.contains("d.code === 'Backspace'") && body.contains("window.focus()"),
          "Embed JS handles Space/Tab/Backspace via sylph:key and focuses iframe on canvas click");
      assertTrue(body.contains("btnTopRomSwap") && body.contains("btnPlayRomSwap")
          && body.contains("romSwapModal") && body.contains("/api/rom/swap")
          && body.contains("body.embed-mode #romSwapModal"),
          "Web UI exposes Reload/Swap ROM modal in Workbench & Play Mode and hides it in embed mode");

      // GET /api/status exposes rom_name (basename only)
      var statusResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/status"))
              .header("X-Sylph-Password", "sylph").GET().build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, statusResp.statusCode(), "GET /api/status returns 200");
      Map<String, Object> statusJson = sylph.agent.JsonUtil.parseObject(statusResp.body());
      assertEquals("homebrew-patched.sfc", statusJson.get("rom_name"), "GET /api/status returns basename rom_name");

      // POST /api/rom/swap unauthenticated -> 401
      var unauthSwap = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"mode\":\"keep_state\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(401, unauthSwap.statusCode(), "Unauthenticated POST /api/rom/swap returns 401");

      // POST /api/rom/swap JSON: keep_state (omitted path reloads current ROM from disk)
      var jsonKeepResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"mode\":\"keep_state\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, jsonKeepResp.statusCode(), "POST /api/rom/swap JSON keep_state returns 200");
      Map<String, Object> jsonKeep = sylph.agent.JsonUtil.parseObject(jsonKeepResp.body());
      assertEquals(Boolean.TRUE, jsonKeep.get("ok"), "JSON keep_state ok");
      assertEquals("keep_state", jsonKeep.get("mode"), "JSON keep_state mode");
      assertEquals("homebrew-patched.sfc", jsonKeep.get("rom_name"), "JSON keep_state rom_name");
      assertEquals(frameBefore, ((Number) jsonKeep.get("frame")).intValue(), "JSON keep_state preserves frame");

      // POST /api/rom/swap JSON: cold_boot -> frame 0
      var jsonColdResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"mode\":\"cold_boot\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, jsonColdResp.statusCode(), "POST /api/rom/swap JSON cold_boot returns 200");
      Map<String, Object> jsonCold = sylph.agent.JsonUtil.parseObject(jsonColdResp.body());
      assertEquals("cold_boot", jsonCold.get("mode"), "JSON cold_boot mode");
      assertEquals(0, ((Number) jsonCold.get("frame")).intValue(), "JSON cold_boot resets frame to 0");

      // POST /api/rom/swap JSON: load_state -> restores swap_cp
      var jsonLoadResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                  "{\"mode\":\"load_state\",\"slot\":\"swap_cp\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, jsonLoadResp.statusCode(), "POST /api/rom/swap JSON load_state returns 200");
      Map<String, Object> jsonLoad = sylph.agent.JsonUtil.parseObject(jsonLoadResp.body());
      assertEquals("load_state", jsonLoad.get("mode"), "JSON load_state mode");
      assertEquals("swap_cp", jsonLoad.get("loaded_slot"), "JSON load_state loaded_slot");
      assertEquals(frameBefore, ((Number) jsonLoad.get("frame")).intValue(), "JSON load_state restored frame");

      // POST /api/rom/swap binary upload (application/octet-stream) into <kb_dir>/swapped/<safe_name>
      byte[] uploadedRom = patchedRom.clone();
      uploadedRom[0x7000] = (byte) 0x77;
      uploadedRom[0x7001] = (byte) 0x88;
      var binUploadResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/octet-stream")
              .header("X-Sylph-Password", "sylph")
              .header("X-Sylph-Rom-Name", "custom upload v2.sfc")
              .header("X-Sylph-Reload-Mode", "keep_state")
              .header("X-Sylph-Allow-Rom-Mismatch", "true")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(uploadedRom)).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, binUploadResp.statusCode(), "POST /api/rom/swap binary upload returns 200");
      Map<String, Object> binJson = sylph.agent.JsonUtil.parseObject(binUploadResp.body());
      assertEquals(Boolean.TRUE, binJson.get("ok"), "binary upload ok");
      assertEquals("custom_upload_v2.sfc", binJson.get("rom_name"), "sanitized rom_name returned");
      Path expectedSwapped = test24KbDir.resolve("swapped").resolve("custom_upload_v2.sfc").toAbsolutePath().normalize();
      assertEquals(expectedSwapped.toString(), binJson.get("reloaded_path"), "uploaded ROM stored in <kb_dir>/swapped/");
      assertTrue(Files.isRegularFile(expectedSwapped), "swapped ROM file exists on disk");
      assertEquals(0x77, snes.peek(0x00F000) & 0xFF, "uploaded ROM byte 0x7000 live");
      assertEquals(0x88, snes.peek(0x00F001) & 0xFF, "uploaded ROM byte 0x7001 live");

      // Verify GET /api/status updated rom_name to uploaded ROM basename
      var statusAfterUp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/status"))
              .header("X-Sylph-Password", "sylph").GET().build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals("custom_upload_v2.sfc",
          sylph.agent.JsonUtil.parseObject(statusAfterUp.body()).get("rom_name"),
          "GET /api/status reflects uploaded rom_name");

      // Binary upload with load_state mode
      var binLoadResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/octet-stream")
              .header("X-Sylph-Password", "sylph")
              .header("X-Sylph-Rom-Name", "slot_swap.smc")
              .header("X-Sylph-Reload-Mode", "load_state")
              .header("X-Sylph-Slot", "swap_cp")
              .header("X-Sylph-Allow-Rom-Mismatch", "true")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(uploadedRom)).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, binLoadResp.statusCode(), "Binary upload load_state returns 200");
      Map<String, Object> binLoadJson = sylph.agent.JsonUtil.parseObject(binLoadResp.body());
      assertEquals("slot_swap.smc", binLoadJson.get("rom_name"), "binary upload .smc suffix preserved");
      assertEquals("swap_cp", binLoadJson.get("loaded_slot"), "binary upload load_state loaded_slot");

      // 400 checks: invalid slot, missing slot, bad filenames, oversized upload, SRAM mismatch
      var badSlotResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                  "{\"mode\":\"load_state\",\"slot\":\"no_such_slot\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(400, badSlotResp.statusCode(), "Invalid slot returns 400");

      var missingSlotResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"mode\":\"load_state\"}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(400, missingSlotResp.statusCode(), "Missing slot for load_state returns 400");

      for (String badFn : List.of("../escape.sfc", "dir/rom.sfc", "bad.txt", ".sfc", "   ")) {
        var badFnResp = http.send(
            java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
                .header("Content-Type", "application/octet-stream")
                .header("X-Sylph-Password", "sylph")
                .header("X-Sylph-Rom-Name", badFn)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(uploadedRom)).build(),
            java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(400, badFnResp.statusCode(), "Bad filename '" + badFn + "' returns 400");
      }

      // Oversized (> 16 MiB) upload returns 400 immediately on declared Content-Length without reading body.
      // Use a raw TCP socket so early-rejection 400 + Connection: close is tested cleanly across all JDKs (17+).
      try (java.net.Socket sock = new java.net.Socket("127.0.0.1", port)) {
        sock.setSoTimeout(5000);
        String rawReq = "POST /api/rom/swap HTTP/1.1\r\n"
            + "Host: 127.0.0.1:" + port + "\r\n"
            + "Content-Type: application/octet-stream\r\n"
            + "X-Sylph-Password: sylph\r\n"
            + "X-Sylph-Rom-Name: too_big.sfc\r\n"
            + "Content-Length: " + (16 * 1024 * 1024 + 1024) + "\r\n"
            + "Connection: close\r\n\r\n";
        sock.getOutputStream().write(rawReq.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        sock.getOutputStream().flush();
        sock.shutdownOutput();
        String rawResp = new String(sock.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(rawResp.startsWith("HTTP/1.1 400 "),
            "Oversized >16 MiB ROM upload returns 400 (got: " + rawResp.split("\r\n", 2)[0] + ")");
        assertTrue(rawResp.contains("exceeds maximum size"),
            "Oversized >16 MiB response explains 16 MiB size cap");
      }

      // SRAM mismatch rejection via POST /api/rom/swap (even with allow_rom_mismatch=true) + transactional check
      byte[] badSramUpload = patchedRom.clone();
      badSramUpload[0x7FD6] = 0x02; // ROM + RAM + Battery
      badSramUpload[0x7FD8] = 0x01; // 2 KB SRAM (mismatches 0 KB live state)
      int frameBeforeFailedSram = snes.frames;
      var sramFailResp = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/rom/swap"))
              .header("Content-Type", "application/octet-stream")
              .header("X-Sylph-Password", "sylph")
              .header("X-Sylph-Rom-Name", "sram_mismatch.sfc")
              .header("X-Sylph-Reload-Mode", "keep_state")
              .header("X-Sylph-Allow-Rom-Mismatch", "true")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(badSramUpload)).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(400, sramFailResp.statusCode(), "SRAM mismatch swap rejected with 400");
      assertTrue(sramFailResp.body().contains("does not match"), "SRAM mismatch error message explains cartridge mismatch");
      assertEquals(frameBeforeFailedSram, snes.frames, "Failed SRAM swap leaves live emulator frame untouched");
      assertEquals(0x77, snes.peek(0x00F000) & 0xFF, "Failed SRAM swap leaves live ROM bytes untouched");
      assertTrue(!Files.exists(test24KbDir.resolve("swapped").resolve("sram_mismatch.sfc")),
          "Failed SRAM swap does not leave rejected file in <kb_dir>/swapped/");

      // HTTP /api/tool sylph_reload_rom with password header
      String reloadPayload = "{\"tool\":\"sylph_reload_rom\",\"args\":{\"path\":\""
          + patchedRomPath.toString().replace("\\", "\\\\") + "\",\"keep_state\":true}}";
      var toolResp = http.send(
          java.net.http.HttpRequest.newBuilder(
                  java.net.URI.create("http://127.0.0.1:" + port + "/api/tool"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString(reloadPayload)).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, toolResp.statusCode(), "HTTP /api/tool sylph_reload_rom returns 200");
      assertTrue(toolResp.body().contains("\"ok\":true") && toolResp.body().contains("\"reloaded_path\""),
          "HTTP sylph_reload_rom succeeded");

      // 5. Verify Play Mode stays running on non-committing sylph_sim, and auto-pauses on explicit v2 commit="best"
      http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/play/control"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"running\":true}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      var simNoCommit = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/tool"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                  "{\"tool\":\"sylph_sim\",\"args\":{\"candidates\":[\"-*3\"],\"max_frames\":5,\"commit\":\"none\",\"lean\":true}}"))
              .build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, simNoCommit.statusCode(), "Non-committing sylph_sim returns 200");
      var playAfterNoCommit = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/play/control"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertTrue(playAfterNoCommit.body().contains("\"running\":true"),
          "Non-committing sylph_sim keeps Play Mode running");

      var simCommit = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/tool"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                  "{\"tool\":\"sylph_sim\",\"args\":{\"candidates\":[\"-*3\"],\"max_frames\":5,\"accept\":\"true\",\"commit\":\"best\",\"commit_mode\":\"load\",\"lean\":true}}"))
              .build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertEquals(200, simCommit.statusCode(), "Committing sylph_sim v2 returns 200");
      var playAfterCommit = http.send(
          java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + port + "/api/play/control"))
              .header("Content-Type", "application/json")
              .header("X-Sylph-Password", "sylph")
              .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
          java.net.http.HttpResponse.BodyHandlers.ofString());
      assertTrue(playAfterCommit.body().contains("\"running\":false"),
          "Explicit sylph_sim v2 commit='best' auto-pauses Play Mode");
    }

    // 6. Test opt-in allow_rom_mismatch (default false, SRAM size enforced) on sylph_sim & sylph_probe
    JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "save", "slot", "van_cp"));

    // Persistent slot deletion must still be refused
    boolean refusedPersistDelete = false;
    try {
      JsonLinesCli.dispatchTool(session, "sylph_state", Map.of("op", "delete", "slot", "van_cp"));
    } catch (IllegalArgumentException expected) {
      refusedPersistDelete = true;
    }
    assertTrue(refusedPersistDelete, "sylph_state op=delete still refuses persistent non-tmp slots");

    // Expand ROM from 32 KB -> 64 KB (same SRAM=0) and hot-reload
    byte[] expandedRom = new byte[65536];
    System.arraycopy(patchedRom, 0, expandedRom, 0, patchedRom.length);
    expandedRom[0x7FD7] = 0x06; // 64 KB
    Path expandedRomPath = testWorkDir.resolve("homebrew-expanded-64k.sfc");
    Files.write(expandedRomPath, expandedRom);
    JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom",
        Map.of("path", expandedRomPath.toString(), "keep_state", true, "allow_rom_mismatch", true));

    // Negative: default allow_rom_mismatch=false rejects expanded ROM on sylph_sim & sylph_probe
    boolean simDefaultRejected = false;
    try {
      JsonLinesCli.dispatchTool(
          session, "sylph_sim",
          Map.of("from_slot", "van_cp", "candidates", List.of("-*3"), "max_frames", 5, "lean", true));
    } catch (IllegalArgumentException expected) {
      simDefaultRejected = expected.getMessage().contains("does not match");
    }
    assertTrue(simDefaultRejected, "sylph_sim rejects ROM mismatch by default (allow_rom_mismatch=false)");

    boolean probeDefaultRejected = false;
    try {
      JsonLinesCli.dispatchTool(
          session, "sylph_probe", Map.of("op", "open", "from", "van_cp"));
    } catch (IllegalArgumentException expected) {
      probeDefaultRejected = expected.getMessage().contains("does not match");
    }
    assertTrue(probeDefaultRejected, "sylph_probe rejects ROM mismatch by default (allow_rom_mismatch=false)");

    // Positive: opt-in allow_rom_mismatch=true succeeds on expanded ROM for both sylph_sim & sylph_probe
    Map<String, Object> simOptIn = JsonLinesCli.dispatchTool(
        session, "sylph_sim",
        Map.of("from_slot", "van_cp", "allow_rom_mismatch", true,
            "candidates", List.of("-*3"), "max_frames", 5, "lean", true));
    assertEquals(1, ((Number) simOptIn.get("evaluated")).intValue(), "sylph_sim allow_rom_mismatch=true evaluated branch");

    Map<String, Object> probeOptIn = JsonLinesCli.dispatchTool(
        session, "sylph_probe",
        Map.of("op", "open", "from", "van_cp", "allow_rom_mismatch", true));
    String ph = String.valueOf(probeOptIn.get("handle"));
    Map<String, Object> pf = JsonLinesCli.dispatchTool(
        session, "sylph_probe", Map.of("op", "frames", "handle", ph, "count", 2));
    assertEquals(2, ((Number) pf.get("frames_run")).intValue(), "sylph_probe allow_rom_mismatch=true ran 2 frames");
    JsonLinesCli.dispatchTool(session, "sylph_probe", Map.of("op", "close", "handle", ph));

    // Negative SRAM guard: 64 KB ROM with 2 KB SRAM (header ramSize=1) MUST be rejected even with allow_rom_mismatch=true
    byte[] sramRom = expandedRom.clone();
    sramRom[0x7FD6] = 0x02; // ROM + RAM + Battery
    sramRom[0x7FD8] = 0x01; // 2 KB SRAM (was 0)
    Path sramRomPath = testWorkDir.resolve("homebrew-expanded-sram.sfc");
    Files.write(sramRomPath, sramRom);
    JsonLinesCli.dispatchTool(
        session, "sylph_reload_rom",
        Map.of("path", sramRomPath.toString(), "keep_state", false));

    boolean simSramRejected = false;
    try {
      JsonLinesCli.dispatchTool(
          session, "sylph_sim",
          Map.of("from_slot", "van_cp", "allow_rom_mismatch", true,
              "candidates", List.of("-*3"), "max_frames", 5, "lean", true));
    } catch (IllegalArgumentException expected) {
      simSramRejected = expected.getMessage().contains("does not match");
    }
    assertTrue(simSramRejected, "sylph_sim still rejects SRAM size mismatch even when allow_rom_mismatch=true");

    boolean probeSramRejected = false;
    try {
      JsonLinesCli.dispatchTool(
          session, "sylph_probe",
          Map.of("op", "open", "from", "van_cp", "allow_rom_mismatch", true));
    } catch (IllegalArgumentException expected) {
      probeSramRejected = expected.getMessage().contains("does not match");
    }
    assertTrue(probeSramRejected, "sylph_probe still rejects SRAM size mismatch even when allow_rom_mismatch=true");

    System.out.println("  -> PASS (?embed=1 + postMessage, sylph_reload_rom, live CGRAM/VRAM poke, opt-in allow_rom_mismatch + SRAM guard, sim commit Play pause)");
    passedTests++;
  }

  private static int le32(byte[] b, int off) {
    return (b[off] & 0xFF)
        | ((b[off + 1] & 0xFF) << 8)
        | ((b[off + 2] & 0xFF) << 16)
        | ((b[off + 3] & 0xFF) << 24);
  }

  private static byte[] lz4DecompressTest(byte[] src, int srcLen, int expectedLen) {
    byte[] dst = new byte[expectedLen];
    int ip = 0;
    int op = 0;
    while (ip < srcLen) {
      int token = src[ip++] & 0xFF;
      int litLen = token >>> 4;
      if (litLen == 15) {
        int b;
        do {
          b = src[ip++] & 0xFF;
          litLen += b;
        } while (b == 255);
      }
      System.arraycopy(src, ip, dst, op, litLen);
      ip += litLen;
      op += litLen;
      if (ip >= srcLen) {
        break;
      }
      int offset = (src[ip++] & 0xFF) | ((src[ip++] & 0xFF) << 8);
      int matchLen = (token & 0x0F) + 4;
      if ((token & 0x0F) == 15) {
        int b;
        do {
          b = src[ip++] & 0xFF;
          matchLen += b;
        } while (b == 255);
      }
      int ref = op - offset;
      for (int i = 0; i < matchLen; i++) {
        dst[op++] = dst[ref + i];
      }
    }
    assertEquals(expectedLen, op, "LZ4 decoded byte length");
    return dst;
  }

  static void assertTrue(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }

  static void assertEquals(Object expected, Object actual, String msg) {
    if (expected instanceof Double d1 && actual instanceof Double d2) {
      if (Math.abs(d1 - d2) > 1e-6) {
        throw new AssertionError(msg + " — expected: " + expected + ", actual: " + actual);
      }
      return;
    }
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(msg + " — expected: " + expected + ", actual: " + actual);
    }
  }
}
