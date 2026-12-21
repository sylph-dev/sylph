package sylph.harness;

import java.util.Collections;
import java.util.Map;

/**
 * Immutable result of a Level 2 scenario step ({@link SylphTestHarness#step(String)},
 * {@link SylphTestHarness#stepFrames(int)}, or
 * {@link SylphTestHarness#stepUntil(String, String, int)}).
 */
public record StepResult(
    int startFrame,
    int endFrame,
    int framesRun,
    boolean untilMatched,
    String stateHash,
    long elapsedNanos,
    Map<String, Object> raw) {

  public StepResult {
    raw = raw == null ? Map.of() : Collections.unmodifiableMap(raw);
  }

  public double elapsedMs() {
    return elapsedNanos / 1_000_000.0;
  }
}
