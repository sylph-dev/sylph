# 06 – Game discovery: an emulator where the LLM maps out a game

> **Live Reference Note:** This document captures the discovery architecture behind `sylph-discovery` (`DiscoveryPipeline`, `RamSearch`, `RelativeSearch`, `ScriptTextEngine`, `KnowledgeBase`, `Grader`). For live tool parameters (`sylph_prescan`, `sylph_rom_map`, `sylph_text`, `sylph_kb`, `sylph_oam`, `sylph_diff`, `sylph_xrefs`, `sylph_structs`, `sylph_decompile`), see **[11 – Tool Reference](11-tool-reference.md)** and **[10 – Advanced Reverse Engineering](10-advanced-reverse-engineering.md)**.

This is the `sylph-discovery` module of **Sylph**, our Java SNES emulator.

## Goal

A **game-agnostic** emulator and agent toolkit. An LLM starts knowing nothing
about a game and maps out:
- RAM variables, routines and game modes
- text, maps, graphics and music

The result is a **verified knowledge base** that feeds three things:
- the agent's observations ([05](05-agent-interface.md))
- the disassembly
- the readable Java port

For Secret of Mana, this automates **phase 1**, the slowest phase.

## What "learning" means

The model's weights don't change. "Learning" means building an **external,
verified knowledge base** (plus notes and procedures), which the harness loads
back into the model's context.

**Principles:**
1. Code does the counting: diffs, searches, statistics. The LLM supplies the
   meaning: it forms hypotheses, designs experiments, and names things.
2. Nothing becomes `confirmed` without evidence, meaning an experiment that can
   be re-run.
3. The knowledge base stores **facts and addresses, not game content**. Text
   and graphics dumps are regenerated locally from the user's ROM.
4. A person reviews entries before they're used to name code in the port.

## What the emulator sees in any game

None of this needs knowledge of the specific game.

| Source | What it gives you |
|---|---|
| Sprite table (OAM) | Each sprite's position, tile, palette, size and priority, grouped into on-screen objects |
| PPU registers and video memory | Background mode, scroll position (the camera), tile layouts, which layers changed |
| DMA log | What got copied where: ROM → RAM → video memory, palettes, sprite table |
| Sound ports | Music and sound-effect commands |
| CPU | Traces with the 8/16-bit mode of each instruction, a code-vs-data log, the call graph, coverage per routine |
| RAM activity | Counters, timers, bytes that react to each button |
| Framebuffer | Screenshots, so vision models can read text before anyone has decoded its encoding |

## Experiment toolkit

| Technique | How it works | What it finds |
|---|---|---|
| RAM search | Take a snapshot, act, then keep bytes that went up, went down or stayed the same (8/16-bit, signed or unsigned). Repeat from save states. | Positions, HP, money, current map |
| A/B runs | Same save state, two different inputs; compare RAM, video memory and sprites | What an action changes |
| Poke and watch | Write a guessed value and see what changes on screen, in the sprite table, or in behavior | Confirms what a value means |
| Trace diff | Run with and without an event, then compare which routines executed | The code responsible for that event |
| Read/write watch | Report who reads or writes an address (instruction address and routine) | Which part of the game owns a variable |
| Relative search + OCR | Read a word on screen, then search the ROM for byte runs with the same spacing between letters | The text encoding and its character table |
| Call game code | Set registers and RAM, run a single routine in the emulator, read the results | Use the game's own decompressor or text decoder on its data |

## Built-in procedures (one tool call each)

Running a whole procedure inside the harness keeps the number of tool calls
down.

| Procedure | Steps | Output |
|---|---|---|
| `find_variable(description, actions)` | A/B runs and RAM-search filters from a save state; poke the top candidates to confirm | Candidates with evidence |
| `find_text_encoding()` | OCR a word on screen → relative search → guess a character table → decode nearby bytes → watch what reads them to find the script pointers and the compression dictionary | Character table, script pointers, DTE dictionary |
| `find_game_mode()` | Look for bytes with few distinct values that change when the screen changes, and a jump table in the main loop indexed by them | Game-mode variable and list of modes |
| `find_object_table()` | Trace the sprite-table buffer back to the routine that fills it → object slots → match fields to sprite positions | Layout of entity records |
| `find_routine_for(event)` | Trace diff with and without the event, ranked by how specific each routine is to it | Candidate routines to name |
| `map_level_format()` | Trace ROM reads after room transitions; find the decompressor; run it on every pointer in the table | Map data format and a catalog of maps |
| `dump_text()` | Decode every script with the confirmed character table, or by calling the game's own decoder | Local text dump (gitignored) |

### Worked example: the hero's X position

1. From a save state, hold Right for 20 frames and note which bytes went up.
2. Load the state and hold Left: note which went down. Load again and stand
   still: note which didn't change.
3. That leaves a few candidates. Add 16 to one; if the hero sprite moves 16
   pixels right (the sprite table confirms it), that's the one.
4. It's saved as `hero[0].x`, marked confirmed, with the experiment as evidence.

### Worked example: text

1. OCR reads "Potos" in a dialogue box.
2. Relative search finds byte runs in the ROM with the same spacing between
   letters.
3. Guess the table offset and decode the surrounding bytes. A readable sentence
   confirms it.
4. Watching who reads those bytes reveals the script pointer and the code that
   draws text. Single bytes that expand to two letters reveal the DTE
   dictionary, which SoM uses.
5. Dialogue now appears as plain text in `observe()`.

## Knowledge base

Discoveries go into a knowledge base for each game:
- TOML files for the facts
- append-only JSON Lines files for the evidence and the change history
- Markdown notes
- a generated SQLite index

Agents read and write it through `sylph_kb`. An entry needs evidence before it
can be confirmed, and rejected guesses are kept. Entries marked `observe = true`
show up in `observe()`, so Sylph becomes game-aware without game-specific code.

The full format is in [08](08-knowledge-format.md).

## The loop

```mermaid
flowchart LR
    E["Explore / play"] --> N["Notice something"]
    N --> H["Form a hypothesis"]
    H --> X["Run an experiment"]
    X --> V{"Verified?"}
    V -->|yes| K["Knowledge base"]
    V -->|no| H
    K --> O["Richer observations"]
    O --> E
    K --> C["Coverage goals from code that never ran"]
    C --> E
```

The code/data logger shows which code has never run. That gives the agent
concrete exploration goals, like "try every ring-menu option" or "cast each
spell once".

## Grading

Discovery quality is measured on games where ground-truth symbols and scripts are known:

| Metric | Our homebrew (we have the source) | ALttP practice run (jpdasm / zelda3) |
|---|---|---|
| Variables: precision and recall of confirmed entries | vs. source | vs. disassembly labels |
| Entries wrongly marked confirmed | must be 0 | must be 0 |
| Routine boundaries found | vs. source | vs. disassembly |
| Text decoding accuracy | vs. source strings | vs. the known script |

## Architecture

- **`MachineBackend`** is a console-neutral interface:
  - memory regions, with read and write
  - CPU trace and watch hooks, plus the code/data log
  - video layers, sprites and audio events
  - save/load state, and step
- **Main backend:** Sylph's core (`sylph-core`). It gives the deepest access,
  exact determinism, and the ability to call single game routines.
- **Prototype backends,** useful before Sylph's core exists:
  - [Cartograph](https://github.com/chriskearney/cartograph): pure Java,
    GPL-3.0, built for agents. Run it as a separate process over its
    JSON-per-line protocol, so its license doesn't affect our code.
  - an existing Mesen 2 MCP add-on

  Installing either should follow your environment's standard third-party
  software policy and the tool's license terms.
- The **`sylph-discovery`** module holds experiments, procedures, the knowledge base
  and exporters. It's exposed through the same MCP server as the agent tools
  ([05](05-agent-interface.md)).
- Because the backend interface is console-neutral, NES or Game Boy backends
  can plug in later.

## Prior art (checked 2026-11-06)

| Project | What it does | License |
|---|---|---|
| [chriskearney/cartograph](https://github.com/chriskearney/cartograph) | **Closest to Sylph.** Clean-room, pure-Java SNES emulator built for agents and reverse engineering: JSON-per-line protocol, value search, watches with conditions, logpoints, DMA source log, layer toggles, frame hashes, save states, desktop debugging app. Runs NBA Jam; no hi-res, offset-per-tile modes or add-on chips yet. | GPL-3.0-or-later |
| [paulomanrique/mesen-for-ai](https://github.com/paulomanrique/mesen-for-ai) | MCP server for running Mesen headless: frame stepping, watches, breakpoints, code/data logger, traces, frame export | GPL-3.0 |
| [Hoshiruna/Mesen2-Expanded](https://github.com/Hoshiruna/Mesen2-Expanded), [crlsh/mesen-mcp](https://github.com/crlsh/mesen-mcp) | Mesen 2 forks with MCP servers | GPL-3.0 |
| [dmang-dev/mcp-bizhawk](https://github.com/dmang-dev/mcp-bizhawk) | MCP server for BizHawk (many consoles) | MIT |
| [drhelius/Gearboy](https://github.com/drhelius/Gearboy) and sibling emulators | Emulators and debuggers with built-in MCP servers (Game Boy, Master System, PC Engine, ...) | GPL-3.0 |
| [k0b3n4irb/luna](https://github.com/k0b3n4irb/luna) | SNES emulator in Rust built for AI use: GUI debugger, headless command line, MCP server | MPL-2.0 |
| [getanirao/ghidra-bizhawk-mcp](https://github.com/getanirao/ghidra-bizhawk-mcp) | One MCP server combining Ghidra's static analysis with BizHawk live emulation | Apache-2.0 |
| [LaurieWired/GhidraMCP](https://github.com/LaurieWired/GhidraMCP) | MCP server for Ghidra | Apache-2.0 |

From the READMEs I skimmed, these expose debugger functions. I didn't see the
"learn the game" layer: ready-made experiment procedures plus a verified
knowledge base that feeds back into observations. That's the part worth
building.

## Limits

- **The LLM will mislabel things.** That's why there are evidence
  requirements, statuses and human review.
- **Small pixel fonts are hard to OCR.** Once the mapping from font tiles to
  characters is learned, read text straight from video memory instead.
- **Complex logic still means reading disassembly.** That includes AI routines
  and complicated data formats; trace diffs narrow it down.
- **Tool-call volume and cost.** Use built-in procedures, batch experiments,
  and run emulator instances in parallel.
- **Copyright.** ROM dumps and save states are user-supplied game content: keep
  them local and gitignored.
