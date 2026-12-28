# 07 – Sylph I/O: architectural design & live transport overview

> **Note for AI Agents:** This document records the initial architectural design (`Plan 07`). For the **live 34-tool implementation, exact parameter schemas, `op` enums, expression/timeline grammar, and HTTP/Auth/MCP wire protocols**, read **[../AGENTS.md](../AGENTS.md)**, **[11 – Complete Tool, CLI & HTTP API Reference](11-tool-reference.md)**, **[13 – Simulation Engine, Expressions & Timelines](13-simulation-and-expressions.md)**, and **[14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API](14-http-and-mcp-api.md)** (or call `sylph_help` / `./sylph help`).

This is the detailed spec behind [05](05-agent-interface.md) (control) and
[06](06-game-discovery.md) (discovery). The knowledge base that Sylph reads from
and writes to is specified in [08](08-knowledge-format.md).

## Principle

The LLM never watches the game live. It sends a command, Sylph runs until
something worth reporting happens, and Sylph replies with a short, structured
report. The machine is paused between calls, so no frames are ever missed.

## Transports: one command set, three adapters

| Adapter | Who uses it | Shape |
|---|---|---|
| MCP server (stdio) | LLM agents (AI coding agents and other MCP clients) | Tools with JSON arguments and JSON replies |
| JSON-lines command line | Scripts, tests, humans, any LLM with a shell | One command per line in, one JSON reply per line out |
| Web viewer (optional) | Humans | A browser page that mirrors sessions; watch-only unless `--web-control` is set ([09](09-web-viewer.md)) |

- **No network port by default.** MCP and the command line use stdin/stdout;
  the web viewer only listens when started with `--web`.
- **Commands are defined once** in a registry: name, parameters, allowed
  modes, help text. MCP tool definitions and command-line help are generated
  from it, so the adapters can't drift apart.
- **Tool profiles keep the MCP tool list short.** Every tool's definition uses
  context on every LLM call, so the server exposes a small set per mode.

**Play profile**

| Tool | Purpose |
|---|---|
| `sylph_load_rom(path)` | Load a ROM, check its checksum, report header facts |
| `sylph_step(timeline)` | Run exactly the frames in an input timeline |
| `sylph_run_until(until, max_frames, timeline?, stop_on?)` | Run until a condition is true or a stop event fires |
| `sylph_observe(detail, format)` | Summary of the game state, plus events since the last call |
| `sylph_screenshot(scale, grid, layer, frames, every)` | PNG image; a filmstrip when `frames > 1` |
| `sylph_state(op, name?, frames?)` | `save`, `load`, `rewind`, `list`, `replay` (export the inputs as a replay) |
| `sylph_read(target, len?, as?)` | Read memory and named values (read-only) |
| `som_*` | Game-specific helpers (layers 2 and 3 in [05](05-agent-interface.md)), added as the knowledge base grows |

**Examine profile:** everything in the play profile, plus:

| Tool | Purpose |
|---|---|
| `sylph_diff(a, b, regions?)` | Compare two saved states, or now vs. a saved state |
| `sylph_session(op)` | `fork`, `switch`, `close`, `list` |
| `sylph_kb(op, ...)` | Read and write the knowledge base ([08](08-knowledge-format.md)) |
| `sylph_cmd(line)` | Everything else, as a one-line text command (see below) |

## Sessions and modes

- **A session** is one Sylph instance: ROM, machine state, input history,
  budgets. Running it twice with the same inputs gives the same result.
- **Play mode:** controller input only, and memory is read-only. The session
  stays *clean*, so its inputs are a valid replay.
- **Examine mode:** adds memory writes, breakpoints, calling single game
  routines, and forks. The first write marks the session **tainted** (no longer
  a valid replay), and the session log records why.
- **Forks** copy the whole machine into a new session, so you can try something
  without disturbing the main run.
- **Budgets:** each call has a frame limit (default 36,000 frames, about 10
  minutes of game time); each session has a call limit; saved files have a size
  limit.

## Input: LLM → Sylph

### Controllers

- Buttons: `A B X Y L R Start Select Up Down Left Right`. `L` and `R` are the
  shoulder buttons; directions are always written out in full.
- Ports `p1` to `p5`. Ports 2–5 come through the multitap. Ports you don't
  mention have nothing pressed.

### Timeline notation

```text
timeline := segment ("," segment)*
segment  := held "*" frames | button "^" count
held     := "-" | button ("+" button)*
frames   := positive integer
count    := positive integer
```

| Example | Meaning |
|---|---|
| `Right*12` | Hold Right for 12 frames |
| `Right*12, Right+B*20` | Hold Right for 32 frames, adding B for the last 20 (Right is never released) |
| `A*2, -*1, A*2` | Two separate presses of A |
| `Down^3, A^1` | Tap Down three times, then A once (each tap is held 2 frames and released 2 frames by default) |
| `-*60` | Wait one second with nothing pressed |

```json
{"p1": "Right*12, Right+B*20, -*1, A^1", "p2": "-*37"}
```

**Rules**
- **Neighbouring segments merge.** A button held in two neighbouring segments
  stays held, so it counts as one press. To press it again, put a release in
  between, or use `^`.
- **Shorter port timelines are padded** with released frames to match the
  longest one.
- **No silent non-presses across calls.** If a timeline starts with a button
  that was still held on the last frame of the previous call, the game sees one
  continuous hold, not a new press. Sylph adds a warning; with `strict: true` it
  rejects the timeline instead.
- **Every reply repeats the timeline actually applied** and how many frames it
  took.
- **Timing:** frame *n*'s input is what the game's automatic controller read
  picks up at the vblank that ends frame *n*. The game logic sees it on its next
  update.

### Running the game

| Command | What it does |
|---|---|
| `sylph_step(timeline)` | Runs exactly as long as the timeline, then pauses |
| `sylph_run_until(until, max_frames, timeline?, stop_on?)` | Runs (optionally repeating an input timeline) until `until` is true, a `stop_on` event fires, or `max_frames` is reached |
| `stop_on` | Events that hand control back early, for example `["awaiting_input", "dialogue_open", "damage_taken", "map_changed", "break", "game_over"]` |
| `sylph_state(op="save" or "load", name)` | Named save states |
| `sylph_state(op="rewind", frames)` | Goes back using automatic snapshots of recent frames |
| `sylph_session(op="fork")` | Returns a new session ID holding a copy of the machine |

`until` uses the condition language from
[05](05-agent-interface.md#condition-language), for example
`sym("hero0.x") >= 120 || event == "dialogue_open"`.

### Examine commands (`sylph_cmd`)

| Command | What you get back |
|---|---|
| `read <space>:<addr> [len] [as=u8\|u16\|s16\|hex\|text:<tbl>]`, `read sym:<name>` | Values in the requested format, labeled with known names |
| `disasm <addr\|pc> [count]` | Instructions, with each one's 8/16-bit mode and known names |
| `cpu`, `ppu`, `apu`, `sprites`, `layers`, `palettes` | Decoded hardware state |
| `watch <read\|write\|exec> <space>:<addr>[-<end>] [when <expr>]` | Stops when it fires; reports the instruction and routine |
| `logpoint <read\|write\|exec> <space>:<addr> [when <expr>] [record <space>:<addr> <len>]` | Records each hit without stopping |
| `log [since <frame>]` | Logpoint hits, compactly |
| `search new <space> <width>`, then `search changed\|unchanged\|gt\|lt\|eq <n>`, `results` | RAM search (value hunt) |
| `find <space> <hex>`, `find rom rel:"Potos"` | Byte search, and relative search for text |
| `write <space>:<addr> <hex>` | Examine mode only; taints the session |
| `call rom:<addr> [A=.. X=.. Y=.. P=..]` | Runs one routine on a sandbox copy and reports what changed |
| `trace start\|stop`, `coverage [since <mark>]` | A summary in the reply; the full data saved as a file |
| `help [command]` | Usage |

Every address names its memory space (`wram:00DC`, `rom:C9:0000`, `vram:4000`);
see [08](08-knowledge-format.md#rules).

## Output: Sylph → LLM

### Reply envelope

```json
{
  "ok": true,
  "session": "s1",
  "mode": "play",
  "frame": 18342,
  "ran": 212,
  "state": "a3f9c1e2",
  "stopped_by": "event:awaiting_input",
  "events": ["map_changed @18301 0x11→0x12", "music @18302 cmd=0x05"],
  "result": {},
  "artifacts": ["artifacts/s1/f18342.png"],
  "warnings": []
}
```

| Field | Meaning |
|---|---|
| `frame` | Frames since power-on |
| `ran` | Frames run by this call |
| `state` | Short hash of the entire machine. Makes findings reproducible and catches surprises after a `load` |
| `stopped_by` | `frames`, `condition`, `event:<name>`, `break` or `budget` |
| `events` | Events since the last reply. At most 20, then `"+N more"`; repeats collapse (`damage_taken ×3 @18320–18335`) |
| `result` | The command's own payload |
| `artifacts` | Files written by this call |

**Errors**

```json
{"ok": false, "error": {"code": "BAD_ADDRESS", "message": "vram:12345 is out of range", "hint": "VRAM byte addresses are 0000–FFFF"}}
```

Codes: `NO_ROM`, `ROM_MISMATCH`, `BAD_TIMELINE`, `BAD_ADDRESS`,
`UNKNOWN_SYMBOL`, `CONDITION_SYNTAX`, `NOT_ALLOWED_IN_MODE`, `BUDGET_EXCEEDED`,
`NO_SUCH_STATE`, `HUMAN_CONTROL`.

### What comes back (text first)

| Output | When | Contents |
|---|---|---|
| Short summary | Default after most calls | Screen type, map, hero summary, on-screen text, new events (about 10 lines) |
| Full summary | `detail="full"` | Every knowledge-base field marked `observe = true` |
| On-screen text | Whenever there is some | Decoded with the game's text table, or read from the screen tiles using a known glyph table. Before either exists it's left empty, with a hint to ask for a screenshot |
| Text minimap | During play, once map data is known | Grid of walkable tiles around the hero, with characters and enemies as letters and a legend |
| Sprite list | Always | Hardware sprites, decoded and grouped into on-screen objects |
| Screenshot | On request | PNG scaled 1–4×, optionally with a 16-pixel coordinate grid, or one layer alone (`bg1`–`bg4`, `obj`) |
| Filmstrip | When `frames > 1` | Several frames tiled into one image |
| Frame hash | Every reply (`state`, plus per-frame hashes behind the events) | Tells you whether the picture changed without sending one |
| Sound | As events | Music and sound-effect commands; WAV files only for humans |
| Large data | As saved files | Traces, dumps, coverage maps: a path plus a summary in the reply |

`format="text"` returns summaries as compact lines instead of JSON:

```text
frame 18342 · mode field · map 0x12 Potos
heroes  Randi (14,9) HP 28/32 · Primm (13,10) HP 30/30
text    —
events  map_changed @18301
```

Minimap (illustrative):

```text
  ...........     @ Randi   P Primm   R Rabite
  ..##..R....     # wall    ~ water   + exit
  ..#..@.P...
  ...........
```

Images come back as MCP image content when the client supports it, and always
as a file path.

### Events

**Hardware events, which work in any game:**

| Event | Detected from |
|---|---|
| `fade_in`, `fade_out`, `blank_on`, `blank_off` | The screen brightness / forced-blank register |
| `mode_change` | The background mode register |
| `music`, `sfx` | Commands written to the sound ports (shown as raw numbers until the knowledge base names them) |
| `dma_burst` | A large copy into video memory within one frame, usually a scene loading |
| `awaiting_input` | Heuristic: the picture hasn't changed for N frames (default 30) while the game keeps reading the controller |
| `break` | A watch fired |

**Game events** switch on as knowledge-base entries are confirmed: for example
`map_changed`, `hp_changed`, `dialogue_open`, `dialogue_close`,
`battle_start`, `level_up`, `item_obtained`, `game_over`. They're defined in
`events.toml` ([08](08-knowledge-format.md)).

## Example session

```text
→ sylph_load_rom {"path": "game.sfc"}
← {"ok":true,"frame":0,"result":{"title":"SAMPLE ACTION RPG","mapping":"HiROM","sha256":"…"}}

→ sylph_run_until {"until":"event == 'awaiting_input'","max_frames":3600}
← {"ok":true,"frame":1412,"ran":1412,"stopped_by":"event:awaiting_input",
   "events":["fade_in @1290","music @1300 cmd=0x01"],
   "result":{"screen_text":null,"hint":"no text table yet; request a screenshot"}}

→ sylph_screenshot {"scale":3,"grid":true}
← {"ok":true,"frame":1412,"artifacts":["artifacts/s1/f1412.png"]}

→ sylph_step {"timeline":{"p1":"Start^1, -*30"}}
← {"ok":true,"frame":1446,"ran":34,"events":["fade_out @1430","mode_change @1440"]}
```

## Humans in the loop

- The web viewer ([09](09-web-viewer.md)) shows any session as the agent plays
  it. It runs at low priority and only samples frames.
- With `--web-control`, a person can take over from the browser with the
  keyboard or a gamepad. While a person has control, agent calls return
  `HUMAN_CONTROL`. Their inputs go into the same timeline.
- Every command and reply is appended to `session.jsonl`: sequence number,
  time, command, arguments, frame before and after, state hash, reply summary.
  The inputs alone are enough to replay the session.

## Implementation (`sylph-agent`)

| Class | Job |
|---|---|
| `CommandRegistry` + `@Command` | Defines commands; generates MCP tool definitions, profiles and command-line help |
| `McpAdapter`, `JsonLinesAdapter`, `ViewerBridge` | The three adapters (`ViewerBridge` feeds the session log and events to `sylph-web`, [09](09-web-viewer.md)) |
| `TimelineParser` | Notation, merging, taps, padding, warnings |
| `RunController` | Step and run-until, with conditions, stop events and budgets |
| `EventBus` | Hardware watchers plus event definitions from the knowledge base |
| `ObservationBuilder` | Short and full summaries, minimap, sprite grouping |
| `ArtifactStore` | Screenshots, filmstrips, traces, dumps |
| `SessionManager` | Sessions, forks, modes, taint, `session.jsonl` |

Each session runs on a single thread and gives the same results every time.
Forks are separate sessions on their own threads.

## Open questions

- Is a local OCR engine worth adding for screens that appear before a glyph
  table exists, or is the agent's own vision enough?
- How to tune `awaiting_input`: the frame count, and games that don't read the
  controller every frame.
- The default tap timing (2 frames down, 2 up). Some menus need longer.
