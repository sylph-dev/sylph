package sylph.agent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import sylph.core.Cpu65816;
import sylph.core.DebugHooks;
import sylph.core.Snes;
import sylph.core.SnesAddress;
import sylph.debug.exec.CpuState;
import sylph.debug.exec.ExecSession;
import sylph.debug.exec.RunResult;
import sylph.debug.exec.RunSpec;
import sylph.debug.exec.StopReason;

/**
 * Execution and dispatch-event histogram profiler backing {@code sylph_probe op="profile"}.
 * Attaches a temporary {@link DebugHooks} listener on the probe's private {@link ExecSession} so
 * live sessions remain untouched and untainted.
 */
final class ProbeProfiler {

  private static final int DEFAULT_LIMIT = 100;
  private static final int MAX_LIMIT = 5000;
  private static final int DEFAULT_SAMPLE_PCS = 5;
  private static final int MAX_SAMPLE_PCS = 16;

  private ProbeProfiler() {}

  private static final class Bucket {
    final String key;
    final Object value;
    long count;
    final LinkedHashSet<String> samplePcs = new LinkedHashSet<>();

    Bucket(String key, Object value) {
      this.key = key;
      this.value = value;
    }

    void recordPc(String pcStr, int maxSamples) {
      if (pcStr != null && samplePcs.size() < maxSamples) {
        samplePcs.add(pcStr);
      }
    }
  }

  static Map<String, Object> profile(
      String handleId,
      ExecSession exec,
      AgentSession session,
      BooleanSupplier cancel,
      Map<String, Object> a) {
    List<Integer> pcList = ProbeManager.intList(a.get("at_pc"), true);
    List<Integer> opList = ProbeManager.intList(a.get("at_opcode"), false);
    Set<Integer> watchPcs = new HashSet<>(pcList);
    boolean[] watchOps = new boolean[256];
    final boolean hasOps = !opList.isEmpty();
    for (int op : opList) {
      watchOps[op & 0xFF] = true;
    }
    Set<Integer> watchWram = parseWramList(a.get("watch_wram"));

    Object rawExpr = a.get("expr");
    if (rawExpr == null) {
      rawExpr = a.get("key_expr");
    }
    if (rawExpr == null) {
      rawExpr = a.get("dispatch_expr");
    }
    ExprEvaluator.Node compiledExpr =
        rawExpr != null && !String.valueOf(rawExpr).isBlank()
            ? ExprEvaluator.compile(String.valueOf(rawExpr))
            : null;

    Map<String, ExprEvaluator.Node> compiledKeys = new LinkedHashMap<>();
    if (a.get("keys") instanceof Map<?, ?> km) {
      for (Map.Entry<?, ?> e : km.entrySet()) {
        String name = String.valueOf(e.getKey()).trim();
        if (name.isEmpty()) {
          throw new IllegalArgumentException("keys entry name cannot be empty");
        }
        compiledKeys.put(name, ExprEvaluator.compile(String.valueOf(e.getValue())));
      }
    }

    long maxCycles = ProbeManager.longArg(a.get("max_cycles"), 0L);
    long maxInstructions = ProbeManager.longArg(a.get("max_instructions"), 0L);
    int maxFrames = ProbeManager.intArg(
        a.containsKey("frames") ? a.get("frames") : a.get("max_frames"), 0);
    if (maxCycles <= 0 && maxInstructions <= 0 && maxFrames <= 0) {
      throw new IllegalArgumentException(
          "profile requires at least one budget: max_cycles, max_instructions, or frames/max_frames");
    }
    Integer joypad = a.get("joypad") != null ? ProbeManager.parseJoypad(a.get("joypad")) : null;
    int limit = Math.max(1, Math.min(MAX_LIMIT, ProbeManager.intArg(
        a.containsKey("limit") ? a.get("limit") : a.get("top"), DEFAULT_LIMIT)));
    int maxSamplePcs = Math.max(1, Math.min(MAX_SAMPLE_PCS,
        ProbeManager.intArg(a.get("sample_pcs"), DEFAULT_SAMPLE_PCS)));

    Snes snes = exec.snes();
    boolean hasExecFilter = !watchPcs.isEmpty() || hasOps;
    boolean hasWramFilter = !watchWram.isEmpty();
    boolean profileEveryExec = !hasExecFilter && !hasWramFilter;
    byte[] baselineWram = (compiledExpr != null || !compiledKeys.isEmpty()) ? snes.ram.clone() : null;
    ExprEvaluator.Ctx evalCtx =
        (compiledExpr != null || !compiledKeys.isEmpty())
            ? new ExprEvaluator.Ctx(snes, baselineWram, List.of(), session.kb(), 0)
            : null;

    Map<String, Bucket> buckets = new HashMap<>();
    long[] totalHits = {0L};
    int[] prevPc = {-1};

    DebugHooks hook = new DebugHooks() {
      @Override
      public void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag) {
        int pc24 = ((bank & 0xFF) << 16) | (pc & 0xFFFF);
        boolean match =
            profileEveryExec
                || watchPcs.contains(pc24)
                || (hasOps && watchOps[opcode & 0xFF]);
        if (match) {
          recordExecHit(pc24, opcode, prevPc[0]);
        }
        prevPc[0] = pc24;
      }

      private void recordExecHit(int pc24, int opcode, int callerPc) {
        String key;
        Object val = null;
        if (evalCtx != null) {
          populateRegs(evalCtx, snes, pc24, opcode);
          if (!compiledKeys.isEmpty()) {
            key = formatCompositeKey(compiledKeys, evalCtx);
          } else {
            val = ExprEvaluator.display(compiledExpr, evalCtx);
            key = formatScalarKey(val);
          }
        } else {
          key = CpuState.formatPc24(pc24);
          val = pc24;
        }
        final Object bucketVal = val;
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(k, bucketVal));
        b.count++;
        totalHits[0]++;
        b.recordPc(callerPc >= 0 ? CpuState.formatPc24(callerPc) : CpuState.formatPc24(pc24), maxSamplePcs);
      }

      @Override
      public void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr) {
        if (!hasWramFilter) {
          return;
        }
        int bank = (fullAddress >>> 16) & 0xFF;
        int addr = fullAddress & 0xFFFF;
        int wramIdx;
        if (bank == 0x7E || bank == 0x7F) {
          wramIdx = ((bank & 1) << 16) | addr;
        } else if ((bank < 0x40 || (bank >= 0x80 && bank < 0xC0)) && addr < 0x2000) {
          wramIdx = addr;
        } else {
          return;
        }
        if (!watchWram.contains(wramIdx)) {
          return;
        }
        int writerPc24 = ((pcBank & 0xFF) << 16) | (pcAddr & 0xFFFF);
        String key;
        Object val = null;
        if (evalCtx != null) {
          populateRegs(evalCtx, snes, writerPc24, -1);
          evalCtx.var("addr", wramIdx);
          evalCtx.var("old", oldValue & 0xFF);
          evalCtx.var("val", newValue & 0xFF);
          if (!compiledKeys.isEmpty()) {
            key = formatCompositeKey(compiledKeys, evalCtx);
          } else {
            val = ExprEvaluator.display(compiledExpr, evalCtx);
            key = formatScalarKey(val);
          }
        } else {
          key = String.format(Locale.ROOT, "wram:%05X", wramIdx);
          val = wramIdx;
        }
        final Object bucketVal = val;
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(k, bucketVal));
        b.count++;
        totalHits[0]++;
        b.recordPc(CpuState.formatPc24(writerPc24), maxSamplePcs);
      }

      @Override
      public void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr) {}

      @Override
      public void onDmaTransfer(
          int channel, boolean hdma, boolean fromB, int aBank, int aAddr, int bAddr,
          int byteCount, int vramAddr, int cgramAddr, int oamAddr) {}

      @Override
      public void onPpuModeChange(int oldMode, int newMode, int frame, int vPos) {}

      @Override
      public void onBrightnessChange(int oldBrightness, int newBrightness, boolean forcedBlank, int frame) {}
    };

    long startCycles = snes.cycles;
    long instructionsRun = 0L;
    int framesRun = 0;
    String reason = "instructions";
    exec.hookBus().add(hook);
    try {
      while (true) {
        if (maxCycles > 0 && (snes.cycles - startCycles) >= maxCycles) {
          reason = "cycles";
          break;
        }
        if (maxInstructions > 0 && instructionsRun >= maxInstructions) {
          reason = "instructions";
          break;
        }
        if (maxFrames > 0 && framesRun >= maxFrames) {
          reason = "frames";
          break;
        }
        RunSpec spec = RunSpec.create().cancel(cancel);
        if (joypad != null) {
          spec.joypad(joypad);
        }
        long instrBudget = maxInstructions > 0
            ? (maxInstructions - instructionsRun)
            : ExecSession.DEFAULT_SAFETY_INSTRUCTIONS;
        if (maxCycles > 0) {
          long remCycles = maxCycles - (snes.cycles - startCycles);
          // Every 65C816 instruction consumes at least 12 master cycles.
          long cycleChunk = Math.max(1L, Math.min(4096L, remCycles / 12L));
          instrBudget = Math.min(instrBudget, cycleChunk);
        }
        spec.maxInstructions(instrBudget);
        if (maxFrames > 0) {
          spec.maxFrames(maxFrames - framesRun);
        }
        RunResult rr = exec.run(spec);
        instructionsRun += rr.instructions();
        framesRun += rr.framesRun();
        if (rr.reason() == StopReason.STOPPED) {
          reason = "stopped";
          break;
        }
        if (rr.reason() == StopReason.CANCELLED) {
          reason = "cancelled";
          break;
        }
        if (rr.reason() == StopReason.FRAMES && maxFrames > 0 && framesRun >= maxFrames) {
          reason = "frames";
          break;
        }
        if (maxCycles <= 0) {
          reason = rr.reason().id();
          break;
        }
      }
    } finally {
      exec.hookBus().remove(hook);
    }

    List<Bucket> sorted = new ArrayList<>(buckets.values());
    sorted.sort((b1, b2) -> {
      int cmp = Long.compare(b2.count, b1.count);
      return cmp != 0 ? cmp : b1.key.compareTo(b2.key);
    });
    int outCount = Math.min(limit, sorted.size());
    List<Map<String, Object>> entries = new ArrayList<>(outCount);
    Map<String, Long> counts = new LinkedHashMap<>(outCount);
    long hits = totalHits[0];
    for (int i = 0; i < outCount; i++) {
      Bucket b = sorted.get(i);
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("key", b.key);
      if (b.value != null) {
        row.put("value", b.value);
      }
      row.put("count", b.count);
      row.put("pct", hits == 0 ? 0.0 : Math.round((b.count * 10000.0) / hits) / 100.0);
      List<String> pcs = new ArrayList<>(b.samplePcs);
      row.put("sample_pcs", pcs);
      if (hasWramFilter) {
        row.put("writer_pcs", pcs);
      }
      if (!pcs.isEmpty()) {
        row.put("sample_pc", pcs.get(0));
      }
      entries.add(row);
      counts.put(b.key, b.count);
    }

    Map<String, Object> res = new LinkedHashMap<>();
    res.put("handle", handleId);
    res.put("reason", reason);
    res.put("instructions", instructionsRun);
    res.put("cycles", snes.cycles - startCycles);
    res.put("frames_run", framesRun);
    res.put("total_hits", hits);
    res.put("unique_keys", buckets.size());
    res.put("entries", entries);
    res.put("counts", counts);
    res.put("frame", exec.frame());
    res.put("pc", CpuState.formatPc24(exec.cpu().pc24()));
    return res;
  }

  private static void populateRegs(ExprEvaluator.Ctx ctx, Snes snes, int pc24, int opcode) {
    Cpu65816 c = snes.cpu;
    ctx.vars.put("a", (long) (c.a & 0xFFFF));
    ctx.vars.put("x", (long) (c.x & 0xFFFF));
    ctx.vars.put("y", (long) (c.y & 0xFFFF));
    ctx.vars.put("sp", (long) (c.sp & 0xFFFF));
    ctx.vars.put("pc", (long) (pc24 & 0xFFFF));
    ctx.vars.put("pc24", (long) (pc24 & 0xFFFFFF));
    ctx.vars.put("pb", (long) ((pc24 >>> 16) & 0xFF));
    ctx.vars.put("db", (long) (c.db & 0xFF));
    ctx.vars.put("dp", (long) (c.dp & 0xFFFF));
    ctx.vars.put("p", (long) (c.getFlags() & 0xFF));
    ctx.vars.put("e", c.e ? 1L : 0L);
    ctx.vars.put("frame", (long) snes.frames);
    if (opcode >= 0) {
      ctx.vars.put("opcode", (long) (opcode & 0xFF));
    }
  }

  private static String formatCompositeKey(
      Map<String, ExprEvaluator.Node> compiledKeys, ExprEvaluator.Ctx ctx) {
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, ExprEvaluator.Node> e : compiledKeys.entrySet()) {
      if (sb.length() > 0) {
        sb.append(',');
      }
      sb.append(e.getKey()).append('=').append(formatScalarKey(ExprEvaluator.display(e.getValue(), ctx)));
    }
    return sb.toString();
  }

  private static String formatScalarKey(Object val) {
    if (val instanceof Number n) {
      long v = n.longValue();
      return v >= 0 && v <= 0xFFFFFF ? String.format(Locale.ROOT, "0x%X", v) : Long.toString(v);
    }
    return String.valueOf(val);
  }

  private static Set<Integer> parseWramList(Object raw) {
    Set<Integer> out = new HashSet<>();
    if (raw == null) {
      return out;
    }
    List<Object> items = new ArrayList<>();
    if (raw instanceof List<?> l) {
      items.addAll(l);
    } else if (raw instanceof String s && s.contains(",")) {
      for (String part : s.split(",")) {
        if (!part.isBlank()) {
          items.add(part.trim());
        }
      }
    } else {
      items.add(raw);
    }
    for (Object item : items) {
      out.add(SnesAddress.parseWramOffset(item) & 0x1FFFF);
    }
    return out;
  }
}
