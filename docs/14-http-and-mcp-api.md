# 14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API

All Sylph transports expose the exact same 34 built-in tools plus loaded plugin tools (`plugin_<id>_<tool>`).

---

## 1. HTTP Agent RPC & Live Workbench (`./sylph serve` or `--web`)

### 1.1 Password Authentication (`--password <pw>`)
When `--password` is supplied, every route except `/login`, `/api/login`, and `/api/logout` requires authentication. Any of four mechanisms is accepted:
1. **Header `Authorization: Bearer <pw_or_token>`** (raw password or issued HMAC token).
2. **Header `X-Sylph-Password: <pw>`**.
3. **Cookie `sylph_auth=<token>`** (set by `POST /login` or `POST /api/login`; `HttpOnly; SameSite=Lax; Path=/`, 7-day TTL = `604800` s, HMAC-SHA256 signed).
4. **Query parameter `?password=<pw>`**.

Unauthenticated browser `GET /` redirects/renders the HTML login form; API endpoints return HTTP `401` JSON `{"ok":false,"error":"Unauthorized: password required"}`.

```bash
# Obtain reusable 7-day token
curl -s -X POST http://127.0.0.1:9999/api/login \
  -H 'Content-Type: application/json' \
  -d '{"password":"sylph"}'
```

### 1.2 `POST /api/tool`
Executes one tool under `synchronized (session)` and updates `ViewerTap`:
```json
{
  "tool": "sylph_step",
  "args": {"timeline": "Right*32"},
  "wait": true,
  "timeout_ms": 5000
}
```
- **Success:** `{"ok": true, "tool": "sylph_step", "result": { ... }}`
- **Error:** `{"ok": false, "error": "..."}`
- **Non-blocking check (`"wait": false`):** If another call holds the session lock, returns immediately without blocking:
  `{"ok": false, "busy": true, "error": "...", "running_tool": "...", "elapsed_ms": 123, "queued": 0}`
- **Watchdog (`"timeout_ms": N`):** Schedules cooperative cancellation after `N` ms; if triggered, `"timeout_ms_reached": true` is injected into the response object.

### 1.3 Lock-Free Control & Introspection Endpoints
| Endpoint | Response / Notes |
| :--- | :--- |
| `GET /api/status` | **Never blocks on session lock:** `{busy, running_tool, elapsed_ms, queued, cancel_requested, frame?, mode?, tainted?, last_input?, rom_name?, plugin_log_last_seq?}`. |
| `POST /api/rom/swap` | Password-guarded on-demand ROM reload/swap (`application/json` `{path?, mode?, slot?, keep_state?, allow_rom_mismatch?}` or `application/octet-stream` raw `.sfc`/`.smc` upload up to 16 MiB with headers `X-Sylph-Rom-Name`, `X-Sylph-Reload-Mode`, `X-Sylph-Slot`, `X-Sylph-Allow-Rom-Mismatch`, written atomically into `<kb_dir>/swapped/<safe_name>`). Returns `{"ok": true, "reloaded_path", "rom_name", "mode", "loaded_slot"?, "frame", "state_hash", "bytes", "physical_rom_bytes", "keep_state", "allow_rom_mismatch"}`. |
| `POST /api/cancel` | **Never blocks on session lock:** signals cooperative cancel -> `{"ok":true,"cancel_requested":true}`. |
| `GET /api/help` | `?tool=<name>` or `?topic=<topic>` or no args -> `ToolCatalog` JSON. |
| `GET /api/sessions` | `{connected_clients, published_frames, skipped_frames, frame?, session?, mode?, tainted?, last_input?, observation?}`. |
| `GET /frame.png` | Current `256×224` composite PNG frame (`Cache-Control: no-store`). |
| `GET /events` | `text/event-stream` SSE (`event: state`, JSON payload with `frame`, `session`, `mode`, `tainted`, `last_input`, `observation`, `perf`, `frame_png_b64`, and changed `panels`). Add `?once=1` for single-shot read and disconnect. |
| `GET /api/inspect` | `?palette=0..7&fast=1` returns full workbench JSON (`fast=1` skips heavy ROM/functions/structs/assets & sprite thumbs). `?x=X&y=Y` returns `sylph_inspect_point` JSON. |
| `GET /api/panels` | `{panels: [{key, plugin, id, title, slot, default_visible, refresh_ms}], visible: [...], rom_title?}`. |
| `POST /api/panels` | `{"visible": ["s7.hero", "s7.map"]}` updates visible panel keys. |
| `GET /api/plugins/logs` | `?since=<seq>&plugin=<id>` | Lock-free plugin log tail `{last_seq, lines: [{seq, ts_ms, plugin, message}]}` (up to 500 lines). |

### 1.4 Real-Time 60 FPS Human Play Mode (`?view=play`)
| Endpoint | Method & Payload | Description |
| :--- | :--- | :--- |
| `/api/play/control` | `GET` or `POST {"running"?: bool, "fps"?: 15..120, "speed"?: number, "audio"?: bool, "p1_mask"?: int, "p2_mask"?: int}` | Starts, pauses, or configures the real-time emulation loop. Returns `{ok, running, fps, audio, p1_mask, clients, frame}`. Auto-pauses if all stream clients disconnect for >5 seconds (clearing held inputs immediately when the last client disconnects), yields politely to read-only `/api/tool` calls, and automatically pauses whenever a state-mutating `/api/tool` call (`sylph_step`, `sylph_run_until`, `sylph_plan`, `sylph_state` `load`/`import`/`switch_session`/`rewind`/`scrub`, `sylph_poke`, etc.) executes. |
| `/api/play/input` | `GET` or `POST {"p1_mask"?: int, "p2_mask"?: int}` | **Lock-free** joypad state update (`0x0FFF` 12-bit controller masks) so keyboard and gamepad presses register immediately without blocking on `synchronized (session)`. |
| `/api/play/stream` | `GET` (`?vfps=10..60`) | Chunked `application/octet-stream` carrying concatenated `SYLP` binary packets. Each packet has a 20-byte little-endian header: `magic` (`0x504C5953` `"SYLP"`), `frameNumber`, `flags` (`bits 0..11 = p1_mask`, `bits 16..19 = codec`, `bit 20 = running`), `videoBytes`, `audioBytes`, followed by `videoBytes` and `audioBytes` (interleaved stereo signed 16-bit LE PCM at 32,040 Hz). Video codecs: `0 = RGB555_RLE`, `1 = IDX_LZ4`, `2 = IDX_XOR_LZ4`, `3 = RGB555_LZ4`, `4 = NO_CHANGE`. |

---

## 2. Stdio MCP Server (`./sylph mcp <rom.sfc>`)

Reads one JSON-RPC 2.0 request object per line from `stdin` and writes one JSON-RPC response line to `stdout` (diagnostic startup logs go strictly to `stderr`). Notifications (`id == null` and `method` starting with `"notifications/"`) emit no reply.

| Method | Request Params | Response `result` |
| :--- | :--- | :--- |
| `initialize` | `{}` | `{protocolVersion: "2024-11-05", capabilities: {tools: {}}, serverInfo: {name: "sylph-mcp", version: "0.1.0"}}` |
| `tools/list` | `{}` | `{tools: [...]}` (all 34 `ToolCatalog` definitions + loaded `PluginManager` definitions, each with `name`, `description`, `inputSchema`). |
| `tools/call` | `{"name": "<tool>", "arguments": {...}}` | `{content: [{"type": "text", "text": "<json>"}], structuredContent: <toolResult>}` |
| `<tool_name>` | `{...}` | Direct fallback dispatching `JsonLinesCli.dispatchTool(session, method, params)`. |

Malformed JSON lines, missing `method`, missing `tools/call` `params.name`, or tool exceptions return JSON-RPC error `{"jsonrpc":"2.0","id":...,"error":{"code":-32000,"message":"..."}}`.

---

## 3. Interactive JSON-Lines CLI (`./sylph cli <rom.sfc>`)

Reads one JSON line per command on `stdin` (`quit` or `exit` terminates the loop) and writes one JSON response line on `stdout`:
- Request: `{"tool": "sylph_step", "args": {"timeline": "Right*16"}}` (or `"cmd"` alias, or top-level args).
- Response: `{"ok": true, "tool": "sylph_step", "result": {...}}` or `{"ok": false, "error": "..."}`.
