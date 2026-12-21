# Plan 10 – Advanced Reverse Engineering, Planning & Extraction Tools

This document covers the high-leverage tools built into **Sylph** (`sylph-debug`, `sylph-agent`, `sylph-web`) to minimize token consumption and turnaround time when understanding, playing, or rewriting an unknown SNES game.

See [05 – Agent Interface](05-agent-interface.md) and [06 – Game Discovery](06-game-discovery.md) for the core architecture.

---

## 1. Scroll-Aware Collision & Tilemap Grid (`sylph_map`)

`sylph_map` renders a compact 2D ASCII collision and entity map (`32×28` by default) from either a WRAM collision array or PPU VRAM background tilemaps (`bg1` / `bg2`).

- **Scroll-Aware VRAM Sampling (`source: "bg1" | "bg2"`):**
  - Reads `hScroll` and `vScroll` from the selected PPU background layer (`bgLayer[0]` or `bgLayer[1]`) together with the hardware screen-size mode (`32×32`, `64×32`, `32×64`, `64×64` quadrant nametables).
  - Aligns world-scrolled background tiles with screen-space OAM sprites (`(screen_x + hScroll, screen_y + vScroll)`), so scrolling platformers and top-down RPGs remain accurately aligned as the camera moves.
- **Configurable Tile Size & Stride (`tile_size: 8 | 16`, `stride`):**
  - Supports both `8×8` tile grids and `16×16` metatile collision arrays in WRAM.
- **Causal OAM Sprite Overlay (`P`, `E`, `C`, `N`, `I`, `S`):**
  - Traces each hardware OAM sprite slot back through the OAM DMA shadow buffer and upstream WRAM copies (`resolveOamSourceWram`) to label the Player (`P`), Enemies (`E`), Coins (`C`), NPCs (`N`), Items (`I`), or generic Sprites (`S`).

---

## 2. Frame-0 Pre-Scan & Runtime Asset Provenance (`sylph_prescan`, `sylph_assets` & `sylph_rom_map`)

Commercial and homebrew SNES games store graphics, tilemaps, level layouts, and audio compressed or packed across ROM banks. Sylph combines **Frame-0 static pre-scanning** (`RomPrescanner`) with **cumulative runtime provenance** (`DebugTracer`):

- **Frame-0 Static Pre-Scan (`sylph_prescan` / `./sylph prescan` / `--prescan`):**
  - **Static 65C816 Call-Graph & Fingerprinting:** Walks `JSR`, `JSL`, `JMP`, branches, and jump tables from hardware interrupt vectors across banks while tracking `REP`/`SEP` `M/X` register widths, and auto-proposes fingerprinted DMA/VRAM/CGRAM/APU/joypad subroutines into `code/routines.toml`.
  - **8-Codec SNES Compression Scanner:** Detects and exact-measures **Nintendo `LC_LZ2` / `LC_LZ5`** (*Super Mario World*, *Zelda: ALTTP*, *Super Metroid*), **HAL Laboratory LZ/RLE** (*Kirby*, *EarthBound*), **Headered `0x10 LZ77` & `0x30 RLE`**, **Square 2 KB Ring-Buffer `LZSS`** (*Final Fantasy*, *Chrono Trigger*, *Secret of Mana*), **Konami `LZKN1`** (*Contra III*, *Castlevania IV*), and **RFC-8878 `LZ4`**, plus `'LV'`/`'SP'`/`'PA'` stage packs.
  - **Audio, Split Pointer Tables & Raw Graphics:** Detects `SNESMOD` soundbanks, `SPC700` IPL boot blocks, 9-byte S-DSP `BRR` sample pools, split 24-bit pointer tables (`lo[N]/hi[N]/bank[N]`), planar 4bpp tilesets, and BGR555 palettes in `<250 ms` before Frame 1.
- **Runtime Provenance (`DebugTracer` + Persistent `world/cdl.bin` & `world/asset_catalog.json`):**
  - Tracks DMA (`ROM -> VRAM/CGRAM/OAM`), upstream compressed `ROM -> WRAM -> VRAM` streams, direct CPU loops writing `$2118/$2119` (`VMDATA`) or `$2122` (`CGDATA`), `$2180` (`WMDATA`) ROM->WRAM block DMAs, and DP/WRAM-buffered `$2140..$2143` APU audio uploads (excluding fixed-source zero-fill DMAs).
  - Persists cumulative `world/cdl.bin` and `world/asset_catalog.json` across restarts whenever `sylph_rom_map(op="save")` is called.
- **Persistent & Custom ROM Role Mapping (`sylph_rom_map` -> `world/rom_map.toml`):**
  - Partitions every ROM bank into contiguous functional regions (`CODE`, `GFX_TILES`, `COMPRESSED_GFX`, `TILEMAP`, `COMPRESSED_TILEMAP`, `PALETTE`, `AUDIO_SPC`, `COMPRESSED_AUDIO`, `LEVEL_DATA`, `COMPRESSED_LEVEL_DATA`, `SCRIPT_TEXT`, `CPU_DATA`, `POINTER_TABLE`, `HEADER`, `PADDING`, `UNMAPPED`) plus **arbitrary custom labels** (e.g., `"Compressed LV Map Data"`, `"SNESMOD BRR Samples"`).
  - **Custom Mapping Operations (`sylph_rom_map` / `sylph_kb`):**
    - `op: "annotate"` (or `"label"` / `"map"`, and `sylph_kb` `op: "map_rom"`): Accepts **inclusive** ROM file offsets (`start_offset`, `end_offset`, or `size`) or **inclusive** SNES CPU spans (`snes_span: "84:B4D5..84:DD84"` or `snes_address: "$84:B4D5", size: 10412`), single or batch `regions: [...]`. Manual mappings take top priority and are never overwritten by `op: "save"` or `prescan`.
    - `op: "remove"` (or `"unmap"`): Cleanly removes or trims/splits manual mappings across any specified file offset or SNES bus span.
    - `op: "prescan"` / `op: "scan_containers"`: Runs the static + multi-codec scanner (`prescan` defaults `apply: true`; `scan_containers` defaults `apply: false`).
    - `op: "find_pointer_tables"`: Reverse-searches the physical ROM for master pointer tables (`abs24`, `bank16`, `split24`, `offset24`) referencing either explicit `targets` or automatically seeded live DMA/APU/WRAM-DMA/CDL provenance, expands full table bounds, scores confidence, and optionally annotates tables (`apply: true`) without overwriting manual mappings.
  - **Interactive Web Workbench Labeling:** In Tab 4 (`ROM Map`), click `⚡ Pre-Scan ROM (Static + Codecs)`, `🔍 Scan Containers`, `🏷️ + Label ROM Range`, or any `UNMAPPED` bank bar segment to inspect and label ROM ranges live.

### 2.1 Fast-Mapping Workflow (~100% ROM Coverage via Reverse Pointer-Table Discovery)

Instead of playing through an entire 2–4 MiB SNES game to trigger every asset via runtime CDL, use Sylph's reverse pointer-table workflow to map almost the entire ROM from just a few seconds of boot provenance:

1. **Minimal Boot to Harvest Dynamic Provenance:**
   - Run `sylph_prescan(apply=true)` at Frame 0, then step minimally past publisher logos/title into gameplay (`sylph_step`) to trigger initial DMA transfers (`VRAM`, `CGRAM`, `$2180` WRAM-DMA), CPU->VRAM/CGRAM streams, and SPC700/APU uploads.
   - Inspect `sylph_assets` to see the exact ROM source offsets and loader caller PCs captured so far.
2. **Surface Master Pointer Tables (`sylph_rom_map(op="find_pointer_tables")`):**
   - Call `sylph_rom_map(op="find_pointer_tables")` with no `targets` to auto-seed from all live dynamic DMA/APU/WRAM-DMA/CDL provenance (or pass explicit `targets: ["$C1:0000", "0x020000"]` for a specific asset).
   - Sylph scans the physical ROM in `<250 ms` across all four common SNES pointer table layouts:
     - **`abs24`**: 24-bit absolute SNES pointers (`lo, hi, bank`, 3-byte stride, LoROM/HiROM/ExHiROM bus-aware),
     - **`bank16`**: 16-bit bank-local pointers (`lo, hi`, 2-byte stride, same-bank or `base_bank` / cross-bank),
     - **`split24`**: parallel byte arrays (`lo[N]`, `hi[N]`, `bank[N]` or `lo[N]`, `hi[N]` with matching index `i`),
     - **`offset24`**: 24-bit relative archive offset tables (`base + u24le`, relative to table start, bank start, or `base_offset`).
   - Pass `apply: true` to persist discovered pointer table spans into `world/rom_map.toml` without overwriting manual annotations.
3. **Disassemble Loaders & Validate Exact Entry Bounds:**
   - Use `sylph_xrefs` / `sylph_disasm` / `sylph_decompile` on the caller PCs that read each discovered table to identify the game's decompressor, BRR audio uploader, tilemap/map loader, or OAM sprite table format.
   - Walk every entry in the discovered master table and measure exact byte bounds (e.g., running the game's decompression stream to its terminator, scanning 9-byte S-DSP BRR blocks to the end-bit flag, or parsing OAM piece counts/headers), then batch-annotate all verified spans via `sylph_rom_map(op="annotate", regions=[...])`.
4. **Gap-Subtraction Loop to ~100% Coverage:**
   - Call `sylph_rom_map(op="get")` and sort `unexplored_regions` by `size_bytes` descending.
   - For the largest remaining gap, inspect its start bytes (`sylph_read`) and feed its address back into `sylph_rom_map(op="find_pointer_tables", targets=["0x..."])` to uncover the next master table.
   - Repeat until `coverage.active_coverage_pct` approaches `100%`, then persist with `sylph_rom_map(op="save")`.

---

## 3. Goal-Directed Input Planner (`sylph_plan`)

Instead of manually tuning frame counts across multiple `sylph_sim` turns, `sylph_plan` runs an in-engine **Best-First / Beam Search** over macro-actions (`Left`, `Right`, `Jump`, `Left+Jump`, `Right+Jump`, `Down`, `Up`, `Wait`) directly in Java:

- **Inputs:**
  - `target_x`, `target_y` (optional spatial goal in pixels, with `tolerance` default `8`)
  - `goal` (optional condition expression, e.g. `"coins_remaining < 8"` or `"room_flags & 8 != 0"`)
  - `avoid` (optional hazard condition expression, e.g. `"lives < 3 || (room_flags & 1) != 0"`)
  - `step_frames` (macro-action quantum, default `8`), `max_depth` (default `12`), `beam_width` (default `16`)
  - `commit` (boolean) and `pace_ms` (optional live viewer pacing when committing the winning path)
- **Output:**
  - Returns the coalesced winning timeline (e.g. `"Right*24, Right+B*16, Right*8"`), whether the goal was reached, final coordinates, minimum distance to goal, and number of states expanded.

---

## 4. Code & Data Structure Recovery (`sylph_xrefs`, `sylph_functions`, `sylph_disasm`, `sylph_decompile`, `sylph_structs`)

- **`sylph_xrefs`:** Bidirectional cross-reference index returning all unique reader and writer PCs for any WRAM symbol/address, or callers/callees/symbols for any ROM routine.
- **`sylph_functions`:** Dynamic 65816 subroutine catalog (`JSR`/`JSL` entry points) with call counts, caller/callee edges, and read/written KB symbols.
- **`sylph_disasm`:** Side-effect-free, CDL `M/X`-width-aware 65816 disassembler with inline KB symbol and routine annotations.
- **`sylph_decompile`:** Structured pseudo-C lifter that traces control-flow branches/loops (`if`, `goto`, `loop`, `return`) and folds 65816 load/math/store idioms (`LDA x; CLC; ADC #4; STA x` -> `x += 4;`) with KB symbol names.
- **`sylph_structs`:** Automated struct and entity array detector that analyzes indexed CPU memory accesses (`$xxxx,X` and `$xxxx,Y` across distinct index values) to infer array base addresses, element strides (`1, 2, 4, 8, 16`), element counts, and parallel entity tables.

---

## 5. One-Command Asset Exporter (`sylph_extract`)

`sylph_extract` exports active and cataloged PPU/ROM graphics and tilemaps directly to disk for game rewrites:
- `obj_sheet.png`: Full 4bpp Object (sprite) tile sheet rendered with the active sprite palette.
- `bg1_tileset.png` / `bg2_tileset.png`: Decoded 4bpp/2bpp background tilesets.
- `screen.png`: Current rendered PPU frame.
- `palettes.json`: All 16 CGRAM palettes in `#RRGGBB` and 15-bit BGR555 format.
- `bg1_tilemap.json` / `collision_map.json`: Full 2D tilemap and collision grids with entity placements.
- `manifest.json`: Summary of all exported files and their ROM provenance offsets.

---

## 6. Interactive Web Workbench (`sylph-web`)

- **Click-to-Inspect on Live Canvas:** Clicking any `(x, y)` point on the live game screen queries `/api/inspect?x=...&y=...`, highlighting all OAM sprites whose bounding boxes cover `(x, y)`, the BG1/BG2 tile and WRAM collision cell at `(tx, ty)`, their WRAM symbols, and the ROM routines that wrote them.
- **Checkpoint & Replay Bar:** Displays all saved state slots (auto-loaded from and persisted to `kb/<game>/states/*.state`) with one-click **Load**, **Save**, and **Timeline/Plan** execution directly in the browser.

---

## 7. Instruction-Level Probes & Differential Verification (`sylph_probe`, plugin `probe`, `ExecSession`)

Use this when you re-implement a piece of game logic (a script VM such as Illusion of Gaia's COP scripts, enemy AI, physics) and want to prove that it matches the ROM. Run the real code for one unit of work on a private fork, capture its exact effect, run your implementation on the same inputs, and compare. Repeat this over many save states.

**Three entry points, one engine** (`sylph.debug.exec`, in `sylph-debug`):

| Entry point | Use it from | Notes |
| :--- | :--- | :--- |
| `sylph_probe` tool | HTTP / MCP / JSON-Lines agents | Handles `p1..`, max 8 open, JSON results ([11-tool-reference.md](11-tool-reference.md#sylph_probe)). |
| `ctx.openProbe()` | Java plugins with the `probe` capability | Typed `ProbeSession` objects, closed on unload ([12-plugins.md](12-plugins.md#37-instruction-level-probes-probe-capability)). |
| `ExecSession` | Standalone Java harnesses on `build/sylph.jar` | Full API: `RunSpec`, `RunResult`, `WriteJournal`, `InterruptTracker`, `StateDiff`. |

None of them touch or taint the live session. A probe is a separate `Snes` loaded from the live state or a slot.

**Workflow (one opcode-handler window):**
1. `open` a fork from a checkpoint with `journal=true`.
2. `run` with `at_opcode` (or `at_pc` = the dispatcher entry) to stop *before* the instruction you are verifying.
3. Capture the inputs: `cpu` (registers), `read` of the script bytes, and WRAM (`snapshot`, or `read` with `region="wram"`).
4. `journal action=clear`, then `run until=step_over`. This executes the handler to its return.
5. Capture the outputs: `journal action=net` (net WRAM change, main context, stack scratch excluded), the exit `cpu`, and continue-vs-yield from `sp - entry_sp`.
6. Run your implementation on the captured inputs and diff. Then loop to step 2, or `frames` forward to sample later states.

```python
p = call("sylph_probe", op="open", **{"from": "07_town"}, journal=True)["handle"]
for _ in range(200):
    at = call("sylph_probe", op="run", handle=p, at_opcode=["02"], max_frames=60)
    if at["reason"] != "opcode": break
    regs = at["cpu"]                                            # inputs: A X Y D DB P, PC of the COP
    sig = call("sylph_probe", op="read", handle=p, address=at["pc"], length=8)["values"]
    call("sylph_probe", op="journal", handle=p, action="clear")
    ret = call("sylph_probe", op="run", handle=p, until="step_over", max_instructions=500000)
    net = call("sylph_probe", op="journal", handle=p, action="net")["net"]   # [{index, old, new}]
    yielded = ret["sp"] == ret["entry_sp"] + 3                  # PLA;PLA;RTL yield (RTI resumes: sp == entry_sp)
    # compare (regs, sig) -> my_vm.step(...) against (net, ret["cpu"], yielded)
call("sylph_probe", op="close", handle=p)
```

Standalone harness (no server, fastest for sweeping thousands of states):

```java
Snes rom = new Snes(); rom.loadRom(Files.readAllBytes(Path.of("roms/game.sfc")));
try (ExecSession s = ExecSession.fromState(rom, Files.readAllBytes(Path.of("kb/game/states/07_town.state")))) {
  s.setJournaling(true);
  RunResult at = s.run(RunSpec.create().atOpcode(0x02).maxFrames(60));
  s.journal().clear();
  RunResult ret = s.run(RunSpec.create().stepOver().maxInstructions(500_000));
  Map<Integer, int[]> net = s.journal().netWramChanges(
      e -> e.context() == InterruptTracker.Context.MAIN, ret.minSp() + 1, ret.entrySp());
}
// javac -cp build/sylph.jar Harness.java && java -cp build/sylph.jar:. Harness
```

**Pitfalls (learned on Illusion of Gaia):**
- **Continue vs. yield.** A script handler can return to its script with `RTI` (`sp == entry_sp`), or drop the interrupt frame with `PLA;PLA;RTL` and return to the script loop's caller (`sp == entry_sp + 3`, Gaia's per-frame "yield"). Step-over covers both. Don't stop at the first `RTL` fetch: the PLAs have already moved SP back to the start.
- **Stack scratch is not an effect.** The interrupt frame and the handler's pushes are real WRAM writes in bank $00. `net` drops `[min_sp + 1, entry_sp]` by default (`exclude_stack`).
- **Dispatcher and helper scratch.** Engines write bookkeeping on every call. Gaia's COP dispatcher stores `DP+$0A..$0D`, handlers use `$0000-$0002` as scratch, and its flag helpers leave `Y = flag >> 3`. Decide which bytes are architectural for your VM and whitelist the rest explicitly. Don't loosen the comparison globally.
- **Interrupt context.** NMI/IRQ handlers can run inside a window. Journal events carry `main`/`nmi`/`irq`; `net` defaults to `main`, and returns inside nested interrupts never end a step-over.
- **I/O reads are inputs.** Handlers that use the multiply/divide unit (`$4202-$4206` → `$4214-$4217`) or read joypads take their results from I/O. Keep `io_reads=true`; your VM must model those registers.
- **Multi-frame handlers.** Some opcodes keep running across frames (Gaia's dialogue/HUD-window COPs `$6B` and `$BD`-`$BF`). Give step-over a `max_instructions` / `max_frames` budget and treat these as several calls.
- **Joypad masks** use the controller layout B=bit0, Y=1, Select=2, Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11, not the `$4218` register layout. Forks start with no buttons held.
- **Frame boundaries** are vblank starts, exactly like `sylph_step`. Stepped frames are bit-identical to normal emulation, so you can mix `frames` with instruction-level runs and `snapshot`/`restore` anywhere.
- **Expanded or modified ROMs.** `SaveState.load` and `ExecSession.fromState` check `(cartType, romSize, ramSize)` strictly by default. To load a vanilla state onto an expanded or mapper-upgraded ROM whose live code/pointers have not moved (same SRAM size), pass `allowRomMismatch = true` to `ExecSession.fromState(rom, state, true)`, `ExecSession.restoreState(state, true)`, or `SaveState.load(snes, state, true)`.
