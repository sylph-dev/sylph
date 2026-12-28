# Sylph — Deterministic SNES Emulator, Agent Harness & Game Discovery Suite

**Sylph** is a pure-Java 17, deterministic Super Famicom (SNES) emulator, research workbench, 60 FPS web Play Mode viewer, and self-describing LLM agent suite (`sylph-*`).

- **Zero external runtime dependencies** — builds and runs on any standard JDK 17+ toolchain.
- **Bit-exact determinism** — fixed power-on RAM, save/load/rewind/fork state hashing, and lock-free viewer sampling with zero emulation drift.
- **35 built-in agent tools + droppable Java plugins** — identical tool set over HTTP RPC, stdio MCP JSON-RPC 2.0, and interactive JSON-Lines CLI.
- **60 FPS Live Web Workbench & Play Mode (`?view=play`)** — lossless Indexed-8 + XOR-delta + LZ4 streaming with 32,040 Hz stereo S-DSP audio, chromeless `?embed=1` iframe mode + `postMessage` bridge, Gameplay Video/GIF89a Recorder, on-demand Reload / Swap ROM modal, Click-to-Inspect PPU/OAM/VRAM/ROM/Code/Audio tabs, and ergonomic keyboard controls.

> **AI / LLM Agents — Start Here (Zero Source Code Needed):**
> - Read **[AGENTS.md](AGENTS.md)** for the 5-step autonomous discovery & playthrough workflow, Python HTTP helper, address/timeline/condition rules, turbo + plugin notes, and the 35-tool directory.
> - Read **[docs/11-tool-reference.md](docs/11-tool-reference.md)** for the complete 1:1 parameter, `op` enum, and return-key reference for all 35 tools.
> - Read **[docs/12-plugins.md](docs/12-plugins.md)** (Plugin API), **[docs/13-simulation-and-expressions.md](docs/13-simulation-and-expressions.md)** (Expressions, Timelines & `SimEngine` v2), **[docs/14-http-and-mcp-api.md](docs/14-http-and-mcp-api.md)** (HTTP, Auth, Play Mode Stream, SSE & MCP Wire Protocols), and **[docs/15-mod-testing-harness.md](docs/15-mod-testing-harness.md)** (In-Process Mod Unit Testing Harness `sylph.harness`).
> - Or query Sylph directly at runtime via `./sylph help [tool|topic]`, `GET /api/help`, or `{"tool": "sylph_help", "args": {}}`.

## Requirements

- **JDK 17 or newer** (`javac`, `jar`, `java`). Bytecode always targets `--release 17`.
- Standard POSIX shell (`bash`). No Gradle or Maven installation is required to build, test, or stage local Maven artifacts.

## Quick Start

```bash
# Build all modules (JDK 17 bytecode via --release 17, atomic jar packaging) and compile tests
./build.sh

# Run the end-to-end verification test suite (28 suites)
./sylph test

# Print build version and built-in CLI & agent tool documentation
./sylph version
./sylph help
./sylph help sylph_rom_map
./sylph help timelines_and_conditions

# Install io.github.sylph-dev:{sylph,sylph-core,sylph-plugin-api} into ~/.m2/repository (no mvn required)
./scripts/publish-local.sh

# Inspect SNES cartridge header, mapper, checksum & reset/NMI vectors
./sylph probe /path/to/game.sfc

# Run Frame-0 static call-graph, 8-codec SNES compression & BRR/GFX pre-scan (<250 ms)
./sylph prescan /path/to/game.sfc [--kb-dir kb/<slug>] [--dry-run]

# Run autonomous scientific discovery on the built-in calibration homebrew ROM (or any ROM)
./sylph discover [/path/to/game.sfc] [--kb-dir kb/homebrew-quest] [--answer-key homebrew/answer-key.toml]

# Launch the Live Web Workbench & HTTP Agent Server (binds 127.0.0.1 by default).
# Open http://127.0.0.1:9999/ for Workbench or http://127.0.0.1:9999/?view=play for 60 FPS Play Mode.
# Non-loopback --host requires --password (and --public-origin https://... behind a reverse proxy).
./sylph serve /path/to/game.sfc --web-port 9999 --web-fps 60 --prescan [--host 127.0.0.1] [--password secret] [--public-origin https://...] [--patch mod.bps] [--sram save.srm | --persist-sram] [--render auto|always] [--trace full|off] [--no-plugins]

# Scaffold / build / list Java plugins (tools + web panels)
./sylph plugin new mygame --kb <slug> && ./sylph plugin build kb/<slug>/plugins/mygame

# Launch the stdio MCP JSON-RPC 2.0 server (or interactive JSON-lines CLI)
./sylph mcp /path/to/game.sfc --prescan [--web --web-port 8765]
./sylph cli /path/to/game.sfc --prescan [--web --web-port 8765]
```

### Play Mode Controls (`?view=play`)

| Action | Default Keys |
| :--- | :--- |
| **D-Pad** | `E` (Up), `S` (Left), `D` (Down), `F` (Right) |
| **Face Buttons** | `I` (X), `J` (Y), `K` (B), `L` (A) |
| **Shoulders** | `A` (L), `;` (R) |
| **System** | `V` (Select), `N` (Start) |

## Using Sylph as a Java 17 Library

Install locally via `./scripts/publish-local.sh` (or consume from [GitHub Packages](https://github.com/sylph-dev/sylph/packages) / [GitHub Releases](https://github.com/sylph-dev/sylph/releases)):

- Runtime & debugger/probe API: `io.github.sylph-dev:sylph:0.3.0` (`build/sylph.jar`)
- Standalone headless emulation core (`java.base` only): `io.github.sylph-dev:sylph-core:0.3.0` (`build/sylph-core.jar`)
- Isolated plugin SPI: `io.github.sylph-dev:sylph-plugin-api:0.3.0` (`build/sylph-plugin-api.jar`)

```java
// Instruction-level differential probe example (zero external server required)
Snes snes = new Snes();
snes.loadRom(Files.readAllBytes(Path.of("/path/to/game.sfc")));
try (ExecSession probe = ExecSession.fromState(snes, Files.readAllBytes(Path.of("checkpoint.state")))) {
  probe.setJournaling(true);
  RunResult hit = probe.run(RunSpec.create().atOpcode(0x02).maxFrames(60)); // stop before COP
  probe.journal().clear();
  RunResult ret = probe.run(RunSpec.create().stepOver().maxInstructions(500_000));
  Map<Integer, int[]> netWram = probe.journal().netWramChanges(
      e -> e.context() == InterruptTracker.Context.MAIN, ret.minSp() + 1, ret.entrySp());
}
```

See [plugins/examples/hello/](plugins/examples/hello/README.md) and [.agents/skills/sylph-exec-probe/](.agents/skills/sylph-exec-probe/SKILL.md) for runnable plugin and probe examples.

## Directory Layout

| Directory / File | Description |
| :--- | :--- |
| [AGENTS.md](AGENTS.md) | Primary autonomous agent playbook — workflows, conventions, turbo/plugins, and tool quick reference |
| [docs/](docs/README.md) | Architecture, [11-tool-reference.md](docs/11-tool-reference.md), KB format, Web Workbench, Play Mode, mod testing harness, and tracing/analysis guides |
| `sylph-plugin-api/` | Public plugin API (`sylph.plugin`: `SylphPlugin`, `PluginTool`, `PluginPanel`, `Panels`, `PluginContext`, `ProbeSession`) — the only classes plugin jars can see ([docs/12-plugins.md](docs/12-plugins.md)) |
| `plugins/` | Global plugin jars + [examples/hello](plugins/examples/hello/README.md) reference plugin source |
| `sylph-core/` | Deterministic 65C816 CPU, PPU scanline renderer, SPC700/S-DSP, DMA/HDMA, LoROM/HiROM/ExHiROM cartridge mappers, save states, and `SylphVersion` |
| `sylph-debug/` | `DebugTracer` with persistent CDL (`world/cdl.bin`), bidirectional xrefs, call-graph tracker, DMA + CPU->VRAM/CGRAM + `$2180` WRAM provenance, and indexed struct/array detector; `HookBus` and `sylph.debug.exec` (`ExecSession`, write/I/O journal) behind `sylph_probe` |
| `sylph-agent/` | Self-documented `ToolCatalog`, `RomPrescanner` (static 65C816 + 8 SNES compression codecs + BRR/SNESMOD + split ptr tables), `PointerTableFinder`, in-process Mod Unit Testing Harness (`sylph.harness`), MCP server, JSON-Lines CLI, compiled expression engine (`ExprEvaluator`), parallel `sylph_sim` v2 branch engine (`SimEngine`), `sylph_plan` beam search, `sylph_decompile`, and `sylph_extract` |
| `sylph-discovery/` | Autonomous scientific discovery pipeline, TOML/JSONL Knowledge Base (`KnowledgeBase`), and ground-truth grader |
| `sylph-web/` | Low-priority `ViewerTap`, 60 FPS Human Play Mode (`?view=play`, Indexed-8 + XOR-delta + LZ4 + stereo S-DSP audio), multi-tab Live Web Workbench (`Screen + Click-to-Inspect`, `OAM & Sprites`, `VRAM & Palettes`, `ROM Map`, `Code & Xrefs`, `Audio & DSP`), and `/api/tool` & `/api/help` |
| `kb/` | Persistent per-game Knowledge Bases (`world/rom_map.toml`, `state/memory.toml`, `code/routines.toml`, optional per-game plugins) |
| `homebrew/` | Calibration test ROM generator (`HomebrewRomBuilder`) |
| `tools/` | Main CLI entry point (`SylphMain`) and cartridge header/vector analyzer (`RomProbe`) |
| `tests/` | End-to-end verification suite (`SylphTestSuite`, 28 test suites) |
