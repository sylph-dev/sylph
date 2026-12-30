package sylph.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single Source-of-Truth Tool Schema, Topic Guide &amp; Self-Documentation Registry for Sylph.
 *
 * <p>Powers:
 * <ul>
 *   <li>{@code McpServer.toolDefinitions()} — full JSON Schema {@code inputSchema} (properties,
 *       enums, defaults, required fields, and return-shape summaries) so MCP agents never need to
 *       read Java source code.</li>
 *   <li>{@code sylph_help} tool (over MCP, JSON-Lines CLI, and HTTP {@code POST /api/tool}).</li>
 *   <li>{@code GET /api/help} HTTP endpoint on {@code WebServer}.</li>
 *   <li>{@code ./sylph help [tool|topic]} CLI command.</li>
 * </ul>
 */
public final class ToolCatalog {

  public record ToolSpec(
      String name,
      List<String> aliases,
      String category,
      String modeRequired,
      String summary,
      Map<String, Object> inputSchema,
      Map<String, String> returns,
      List<Map<String, Object>> examples) {}

  private static final List<ToolSpec> TOOLS = buildTools();
  private static final Map<String, String> TOPICS = buildTopics();

  private ToolCatalog() {}

  public static List<ToolSpec> allTools() {
    return TOOLS;
  }

  public static ToolSpec findTool(String query) {
    if (query == null || query.isBlank()) return null;
    String norm = query.trim().toLowerCase();
    String withPrefix = norm.startsWith("sylph_") ? norm : ("sylph_" + norm);
    for (ToolSpec t : TOOLS) {
      if (t.name().equalsIgnoreCase(norm) || t.name().equalsIgnoreCase(withPrefix)) {
        return t;
      }
      for (String a : t.aliases()) {
        if (a.equalsIgnoreCase(norm) || a.equalsIgnoreCase(withPrefix)) {
          return t;
        }
      }
    }
    return null;
  }

  public static List<Map<String, Object>> mcpToolDefinitions() {
    List<Map<String, Object>> list = new ArrayList<>(TOOLS.size());
    for (ToolSpec t : TOOLS) {
      Map<String, Object> def = new LinkedHashMap<>();
      def.put("name", t.name());
      StringBuilder desc = new StringBuilder(t.summary());
      if (!t.returns().isEmpty()) {
        desc.append(" Returns: ").append(String.join(", ", t.returns().keySet())).append(".");
      }
      def.put("description", desc.toString());
      def.put("inputSchema", t.inputSchema());
      list.add(def);
    }
    return list;
  }

  public static Map<String, Object> helpPayload(Map<String, Object> args) {
    String toolQuery = args != null && args.containsKey("tool") ? String.valueOf(args.get("tool")).trim() : null;
    String topicQuery = args != null && args.containsKey("topic") ? String.valueOf(args.get("topic")).trim() : null;

    if (toolQuery != null && !toolQuery.isEmpty()) {
      ToolSpec t = findTool(toolQuery);
      if (t == null) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("found", false);
        err.put("query", toolQuery);
        err.put("available_tools", TOOLS.stream().map(ToolSpec::name).toList());
        err.put("available_topics", new ArrayList<>(TOPICS.keySet()));
        return err;
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("found", true);
      out.put("name", t.name());
      out.put("aliases", t.aliases());
      out.put("category", t.category());
      out.put("mode_required", t.modeRequired());
      out.put("summary", t.summary());
      out.put("input_schema", t.inputSchema());
      out.put("returns", t.returns());
      out.put("examples", t.examples());
      return out;
    }

    if (topicQuery != null && !topicQuery.isEmpty()) {
      String key = topicQuery.toLowerCase();
      String body = TOPICS.get(key);
      Map<String, Object> out = new LinkedHashMap<>();
      if (body == null) {
        out.put("found", false);
        out.put("query", topicQuery);
        out.put("available_topics", new ArrayList<>(TOPICS.keySet()));
        return out;
      }
      out.put("found", true);
      out.put("topic", key);
      out.put("guide", body);
      return out;
    }

    Map<String, Object> overview = new LinkedHashMap<>();
    overview.put("title", "Sylph Agent & Research Tool Reference");
    overview.put("transports", Map.of(
        "http_tool_rpc", "POST http://127.0.0.1:<port>/api/tool with JSON {\"tool\":\"sylph_step\",\"args\":{...}} -> {\"ok\":true,\"tool\":...,\"result\":{...}}",
        "http_help", "GET http://127.0.0.1:<port>/api/help (optional ?tool=sylph_rom_map or ?topic=rom_mapping)",
        "http_inspect", "GET http://127.0.0.1:<port>/api/inspect (full workbench state; ?x=120&y=80 for Click-to-Inspect)",
        "cli_json_lines", "./sylph cli <rom.sfc> [--prescan] (one JSON object per line on stdin -> one JSON response per line)",
        "mcp_stdio", "./sylph mcp <rom.sfc> [--prescan] (Model Context Protocol JSON-RPC 2.0 over stdio)"));
    overview.put("topics", new ArrayList<>(TOPICS.keySet()));
    overview.put("hint", "Call sylph_help with {\"tool\":\"<name>\"} for full parameter/return schemas & examples, or {\"topic\":\"<topic>\"} for workflow guides.");

    List<Map<String, Object>> summaryList = new ArrayList<>(TOOLS.size());
    for (ToolSpec t : TOOLS) {
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("name", t.name());
      item.put("category", t.category());
      item.put("mode", t.modeRequired());
      item.put("summary", t.summary());
      summaryList.add(item);
    }
    overview.put("tools", summaryList);
    return overview;
  }

  @SuppressWarnings("unchecked")
  public static String formatCliHelp(String target) {
    if (target != null && !target.isBlank()) {
      ToolSpec t = findTool(target);
      if (t != null) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== ").append(t.name()).append(" (").append(t.category()).append(") ===\n");
        if (!t.aliases().isEmpty()) {
          sb.append("Aliases: ").append(String.join(", ", t.aliases())).append("\n");
        }
        sb.append("Mode:    ").append(t.modeRequired()).append("\n");
        sb.append("Summary: ").append(t.summary()).append("\n\n");
        sb.append("Parameters:\n");
        Map<String, Object> props = (Map<String, Object>) t.inputSchema().getOrDefault("properties", Map.of());
        if (props.isEmpty()) {
          sb.append("  (none)\n");
        } else {
          for (Map.Entry<String, Object> e : props.entrySet()) {
            Map<String, Object> pm = (Map<String, Object>) e.getValue();
            sb.append("  - ").append(e.getKey())
                .append(" (").append(pm.getOrDefault("type", "any")).append("): ")
                .append(pm.getOrDefault("description", ""));
            if (pm.containsKey("enum")) {
              sb.append(" | values: ").append(pm.get("enum"));
            }
            if (pm.containsKey("default")) {
              sb.append(" [default: ").append(pm.get("default")).append("]");
            }
            sb.append("\n");
          }
        }
        sb.append("\nReturns:\n");
        for (Map.Entry<String, String> r : t.returns().entrySet()) {
          sb.append("  - ").append(r.getKey()).append(": ").append(r.getValue()).append("\n");
        }
        sb.append("\nExamples:\n");
        for (Map<String, Object> ex : t.examples()) {
          sb.append("  ").append(JsonUtil.toJson(Map.of("tool", t.name(), "args", ex))).append("\n");
        }
        return sb.toString();
      }
      String guide = TOPICS.get(target.trim().toLowerCase());
      if (guide != null) {
        return "=== TOPIC: " + target.trim().toLowerCase() + " ===\n" + guide + "\n";
      }
      return "Unknown tool or topic: '" + target + "'.\nAvailable topics: "
          + TOPICS.keySet() + "\nAvailable tools: "
          + TOOLS.stream().map(ToolSpec::name).toList() + "\n";
    }

    StringBuilder sb = new StringBuilder();
    sb.append("""
        Sylph — Deterministic SNES Emulator, Research Workbench & LLM Agent Suite

        CLI Commands:
          ./sylph prescan <rom.sfc> [--kb-dir kb/<slug>] [--dry-run]
              Run Frame-0 static 65C816 call-graph, multi-codec compression, BRR/SNESMOD & 4bpp pre-scan.
          ./sylph serve <rom.sfc> [--web-port 8765] [--web-fps 15] [--prescan] [--kb-dir kb/<slug>] [--region <id>] [--region-rom <id>=<path>]
              Launch Live Web Workbench + HTTP Agent API (POST /api/tool, GET /api/help, GET /api/inspect, GET /api/regions, GET/POST /api/lockstep).
          ./sylph mcp <rom.sfc> [--prescan] [--web] [--web-port 8765] [--region <id>] [--region-rom <id>=<path>]
              Launch stdio MCP JSON-RPC 2.0 server exposing all self-documented Sylph tools.
          ./sylph cli <rom.sfc> [--prescan] [--web] [--region <id>] [--region-rom <id>=<path>]
              Launch interactive JSON-lines stdin/stdout agent loop.
          ./sylph probe <rom.sfc>
              Inspect SNES cartridge header, mapper, checksum, and interrupt vectors.
          ./sylph discover <rom.sfc> [--kb-dir ...] [--answer-key ...]
              Run autonomous scientific WRAM symbol discovery & optional grading.
          ./sylph help [tool_name | topic]
              Print detailed schema & examples for any tool (e.g. `./sylph help sylph_rom_map`) or topic.
          ./sylph test
              Run the end-to-end verification test suite.

        Help Topics (`./sylph help <topic>` or `sylph_help` with `{"topic":"..."}`):
          quickstart | rom_mapping | playthrough_and_sim | address_formats | timelines_and_conditions | kb_and_ui

        """);
    sb.append("Available Agent Tools (").append(TOOLS.size()).append("):\n");
    for (ToolSpec t : TOOLS) {
      sb.append(String.format("  %-20s [%-16s] %s%n", t.name(), t.category(), t.summary()));
    }
    return sb.toString();
  }

  // ---------------------------------------------------------------------------
  // Topic Guides
  // ---------------------------------------------------------------------------

  private static Map<String, String> buildTopics() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("quickstart", """
        5-Step Autonomous SNES Discovery & Playthrough Workflow (Zero Source Code Needed):
        1. Static Frame-0 Pre-Scan:
           Call `sylph_prescan` (`{"apply": true}`) immediately on a new ROM (or pass `--prescan` to `./sylph serve`).
           Maps static 65C816 call-graphs, SNES compression streams (LC_LZ2, LC_LZ5, HAL, 0x10 LZ77, RLE, Square LZSS,
           Konami LZKN1, LZ4), SNESMOD/SPC700/BRR audio banks, split 24-bit stage pointer tables, planar 4bpp tilesets,
           and BGR555 palettes in <200 ms before Frame 1.
        2. Boot & Save Named Checkpoints:
           Step through boot/menus with `sylph_step` (`{"timeline": "-*180, Start^1, -*60"}`), inspect visually via
           `sylph_screenshot` (`{"path": "/tmp/boot.png"}`), and save clean untainted checkpoints at every milestone via
           `sylph_state` (`{"op": "save", "slot": "01_stage1_start", "title": "Stage 1 Start"}`).
        3. Discover WRAM Symbols & Structs:
           Use `sylph_oam` (automatic hardware OAM -> WRAM source address attribution!), `sylph_diff` between two slots,
           or `sylph_structs` (indexed `$xxxx,X` entity table detector). Register symbols with `sylph_kb`:
           `{"op": "annotate_symbol", "address": "wram:000048", "name": "boss.hp", "type": "u8", "description": "Boss HP"}`.
        4. Beat Levels Fast with Lookahead Branching & Conditional Stepping:
           - Use `sylph_step` with `until`: `{"timeline": "Right*180", "until": "hero.x >= 40 || hero.hp < 2"}` to stop
             the instant a spatial goal or hazard triggers.
           - Use `sylph_sim` (`{"candidates": ["-*0, Right*48", "-*16, Right*48", "B*4, -*32, Right*48"]}`) to test 10-20
             timelines in parallel from the current frame without disturbing the session; inspect `symbols`, `symbol_min`,
             `first_damage_frame`, and `events` (`hp_drop`), or pass `commit_index` / `auto_commit: true`.
           - Use `sylph_plan` (`{"target_x": 160, "target_y": 112, "avoid": "hero.hp < 2", "commit": true}`) for in-engine
             beam-search pathfinding.
        5. Finalize 100% ROM Map & Export:
           Call `sylph_rom_map` (`{"op": "get"}`) to inspect `coverage.active_coverage_pct` and `unexplored_regions`.
           Disassemble/decompile key routines (`sylph_disasm`, `sylph_decompile`), annotate routines via `sylph_kb`
           (`{"op": "annotate_routine", "address": "rom:C08FEA", "name": "boss_hit_check", "summary": "..."}`), label any
           remaining custom game tables via `sylph_rom_map` (`{"op": "annotate", "regions": [...]}`), and persist with
           `sylph_rom_map` (`{"op": "save"}`) — saving `world/rom_map.toml`, `world/cdl.bin`, and `world/asset_catalog.json`.""");

    m.put("rom_mapping", """
        ROM Mapping Rules & Range Semantics (`sylph_rom_map` / `sylph_prescan`):
        - INCLUSIVE OFFSETS: Both `start_offset` and `end_offset` in `sylph_rom_map` (`op: "annotate"` / `"remove"`) are
          INCLUSIVE byte indices (`0x000000` .. `rom_size - 1`). Example: a 32-byte palette at `0x011584` has
          `start_offset: "0x011584", end_offset: "0x0115A3"` (or `start_offset: "0x011584", size: 32`).
        - SNES BUS SPANS: You may pass SNES CPU addresses instead of file offsets:
          `snes_span: "C1:0000..C1:1583"` (inclusive) or `snes_address: "$C1:0000", size: 5508`. Sylph automatically
          translates LoROM (`$8000..$FFFF` per bank) and HiROM (`$C0..$FF` 64 KB banks) to linear ROM offsets.
        - PRIORITY ORDER:
          1) User-authored manual annotations (`op: "annotate"`, `status: "manual"`) — highest priority, NEVER overwritten
             by `save`, `scan_containers`, or `prescan`!
          2) Scanned containers & reverse-discovered pointer tables (`prescan` / `scan_containers` / `find_pointer_tables`
             with `apply: true`) — saved to `rom_map.toml` without touching user-authored manual spans.
          3) Runtime DMA / CPU->VRAM / CPU->CGRAM / CDL provenance (`CODE`, `AUDIO_SPC`, `GFX_TILES`, `COMPRESSED_GFX`,
             `TILEMAP`, `PALETTE`, `LEVEL_DATA`, `CPU_DATA`) — persisted to `world/cdl.bin` & `world/rom_map.toml` on `save`.
        - FAST-MAPPING WORKFLOW (100% ROM Coverage in Minutes):
          1) Boot minimally past logos/title to harvest live DMA/VRAM/CGRAM/APU/WRAM-DMA provenance (`sylph_assets`).
          2) Run `sylph_rom_map({"op": "find_pointer_tables"})` (auto-seeded from live provenance, or with explicit
             `targets`) to surface master pointer tables (`abs24`, `bank16`, `split24`, `offset24`).
          3) Disassemble the loader/decompressor referencing each table (`sylph_disasm` / `sylph_xrefs`) and validate
             every entry's exact bounds (decompression stream end, BRR end-bit framing, OAM piece counts).
          4) Run a gap-subtraction loop over the largest remaining `unexplored_regions` in `sylph_rom_map({"op": "get"})`,
             annotating each verified span via `op: "annotate"` until active coverage reaches ~100%.
        - BUILT-IN KINDS: `CODE`, `GFX_TILES`, `COMPRESSED_GFX`, `TILEMAP`, `COMPRESSED_TILEMAP`, `PALETTE`,
          `AUDIO_SPC`, `COMPRESSED_AUDIO`, `LEVEL_DATA`, `COMPRESSED_LEVEL_DATA`, `SCRIPT_TEXT`, `CPU_DATA`,
          `POINTER_TABLE`, `HEADER`, `PADDING`, `UNMAPPED`. Pair any kind with `custom_label` (e.g. `"SNESMOD BRR Samples"`)
          and optional `compression` (`"LZ77"`, `"LC_LZ2"`, `"LC_LZ5"`, `"HAL_LZ"`, `"SQUARE_LZSS"`, `"KONAMI_LZ"`, `"LZ4"`, `"RLE"`, `"BRR"`).""");

    m.put("playthrough_and_sim", """
        Fast Playthrough, Save States & Branching Recipes:
        - Untainted Play Mode vs Examine Mode:
          Default mode is `"play"` (valid deterministic controller replay). Memory pokes (`sylph_poke` or `sylph_cmd` `write`)
          taint the session; loading an untainted checkpoint (`sylph_state` `{"op": "load", "slot": "..."}`) restores clean state.
        - `sylph_sim` Candidate Sweeps:
          Sweep wait-frames or action timings in a single call:
          `{"tool": "sylph_sim", "args": {"candidates": ["-*0, Right*48", "-*16, Right*48", "-*32, Right*48"]}}`
          Each candidate returns:
            * `symbols`: end-of-branch scalar KB symbol values
            * `symbol_min` / `symbol_max`: exact min/max reached at ANY frame during the branch (catches mid-branch HP dips!)
            * `first_damage_frame`: exact frame where any `.hp` / `health` / `lives` symbol first dropped (or omitted if 0 hits!)
            * `events`: notable mid-branch events (`hp_drop`, `dma_burst`, `fade_in`, `fade_out`, `mode_change`, `new_routine`)
        - `sylph_sim` v2 (parallel, server-side selection): add any of generate/probes/then/abort_if/accept/score/commit:
          `{"generate": {"template": "-*{w}, A*2", "vars": {"w": "0..63"}}, "until": "battle_mode == 2", "max_frames": 900,
            "then": "-*30", "probes": {"e1": "ram8(0x7E1E81)"}, "accept": "e1 in {12, 15}", "commit": "first_accepted",
            "commit_mode": "load", "lean": true}`
          Branches run on parallel headless workers (bit-identical to live), the winner is committed by verified replay
          or exact state load (commit_verified), keep_handles + from_handle enable tree search, from_slot branches from a
          checkpoint, and tmp:<name> state slots hold scratch checkpoints in memory only.
        - `sylph_step` with `until`:
          Avoid polling in small 10-frame loops! Run `{"timeline": "Right*240", "until": "hero.x == 32 || hero.hp < 2"}`
          to step up to 240 frames and stop on the exact frame the predicate becomes true (`until_matched: true`, `frames_run`).""");

    m.put("address_formats", """
        Address Formats Accepted Across Sylph Tools:
        - WRAM (128 KB `$7E:0000..$7F:FFFF`):
          `"wram:000048"`, `"wram:012000"`, `"0x7E0048"`, `"$7E:2000"`, or integer offset `0x2000` (in `sylph_read` with `region: "wram"`).
          Direct Page / Low RAM `$00:0000..$00:1FFF` mirrors `wram:000000..wram:001fff`.
        - ROM Routines & Disassembly (`sylph_kb`, `sylph_disasm`, `sylph_decompile`, `sylph_xrefs`):
          SNES CPU bank:addr format: `"rom:C08133"`, `"$C0:8133"`, `"00:8000"`, or a registered routine name (`"decompress_lz77"`).
        - ROM File Offsets vs SNES Bus Spans (`sylph_rom_map`):
          Linear 0-based file bytes via `start_offset: "0x010000", end_offset: "0x011583"` (inclusive), OR SNES CPU bus spans
          via `snes_span: "C1:0000..C1:1583"` (inclusive).""");

    m.put("timelines_and_conditions", """
        Controller Input Timelines & Stop-Condition Syntax:
        - Buttons (case-insensitive): `A`, `B`, `X`, `Y`, `L`, `R`, `Start`, `Select`, `Up`, `Down`, `Left`, `Right`, `-` (or `Idle` = no buttons).
        - Timeline Grammar: comma-separated segments (parenthesized repeats like `(B*5, -*35)*20` also supported):
          * `<buttons>*<frames>` — hold button(s) for N frames, e.g. `Right*24`, `Right+B*16`, `-*30` (wait 30 frames).
          * `<button>^<frames>`  — press button(s) for N frames (default 1 when count omitted; e.g. `Start^1`, `A^1` — insert `-*1` between consecutive presses of the same button so the game sees a release edge).
          * Two-player input: `P1:... | P2:...`, or prefix single track with `P2:`.
        - Condition Expressions (`until`, `goal`, `avoid` in `sylph_step`, `sylph_run_until`, `sylph_sim`, `sylph_plan`):
          * Bare KB symbol names: `hero.x >= 120 && hero.hp == 2`, `boss.invuln == 0`, `game_mode == 'field'` (supports KB enums!)
          * Explicit symbol wrapper: `sym('hero.x') >= 120`
          * Raw WRAM reads (no KB needed): `ram8(0x7E0048) == 0`, `ram16(0x7E0010) >= 256`, `sram16(0x7E0012) < 0`
          * Change detection: `changed(0x7E0082)` or `changed('level')`
          * Hardware events: `event == 'fade_in'`, `event == 'dma_burst'`, `event == 'watch_hit'`
          * Boolean logic: `&&`/`and`, `||`/`or`, `!`/`not`, parentheses `(...)`, ternary `c ? a : b`
          * Arithmetic & bits: `+ - * / %`, `& | ^ ~ << >>`, e.g. `(ram8(0x7E1DD5) & 0x80) != 0`, `hero.hp * 4 < hero.max_hp`
          * Sets & ranges: `enemy.id in {12, 15, 20..24}`, `hero.x in 100..140`, `map not in [3, 4]`
          * More functions: `ram24`, `sram8`, `bus8/bus16/bus24(0xC0FFEE)` (any bus address incl. ROM/SRAM), `min`, `max`, `abs`, `bit(v, n)`, `lo`, `hi`
          * Variables: `frames` (absolute frame), `frames_run` (frames since the step/branch started); in sylph_sim also
            probe names, `matched`, `aborted`, `index`
          * Unknown symbols and syntax errors are reported as errors (they used to evaluate to false silently).""");

    m.put("kb_and_ui", """
        Persistent Knowledge Base (`kb/<slug>/`) & Declarative Web Workbench Extensions:
        - Directory Layout (auto-created & human-readable):
          * `game.toml`              — Cartridge metadata, SHA-256, CRC32, mapper
          * `state/memory.toml`      — WRAM scalar & struct-array symbols (`sylph_kb` `propose` / `annotate_symbol`)
          * `state/enums.toml`       — Named integer enums (`sylph_kb` `add_enum`)
          * `code/routines.toml`     — 65C816 subroutines, roles, summaries & Java ports (`sylph_kb` `annotate_routine`)
          * `world/rom_map.toml`     — Full ROM partition & custom labels (`sylph_rom_map` `save` / `annotate` / `prescan`)
          * `world/cdl.bin`          — Cumulative per-byte Code/Data/DMA/APU execution flags persisted across restarts
          * `world/asset_catalog.json` — Cumulative DMA & CPU->VRAM/CGRAM asset provenance transfers
          * `states/*.state` + `state_tree.toml` — Saved emulator checkpoints with parent/child lineage & summary stats
          * `ui/workbench.json`      — Optional per-game live entity tables & SFX triggers rendered in the Web Workbench
            (queryable/writable via `sylph_kb` `op: "get_ui"` / `"set_ui"`).""");
    return m;
  }

  // ---------------------------------------------------------------------------
  // Schema Builder Helpers
  // ---------------------------------------------------------------------------

  private static Map<String, Object> prop(String type, String desc) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("type", type);
    m.put("description", desc);
    return m;
  }

  private static Map<String, Object> propDefault(String type, Object defVal, String desc) {
    Map<String, Object> m = prop(type, desc);
    m.put("default", defVal);
    return m;
  }

  private static Map<String, Object> propEnum(String type, List<String> values, Object defVal, String desc) {
    Map<String, Object> m = prop(type, desc);
    m.put("enum", values);
    if (defVal != null) m.put("default", defVal);
    return m;
  }

  private static Map<String, Object> props(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i + 1 < kv.length; i += 2) {
      m.put(String.valueOf(kv[i]), kv[i + 1]);
    }
    return m;
  }

  private static Map<String, Object> schema(Map<String, Object> props, List<String> required) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("type", "object");
    s.put("properties", props);
    if (required != null && !required.isEmpty()) {
      s.put("required", required);
    }
    return s;
  }

  private static Map<String, String> ret(String... kv) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i + 1 < kv.length; i += 2) {
      m.put(kv[i], kv[i + 1]);
    }
    return m;
  }

  // ---------------------------------------------------------------------------
  // Complete 36-Tool Specification Registry
  // ---------------------------------------------------------------------------

  private static List<ToolSpec> buildTools() {
    List<ToolSpec> l = new ArrayList<>();

    // 0. sylph_help
    l.add(new ToolSpec(
        "sylph_help",
        List.of("help", "docs", "schema"),
        "Documentation",
        "any",
        "Self-documentation & schema introspection tool: returns all 36 Sylph tools, full JSON parameter/return schemas for any tool, or workflow guides (quickstart, rom_mapping, playthrough_and_sim, address_formats, timelines_and_conditions, kb_and_ui).",
        schema(props(
            "tool", prop("string", "Optional tool name (e.g. 'sylph_rom_map', 'sylph_kb', 'sylph_sim', 'sylph_lockstep') to inspect its exact input schema, op values, return keys, and examples."),
            "topic", propEnum("string", List.of("quickstart", "rom_mapping", "playthrough_and_sim", "address_formats", "timelines_and_conditions", "kb_and_ui"), null, "Optional workflow guide topic.")),
            List.of()),
        ret("tools", "Overview list of all 36 tools when called with no args",
            "input_schema", "Full JSON Schema when 'tool' is specified",
            "returns", "Map of output JSON keys and meanings when 'tool' is specified",
            "guide", "Detailed workflow guide text when 'topic' is specified"),
        List.of(
            Map.of(),
            Map.of("tool", "sylph_rom_map"),
            Map.of("topic", "quickstart"))));

    // 1. sylph_prescan
    l.add(new ToolSpec(
        "sylph_prescan",
        List.of("sylph_static_scan"),
        "ROM Discovery",
        "any",
        "Run Frame-0 static ROM analysis before playing: traces 65C816 call-graphs from hardware vectors, fingerprints DMA/VRAM/CGRAM/APU routines, scans SNES compression codecs (LC_LZ2, LC_LZ5, HAL, 0x10 LZ77, RLE, Square LZSS, Konami LZKN1, LZ4), SNESMOD/SPC700/BRR audio banks, split 24-bit stage pointer tables, planar 4bpp tilesets, palettes, and script text.",
        schema(props(
            "apply", propDefault("boolean", true, "Persist discovered regions & routines to KB (world/rom_map.toml & code/routines.toml)."),
            "dry_run", propDefault("boolean", false, "Preview static pre-scan results without modifying KB."),
            "only_unmapped", propDefault("boolean", true, "Only classify currently unmapped ROM spans (never overwrites user manual labels)."),
            "propose_routines", propDefault("boolean", true, "Auto-propose fingerprinted hardware subroutines (DMA, VMDATA, CGDATA, APU, joypad) into code/routines.toml.")),
            List.of()),
        ret("active_coverage_pct", "Percentage (0..100) of non-padding ROM bytes now mapped",
            "mapped_pct", "Percentage (0..100) of total ROM bytes mapped including padding",
            "containers_found", "Count of static regions discovered",
            "prescan_summary", "{codec_counts, codec_bytes, static_code_bytes, split_pointer_tables_found, routines_discovered[]}",
            "coverage", "Detailed byte breakdown by kind and custom label",
            "banks", "Per-bank segment list"),
        List.of(
            Map.of("apply", true),
            Map.of("dry_run", true))));

    // 2. sylph_rom_map
    l.add(new ToolSpec(
        "sylph_rom_map",
        List.of("sylph_rommap"),
        "ROM Discovery",
        "any",
        "Inspect, pre-scan, container-scan, custom-label, unmap, or persist the complete per-bank ROM partition map (world/rom_map.toml). Note: start_offset and end_offset (and snes_span endpoints) are INCLUSIVE.",
        schema(props(
            "op", propEnum("string", List.of("get", "prescan", "scan_containers", "find_pointer_tables", "annotate", "label", "map", "remove", "unmap", "list_manual", "clear_manual", "save"), "get",
                "Operation: 'get' (inspect coverage & regions), 'prescan' (Frame-0 static + multi-codec scan, apply defaults true), 'scan_containers' (codec/audio container scan, pass apply:true to persist), 'find_pointer_tables' (reverse pointer-table finder seeded from targets or live DMA/APU/CDL provenance), 'annotate'/'label' (add custom label(s)), 'remove'/'unmap' (trim/delete manual label(s)), 'list_manual', 'clear_manual', 'save' (persist auto CDL/DMA regions + cdl.bin + rom_map.toml)."),
            "apply", prop("boolean", "For scan_containers / find_pointer_tables (default false) or prescan (default true): persist findings to KB without overwriting manual annotations."),
            "only_unmapped", propDefault("boolean", true, "For prescan / scan_containers: restrict to unmapped spans."),
            "targets", prop("array", "For find_pointer_tables: optional list of target ROM offsets or SNES addresses (e.g. ['$C1:0000', '0x020000']). If omitted, auto-seeds from live DMA/VRAM/CGRAM/APU/WRAM-DMA provenance & CDL hits."),
            "formats", prop("array", "For find_pointer_tables: optional format filter list from ['abs24', 'bank16', 'split24', 'offset24']. Default scans all 4 formats."),
            "min_entries", propDefault("integer", 4, "For find_pointer_tables: minimum valid entries in an expanded table."),
            "max_tables", propDefault("integer", 32, "For find_pointer_tables: maximum candidate tables returned (sorted by matches & confidence)."),
            "base_bank", prop("string", "For find_pointer_tables: optional SNES bank (e.g. '$C2' or '0x04') for cross-bank 16-bit pointer tables ('bank16'/'split24')."),
            "base_offset", prop("string", "For find_pointer_tables: optional physical base offset (e.g. '0x010000') for 'offset24' relative tables."),
            "start_offset", prop("string", "For annotate/remove: INCLUSIVE ROM file start offset (e.g. '0x010000' or integer)."),
            "end_offset", prop("string", "For annotate/remove: INCLUSIVE ROM file end offset (e.g. '0x011583'). Optional if 'size' is given."),
            "size", prop("integer", "Byte length when using start_offset or snes_address instead of end_offset."),
            "snes_span", prop("string", "For annotate/remove: INCLUSIVE SNES CPU span (e.g. 'C1:0000..C1:1583' or '84:B4D5..84:DD84')."),
            "snes_address", prop("string", "Starting SNES CPU address (e.g. '$C1:0000') paired with 'size'."),
            "kind", propEnum("string", List.of("CODE", "GFX_TILES", "COMPRESSED_GFX", "TILEMAP", "COMPRESSED_TILEMAP", "PALETTE", "AUDIO_SPC", "COMPRESSED_AUDIO", "LEVEL_DATA", "COMPRESSED_LEVEL_DATA", "SCRIPT_TEXT", "CPU_DATA", "POINTER_TABLE"), null,
                "Canonical region kind for annotate."),
            "custom_label", prop("string", "Arbitrary semantic label (e.g. 'Compressed LV Map Data', 'Stage Collision & Conveyor Map', 'SNESMOD BRR Samples'). Alias: 'label'."),
            "compression", prop("string", "Optional codec tag (e.g. 'LZ77', 'LC_LZ2', 'LC_LZ5', 'HAL_LZ', 'SQUARE_LZSS', 'KONAMI_LZ', 'LZ4', 'RLE', 'BRR')."),
            "color", prop("string", "Optional hex color override for Web Workbench bar (e.g. '#f59e0b')."),
            "name", prop("string", "Region title."),
            "dest_target", prop("string", "Runtime destination (e.g. 'VRAM $2000', 'WRAM $7E:2000..$37FF', 'APU ARAM')."),
            "actor_pc", prop("string", "65C816 loader/reader PC (e.g. '$C0:AB39')."),
            "description", prop("string", "Detailed notes."),
            "regions", prop("array", "Batch list of region objects for op='annotate' or op='remove' (each accepting start_offset/end_offset or snes_span, kind, custom_label, compression, name, dest_target, actor_pc, description).")),
            List.of()),
        ret("active_coverage_pct", "Active (non-padding) ROM coverage percentage (0..100)",
            "mapped_pct", "Total ROM coverage percentage including zero/0xFF padding",
            "coverage", "{rom_size_bytes, padding_bytes, active_rom_bytes, mapped_active_bytes, unmapped_active_bytes, manual_mapped_bytes, active_coverage_pct, by_kind_bytes, by_label_bytes}",
            "banks", "Per-bank stats and contiguous segments[]",
            "regions", "All non-padding mapped regions + >=64B UNMAPPED gaps",
            "unexplored_regions", "Remaining UNMAPPED spans >= 128 bytes",
            "scanned_containers", "Containers found when op is prescan or scan_containers",
            "tables", "For op='find_pointer_tables': ranked candidate master pointer tables [{format, subformat, start_offset, end_offset, snes_start, entry_count, stride, confidence, matched_targets, target_min_offset, target_max_offset, sample_entries[]}]"),
        List.of(
            Map.of("op", "get"),
            Map.of("op", "find_pointer_tables"),
            Map.of("op", "find_pointer_tables", "targets", List.of("$C1:0000", "$C1:0800"), "apply", true),
            Map.of("op", "scan_containers", "apply", true),
            Map.of("op", "annotate", "snes_span", "C1:0000..C1:1583", "kind", "AUDIO_SPC", "custom_label", "SNESMOD SPC700 Driver", "dest_target", "APU $0200"),
            Map.of("op", "save"))));

    // 3. sylph_step
    l.add(new ToolSpec(
        "sylph_step",
        List.of("step"),
        "Execution & Input",
        "play or examine",
        "Advance N frames or execute a controller timeline, with optional 'until' early-stop condition, per-frame symbol min/max extrema, transitions, and damage/hardware events.",
        schema(props(
            "frames", propDefault("integer", 1, "Frames to run when 'timeline' is omitted (or minimum frames if longer than timeline)."),
            "timeline", prop("string", "Controller input script, e.g. 'Right*24, B*4, -*30', '(B*5, -*35)*20', or 'Start^1'. Alias: 'script'."),
            "repeat", propDefault("integer", 1, "Optional repetition count for 'timeline' (e.g. repeat: 30 with 'until' to advance variable-length dialogue in 1 call)."),
            "until", prop("string", "Optional stop condition checked every frame (supports bare KB symbols like 'hero.x >= 40 || hero.hp < 2', ram8/ram16, changed, event). Alias: 'condition'."),
            "observe", propEnum("string", List.of("compact", "full", "none"), "compact", "Observation detail level."),
            "screenshot", propDefault("boolean", false, "Include base64 PNG screenshot in response."),
            "pace_ms", propDefault("integer", 0, "Optional sleep per frame (ms) for smooth live Web Workbench playback."),
            "dry_run", propDefault("boolean", false, "Run timeline as a non-mutating simulation without advancing session state."),
            "sample_every", prop("integer", "Optional sampling stride (>= 1 frames). When set (or when 'probes'/'ranges' are given), returns a per-sample 'samples' array."),
            "probes", prop("object", "Optional map of name -> ExprEvaluator expression evaluated at each sampled frame."),
            "ranges", prop("array", "Optional list of {region, offset, length, format?} slices captured as compact base64 (or hex) at each sampled frame.")),
            List.of()),
        ret("frame", "Current emulator frame number after stepping",
            "frames_run", "Actual frames executed in this call",
            "until_matched", "Boolean (present when 'until' is provided) indicating if condition fired",
            "symbols", "Current values of confirmed KB scalar symbols",
            "symbol_min", "Minimum value reached by every tracked scalar KB symbol during the step",
            "symbol_max", "Maximum value reached by every tracked scalar KB symbol during the step",
            "first_damage_frame", "First frame where a player hp/health/lives symbol decreased (if any)",
            "extrema", "Symbols whose min != max with exact min_frame and max_frame",
            "transitions", "Discrete state/symbol transitions with frame and (x, y)",
            "events", "Notable hardware & hp_drop events during the step",
            "samples", "Present only when sample_every/probes/ranges is given: [{frame, probes?, ranges?}]"),
        List.of(
            Map.of("timeline", "Right*32, A*4, -*20"),
            Map.of("timeline", "Right*180", "until", "hero.x >= 20 || hero.hp < 2"))));

    // 4. sylph_sim
    l.add(new ToolSpec(
        "sylph_sim",
        List.of("sylph_simulate"),
        "Execution & Input",
        "play or examine",
        "Evaluate many candidate input timelines as dry-run branches from the exact current state (or a slot/handle) and optionally commit one."
            + " v2 engine (any of probes/then/accept/score/generate/commit/workers/...): branches run on PARALLEL headless worker machines,"
            + " per-frame until/abort_if, a 'then' segment, end-of-branch probes, server-side accept/score selection, candidate generation,"
            + " end-state dedupe, handles for tree search, and commit by verified replay or exact state load."
            + " Legacy calls (only candidates/until/auto_commit/commit_index/pace_ms) keep the sequential v1 output (symbol_min/max, first_damage_frame, events).",
        schema(props(
            "candidates", prop("array", "Timelines to evaluate (strings, or {timeline, label?, vars?}). Alias: 'branches'. Optional when 'generate' is given."),
            "generate", prop("object", "v2: generate candidates: {template: '-*{w} A -*{60-w}', vars: {w: '0..30' | '0..30 step 2' | [1,5,9]}, mode: cartesian|zip|random, count?, seed?, limit?} (or a list of these). '{expr}' placeholders are integer expressions of the vars."),
            "until", prop("string", "Stop the timeline part of a branch when this expression becomes true (see topic timelines_and_conditions). Alias: 'condition'."),
            "abort_if", prop("string", "v2: reject and stop a branch as soon as this expression is true (checked every frame, also during 'then')."),
            "max_frames", prop("integer", "v2: length of the timeline part: pads the candidate with neutral input (wait for 'until') or truncates it. Default = candidate length."),
            "then", prop("string", "v2: timeline appended after the timeline part (unless aborted), e.g. '-*30' so a battle finishes initializing before probes."),
            "probes", prop("object", "v2: end-of-branch reads: {name: expr} or [{name, expr, at?: 'match'}, {name, read: '0x7E1E81', len: 4}]. Values are variables in accept/score."),
            "accept", prop("string", "v2: extra acceptance expression (AND-ed with: not aborted, and matched when 'until' is set)."),
            "score", prop("string", "v2: score expression for commit='best' (maximized; 'minimize': true to minimize)."),
            "minimize", propDefault("boolean", false, "v2: minimize 'score' instead of maximizing."),
            "commit", prop("string", "v2: 'none' (default), 'best' (highest score, else lowest accepted index), 'first_accepted', 'index' (+commit_index) or an integer."),
            "commit_mode", propEnum("string", List.of("replay", "load"), "replay", "v2: 'replay' re-runs the winner live (rewind/history/pace_ms; verified by state hash); 'load' installs the exact simulated end state instantly (framebuffer regenerated)."),
            "stop_on_first_accept", propDefault("boolean", false, "v2: stop once the lowest-index accepted branch is known (deterministic even with parallel workers)."),
            "workers", prop("integer", "v2: worker threads (default auto = min(candidates, cores-2, 32))."),
            "lean", prop("boolean", "v2: omit per-branch KB symbol snapshots (default false; true automatically above 128 candidates)."),
            "fields", prop("array", "v2: only these keys per branch (e.g. ['probes','accepted','score'])."),
            "top", prop("integer", "v2: report only the N best branches (accepted first, by score). Without 'top', at most 500 are listed (report_note says so); top=0 lists all."),
            "dedupe", propDefault("boolean", true, "v2: mark branches whose end state equals an earlier branch with same_as."),
            "keep_handles", prop("integer", "v2: keep end states of up to N accepted branches (true = 64) as handles for from_handle / commit_handle tree search."),
            "from_slot", prop("string", "v2: branch from a saved slot instead of the live state (commit loads the slot first)."),
            "from_handle", prop("string", "v2: branch from a handle returned by an earlier sim (tree search)."),
            "allow_rom_mismatch", propDefault("boolean", false, "v2: opt-in override allowing 'from_slot' to load a state saved on a different ROM size/mapper onto an expanded/modded ROM (SRAM size is still enforced)."),
            "commit_handle", prop("string", "v2: commit a handle directly (no candidates needed); the live state must still be the chain's root."),
            "auto_commit", propDefault("boolean", false, "Legacy: commit the first candidate whose 'until' matched (v2: commit='first_accepted')."),
            "commit_index", prop("integer", "0-based candidate index to commit."),
            "pace_ms", propDefault("integer", 0, "Frame pacing (ms) when replaying a committed candidate on the live viewer."),
            "engine", propEnum("string", List.of("auto", "legacy"), "auto", "Force the legacy sequential engine with 'legacy'.")),
            List.of()),
        ret("engine", "'v2' for the parallel engine (absent for legacy calls)",
            "start_frame", "Frame number the branches started from",
            "base", "v2: 'live', 'slot:<name>' or 'handle:<id>'; base_hash = its state hash",
            "candidates", "Per branch: {index, label?, timeline, vars?, frames_run, end_frame, matched?, match_frame?, aborted?, abort_frame?, state_hash, same_as?, probes?, accepted, score?, handle?, symbols?}. Legacy: {index, timeline, frames_run, end_frame, state_hash, matched?, symbols, symbol_min, symbol_max, first_change_frame, first_damage_frame?, extrema?, transitions?, events?}",
            "evaluated", "v2: branches run (skipped = not run because of stop_on_first_accept)",
            "accepted_count", "v2: accepted branches",
            "best_index", "v2: selected branch under the commit policy (best by score when commit is none)",
            "first_accepted_index", "v2: lowest accepted index",
            "distinct_end_states", "v2: number of different end-state hashes",
            "workers", "v2: worker threads used; frames_emulated, elapsed_ms, emu_fps = aggregate throughput",
            "handles", "v2: [{handle, index, frame, state_hash, score?}] when keep_handles",
            "committed_index", "Committed candidate index or null (commit_note explains why nothing was committed)",
            "commit_mode", "v2: 'replay' or 'load'",
            "commit_verified", "v2: live state hash after the commit equals the simulated branch hash",
            "observation", "Compact observation after a commit"),
        List.of(
            Map.of("candidates", List.of("-*0, Right*48", "-*16, Right*48", "B*4, -*32, Right*48")),
            Map.of("candidates", List.of("Up*32, B*4, -*60", "Left*24, B*4, -*60"), "until", "boss.hp < 7", "auto_commit", true),
            Map.of("generate", Map.of("template", "-*{w}, A*2", "vars", Map.of("w", "0..63")),
                "max_frames", 900, "until", "sys.battle_mode == 2", "then", "-*30",
                "probes", Map.of("e1", "ram8(0x7E1E81)", "e2", "ram8(0x7E1F01)"),
                "accept", "e1 in {12, 15} && e2 == 0", "commit", "first_accepted", "commit_mode", "load", "lean", true),
            Map.of("candidates", List.of("Right*8", "Right*16", "Right*24", "Right*32"), "score", "hero.x",
                "abort_if", "hero.hp < 2", "commit", "best", "fields", List.of("probes", "score", "accepted")),
            Map.of("candidates", List.of("A*2,-*10", "B*2,-*10"), "keep_handles", 8, "lean", true),
            Map.of("from_handle", "h3", "candidates", List.of("Right*16", "Left*16"), "score", "hero.x", "commit", "best"))));

    // 5. sylph_plan
    l.add(new ToolSpec(
        "sylph_plan",
        List.of("sylph_reach"),
        "Execution & Input",
        "play or examine",
        "In-engine Best-First / Beam-Search input planner over macro-actions to reach (target_x, target_y) or satisfy a goal condition while avoiding hazards.",
        schema(props(
            "target_x", prop("integer", "Target X coordinate (uses primary KB X symbol)."),
            "target_y", prop("integer", "Target Y coordinate (uses primary KB Y symbol)."),
            "tolerance", propDefault("integer", 8, "Distance threshold to consider spatial target reached."),
            "goal", prop("string", "Optional goal condition expression (e.g. 'hero.x >= 180')."),
            "avoid", prop("string", "Optional hazard condition expression to prune branches (e.g. 'hero.hp < 2')."),
            "actions", prop("array", "Optional custom macro-action list (defaults to platformer/top-down directional + button moves)."),
            "step_frames", propDefault("integer", 8, "Frames per macro-action step."),
            "max_depth", propDefault("integer", 12, "Maximum macro-step search depth."),
            "beam_width", propDefault("integer", 16, "Beam width per depth level."),
            "commit", propDefault("boolean", false, "Execute the winning planned timeline on the live session."),
            "pace_ms", propDefault("integer", 0, "Live viewer frame pacing if commit=true.")),
            List.of()),
        ret("reached", "Boolean indicating if target/goal was satisfied",
            "timeline", "Coalesced best input timeline string",
            "final_x", "Best branch final X",
            "final_y", "Best branch final Y",
            "min_distance", "Closest Manhattan/Euclidean distance achieved",
            "expanded_states", "Number of search states simulated"),
        List.of(
            Map.of("target_x", 160, "target_y", 112, "avoid", "hero.hp < 2", "commit", true))));

    // 6. sylph_run_until
    l.add(new ToolSpec(
        "sylph_run_until",
        List.of("run_until"),
        "Execution & Input",
        "play or examine",
        "Run emulation (repeating optional timeline or idle) up to max_frames until a condition expression or watchpoint fires.",
        schema(props(
            "until", prop("string", "Condition expression (e.g. 'boss.invuln == 0', 'ram8(0x7E0048) > 0', \"event == 'fade_in'\"). Alias: 'condition'."),
            "max_frames", propDefault("integer", 600, "Maximum frames before timeout."),
            "timeline", prop("string", "Optional input script repeated while running."),
            "observe", propEnum("string", List.of("compact", "full"), "compact", "Observation detail level.")),
            List.of("until")),
        ret("matched", "True if 'until' condition fired within max_frames",
            "frames_elapsed", "Frames run before stopping",
            "frame", "Final emulator frame",
            "symbols", "Confirmed KB symbol snapshot"),
        List.of(
            Map.of("until", "boss.invuln == 0", "max_frames", 120))));

    // 7. sylph_state
    l.add(new ToolSpec(
        "sylph_state",
        List.of("state"),
        "State & Sessions",
        "any",
        "Save, load, annotate, list, scrub, rewind, export/import, or fork/switch named emulator checkpoints (persisted automatically to kb/<slug>/states/<slot>.state). Slots named 'tmp:<name>' are ephemeral: memory only, never written to the KB (use them for scratch checkpoints in loops; op='delete' removes them, slot 'tmp:*' clears all).",
        schema(props(
            "op", propEnum("string", List.of("save", "load", "list", "list_slots", "describe", "annotate", "rewind", "scrub", "export", "import", "save_sram", "load_sram", "fork_session", "fork", "switch_session", "switch", "list_sessions", "delete"), "save",
                "State operation."),
            "slot", prop("string", "Slot name (e.g. '01_level1_start', or 'tmp:retry' for an ephemeral slot) for save/load/describe/delete, or file path for export/import."),
            "path", prop("string", "File path alias for export/import."),
            "parent_slot", prop("string", "Optional parent slot name for state_tree.toml lineage."),
            "title", prop("string", "Human-readable checkpoint title."),
            "description", prop("string", "Checkpoint notes."),
            "tags", prop("string", "Comma-separated tags."),
            "frames_back", propDefault("integer", 60, "Frames to rewind for op='rewind'."),
            "index", prop("integer", "Target history index for op='scrub'."),
            "delta", prop("integer", "Relative frame-history delta for op='scrub'."),
            "name", prop("string", "Session name for fork_session / switch_session (or slot name on import)."),
            "allow_rom_mismatch", propDefault("boolean", false, "For op='load'/'import': allow differing cartridge mapping type or ROM size (e.g. loading a vanilla state onto an expanded ROM). SRAM size must still match.")),
            List.of("op")),
        ret("saved_slot", "Saved slot key (on save)",
            "loaded_slot", "Loaded slot key (on load)",
            "slots", "List of {slot, frame, tainted, is_active, parent_slot, title, description, tags, summary_stats} (on list)",
            "frame", "Current frame",
            "state_hash", "64-bit deterministic state hash hex"),
        List.of(
            Map.of("op", "save", "slot", "01_stage1_start", "title", "Stage 1 Start"),
            Map.of("op", "load", "slot", "01_stage1_start"),
            Map.of("op", "save", "slot", "tmp:before_shop"),
            Map.of("op", "delete", "slot", "tmp:*"),
            Map.of("op", "list"))));

    // 8. sylph_observe
    l.add(new ToolSpec(
        "sylph_observe",
        List.of("observe"),
        "Observation",
        "any",
        "Return structured snapshot of PPU screen mode, OAM sprites (with WRAM causal links), KB scalar symbols, struct tables, decoded dialogue text, and recent events.",
        schema(props(
            "detail", propEnum("string", List.of("compact", "full"), "compact", "'compact' (fast HUD/symbol/sprite summary) or 'full' (includes CPU registers, PPU layers, audio).")),
            List.of()),
        ret("frame", "Current emulator frame",
            "mode", "'play' or 'examine'",
            "tainted", "Boolean replay-cleanliness flag",
            "symbols", "Confirmed scalar KB symbol values",
            "sprites", "Visible OAM sprites with WRAM causal source links",
            "tables", "Evaluated KB struct tables",
            "events", "Recent hardware events"),
        List.of(Map.of("detail", "compact"), Map.of("detail", "full"))));

    // 9. sylph_screenshot
    l.add(new ToolSpec(
        "sylph_screenshot",
        List.of("screenshot"),
        "Observation",
        "any",
        "Render the live 256x224 SNES PPU framebuffer to a PNG file on disk or base64 string (op='frame', default), or export a labeled animation contact sheet (op='strip') stepping frames/timeline on a private fork (optionally cropping tracked OAM sprite bounds).",
        schema(props(
            "op", propEnum("string", List.of("frame", "strip", "contact_sheet", "oam_strip"), "frame", "Capture mode: 'frame' (single 256x224 PNG, default) or 'strip'/'contact_sheet' (labeled PNG contact sheet)."),
            "path", prop("string", "Optional file path to write PNG directly to disk (omit to receive png_base64)."),
            "scale", propDefault("integer", 1, "Integer pixel upscale factor (1..4)."),
            "grid", propDefault("boolean", false, "Draw 16x16px tile coordinate grid overlay (op='frame')."),
            "timeline", prop("string", "For op='strip': optional controller input timeline to step."),
            "frames", prop("integer", "For op='strip': total frames to step (default timeline length or 16, max 600)."),
            "every", propDefault("integer", 1, "For op='strip': sample every N frames (>= 1)."),
            "unique", propDefault("boolean", true, "For op='strip': deduplicate identical cropped frames."),
            "oam_index", prop("integer", "For op='strip': optional OAM sprite index (0..127) to track and crop around."),
            "oam_indices", prop("array", "For op='strip': optional list of OAM sprite indices whose union bounding box is cropped."),
            "padding", propDefault("integer", 4, "For op='strip': pixel padding around tracked OAM bounding boxes."),
            "bounds", prop("object", "For op='strip': optional fixed crop rectangle {x, y, w, h} or [x, y, w, h]."),
            "sprite_only", propDefault("boolean", false, "For op='strip': capture sprite layer instead of composite screen."),
            "columns", prop("integer", "For op='strip': grid columns (default auto, up to 8)."),
            "label", propDefault("boolean", true, "For op='strip': draw crisp pixel-font frame labels on each cell."),
            "commit", propDefault("boolean", false, "For op='strip': step the live session instead of a private fork.")),
            List.of()),
        ret("frame", "Current frame (op='frame')",
            "width", "Output PNG width in pixels",
            "height", "Output PNG height in pixels",
            "frames", "Captured cell count (op='strip')",
            "frame_indices", "Captured emulator frame numbers (op='strip')",
            "cell_w", "Unscaled cell width in pixels (op='strip')",
            "cell_h", "Unscaled cell height in pixels (op='strip')",
            "bounds", "Union crop bounds {x, y, w, h} (op='strip')",
            "path", "Absolute path written (when 'path' is provided)",
            "png_base64", "Base64-encoded PNG bytes (when 'path' is omitted)"),
        List.of(Map.of("path", "/tmp/frame.png", "scale", 2, "grid", true))));

    // 10. sylph_read
    l.add(new ToolSpec(
        "sylph_read",
        List.of("read"),
        "Memory & State",
        "any",
        "Side-effect-free read of WRAM (128 KB), VRAM (64 KB), CGRAM (512 B), OAM (544 B), ARAM (64 KB SPC700 RAM), SRAM, or ROM (up to 128 KB per call), or scatter-gather multi-range reads via 'ranges'. Never taints Play mode.",
        schema(props(
            "region", propEnum("string", List.of("wram", "vram", "cgram", "oam", "aram", "sram", "rom"), "wram", "Memory bus/region to read."),
            "address", propDefault("string", "0", "Byte offset in region (int or hex string like '0x2000'; for wram, 0x7E2000 and 0x2000 both read $7E:2000)."),
            "length", propDefault("integer", 16, "Number of bytes to read (1..131072)."),
            "format", propEnum("string", List.of("u8", "u16", "u32", "i8", "i16", "i32", "hex", "base64"), "u8", "Output encoding ('u8'/'u16'/'u32'/'i8'/'i16'/'i32' return numeric array in 'values'; 'hex' and 'base64' return compact string in 'data')."),
            "ranges", prop("array", "Optional scatter-gather list of {region?, address|offset, length?, format?, label?} read in one call.")),
            List.of()),
        ret("region", "Region read (single-range)",
            "address", "Hex starting offset",
            "length", "Bytes read",
            "values", "Decoded numeric list (for u8/u16/u32/i8/i16/i32)",
            "data", "Compact hex or base64 payload (for format='hex' or 'base64')",
            "ranges", "List of per-range read results when 'ranges' is provided (with 'count')"),
        List.of(
            Map.of("region", "wram", "address", "0x2000", "length", 64, "format", "u8"),
            Map.of("region", "rom", "address", "0x010000", "length", 32, "format", "hex"))));

    // 11. sylph_diff
    l.add(new ToolSpec(
        "sylph_diff",
        List.of("diff"),
        "Memory & State",
        "any",
        "Compare 128 KB WRAM between two saved state slots (e.g. before vs after taking 1 damage or moving right) to pinpoint unknown game variables.",
        schema(props(
            "slot_a", prop("string", "Baseline state slot name."),
            "slot_b", prop("string", "Comparison state slot name."),
            "type", propEnum("string", List.of("u8", "u16", "i8", "i16"), "u8", "Element width for comparison."),
            "expected_delta", prop("integer", "Optional exact delta filter (b - a == expected_delta, e.g. -1 when losing 1 HP).")),
            List.of("slot_a", "slot_b")),
        ret("total_diffs", "Total differing addresses across WRAM",
            "symbol_diffs", "Diffs on already-known KB symbols",
            "candidates", "Top candidate WRAM addresses with value_a, value_b, delta, and last_writer_pc"),
        List.of(Map.of("slot_a", "hp_3", "slot_b", "hp_2", "type", "u8", "expected_delta", -1))));

    // 12. sylph_kb
    l.add(new ToolSpec(
        "sylph_kb",
        List.of("kb"),
        "Knowledge Base",
        "any",
        "Query or update the persistent Game Knowledge Base (memory.toml symbols, routines.toml 65C816 functions, enums.toml, experiments.jsonl, rom_map.toml, and ui/workbench.json).",
        schema(props(
            "op", propEnum("string", List.of(
                "query", "list", "context",
                "propose", "annotate_symbol", "add_memory", "add_symbol", "upsert_symbol",
                "propose_routine", "annotate_routine", "add_routine", "upsert_routine",
                "confirm", "status", "evidence", "rename", "add_enum", "put_enum",
                "get_ui", "set_ui", "map_rom", "unmap_rom", "list_rom_labels"), "query",
                "KB operation. Note: 'annotate_symbol'/'add_memory' and 'annotate_routine'/'add_routine' auto-confirm entries immediately!"),
            "address", prop("string", "Target WRAM ('wram:000048' or '0x7E0048') or ROM ('rom:C08FEA' or '$C0:8FEA') address. Alias: 'addr'."),
            "name", prop("string", "Symbol, routine, or enum name (e.g. 'boss.hp', 'decompress_lz77', 'EntityType')."),
            "type", propDefault("string", "u8", "Symbol type ('u8', 'i8', 'u16', 'i16', 'u8[544]', 'struct[16x8]')."),
            "role", prop("string", "Semantic role (e.g. 'health', 'coord_x', 'level_loader', 'enemy_ai')."),
            "category", prop("string", "Grouping category (e.g. 'Boss State', 'Player Physics')."),
            "unit", prop("string", "Optional unit ('tiles', 'pixels', 'frames')."),
            "description", prop("string", "Human-readable description/summary. Aliases: 'summary', 'note'."),
            "confidence", propDefault("number", 1.0, "Confidence score (0.0 .. 1.0)."),
            "confirm", prop("boolean", "Immediately mark entry as 'confirmed'."),
            "count", prop("integer", "Struct array element count."),
            "stride", prop("integer", "Struct array element byte stride."),
            "fields", prop("object", "Struct field map, e.g. {'type':'0:u8', 'x':'2:u8', 'y':'4:u8'}."),
            "values", prop("object", "For op='add_enum': map of integer key -> label string, e.g. {'0':'title', '1':'playing'}."),
            "old_name", prop("string", "For op='rename': existing symbol name."),
            "new_name", prop("string", "For op='rename': new symbol name."),
            "manifest", prop("object", "For op='set_ui': declarative workbench.json UI extension object.")),
            List.of()),
        ret("symbols", "Map of WRAM symbols (on query/list)",
            "routines", "Map of 65C816 routines (on query/list)",
            "enums", "Map of enums (on query/list)",
            "proposed", "Saved symbol name (on symbol ops)",
            "proposed_routine", "Saved routine name (on routine ops)"),
        List.of(
            Map.of("op", "query"),
            Map.of("op", "annotate_symbol", "address", "wram:000048", "name", "boss.hp", "type", "u8", "description", "Final Boss HP"),
            Map.of("op", "annotate_routine", "address", "rom:C08FEA", "name", "boss_explosion_hit_check", "role", "boss_ai", "summary", "Checks player attack vs 4x5 boss hitbox"),
            Map.of("op", "add_enum", "name", "GameState", "values", Map.of("0", "title", "1", "stage", "2", "paused")))));

    // 13. sylph_oam
    l.add(new ToolSpec(
        "sylph_oam",
        List.of("oam"),
        "PPU & Assets",
        "any",
        "Inspect hardware OAM sprite slots (0..127) with automatic causal attribution back to the upstream WRAM variables and ROM routines driving each sprite's X/Y/tile.",
        schema(props(
            "visible_only", propDefault("boolean", true, "Filter out offscreen hidden sprites (Y >= 224).")),
            List.of()),
        ret("visible_count", "Number of visible sprites",
            "oam_shadow_wram", "Detected WRAM OAM DMA shadow buffer address",
            "sprites", "List of {oam_index, x, y, tile, palette, priority, h_flip, v_flip, size, x_source_wram, y_source_wram, x_symbol?, y_symbol?}"),
        List.of(Map.of("visible_only", true))));

    // 14. sylph_map
    l.add(new ToolSpec(
        "sylph_map",
        List.of("map"),
        "PPU & Assets",
        "any",
        "Render a compact 2D ASCII collision or BG1/BG2 VRAM tilemap grid (scroll-aware) overlaid with live Player/Enemy/Item OAM sprite markers.",
        schema(props(
            "source", propEnum("string", List.of("auto", "bg1", "bg2", "wram"), "auto", "Grid source ('auto', 'bg1', 'bg2', or 'wram'). Alias: 'layer'."),
            "address", prop("string", "Explicit WRAM collision grid address when source='wram' (e.g. '0x7E2000')."),
            "width", propDefault("integer", 32, "Grid columns to render."),
            "height", propDefault("integer", 28, "Grid rows to render."),
            "tile_size", propDefault("integer", 8, "Tile dimension in pixels (8 or 16)."),
            "stride", propDefault("integer", -1, "Row byte stride for WRAM grids (-1 = auto)."),
            "solid_threshold", propDefault("integer", 64, "Minimum byte value treated as '#' solid wall in WRAM grids."),
            "entry_bytes", propDefault("integer", 1, "Bytes per tile cell in WRAM grids (1 for u8, 2 for u16 metatile grids)."),
            "tile_mask", prop("integer", "Bitmask applied to WRAM tile IDs before collision lookup (e.g. 0x0FFF)."),
            "collision_table", prop("string", "Optional indirect WRAM collision lookup table address (e.g. '$7E:BFFC')."),
            "walkable_values", prop("array", "Optional list of collision attribute values considered walkable."),
            "start_tile", prop("array", "Optional [sx, sy] start tile for shortest-path BFS routing."),
            "goal_tile", prop("array", "Optional [gx, gy] goal tile for shortest-path BFS routing (returns path + controller timeline)."),
            "allow_diagonal", propDefault("boolean", false, "Allow 2x2 corner-safe diagonal steps when computing BFS path."),
            "frames_per_tile", propDefault("integer", 10, "Frames per tile step when emitting controller timeline."),
            "overlay_sprites", propDefault("boolean", true, "Overlay P/E/S hardware OAM sprite markers."),
            "apply_scroll", propDefault("boolean", true, "Apply live PPU hScroll/vScroll when sampling bg1/bg2.")),
            List.of()),
        ret("ascii_map", "Multi-line 2D ASCII map string",
            "source_used", "Resolved grid source",
            "legend", "Character legend"),
        List.of(
            Map.of("source", "bg1", "overlay_sprites", true),
            Map.of("source", "wram", "address", "0x7E2000", "width", 32, "height", 26, "stride", 64, "tile_size", 16))));

    // 15. sylph_assets
    l.add(new ToolSpec(
        "sylph_assets",
        List.of("assets"),
        "PPU & Assets",
        "any",
        "Return the cumulative DMA & Direct CPU-Stream Asset Provenance Catalog (ROM -> VRAM/CGRAM, ROM -> WRAM -> VRAM compressed streams, and ROM -> $2180 WRAM block DMAs).",
        schema(props(), List.of()),
        ret("total_cataloged", "Total unique asset transfers recorded",
            "ppu", "Current PPU BG mode, OBJ base words, and BG tile/map VRAM addresses",
            "transfers", "List of {kind, source, rom_file_offset?, upstream_rom_offset?, upstream_rom_end?, compressed?, dest, dest_word_or_idx, byte_count, caller_pc, first_frame, last_frame, transfer_count}"),
        List.of(Map.of())));

    // 16. sylph_disasm
    l.add(new ToolSpec(
        "sylph_disasm",
        List.of("sylph_disassemble", "disasm"),
        "Code Analysis",
        "any",
        "CDL M/X-width-aware, side-effect-free 65C816 disassembler with inline KB WRAM symbol and ROM routine annotations. Works in both Play and Examine modes.",
        schema(props(
            "address", prop("string", "SNES ROM address ('$C0:8133', 'rom:C08133', '00:8000') or KB routine name. Omit for current CPU PC. Alias: 'pc'."),
            "count", propDefault("integer", 16, "Number of instructions to disassemble. Alias: 'lines'."),
            "m_8bit", prop("boolean", "Optional override for 8-bit Accumulator flag M (defaults to CDL-recorded width). Alias: 'm'."),
            "x_8bit", prop("boolean", "Optional override for 8-bit Index flag X (defaults to CDL-recorded width). Alias: 'x'.")),
            List.of()),
        ret("address", "Resolved starting PC",
            "width_source", "'cdl_recorded', 'cpu_live', 'explicit_override', or 'hardware_reset_emu_8bit'",
            "m_8bit", "Resolved initial M flag",
            "x_8bit", "Resolved initial X flag",
            "routine", "Enclosing KB routine name if known",
            "lines", "List of {addr, bytes, text, comment?, cdl_executed}"),
        List.of(Map.of("address", "$C0:8FEA", "count", 25))));

    // 17. sylph_decompile
    l.add(new ToolSpec(
        "sylph_decompile",
        List.of("sylph_decomp"),
        "Code Analysis",
        "any",
        "Structured 65C816 -> Pseudo-C lifter that snaps to enclosing subroutine entry, tracks CDL M/X widths, folds load/math/store idioms, and substitutes KB symbol & routine names.",
        schema(props(
            "address", prop("string", "Target ROM address ('$C0:AB39') or KB routine name."),
            "max_instructions", propDefault("integer", 96, "Maximum instructions to lift."),
            "snap_to_entry", propDefault("boolean", true, "Snap mid-function address to enclosing subroutine entry.")),
            List.of("address")),
        ret("entry_address", "Subroutine entry PC",
            "routine", "Routine name if known",
            "pseudo_c", "Readable pseudo-C source string",
            "reads", "Referenced WRAM symbols/addresses",
            "writes", "Modified WRAM symbols/addresses",
            "callees", "Called subroutines"),
        List.of(Map.of("address", "$C0:8FEA", "max_instructions", 80))));

    // 18. sylph_xrefs
    l.add(new ToolSpec(
        "sylph_xrefs",
        List.of("sylph_xref"),
        "Code Analysis",
        "any",
        "Bidirectional cross-reference lookup: returns all unique 65C816 reader & writer PCs for a WRAM symbol/address, or callers/callees/symbols for a ROM routine.",
        schema(props(
            "symbol", prop("string", "KB WRAM symbol or ROM routine name (e.g. 'boss.hp')."),
            "address", prop("string", "WRAM ('0x7E0048' / 'wram:000048') or ROM ('$C0:8FEA') address.")),
            List.of()),
        ret("readers", "List of {pc, routine?, instruction} reading the WRAM target",
            "writers", "List of {pc, routine?, instruction} writing the WRAM target",
            "callers", "Callers when target is a ROM routine",
            "callees", "Callees when target is a ROM routine"),
        List.of(Map.of("symbol", "boss.hp"), Map.of("address", "0x7E0BA9"))));

    // 19. sylph_functions
    l.add(new ToolSpec(
        "sylph_functions",
        List.of("sylph_funcs", "sylph_callgraph"),
        "Code Analysis",
        "any",
        "Dynamic 65C816 subroutine call-graph catalog (JSR/JSL entry points) merged with KB routines, showing call counts, callers, callees, and accessed WRAM symbols.",
        schema(props(
            "limit", propDefault("integer", 40, "Max subroutines to return (sorted by call count)."),
            "since_frame", prop("integer", "Filter to subroutines executed at or after this frame."),
            "symbol", prop("string", "Filter to subroutines that read or write a specific KB symbol.")),
            List.of()),
        ret("total_functions", "Total discovered subroutines",
            "functions", "List of {entry_pc, name?, call_count, callers[], callees[], reads[], writes[]}"),
        List.of(Map.of("limit", 25))));

    // 20. sylph_structs
    l.add(new ToolSpec(
        "sylph_structs",
        List.of("sylph_arrays"),
        "Code Analysis",
        "any",
        "Automated entity array & struct detector from runtime indexed CPU accesses ($xxxx,X and $xxxx,Y), inferring base addresses, strides, element counts, and parallel SoA tables.",
        schema(props(
            "min_elements", propDefault("integer", 3, "Minimum distinct index values accessed to report an array.")),
            List.of()),
        ret("arrays", "Detected indexed WRAM arrays with base_wram, count, inferred_stride, and accessor_routines",
            "parallel_groups", "Struct-of-Arrays (SoA) entity table groups sharing identical index patterns"),
        List.of(Map.of("min_elements", 3))));

    // 21. sylph_extract
    l.add(new ToolSpec(
        "sylph_extract",
        List.of("sylph_export_assets"),
        "Export & Porting",
        "any",
        "One-command asset ripper exporting screen.png, sprite_layer.png, obj_tiles.png, bg1_tiles.png, bg2_tiles.png, palettes.json, oam_sprites.json, room_map.json, rom_transfers.json, and raw rom_chunks/*.bin to disk.",
        schema(props(
            "output_dir", prop("string", "Target directory path (defaults to /tmp/sylph-extracted/<slug>)."),
            "palette", propDefault("integer", 0, "OBJ palette index (0..7) used to colorize obj_tiles.png.")),
            List.of()),
        ret("output_dir", "Directory containing exported PNG, JSON & ROM chunk assets",
            "files_count", "Number of exported files",
            "rom_chunks_exported", "Number of cataloged ROM chunks written under rom_chunks/",
            "total_bytes", "Total exported byte count",
            "files", "List of exported relative file paths"),
        List.of(Map.of("palette", 0))));

    // 22. sylph_export_java
    l.add(new ToolSpec(
        "sylph_export_java",
        List.of("sylph_java_export"),
        "Export & Porting",
        "any",
        "Generate a standalone readable Java game-engine skeleton combining all typed WRAM symbols and annotated/translated 65C816 routines from the KB.",
        schema(props(), List.of()),
        ret("file_path", "Path to generated Java source file",
            "symbols_exported", "Count of exported WRAM fields",
            "routines_exported", "Count of exported routine methods",
            "java_source", "Generated Java source text"),
        List.of(Map.of())));

    // 23. sylph_inspect_point
    l.add(new ToolSpec(
        "sylph_inspect_point",
        List.of("inspect_point"),
        "PPU & Assets",
        "any",
        "Click-to-Inspect at pixel (x, y) on the 256x224 screen: returns all OAM sprites covering (x, y), BG1/BG2 tile words, WRAM collision cell, KB symbols, and writer routines.",
        schema(props(
            "x", prop("integer", "Screen X pixel coordinate (0..255)."),
            "y", prop("integer", "Screen Y pixel coordinate (0..223).")),
            List.of("x", "y")),
        ret("x", "Queried pixel X",
            "y", "Queried pixel Y",
            "sprites_at_point", "Matching OAM sprites with WRAM & routine provenance",
            "bg_tiles", "BG1/BG2 tile indices & VRAM addresses at (x, y)"),
        List.of(Map.of("x", 128, "y", 112))));

    // 24. sylph_audio
    l.add(new ToolSpec(
        "sylph_audio",
        List.of("sylph_dsp"),
        "Observation",
        "any",
        "Inspect live Sony SPC700 co-processor PC, CPU<->APU $2140..$2143 communication latches, master/echo DSP state, and all 8 hardware BRR ADPCM voices (sample #, Hz, musical note, ADSR).",
        schema(props(), List.of()),
        ret("spc_pc", "SPC700 program counter",
            "apu_in_ports", "4-byte CPU -> SPC700 port values",
            "apu_out_ports", "4-byte SPC700 -> CPU port values",
            "voices", "8-voice S-DSP telemetry (srcn, pitch_raw, freq_hz, note, adsr_state, vol_l, vol_r)"),
        List.of(Map.of())));

    // 25. sylph_timetravel
    l.add(new ToolSpec(
        "sylph_timetravel",
        List.of("sylph_trajectory"),
        "State & Sessions",
        "any",
        "Return rolling frame-scrubber history telemetry and spatial trajectory breadcrumbs across recent emulation frames.",
        schema(props(), List.of()),
        ret("history_count", "Number of retained frame snapshots in the rolling ring buffer",
            "trajectory", "Recent (frame, x, y) spatial breadcrumbs"),
        List.of(Map.of())));

    // 26. sylph_cpu
    l.add(new ToolSpec(
        "sylph_cpu",
        List.of("cpu"),
        "Observation",
        "any",
        "Return current 65C816 CPU register state (PC, K, A, X, Y, SP, DP, DBR, P flags M/X/E/C/Z/N/V/I/D).",
        schema(props(), List.of()),
        ret("pc", "24-bit Program Counter ($bank:addr)",
            "a", "Accumulator register",
            "x", "Index X register",
            "y", "Index Y register",
            "sp", "Stack Pointer",
            "dp", "Direct Page base",
            "dbr", "Data Bank Register",
            "flags", "Processor status flags string"),
        List.of(Map.of())));

    // 27..29. sylph_mode / sylph_poke / sylph_cmd
    l.add(new ToolSpec(
        "sylph_mode",
        List.of("mode"),
        "Debugger & Examine",
        "any",
        "Switch session between 'play' mode (clean, read-only controller replay) and 'examine' mode (enables sylph_cmd watchpoints, RAM search, and memory writes).",
        schema(props(
            "mode", propEnum("string", List.of("play", "examine"), "play", "Target session mode.")),
            List.of("mode")),
        ret("mode", "Active mode", "tainted", "Whether memory writes have tainted current state"),
        List.of(Map.of("mode", "examine"), Map.of("mode", "play"))));

    l.add(new ToolSpec(
        "sylph_poke",
        List.of("sylph_freeze", "sylph_mem"),
        "Debugger & Examine",
        "any (marks tainted)",
        "Poke a one-shot value, bulk hex/word array, or freeze/unfreeze a KB symbol or WRAM/CGRAM/VRAM address across frames (supports live 0 ms CGRAM palette & VRAM pokes).",
        schema(props(
            "op", propEnum("string", List.of("poke", "write", "freeze", "unfreeze", "unfreeze_all", "trigger_sfx"), "poke", "Operation."),
            "space", propEnum("string", List.of("wram", "cgram", "vram"), "wram", "Target memory space: 'wram' (default), 'cgram' (256x15-bit BGR555 / 512 B), or 'vram' (32K words / 64 KB). Alias: 'region'."),
            "symbol", prop("string", "KB symbol name (e.g. 'hero.hp') for WRAM."),
            "address", prop("string", "Address: WRAM ('wram:00008B' or '0x7E008B'), CGRAM byte offset (0..511 for hex/u8) or color index (0..255 for u16), VRAM byte/word address."),
            "index", prop("integer", "Optional CGRAM color index (0..255) or VRAM word index."),
            "value", prop("integer", "Single value to poke or freeze (15-bit BGR555 word for CGRAM, 16-bit word for VRAM)."),
            "values", prop("array", "Optional array of integers (BGR555 words for CGRAM, 16-bit words for VRAM, or bytes when format='u8')."),
            "hex", prop("string", "Optional hex string of raw little-endian bytes for bulk CGRAM/VRAM writes (e.g. 512B CGRAM = 1024 hex chars)."),
            "base64", prop("string", "Optional base64 payload of raw little-endian bytes for bulk CGRAM/VRAM writes."),
            "type", propEnum("string", List.of("u8", "u16", "i8", "i16"), "u8", "Byte width when poking raw address."),
            "format", propEnum("string", List.of("u8", "u16", "bytes"), null, "Explicit element format for values/value on CGRAM/VRAM."),
            "sfx_id", prop("integer", "Sound effect ID for op='trigger_sfx'.")),
            List.of()),
        ret("symbol", "Target symbol or address (WRAM)", "wram_offset", "Normalized wram:XXXXXX address", "space", "Target space (cgram/vram)", "bytes_written", "Bytes written (cgram/vram)", "words_written", "Words written (cgram/vram)", "value", "Written value", "state_hash", "Updated state hash", "frozen", "Whether frozen every frame", "frozen_count", "Total active frozen symbols"),
        List.of(
            Map.of("op", "poke", "symbol", "boss.hp", "value", 1),
            Map.of("op", "poke", "space", "cgram", "index", 0, "value", 0x001F),
            Map.of("op", "poke", "space", "cgram", "address", "0x00", "hex", "1f00e003007c"),
            Map.of("op", "freeze", "address", "wram:00008B", "value", 3))));

    l.add(new ToolSpec(
        "sylph_reload_rom",
        List.of(),
        "State & Time Travel",
        "any",
        "Hot-swap or reload the SNES ROM in place without restarting the Sylph server, supporting keep_state (default), load_state (with named checkpoint slot), or cold_boot (clean reset from frame 0). Omit path (or pass empty string) to reload the currently loaded ROM from disk.",
        schema(props(
            "path", prop("string", "Optional path to the .sfc/.smc ROM file to load (omit or pass '' to reload the currently loaded ROM from disk)."),
            "patch", prop("string", "Optional path to a .bps, .ips, or .ips32 patch applied in memory over the base ROM without modifying the file on disk."),
            "patch_base64", prop("string", "Optional base64-encoded BPS/IPS/IPS32 patch applied in memory over the base ROM."),
            "patch_name", prop("string", "Optional filename label when supplying 'patch_base64'."),
            "mode", propEnum("string", List.of("keep_state", "load_state", "cold_boot"), "keep_state",
                "Reload mode: 'keep_state' (default; preserves current live state), 'load_state' (loads named 'slot' onto swapped ROM), or 'cold_boot' (clean reset from frame 0)."),
            "slot", prop("string", "Named checkpoint slot to load when mode='load_state' (see sylph_state op='list')."),
            "keep_state", propDefault("boolean", true, "Legacy boolean shortcut when 'mode' is omitted: true -> 'keep_state', false -> 'cold_boot'."),
            "allow_rom_mismatch", propDefault("boolean", true, "If true (default), allow restoring state when ROM size/mapper/header changed (SRAM size compatibility is always strictly enforced).")),
            List.of()),
        ret("reloaded_path", "Absolute path of the reloaded ROM",
            "rom_name", "Basename of the reloaded ROM file",
            "mode", "Resolved reload mode (keep_state, load_state, or cold_boot)",
            "loaded_slot", "Checkpoint slot loaded (present only when mode='load_state')",
            "frame", "Current emulator frame after reload",
            "state_hash", "Deterministic 64-bit state hash after reload",
            "bytes", "Raw ROM file size in bytes",
            "physical_rom_bytes", "Physical ROM size in bytes",
            "keep_state", "Whether live state was preserved (true iff mode='keep_state')",
            "allow_rom_mismatch", "Whether ROM size/mapper mismatch was permitted during restore"),
        List.of(
            Map.of("mode", "keep_state", "allow_rom_mismatch", true),
            Map.of("path", "/path/to/modded.sfc", "mode", "load_state", "slot", "stage1_start"),
            Map.of("path", "/path/to/modded.sfc", "mode", "cold_boot"))));

    l.add(new ToolSpec(
        "sylph_cmd",
        List.of("cmd"),
        "Debugger & Examine",
        "examine",
        "Execute Examine-mode debugger one-liners: watchpoints ('watch r|w|x <addr>', 'watch clear'), logpoints ('logpoint <addr>'), Cheat-Engine RAM search ('search new u8|u16', 'search eq|lt|gt|inc|dec [val]', 'search top'), relative text search ('find rom rel:\"TEXT\"'), 'write u8|u16 <addr> <val>', or 'coverage'.",
        schema(props(
            "command", prop("string", "Debugger command string (requires sylph_mode 'examine').")),
            List.of("command")),
        ret("watch_id", "Created watchpoint ID (on watch)",
            "candidates_remaining", "Remaining RAM search addresses (on search)",
            "top", "Top candidate addresses with writer PCs (on search)",
            "matches", "Relative text encoding matches in ROM (on find)",
            "coverage", "Raw CDL exec/data/dma byte stats (on coverage)"),
        List.of(
            Map.of("command", "watch w 0x7E0048"),
            Map.of("command", "search new u8"),
            Map.of("command", "find rom rel:\"START GAME\""))));

    // 31. sylph_text
    l.add(new ToolSpec(
        "sylph_text",
        List.of("sylph_script", "sylph_strings"),
        "ROM Discovery",
        "any",
        "Discover, configure, decode, dump, and search SNES RPG dialogue scripts, pointer-indexed string pools, 8-bit digraph DTE tables, and recursive 12-bit dictionary encodings (persisted in kb/<slug>/text/script_schema.json).",
        schema(props(
            "op", propEnum("string", List.of("scan", "configure", "get_schema", "decode", "dump", "search"), "scan",
                "Operation: 'scan' (auto-detect offset & DTE tables), 'configure' (save text/script_schema.json), 'get_schema', 'decode' (single ID or ROM offset), 'dump' (range of IDs), 'search' (substring/regex across all strings)."),
            "string_pool_offset", prop("string", "ROM offset or SNES address of compressed/encoded string pool (e.g. '$82:9A3F')."),
            "string_offset_table", prop("string", "ROM offset or SNES address of 16/24-bit monotonic string offset table (e.g. '$8D:BADE')."),
            "offset_entry_bytes", propDefault("integer", 2, "Bytes per string offset entry (2 or 3)."),
            "string_count", prop("integer", "Total number of strings in the pool."),
            "id_table_offset", prop("string", "Optional logical-ID / multi-language indirection table (e.g. '$8C:8000')."),
            "id_stride", propDefault("integer", 2, "Byte stride per logical ID in id_table_offset (e.g. 4 for EN/DE pairs)."),
            "lang_offset", propDefault("integer", 0, "Byte offset within id_table_offset entry for active language (e.g. 0=EN, 2=DE)."),
            "dte_pair_table", prop("string", "Optional 8-bit 2-character DTE digraph table address."),
            "dict_pool_offset", prop("string", "Optional recursive dictionary substring pool address (e.g. '$8B:CED3')."),
            "dict_offset_table", prop("string", "Optional dictionary offset table address (e.g. '$8D:EB7A')."),
            "dte_prefix_min", prop("integer", "Minimum prefix byte triggering 12-bit dictionary lookup (e.g. 8 for 0x08..0x0F)."),
            "dte_prefix_max", prop("integer", "Maximum prefix byte triggering 12-bit dictionary lookup (e.g. 15 for 0x08..0x0F)."),
            "id", prop("integer", "String ID for op='decode'."),
            "start_id", propDefault("integer", 0, "Starting string ID for op='dump' or 'search'."),
            "limit", propDefault("integer", 50, "Maximum strings to return."),
            "query", prop("string", "Substring or regex pattern for op='search'."),
            "regex", propDefault("boolean", false, "Interpret 'query' as case-insensitive regular expression.")),
            List.of()),
        ret("offset_tables", "Detected monotonic 16/24-bit offset tables (on scan)",
            "dte_pair_tables", "Detected 2-char ASCII DTE digraph tables (on scan)",
            "strings", "Decoded {id, text} entries (on dump/search)",
            "text", "Decoded string (on decode)"),
        List.of(
            Map.of("op", "scan"),
            Map.of("op", "search", "query", "Moon Prism"))));

    // 32. sylph_perf
    l.add(new ToolSpec(
        "sylph_perf",
        List.of("sylph_turbo", "sylph_speed", "perf"),
        "Execution & Input",
        "any",
        "Fast-forward / turbo controls. render='auto' (default) skips PPU pixel composition for frames nobody sees "
            + "(the final frame of every step is regenerated exactly by deterministic one-frame replay; the web viewer "
            + "still gets frames at --web-fps); render='always' is legacy every-frame rendering. trace='off' (max turbo) "
            + "detaches CDL/provenance hooks while stepping. 'bench' compares fps for each configuration in a sandbox.",
        schema(props(
            "op", propEnum("string", List.of("get", "set", "bench", "reset_counters"), "get",
                "'get' status/counters, 'set' render/trace, 'bench' sandboxed fps comparison (state restored), 'reset_counters'."),
            "render", propEnum("string", List.of("auto", "always"), "auto", "For op='set': framebuffer policy."),
            "trace", propEnum("string", List.of("full", "off"), "full",
                "For op='set': 'full' keeps CDL/provenance/events; 'off' detaches them while stepping (~1.5x faster)."),
            "frames", propDefault("integer", 600, "For op='bench': frames per configuration.")),
            List.of()),
        ret("render", "Active framebuffer policy",
            "trace", "Active trace level",
            "frames_rendered", "Frames whose pixels were composed",
            "frames_skipped", "Frames emulated without pixel composition",
            "replays", "Deterministic one-frame replays used to regenerate final frames",
            "replay_mismatches", "Replays whose state hash diverged (should always be 0)",
            "last_step_emu_fps", "Emulated frames per wall-clock second in the last live step",
            "results", "For op='bench': [{config, fps, ms_per_frame, state_hash}]"),
        List.of(
            Map.of("op", "get"),
            Map.of("op", "set", "render", "auto", "trace", "full"),
            Map.of("op", "bench", "frames", 600))));

    // 33. sylph_plugin
    l.add(new ToolSpec(
        "sylph_plugin",
        List.of("sylph_plugins", "plugin"),
        "Plugins",
        "any",
        "Manage LLM-droppable Java plugins (jars in sylph/plugins/ or kb/<slug>/plugins/, each in an isolated class loader "
            + "that only sees the sylph.plugin API). Plugin tools are exposed as plugin_<id>_<tool> on every transport; "
            + "plugin panels (HUD gauges, stats, items, maps...) appear in the web console's Panels menu (opt-in, lean). "
            + "'new' scaffolds a plugin source dir, 'build' compiles it in-process and hot-loads it.",
        schema(props(
            "op", propEnum("string", List.of("list", "load", "reload", "unload", "logs", "panels", "render", "new", "build"), "list",
                "'list' loaded+available, 'load' a jar (path or 'all'), 'reload'/'unload' by id, 'logs' tail, 'panels' list, "
                    + "'render' one panel now, 'new' scaffold, 'build' compile+load a source dir."),
            "id", prop("string", "Plugin id for reload/unload/new ([a-z0-9]{1,24})."),
            "path", prop("string", "Jar path for 'load' (absolute or relative to the plugin dirs)."),
            "dir", prop("string", "Plugin source directory for 'build' (e.g. 'myplugin' under kb/<slug>/plugins/)."),
            "panel", prop("string", "Panel key '<plugin>.<panel>' for 'render'."),
            "since", propDefault("integer", 0, "For 'logs': only lines with seq > since."),
            "global", propDefault("boolean", false, "For 'new': scaffold under sylph/plugins/ instead of kb/<slug>/plugins/.")),
            List.of()),
        ret("plugins", "Loaded plugins [{id, version, description, jar, capabilities, tools, panels}]",
            "available", "Jars / source dirs found in the plugin directories",
            "lines", "For 'logs': [{seq, ts_ms, plugin, message}]",
            "loaded", "For 'load'/'build': descriptions of loaded plugins"),
        List.of(
            Map.of("op", "list"),
            Map.of("op", "new", "id", "mygame"),
            Map.of("op", "build", "dir", "mygame"),
            Map.of("op", "reload", "id", "mygame"))));

    // 34. sylph_probe
    l.add(new ToolSpec(
        "sylph_probe",
        List.of("probe", "sylph_exec", "exec"),
        "Execution",
        "any",
        "Instruction-level execution probe on a PRIVATE FORK of the machine (live state or a saved slot): run until a PC, "
            + "an opcode (e.g. 0x02 = COP), a call return (step_over handles RTI/RTS/RTL and PLA;PLA;RTL coroutine yields; "
            + "step_out) or an instruction/frame budget; read/set registers and WRAM; snapshot/restore/diff; and journal every "
            + "WRAM write, I/O register write/read and DMA with writer PC and main/nmi/irq context. Built for differential "
            + "verification of re-implemented game logic (script VMs, AI, physics). Never touches or taints the live session. "
            + "Handles persist across calls (max 8); close them when done.",
        schema(props(
            "op", propEnum("string", List.of("open", "list", "close", "close_all", "cpu", "set_cpu", "read", "write", "run",
                "step", "frames", "journal", "snapshot", "restore", "diff", "disasm", "profile", "histogram"), "list",
                "'open' fork (from live or a slot) -> handle; 'run' until at_pc/at_opcode/until/budget; 'step' N instructions; "
                    + "'frames' N frames; 'profile' histogram at watched PCs/opcodes/WRAM writes; 'cpu'/'set_cpu' registers; "
                    + "'read'/'write' memory of the fork; 'journal' events or net WRAM effect; 'snapshot'/'restore'/'diff' fork states; "
                    + "'disasm' at an address; 'close'/'close_all'."),
            "handle", prop("string", "Probe handle returned by 'open' (e.g. 'p1'). Optional when exactly one probe is open."),
            "from", propDefault("string", "live", "For 'open': 'live' (fork of the current state) or a saved slot name ('slot:<name>', persistent or tmp:)."),
            "allow_rom_mismatch", propDefault("boolean", false, "For 'open' with a saved slot: opt-in override allowing a state saved on a different ROM size/mapper to load onto an expanded/modded ROM (SRAM size is still enforced)."),
            "journal", propDefault("boolean", false, "For 'open': start with the write journal attached."),
            "io_reads", propDefault("boolean", true, "For 'open' / journal enable: also journal I/O register reads (math unit results, joypad)."),
            "max_events", propDefault("integer", 1000000, "For 'open': journal capacity before it reports overflowed."),
            "at_pc", prop("array", "For 'run': stop BEFORE executing any of these 24-bit addresses ('$80:846D', '0x80846D', numbers, or a comma string)."),
            "at_opcode", prop("array", "For 'run': stop BEFORE executing an instruction with this opcode byte (hex strings '02','C2' or JSON numbers)."),
            "until", propEnum("string", List.of("none", "return", "step_over", "step_out"), "none",
                "For 'run': step_over = run the call at PC (JSR/JSL/COP/BRK) until it returns (SP back at/above start after RTI/RTS/RTL); "
                    + "step_out = until a return lifts SP above start; return = step_over for calls else step_out."),
            "max_instructions", prop("integer", "For 'run'/'profile': instruction budget (default safety cap 200M)."),
            "max_cycles", prop("integer", "For 'profile': master-cycle budget."),
            "max_frames", prop("integer", "For 'run'/'profile': frame budget (frame boundaries as sylph_step)."),
            "expr", prop("string", "For 'profile': optional ExprEvaluator key/dispatch expression (registers a,x,y,sp,pc,pc24,pb,db,dp,p,e,opcode,frame available)."),
            "keys", prop("object", "For 'profile': optional map of name -> ExprEvaluator expression producing composite histogram bucket keys."),
            "watch_wram", prop("array", "For 'profile': optional WRAM addresses whose writes are profiled with writer PCs."),
            "sample_pcs", propDefault("integer", 5, "For 'profile': max sample caller/writer PCs recorded per bucket (max 16)."),
            "count", propDefault("integer", 1, "For 'step' (instructions), 'frames' (frames) or 'disasm' (lines)."),
            "joypad", prop("string", "For 'run'/'step'/'frames': controller-1 buttons held from now on ('Right+A', '-' none, or a mask number)."),
            "include_journal", propDefault("boolean", false, "For 'run'/'step'/'frames': attach the first journal_limit events."),
            "journal_limit", propDefault("integer", 200, "Max events attached by include_journal."),
            "registers", prop("object", "For 'set_cpu': any of {a,x,y,sp,pc,pb,db,dp,p,e} (pc may be 24-bit '$80:8000'). The same keys are also accepted at top level."),
            "address", prop("string", "For 'read'/'write'/'disasm': 24-bit bus address ('$7E:0200', '$80:8000') or a WRAM offset with region='wram'."),
            "region", propEnum("string", List.of("bus", "wram"), "bus", "For 'read'/'write': address space."),
            "length", propDefault("integer", 16, "For 'read': bytes (max 65536)."),
            "format", propEnum("string", List.of("default", "base64"), "default", "For 'read': 'default' (hex + values array) or 'base64' (compact bulk payload)."),
            "hex", prop("string", "For 'write': bytes as hex ('A9 00 8D 00 02')."),
            "value", prop("integer", "For 'write': a byte (or little-endian word when > 0xFF or width=2)."),
            "width", prop("integer", "For 'write' with 'value': 1 = byte, 2 = little-endian word (default 2 when value > 0xFF, else 1)."),
            "action", propEnum("string", List.of("get", "net", "clear", "enable", "disable"), "get",
                "For 'journal': 'get' events, 'net' net WRAM changes (stack scratch of the last run excluded), 'clear', 'enable', 'disable'."),
            "context", propEnum("string", List.of("all", "main", "nmi", "irq"), null, "For 'journal': filter by interrupt context (get default all, net default main)."),
            "kinds", prop("array", "For journal 'get': subset of wram_write, io_write, io_read, cart_write, dma."),
            "exclude_stack", propDefault("boolean", true, "For journal 'net': ignore bank-$00 stack scratch [min_sp+1, entry_sp] of the last run."),
            "offset", propDefault("integer", 0, "For journal 'get': skip this many matching events."),
            "limit", propDefault("integer", 200, "For 'journal'/'diff': max rows (max 5000)."),
            "snapshot", prop("string", "For 'restore'/'diff': snapshot id from 'snapshot' (e.g. 's1').")),
            List.of()),
        ret("handle", "Probe handle (open / every op)",
            "reason", "For run/step/frames: pc | opcode | returned | stepped | frames | instructions | stopped | cancelled",
            "pc", "Next instruction ($BB:PPPP, not executed yet); also 'next' disassembly line and 'opcode'",
            "return", "RTI/RTS/RTL when reason == returned (SP vs entry_sp tells RTI-continue from PLA;PLA;RTL-yield)",
            "entry_sp", "SP when the run started; min_sp = lowest SP; bank-$00 [min_sp+1, entry_sp] is stack scratch",
            "cpu", "Registers {pc, pc24, a, x, y, sp, dp, db, pb, p, e, flags, m8, x8}",
            "events", "For journal get: [{seq, kind, address, wram, old, value, pc, context, frame, detail}]",
            "net", "For journal net: [{wram, index, old, new}] bytes the window changed",
            "wram", "For diff: [{wram, index, before, after}] vs the snapshot, plus 'cpu' register changes"),
        List.of(
            Map.of("op", "open", "from", "07_town", "journal", true),
            Map.of("op", "run", "handle", "p1", "at_opcode", List.of("02"), "max_frames", 60),
            Map.of("op", "run", "handle", "p1", "until", "step_over"),
            Map.of("op", "journal", "handle", "p1", "action", "net"),
            Map.of("op", "set_cpu", "handle", "p1", "pc", "$80:8000", "a", "0x1234"),
            Map.of("op", "close", "handle", "p1"))));

    // 35. sylph_lockstep
    l.add(new ToolSpec(
        "sylph_lockstep",
        List.of("lockstep", "sylph_regions"),
        "Multi-Region & Lockstep",
        "any (non-tainting)",
        "Coordinate multiple concurrent ROM regions loaded via --region / --region-rom: inspect region metadata, "
            + "configure synchronized lockstep membership/offsets/input broadcast, step members deterministically "
            + "in sorted lock order (with optional frame-offset alignment and per-region timelines), manage atomic "
            + "paired checkpoints across members, and diff screens, WRAM, ROM, or mapped/KB symbols across regions.",
        schema(props(
            "op", propEnum("string", List.of(
                "status", "get", "regions", "configure", "step",
                "save_pair", "load_pair", "list_pairs", "delete_pair", "diff"), "status",
                "Operation: 'status'/'get' (lockstep config + per-region states + regions array), 'regions' (list loaded regions), "
                    + "'configure' (update enabled/members/offsets/broadcast_input), 'step' (step members deterministically), "
                    + "'save_pair'/'load_pair'/'list_pairs'/'delete_pair' (paired checkpoints; load_pair validates all members before mutating), "
                    + "'diff' (compare screen, wram, rom, or symbols across regions)."),
            "enabled", prop("boolean", "For op='configure': enable or disable lockstep (requires >= 2 distinct members when true)."),
            "members", prop("array", "Ordered list of region IDs (for configure, step, save_pair, load_pair, list_pairs, delete_pair, or diff mode='symbols')."),
            "offsets", prop("object", "Map of region ID -> integer frame offset relative to a shared baseline (for configure or step override)."),
            "broadcast_input", propDefault("boolean", true, "For op='configure': mirror Play Mode POST /api/play/input across all lockstep members when enabled."),
            "frames", prop("integer", "For op='step': frames to execute (>= 0). Defaults to 1 when timeline/per_region_timeline/sync_offsets are omitted."),
            "timeline", prop("string", "For op='step': shared controller input timeline applied to every target member."),
            "per_region_timeline", prop("object", "For op='step': map of region ID -> controller timeline overriding 'timeline' for specific members."),
            "sync_offsets", propDefault("boolean", false, "For op='step': advance lagging members with idle frames so (frame - offset) matches before stepping."),
            "repeat", propDefault("integer", 1, "For op='step': timeline repetition count (1..2000)."),
            "until", prop("string", "For op='step': optional stop condition expression evaluated per member."),
            "slot", prop("string", "For save_pair/load_pair/delete_pair: checkpoint slot name (supports persistent slots and ephemeral 'tmp:<name>'; delete_pair also accepts 'tmp:*')."),
            "title", prop("string", "For op='save_pair': optional human-readable checkpoint title."),
            "description", prop("string", "For op='save_pair': optional checkpoint notes."),
            "tags", prop("string", "For op='save_pair': optional comma-separated tags."),
            "parent_slot", prop("string", "For op='save_pair': optional parent slot name."),
            "allow_rom_mismatch", propDefault("boolean", false, "For op='load_pair': opt-in override when loading a state from a different ROM size/mapper (SRAM size still enforced)."),
            "mode", propEnum("string", List.of("screen", "wram", "rom", "symbols"), "screen", "For op='diff': comparison mode."),
            "region_a", prop("string", "For op='diff': first region ID (defaults to first lockstep member when >= 2 configured)."),
            "region_b", prop("string", "For op='diff': second region ID (defaults to second lockstep member when >= 2 configured)."),
            "offset_a", prop("string", "For diff mode='wram'|'rom': start offset in region_a (integer, hex, wram:, or rom: address; default 0)."),
            "offset_b", prop("string", "For diff mode='wram'|'rom': start offset in region_b (defaults to offset_a)."),
            "length", prop("integer", "For diff mode='wram'|'rom': byte count to compare (1..131072)."),
            "max_diffs", propDefault("integer", 256, "For diff mode='wram'|'rom': max diff entries returned (0..4096)."),
            "symbol_map", prop("array", "For diff mode='symbols': optional [{name, addresses: {<region>: 'wram:...'}, type?: 'u8'|'u16'|'i8'|'i16'|'u32'|'i32'}]. When omitted, compares matching KB symbol names across members.")),
            List.of()),
        ret("enabled", "Whether lockstep is active (status/configure)",
            "members", "Configured or targeted region IDs",
            "offsets", "Map of region ID -> integer frame offset",
            "broadcast_input", "Whether Play Mode input mirrors across lockstep members",
            "primary_region", "Primary region ID",
            "states", "Map of region ID -> {frame, pc, state_hash, screen_hash, tainted, play_running}",
            "regions", "List of loaded region metadata objects (no host filesystem paths)",
            "results", "For step: map of region ID -> {frame, frames_run, align_frames_run?, pc, state_hash, screen_hash, symbols, perf}",
            "screen_identical", "For step: true iff all stepped members share the exact same screen_hash",
            "divergences", "For step: list of screen, frame, and shared-symbol divergences relative to first member",
            "saved", "For save_pair: map of region ID -> {frame, state_hash, tainted, ephemeral?}",
            "loaded", "For load_pair: map of region ID -> {frame, pc, state_hash, screen_hash, tainted}",
            "pairs", "For list_pairs: complete paired checkpoints present on every target member",
            "partial_pairs", "For list_pairs: slots present on only a subset of target members",
            "deleted", "For delete_pair: map of region ID -> boolean (or deleted count for 'tmp:*')",
            "diff_count", "For diff (wram/rom/symbols): total differing bytes or symbols",
            "matched_count", "For diff (symbols): total matching symbols",
            "truncated", "For diff (wram/rom): true when diff_count exceeded max_diffs",
            "diffs", "For diff: list of byte diffs [{offset_a, offset_b, a, b}] or symbol diffs [{name, type, addresses, values}]"),
        List.of(
            Map.of("op", "regions"),
            Map.of("op", "configure", "enabled", true, "members", List.of("us", "jp"), "broadcast_input", true),
            Map.of("op", "step", "timeline", "Start^1, -*10"),
            Map.of("op", "save_pair", "slot", "01_title"),
            Map.of("op", "load_pair", "slot", "01_title"),
            Map.of("op", "diff", "mode", "screen", "region_a", "us", "region_b", "jp"),
            Map.of("op", "diff", "mode", "wram", "region_a", "us", "region_b", "jp", "offset_a", 0, "length", 256))));

    return List.copyOf(l);
  }
}
