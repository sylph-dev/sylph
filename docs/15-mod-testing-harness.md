# 15 – In-Process Mod Unit Testing Harness (`sylph.harness`)

Sylph ships a first-class, **pure-Java 17, zero-dependency** in-process testing harness (`package sylph.harness`, bundled in `build/sylph.jar` and published to Maven as `io.github.sylph-dev:sylph`) so downstream SNES modding toolchains and ROM-hack suites can run deterministic unit, scenario, and parallel invariant tests directly inside JUnit 5, TestNG, or plain `main()`.

All built-in assertions throw standard `java.lang.AssertionError` with hex diagnostics — no JUnit dependency is pulled onto the classpath.

---

## 1. Quick Start & Checkpoint Caching

Boot once, cache named in-memory checkpoints (`saveCheckpoint`), and fork isolated harnesses in `<1 ms` (`forkFromCheckpoint`) so dozens of unit tests share one boot without tainting or mutating each other:

```java
import java.nio.file.Path;
import sylph.harness.SylphTestHarness;

try (SylphTestHarness base = SylphTestHarness.open(Path.of("/path/to/modded.sfc"))) {
  base.stepFrames(120);
  base.step("Start^1, -*10");
  base.saveCheckpoint("in_game");

  try (SylphTestHarness testA = base.forkFromCheckpoint("in_game");
       SylphTestHarness testB = base.forkFromCheckpoint("in_game")) {
    testA.step("Right*24");
    testA.assertNoNmiHang(10);

    // testB and base are completely untouched by testA
    testB.assertStateHashEquals(base.stateHash());
  }
}
```

### Configuration (`SylphTestHarness.Config`)

```java
SylphTestHarness.Config cfg = SylphTestHarness.Config.builder()
    .renderPolicy(sylph.agent.AgentSession.RenderPolicy.AUTO) // default: turbo (renders only when needed)
    .kbDir(Path.of("kb/my-game"))                             // optional: enables KB symbol names in expressions
    .traceEnabled(true)                                       // optional: false for max turbo stepping
    .allowRomMismatch(false)                                  // true to load vanilla .state files onto an expanded ROM
    .build();

try (SylphTestHarness h = SylphTestHarness.open(Path.of("/path/to/modded.sfc"), cfg)) {
  // ...
}
```

You can also open directly from an in-memory patched ROM byte array via `SylphTestHarness.fromRomBytes(byte[] romBytes)`.

---

## 2. Three Verification Tiers

### Level 1 — Millisecond Micro-Unit Execution Probes (`ProbeResult`)

Wraps `sylph.debug.exec.ExecSession` with automatic `WriteJournal` capture (net WRAM changes excluding stack scratch, I/O writes, VRAM writes, and DMA transfers):

```java
import sylph.debug.exec.RunSpec;
import sylph.harness.ProbeResult;

// 1. Direct subroutine unit test (near RTS or far RTL) on an isolated fork
ProbeResult res = h.callSubroutine(
    0x008100,
    exec -> exec.poke(0x7E0050, 0x10), // set inputs before entry
    10_000);                           // instruction budget

if (!res.returned() || res.wramNewValue(0x7E0051) != 0x15) {
  throw new AssertionError("Unexpected subroutine result: " + res);
}

// 2. Far subroutine (RTL)
ProbeResult farRes = h.callLongSubroutine(0xC08200, null, 50_000);

// 3. Probe from a cached checkpoint without mutating the harness
ProbeResult probe = h.probeAt(
    "in_game",
    exec -> exec.poke(0x7E0099, 0x01),
    RunSpec.create().atOpcode(0x02).maxInstructions(200_000)); // stop before next COP

// 4. Live instruction stepping on a fork
try (SylphTestHarness f = h.forkFromCheckpoint("in_game")) {
  f.runUntilPc(0x809000, 500_000);
  ProbeResult over = f.stepOver(200_000); // handles JSR/JSL/COP/BRK and PLA;PLA;RTL coroutine yields
  boolean yielded = over.yielded();
}
```

`ProbeResult` exposes: `reason()`, `instructions()`, `cycles()`, `framesRun()`, `finalPc()`, `regs()`, `returnOpcode()`, `entrySp()`, `minSp()`, `interruptsEntered()`, `netWramWrites()`, `ioWrites()`, `vramWrites()`, `dmaEvents()`, `returned()`, `hitBreakpoint()`, `yielded()`, `wramChanged(addr)`, `wramNewValue(addr)`, `wramOldValue(addr)`.

---

### Level 2 — Fast Scenario Stepping, Hardware Reads & Assertions (`StepResult`)

```java
import sylph.harness.StepResult;

StepResult sr = h.stepUntil("Right*120", "ram16(0x7E0010) >= 160", 120);
if (!sr.untilMatched()) {
  throw new AssertionError("Player never reached x >= 160");
}

// Direct memory & PPU reads (WRAM accepts 0x0000..0x1FFFF or $7E/$7F:xxxx)
int mode = h.readWram8(0x7E0016);
int heroX = h.readWram16(0x7E0010);
int[] vramTile = h.readVram(0x1000, 16);
int bgColor0 = h.readCgram(0);

// Built-in assertions (throw AssertionError with hex diagnostics)
h.assertWram8(0x7E0016, 1)
 .assertWram16(0x7E0010, heroX)
 .assertNoNmiHang(30)                      // verifies no STP halt & NMI counter advances
 .assertVramRegionEquals(0x1000, vramTile)
 .assertVramRegionZero(0x7F00, 16)
 .assertStateHashEquals(h.stateHash());

// Capture a 256x224 PNG screenshot on failure or for visual diffs
h.saveScreenshot(Path.of("build/test-output/scene.png"));
```

---

### Level 3 — Parallel Invariant Sweeps (`SweepSpec` / `SweepResult`)

Fans out input/timing branches across parallel headless `SimEngine` v2 workers without mutating the harness:

```java
import java.util.Map;
import sylph.harness.SweepResult;
import sylph.harness.SweepSpec;

SweepResult sweep = h.sweep(
    SweepSpec.builder()
        .generate("-*{w}, Right*24, A^1", Map.of("w", "0..15"))
        .maxFrames(60)
        .abortIf("ram8(0x7E0016) == 0")       // fail-fast invariant violation (alias: avoid(...))
        .accept("ram16(0x7E0010) > 120")      // end-of-branch acceptance check
        .probe("hero_x", "ram16(0x7E0010)")
        .build());

sweep.assertZeroViolations()
     .assertAllAccepted();
```

---

## 3. High-Speed In-Process Lockstep (`LockstepSession`)

When running tight frame-by-frame differential checks in Java (without `DebugTracer`, `HookBus`, `AgentSession`, or JSON/base64 serialization), use `sylph.harness.LockstepSession`:

```java
import java.nio.file.Path;
import sylph.harness.LockstepSession;

try (LockstepSession ls = LockstepSession.open(Path.of("/path/to/base.sfc"), Path.of("/path/to/mod.bps"))) {
  ls.loadState(Path.of("checkpoint.state"));
  byte[] oam = new byte[LockstepSession.OAM_BYTES];
  byte[] vram = new byte[LockstepSession.VRAM_BYTES];
  byte[] cgram = new byte[LockstepSession.CGRAM_BYTES];

  for (int i = 0; i < 60; i++) {
    int pad1 = (i < 16) ? (1 << 7) : 0; // Right for 16 frames
    int frame = ls.stepFrame(pad1);
    byte[] wram = ls.wram(); // direct zero-copy 128 KiB view (read-only)
    byte[] sram = ls.sram(); // direct zero-copy SRAM view (read-only)
    ls.copyOamInto(oam);
    ls.copyVramInto(vram);
    ls.copyCgramInto(cgram);
    // compare wram/oam/vram/cgram/sram against reference model
  }
}
```

PPU pixel composition is disabled by default for speed while remaining bit-exact; call `ls.setRenderEnabled(true)` before reading `ls.framebuffer()`.

---

## 4. Consuming Locally via Maven or `build/sylph.jar`

Build and install locally into `~/.m2/repository`:

```bash
./build.sh
./scripts/publish-local.sh
```

Then depend on `io.github.sylph-dev:sylph:<version>` (test scope) in Gradle/Maven, or place `build/sylph.jar` directly on your test classpath. For pure headless emulation without `sylph.harness` or desktop/HTTP dependencies, depend on `io.github.sylph-dev:sylph-core:<version>` (`build/sylph-core.jar`, `java.base` only).
