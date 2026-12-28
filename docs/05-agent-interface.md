# 05 – Agent interface: letting an LLM control Sylph precisely

> **Live Reference Note:** This document captures the architectural design behind `sylph-agent`. For the implemented **34-tool JSON schemas, CLI flags, expression grammar, and HTTP/MCP transports**, read **[../AGENTS.md](../AGENTS.md)**, **[11 – Complete Tool, CLI & HTTP API Reference](11-tool-reference.md)**, **[13 – Simulation Engine, Expressions & Timelines](13-simulation-and-expressions.md)**, and **[14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API](14-http-and-mcp-api.md)**. Game-specific control helpers now live in droppable Java plugins (`plugin_<id>_<tool>`; see **[12 – Plugins](12-plugins.md)**).

This is the `sylph-agent` module of **Sylph**, our Java SNES emulator.

## Why

LLM agents help this project in four ways:
- playtesting
- recording replays for deterministic verification suites
- exploring the game for code coverage, which the disassembly needs
- running the same scripted scenarios against both the original ROM and the
  Java port

This doc covers **control**. [06](06-game-discovery.md) covers how an agent
learns a game it knows nothing about.

## Principle: never real time

A model takes seconds per decision, and the game runs at 60 frames per second.
So the emulator is **paused by default, deterministic, and steppable**.
Precision comes from four things:

1. input timelines that are exact to the frame
2. game state read from RAM
3. closed-loop helpers that run inside the emulator, adjusting every frame
4. save states for rewinding and searching

## Emulator requirements

Build these into `sylph-core` from the start. They're painful to add later.

| Requirement | Detail |
|---|---|
| Paused by default | Time moves only on `step`. Each step ends at a fixed point: the start of vblank, just before the automatic controller read. Inputs set while paused are exactly what the game reads next, and observations are taken at that same point. |
| Deterministic | Fixed power-on RAM pattern. No wall clock or host randomness. Audio is generated but never paced by the sound device. Same start state + same inputs → same RAM hash, checked in CI. |
| Complete, cheap save states | Cover CPU, PPU, APU (SPC700 + DSP), DMA/HDMA and multitap. A ring buffer of recent states allows rewinding; named checkpoints are kept separately. |
| Headless turbo | Thousands of frames per second for `run_until`. Always run the full PPU, since some status flags depend on it. Only encode screenshots when asked. |
| Lag-free by default | Optional CPU overclock (`cpuOverclock`). Every frame is a full game update, and inputs are never dropped during slowdown. An original-timing mode is still available. |
| Input recording | Every frame's input is written in the replay format the verification corpus uses. Every agent session is reproducible and can be reused as a test. |

## Control layers

Everything compiles down to layer-1 input timelines.

| Layer | Example tools | Where the precision comes from |
|---|---|---|
| 1. Exact frame-by-frame input | `sylph_step({"p1": "Right*12, A^1"})` (notation in [07](07-sylph-io.md#timeline-notation)) | It's exact, but LLMs are bad at counting frames |
| 2. Self-correcting helpers | `som_walk_to(x, y)`, `sylph_run_until(condition, max_frames)`, `som_advance_dialogue()` | The harness reads RAM every frame and adjusts the inputs |
| 3. Game actions (SoM) | `som_talk_to(npc)`, `som_ring_menu(hero, "Magic", "Cure Water")`, `som_attack(target, charge=2)` | Scripted menu navigation plus what we know about the game's RAM |

- Layer 2 is the LLM's main interface.
- **Let the emulator search when timing matters.** It runs several timing
  variants from a save state and keeps the one that scores best on a measure
  read from RAM. The model never needs frame-perfect reflexes.

## SNES input rules the scheduler enforces

- **Presses need a release.** Games read the controllers once per frame,
  during the automatic read at vblank, and only count a press when the button
  is down this frame and was up last frame. So a press means down for ≥1 frame,
  then up for ≥1 frame. Repeated presses of the same button get a gap inserted
  automatically.
- **Held vs. pressed.** SoM charges weapons while the button is held, and menus
  repeat on held directions. The API supports both.
- **Multitap.** Input is per controller port (up to 5), so 3 players can be
  controlled independently.

## Observations

| What | Source | Notes |
|---|---|---|
| Structured game state | Knowledge base ([06](06-game-discovery.md)) → `symbols/ram.toml` | Map, hero positions, HP/MP/status, enemies sorted by distance, menu state, dialogue as plain text |
| Text minimap | Map/collision data + entity positions | Models reason about these better than about screenshots |
| Events since the last call | Watchpoints, RAM diffs, APU ports | `map_changed`, `dialogue_open`, `damage_taken`, `level_up`, `music_changed` |
| Screenshot (on request) | PPU framebuffer | Scaled up, with an optional coordinate grid |
| Tool results | Every tool | `ok`, `reason`, `frames`, `events` |

Example (illustrative; the real fields come from the knowledge base):

```json
{
  "frame": 18342,
  "map": {"id": 12, "name": "Potos"},
  "heroes": [{"name": "Randi", "tile": [14, 9], "hp": "28/32", "charge": 0}],
  "enemies": [{"type": "Rabite", "tile": [17, 9], "hp": 12, "dist": 3}],
  "dialogue": null,
  "menu": null,
  "events": ["map_changed: Potos"]
}
```

```text
som_walk_to(x=17, y=9, max_frames=600)
→ {"ok": false, "reason": "blocked", "at": [15, 9], "frames": 212,
   "events": ["enemy_engaged: Rabite"]}
```

## Tools

The full command set, input notation and reply format are specified in
[07](07-sylph-io.md). In short, play sessions get a small set of tools:

| Tool | Purpose |
|---|---|
| `sylph_load_rom` | Load a ROM and check its checksum |
| `sylph_step` | Run an exact input timeline |
| `sylph_run_until` | Run until a condition is true or a stop event fires |
| `sylph_observe` | Summary of the game state, plus events |
| `sylph_screenshot` | PNG image or filmstrip |
| `sylph_state` | Save, load, rewind, list, export a replay |
| `sylph_read` | Read memory and named values (read-only) |
| `som_*` | Game-specific helpers (`som_walk_to`, `som_advance_dialogue`, `som_ring_menu`, `som_talk_to`, `som_attack`); these grow as the knowledge base grows |

Play sessions have no memory-write tool, so runs stay honest. Writes, watches,
forks and knowledge-base edits belong to the examine set of tools
([07](07-sylph-io.md), [06](06-game-discovery.md)).

### Condition language

`sylph_run_until` takes a small declarative expression. The emulator evaluates it
every frame. It has no loops and can't run arbitrary code.

```text
expr  := term (("&&" | "||") term)*
term  := "!" term | "(" expr ")" | cmp | "event" "==" STRING | "changed(" value ")"
cmp   := value ("==" | "!=" | "<" | "<=" | ">" | ">=") value
value := NUMBER | "ram8(" ADDR ")" | "ram16(" ADDR ")" | "sym(" STRING ")" | "frames"
```

Examples: `sym("hero0.x") >= 120`, `event == "dialogue_open" || frames >= 600`.

## Wiring

- Sylph's MCP server runs **in the same process** as the emulator. It's built
  on the official
  [MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk) (MIT) and
  uses the stdio transport, so AI coding agents and other MCP clients can call it. Tool
  names carry a `sylph_` prefix so they don't collide with other MCP servers
  connected to the same agent.
- One session per emulator instance. Run several instances for parallel
  experiments.
- Every call has a frame budget, and every session has a call budget.
- Every call is logged with its arguments and results, so sessions can be
  reproduced.
- An optional browser viewer lets people watch sessions live without slowing
  them down ([09](09-web-viewer.md)).

## Lessons from LLM Pokémon harnesses

Claude Plays Pokémon and Gemini Plays Pokémon both found that screenshots plus
raw button presses work badly. What worked much better:
- game state read from RAM
- a pathfinding "navigator" tool
- coordinate grids on screenshots
- a persistent notes file
- regular summaries of past history, to fit the context window

## Code sketch

```java
public interface AgentSession {
    void reset();
    void saveState(String name);
    void loadState(String name);
    StepResult step(int frames, Pads pads);                          // layer 1
    StepResult press(int port, Set<Button> buttons, int hold, int release);
    StepResult runUntil(Condition condition, int maxFrames, Pads pads);
    Observation observe();                                           // structured state + events
    byte[] screenshotPng(int scale, boolean grid);
    Replay replay();                                                 // inputs so far
}
```

## Phasing

| When | What |
|---|---|
| Stage 0a | Determinism, save states, the step boundary and input recording in `sylph-core`. CI test: a replay produces an identical RAM hash. |
| Stage 0b | `sylph-agent` module: MCP server, layer-1 tools, screenshots, memory reads, hardware observations, validated on the built-in homebrew ROM. |
| Calibration (known RAM map) | Layer-2 helpers on a game whose RAM map is already known |
| Game-specific slices | High-level helpers as the knowledge base fills in: positions + collision give `walk_to`; the text buffer gives dialogue |
