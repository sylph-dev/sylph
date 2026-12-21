package sylph.discovery;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import sylph.core.Snes;
import sylph.debug.DebugTracer;

/**
 * Stateful RAM Value Search ("Cheat Engine" / A/B diff primitive for `sylph_cmd`).
 * Supports `u8`, `u16`, and `i16` scans across 128 KB WRAM (`7E:0000-7F:FFFF`)
 * with writer PC attribution from `DebugTracer`.
 */
public final class RamSearch {

  public enum DataType {
    U8,
    U16,
    I16;

    public static DataType parse(String s) {
      if (s == null) return U8;
      return switch (s.toLowerCase()) {
        case "u16", "16" -> U16;
        case "i16", "s16" -> I16;
        default -> U8;
      };
    }
  }

  public record Candidate(
      int wramOffset,
      String address,
      int previousValue,
      int currentValue,
      String lastWriterPc,
      int writeCount) {}

  private DataType dataType = DataType.U8;
  private final byte[] snapshot = new byte[0x20000];
  private final BitSet active = new BitSet(0x20000);
  private boolean initialized = false;

  public void startNew(Snes snes, DataType type) {
    this.dataType = type;
    System.arraycopy(snes.ram, 0, snapshot, 0, snapshot.length);
    active.clear();
    int limit = (type == DataType.U8) ? 0x20000 : 0x1FFFF;
    active.set(0, limit);
    initialized = true;
  }

  public int filter(Snes snes, String op, int operand) {
    if (!initialized) {
      startNew(snes, dataType);
    }
    byte[] current = snes.ram;
    for (int i = active.nextSetBit(0); i >= 0; i = active.nextSetBit(i + 1)) {
      int prevVal = readAt(snapshot, i, dataType);
      int curVal = readAt(current, i, dataType);
      boolean keep = switch (op.toLowerCase()) {
        case "eq", "==" -> curVal == operand;
        case "ne", "!=" -> curVal != operand;
        case "gt", ">" -> curVal > prevVal;
        case "lt", "<" -> curVal < prevVal;
        case "changed" -> curVal != prevVal;
        case "unchanged" -> curVal == prevVal;
        case "delta" -> (curVal - prevVal) == operand;
        default -> throw new IllegalArgumentException("Unknown search filter: " + op);
      };
      if (!keep) {
        active.clear(i);
      }
    }
    System.arraycopy(current, 0, snapshot, 0, snapshot.length);
    return active.cardinality();
  }

  public int count() {
    return active.cardinality();
  }

  public List<Candidate> topCandidates(Snes snes, DebugTracer tracer, int maxResults) {
    List<Candidate> out = new ArrayList<>();
    for (int i = active.nextSetBit(0); i >= 0 && out.size() < maxResults; i = active.nextSetBit(i + 1)) {
      int prevVal = readAt(snapshot, i, dataType);
      int curVal = readAt(snes.ram, i, dataType);
      String writer = tracer != null ? tracer.getLastWriterFormatted(i) : "unknown";
      int writes = tracer != null ? tracer.getWriteCount(i) : 0;
      out.add(new Candidate(
          i,
          String.format("wram:%06x", i),
          prevVal,
          curVal,
          writer,
          writes));
    }
    return out;
  }

  /**
   * Computes a one-shot A/B WRAM diff between two WRAM arrays (`baseline` vs `branch`).
   */
  public static List<Candidate> diffWram(
      byte[] baseline,
      byte[] branch,
      DataType type,
      DebugTracer tracer,
      int expectedDelta,
      boolean filterByDelta) {
    List<Candidate> diffs = new ArrayList<>();
    int step = (type == DataType.U8) ? 1 : 2;
    int limit = (type == DataType.U8) ? 0x20000 : 0x1FFFE;
    for (int i = 0; i < limit; i += step) {
      int valA = readAt(baseline, i, type);
      int valB = readAt(branch, i, type);
      if (valA != valB) {
        if (filterByDelta && (valB - valA) != expectedDelta) {
          continue;
        }
        String writer = tracer != null ? tracer.getLastWriterFormatted(i) : "unknown";
        int writes = tracer != null ? tracer.getWriteCount(i) : 0;
        diffs.add(new Candidate(
            i,
            String.format("wram:%06x", i),
            valA,
            valB,
            writer,
            writes));
      }
    }
    return diffs;
  }

  public static int readAt(byte[] buf, int offset, DataType type) {
    return switch (type) {
      case U8 -> buf[offset] & 0xFF;
      case U16 -> (buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8);
      case I16 -> (short) ((buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8));
    };
  }
}
