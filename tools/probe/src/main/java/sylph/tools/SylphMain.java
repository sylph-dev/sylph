package sylph.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.McpServer;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.DiscoveryPipeline;
import sylph.discovery.Grader;
import sylph.discovery.KnowledgeBase;
import sylph.homebrew.HomebrewRomBuilder;
import sylph.web.ViewerTap;
import sylph.web.WebServer;

/**
 * Main CLI launcher for Sylph:
 * - {@code sylph version}
 * - {@code sylph help [tool | topic]}
 * - {@code sylph build-homebrew [dir]}
 * - {@code sylph probe [rom.sfc]}
 * - {@code sylph prescan [rom.sfc] [--kb-dir kb/<slug>] [--dry-run]}
 * - {@code sylph discover [rom.sfc] [--kb-dir kb/homebrew-quest] [--answer-key homebrew/answer-key.toml]}
 * - {@code sylph serve [rom.sfc] [--web-port 8765] [--web-fps 10] [--prescan]}
 * - {@code sylph cli [rom.sfc] [--web] [--web-port 8765] [--web-fps 10]}
 * - {@code sylph mcp [rom.sfc] [--web] [--web-port 8765] [--web-fps 10]}
 * - {@code sylph plugin new|build|list ...}
 */
public final class SylphMain {

  private SylphMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 0 || "--help".equals(args[0]) || "-h".equals(args[0])) {
      printUsage();
      return;
    }
    if ("--version".equals(args[0]) || "-v".equals(args[0]) || "version".equalsIgnoreCase(args[0])) {
      System.out.println("Sylph " + sylph.core.SylphVersion.current());
      return;
    }

    String cmd = args[0].toLowerCase();
    switch (cmd) {
      case "help" -> {
        String target = args.length > 1 ? args[1] : null;
        System.out.print(sylph.agent.ToolCatalog.formatCliHelp(target));
      }
      case "build-homebrew" -> {
        Path outDir = args.length > 1
            ? Path.of(args[1])
            : Path.of(System.getProperty("java.io.tmpdir"), "sylph-homebrew");
        HomebrewRomBuilder.buildToDirectory(outDir);
        System.out.println("Built homebrew ROM and answer key in: " + outDir.toAbsolutePath());
      }
      case "probe" -> {
        Path romPath = args.length > 1 ? resolveExistingOrLiteral(args[1]) : ensureDefaultHomebrewRom();
        System.out.print(RomProbe.probeRom(romPath));
      }
      case "plugin", "plugins" -> runPluginCommand(args);
      case "prescan" -> {
        Path romPath = (args.length > 1 && !args[1].startsWith("--"))
            ? resolveExistingOrLiteral(args[1])
            : ensureDefaultHomebrewRom();
        String defaultSlug = romPath.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        Path kbDir = resolveSylphPath(findFlag(args, "--kb-dir", "kb/" + defaultSlug));
        boolean apply = hasFlag(args, "--apply") || !hasFlag(args, "--dry-run");

        byte[] romBytes = Files.readAllBytes(romPath);
        Snes snes = new Snes();
        snes.loadRom(romBytes);
        DebugTracer tracer = new DebugTracer(snes);
        KnowledgeBase kb = new KnowledgeBase(
            kbDir,
            defaultSlug,
            snes.cart.header.name,
            snes.cart.header.sha256,
            snes.cart.header.crc32,
            snes.cart.header.mappingName());
        if (apply) {
          kb.loadIfExists();
        }
        AgentSession session = new AgentSession(snes, tracer, kb);
        session.setCurrentRomPath(romPath);
        java.util.Map<String, Object> res = session.romMap(
            java.util.Map.of("op", "prescan", "apply", apply, "only_unmapped", true));
        System.out.println("=== SYLPH FRAME-0 STATIC ROM PRE-SCAN ===");
        System.out.println("ROM: " + romPath.getFileName() + " (" + snes.cart.header.name + " / " + snes.cart.header.mappingName() + ")");
        System.out.println("Active Coverage: " + res.get("active_coverage_pct") + "% | Total Mapped: " + res.get("mapped_pct") + "% | Applied to KB: " + apply);
        System.out.println("Summary: " + sylph.agent.JsonUtil.toJson(res.get("prescan_summary")));
      }
      case "discover" -> {
        Path romPath = (args.length > 1 && !args[1].startsWith("--"))
            ? resolveExistingOrLiteral(args[1])
            : ensureDefaultHomebrewRom();
        Path kbDir = resolveSylphPath(findFlag(args, "--kb-dir", "kb/homebrew-quest"));
        String answerKeyArg = findFlag(args, "--answer-key", "homebrew/answer-key.toml");

        byte[] romBytes = Files.readAllBytes(romPath);
        Snes snes = new Snes();
        snes.loadRom(romBytes);
        DebugTracer tracer = new DebugTracer(snes);

        KnowledgeBase kb = DiscoveryPipeline.runAutomatedDiscovery(snes, tracer, kbDir, "homebrew-quest");
        System.out.println("Discovery completed. Knowledge Base written to: " + kbDir.toAbsolutePath());
        System.out.println("Confirmed symbols: " + kb.symbols().size() + " | Experiments: " + kb.experiments().size());

        Path answerKeyPath = resolveExistingOrLiteral(answerKeyArg);
        if (Files.exists(answerKeyPath)) {
          Grader.GradeReport report = Grader.gradeAgainstAnswerKey(kb, answerKeyPath);
          System.out.print(report.formatSummary());
        }
      }
      case "cli", "mcp", "serve" -> {
        Path romPath = (args.length > 1 && !args[1].startsWith("--"))
            ? resolveExistingOrLiteral(args[1])
            : ensureDefaultHomebrewRom();
        String webHost = findFlag(args, "--host", WebServer.DEFAULT_HOST);
        String webPassword = findFlag(args, "--password", null);
        String publicOrigin = findFlag(args, "--public-origin", null);
        boolean enableWeb = "serve".equals(cmd) || hasFlag(args, "--web")
            || webPassword != null || publicOrigin != null;
        int webPort = Integer.parseInt(findFlag(args, "--web-port", "8765"));
        int webFps = Integer.parseInt(findFlag(args, "--web-fps", "10"));
        String patchFlag = findFlag(args, "--patch", null);
        String sramFlag = findFlag(args, "--sram", null);
        boolean persistSram = hasFlag(args, "--persist-sram");
        String defaultSlug = romPath.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        Path kbDir = resolveSylphPath(findFlag(args, "--kb-dir", "kb/" + defaultSlug));

        byte[] romBytes = Files.readAllBytes(romPath);
        if (patchFlag != null && !patchFlag.isBlank()) {
          Path patchPath = resolveExistingOrLiteral(patchFlag).toAbsolutePath().normalize();
          byte[] patchBytes = Files.readAllBytes(patchPath);
          String fmt = sylph.core.Patcher.detectFormat(patchBytes);
          int origLen = romBytes.length;
          romBytes = sylph.core.Patcher.apply(romBytes, patchBytes);
          System.err.println("[sylph] Applied "
              + (fmt != null ? fmt.toUpperCase() : "PATCH")
              + " patch " + patchPath.getFileName()
              + " (" + origLen + " -> " + romBytes.length + " bytes, in-memory)");
        }
        Snes snes = new Snes();
        snes.loadRom(romBytes);
        DebugTracer tracer = new DebugTracer(snes);
        KnowledgeBase kb = new KnowledgeBase(
            kbDir,
            defaultSlug,
            snes.cart.header.name,
            snes.cart.header.sha256,
            snes.cart.header.crc32,
            snes.cart.header.mappingName());
        kb.loadIfExists();
        AgentSession session = new AgentSession(snes, tracer, kb);
        session.setCurrentRomPath(romPath);

        Path sramSidecar = null;
        if (sramFlag != null && !sramFlag.isBlank()) {
          sramSidecar = Path.of(sramFlag).toAbsolutePath().normalize();
        } else if (persistSram) {
          Path absRom = romPath.toAbsolutePath().normalize();
          String fn = absRom.getFileName().toString();
          int dot = fn.lastIndexOf('.');
          String srmName = (dot > 0 ? fn.substring(0, dot) : fn) + ".srm";
          sramSidecar = absRom.getParent() != null ? absRom.getParent().resolve(srmName) : Path.of(srmName);
        }
        if (sramSidecar != null) {
          session.setSramPath(sramSidecar);
          if (snes.cart.header.effectiveSramSize() > 0 && Files.isRegularFile(sramSidecar)) {
            int loaded = session.loadSramFrom(sramSidecar);
            System.err.println("[sylph] Loaded SRAM (" + loaded + " bytes) from " + sramSidecar);
          }
        }
        String renderFlag = findFlag(args, "--render", "auto").trim().toLowerCase();
        session.setRenderPolicy("always".equals(renderFlag)
            ? AgentSession.RenderPolicy.ALWAYS
            : AgentSession.RenderPolicy.AUTO);
        session.setTraceLevel(findFlag(args, "--trace", "full"));
        System.err.println("[sylph] Turbo: render=" + session.renderPolicy().name().toLowerCase()
            + " trace=" + session.traceLevel() + " (change live via sylph_perf)");
        if (!hasFlag(args, "--no-plugins")) {
          java.util.Map<String, Object> pl = session.plugins().loadAll();
          System.err.println("[sylph] Plugins: " + ((java.util.List<?>) pl.get("loaded")).size() + " loaded, "
              + ((java.util.List<?>) pl.get("errors")).size() + " errors (dirs " + pl.get("search_dirs") + ")");
        }
        if (hasFlag(args, "--prescan")) {
          java.util.Map<String, Object> psRes = session.romMap(
              java.util.Map.of("op", "prescan", "apply", true, "only_unmapped", true));
          System.err.println(
              "[sylph-prescan] Static Frame-0 pre-scan mapped "
                  + psRes.get("active_coverage_pct")
                  + "% active ROM ("
                  + psRes.get("containers_found")
                  + " static regions)");
        }

        WebServer webServer = null;
        if (enableWeb) {
          ViewerTap tap = new ViewerTap(webFps);
          session.setFrameListener(tap::onFrameCompleted);
          session.setRenderDemand(tap::wantsFrame);
          tap.onFrameCompleted(session, true);
          try {
            webServer = new WebServer(tap, session, webHost, webPort, webPassword, publicOrigin);
          } catch (IllegalArgumentException e) {
            System.err.println("[sylph-web] Error: " + e.getMessage());
            System.exit(2);
          }
          webServer.start();
          System.err.println("[sylph-web] Live viewer listening at " + webServer.url()
              + " (bind=" + webServer.host() + ":" + webServer.port()
              + (webServer.isPasswordProtected() ? ", password-protected, 7-day access" : ", unauthenticated loopback")
              + (webServer.publicOrigin() != null ? ", origin=" + webServer.publicOrigin() : "")
              + ")");
        }

        final Path finalSramSidecar = sramSidecar;
        final java.util.concurrent.atomic.AtomicBoolean sramSavedOnExit =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable saveSramOnce = () -> {
          if (finalSramSidecar != null
              && snes.cart.header != null
              && snes.cart.header.effectiveSramSize() > 0
              && sramSavedOnExit.compareAndSet(false, true)) {
            synchronized (session) {
              try {
                java.util.Map<String, Object> sr = session.saveSramTo(finalSramSidecar);
                if (Boolean.TRUE.equals(sr.get("saved"))) {
                  System.err.println("[sylph] Saved SRAM (" + sr.get("bytes") + " bytes) to " + finalSramSidecar);
                }
              } catch (Exception e) {
                System.err.println("[sylph] Warning: failed to save SRAM to " + finalSramSidecar + ": " + e.getMessage());
              }
            }
          }
        };
        Thread sramHook = new Thread(saveSramOnce, "sylph-sram-shutdown");
        if (finalSramSidecar != null) {
          Runtime.getRuntime().addShutdownHook(sramHook);
        }

        try {
          if ("serve".equals(cmd)) {
            Thread.currentThread().join();
          } else if ("mcp".equals(cmd)) {
            McpServer.runStdioLoop(session);
          } else {
            JsonLinesCli.runInteractiveLoop(session);
          }
        } finally {
          if (webServer != null) {
            webServer.close();
          }
          saveSramOnce.run();
          if (finalSramSidecar != null) {
            try {
              Runtime.getRuntime().removeShutdownHook(sramHook);
            } catch (IllegalStateException ignored) {
              // JVM is already shutting down
            }
          }
        }
      }
      default -> {
        System.err.println("Unknown command: " + cmd);
        printUsage();
        System.exit(1);
      }
    }
  }

  /** ./sylph plugin new <id> [--kb <slug> | --global] | build <dir> | list [--kb <slug>] */
  private static void runPluginCommand(String[] args) throws Exception {
    String sub = args.length > 1 ? args[1].toLowerCase() : "help";
    switch (sub) {
      case "new" -> {
        if (args.length < 3) throw new IllegalArgumentException("usage: ./sylph plugin new <id> [--kb <slug> | --global]");
        String kbSlug = findFlag(args, "--kb", null);
        Path base = (kbSlug != null && !hasFlag(args, "--global"))
            ? resolveSylphPath("kb/" + kbSlug + "/plugins")
            : resolveSylphPath("plugins");
        Files.createDirectories(base);
        Path dir = sylph.agent.PluginBuilder.scaffold(base, args[2]);
        System.out.println("Created plugin source dir: " + dir.toAbsolutePath());
        System.out.println("Build:  ./sylph plugin build " + dir + "   (or sylph_plugin(op='build', dir='" + args[2] + "'))");
      }
      case "build" -> {
        if (args.length < 3) throw new IllegalArgumentException("usage: ./sylph plugin build <source-dir>");
        Path dir = resolveExistingOrLiteral(args[2]).toAbsolutePath().normalize();
        Path out = dir.getParent().resolve(dir.getFileName() + ".jar");
        System.out.println(sylph.agent.JsonUtil.toJson(sylph.agent.PluginBuilder.build(dir, out)));
      }
      case "list" -> {
        String kbSlug = findFlag(args, "--kb", null);
        java.util.List<Path> dirs = new java.util.ArrayList<>(java.util.List.of(resolveSylphPath("plugins")));
        if (kbSlug != null) dirs.add(resolveSylphPath("kb/" + kbSlug + "/plugins"));
        for (Path d : dirs) {
          System.out.println(d.toAbsolutePath() + ":");
          if (!Files.isDirectory(d)) { System.out.println("  (missing)"); continue; }
          try (var st = Files.list(d)) {
            st.sorted().forEach(p -> System.out.println("  " + p.getFileName() + (Files.isDirectory(p) ? "/" : "")));
          }
        }
      }
      default -> System.out.println("""
          Usage:
            ./sylph plugin new <id> [--kb <slug> | --global]   Scaffold a plugin source dir
            ./sylph plugin build <source-dir>                   Compile into <source-dir>.jar (next to it)
            ./sylph plugin list [--kb <slug>]                   List plugin dirs
          Running servers load sylph/plugins/*.jar and kb/<slug>/plugins/*.jar at startup (--no-plugins to skip);
          hot (re)load with the sylph_plugin tool.
          """);
    }
  }

  private static Path resolveSylphPath(String p) {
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

  private static Path resolveExistingOrLiteral(String p) {
    Path direct = Path.of(p);
    if (Files.exists(direct)) {
      return direct;
    }
    String root = System.getProperty("sylph.root");
    if (root != null && !root.isBlank()) {
      Path underRoot = Path.of(root).resolve(p);
      if (Files.exists(underRoot)) {
        return underRoot;
      }
    }
    return direct;
  }

  private static Path ensureDefaultHomebrewRom() throws Exception {
    Path dir = Path.of(System.getProperty("java.io.tmpdir"), "sylph-homebrew");
    Path rom = dir.resolve("homebrew-quest.sfc");
    if (!Files.exists(rom)) {
      HomebrewRomBuilder.buildToDirectory(dir);
    }
    return rom;
  }

  private static boolean hasFlag(String[] args, String flag) {
    for (String a : args) {
      if (flag.equalsIgnoreCase(a)) return true;
    }
    return false;
  }

  private static String findFlag(String[] args, String flag, String defaultVal) {
    for (int i = 0; i < args.length - 1; i++) {
      if (flag.equalsIgnoreCase(args[i])) {
        return args[i + 1];
      }
    }
    return defaultVal;
  }

  private static void printUsage() {
    System.out.println("""
        Sylph %s — Deterministic SNES Emulator, Agent Harness & Game Discovery Suite

        Usage:
          ./sylph version                    Print Sylph version
          ./sylph help [tool | topic]        Print full schema & examples for any tool or workflow topic
          ./sylph prescan [rom.sfc]          Run Frame-0 static call-graph, multi-codec & BRR/GFX pre-scan
          ./sylph serve [rom.sfc] [--prescan] Start Live Web Workbench (?view=play for 60 FPS Play Mode) & HTTP API
          ./sylph mcp [rom.sfc] [--prescan]  Run stdio MCP JSON-RPC 2.0 server (with full JSON Schemas)
          ./sylph cli [rom.sfc] [--prescan]  Run interactive JSON-lines LLM controller CLI
          ./sylph probe [rom.sfc]            Inspect SNES cartridge header & disassemble vectors
          ./sylph discover [rom.sfc]         Run autonomous scientific discovery & grade against answer-key
          ./sylph build-homebrew [dir]       Build homebrew-quest.sfc and answer-key.toml
          ./sylph test                       Run full end-to-end verification test suite
          ./sylph plugin new|build|list      Scaffold / compile / list Java plugins (game tools + web panels)

        Server flags: --host ADDR (default 127.0.0.1) --web-port N --web-fps N --password PW --public-origin https://...
                      --patch FILE.{bps|ips} --sram FILE.srm --persist-sram --prescan --kb-dir DIR
                      --render auto|always --trace full|off --no-plugins
        """.formatted(sylph.core.SylphVersion.current()));
  }
}
