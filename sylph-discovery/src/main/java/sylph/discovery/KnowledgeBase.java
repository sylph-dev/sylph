package sylph.discovery;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent, human-readable and LLM-writable Game Knowledge Base (`sylph.kb`).
 * Stores TOML symbol/routine/table files and JSONL experiment/change logs under `kb/<slug>/`.
 */
public final class KnowledgeBase {

  public static final class SymbolEntry {
    public String address;      // e.g. "wram:000010"
    public String name;         // e.g. "hero.x"
    public String type;         // e.g. "u16", "u8", "u8[544]", "struct[10x12]"
    public String role;         // e.g. "coord_x", "coord_y", "game_state", "oam_buffer", "entity_table"
    public String category;     // e.g. "Player Physics", "Player State", "Room & Progression"
    public String unit;         // e.g. "subpixels (1/64 px)", "pixels", "frames (60 Hz)", "bitmask"
    public String enumName;     // optional e.g. "GameMode"
    public String status;       // "hypothesis" | "confirmed" | "refuted"
    public double confidence;   // 0.0 .. 1.0
    public String description;
    public int count;           // optional struct array entry count (e.g. 10)
    public int stride;          // optional struct array byte stride (e.g. 12)
    public final Map<String, String> fields = new LinkedHashMap<>(); // e.g. {"active":"0:u8", "x":"2:u8", "y":"4:u8"}
    public final List<String> readBy = new ArrayList<>();
    public final List<String> writtenBy = new ArrayList<>();
    public final List<String> evidence = new ArrayList<>();

    public int wramOffset() {
      if (address != null && address.startsWith("wram:")) {
        return Integer.parseInt(address.substring(5), 16);
      }
      return -1;
    }

    public boolean isStructTable() {
      return effectiveCount() > 0 && effectiveStride() > 0 && !fields.isEmpty();
    }

    public int effectiveCount() {
      if (count > 0) return count;
      if (type != null && type.startsWith("struct[") && type.endsWith("]") && type.contains("x")) {
        String inner = type.substring(7, type.length() - 1);
        int xIdx = inner.indexOf('x');
        return Integer.parseInt(inner.substring(0, xIdx));
      }
      return 0;
    }

    public int effectiveStride() {
      if (stride > 0) return stride;
      if (type != null && type.startsWith("struct[") && type.endsWith("]") && type.contains("x")) {
        String inner = type.substring(7, type.length() - 1);
        int xIdx = inner.indexOf('x');
        return Integer.parseInt(inner.substring(xIdx + 1));
      }
      return 0;
    }

    public int byteSize() {
      if (effectiveCount() > 0 && effectiveStride() > 0) {
        return effectiveCount() * effectiveStride();
      }
      if (type == null) return 1;
      if (type.startsWith("u8[") && type.endsWith("]")) {
        return Integer.parseInt(type.substring(3, type.length() - 1));
      }
      return switch (type) {
        case "u16", "i16", "bcd16", "ptr16" -> 2;
        case "u24", "ptr24" -> 3;
        case "u32", "i32" -> 4;
        default -> 1;
      };
    }
  }

  public static final class RoutineEntry {
    public String address;      // e.g. "rom:008150"
    public String name;         // e.g. "update_hero_movement"
    public String role;         // e.g. "player_movement"
    public String category;     // e.g. "Player Physics", "Enemy AI", "Collision"
    public String signature;    // e.g. "public void updatePlayerPhysicsAndInput(int joypadMapped)"
    public String status;       // "hypothesis" | "confirmed" | "refuted"
    public double confidence;
    public String summary;
    public String humanDescription; // Detailed multi-sentence human-readable explanation
    public String javaCode;         // Idiomatic modern Java translation of the routine
    public final List<String> reads = new ArrayList<>();
    public final List<String> writes = new ArrayList<>();
    public final List<String> evidence = new ArrayList<>();
  }

  public static final class StateSlotEntry {
    public String slot;         // e.g. "room_1_1"
    public String parentSlot;   // e.g. "boot" or "room_1_1" ("" for root)
    public String title;        // e.g. "Level 1-1 Cleared with 3 Lives"
    public String description;  // Detailed notes on what happens at/from this state
    public String tags;         // e.g. "level_start,tier_1"
    public String summaryStats; // e.g. "Pos:(32,144) | Lives:3 | Coins:0/10 | Score:0"
    public int frame;
  }

  public static final class CharTableEntry {
    public String id;
    public String stringAddress;
    public String decodedText;
    public final List<String> endBytes = new ArrayList<>();
    public final Map<String, String> entries = new LinkedHashMap<>();
  }

  public static final class RomRegionEntry {
    public int startOffset;
    public int endOffset;
    public String snesSpan;
    public String kind;
    public String customLabel;
    public String compression;
    public String color;
    public String role;
    public String name;
    public String destTarget;
    public String actorPc;
    public String status;
    public String description;
  }

  public static final class ExperimentRecord {
    public String id;
    public String ts;
    public String target;
    public String kind;       // "ab_diff" | "poke_test" | "relative_search" | "trace"
    public String hypothesis;
    public String action;
    public String prediction;
    public String observed;
    public String result;     // "pass" | "fail"
  }

  private final Path rootDir;
  private String slug;
  private String title;
  private String sha256;
  private String crc32;
  private String mapper;

  private final Map<String, SymbolEntry> symbolsByAddress = new LinkedHashMap<>();
  private final Map<String, Map<Integer, String>> enums = new LinkedHashMap<>();
  private final Map<String, RoutineEntry> routinesByAddress = new LinkedHashMap<>();
  private final Map<String, CharTableEntry> tablesById = new LinkedHashMap<>();
  private final Map<Integer, RomRegionEntry> romRegionsByOffset = new LinkedHashMap<>();
  private final Map<String, StateSlotEntry> stateSlotsByName = new LinkedHashMap<>();
  private final List<ExperimentRecord> experiments = new ArrayList<>();
  private int nextExperimentNum = 1;

  public KnowledgeBase(Path rootDir, String slug, String title, String sha256, String crc32, String mapper) {
    this.rootDir = rootDir;
    this.slug = slug;
    this.title = title;
    this.sha256 = sha256;
    this.crc32 = crc32;
    this.mapper = mapper;
  }

  public Path rootDir() { return rootDir; }
  public String slug() { return slug; }
  public String title() { return title; }
  public String sha256() { return sha256; }
  public String crc32() { return crc32; }

  public Map<String, SymbolEntry> symbols() {
    return Collections.unmodifiableMap(symbolsByAddress);
  }

  public Map<String, Map<Integer, String>> enums() {
    return Collections.unmodifiableMap(enums);
  }

  public Map<String, RoutineEntry> routines() {
    return Collections.unmodifiableMap(routinesByAddress);
  }

  public Map<String, CharTableEntry> tables() {
    return Collections.unmodifiableMap(tablesById);
  }

  public Map<Integer, RomRegionEntry> romRegions() {
    return Collections.unmodifiableMap(romRegionsByOffset);
  }

  public Map<String, StateSlotEntry> stateSlots() {
    return Collections.unmodifiableMap(stateSlotsByName);
  }

  public StateSlotEntry putStateSlot(
      String slot,
      String parentSlot,
      String title,
      String description,
      String tags,
      String summaryStats,
      int frame) {
    StateSlotEntry e = stateSlotsByName.computeIfAbsent(slot, k -> {
      StateSlotEntry created = new StateSlotEntry();
      created.slot = slot;
      return created;
    });
    if (parentSlot != null) e.parentSlot = parentSlot;
    if (title != null && !title.isBlank()) e.title = title;
    if (description != null) e.description = description;
    if (tags != null) e.tags = tags;
    if (summaryStats != null && !summaryStats.isBlank()) e.summaryStats = summaryStats;
    if (frame > 0 || e.frame == 0) e.frame = frame;
    return e;
  }

  public boolean removeStateSlot(String slot) {
    if (slot == null || slot.isBlank()) return false;
    return stateSlotsByName.remove(slot.trim()) != null;
  }

  public RoutineEntry findRoutineByAddressOrName(String addrOrName) {
    if (addrOrName == null || addrOrName.isBlank()) return null;
    String norm = normalizeAddress(addrOrName);
    RoutineEntry direct = routinesByAddress.get(norm);
    if (direct != null) return direct;
    String clean = addrOrName.trim().replace("$", "").replace("0x", "").replace("rom:", "").replace(":", "");
    try {
      int pc24 = Integer.parseUnsignedInt(clean, 16) & 0xFFFFFF;
      direct = routinesByAddress.get(String.format("rom:%06x", pc24));
      if (direct != null) return direct;
    } catch (NumberFormatException ignored) {}
    for (RoutineEntry r : routinesByAddress.values()) {
      if (r.name != null && r.name.equalsIgnoreCase(addrOrName.trim())) {
        return r;
      }
    }
    return null;
  }

  public void clearAutoRomRegions() {
    romRegionsByOffset.entrySet().removeIf(e -> !"manual".equalsIgnoreCase(e.getValue().status));
  }

  /**
   * Migrates ROM regions recorded inside power-of-two mirror ("shadow"/phantom) banks, i.e. at or
   * beyond {@code physicalRomSize}. Regions entirely in the mirror are relocated onto the physical
   * bytes they duplicate (via {@code fold}) when that span is still free, otherwise dropped.
   * Regions straddling the boundary are clamped. Returns {relocated, dropped, clamped}.
   */
  public int[] migratePhantomRomRegions(int physicalRomSize, java.util.function.IntUnaryOperator fold) {
    int relocated = 0;
    int dropped = 0;
    int clamped = 0;
    if (physicalRomSize <= 0) return new int[] {0, 0, 0};
    List<RomRegionEntry> phantom = new ArrayList<>();
    for (RomRegionEntry reg : romRegionsByOffset.values()) {
      if (reg.startOffset >= physicalRomSize) {
        phantom.add(reg);
      } else if (reg.endOffset >= physicalRomSize) {
        reg.endOffset = physicalRomSize - 1;
        reg.snesSpan = null;
        clamped++;
      }
    }
    for (RomRegionEntry reg : phantom) {
      romRegionsByOffset.remove(reg.startOffset);
    }
    for (RomRegionEntry reg : phantom) {
      int fs = fold.applyAsInt(reg.startOffset);
      int fe = fold.applyAsInt(reg.endOffset);
      boolean contiguous = fs >= 0 && fe >= fs && (fe - fs) == (reg.endOffset - reg.startOffset)
          && fe < physicalRomSize;
      boolean overlaps = false;
      if (contiguous) {
        for (RomRegionEntry other : romRegionsByOffset.values()) {
          if (other.startOffset <= fe && other.endOffset >= fs) {
            overlaps = true;
            break;
          }
        }
      }
      if (contiguous && !overlaps) {
        RomRegionEntry moved = copyRomRegion(reg);
        moved.startOffset = fs;
        moved.endOffset = fe;
        moved.snesSpan = null;
        romRegionsByOffset.put(fs, moved);
        relocated++;
      } else {
        dropped++;
      }
    }
    if (relocated + dropped + clamped > 0) {
      appendChange(
          "migrate_phantom_rom_regions",
          String.format("rom:%06x..", physicalRomSize),
          String.valueOf(relocated + dropped + clamped),
          String.format("relocated=%d dropped=%d clamped=%d", relocated, dropped, clamped),
          "auto");
    }
    return new int[] {relocated, dropped, clamped};
  }

  public int clearManualRomRegions() {
    int before = romRegionsByOffset.size();
    romRegionsByOffset.entrySet().removeIf(e -> "manual".equalsIgnoreCase(e.getValue().status));
    int removed = before - romRegionsByOffset.size();
    if (removed > 0) {
      appendChange("clear_manual_rom_regions", "rom:*", String.valueOf(removed), "0", "manual");
    }
    return removed;
  }

  public List<RomRegionEntry> listManualRomRegions() {
    List<RomRegionEntry> list = new ArrayList<>();
    for (RomRegionEntry e : romRegionsByOffset.values()) {
      if ("manual".equalsIgnoreCase(e.status)) {
        list.add(e);
      }
    }
    list.sort(java.util.Comparator.comparingInt(r -> r.startOffset));
    return list;
  }

  /**
   * Removes or trims any manual ROM regions overlapping `[startOffset..endOffset]` (inclusive).
   */
  public int removeManualRomRegions(int startOffset, int endOffset) {
    if (endOffset < startOffset) return 0;
    List<RomRegionEntry> toRemove = new ArrayList<>();
    List<RomRegionEntry> toAdd = new ArrayList<>();
    for (RomRegionEntry reg : romRegionsByOffset.values()) {
      if (!"manual".equalsIgnoreCase(reg.status)) continue;
      if (reg.startOffset <= endOffset && reg.endOffset >= startOffset) {
        toRemove.add(reg);
        if (reg.startOffset < startOffset) {
          RomRegionEntry left = copyRomRegion(reg);
          left.endOffset = startOffset - 1;
          left.snesSpan = null;
          toAdd.add(left);
        }
        if (reg.endOffset > endOffset) {
          RomRegionEntry right = copyRomRegion(reg);
          right.startOffset = endOffset + 1;
          right.snesSpan = null;
          toAdd.add(right);
        }
      }
    }
    for (RomRegionEntry r : toRemove) {
      romRegionsByOffset.remove(r.startOffset);
    }
    for (RomRegionEntry r : toAdd) {
      romRegionsByOffset.put(r.startOffset, r);
    }
    if (!toRemove.isEmpty()) {
      appendChange(
          "unmap_rom_region",
          String.format("rom:%06x..%06x", startOffset, endOffset),
          toRemove.get(0).name,
          null,
          "manual");
    }
    return toRemove.size();
  }

  private static RomRegionEntry copyRomRegion(RomRegionEntry src) {
    RomRegionEntry c = new RomRegionEntry();
    c.startOffset = src.startOffset;
    c.endOffset = src.endOffset;
    c.snesSpan = src.snesSpan;
    c.kind = src.kind;
    c.customLabel = src.customLabel;
    c.compression = src.compression;
    c.color = src.color;
    c.role = src.role;
    c.name = src.name;
    c.destTarget = src.destTarget;
    c.actorPc = src.actorPc;
    c.status = src.status;
    c.description = src.description;
    return c;
  }

  public boolean overlapsManualRomRegion(int startOffset, int endOffset) {
    for (RomRegionEntry reg : romRegionsByOffset.values()) {
      if ("manual".equalsIgnoreCase(reg.status)
          && reg.startOffset <= endOffset
          && reg.endOffset >= startOffset) {
        return true;
      }
    }
    return false;
  }

  public RomRegionEntry putRomRegion(
      int startOffset,
      int endOffset,
      String snesSpan,
      String kind,
      String role,
      String name,
      String destTarget,
      String actorPc,
      String status,
      String description) {
    return putRomRegion(
        startOffset, endOffset, snesSpan, kind, null, null, null,
        role, name, destTarget, actorPc, status, description);
  }

  public RomRegionEntry putRomRegion(
      int startOffset,
      int endOffset,
      String snesSpan,
      String kind,
      String customLabel,
      String compression,
      String color,
      String role,
      String name,
      String destTarget,
      String actorPc,
      String status,
      String description) {
    if ("manual".equalsIgnoreCase(status)) {
      removeManualRomRegions(startOffset, endOffset);
    }
    RomRegionEntry entry = romRegionsByOffset.computeIfAbsent(startOffset, k -> new RomRegionEntry());
    entry.startOffset = startOffset;
    entry.endOffset = endOffset;
    if (snesSpan != null) entry.snesSpan = snesSpan;
    if (kind != null) entry.kind = kind;
    if (customLabel != null) entry.customLabel = customLabel.isBlank() ? null : customLabel;
    if (compression != null) entry.compression = compression.isBlank() ? null : compression;
    if (color != null) entry.color = color.isBlank() ? null : color;
    if (role != null) entry.role = role;
    if (name != null) entry.name = name;
    if (destTarget != null) entry.destTarget = destTarget.isBlank() ? null : destTarget;
    if (actorPc != null) entry.actorPc = actorPc.isBlank() ? null : actorPc;
    entry.status = status != null ? status : "confirmed";
    if (description != null) entry.description = description.isBlank() ? null : description;
    if ("manual".equalsIgnoreCase(entry.status)) {
      appendChange(
          "map_rom_region",
          String.format("rom:%06x..%06x", startOffset, endOffset),
          entry.kind,
          entry.customLabel != null ? entry.customLabel : entry.name,
          "manual");
    }
    return entry;
  }

  public String describeRoutine(int pc24) {
    String norm = String.format("rom:%06x", pc24 & 0xFFFFFF);
    RoutineEntry r = routinesByAddress.get(norm);
    return r != null ? r.name : null;
  }

  public List<ExperimentRecord> experiments() {
    return Collections.unmodifiableList(experiments);
  }

  public SymbolEntry findSymbolByName(String name) {
    for (SymbolEntry s : symbolsByAddress.values()) {
      if (s.name.equals(name)) {
        return s;
      }
    }
    return null;
  }

  public SymbolEntry findSymbolByAddress(String address) {
    return symbolsByAddress.get(normalizeAddress(address));
  }

  /**
   * Resolves a WRAM offset (0x00000..0x1FFFF) to a human-readable KB symbol or struct field name
   * (e.g. "player_x", "hero.x", or "coin_table[0].x"), or null if unknown.
   */
  public String describeWramOffset(int wramOffset) {
    if (wramOffset < 0) return null;
    // 1. Check scalar symbols (1..4 bytes)
    for (SymbolEntry sym : symbolsByAddress.values()) {
      int start = sym.wramOffset();
      int size = sym.byteSize();
      if (start >= 0 && size <= 4 && !sym.isStructTable() && wramOffset >= start && wramOffset < start + size) {
        return sym.name;
      }
    }
    // 2. Check structured tables (count x stride)
    for (SymbolEntry sym : symbolsByAddress.values()) {
      int start = sym.wramOffset();
      int cnt = sym.effectiveCount();
      int str = sym.effectiveStride();
      if (start >= 0 && cnt > 0 && str > 0) {
        int end = start + cnt * str;
        if (wramOffset >= start && wramOffset < end) {
          int rel = wramOffset - start;
          int idx = rel / str;
          int fieldOff = rel % str;
          for (Map.Entry<String, String> f : sym.fields.entrySet()) {
            String spec = f.getValue();
            int colon = spec.indexOf(':');
            int fOff = Integer.parseInt(colon >= 0 ? spec.substring(0, colon).trim() : spec.trim());
            String fType = colon >= 0 ? spec.substring(colon + 1).trim() : "u8";
            int fSize = ("u16".equalsIgnoreCase(fType) || "i16".equalsIgnoreCase(fType)) ? 2 : 1;
            if (fieldOff >= fOff && fieldOff < fOff + fSize) {
              return sym.name + "[" + idx + "]." + f.getKey();
            }
          }
          return sym.name + "[" + idx + "]+0x" + Integer.toHexString(fieldOff);
        }
      }
    }
    // 3. Check raw byte arrays
    for (SymbolEntry sym : symbolsByAddress.values()) {
      int start = sym.wramOffset();
      int size = sym.byteSize();
      if (start >= 0 && size > 4 && wramOffset >= start && wramOffset < start + size) {
        return sym.name + "[0x" + Integer.toHexString(wramOffset - start) + "]";
      }
    }
    return null;
  }

  public static String normalizeAddress(String address) {
    if (address == null) return "";
    String trimmed = address.trim().toLowerCase();
    if (trimmed.isEmpty() || "rom:*".equals(trimmed)) return trimmed;
    if (trimmed.startsWith("wram:")) {
      int v = sylph.core.SnesAddress.parseWramOffset(trimmed);
      return String.format("wram:%06x", v);
    }
    if (trimmed.startsWith("rom:")) {
      String rest = trimmed.substring(4).trim();
      if (rest.contains("..")) return trimmed;
      int v = sylph.core.SnesAddress.parseCpu24(trimmed, 0) & 0xFFFFFF;
      return String.format("rom:%06x", v);
    }
    String stripped = trimmed.startsWith("0x")
        ? trimmed.substring(2)
        : (trimmed.startsWith("$") ? trimmed.substring(1) : trimmed);
    if (stripped.startsWith("7e:") || stripped.startsWith("7f:")) {
      int v = sylph.core.SnesAddress.parseWramOffset(trimmed);
      return String.format("wram:%06x", v);
    }
    if (stripped.length() == 6 && (stripped.startsWith("7e") || stripped.startsWith("7f"))) {
      try {
        int bank = Integer.parseInt(stripped.substring(0, 2), 16);
        int off = Integer.parseInt(stripped.substring(2), 16);
        int v = ((bank - 0x7e) << 16) | off;
        return String.format("wram:%06x", v);
      } catch (NumberFormatException ignored) {}
    }
    if (stripped.contains(":")) {
      try {
        int cpu24 = sylph.core.SnesAddress.parseCpu24(trimmed, 0) & 0xFFFFFF;
        return String.format("rom:%06x", cpu24);
      } catch (IllegalArgumentException ignored) {}
    }
    if ((trimmed.startsWith("0x") || trimmed.startsWith("$")) && stripped.length() == 6) {
      try {
        int cpu24 = Integer.parseUnsignedInt(stripped, 16) & 0xFFFFFF;
        return String.format("rom:%06x", cpu24);
      } catch (NumberFormatException ignored) {}
    }
    return trimmed;
  }

  /**
   * Proposes or updates a symbol in `state/memory.toml` (starts as `hypothesis` unless already confirmed).
   */
  public SymbolEntry proposeSymbol(
      String address,
      String name,
      String type,
      String role,
      String description,
      double confidence) {
    String norm = normalizeAddress(address);
    SymbolEntry s = symbolsByAddress.computeIfAbsent(norm, k -> {
      SymbolEntry created = new SymbolEntry();
      created.address = norm;
      created.status = "hypothesis";
      return created;
    });
    String oldName = s.name;
    s.name = name;
    s.type = (type == null || type.isEmpty()) ? "u8" : type;
    if (role != null && !role.isEmpty()) {
      s.role = role;
    }
    if (description != null && !description.isEmpty()) {
      s.description = description;
    }
    s.confidence = confidence;
    appendChange("propose_symbol", norm, oldName, name, s.status);
    return s;
  }

  public void defineEnum(String enumName, Map<Integer, String> values) {
    enums.put(enumName, new LinkedHashMap<>(values));
  }

  public RoutineEntry proposeRoutine(
      String address,
      String name,
      String role,
      String summary,
      double confidence) {
    String norm = normalizeAddress(address);
    RoutineEntry r = routinesByAddress.computeIfAbsent(norm, k -> {
      RoutineEntry created = new RoutineEntry();
      created.address = norm;
      created.status = "hypothesis";
      return created;
    });
    r.name = name;
    r.role = role;
    r.summary = summary;
    r.confidence = confidence;
    appendChange("propose_routine", norm, null, name, r.status);
    return r;
  }

  public CharTableEntry addCharTable(
      String id,
      String stringAddress,
      String decodedText,
      List<String> endBytes,
      Map<String, String> entries) {
    CharTableEntry t = new CharTableEntry();
    t.id = id;
    t.stringAddress = normalizeAddress(stringAddress);
    t.decodedText = decodedText;
    t.endBytes.addAll(endBytes);
    t.entries.putAll(entries);
    tablesById.put(id, t);
    appendChange("add_table", t.stringAddress, null, id, "confirmed");
    return t;
  }

  /**
   * Appends a scientific experiment record (`experiments.jsonl`) and links it to the target symbol/routine.
   */
  public ExperimentRecord recordExperiment(
      String targetAddress,
      String kind,
      String hypothesis,
      String action,
      String prediction,
      String observed,
      boolean passed) {
    String norm = normalizeAddress(targetAddress);
    ExperimentRecord rec = new ExperimentRecord();
    rec.id = String.format("exp-%04d", nextExperimentNum++);
    rec.ts = Instant.now().toString();
    rec.target = norm;
    rec.kind = kind;
    rec.hypothesis = hypothesis;
    rec.action = action;
    rec.prediction = prediction;
    rec.observed = observed;
    rec.result = passed ? "pass" : "fail";
    experiments.add(rec);

    SymbolEntry sym = symbolsByAddress.get(norm);
    if (sym != null && !sym.evidence.contains(rec.id)) {
      sym.evidence.add(rec.id);
    }
    RoutineEntry rt = routinesByAddress.get(norm);
    if (rt != null && !rt.evidence.contains(rec.id)) {
      rt.evidence.add(rec.id);
    }
    return rec;
  }

  /**
   * Promotes or updates the status of a symbol or routine (`hypothesis` | `confirmed` | `refuted`).
   * Enforces invariant: `confirmed` requires at least one passing experiment in `experiments.jsonl`
   * and no overlapping confirmed WRAM ranges.
   */
  public void updateStatus(String address, String newStatus, double confidence) {
    String norm = normalizeAddress(address);
    SymbolEntry sym = symbolsByAddress.get(norm);
    if (sym != null) {
      if ("confirmed".equals(newStatus)) {
        validateHasPassingExperiment(norm, sym.evidence);
        validateNoOverlap(sym);
      }
      String prev = sym.status;
      sym.status = newStatus;
      sym.confidence = confidence;
      appendChange("status_change", norm, prev, newStatus, sym.name);
      return;
    }
    RoutineEntry rt = routinesByAddress.get(norm);
    if (rt != null) {
      if ("confirmed".equals(newStatus)) {
        validateHasPassingExperiment(norm, rt.evidence);
      }
      String prev = rt.status;
      rt.status = newStatus;
      rt.confidence = confidence;
      appendChange("status_change", norm, prev, newStatus, rt.name);
      return;
    }
    throw new IllegalArgumentException("Unknown KB address: " + norm);
  }

  public void renameSymbol(String oldName, String newName) {
    SymbolEntry sym = findSymbolByName(oldName);
    if (sym == null) {
      throw new IllegalArgumentException("Symbol not found: " + oldName);
    }
    sym.name = newName;
    appendChange("rename_symbol", sym.address, oldName, newName, sym.status);
  }

  private void validateHasPassingExperiment(String normAddress, List<String> evidenceIds) {
    for (ExperimentRecord exp : experiments) {
      if (evidenceIds.contains(exp.id) && "pass".equals(exp.result)) {
        return;
      }
      if (normAddress.equals(exp.target) && "pass".equals(exp.result)) {
        return;
      }
    }
    throw new IllegalStateException(
        "Cannot promote " + normAddress + " to 'confirmed' without a passing experiment in experiments.jsonl");
  }

  private void validateNoOverlap(SymbolEntry candidate) {
    int startA = candidate.wramOffset();
    if (startA < 0 || candidate.byteSize() > 4 || candidate.isStructTable()) return;
    int endA = startA + candidate.byteSize();
    for (SymbolEntry other : symbolsByAddress.values()) {
      if (other == candidate || !"confirmed".equals(other.status)) continue;
      if (other.byteSize() > 4 || other.isStructTable()) continue;
      int startB = other.wramOffset();
      if (startB < 0) continue;
      int endB = startB + other.byteSize();
      if (startA < endB && startB < endA) {
        throw new IllegalStateException(
            "Overlapping confirmed WRAM range between " + candidate.name + " (" + candidate.address
                + ") and " + other.name + " (" + other.address + ")");
      }
    }
  }

  private void appendChange(String op, String address, String from, String to, String note) {
    if (rootDir == null) return;
    try {
      Files.createDirectories(rootDir);
      Path changesFile = rootDir.resolve("changes.jsonl");
      String line = String.format(
          "{\"ts\":\"%s\",\"op\":\"%s\",\"address\":\"%s\",\"from\":%s,\"to\":%s,\"note\":\"%s\"}%n",
          Instant.now().toString(),
          op,
          address,
          from == null ? "null" : "\"" + escapeJson(from) + "\"",
          to == null ? "null" : "\"" + escapeJson(to) + "\"",
          escapeJson(note == null ? "" : note));
      Files.writeString(
          changesFile,
          line,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException ignored) {
    }
  }

  /**
   * Saves the complete Knowledge Base directory layout (`game.toml`, `state/memory.toml`,
   * `state/enums.toml`, `code/routines.toml`, `text/tables.toml`, `experiments.jsonl`, `notes/overview.md`).
   */
  public void save() throws IOException {
    if (rootDir == null) return;
    Files.createDirectories(rootDir.resolve("state"));
    Files.createDirectories(rootDir.resolve("code"));
    Files.createDirectories(rootDir.resolve("text"));
    Files.createDirectories(rootDir.resolve("assets"));
    Files.createDirectories(rootDir.resolve("world"));
    Files.createDirectories(rootDir.resolve("notes"));

    // 1. game.toml
    String gameToml = """
        schema_version = 1

        [rom]
        slug = "%s"
        title = "%s"
        sha256 = "%s"
        crc32 = "%s"
        mapper = "%s"
        """.formatted(slug, title, sha256, crc32, mapper);
    Files.writeString(rootDir.resolve("game.toml"), gameToml, StandardCharsets.UTF_8);

    // 2. state/memory.toml
    StringBuilder memSb = new StringBuilder("# Discovered WRAM Symbols\n\n");
    for (SymbolEntry s : symbolsByAddress.values()) {
      memSb.append("[[symbols]]\n");
      memSb.append("address = \"").append(s.address).append("\"\n");
      memSb.append("name = \"").append(s.name).append("\"\n");
      memSb.append("type = \"").append(s.type).append("\"\n");
      if (s.role != null) {
        memSb.append("role = \"").append(s.role).append("\"\n");
      }
      if (s.category != null) {
        memSb.append("category = \"").append(escapeJson(s.category)).append("\"\n");
      }
      if (s.unit != null) {
        memSb.append("unit = \"").append(escapeJson(s.unit)).append("\"\n");
      }
      if (s.enumName != null) {
        memSb.append("enum = \"").append(s.enumName).append("\"\n");
      }
      if (s.count > 0) {
        memSb.append("count = ").append(s.count).append("\n");
      }
      if (s.stride > 0) {
        memSb.append("stride = ").append(s.stride).append("\n");
      }
      if (!s.fields.isEmpty()) {
        StringBuilder fsb = new StringBuilder("{ ");
        boolean first = true;
        for (Map.Entry<String, String> f : s.fields.entrySet()) {
          if (!first) fsb.append(", ");
          first = false;
          fsb.append(f.getKey()).append(" = \"").append(escapeJson(f.getValue())).append("\"");
        }
        fsb.append(" }");
        memSb.append("fields = ").append(fsb).append("\n");
      }
      memSb.append("status = \"").append(s.status).append("\"\n");
      memSb.append(String.format("confidence = %.2f%n", s.confidence));
      if (s.description != null) {
        memSb.append("description = \"").append(escapeJson(s.description)).append("\"\n");
      }
      if (!s.writtenBy.isEmpty()) {
        memSb.append("written_by = ").append(formatStringList(s.writtenBy)).append("\n");
      }
      if (!s.evidence.isEmpty()) {
        memSb.append("evidence = ").append(formatStringList(s.evidence)).append("\n");
      }
      memSb.append("\n");
    }
    Files.writeString(rootDir.resolve("state/memory.toml"), memSb.toString(), StandardCharsets.UTF_8);

    // 3. state/enums.toml
    StringBuilder enumSb = new StringBuilder("# Discovered State Enums\n\n");
    for (Map.Entry<String, Map<Integer, String>> e : enums.entrySet()) {
      enumSb.append("[enums.").append(e.getKey()).append("]\n");
      enumSb.append("type = \"u8\"\n");
      StringBuilder vals = new StringBuilder("{ ");
      boolean first = true;
      for (Map.Entry<Integer, String> kv : e.getValue().entrySet()) {
        if (!first) vals.append(", ");
        first = false;
        vals.append(kv.getKey()).append(" = \"").append(kv.getValue()).append("\"");
      }
      vals.append(" }");
      enumSb.append("values = ").append(vals).append("\n\n");
    }
    Files.writeString(rootDir.resolve("state/enums.toml"), enumSb.toString(), StandardCharsets.UTF_8);

    // 4. code/routines.toml
    StringBuilder rtSb = new StringBuilder("# Discovered 65816 Routines\n\n");
    for (RoutineEntry r : routinesByAddress.values()) {
      rtSb.append("[[routines]]\n");
      rtSb.append("address = \"").append(r.address).append("\"\n");
      rtSb.append("name = \"").append(r.name).append("\"\n");
      if (r.role != null) {
        rtSb.append("role = \"").append(r.role).append("\"\n");
      }
      if (r.category != null) {
        rtSb.append("category = \"").append(escapeJson(r.category)).append("\"\n");
      }
      if (r.signature != null) {
        rtSb.append("signature = \"").append(escapeJson(r.signature)).append("\"\n");
      }
      rtSb.append("status = \"").append(r.status).append("\"\n");
      rtSb.append(String.format("confidence = %.2f%n", r.confidence));
      if (r.summary != null) {
        rtSb.append("summary = \"").append(escapeJson(r.summary)).append("\"\n");
      }
      if (r.humanDescription != null) {
        rtSb.append("human_description = \"").append(escapeJson(r.humanDescription)).append("\"\n");
      }
      if (r.javaCode != null) {
        rtSb.append("java_code = \"").append(escapeJson(r.javaCode)).append("\"\n");
      }
      if (!r.reads.isEmpty()) {
        rtSb.append("reads = ").append(formatStringList(r.reads)).append("\n");
      }
      if (!r.writes.isEmpty()) {
        rtSb.append("writes = ").append(formatStringList(r.writes)).append("\n");
      }
      if (!r.evidence.isEmpty()) {
        rtSb.append("evidence = ").append(formatStringList(r.evidence)).append("\n");
      }
      rtSb.append("\n");
    }
    Files.writeString(rootDir.resolve("code/routines.toml"), rtSb.toString(), StandardCharsets.UTF_8);

    // 4b. states/state_tree.toml
    if (!stateSlotsByName.isEmpty()) {
      Files.createDirectories(rootDir.resolve("states"));
      StringBuilder stSb = new StringBuilder("# Save State Tree & Metadata\n\n");
      for (StateSlotEntry st : stateSlotsByName.values()) {
        stSb.append("[[states]]\n");
        stSb.append("slot = \"").append(escapeJson(st.slot)).append("\"\n");
        if (st.parentSlot != null) {
          stSb.append("parent_slot = \"").append(escapeJson(st.parentSlot)).append("\"\n");
        }
        if (st.title != null) {
          stSb.append("title = \"").append(escapeJson(st.title)).append("\"\n");
        }
        if (st.description != null) {
          stSb.append("description = \"").append(escapeJson(st.description)).append("\"\n");
        }
        if (st.tags != null) {
          stSb.append("tags = \"").append(escapeJson(st.tags)).append("\"\n");
        }
        if (st.summaryStats != null) {
          stSb.append("summary_stats = \"").append(escapeJson(st.summaryStats)).append("\"\n");
        }
        stSb.append("frame = ").append(st.frame).append("\n\n");
      }
      Files.writeString(rootDir.resolve("states/state_tree.toml"), stSb.toString(), StandardCharsets.UTF_8);
    } else {
      Files.deleteIfExists(rootDir.resolve("states/state_tree.toml"));
    }

    // 5. text/tables.toml
    StringBuilder tblSb = new StringBuilder("# Discovered Character Encoding Tables\n\n");
    for (CharTableEntry t : tablesById.values()) {
      tblSb.append("[[tables]]\n");
      tblSb.append("id = \"").append(t.id).append("\"\n");
      tblSb.append("string_address = \"").append(t.stringAddress).append("\"\n");
      tblSb.append("decoded_text = \"").append(escapeJson(t.decodedText)).append("\"\n");
      tblSb.append("end_bytes = ").append(formatStringList(t.endBytes)).append("\n\n");
      tblSb.append("[tables.entries]\n");
      for (Map.Entry<String, String> kv : t.entries.entrySet()) {
        tblSb.append("\"").append(kv.getKey()).append("\" = \"").append(escapeJson(kv.getValue())).append("\"\n");
      }
      tblSb.append("\n");
    }
    Files.writeString(rootDir.resolve("text/tables.toml"), tblSb.toString(), StandardCharsets.UTF_8);

    // 5b. world/rom_map.toml (always write, or clear if emptied, so removed manual labels persist!)
    Path romMapOut = rootDir.resolve("world/rom_map.toml");
    if (!romRegionsByOffset.isEmpty() || Files.exists(romMapOut)) {
      StringBuilder rmSb = new StringBuilder("# Mapped ROM Regions & Roles\n\n");
      List<RomRegionEntry> sortedRegs = new ArrayList<>(romRegionsByOffset.values());
      sortedRegs.sort(java.util.Comparator.comparingInt(r -> r.startOffset));
      for (RomRegionEntry reg : sortedRegs) {
        rmSb.append("[[regions]]\n");
        rmSb.append(String.format("start_offset = \"0x%06X\"%n", reg.startOffset));
        rmSb.append(String.format("end_offset = \"0x%06X\"%n", reg.endOffset));
        if (reg.snesSpan != null) {
          rmSb.append("snes_span = \"").append(escapeJson(reg.snesSpan)).append("\"\n");
        }
        if (reg.kind != null) {
          rmSb.append("kind = \"").append(escapeJson(reg.kind)).append("\"\n");
        }
        if (reg.customLabel != null) {
          rmSb.append("custom_label = \"").append(escapeJson(reg.customLabel)).append("\"\n");
        }
        if (reg.compression != null) {
          rmSb.append("compression = \"").append(escapeJson(reg.compression)).append("\"\n");
        }
        if (reg.color != null) {
          rmSb.append("color = \"").append(escapeJson(reg.color)).append("\"\n");
        }
        if (reg.role != null) {
          rmSb.append("role = \"").append(escapeJson(reg.role)).append("\"\n");
        }
        if (reg.name != null) {
          rmSb.append("name = \"").append(escapeJson(reg.name)).append("\"\n");
        }
        if (reg.destTarget != null) {
          rmSb.append("dest_target = \"").append(escapeJson(reg.destTarget)).append("\"\n");
        }
        if (reg.actorPc != null) {
          rmSb.append("actor_pc = \"").append(escapeJson(reg.actorPc)).append("\"\n");
        }
        if (reg.status != null) {
          rmSb.append("status = \"").append(escapeJson(reg.status)).append("\"\n");
        }
        if (reg.description != null) {
          rmSb.append("description = \"").append(escapeJson(reg.description)).append("\"\n");
        }
        rmSb.append("\n");
      }
      Files.writeString(romMapOut, rmSb.toString(), StandardCharsets.UTF_8);
    }

    // 6. experiments.jsonl
    StringBuilder expSb = new StringBuilder();
    for (ExperimentRecord exp : experiments) {
      expSb.append(String.format(
          "{\"id\":\"%s\",\"ts\":\"%s\",\"target\":\"%s\",\"kind\":\"%s\","
              + "\"hypothesis\":\"%s\",\"action\":\"%s\",\"prediction\":\"%s\","
              + "\"observed\":\"%s\",\"result\":\"%s\"}%n",
          exp.id,
          exp.ts,
          exp.target,
          exp.kind,
          escapeJson(exp.hypothesis),
          escapeJson(exp.action),
          escapeJson(exp.prediction),
          escapeJson(exp.observed),
          exp.result));
    }
    Files.writeString(rootDir.resolve("experiments.jsonl"), expSb.toString(), StandardCharsets.UTF_8);

    // 7. notes/overview.md (preserve custom human/agent documentation if >12 lines exist)
    Path overviewPath = rootDir.resolve("notes/overview.md");
    boolean hasRichOverview = false;
    if (Files.exists(overviewPath)) {
      long lineCount = Files.readString(overviewPath, StandardCharsets.UTF_8).lines().count();
      if (lineCount > 12) {
        hasRichOverview = true;
      }
    }
    if (!hasRichOverview) {
      StringBuilder md = new StringBuilder("# ").append(title).append(" — Discovery Overview\n\n");
      md.append("- **Slug:** `").append(slug).append("`\n");
      md.append("- **SHA-256:** `").append(sha256).append("`\n");
      md.append("- **Confirmed Symbols:** ")
          .append(symbolsByAddress.values().stream().filter(s -> "confirmed".equals(s.status)).count())
          .append(" / ").append(symbolsByAddress.size()).append("\n");
      md.append("- **Experiments Logged:** ").append(experiments.size()).append("\n");
      Files.writeString(overviewPath, md.toString(), StandardCharsets.UTF_8);
    }
  }

  /**
   * Loads existing TOML/JSONL Knowledge Base files from `rootDir` if present on disk.
   */
  public void loadIfExists() {
    if (rootDir == null || !Files.exists(rootDir)) return;
    try {
      Path memFile = rootDir.resolve("state/memory.toml");
      if (Files.exists(memFile)) {
        String content = Files.readString(memFile, StandardCharsets.UTF_8);
        String[] blocks = content.split("\\[\\[symbols]]");
        for (int i = 1; i < blocks.length; i++) {
          String block = blocks[i];
          String addr = extractTomlStr(block, "address");
          String name = extractTomlStr(block, "name");
          if (addr == null || name == null) continue;
          String norm = normalizeAddress(addr);
          SymbolEntry s = new SymbolEntry();
          s.address = norm;
          s.name = name;
          s.type = extractTomlStr(block, "type");
          if (s.type == null) s.type = "u8";
          s.role = extractTomlStr(block, "role");
          s.category = extractTomlStr(block, "category");
          s.unit = extractTomlStr(block, "unit");
          s.enumName = extractTomlStr(block, "enum");
          s.status = extractTomlStr(block, "status");
          if (s.status == null) s.status = "hypothesis";
          String confStr = extractTomlRaw(block, "confidence");
          s.confidence = confStr != null ? Double.parseDouble(confStr) : 0.8;
          s.description = extractTomlStr(block, "description");
          String countStr = extractTomlRaw(block, "count");
          if (countStr != null) s.count = Integer.parseInt(countStr);
          String strideStr = extractTomlRaw(block, "stride");
          if (strideStr != null) s.stride = Integer.parseInt(strideStr);
          parseInlineStringMap(extractTomlRaw(block, "fields"), s.fields);
          parseTomlStringList(extractTomlRaw(block, "written_by"), s.writtenBy);
          parseTomlStringList(extractTomlRaw(block, "evidence"), s.evidence);
          symbolsByAddress.put(norm, s);
        }
      }

      Path enumFile = rootDir.resolve("state/enums.toml");
      if (Files.exists(enumFile)) {
        String content = Files.readString(enumFile, StandardCharsets.UTF_8);
        String[] sections = content.split("\\[enums\\.");
        for (int i = 1; i < sections.length; i++) {
          String sec = sections[i];
          int closeBracket = sec.indexOf(']');
          if (closeBracket < 0) continue;
          String enumName = sec.substring(0, closeBracket).trim();
          String valsRaw = extractTomlRaw(sec, "values");
          Map<String, String> strMap = new LinkedHashMap<>();
          parseInlineStringMap(valsRaw, strMap);
          Map<Integer, String> intMap = new LinkedHashMap<>();
          for (Map.Entry<String, String> kv : strMap.entrySet()) {
            try {
              intMap.put(Integer.parseInt(kv.getKey().trim()), kv.getValue());
            } catch (NumberFormatException ignored) {}
          }
          if (!intMap.isEmpty()) {
            enums.put(enumName, intMap);
          }
        }
      }

      Path rtFile = rootDir.resolve("code/routines.toml");
      if (Files.exists(rtFile)) {
        String content = Files.readString(rtFile, StandardCharsets.UTF_8);
        String[] blocks = content.split("\\[\\[routines]]");
        for (int i = 1; i < blocks.length; i++) {
          String block = blocks[i];
          String addr = extractTomlStr(block, "address");
          String name = extractTomlStr(block, "name");
          if (addr == null || name == null) continue;
          String norm = normalizeAddress(addr);
          RoutineEntry r = new RoutineEntry();
          r.address = norm;
          r.name = name;
          r.role = extractTomlStr(block, "role");
          r.category = extractTomlStr(block, "category");
          r.signature = extractTomlStr(block, "signature");
          r.status = extractTomlStr(block, "status");
          if (r.status == null) r.status = "hypothesis";
          String confStr = extractTomlRaw(block, "confidence");
          r.confidence = confStr != null ? Double.parseDouble(confStr) : 0.8;
          r.summary = extractTomlStr(block, "summary");
          r.humanDescription = extractTomlStr(block, "human_description");
          r.javaCode = extractTomlStr(block, "java_code");
          parseTomlStringList(extractTomlRaw(block, "reads"), r.reads);
          parseTomlStringList(extractTomlRaw(block, "writes"), r.writes);
          parseTomlStringList(extractTomlRaw(block, "evidence"), r.evidence);
          routinesByAddress.put(norm, r);
        }
      }

      Path stateTreeFile = rootDir.resolve("states/state_tree.toml");
      if (Files.exists(stateTreeFile)) {
        String content = Files.readString(stateTreeFile, StandardCharsets.UTF_8);
        String[] blocks = content.split("\\[\\[states]]");
        for (int i = 1; i < blocks.length; i++) {
          String block = blocks[i];
          String slot = extractTomlStr(block, "slot");
          if (slot == null || slot.isBlank()) continue;
          StateSlotEntry st = new StateSlotEntry();
          st.slot = slot;
          st.parentSlot = extractTomlStr(block, "parent_slot");
          st.title = extractTomlStr(block, "title");
          st.description = extractTomlStr(block, "description");
          st.tags = extractTomlStr(block, "tags");
          st.summaryStats = extractTomlStr(block, "summary_stats");
          String fStr = extractTomlRaw(block, "frame");
          if (fStr != null) {
            try {
              st.frame = Integer.parseInt(fStr.trim());
            } catch (NumberFormatException ignored) {}
          }
          stateSlotsByName.put(slot, st);
        }
      }

      Path romMapFile = rootDir.resolve("world/rom_map.toml");
      if (Files.exists(romMapFile)) {
        String content = Files.readString(romMapFile, StandardCharsets.UTF_8);
        String[] blocks = content.split("\\[\\[regions]]");
        for (int i = 1; i < blocks.length; i++) {
          String block = blocks[i];
          String startStr = extractTomlStr(block, "start_offset");
          String endStr = extractTomlStr(block, "end_offset");
          if (startStr == null || endStr == null) continue;
          int startOff = Integer.parseUnsignedInt(startStr.replace("0x", "").replace("$", ""), 16);
          int endOff = Integer.parseUnsignedInt(endStr.replace("0x", "").replace("$", ""), 16);
          RomRegionEntry reg = new RomRegionEntry();
          reg.startOffset = startOff;
          reg.endOffset = endOff;
          reg.snesSpan = extractTomlStr(block, "snes_span");
          reg.kind = extractTomlStr(block, "kind");
          reg.customLabel = extractTomlStr(block, "custom_label");
          reg.compression = extractTomlStr(block, "compression");
          reg.color = extractTomlStr(block, "color");
          reg.role = extractTomlStr(block, "role");
          reg.name = extractTomlStr(block, "name");
          reg.destTarget = extractTomlStr(block, "dest_target");
          reg.actorPc = extractTomlStr(block, "actor_pc");
          reg.status = extractTomlStr(block, "status");
          reg.description = extractTomlStr(block, "description");
          romRegionsByOffset.put(startOff, reg);
        }
      }

      Path expFile = rootDir.resolve("experiments.jsonl");
      if (Files.exists(expFile)) {
        for (String line : Files.readAllLines(expFile, StandardCharsets.UTF_8)) {
          String t = line.trim();
          if (t.isEmpty()) continue;
          ExperimentRecord rec = new ExperimentRecord();
          rec.id = extractJsonField(t, "id");
          rec.ts = extractJsonField(t, "ts");
          rec.target = normalizeAddress(extractJsonField(t, "target"));
          rec.kind = extractJsonField(t, "kind");
          rec.hypothesis = extractJsonField(t, "hypothesis");
          rec.action = extractJsonField(t, "action");
          rec.prediction = extractJsonField(t, "prediction");
          rec.observed = extractJsonField(t, "observed");
          rec.result = extractJsonField(t, "result");
          if (rec.id != null) {
            experiments.add(rec);
            if (rec.id.startsWith("exp-")) {
              try {
                int num = Integer.parseInt(rec.id.substring(4));
                if (num >= nextExperimentNum) nextExperimentNum = num + 1;
              } catch (NumberFormatException ignored) {}
            }
          }
        }
      }
    } catch (Exception ignored) {
    }
  }

  private static String extractTomlRaw(String block, String key) {
    for (String line : block.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.startsWith(key + " ") || trimmed.startsWith(key + "=")) {
        int eq = trimmed.indexOf('=');
        if (eq >= 0) {
          return trimmed.substring(eq + 1).trim();
        }
      }
    }
    return null;
  }

  private static String extractTomlStr(String block, String key) {
    String raw = extractTomlRaw(block, key);
    if (raw != null && raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
      String inner = raw.substring(1, raw.length() - 1);
      StringBuilder sb = new StringBuilder(inner.length());
      for (int i = 0; i < inner.length(); i++) {
        char c = inner.charAt(i);
        if (c == '\\' && i + 1 < inner.length()) {
          char next = inner.charAt(++i);
          switch (next) {
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case '"' -> sb.append('"');
            case '\\' -> sb.append('\\');
            default -> sb.append(next);
          }
        } else {
          sb.append(c);
        }
      }
      return sb.toString();
    }
    return null;
  }

  private static void parseTomlStringList(String raw, List<String> out) {
    if (raw == null || !raw.startsWith("[") || !raw.endsWith("]")) return;
    String inner = raw.substring(1, raw.length() - 1).trim();
    if (inner.isEmpty()) return;
    for (String part : inner.split(",")) {
      String p = part.trim();
      if (p.startsWith("\"") && p.endsWith("\"") && p.length() >= 2) {
        out.add(p.substring(1, p.length() - 1));
      }
    }
  }

  private static void parseInlineStringMap(String raw, Map<String, String> out) {
    if (raw == null || !raw.startsWith("{") || !raw.endsWith("}")) return;
    String inner = raw.substring(1, raw.length() - 1).trim();
    if (inner.isEmpty()) return;
    for (String pair : inner.split(",")) {
      int eq = pair.indexOf('=');
      if (eq > 0) {
        String k = pair.substring(0, eq).trim().replace("\"", "");
        String v = pair.substring(eq + 1).trim();
        if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
          v = v.substring(1, v.length() - 1);
        }
        out.put(k, v);
      }
    }
  }

  private static String extractJsonField(String json, String key) {
    String pat = "\"" + key + "\":\"";
    int idx = json.indexOf(pat);
    if (idx < 0) return null;
    int start = idx + pat.length();
    StringBuilder sb = new StringBuilder();
    for (int i = start; i < json.length(); i++) {
      char c = json.charAt(i);
      if (c == '\\' && i + 1 < json.length()) {
        sb.append(json.charAt(++i));
      } else if (c == '"') {
        break;
      } else {
        sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String formatStringList(List<String> items) {
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) sb.append(", ");
      sb.append("\"").append(escapeJson(items.get(i))).append("\"");
    }
    sb.append("]");
    return sb.toString();
  }

  private static String escapeJson(String s) {
    if (s == null) return "";
    return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
  }
}
