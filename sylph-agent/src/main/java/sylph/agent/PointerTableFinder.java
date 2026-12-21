package sylph.agent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import sylph.core.Cart;
import sylph.core.CartHeader;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.KnowledgeBase;

/**
 * Reverse pointer-table finder for SNES ROMs (LoROM / HiROM / ExHiROM).
 *
 * <p>Given one or more known physical ROM target offsets (either explicit or auto-seeded from live
 * dynamic DMA / VRAM / CGRAM / APU / WRAM-DMA provenance and CDL hits), scans the physical ROM in a
 * single fast pass per enabled format to locate master pointer tables referencing those targets,
 * expands each table's full bounds, scores confidence, and optionally annotates discovered tables
 * in {@link KnowledgeBase} without ever overwriting user-authored manual annotations.
 */
public final class PointerTableFinder {

  public static final String FMT_ABS24 = "abs24";
  public static final String FMT_BANK16 = "bank16";
  public static final String FMT_SPLIT24 = "split24";
  public static final String FMT_OFFSET24 = "offset24";

  public static final List<String> ALL_FORMATS =
      List.of(FMT_ABS24, FMT_BANK16, FMT_SPLIT24, FMT_OFFSET24);

  private static final int MAX_AUTO_SEEDS = 512;
  private static final int MAX_SPLIT_STRIDE = 512;
  private static final int MAX_TABLE_REL_ENTRIES = 1024;
  private static final int MAX_SAMPLE_ENTRIES = 16;

  private PointerTableFinder() {}

  public record Options(
      int[] explicitTargets,
      Set<String> formats,
      int minEntries,
      int maxTables,
      Integer baseBank,
      Integer baseOffset,
      boolean apply) {}

  private record TableCandidate(
      String format,
      String subformat,
      int startOffset,
      int endOffset, // inclusive
      int entryCount,
      int stride,
      double confidence,
      int matchedTargets,
      List<Integer> matchedTargetOffsets,
      int targetMin,
      int targetMax,
      double monotonicRatio,
      List<EntrySample> samples,
      Integer targetBank,
      Integer baseOffset,
      List<int[]> applySpans, // list of {start, end} inclusive spans to annotate
      Map<String, Object> extraFields) {}

  private record EntrySample(int index, int targetOffset, boolean matched) {}

  /** Normalizes user-supplied format names into canonical format IDs. */
  public static Set<String> parseFormats(Object rawFormats) {
    if (rawFormats == null) {
      return new LinkedHashSet<>(ALL_FORMATS);
    }
    List<String> tokens = new ArrayList<>();
    if (rawFormats instanceof List<?> list) {
      for (Object item : list) {
        if (item != null) tokens.add(String.valueOf(item));
      }
    } else {
      String s = String.valueOf(rawFormats).trim();
      if (!s.isEmpty()) {
        for (String part : s.split("[,\\s]+")) {
          if (!part.isBlank()) tokens.add(part);
        }
      }
    }
    if (tokens.isEmpty()) {
      return new LinkedHashSet<>(ALL_FORMATS);
    }
    Set<String> out = new LinkedHashSet<>();
    for (String tok : tokens) {
      String k = tok.trim().toLowerCase(Locale.ROOT);
      switch (k) {
        case "all", "*" -> out.addAll(ALL_FORMATS);
        case "abs24", "ptr24", "24bit", "absolute24" -> out.add(FMT_ABS24);
        case "bank16", "rel16", "local16", "abs16", "ptr16", "16bit" -> out.add(FMT_BANK16);
        case "split24", "split", "split16", "parallel", "parallel24" -> out.add(FMT_SPLIT24);
        case "offset24", "rel24", "relative24", "archive24" -> out.add(FMT_OFFSET24);
        default -> throw new IllegalArgumentException(
            "Unknown pointer table format '" + tok
                + "'. Expected one of: abs24, bank16, split24, offset24");
      }
    }
    return out;
  }

  /** Executes the reverse pointer-table scan and returns a JSON-ready result map. */
  public static Map<String, Object> find(
      Snes snes, DebugTracer tracer, KnowledgeBase kb, Options opts) throws IOException {
    long t0 = System.nanoTime();
    Cart cart = snes.cart;
    byte[] rom = cart.physicalRom();
    int romSize = rom.length;
    int bankSize = cart.type == CartHeader.TYPE_LOROM ? 0x8000 : 0x10000;
    int numBanks = Math.max(1, (romSize + bankSize - 1) / bankSize);

    int minEntries = Math.max(2, opts.minEntries());
    int maxTables = Math.max(1, Math.min(256, opts.maxTables()));
    Set<String> formats =
        (opts.formats() == null || opts.formats().isEmpty())
            ? new LinkedHashSet<>(ALL_FORMATS)
            : opts.formats();

    boolean explicit = opts.explicitTargets() != null && opts.explicitTargets().length > 0;
    int[] seeds = explicit
        ? deduplicateValidSeeds(opts.explicitTargets(), romSize)
        : collectLiveProvenanceSeeds(tracer, romSize);

    Set<Integer> seedSet = new HashSet<>(seeds.length * 2 + 1);
    for (int s : seeds) seedSet.add(s);
    int[] sortedSeeds = seeds.clone();
    Arrays.sort(sortedSeeds);

    List<TableCandidate> rawCandidates = new ArrayList<>();
    if (seeds.length > 0 && romSize >= 6) {
      boolean[] isPadding = buildPaddingMask(rom);
      if (formats.contains(FMT_ABS24)) {
        scanAbs24(cart, rom, romSize, bankSize, numBanks, seeds, seedSet, isPadding, minEntries, rawCandidates);
      }
      if (formats.contains(FMT_BANK16)) {
        scanBank16(
            cart, rom, romSize, bankSize, numBanks, seeds, seedSet, isPadding,
            minEntries, opts.baseBank(), rawCandidates);
      }
      if (formats.contains(FMT_SPLIT24)) {
        scanSplit24(
            cart, rom, romSize, bankSize, numBanks, seeds, seedSet, isPadding,
            minEntries, opts.baseBank(), rawCandidates);
      }
      if (formats.contains(FMT_OFFSET24)) {
        scanOffset24(
            rom, romSize, bankSize, numBanks, sortedSeeds, seedSet, isPadding,
            minEntries, opts.baseOffset(), rawCandidates);
      }
    }

    List<TableCandidate> ranked = deduplicateAndRank(rawCandidates, maxTables);

    int appliedCount = 0;
    if (opts.apply() && kb != null) {
      for (TableCandidate tc : ranked) {
        if (applyCandidateToKb(cart, kb, tc)) {
          appliedCount++;
        }
      }
      if (appliedCount > 0) {
        kb.save();
      }
    }

    double elapsedMs = Math.round(((System.nanoTime() - t0) / 1_000_000.0) * 100.0) / 100.0;

    List<Map<String, Object>> seedList = new ArrayList<>(Math.min(seeds.length, 64));
    for (int i = 0; i < Math.min(seeds.length, 64); i++) {
      int off = seeds[i];
      Map<String, Object> sm = new LinkedHashMap<>();
      sm.put("offset", String.format("0x%06X", off));
      sm.put("snes_address", formatSnesAddr(cart, off));
      seedList.add(sm);
    }

    List<Map<String, Object>> tablesOut = new ArrayList<>(ranked.size());
    for (TableCandidate tc : ranked) {
      tablesOut.add(serializeCandidate(cart, tc));
    }

    String mapperName = switch (cart.type) {
      case CartHeader.TYPE_LOROM -> "LoROM";
      case CartHeader.TYPE_EXHIROM -> "ExHiROM";
      default -> "HiROM";
    };

    Map<String, Object> res = new LinkedHashMap<>();
    res.put("op", "find_pointer_tables");
    res.put("mapper", mapperName);
    res.put("rom_size_bytes", romSize);
    res.put("seed_source", explicit ? "explicit" : "live_provenance");
    res.put("seed_count", seeds.length);
    res.put("seed_targets", seedList);
    res.put("formats_scanned", new ArrayList<>(formats));
    res.put("min_entries", minEntries);
    res.put("max_tables", maxTables);
    res.put("elapsed_ms", elapsedMs);
    res.put("tables_found", tablesOut.size());
    res.put("applied", opts.apply());
    res.put("applied_count", appliedCount);
    res.put("tables", tablesOut);
    return res;
  }

  // ---------------------------------------------------------------------------
  // Seed collection & padding detection
  // ---------------------------------------------------------------------------

  private static int[] deduplicateValidSeeds(int[] raw, int romSize) {
    LinkedHashSet<Integer> uniq = new LinkedHashSet<>();
    for (int v : raw) {
      if (v >= 0 && v < romSize) uniq.add(v);
    }
    int[] out = new int[uniq.size()];
    int idx = 0;
    for (int v : uniq) out[idx++] = v;
    return out;
  }

  private static int[] collectLiveProvenanceSeeds(DebugTracer tracer, int romSize) {
    if (tracer == null) return new int[0];
    LinkedHashSet<Integer> seeds = new LinkedHashSet<>();

    // Priority 1: AssetCatalog transfers (DMA to VRAM/CGRAM/WRAM-DMA, APU uploads, upstream ROM->WRAM->VRAM)
    for (DebugTracer.AssetTransfer at : tracer.getAssetCatalog().values()) {
      if (at.romFileOffset() >= 0 && at.romFileOffset() < romSize) {
        seeds.add(at.romFileOffset());
      }
      if (at.upstreamRomStart() >= 0 && at.upstreamRomStart() < romSize) {
        seeds.add(at.upstreamRomStart());
      }
      if (seeds.size() >= MAX_AUTO_SEEDS) break;
    }

    // Priority 2: Contiguous CDL_APU_SOURCE runs (>= 16 bytes)
    int cdlLen = Math.min(romSize, tracer.cdl.length);
    if (seeds.size() < MAX_AUTO_SEEDS) {
      int i = 0;
      while (i < cdlLen && seeds.size() < MAX_AUTO_SEEDS) {
        if ((tracer.cdl[i] & DebugTracer.CDL_APU_SOURCE) != 0) {
          int start = i;
          while (i < cdlLen && (tracer.cdl[i] & DebugTracer.CDL_APU_SOURCE) != 0) i++;
          if (i - start >= 16) seeds.add(start);
        } else {
          i++;
        }
      }
    }

    // Priority 3: Contiguous non-code CDL_READ_DATA runs (>= 32 bytes)
    if (seeds.size() < MAX_AUTO_SEEDS) {
      int i = 0;
      while (i < cdlLen && seeds.size() < MAX_AUTO_SEEDS) {
        byte f = tracer.cdl[i];
        boolean isData = (f & DebugTracer.CDL_READ_DATA) != 0
            && (f & (DebugTracer.CDL_EXEC_OPCODE | DebugTracer.CDL_EXEC_OPERAND)) == 0;
        if (isData) {
          int start = i;
          while (i < cdlLen) {
            byte fi = tracer.cdl[i];
            if ((fi & DebugTracer.CDL_READ_DATA) != 0
                && (fi & (DebugTracer.CDL_EXEC_OPCODE | DebugTracer.CDL_EXEC_OPERAND)) == 0) {
              i++;
            } else {
              break;
            }
          }
          if (i - start >= 32) seeds.add(start);
        } else {
          i++;
        }
      }
    }

    int[] out = new int[seeds.size()];
    int idx = 0;
    for (int s : seeds) out[idx++] = s;
    return out;
  }

  private static boolean[] buildPaddingMask(byte[] rom) {
    int n = rom.length;
    boolean[] pad = new boolean[n];
    int i = 0;
    while (i < n) {
      int b = rom[i] & 0xFF;
      if (b == 0x00 || b == 0xFF) {
        int j = i + 1;
        while (j < n && (rom[j] & 0xFF) == b) j++;
        if (j - i >= 16) {
          Arrays.fill(pad, i, j, true);
        }
        i = j;
      } else {
        i++;
      }
    }
    return pad;
  }

  private static boolean isAllPadding(boolean[] isPadding, int pos, int len) {
    for (int i = 0; i < len; i++) {
      if (!isPadding[pos + i]) return false;
    }
    return true;
  }

  // ---------------------------------------------------------------------------
  // Strict bus-aware SNES pointer decoding & encoding
  // ---------------------------------------------------------------------------

  /**
   * Decodes a 24-bit SNES pointer (lo, hi, bank) to a physical ROM offset without mirror
   * wrap-around. Returns -1 if the pointer is invalid, out of physical ROM bounds, or a sentinel.
   */
  static int decodeStrictSnesPtr24(
      Cart cart, int romSize, int numBanks, int lo, int hi, int bank) {
    if ((lo == 0 && hi == 0 && bank == 0)
        || (lo == 0xFF && hi == 0xFF && bank == 0xFF)
        || (lo == hi && hi == bank)) {
      return -1;
    }
    if (bank == 0x7E || bank == 0x7F) return -1;
    int adr = (hi << 8) | lo;
    switch (cart.type) {
      case CartHeader.TYPE_LOROM -> {
        if (((bank >= 0x70 && bank < 0x7E) || bank >= 0xF0) && adr < 0x8000 && cart.ramSize > 0) {
          return -1;
        }
        int b7 = bank & 0x7F;
        if (b7 >= numBanks) return -1;
        if (adr < 0x8000 && b7 < 0x40) return -1;
        int off = (b7 << 15) | (adr & 0x7FFF);
        return off < romSize ? off : -1;
      }
      case CartHeader.TYPE_HIROM -> {
        int b7 = bank & 0x7F;
        if (b7 < 0x40 && adr < 0x8000) return -1;
        int bank6 = b7 & 0x3F;
        if (bank6 >= numBanks) return -1;
        int off = (bank6 << 16) | adr;
        return off < romSize ? off : -1;
      }
      case CartHeader.TYPE_EXHIROM -> {
        if (bank >= 0x80 && bank < 0xC0 && adr >= 0x6000 && adr < 0x8000 && cart.ramSize > 0) {
          return -1;
        }
        boolean secondHalf = bank < 0x80;
        int b7 = bank & 0x7F;
        if (adr < 0x8000 && b7 < 0x40) return -1;
        int off = ((b7 & 0x3F) << 16) | (secondHalf ? 0x400000 : 0) | adr;
        return off < romSize ? off : -1;
      }
      default -> {
        return -1;
      }
    }
  }

  /** Returns true if {@code bank} is a valid SNES ROM bank byte for this cartridge. */
  private static boolean isValidSnesRomBank(Cart cart, int numBanks, int bank) {
    if (bank == 0x7E || bank == 0x7F) return false;
    return switch (cart.type) {
      case CartHeader.TYPE_LOROM -> (bank & 0x7F) < numBanks;
      case CartHeader.TYPE_HIROM -> (bank & 0x3F) < numBanks;
      case CartHeader.TYPE_EXHIROM -> {
        boolean secondHalf = bank < 0x80;
        int bankIdx = (bank & 0x3F) + (secondHalf ? 0x40 : 0);
        yield bankIdx < numBanks;
      }
      default -> false;
    };
  }

  /** Returns all canonical 24-bit SNES pointer encodings {@code (bank<<16)|adr} for a ROM offset. */
  private static int[] encodingsForTarget24(Cart cart, int targetOff) {
    int lo = targetOff & 0xFF;
    switch (cart.type) {
      case CartHeader.TYPE_LOROM -> {
        int b7 = (targetOff >>> 15) & 0x7F;
        int hi = 0x80 | ((targetOff >>> 8) & 0x7F);
        int addr16 = (hi << 8) | lo;
        if (b7 >= 0x40) {
          int hiLo = (targetOff >>> 8) & 0x7F;
          int addrLo = (hiLo << 8) | lo;
          return new int[] {
            (b7 << 16) | addr16,
            ((b7 | 0x80) << 16) | addr16,
            (b7 << 16) | addrLo,
            ((b7 | 0x80) << 16) | addrLo
          };
        }
        return new int[] {(b7 << 16) | addr16, ((b7 | 0x80) << 16) | addr16};
      }
      case CartHeader.TYPE_HIROM -> {
        int bank6 = (targetOff >>> 16) & 0x3F;
        int addr16 = targetOff & 0xFFFF;
        int fast = ((0xC0 | bank6) << 16) | addr16;
        int slow = bank6 < 0x3E ? (((0x40 | bank6) << 16) | addr16) : -1;
        if (addr16 >= 0x8000) {
          int mirFast = ((0x80 | bank6) << 16) | addr16;
          int mirSlow = (bank6 << 16) | addr16;
          return slow >= 0
              ? new int[] {fast, slow, mirFast, mirSlow}
              : new int[] {fast, mirFast, mirSlow};
        }
        return slow >= 0 ? new int[] {fast, slow} : new int[] {fast};
      }
      case CartHeader.TYPE_EXHIROM -> {
        boolean secondHalf = (targetOff & 0x400000) != 0;
        int bank6 = (targetOff >>> 16) & 0x3F;
        int addr16 = targetOff & 0xFFFF;
        List<Integer> list = new ArrayList<>(3);
        if (!secondHalf) {
          list.add(((0xC0 | bank6) << 16) | addr16);
          if (addr16 >= 0x8000) list.add(((0x80 | bank6) << 16) | addr16);
        } else {
          if (bank6 < 0x3E) list.add(((0x40 | bank6) << 16) | addr16);
          if (addr16 >= 0x8000) list.add((bank6 << 16) | addr16);
        }
        int[] arr = new int[list.size()];
        for (int i = 0; i < list.size(); i++) arr[i] = list.get(i);
        return arr;
      }
      default -> {
        return new int[0];
      }
    }
  }

  private static int canonicalSnesBankForOffset(Cart cart, int romOff) {
    int cpu = cart.romOffsetToCpuAddress(romOff);
    if (cpu >= 0) return (cpu >>> 16) & 0xFF;
    return switch (cart.type) {
      case CartHeader.TYPE_LOROM -> (romOff >>> 15) & 0x7F;
      case CartHeader.TYPE_EXHIROM -> ((romOff & 0x400000) != 0 ? 0x40 : 0xC0) | ((romOff >>> 16) & 0x3F);
      default -> 0xC0 | ((romOff >>> 16) & 0x3F);
    };
  }

  private static boolean isFull64kBank(Cart cart, int snesBank) {
    if (cart.type == CartHeader.TYPE_LOROM) return false;
    int b7 = snesBank & 0x7F;
    return b7 >= 0x40;
  }

  // ---------------------------------------------------------------------------
  // 1. 24-bit absolute SNES pointer tables (abs24, 3-byte stride)
  // ---------------------------------------------------------------------------

  private static void scanAbs24(
      Cart cart,
      byte[] rom,
      int romSize,
      int bankSize,
      int numBanks,
      int[] seeds,
      Set<Integer> seedSet,
      boolean[] isPadding,
      int minEntries,
      List<TableCandidate> out) {
    boolean[] loHiFilter = new boolean[65536];
    Map<Integer, Integer> ptr24ToTarget = new HashMap<>(seeds.length * 4 + 1);
    for (int targetOff : seeds) {
      for (int enc : encodingsForTarget24(cart, targetOff)) {
        loHiFilter[enc & 0xFFFF] = true;
        ptr24ToTarget.put(enc, targetOff);
      }
    }

    boolean[] visited = new boolean[romSize];
    for (int pos = 0; pos <= romSize - 3; pos++) {
      if (visited[pos] || isAllPadding(isPadding, pos, 3)) continue;
      int addr16 = (rom[pos] & 0xFF) | ((rom[pos + 1] & 0xFF) << 8);
      if (!loHiFilter[addr16]) continue;
      int ptr24 = ((rom[pos + 2] & 0xFF) << 16) | addr16;
      if (!ptr24ToTarget.containsKey(ptr24)) continue;

      int bankIdx = pos / bankSize;
      int bankStart = bankIdx * bankSize;
      int bankEnd = Math.min(romSize, bankStart + bankSize);

      // Walk backwards by stride 3 within bank
      int start = pos;
      while (start - 3 >= bankStart && !isAllPadding(isPadding, start - 3, 3)) {
        int prev = start - 3;
        int off = decodeStrictSnesPtr24(
            cart, romSize, numBanks, rom[prev] & 0xFF, rom[prev + 1] & 0xFF, rom[prev + 2] & 0xFF);
        if (off < 0) break;
        start = prev;
      }

      // Walk forwards by stride 3 within bank
      int end = pos + 3; // exclusive
      while (end + 3 <= bankEnd && !isAllPadding(isPadding, end, 3)) {
        int off = decodeStrictSnesPtr24(
            cart, romSize, numBanks, rom[end] & 0xFF, rom[end + 1] & 0xFF, rom[end + 2] & 0xFF);
        if (off < 0) break;
        end += 3;
      }

      for (int p = start; p < end; p += 3) visited[p] = true;

      int count = (end - start) / 3;
      if (count < minEntries) continue;

      int[] targets = new int[count];
      for (int i = 0; i < count; i++) {
        int p = start + i * 3;
        targets[i] = decodeStrictSnesPtr24(
            cart, romSize, numBanks, rom[p] & 0xFF, rom[p + 1] & 0xFF, rom[p + 2] & 0xFF);
      }

      TableCandidate tc = buildCandidate(
          FMT_ABS24, "lo_hi_bank", start, end - 1, 3, targets, seedSet,
          null, null, List.of(new int[] {start, end - 1}), Map.of(), 0.06);
      if (tc != null) out.add(tc);
    }
  }

  // ---------------------------------------------------------------------------
  // 2. 16-bit bank-local pointer tables (bank16, 2-byte stride)
  // ---------------------------------------------------------------------------

  private static void scanBank16(
      Cart cart,
      byte[] rom,
      int romSize,
      int bankSize,
      int numBanks,
      int[] seeds,
      Set<Integer> seedSet,
      boolean[] isPadding,
      int minEntries,
      Integer explicitBaseBank,
      List<TableCandidate> out) {
    boolean[] addr16Filter = new boolean[65536];
    Map<Integer, List<Integer>> addr16ToTargets = new HashMap<>(seeds.length * 2 + 1);
    for (int targetOff : seeds) {
      for (int enc : encodingsForTarget24(cart, targetOff)) {
        int a16 = enc & 0xFFFF;
        addr16Filter[a16] = true;
        addr16ToTargets.computeIfAbsent(a16, k -> new ArrayList<>(2)).add(targetOff);
      }
    }

    // Track visited (pos, targetBank) via packed long key for same-bank + cross-bank
    Set<Long> visited = new HashSet<>();

    for (int pos = 0; pos <= romSize - 2; pos++) {
      if (isAllPadding(isPadding, pos, 2)) continue;
      int addr16 = (rom[pos] & 0xFF) | ((rom[pos + 1] & 0xFF) << 8);
      if (!addr16Filter[addr16]) continue;
      List<Integer> matchedTargets = addr16ToTargets.get(addr16);
      if (matchedTargets == null) continue;

      int tableBankIdx = pos / bankSize;
      int bankStart = tableBankIdx * bankSize;
      int bankEnd = Math.min(romSize, bankStart + bankSize);

      // Collect candidate target banks to expand with
      LinkedHashSet<Integer> candBanks = new LinkedHashSet<>();
      if (explicitBaseBank != null) {
        if (isValidSnesRomBank(cart, numBanks, explicitBaseBank & 0xFF)) {
          candBanks.add(explicitBaseBank & 0xFF);
        }
      } else {
        for (int tOff : matchedTargets) {
          candBanks.add(canonicalSnesBankForOffset(cart, tOff));
        }
      }

      for (int targetBank : candBanks) {
        long vKey = (((long) pos) << 8) | (targetBank & 0xFF);
        if (visited.contains(vKey)) continue;

        int decodedHere = decodeBank16Entry(cart, romSize, numBanks, rom, pos, targetBank);
        if (decodedHere < 0 || !seedSet.contains(decodedHere)) continue;

        int targetBankIdx = decodedHere / bankSize;
        boolean sameBank = (targetBankIdx == tableBankIdx) || (explicitBaseBank != null);
        boolean full64k = isFull64kBank(cart, targetBank);

        int[] bounds = expandBank16(
            cart, rom, romSize, numBanks, bankStart, bankEnd, pos, targetBank,
            isPadding, seedSet, full64k, minEntries);
        int start = bounds[0];
        int end = bounds[1]; // exclusive
        for (int p = start; p < end; p += 2) {
          visited.add((((long) p) << 8) | (targetBank & 0xFF));
        }

        int count = (end - start) / 2;
        if (count < minEntries) continue;

        int[] targets = new int[count];
        for (int i = 0; i < count; i++) {
          targets[i] = decodeBank16Entry(cart, romSize, numBanks, rom, start + i * 2, targetBank);
        }

        TableCandidate tc = buildCandidate(
            FMT_BANK16,
            sameBank ? "same_bank" : "cross_bank",
            start,
            end - 1,
            2,
            targets,
            seedSet,
            targetBank,
            null,
            List.of(new int[] {start, end - 1}),
            Map.of("target_bank", String.format("$%02X", targetBank)),
            sameBank ? 0.0 : -0.04);
        if (tc == null) continue;
        // For cross-bank without explicit base_bank, require >= 2 matched targets to avoid noise.
        if (!sameBank && tc.matchedTargets() < 2) continue;
        out.add(tc);
      }
    }
  }

  private static int decodeBank16Entry(
      Cart cart, int romSize, int numBanks, byte[] rom, int pos, int targetBank) {
    int lo = rom[pos] & 0xFF;
    int hi = rom[pos + 1] & 0xFF;
    int addr16 = (hi << 8) | lo;
    if (addr16 == 0x0000 || addr16 == 0xFFFF) return -1;
    if (cart.type == CartHeader.TYPE_LOROM && (addr16 < 0x8000 || addr16 >= 0xFFFA)) {
      return -1;
    }
    return decodeStrictSnesPtr24(cart, romSize, numBanks, lo, hi, targetBank);
  }

  private static int[] expandBank16(
      Cart cart,
      byte[] rom,
      int romSize,
      int numBanks,
      int bankStart,
      int bankEnd,
      int pos,
      int targetBank,
      boolean[] isPadding,
      Set<Integer> seedSet,
      boolean full64k,
      int minEntries) {
    if (!full64k) {
      int start = pos;
      while (start - 2 >= bankStart && !isAllPadding(isPadding, start - 2, 2)) {
        if (decodeBank16Entry(cart, romSize, numBanks, rom, start - 2, targetBank) < 0) break;
        start -= 2;
      }
      int end = pos + 2;
      while (end + 2 <= bankEnd && !isAllPadding(isPadding, end, 2)) {
        if (decodeBank16Entry(cart, romSize, numBanks, rom, end, targetBank) < 0) break;
        end += 2;
      }
      return new int[] {start, end};
    }

    // HiROM / ExHiROM full 64 KB bank: almost any u16 is in-bounds, so use monotonic bounds first.
    int curVal = decodeBank16Entry(cart, romSize, numBanks, rom, pos, targetBank);
    int start = pos;
    int prevVal = curVal;
    while (start - 2 >= bankStart && !isAllPadding(isPadding, start - 2, 2)) {
      int cand = decodeBank16Entry(cart, romSize, numBanks, rom, start - 2, targetBank);
      if (cand < 0 || cand > prevVal) break;
      prevVal = cand;
      start -= 2;
    }
    int end = pos + 2;
    int nextPrev = curVal;
    while (end + 2 <= bankEnd && !isAllPadding(isPadding, end, 2)) {
      int cand = decodeBank16Entry(cart, romSize, numBanks, rom, end, targetBank);
      if (cand < 0 || cand < nextPrev) break;
      nextPrev = cand;
      end += 2;
    }
    if ((end - start) / 2 >= minEntries) {
      return new int[] {start, end};
    }

    // Fallback for unsorted HiROM bank16 table: expand modestly (up to 64 entries each way) only
    // when multiple seed targets appear in the window.
    int wStart = Math.max(bankStart, pos - 128);
    int wEnd = Math.min(bankEnd, pos + 130);
    int firstSeedPos = pos;
    int lastSeedPos = pos;
    int hits = 0;
    for (int p = pos; p >= wStart; p -= 2) {
      if (isAllPadding(isPadding, p, 2)) break;
      int v = decodeBank16Entry(cart, romSize, numBanks, rom, p, targetBank);
      if (v < 0) break;
      if (seedSet.contains(v)) {
        firstSeedPos = p;
        hits++;
      }
    }
    for (int p = pos + 2; p + 2 <= wEnd; p += 2) {
      if (isAllPadding(isPadding, p, 2)) break;
      int v = decodeBank16Entry(cart, romSize, numBanks, rom, p, targetBank);
      if (v < 0) break;
      if (seedSet.contains(v)) {
        lastSeedPos = p;
        hits++;
      }
    }
    if (hits >= 2) {
      return new int[] {firstSeedPos, lastSeedPos + 2};
    }
    return new int[] {start, end};
  }

  // ---------------------------------------------------------------------------
  // 3. Split parallel pointer tables (split24: lo[N]/hi[N]/bank[N] and split16: lo[N]/hi[N])
  // ---------------------------------------------------------------------------

  private static void scanSplit24(
      Cart cart,
      byte[] rom,
      int romSize,
      int bankSize,
      int numBanks,
      int[] seeds,
      Set<Integer> seedSet,
      boolean[] isPadding,
      int minEntries,
      Integer explicitBaseBank,
      List<TableCandidate> out) {
    boolean[] isTargetBank = new boolean[256];
    boolean[] loHiFilter = new boolean[65536];
    Map<Integer, Integer> ptr24ToTarget = new HashMap<>(seeds.length * 4 + 1);
    for (int targetOff : seeds) {
      for (int enc : encodingsForTarget24(cart, targetOff)) {
        isTargetBank[(enc >>> 16) & 0xFF] = true;
        loHiFilter[enc & 0xFFFF] = true;
        ptr24ToTarget.put(enc, targetOff);
      }
    }

    // 3A. 3-array split24 anchored on maximal runs of valid SNES bank bytes
    Set<String> seenSplit = new HashSet<>();
    for (int bankIdx = 0; bankIdx < numBanks; bankIdx++) {
      int bankStart = bankIdx * bankSize;
      int bankEnd = Math.min(romSize, bankStart + bankSize);
      int r = bankStart;
      while (r < bankEnd) {
        if (isPadding[r] || !isValidSnesRomBank(cart, numBanks, rom[r] & 0xFF)) {
          r++;
          continue;
        }
        int runStart = r;
        boolean hasTarget = false;
        while (r < bankEnd
            && !isPadding[r]
            && isValidSnesRomBank(cart, numBanks, rom[r] & 0xFF)) {
          if (isTargetBank[rom[r] & 0xFF]) hasTarget = true;
          r++;
        }
        int runEnd = r; // exclusive
        int runLen = runEnd - runStart;
        if (!hasTarget || runLen < minEntries) continue;

        // Probe bank positions inside this run that match a target bank byte.
        // Since count <= runLen and tryExpandSplit24 requires count * 4 >= d * 3,
        // d can never exceed (runLen * 4) / 3!
        int maxD = Math.min(MAX_SPLIT_STRIDE, Math.min(bankEnd - bankStart, (runLen * 4) / 3));
        for (int bp = runStart; bp < runEnd; bp++) {
          int bk = rom[bp] & 0xFF;
          if (!isTargetBank[bk]) continue;

          // Layout 0: lo[D], hi[D], bank[D] -> loPos = bp - 2*d, hiPos = bp - d
          // Layout 1: bank[D], hi[D], lo[D] -> hiPos = bp + d, loPos = bp + 2*d
          // Layout 2: bank[D], lo[D], hi[D] -> loPos = bp + d, hiPos = bp + 2*d
          // Layout 3: lo[D], bank[D], hi[D] -> loPos = bp - d, hiPos = bp + d
          for (int d = minEntries; d <= maxD; d++) {
            // Layout 0: lo, hi, bank
            int lo0 = bp - 2 * d;
            int hi0 = bp - d;
            if (lo0 >= bankStart && !(isPadding[lo0] && isPadding[hi0])) {
              int a16 = (rom[lo0] & 0xFF) | ((rom[hi0] & 0xFF) << 8);
              if (loHiFilter[a16] && ptr24ToTarget.containsKey((bk << 16) | a16)) {
                tryExpandSplit24(
                    cart, rom, romSize, numBanks, bankStart, bankEnd,
                    lo0, hi0, bp, d, "lo_hi_bank", isPadding, seedSet, minEntries, seenSplit, out);
              }
            }
            // Layout 1: bank, hi, lo
            int hi1 = bp + d;
            int lo1 = bp + 2 * d;
            if (lo1 < bankEnd && !(isPadding[hi1] && isPadding[lo1])) {
              int a16 = (rom[lo1] & 0xFF) | ((rom[hi1] & 0xFF) << 8);
              if (loHiFilter[a16] && ptr24ToTarget.containsKey((bk << 16) | a16)) {
                tryExpandSplit24(
                    cart, rom, romSize, numBanks, bankStart, bankEnd,
                    lo1, hi1, bp, d, "bank_hi_lo", isPadding, seedSet, minEntries, seenSplit, out);
              }
            }
            // Layout 2: bank, lo, hi
            int lo2 = bp + d;
            int hi2 = bp + 2 * d;
            if (hi2 < bankEnd && !(isPadding[lo2] && isPadding[hi2])) {
              int a16 = (rom[lo2] & 0xFF) | ((rom[hi2] & 0xFF) << 8);
              if (loHiFilter[a16] && ptr24ToTarget.containsKey((bk << 16) | a16)) {
                tryExpandSplit24(
                    cart, rom, romSize, numBanks, bankStart, bankEnd,
                    lo2, hi2, bp, d, "bank_lo_hi", isPadding, seedSet, minEntries, seenSplit, out);
              }
            }
            // Layout 3: lo, bank, hi
            int lo3 = bp - d;
            int hi3 = bp + d;
            if (lo3 >= bankStart && hi3 < bankEnd && !(isPadding[lo3] && isPadding[hi3])) {
              int a16 = (rom[lo3] & 0xFF) | ((rom[hi3] & 0xFF) << 8);
              if (loHiFilter[a16] && ptr24ToTarget.containsKey((bk << 16) | a16)) {
                tryExpandSplit24(
                    cart, rom, romSize, numBanks, bankStart, bankEnd,
                    lo3, hi3, bp, d, "lo_bank_hi", isPadding, seedSet, minEntries, seenSplit, out);
              }
            }
          }
        }
      }
    }

    // 3B. 2-array split16 (lo[N], hi[N] or hi[N], lo[N]) within each target's own bank (or explicitBaseBank)
    int maxSplit16Seeds = Math.min(seeds.length, 64);
    Set<String> seenSplit16 = new HashSet<>();
    for (int sIdx = 0; sIdx < maxSplit16Seeds; sIdx++) {
      int targetOff = seeds[sIdx];
      int targetBank = explicitBaseBank != null
          ? (explicitBaseBank & 0xFF)
          : canonicalSnesBankForOffset(cart, targetOff);
      int bankIdx = targetOff / bankSize;
      int bankStart = bankIdx * bankSize;
      int bankEnd = Math.min(romSize, bankStart + bankSize);
      int tLo = targetOff & 0xFF;
      int tHi = cart.type == CartHeader.TYPE_LOROM
          ? (0x80 | ((targetOff >>> 8) & 0x7F))
          : ((targetOff >>> 8) & 0xFF);
      boolean full64k = isFull64kBank(cart, targetBank);

      for (int p = bankStart; p < bankEnd; p++) {
        if (isPadding[p] || (rom[p] & 0xFF) != tLo) continue;
        int maxD = Math.min(MAX_SPLIT_STRIDE, (bankEnd - bankStart) / 2);
        for (int d = minEntries; d <= maxD; d++) {
          if (p + d < bankEnd && !isPadding[p + d] && (rom[p + d] & 0xFF) == tHi) {
            tryExpandSplit16(
                cart, rom, romSize, numBanks, bankStart, bankEnd,
                p, p + d, d, targetBank, "lo_hi", full64k, isPadding, seedSet, minEntries,
                seenSplit16, out);
          }
          if (p - d >= bankStart && !isPadding[p - d] && (rom[p - d] & 0xFF) == tHi) {
            tryExpandSplit16(
                cart, rom, romSize, numBanks, bankStart, bankEnd,
                p, p - d, d, targetBank, "hi_lo", full64k, isPadding, seedSet, minEntries,
                seenSplit16, out);
          }
        }
      }
    }
  }

  private static void tryExpandSplit24(
      Cart cart,
      byte[] rom,
      int romSize,
      int numBanks,
      int bankStart,
      int bankEnd,
      int loHit,
      int hiHit,
      int bkHit,
      int strideD,
      String layout,
      boolean[] isPadding,
      Set<Integer> seedSet,
      int minEntries,
      Set<String> seenSplit,
      List<TableCandidate> out) {
    // Expand independently backwards (up to strideD - 1) and forwards (up to strideD - 1),
    // then select the best contiguous window of length <= strideD containing index 0.
    int maxBack = 0;
    while (maxBack < strideD - 1) {
      int k = -(maxBack + 1);
      int lp = loHit + k;
      int hp = hiHit + k;
      int bp = bkHit + k;
      if (lp < bankStart || hp < bankStart || bp < bankStart) break;
      if (isPadding[lp] && isPadding[hp] && isPadding[bp]) break;
      if (decodeStrictSnesPtr24(
              cart, romSize, numBanks, rom[lp] & 0xFF, rom[hp] & 0xFF, rom[bp] & 0xFF)
          < 0) {
        break;
      }
      maxBack++;
    }
    int maxFwd = 0;
    while (maxFwd < strideD - 1) {
      int k = maxFwd + 1;
      int lp = loHit + k;
      int hp = hiHit + k;
      int bp = bkHit + k;
      if (lp >= bankEnd || hp >= bankEnd || bp >= bankEnd) break;
      if (isPadding[lp] && isPadding[hp] && isPadding[bp]) break;
      if (decodeStrictSnesPtr24(
              cart, romSize, numBanks, rom[lp] & 0xFF, rom[hp] & 0xFF, rom[bp] & 0xFF)
          < 0) {
        break;
      }
      maxFwd++;
    }

    int totalValid = maxBack + 1 + maxFwd;
    if (totalValid < minEntries) return;

    int count = Math.min(totalValid, strideD);
    // Require that the arrays are nearly tight (at least 75% of strideD) to prevent arbitrary distant coincidences
    if (count * 4 < strideD * 3) return;

    // Choose the best window [wStart .. wStart + count - 1] (in relative coords [-maxBack .. +maxFwd])
    // that includes the hit (0).
    int bestRelStart = -maxBack;
    if (totalValid > count) {
      int minRel = Math.max(-maxBack, 1 - count);
      int maxRel = Math.min(0, maxFwd - count + 1);
      double bestWinScore = Double.NEGATIVE_INFINITY;
      for (int rel = minRel; rel <= maxRel; rel++) {
        int matched = 0;
        int padBytes = 0;
        int mono = 0;
        int fastBanks = 0;
        int prevT = -1;
        for (int i = 0; i < count; i++) {
          int k = rel + i;
          int lp = loHit + k;
          int hp = hiHit + k;
          int bp = bkHit + k;
          if (isPadding[lp]) padBytes++;
          if (isPadding[hp]) padBytes++;
          if (isPadding[bp]) padBytes++;
          int bkByte = rom[bp] & 0xFF;
          if ((bkByte & 0x80) != 0) fastBanks++;
          int t = decodeStrictSnesPtr24(
              cart, romSize, numBanks, rom[lp] & 0xFF, rom[hp] & 0xFF, bkByte);
          if (seedSet.contains(t)) matched++;
          if (prevT >= 0 && t >= prevT) mono++;
          prevT = t;
        }
        // Prefer windows with more matched seeds, consistent FastROM/SlowROM bank bit, fewer padding bytes, and monotonicity
        double bankUniform = (double) Math.max(fastBanks, count - fastBanks) / count;
        double winScore = matched * 10.0 + bankUniform * 4.0 + ((double) mono / Math.max(1, count - 1)) * 2.0 - padBytes * 3.0;
        if (winScore > bestWinScore) {
          bestWinScore = winScore;
          bestRelStart = rel;
        }
      }
    }

    int loStart = loHit + bestRelStart;
    int hiStart = hiHit + bestRelStart;
    int bkStart = bkHit + bestRelStart;
    String key = loStart + ":" + hiStart + ":" + bkStart + ":" + count;
    if (!seenSplit.add(key)) return;

    int[] targets = new int[count];
    for (int i = 0; i < count; i++) {
      targets[i] = decodeStrictSnesPtr24(
          cart, romSize, numBanks,
          rom[loStart + i] & 0xFF, rom[hiStart + i] & 0xFF, rom[bkStart + i] & 0xFF);
    }

    int minStart = Math.min(loStart, Math.min(hiStart, bkStart));
    int maxEnd = Math.max(loStart, Math.max(hiStart, bkStart)) + count - 1;
    boolean contiguous = (maxEnd - minStart + 1) == 3 * count;
    List<int[]> spans = contiguous
        ? List.of(new int[] {minStart, maxEnd})
        : List.of(
            new int[] {loStart, loStart + count - 1},
            new int[] {hiStart, hiStart + count - 1},
            new int[] {bkStart, bkStart + count - 1});

    Map<String, Object> arraysMap = new LinkedHashMap<>();
    arraysMap.put("lo_start", String.format("0x%06X", loStart));
    arraysMap.put("hi_start", String.format("0x%06X", hiStart));
    arraysMap.put("bank_start", String.format("0x%06X", bkStart));
    arraysMap.put("array_stride", strideD);

    TableCandidate tc = buildCandidate(
        FMT_SPLIT24, layout, minStart, maxEnd, 1, targets, seedSet,
        null, null, spans, Map.of("arrays", arraysMap), 0.08);
    if (tc != null) out.add(tc);
  }

  private static void tryExpandSplit16(
      Cart cart,
      byte[] rom,
      int romSize,
      int numBanks,
      int bankStart,
      int bankEnd,
      int loHit,
      int hiHit,
      int strideD,
      int targetBank,
      String layout,
      boolean full64k,
      boolean[] isPadding,
      Set<Integer> seedSet,
      int minEntries,
      Set<String> seenSplit16,
      List<TableCandidate> out) {
    int curVal = decodeStrictSnesPtr24(
        cart, romSize, numBanks, rom[loHit] & 0xFF, rom[hiHit] & 0xFF, targetBank);
    if (curVal < 0) return;

    int back = 0;
    int prevVal = curVal;
    while (back < strideD - 1) {
      int k = -(back + 1);
      int lp = loHit + k;
      int hp = hiHit + k;
      if (lp < bankStart || hp < bankStart || isPadding[lp] || isPadding[hp]) break;
      int lo = rom[lp] & 0xFF;
      int hi = rom[hp] & 0xFF;
      int a16 = (hi << 8) | lo;
      if (a16 == 0 || a16 == 0xFFFF) break;
      if (cart.type == CartHeader.TYPE_LOROM && (a16 < 0x8000 || a16 >= 0xFFFA)) break;
      int v = decodeStrictSnesPtr24(cart, romSize, numBanks, lo, hi, targetBank);
      if (v < 0) break;
      if (full64k && v > prevVal) break;
      prevVal = v;
      back++;
    }

    int fwd = 0;
    int nextPrev = curVal;
    while (back + 1 + fwd < strideD) {
      int k = fwd + 1;
      int lp = loHit + k;
      int hp = hiHit + k;
      if (lp >= bankEnd || hp >= bankEnd || isPadding[lp] || isPadding[hp]) break;
      int lo = rom[lp] & 0xFF;
      int hi = rom[hp] & 0xFF;
      int a16 = (hi << 8) | lo;
      if (a16 == 0 || a16 == 0xFFFF) break;
      if (cart.type == CartHeader.TYPE_LOROM && (a16 < 0x8000 || a16 >= 0xFFFA)) break;
      int v = decodeStrictSnesPtr24(cart, romSize, numBanks, lo, hi, targetBank);
      if (v < 0) break;
      if (full64k && v < nextPrev) break;
      nextPrev = v;
      fwd++;
    }

    int count = back + 1 + fwd;
    if (count < minEntries || count * 4 < strideD * 3) return;

    int loStart = loHit - back;
    int hiStart = hiHit - back;
    String key = loStart + ":" + hiStart + ":" + count + ":" + targetBank;
    if (!seenSplit16.add(key)) return;

    int[] targets = new int[count];
    for (int i = 0; i < count; i++) {
      targets[i] = decodeStrictSnesPtr24(
          cart, romSize, numBanks, rom[loStart + i] & 0xFF, rom[hiStart + i] & 0xFF, targetBank);
    }

    int minStart = Math.min(loStart, hiStart);
    int maxEnd = Math.max(loStart, hiStart) + count - 1;
    boolean contiguous = (maxEnd - minStart + 1) == 2 * count;
    List<int[]> spans = contiguous
        ? List.of(new int[] {minStart, maxEnd})
        : List.of(new int[] {loStart, loStart + count - 1}, new int[] {hiStart, hiStart + count - 1});

    Map<String, Object> arraysMap = new LinkedHashMap<>();
    arraysMap.put("lo_start", String.format("0x%06X", loStart));
    arraysMap.put("hi_start", String.format("0x%06X", hiStart));
    arraysMap.put("target_bank", String.format("$%02X", targetBank));
    arraysMap.put("array_stride", strideD);

    TableCandidate tc = buildCandidate(
        FMT_SPLIT24, layout, minStart, maxEnd, 1, targets, seedSet,
        targetBank, null, spans, Map.of("arrays", arraysMap), 0.02);
    if (tc != null) out.add(tc);
  }

  // ---------------------------------------------------------------------------
  // 4. 24-bit relative offset tables (offset24: base + u24le)
  // ---------------------------------------------------------------------------

  private static void scanOffset24(
      byte[] rom,
      int romSize,
      int bankSize,
      int numBanks,
      int[] sortedSeeds,
      Set<Integer> seedSet,
      boolean[] isPadding,
      int minEntries,
      Integer explicitBaseOffset,
      List<TableCandidate> out) {
    if (sortedSeeds.length == 0) return;
    int maxSeed = sortedSeeds[sortedSeeds.length - 1];

    // 4A. Explicit base offset (if provided)
    if (explicitBaseOffset != null && explicitBaseOffset >= 0 && explicitBaseOffset < romSize) {
      scanFixedBaseOffset24(
          rom, romSize, 0, romSize, explicitBaseOffset, "explicit_base",
          sortedSeeds, seedSet, isPadding, minEntries, out);
    }

    // 4B. Bank-start relative tables (target = bankStart + u24le)
    for (int bankIdx = 0; bankIdx < numBanks; bankIdx++) {
      int bankStart = bankIdx * bankSize;
      if (bankStart > maxSeed) break;
      int bankEnd = Math.min(romSize, bankStart + bankSize);
      scanFixedBaseOffset24(
          rom, romSize, bankStart, bankEnd, bankStart, "bank_start",
          sortedSeeds, seedSet, isPadding, minEntries, out);
    }

    // 4C. Table-start relative archive tables (target = tableStart + u24le)
    int bucketCount = (romSize >>> 12) + 3;
    boolean[] nearBucket = new boolean[bucketCount];
    for (int t : sortedSeeds) {
      int b = t >>> 12;
      if (b < bucketCount) nearBucket[b] = true;
      if (b + 1 < bucketCount) nearBucket[b + 1] = true;
    }

    Set<Integer> checkedTableStarts = new HashSet<>();
    int maxSpan = MAX_TABLE_REL_ENTRIES * 3;
    int maxHighByte = (romSize - 1) >>> 16;
    for (int pos = 0; pos <= romSize - 3; pos++) {
      if ((rom[pos + 2] & 0xFF) > maxHighByte) continue;
      if (isAllPadding(isPadding, pos, 3)) continue;
      int val = u24le(rom, pos);
      if (val <= 0 || val >= romSize) continue;
      int sum = pos + val;
      int bucket = sum >>> 12;
      if (bucket < 0 || bucket >= bucketCount || !nearBucket[bucket]) continue;

      // Binary search sortedSeeds for t in [sum - maxSpan, sum] with (sum - t) % 3 == 0
      int loTarget = sum - maxSpan;
      int idx = Arrays.binarySearch(sortedSeeds, loTarget);
      if (idx < 0) idx = -(idx + 1);
      for (int i = idx; i < sortedSeeds.length; i++) {
        int t = sortedSeeds[i];
        if (t > sum) break;
        int diff = sum - t;
        if (diff % 3 != 0) continue;
        int tableStart = t - val;
        if (tableStart < 0 || tableStart > pos) continue;
        int bankStart = (pos / bankSize) * bankSize;
        if (tableStart < bankStart) continue;
        if (!checkedTableStarts.add(tableStart)) continue;

        int bankEnd = Math.min(romSize, bankStart + bankSize);
        int firstVal = u24le(rom, tableStart);
        if (firstVal < minEntries * 3 || tableStart + firstVal >= romSize) continue;

        List<Integer> targetList = new ArrayList<>();
        int prevVal = -1;
        int p = tableStart;
        while (p + 3 <= bankEnd && !isAllPadding(isPadding, p, 3) && targetList.size() < MAX_TABLE_REL_ENTRIES) {
          // Table cannot overlap its own first entry payload
          if ((p - tableStart) + 3 > firstVal) break;
          int v = u24le(rom, p);
          if (v <= 0 || tableStart + v >= romSize) break;
          if (prevVal >= 0 && v <= prevVal) break;
          targetList.add(tableStart + v);
          prevVal = v;
          p += 3;
        }
        int count = targetList.size();
        if (count < minEntries) continue;

        int[] targets = new int[count];
        for (int k = 0; k < count; k++) targets[k] = targetList.get(k);

        int endOff = tableStart + count * 3 - 1;
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("base_offset", String.format("0x%06X", tableStart));
        extra.put("base_mode", "table_start");

        TableCandidate tc = buildCandidate(
            FMT_OFFSET24, "table_start", tableStart, endOff, 3, targets, seedSet,
            null, tableStart, List.of(new int[] {tableStart, endOff}), extra, 0.07);
        if (tc != null) out.add(tc);
      }
    }
  }

  private static void scanFixedBaseOffset24(
      byte[] rom,
      int romSize,
      int scanStart,
      int scanEnd,
      int baseOffset,
      String baseMode,
      int[] sortedSeeds,
      Set<Integer> seedSet,
      boolean[] isPadding,
      int minEntries,
      List<TableCandidate> out) {
    boolean[] lo16Filter = new boolean[65536];
    Set<Integer> validDeltas = new HashSet<>();
    for (int t : sortedSeeds) {
      int delta = t - baseOffset;
      if (delta > 0 && delta < romSize) {
        lo16Filter[delta & 0xFFFF] = true;
        validDeltas.add(delta);
      }
    }
    if (validDeltas.isEmpty()) return;

    boolean[] visited = new boolean[Math.max(1, scanEnd - scanStart)];
    for (int pos = scanStart; pos <= scanEnd - 3; pos++) {
      if (visited[pos - scanStart] || isAllPadding(isPadding, pos, 3)) continue;
      int lo16 = (rom[pos] & 0xFF) | ((rom[pos + 1] & 0xFF) << 8);
      if (!lo16Filter[lo16]) continue;
      int delta = u24le(rom, pos);
      if (!validDeltas.contains(delta)) continue;

      // Expand strictly increasing monotonic run backwards and forwards by stride 3
      int start = pos;
      int prev = delta;
      while (start - 3 >= scanStart && !isAllPadding(isPadding, start - 3, 3)) {
        int cand = u24le(rom, start - 3);
        if (cand <= 0 || baseOffset + cand >= romSize || cand >= prev) break;
        prev = cand;
        start -= 3;
      }

      int end = pos + 3;
      int nextPrev = delta;
      while (end + 3 <= scanEnd && !isAllPadding(isPadding, end, 3)) {
        int cand = u24le(rom, end);
        if (cand <= 0 || baseOffset + cand >= romSize || cand <= nextPrev) break;
        nextPrev = cand;
        end += 3;
      }

      for (int p = start; p < end; p += 3) visited[p - scanStart] = true;

      int count = (end - start) / 3;
      if (count < minEntries) continue;

      int[] targets = new int[count];
      for (int i = 0; i < count; i++) {
        targets[i] = baseOffset + u24le(rom, start + i * 3);
      }

      Map<String, Object> extra = new LinkedHashMap<>();
      extra.put("base_offset", String.format("0x%06X", baseOffset));
      extra.put("base_mode", baseMode);

      TableCandidate tc = buildCandidate(
          FMT_OFFSET24, baseMode, start, end - 1, 3, targets, seedSet,
          null, baseOffset, List.of(new int[] {start, end - 1}), extra, 0.05);
      if (tc != null) out.add(tc);
    }
  }

  private static int u24le(byte[] rom, int pos) {
    return (rom[pos] & 0xFF)
        | ((rom[pos + 1] & 0xFF) << 8)
        | ((rom[pos + 2] & 0xFF) << 16);
  }

  // ---------------------------------------------------------------------------
  // Scoring, deduplication & serialization
  // ---------------------------------------------------------------------------

  private static TableCandidate buildCandidate(
      String format,
      String subformat,
      int startOff,
      int endOff,
      int stride,
      int[] targets,
      Set<Integer> seedSet,
      Integer targetBank,
      Integer baseOffset,
      List<int[]> applySpans,
      Map<String, Object> extraFields,
      double formatBonus) {
    int count = targets.length;
    if (count < 2) return null;

    Set<Integer> distinctTargets = new HashSet<>(count * 2);
    LinkedHashSet<Integer> matchedSet = new LinkedHashSet<>();
    int minT = Integer.MAX_VALUE;
    int maxT = Integer.MIN_VALUE;
    int monoPairs = 0;
    for (int i = 0; i < count; i++) {
      int t = targets[i];
      distinctTargets.add(t);
      if (t < minT) minT = t;
      if (t > maxT) maxT = t;
      if (seedSet.contains(t)) matchedSet.add(t);
      if (i > 0 && targets[i] >= targets[i - 1]) monoPairs++;
    }
    if (matchedSet.isEmpty()) return null;
    if (distinctTargets.size() < 2) return null;

    double distinctRatio = (double) distinctTargets.size() / count;
    if (distinctRatio < 0.35) return null;

    double monoRatio = count > 1 ? ((double) monoPairs / (count - 1)) : 1.0;

    // Confidence score in [0.0, 0.999]
    double score = 0.42;
    int matched = matchedSet.size();
    if (matched >= 4) score += 0.36;
    else if (matched == 3) score += 0.30;
    else if (matched == 2) score += 0.22;
    else score += 0.08;

    score += Math.min(0.10, count * 0.008);
    score += monoRatio * 0.08;
    score += distinctRatio * 0.04;
    score += formatBonus;
    if (score > 0.999) score = 0.999;
    if (score < 0.05) score = 0.05;
    double roundedConf = Math.round(score * 1000.0) / 1000.0;
    double roundedMono = Math.round(monoRatio * 1000.0) / 1000.0;

    // Build informative sample list: always include matched entries + first/last entries up to MAX_SAMPLE_ENTRIES
    LinkedHashSet<Integer> sampleIndices = new LinkedHashSet<>();
    for (int i = 0; i < Math.min(4, count); i++) sampleIndices.add(i);
    for (int i = 0; i < count && sampleIndices.size() < MAX_SAMPLE_ENTRIES - 2; i++) {
      if (seedSet.contains(targets[i])) sampleIndices.add(i);
    }
    for (int i = Math.max(0, count - 2); i < count && sampleIndices.size() < MAX_SAMPLE_ENTRIES; i++) {
      sampleIndices.add(i);
    }
    for (int i = 0; i < count && sampleIndices.size() < MAX_SAMPLE_ENTRIES; i++) {
      sampleIndices.add(i);
    }
    List<Integer> sortedSampleIdx = new ArrayList<>(sampleIndices);
    sortedSampleIdx.sort(Integer::compareTo);
    List<EntrySample> samples = new ArrayList<>(sortedSampleIdx.size());
    for (int idx : sortedSampleIdx) {
      samples.add(new EntrySample(idx, targets[idx], seedSet.contains(targets[idx])));
    }

    return new TableCandidate(
        format,
        subformat,
        startOff,
        endOff,
        count,
        stride,
        roundedConf,
        matched,
        new ArrayList<>(matchedSet),
        minT,
        maxT,
        roundedMono,
        samples,
        targetBank,
        baseOffset,
        applySpans,
        extraFields);
  }

  private static List<TableCandidate> deduplicateAndRank(
      List<TableCandidate> raw, int maxTables) {
    raw.sort(
        Comparator.comparingInt(TableCandidate::matchedTargets).reversed()
            .thenComparing(Comparator.comparingDouble(TableCandidate::confidence).reversed())
            .thenComparing(Comparator.comparingInt(TableCandidate::entryCount).reversed())
            .thenComparingInt(TableCandidate::startOffset));

    List<TableCandidate> kept = new ArrayList<>(Math.min(raw.size(), maxTables));
    for (TableCandidate cand : raw) {
      if (kept.size() >= maxTables) break;
      boolean duplicate = false;
      for (TableCandidate prev : kept) {
        if (prev.format().equals(cand.format())) {
          int ovStart = Math.max(prev.startOffset(), cand.startOffset());
          int ovEnd = Math.min(prev.endOffset(), cand.endOffset());
          if (ovEnd >= ovStart) {
            int ovLen = ovEnd - ovStart + 1;
            int minLen = Math.min(
                prev.endOffset() - prev.startOffset() + 1,
                cand.endOffset() - cand.startOffset() + 1);
            if (ovLen * 5 >= minLen * 4) { // >= 80% overlap in same format
              duplicate = true;
              break;
            }
          }
        }
      }
      if (!duplicate) kept.add(cand);
    }
    return kept;
  }

  private static Map<String, Object> serializeCandidate(Cart cart, TableCandidate tc) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("format", tc.format());
    if (tc.subformat() != null) m.put("subformat", tc.subformat());
    m.put("start_offset", String.format("0x%06X", tc.startOffset()));
    m.put("end_offset", String.format("0x%06X", tc.endOffset()));
    m.put("size_bytes", tc.endOffset() - tc.startOffset() + 1);
    m.put("snes_start", formatSnesAddr(cart, tc.startOffset()));
    m.put("snes_span", formatSnesSpan(cart, tc.startOffset(), tc.endOffset()));
    m.put("entry_count", tc.entryCount());
    m.put("stride", tc.stride());
    m.put("confidence", tc.confidence());
    m.put("matched_targets", tc.matchedTargets());

    List<String> matchedHex = new ArrayList<>(tc.matchedTargetOffsets().size());
    for (int off : tc.matchedTargetOffsets()) {
      matchedHex.add(String.format("0x%06X", off));
    }
    m.put("matched_target_offsets", matchedHex);
    m.put("target_min_offset", String.format("0x%06X", tc.targetMin()));
    m.put("target_max_offset", String.format("0x%06X", tc.targetMax()));
    m.put("target_span_bytes", tc.targetMax() - tc.targetMin());
    m.put("monotonic_ratio", tc.monotonicRatio());

    for (Map.Entry<String, Object> e : tc.extraFields().entrySet()) {
      m.put(e.getKey(), e.getValue());
    }

    List<Map<String, Object>> sampleList = new ArrayList<>(tc.samples().size());
    for (EntrySample es : tc.samples()) {
      Map<String, Object> sm = new LinkedHashMap<>();
      sm.put("index", es.index());
      sm.put("offset", String.format("0x%06X", es.targetOffset()));
      sm.put("snes_address", formatSnesAddr(cart, es.targetOffset()));
      sm.put("matched", es.matched());
      sampleList.add(sm);
    }
    m.put("sample_entries", sampleList);
    return m;
  }

  // ---------------------------------------------------------------------------
  // Non-destructive KB annotation (apply=true)
  // ---------------------------------------------------------------------------

  private static boolean applyCandidateToKb(Cart cart, KnowledgeBase kb, TableCandidate tc) {
    boolean anyApplied = false;
    int part = 0;
    for (int[] span : tc.applySpans()) {
      int sOff = span[0];
      int eOff = span[1];
      if (hasUserAuthoredManualOverlap(kb, sOff, eOff)) {
        part++;
        continue;
      }
      removePreviousScannedOverlaps(kb, sOff, eOff);
      String snesSpan = formatSnesSpan(cart, sOff, eOff);
      String label = "Pointer Table (" + tc.format() + ")";
      String name = tc.applySpans().size() == 1
          ? String.format("Master Pointer Table (%s, %d entries)", tc.format(), tc.entryCount())
          : String.format("Split Pointer Table Part %d (%s, %d entries)", part + 1, tc.format(), tc.entryCount());
      String desc = String.format(
          "Reverse-discovered %s (%s) pointer table: %d entries (stride %d), matched %d target(s), targets 0x%06X..0x%06X.",
          tc.format(), tc.subformat(), tc.entryCount(), tc.stride(),
          tc.matchedTargets(), tc.targetMin(), tc.targetMax());
      kb.putRomRegion(
          sOff,
          eOff,
          snesSpan,
          "POINTER_TABLE",
          label,
          null,
          null,
          "scanned_reverse_ptr_table",
          name,
          String.format("ROM 0x%06X..0x%06X", tc.targetMin(), tc.targetMax()),
          "PointerTableFinder",
          "manual",
          desc);
      anyApplied = true;
      part++;
    }
    return anyApplied;
  }

  private static boolean isAutoScannedRole(String role) {
    return role != null
        && (role.startsWith("scanned_")
            || role.startsWith("lz4_")
            || role.startsWith("lv_"));
  }

  private static boolean hasUserAuthoredManualOverlap(KnowledgeBase kb, int startOff, int endOff) {
    for (KnowledgeBase.RomRegionEntry reg : kb.romRegions().values()) {
      if (!"manual".equalsIgnoreCase(reg.status)) continue;
      if (reg.startOffset <= endOff && reg.endOffset >= startOff && !isAutoScannedRole(reg.role)) {
        return true;
      }
    }
    return false;
  }

  private static void removePreviousScannedOverlaps(KnowledgeBase kb, int startOff, int endOff) {
    List<Integer> toDelete = new ArrayList<>();
    for (KnowledgeBase.RomRegionEntry reg : kb.romRegions().values()) {
      if ("manual".equalsIgnoreCase(reg.status)
          && isAutoScannedRole(reg.role)
          && reg.startOffset <= endOff
          && reg.endOffset >= startOff) {
        toDelete.add(reg.startOffset);
      }
    }
    for (int s : toDelete) {
      KnowledgeBase.RomRegionEntry reg = kb.romRegions().get(s);
      if (reg != null) {
        kb.removeManualRomRegions(reg.startOffset, reg.endOffset);
      }
    }
  }

  private static String formatSnesAddr(Cart cart, int romOff) {
    int cpu = cart.romOffsetToCpuAddress(romOff);
    if (cpu < 0) return String.format("0x%06X", romOff);
    return String.format("$%02X:%04X", (cpu >>> 16) & 0xFF, cpu & 0xFFFF);
  }

  private static String formatSnesSpan(Cart cart, int startOff, int endOff) {
    int c1 = cart.romOffsetToCpuAddress(startOff);
    int c2 = cart.romOffsetToCpuAddress(endOff);
    if (c1 < 0 || c2 < 0) {
      return String.format("0x%06X..0x%06X", startOff, endOff);
    }
    return String.format(
        "%02X:%04X..%02X:%04X",
        (c1 >>> 16) & 0xFF, c1 & 0xFFFF, (c2 >>> 16) & 0xFF, c2 & 0xFFFF);
  }
}
