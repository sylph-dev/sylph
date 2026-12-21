package sylph.discovery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.core.Snes;
import sylph.core.SnesAddress;

/**
 * SNES RPG Script, Pointer-Pool &amp; Recursive Dual-Tile / Dictionary Encoding (DTE/MTE) Engine.
 *
 * <p>Complements {@link RelativeSearch} (which handles fixed-offset cipher tables) with full
 * support for commercial and homebrew RPG dialogue compression:
 * <ul>
 *   <li><b>Monotonic 16-bit &amp; 24-bit String Offset Tables</b> (`offset[0] == 0`, monotone up to pool size).</li>
 *   <li><b>8-bit 2-Char DTE Pair Tables</b> (e.g. `0x80..0xFF` indexing `byte[256]` digraph pairs like `"th"`, `"he"`, `"in"`).</li>
 *   <li><b>Recursive 12-bit / Variable-Length Substring Dictionaries</b> (e.g. prefix bytes `0x08..0x0F` + next byte
 *       indexing an offset-table-driven dictionary pool, including multi-language ID indirection tables!).</li>
 * </ul>
 */
public final class ScriptTextEngine {

  public static final class ScriptSchema {
    public int stringPoolOffset = -1;
    public int stringOffsetTable = -1;
    public int offsetEntryBytes = 2; // 2 (u16) or 3 (u24)
    public int stringCount = 0;

    // Optional multi-language / logical ID indirection table: u16 index at idTable + id * idStride + langByteOffset
    public int idTableOffset = -1;
    public int idStride = 2;
    public int langByteOffset = 0;

    // Optional 8-bit 2-character DTE table (2 bytes per token)
    public int dtePairTableOffset = -1;
    public int dteByteMin = 0x80;
    public int dteByteMax = 0xFF;

    // Optional 12-bit prefix recursive substring dictionary: token = ((b0 - prefixMin) << 8) | b1
    public int dictPoolOffset = -1;
    public int dictOffsetTable = -1;
    public int dictOffsetBytes = 2;
    public int dictEntryCount = 0;
    public int dtePrefixMin = -1;
    public int dtePrefixMax = -1;

    public String charTableId = null;
    public final Map<Integer, String> inlineCharMap = new LinkedHashMap<>();
    public int ctrlLenTableOffset = -1;
    public boolean fmaHighBitStream = false;
    public int endByte = 0x00;
  }

  public record OffsetTableCandidate(
      int tableOffset,
      String snesAddress,
      int entryBytes,
      int entryCount,
      int maxSpanBytes,
      double avgLength) {}

  public record DtePairTableCandidate(
      int tableOffset,
      String snesAddress,
      int pairCount,
      List<String> sampleDigraphs) {}

  private ScriptTextEngine() {}

  public static int resolveRomOffset(Snes snes, Object raw) {
    if (raw == null) return -1;
    if (raw instanceof Number n) return n.intValue();
    String s = String.valueOf(raw).trim();
    if (s.isEmpty()) return -1;
    if ((s.startsWith("0x") || s.startsWith("0X")) && !s.contains(":")) {
      int v = Integer.parseUnsignedInt(s.substring(2), 16);
      if (v < snes.cart.romSize) return snes.cart.foldToPhysicalOffset(v);
    }
    if (s.matches("^\\d+$")) {
      int v = Integer.parseInt(s);
      if (v < snes.cart.romSize) return snes.cart.foldToPhysicalOffset(v);
    }
    int cpu24 = SnesAddress.parseCpu24(s, 0x00);
    int ro = snes.cart.toRomOffset((cpu24 >>> 16) & 0xFF, cpu24 & 0xFFFF);
    if (ro < 0) {
      throw new IllegalArgumentException("Address does not map to ROM: '" + s + "'");
    }
    return ro;
  }

  /**
   * Scans ROM for monotonic 16-bit and 24-bit relative offset tables (typical of string &amp; dictionary pools)
   * and 2-character ASCII DTE digraph tables.
   */
  public static Map<String, Object> autoScanScriptStructures(Snes snes, KnowledgeBase kb) {
    byte[] rom = snes.cart.physicalRom(); // physical dump only (no power-of-two mirror banks)
    List<OffsetTableCandidate> offsetTables = findMonotonicOffsetTables(snes, rom);
    List<DtePairTableCandidate> dtePairTables = findAsciiDtePairTables(snes, rom);

    // Check if an obvious (stringOffsetTable + dictOffsetTable + compressed pool) pairing exists!
    Map<String, Object> autoDetectedDte = detect12BitRecursiveDte(snes, rom, offsetTables);

    Map<String, Object> out = new LinkedHashMap<>();
    List<Map<String, Object>> offMaps = new ArrayList<>();
    for (OffsetTableCandidate c : offsetTables) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("rom_offset", String.format("0x%06X", c.tableOffset()));
      m.put("snes_address", c.snesAddress());
      m.put("entry_bytes", c.entryBytes());
      m.put("entry_count", c.entryCount());
      m.put("pool_span_bytes", c.maxSpanBytes());
      m.put("avg_item_bytes", Math.round(c.avgLength() * 100.0) / 100.0);
      offMaps.add(m);
    }
    List<Map<String, Object>> pairMaps = new ArrayList<>();
    for (DtePairTableCandidate p : dtePairTables) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("rom_offset", String.format("0x%06X", p.tableOffset()));
      m.put("snes_address", p.snesAddress());
      m.put("pair_count", p.pairCount());
      m.put("sample_digraphs", p.sampleDigraphs());
      pairMaps.add(m);
    }
    out.put("offset_tables", offMaps);
    out.put("dte_pair_tables", pairMaps);
    if (autoDetectedDte != null) {
      out.put("detected_12bit_dte_engine", autoDetectedDte);
    }
    if (kb != null && !kb.tables().isEmpty()) {
      out.put("kb_char_tables", new ArrayList<>(kb.tables().keySet()));
    }
    return out;
  }

  public static List<OffsetTableCandidate> findMonotonicOffsetTables(Snes snes, byte[] rom) {
    List<OffsetTableCandidate> found = new ArrayList<>();
    int n = rom.length;
    for (int entryBytes : new int[] {2, 3}) {
      int i = 0;
      while (i + entryBytes * 24 <= n) {
        int v0 = readLE(rom, i, entryBytes);
        if (v0 == 0) {
          int count = 1;
          int prev = 0;
          int pos = i + entryBytes;
          int zeroSteps = 0;
          while (pos + entryBytes <= n) {
            int cur = readLE(rom, pos, entryBytes);
            int delta = cur - prev;
            if (delta < 0 || delta > 320 || cur > 0x20000) break;
            if (delta == 0) {
              zeroSteps++;
              if (zeroSteps > count / 3 + 2) break;
            }
            prev = cur;
            count++;
            pos += entryBytes;
          }
          if (count >= 32 && prev >= count * 2) {
            double avg = (double) prev / count;
            if (avg >= 2.0 && avg <= 96.0) {
              int cpu24 = snes.cart.romOffsetToCpuAddress(i);
              String snesStr = String.format("$%02X:%04X", ((cpu24 >>> 16) & 0xFF) | 0x80, cpu24 & 0xFFFF);
              found.add(new OffsetTableCandidate(i, snesStr, entryBytes, count, prev, avg));
              i = pos;
              continue;
            }
          }
        }
        i += 2;
      }
    }
    found.sort((a, b) -> Integer.compare(b.entryCount(), a.entryCount()));
    return found.size() > 16 ? found.subList(0, 16) : found;
  }

  public static List<DtePairTableCandidate> findAsciiDtePairTables(Snes snes, byte[] rom) {
    List<DtePairTableCandidate> out = new ArrayList<>();
    String common = "etaoinshrdlucmfwypvbgkjqxzETAOINSHRDLUCMFWYPVBGKJQXZ .,'!?-";
    int i = 0;
    while (i + 128 <= rom.length) {
      int pairs = 0;
      int pos = i;
      List<String> samples = new ArrayList<>();
      while (pos + 2 <= rom.length && pairs < 192) {
        int c0 = rom[pos] & 0xFF;
        int c1 = rom[pos + 1] & 0xFF;
        if (c0 < 32 || c0 > 126 || c1 < 32 || c1 > 126) break;
        if (common.indexOf(c0) < 0 && common.indexOf(c1) < 0) break;
        if (samples.size() < 10) {
          samples.add("" + (char) c0 + (char) c1);
        }
        pairs++;
        pos += 2;
      }
      // Require common English digraphs ("th", "he", "in", "er", "an", "on", "re") so normal sentences don't match
      if (pairs >= 48) {
        String rawBlock = new String(rom, i, pairs * 2, java.nio.charset.StandardCharsets.ISO_8859_1).toLowerCase();
        int hits = 0;
        for (String dg : new String[] {"th", "he", "in", "er", "an", "re", "on", "at", "en", "ed"}) {
          if (rawBlock.contains(dg)) hits++;
        }
        // DTE pair tables have very few spaces >2 in a row and high digraph density without long words
        boolean hasLongWord = rawBlock.matches(".*[a-z]{9,}.*");
        if (hits >= 6 && !hasLongWord) {
          int cpu24 = snes.cart.romOffsetToCpuAddress(i);
          String snesStr = String.format("$%02X:%04X", ((cpu24 >>> 16) & 0xFF) | 0x80, cpu24 & 0xFFFF);
          out.add(new DtePairTableCandidate(i, snesStr, pairs, samples));
          i = pos;
          continue;
        }
      }
      i += 16;
    }
    return out;
  }

  private static Map<String, Object> detect12BitRecursiveDte(
      Snes snes, byte[] rom, List<OffsetTableCandidate> tables) {
    // Look for a pair of offset tables where one has short entries (avg 2..8B = dictionary)
    // and one has longer entries (avg 6..40B = dialogue strings)
    OffsetTableCandidate strTbl = null;
    OffsetTableCandidate dictTbl = null;
    for (OffsetTableCandidate c : tables) {
      if (strTbl == null && c.entryCount() >= 128 && c.avgLength() >= 6.0) {
        strTbl = c;
      } else if (dictTbl == null && c.entryCount() >= 64 && c.avgLength() >= 2.0 && c.avgLength() <= 8.5) {
        dictTbl = c;
      }
    }
    if (strTbl == null || dictTbl == null) return null;
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("string_offset_table", strTbl.snesAddress());
    m.put("string_offset_bytes", strTbl.entryBytes());
    m.put("estimated_strings", strTbl.entryCount());
    m.put("dict_offset_table", dictTbl.snesAddress());
    m.put("dict_offset_bytes", dictTbl.entryBytes());
    m.put("estimated_dict_entries", dictTbl.entryCount());
    return m;
  }

  public static String decodeStringById(
      Snes snes, KnowledgeBase kb, ScriptSchema schema, int logicalId) {
    byte[] rom = snes.cart.rom;
    int physIndex = logicalId;
    if (schema.idTableOffset >= 0) {
      int idOff = schema.idTableOffset + logicalId * Math.max(2, schema.idStride) + schema.langByteOffset;
      if (idOff < 0 || idOff + 2 > rom.length) return "";
      physIndex = readLE(rom, idOff, 2);
    }
    if (schema.stringOffsetTable < 0 || schema.stringPoolOffset < 0) {
      throw new IllegalStateException("ScriptSchema requires string_pool_offset and string_offset_table");
    }
    int offPos = schema.stringOffsetTable + physIndex * schema.offsetEntryBytes;
    if (offPos < 0 || offPos + schema.offsetEntryBytes > rom.length) {
      return "";
    }
    int relStart = readLE(rom, offPos, schema.offsetEntryBytes);
    int relEnd = -1;
    if (schema.stringCount <= 0 || physIndex + 1 < schema.stringCount) {
      int nextPos = offPos + schema.offsetEntryBytes;
      if (nextPos + schema.offsetEntryBytes <= rom.length) {
        int candNext = readLE(rom, nextPos, schema.offsetEntryBytes);
        if (candNext >= relStart && candNext - relStart <= 1024) {
          relEnd = candNext;
        }
      }
    }
    int absStart = schema.stringPoolOffset + relStart;
    int maxLen = relEnd >= relStart ? (relEnd - relStart) : 256;
    return decodeSpan(rom, kb, schema, absStart, maxLen, 0);
  }

  public static String decodeAtRomOffset(
      Snes snes, KnowledgeBase kb, ScriptSchema schema, int absOffset, int maxBytes) {
    return decodeSpan(snes.cart.rom, kb, schema, absOffset, maxBytes, 0);
  }

  private static String decodeSpan(
      byte[] rom, KnowledgeBase kb, ScriptSchema schema, int startOff, int maxBytes, int depth) {
    if (depth > 12 || startOff < 0 || startOff >= rom.length || maxBytes <= 0) {
      return "";
    }
    Map<Integer, String> charMap = resolveCharMap(kb, schema);
    StringBuilder sb = new StringBuilder();
    int endLimit = Math.min(rom.length, startOff + maxBytes);
    int pos = startOff;
    while (pos < endLimit) {
      int b0 = rom[pos++] & 0xFF;
      if (schema != null && b0 == schema.endByte) {
        break;
      }
      // Optional FMA / frequency-glyph high-bit stream rules (0x80..0xBF -> b0 & 0x0F, 0xC0..0xCF -> 12-bit glyph, >endByte -> control op)
      if (schema != null && schema.fmaHighBitStream && b0 >= 0x80) {
        if ((b0 & 0x40) == 0) {
          int g = b0 & 0x0F;
          appendGlyph(sb, g, charMap);
          continue;
        }
        if ((b0 & 0x20) == 0 && (b0 & 0x10) == 0 && pos < endLimit) {
          int g = ((b0 & 0x0F) << 8) | (rom[pos++] & 0xFF);
          appendGlyph(sb, g, charMap);
          continue;
        }
        if (b0 > schema.endByte && schema.endByte >= 0xE0) {
          int op = b0 - schema.endByte;
          int nArgs = (schema.ctrlLenTableOffset >= 0 && schema.ctrlLenTableOffset + op < rom.length)
              ? (rom[schema.ctrlLenTableOffset + op] & 0xFF)
              : 0;
          pos = Math.min(endLimit, pos + nArgs);
          sb.append(op == 1 ? ' ' : '\n');
          continue;
        }
        if (b0 >= 0xE0 && b0 < schema.endByte) {
          continue;
        }
      }
      // 1. Check 12-bit prefix recursive dictionary (e.g. b0 in 0x08..0x0F or 0xD0..0xDF + b1 -> dict entry)
      if (schema != null
          && schema.dtePrefixMin >= 0
          && b0 >= schema.dtePrefixMin
          && b0 <= schema.dtePrefixMax
          && schema.dictPoolOffset >= 0
          && schema.dictOffsetTable >= 0
          && pos < endLimit) {
        int b1 = rom[pos++] & 0xFF;
        int dictIdx = ((b0 - schema.dtePrefixMin) << 8) | b1;
        int dOffPos = schema.dictOffsetTable + dictIdx * schema.dictOffsetBytes;
        if (dOffPos >= 0 && dOffPos + schema.dictOffsetBytes <= rom.length) {
          int dRelStart = readLE(rom, dOffPos, schema.dictOffsetBytes);
          int dLen = 32;
          if (dOffPos + schema.dictOffsetBytes * 2 <= rom.length) {
            int dRelNext = readLE(rom, dOffPos + schema.dictOffsetBytes, schema.dictOffsetBytes);
            if (dRelNext > dRelStart && dRelNext - dRelStart <= 64) {
              dLen = dRelNext - dRelStart;
            }
          }
          sb.append(decodeSpan(rom, kb, schema, schema.dictPoolOffset + dRelStart, dLen, depth + 1));
          continue;
        }
      }
      // 2. Check 8-bit 2-char DTE pair table
      if (schema != null
          && schema.dtePairTableOffset >= 0
          && b0 >= schema.dteByteMin
          && b0 <= schema.dteByteMax) {
        int pOff = schema.dtePairTableOffset + (b0 - schema.dteByteMin) * 2;
        if (pOff >= 0 && pOff + 2 <= rom.length) {
          sb.append(decodeSpan(rom, kb, schema, pOff, 2, depth + 1));
          continue;
        }
      }
      // 3. Check custom KB / inline character table or standard ASCII/control mapping
      appendGlyph(sb, b0, charMap);
    }
    return sb.toString();
  }

  private static void appendGlyph(StringBuilder sb, int g, Map<Integer, String> charMap) {
    if (charMap != null && charMap.containsKey(g)) {
      sb.append(charMap.get(g));
    } else if (charMap == null) {
      if (g == 0x01 || g == 0x0A || g == 0x0D) {
        sb.append('\n');
      } else if (g >= 32 && g <= 126) {
        sb.append((char) g);
      } else if (g >= 0xC0 && g <= 0xFF) {
        sb.append((char) g);
      }
    }
  }

  private static Map<Integer, String> resolveCharMap(KnowledgeBase kb, ScriptSchema schema) {
    Map<Integer, String> map = new HashMap<>();
    if (kb != null && !kb.tables().isEmpty()) {
      KnowledgeBase.CharTableEntry entry = (schema != null && schema.charTableId != null)
          ? kb.tables().get(schema.charTableId)
          : kb.tables().values().iterator().next();
      if (entry != null) {
        for (Map.Entry<String, String> e : entry.entries.entrySet()) {
          try {
            String k = e.getKey().trim().toLowerCase();
            int code = k.startsWith("0x") ? Integer.parseUnsignedInt(k.substring(2), 16) : Integer.parseUnsignedInt(k, 16);
            map.put(code, e.getValue());
          } catch (NumberFormatException ignored) {}
        }
      }
    }
    if (schema != null && !schema.inlineCharMap.isEmpty()) {
      map.putAll(schema.inlineCharMap);
    }
    return map.isEmpty() ? null : map;
  }

  private static int readLE(byte[] rom, int off, int bytes) {
    int v = 0;
    for (int b = 0; b < bytes && off + b < rom.length; b++) {
      v |= (rom[off + b] & 0xFF) << (b * 8);
    }
    return v;
  }
}
