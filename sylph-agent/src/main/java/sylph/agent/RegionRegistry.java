package sylph.agent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import sylph.core.CartHeader;
import sylph.core.SaveState;
import sylph.core.Snes;
import sylph.core.SnesAddress;
import sylph.discovery.KnowledgeBase;

/**
 * Multi-region / multi-ROM session coordinator and lockstep execution engine.
 *
 * <p>Manages one or more independent {@link AgentSession} instances keyed by normalized slug IDs
 * ({@code ^[a-z0-9][a-z0-9_-]{0,31}$}), maintains lock-free volatile state snapshots for HTTP
 * status/region/lockstep polling, and implements the {@code sylph_lockstep} built-in tool with a
 * strict global lock ordering (ascending region ID) to prevent deadlocks.
 */
public final class RegionRegistry {

  public static final String DEFAULT_PRIMARY_REGION = "main";
  public static final Pattern REGION_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,31}$");
  public static final Set<String> RESERVED_REGION_IDS = Set.of("lockstep", "all");

  public static final int FRAME_WIDTH = 256;
  public static final int FRAME_HEIGHT = 224;
  public static final int FRAME_PIXELS = FRAME_WIDTH * FRAME_HEIGHT;
  public static final int MAX_DIFF_BYTES = 131_072;
  public static final int DEFAULT_MAX_DIFFS = 256;
  public static final int MAX_DIFF_ENTRIES = 4096;
  private static final int MAX_STEP_SYMBOL_DIVERGENCES = 64;

  private static final Set<String> MEMORY_SPACE_TOOLS =
      Set.of("sylph_read", "sylph_probe", "sylph_exec", "sylph_poke", "sylph_freeze", "sylph_mem");
  private static final Set<String> MEMORY_SPACES =
      Set.of("wram", "vram", "cgram", "oam", "aram", "sram", "rom", "bus");

  /** Raised when a syntactically valid region ID is not present in the registry (HTTP 404). */
  public static final class RegionNotFoundException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final String regionId;

    public RegionNotFoundException(String regionId) {
      super("Unknown region: '" + regionId + "'");
      this.regionId = regionId;
    }

    public String regionId() {
      return regionId;
    }
  }

  /** Immutable lock-free snapshot of a region's cartridge and execution metadata (no host paths). */
  public record RegionSnapshot(
      String romName,
      String romSha256,
      int physicalRomBytes,
      String mapper,
      String headerRegion,
      int headerRegionCode,
      boolean pal,
      int revision,
      int frame,
      String mode,
      boolean tainted,
      String pc,
      String stateHash,
      String screenHash,
      long capturedNanos) {}

  /** Optional live runtime overlay supplied by {@code WebServer} without taking session locks. */
  public record RuntimeOverlay(
      boolean busy,
      String runningTool,
      boolean playRunning,
      Integer frameOverride,
      String modeOverride,
      Boolean taintedOverride) {
    public static final RuntimeOverlay IDLE =
        new RuntimeOverlay(false, null, false, null, null, null);
  }

  /** Lock-free callback providing HTTP/Play-Mode runtime state for a region ID. */
  @FunctionalInterface
  public interface RuntimeOverlayProvider {
    RuntimeOverlay overlayFor(String regionId);
  }

  /** Immutable lockstep configuration snapshot published atomically via {@code volatile}. */
  public record LockstepConfig(
      boolean enabled,
      List<String> members,
      Map<String, Integer> offsets,
      boolean broadcastInput) {}

  /** Action executed while holding all targeted region {@link AgentSession} monitors. */
  @FunctionalInterface
  public interface LockedAction<T> {
    T run() throws IOException;
  }

  /** Void action executed while holding all targeted region {@link AgentSession} monitors. */
  @FunctionalInterface
  public interface LockedVoidAction {
    void run() throws IOException;
  }

  /** One registered ROM region and its lock-free published snapshot. */
  public static final class RegionEntry {
    public final String id;
    public final AgentSession session;
    public final boolean primary;
    private volatile RegionSnapshot snapshot;

    RegionEntry(String id, AgentSession session, boolean primary, boolean includeHashes) {
      this.id = id;
      this.session = Objects.requireNonNull(session, "session");
      this.primary = primary;
      this.snapshot = captureSnapshot(session, includeHashes, null);
    }

    public RegionSnapshot snapshot() {
      return snapshot;
    }

    /**
     * Updates the volatile snapshot from {@link #session}. Call while holding
     * {@code synchronized (session)} (or before publishing the session to other threads).
     */
    public void refreshFromSession(boolean includeHashes) {
      this.snapshot = captureSnapshot(session, includeHashes, this.snapshot);
    }

    private static RegionSnapshot captureSnapshot(
        AgentSession session, boolean includeHashes, RegionSnapshot prev) {
      Snes snes = session.snes();
      CartHeader h = (snes != null && snes.cart != null) ? snes.cart.header : null;
      String romName = session.currentRomName();
      String sha = h != null && h.sha256 != null ? h.sha256 : "";
      int physBytes = 0;
      if (snes != null && snes.cart != null) {
        physBytes = snes.cart.physicalRomSize > 0 ? snes.cart.physicalRomSize : snes.cart.romSize;
      }
      String mapper = h != null ? h.mappingName() : "Unknown";
      int regCode = h != null ? (h.region & 0xFF) : 0;
      String headerReg = h != null ? headerRegionName(regCode) : "Unknown";
      boolean pal = h != null && h.pal;
      int revision = h != null ? (h.version & 0xFF) : 0;
      int frame = snes != null ? snes.frames : 0;
      String mode = session.mode();
      boolean tainted = session.isTainted();
      String pc = snes != null
          ? String.format(Locale.ROOT, "%02X:%04X", snes.cpu.k & 0xFF, snes.cpu.pc & 0xFFFF)
          : "00:0000";
      String stateHash;
      String screenHash;
      if (includeHashes && snes != null) {
        session.ensureFrameRendered();
        stateHash = snes.stateHashHex();
        screenHash = computeScreenHashHex(snes.ppu.argbFrameBuffer);
      } else if (prev != null) {
        stateHash = prev.stateHash();
        screenHash = prev.screenHash();
      } else {
        stateHash = "";
        screenHash = "";
      }
      return new RegionSnapshot(
          romName, sha, physBytes, mapper, headerReg, regCode, pal, revision,
          frame, mode, tainted, pc, stateHash, screenHash, System.nanoTime());
    }
  }

  private final String primaryId;
  private final Map<String, RegionEntry> entries;
  private final RegionEntry primaryEntry;
  private final Object configLock = new Object();
  private volatile LockstepConfig lockstepConfig =
      new LockstepConfig(false, List.of(), Map.of(), true);

  public RegionRegistry(String primaryId, Map<String, AgentSession> sessions) {
    this(primaryId, sessions, true);
  }

  private RegionRegistry(
      String rawPrimaryId, Map<String, AgentSession> sessions, boolean initialHashes) {
    if (sessions == null || sessions.isEmpty()) {
      throw new IllegalArgumentException("RegionRegistry requires at least one region session");
    }
    String normPrimary = normalizeRegionId(rawPrimaryId == null ? DEFAULT_PRIMARY_REGION : rawPrimaryId);
    Map<String, RegionEntry> ordered = new LinkedHashMap<>();
    for (Map.Entry<String, AgentSession> e : sessions.entrySet()) {
      String id = normalizeRegionId(e.getKey());
      if (ordered.containsKey(id)) {
        throw new IllegalArgumentException("Duplicate region ID: '" + id + "'");
      }
      AgentSession s = Objects.requireNonNull(e.getValue(), "Null session for region '" + id + "'");
      ordered.put(id, new RegionEntry(id, s, id.equals(normPrimary), initialHashes));
    }
    RegionEntry prim = ordered.get(normPrimary);
    if (prim == null) {
      throw new IllegalArgumentException(
          "Primary region '" + normPrimary + "' is not present in sessions");
    }
    this.primaryId = normPrimary;
    this.entries = Collections.unmodifiableMap(ordered);
    this.primaryEntry = prim;
  }

  /** Creates a lightweight single-region registry for {@code session} (ID {@code "main"}). */
  public static RegionRegistry single(AgentSession session) {
    return single(DEFAULT_PRIMARY_REGION, session);
  }

  /** Creates a lightweight single-region registry without eager frame hashing. */
  public static RegionRegistry single(String primaryId, AgentSession session) {
    Map<String, AgentSession> m = new LinkedHashMap<>();
    m.put(primaryId, session);
    return new RegionRegistry(primaryId, m, false);
  }

  /** Normalizes (trim + lowercase) and validates a region ID slug, rejecting reserved keywords. */
  public static String normalizeRegionId(String raw) {
    if (raw == null) {
      throw new IllegalArgumentException(
          "Invalid region ID: null (must match ^[a-z0-9][a-z0-9_-]{0,31}$)");
    }
    String norm = raw.trim().toLowerCase(Locale.ROOT);
    if (!REGION_ID_PATTERN.matcher(norm).matches()) {
      throw new IllegalArgumentException(
          "Invalid region ID: '" + raw + "' (must match ^[a-z0-9][a-z0-9_-]{0,31}$)");
    }
    if (RESERVED_REGION_IDS.contains(norm)) {
      throw new IllegalArgumentException(
          "Invalid region ID: '" + norm + "' is reserved");
    }
    return norm;
  }

  public static boolean isLockstepTool(String toolName) {
    if (toolName == null || toolName.isBlank()) return false;
    String norm = toolName.trim().toLowerCase(Locale.ROOT);
    if (!norm.startsWith("sylph_")) {
      norm = "sylph_" + norm;
    }
    return "sylph_lockstep".equals(norm) || "sylph_regions".equals(norm);
  }

  public static boolean isMemorySpaceRegionTool(String toolName) {
    if (toolName == null || toolName.isBlank()) return false;
    String norm = toolName.trim().toLowerCase(Locale.ROOT);
    if (!norm.startsWith("sylph_")) {
      norm = "sylph_" + norm;
    }
    return MEMORY_SPACE_TOOLS.contains(norm);
  }

  public static boolean isMemorySpaceName(String value) {
    if (value == null) return false;
    return MEMORY_SPACES.contains(value.trim().toLowerCase(Locale.ROOT));
  }

  /** Maps a SNES cartridge header destination code ({@code $FFD9}) to a readable region label. */
  public static String headerRegionName(int code) {
    int c = code & 0xFF;
    return switch (c) {
      case 0x00 -> "Japan (NTSC)";
      case 0x01 -> "USA (NTSC)";
      case 0x02 -> "Europe (PAL)";
      case 0x03 -> "Sweden (PAL)";
      case 0x04 -> "Finland (PAL)";
      case 0x05 -> "Denmark (PAL)";
      case 0x06 -> "France (PAL)";
      case 0x07 -> "Netherlands (PAL)";
      case 0x08 -> "Spain (PAL)";
      case 0x09 -> "Germany (PAL)";
      case 0x0A -> "Italy (PAL)";
      case 0x0B -> "China (PAL)";
      case 0x0C -> "Indonesia (PAL)";
      case 0x0D -> "South Korea (NTSC)";
      case 0x0E -> "Common (NTSC)";
      case 0x0F -> "Canada (NTSC)";
      case 0x10 -> "Brazil (NTSC)";
      case 0x11 -> "Australia (PAL)";
      default -> String.format(Locale.ROOT, "Unknown (0x%02X)", c);
    };
  }

  /** Computes a deterministic 64-bit FNV-1a lowercase hex hash of a 256x224 RGB framebuffer. */
  public static String computeScreenHashHex(int[] argbPixels) {
    long h = 0xcbf29ce484222325L;
    if (argbPixels != null) {
      int n = Math.min(argbPixels.length, FRAME_PIXELS);
      for (int i = 0; i < n; i++) {
        h ^= (argbPixels[i] & 0x00FFFFFF);
        h *= 0x100000001b3L;
      }
    }
    return String.format(Locale.ROOT, "%016x", h);
  }

  public String primaryId() {
    return primaryId;
  }

  public RegionEntry primary() {
    return primaryEntry;
  }

  public int size() {
    return entries.size();
  }

  public boolean isMultiRegion() {
    return entries.size() > 1;
  }

  public Collection<RegionEntry> entries() {
    return entries.values();
  }

  public List<String> ids() {
    return List.copyOf(entries.keySet());
  }

  public boolean has(String regionId) {
    return regionId != null && entries.containsKey(regionId);
  }

  /** Returns {@code true} if {@code raw} is a valid non-reserved slug registered here. */
  public boolean hasNormalized(String raw) {
    if (raw == null) return false;
    String norm = raw.trim().toLowerCase(Locale.ROOT);
    return REGION_ID_PATTERN.matcher(norm).matches()
        && !RESERVED_REGION_IDS.contains(norm)
        && entries.containsKey(norm);
  }

  public RegionEntry get(String normalizedId) {
    return normalizedId == null ? null : entries.get(normalizedId);
  }

  /**
   * Resolves a raw region ID string (trimmed + lowercased). Throws {@link IllegalArgumentException}
   * on invalid/reserved syntax (HTTP 400) or {@link RegionNotFoundException} if unknown (HTTP 404).
   */
  public RegionEntry require(String rawRegionId) {
    String norm = normalizeRegionId(rawRegionId);
    RegionEntry entry = entries.get(norm);
    if (entry == null) {
      throw new RegionNotFoundException(norm);
    }
    return entry;
  }

  /** Returns the current immutable lockstep configuration (lock-free). */
  public LockstepConfig lockstepConfig() {
    return lockstepConfig;
  }

  /**
   * Updates lockstep configuration atomically under {@code configLock} (never acquires any session
   * monitor). Validates that all referenced member/offset region IDs exist and that at least 2
   * distinct members are configured when {@code enabled=true}.
   */
  public LockstepConfig configureLockstep(Map<String, Object> args) {
    Map<String, Object> safe = args == null ? Map.of() : args;
    synchronized (configLock) {
      LockstepConfig prev = this.lockstepConfig;
      boolean enabled = prev.enabled();
      if (safe.containsKey("enabled") && safe.get("enabled") != null) {
        if (!(safe.get("enabled") instanceof Boolean b)) {
          throw new IllegalArgumentException("'enabled' must be a boolean");
        }
        enabled = b;
      }
      boolean broadcastInput = prev.broadcastInput();
      if (safe.containsKey("broadcast_input") && safe.get("broadcast_input") != null) {
        if (!(safe.get("broadcast_input") instanceof Boolean b)) {
          throw new IllegalArgumentException("'broadcast_input' must be a boolean");
        }
        broadcastInput = b;
      }
      List<String> members = prev.members();
      if (safe.containsKey("members") && safe.get("members") != null) {
        if (!(safe.get("members") instanceof List<?> rawList)) {
          throw new IllegalArgumentException("'members' must be a JSON array of region IDs");
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (Object item : rawList) {
          String id = normalizeRegionId(item == null ? null : String.valueOf(item));
          if (!entries.containsKey(id)) {
            throw new IllegalArgumentException("Unknown lockstep member region: '" + id + "'");
          }
          dedup.add(id);
        }
        members = List.copyOf(dedup);
      }
      Map<String, Integer> offsets = new LinkedHashMap<>();
      if (safe.containsKey("offsets") && safe.get("offsets") != null) {
        if (!(safe.get("offsets") instanceof Map<?, ?> rawOffsets)) {
          throw new IllegalArgumentException("'offsets' must be a JSON object mapping region ID -> integer");
        }
        for (String m : members) {
          offsets.put(m, 0);
        }
        for (Map.Entry<?, ?> oe : rawOffsets.entrySet()) {
          String id = normalizeRegionId(oe.getKey() == null ? null : String.valueOf(oe.getKey()));
          if (!entries.containsKey(id)) {
            throw new IllegalArgumentException("Unknown region in 'offsets': '" + id + "'");
          }
          int off = parseStrictInt(oe.getValue(), "offsets." + id);
          offsets.put(id, off);
        }
      } else {
        for (String m : members) {
          offsets.put(m, prev.offsets().getOrDefault(m, 0));
        }
      }
      if (enabled && members.size() < 2) {
        throw new IllegalArgumentException(
            "Lockstep requires at least 2 distinct members when enabled (got " + members.size() + ")");
      }
      LockstepConfig next =
          new LockstepConfig(enabled, members, Collections.unmodifiableMap(offsets), broadcastInput);
      this.lockstepConfig = next;
      return next;
    }
  }

  /** Lock-free builder for the {@code regions} array returned by HTTP and tool endpoints. */
  public List<Map<String, Object>> buildRegionsList(RuntimeOverlayProvider overlays) {
    LockstepConfig cfg = this.lockstepConfig;
    Set<String> memberSet = new LinkedHashSet<>(cfg.members());
    List<Map<String, Object>> out = new ArrayList<>(entries.size());
    for (RegionEntry e : entries.values()) {
      RegionSnapshot snap = e.snapshot();
      RuntimeOverlay ov = overlays != null ? overlays.overlayFor(e.id) : RuntimeOverlay.IDLE;
      if (ov == null) ov = RuntimeOverlay.IDLE;
      Map<String, Object> item = new LinkedHashMap<>();
      item.put("id", e.id);
      item.put("primary", e.primary);
      item.put("rom_name", snap.romName());
      item.put("rom_sha256", snap.romSha256());
      item.put("physical_rom_bytes", snap.physicalRomBytes());
      item.put("mapper", snap.mapper());
      item.put("header_region", snap.headerRegion());
      item.put("header_region_code", snap.headerRegionCode());
      item.put("pal", snap.pal());
      item.put("revision", snap.revision());
      item.put("frame", ov.frameOverride() != null ? ov.frameOverride() : snap.frame());
      item.put("mode", ov.modeOverride() != null ? ov.modeOverride() : snap.mode());
      item.put("tainted", ov.taintedOverride() != null ? ov.taintedOverride() : snap.tainted());
      item.put("busy", ov.busy());
      if (ov.runningTool() != null) {
        item.put("running_tool", ov.runningTool());
      }
      item.put("play_running", ov.playRunning());
      item.put("lockstep", cfg.enabled() && memberSet.contains(e.id));
      item.put("frame_offset", cfg.offsets().getOrDefault(e.id, 0));
      out.add(item);
    }
    return out;
  }

  /** Lock-free builder for {@code GET /api/lockstep} and {@code POST /api/lockstep}. */
  public Map<String, Object> buildLockstepStatusPayload(
      RuntimeOverlayProvider overlays, boolean includeRegions) {
    LockstepConfig cfg = this.lockstepConfig;
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("enabled", cfg.enabled());
    out.put("members", cfg.members());
    Map<String, Object> offsetsOut = new LinkedHashMap<>();
    for (Map.Entry<String, Integer> oe : cfg.offsets().entrySet()) {
      offsetsOut.put(oe.getKey(), oe.getValue());
    }
    out.put("offsets", offsetsOut);
    out.put("broadcast_input", cfg.broadcastInput());
    out.put("primary_region", primaryId);
    Map<String, Object> states = new LinkedHashMap<>();
    for (RegionEntry e : entries.values()) {
      RegionSnapshot snap = e.snapshot();
      RuntimeOverlay ov = overlays != null ? overlays.overlayFor(e.id) : RuntimeOverlay.IDLE;
      if (ov == null) ov = RuntimeOverlay.IDLE;
      Map<String, Object> st = new LinkedHashMap<>();
      st.put("frame", ov.frameOverride() != null ? ov.frameOverride() : snap.frame());
      st.put("pc", snap.pc());
      st.put("state_hash", snap.stateHash());
      st.put("screen_hash", snap.screenHash());
      st.put("tainted", ov.taintedOverride() != null ? ov.taintedOverride() : snap.tainted());
      st.put("play_running", ov.playRunning());
      states.put(e.id, st);
    }
    out.put("states", states);
    if (includeRegions) {
      out.put("regions", buildRegionsList(overlays));
    }
    return out;
  }

  /**
   * Acquires {@code synchronized (entry.session)} monitors in strict ascending {@code entry.id}
   * order (deduplicated) to guarantee deadlock freedom across concurrent callers.
   */
  public static <T> T withLocks(Collection<RegionEntry> targets, LockedAction<T> action)
      throws IOException {
    if (targets == null || targets.isEmpty()) {
      return action.run();
    }
    Map<String, RegionEntry> dedup = new LinkedHashMap<>();
    for (RegionEntry e : targets) {
      if (e != null) {
        dedup.putIfAbsent(e.id, e);
      }
    }
    List<RegionEntry> sorted = new ArrayList<>(dedup.values());
    sorted.sort(Comparator.comparing(e -> e.id));
    return lockRecursive(sorted, 0, action);
  }

  private static <T> T lockRecursive(
      List<RegionEntry> sorted, int idx, LockedAction<T> action) throws IOException {
    if (idx >= sorted.size()) {
      return action.run();
    }
    synchronized (sorted.get(idx).session) {
      return lockRecursive(sorted, idx + 1, action);
    }
  }

  public static void withLocksVoid(Collection<RegionEntry> targets, LockedVoidAction action)
      throws IOException {
    withLocks(targets, () -> {
      action.run();
      return null;
    });
  }

  /**
   * Preview of the region IDs that a {@code sylph_lockstep} invocation will touch (sorted).
   * Returns an empty list for config-only operations ({@code configure}).
   */
  public List<RegionEntry> resolveLockstepParticipants(Map<String, Object> args) {
    Map<String, Object> safe = args == null ? Map.of() : args;
    String op = normalizeOp(safe);
    return switch (op) {
      case "status", "get", "regions" -> new ArrayList<>(entries.values());
      case "configure" -> List.of();
      case "step", "save_pair", "load_pair", "delete_pair" ->
          resolveTargetMembers(safe, false, false);
      case "list_pairs" -> resolveTargetMembers(safe, true, false);
      case "diff" -> resolveDiffParticipantsPreview(safe);
      default -> List.of();
    };
  }

  private List<RegionEntry> resolveDiffParticipantsPreview(Map<String, Object> args) {
    String mode = args.get("mode") != null
        ? String.valueOf(args.get("mode")).trim().toLowerCase(Locale.ROOT)
        : "screen";
    LinkedHashMap<String, RegionEntry> out = new LinkedHashMap<>();
    if ("symbols".equals(mode)) {
      if (args.get("symbol_map") instanceof List<?> list) {
        for (Object item : list) {
          if (item instanceof Map<?, ?> m && m.get("addresses") instanceof Map<?, ?> addrs) {
            for (Object k : addrs.keySet()) {
              String raw = k == null ? null : String.valueOf(k);
              if (hasNormalized(raw)) {
                RegionEntry e = require(raw);
                out.putIfAbsent(e.id, e);
              }
            }
          }
        }
      }
      if (args.get("members") instanceof List<?> ml) {
        for (Object item : ml) {
          String raw = item == null ? null : String.valueOf(item);
          if (hasNormalized(raw)) {
            RegionEntry e = require(raw);
            out.putIfAbsent(e.id, e);
          }
        }
      }
    }
    if (args.get("region_a") != null) {
      String raw = String.valueOf(args.get("region_a"));
      if (hasNormalized(raw)) {
        RegionEntry e = require(raw);
        out.putIfAbsent(e.id, e);
      }
    }
    if (args.get("region_b") != null) {
      String raw = String.valueOf(args.get("region_b"));
      if (hasNormalized(raw)) {
        RegionEntry e = require(raw);
        out.putIfAbsent(e.id, e);
      }
    }
    if (out.isEmpty()) {
      LockstepConfig cfg = this.lockstepConfig;
      for (String m : cfg.members()) {
        RegionEntry e = entries.get(m);
        if (e != null) out.putIfAbsent(e.id, e);
      }
    }
    if (out.isEmpty() && "symbols".equals(mode)) {
      for (RegionEntry e : entries.values()) {
        out.putIfAbsent(e.id, e);
      }
    }
    return new ArrayList<>(out.values());
  }

  /** Executes the {@code sylph_lockstep} tool without viewer callbacks. */
  public Map<String, Object> dispatchLockstep(Map<String, Object> args) throws IOException {
    return dispatchLockstep(args, null, null);
  }

  /**
   * Executes the {@code sylph_lockstep} tool.
   *
   * @param args tool arguments
   * @param overlays optional lock-free runtime status overlay (used by {@code WebServer})
   * @param onRegionMutated optional callback invoked for each mutated region ID while its session
   *     monitor is held (used by {@code WebServer} to refresh {@code ViewerTap} / caches)
   */
  public Map<String, Object> dispatchLockstep(
      Map<String, Object> args,
      RuntimeOverlayProvider overlays,
      Consumer<String> onRegionMutated) throws IOException {
    Map<String, Object> safe = args == null ? Map.of() : args;
    String op = normalizeOp(safe);
    return switch (op) {
      case "status", "get" -> opStatus(overlays);
      case "regions" -> opRegions(overlays);
      case "configure" -> opConfigure(safe, overlays);
      case "step" -> opStep(safe, onRegionMutated);
      case "save_pair" -> opSavePair(safe);
      case "load_pair" -> opLoadPair(safe, onRegionMutated);
      case "list_pairs" -> opListPairs(safe);
      case "delete_pair" -> opDeletePair(safe);
      case "diff" -> opDiff(safe);
      default -> throw new IllegalArgumentException(
          "Unknown sylph_lockstep op: '" + op + "'. Valid ops: status (get), regions, configure, "
              + "step, save_pair, load_pair, list_pairs, delete_pair, diff");
    };
  }

  private static String normalizeOp(Map<String, Object> args) {
    Object raw = args.get("op");
    if (raw == null) return "status";
    String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
    return s.isEmpty() ? "status" : s;
  }

  private Map<String, Object> opStatus(RuntimeOverlayProvider overlays) throws IOException {
    withLocksVoid(entries.values(), () -> {
      for (RegionEntry e : entries.values()) {
        e.refreshFromSession(true);
      }
    });
    return buildLockstepStatusPayload(overlays, true);
  }

  private Map<String, Object> opRegions(RuntimeOverlayProvider overlays) throws IOException {
    withLocksVoid(entries.values(), () -> {
      for (RegionEntry e : entries.values()) {
        e.refreshFromSession(false);
      }
    });
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("ok", true);
    out.put("primary_region", primaryId);
    out.put("count", entries.size());
    out.put("regions", buildRegionsList(overlays));
    return out;
  }

  private Map<String, Object> opConfigure(
      Map<String, Object> args, RuntimeOverlayProvider overlays) throws IOException {
    configureLockstep(args);
    withLocksVoid(entries.values(), () -> {
      for (RegionEntry e : entries.values()) {
        e.refreshFromSession(true);
      }
    });
    return buildLockstepStatusPayload(overlays, true);
  }

  private List<RegionEntry> resolveTargetMembers(
      Map<String, Object> args, boolean fallbackToAll, boolean requireAtLeastOne) {
    if (args.containsKey("members") && args.get("members") != null) {
      if (!(args.get("members") instanceof List<?> rawList)) {
        throw new IllegalArgumentException("'members' must be a JSON array of region IDs");
      }
      List<RegionEntry> out = new ArrayList<>();
      Set<String> seen = new LinkedHashSet<>();
      for (Object item : rawList) {
        RegionEntry entry = require(item == null ? null : String.valueOf(item));
        if (seen.add(entry.id)) {
          out.add(entry);
        }
      }
      if (requireAtLeastOne && out.isEmpty()) {
        throw new IllegalArgumentException("'members' cannot be empty");
      }
      return out;
    }
    LockstepConfig cfg = this.lockstepConfig;
    if (!cfg.members().isEmpty()) {
      List<RegionEntry> out = new ArrayList<>(cfg.members().size());
      for (String id : cfg.members()) {
        RegionEntry entry = entries.get(id);
        if (entry != null) out.add(entry);
      }
      if (!out.isEmpty() || !requireAtLeastOne) {
        return out;
      }
    }
    if (fallbackToAll) {
      return new ArrayList<>(entries.values());
    }
    if (requireAtLeastOne) {
      throw new IllegalArgumentException(
          "No lockstep members configured; pass 'members' or call sylph_lockstep op='configure' first");
    }
    return List.of();
  }

  private Map<String, Object> opStep(
      Map<String, Object> args, Consumer<String> onRegionMutated) throws IOException {
    List<RegionEntry> targets = resolveTargetMembers(args, false, true);
    Set<String> targetIds = new LinkedHashSet<>();
    for (RegionEntry e : targets) targetIds.add(e.id);

    String sharedTimeline = args.get("timeline") != null
        ? String.valueOf(args.get("timeline"))
        : (args.get("script") != null ? String.valueOf(args.get("script")) : null);
    if (sharedTimeline != null && sharedTimeline.isBlank()) {
      sharedTimeline = null;
    }

    Map<String, String> perRegionTimeline = new LinkedHashMap<>();
    if (args.containsKey("per_region_timeline") && args.get("per_region_timeline") != null) {
      if (!(args.get("per_region_timeline") instanceof Map<?, ?> rawMap)) {
        throw new IllegalArgumentException("'per_region_timeline' must be a JSON object");
      }
      for (Map.Entry<?, ?> pe : rawMap.entrySet()) {
        String id = require(pe.getKey() == null ? null : String.valueOf(pe.getKey())).id;
        if (!targetIds.contains(id)) {
          throw new IllegalArgumentException(
              "per_region_timeline key '" + id + "' is not in target members " + targetIds);
        }
        String tl = pe.getValue() == null ? null : String.valueOf(pe.getValue());
        perRegionTimeline.put(id, tl != null && !tl.isBlank() ? tl : null);
      }
    }

    boolean syncOffsets = Boolean.TRUE.equals(args.get("sync_offsets"));
    boolean hasFrames = args.containsKey("frames") && args.get("frames") != null;
    int framesArg;
    if (hasFrames) {
      framesArg = parseStrictInt(args.get("frames"), "frames");
      if (framesArg < 0) {
        throw new IllegalArgumentException("'frames' must be >= 0 (got " + framesArg + ")");
      }
    } else if (sharedTimeline != null || !perRegionTimeline.isEmpty() || syncOffsets) {
      framesArg = 0;
    } else {
      framesArg = 1;
    }

    int repeat = 1;
    if (args.containsKey("repeat") && args.get("repeat") != null) {
      repeat = Math.max(1, Math.min(2000, parseStrictInt(args.get("repeat"), "repeat")));
    }

    String until = args.get("until") != null
        ? String.valueOf(args.get("until"))
        : (args.get("condition") != null ? String.valueOf(args.get("condition")) : null);
    if (until != null && until.isBlank()) {
      until = null;
    }

    LockstepConfig cfg = this.lockstepConfig;
    Map<String, Integer> offsets = new LinkedHashMap<>();
    for (RegionEntry e : targets) {
      offsets.put(e.id, cfg.offsets().getOrDefault(e.id, 0));
    }
    if (args.containsKey("offsets") && args.get("offsets") != null) {
      if (!(args.get("offsets") instanceof Map<?, ?> rawOff)) {
        throw new IllegalArgumentException("'offsets' must be a JSON object");
      }
      for (Map.Entry<?, ?> oe : rawOff.entrySet()) {
        String id = require(oe.getKey() == null ? null : String.valueOf(oe.getKey())).id;
        offsets.put(id, parseStrictInt(oe.getValue(), "offsets." + id));
      }
    }

    // Validate timelines before mutating any session.
    int framesRequested = 0;
    for (RegionEntry e : targets) {
      String tl = perRegionTimeline.containsKey(e.id) ? perRegionTimeline.get(e.id) : sharedTimeline;
      int len;
      if (tl != null) {
        int parsedLen = TimelineParser.parse(tl).size();
        len = repeat > 1
            ? parsedLen * repeat
            : (framesArg > 0 ? Math.max(framesArg, parsedLen) : parsedLen);
      } else {
        len = framesArg * repeat;
      }
      framesRequested = Math.max(framesRequested, len);
    }

    final String effSharedTimeline = sharedTimeline;
    final int effFramesArg = framesArg;
    final int effRepeat = repeat;
    final String effUntil = until;
    final int effFramesRequested = framesRequested;
    final boolean hasPerRegion = !perRegionTimeline.isEmpty();

    return withLocks(targets, () -> {
      for (RegionEntry e : targets) {
        e.session.clearCancel();
      }
      Map<String, Integer> targetAlignFrames = new LinkedHashMap<>();
      if (syncOffsets) {
        int targetBase = Integer.MIN_VALUE;
        for (RegionEntry e : targets) {
          int base = e.session.snes().frames - offsets.getOrDefault(e.id, 0);
          if (base > targetBase) targetBase = base;
        }
        for (RegionEntry e : targets) {
          targetAlignFrames.put(e.id, targetBase + offsets.getOrDefault(e.id, 0));
        }
      }

      Map<String, Object> results = new LinkedHashMap<>();
      Map<String, String> screenHashes = new LinkedHashMap<>();
      Map<String, Integer> endFrames = new LinkedHashMap<>();
      Map<String, Map<String, Object>> memberSymbols = new LinkedHashMap<>();

      for (RegionEntry e : targets) {
        AgentSession s = e.session;
        int startFrame = s.snes().frames;
        int align = 0;
        if (syncOffsets) {
          int desired = targetAlignFrames.get(e.id);
          int gap = Math.max(0, desired - s.snes().frames);
          if (gap > 0) {
            s.step(gap, null, "none", false, 0, null, 1, null);
            align += gap;
            // The initial runFrame() after reset stops entering VBlank of frame 0 without
            // incrementing snes.frames; run one catch-up pass if still behind desired.
            int rem = desired - s.snes().frames;
            if (rem > 0 && !s.isCancelRequested()) {
              s.step(rem, null, "none", false, 0, null, 1, null);
              align += rem;
            }
          }
        }
        String memberTl = perRegionTimeline.containsKey(e.id)
            ? perRegionTimeline.get(e.id)
            : effSharedTimeline;
        Map<String, Object> stepRes;
        if (memberTl != null || effFramesArg > 0) {
          stepRes = s.step(effFramesArg, memberTl, "compact", false, 0, effUntil, effRepeat, null);
        } else {
          s.ensureFrameRendered();
          stepRes = s.observe("compact");
        }
        s.ensureFrameRendered();
        e.refreshFromSession(true);
        RegionSnapshot snap = e.snapshot();

        int endFrame = snap.frame();
        int framesRun = endFrame - startFrame;
        screenHashes.put(e.id, snap.screenHash());
        endFrames.put(e.id, endFrame);

        @SuppressWarnings("unchecked")
        Map<String, Object> syms = stepRes.get("symbols") instanceof Map<?, ?> sm
            ? (Map<String, Object>) sm
            : Map.of();
        memberSymbols.put(e.id, syms);

        Map<String, Object> entryRes = new LinkedHashMap<>();
        entryRes.put("frame", endFrame);
        entryRes.put("frames_run", framesRun);
        if (syncOffsets) {
          entryRes.put("align_frames_run", align);
        }
        entryRes.put("pc", snap.pc());
        entryRes.put("state_hash", snap.stateHash());
        entryRes.put("screen_hash", snap.screenHash());
        entryRes.put("symbols", syms);
        Object perfObj = stepRes.get("perf");
        entryRes.put("perf", perfObj instanceof Map<?, ?> ? perfObj : Map.of());
        if (stepRes.containsKey("until_matched")) {
          entryRes.put("until_matched", stepRes.get("until_matched"));
        }
        if (Boolean.TRUE.equals(stepRes.get("cancelled"))) {
          entryRes.put("cancelled", true);
        }
        results.put(e.id, entryRes);

        if (onRegionMutated != null) {
          onRegionMutated.accept(e.id);
        }
      }

      boolean screenIdentical = true;
      List<Map<String, Object>> divergences = new ArrayList<>();
      int symDivCount = 0;
      if (targets.size() >= 2) {
        RegionEntry ref = targets.get(0);
        String refHash = screenHashes.get(ref.id);
        int refFrame = endFrames.get(ref.id);
        int refOffset = offsets.getOrDefault(ref.id, 0);
        int[] refPixels = ref.session.snes().ppu.argbFrameBuffer;
        Map<String, Object> refSyms = memberSymbols.get(ref.id);

        for (int i = 1; i < targets.size(); i++) {
          RegionEntry cur = targets.get(i);
          String curHash = screenHashes.get(cur.id);
          if (!Objects.equals(refHash, curHash)) {
            screenIdentical = false;
            ScreenDiff sd = computeScreenDiff(refPixels, cur.session.snes().ppu.argbFrameBuffer);
            Map<String, Object> div = new LinkedHashMap<>();
            div.put("kind", "screen");
            div.put("region_a", ref.id);
            div.put("region_b", cur.id);
            div.put("screen_hash_a", refHash);
            div.put("screen_hash_b", curHash);
            div.put("mismatch_pixels", sd.mismatchPixels);
            div.put("total_pixels", sd.totalPixels);
            div.put("mismatch_pct", sd.mismatchPct);
            div.put("bbox", sd.bbox());
            divergences.add(div);
          }
          int curFrame = endFrames.get(cur.id);
          int curOffset = offsets.getOrDefault(cur.id, 0);
          if (!hasPerRegion && (curFrame - curOffset) != (refFrame - refOffset)) {
            Map<String, Object> div = new LinkedHashMap<>();
            div.put("kind", "frame");
            div.put("region_a", ref.id);
            div.put("region_b", cur.id);
            div.put("frame_a", refFrame);
            div.put("frame_b", curFrame);
            div.put("expected_delta", curOffset - refOffset);
            divergences.add(div);
          }
          Map<String, Object> curSyms = memberSymbols.get(cur.id);
          for (Map.Entry<String, Object> se : refSyms.entrySet()) {
            if (symDivCount >= MAX_STEP_SYMBOL_DIVERGENCES) break;
            if (!curSyms.containsKey(se.getKey())) continue;
            Object va = se.getValue();
            Object vb = curSyms.get(se.getKey());
            if (!Objects.equals(va, vb)) {
              Map<String, Object> div = new LinkedHashMap<>();
              div.put("kind", "symbol");
              div.put("symbol", se.getKey());
              div.put("region_a", ref.id);
              div.put("region_b", cur.id);
              div.put("value_a", va);
              div.put("value_b", vb);
              divergences.add(div);
              symDivCount++;
            }
          }
        }
      }

      List<String> memberIdList = new ArrayList<>(targetIds);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("members", memberIdList);
      out.put("frames_requested", effFramesRequested);
      out.put("results", results);
      out.put("screen_identical", screenIdentical);
      out.put("divergences", divergences);
      return out;
    });
  }

  private static String requireValidSlotName(Map<String, Object> args, boolean allowTmpWildcard) {
    Object raw = args.get("slot");
    if (raw == null || String.valueOf(raw).isBlank()) {
      throw new IllegalArgumentException("'slot' is required");
    }
    String slot = String.valueOf(raw).trim();
    if (allowTmpWildcard && "tmp:*".equals(slot)) {
      return slot;
    }
    for (int i = 0; i < slot.length(); i++) {
      char c = slot.charAt(i);
      if (c < 0x20 || c == 0x7F) {
        throw new IllegalArgumentException("Invalid slot name: control characters not allowed");
      }
    }
    if (slot.contains("..") || slot.contains("/") || slot.contains("\\")) {
      throw new IllegalArgumentException("Invalid slot name: path separators or traversal not allowed");
    }
    if ("tmp:".equals(slot)) {
      throw new IllegalArgumentException("Invalid ephemeral slot name: 'tmp:' requires a suffix");
    }
    return slot;
  }

  private Map<String, Object> opSavePair(Map<String, Object> args) throws IOException {
    List<RegionEntry> targets = resolveTargetMembers(args, false, true);
    String slot = requireValidSlotName(args, false);
    Map<String, Object> saveArgs = new LinkedHashMap<>();
    saveArgs.put("op", "save");
    saveArgs.put("slot", slot);
    if (args.get("title") != null) saveArgs.put("title", args.get("title"));
    if (args.get("description") != null) saveArgs.put("description", args.get("description"));
    if (args.get("tags") != null) saveArgs.put("tags", args.get("tags"));
    if (args.get("parent_slot") != null) saveArgs.put("parent_slot", args.get("parent_slot"));

    return withLocks(targets, () -> {
      Map<String, Object> saved = new LinkedHashMap<>();
      List<String> memberIds = new ArrayList<>(targets.size());
      for (RegionEntry e : targets) {
        memberIds.add(e.id);
        Map<String, Object> r = e.session.stateOp(saveArgs);
        e.refreshFromSession(false);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("frame", r.get("frame"));
        item.put("state_hash", r.get("state_hash"));
        item.put("tainted", e.session.isTainted());
        if (Boolean.TRUE.equals(r.get("ephemeral"))) {
          item.put("ephemeral", true);
        }
        saved.put(e.id, item);
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("slot", slot);
      out.put("members", memberIds);
      out.put("saved", saved);
      return out;
    });
  }

  private Map<String, Object> opLoadPair(
      Map<String, Object> args, Consumer<String> onRegionMutated) throws IOException {
    List<RegionEntry> targets = resolveTargetMembers(args, false, true);
    String slot = requireValidSlotName(args, false);
    boolean allowRomMismatch = Boolean.TRUE.equals(args.get("allow_rom_mismatch"));

    return withLocks(targets, () -> {
      // Pre-validate every member owns the slot BEFORE mutating any session.
      List<String> missing = new ArrayList<>();
      for (RegionEntry e : targets) {
        if (!e.session.hasSlot(slot)) {
          missing.add(e.id);
        }
      }
      if (!missing.isEmpty()) {
        throw new IllegalArgumentException(
            "Paired slot '" + slot + "' not found on region(s): " + missing
                + "; no regions were modified");
      }

      // Capture transactional rollback snapshots in case a later member's load fails.
      int n = targets.size();
      byte[][] backups = new byte[n][];
      boolean[] prevTainted = new boolean[n];
      String[] prevActive = new String[n];
      for (int i = 0; i < n; i++) {
        AgentSession s = targets.get(i).session;
        backups[i] = SaveState.save(s.snes());
        prevTainted[i] = s.isTainted();
        prevActive[i] = s.activeSlotName();
      }

      Map<String, Object> loadArgs = new LinkedHashMap<>();
      loadArgs.put("op", "load");
      loadArgs.put("slot", slot);
      if (allowRomMismatch) {
        loadArgs.put("allow_rom_mismatch", true);
      }

      int loadedCount = 0;
      Map<String, Object> loaded = new LinkedHashMap<>();
      List<String> memberIds = new ArrayList<>(n);
      try {
        for (int i = 0; i < n; i++) {
          RegionEntry e = targets.get(i);
          memberIds.add(e.id);
          e.session.stateOp(loadArgs);
          loadedCount = i + 1;
          e.session.ensureFrameRendered();
          e.refreshFromSession(true);
          RegionSnapshot snap = e.snapshot();
          Map<String, Object> item = new LinkedHashMap<>();
          item.put("frame", snap.frame());
          item.put("pc", snap.pc());
          item.put("state_hash", snap.stateHash());
          item.put("screen_hash", snap.screenHash());
          item.put("tainted", snap.tainted());
          loaded.put(e.id, item);
        }
      } catch (RuntimeException ex) {
        for (int i = 0; i < loadedCount; i++) {
          RegionEntry e = targets.get(i);
          e.session.restoreRawState(backups[i], prevTainted[i], prevActive[i]);
          e.refreshFromSession(true);
        }
        throw ex;
      }

      if (onRegionMutated != null) {
        for (RegionEntry e : targets) {
          onRegionMutated.accept(e.id);
        }
      }

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("slot", slot);
      out.put("members", memberIds);
      out.put("loaded", loaded);
      return out;
    });
  }

  private Map<String, Object> opListPairs(Map<String, Object> args) throws IOException {
    List<RegionEntry> targets = resolveTargetMembers(args, true, false);
    return withLocks(targets, () -> {
      List<String> memberIds = new ArrayList<>(targets.size());
      Map<String, Map<String, Map<String, Object>>> byRegion = new LinkedHashMap<>();
      TreeSet<String> allSlots = new TreeSet<>();
      for (RegionEntry e : targets) {
        memberIds.add(e.id);
        Map<String, Map<String, Object>> slotMap = new LinkedHashMap<>();
        for (Map<String, Object> sm : e.session.listSavedSlots()) {
          String name = String.valueOf(sm.get("slot"));
          slotMap.put(name, sm);
          allSlots.add(name);
        }
        byRegion.put(e.id, slotMap);
      }

      List<Map<String, Object>> pairs = new ArrayList<>();
      List<Map<String, Object>> partialPairs = new ArrayList<>();
      for (String slotName : allSlots) {
        Map<String, Object> perRegion = new LinkedHashMap<>();
        List<String> present = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String id : memberIds) {
          Map<String, Object> sm = byRegion.get(id).get(slotName);
          if (sm != null) {
            present.add(id);
            Map<String, Object> brief = new LinkedHashMap<>();
            brief.put("frame", sm.get("frame"));
            brief.put("tainted", sm.get("tainted"));
            if (sm.get("title") != null) brief.put("title", sm.get("title"));
            if (Boolean.TRUE.equals(sm.get("ephemeral"))) brief.put("ephemeral", true);
            perRegion.put(id, brief);
          } else {
            missing.add(id);
          }
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("slot", slotName);
        row.put("complete", missing.isEmpty());
        row.put("regions", perRegion);
        if (missing.isEmpty()) {
          pairs.add(row);
        } else {
          row.put("present_in", present);
          row.put("missing_in", missing);
          partialPairs.add(row);
        }
      }

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("members", memberIds);
      out.put("count", pairs.size());
      out.put("pairs", pairs);
      out.put("partial_pairs", partialPairs);
      return out;
    });
  }

  private Map<String, Object> opDeletePair(Map<String, Object> args) throws IOException {
    List<RegionEntry> targets = resolveTargetMembers(args, false, true);
    String slot = requireValidSlotName(args, true);
    return withLocks(targets, () -> {
      List<String> memberIds = new ArrayList<>(targets.size());
      Map<String, Object> deleted = new LinkedHashMap<>();
      int deletedCount = 0;
      for (RegionEntry e : targets) {
        memberIds.add(e.id);
        if ("tmp:*".equals(slot)) {
          Map<String, Object> r = e.session.stateOp(Map.of("op", "delete", "slot", "tmp:*"));
          int n = r.get("deleted") instanceof Number num ? num.intValue() : 0;
          deleted.put(e.id, n);
          deletedCount += n;
        } else {
          boolean removed = e.session.deleteSlot(slot, true);
          deleted.put(e.id, removed);
          if (removed) deletedCount++;
        }
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("slot", slot);
      out.put("members", memberIds);
      out.put("deleted", deleted);
      out.put("deleted_count", deletedCount);
      return out;
    });
  }

  private Map<String, Object> opDiff(Map<String, Object> args) throws IOException {
    String mode = args.get("mode") != null
        ? String.valueOf(args.get("mode")).trim().toLowerCase(Locale.ROOT)
        : "screen";
    if (mode.isEmpty()) mode = "screen";

    return switch (mode) {
      case "screen" -> diffScreen(args);
      case "wram" -> diffBytes(args, false);
      case "rom" -> diffBytes(args, true);
      case "symbols" -> diffSymbols(args);
      default -> throw new IllegalArgumentException(
          "Unknown diff mode: '" + mode + "'. Expected 'screen', 'wram', 'rom', or 'symbols'");
    };
  }

  private RegionEntry[] resolveDiffPair(Map<String, Object> args) {
    Object rawA = args.get("region_a");
    Object rawB = args.get("region_b");
    if (rawA == null && rawB == null) {
      LockstepConfig cfg = this.lockstepConfig;
      if (cfg.members().size() >= 2) {
        return new RegionEntry[] {
          require(cfg.members().get(0)),
          require(cfg.members().get(1))
        };
      }
      throw new IllegalArgumentException(
          "diff requires 'region_a' and 'region_b' (or >= 2 configured lockstep members)");
    }
    if (rawA == null || rawB == null) {
      throw new IllegalArgumentException("diff requires both 'region_a' and 'region_b'");
    }
    return new RegionEntry[] {
      require(String.valueOf(rawA)),
      require(String.valueOf(rawB))
    };
  }

  private record ScreenDiff(
      int mismatchPixels, int totalPixels, double mismatchPct, int minX, int minY, int maxX, int maxY) {
    List<Integer> bbox() {
      return mismatchPixels == 0 ? null : List.of(minX, minY, maxX, maxY);
    }
  }

  private static ScreenDiff computeScreenDiff(int[] pxA, int[] pxB) {
    int mismatch = 0;
    int minX = FRAME_WIDTH;
    int minY = FRAME_HEIGHT;
    int maxX = -1;
    int maxY = -1;
    for (int y = 0; y < FRAME_HEIGHT; y++) {
      int row = y * FRAME_WIDTH;
      for (int x = 0; x < FRAME_WIDTH; x++) {
        int i = row + x;
        int a = (pxA != null && i < pxA.length) ? (pxA[i] & 0x00FFFFFF) : 0;
        int b = (pxB != null && i < pxB.length) ? (pxB[i] & 0x00FFFFFF) : 0;
        if (a != b) {
          mismatch++;
          if (x < minX) minX = x;
          if (x > maxX) maxX = x;
          if (y < minY) minY = y;
          if (y > maxY) maxY = y;
        }
      }
    }
    double pct = (mismatch * 100.0) / FRAME_PIXELS;
    return new ScreenDiff(mismatch, FRAME_PIXELS, pct, minX, minY, maxX, maxY);
  }

  private Map<String, Object> diffScreen(Map<String, Object> args) throws IOException {
    RegionEntry[] pair = resolveDiffPair(args);
    RegionEntry a = pair[0];
    RegionEntry b = pair[1];
    return withLocks(List.of(a, b), () -> {
      a.session.ensureFrameRendered();
      b.session.ensureFrameRendered();
      int[] pxA = a.session.snes().ppu.argbFrameBuffer;
      int[] pxB = b.session.snes().ppu.argbFrameBuffer;
      ScreenDiff sd = computeScreenDiff(pxA, pxB);
      String hashA = computeScreenHashHex(pxA);
      String hashB = computeScreenHashHex(pxB);
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("mode", "screen");
      out.put("region_a", a.id);
      out.put("region_b", b.id);
      out.put("identical", sd.mismatchPixels == 0);
      out.put("mismatch_pixels", sd.mismatchPixels);
      out.put("total_pixels", sd.totalPixels);
      out.put("mismatch_pct", sd.mismatchPct);
      out.put("bbox", sd.bbox());
      out.put("screen_hash_a", hashA);
      out.put("screen_hash_b", hashB);
      out.put("frame_a", a.session.snes().frames);
      out.put("frame_b", b.session.snes().frames);
      return out;
    });
  }

  private Map<String, Object> diffBytes(Map<String, Object> args, boolean isRom) throws IOException {
    RegionEntry[] pair = resolveDiffPair(args);
    RegionEntry a = pair[0];
    RegionEntry b = pair[1];
    int maxDiffs = args.containsKey("max_diffs") && args.get("max_diffs") != null
        ? parseStrictInt(args.get("max_diffs"), "max_diffs")
        : DEFAULT_MAX_DIFFS;
    if (maxDiffs < 0 || maxDiffs > MAX_DIFF_ENTRIES) {
      throw new IllegalArgumentException(
          "'max_diffs' must be in [0.." + MAX_DIFF_ENTRIES + "] (got " + maxDiffs + ")");
    }
    final int effMaxDiffs = maxDiffs;

    return withLocks(List.of(a, b), () -> {
      byte[] bufA = isRom ? a.session.snes().cart.physicalRom() : a.session.snes().ram;
      byte[] bufB = isRom ? b.session.snes().cart.physicalRom() : b.session.snes().ram;
      String space = isRom ? "rom" : "wram";

      int offA = args.get("offset_a") == null
          ? 0
          : (isRom ? parseRomOffset(a.session, args.get("offset_a"))
              : SnesAddress.parseWramOffset(args.get("offset_a")));
      int offB;
      if (args.get("offset_b") == null) {
        offB = offA;
      } else {
        offB = isRom ? parseRomOffset(b.session, args.get("offset_b"))
            : SnesAddress.parseWramOffset(args.get("offset_b"));
      }
      if (offA < 0 || offA >= bufA.length) {
        throw new IllegalArgumentException(
            "offset_a out of " + space + " bounds [0.." + (bufA.length - 1) + "]: " + offA);
      }
      if (offB < 0 || offB >= bufB.length) {
        throw new IllegalArgumentException(
            "offset_b out of " + space + " bounds [0.." + (bufB.length - 1) + "]: " + offB);
      }

      int availA = bufA.length - offA;
      int availB = bufB.length - offB;
      int maxAvail = Math.min(availA, availB);
      int length;
      if (args.get("length") == null) {
        length = Math.min(MAX_DIFF_BYTES, maxAvail);
      } else {
        length = parseStrictInt(args.get("length"), "length");
      }
      if (length <= 0 || length > MAX_DIFF_BYTES) {
        throw new IllegalArgumentException(
            "'length' must be in [1.." + MAX_DIFF_BYTES + "] (got " + length + ")");
      }
      if (length > availA || length > availB) {
        throw new IllegalArgumentException(
            space + " range exceeds buffer length (region_a avail=" + availA
                + ", region_b avail=" + availB + ", requested length=" + length + ")");
      }

      int diffCount = 0;
      List<Map<String, Object>> diffs = new ArrayList<>();
      for (int i = 0; i < length; i++) {
        int va = bufA[offA + i] & 0xFF;
        int vb = bufB[offB + i] & 0xFF;
        if (va != vb) {
          diffCount++;
          if (diffs.size() < effMaxDiffs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("offset_a", offA + i);
            row.put("offset_b", offB + i);
            row.put("a", va);
            row.put("b", vb);
            diffs.add(row);
          }
        }
      }
      boolean truncated = diffCount > diffs.size();

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("mode", space);
      out.put("region_a", a.id);
      out.put("region_b", b.id);
      out.put("offset_a", offA);
      out.put("offset_b", offB);
      out.put("length", length);
      out.put("diff_count", diffCount);
      out.put("truncated", truncated);
      out.put("diffs", diffs);
      return out;
    });
  }

  private Map<String, Object> diffSymbols(Map<String, Object> args) throws IOException {
    List<RegionEntry> members;
    if (args.containsKey("members") && args.get("members") != null) {
      members = resolveTargetMembers(args, false, true);
    } else if (args.get("region_a") != null || args.get("region_b") != null) {
      RegionEntry[] pair = resolveDiffPair(args);
      members = List.of(pair[0], pair[1]);
    } else {
      members = resolveTargetMembers(args, true, false);
    }

    boolean hasExplicitMap = args.containsKey("symbol_map") && args.get("symbol_map") != null;
    if (!hasExplicitMap && members.size() < 2) {
      throw new IllegalArgumentException(
          "diff mode='symbols' requires at least 2 regions (or explicit 'symbol_map')");
    }

    record SymSpec(String name, String type, Map<String, Object> addresses) {}
    List<SymSpec> explicitSpecs = new ArrayList<>();
    LinkedHashMap<String, RegionEntry> toLock = new LinkedHashMap<>();
    for (RegionEntry e : members) {
      toLock.putIfAbsent(e.id, e);
    }

    if (hasExplicitMap) {
      if (!(args.get("symbol_map") instanceof List<?> rawList)) {
        throw new IllegalArgumentException("'symbol_map' must be a JSON array");
      }
      for (Object item : rawList) {
        if (!(item instanceof Map<?, ?> m)) {
          throw new IllegalArgumentException("Each 'symbol_map' entry must be a JSON object");
        }
        String name = m.get("name") == null ? "" : String.valueOf(m.get("name")).trim();
        if (name.isEmpty()) {
          throw new IllegalArgumentException("Each 'symbol_map' entry requires a non-empty 'name'");
        }
        String type = m.get("type") == null
            ? "u8"
            : String.valueOf(m.get("type")).trim().toLowerCase(Locale.ROOT);
        validateSymbolType(type);
        if (!(m.get("addresses") instanceof Map<?, ?> rawAddrs) || rawAddrs.isEmpty()) {
          throw new IllegalArgumentException(
              "symbol_map entry '" + name + "' requires a non-empty 'addresses' map");
        }
        Map<String, Object> addrs = new LinkedHashMap<>();
        for (Map.Entry<?, ?> ae : rawAddrs.entrySet()) {
          RegionEntry re = require(ae.getKey() == null ? null : String.valueOf(ae.getKey()));
          addrs.put(re.id, ae.getValue());
          toLock.putIfAbsent(re.id, re);
        }
        explicitSpecs.add(new SymSpec(name, type, addrs));
      }
    }

    List<RegionEntry> effMembers = members.size() >= 2 ? members : new ArrayList<>(toLock.values());
    List<String> memberIds = new ArrayList<>(effMembers.size());
    for (RegionEntry e : effMembers) memberIds.add(e.id);

    return withLocks(toLock.values(), () -> {
      List<Map<String, Object>> diffs = new ArrayList<>();
      int matchedCount = 0;
      int diffCount = 0;

      if (hasExplicitMap) {
        for (SymSpec spec : explicitSpecs) {
          Map<String, Object> values = new LinkedHashMap<>();
          Map<String, Object> addrOut = new LinkedHashMap<>();
          Long firstVal = null;
          boolean differs = false;
          for (Map.Entry<String, Object> ae : spec.addresses().entrySet()) {
            String rid = ae.getKey();
            RegionEntry re = toLock.get(rid);
            Number val = readTypedAddress(re.session.snes(), ae.getValue(), spec.type());
            values.put(rid, val);
            addrOut.put(rid, ae.getValue() == null ? null : String.valueOf(ae.getValue()));
            long lv = val.longValue();
            if (firstVal == null) {
              firstVal = lv;
            } else if (firstVal.longValue() != lv) {
              differs = true;
            }
          }
          if (differs) {
            diffCount++;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", spec.name());
            row.put("type", spec.type());
            row.put("addresses", addrOut);
            row.put("values", values);
            diffs.add(row);
          } else {
            matchedCount++;
          }
        }
      } else {
        // Match KB scalar symbols present across all target members by name.
        Map<String, Map<String, KnowledgeBase.SymbolEntry>> kbByRegion = new LinkedHashMap<>();
        TreeSet<String> commonNames = null;
        for (RegionEntry re : effMembers) {
          Map<String, KnowledgeBase.SymbolEntry> byName = new LinkedHashMap<>();
          KnowledgeBase kb = re.session.kb();
          if (kb != null) {
            for (KnowledgeBase.SymbolEntry sym : kb.symbols().values()) {
              if (sym.name == null || sym.name.isBlank()) continue;
              if ("refuted".equalsIgnoreCase(sym.status) || sym.isStructTable()) continue;
              if (sym.wramOffset() < 0 || sym.byteSize() > 4) continue;
              byName.put(sym.name, sym);
            }
          }
          kbByRegion.put(re.id, byName);
          if (commonNames == null) {
            commonNames = new TreeSet<>(byName.keySet());
          } else {
            commonNames.retainAll(byName.keySet());
          }
        }
        if (commonNames != null) {
          for (String name : commonNames) {
            Map<String, Object> values = new LinkedHashMap<>();
            Map<String, Object> addrOut = new LinkedHashMap<>();
            Long firstVal = null;
            boolean differs = false;
            String firstType = "u8";
            for (RegionEntry re : effMembers) {
              KnowledgeBase.SymbolEntry sym = kbByRegion.get(re.id).get(name);
              String t = normalizeKbSymbolType(sym.type, sym.byteSize());
              if (firstVal == null) firstType = t;
              Number val = readTypedAddress(re.session.snes(), sym.address, t);
              values.put(re.id, val);
              addrOut.put(re.id, sym.address);
              long lv = val.longValue();
              if (firstVal == null) {
                firstVal = lv;
              } else if (firstVal.longValue() != lv) {
                differs = true;
              }
            }
            if (differs) {
              diffCount++;
              Map<String, Object> row = new LinkedHashMap<>();
              row.put("name", name);
              row.put("type", firstType);
              row.put("addresses", addrOut);
              row.put("values", values);
              diffs.add(row);
            } else {
              matchedCount++;
            }
          }
        }
      }

      Map<String, Object> out = new LinkedHashMap<>();
      out.put("ok", true);
      out.put("mode", "symbols");
      out.put("members", memberIds);
      if (memberIds.size() == 2) {
        out.put("region_a", memberIds.get(0));
        out.put("region_b", memberIds.get(1));
      }
      out.put("diffs", diffs);
      out.put("matched_count", matchedCount);
      out.put("diff_count", diffCount);
      return out;
    });
  }

  private static void validateSymbolType(String type) {
    switch (type) {
      case "u8", "i8", "u16", "i16", "u32", "i32" -> {
        // valid
      }
      default -> throw new IllegalArgumentException(
          "Unsupported symbol type: '" + type + "'. Expected u8, i8, u16, i16, u32, or i32");
    }
  }

  private static String normalizeKbSymbolType(String raw, int byteSize) {
    if (raw != null) {
      String low = raw.trim().toLowerCase(Locale.ROOT);
      if (low.equals("u8") || low.equals("i8") || low.equals("u16")
          || low.equals("i16") || low.equals("u32") || low.equals("i32")) {
        return low;
      }
    }
    return switch (byteSize) {
      case 2 -> "u16";
      case 4 -> "u32";
      default -> "u8";
    };
  }

  private static Number readTypedAddress(Snes snes, Object rawAddr, String type) {
    int width = switch (type) {
      case "u8", "i8" -> 1;
      case "u16", "i16" -> 2;
      case "u32", "i32" -> 4;
      default -> 1;
    };
    boolean useWram = false;
    int wramOff = 0;
    int bus24 = 0;
    if (rawAddr instanceof Number) {
      wramOff = SnesAddress.parseWramOffset(rawAddr);
      useWram = true;
    } else {
      String s = rawAddr == null ? "" : String.valueOf(rawAddr).trim();
      String low = s.toLowerCase(Locale.ROOT);
      if (low.startsWith("wram:")) {
        wramOff = SnesAddress.parseWramOffset(s);
        useWram = true;
      } else if (low.startsWith("rom:")) {
        bus24 = SnesAddress.parseCpu24(s, 0);
      } else {
        try {
          wramOff = SnesAddress.parseWramOffset(s);
          useWram = true;
        } catch (IllegalArgumentException e) {
          bus24 = SnesAddress.parseCpu24(s, 0);
        }
      }
    }
    long raw = 0L;
    for (int i = 0; i < width; i++) {
      int b = useWram
          ? (snes.ram[(wramOff + i) & 0x1FFFF] & 0xFF)
          : (snes.peek((bus24 + i) & 0xFFFFFF) & 0xFF);
      raw |= ((long) b) << (i * 8);
    }
    return switch (type) {
      case "i8" -> Integer.valueOf((byte) raw);
      case "u8" -> Integer.valueOf((int) (raw & 0xFFL));
      case "i16" -> Integer.valueOf((short) raw);
      case "u16" -> Integer.valueOf((int) (raw & 0xFFFFL));
      case "i32" -> Integer.valueOf((int) raw);
      case "u32" -> Long.valueOf(raw & 0xFFFFFFFFL);
      default -> Integer.valueOf((int) (raw & 0xFFL));
    };
  }

  private static int parseRomOffset(AgentSession session, Object raw) {
    if (raw == null) return 0;
    if (raw instanceof Number n) {
      double d = n.doubleValue();
      if (d != Math.rint(d) || d < 0 || d > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("Invalid ROM offset: " + raw);
      }
      return n.intValue();
    }
    String s = String.valueOf(raw).trim();
    if (s.isEmpty()) return 0;
    String low = s.toLowerCase(Locale.ROOT);
    if (low.startsWith("rom:") || s.contains(":")) {
      int cpu24 = SnesAddress.parseCpu24(s, 0);
      int off = session.snes().cart.toRomOffset((cpu24 >>> 16) & 0xFF, cpu24 & 0xFFFF);
      if (off < 0) {
        throw new IllegalArgumentException("SNES address does not map to ROM: '" + raw + "'");
      }
      return session.snes().cart.foldToPhysicalOffset(off);
    }
    try {
      if (low.startsWith("0x")) return Integer.parseUnsignedInt(s.substring(2), 16);
      if (s.startsWith("$")) return Integer.parseUnsignedInt(s.substring(1), 16);
      return Integer.parseInt(s);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid ROM offset: '" + raw + "'");
    }
  }

  private static int parseStrictInt(Object val, String field) {
    if (val instanceof Number n) {
      if (val instanceof Byte || val instanceof Short || val instanceof Integer) {
        return n.intValue();
      }
      if (val instanceof Long l) {
        if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
          throw new IllegalArgumentException("Integer out of range for '" + field + "': " + val);
        }
        return l.intValue();
      }
      double d = n.doubleValue();
      if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
        return (int) d;
      }
    }
    if (val instanceof String s) {
      String trimmed = s.trim();
      try {
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("0x")) {
          return Integer.parseUnsignedInt(trimmed.substring(2), 16);
        }
        if (trimmed.startsWith("$")) {
          return Integer.parseUnsignedInt(trimmed.substring(1), 16);
        }
        return Integer.parseInt(trimmed);
      } catch (NumberFormatException ignored) {
        // fall through
      }
    }
    throw new IllegalArgumentException("Expected integer for '" + field + "', got: " + val);
  }
}
