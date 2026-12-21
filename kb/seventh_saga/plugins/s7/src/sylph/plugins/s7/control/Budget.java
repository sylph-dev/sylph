package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Wall-clock budget + structured result helper shared by the long-running s7 tools. */
public final class Budget {
  private final long t0 = System.currentTimeMillis();
  private final long maxMs;
  private final List<String> log = new ArrayList<>();

  /** Thrown by {@link #checkDeadline()} when a tool's hard max_seconds deadline passed. */
  public static final class DeadlineExceeded extends RuntimeException {
    public DeadlineExceeded(String msg) {
      super(msg);
    }
  }

  private static volatile long deadlineAt = Long.MAX_VALUE;
  private static volatile int deadlineSeconds = 0;

  /** Arms the hard deadline for the current tool call (tool calls are serialized); returns the previous one. */
  public static long[] armDeadline(int seconds) {
    long[] prev = {deadlineAt, deadlineSeconds};
    deadlineAt = seconds <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + seconds * 1000L;
    deadlineSeconds = seconds;
    return prev;
  }

  public static void restoreDeadline(long[] prev) {
    deadlineAt = prev[0];
    deadlineSeconds = (int) prev[1];
  }

  /** Called before every emulator step: throws {@link DeadlineExceeded} after the armed deadline. */
  public static void checkDeadline() {
    if (System.currentTimeMillis() > deadlineAt) {
      throw new DeadlineExceeded("time budget exceeded (max_seconds=" + deadlineSeconds + ")");
    }
  }

  public Budget(int maxSeconds) {
    this.maxMs = maxSeconds <= 0 ? Long.MAX_VALUE / 4 : maxSeconds * 1000L;
  }

  public boolean expired() {
    return System.currentTimeMillis() - t0 > maxMs;
  }

  public double seconds() {
    return Math.round((System.currentTimeMillis() - t0) / 100.0) / 10.0;
  }

  public void log(String s) {
    if (log.size() < 400) log.add(String.format("%6.1fs %s", seconds(), s));
  }

  public List<String> lines() {
    return log;
  }

  /** {ok, reason, seconds, log} + extra entries. */
  public Map<String, Object> result(boolean ok, String reason) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("ok", ok);
    m.put("reason", reason);
    m.put("seconds", seconds());
    m.put("log", new ArrayList<>(log));
    return m;
  }

  public static int intArg(Map<String, Object> args, String key, int def) {
    Object o = args.get(key);
    if (o instanceof Number n) return n.intValue();
    if (o instanceof String s && !s.isBlank()) {
      try {
        return s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s.trim());
      } catch (NumberFormatException ignored) {
        return def;
      }
    }
    return def;
  }

  public static boolean boolArg(Map<String, Object> args, String key, boolean def) {
    Object o = args.get(key);
    if (o instanceof Boolean b) return b;
    if (o instanceof String s) return s.equalsIgnoreCase("true") || s.equals("1");
    if (o instanceof Number n) return n.intValue() != 0;
    return def;
  }

  public static String strArg(Map<String, Object> args, String key, String def) {
    Object o = args.get(key);
    return o == null ? def : String.valueOf(o);
  }
}
