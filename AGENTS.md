# AGENTS.md — Sylph Autonomous Agent Playbook

**You do NOT need to read any Java or JavaScript source code in `sylph-*` to operate Sylph.**
Everything you need is documented here, in [docs/11-tool-reference.md](docs/11-tool-reference.md), [docs/12-plugins.md](docs/12-plugins.md), [docs/13-simulation-and-expressions.md](docs/13-simulation-and-expressions.md), [docs/14-http-and-mcp-api.md](docs/14-http-and-mcp-api.md), [docs/15-mod-testing-harness.md](docs/15-mod-testing-harness.md), and live inside Sylph itself via:
- **Tool call:** `{"tool": "sylph_help", "args": {}}` (or `{"tool": "sylph_help", "args": {"tool": "sylph_rom_map"}}` / `{"topic": "quickstart"}`)
- **HTTP GET:** `GET http://127.0.0.1:<port>/api/help` (`?tool=<name>` or `?topic=<topic>`)
- **CLI:** `./sylph help` (`./sylph help sylph_rom_map`, `./sylph help quickstart`)
- **MCP `tools/list`:** Exposes complete JSON Schema `inputSchema` (`properties`, `enum` op lists, `default` values, `required` fields, and `Returns:` summaries) for all **36 built-in Sylph tools** plus every loaded plugin tool (`plugin_<id>_<tool>`).

---

## 1. Connecting to Sylph (3 Transports, Identical Tool Set)

Every transport dispatches the exact same tools (36 built-in + loaded plugin tools) and JSON arguments:

### A. Live HTTP Workbench + Agent RPC (Recommended when a human is watching)
```bash
# Start server (loopback 127.0.0.1 by default; pass --host 0.0.0.0 --password <pw> --public-origin https://... behind a reverse proxy).
./sylph serve /path/to/game.sfc --web-port 9999 --web-fps 15 --prescan [--host 127.0.0.1] [--password <pw>] [--public-origin https://...] [--patch mod.bps] [--region <id>] [--region-rom <id>=<path>] [--region-kb <id>=<dir>] [--region-patch <id>=<path>] [--sram save.srm | --persist-sram] [--render auto|always] [--trace full|off] [--no-plugins]
```
Call any tool via `POST http://127.0.0.1:9999/api/tool` with `{"tool": "<name>", "args": {...}}`.
If `--password` is set, authenticate via `/api/login`, `Authorization: Bearer <pw|token>`, `X-Sylph-Password: <pw>`, or cookie `sylph_auth` (query-string `?password=` is not accepted; non-loopback `--host` and `--public-origin` require `--password`).
Response envelope: `{"id"?: ..., "ok": true, "tool": "<name>", "result": {...}}` (or `{"id"?: ..., "ok": false, "error": "..."}`; optional request `"id"` is echoed verbatim).

**Copy-Paste Python Helper (Zero Dependencies):**
```python
import json, urllib.request

SYLPH_URL = "http://127.0.0.1:9999/api/tool"

def call(tool: str, **args) -> dict:
    req = urllib.request.Request(
        SYLPH_URL,
        data=json.dumps({"tool": tool, "args": args}).encode(),
        headers={"Content-Type": "application/json"},
    )
    resp = json.loads(urllib.request.urlopen(req, timeout=60).read())
    if not resp.get("ok"):
        raise RuntimeError(f"{tool} failed: {resp.get('error')}")
    return resp["result"]
```

### B. Stdio MCP Server (`./sylph mcp`)
```bash
./sylph mcp /path/to/game.sfc --prescan [--web --web-port 9999]
```
Standard JSON-RPC 2.0 MCP server (`initialize`, `tools/list`, `tools/call`). Every tool includes full parameter schemas and return-key descriptions.

### C. Interactive JSON-Lines CLI (`./sylph cli`)
```bash
./sylph cli /path/to/game.sfc --prescan
# Send one JSON line per turn on stdin:
{"id": 1, "tool": "sylph_step", "args": {"timeline": "-*120, Start^1, -*60"}}
```

---

## 2. The 5-Step Workflow for Beating & 100% Mapping Any SNES ROM

1. **Frame-0 Static Pre-Scan (`sylph_prescan`)**
   - Before stepping Frame 1, run `call("sylph_prescan", apply=True)` (or launch with `--prescan`).
   - In `<250 ms`, Sylph walks 65C816 `JSR`/`JSL` call-graphs from hardware interrupt vectors, fingerprints DMA/VRAM/CGRAM/APU routines into `code/routines.toml`, scans 8 SNES compression formats (`LC_LZ2`, `LC_LZ5`, `HAL_LZ`, `0x10 LZ77`, `0x30 RLE`, `Square LZSS`, `Konami LZKN1`, `LZ4`) plus `LV`/`SP`/`PA` stage packs, `SNESMOD`/`SPC700`/`BRR` audio banks, split 24-bit pointer tables (`lo[N]/hi[N]/bank[N]`), planar 4bpp tilesets, and BGR555 palettes.

2. **Boot & Save Clean Named Checkpoints (`sylph_step`, `sylph_screenshot`, `sylph_state`)**
   - Advance past boot/title logos (`call("sylph_step", timeline="-*180, Start^1, -*60")`), verify visually (`call("sylph_screenshot", path="/tmp/title.png")`), and save untainted checkpoints at the start of every stage/phase:
     ```python
     call("sylph_state", op="save", slot="01_stage1_start", title="Stage 1 Start")
     ```
   - All slots persist automatically to `kb/<slug>/states/<slot>.state` + `state_tree.toml`.

3. **Discover WRAM Variables & Entity Tables (`sylph_oam`, `sylph_diff`, `sylph_structs`, `sylph_kb`)**
   - Call `call("sylph_oam")` first: Sylph automatically traces hardware OAM sprite X/Y coordinates back through the OAM DMA shadow buffer to the exact upstream gameplay WRAM variables (`x_source_wram`, `y_source_wram`)!
   - Use `call("sylph_diff", slot_a="before_hit", slot_b="after_hit", expected_delta=-1)` to isolate HP/ammo/timers, and `call("sylph_structs")` to auto-detect indexed `$xxxx,X` entity arrays.
   - Register symbols immediately (`annotate_symbol` / `add_memory` auto-confirms them so they appear in every subsequent `sylph_step` and `sylph_sim` response!):
     ```python
     call("sylph_kb", op="annotate_symbol", address="wram:000048", name="boss.hp", type="u8", description="Final Boss HP")
     ```

4. **Play Fast via Conditional Stepping & Lookahead Branching (`sylph_step`, `sylph_sim`, `sylph_plan`)**
   - **Never poll 5 frames at a time in a loop.** Use `until` on `sylph_step` with bare KB symbol names:
     ```python
     call("sylph_step", timeline="Right*240", until="hero.x >= 160 || hero.hp < 3")
     ```
     Sylph halts on the **exact frame** the condition fires (`until_matched: true`, `frames_run`).
   - **Test 10–20 timings in one call with `sylph_sim`:**
     ```python
     res = call("sylph_sim", candidates=[f"-*{w}, Right*48" for w in range(0, 80, 8)])
     ```
     Every branch runs from the exact current state without mutating the live session and returns:
     - `symbols` (end-of-branch values),
     - `symbol_min` / `symbol_max` (catches mid-branch HP dips even if healed or reset!),
     - `first_damage_frame` (omitted if damageless, or exact frame HP dropped),
     - `events` (`hp_drop`, `dma_burst`, `fade_in`, `fade_out`, `mode_change`).
     Pass `commit_index=winner` (or `until="boss.hp < 7", auto_commit=True`) to commit the winning branch.
   - **Search hundreds of branches server-side with `sylph_sim` v2.** Branches run on parallel headless workers: 32 workers measured ~15k fps aggregate on a commercial RPG workload, ~23x sequential.
     Let Sylph pick the winner. Do not ship every branch back and decide in Python.
     ```python
     res = call("sylph_sim",
                generate={"template": "-*{w}, A*2", "vars": {"w": "0..63"}},   # 64 candidates
                until="sys.battle_mode == 2", max_frames=900, then="-*30",     # stop at the event, let it settle
                probes={"e1": "ram8(0x7E1E81)"},                               # end-of-branch reads
                accept="e1 in {12, 15}", score="-frames_run",                  # server-side selection
                commit="best", commit_mode="load", lean=True)                  # exact end state, hash-verified
     ```
     - `abort_if` rejects a branch early.
     - `stop_on_first_accept` stops once the earliest acceptable branch is found.
     - `keep_handles` with `from_handle` does tree search.
     - `from_slot` branches from a checkpoint.
     - `commit_verified: true` proves the live state equals the simulated branch.
   - **Spatial navigation:** Use `call("sylph_plan", target_x=160, target_y=112, avoid="hero.hp < 3", commit=True)` for in-engine beam-search pathfinding.

5. **Fast-Map & Close Unmapped Gaps to ~100% (`sylph_rom_map`, `sylph_disasm`, `sylph_decompile`, `sylph_extract`)**
   - **Minimal boot -> provenance -> reverse pointer tables:** Boot past logos/title to harvest live DMA/VRAM/CGRAM/APU/WRAM-DMA provenance (`sylph_assets`), then run `call("sylph_rom_map", op="find_pointer_tables")` (auto-seeded from live provenance, or with explicit `targets`) to surface master pointer tables (`abs24`, `bank16`, `split24`, `offset24`). Pass `apply=True` to annotate discovered tables without overwriting manual labels.
   - **Disassemble loaders & validate entry bounds:** Use `sylph_xrefs`, `sylph_disasm`, and `sylph_decompile` on the loader/decompressor referencing each table, validate every entry's exact byte bounds (decompression stream end, BRR end-bit framing, OAM piece counts), annotate routines via `sylph_kb(op="annotate_routine", ...)`, and batch-label verified spans via `sylph_rom_map(op="annotate", regions=[...])`.
   - **Gap-subtraction loop:** Inspect `unexplored_regions` in `call("sylph_rom_map", op="get")` (largest gaps first), feed unmapped starts into `find_pointer_tables(targets=[...])` until active coverage approaches 100%, and persist everything with `call("sylph_rom_map", op="save")` (`world/rom_map.toml`, `world/cdl.bin`, `world/asset_catalog.json`).

---

## 3. Critical Rules & Conventions (Avoid Common Pitfalls)

1. **ROM Ranges Are INCLUSIVE on Both Ends (`start_offset` .. `end_offset`, `snes_span`):**
   - A 32-byte palette starting at `0x011584` has `start_offset="0x011584", end_offset="0x0115A3"` (or `start_offset="0x011584", size=32`).
   - `snes_span="C1:0000..C1:1583"` is also inclusive (`5,508` bytes).
   - User-authored manual annotations (`op="annotate"`) have **top priority** and are **never overwritten** by `op="save"`, `prescan`, or `scan_containers`.

2. **Play Mode vs. Examine Mode & Taint:**
   - Sessions start in `"play"` mode (`tainted: false`), guaranteeing every checkpoint is reachable via pure controller inputs.
   - Side-effect-free inspection tools (`sylph_read`, `sylph_disasm`, `sylph_decompile`, `sylph_xrefs`, `sylph_functions`, `sylph_structs`, `sylph_oam`, `sylph_map`, `sylph_assets`, `sylph_rom_map`, `sylph_prescan`, `sylph_sim`, `sylph_probe`) work in **`play` mode** and **never taint** the session!
   - Memory writes (`sylph_poke` or `sylph_cmd("write ...")`) mark `tainted: true`. Loading an untainted checkpoint (`sylph_state(op="load", slot="...")`) clears taint immediately.

3. **Address Formats Accepted Everywhere:**
   - **WRAM (`$7E:0000..$7F:FFFF`, 128 KB):** `"wram:000048"`, `"wram:012000"`, `"0x7E0048"`, `"$7E:0048"`, or offset `"0x2000"` in `sylph_read(region="wram")`. Low RAM `$00:0000..$00:1FFF` mirrors `wram:000000..wram:001fff`.
   - **ROM Code (`sylph_kb`, `sylph_disasm`, `sylph_decompile`, `sylph_xrefs`):** `"rom:C08FEA"`, `"$C0:8FEA"`, `"00:8000"`, or a KB routine name (`"boss_hit_check"`).

4. **Controller Timeline Grammar (`timeline`):**
   - Buttons: `A`, `B`, `X`, `Y`, `L`, `R`, `Start`, `Select`, `Up`, `Down`, `Left`, `Right`, `-` (idle / wait; aliases `.`, `_`, `none`, `wait`, `w`, `noop`).
   - Hold: `Right*24`, `Right+B*16`, `-*30` (wait 30 frames).
   - Press N frames (`^`): `Start^1`, `A^1` (1 frame pressed by default; insert `-*1` between consecutive presses of the same button so the game detects a release edge!).
   - Repeats & 2P: `(B*5, -*35)*20` (up to 2000 repeats), `P1:Right*10 | P2:Left*10`.
   - Sequence: comma-separated, e.g. `"-*16, Left*40, Down*24, A^1"`.

5. **Expression Grammar (`until`, `goal`, `avoid`, `abort_if`, `accept`, `score`, probes):**
   - Bare KB symbols (confirmed *or* hypothesis, including dot names!): `boss.hp == 0`, `hero.x >= 32 && hero.hp == 2`, `state == 'playing'` (supports KB enums).
   - Raw WRAM (zero KB setup needed): `ram8(0x7E0048) == 0`, `ram16(0x7E0010) >= 256`, `sram16(0x7E0012) < 0`.
   - Any bus address (ROM, SRAM, WRAM): `bus8(0xC0FFEE)`, `bus16(..)`, `bus24(..)`.
   - Change & hardware events: `changed(0x7E0082)`, `changed('level')`, `event == 'fade_in'`, `event == 'dma_burst'`, `event == 'watch_hit'`.
   - Operators: `==`, `!=`, `<`, `<=`, `>`, `>=`, `&&`/`and`, `||`/`or`, `!`/`not`, parentheses `(...)`, `+ - * / %`, `& | ^ ~ << >>`, ternary `c ? a : b`.
   - Sets and ranges: `enemy.id in {12, 15, 20..24}`, `hero.x in 100..140`, `map not in [3, 4]`.
   - Helpers and variables: `min`, `max`, `abs`, `bit(v, n)`, `lo`, `hi`, `frames`, `frames_run`, and (in `sylph_sim`) probe names, `matched`, `aborted`.
   - **Typos are errors now:** unknown symbols and syntax errors (for example `hp = 0`) fail the call. They no longer silently evaluate to false and run to `max_frames`.

---

## 4. Fast Forward, Plugins & Physical ROM (read this once)

- **Turbo is on by default.** `render=auto` composes PPU pixels only for frames somebody sees: web-viewer samples, and the final frame of every `sylph_step`, `sylph_run_until` and plan commit.
  - When an `until` stops early, the final frame is regenerated **exactly** by deterministic one-frame replay. Screenshots, saved states and the viewer are unchanged.
  - Measured on a commercial RPG workload: about 2x faster live steps, plus a 3x faster SaveState.
  - `call("sylph_perf", op="set", trace="off")` gives "max turbo" (about 3x; it detaches CDL/provenance while stepping). `op="bench"` compares the configurations; `op="get"` shows the counters.
  - Every step result has `perf: {emu_fps, rendered, skipped}`.
- **Stop a long call** with `POST /api/cancel`, or the ⏹ Stop button in the console. It does not take the session lock.
- **Tool calls are serialized.** Do not stack calls behind a long one:
  - `GET /api/status` is lock-free and shows `busy`, `running_tool`, `elapsed_ms`, `queued`, and `rom_name`.
  - Add `"wait": false` to a `POST /api/tool` body to fail fast with `busy: true` instead of queueing.
  - Add `"timeout_ms": N` so the call cancels itself if it runs too long, for example when your client times out.
- **Scratch checkpoints:** save to `tmp:<name>` slots (`sylph_state op=save slot=tmp:retry`). They live in memory only, are never written to the KB, and are cleared with `op=delete slot=tmp:*`. Keep persistent slots for real milestones.
- **Plugin logs come back with the result.** Plugin tool results include `plugin_log`, the `ctx.log` lines of that call. Errors carry a log tail.
- **Plugins:** Java jars in `sylph/plugins/` or `kb/<slug>/plugins/` add game-specific tools (`plugin_<id>_<tool>`, callable like any tool) and web-console panels (HUD, stats, items, maps).
  - Write the source, then call `call("sylph_plugin", op="build", dir="<id>")`: it compiles in-process and hot-loads the jar.
  - Plugins call any Sylph tool **in-process** through `ctx.call(...)`, with no HTTP round trip. Memory writes require the `write` capability and still taint the session.
  - Plugins with the `probe` capability get `ctx.openProbe()` / `ctx.openProbe("<slot>")`: an instruction-level `ProbeSession` on a private fork (see below).
  - Guide: [docs/12-plugins.md](docs/12-plugins.md).
- **Instruction-level probes (`sylph_probe`):** for verifying a re-implementation (script VM, AI, physics) against the real ROM code.
  - `op="open"` forks the live state (or `from="<slot>"`) into a handle. Nothing done through a handle touches or taints the live session.
  - `op="run"` stops *before* `at_pc` / `at_opcode` (e.g. `["02"]` = every COP), or runs `until="step_over"` / `"step_out"`. Step-over follows `RTI`/`RTS`/`RTL` and `PLA;PLA;RTL` coroutine yields (`sp == entry_sp + 3`).
  - Open with `journal=true`, then `op="journal", action="net"` gives the net WRAM effect of the last window (main context, stack scratch excluded). `action="get"` lists every write/I/O access with writer PC and `main`/`nmi`/`irq` context.
  - `snapshot` / `restore` / `diff` are exact mid-frame. Close handles when done (max 8). Recipe: [docs/10-advanced-analysis.md](docs/10-advanced-analysis.md).
- **Lean web console:** the console opens in a lean *Game view* with **Composite** screen mode, **OAM bounding boxes OFF**, **Motion trail OFF**, the plugin HUD strip, and the panels you pick from **🧩 Panels** (opt-in query params: `?view=workbench`, `?mode=sprite_only|tilted_3d`, `?overlay=1`, `?trail=1`, `?panels=k1,k2`).
  - Hidden panels are never rendered.
  - **🔬 Workbench** restores every research and analysis tool.
- **Multi-region & lockstep (`sylph_lockstep`):** Load concurrent regional ROMs or revisions in one process with `--region <id>` (default `main`) plus repeatable `--region-rom <id>=<path>` (and optional `--region-kb <id>=<dir>`, `--region-patch <id>=<path>`). Each region runs in its own isolated `AgentSession`, `Snes`, CDL, `ViewerTap`, and non-colliding KB directory. Target individual regions via `?region=<id>` on HTTP endpoints, top-level `"region"` on `POST /api/tool` / JSON-Lines CLI, or `params.region` (or `arguments.region` for non-memory tools) on MCP `tools/call`. Use `GET /api/regions`, `GET/POST /api/lockstep`, and `sylph_lockstep` (`status`, `regions`, `configure`, `step`, `save_pair`, `load_pair`, `list_pairs`, `delete_pair`, `diff`) for synchronized execution, atomic paired checkpoints, and `screen`/`wram`/`rom`/`symbols` comparison without tainting sessions.
- **Physical ROM sizing:** CDL, `sylph_rom_map` coverage and prescans cover only the **physical dump**. Power-of-two mirror ("shadow") banks fold onto the bytes they duplicate; for example, 12 Mbit HiROM `$D8-$DF` folds to `$D0-$D7`.
  - Old `cdl.bin` files and phantom `rom_map.toml` regions are migrated automatically.
  - Save states are unaffected, because the bus image stays power-of-two.

## 5. Complete Tool Quick Directory

| Category | Tool | One-Line Purpose |
| :--- | :--- | :--- |
| **Docs** | `sylph_help` | Live tool schemas, op enums, return keys & workflow guides (`tool` or `topic`) |
| **ROM Discovery** | `sylph_prescan` | Frame-0 static call-graph, 8 SNES compression codecs, GIF/magic, BRR/SNESMOD, ptr tables & 4bpp scan |
| **ROM Discovery** | `sylph_rom_map` | `get`, `prescan`, `scan_containers`, `find_pointer_tables`, `annotate`/`label`, `remove`/`unmap`, `list_manual`, `save` |
| **ROM Discovery** | `sylph_text` | Scan, configure (`text/script_schema.json`), decode, dump & search DTE/dictionary RPG scripts |
| **Execution** | `sylph_step` | Advance `frames` or `timeline` (with `repeat` & `(group)*N`), `until` early-stop, `symbol_min`/`max`, optional per-frame `sample_every`/`probes`/`ranges` |
| **Execution** | `sylph_sim` | Dry-run branch search. v2: parallel workers, `generate`, `probes`, `then`, `abort_if`, `accept`/`score`, commit `best` by verified replay or exact `load`, handles. Legacy: `first_damage_frame` & `commit_index` |
| **Execution** | `sylph_plan` | In-engine beam-search input planner to `(target_x, target_y)` or `goal` while pruning `avoid` |
| **Execution** | `sylph_run_until` | Run (idle or repeating `timeline`) up to `max_frames` until `until` fires |
| **State** | `sylph_state` | `save`, `load`, `list`, `describe`, `rewind`, `scrub`, `export`, `import`, `save_sram`, `load_sram`, `fork`, `switch`, `delete` (ephemeral `tmp:` slots) |
| **State** | `sylph_reload_rom` | Hot-swap or reload the ROM in place (`path?`, `patch?`, `patch_base64?`, `mode`: `keep_state`\|`load_state`\|`cold_boot`, `slot?`, `allow_rom_mismatch`) without restarting server (also `POST /api/rom/swap`) |
| **State** | `sylph_timetravel` | Rolling frame-scrubber history & `(frame, x, y)` trajectory breadcrumbs |
| **Observation** | `sylph_observe` | Structured snapshot (`compact` or `full`) of PPU, sprites, KB symbols, tables & events |
| **Observation** | `sylph_screenshot` | Render 256×224 framebuffer to `path` PNG or `png_base64` (`scale`, `grid`), or labeled animation contact sheet (`op="strip"`, optional OAM crop) |
| **Observation** | `sylph_audio` | SPC700 PC, `$2140..$2143` APU ports & 8-voice BRR ADPCM pitch/note/ADSR telemetry |
| **Observation** | `sylph_cpu` | Live 65C816 CPU registers (`pc`, `a`, `x`, `y`, `sp`, `dp`, `dbr`, `flags`) |
| **Memory** | `sylph_read` | Non-tainting read of `wram`, `vram`, `cgram`, `oam`, `aram`, `sram`, or `rom` up to 128 KiB (`u8`/`u16`/`u32`/`i8`/`i16`/`i32`/`hex`/`base64`) or multi-range `ranges` |
| **Memory** | `sylph_diff` | Compare 128 KB WRAM between `slot_a` and `slot_b` (`expected_delta` filter + writer PCs) |
| **Knowledge Base** | `sylph_kb` | `query`, `annotate_symbol` (`add_memory`), `annotate_routine` (`add_routine`), `add_enum`, `set_ui` |
| **PPU & Assets** | `sylph_oam` | Hardware OAM sprites with automatic causal WRAM source address & KB symbol attribution |
| **PPU & Assets** | `sylph_map` | Scroll-aware 2D ASCII collision/VRAM grid (`auto`/`bg1`/`bg2`/`wram`) with OAM overlays |
| **PPU & Assets** | `sylph_assets` | Cumulative DMA, CPU->VRAM/CGRAM stream & `$2180` WRAM-DMA provenance catalog |
| **PPU & Assets** | `sylph_inspect_point` | Pixel `(x, y)` Click-to-Inspect: covering OAM sprites, BG1/BG2 tiles, WRAM symbols & writers |
| **Code Analysis** | `sylph_disasm` | CDL M/X-width-aware 65C816 disassembler with inline KB symbol & routine comments |
| **Code Analysis** | `sylph_decompile` | Structured 65C816 -> Pseudo-C lifter with expression folding & KB symbol substitution |
| **Code Analysis** | `sylph_xrefs` | Bidirectional readers/writers for WRAM symbols/addresses or callers/callees for routines |
| **Code Analysis** | `sylph_functions` | Dynamic `JSR`/`JSL` subroutine call-graph merged with KB routines & accessed symbols |
| **Code Analysis** | `sylph_structs` | Automated indexed `$xxxx,X` / `$xxxx,Y` entity array & SoA table detector |
| **Export** | `sylph_extract` | One-command PNG sprite sheet, BG tileset, palette JSON & tilemap JSON asset exporter |
| **Export** | `sylph_export_java` | Generate standalone Java game-engine skeleton from KB WRAM symbols & routines |
| **Debugger** | `sylph_mode` | Switch between `'play'` (clean replay) and `'examine'` (debugger commands) |
| **Debugger** | `sylph_poke` | `poke`, `freeze`, `unfreeze` WRAM/KB symbols, or `trigger_sfx` (marks session tainted) |
| **Debugger** | `sylph_cmd` | Examine-mode `watch`, `logpoint`, Cheat-Engine `search`, ROM relative text `find`, `write`, `coverage` |
| **Execution** | `sylph_perf` | Turbo controls: `get` counters, `set` `render` (auto/always) & `trace` (full/off), sandboxed `bench` |
| **Execution** | `sylph_probe` | Instruction-level probe on a private fork: break at PC/opcode, `step_over`/`step_out`, `profile` execution/WRAM histograms, registers, WRAM write/I/O journal with context, `net` effect, snapshot/diff (reads up to 64 KiB) |
| **Multi-Region** | `sylph_lockstep` | Coordinate concurrent ROM regions (`status`, `regions`, `configure`, `step`, atomic `save_pair`/`load_pair`/`list_pairs`/`delete_pair`, and `diff` for `screen`/`wram`/`rom`/`symbols`) |
| **Plugins** | `sylph_plugin` | `list`, `load`, `reload`, `unload`, `logs`, `panels`, `render`, `new` (scaffold), `build` (in-process compile + hot load) |
| **Plugins** | `plugin_<id>_<tool>` | Tools contributed by loaded plugins (e.g. `plugin_myplugin_status`); see `sylph_help` → `plugin_tools` |

For exhaustive parameter tables, `op` enums, and response JSON shapes for every tool, see **[docs/11-tool-reference.md](docs/11-tool-reference.md)** or call `sylph_help`.

---

**Revision log**
- **v0.3.0:**
  - **Web Security & Reverse-Proxy Hardening:** Defaulted `--host` to `127.0.0.1` and added `--host` and `--public-origin https://...` CLI flags (refusing non-loopback binds without `--password` and requiring `--password` for `--public-origin`). Added `Host` and state-changing `Origin`/`Sec-Fetch-Site` validation, `SameSite=Strict` + conditional `Secure` auth cookies, per-process salted HMAC-SHA256 signing keys, removal of URL query-string `?password=`, bounded `8 KiB` login bodies, bounded 64-worker HTTP thread pool (with 32-stream concurrency cap), and `X-Accel-Buffering: no` + `Cache-Control: no-store` on `/events` and `/api/play/stream`.
  - **Soft-Patching & `.srm` Persistence:** Added pure-Java `Patcher` (BPS1 with source/target/patch CRC32 verification, IPS with RLE & truncation, IPS32), `--patch` CLI flag, in-memory `patch` / `patch_base64` / `patch_name` on `sylph_reload_rom` and `POST /api/rom/swap`, plus `--sram` / `--persist-sram` auto-load/auto-save and `sylph_state` `save_sram` / `load_sram`.
  - **Lockstep, Sampling & Trace Ergonomics:** Added zero-copy `sylph.harness.LockstepSession`; frame-sampled `sylph_step` (`sample_every`, `probes`, `ranges`); raised `sylph_read` cap to 128 KiB and `ProbeManager.MAX_READ_BYTES` to 64 KiB with scatter-gather `ranges`, `u32`/`i32`, `sram`, and raw `oam` bulk reads; labeled PNG contact sheets via `sylph_screenshot op="strip"` (with OAM sprite tracking & embedded bitmap font); `sylph_probe op="profile"` execution/dispatch histogram profiler; and verbatim `"id"` echoing in `JsonLinesCli`.
  - **Core Compatibility & Standalone `sylph-core`:** Added `CartHeader.coprocessorName()`, `isSupportedCoprocessor()`, `coprocessorWarning()`, and prominent warning + `unsupported_coprocessor` metadata across `AgentSession`, `GET /api/status`, and `RomProbe`. Published standalone headless `sylph-core-0.3.0.jar` (`java.base` only, verified with `--limit-modules java.base`).
  - **Public Hygiene & Verification:** Renamed the advanced analysis guide to `docs/10-advanced-analysis.md`, removed title-specific examples from docs/comments, and expanded `./sylph test` to 28 verification suites.
- **v0.2.0:**
  - **On-Demand ROM Reload & Swap (`sylph_reload_rom`, `POST /api/rom/swap`, Web UI Modal):** Added `sylph_reload_rom` (35th built-in tool) and password-guarded `POST /api/rom/swap` supporting JSON path reloads and atomic raw `.sfc`/`.smc` uploads (32 KiB–16 MiB into `<kb_dir>/swapped/`) across `keep_state`, `load_state` (with named slot), and `cold_boot` modes, strict transactional SRAM compatibility checks, `rom_name` in `GET /api/status`, and a Workbench / Play Mode swap modal.
  - **Chromeless Embed Mode (`?embed=1`) & `postMessage` Lockstep Bridge:** Added full-bleed `?view=play&embed=1[&muted=1]` iframe support with pixelated canvas scaling, `sylph_auth` cookie minting, click-to-focus canvas, and parent-frame `postMessage` bridge (`sylph:joypad`, `sylph:key` including `Space`/`Tab`/`Backspace`, `sylph:control`, `sylph:release`, and `sylph:auth`).
  - **Live CGRAM/VRAM Poke & Opt-In `allow_rom_mismatch`:** Extended `sylph_poke` / `sylph_mem` with live CGRAM (`BGR555`) and VRAM word writes/reads; added opt-in `allow_rom_mismatch` (default `false`, SRAM size always enforced) to `sylph_sim` and `sylph_probe`; auto-paused Play Mode on explicit `sylph_sim` v2 commits.
  - **In-Process Mod Unit Testing Harness (`sylph.harness`):** Added pure-Java 17 in-process harness (`SylphTestHarness`, `ProbeResult`, `StepResult`, `SweepSpec`, `SweepResult`) covering Level 1 instruction-level probes, Level 2 fast scenario stepping/assertions/PNG capture, and Level 3 parallel sweeps ([docs/15-mod-testing-harness.md](docs/15-mod-testing-harness.md)).
  - **Reverse Pointer-Table Finder (`sylph_rom_map op=find_pointer_tables`):** Added high-speed `abs24`, `bank16`, `split24`, and `offset24` (`table_start` / `bank_start`) pointer-table discovery across HiROM/LoROM/ExHiROM with live provenance auto-seeding and non-overwriting `apply=true` KB annotation.
  - **Play Mode Lifecycle Hardening, Controls & Gameplay Recorder:** Hardened generation-guarded Play Mode loop lifecycle, automatic pause before state-mutating `/api/tool` calls, `SYLP` header `FLAG_PLAY_RUNNING` (bit 20), rewind/history buffer clearing on external state loads, `V`=Select / `N`=Start ergonomic mapping, and client-side Gameplay Video (`.webm`/`.mp4`) + pure-JS GIF89a Recorder.
  - **Verification Suite:** Expanded end-to-end verification suite to 24 suites (`./sylph test`).
- **v0.1.0 (Initial Public Release):**
  - **60 FPS Human Play Mode (`?view=play`) & Gameplay Recorder:** Added low-latency binary streaming (`GET /api/play/stream`, `POST /api/play/control`, `POST /api/play/input`) using lossless Indexed-8 + persistent-palette XOR-delta + LZ4 video with RGB555+LZ4 fallback, 32,040 Hz stereo S-DSP PCM16 audio, adaptive TCP backpressure pacing, optional 30fps Lite mode, ergonomic default controls (`ESDF` D-pad, `IJKL` X/Y/B/A, `A`/`;` L/R, `V`/`N` Select/Start), and client-side `⏺ Rec` / `⏹ Stop` gameplay recording with `.webm`/`.mp4` video + pure-JS GIF89a export.
  - **Core accuracy (NTSC/PAL):** Suppressed `CGADSUB` `halfColor` division in `Ppu` when `CGWSEL` clips the main-screen pixel to black; quantized `INIDISP` master brightness on 5-bit channels (`(c * brightness) / 15`) prior to 5→8-bit expansion; aligned `Snes` NTSC/PAL SPC700 master-clock ratios to `21,477,272 Hz` and `21,281,370 Hz`.
  - **ExHiROM & save-state compatibility:** Tightened `Cart` ExHiROM SRAM mapping to `$80..$BF:$6000..$7FFF` and fixed `Cart.romOffsetToCpuAddress` for offsets `>= 0x400000`; added opt-in `allowRomMismatch` (`allow_rom_mismatch` on `sylph_state` `load`/`import`, default `false`) for loading vanilla states onto expanded ROMs with matching SRAM size.
  - **Instruction-level probes & plugins:** Added `sylph_probe` (34th built-in tool), plugin `Capabilities.PROBE` (`ctx.openProbe()` / `ProbeSession`), `HookBus`, and standalone `sylph.debug.exec.ExecSession` on `build/sylph.jar`; made `Snes.catchupApu()` public.
  - **JDK 17 packaging & tooling:** Built with `--release 17` (`build/sylph.jar`, `build/sylph-plugin-api.jar`, separate `build/sylph-tests.jar`), embedded `SylphVersion` (`./sylph version`), `scripts/publish-local.sh` (`io.github.sylph-dev:{sylph,sylph-plugin-api}`), and 21 end-to-end verification suites (`./sylph test`).
  - **Simulation & agent ergonomics:** Parallel `sylph_sim` v2 (workers, probes, server-side `accept`/`score`, verified commits, handles), strict compiled expression grammar, lock-free `GET /api/status` & `POST /api/cancel`, `wait: false` / `timeout_ms` on `POST /api/tool`, ephemeral `tmp:` slots, and `plugin_log`.
