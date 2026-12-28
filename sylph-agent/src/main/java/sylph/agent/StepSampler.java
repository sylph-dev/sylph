package sylph.agent;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import sylph.core.SnesAddress;

/**
 * Per-frame probe expression and memory-range sampler for {@code sylph_step}. Compiles all
 * {@link ExprEvaluator} expressions upfront so syntax errors fail before stepping.
 */
public final class StepSampler {

  public static final int MAX_SAMPLES = 10_000;
  public static final int MAX_RANGES = 64;

  public record RangeSpec(String region, int offset, int length, String format) {}

  private final int sampleEvery;
  private final Map<String, ExprEvaluator.Node> compiledProbes;
  private final List<RangeSpec> ranges;
  private final List<Map<String, Object>> samples = new ArrayList<>();
  private boolean truncated;

  private StepSampler(
      int sampleEvery,
      Map<String, ExprEvaluator.Node> compiledProbes,
      List<RangeSpec> ranges) {
    this.sampleEvery = sampleEvery;
    this.compiledProbes = compiledProbes;
    this.ranges = ranges;
  }

  /**
   * Parses {@code sample_every}, {@code probes}, and {@code ranges} from {@code sylph_step} args,
   * returning {@code null} when none of them are supplied.
   */
  public static StepSampler fromArgs(Map<String, Object> args) {
    if (args == null) {
      return null;
    }
    Object rawEvery = args.get("sample_every");
    Object rawProbes = args.get("probes");
    Object rawRanges = args.get("ranges");
    if (rawEvery == null && rawProbes == null && rawRanges == null) {
      return null;
    }
    int sampleEvery = 1;
    if (rawEvery != null) {
      if (rawEvery instanceof Number n) {
        sampleEvery = n.intValue();
      } else {
        sampleEvery = Integer.parseInt(String.valueOf(rawEvery).trim());
      }
      if (sampleEvery < 1) {
        throw new IllegalArgumentException("sample_every must be >= 1 (got " + sampleEvery + ")");
      }
    }

    Map<String, ExprEvaluator.Node> probes = new LinkedHashMap<>();
    if (rawProbes != null) {
      if (!(rawProbes instanceof Map<?, ?> pm)) {
        throw new IllegalArgumentException("probes must be an object mapping name -> expression");
      }
      for (Map.Entry<?, ?> e : pm.entrySet()) {
        String name = String.valueOf(e.getKey()).trim();
        if (name.isEmpty()) {
          throw new IllegalArgumentException("Probe name cannot be empty");
        }
        String expr = e.getValue() == null ? "" : String.valueOf(e.getValue());
        probes.put(name, ExprEvaluator.compile(expr));
      }
    }

    List<RangeSpec> ranges = new ArrayList<>();
    if (rawRanges != null) {
      if (!(rawRanges instanceof List<?> rl)) {
        throw new IllegalArgumentException("ranges must be an array of {region, offset, length}");
      }
      if (rl.size() > MAX_RANGES) {
        throw new IllegalArgumentException(
            "Too many sample ranges (" + rl.size() + "; max " + MAX_RANGES + ")");
      }
      for (Object item : rl) {
        if (!(item instanceof Map<?, ?> rm)) {
          throw new IllegalArgumentException("Each entry in ranges must be an object");
        }
        String region = rm.get("region") != null
            ? String.valueOf(rm.get("region")).trim().toLowerCase(Locale.ROOT)
            : "wram";
        Object rawOff = rm.containsKey("offset") ? rm.get("offset") : rm.get("address");
        int offset = "wram".equals(region) && rawOff != null
            ? SnesAddress.parseWramOffset(rawOff)
            : parseOffset(rawOff);
        Object rawLen = rm.get("length");
        if (rawLen == null) {
          throw new IllegalArgumentException("Each sample range requires 'length'");
        }
        int length = parseOffset(rawLen);
        if (length < 1 || length > AgentSession.MAX_READ_BYTES) {
          throw new IllegalArgumentException(
              "Sample range length out of bounds (1.." + AgentSession.MAX_READ_BYTES + "): " + length);
        }
        String fmt = rm.get("format") != null
            ? String.valueOf(rm.get("format")).trim().toLowerCase(Locale.ROOT)
            : "base64";
        if (!"base64".equals(fmt) && !"b64".equals(fmt) && !"hex".equals(fmt)) {
          throw new IllegalArgumentException(
              "Sample range format must be 'base64' or 'hex' (got '" + fmt + "')");
        }
        ranges.add(new RangeSpec(region, offset, length, fmt));
      }
    }

    return new StepSampler(sampleEvery, probes, ranges);
  }

  private static int parseOffset(Object raw) {
    if (raw == null) {
      return 0;
    }
    if (raw instanceof Number n) {
      return n.intValue();
    }
    String s = String.valueOf(raw).trim();
    if (s.isEmpty()) {
      return 0;
    }
    if (s.contains(":") || s.toLowerCase(Locale.ROOT).startsWith("rom:")) {
      return SnesAddress.parseCpu24(s, 0);
    }
    if (s.startsWith("0x") || s.startsWith("0X")) {
      return Integer.parseUnsignedInt(s.substring(2), 16);
    }
    if (s.startsWith("$")) {
      return Integer.parseUnsignedInt(s.substring(1), 16);
    }
    return Integer.parseInt(s);
  }

  public boolean hasProbes() {
    return !compiledProbes.isEmpty();
  }

  public boolean shouldSample(int framesElapsed) {
    return framesElapsed > 0 && (framesElapsed % sampleEvery) == 0;
  }

  public void capture(AgentSession session, int framesElapsed, byte[] baselineWram) {
    if (samples.size() >= MAX_SAMPLES) {
      truncated = true;
      return;
    }
    Map<String, Object> entry = new LinkedHashMap<>();
    entry.put("frame", session.snes().frames);
    if (!compiledProbes.isEmpty()) {
      ExprEvaluator.Ctx ctx =
          new ExprEvaluator.Ctx(
              session.snes(), baselineWram, session.tracer().stepEvents, session.kb(), framesElapsed);
      Map<String, Object> vals = new LinkedHashMap<>();
      for (Map.Entry<String, ExprEvaluator.Node> e : compiledProbes.entrySet()) {
        vals.put(e.getKey(), ExprEvaluator.display(e.getValue(), ctx));
      }
      entry.put("probes", vals);
    }
    if (!ranges.isEmpty()) {
      List<Map<String, Object>> slices = new ArrayList<>(ranges.size());
      for (RangeSpec r : ranges) {
        byte[] raw = session.readRawBytesPublic(r.region(), r.offset(), r.length());
        Map<String, Object> sm = new LinkedHashMap<>();
        sm.put("region", r.region());
        sm.put("offset", String.format(Locale.ROOT, "0x%06X", r.offset()));
        sm.put("length", raw.length);
        if ("hex".equals(r.format())) {
          sm.put("encoding", "hex");
          sm.put("data", AgentSession.toLowerHex(raw));
        } else {
          sm.put("encoding", "base64");
          sm.put("data", Base64.getEncoder().encodeToString(raw));
        }
        slices.add(sm);
      }
      entry.put("ranges", slices);
    }
    samples.add(entry);
  }

  public List<Map<String, Object>> samples() {
    return samples;
  }

  public boolean isTruncated() {
    return truncated;
  }
}
