# 11 – Complete Sylph Tool, CLI & HTTP API Reference

> **Zero Source-Code Guarantee:** This document is a 1:1 specification of every live CLI command, HTTP endpoint, and all **36 built-in agent tools** (plus loaded plugin tools `plugin_<id>_<tool>`) in Sylph (`ToolCatalog` / `JsonLinesCli` / `McpServer` / `WebServer`). You can also query any entry at runtime via `sylph_help`, `GET /api/help`, or `./sylph help <tool>`.

For high-level workflows, start with **[../AGENTS.md](../AGENTS.md)**. For deep syntax specs on expressions/timelines/`sylph_sim` v2, see **[13 – Simulation Engine, Expressions & Timelines](13-simulation-and-expressions.md)**. For wire protocols & password auth, see **[14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API](14-http-and-mcp-api.md)**.

---

## 1. CLI Commands (`./sylph`)

| Command | Arguments & Flags | Description |
| :--- | :--- | :--- |
| `./sylph version` | *(also `--version`, `-v`)* | Print the Sylph build version string (from top-level `VERSION`). |
| `./sylph help` | `[tool_name \| topic]` | Print full CLI overview, exact schema & examples for a tool (`./sylph help sylph_rom_map`), or a workflow guide (`quickstart`, `rom_mapping`, `playthrough_and_sim`, `address_formats`, `timelines_and_conditions`, `kb_and_ui`). |
| `./sylph prescan` | `[rom.sfc] [--kb-dir kb/<slug>] [--dry-run] [--apply]` | Run Frame-0 static 65C816 call-graph, multi-codec compression, BRR/SNESMOD audio, split pointer table, and 4bpp tileset pre-scan in `<250 ms`. Persists to `kb/<slug>` unless `--dry-run` is passed. Defaults to homebrew ROM if omitted. |
| `./sylph serve` | `[rom.sfc] [--host 127.0.0.1] [--web-port 8765] [--web-fps 10] [--password <pw>] [--public-origin <https://...>] [--patch <file.{bps\|ips}>] [--region <id>] [--region-rom <id>=<path>] [--region-kb <id>=<dir>] [--region-patch <id>=<path>] [--sram <file.srm>] [--persist-sram] [--prescan] [--kb-dir kb/<slug>] [--render auto\|always] [--trace full\|off] [--no-plugins]` | Start the Live Web Workbench + HTTP Agent RPC server (binds `127.0.0.1` by default; non-loopback `--host` and `--public-origin` require `--password`). Viewer defaults to **composite**, OAM boxes **OFF**, trails **OFF**. |
| `./sylph mcp` | `[rom.sfc] [--patch <file.{bps\|ips}>] [--region <id>] [--region-rom <id>=<path>] [--region-kb <id>=<dir>] [--region-patch <id>=<path>] [--sram <file.srm>] [--persist-sram] [--prescan] [--web] [--host 127.0.0.1] [--web-port 8765] [--web-fps 10] [--password <pw>] [--public-origin <https://...>] [--kb-dir kb/<slug>] [--render auto\|always] [--trace full\|off] [--no-plugins]` | Start stdio MCP JSON-RPC 2.0 server (`initialize`, `tools/list`, `tools/call`) with full JSON Schema `inputSchema` on every built-in and plugin tool. |
| `./sylph cli` | `[rom.sfc] [--patch <file.{bps\|ips}>] [--region <id>] [--region-rom <id>=<path>] [--region-kb <id>=<dir>] [--region-patch <id>=<path>] [--sram <file.srm>] [--persist-sram] [--prescan] [--web] [--host 127.0.0.1] [--web-port 8765] [--web-fps 10] [--password <pw>] [--public-origin <https://...>] [--kb-dir kb/<slug>] [--render auto\|always] [--trace full\|off] [--no-plugins]` | Start interactive JSON-lines loop on stdin/stdout (`{"id"?: ..., "region"?: "<id>", "tool": "...", "args": {...}}`, echoes optional `"id"`, type `quit` or `exit` to exit). |
| `./sylph probe` | `[rom.sfc]` | Inspect cartridge header (LoROM/HiROM/ExHiROM, SRAM, SHA-256, CRC32, checksum) and disassemble 65C816 Reset & NMI interrupt vectors. |
| `./sylph discover` | `[rom.sfc] [--kb-dir kb/homebrew-quest] [--answer-key homebrew/answer-key.toml]` | Run autonomous scientific WRAM symbol discovery & optional ground-truth grading. |
| `./sylph build-homebrew` | `[output_dir]` | Build calibration test ROM `homebrew-quest.sfc` and `answer-key.toml` (defaults to system tmp dir `sylph-homebrew`). |
| `./sylph test` | *(none)* | Execute the full end-to-end verification suite (`SylphTestSuite`). |
| `./sylph plugin` | `new <id> [--kb <slug> \| --global]` · `build <source-dir>` · `list [--kb <slug>]` | Scaffold, compile (in-process `javac` against `build/sylph-plugin-api.jar`), and list Java plugins. See [12-plugins.md](12-plugins.md). |

---

## 2. HTTP Server Endpoints (`./sylph serve` or `--web`)

When `--password <pw>` is configured, all endpoints except `/login`, `/api/login`, and `/api/logout` require authentication via per-process salted HMAC-SHA256 `sylph_auth` cookie (`HttpOnly; SameSite=Strict`, plus `Secure` over HTTPS / `--public-origin`), `Authorization: Bearer <pw|token>`, or `X-Sylph-Password: <pw>`. URL query-string `?password=` is rejected, and `Host` / state-changing `Origin` headers are validated on every request (see [14-http-and-mcp-api.md](14-http-and-mcp-api.md)).

| Method & Path | Query / Body | Response |
| :--- | :--- | :--- |
| `GET /` | Optional `?view=game\|workbench\|play&mode=composite\|sprite_only\|tilted_3d&overlay=1\|0&trail=1\|0&panels=k1,k2` | Embedded Web Workbench & 60 FPS Play Mode SPA. Fresh startup defaults: **Lean Game view**, **`composite` screen**, **OAM boxes OFF**, **trail OFF**. |
| `GET/POST /api/play/control` | Optional JSON `{"running": bool, "fps": 15..120, "audio": bool, "p1_mask": int, "p2_mask": int}` | Start, pause, or configure real-time 60 FPS human Play Mode (`?view=play`). |
| `POST /api/play/input` | JSON `{"p1_mask": int, "p2_mask": int}` | Lock-free sub-millisecond live joypad state update for Play Mode. |
| `GET /api/play/stream` | Optional `?vfps=10..60` | Chunked binary `SYLP` stream delivering lossless Indexed-8 + XOR-delta + LZ4 video (RGB555+LZ4 fallback) and 32,040 Hz stereo PCM16 S-DSP audio with adaptive TCP backpressure pacing. |
| `GET/POST /login`, `POST /api/login` | Form or JSON `{"password": "<pw>"}` | Issues 7-day `sylph_auth` `HttpOnly` cookie and JSON `{ok: true, token, expires_in_seconds, expires_at_epoch}`. |
| `POST /api/logout` | *(none)* | Clears `sylph_auth` cookie. |
| `POST /api/tool` | Body: `{"tool": "<name>", "args": {...}, "wait"?: false, "timeout_ms"?: N}` | Executes any Sylph or plugin tool under the session lock (calls are serialized) and publishes a frame snapshot. Returns `{"ok": true, "tool": "<name>", "result": {...}}` or `{"ok": false, "error": "..."}`. `"wait": false` fails fast with `{"ok": false, "busy": true, "running_tool", "elapsed_ms", "queued"}` when busy. `"timeout_ms"` requests cooperative cancel after N ms and tags `"timeout_ms_reached": true`. |
| `GET /api/regions` | *(none)* | **Lock-free** multi-region inventory: `{"ok": true, "primary_region", "regions": [{id, primary, rom_name, rom_sha256, physical_rom_bytes, mapper, header_region, header_region_code, pal, revision, frame, mode, tainted, busy, running_tool?, play_running, lockstep, frame_offset}]}` (never includes host filesystem paths). |
| `GET/POST /api/lockstep` | Optional JSON `{enabled?, members?, offsets?, broadcast_input?}` | Lock-free `GET` / guarded `POST` for lockstep configuration (`enabled=true` requires `>= 2` distinct existing member IDs; returns `400` otherwise). Returns `{ok, enabled, members, offsets, broadcast_input, primary_region, states}`. |
| `GET /api/status` | Optional `?region=<id>` | **Lock-free** busy probe: `{busy, running_tool, elapsed_ms, queued, cancel_requested, frame, mode, tainted, last_input, rom_name, unsupported_coprocessor?, coprocessor_warning?, plugin_log_last_seq, primary_region, regions}`. |
| `POST /api/cancel` | *(none)* | **Lock-free** cooperative cancel (`{"ok": true, "cancel_requested": true}`): stops `sylph_step`, `sylph_run_until`, `sylph_sim`, or `ctx.checkCancelled()` at the next boundary. |
| `GET /api/help` | Optional `?tool=<name>` or `?topic=<topic>` | Returns live `ToolCatalog` JSON. |
| `GET /api/inspect` | Optional `?palette=<0..7>&fast=1` or `?x=<0..255>&y=<0..223>` | Without `x,y`: workbench snapshot (PPU layers, OAM sprites, palettes, KB, ROM map, functions, audio). `fast=1` omits heavy ROM/callgraph/VRAM sheet payloads. With `x,y`: runs `sylph_inspect_point`. |
| `GET /api/sessions` | *(none)* | Viewer & tap telemetry `{connected_clients, published_frames, skipped_frames, frame, session, mode, tainted, last_input, observation}`. |
| `GET /frame.png` | *(none)* | Live `256×224` composite PNG framebuffer snapshot. |
| `GET /events` | Optional `?once=1` | Server-Sent Events (`event: state`) pushing frame updates, `observation`, `perf`, and changed plugin `panels`. `?once=1` sends one event and closes. |
| `GET /api/panels` | *(none)* | Lists registered plugin panels `{panels: [...], visible: [...], rom_title?}`. |
| `POST /api/panels` | Body: `{"visible": ["myplugin.hero", ...]}` | Updates visible plugin panel keys; hidden panels are never rendered. |
| `GET /api/plugins/logs` | `?since=<seq>&plugin=<id>` | Lock-free plugin log tail `{last_seq, lines: [{seq, ts_ms, plugin, message}]}`. |

---

## 3. Shared Syntax Specifications

### 3.1 Address Formats
- **WRAM (`$7E:0000..$7F:FFFF`, 128 KB):**
  - Canonical KB format: `"wram:000048"` (`$7E:0048`), `"wram:012000"` (`$7F:2000`).
  - Also accepted: `"0x7E0048"`, `"$7E:0048"`, `"7E:0048"`, or raw offset `"0x0048"` / `72` (when `region="wram"`).
  - Direct Page / Low RAM `$00:0000..$00:1FFF` mirrors `wram:000000..wram:001fff`.
- **ROM Code Addresses (`sylph_kb`, `sylph_disasm`, `sylph_decompile`, `sylph_xrefs`):**
  - Canonical KB format: `"rom:c08fea"`.
  - Also accepted: `"$C0:8FEA"`, `"C0:8FEA"`, `"00:8000"`, `"0xC08FEA"`, or a registered KB routine name (`"boss_hit_check"`).
- **ROM File Offsets vs. SNES Bus Spans (`sylph_rom_map`):**
  - Linear 0-based physical file offsets: `start_offset: "0x010000", end_offset: "0x011583"` (**BOTH INCLUSIVE**) or `start_offset: "0x010000", size: 5508`.
  - SNES CPU bus spans: `snes_span: "C1:0000..C1:1583"` (**BOTH INCLUSIVE**) or `snes_address: "$C1:0000", size: 5508`.

### 3.2 Controller Timeline Syntax (`timeline` / `candidates`)
- **Buttons (case-insensitive):** `A`, `B`, `X`, `Y`, `L`, `R`, `Start`, `Select`, `Up`, `Down`, `Left`, `Right`, `-` (idle aliases: `.`, `_`, `none`, `wait`, `w`, `noop`).
- **Chords:** Join simultaneous buttons with `+`, e.g. `Right+B`, `Down+Y+B`.
- **Hold (`*`):** `<chord>*<frames>`, e.g. `Right*24` (hold Right for 24 frames), `-*30` (idle 30 frames).
- **Press N frames (`^`):** `<chord>^<frames>`, e.g. `Start^1`, `A^1` (1 frame pressed by default if count omitted; separate consecutive presses of the same button with idle frames such as `A^1, -*1, A^1` so the game sees a release edge).
- **Parenthesized repeats:** `(B*5, -*35)*20` repeats the grouped sequence up to 2000 times.
- **Two-player tracks:** `P1:Right*10, A^1 | P2:Left*10, B^1`, or prefix a single track with `P2:`.

### 3.3 Expression Syntax (`until`, `goal`, `avoid`, `abort_if`, `accept`, `score`, probes)
Compiled expression language shared by `sylph_step`, `sylph_run_until`, `sylph_sim`, `sylph_plan`, and `PluginContext.evaluate` / `value` / `BranchView` (see [13-simulation-and-expressions.md](13-simulation-and-expressions.md) for full grammar):
- **KB symbols (confirmed or hypothesis):** `hero.x >= 120 && hero.hp == 2`, `game_mode == 'field'` or `game_mode == field` (KB enum labels resolve automatically), or `sym('hero.x')`.
- **Raw memory reads:** `ram8(addr)` / `sram8(addr)` / `ram16(addr)` / `sram16(addr)` / `ram24(addr)` (WRAM, signed `sram*` or unsigned), and `bus8(addr)` / `bus16(addr)` / `bus24(addr)` (any 24-bit bus address, side-effect free). `ram16(hero.x)` resolves `hero.x`'s address.
- **Change & event predicates:** `changed(0x7E0082)`, `changed('level')`, `event == 'fade_in'`, `event == 'dma_burst'`, `event == 'watch_hit'`, `event == 'hp_drop'`.
- **Variables:** `frames` (absolute frame), `frames_run` (frames run in this step/branch); inside `sylph_sim`: probe names, `matched`, `aborted`, `index`.
- **Operators & functions:** ternary `c ? a : b`, `||`/`or`, `&&`/`and`, `!`/`not`, `== != < <= > >=`, `[not] in {a, b..c}` / `[a, b]` / `lo..hi`, bitwise `| ^ & << >>`, arithmetic `+ - * / %` (div/mod by zero = 0), unary `- ~ +`, `min(...)`, `max(...)`, `abs(x)`, `bit(v, n)`, `lo(x)`, `hi(x)`.
- **Strict errors:** unknown symbols, misspelled enum labels, and syntax errors fail the call instead of silently evaluating to false (pass `-Dsylph.legacyConditions=true` to fall back to the legacy string splitter).

---

## 4. Exhaustive Reference of All 36 Built-In Tools

### 4.1 Documentation

#### `sylph_help`
- **Aliases:** `help`, `docs`, `schema`
- **Category:** `Documentation` | **Mode:** `any` (non-tainting)
- **Summary:** Introspect all 36 built-in tools (plus `plugin_tools`), exact JSON Schemas, return shapes, or workflow guides at runtime.
- **Parameters:**
  - `tool` (`string`, optional): Tool name (e.g. `"sylph_rom_map"`, `"sylph_kb"`, or a plugin tool).
  - `topic` (`string`, optional): Enum `["quickstart", "rom_mapping", "playthrough_and_sim", "address_formats", "timelines_and_conditions", "kb_and_ui"]`.
- **Returns:** Overview `{title, transports, topics, hint, tools[], plugin_tools?}`, tool detail `{found, name, aliases, category, mode_required, summary, input_schema, returns, examples}`, or topic `{found, topic, guide}`.
- **Example:** `{"tool": "sylph_help", "args": {"tool": "sylph_sim"}}`

---

### 4.2 ROM Discovery & Mapping

#### `sylph_prescan`
- **Alias:** `sylph_static_scan`
- **Category:** `ROM Discovery` | **Mode:** `any` (persists to KB when `apply=true`)
- **Summary:** Run Frame-0 static ROM analysis before playing: recursive 65C816 call-graph walk from hardware vectors (`REP`/`SEP` width tracking), hardware routine fingerprinting (DMA, VRAM, CGRAM, APU, joypad), 8 SNES compression codecs (`LC_LZ2`, `LC_LZ5`, `HAL_LZ`, `0x10 LZ77`, `0x30 RLE`, `Square LZSS`, `Konami LZKN1`, `RFC-8878 LZ4`) + `LV`/`SP`/`PA` stage packs, `SNESMOD`/`SPC700`/`BRR` audio banks, split 24-bit pointer tables, planar 4bpp tilesets, BGR555 palettes, and script text. Shorthand for `sylph_rom_map(op="prescan", ...)`.
- **Parameters:**
  - `apply` (`boolean`, default `true`): Persist discovered regions & routines to KB (`world/rom_map.toml` & `code/routines.toml`).
  - `dry_run` (`boolean`, default `false`): Preview without mutating KB.
  - `only_unmapped` (`boolean`, default `true`): Never overwrite existing/manual spans.
  - `propose_routines` (`boolean`, default `true`): Propose fingerprinted hardware subroutines into `code/routines.toml`.
- **Returns:** `{active_coverage_pct, mapped_pct, containers_found, prescan_summary: {codec_counts, codec_bytes, static_code_bytes, split_pointer_tables_found, routines_discovered[]}, coverage, banks[], regions[], unexplored_regions[]}`.
- **Example:** `{"tool": "sylph_prescan", "args": {"apply": true, "dry_run": false}}`

#### `sylph_rom_map`
- **Alias:** `sylph_rommap`
- **Category:** `ROM Discovery` | **Mode:** `any` (writes KB files on `prescan`/`annotate`/`remove`/`clear_manual`/`save` and `scan_containers`/`find_pointer_tables` when `apply=true`)
- **Summary:** Inspect, scan, reverse-search master pointer tables, custom-label, unmap, or persist the physical ROM partition map (`kb/<slug>/world/rom_map.toml`), CDL (`world/cdl.bin`), and `world/asset_catalog.json`.
- **Parameters:**
  - `op` (`string`, default `"get"`): `"get"`, `"prescan"`, `"scan_containers"`, `"find_pointer_tables"` (aliases `"find_ptrs"`, `"reverse_pointers"`), `"annotate"` (aliases `"label"`, `"map"`), `"remove"` (alias `"unmap"`), `"list_manual"`, `"clear_manual"`, `"save"`.
  - **Reverse pointer-table finder fields (for `find_pointer_tables`):**
    - `targets` (`array` of `string|int`, optional): Known ROM offsets or SNES bus addresses (e.g. `["$C1:0000", "0x020000"]`). When omitted, automatically seeds from live dynamic DMA/VRAM/CGRAM/APU/WRAM-DMA provenance and CDL hits.
    - `formats` (`array` of `string`, optional): Subset of `["abs24", "bank16", "split24", "offset24"]` (default scans all 4: 24-bit absolute SNES pointers, 16-bit bank-local pointers, split parallel `lo/hi/bank` or `lo/hi` tables, and 24-bit relative offset archive tables).
    - `min_entries` (`int`, default `4`): Minimum valid entries in an expanded table.
    - `max_tables` (`int`, default `32`): Maximum ranked candidate tables returned.
    - `base_bank` (`string|int`, optional): Explicit SNES bank (e.g. `"$C2"`) for cross-bank `bank16`/`split24` tables.
    - `base_offset` (`string|int`, optional): Explicit physical base offset for `offset24` tables.
    - `apply` (`boolean`, default `false`): When `true`, annotates discovered pointer tables in KB without overwriting user-authored manual annotations.
  - **Inclusive range fields (for `annotate`/`remove`):** `start_offset` (`string|int`), `end_offset` (`string|int`), `size` (`int`), `snes_span` (`string`, e.g. `"C1:0000..C1:1583"`), `snes_address` (`string`, e.g. `"$C1:0000"` paired with `size`).
  - **Annotation fields (for `annotate`):** `kind` (enum `CODE`, `GFX_TILES`, `COMPRESSED_GFX`, `TILEMAP`, `COMPRESSED_TILEMAP`, `PALETTE`, `AUDIO_SPC`, `COMPRESSED_AUDIO`, `LEVEL_DATA`, `COMPRESSED_LEVEL_DATA`, `SCRIPT_TEXT`, `CPU_DATA`, `POINTER_TABLE`), `custom_label` (alias `label`), `compression`, `color` (`#RRGGBB`), `name`, `dest_target`, `actor_pc`, `description`, `regions` (batch array of region objects for `annotate` or `remove`).
- **Returns:** `{mapper, rom_size_bytes, active_coverage_pct, mapped_pct, manual_regions_count, coverage: {rom_size_bytes, padding_bytes, active_rom_bytes, mapped_active_bytes, unmapped_active_bytes, manual_mapped_bytes, active_coverage_pct, by_kind_bytes, by_label_bytes}, banks[], regions[], unexplored_regions[], scanned_containers?}` (or `{manual_regions, count}` on `list_manual`, or `{op, mapper, rom_size_bytes, seed_source, seed_count, seed_targets[], formats_scanned[], elapsed_ms, tables_found, applied, applied_count, tables: [{format, subformat, start_offset, end_offset, size_bytes, snes_start, snes_span, entry_count, stride, confidence, matched_targets, matched_target_offsets[], target_min_offset, target_max_offset, target_span_bytes, monotonic_ratio, sample_entries[]}]}` on `find_pointer_tables`).
- **Examples:**
  - `{"tool": "sylph_rom_map", "args": {"op": "find_pointer_tables"}}`
  - `{"tool": "sylph_rom_map", "args": {"op": "annotate", "snes_span": "84:B4D5..84:DD84", "kind": "COMPRESSED_LEVEL_DATA", "custom_label": "Compressed LV Map", "compression": "LZ4"}}`

#### `sylph_text`
- **Aliases:** `sylph_script`, `sylph_strings`
- **Category:** `ROM Discovery` | **Mode:** `any` (`configure` writes `kb/<slug>/text/script_schema.json`)
- **Summary:** Discover, configure, decode, dump, and search SNES RPG dialogue scripts, pointer-indexed string pools, 8-bit digraph DTE tables, and recursive 12-bit dictionary encodings.
- **Parameters:**
  - `op` (`string`, default `"scan"`): Enum `["scan", "configure", "get_schema", "decode", "dump", "search"]` (`scan` aliases `discover`; `configure` aliases `save_schema`, `set_schema`).
  - `string_pool_offset` (`string`), `string_offset_table` (`string`), `offset_entry_bytes` (`integer`, default `2`), `string_count` (`integer`).
  - `id_table_offset` (`string`), `id_stride` (`integer`, default `2`), `lang_offset` (`integer`, default `0`).
  - `dte_pair_table` (`string`), `dict_pool_offset` (`string`), `dict_offset_table` (`string`), `dte_prefix_min` (`integer`), `dte_prefix_max` (`integer`).
  - `id` (`integer`, for `decode`), `start_id` (`integer`, default `0`, for `dump`/`search`), `limit` (`integer`, default `50`), `query` (`string`, for `search`), `regex` (`boolean`, default `false`).
- **Returns:** `{offset_tables, dte_pair_tables}` on `scan`; schema fields + `{saved}` on `configure`/`get_schema`; `{id, text}` on `decode`; `{strings: [{id, text}]}` on `dump`/`search`.
- **Example:** `{"tool": "sylph_text", "args": {"op": "search", "query": "Moon Prism"}}`

---

### 4.3 Execution, Conditional Stepping & Branching

#### `sylph_step`
- **Alias:** `step`
- **Category:** `Execution & Input` | **Mode:** `play` or `examine` (non-tainting; mutates live state unless `dry_run=true`)
- **Summary:** Advance `frames` or execute a controller `timeline`, with optional `until` early exit, per-frame symbol min/max extrema, transitions, and damage/hardware events. Calling with `candidates` or `branches` forwards to `sylph_sim`.
- **Parameters:**
  - `frames` (`integer`, default `1`): Frames to run when `timeline` is omitted (or minimum frames if longer than `timeline`).
  - `timeline` (`string`, optional, alias `script`): Controller input script.
  - `repeat` (`integer`, default `1`): Repetition count for `timeline`.
  - `until` (`string`, optional, alias `condition`): Stop immediately on the frame this expression evaluates true.
  - `observe` (`string`, default `"compact"`): Enum `["compact", "full", "none"]`.
  - `screenshot` (`boolean`, default `false`): Include composite `png_base64`.
  - `pace_ms` (`integer`, default `0`): Sleep per frame (ms) for live Web Workbench pacing.
  - `dry_run` (`boolean`, default `false`): Simulate without mutating live session state.
  - `sample_every` (`integer`, optional, `>= 1`): Frame sampling stride (defaults to `1` when `probes` or `ranges` is supplied).
  - `probes` (`object`, optional): Map of `name -> ExprEvaluator expression` recorded at each sampled frame.
  - `ranges` (`array`, optional): List of `{region?, offset|address, length, format?: "base64"|"hex"}` slices recorded at each sampled frame.
- **Returns:** `{frame, frames_run, state_hash, tainted, until_matched?, symbols, symbol_min, symbol_max, first_damage_frame?, extrema, transitions, events, perf: {wall_ms, emu_fps, rendered, skipped, render}, observation?, png_base64?, samples?: [{frame, probes?, ranges?}], samples_truncated?}` (when `sample_every`/`probes`/`ranges` are omitted, the response matches v0.2.0 identically).
- **Example:** `{"tool": "sylph_step", "args": {"timeline": "Right*180", "until": "hero.x >= 120 || hero.hp < 2"}}`

#### `sylph_sim`
- **Alias:** `sylph_simulate`
- **Category:** `Execution & Input` | **Mode:** `play` or `examine` (never taints; commits preserve base taint)
- **Summary:** Evaluate candidate input timelines as dry-run branches from the current state (or `from_slot` / `from_handle`) and optionally commit one. Select legacy v1 sequentially (`engine="legacy"` or legacy-only keys) or parallel v2 automatically when any v2 key is present. See [13-simulation-and-expressions.md](13-simulation-and-expressions.md).
- **Parameters:**
  - `candidates` (`array`, alias `branches`), `generate` (`object` or array of `{template, vars, mode?, count?, seed?, limit?, label?}`).
  - `until` (`string`, alias `condition`), `abort_if` (`string`), `max_frames` (`integer`), `then` (`string`).
  - `probes` (`object` or array of `{name, expr?, read?, len?, at?}`), `accept` (`string`), `score` (`string`), `minimize` (`boolean`, default `false`).
  - `commit` (`string`, default `"none"`: `"none"`, `"best"`, `"first_accepted"`, `"index"`, or integer), `commit_index` (`integer`), `commit_mode` (`"replay"` default or `"load"`), `auto_commit` (`boolean`, legacy alias for `commit="first_accepted"`).
  - `stop_on_first_accept` (`boolean`, default `false`), `workers` (`integer`), `lean` (`boolean`), `fields` (`array<string>`), `top` (`integer`, default `500`, `0` = all), `dedupe` (`boolean`, default `true`).
  - `keep_handles` (`integer` or `boolean`), `from_slot` (`string`), `from_handle` (`string`), `allow_rom_mismatch` (`boolean`, default `false`: opt-in override allowing `from_slot` to load a vanilla state onto an expanded/mapper-upgraded ROM; SRAM size is still enforced), `commit_handle` (`string`), `pace_ms` (`integer`, default `0`), `engine` (`"auto"` default or `"legacy"`).
- **Returns (v2):** `{engine: "v2", base, start_frame, base_hash, candidates: [{index, label?, timeline, vars?, frames_run, end_frame, matched?, match_frame?, aborted?, abort_frame?, state_hash, same_as?, probes?, accepted, score?, handle?, symbols?}], evaluated, skipped?, accepted_count, best_index, first_accepted_index, distinct_end_states, workers, frames_emulated, elapsed_ms, emu_fps, handles?, committed_index, committed_timeline?, commit_mode?, commit_verified?, commit_note?, frame, observation?}`.
- **Returns (legacy):** `{start_frame, committed_index, candidates: [{index, timeline, frames_run, end_frame, state_hash, matched?, symbols, symbol_min, symbol_max, first_change_frame, first_damage_frame?, extrema?, transitions?, events?}]}`.
- **Example:** `{"tool": "sylph_sim", "args": {"generate": {"template": "-*{w}, A*2", "vars": {"w": "0..63"}}, "max_frames": 900, "until": "sys.battle_mode == 2", "then": "-*30", "probes": {"e1": "ram8(0x7E1E81)"}, "accept": "e1 in {12, 15}", "commit": "first_accepted", "commit_mode": "load", "lean": true}}`

#### `sylph_plan`
- **Alias:** `sylph_reach`
- **Category:** `Execution & Input` | **Mode:** `play` or `examine` (mutates live state only when `commit=true`)
- **Summary:** In-engine Best-First / Beam-Search planner over macro-actions to reach `(target_x, target_y)` or satisfy `goal` while avoiding `avoid`.
- **Parameters:**
  - `target_x` (`integer`, optional), `target_y` (`integer`, optional), `tolerance` (`integer`, default `8`).
  - `goal` (`string`, optional), `avoid` (`string`, optional), `actions` (`array<string>`, optional).
  - `step_frames` (`integer`, default `8`), `max_depth` (`integer`, default `12`), `beam_width` (`integer`, default `16`).
  - `commit` (`boolean`, default `false`), `pace_ms` (`integer`, default `0`).
- **Returns:** `{reached, timeline, final_x, final_y, min_distance, expanded_states, committed}`.
- **Example:** `{"tool": "sylph_plan", "args": {"target_x": 160, "target_y": 112, "avoid": "hero.hp < 2", "commit": true}}`

#### `sylph_run_until`
- **Alias:** `run_until`
- **Category:** `Execution & Input` | **Mode:** `play` or `examine` (advances session state)
- **Summary:** Run emulation (repeating optional `timeline` or idle) up to `max_frames` until `until` evaluates true.
- **Parameters:**
  - `until` (`string`, **required**, alias `condition`): Stop condition expression.
  - `max_frames` (`integer`, default `600`).
  - `timeline` (`string`, optional, alias `script`), `observe` (`string`, default `"compact"`: `"compact"` or `"full"`).
- **Returns:** `{matched, frames_elapsed, frame, state_hash, symbols, events, observation}`.
- **Example:** `{"tool": "sylph_run_until", "args": {"until": "boss.invuln == 0", "max_frames": 120}}`

#### `sylph_perf`
- **Aliases:** `sylph_turbo`, `sylph_speed`, `perf`
- **Category:** `Execution & Input` | **Mode:** `any`
- **Summary:** Control fast-forward / turbo policy (`render`: `auto` vs `always`; `trace`: `full` vs `off`), read counters, reset counters, or run a sandboxed benchmark (state restored afterward).
- **Parameters:**
  - `op` (`string`, default `"get"`): Enum `["get", "set", "bench", "reset_counters"]`.
  - `render` (`string`, default `"auto"`, for `op="set"`): `"auto"` or `"always"`.
  - `trace` (`string`, default `"full"`, for `op="set"`): `"full"` or `"off"`.
  - `frames` (`integer`, default `600`, for `op="bench"`): Frames per benchmark config.
- **Returns:** `{render, trace, frames_rendered, frames_skipped, render_skip_pct, replays, replay_mismatches, tracer_detached_frames, last_step_emu_fps, framebuffer_fresh, sim_engine: {pooled_workers, workers_created, handles, auto_workers_max}}`, plus `results: [{config, fps, ms_per_frame, state_hash}]` and `savestate_save_ms` / `savestate_load_ms` for `bench`.
- **Example:** `{"tool": "sylph_perf", "args": {"op": "set", "render": "auto", "trace": "off"}}`

#### `sylph_probe`
- **Aliases:** `probe`, `sylph_exec`, `exec`
- **Category:** `Execution` | **Mode:** `any` (**never touches or taints the live session** — every handle is a private fork)
- **Summary:** Instruction-level execution probe for differential verification of re-implemented game logic (such as `COP`-dispatched script VMs, AI, or physics). `open` forks the live machine (or a saved slot) into a handle; `run` stops before a PC or opcode, after a call returns (`step_over` handles `RTI`/`RTS`/`RTL` *and* `PLA;PLA;RTL` coroutine yields; `step_out`), or on an instruction/frame budget; `profile` collects execution/dispatch/WRAM-write frequency histograms with sample caller/writer PCs; the optional journal records every WRAM write, I/O register write/read and DMA with the writer PC and its `main`/`nmi`/`irq` context. Handles persist across calls (max **8**; ≤32 snapshots each) — close them when done.
- **Not to be confused with:** `sylph_sim` `probes` (named per-candidate expressions) or the `./sylph probe <rom>` CLI (static header/vector probe).
- **Parameters:**
  - `op` (`string`, default `"list"`): Enum `["open", "list", "close", "close_all", "cpu", "set_cpu", "read", "write", "run", "step", "frames", "journal", "snapshot", "restore", "diff", "disasm", "profile", "histogram"]` (aliases: `fork`→`open`, `regs`→`cpu`, `set_regs`→`set_cpu`, `poke`→`write`).
  - `handle` (`string`): Probe handle from `open` (e.g. `"p1"`); optional when exactly one probe is open.
  - **`open`:** `from` (`string`, default `"live"`; or a saved slot `"slot:<name>"` / bare `"<name>"`, persistent or `tmp:`), `allow_rom_mismatch` (`boolean`, default `false`: opt-in override allowing a slot saved on a different ROM size/mapper to load onto an expanded/modded ROM; SRAM size is still enforced), `journal` (`boolean`, default `false`), `io_reads` (`boolean`, default `true`, journal I/O reads such as math-unit results and joypad), `max_events` (`integer`, default `1000000`, then `overflowed: true`). Forks start with both joypads released.
  - **`run`:** at least one of `at_pc` (`array`: 24-bit addresses `"$80:846D"` / `"0x80846D"` / numbers / comma string — stop *before* executing), `at_opcode` (`array`: hex strings `"02"` or JSON numbers — stop *before* an instruction with this opcode byte), `until` (`"none"` default, `"step_over"`, `"step_out"`, `"return"` = step_over for calls else step_out), `max_instructions` (`integer`; safety cap 200M), `max_frames` (`integer`; frame boundaries as `sylph_step`). Optional `joypad` (`"Right+A"`, `"-"` none, or a controller mask: B=bit0 … R=bit11) held from now on.
  - **`step`** / **`frames`:** `count` (`integer`, default `1`) instructions or frames, optional `joypad`. `run`/`step`/`frames` also accept `include_journal` (`boolean`, default `false`) and `journal_limit` (`integer`, default `200`, max `5000`).
  - **`set_cpu`:** `registers` (`object`) or top-level keys `a`, `x`, `y`, `sp`, `pc` (24-bit allowed, e.g. `"$80:8000"`), `pb`, `db`, `dp`, `p`, `e` (numbers or `"0x.."`/`"$.."` strings). Clears WAI/STP.
  - **`read`** / **`write`:** `address` (`"$7E:0200"` bus address, or an offset with `region="wram"`), `region` (`"bus"` default or `"wram"`), `length` (`integer`, default `16`, max `65536`), `format` (`"default"` or `"base64"` on `read`), `hex` (`"DE AD"`) or `value` (byte; little-endian word when `> 0xFF` or `width: 2`).
  - **`profile`** (alias **`histogram`**): requires at least one budget (`max_cycles`, `max_instructions`, or `frames`/`max_frames`). Watches `at_pc`, `at_opcode`, and/or `watch_wram` (if all omitted, profiles every executed PC). Optional `expr` (aliases `key_expr`, `dispatch_expr`) or `keys` (`{name: expr}`) groups hits via `ExprEvaluator` with registers `a,x,y,sp,pc,pc24,pb,db,dp,p,e,opcode,frame` (plus `addr,old,val` on WRAM writes). Optional `joypad`, `limit`/`top` (default `100`, max `5000`), `sample_pcs` (default `5`, max `16`). Returns `{handle, reason, instructions, cycles, frames_run, total_hits, unique_keys, entries: [{key, value?, count, pct, sample_pcs[], writer_pcs[]?, sample_pc?}], counts, frame, pc}`.
  - **`journal`:** `action` (`"get"` default, `"net"`, `"clear"`, `"enable"`, `"disable"`), `context` (`"all"`/`"main"`/`"nmi"`/`"irq"`; `get` defaults to all, `net` to main), `kinds` (subset of `wram_write`, `io_write`, `io_read`, `cart_write`, `dma`), `offset`/`limit` (default `0`/`200`, max `5000`), `exclude_stack` (`boolean`, default `true`: `net` ignores the bank-$00 stack scratch `[min_sp+1, entry_sp]` of the last run).
  - **`snapshot`** / **`restore`** / **`diff`:** `snapshot` id (e.g. `"s1"`) for `restore`/`diff`; `limit` for `diff` rows. Snapshots are exact at any instruction boundary, including mid-frame (full machine state plus the probe's interrupt-context tracker).
  - **`disasm`:** `address` (default current PC), `count` (default `16`, max `256`).
- **Returns:**
  - `open` / `list`: `{handle, from, frame, pc, instructions, journaling, journal_events, snapshots[], cpu, note}` (`list` → `{probes[], count, max}`).
  - `run` / `step` / `frames`: `{handle, reason, instructions, frames_run, pc, pc24, opcode, next, return, sp, entry_sp, min_sp, interrupts_entered, journal_events, elapsed_ms, frame, cpu, journal?}` where `reason` ∈ `pc | opcode | returned | stepped | frames | instructions | stopped | cancelled`, `pc` is the next (not yet executed) instruction and `return` is `RTI`/`RTS`/`RTL` when `reason == "returned"`. For a COP/BRK, `sp == entry_sp` after `RTI` means *continue*; `sp == entry_sp + 3` after `RTL` means a `PLA;PLA;RTL` *yield*.
  - `cpu` / `set_cpu`: `{handle, frame, instructions, cpu: {pc, pc24, a, x, y, sp, dp, db, pb, p, e, flags, m8, x8}}`.
  - `read`: `{handle, region, address, length, hex, values[]}`; `write`: `{handle, written, address, tainted_live: false}`.
  - `journal get`: `{handle, journaling, total, returned, overflowed, events: [{seq, kind, address, wram?, old?, value, pc, context, frame, detail?}]}`; `journal net`: `{handle, context, excluded_stack, count, overflowed, net: [{wram, index, old, new}]}`.
  - `snapshot`: `{handle, snapshot, frame, pc, snapshots[]}`; `restore`: `{restored, cpu, …}`; `diff`: `{handle, snapshot, wram_changed, wram: [{wram, index, before, after}], cpu, frames_elapsed, instructions_elapsed}`; `disasm`: `{handle, address, lines[]}`; `close` / `close_all`: `{closed, open?}`.
- **Examples:**
  - `{"tool": "sylph_probe", "args": {"op": "open", "from": "07_town", "journal": true}}`
  - `{"tool": "sylph_probe", "args": {"op": "run", "handle": "p1", "at_opcode": ["02"], "max_frames": 60}}`
  - `{"tool": "sylph_probe", "args": {"op": "run", "handle": "p1", "until": "step_over"}}`
  - `{"tool": "sylph_probe", "args": {"op": "journal", "handle": "p1", "action": "net"}}`
  - `{"tool": "sylph_probe", "args": {"op": "set_cpu", "handle": "p1", "pc": "$80:8000", "a": "0x1234"}}`
  - `{"tool": "sylph_probe", "args": {"op": "close", "handle": "p1"}}`
- **See also:** plugin `probe` capability / `ctx.openProbe()` in [12-plugins.md](12-plugins.md#37-instruction-level-probes-probe-capability) and the differential-verification workflow in [10-advanced-analysis.md](10-advanced-analysis.md).

---

### 4.4 State, Checkpoints, Sessions & Time-Travel

#### `sylph_state`
- **Alias:** `state`
- **Category:** `State & Sessions` | **Mode:** `any` (loading an untainted slot clears `tainted`; persistent saves write `kb/<slug>/states/<slot>.state` + `state_tree.toml`)
- **Summary:** Save, load, describe/annotate, list, rewind, scrub, export/import, or fork/switch sessions. Slots named `tmp:<name>` live in memory only (never written to KB).
- **Parameters:**
  - `op` (`string`, **required**, default `"save"`): `"save"`, `"load"`, `"list"` (alias `"list_slots"`), `"describe"` (alias `"annotate"`), `"rewind"`, `"scrub"`, `"export"`, `"import"`, `"save_sram"`, `"load_sram"`, `"fork_session"` (alias `"fork"`), `"switch_session"` (alias `"switch"`), `"list_sessions"`, `"delete"`.
  - `slot` (`string`, optional, default `"default"`): Slot key (or `"tmp:..."` / `"tmp:*"` on `delete`; file path fallback on `export`/`import`/`save_sram`/`load_sram`).
  - `path` (`string`, optional): File path alias for `export`/`import`/`save_sram`/`load_sram` (defaults to the configured `--sram` sidecar on `save_sram`/`load_sram`).
  - `parent_slot`, `title`, `description`, `tags` (`string`, optional): Checkpoint lineage metadata.
  - `frames_back` (`integer`, default `60`): Frames to rewind for `op="rewind"`.
  - `index` (`integer`, optional) / `delta` (`integer`, optional): Rolling history targets for `op="scrub"`.
  - `name` (`string`, optional): Session name for `fork_session` / `switch_session`, or slot name on `import`.
  - `allow_rom_mismatch` (`boolean`, default `false`): For `op="load"` / `op="import"`, allow differing cartridge mapping type or ROM size (e.g. loading a vanilla state onto an expanded ROM whose live code/pointers have not moved). Header magic, format version, and SRAM size are still enforced.
- **Returns:** `{saved_slot? | loaded_slot? | updated_slot? | slots? | sessions? | deleted?, ephemeral?, frame, tainted, state_hash, summary_stats?}`.
- **Example:** `{"tool": "sylph_state", "args": {"op": "save", "slot": "01_stage1_start", "title": "Stage 1 Start"}}`

#### `sylph_timetravel`
- **Alias:** `sylph_trajectory`
- **Category:** `State & Sessions` | **Mode:** `any`
- **Summary:** Return rolling frame-scrubber history count and spatial trajectory breadcrumbs across recent emulation frames.
- **Parameters:** *(none)*
- **Returns:** `{history_count, current_frame, trajectory[], ...}`.
- **Example:** `{"tool": "sylph_timetravel", "args": {}}`

---

### 4.5 Observation, Audio & Memory

#### `sylph_observe`
- **Alias:** `observe`
- **Category:** `Observation` | **Mode:** `any`
- **Summary:** Return structured snapshot of PPU state, OAM sprites (with causal WRAM links), KB scalar symbols, struct tables, decoded text, and recent events.
- **Parameters:**
  - `detail` (`string`, default `"compact"`): `"compact"` or `"full"` (adds CPU registers & CDL coverage).
- **Returns:** `{frame, mode, tainted, state_hash, ppu, symbols, sprites, tables, events, cpu?, coverage?}`.
- **Example:** `{"tool": "sylph_observe", "args": {"detail": "compact"}}`

#### `sylph_screenshot`
- **Alias:** `screenshot`
- **Category:** `Observation` | **Mode:** `any` (writes PNG file when `path` is provided)
- **Summary:** Render the live 256×224 composite PPU framebuffer to a PNG file on disk or base64 string (`op="frame"`, default), or export a labeled animation contact sheet (`op="strip"` / `"contact_sheet"` / `"oam_strip"`) using an embedded crisp 3×5 pixel font (steps on a private fork by default unless `commit=true`).
- **Parameters:**
  - `op` (`string`, default `"frame"`): `"frame"` or `"strip"` (`"contact_sheet"`, `"oam_strip"`).
  - `path` (`string`, optional): Write PNG to disk (omit to receive `png_base64`).
  - `scale` (`integer`, default `1`): Upscale factor `1..4`.
  - `grid` (`boolean`, default `false`): Draw 16×16 pixel grid overlay (`op="frame"`).
  - **`op="strip"` options:** `timeline` (`string`), `frames` (`integer`, default timeline length or `16`, max `600`), `every` (`integer`, default `1`), `unique` (`boolean`, default `true`), `oam_index` (`integer`) / `oam_indices` (`array<integer>`), `padding` (`integer`, default `4`), `bounds` (`{x, y, w, h}` or `[x, y, w, h]`), `sprite_only` (`boolean`, default `false`), `columns` (`integer`, default auto up to `8`), `label` (`boolean`, default `true`), `max_cells` (`integer`, default `64`, max `128`), `commit` (`boolean`, default `false`).
- **Returns:** `{frame, width, height, bytes, path? | png_base64?}` for `op="frame"`; `{op: "strip", frames, frames_stepped, frame_indices[], cell_w, cell_h, columns, rows, width, height, bounds, cell_bounds[], scale, unique, committed, bytes, path? | png_base64?}` for `op="strip"`.
- **Example:** `{"tool": "sylph_screenshot", "args": {"path": "/tmp/frame.png", "scale": 2, "grid": false}}`

#### `sylph_audio`
- **Alias:** `sylph_dsp`
- **Category:** `Observation` | **Mode:** `any`
- **Summary:** Inspect live Sony SPC700 co-processor PC, CPU<->APU `$2140..$2143` latches, master/echo DSP state, and all 8 hardware BRR ADPCM voices.
- **Parameters:** *(none)*
- **Returns:** `{spc_pc, apu_in_ports, apu_out_ports, master_vol_l, master_vol_r, echo_enabled, voices: [{voice, enabled, key_on, srcn, pitch_raw, freq_hz, note, adsr_state, env, vol_l, vol_r}]}`.
- **Example:** `{"tool": "sylph_audio", "args": {}}`

#### `sylph_cpu`
- **Alias:** `cpu`
- **Category:** `Observation` | **Mode:** `any`
- **Summary:** Return current 65C816 CPU register state (`pc`, `a`, `x`, `y`, `sp`, `dp`, `db`, `flags`, `emulation_mode`).
- **Parameters:** *(none)*
- **Returns:** `{pc, a, x, y, sp, dp, db, flags, ...}`.
- **Example:** `{"tool": "sylph_cpu", "args": {}}`

#### `sylph_read`
- **Alias:** `read`
- **Category:** `Memory & State` | **Mode:** `any` (side-effect free, never taints)
- **Summary:** Read up to 131,072 bytes (128 KiB — full WRAM in one call) from any SNES memory space (`wram`, `vram`, `cgram`, `oam`, `aram`, `sram`, `rom`), or perform scatter-gather multi-range reads in one round trip via `ranges`.
- **Parameters:**
  - `region` (`string`, default `"wram"`): Enum `["wram", "vram", "cgram", "oam", "aram", "sram", "rom"]`.
  - `address` (`string|int`, default `"0"`): Offset or SNES address (`"0x2000"`, `"0x7E2000"`, `"wram:002000"`, `"rom:C08000"`).
  - `length` (`integer`, default `16`): Byte count (`1..131072`).
  - `format` (`string`, default `"u8"`): `"u8"`, `"u16"`, `"u32"`, `"i8"`, `"i16"`, `"i32"` (little-endian numeric `values` array; `u32` unsigned), `"hex"`, or `"base64"`/`"b64"` (`encoding`, `data` string; supported across all regions including 544-byte raw `oam` and `sram`).
  - `ranges` (`array`, optional): Scatter-gather list of `{region?, address|offset, length?, format?, label?}` (up to 256 ranges, 1 MiB total; inherits top-level defaults).
- **Returns:** `{region, address, length, format, truncated?, values? | (encoding, data)?}` (or `{count, ranges[]}` when `ranges` is supplied).
- **Example:** `{"tool": "sylph_read", "args": {"region": "wram", "address": "0x7E2000", "length": 32, "format": "hex"}}`

#### `sylph_diff`
- **Alias:** `diff`
- **Category:** `Memory & State` | **Mode:** `any`
- **Summary:** Diff 128 KB WRAM between two saved slots (`slot_a` vs `slot_b`) to isolate changing counters, HP, timers, and coordinates with writer PCs.
- **Parameters:**
  - `slot_a` (`string`, **required**), `slot_b` (`string`, **required**).
  - `type` (`string`, default `"u8"`): `"u8"`, `"u16"`, `"i8"`, `"i16"`.
  - `expected_delta` (`integer`, optional): Filter where `val(slot_b) - val(slot_a) == expected_delta`.
- **Returns:** `{slot_a, slot_b, total_diffs, symbol_diffs[], candidates: [{address, value_a, value_b, delta, last_writer_pc}]}`.
- **Example:** `{"tool": "sylph_diff", "args": {"slot_a": "before_hit", "slot_b": "after_hit", "type": "u8", "expected_delta": -1}}`

---

### 4.6 Persistent Knowledge Base

#### `sylph_kb`
- **Alias:** `kb`
- **Category:** `Knowledge Base` | **Mode:** `any` (persists to `kb/<slug>/` on mutating ops)
- **Summary:** Query or update `state/memory.toml`, `state/enums.toml`, `code/routines.toml`, `world/rom_map.toml`, `experiments.jsonl`, and `ui/workbench.json`.
- **Parameters:**
  - `op` (`string`, default `"query"`): `"query"` (`"list"`, `"context"`), `"propose"`, `"annotate_symbol"` (`"add_memory"`, `"add_symbol"`, `"upsert_symbol"`), `"propose_routine"`, `"annotate_routine"` (`"add_routine"`, `"upsert_routine"`), `"confirm"`, `"status"`, `"evidence"`, `"rename"`, `"add_enum"` (`"put_enum"`, `"define_enum"`), `"get_ui"`, `"set_ui"`, `"map_rom"`, `"unmap_rom"`, `"list_rom_labels"`.
  - Symbol/routine fields: `address` (`addr`), `name`, `type` (default `"u8"`), `role`, `category`, `unit`, `description` (`summary`, `note`), `confidence` (default `1.0`), `confirm` (`boolean`), `count`, `stride`, `fields`, `signature`, `human_description`, `java_code`, `reads[]`, `writes[]`.
  - Enum/rename/evidence/UI fields: `values` (`map`), `old_name`, `new_name`, `target`, `kind`, `hypothesis`, `action`, `prediction`, `observed`, `result`, `manifest`.
- **Returns:** `{slug, title, symbols, enums, routines, tables, experiments_count}` on `query`; `{proposed?, proposed_routine?, address, status}` on symbol/routine ops; `{experiment_id, result}` on `evidence`; `{renamed}` on `rename`; `{enum, entries_count}` on `add_enum`; UI payload on `get_ui`/`set_ui`.
- **Example:** `{"tool": "sylph_kb", "args": {"op": "annotate_symbol", "address": "wram:000048", "name": "boss.hp", "type": "u8", "description": "Boss HP"}}`

---

### 4.7 PPU, Maps & Asset Provenance

#### `sylph_oam`
- **Alias:** `oam`
- **Category:** `PPU & Assets` | **Mode:** `any`
- **Summary:** Dump hardware OAM sprite table (`0..127`) with automatic WRAM shadow buffer detection and causal upstream WRAM variable/symbol attribution.
- **Parameters:**
  - `visible_only` (`boolean`, default `true`): Filter offscreen sprites (`Y >= 224`).
- **Returns:** `{visible_count, oam_shadow_wram, sprites: [{oam_index, x, y, tile, palette, priority, h_flip, v_flip, size, x_source_wram, y_source_wram, x_symbol?, y_symbol?}]}`.
- **Example:** `{"tool": "sylph_oam", "args": {"visible_only": true}}`

#### `sylph_map`
- **Alias:** `map`
- **Category:** `PPU & Assets` | **Mode:** `any`
- **Summary:** Render scroll-aware 2D ASCII collision or BG1/BG2 nametable map with live OAM entity overlays (`P` Player, `E` Enemy, `S` Sprite).
- **Parameters:**
  - `source` (`string`, default `"auto"`, alias `layer`): `"auto"`, `"bg1"`, `"bg2"`, `"wram"`.
  - `address` (`string`, optional): WRAM grid address when `source="wram"`.
  - `width` (`integer`, default `32`), `height` (`integer`, default `28`), `tile_size` (`integer`, default `8`), `stride` (`integer`, default `-1`), `solid_threshold` (`integer`, default `64`).
  - `overlay_sprites` (`boolean`, default `true`), `apply_scroll` (`boolean`, default `true`).
- **Returns:** `{ascii_map, source_used, width, height, legend, ...}`.
- **Example:** `{"tool": "sylph_map", "args": {"source": "bg1", "overlay_sprites": true}}`

#### `sylph_assets`
- **Alias:** `assets`
- **Category:** `PPU & Assets` | **Mode:** `any`
- **Summary:** Return cumulative DMA, upstream compressed `ROM -> WRAM -> VRAM` stream, direct CPU->VRAM/CGRAM stream, and `$2180` WRAM block-DMA provenance transfers.
- **Parameters:** *(none)*
- **Returns:** `{total_cataloged, ppu, transfers: [{kind, source, rom_file_offset?, upstream_rom_offset?, upstream_rom_end?, compressed?, dest, dest_word_or_idx, byte_count, caller_pc, first_frame, last_frame, transfer_count}]}`.
- **Example:** `{"tool": "sylph_assets", "args": {}}`

#### `sylph_inspect_point`
- **Alias:** `inspect_point`
- **Category:** `PPU & Assets` | **Mode:** `any`
- **Summary:** Pixel `(x, y)` Click-to-Inspect across covering OAM sprites, BG1/BG2 tile indices & VRAM addresses, WRAM collision cell, and writer routines.
- **Parameters:**
  - `x` (`integer`, **required**, `0..255`), `y` (`integer`, **required**, `0..223`).
- **Returns:** `{x, y, sprites_at_point[], bg_tiles, wram_cell?}`.
- **Example:** `{"tool": "sylph_inspect_point", "args": {"x": 128, "y": 112}}`

---

### 4.8 Code & Data Structure Analysis

#### `sylph_disasm`
- **Aliases:** `sylph_disassemble`, `disasm`
- **Category:** `Code Analysis` | **Mode:** `any` (non-tainting)
- **Summary:** CDL M/X-width-aware 65C816 disassembler with inline KB symbol and routine annotations.
- **Parameters:**
  - `address` (`string`, optional, alias `pc`): SNES ROM address or KB routine name (defaults to live CPU PC).
  - `count` (`integer`, default `16`, alias `lines`).
  - `m_8bit` (`boolean`, optional, alias `m`), `x_8bit` (`boolean`, optional, alias `x`).
- **Returns:** `{address, live_pc, width_source, m_8bit, x_8bit, routine?, lines: [{addr, bytes, text, comment?, cdl_executed}]}`. (`width_source` = `'cdl_recorded'`, `'cpu_live'`, `'explicit_override'`, or `'hardware_reset_emu_8bit'`.)
- **Example:** `{"tool": "sylph_disasm", "args": {"address": "$C0:8FEA", "count": 25}}`

#### `sylph_decompile`
- **Alias:** `sylph_decomp`
- **Category:** `Code Analysis` | **Mode:** `any`
- **Summary:** Structured 65C816 -> Pseudo-C lifter with control-flow recovery, idiom folding, and KB symbol substitution.
- **Parameters:**
  - `address` (`string`, **required**), `max_instructions` (`integer`, default `96`), `snap_to_entry` (`boolean`, default `true`).
- **Returns:** `{entry_address, routine?, pseudo_c, reads[], writes[], callees[]}`.
- **Example:** `{"tool": "sylph_decompile", "args": {"address": "$C0:8FEA", "max_instructions": 80}}`

#### `sylph_xrefs`
- **Alias:** `sylph_xref`
- **Category:** `Code Analysis` | **Mode:** `any`
- **Summary:** Bidirectional cross-references: all reader/writer PCs + routines for a WRAM symbol/address, or callers/callees/symbols for a ROM routine. Includes `trace` and `hint` if nothing was recorded under `trace="off"`.
- **Parameters:**
  - `symbol` (`string`, optional) or `address` (`string`, optional).
- **Returns:** `{target, readers[], writers[], callers?, callees?, trace?, hint?}`.
- **Example:** `{"tool": "sylph_xrefs", "args": {"symbol": "boss.hp"}}`

#### `sylph_functions`
- **Aliases:** `sylph_funcs`, `sylph_callgraph`
- **Category:** `Code Analysis` | **Mode:** `any`
- **Summary:** Dynamic `JSR`/`JSL` subroutine call-graph merged with KB `code/routines.toml`.
- **Parameters:**
  - `limit` (`integer`, default `40`), `since_frame` (`integer`, optional), `symbol` (`string`, optional).
- **Returns:** `{total_functions, functions: [{entry_pc, name?, role?, call_count, callers[], callees[], reads[], writes[]}]}`.
- **Example:** `{"tool": "sylph_functions", "args": {"limit": 25}}`

#### `sylph_structs`
- **Alias:** `sylph_arrays`
- **Category:** `Code Analysis` | **Mode:** `any`
- **Summary:** Automated indexed `$xxxx,X` / `$xxxx,Y` entity array & Struct-of-Arrays (SoA) detector.
- **Parameters:**
  - `min_elements` (`integer`, default `3`).
- **Returns:** `{arrays[], parallel_groups[]}`.
- **Example:** `{"tool": "sylph_structs", "args": {"min_elements": 3}}`

---

### 4.9 Asset & Engine Export

#### `sylph_extract`
- **Alias:** `sylph_export_assets`
- **Category:** `Export & Porting` | **Mode:** `any` (writes files to `output_dir`)
- **Summary:** Export `screen.png`, `sprite_layer.png`, `obj_tiles.png`, `bg1_tiles.png`, `bg2_tiles.png`, `palettes.json`, `oam_sprites.json`, `room_map.json`, `rom_transfers.json`, and cataloged `rom_chunks/*.bin` slices to disk.
- **Parameters:**
  - `output_dir` (`string`, optional, defaults to `<java.io.tmpdir>/sylph-extracted/<slug>`).
  - `palette` (`integer`, default `0`, `0..7` for `obj_tiles.png`).
- **Returns:** `{output_dir, files_count, rom_chunks_exported, total_bytes, files[]}`.
- **Example:** `{"tool": "sylph_extract", "args": {"output_dir": "/tmp/extracted", "palette": 0}}`

#### `sylph_export_java`
- **Alias:** `sylph_java_export`
- **Category:** `Export & Porting` | **Mode:** `any` (writes `<tmpdir>/sylph-extracted/<slug>/GeneratedGameEngine.java` and `kb/<slug>/code/GeneratedGameEngine.java`)
- **Summary:** Generate standalone readable Java game-engine skeleton combining KB WRAM symbols and annotated/translated routines.
- **Parameters:** *(none)*
- **Returns:** `{file_path, output_file, class_name, symbols_count, symbols_exported, functions_count, routines_exported, lines_of_code, bytes_written, java_source}`.
- **Example:** `{"tool": "sylph_export_java", "args": {}}`

---

### 4.10 Debugger & Examine Mode

#### `sylph_mode`
- **Alias:** `mode`
- **Category:** `Debugger & Examine` | **Mode:** `any`
- **Summary:** Switch between `"play"` (clean replay) and `"examine"` (debugger commands). Switching back to `"play"` while `tainted == true` fails until an untainted checkpoint is loaded.
- **Parameters:**
  - `mode` (`string`, **required**, default `"play"`): `"play"` or `"examine"`.
- **Returns:** `{mode, tainted}`.
- **Example:** `{"tool": "sylph_mode", "args": {"mode": "examine"}}`

#### `sylph_poke`
- **Aliases:** `sylph_freeze`, `sylph_mem` (writes; `sylph_mem` reads route to `sylph_read`)
- **Category:** `Debugger & Examine` | **Mode:** `any` (**marks session `tainted: true`** on `poke`/`write`/`freeze`; CGRAM/VRAM pokes do not pause live Play Mode)
- **Summary:** Write a one-shot value, bulk hex/word array, or freeze/unfreeze a KB symbol or WRAM/CGRAM/VRAM address across frames, or trigger an APU SFX ID.
- **Parameters:**
  - `op` (`string`, default `"poke"`): `"poke"`, `"write"`, `"freeze"`, `"unfreeze"`, `"unfreeze_all"`, `"trigger_sfx"`.
  - `space` (`string`, default `"wram"`, alias `region`): `"wram"`, `"cgram"` (256×15-bit BGR555 / 512 B), or `"vram"` (32K words / 64 KB).
  - `symbol` (`string`, optional) or `address` (`string|int`, optional) or `index` (`integer`, optional color/word index for CGRAM/VRAM).
  - `value` (`integer`, optional), `values` (`array`, optional), `hex` (`string`, optional raw little-endian hex bytes for bulk CGRAM/VRAM writes), `base64` (`string`, optional), `type` (`"u8"` default, `"u16"`, `"i8"`, `"i16"`), `format` (`"u8"`, `"u16"`, `"bytes"`), `sfx_id` (`integer`, default `2`).
- **Returns:** `{symbol, wram_offset, value, frozen, frozen_count}` for WRAM, or `{space, address, bytes_written, words_written, tainted, state_hash}` for CGRAM/VRAM.
- **Examples:**
  - `{"tool": "sylph_poke", "args": {"space": "cgram", "index": 0, "value": 31}}`
  - `{"tool": "sylph_mem", "args": {"op": "write", "space": "cgram", "address": "0x00", "hex": "1f00e003007c"}}`
  - `{"tool": "sylph_poke", "args": {"op": "freeze", "address": "wram:00008B", "value": 3}}`

#### `sylph_reload_rom`
- **Category:** `State & Time Travel` | **Mode:** `any`
- **Summary:** Hot-swap or reload the loaded SNES ROM in place without restarting the Sylph server, with 3 explicit transition modes: `keep_state` (default), `load_state` (loads a named checkpoint slot onto the swapped ROM), or `cold_boot` (clean reset from frame 0). Transactional: incompatible state/SRAM swaps fail without mutating the live emulator.
- **Parameters:**
  - `path` (`string`, optional): Path to the `.sfc`/`.smc` ROM file to load. Omit or pass `""` to reload the currently loaded ROM file from disk.
  - `patch` (`string`, optional): Path to a `.bps`, `.ips`, or `.ips32` patch applied in memory over the base ROM without modifying the file on disk.
  - `patch_base64` (`string`, optional): Base64-encoded BPS/IPS/IPS32 patch applied in memory over the base ROM.
  - `patch_name` (`string`, optional): Display filename label when using `patch_base64`.
  - `mode` (`string`, default `"keep_state"`): `"keep_state"` (preserve live state), `"load_state"` (restore named checkpoint `slot` onto swapped ROM), or `"cold_boot"` (clean reset from frame 0).
  - `slot` (`string`, optional): Named checkpoint slot required when `mode="load_state"` (see `sylph_state(op="list")`).
  - `keep_state` (`boolean`, default `true`): Legacy backward-compatible shortcut used when `mode` is omitted (`true` → `"keep_state"`, `false` → `"cold_boot"`).
  - `allow_rom_mismatch` (`boolean`, default `true`): Allow restoring state when ROM size, mapper, or header changed (SRAM size compatibility is always strictly enforced).
- **Returns:** `{reloaded_path, rom_name, mode, loaded_slot?, frame, state_hash, bytes, physical_rom_bytes, keep_state, allow_rom_mismatch, patched?, patch_format?, patch_name?, unsupported_coprocessor?, coprocessor_warning?}`.
- **Examples:**
  - `{"tool": "sylph_reload_rom", "args": {"mode": "keep_state"}}`
  - `{"tool": "sylph_reload_rom", "args": {"path": "/path/to/modded.sfc", "mode": "load_state", "slot": "stage1_start"}}`
  - `{"tool": "sylph_reload_rom", "args": {"path": "/path/to/modded.sfc", "mode": "cold_boot"}}`

#### `sylph_cmd`
- **Alias:** `cmd`
- **Category:** `Debugger & Examine` | **Mode:** **`examine` required** (`write` marks session `tainted: true`)
- **Summary:** Execute Examine-mode debugger text commands.
- **Parameters:**
  - `command` (`string`, **required**):
    - `disasm [addr] [count]`
    - `watch <r|w|x> <addr>` | `watch del <id>` | `watch clear`
    - `logpoint <addr>` | `logpoint clear`
    - `search new <u8|u16|i8|i16>` | `search <eq|ne|lt|gt|inc|dec|changed|unchanged> [val]` | `search top [N]`
    - `find rom rel:"<ascii>"`
    - `write <u8|u16> <addr> <val>`
    - `coverage`
- **Returns:** Operation-specific payload (`watch_id`, `logpoint_id`, `candidates_remaining`, `top`, `matches`, `written`, `tainted`, `coverage`).
- **Example:** `{"tool": "sylph_cmd", "args": {"command": "watch w 0x7E0048"}}`

---

### 4.11 Plugins

#### `sylph_plugin`
- **Aliases:** `sylph_plugins`, `plugin`
- **Category:** `Plugins` | **Mode:** `any`
- **Summary:** Scaffold, build in-process (`javac` against `sylph-plugin-api.jar`), load, hot-reload, unload, inspect logs, or render web panels for Java plugins (`plugins/` or `kb/<slug>/plugins/`).
- **Parameters:**
  - `op` (`string`, default `"list"`): Enum `["list", "load", "reload", "unload", "logs", "panels", "render", "new", "build"]`.
  - `id` (`string`, for `reload`/`unload`/`new`, matches `[a-z0-9]{1,24}`).
  - `path` (`string`, jar path or `"all"` for `load`).
  - `dir` (`string`, plugin source dir for `build`).
  - `panel` (`string`, `<plugin>.<panel>` key for `render`).
  - `since` (`integer`, default `0`), `limit` (`integer`, default `100` via tool / `500` via `/api/plugins/logs`), `plugin` (`string`, optional filter on `logs`).
  - `global` (`boolean`, default `false`, scaffold under `plugins/` instead of `kb/<slug>/plugins/`).
  - `load` (`boolean`, default `true`, hot-load after `build`).
- **Returns:** `{plugins[], available[], search_dirs[], panels?}` on `list`; `{loaded[], errors?}` on `load`/`build`; `{last_seq, lines[]}` on `logs`.
- **Reserved arguments on all `plugin_<id>_<tool>` calls:**
  - `_timeout_s` (`number`): cooperative cancellation timeout in seconds.
  - `_log` (`boolean|integer`): defaults to returning last 40 `ctx.log` lines in `plugin_log`; set `false` to omit or `N` to customize count.
- **Example:** `{"tool": "sylph_plugin", "args": {"op": "build", "dir": "myplugin"}}`

---

### 4.12 Multi-Region & Lockstep

#### `sylph_lockstep`
- **Aliases:** `lockstep`, `sylph_regions`
- **Category:** `Multi-Region & Lockstep` | **Mode:** `any` (non-tainting)
- **Summary:** Coordinate multiple concurrent ROM regions loaded via `--region` / `--region-rom` (plus optional `--region-kb` / `--region-patch`): inspect regions, configure lockstep membership and offsets, step members deterministically under ascending region-ID lock ordering (deadlock-free), manage atomic paired checkpoints, and compare screens, WRAM, ROM, or symbols across regions. Never taints live sessions (unless `load_pair` loads a checkpoint that was saved while tainted).
- **Parameters:**
  - `op` (`string`, default `"status"`): Enum `["status", "get", "regions", "configure", "step", "save_pair", "load_pair", "list_pairs", "delete_pair", "diff"]`.
  - `enabled` (`boolean`, for `configure`): Enable or disable lockstep (requires `>= 2` distinct existing region IDs when `true`).
  - `members` (`array`, optional): Ordered list of region IDs for `configure`, `step`, `*_pair`, or `diff` (`mode="symbols"`). Defaults to configured lockstep members.
  - `offsets` (`object`, optional): Map of `<region_id>` -> integer frame offset relative to a shared baseline (`frame - offset` aligned when `sync_offsets=true`).
  - `broadcast_input` (`boolean`, default `true`, for `configure`): Mirror Play Mode `POST /api/play/input` across all lockstep members when `enabled=true`.
  - `frames` (`integer`, for `step`): Frame count (`>= 0`). Defaults to `1` when `timeline`, `per_region_timeline`, and `sync_offsets=true` are all omitted.
  - `timeline` (`string`, optional, for `step`): Shared controller timeline executed by every targeted member.
  - `per_region_timeline` (`object`, optional, for `step`): Map of `<region_id>` -> timeline overriding `timeline` for that member.
  - `sync_offsets` (`boolean`, default `false`, for `step`): Advance lagging members with idle frames so `frame - offset` matches before stepping.
  - `repeat` (`integer`, default `1`, for `step`): Timeline repetition count (`1..2000`).
  - `until` (`string`, optional, for `step`): Stop condition expression evaluated per member.
  - `slot` (`string`, for `save_pair`/`load_pair`/`delete_pair`): Checkpoint slot name (persistent or ephemeral `tmp:<name>`; `delete_pair` also accepts `tmp:*` and removes persistent slots cleanly).
  - `title`, `description`, `tags`, `parent_slot` (`string`, optional, for `save_pair`): Metadata stored in each member's own state tree.
  - `allow_rom_mismatch` (`boolean`, default `false`, for `load_pair`): Opt-in override when loading a state from a different ROM size/mapper (SRAM size is still enforced).
  - `mode` (`string`, default `"screen"`, for `diff`): Enum `["screen", "wram", "rom", "symbols"]`.
  - `region_a`, `region_b` (`string`, optional, for `diff`): Compared region IDs (default to the first two configured lockstep members).
  - `offset_a`, `offset_b` (`string|integer`, optional, for `diff` `wram`/`rom`): Start byte offsets (accepts integers, hex, `wram:...`, or `rom:...`; `offset_a` defaults to `0`, `offset_b` defaults to `offset_a`).
  - `length` (`integer`, optional, for `diff` `wram`/`rom`): Byte length to compare (`1..131072`).
  - `max_diffs` (`integer`, default `256`, for `diff` `wram`/`rom`): Maximum diff entries returned (`0..4096`).
  - `symbol_map` (`array`, optional, for `diff` `symbols`): `[{name, addresses: {<region>: "wram:..."}, type?: "u8"|"i8"|"u16"|"i16"|"u32"|"i32"}]`. When omitted, compares matching scalar KB symbol names present in every targeted member.
- **Returns:**
  - `status` / `get` / `configure`: `{ok, enabled, members, offsets, broadcast_input, primary_region, states: {<id>: {frame, pc, state_hash, screen_hash, tainted, play_running}}, regions}`.
  - `regions`: `{ok, primary_region, count, regions}`.
  - `step`: `{ok, members, frames_requested, results: {<id>: {frame, frames_run, align_frames_run?, pc, state_hash, screen_hash, symbols, perf}}, screen_identical, divergences}`.
  - `save_pair`: `{ok, slot, members, saved: {<id>: {frame, state_hash, tainted, ephemeral?}}}`.
  - `load_pair` (atomic: validates every member has `slot` and rolls back on any mid-load failure): `{ok, slot, members, loaded: {<id>: {frame, pc, state_hash, screen_hash, tainted}}}`.
  - `list_pairs`: `{ok, members, count, pairs, partial_pairs}`.
  - `delete_pair`: `{ok, slot, members, deleted: {<id>: bool|int}, deleted_count}`.
  - `diff` (`screen`): `{ok, mode, region_a, region_b, identical, mismatch_pixels, total_pixels, mismatch_pct, bbox, screen_hash_a, screen_hash_b, frame_a, frame_b}`.
  - `diff` (`wram` / `rom`): `{ok, mode, region_a, region_b, offset_a, offset_b, length, diff_count, truncated, diffs: [{offset_a, offset_b, a, b}]}` (`offset_a`/`offset_b` are numeric byte offsets; `a`/`b` are unsigned bytes `0..255`).
  - `diff` (`symbols`): `{ok, mode, members, region_a?, region_b?, diffs: [{name, type, addresses, values}], matched_count, diff_count}`.
- **Examples:**
  - `{"tool": "sylph_lockstep", "args": {"op": "configure", "enabled": true, "members": ["us", "jp"]}}`
  - `{"tool": "sylph_lockstep", "args": {"op": "step", "timeline": "Start^1, -*10"}}`
  - `{"tool": "sylph_lockstep", "args": {"op": "save_pair", "slot": "01_title"}}`
  - `{"tool": "sylph_lockstep", "args": {"op": "load_pair", "slot": "01_title"}}`
  - `{"tool": "sylph_lockstep", "args": {"op": "diff", "mode": "screen", "region_a": "us", "region_b": "jp"}}`
