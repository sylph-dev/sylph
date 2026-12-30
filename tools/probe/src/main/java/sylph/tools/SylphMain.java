package sylph.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.agent.AgentSession;
import sylph.agent.JsonLinesCli;
import sylph.agent.McpServer;
import sylph.agent.RegionRegistry;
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
        Path primaryRomPath = (args.length > 1 && !args[1].startsWith("--"))
            ? resolveExistingOrLiteral(args[1])
            : ensureDefaultHomebrewRom();
        LaunchConfig launch;
        try {
          launch = parseRegionLaunchConfig(args, primaryRomPath);
        } catch (IllegalArgumentException e) {
          System.err.println("[sylph] Error: " + e.getMessage());
          System.exit(2);
          return;
        }
        String webHost = findFlag(args, "--host", WebServer.DEFAULT_HOST);
        String webPassword = findFlag(args, "--password", null);
        String publicOrigin = findFlag(args, "--public-origin", null);
        boolean enableWeb = "serve".equals(cmd) || hasFlag(args, "--web")
            || webPassword != null || publicOrigin != null;
        int webPort = Integer.parseInt(findFlag(args, "--web-port", "8765"));
        int webFps = Integer.parseInt(findFlag(args, "--web-fps", "10"));
        String renderFlag = findFlag(args, "--render", "auto").trim().toLowerCase();
        AgentSession.RenderPolicy renderPolicy = "always".equals(renderFlag)
            ? AgentSession.RenderPolicy.ALWAYS
            : AgentSession.RenderPolicy.AUTO;
        String traceFlag = findFlag(args, "--trace", "full");
        boolean loadPlugins = !hasFlag(args, "--no-plugins");
        boolean runPrescan = hasFlag(args, "--prescan");
        boolean multi = launch.regions().size() > 1;

        Map<String, AgentSession> sessions = new LinkedHashMap<>();
        List<Map.Entry<AgentSession, Path>> sramBindings = new ArrayList<>();
        for (RegionLaunchSpec spec : launch.regions()) {
          String tag = multi ? ("[" + spec.id() + "] ") : "";
          byte[] romBytes = Files.readAllBytes(spec.romPath());
          if (spec.patchPath() != null) {
            Path patchPath = spec.patchPath().toAbsolutePath().normalize();
            byte[] patchBytes = Files.readAllBytes(patchPath);
            String fmt = sylph.core.Patcher.detectFormat(patchBytes);
            int origLen = romBytes.length;
            romBytes = sylph.core.Patcher.apply(romBytes, patchBytes);
            System.err.println("[sylph] " + tag + "Applied "
                + (fmt != null ? fmt.toUpperCase() : "PATCH")
                + " patch " + patchPath.getFileName()
                + " (" + origLen + " -> " + romBytes.length + " bytes, in-memory)");
          }
          Snes snes = new Snes();
          snes.loadRom(romBytes);
          DebugTracer tracer = new DebugTracer(snes);
          KnowledgeBase kb = new KnowledgeBase(
              spec.kbDir(),
              spec.slug(),
              snes.cart.header.name,
              snes.cart.header.sha256,
              snes.cart.header.crc32,
              snes.cart.header.mappingName());
          kb.loadIfExists();
          AgentSession session = new AgentSession(snes, tracer, kb);
          session.setCurrentRomPath(spec.romPath());

          if (spec.sramPath() != null) {
            session.setSramPath(spec.sramPath());
            sramBindings.add(Map.entry(session, spec.sramPath()));
            if (snes.cart.header.effectiveSramSize() > 0 && Files.isRegularFile(spec.sramPath())) {
              int loaded = session.loadSramFrom(spec.sramPath());
              System.err.println("[sylph] " + tag + "Loaded SRAM (" + loaded + " bytes) from " + spec.sramPath());
            }
          }
          session.setRenderPolicy(renderPolicy);
          session.setTraceLevel(traceFlag);
          if (spec.primary()) {
            System.err.println("[sylph] Turbo: render=" + session.renderPolicy().name().toLowerCase()
                + " trace=" + session.traceLevel() + " (change live via sylph_perf)");
          }
          if (loadPlugins) {
            Map<String, Object> pl = session.plugins().loadAll();
            System.err.println("[sylph] " + tag + "Plugins: "
                + ((List<?>) pl.get("loaded")).size() + " loaded, "
                + ((List<?>) pl.get("errors")).size() + " errors (dirs " + pl.get("search_dirs") + ")");
          }
          if (runPrescan) {
            Map<String, Object> psRes = session.romMap(
                Map.of("op", "prescan", "apply", true, "only_unmapped", true));
            System.err.println(
                "[sylph-prescan] " + tag + "Static Frame-0 pre-scan mapped "
                    + psRes.get("active_coverage_pct")
                    + "% active ROM ("
                    + psRes.get("containers_found")
                    + " static regions)");
          }
          sessions.put(spec.id(), session);
        }

        RegionRegistry registry = new RegionRegistry(launch.primaryId(), sessions);
        if (multi) {
          StringBuilder summary = new StringBuilder();
          for (RegionRegistry.RegionEntry entry : registry.entries()) {
            if (summary.length() > 0) summary.append(", ");
            summary.append(entry.id).append(" (");
            if (entry.primary) summary.append("primary, ");
            summary.append(entry.session.currentRomName()).append(")");
          }
          System.err.println("[sylph] Regions (" + registry.size() + "): " + summary);
        }

        WebServer webServer = null;
        if (enableWeb) {
          Map<String, ViewerTap> taps = new LinkedHashMap<>();
          for (RegionRegistry.RegionEntry entry : registry.entries()) {
            ViewerTap tap = new ViewerTap(webFps);
            entry.session.setFrameListener(tap::onFrameCompleted);
            entry.session.setRenderDemand(tap::wantsFrame);
            tap.onFrameCompleted(entry.session, true);
            taps.put(entry.id, tap);
          }
          try {
            webServer = new WebServer(registry, taps, webHost, webPort, webPassword, publicOrigin);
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

        final java.util.concurrent.atomic.AtomicBoolean sramSavedOnExit =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable saveSramOnce = () -> {
          if (!sramBindings.isEmpty() && sramSavedOnExit.compareAndSet(false, true)) {
            for (Map.Entry<AgentSession, Path> binding : sramBindings) {
              AgentSession session = binding.getKey();
              Path sidecar = binding.getValue();
              Snes snes = session.snes();
              if (snes.cart.header != null && snes.cart.header.effectiveSramSize() > 0) {
                synchronized (session) {
                  try {
                    Map<String, Object> sr = session.saveSramTo(sidecar);
                    if (Boolean.TRUE.equals(sr.get("saved"))) {
                      System.err.println("[sylph] Saved SRAM (" + sr.get("bytes") + " bytes) to " + sidecar);
                    }
                  } catch (Exception e) {
                    System.err.println("[sylph] Warning: failed to save SRAM to " + sidecar + ": " + e.getMessage());
                  }
                }
              }
            }
          }
        };
        Thread sramHook = new Thread(saveSramOnce, "sylph-sram-shutdown");
        if (!sramBindings.isEmpty()) {
          Runtime.getRuntime().addShutdownHook(sramHook);
        }

        try {
          if ("serve".equals(cmd)) {
            Thread.currentThread().join();
          } else if ("mcp".equals(cmd)) {
            McpServer.runStdioLoop(registry);
          } else {
            JsonLinesCli.runInteractiveLoop(registry);
          }
        } finally {
          if (webServer != null) {
            webServer.close();
          }
          saveSramOnce.run();
          if (!sramBindings.isEmpty()) {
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

  /** Resolved launch specification for a single ROM region. */
  public record RegionLaunchSpec(
      String id,
      boolean primary,
      Path romPath,
      String slug,
      Path kbDir,
      Path patchPath,
      Path sramPath) {}

  /** Resolved primary + secondary region launch specifications. */
  public record LaunchConfig(String primaryId, List<RegionLaunchSpec> regions) {}

  /**
   * Parses {@code --region}, repeatable {@code --region-rom <id>=<path>}, repeatable
   * {@code --region-kb <id>=<dir>}, and repeatable {@code --region-patch <id>=<path>} alongside
   * {@code --kb-dir}, {@code --patch}, {@code --sram}, and {@code --persist-sram}.
   *
   * <p>Guarantees valid, unique, lowercase region slugs and strictly non-colliding KB directories
   * (and SRAM sidecar paths when {@code --persist-sram} is enabled).
   */
  public static LaunchConfig parseRegionLaunchConfig(String[] args, Path primaryRomPath) {
    List<String> regionFlags = findAllFlags(args, "--region");
    if (regionFlags.size() > 1) {
      throw new IllegalArgumentException("--region may only be specified once");
    }
    String primaryId = regionFlags.isEmpty()
        ? RegionRegistry.DEFAULT_PRIMARY_REGION
        : RegionRegistry.normalizeRegionId(regionFlags.get(0));

    Map<String, Path> romById = new LinkedHashMap<>();
    romById.put(primaryId, primaryRomPath);
    for (String raw : findAllFlags(args, "--region-rom")) {
      String[] kv = splitIdEqualsValue("--region-rom", raw);
      String id = RegionRegistry.normalizeRegionId(kv[0]);
      if (romById.containsKey(id)) {
        throw new IllegalArgumentException("Duplicate region ID: '" + id + "'");
      }
      romById.put(id, resolveExistingOrLiteral(kv[1]));
    }

    Map<String, String> regionKbFlags = new LinkedHashMap<>();
    for (String raw : findAllFlags(args, "--region-kb")) {
      String[] kv = splitIdEqualsValue("--region-kb", raw);
      String id = RegionRegistry.normalizeRegionId(kv[0]);
      if (!romById.containsKey(id)) {
        throw new IllegalArgumentException("--region-kb references unknown region '" + id + "'");
      }
      if (regionKbFlags.containsKey(id)) {
        throw new IllegalArgumentException("Duplicate --region-kb for region '" + id + "'");
      }
      regionKbFlags.put(id, kv[1]);
    }

    Map<String, String> regionPatchFlags = new LinkedHashMap<>();
    for (String raw : findAllFlags(args, "--region-patch")) {
      String[] kv = splitIdEqualsValue("--region-patch", raw);
      String id = RegionRegistry.normalizeRegionId(kv[0]);
      if (!romById.containsKey(id)) {
        throw new IllegalArgumentException("--region-patch references unknown region '" + id + "'");
      }
      if (regionPatchFlags.containsKey(id)) {
        throw new IllegalArgumentException("Duplicate --region-patch for region '" + id + "'");
      }
      regionPatchFlags.put(id, kv[1]);
    }

    String primaryKbFlag = findFlagStrict(args, "--kb-dir");
    if (primaryKbFlag != null && regionKbFlags.containsKey(primaryId)) {
      throw new IllegalArgumentException(
          "Specify either --kb-dir or --region-kb " + primaryId + "=..., not both");
    }
    String primaryPatchFlag = findFlagStrict(args, "--patch");
    if (primaryPatchFlag != null && regionPatchFlags.containsKey(primaryId)) {
      throw new IllegalArgumentException(
          "Specify either --patch or --region-patch " + primaryId + "=..., not both");
    }
    String sramFlag = findFlagStrict(args, "--sram");
    boolean persistSram = hasFlag(args, "--persist-sram");

    Map<String, Path> kbById = new LinkedHashMap<>();
    Map<String, String> slugById = new LinkedHashMap<>();
    Map<Path, String> kbOwners = new LinkedHashMap<>();

    // 1. Primary KB directory
    String primaryBaseSlug = romSlug(primaryRomPath);
    String explicitPrimaryKb = regionKbFlags.containsKey(primaryId)
        ? regionKbFlags.get(primaryId)
        : primaryKbFlag;
    Path primaryKbDir = resolveSylphPath(
        explicitPrimaryKb != null ? explicitPrimaryKb : ("kb/" + primaryBaseSlug));
    Path primaryKbNorm = primaryKbDir.toAbsolutePath().normalize();
    kbById.put(primaryId, primaryKbDir);
    slugById.put(primaryId, primaryBaseSlug);
    kbOwners.put(primaryKbNorm, primaryId);

    // 2. Reserve explicit --region-kb directories first and reject any collision.
    for (Map.Entry<String, Path> re : romById.entrySet()) {
      String id = re.getKey();
      if (id.equals(primaryId)) continue;
      String explicitKb = regionKbFlags.get(id);
      if (explicitKb != null) {
        Path kbDir = resolveSylphPath(explicitKb);
        Path norm = kbDir.toAbsolutePath().normalize();
        String existingOwner = kbOwners.get(norm);
        if (existingOwner != null) {
          throw new IllegalArgumentException(
              "KB directory collision between regions '" + existingOwner + "' and '" + id
                  + "': " + kbDir);
        }
        kbById.put(id, kbDir);
        slugById.put(id, romSlug(re.getValue()));
        kbOwners.put(norm, id);
      }
    }

    // 3. Auto-derive strictly non-colliding KB directories for remaining secondary regions.
    for (Map.Entry<String, Path> re : romById.entrySet()) {
      String id = re.getKey();
      if (kbById.containsKey(id)) continue;
      String baseSlug = romSlug(re.getValue());
      String chosenSlug = baseSlug;
      Path chosenDir = resolveSylphPath("kb/" + chosenSlug);
      if (kbOwners.containsKey(chosenDir.toAbsolutePath().normalize())) {
        chosenSlug = baseSlug + "-" + id;
        chosenDir = resolveSylphPath("kb/" + chosenSlug);
        int suffix = 2;
        while (kbOwners.containsKey(chosenDir.toAbsolutePath().normalize())) {
          chosenSlug = baseSlug + "-" + id + "-" + suffix++;
          chosenDir = resolveSylphPath("kb/" + chosenSlug);
        }
      }
      kbById.put(id, chosenDir);
      slugById.put(id, chosenSlug);
      kbOwners.put(chosenDir.toAbsolutePath().normalize(), id);
    }

    // 4. Patches and SRAM sidecars (disambiguate --persist-sram if two regions share a ROM path).
    Set<Path> usedSram = new LinkedHashSet<>();
    List<RegionLaunchSpec> specs = new ArrayList<>(romById.size());
    for (Map.Entry<String, Path> re : romById.entrySet()) {
      String id = re.getKey();
      boolean isPrimary = id.equals(primaryId);
      Path romPath = re.getValue();
      String patchRaw = isPrimary
          ? (regionPatchFlags.containsKey(id) ? regionPatchFlags.get(id) : primaryPatchFlag)
          : regionPatchFlags.get(id);
      Path patchPath = (patchRaw != null && !patchRaw.isBlank())
          ? resolveExistingOrLiteral(patchRaw)
          : null;

      Path sramPath = null;
      if (isPrimary && sramFlag != null && !sramFlag.isBlank()) {
        sramPath = Path.of(sramFlag).toAbsolutePath().normalize();
        usedSram.add(sramPath);
      } else if (persistSram) {
        Path absRom = romPath.toAbsolutePath().normalize();
        String fn = absRom.getFileName().toString();
        int dot = fn.lastIndexOf('.');
        String stem = dot > 0 ? fn.substring(0, dot) : fn;
        Path candidate = absRom.getParent() != null
            ? absRom.getParent().resolve(stem + ".srm")
            : Path.of(stem + ".srm");
        if (!usedSram.add(candidate.toAbsolutePath().normalize())) {
          candidate = absRom.getParent() != null
              ? absRom.getParent().resolve(stem + "." + id + ".srm")
              : Path.of(stem + "." + id + ".srm");
          int suffix = 2;
          while (!usedSram.add(candidate.toAbsolutePath().normalize())) {
            String alt = stem + "." + id + "." + suffix++ + ".srm";
            candidate = absRom.getParent() != null ? absRom.getParent().resolve(alt) : Path.of(alt);
          }
        }
        sramPath = candidate;
      }

      specs.add(new RegionLaunchSpec(
          id, isPrimary, romPath, slugById.get(id), kbById.get(id), patchPath, sramPath));
    }
    return new LaunchConfig(primaryId, List.copyOf(specs));
  }

  private static String romSlug(Path romPath) {
    String fn = romPath.getFileName() != null ? romPath.getFileName().toString() : "rom";
    String slug = fn.replaceFirst("\\.[^.]+$", "");
    return slug.isBlank() ? "rom" : slug;
  }

  private static String[] splitIdEqualsValue(String flag, String raw) {
    int eq = raw.indexOf('=');
    if (eq <= 0 || eq >= raw.length() - 1) {
      throw new IllegalArgumentException(flag + " requires <id>=<value> (got '" + raw + "')");
    }
    String id = raw.substring(0, eq).trim();
    String val = raw.substring(eq + 1).trim();
    if (id.isEmpty() || val.isEmpty()) {
      throw new IllegalArgumentException(flag + " requires non-empty <id>=<value> (got '" + raw + "')");
    }
    return new String[] {id, val};
  }

  private static List<String> findAllFlags(String[] args, String flag) {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      if (flag.equalsIgnoreCase(args[i])) {
        if (i + 1 >= args.length) {
          throw new IllegalArgumentException("Missing value for " + flag);
        }
        out.add(args[++i]);
      }
    }
    return out;
  }

  private static String findFlagStrict(String[] args, String flag) {
    String found = null;
    for (int i = 0; i < args.length; i++) {
      if (flag.equalsIgnoreCase(args[i])) {
        if (i + 1 >= args.length) {
          throw new IllegalArgumentException("Missing value for " + flag);
        }
        found = args[++i];
      }
    }
    return found;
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
                      --region ID --region-rom ID=PATH --region-kb ID=DIR --region-patch ID=PATH
                      --render auto|always --trace full|off --no-plugins
        """.formatted(sylph.core.SylphVersion.current()));
  }
}
