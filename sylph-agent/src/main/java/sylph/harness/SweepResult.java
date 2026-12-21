package sylph.harness;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Immutable result of a Level 3 parallel invariant sweep ({@link SylphTestHarness#sweep(SweepSpec)}),
 * with built-in assertion helpers.
 */
public final class SweepResult {

  public record Branch(
      int index,
      String timeline,
      int framesRun,
      boolean matched,
      boolean aborted,
      boolean accepted,
      Double score,
      String stateHash,
      Map<String, Object> probes) {

    public Branch {
      probes = probes == null ? Map.of() : Collections.unmodifiableMap(probes);
    }
  }

  private final List<Branch> branches;
  private final int evaluated;
  private final int acceptedCount;
  private final int abortedCount;
  private final Integer bestIndex;
  private final long elapsedNanos;
  private final Map<String, Object> raw;

  SweepResult(
      List<Branch> branches,
      int evaluated,
      int acceptedCount,
      int abortedCount,
      Integer bestIndex,
      long elapsedNanos,
      Map<String, Object> raw) {
    this.branches = List.copyOf(branches);
    this.evaluated = evaluated;
    this.acceptedCount = acceptedCount;
    this.abortedCount = abortedCount;
    this.bestIndex = bestIndex;
    this.elapsedNanos = elapsedNanos;
    this.raw = raw == null ? Map.of() : Collections.unmodifiableMap(raw);
  }

  public List<Branch> branches() {
    return branches;
  }

  public int evaluated() {
    return evaluated;
  }

  public int acceptedCount() {
    return acceptedCount;
  }

  public int abortedCount() {
    return abortedCount;
  }

  public Integer bestIndex() {
    return bestIndex;
  }

  public Branch bestBranch() {
    if (bestIndex == null) return null;
    for (Branch b : branches) {
      if (b.index() == bestIndex) return b;
    }
    return null;
  }

  public long elapsedNanos() {
    return elapsedNanos;
  }

  public double elapsedMs() {
    return elapsedNanos / 1_000_000.0;
  }

  public Map<String, Object> raw() {
    return raw;
  }

  /** Asserts that zero branches triggered the {@code abortIf}/{@code avoid} invariant violation. */
  public SweepResult assertZeroViolations() {
    if (abortedCount > 0) {
      Branch first = branches.stream().filter(Branch::aborted).findFirst().orElse(null);
      String detail = first == null
          ? ""
          : String.format(" (first violation: branch #%d timeline='%s' at frame +%d, probes=%s)",
              first.index(), first.timeline(), first.framesRun(), first.probes());
      throw new AssertionError(
          "Sweep invariant violation: " + abortedCount + "/" + evaluated + " branches aborted" + detail);
    }
    return this;
  }

  /** Asserts that every evaluated branch satisfied the {@code accept} expression. */
  public SweepResult assertAllAccepted() {
    if (acceptedCount < evaluated) {
      Branch first = branches.stream().filter(b -> !b.accepted()).findFirst().orElse(null);
      String detail = first == null
          ? ""
          : String.format(" (first unaccepted: branch #%d timeline='%s', aborted=%s, probes=%s)",
              first.index(), first.timeline(), first.aborted(), first.probes());
      throw new AssertionError(
          "Sweep acceptance failed: only " + acceptedCount + "/" + evaluated + " branches accepted" + detail);
    }
    return this;
  }

  /** Asserts that at least one branch satisfied the {@code accept} expression. */
  public SweepResult assertAnyAccepted() {
    if (acceptedCount <= 0) {
      throw new AssertionError(
          "Sweep acceptance failed: 0/" + evaluated + " branches accepted");
    }
    return this;
  }
}
