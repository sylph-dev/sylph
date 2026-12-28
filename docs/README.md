# Sylph Documentation

Design and authoritative reference documentation for **Sylph**, the deterministic Java SNES emulator, research workbench, and LLM agent suite.

> **Operating Sylph as an AI Agent?**
> Start with **[../AGENTS.md](../AGENTS.md)** and **[11 – Complete Tool, CLI & HTTP API Reference](11-tool-reference.md)** (or run `./sylph help` / call `sylph_help`). You never need to inspect Java source code to use any Sylph feature.

## Contents

| Document | Topic |
| :--- | :--- |
| **[../AGENTS.md](../AGENTS.md)** | **Autonomous Agent Playbook:** Transports, 5-step discovery/playthrough workflow, inclusive range & taint rules, and tool directory |
| **[11 – Complete Tool, CLI & HTTP API Reference](11-tool-reference.md)** | **Authoritative 1:1 Reference:** Every CLI subcommand, HTTP endpoint, and all Sylph tools (`op` enums, parameters, defaults, aliases, and JSON return keys) |
| [05 – Agent Interface](05-agent-interface.md) | `sylph-agent`: deterministic frame-stepping, control layers, SNES input rules, and hardware observations |
| [06 – Game Discovery](06-game-discovery.md) | `sylph-discovery`: autonomous scientific discovery experiments, built-in procedures, knowledge base loop, and grading |
| [07 – Sylph I/O (Design History)](07-sylph-io.md) | Original architectural rationale for Play vs. Examine modes, transports, input timelines, and conditions (see [11-tool-reference.md](11-tool-reference.md) for live tool names) |
| [08 – Knowledge Format](08-knowledge-format.md) | Persistent `kb/<game>/` format: TOML facts (`memory.toml`, `rom_map.toml`, `routines.toml`), `cdl.bin`, JSONL evidence, and exports |
| [09 – Web Viewer & Workbench](09-web-viewer.md) | `sylph-web`: low-priority `ViewerTap`, 60 FPS Play Mode (`?view=play`), Server-Sent Events, multi-tab PPU/OAM/VRAM/ROM/Code/Audio inspector, Click-to-Inspect, and Checkpoint Bar |
| [10 – Advanced Analysis & Pre-Scan Tools](10-advanced-analysis.md) | Frame-0 `sylph_prescan` (static 65C816 + 8 SNES compression codecs + BRR/SNESMOD), persistent CDL, `sylph_map`, `sylph_plan`, `sylph_decompile`, `sylph_extract`, and `sylph_structs` |
| [12 – Plugins: Game Tools & Web Panels](12-plugins.md) | Complete Plugin SPI (`sylph.plugin.*`): `SylphPlugin`, `PluginContext`, `PluginTool`, `PluginPanel`, `Panels`, `Schema`, `Capabilities`, `SimRequest`/`SimResult`/`BranchView`, `META-INF/services`, and compilation |
| [13 – Simulation Engine, Expressions & Timelines](13-simulation-and-expressions.md) | Full `ExprEvaluator` grammar, `ConditionEvaluator` predicates, `TimelineParser` DSL, and `SimEngine` v1/v2 parallel branching & tree search |
| [14 – HTTP, Auth, SSE, JSON-Lines & MCP Wire API](14-http-and-mcp-api.md) | Authoritative transport & authentication specs (`POST /api/tool`, `GET /api/status`, `GET /events`, `/login`, MCP JSON-RPC 2.0, JSON-Lines CLI) |
| [15 – Mod Unit Testing Harness](15-mod-testing-harness.md) | Pure-Java 17 `sylph.harness` API (`SylphTestHarness`, `LockstepSession`, `ProbeResult`, `SweepSpec`) |
