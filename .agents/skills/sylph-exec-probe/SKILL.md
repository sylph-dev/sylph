---
name: sylph-exec-probe
description: >-
  Use this skill to verify re-implemented SNES game logic (script VMs such as Illusion of Gaia's
  COP scripts, enemy AI, physics) against the real ROM code with Sylph's instruction-level probes:
  the sylph_probe tool (HTTP/MCP/CLI), the plugin `probe` capability (ctx.openProbe), or the
  sylph.debug.exec ExecSession Java API. Also use it to stop before a PC or opcode, step over or
  out of a handler (including PLA;PLA;RTL coroutine yields), or journal WRAM/I/O writes with the
  writer PC and NMI/IRQ context on a private fork that never taints the live session.
---

# Sylph instruction-level probes (differential verification)

A probe is a **private fork** of the machine that you drive one instruction at a time. Run the
ROM's code for one unit of work, capture its exact effect, run your re-implementation on the same
inputs, and diff. Nothing done through a probe touches or taints the live session.

## 1. Pick an entry point

| Entry point | Use when | Limits |
| :--- | :--- | :--- |
| `sylph_probe` tool | You are an agent talking to `./sylph serve` / `./sylph mcp` | 8 handles; JSON per call |
| Plugin + `ctx.openProbe()` | The loop should run in-process next to the session | 16 per plugin; capability `probe` |
| `ExecSession` harness | Sweeping thousands of states fast, no server | Java on `build/sylph.jar` |

All three use the same engine (`sylph-debug`, package `sylph.debug.exec`), so they have the same
stop rules and journal semantics.

## 2. The verification loop

1. Fork from a checkpoint (`from` slot / `openProbe("<slot>")` / `ExecSession.fromState`) with the journal on.
2. Run with `at_opcode` (e.g. `02` = COP) or `at_pc` (dispatcher entry). This stops *before* the instruction.
3. Capture inputs: registers, the operand/signature bytes after the PC, and WRAM.
4. Clear the journal, then `step_over`. This runs the handler to its return.
5. Capture outputs: the net WRAM change (main context, stack scratch excluded), the exit registers,
   and continue vs. yield: `sp == entry_sp` after RTI means continue; `sp == entry_sp + 3` after a
   `PLA;PLA;RTL` means yield.
6. Compare with your implementation, then loop. Sample many states and frames, not just one.

## 3. Recipes

**A. HTTP / MCP.** Start a server, then run the bundled survey script:

```bash
./sylph serve roms/game.sfc --web-port 9999            # add --kb-dir <dir> to keep KB writes out of kb/<slug>
python3 .agents/skills/sylph-exec-probe/scripts/probe_cops.py --url http://127.0.0.1:9999 \
    --from 07_south_cape_town --count 40 --show-net   # --opcode 22 for JSL, etc.
```

See [probe_cops.py](scripts/probe_cops.py). Raw calls: `{"op":"open","from":"<slot>","journal":true}`
→ `{"op":"run","handle":"p1","at_opcode":["02"],"max_frames":60}` → `{"op":"journal","action":"clear"}`
→ `{"op":"run","until":"step_over","max_instructions":500000}` → `{"op":"journal","action":"net"}`
→ `{"op":"close"}`. Always close handles.

**B. Plugin.** Copy [CopProbePlugin.java](examples/CopProbePlugin.java) to
`kb/<slug>/plugins/copprobe/src/sylph/plugins/copprobe/`, run `sylph_plugin {"op":"build","dir":"copprobe"}`,
then call `plugin_copprobe_survey {"count":100,"from":"<slot>"}`. Put your model into the marked
verification hook. A plugin without `Capabilities.PROBE` gets `lacks capability 'probe'`.

**C. Standalone harness.** For bulk sweeps:

```bash
./build.sh
javac -cp build/sylph.jar -d /tmp/ph .agents/skills/sylph-exec-probe/examples/ProbeHarness.java
java -cp build/sylph.jar:/tmp/ph ProbeHarness roms/game.sfc kb/game/states/*.state --count 200
```

Implement `verify(Window)` in [ProbeHarness.java](examples/ProbeHarness.java). Each `Window` carries
the inputs (`in`, `signature`, `wramBefore`) and the ROM outputs (`net`, `ret.cpu()`, `kind()`).

## 4. Pitfalls

- **Stop rules.** `at_pc`/`at_opcode` stop *before* the instruction. Breakpoints are checked after each
  step, so a run always makes progress. Step-over first executes the call, then stops at the first
  RTI/RTS/RTL with `sp >= entry_sp`. Returns inside NMI/IRQ handlers entered meanwhile are ignored.
- **Stack scratch** `[min_sp+1, entry_sp]` in bank $00 is excluded from `net` by default. Engine scratch
  (Gaia: dispatcher `DP+$0A..$0D`; low bytes `$0000-$0002`; flag helpers leave `Y = flag >> 3`) is
  *not* excluded. Whitelist it explicitly in your comparison.
- **I/O reads are inputs.** The multiply/divide unit (`$4214-$4217`) and joypads are read through I/O.
  Keep `io_reads=true` and model those registers.
- **Multi-frame handlers** (Gaia `$6B`, `$BD`-`$BF` dialogue/HUD) report `budget` (tool: reason
  `instructions`/`frames`). Treat them as several calls, or raise the budget.
- **Joypad masks** use B=bit0, Y=1, Select=2, Start=3, Up=4, Down=5, Left=6, Right=7, A=8, X=9, L=10,
  R=11. Do **not** use `Input.BTN_*`, which is the `$4218` register layout. Forks start with no buttons held.
- **Frames** end at vblank start, as in `sylph_step`. A frame's NMI is serviced at the start of the
  next frame. Stepped frames are bit-identical to `Snes.runFrame()`.
- **Memory.** Close `ExecSession`s (try-with-resources). Closed forks are garbage-collected.

## 5. Validate

- `./sylph test` prints `ALL 21/21` (Test 18 covers HookBus, step rules, journal context, `sylph_probe`
  and plugin probes).
- Sanity reference on Illusion of Gaia (`kb/gaia/states/07_south_cape_town.state`): COP windows
  classify cleanly, with `$21`/`$8B` → continue and `$36` → yield; `$39`/`$89`/`$8A` mostly yield.
- After probing over HTTP, `GET /api/status` still shows `"tainted": false` and the same `frame`.

## References

- Tool reference: `docs/11-tool-reference.md` → `sylph_probe`
- Plugin API: `docs/12-plugins.md` §3.7 (`ProbeSession`, `ProbeStop`, `ProbeResult`, `ProbeEvent`, `ProbeSnapshot`)
- Workflow and pitfalls: `docs/10-advanced-reverse-engineering.md` §7
- Example COP catalog: `kb/gaia/notes/cop_opcodes.json`
