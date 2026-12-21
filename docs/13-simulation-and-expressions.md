# 13 – Simulation Engine, Expressions & Timelines

This document specifies Sylph's deterministic controller timeline parser (`TimelineParser`), compiled expression/condition engine (`ExprEvaluator` / `ConditionEvaluator`), and parallel headless branch search engine (`SimEngine` / `sylph_sim`).

---

## 1. Controller Timeline DSL (`TimelineParser`)

Used by `sylph_step`, `sylph_run_until`, `sylph_sim`, `sylph_plan`, and `SimRequest`.

### Grammar
- **Buttons (case-insensitive):** `A`, `B`, `X`, `Y`, `L`, `R`, `Start`, `Select`, `Up`, `Down`, `Left`, `Right`
- **Neutral / Idle (zero mask):** `-`, `.`, `_`, `none`, `wait`, `w`, `noop`
- **Chords:** Combine simultaneous buttons with `+`, e.g. `Right+B`, `Down+Y+B`.
- **Hold (`*`):** `<chord>*<frames>`, e.g. `Right*24` (hold Right for 24 frames), `-*30` (idle 30 frames).
- **Press (`^`):** `<chord>^<frames>`, e.g. `Start^1`, `A^1` (default `1` frame when count omitted).
  - **Release edges:** `^` emits pressed frames only without injecting extra idle frames. Separate consecutive presses of the same button with at least one idle frame (e.g. `A^1, -*1, A^1`) so the game registers a fresh press edge on vblank auto-joypad read.
- **Parenthesized repeats:** `(<sequence>)*<N>` expands up to `N <= 2000` times (up to 8 nesting passes), e.g. `(B*5, -*35)*20`.
- **Dual-player tracks:** `P1:<track> | P2:<track>`, or prefix a single track with `P2:<track>`. Shorter tracks are padded with `0` (neutral).

---

## 2. Expression & Condition Grammar (`ExprEvaluator` / `ConditionEvaluator`)

Used by `until`, `abort_if`, `accept`, `score`, `probes`, `goal`, `avoid`, `PluginContext.evaluate`, `PluginContext.value`, and `BranchView`. Compiled ASTs are cached and thread-safe.

### 2.1 Operator Precedence (Lowest to Highest)
| Precedence | Operators / Construct | Notes |
| :--- | :--- | :--- |
| 1 | `cond ? a : b` | Ternary conditional |
| 2 | `\|\|`, `or` | Logical OR (short-circuit) |
| 3 | `&&`, `and` | Logical AND (short-circuit) |
| 4 | `!`, `not` | Logical NOT (binds outside comparisons: `!hero.hp == 0` parses as `!(hero.hp == 0)`) |
| 5 | `==`, `!=`, `<`, `<=`, `>`, `>=`, `[not] in { ... }` / `[ ... ]` / `lo..hi` | Comparisons & membership sets/ranges (set items may include `a..b` ranges, e.g. `x in {12, 15, 20..24}`) |
| 6 | `\|` | Bitwise OR |
| 7 | `^` | Bitwise XOR |
| 8 | `&` | Bitwise AND |
| 9 | `<<`, `>>` | Bit shift left / arithmetic right |
| 10 | `+`, `-` | Addition / subtraction |
| 11 | `*`, `/`, `%` | Multiply / divide / modulo (div or mod by `0` yields `0`) |
| 12 | `-x`, `+x`, `~x` | Unary sign / bitwise invert |

### 2.2 Literals, Variables & Symbols
- **Numeric literals:** decimal (`42`), hex (`0x7E0048`, `$7E:0048`), `wram:000048` (`0x0048`).
- **Boolean & string literals:** `true` (`1`), `false` (`0`), `'text'` or `"text"`.
- **Special variables:**
  - `frames` — absolute emulator frame counter (`snes.frames`).
  - `frames_run` — frames executed inside the current `sylph_step` / `sylph_sim` branch.
  - `event` — matches hardware/transition events during stepping (`event == 'fade_in'`, `'fade_out'`, `'dma_burst'`, `'mode_change'`, `'watch_hit'`, `'hp_drop'`).
  - Inside `sylph_sim` `accept`/`score`: all declared probe names, plus `matched`, `aborted`, `index`.
- **KB symbols & enums:** Any confirmed or hypothesis symbol in `state/memory.toml` (including dotted names like `hero.x`, `sys.battle_mode`) resolves directly; `vars` in `sylph_sim` shadow KB symbols. Enum-typed symbols can compare directly against enum label names (`game_mode == 'field'` or `game_mode == field`).

### 2.3 Built-In Functions
| Function | Meaning |
| :--- | :--- |
| `ram8(addr)` / `sram8(addr)` | Unsigned / signed 8-bit WRAM read (`addr` = `0x7E0048`, `$7E:0048`, `wram:0048`, or bare KB symbol name). |
| `ram16(addr)` / `sram16(addr)` | Unsigned / signed little-endian 16-bit WRAM read. |
| `ram24(addr)` | Unsigned 24-bit WRAM read. |
| `bus8(addr)` / `bus16(addr)` / `bus24(addr)` | Side-effect-free 24-bit SNES bus read across ROM, SRAM, WRAM, DMA, and auto-joypad ports. |
| `sym(name)` | Explicit KB symbol lookup by name/string. |
| `changed(addr \| sym)` | True when current WRAM byte/symbol differs from step/branch baseline WRAM. |
| `min(a, b, ...)` / `max(a, b, ...)` | Minimum / maximum over 1+ numeric arguments. |
| `abs(x)` | Absolute value. |
| `bit(v, n)` | `(v >>> n) & 1`. |
| `lo(x)` / `hi(x)` | Low byte (`x & 0xFF`) / high byte (`(x >>> 8) & 0xFF`). |

### 2.4 Error Semantics
- Unknown symbols, invalid enum names, and syntax errors (such as `=` instead of `==`) raise `IllegalArgumentException` with source position rather than silently returning `false`.
- Legacy fallback (`-Dsylph.legacyConditions=true`): restores pre-2026 string-splitting evaluator if required for legacy scripts.

---

## 3. Parallel Headless Branch Search (`SimEngine` / `sylph_sim`)

`sylph_sim` evaluates up to `20,000` input branches (`MAX_CANDIDATES = 20000`, `MAX_BRANCH_FRAMES = 2_000_000`) against isolated headless `Snes.forkFrom` workers loaded from one base state:

1. **v1 vs v2 selection:**
   - **v1 (legacy):** Calls containing only `candidates`/`branches`, `until`/`condition`, `auto_commit`, `commit_index`, `pace_ms` (or `engine: "legacy"`). Runs sequentially on the live session, collecting per-frame `symbol_min`/`symbol_max`, `first_damage_frame`, `extrema`, `transitions`, `events`.
   - **v2 (parallel):** Any call using `probes`, `then`, `abort_if`, `accept`, `score`, `minimize`, `maximize`, `generate`, `commit`, `commit_mode`, `workers`, `lean`, `max_frames`, `keep_handles`, `from_handle`, `from_slot`, `commit_handle`, `stop_on_first_accept`, `dedupe`, `fields`, `top`.
2. **Candidate generation (`generate`):**
   - Object or list of `{template, vars, mode?, count?, seed?, limit?, label?}`.
   - `vars` accepts lists (`[1, 5, 9]`) or integer ranges (`"0..30"`, `"0..30 step 2"`).
   - `template` interpolates `{var}` and integer `{expr}` arithmetic (`"-*{w}, A*2, -*{60-w}"`).
   - `mode`: `"cartesian"` (default), `"zip"`, or `"random"` (`count` unique samples, deterministic `seed`).
3. **Per-branch lifecycle:**
   - Restore base snapshot (`live`, `slot:<name>`, or `handle:<id>`).
   - Run candidate timeline up to `max_frames` (padding shorter timelines with neutral input or truncating longer ones), checking `abort_if` and `until` every frame (and firing `at: "match"` probes if `until` matched).
   - If not aborted and `then` is specified, run `then` frames (still checking `abort_if`), then release controller mask (`0`).
   - Evaluate end-of-branch `probes` (expressions or raw `{"read": "0x7E1E81", "len": 4}` byte reads), evaluate `accept` (+ Java `acceptIf`), evaluate `score` (+ Java `scoreBy`), and compute 64-bit `stateHashHex()`.
4. **Selection, Handles & Commit:**
   - `commit`: `"none"` (default), `"best"` (highest `score` or lowest if `minimize: true`, tie-breaking by earliest index), `"first_accepted"` (`auto_commit: true`), or `"index"` + `commit_index`.
   - `commit_mode`: `"replay"` (default for tool calls: replays exact timeline on live machine for rewind/viewer history) or `"load"` (default for `SimRequest` plugins: installs exact simulated end state instantly while preserving composite last-frame replay). Both verify `commit_verified: true`.
   - `keep_handles`: retains up to `N` (default `64`, ring max `256`) accepted branch end-states as `h1`, `h2`, ... for tree search via `from_handle` and `commit_handle`.
   - `lean`: defaults `true` above `128` candidates (`AUTO_LEAN_ABOVE`); `top` caps returned branch list at `500` by default (`top: 0` returns all).
