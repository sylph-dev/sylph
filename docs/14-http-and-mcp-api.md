# 14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API

All Sylph transports expose the exact same 36 built-in tools plus loaded plugin tools (`plugin_<id>_<tool>`).

---

## 1. HTTP Agent RPC & Live Workbench (`./sylph serve` or `--web`)

### 1.1 Binding, Ingress Validation & Password Authentication
- **Loopback default:** `./sylph serve` (and `--web`) binds `127.0.0.1` by default.
- **Non-loopback & reverse proxy:** Pass `--host <addr>` (e.g. `0.0.0.0`) and `--public-origin https://host[:port]`. Binding a non-loopback address without `--password` is refused at startup, and `--public-origin` requires `--password`.
- **`Host` & `Origin` checks (all routes):** Every request must carry a single matching `Host` header (local/loopback authority by default, or the configured `--public-origin` authority) to prevent DNS rebinding. State-changing requests (`POST`/`PUT`/`DELETE`/`PATCH`) also validate `Origin` (and `Sec-Fetch-Site: same-origin` when present); omitting `Origin` is only permitted from loopback clients when `--public-origin` is unset and neither `Referer` nor `Sec-Fetch-Site` is present.
- **Security headers & bounds:** Responses include `Referrer-Policy: same-origin` and `X-Frame-Options: SAMEORIGIN`. Login bodies are capped at `8 KiB` (returning `413` if exceeded), `/login` and `/api/login` reject query parameters (`400`), and the HTTP server uses a bounded 64-worker thread pool (256-entry queue, max 32 concurrent long-lived stream clients so API endpoints remain responsive).

When `--password` is supplied, every route except `/login`, `/api/login`, and `/api/logout` requires authentication. Any of three mechanisms is accepted:
1. **Header `Authorization: Bearer <pw_or_token>`** (raw password or issued HMAC token).
2. **Header `X-Sylph-Password: <pw>`**.
3. **Cookie `sylph_auth=<token>`** (set by `POST /login`, `POST /api/login`, or authenticated `GET /`; `HttpOnly; SameSite=Strict; Path=/`, plus `Secure` when `--public-origin` is configured or `X-Forwarded-Proto: https` is present; 7-day TTL = `604800` s, signed with a per-process random-salted HMAC-SHA256 key).

Plaintext `?password=` query parameters are **not** accepted. Unauthenticated browser `GET /` renders the HTML login form; API endpoints return HTTP `401` JSON `{"ok":false,"error":"Unauthorized: password required"}`.

```bash
# Obtain reusable 7-day token
curl -s -X POST http://127.0.0.1:9999/api/login \
  -H 'Content-Type: application/json' \
  -d '{"password":"sylph"}'
```

### 1.2 `POST /api/tool`
Executes one tool under the targeted region's `synchronized (session)` monitor (or ascending region-ID lock order for `sylph_lockstep`) and updates `ViewerTap`:
```json
{
  "tool": "sylph_step",
  "region": "us",
  "args": {"timeline": "Right*32"},
  "wait": true,
  "timeout_ms": 5000
}
```
- Optional top-level `"region"` selects which loaded ROM region executes the tool (defaults to `primary_region`; invalid slug returns HTTP `400`, unknown slug returns HTTP `404`). `"region"` is echoed in the response when explicitly supplied or when multi-region mode is active (for non-lockstep tools, and when supplied on `sylph_lockstep`).
- **Success:** `{"ok": true, "tool": "sylph_step", "region"?: "us", "result": { ... }}`
- **Error:** `{"ok": false, "error": "..."}`
- **Non-blocking check (`"wait": false`):** If another call holds the session lock, returns immediately without blocking:
  `{"ok": false, "busy": true, "error": "...", "running_tool": "...", "elapsed_ms": 123, "queued": 0}`
- **Watchdog (`"timeout_ms": N`):** Schedules cooperative cancellation after `N` ms; if triggered, `"timeout_ms_reached": true` is injected into the response object.

### 1.3 Lock-Free Control & Introspection Endpoints
| Endpoint | Response / Notes |
| :--- | :--- |
| `GET /api/regions` | **Never blocks on session lock:** `{ok: true, primary_region, regions: [{id, primary, rom_name, rom_sha256, physical_rom_bytes, mapper, header_region, header_region_code, pal, revision, frame, mode, tainted, busy, running_tool?, play_running, lockstep, frame_offset}]}`. Never exposes raw host filesystem paths. |
| `GET /api/lockstep` | **Never blocks on session lock:** `{ok: true, enabled, members, offsets, broadcast_input, primary_region, states: {<id>: {frame, pc, state_hash, screen_hash, tainted, play_running}}}`. |
| `POST /api/lockstep` | Protected by standard auth/Host/Origin checks. Accepts `{enabled?, members?, offsets?, broadcast_input?}`; validates all member/offset region IDs exist and requires `>= 2` distinct members when `enabled=true` (returns `400` otherwise). |
| `GET /api/status` | **Never blocks on session lock:** supports `?region=<id>`. `{busy, running_tool, elapsed_ms, queued, cancel_requested, frame?, mode?, tainted?, last_input?, rom_name?, unsupported_coprocessor?, coprocessor_warning?, plugin_log_last_seq?, primary_region, regions}`. |
| `POST /api/rom/swap` | Password-guarded on-demand ROM reload/swap (`application/json` `{path?, patch?, patch_base64?, patch_name?, mode?, slot?, keep_state?, allow_rom_mismatch?}` up to 24 MiB for base64 patches, or `application/octet-stream` raw `.sfc`/`.smc` upload up to 16 MiB with headers `X-Sylph-Rom-Name`, `X-Sylph-Reload-Mode`, `X-Sylph-Slot`, `X-Sylph-Allow-Rom-Mismatch`, written atomically into `<kb_dir>/swapped/<safe_name>`). Patches are applied in memory without modifying the base ROM on disk. Returns `{"ok": true, "reloaded_path", "rom_name", "mode", "loaded_slot"?, "frame", "state_hash", "bytes", "physical_rom_bytes", "keep_state", "allow_rom_mismatch", "patched"?, "patch_format"?, "patch_name"?, "unsupported_coprocessor"?}`. |
| `POST /api/cancel` | **Never blocks on session lock:** signals cooperative cancel -> `{"ok":true,"cancel_requested":true}`. |
| `GET /api/help` | `?tool=<name>` or `?topic=<topic>` or no args -> `ToolCatalog` JSON. |
| `GET /api/sessions` | Supports `?region=<id>`. `{connected_clients, published_frames, skipped_frames, frame?, session?, mode?, tainted?, last_input?, observation?, primary_region, regions}`. |
| `GET /frame.png` | Current `256×224` composite PNG frame (`Cache-Control: no-store`). |
| `GET /events` | `text/event-stream` SSE (`Cache-Control: no-store`, `X-Accel-Buffering: no`, `event: state`, JSON payload with `frame`, `session`, `mode`, `tainted`, `last_input`, `observation`, `perf`, `frame_png_b64`, and changed `panels`). Add `?once=1` for single-shot read and disconnect. |
| `GET /api/inspect` | `?palette=0..7&fast=1` returns full workbench JSON (`fast=1` skips heavy ROM/functions/structs/assets & sprite thumbs). `?x=X&y=Y` returns `sylph_inspect_point` JSON. |
| `GET /api/panels` | `{panels: [{key, plugin, id, title, slot, default_visible, refresh_ms}], visible: [...], rom_title?}`. |
| `POST /api/panels` | `{"visible": ["myplugin.hero", "myplugin.map"]}` updates visible panel keys. |
| `GET /api/plugins/logs` | `?since=<seq>&plugin=<id>` | Lock-free plugin log tail `{last_seq, lines: [{seq, ts_ms, plugin, message}]}` (up to 500 lines). |

### 1.4 Real-Time 60 FPS Human Play Mode (`?view=play`)
| Endpoint | Method & Payload | Description |
| :--- | :--- | :--- |
| `/api/play/control` | `GET` or `POST {"running"?: bool, "fps"?: 15..120, "speed"?: number, "audio"?: bool, "p1_mask"?: int, "p2_mask"?: int}` | Starts, pauses, or configures the real-time emulation loop. Returns `{ok, running, fps, audio, p1_mask, clients, frame}`. Auto-pauses if all stream clients disconnect for >5 seconds (clearing held inputs immediately when the last client disconnects), yields politely to read-only `/api/tool` calls, and automatically pauses whenever a state-mutating `/api/tool` call (`sylph_step`, `sylph_run_until`, `sylph_plan`, `sylph_state` `load`/`import`/`switch_session`/`rewind`/`scrub`, `sylph_poke`, etc.) executes. |
| `/api/play/input` | `GET` or `POST {"p1_mask"?: int, "p2_mask"?: int}` | **Lock-free** joypad state update (`0x0FFF` 12-bit controller masks) so keyboard and gamepad presses register immediately without blocking on `synchronized (session)`. |
| `/api/play/stream` | `GET` (`?vfps=10..60`) | Chunked `application/octet-stream` carrying concatenated `SYLP` binary packets. Each packet has a 20-byte little-endian header: `magic` (`0x504C5953` `"SYLP"`), `frameNumber`, `flags` (`bits 0..11 = p1_mask`, `bits 16..19 = codec`, `bit 20 = running`), `videoBytes`, `audioBytes`, followed by `videoBytes` and `audioBytes` (interleaved stereo signed 16-bit LE PCM at 32,040 Hz). Video codecs: `0 = RGB555_RLE`, `1 = IDX_LZ4`, `2 = IDX_XOR_LZ4`, `3 = RGB555_LZ4`, `4 = NO_CHANGE`. |

### 1.5 Multi-Region Targeting & Lockstep (`--region`, `--region-rom`)
Launch additional concurrent ROMs in one process using `--region <id>` (names the primary region, default `"main"`) and repeatable `--region-rom <id>=<path>`, `--region-kb <id>=<dir>`, and `--region-patch <id>=<path>`:
```bash
./sylph serve /path/to/game_us.sfc --region us --region-rom jp=/path/to/game_jp.sfc --web-port 8765
```
- **Region ID slug:** `^[a-z0-9][a-z0-9_-]{0,31}$` (normalized lowercase; `"lockstep"` and `"all"` are reserved broadcast targets). Invalid slugs return HTTP `400`; valid unknown slugs return HTTP `404` (`{"ok":false,"error":"..."}`).
- **KB isolation:** Each region receives its own KB directory. When `--region-kb` is omitted for a secondary region, Sylph picks `kb/<slug>` or `kb/<slug>-<id>` (and `-2`, …) so two regions never share a KB directory; explicit collisions are rejected at startup.
- **Per-region `?region=<id>` query parameter:** Supported on `GET /api/status`, `GET /api/sessions`, `POST /api/cancel`, `POST /api/rom/swap`, `GET /frame.png`, `GET /events`, `GET /api/inspect`, `GET/POST /api/panels`, `GET /api/plugins/logs`, `GET/POST /api/play/control`, `GET/POST /api/play/input`, `GET /api/play/stream` (sharing the 32-stream concurrency cap across all regions), and `GET /?view=play&embed=1&region=<id>[&muted=1]`.
- **Play Mode broadcast:** `GET/POST /api/play/input` and `GET/POST /api/play/control` also accept `?region=lockstep`, `?region=all`, or JSON `"lockstep": true`. When lockstep `enabled=true` and `broadcast_input=true`, `POST /api/play/input` on any member automatically mirrors to all lockstep members (remaining lock-free). Starting/stopping Play Mode on a lockstep member (or `region=lockstep`) runs all lockstep members in a single synchronized tick loop; per-region `audio` toggles remain local so an embedded `muted=1` pane never mutes its peer.

---

## 2. Stdio MCP Server (`./sylph mcp <rom.sfc>`)

Reads one JSON-RPC 2.0 request object per line from `stdin` and writes one JSON-RPC response line to `stdout` (diagnostic startup logs go strictly to `stderr`). Notifications (`id == null` and `method` starting with `"notifications/"`) emit no reply.

| Method | Request Params | Response `result` |
| :--- | :--- | :--- |
| `initialize` | `{}` | `{protocolVersion: "2024-11-05", capabilities: {tools: {}}, serverInfo: {name: "sylph-mcp", version: "0.3.0"}}` |
| `tools/list` | `{}` | `{tools: [...]}` (all 36 `ToolCatalog` definitions + loaded `PluginManager` definitions, each with `name`, `description`, `inputSchema`). |
| `tools/call` | `{"name": "<tool>", "region"?: "<id>", "arguments": {...}}` | `{content: [{"type": "text", "text": "<json>"}], structuredContent: <toolResult>}`. Optional `"region"` is accepted on `params` or (for non-memory tools) inside `arguments` (stripped before dispatch). For tools whose own schema defines a memory-space `region` (`sylph_read`, `sylph_probe`, `sylph_poke`, `sylph_mem`), pass `params.region` to target a ROM region while keeping `arguments.region` (e.g. `"wram"`). |
| `<tool_name>` | `{...}` | Direct fallback dispatching `JsonLinesCli.dispatchTool(session, method, params)`. |

Malformed JSON lines, missing `method`, missing `tools/call` `params.name`, or tool exceptions return JSON-RPC error `{"jsonrpc":"2.0","id":...,"error":{"code":-32000,"message":"..."}}`.

---

## 3. Interactive JSON-Lines CLI (`./sylph cli <rom.sfc>`)

Reads one JSON line per command on `stdin` (`quit` or `exit` terminates the loop) and writes one JSON response line on `stdout`:
- Request: `{"id": 1, "region"?: "us", "tool": "sylph_step", "args": {"timeline": "Right*16"}}` (optional `"id"` string or number; optional top-level `"region"` targeting a loaded ROM region; `"cmd"` alias or top-level args also accepted).
- Response: `{"id": 1, "ok": true, "tool": "sylph_step", "region"?: "us", "result": {...}}` or `{"id": 1, "ok": false, "error": "..."}` (`"id"` is echoed verbatim when present in the request; `"region"` is echoed when specified or when multi-region mode is active).
