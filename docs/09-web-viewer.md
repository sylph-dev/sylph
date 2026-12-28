# 09 – Web Workbench & Live Viewer (`sylph-web`)

`sylph-web` embeds an optional JDK `HttpServer` (daemon thread pool + SSE) in the running Sylph process so humans and agents can inspect live frames, hardware state, OAM sprites, VRAM/CGRAM palettes, ROM maps, CDL coverage, 65C816 disassembly/decompilation, audio voices, and plugin panels without slowing down emulation.

For complete HTTP wire details and authentication headers, see **[14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API](14-http-and-mcp-api.md)**.

---

## 1. Launching & CLI Flags

By default, `mcp` and `cli` open **no network port**. Pass `--web` to attach the viewer, or run `./sylph serve`:

```bash
./sylph serve /path/to/game.sfc \
  --web-port 9999 \
  --web-fps 15 \
  --prescan \
  --password mysecret \
  --kb-dir kb/mygame \
  --render auto \
  --trace full
```

| Flag | Default | Description |
| :--- | :--- | :--- |
| `--web` | off (`on` in `serve`) | Enable HTTP Web Workbench inside `mcp` or `cli`. |
| `--web-port <port>` | `8765` | TCP port to bind. |
| `--web-fps <1..60>` | `10` | Maximum wall-clock sample rate for `ViewerTap` snapshots (independent of emulator turbo speed). |
| `--password <pw>` | none | Enables 7-day HMAC-SHA256 login protection (`/login`, `/api/login`, `Authorization: Bearer <pw>`, `X-Sylph-Password`). |
| `--prescan` | off | Run Frame-0 static pre-scan before starting the server. |
| `--kb-dir <dir>` | `kb/<rom-stem>` | Override knowledge-base directory. |
| `--render auto\|always` | `auto` | `auto` skips PPU pixel composition on frames nobody sees (regenerating final frames via deterministic replay). |
| `--trace full\|off` | `full` | `off` detaches CDL/xref/DMA hooks while stepping for max throughput. |
| `--no-plugins` | off | Skip loading plugin jars at startup. |

---

## 2. Startup Viewer Defaults & URL Query Overrides

Fresh browser sessions ALWAYS start in a clean, unobstructed composite view:

| Setting | Fresh Startup Default | UI Toggle / State | Opt-in URL Override |
| :--- | :--- | :--- | :--- |
| **Screen Mode** | `composite` (`#btnModeComp` active) | `🖼 Composite` / `👾 Sprites` / `🧊 3D Stack` (`screenMode`) | `?mode=composite\|sprite_only\|tilted_3d` |
| **OAM Bounding Boxes** | **OFF** (`false`; `#btnOverlay` inactive) | `+ OAM Boxes` (`showHitboxOverlay`) | `?overlay=1\|0` |
| **Motion Trail / Arc** | **OFF** (`false`; `#btnTrajArc` inactive) | `🎯 Trail` (`showTrajectoryArc`) | `?trail=1\|0` |
| **Console Layout** | **Lean Game View** | `🔬 Workbench` / `🎮 Play` toggle (`localStorage['sylph.lean']`) | `?view=game\|workbench\|play` |
| **Plugin Panels** | HUD panels visible; cards hidden until enabled | `🧩 Panels` menu (`localStorage['sylph.panels.visible']`) | `?panels=myplugin.hero,myplugin.map` |

Server-side renders (`ViewerTap`, `GET /frame.png`, `GET /events`, `sylph_screenshot` with default `scale=1, grid=false`) also default cleanly to the composite 256×224 PPU framebuffer with no OAM boxes and no trajectory trails.

---

## 3. Low-Priority `ViewerTap` Architecture

- **Zero overhead when idle:** When `connectedClients == 0`, `ViewerTap.onFrameCompleted()` does a single atomic load and returns immediately (and `wantsFrame()` tells `RenderPolicy.AUTO` not to compose offscreen pixels).
- **Wall-clock throttling:** Even when `sylph_sim` or `sylph_step` runs thousands of emulated frames per second, `ViewerTap` copies at most `--web-fps` frames per wall-clock second into a pre-allocated 3-slot `256×224` pixel buffer ring (`AtomicReference` release/acquire).
- **Zero determinism impact:** Emulation never reads wall clocks (`System.nanoTime()` lives strictly inside `ViewerTap` / `WebServer`), so attaching or detaching browser viewers produces bit-identical `state_hash` values.
- **Lean plugin panel updates:** Only visible plugin panels render (on the emulation thread, throttled by `refreshMs`), and SSE only sends panels whose revision changed for that client.

---

## 4. Interactive Workbench Features

- **Click-to-Inspect:** Clicking pixel `(x, y)` on the live canvas queries `GET /api/inspect?x=<x>&y=<y>`, displaying all covering OAM sprites, BG1/BG2 tiles, WRAM collision cells, symbols, and 65C816 writer routines.
- **3D Exploded PPU Stack:** Interactive Web-free CSS 3D exploded view of Collision Grid, BG2, BG1, BG3, and OAM Priorities (`P0..P3`).
- **ROM Map Tab:** Per-bank color-coded visualization (`CODE`, `GFX_TILES`, `COMPRESSED_*`, `AUDIO_SPC`, `UNMAPPED`, custom labels), interactive `⚡ Pre-Scan ROM`, `🔍 Scan Containers`, and `+ Label ROM Range`.
- **Code & Xrefs Tab:** Live CDL `M/X`-width-aware 65C816 disassembly (with manual 8-bit/16-bit M/X override buttons), Pseudo-C decompiler, bidirectional symbol readers/writers, and interrupt vector chain inspector.
- **Audio & DSP Tab:** Live SPC700 PC, `$2140..$2143` I/O latches, and 8-voice BRR ADPCM pitch/note/ADSR monitor.
- **Checkpoint Bar & Stop Button:** Save/load slots in `kb/<slug>/states/*.state`, execute timelines/goals, and trigger lock-free `POST /api/cancel` (`⏹ Stop`).
- **On-Demand Reload / Swap ROM (`📀 ROM`):** Available in both Workbench topbar and Play Mode bar (hidden in `?embed=1` chromeless mode). Displays the currently loaded ROM name, reloads the current ROM from disk, or uploads a replacement `.sfc`/`.smc` file (up to 16 MiB) into `<kb_dir>/swapped/` with 3 explicit transition modes: **Keep state** (default), **Load state** (named checkpoint selector), or **Cold boot** (clean frame-0 reset), plus an **Allow ROM mismatch (size/mapper)** toggle (SRAM size compatibility is always enforced).

---

## 4b. Human Play Mode (`?view=play`, 60 FPS + Stereo Audio)

Opening `?view=play` (or toggling **Play Mode** in the top bar) switches the viewer into a low-latency, full-speed human gameplay view optimized for continuous 60 FPS playback:

- **Default Keyboard Layout (gamepad-friendly ergonomic split):**
  - **D-Pad:** `E` (Up), `S` (Left), `D` (Down), `F` (Right)
  - **Face Buttons:** `I` (X), `J` (Y), `K` (B), `L` (A)
  - **Shoulders & System:** `A` (L), `;` (R), `V` (Select), `N` (Start)
- **Gameplay Video & Animated GIF Recorder (`⏺ Rec` / `⏹ Stop`):** Available in both `?view=play` and Workbench toolbars with zero overhead when idle and zero impact on emulation determinism (`state_hash` untouched):
  - **Video Export (`.webm` / `.mp4`):** Browser `MediaRecorder` captures the live SNES canvas at 60 FPS (crisp 2× `512×448` nearest-neighbor pixel art) mixed with the live Web Audio 32,040 Hz stereo S-DSP audio track, downloading directly as `sylph-<slug>-<timestamp>.webm` (or `.mp4`).
  - **Animated GIF Export (`.gif`):** Built-in zero-dependency pure-JS **GIF89a** encoder (256-color lossless/quantized Local Color Table + dirty-rect bounding boxes + LZW) with configurable `1×`/`2×` scale and `20`/`30`/`50` fps cap — no `ffmpeg` required.
- **Streaming Codec (`GET /api/play/stream`):** Per-client lossless **Indexed-8-bit + Persistent-Palette XOR-Delta + LZ4** video frames (~`1–8 KB/frame`) paired with continuous 32,040 Hz stereo S-DSP PCM audio via Web Audio, closing `/events` SSE while playing to eliminate workbench overhead. Supports optional `30fps Lite` video throttling for constrained links, carries server running/paused state in packet header bit 20, and auto-reconnects cleanly after server restarts.
- **Control Endpoints & Agent Safety:** `POST /api/play/control` (start/pause/fps/audio/video-rate) and `POST /api/play/input` (live controller bitmask updates). Hidden browser tabs auto-pause cleanly, and state-mutating `/api/tool` calls (`sylph_step`, `sylph_run_until`, `sylph_plan`, committing `sylph_sim` [`commit`/`commit_handle`/`auto_commit`/`commit_index`], `sylph_state` `load`/`import`/`switch_session`/`rewind`/`scrub`, WRAM `sylph_poke`, etc.) pause Play Mode automatically before executing so live emulation never races with or runs away past an agent-parked state. Non-committing `sylph_sim`, `sylph_probe`, live CGRAM/VRAM pokes (`sylph_poke` / `sylph_mem`), and `sylph_reload_rom` (`keep_state` / `cold_boot`) keep Play Mode running seamlessly, while `mode="load_state"` pauses Play Mode to park at the loaded checkpoint frame.
- **Chromeless Embed Mode (`?view=play&embed=1`) & `postMessage` Lockstep Bridge:**
  - Appending `?embed=1` hides all outer chrome and renders a full-bleed, responsive, nearest-neighbor (`image-rendering: pixelated`) 60 FPS SNES canvas ideal for side-by-side A/B comparators.
  - Appending `?muted=1` mutes audio on a secondary embedded instance without clobbering the user's saved audio preference.
  - **Authentication:** Preserves `--password` security (`X-Sylph-Password` header, `sylph_auth` `HttpOnly; SameSite=Strict` cookie minted automatically on authenticated `GET /` with `Secure` under HTTPS / `--public-origin`, or `postMessage({ type: 'sylph:auth', password })` which posts to `/api/login` and replies `{ type: 'sylph:auth:ack', ok }`). Plaintext `?password=` query strings are rejected.
  - **Lockstep Input & Control Bridge (`window.postMessage`):**
    - `{ type: 'sylph:joypad', mask: <12-bit SNES mask>, autoStart?: true }` — drives controller bitmask directly (B=0, Y=1, Select=2, Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11).
    - `{ type: 'sylph:key', code: 'ArrowRight' | 'Space' | 'Tab' | 'Backspace', down: true|false, repeat?: boolean, autoStart?: true }` — forwards keyboard events using the Play Mode key map, including `Space` (play/pause toggle), `Tab` (2× turbo hold), and `Backspace` (rewind).
    - `{ type: 'sylph:release' }` — releases all held buttons, external joypad mask, and `Tab` turbo hold (e.g. on parent window blur).
    - `{ type: 'sylph:control', running?: boolean, fps?: number, muted?: boolean }` — starts/pauses, adjusts speed, or toggles audio in lockstep.
    - Emits `{ type: 'sylph:ready', embed: true, muted: boolean }` (or `{ type: 'sylph:auth:required' }` on the login gate) to `window.parent`.

---

## 5. HTTP Endpoints Summary

| Endpoint | Purpose |
| :--- | :--- |
| `GET /` | Single-page Workbench & Play Mode (`?view=play`) HTML/CSS/JS bundle. |
| `GET /api/play/stream`, `POST /api/play/control`, `POST /api/play/input` | 60 FPS Play Mode binary stream (Indexed-8 + XOR-delta + LZ4 video + stereo S-DSP audio), playback control, and live gamepad input. |
| `GET /login`, `POST /login`, `POST /api/login`, `POST /api/logout` | Password auth form/JSON token endpoints (when `--password` is set). |
| `GET /events` (`?once=1`) | Live SSE stream (`event: state`, base64 PNG, observation, perf, changed plugin panels). |
| `GET /frame.png` | Latest `256×224` composite PNG frame. |
| `GET /api/sessions` | Viewer & tap telemetry (`connected_clients`, `published_frames`, `skipped_frames`, `frame`, `mode`, `tainted`, `observation`). |
| `POST /api/tool` | Serialized tool RPC (`{"tool", "args", "wait"?, "timeout_ms"?}`). |
| `POST /api/rom/swap` | Password-guarded on-demand ROM reload/swap (`application/json` `{path?, mode, slot?, allow_rom_mismatch?}` or `application/octet-stream` raw `.sfc`/`.smc` upload up to 16 MiB with `X-Sylph-Rom-Name`, `X-Sylph-Reload-Mode`, `X-Sylph-Slot`, `X-Sylph-Allow-Rom-Mismatch`). |
| `GET /api/status` | **Lock-free** busy/progress probe (`busy`, `running_tool`, `elapsed_ms`, `queued`, `cancel_requested`, `rom_name`, `plugin_log_last_seq`). |
| `POST /api/cancel` | **Lock-free** cooperative cancellation signal. |
| `GET /api/help` (`?tool=...` \| `?topic=...`) | Live `ToolCatalog` schema JSON. |
| `GET /api/inspect` (`?palette=0..7&fast=1` \| `?x=X&y=Y`) | Full workbench state snapshot or Click-to-Inspect point lookup. |
| `GET /api/panels`, `POST /api/panels` | List plugin panels and update `visible` panel keys. |
| `GET /api/plugins/logs` (`?since=N&plugin=id`) | Lock-free plugin log tail. |
