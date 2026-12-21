# 12 – Sylph Java Plugin API & SPI Reference

Sylph supports loadable **Java plugins** per game (`kb/<slug>/plugins/*.jar`) or globally (`plugins/*.jar`). A plugin contributes:
- **Custom Agent Tools** (`plugin_<id>_<tool>`, also callable as `<id>.<tool>` and `plugin.<id>.<tool>`) over HTTP, MCP, and JSON-Lines CLI.
- **Lean Live Web-Console Panels** (HUD strip gauges and opt-in dock cards) rendered server-side without plugin HTML/JavaScript.

---

## 1. Directory Layout & SPI Wiring

```text
plugins/*.jar                        Global plugin jars (auto-loaded at startup unless --no-plugins)
plugins/examples/hello/              Minimal reference plugin source (not auto-loaded)
kb/<slug>/plugins/*.jar              Per-game plugin jars (auto-loaded for that game)
kb/<slug>/plugins/<id>/
  ├── plugin.properties              Optional metadata: id=<id>, main=<fqcn>
  ├── src/**/<Plugin>.java           Java sources compiled against build/sylph-plugin-api.jar only
  ├── resources/**                   Optional non-code resources bundled into the jar
  └── data/                          Persistent plugin storage returned by PluginContext.dataDir()
build/sylph-plugin-api.jar           Public API jar — the ONLY non-JDK classes plugins can link
build/plugin-cache/                  Shadow-copied jars used by URLClassLoader for hot reload
```

### `META-INF/services/sylph.plugin.SylphPlugin`
`PluginBuilder` generates a standard Java `ServiceLoader` entry automatically (`META-INF/services/sylph.plugin.SylphPlugin`) containing the fully qualified `SylphPlugin` class name (either from `plugin.properties` `main=` or auto-detected by scanning compiled classes). Manual jar builds must include this file (or `plugin.properties` with `main=...`).

---

## 2. Building & Hot-Reloading Plugins

### Option A: In-Process from an Agent or CLI (Zero External Build Setup)
```python
call("sylph_plugin", op="new", id="mygame")     # Scaffolds kb/<slug>/plugins/mygame/
# Edit kb/<slug>/plugins/mygame/src/sylph/plugins/mygame/MygamePlugin.java
call("sylph_plugin", op="build", dir="mygame") # In-process javac -> mygame.jar -> hot-loads immediately
```
CLI equivalents:
```bash
./sylph plugin new mygame --kb <slug>          # or --global -> plugins/mygame/
./sylph plugin build kb/<slug>/plugins/mygame  # compiles against build/sylph-plugin-api.jar -> mygame.jar
./sylph plugin list --kb <slug>
```

### Option B: Manual Compilation (`javac` + `jar`)
```bash
mkdir -p /tmp/myplugin_out/META-INF/services
javac -encoding UTF-8 -cp build/sylph-plugin-api.jar -d /tmp/myplugin_out \
  kb/<slug>/plugins/mygame/src/**/*.java
echo "sylph.plugins.mygame.MygamePlugin" > /tmp/myplugin_out/META-INF/services/sylph.plugin.SylphPlugin
jar --create --file kb/<slug>/plugins/mygame.jar -C /tmp/myplugin_out .
```

---

## 3. Complete Public API (`package sylph.plugin`)

### 3.1 `SylphPlugin` Interface
| Method | Required | Default | Description |
| :--- | :--- | :--- | :--- |
| `String id()` | Yes | — | Unique plugin ID matching `[a-z0-9]{1,24}`. Tools become `plugin_<id>_<name>`. |
| `String version()` | No | `"0.1.0"` | Semantic version string. |
| `String description()` | No | `""` | Human/agent summary. |
| `Set<String> capabilities()` | No | `{READ, STEP, STATE}` | Capabilities requested from `Capabilities`. |
| `void onLoad(PluginContext ctx) throws Exception` | No | no-op | Lifecycle hook invoked once after instantiation, before `tools()` and `panels()` are queried. |
| `List<PluginTool> tools()` | Yes | — | Returns agent-callable tools exposed by this plugin. |
| `List<PluginPanel> panels()` | No | `List.of()` | Returns live web-console panels. |
| `void onUnload()` | No | no-op | Lifecycle hook called before unload / hot reload / shutdown and closing the `URLClassLoader`. |

### 3.2 `Capabilities` Constants
| Constant | Value | Grants Access To |
| :--- | :--- | :--- |
| `Capabilities.READ` | `"read"` | Memory reads (`read8`/`16`/`24`, `readWram`, `readRom`), `symbols()`, `evaluate`, `value`, `observe`, `disasm`, `rom_map`. Always granted. |
| `Capabilities.STEP` | `"step"` | `sylph_step`, `sylph_run_until`, `sylph_sim`, `sylph_plan`, `sylph_perf` (`set`), and `PluginContext.simulate(...)`. |
| `Capabilities.STATE` | `"state"` | `sylph_state` (`save`, `load`, `rewind`, `scrub`, `fork`, `switch`, `delete`, etc.) and `SimRequest.fromSlot(...)` / `commit_handle`. |
| `Capabilities.KB` | `"kb"` | Mutating `sylph_kb`, `sylph_rom_map` (`annotate`/`remove`/`save`), `sylph_text` (`configure`), `sylph_extract`, `sylph_export_java`. |
| `Capabilities.WRITE` | `"write"` | `sylph_poke`, `sylph_cmd`, `sylph_mode` (`examine`). **Marks the session `tainted: true`.** |
| `Capabilities.PROBE` | `"probe"` | `PluginContext.openProbe()` / `openProbe(slot)` and `sylph_probe`: instruction-level execution probes on **private forks** (never touch or taint the live session). Not granted by default; declare it in `capabilities()`. |

### 3.3 `PluginContext` Handle
| Method | Description |
| :--- | :--- |
| `String pluginId()` | Loaded plugin ID. |
| `String gameSlug()` | Active KB slug (e.g. `seventh_saga`). |
| `String romTitle()` | Internal SNES cartridge header title. |
| `String romSha256()` | SHA-256 hex digest of header-stripped physical ROM. |
| `Path dataDir()` | Creates (if needed) and returns `kb/<slug>/plugins/<id>/data/` (or `plugins/<id>/data/`). |
| `Map<String, Object> call(String tool, Map<String, Object> args)` | Executes any built-in or plugin tool **in-process** with capability, read-only panel guard, and cancellation enforcement. Throws `SecurityException` or `PluginCancelledException`. |
| `int frame()` | Current emulator frame counter. |
| `int read8(int busAddr)` | Side-effect-free 8-bit 24-bit bus read (e.g. `0x7E1DD5`). |
| `int read16(int busAddr)` | Side-effect-free little-endian 16-bit read. |
| `int read24(int busAddr)` | Side-effect-free little-endian 24-bit read. |
| `byte[] readWram(int offset, int length)` | Copy of `length` bytes from 128 KB WRAM starting at `offset` (`0..0x1FFFF`). |
| `byte[] readRom(int romOffset, int length)` | Copy of physical ROM bytes starting at linear offset `romOffset`. |
| `int physicalRomSize()` | Size in bytes of the physical ROM dump (mirror banks excluded). |
| `int romOffsetOf(int busAddr)` | Maps a 24-bit SNES bus address to a physical ROM offset, or `-1`. |
| `Map<String, Integer> symbols()` | Snapshot of scalar KB symbols (`name -> current integer value`). |
| `boolean evaluate(String condition)` | Evaluates any Sylph expression/condition against live machine state. |
| `long value(String expr)` | Evaluates any numeric Sylph expression against live state (`"ram16(0x7E1DD5) - 3"`). |
| `SimResult simulate(SimRequest request)` | Typed `sylph_sim` v2 parallel branch search (requires `STEP`, plus `STATE` for `fromSlot`). Honors cancellation & `_timeout_s`. |
| `ProbeSession openProbe()` | Instruction-level probe on a private fork of the live state (requires `PROBE`; tool handlers only, refused in panel renderers; max 16 open per plugin, closed automatically on unload / reload). See §3.7. |
| `ProbeSession openProbe(String slot)` | Same, loaded from a saved slot (persistent or `tmp:`), e.g. `openProbe("07_town")`. |
| `boolean tainted()` | True if session was tainted by memory writes. |
| `void log(String message)` | Appends to plugin log buffer (`sylph_plugin(op="logs")`, `GET /api/plugins/logs`, returned in `plugin_log`). |
| `boolean isCancelled()` | True if `POST /api/cancel` or `_timeout_s` triggered. |
| `void checkCancelled()` | Throws `PluginCancelledException` (`RuntimeException`, `serialVersionUID = 1L`) when cancelled. Call inside long loops. |
| `String encodePng(int[] argb, int width, int height)` | Encodes `0xAARRGGBB` pixel buffer to base64 PNG for `Panels.image(...)`. |

### 3.4 `PluginTool` & `Schema`
```java
PluginTool.of("status", "One-line summary",
    Schema.object(
        List.of("target"),
        "target", Schema.prop("string", "Target name"),
        "max_frames", Schema.prop("integer", 600, "Max frames")),
    args -> Map.of("frame", ctx.frame()))
```
- `PluginTool(String name, String summary, Map<String, Object> inputSchema, Handler handler)`:
  - `name` must match `[a-z0-9_]{1,40}`.
  - `inputSchema` is defensively copied into an unmodifiable map.
  - Factories: `PluginTool.of(name, summary, handler)` and `PluginTool.of(name, summary, inputSchema, handler)`.
- `Schema`:
  - `Schema.object(Object... namePropPairs)` -> unmodifiable `{"type": "object", "properties": {...}}`.
  - `Schema.object(List<String> required, Object... namePropPairs)` -> adds `"required": [...]`.
  - `Schema.prop(String type, String description)` and `Schema.prop(String type, Object defaultValue, String description)`.

### 3.5 `PluginPanel` & `Panels` (Read-Only Web UI Widgets)
Panel renderers execute on the emulation thread when visible and sampled (`refreshMs >= 200`), and **forbid any non-`READ` tool call** via `SecurityException`.
- `PluginPanel(String id, String title, Slot slot, boolean defaultVisible, int refreshMs, Renderer renderer)`:
  - `id` matches `[a-z0-9_]{1,32}`. `Slot` is `HUD` or `CARD`.
  - `PluginPanel.hud(id, title, renderer)`: defaults `Slot.HUD`, `defaultVisible=true`, `refreshMs=500`.
  - `PluginPanel.card(id, title, renderer)`: defaults `Slot.CARD`, `defaultVisible=false`, `refreshMs=1000`.
  - Chainers: `.withRefreshMs(int ms)`, `.withDefaultVisible(boolean visible)`.
- `Panels` static builders (all return immutable maps/lists; `kv`/`badges` enforce even-length pairs):
  - `Panels.panel(Object... sections)` / `Panels.panelWithSubtitle(String subtitle, Object... sections)`
  - `Panels.bar(String label, long value, long max, String color)` (`green|blue|red|amber|cyan|teal|purple|gray|lime|orange` or CSS color)
  - `Panels.bars(Map<String, Object>... bars)` / `Panels.bars(List<Map<String, Object>> bars)`
  - `Panels.kv(Object... keyValuePairs)` / `Panels.kv(Map<String, ?> values)`
  - `Panels.table(List<String> headers, List<? extends List<?>> rows)`
  - `Panels.badges(Object... textColorPairs)`
  - `Panels.text(String text)` / `Panels.text(String text, boolean mono)`
  - `Panels.image(String pngBase64, int width, int height, String caption, List<Map<String, Object>> markers)` + `Panels.marker(int x, int y, String label, String color)`
  - `Panels.action(String label, String tool, Map<String, Object> args)` + `Panels.actions(Map<String, Object>... actions)` / `Panels.actions(List<Map<String, Object>> actions)`

### 3.6 Typed Parallel Search: `SimRequest`, `SimResult`, `SimBranch`, `BranchView`
```java
SimResult r = ctx.simulate(SimRequest.create()
    .generate("-*{w}, (Left*24, Right*24)*20", Map.of("w", "0..7"))
    .until("sys.battle_mode == 2").maxFrames(1200).then("-*60")
    .probe("e2", "ram8(0x7E1F01)")
    .acceptIf(b -> b.probe("e2") == 87)
    .scoreBy(b -> -b.framesRun())
    .commit("best").commitMode("load"));
```
- **`SimRequest` builders:** `SimRequest.create()`, `SimRequest.candidates(List<String> | String...)`, `.add(timeline)`, `.generate(template, vars [, mode, count, seed])`, `.until(cond)`, `.abortIf(cond)`, `.then(timeline)`, `.maxFrames(n)`, `.probe(name, expr)`, `.probeBytes(name, busAddr, len)`, `.probeAtMatch(name, expr)`, `.accept(expr)`, `.acceptIf(Predicate<BranchView>)`, `.score(expr)`, `.scoreBy(ToDoubleFunction<BranchView>)`, `.minimize()`, `.commit(policy)`, `.commitIndex(i)`, `.commitMode("load"|"replay")` *(plugins default to `"load"`)*, `.stopOnFirstAccept()`, `.workers(n)`, `.withSymbols()`, `.keepHandles(max)`, `.fromSlot(slot)`, `.fromHandle(handle)`, `.paceMs(ms)`, `.arg(key, val)`, `.toArgs()`.
- **`BranchView` (passed to worker-thread callbacks — keep pure, do NOT call `ctx`):** `index()`, `timeline()`, `framesRun()`, `matched()`, `aborted()`, `probe(name)`, `hasProbe(name)`, `read8(busAddr)`, `read16(busAddr)`, `evaluate(expr)`, `value(expr)`.
- **`SimResult` (immutable):** `branches()`, `evaluated()`, `acceptedCount()`, `bestIndex()`, `committedIndex()`, `commitVerified()`, `frame()`, `raw()`, plus helpers `committed()`, `best()`, `byIndex(int)`.
- **`SimBranch` (immutable):** `index()`, `timeline()`, `framesRun()`, `matched()`, `aborted()`, `accepted()`, `score()`, `stateHash()`, `sameAs()`, `handle()`, `probes()`, `hasProbe(name)`, `probe(name)`.

### 3.7 Instruction-Level Probes (`probe` capability)
A `ProbeSession` is a private copy of the machine that you drive one instruction at a time. It is built for **differential verification**: run the real ROM code for one unit of work (a script opcode, an AI tick, a physics step), capture its exact effect, and compare it with your re-implementation. Nothing a probe does reaches the live session, so `tainted()` never changes.

```java
// capabilities(): Set.of(Capabilities.READ, Capabilities.PROBE)
try (ProbeSession p = ctx.openProbe("07_town")) {          // or ctx.openProbe() for the live state
  p.setJournal(true, true);                                // journal WRAM/I/O writes + I/O reads
  for (int i = 0; i < 1000; i++) {
    ProbeResult at = p.run(ProbeStop.create().atOpcode(0x02).maxFrames(60)); // stop BEFORE a COP
    if (!"opcode".equals(at.reason())) break;
    byte[] before = p.readWram(0, 0x20000);
    Map<String, Object> regs = p.cpu();                    // {pc, pc24, a, x, y, sp, dp, db, pb, p, e, ...}
    p.clearJournal();
    ProbeResult ret = p.run(ProbeStop.create().stepOver()); // run the handler to its return
    boolean yielded = ret.sp() == ret.entrySp() + 3;       // PLA;PLA;RTL coroutine yield vs RTI (sp == entrySp)
    Map<Integer, int[]> net = p.netWramChanges(true);      // wramIndex -> {old, new}; stack scratch excluded
    // ... run your implementation on (before, regs) and compare with net / ret.cpu() / yielded ...
    ctx.checkCancelled();
  }
}
```

- **`ProbeSession`** (`AutoCloseable`): `label()` (`"live"` or `"slot:<name>"`), `frame()`, `instructions()`, `cpu()` / `setCpu(Map)` (keys `a x y sp pc pb db dp p e`; `pc` may be 24-bit; clears WAI/STP), `read8` / `read16` / `readWram`, `write8` / `writeWram` (fork only), `run(ProbeStop)`, `step(n)`, `runFrames(n)`, `setJournal(enabled, ioReads)`, `journal()`, `clearJournal()`, `journalOverflowed()`, `netWramChanges(excludeStack)`, `snapshot()` / `restore(ProbeSnapshot)`, `stateHash()`, `disassemble(busAddr, count)`, `close()`.
- **`ProbeStop`** builder: `ProbeStop.create()`, `.atPc(int... pc24)`, `.atOpcode(int... op)` (both stop *before* executing), `.stepOver()`, `.stepOut()`, `.untilReturn()` (step-over for calls, else step-out), `.maxInstructions(n)` (default safety cap 200M), `.maxFrames(n)`, `.joypad(mask)` (controller layout B=bit0, Y=1, Select=2, Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10, R=11), `.toArgs()` (the equivalent `sylph_probe` `run` arguments). Breakpoints are checked after each executed instruction, so a run always makes progress.
- **`ProbeResult`** (record): `reason()` (`pc`, `opcode`, `returned`, `stepped`, `frames`, `instructions`, `stopped`), `instructions()`, `framesRun()`, `pc24()` and `opcode()` of the next instruction, `sp()`, `entrySp()`, `minSp()`, `returnOpcode()` (`0x40` RTI, `0x60` RTS, `0x6B` RTL, or `-1`), `interruptsEntered()`, `cpu()`, `elapsedNanos()`, plus `returnedInPlace()` (`returned && sp == entrySp`).
- **Return rules:** step-over executes the instruction at PC, then stops after the first `RTI`/`RTS`/`RTL` that leaves SP at or above its starting value. A COP/BRK handler that resumes its script returns via `RTI` with `sp == entrySp`; a `PLA;PLA;RTL` yield discards the interrupt frame and returns to the caller of the script loop with `sp == entrySp + 3`. Step-out stops after the first return that lifts SP above the start. Returns inside NMI/IRQ handlers entered during the run are ignored.
- **`ProbeEvent`** (record, from `journal()`): `seq`, `kind` (`wram_write`, `io_write`, `io_read`, `cart_write`, `dma`), `address` (24-bit bus address), `wramIndex` (`-1` if not WRAM), `oldValue`, `value`, `pc24` (writer instruction), `context` (`main`, `nmi`, `irq`), `frame`. `netWramChanges` uses only `main`-context writes since the last `clearJournal()`. The journal holds 1,000,000 events, then sets `journalOverflowed()`.
- **`ProbeSnapshot`**: `frame()`, `pc24()`, `wram()`, `stateBytes()`. A snapshot restores only into the session that took it. Restore + identical inputs replays bit-identically, including mid-frame.
- **Frames:** a frame boundary is the start of vblank, the same as `sylph_step` / `Snes.runFrame()`. `runFrames(n)` is bit-identical to running `n` frames normally. Forks start with both joypads released; `joypad(mask)` holds buttons from then on.
- **Cancellation:** `run`/`step`/`runFrames` poll cancellation and throw `PluginCancelledException` on `POST /api/cancel` or `_timeout_s`.
- **Via `ctx.call("sylph_probe", ...)`:** also requires `PROBE`. Handles opened that way share the agent's handle table (max 8) and are *not* closed on unload, so prefer `openProbe()` objects in plugins.

---

## 4. Isolation, Logs & Error Containment

- **Class loading:** Each plugin jar loads in a child `URLClassLoader` whose parent only allows `java.*`, `javax.*`, `jdk.*`, `sun.*`, `org.w3c.dom.*`, `org.xml.sax.*`, and `sylph.plugin.*`. Internal `sylph.core.*` / `sylph.agent.*` packages are hidden.
- **Per-call diagnostics:** Tool responses include `plugin_log` (up to 40 `ctx.log` lines; override with `"_log": false` or `"_log": N`). Thrown exceptions return `ok: false` with the top plugin stack frames and last 8 log lines.
- **Cancellation:** `_timeout_s` (reserved arg) or lock-free `POST /api/cancel` interrupts `simulate()`, `ctx.call(...)`, `ProbeSession.run(...)`, and `ctx.checkCancelled()` via `PluginCancelledException`.
- **Probes:** every `ProbeSession` is a private fork; `write8`/`writeWram`/`setCpu` change only the fork. Open probes are closed when the plugin unloads or hot-reloads (max 16 per plugin).
- **Trust model:** Plugins are trusted local code (namespace isolation + crash containment, not a SecurityManager sandbox).
