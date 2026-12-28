package sylph.agent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import sylph.core.Input;
import sylph.core.SnesAddress;
import sylph.debug.exec.CpuState;
import sylph.debug.exec.ExecSession;
import sylph.debug.exec.InterruptTracker;
import sylph.debug.exec.RunResult;
import sylph.debug.exec.RunSpec;
import sylph.debug.exec.StateDiff;
import sylph.debug.exec.StopReason;
import sylph.debug.exec.WriteJournal;
import sylph.plugin.PluginCancelledException;
import sylph.plugin.ProbeEvent;
import sylph.plugin.ProbeResult;
import sylph.plugin.ProbeSnapshot;
import sylph.plugin.ProbeStop;

/**
 * Backs the {@code sylph_probe} built-in tool (handle-based sessions) and {@code
 * PluginContext.openProbe()} (object sessions). Every probe runs on a private fork created by
 * {@link ExecSession}, so nothing here touches or taints the live machine.
 */
public final class ProbeManager {

  public static final int MAX_TOOL_SESSIONS = 8;
  public static final int MAX_SNAPSHOTS_PER_SESSION = 32;
  public static final int DEFAULT_JOURNAL_LIMIT = 200;
  public static final int MAX_JOURNAL_LIMIT = 5000;
  public static final int MAX_READ_BYTES = 65536;

  private final AgentSession session;
  private final Map<String, ToolProbe> probes = new LinkedHashMap<>();
  private int nextId = 1;

  private static final class ToolProbe {
    final String id;
    final String label;
    final ExecSession exec;
    final LinkedHashMap<String, ExecSession.Snapshot> snapshots = new LinkedHashMap<>();
    int nextSnapshot = 1;

    ToolProbe(String id, String label, ExecSession exec) {
      this.id = id;
      this.label = label;
      this.exec = exec;
    }
  }

  ProbeManager(AgentSession session) {
    this.session = session;
  }

  // -----------------------------------------------------------------------------------------------
  // Fork creation (shared by the tool and plugins)
  // -----------------------------------------------------------------------------------------------

  /** {@code live} (default) or a saved slot ({@code slot:<name>} or a bare slot name). */
  static String normalizeFrom(String from) {
    String f = from == null ? "" : from.trim();
    if (f.isEmpty() || f.equalsIgnoreCase("live")) {
      return "live";
    }
    return f.startsWith("slot:") ? f : "slot:" + f;
  }

  ExecSession openExec(String from) {
    return openExec(from, false);
  }

  ExecSession openExec(String from, boolean allowRomMismatch) {
    String f = normalizeFrom(from);
    if ("live".equals(f)) {
      return ExecSession.fork(session.snes());
    }
    return ExecSession.fromState(session.snes(), session.slotStateBytes(f.substring(5)), allowRomMismatch);
  }

  BooleanSupplier cancelSupplier() {
    PluginManager pm = session.pluginsIfPresent();
    return pm == null ? session::isCancelRequested : () -> session.isCancelRequested() || pm.isCurrentCallCancelled();
  }

  /** Closes every handle-based probe (used on shutdown). */
  public void closeAll() {
    for (ToolProbe p : probes.values()) {
      p.exec.close();
    }
    probes.clear();
  }

  public int openCount() {
    return probes.size();
  }

  // -----------------------------------------------------------------------------------------------
  // sylph_probe
  // -----------------------------------------------------------------------------------------------

  public Map<String, Object> op(Map<String, Object> args) {
    Map<String, Object> a = args == null ? Map.of() : args;
    String op = str(a.get("op"), "list").toLowerCase(Locale.ROOT);
    return switch (op) {
      case "open", "fork" -> open(a);
      case "list" -> list();
      case "close" -> close(a);
      case "close_all" -> {
        int n = probes.size();
        closeAll();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("closed", n);
        yield m;
      }
      case "cpu", "regs" -> cpu(a);
      case "set_cpu", "set_regs" -> setCpu(a);
      case "read" -> read(a);
      case "write", "poke" -> write(a);
      case "run" -> run(a);
      case "step" -> {
        ToolProbe p = handle(a);
        applyJoypad(p, a);
        yield runResult(p, p.exec.step(Math.max(1, intArg(a.get("count"), 1))), a);
      }
      case "frames" -> {
        ToolProbe p = handle(a);
        RunSpec spec = RunSpec.frames(Math.max(1, intArg(a.get("count"), 1))).cancel(cancelSupplier());
        if (a.get("joypad") != null) {
          spec.joypad(parseJoypad(a.get("joypad")));
        }
        yield runResult(p, p.exec.run(spec), a);
      }
      case "journal" -> journal(a);
      case "snapshot" -> snapshot(a);
      case "restore" -> restore(a);
      case "diff" -> diff(a);
      case "disasm" -> disasm(a);
      case "profile", "histogram" -> {
        ToolProbe p = handle(a);
        yield ProbeProfiler.profile(p.id, p.exec, session, cancelSupplier(), a);
      }
      default -> throw new IllegalArgumentException("Unknown sylph_probe op '" + op
          + "' (open, list, close, close_all, cpu, set_cpu, read, write, run, step, frames, journal, snapshot, restore, diff, disasm, profile)");
    };
  }

  private Map<String, Object> open(Map<String, Object> a) {
    if (probes.size() >= MAX_TOOL_SESSIONS) {
      throw new IllegalStateException("Too many open probes (" + probes.size() + "/" + MAX_TOOL_SESSIONS
          + "): close one with {\"op\":\"close\",\"handle\":...} or {\"op\":\"close_all\"}");
    }
    String from = normalizeFrom(a.get("from") == null ? null : String.valueOf(a.get("from")));
    boolean allowRomMismatch = boolArg(a.get("allow_rom_mismatch"), false);
    ExecSession exec = openExec(from, allowRomMismatch);
    if (boolArg(a.get("journal"), false)) {
      exec.setJournaling(true);
    }
    exec.journal().setIoReads(boolArg(a.get("io_reads"), true));
    if (a.get("max_events") != null) {
      exec.journal().setMaxEvents(intArg(a.get("max_events"), WriteJournal.DEFAULT_MAX_EVENTS));
    }
    String id = "p" + nextId++;
    ToolProbe p = new ToolProbe(id, from, exec);
    probes.put(id, p);
    Map<String, Object> m = describe(p);
    m.put("cpu", exec.cpu().toMap());
    m.put("note", "Private fork: nothing done through this handle touches or taints the live session.");
    return m;
  }

  private Map<String, Object> list() {
    List<Map<String, Object>> out = new ArrayList<>();
    for (ToolProbe p : probes.values()) {
      out.add(describe(p));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("probes", out);
    m.put("count", out.size());
    m.put("max", MAX_TOOL_SESSIONS);
    return m;
  }

  private Map<String, Object> close(Map<String, Object> a) {
    ToolProbe p = handle(a);
    p.exec.close();
    probes.remove(p.id);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("closed", p.id);
    m.put("open", probes.size());
    return m;
  }

  private Map<String, Object> describe(ToolProbe p) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("from", p.label);
    m.put("frame", p.exec.frame());
    m.put("pc", CpuState.formatPc24(p.exec.cpu().pc24()));
    m.put("instructions", p.exec.instructions());
    m.put("journaling", p.exec.journaling());
    m.put("journal_events", p.exec.journal().size());
    m.put("snapshots", new ArrayList<>(p.snapshots.keySet()));
    return m;
  }

  private Map<String, Object> cpu(Map<String, Object> a) {
    ToolProbe p = handle(a);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("frame", p.exec.frame());
    m.put("instructions", p.exec.instructions());
    m.put("cpu", p.exec.cpu().toMap());
    return m;
  }

  private static final List<String> REGISTERS = List.of("a", "x", "y", "sp", "pc", "pb", "db", "dp", "p", "e");

  private Map<String, Object> setCpu(Map<String, Object> a) {
    ToolProbe p = handle(a);
    Map<String, Object> regs = new LinkedHashMap<>();
    if (a.get("registers") instanceof Map<?, ?> rm) {
      for (Map.Entry<?, ?> e : rm.entrySet()) {
        regs.put(String.valueOf(e.getKey()), e.getValue());
      }
    }
    for (String r : REGISTERS) {
      if (a.containsKey(r) && a.get(r) != null) {
        regs.put(r, a.get(r));
      }
    }
    if (regs.isEmpty()) {
      throw new IllegalArgumentException("set_cpu needs at least one of " + REGISTERS + " (or a 'registers' object)");
    }
    p.exec.setCpu(applyRegisters(p.exec.cpu(), regs));
    return cpu(a);
  }

  static CpuState applyRegisters(CpuState cs, Map<String, ?> regs) {
    for (Map.Entry<String, ?> e : regs.entrySet()) {
      String r = e.getKey().trim().toLowerCase(Locale.ROOT);
      Object v = e.getValue();
      int value;
      if ("e".equals(r) && v instanceof Boolean b) {
        value = b ? 1 : 0;
      } else if (("pc".equals(r) || "pc24".equals(r)) && v instanceof String s && s.contains(":")) {
        value = SnesAddress.parseCpu24(s, cs.pb());
        r = "pc24";
      } else {
        value = parseNumber(v);
      }
      cs = cs.with(r, value);
    }
    return cs;
  }

  private Map<String, Object> read(Map<String, Object> a) {
    ToolProbe p = handle(a);
    int length = Math.max(1, Math.min(intArg(a.get("length"), 16), MAX_READ_BYTES));
    boolean wram = "wram".equalsIgnoreCase(str(a.get("region"), "bus"));
    byte[] data;
    int base;
    if (wram) {
      base = SnesAddress.parseWramOffset(require(a, "address"));
      data = p.exec.readWram(base, length);
    } else {
      base = parseAddress(require(a, "address"), 0x00);
      data = new byte[length];
      for (int i = 0; i < length; i++) {
        data[i] = (byte) p.exec.peek((base & 0xFF0000) | ((base + i) & 0xFFFF));
      }
    }
    String fmt = str(a.get("format"), "").toLowerCase(Locale.ROOT);
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("region", wram ? "wram" : "bus");
    m.put("address", wram ? String.format(Locale.ROOT, "wram:%05X", base) : CpuState.formatPc24(base));
    m.put("length", length);
    if ("base64".equals(fmt) || "b64".equals(fmt)) {
      m.put("encoding", "base64");
      m.put("data", java.util.Base64.getEncoder().encodeToString(data));
      return m;
    }
    List<Integer> values = new ArrayList<>(length);
    StringBuilder hex = new StringBuilder();
    for (byte b : data) {
      values.add(b & 0xFF);
      if (hex.length() > 0) {
        hex.append(' ');
      }
      hex.append(String.format(Locale.ROOT, "%02X", b & 0xFF));
    }
    m.put("hex", hex.toString());
    m.put("values", values);
    return m;
  }

  private Map<String, Object> write(Map<String, Object> a) {
    ToolProbe p = handle(a);
    boolean wram = "wram".equalsIgnoreCase(str(a.get("region"), "bus"));
    byte[] data;
    if (a.get("hex") != null) {
      String h = String.valueOf(a.get("hex")).replaceAll("[^0-9A-Fa-f]", "");
      if (h.isEmpty() || (h.length() & 1) != 0) {
        throw new IllegalArgumentException("'hex' must contain an even number of hex digits, e.g. \"A9 00 8D\"");
      }
      data = new byte[h.length() / 2];
      for (int i = 0; i < data.length; i++) {
        data[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
      }
    } else if (a.get("value") != null) {
      int v = parseNumber(a.get("value"));
      int width = intArg(a.get("width"), v > 0xFF ? 2 : 1);
      data = width >= 2 ? new byte[] {(byte) v, (byte) (v >>> 8)} : new byte[] {(byte) v};
    } else {
      throw new IllegalArgumentException("write needs 'hex' (e.g. \"A9 00\") or 'value'");
    }
    int base;
    if (wram) {
      base = SnesAddress.parseWramOffset(require(a, "address"));
      p.exec.writeWram(base, data);
    } else {
      base = parseAddress(require(a, "address"), 0x00);
      for (int i = 0; i < data.length; i++) {
        p.exec.poke((base & 0xFF0000) | ((base + i) & 0xFFFF), data[i] & 0xFF);
      }
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("written", data.length);
    m.put("address", wram ? String.format(Locale.ROOT, "wram:%05X", base) : CpuState.formatPc24(base));
    m.put("tainted_live", false);
    return m;
  }

  private void applyJoypad(ToolProbe p, Map<String, Object> a) {
    if (a.get("joypad") != null) {
      p.exec.snes().setControllerMask(1, parseJoypad(a.get("joypad")));
    }
  }

  private Map<String, Object> run(Map<String, Object> a) {
    ToolProbe p = handle(a);
    RunSpec spec = RunSpec.create().cancel(cancelSupplier());
    for (int pc : intList(a.get("at_pc"), true)) {
      spec.atPc(pc);
    }
    for (int op : intList(a.get("at_opcode"), false)) {
      spec.atOpcode(op);
    }
    String until = str(a.get("until"), "none").toLowerCase(Locale.ROOT);
    switch (until) {
      case "none", "" -> {}
      case "return", "auto" -> spec.untilReturn();
      case "step_over", "over" -> spec.stepOver();
      case "step_out", "out" -> spec.stepOut();
      default -> throw new IllegalArgumentException("until must be none, return, step_over or step_out");
    }
    spec.maxInstructions(longArg(a.get("max_instructions"), 0));
    spec.maxFrames(intArg(a.get("max_frames"), 0));
    if (a.get("joypad") != null) {
      spec.joypad(parseJoypad(a.get("joypad")));
    }
    if (spec.pcs().isEmpty() && spec.opcodes().isEmpty() && spec.returnMode() == RunSpec.ReturnMode.NONE
        && spec.maxInstructions() == 0 && spec.maxFrames() == 0) {
      throw new IllegalArgumentException(
          "run needs a stop condition: at_pc, at_opcode, until, max_instructions or max_frames");
    }
    return runResult(p, p.exec.run(spec), a);
  }

  private Map<String, Object> runResult(ToolProbe p, RunResult r, Map<String, Object> a) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.putAll(r.toMap());
    m.put("frame", p.exec.frame());
    m.put("next", p.exec.disassemble(r.pc24(), 1).get(0));
    if (boolArg(a.get("include_journal"), false)) {
      int limit = Math.max(1, Math.min(intArg(a.get("journal_limit"), DEFAULT_JOURNAL_LIMIT), MAX_JOURNAL_LIMIT));
      m.put("journal", eventMaps(p.exec.journal().select(null, 0, limit)));
    }
    return m;
  }

  private Map<String, Object> journal(Map<String, Object> a) {
    ToolProbe p = handle(a);
    String action = str(a.get("action"), "get").toLowerCase(Locale.ROOT);
    WriteJournal j = p.exec.journal();
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    switch (action) {
      case "enable", "on" -> {
        p.exec.setJournaling(true);
        if (a.get("io_reads") != null) {
          j.setIoReads(boolArg(a.get("io_reads"), true));
        }
        m.put("journaling", true);
        return m;
      }
      case "disable", "off" -> {
        p.exec.setJournaling(false);
        m.put("journaling", false);
        return m;
      }
      case "clear" -> {
        int n = j.size();
        j.clear();
        m.put("cleared", n);
        return m;
      }
      case "net" -> {
        String ctx = str(a.get("context"), "main").toLowerCase(Locale.ROOT);
        Predicate<WriteJournal.Event> filter = contextFilter(ctx);
        int lo = -1;
        int hi = -1;
        RunResult last = p.exec.lastRun();
        if (boolArg(a.get("exclude_stack"), true) && last != null) {
          lo = last.minSp() + 1;
          hi = last.entrySp();
        }
        Map<Integer, int[]> net = j.netWramChanges(filter, lo, hi);
        List<Map<String, Object>> rows = new ArrayList<>();
        int limit = Math.max(1, Math.min(intArg(a.get("limit"), MAX_JOURNAL_LIMIT), MAX_JOURNAL_LIMIT));
        for (Map.Entry<Integer, int[]> e : net.entrySet()) {
          if (rows.size() >= limit) {
            break;
          }
          Map<String, Object> r = new LinkedHashMap<>();
          r.put("wram", String.format(Locale.ROOT, "wram:%05X", e.getKey()));
          r.put("index", e.getKey());
          r.put("old", e.getValue()[0]);
          r.put("new", e.getValue()[1]);
          rows.add(r);
        }
        m.put("context", ctx);
        m.put("excluded_stack", lo < 0 ? null : List.of(lo, hi));
        m.put("count", net.size());
        m.put("net", rows);
        m.put("overflowed", j.overflowed());
        return m;
      }
      case "get" -> {
        Predicate<WriteJournal.Event> filter = contextFilter(str(a.get("context"), "all").toLowerCase(Locale.ROOT));
        List<String> kinds = stringList(a.get("kinds"));
        if (!kinds.isEmpty()) {
          Predicate<WriteJournal.Event> base = filter;
          filter = e -> (base == null || base.test(e)) && kinds.contains(e.kind().id());
        }
        int offset = Math.max(0, intArg(a.get("offset"), 0));
        int limit = Math.max(1, Math.min(intArg(a.get("limit"), DEFAULT_JOURNAL_LIMIT), MAX_JOURNAL_LIMIT));
        List<WriteJournal.Event> sel = j.select(filter, offset, limit);
        m.put("journaling", p.exec.journaling());
        m.put("total", j.size());
        m.put("returned", sel.size());
        m.put("overflowed", j.overflowed());
        m.put("events", eventMaps(sel));
        return m;
      }
      default -> throw new IllegalArgumentException("journal action must be get, net, clear, enable or disable");
    }
  }

  private static Predicate<WriteJournal.Event> contextFilter(String ctx) {
    return switch (ctx) {
      case "all", "" -> null;
      case "main" -> e -> e.context() == InterruptTracker.Context.MAIN;
      case "nmi" -> e -> e.context() == InterruptTracker.Context.NMI;
      case "irq" -> e -> e.context() == InterruptTracker.Context.IRQ;
      default -> throw new IllegalArgumentException("context must be all, main, nmi or irq");
    };
  }

  static List<Map<String, Object>> eventMaps(List<WriteJournal.Event> events) {
    List<Map<String, Object>> out = new ArrayList<>(events.size());
    for (WriteJournal.Event e : events) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("seq", e.seq());
      m.put("kind", e.kind().id());
      m.put("address", CpuState.formatPc24(e.address()));
      if (e.wramIndex() >= 0) {
        m.put("wram", e.wramIndex());
      }
      if (e.oldValue() >= 0) {
        m.put("old", e.oldValue());
      }
      m.put("value", e.value());
      m.put("pc", CpuState.formatPc24(e.pc24()));
      m.put("context", e.context().id());
      m.put("frame", e.frame());
      if (e.detail() != null) {
        m.put("detail", e.detail());
      }
      out.add(m);
    }
    return out;
  }

  private Map<String, Object> snapshot(Map<String, Object> a) {
    ToolProbe p = handle(a);
    String id = "s" + p.nextSnapshot++;
    p.snapshots.put(id, p.exec.snapshot());
    while (p.snapshots.size() > MAX_SNAPSHOTS_PER_SESSION) {
      Iterator<String> it = p.snapshots.keySet().iterator();
      it.next();
      it.remove();
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("snapshot", id);
    m.put("frame", p.exec.frame());
    m.put("pc", CpuState.formatPc24(p.exec.cpu().pc24()));
    m.put("snapshots", new ArrayList<>(p.snapshots.keySet()));
    return m;
  }

  private ExecSession.Snapshot snap(ToolProbe p, Map<String, Object> a) {
    String id = String.valueOf(require(a, "snapshot"));
    ExecSession.Snapshot s = p.snapshots.get(id);
    if (s == null) {
      throw new IllegalArgumentException("Unknown snapshot '" + id + "' on " + p.id + " (known: " + p.snapshots.keySet() + ")");
    }
    return s;
  }

  private Map<String, Object> restore(Map<String, Object> a) {
    ToolProbe p = handle(a);
    p.exec.restore(snap(p, a));
    Map<String, Object> m = cpu(a);
    m.put("restored", String.valueOf(a.get("snapshot")));
    return m;
  }

  private Map<String, Object> diff(Map<String, Object> a) {
    ToolProbe p = handle(a);
    ExecSession.Snapshot s = snap(p, a);
    int limit = Math.max(1, Math.min(intArg(a.get("limit"), DEFAULT_JOURNAL_LIMIT), MAX_JOURNAL_LIMIT));
    byte[] now = p.exec.readWram(0, 0x20000);
    List<Map<String, Object>> rows = new ArrayList<>();
    for (StateDiff.ByteChange c : StateDiff.wram(s.wram(), now, limit)) {
      Map<String, Object> r = new LinkedHashMap<>();
      r.put("wram", String.format(Locale.ROOT, "wram:%05X", c.wramIndex()));
      r.put("index", c.wramIndex());
      r.put("before", c.before());
      r.put("after", c.after());
      rows.add(r);
    }
    Map<String, Object> regs = new LinkedHashMap<>();
    for (Map.Entry<String, int[]> e : StateDiff.cpu(s.cpu(), p.exec.cpu()).entrySet()) {
      regs.put(e.getKey(), List.of(e.getValue()[0], e.getValue()[1]));
    }
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("snapshot", String.valueOf(a.get("snapshot")));
    m.put("wram_changed", StateDiff.countWram(s.wram(), now));
    m.put("wram", rows);
    m.put("cpu", regs);
    m.put("frames_elapsed", p.exec.frame() - s.frame());
    m.put("instructions_elapsed", p.exec.instructions() - s.instructions());
    return m;
  }

  private Map<String, Object> disasm(Map<String, Object> a) {
    ToolProbe p = handle(a);
    int addr = a.get("address") == null ? p.exec.cpu().pc24() : parseAddress(a.get("address"), p.exec.cpu().pb());
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("handle", p.id);
    m.put("address", CpuState.formatPc24(addr));
    m.put("lines", p.exec.disassemble(addr, Math.max(1, Math.min(intArg(a.get("count"), 16), 256))));
    return m;
  }

  private ToolProbe handle(Map<String, Object> a) {
    Object h = a.get("handle");
    if (h == null) {
      if (probes.size() == 1) {
        return probes.values().iterator().next();
      }
      throw new IllegalArgumentException("'handle' is required (open probes: " + probes.keySet()
          + "; open one with {\"op\":\"open\"})");
    }
    ToolProbe p = probes.get(String.valueOf(h));
    if (p == null) {
      throw new IllegalArgumentException("Unknown probe handle '" + h + "' (open: " + probes.keySet() + ")");
    }
    return p;
  }

  // -----------------------------------------------------------------------------------------------
  // Argument parsing
  // -----------------------------------------------------------------------------------------------

  private static Object require(Map<String, Object> a, String key) {
    Object v = a.get(key);
    if (v == null) {
      throw new IllegalArgumentException("'" + key + "' is required");
    }
    return v;
  }

  static String str(Object v, String def) {
    return v == null ? def : String.valueOf(v).trim();
  }

  static boolean boolArg(Object v, boolean def) {
    if (v == null) {
      return def;
    }
    if (v instanceof Boolean b) {
      return b;
    }
    String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
    return s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on");
  }

  static int intArg(Object v, int def) {
    return v == null ? def : parseNumber(v);
  }

  static long longArg(Object v, long def) {
    if (v == null) {
      return def;
    }
    if (v instanceof Number n) {
      return n.longValue();
    }
    return Long.decode(String.valueOf(v).trim().replace("_", ""));
  }

  /** Integers: JSON numbers, decimal strings, {@code 0x..} / {@code $..} hex strings. */
  static int parseNumber(Object v) {
    if (v instanceof Number n) {
      return n.intValue();
    }
    if (v instanceof Boolean b) {
      return b ? 1 : 0;
    }
    String s = String.valueOf(v).trim().replace("_", "");
    if (s.startsWith("$")) {
      return Integer.parseUnsignedInt(s.substring(1).replace(":", ""), 16);
    }
    if (s.startsWith("0x") || s.startsWith("0X")) {
      return Integer.parseUnsignedInt(s.substring(2), 16);
    }
    return Integer.parseInt(s);
  }

  /** 24-bit addresses: numbers or any {@link SnesAddress#parseCpu24} token ({@code "$80:8000"}). */
  static int parseAddress(Object v, int defaultBank) {
    if (v instanceof Number n) {
      return n.intValue() & 0xFFFFFF;
    }
    return SnesAddress.parseCpu24(String.valueOf(v), defaultBank) & 0xFFFFFF;
  }

  /** A single value, a JSON list, or a comma-separated string. */
  static List<Integer> intList(Object v, boolean addresses) {
    List<Integer> out = new ArrayList<>();
    if (v == null) {
      return out;
    }
    List<Object> items = new ArrayList<>();
    if (v instanceof List<?> l) {
      items.addAll(l);
    } else if (v instanceof String s && s.contains(",")) {
      for (String part : s.split(",")) {
        if (!part.isBlank()) {
          items.add(part.trim());
        }
      }
    } else {
      items.add(v);
    }
    for (Object o : items) {
      if (addresses) {
        out.add(parseAddress(o, 0x00));
      } else {
        String s = String.valueOf(o).trim();
        // opcodes are hex by convention ("02", "0x02", "$02") unless given as JSON numbers
        out.add(o instanceof Number n ? n.intValue() & 0xFF : Integer.parseInt(s.replaceFirst("^(0x|0X|\\$)", ""), 16) & 0xFF);
      }
    }
    return out;
  }

  static List<String> stringList(Object v) {
    List<String> out = new ArrayList<>();
    if (v instanceof List<?> l) {
      for (Object o : l) {
        out.add(String.valueOf(o).trim().toLowerCase(Locale.ROOT));
      }
    } else if (v != null) {
      for (String part : String.valueOf(v).split(",")) {
        if (!part.isBlank()) {
          out.add(part.trim().toLowerCase(Locale.ROOT));
        }
      }
    }
    return out;
  }

  /** Controller mask from a number or button names joined with {@code +} ("Right+A", "-" = none). */
  static int parseJoypad(Object v) {
    if (v instanceof Number n) {
      return n.intValue() & 0xFFFF;
    }
    String s = String.valueOf(v).trim();
    if (s.isEmpty() || s.equals("-") || s.equalsIgnoreCase("none")) {
      return 0;
    }
    if (s.matches("(0x|0X|\\$)?[0-9A-Fa-f]+") && !s.matches("(?i)[ABXYLR]")) {
      return parseNumber(s.matches("[0-9]+") ? s : (s.startsWith("0x") || s.startsWith("$") ? s : "0x" + s)) & 0xFFFF;
    }
    int mask = 0;
    for (String b : s.split("\\+")) {
      if (!b.isBlank()) {
        mask |= 1 << Input.buttonBitIndex(b.trim());
      }
    }
    return mask & 0xFFFF;
  }

  // -----------------------------------------------------------------------------------------------
  // Plugin object sessions
  // -----------------------------------------------------------------------------------------------

  static RunSpec toRunSpec(ProbeStop stop) {
    RunSpec spec = RunSpec.create();
    for (int pc : stop.pcs()) {
      spec.atPc(pc);
    }
    for (int op : stop.opcodes()) {
      spec.atOpcode(op);
    }
    switch (stop.until()) {
      case "return" -> spec.untilReturn();
      case "step_over" -> spec.stepOver();
      case "step_out" -> spec.stepOut();
      default -> {}
    }
    spec.maxInstructions(stop.maxInstructions());
    spec.maxFrames(stop.maxFrames());
    if (stop.joypad() != null) {
      spec.joypad(stop.joypad());
    }
    return spec;
  }

  static ProbeResult toProbeResult(RunResult r) {
    return new ProbeResult(r.reason().id(), r.instructions(), r.framesRun(), r.pc24(), r.nextOpcode(),
        r.cpu().sp(), r.entrySp(), r.minSp(), r.returnOpcode(), r.interruptsEntered(), r.cpu().toMap(),
        r.elapsedNanos());
  }

  /** {@link sylph.plugin.ProbeSession} implementation handed to plugins. */
  static final class PluginProbe implements sylph.plugin.ProbeSession {
    private final ExecSession exec;
    private final String label;
    private final BooleanSupplier cancel;
    private final Runnable onClose;

    PluginProbe(ExecSession exec, String label, BooleanSupplier cancel, Runnable onClose) {
      this.exec = exec;
      this.label = label;
      this.cancel = cancel;
      this.onClose = onClose;
    }

    boolean isClosed() {
      return exec.isClosed();
    }

    @Override
    public String label() {
      return label;
    }

    @Override
    public int frame() {
      return exec.frame();
    }

    @Override
    public long instructions() {
      return exec.instructions();
    }

    @Override
    public Map<String, Object> cpu() {
      return exec.cpu().toMap();
    }

    @Override
    public void setCpu(Map<String, ?> registers) {
      exec.setCpu(applyRegisters(exec.cpu(), registers));
    }

    @Override
    public int read8(int busAddr) {
      return exec.peek(busAddr);
    }

    @Override
    public int read16(int busAddr) {
      return exec.peek16(busAddr);
    }

    @Override
    public byte[] readWram(int offset, int length) {
      return exec.readWram(offset, length);
    }

    @Override
    public void write8(int busAddr, int value) {
      exec.poke(busAddr, value);
    }

    @Override
    public void writeWram(int offset, byte[] data) {
      exec.writeWram(offset, data);
    }

    private ProbeResult finish(RunResult r) {
      if (r.reason() == StopReason.CANCELLED) {
        throw new PluginCancelledException("cancel requested during ProbeSession.run()");
      }
      return toProbeResult(r);
    }

    @Override
    public ProbeResult run(ProbeStop stop) {
      return finish(exec.run(toRunSpec(stop).cancel(cancel)));
    }

    @Override
    public ProbeResult step(int instructions) {
      return finish(exec.run(RunSpec.instructions(Math.max(1, instructions)).cancel(cancel)));
    }

    @Override
    public ProbeResult runFrames(int frames) {
      return finish(exec.run(RunSpec.frames(Math.max(1, frames)).cancel(cancel)));
    }

    @Override
    public void setJournal(boolean enabled, boolean ioReads) {
      exec.journal().setIoReads(ioReads);
      exec.setJournaling(enabled);
    }

    @Override
    public List<ProbeEvent> journal() {
      List<ProbeEvent> out = new ArrayList<>(exec.journal().size());
      for (WriteJournal.Event e : exec.journal().events()) {
        out.add(new ProbeEvent(e.seq(), e.kind().id(), e.address(), e.wramIndex(), e.oldValue(), e.value(),
            e.pc24(), e.context().id(), e.frame()));
      }
      return out;
    }

    @Override
    public void clearJournal() {
      exec.journal().clear();
    }

    @Override
    public boolean journalOverflowed() {
      return exec.journal().overflowed();
    }

    @Override
    public Map<Integer, int[]> netWramChanges(boolean excludeStack) {
      RunResult last = exec.lastRun();
      int lo = -1;
      int hi = -1;
      if (excludeStack && last != null) {
        lo = last.minSp() + 1;
        hi = last.entrySp();
      }
      return exec.journal().netWramChanges(e -> e.context() == InterruptTracker.Context.MAIN, lo, hi);
    }

    @Override
    public ProbeSnapshot snapshot() {
      return new Snap(this, exec.snapshot());
    }

    @Override
    public void restore(ProbeSnapshot snapshot) {
      if (!(snapshot instanceof Snap s) || s.owner != this) {
        throw new IllegalArgumentException("snapshot was not taken by this ProbeSession");
      }
      exec.restore(s.snap);
    }

    @Override
    public String stateHash() {
      return exec.stateHash();
    }

    @Override
    public List<String> disassemble(int busAddr, int count) {
      return exec.disassemble(busAddr, count);
    }

    @Override
    public void close() {
      if (!exec.isClosed()) {
        exec.close();
        onClose.run();
      }
    }
  }

  private record Snap(PluginProbe owner, ExecSession.Snapshot snap) implements ProbeSnapshot {
    @Override
    public int frame() {
      return snap.frame();
    }

    @Override
    public int pc24() {
      return snap.cpu().pc24();
    }

    @Override
    public byte[] wram() {
      return snap.wram().clone();
    }

    @Override
    public byte[] stateBytes() {
      return snap.stateBytes().clone();
    }
  }
}
