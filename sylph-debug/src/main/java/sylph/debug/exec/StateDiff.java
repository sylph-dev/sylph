package sylph.debug.exec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Byte-level WRAM and register comparison helpers for differential testing. */
public final class StateDiff {

  /** One differing WRAM byte. */
  public record ByteChange(int wramIndex, int before, int after) {}

  private StateDiff() {}

  /** Up to {@code limit} differing WRAM bytes between two 128 KB images, in address order. */
  public static List<ByteChange> wram(byte[] before, byte[] after, int limit) {
    List<ByteChange> out = new ArrayList<>();
    int n = Math.min(before.length, after.length);
    for (int i = 0; i < n && out.size() < limit; i++) {
      if (before[i] != after[i]) {
        out.add(new ByteChange(i, before[i] & 0xFF, after[i] & 0xFF));
      }
    }
    return out;
  }

  /** Number of differing WRAM bytes between two images. */
  public static int countWram(byte[] before, byte[] after) {
    int n = Math.min(before.length, after.length);
    int count = 0;
    for (int i = 0; i < n; i++) {
      if (before[i] != after[i]) {
        count++;
      }
    }
    return count;
  }

  /** Registers that differ: {@code name -> {before, after}} (e is reported as 0/1). */
  public static Map<String, int[]> cpu(CpuState before, CpuState after) {
    Map<String, int[]> m = new LinkedHashMap<>();
    put(m, "a", before.a(), after.a());
    put(m, "x", before.x(), after.x());
    put(m, "y", before.y(), after.y());
    put(m, "sp", before.sp(), after.sp());
    put(m, "pc24", before.pc24(), after.pc24());
    put(m, "db", before.db(), after.db());
    put(m, "dp", before.dp(), after.dp());
    put(m, "p", before.p(), after.p());
    put(m, "e", before.e() ? 1 : 0, after.e() ? 1 : 0);
    return m;
  }

  private static void put(Map<String, int[]> m, String k, int a, int b) {
    if (a != b) {
      m.put(k, new int[] {a, b});
    }
  }
}
