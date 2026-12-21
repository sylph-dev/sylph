package sylph.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.core.CartHeader;
import sylph.core.Snes;
import sylph.debug.Disassembler;
import sylph.discovery.KnowledgeBase;

/**
 * Static ROM Pre-Scanner & Multi-Codec SNES Compression / Audio / Asset Discovery Engine.
 *
 * <p>Operates directly on cartridge bytes at Frame 0 (before or alongside gameplay) to identify:
 * <ul>
 *   <li><b>Static 65C816 Control-Flow &amp; Cross-Bank Call Graph</b> from hardware vectors
 *       ({@code RESET}, {@code NMI}, {@code IRQ}, {@code COP}, {@code BRK}), following {@code JSR},
 *       {@code JSL}, {@code JMP}, {@code JML}, branches, and {@code JMP/JSR (abs,X)} jump tables,
 *       plus hardware-register subroutine fingerprinting (DMA, VMDATA decompressor, CGDATA palette
 *       loader, APU SPC700 uploader, joypad poller).</li>
 *   <li><b>SNES Commercial &amp; Homebrew Compression Codecs</b>:
 *       Nintendo {@code LC_LZ2} &amp; {@code LC_LZ5} (SMW / ALTTP / SMK / Yoshi's Island),
 *       HAL Laboratory {@code exhal} (Kirby / EarthBound),
 *       GBA/BIOS/Homebrew {@code 0x10 LZ77} &amp; {@code 0x30 RLE},
 *       Square / Quintet length-prefixed sliding-window {@code LZSS} (FF5/FF6 / Chrono Trigger / Terranigma),
 *       Konami {@code LZKN1} hybrid RLE+LZSS (TMNT IV / Contra III / Castlevania IV),
 *       RFC-8878 {@code LZ4} (+xxHash-32), and PVSnesLib {@code LV}/{@code SP}/{@code PA} packs.</li>
 *   <li><b>Audio Drivers, Soundbanks &amp; Raw S-DSP BRR Sample Pools</b>:
 *       Mukunda {@code SNESMOD} soundbanks (exact module &amp; BRR sample directories),
 *       uncompressed SPC700 driver binaries, and raw 9-byte S-DSP ADPCM {@code BRR} sample banks.</li>
 *   <li><b>Pointer-Table Sibling Propagation &amp; Planar Graphics</b>:
 *       Split ({@code lo[N], hi[N], bank[N]}) and interleaved 24-bit pointer tables, structured
 *       multi-stage level packs, static DMA / CPU-palette call-site assets, planar 4bpp tile
 *       sheets, BGR555 palettes, and ASCII script/dialogue blocks.</li>
 * </ul>
 */
public final class RomPrescanner {

  public record RoutineCandidate(
      int pc24, String address, String name, String role, String summary, double confidence) {}

  public record SplitPointerTable(
      int codePc24, int loTableOff, int count, int[] targetCpu24, int[] targetRomOff) {}

  public record PrescanReport(
      List<Map<String, Object>> containers,
      List<RoutineCandidate> routines,
      List<SplitPointerTable> pointerTables,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes,
      int staticCodeBytes) {}

  private RomPrescanner() {}

  /**
   * Runs either container-only scan ({@code fullStaticPrescan == false}, for {@code scan_containers})
   * or complete Frame-0 static ROM pre-scan ({@code fullStaticPrescan == true}, for {@code prescan} /
   * {@code --prescan}).
   */
  public static PrescanReport scanRom(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean fullStaticPrescan,
      boolean proposeRoutines) {
    int romSize = rom.length;
    int bankSize = snes.cart.type == CartHeader.TYPE_LOROM ? 0x8000 : 0x10000;
    boolean[] claimed = new boolean[romSize];
    List<Map<String, Object>> found = new ArrayList<>();
    List<RoutineCandidate> routines = new ArrayList<>();
    Map<String, Integer> codecCounts = new LinkedHashMap<>();
    Map<String, Integer> codecBytes = new LinkedHashMap<>();

    // Collect 24-bit & 16-bit pointer references across ROM for high-confidence headerless stream anchoring
    Set<Integer> pointerTargetOffsets = collectPointerTargetOffsets(snes, rom, bankSize);
    List<SplitPointerTable> splitTables = detectSplit24BitPointerTables(snes, rom, bankSize);
    for (SplitPointerTable spt : splitTables) {
      for (int ro : spt.targetRomOff()) {
        if (ro >= 0 && ro < romSize) {
          pointerTargetOffsets.add(ro);
        }
      }
    }

    // =========================================================================
    // PASS 1: Embedded Magic Headers (GIF87a/GIF89a), PVSnesLib 'LV', LZ4, 'SP' & 'PA'
    // =========================================================================
    scanEmbeddedMagicContainers(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, found, codecCounts, codecBytes);

    List<int[]> lvSpans = new ArrayList<>();
    List<String> lvNames = new ArrayList<>();
    for (int i = 0; i + 32 <= romSize; i++) {
      String lvName = parseLvHeaderName(rom, i);
      if (lvName != null) {
        int bankEnd = Math.min(romSize, ((i / bankSize) + 1) * bankSize);
        int nextContainer = bankEnd;
        for (int k = i + 18; k < bankEnd - 4; k++) {
          if (isLz4Magic(rom, k) || isValidSpHeader(rom, k) || isValidPaHeader(rom, k)
              || parseLvHeaderName(rom, k) != null || "HEADER".equals(byteKind[k])) {
            nextContainer = k;
            break;
          }
        }
        int end = Math.max(i + 0x1F, nextContainer - 1);
        while (end > i + 0x1F && ("PADDING".equals(byteKind[end]) || "HEADER".equals(byteKind[end]))) {
          end--;
        }
        lvSpans.add(new int[] {i, end});
        lvNames.add(lvName);
        if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, i, end, 0.35)) {
          String refFrom = findFirst24BitPointerRef(snes, rom, i, lvSpans, lvNames)[0];
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              i, end, "LEVEL_DATA", "Level Data (LV)", null, "scanned_lv_stage",
              "LV Stage Descriptor & Spawns: " + lvName, "WRAM Level & Entity State", refFrom,
              "Stage header, room pointers & entity spawn list for '" + lvName + "'", false);
        }
      }
    }

    List<Integer> audioPackStarts = new ArrayList<>();
    for (int p = 0; p + 15 <= romSize; p++) {
      if (isLz4Magic(rom, p)) {
        int flg = rom[p + 4] & 0xFF;
        boolean hasContentSize = ((flg >> 3) & 1) != 0;
        boolean hasContentChecksum = ((flg >> 2) & 1) != 0;
        boolean hasBlockCrc = ((flg >> 4) & 1) != 0;
        int pos = p + 6;
        long uncompSize = -1;
        if (hasContentSize) {
          if (pos + 8 > romSize) continue;
          uncompSize = 0;
          for (int b = 0; b < 8; b++) {
            uncompSize |= ((long) (rom[pos + b] & 0xFF)) << (b * 8);
          }
          pos += 8;
        }
        pos += 1; // header checksum
        int firstBlockDataPos = pos + 4;
        boolean valid = true;
        int blocks = 0;
        while (pos + 4 <= romSize) {
          int bLen = (rom[pos] & 0xFF)
              | ((rom[pos + 1] & 0xFF) << 8)
              | ((rom[pos + 2] & 0xFF) << 16)
              | ((rom[pos + 3] & 0xFF) << 24);
          pos += 4;
          if (bLen == 0) break;
          int rawLen = bLen & 0x7FFFFFFF;
          if (rawLen <= 0 || rawLen > 0x20000 || pos + rawLen > romSize) {
            valid = false;
            break;
          }
          pos += rawLen + (hasBlockCrc ? 4 : 0);
          blocks++;
        }
        if (valid && blocks >= 1 && pos > p + 10) {
          if (hasContentChecksum && pos + 4 <= romSize) {
            pos += 4;
          }
          int endOff = pos - 1;
          byte[] initLits = peekLz4InitialLiterals(rom, firstBlockDataPos, endOff, 16);
          String[] ptrInfo = findFirst24BitPointerRef(snes, rom, p, lvSpans, lvNames);
          String refFrom = ptrInfo[0];
          String ownerLv = ptrInfo[1];

          boolean isSpcAudio = isSpcAudioLiteralSignature(initLits);
          boolean isVfFont = initLits.length >= 2 && initLits[0] == 'V' && initLits[1] == 'F';
          boolean isSeqTilemap = initLits.length >= 8
              && initLits[0] == 0 && initLits[1] == 0
              && initLits[2] == 1 && initLits[3] == 0
              && initLits[4] == 2 && initLits[5] == 0;
          if (isSpcAudio) {
            audioPackStarts.add(p);
          }

          if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, p, endOff, 0.45)) {
            String kind;
            String label;
            String role;
            String nm;
            String tgt;
            String rawTag = uncompSize > 0 ? (" [" + uncompSize + "B raw]") : "";
            if (ownerLv != null) {
              kind = "COMPRESSED_LEVEL_DATA";
              label = "Compressed LV Map Data";
              role = "scanned_lz4_lv_map";
              nm = "LZ4 Level Map & Tiles (" + ownerLv + ")" + rawTag;
              tgt = "WRAM $7F / Level '" + ownerLv + "'";
            } else if (isSpcAudio) {
              kind = "COMPRESSED_AUDIO";
              label = "Compressed Audio / SPC Pack";
              role = "scanned_lz4_audio";
              nm = (initLits.length >= 8 && (initLits[5] & 0xFF) == 0x8F
                  ? "LZ4 SPC700 Sound Driver" : "LZ4 BGM & BRR Sample Pack") + rawTag;
              tgt = "APU $2140..$2143 -> 64KB ARAM";
            } else if (isVfFont) {
              kind = "COMPRESSED_GFX";
              label = "Compressed Font GFX (VF)";
              role = "scanned_lz4_font";
              nm = "LZ4 Dialogue Variable Font ('VF')" + rawTag;
              tgt = "WRAM -> PPU Dialogue Tiles";
            } else if (isSeqTilemap) {
              kind = "COMPRESSED_TILEMAP";
              label = "Compressed Tilemap";
              role = "scanned_lz4_tilemap";
              nm = "LZ4 BG Tilemap" + rawTag;
              tgt = "WRAM -> PPU BG Nametable";
            } else {
              kind = "COMPRESSED_GFX";
              label = "Compressed LZ4 Asset";
              role = "scanned_lz4_gfx";
              nm = "LZ4 Compressed Graphics Pack" + rawTag;
              tgt = "WRAM Decompression Buffer";
            }
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                p, endOff, kind, label, "LZ4", role, nm, tgt, refFrom,
                "RFC-8878 LZ4 frame (" + (endOff - p + 1) + "B compressed"
                    + (uncompSize > 0 ? " -> " + uncompSize + "B uncompressed" : "")
                    + (hasContentChecksum ? ", +xxHash32" : "") + ")", false);
          }
          p = endOff;
        }
      }
    }

    for (int p = 0; p + 32 <= romSize; p++) {
      if (claimed[p]) continue;
      int spLen = computeValidSpPackLength(rom, p);
      if (spLen <= 0) continue;
      int endOff = Math.min(romSize - 1, p + spLen - 1);
      int nFrames = readU16LE(rom, p + 10);
      int wPx = readU16LE(rom, p + 16);
      int hPx = readU16LE(rom, p + 18);
      String refFrom = findFirst24BitPointerRef(snes, rom, p, lvSpans, lvNames)[0];
      String dimDesc = wPx + "x" + hPx + "px, " + (nFrames > 0 ? (nFrames + " frames") : "header descriptor");

      if (!onlyUnmapped || isMostlyUnmappedOrScanned(byteKind, p, endOff, 0.85)) {
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            p, endOff, "GFX_TILES", "Sprite Animation Pack (SP)", null, "scanned_sp_pack",
            "SP Sprite Pack (" + dimDesc + ")", "VRAM OBJ Tiles + OAM Metasprites", refFrom,
            "'SP' sprite container (" + (endOff - p + 1) + "B: 4bpp tiles, BGR555 palette, H-flip OAM & hitboxes)",
            false);
      } else {
        int cur = p;
        while (cur <= endOff) {
          if ("UNMAPPED".equals(byteKind[cur]) && !claimed[cur]) {
            int subStart = cur;
            while (cur <= endOff && "UNMAPPED".equals(byteKind[cur]) && !claimed[cur]) cur++;
            int subEnd = cur - 1;
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                subStart, subEnd, "GFX_TILES", "Sprite Pack Frames & Hitboxes (SP)", null, "scanned_sp_slice",
                "SP Unvisited Frames / OAM / Hitboxes (" + dimDesc + ")",
                "VRAM OBJ / CPU OAM Builder", refFrom,
                "Unvisited animation frame tiles, OAM metasprite layout, or hitbox slice inside SP pack @"
                    + String.format("0x%06X", p), true);
          } else {
            cur++;
          }
        }
      }
      p = endOff;
    }

    for (int p = 0; p + 16 <= romSize; p++) {
      if (claimed[p]) continue;
      int paLen = computeValidPaPackLength(rom, p);
      if (paLen <= 0) continue;
      int endOff = Math.min(romSize - 1, p + paLen - 1);
      int palBytes = readU16LE(rom, p + 2);
      int count = readU16LE(rom, p + 4);
      if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, p, endOff, 0.5)) {
        String refFrom = findFirst24BitPointerRef(snes, rom, p, lvSpans, lvNames)[0];
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            p, endOff, "PALETTE", "Animated Palette Pack (PA)", null, "scanned_pa_pack",
            "PA Palette Pack (" + count + "x" + (palBytes / 2) + " colors)", "CGRAM ($2122)", refFrom,
            "'PA' animated BGR555 palette table (" + count + " frames x " + palBytes + "B)", false);
      }
      p = endOff;
    }

    if (!audioPackStarts.isEmpty()) {
      Set<Integer> audioCpuAddrs = new HashSet<>();
      for (int off : audioPackStarts) {
        int cpu24 = snes.cart.romOffsetToCpuAddress(off);
        audioCpuAddrs.add(cpu24 & 0xFFFFFF);
        audioCpuAddrs.add((cpu24 & 0xFFFFFF) | 0x800000);
      }
      for (int p = 0; p + 9 <= romSize; p++) {
        if (claimed[p] || (onlyUnmapped && !"UNMAPPED".equals(byteKind[p]))) continue;
        int ptrCount = 0;
        int pos = p;
        while (pos + 3 <= romSize) {
          int v24 = (rom[pos] & 0xFF) | ((rom[pos + 1] & 0xFF) << 8) | ((rom[pos + 2] & 0xFF) << 16);
          if (audioCpuAddrs.contains(v24)) {
            ptrCount++;
            pos += 3;
          } else {
            break;
          }
        }
        if (ptrCount >= 3) {
          while (pos + 3 <= romSize && rom[pos] == 0 && rom[pos + 1] == 0 && rom[pos + 2] == 0) {
            pos += 3;
          }
          int endOff = pos - 1;
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              p, endOff, "POINTER_TABLE", "SPC700 Audio Pack Directory", null, "scanned_audio_ptr_dir",
              "SPC700 Audio Pack Pointer Table (" + ptrCount + " tracks)", "APU Loader", null,
              "24-bit pointer table referencing " + ptrCount + " compressed SPC700 audio packs", true);
          p = endOff;
        }
      }
    }

    // =========================================================================
    // PASS 2: Exact Self-Describing Soundbanks (SNESMOD) & Split 24-Bit Stage Pointer Packs
    // =========================================================================
    scanSnesmodSoundbanks(
        snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, claimed, found, codecCounts, codecBytes);
    scanStructuredStagePointerPacks(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, splitTables,
        found, codecCounts, codecBytes);

    // =========================================================================
    // PASS 3: Exact Bitstream 0x10 LZ77 & SPC700 Driver Binaries
    // =========================================================================
    scanLz77Streams(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, lvSpans, lvNames,
        found, codecCounts, codecBytes);
    scanSpc700Drivers(
        snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, claimed, found, codecCounts, codecBytes);

    // =========================================================================
    // PASS 4 (Full Static Pre-Scan): Static 65C816 Control-Flow, Cross-Bank Modules
    //   & Static Call-Site Palettes (run BEFORE heuristic compression/4bpp passes!)
    // =========================================================================
    int staticCodeBytes = 0;
    if (fullStaticPrescan) {
      staticCodeBytes = scanStaticCodeCallGraphAndCallSiteAssets(
          snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, proposeRoutines,
          claimed, routines, found, codecCounts, codecBytes);
    }

    // =========================================================================
    // PASS 5: Pointer-Anchored Commercial SNES Compression Codecs & Raw BRR Pools
    //   - Konami LZKN1 (16-bit header + hybrid RLE/LZSS + 0xFF terminator)
    //   - Square / Quintet length-prefixed sliding-window LZSS
    //   - Nintendo LC_LZ2 / LC_LZ5 & HAL Laboratory (exhal) 0xFF-terminated streams
    //   - 0x30 BIOS RLE (pointer-anchored)
    //   - Generic raw 9-byte S-DSP BRR sample banks
    // =========================================================================
    scanKonamiLzkn1Streams(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, pointerTargetOffsets,
        found, codecCounts, codecBytes);
    scanSquareQuintetLzssStreams(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, pointerTargetOffsets,
        found, codecCounts, codecBytes);
    scanNintendoAndHalLzStreams(
        snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, claimed, pointerTargetOffsets,
        found, codecCounts, codecBytes);
    scanPointerAnchoredRleStreams(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, pointerTargetOffsets, lvSpans, lvNames,
        found, codecCounts, codecBytes);
    scanRawBrrSamplePools(
        snes, kb, rom, byteKind, onlyUnmapped, applyToKb, claimed, found, codecCounts, codecBytes);

    // =========================================================================
    // PASS 6 (Full Static Pre-Scan): Planar 4bpp Tile Sheets, BGR555 Palettes & Pointer Tables
    // =========================================================================
    if (fullStaticPrescan) {
      scanGeneral24BitAndOffsetPointerTables(
          snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, claimed,
          found, codecCounts, codecBytes);
      scanPlanar4bppGraphicsAndPalettes(
          snes, kb, rom, bankSize, byteKind, onlyUnmapped, applyToKb, claimed,
          found, codecCounts, codecBytes);
    }

    // =========================================================================
    // PASS 6: Multi-Word ASCII Dialogue & Engine Script Text Blocks
    // =========================================================================
    int idx = 0;
    while (idx < romSize) {
      if (!claimed[idx] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[idx]))) {
        int runStart = idx;
        while (idx < romSize && !claimed[idx] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[idx]))) {
          idx++;
        }
        int runEnd = idx - 1;
        if (runEnd - runStart + 1 >= 96) {
          scanUnmappedSpanForTextBlocks(
              snes, kb, rom, byteKind, claimed, runStart, runEnd, applyToKb, found, codecCounts, codecBytes);
        }
      } else {
        idx++;
      }
    }

    return new PrescanReport(found, routines, splitTables, codecCounts, codecBytes, staticCodeBytes);
  }

  // ---------------------------------------------------------------------------
  // SNESMOD Soundbank, SPC700 Driver & Raw S-DSP BRR Sample Scanners
  // ---------------------------------------------------------------------------

  private static void scanSnesmodSoundbanks(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int base = 0; base + 0x200 <= romSize; base += bankSize) {
      if (claimed[base]) continue;
      int nSources = readU16LE(rom, base);
      int nModules = readU16LE(rom, base + 2);
      if (nSources < 1 || nSources > 256 || nModules < 1 || nModules > 128) continue;
      int expectedMod0 = 4 + 128 * 3 + nSources * 3;
      int mod0 = readBankRelPtr24(rom, base + 4, bankSize);
      if (mod0 != expectedMod0) continue;

      boolean validMods = true;
      int prevMod = -1;
      for (int m = 0; m < nModules; m++) {
        int mp = readBankRelPtr24(rom, base + 4 + m * 3, bankSize);
        if (mp <= prevMod || base + mp >= romSize) {
          validMods = false;
          break;
        }
        prevMod = mp;
      }
      if (!validMods) continue;

      int srcTableOff = base + 4 + 128 * 3;
      int firstSrcRel = readBankRelPtr24(rom, srcTableOff, bankSize);
      int lastSrcRel = readBankRelPtr24(rom, srcTableOff + (nSources - 1) * 3, bankSize);
      if (firstSrcRel <= prevMod || lastSrcRel < firstSrcRel || base + lastSrcRel + 13 > romSize) continue;

      int modEnd = base + firstSrcRel - 1;
      // Walk final BRR sample (4-byte SNESMOD sample header + 9-byte BRR blocks until end bit)
      int brrPos = base + lastSrcRel + 4;
      int sampleBlocks = 0;
      while (brrPos + 9 <= romSize && sampleBlocks < 4096) {
        int hdr = rom[brrPos] & 0xFF;
        brrPos += 9;
        sampleBlocks++;
        if ((hdr & 1) != 0) break;
      }
      int brrEnd = Math.min(romSize - 1, brrPos - 1);

      if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, base, modEnd, 0.45)) {
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            base, modEnd, "AUDIO_SPC", "SNESMOD Tracker Music (" + nModules + " IT)", "IT_TRACKER",
            "scanned_snesmod_modules",
            "SNESMOD Soundbank Directory & " + nModules + " Impulse Tracker Modules",
            "APU $2140..$2143 -> SPC700 ARAM", null,
            "Mukunda SNESMOD soundbank header (" + nModules + " IT modules, " + nSources + " BRR sources)", false);
      }
      if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, modEnd + 1, brrEnd, 0.45)) {
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            modEnd + 1, brrEnd, "AUDIO_SPC", "SNESMOD BRR Samples (" + nSources + ")", "BRR",
            "scanned_snesmod_brr",
            nSources + " S-DSP BRR ADPCM Instrument Samples",
            "APU $2140..$2143 -> S-DSP Sample RAM", null,
            "SNESMOD ADPCM sample bank (" + nSources + " BRR instruments, 9B/16-sample blocks)", false);
      }
    }
  }

  private static int readBankRelPtr24(byte[] rom, int off, int bankSize) {
    if (off < 0 || off + 3 > rom.length) return -1;
    int addr16 = (rom[off] & 0xFF) | ((rom[off + 1] & 0xFF) << 8);
    int bankDelta = rom[off + 2] & 0xFF;
    if (bankSize == 0x8000) {
      return bankDelta * 0x8000 + (addr16 & 0x7FFF);
    }
    return bankDelta * 0x10000 + addr16;
  }

  private static void scanSpc700Drivers(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 256 <= romSize; p += 16) {
      if (claimed[p] || (onlyUnmapped && !"UNMAPPED".equals(byteKind[p]))) continue;
      // Count SPC700 MOV ($F1..$F7), #imm (8F xx F1..F7) and S-DSP register pair writes (8F reg F2; 8F val F3)
      int spcPortOps = 0;
      int dspPairOps = 0;
      for (int i = p; i + 6 <= Math.min(romSize, p + 128); i++) {
        if ((rom[i] & 0xFF) == 0x8F) {
          int dp = rom[i + 2] & 0xFF;
          if (dp >= 0xF1 && dp <= 0xF7) {
            spcPortOps++;
            if (dp == 0xF2 && (rom[i + 3] & 0xFF) == 0x8F && (rom[i + 5] & 0xFF) == 0xF3) {
              dspPairOps++;
            }
          }
        }
      }
      if (spcPortOps >= 4 && dspPairOps >= 1) {
        // Walk backward to nearest bank boundary or start of driver block (up to 64 bytes back if non-padding)
        int start = p;
        int bankStart = (p / bankSize) * bankSize;
        if (p - bankStart <= 64 && !claimed[bankStart]) {
          start = bankStart;
        }
        // Walk forward until padding run (>= 32 zero/FF bytes), LZ77/LZ4 container, or max 8 KB SPC driver size
        int maxEnd = Math.min(romSize - 1, Math.min(((start / bankSize) + 1) * bankSize - 1, start + 0x2000));
        int end = Math.min(maxEnd, start + 0x0400);
        for (int k = start + 0x0200; k <= maxEnd; k++) {
          if (claimed[k] || "PADDING".equals(byteKind[k]) || "HEADER".equals(byteKind[k])
              || isLz4Magic(rom, k) || matchLz77StreamEnd(rom, k) > 0) {
            end = k - 1;
            break;
          }
          // Check if we hit a 32-byte BGR555 palette right after the SPC700 driver (e.g. $C1:1584 in Skipp)
          if (k - start >= 0x1000 && (k & 3) == 0 && isLikelyBgr555Palette(rom, k, 32)
              && ((rom[k] & 0xFF) == 0x00 && (rom[k + 1] & 0xFF) == 0x00)) {
            // Confirm driver stopped using SPC opcodes in the next 64 bytes
            int futureSpc = 0;
            for (int m = k; m + 3 <= Math.min(romSize, k + 64); m++) {
              if ((rom[m] & 0xFF) == 0x8F && (rom[m + 2] & 0xFF) >= 0xF1 && (rom[m + 2] & 0xFF) <= 0xF7) {
                futureSpc++;
              }
            }
            if (futureSpc == 0) {
              end = k - 1;
              break;
            }
          }
          end = k;
        }
        if (end - start + 1 >= 256 && (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, start, end, 0.5))) {
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              start, end, "AUDIO_SPC", "SPC700 Audio Driver", null, "scanned_spc700_driver",
              "SPC700 Sound Driver Binary (" + (end - start + 1) + "B)",
              "APU $2140..$2143 -> SPC700 ARAM", null,
              "Uncompressed Sony SPC700 audio & S-DSP driver binary", false);
          p = end;
        }
      }
    }
  }

  private static void scanRawBrrSamplePools(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 270 <= romSize; p++) {
      if (claimed[p] || (onlyUnmapped && !"UNMAPPED".equals(byteKind[p]))) continue;
      int cur = p;
      int sampleCount = 0;
      int totalBlocks = 0;
      while (cur + 18 <= romSize && !claimed[cur] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[cur]))) {
        int sEnd = matchSingleBrrSample(rom, cur, claimed);
        if (sEnd < 0) break;
        int blocks = (sEnd - cur + 1) / 9;
        sampleCount++;
        totalBlocks += blocks;
        cur = sEnd + 1;
      }
      int byteLen = cur - p;
      if (sampleCount >= 5 && totalBlocks >= 32 && byteLen >= 288) {
        int endOff = cur - 1;
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            p, endOff, "AUDIO_SPC", "S-DSP BRR Sample Bank (" + sampleCount + " samples)", "BRR",
            "scanned_brr_bank",
            "S-DSP BRR ADPCM Sample Pool (" + sampleCount + " samples, " + totalBlocks + " blocks)",
            "APU $2140..$2143 -> S-DSP Sample RAM", null,
            "Contiguous 9-byte SNES S-DSP BRR ADPCM instrument samples (range<=12, end-bit terminated)", true);
        p = endOff;
      }
    }
  }

  private static int matchSingleBrrSample(byte[] rom, int start, boolean[] claimed) {
    int pos = start;
    int blocks = 0;
    int nonTrivialBytes = 0;
    while (pos + 9 <= rom.length && !claimed[pos] && blocks < 720) {
      int hdr = rom[pos] & 0xFF;
      int range = hdr >>> 4;
      boolean endBit = (hdr & 0x01) != 0;
      boolean loopBit = (hdr & 0x02) != 0;
      // Valid S-DSP BRR range is 0..12; first block typically uses filter 0 (hdr & 0x0C == 0) or small range
      if (range > 12) return -1;
      if (!endBit && loopBit && blocks == 0 && (hdr & 0x0C) != 0) return -1;
      for (int i = 1; i < 9; i++) {
        int b = rom[pos + i] & 0xFF;
        if (b != 0x00 && b != 0xFF) nonTrivialBytes++;
      }
      pos += 9;
      blocks++;
      if (endBit) {
        if (blocks >= 2 && nonTrivialBytes >= blocks * 3) {
          return pos - 1;
        }
        return -1;
      }
    }
    return -1;
  }

  // ---------------------------------------------------------------------------
  // Multi-Codec SNES Compression Scanners
  // ---------------------------------------------------------------------------

  private static void scanLz77Streams(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<int[]> lvSpans,
      List<String> lvNames,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 32 <= romSize; p++) {
      if (claimed[p]) continue;
      if ((rom[p] & 0xFF) == 0x10) {
        int endExcl = matchLz77StreamEnd(rom, p);
        if (endExcl > 0 && (endExcl - p) >= 32) {
          int endOff = endExcl - 1;
          int ulen = (rom[p + 1] & 0xFF) | ((rom[p + 2] & 0xFF) << 8) | ((rom[p + 3] & 0xFF) << 16);
          if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, p, endOff, 0.45)) {
            boolean isTilemap = isTilemapSizedPayload(ulen, decompressLz77(rom, p, ulen));
            String kind = isTilemap ? "COMPRESSED_TILEMAP" : "COMPRESSED_GFX";
            String label = isTilemap ? "Compressed LZ77 Tilemap" : "Compressed LZ77 GFX";
            String refFrom = findFirst24BitPointerRef(snes, rom, p, lvSpans, lvNames)[0];
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                p, endOff, kind, label, "LZ77", isTilemap ? "scanned_lz77_tilemap" : "scanned_lz77_gfx",
                "LZ77 " + (isTilemap ? "Tilemap" : "4bpp/2bpp GFX") + " [" + ulen + "B raw]",
                "VRAM ($2118)", refFrom,
                "0x10 LZ77 compressed stream (" + (endOff - p + 1) + "B -> " + ulen + "B)", false);
          }
          p = endOff;
        }
      }
    }
  }

  private static void scanPointerAnchoredRleStreams(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      Set<Integer> pointerTargets,
      List<int[]> lvSpans,
      List<String> lvNames,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p : pointerTargets) {
      if (p < 0 || p + 32 > romSize || claimed[p]) continue;
      if ((rom[p] & 0xFF) == 0x30) {
        int endExcl = matchBiosRleStreamEnd(rom, p);
        if (endExcl > 0 && (endExcl - p) >= 32) {
          int endOff = endExcl - 1;
          int ulen = (rom[p + 1] & 0xFF) | ((rom[p + 2] & 0xFF) << 8) | ((rom[p + 3] & 0xFF) << 16);
          if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, p, endOff, 0.5)) {
            String refFrom = findFirst24BitPointerRef(snes, rom, p, lvSpans, lvNames)[0];
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                p, endOff, "COMPRESSED_GFX", "Compressed RLE Asset", "RLE", "scanned_rle_asset",
                "0x30 RLE Stream [" + ulen + "B raw]", "WRAM / VRAM", refFrom,
                "0x30 RLE compressed stream (" + (endOff - p + 1) + "B -> " + ulen + "B)", true);
          }
        }
      }
    }
  }

  public static int matchLz77StreamEnd(byte[] rom, int off) {
    if (off < 0 || off + 8 >= rom.length || (rom[off] & 0xFF) != 0x10) return -1;
    int ulen = (rom[off + 1] & 0xFF) | ((rom[off + 2] & 0xFF) << 8) | ((rom[off + 3] & 0xFF) << 16);
    if (ulen < 32 || ulen > 0x10000 || (ulen & 1) != 0) return -1;
    int p = off + 4;
    int out = 0;
    int backrefs = 0;
    while (out < ulen && p < rom.length) {
      int flags = rom[p++] & 0xFF;
      for (int bit = 7; bit >= 0; bit--) {
        if (out >= ulen) break;
        if ((flags & (1 << bit)) != 0) {
          if (p + 1 >= rom.length) return -1;
          int b1 = rom[p] & 0xFF;
          int b2 = rom[p + 1] & 0xFF;
          p += 2;
          int disp = (((b1 & 0x0F) << 8) | b2) + 1;
          int length = (b1 >>> 4) + 3;
          if (disp > out) return -1;
          out += length;
          backrefs++;
        } else {
          if (p >= rom.length) return -1;
          p++;
          out++;
        }
      }
    }
    int compLen = p - off;
    if (out != ulen || backrefs < 2 || compLen > (ulen * 9) / 8 + 16) return -1;
    return p;
  }

  private static byte[] decompressLz77(byte[] rom, int off, int ulen) {
    byte[] dst = new byte[ulen];
    int p = off + 4;
    int out = 0;
    while (out < ulen && p < rom.length) {
      int flags = rom[p++] & 0xFF;
      for (int bit = 7; bit >= 0 && out < ulen; bit--) {
        if ((flags & (1 << bit)) != 0) {
          if (p + 1 >= rom.length) return dst;
          int b1 = rom[p++] & 0xFF;
          int b2 = rom[p++] & 0xFF;
          int disp = (((b1 & 0x0F) << 8) | b2) + 1;
          int length = (b1 >>> 4) + 3;
          for (int k = 0; k < length && out < ulen; k++) {
            dst[out] = dst[Math.max(0, out - disp)];
            out++;
          }
        } else if (p < rom.length) {
          dst[out++] = rom[p++];
        }
      }
    }
    return dst;
  }

  private static int matchBiosRleStreamEnd(byte[] rom, int off) {
    if (off < 0 || off + 8 >= rom.length || (rom[off] & 0xFF) != 0x30) return -1;
    int ulen = (rom[off + 1] & 0xFF) | ((rom[off + 2] & 0xFF) << 8) | ((rom[off + 3] & 0xFF) << 16);
    if (ulen < 128 || ulen > 0x10000 || (ulen & 31) != 0) return -1;
    int p = off + 4;
    int out = 0;
    int rleRuns = 0;
    while (out < ulen && p < rom.length) {
      int hdr = rom[p++] & 0xFF;
      if ((hdr & 0x80) != 0) {
        int len = (hdr & 0x7F) + 3;
        if (p >= rom.length) return -1;
        p++;
        out += len;
        rleRuns++;
      } else {
        int len = (hdr & 0x7F) + 1;
        if (p + len > rom.length) return -1;
        p += len;
        out += len;
      }
    }
    int compLen = p - off;
    return (out == ulen && rleRuns >= 4 && compLen <= (ulen * 4) / 5) ? p : -1;
  }

  /**
   * Konami LZKN1 hybrid RLE + LZSS scanner:
   * 16-bit LE header gives exact compressed byte length (hdr &amp; 0x7FFF), stream must end on 0xFF at
   * {@code start + compLen - 1}.
   */
  private static void scanKonamiLzkn1Streams(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      Set<Integer> pointerTargets,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 64 <= romSize; p += 2) {
      if (claimed[p] || (onlyUnmapped && !isStartEligible(byteKind, p))) continue;
      int hdr = readU16LE(rom, p);
      int compLen = hdr & 0x7FFF;
      if (compLen < 48 || compLen > 0x4000 || p + compLen > romSize) continue;
      if ((rom[p + compLen - 1] & 0xFF) != 0xFF) continue;

      int pos = p + 2;
      int targetEnd = p + compLen - 1;
      int out = 0;
      int cmds = 0;
      int nonLit = 0;
      boolean ok = true;
      while (pos < targetEnd && out <= 0x10000) {
        int c = rom[pos++] & 0xFF;
        if (c == 0xFF) {
          ok = false; // premature terminator before exact compLen
          break;
        }
        cmds++;
        if (c < 0x80) {
          // 2-byte sliding-window backref
          if (pos >= targetEnd) { ok = false; break; }
          int b2 = rom[pos++] & 0xFF;
          int len = ((c >>> 2) & 0x1F) + 2;
          int disp = ((c & 0x03) << 8) | b2;
          if (disp == 0 || disp > out) { ok = false; break; }
          out += len;
          nonLit++;
        } else if (c < 0xA0) {
          int len = c - 0x80;
          if (len == 0 || pos + len > targetEnd) { ok = false; break; }
          pos += len;
          out += len;
        } else if (c >= 0xC0 && c < 0xE0) {
          out += (c - 0xC0) + 2;
          nonLit++;
        } else if (c >= 0xE0) {
          if (pos >= targetEnd) { ok = false; break; }
          pos++;
          out += (c - 0xE0) + 2;
          nonLit++;
        } else {
          ok = false;
          break;
        }
      }
      if (ok && pos == targetEnd && cmds >= 6 && nonLit >= 3 && out >= 128 && compLen < (out * 7) / 8
          && (pointerTargets.contains(p) || (out & 31) == 0)) {
        int endOff = p + compLen - 1;
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            p, endOff, "COMPRESSED_GFX", "Compressed Konami LZKN1", "KONAMI_LZ", "scanned_konami_lz",
            "Konami LZKN1 Stream [" + out + "B raw]", "WRAM / VRAM", null,
            "Konami 16-bit length-headered hybrid RLE+LZSS stream (" + compLen + "B -> " + out + "B)", true);
        p = endOff;
      }
    }
  }

  /**
   * Square (FF5/FF6/Chrono Trigger) &amp; Quintet length-prefixed sliding-window LZSS scanner:
   * 16-bit LE uncompressed length header + LSB-first 8-bit flag byte (1=literal, 0=2-byte ring backref).
   */
  private static void scanSquareQuintetLzssStreams(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      Set<Integer> pointerTargets,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 64 <= romSize; p++) {
      if (claimed[p] || (onlyUnmapped && !isStartEligible(byteKind, p))) continue;
      boolean isPtr = pointerTargets.contains(p);
      if (!isPtr && (p & 15) != 0) continue;
      int ulen = readU16LE(rom, p);
      if (ulen < 256 || ulen > 0x8000 || (ulen & 31) != 0) continue;

      int pos = p + 2;
      int out = 0;
      int backrefs = 0;
      boolean ok = true;
      while (out < ulen && pos < romSize) {
        if (claimed[pos]) { ok = false; break; }
        int flags = rom[pos++] & 0xFF;
        for (int bit = 0; bit < 8 && out < ulen; bit++) {
          if ((flags & (1 << bit)) != 0) {
            if (pos >= romSize) { ok = false; break; }
            pos++;
            out++;
          } else {
            if (pos + 1 >= romSize) { ok = false; break; }
            int b1 = rom[pos++] & 0xFF;
            int b2 = rom[pos++] & 0xFF;
            int len = (b2 & 0x1F) + 3;
            int winOff = b1 | ((b2 & 0xE0) << 3);
            // Square 2KB ring buffer starts at 0x07DE (or 0); require plausible backreference
            int rel = ((out + 0x7DE) - winOff) & 0x7FF;
            if (rel == 0 && out == 0) { ok = false; break; }
            if (rel > out + 32) { ok = false; break; }
            out += len;
            backrefs++;
          }
        }
        if (!ok || (pos - p) >= ulen) { ok = false; break; }
      }
      int compLen = pos - p;
      if (ok && out == ulen && backrefs >= 6 && compLen >= 64 && compLen <= (ulen * 4) / 5
          && (isPtr || ulen >= 512)) {
        int endOff = pos - 1;
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            p, endOff, "COMPRESSED_GFX", "Compressed Square LZSS", "SQUARE_LZSS", "scanned_square_lzss",
            "Square 2KB-Window LZSS [" + ulen + "B raw]", "WRAM Decompression Buffer", null,
            "16-bit length-prefixed LSB-flag LZSS stream (" + compLen + "B -> " + ulen + "B)", true);
        p = endOff;
      }
    }
  }

  /**
   * Nintendo LC_LZ2 / LC_LZ5 (Super Mario World, Zelda: ALTTP, Super Mario Kart, Yoshi's Island,
   * Super Metroid) &amp; HAL Laboratory (exhal: Kirby, EarthBound) 0xFF-terminated command stream scanner.
   */
  private static void scanNintendoAndHalLzStreams(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      Set<Integer> pointerTargets,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    for (int p = 0; p + 48 <= romSize; p++) {
      if (claimed[p] || (onlyUnmapped && !isStartEligible(byteKind, p))) continue;
      boolean isPtr = pointerTargets.contains(p);
      boolean isBankBoundary = (p % bankSize == 0);
      if (!isPtr && !isBankBoundary) continue;

      // Test Variant 1: LC_LZ2 / HAL (Big-Endian 16-bit repeat offsets, commands 0..6 + extended 7)
      int[] lz2 = tryWalkNintendoOrHalLz(rom, p, claimed, false);
      // Test Variant 2: LC_LZ5 (Little-Endian 16-bit repeat, 5=XOR repeat, 6=Negative 8-bit offset)
      int[] lz5 = tryWalkNintendoOrHalLz(rom, p, claimed, true);

      int[] best = null;
      String codecTag = null;
      String codecLabel = null;
      if (lz2 != null && (lz5 == null || lz2[1] >= lz5[1])) {
        best = lz2;
        codecTag = lz2[2] > 0 ? "HAL_LZ" : "LC_LZ2";
        codecLabel = lz2[2] > 0 ? "Compressed HAL (exhal) Stream" : "Compressed Nintendo LC_LZ2";
      } else if (lz5 != null) {
        best = lz5;
        codecTag = "LC_LZ5";
        codecLabel = "Compressed Nintendo LC_LZ5";
      }

      if (best != null) {
        int endOff = best[0];
        int ulen = best[1];
        int compLen = endOff - p + 1;
        boolean standardPpuMultiple = isStandardSnesAssetSize(ulen);
        if (isPtr || standardPpuMultiple) {
          String kind = (ulen == 1792 || ulen == 2048) ? "COMPRESSED_TILEMAP" : "COMPRESSED_GFX";
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              p, endOff, kind, codecLabel, codecTag, "scanned_nintendo_lz",
              codecTag + " Stream [" + ulen + "B raw]", "WRAM -> VRAM", null,
              codecLabel + " 0xFF-terminated stream (" + compLen + "B -> " + ulen + "B)", true);
          p = endOff;
        }
      }
    }
  }

  /**
   * Walks a candidate Nintendo LC_LZ2/HAL or LC_LZ5 stream starting at {@code start}.
   * Returns {@code int[]{endOffInclusive, uncompressedLen, usedHalModes}} or {@code null}.
   */
  public static int[] tryWalkNintendoOrHalLz(byte[] rom, int start, boolean[] claimed, boolean lcLz5) {
    int pos = start;
    int out = 0;
    int cmds = 0;
    int nonLit = 0;
    int halCmds = 0;
    while (pos < rom.length && out <= 0x10000) {
      if (claimed != null && claimed[pos]) return null;
      int hdr = rom[pos++] & 0xFF;
      if (hdr == 0xFF) {
        int compLen = pos - start;
        if (cmds >= 5 && nonLit >= 2 && compLen >= 40 && out >= 128 && compLen <= (out * 7) / 8) {
          return new int[] {pos - 1, out, halCmds};
        }
        return null;
      }
      int cmd;
      int len;
      if ((hdr & 0xE0) == 0xE0) {
        if (pos >= rom.length) return null;
        int b2 = rom[pos++] & 0xFF;
        cmd = (hdr >>> 2) & 0x07;
        len = (((hdr & 0x03) << 8) | b2) + 1;
      } else {
        cmd = (hdr >>> 5) & 0x07;
        len = (hdr & 0x1F) + 1;
      }
      cmds++;
      switch (cmd) {
        case 0 -> { // Direct literal copy
          if (pos + len > rom.length) return null;
          pos += len;
          out += len;
        }
        case 1, 3 -> { // Byte fill / Increasing fill
          if (pos >= rom.length) return null;
          pos += 1;
          out += len;
          nonLit++;
        }
        case 2 -> { // Word fill
          if (pos + 1 >= rom.length) return null;
          pos += 2;
          out += len;
          nonLit++;
        }
        case 4 -> { // Repeat from output buffer (BE16 in LC_LZ2/HAL, LE16 in LC_LZ5)
          if (pos + 1 >= rom.length) return null;
          int b1 = rom[pos++] & 0xFF;
          int b2 = rom[pos++] & 0xFF;
          int src = lcLz5 ? (b1 | (b2 << 8)) : ((b1 << 8) | b2);
          if (src >= out) return null;
          out += len;
          nonLit++;
        }
        case 5 -> {
          if (pos + 1 >= rom.length) return null;
          int b1 = rom[pos++] & 0xFF;
          int b2 = rom[pos++] & 0xFF;
          int src = lcLz5 ? (b1 | (b2 << 8)) : ((b1 << 8) | b2);
          if (src >= out) return null;
          if (!lcLz5) halCmds++;
          out += len;
          nonLit++;
        }
        case 6 -> {
          if (lcLz5) { // LC_LZ5: 1-byte negative relative offset
            if (pos >= rom.length) return null;
            int rel = rom[pos++] & 0xFF;
            if (rel == 0 || rel > out) return null;
          } else { // HAL: 2-byte big-endian backward copy
            if (pos + 1 >= rom.length) return null;
            int b1 = rom[pos++] & 0xFF;
            int b2 = rom[pos++] & 0xFF;
            int src = (b1 << 8) | b2;
            if (src >= out || src + 1 < len) return null;
            halCmds++;
          }
          out += len;
          nonLit++;
        }
        default -> {
          return null;
        }
      }
    }
    return null;
  }

  private static boolean isStandardSnesAssetSize(int ulen) {
    return ulen == 256 || ulen == 512 || ulen == 768 || ulen == 1024 || ulen == 1536
        || ulen == 1792 || ulen == 2048 || ulen == 3072 || ulen == 4096
        || ulen == 6144 || ulen == 8192 || ulen == 12288 || ulen == 16384 || ulen == 32768;
  }

  private static boolean isTilemapSizedPayload(int ulen, byte[] data) {
    if (ulen != 1792 && ulen != 2048 && ulen != 4096) return false;
    if (data == null || data.length < 64) return false;
    // Check sequential tilemap or SNES nametable word regularity (high byte attribute consistency)
    if (data[0] == 0 && data[1] == 0 && data[2] == 1 && data[3] == 0 && data[4] == 2 && data[5] == 0) {
      return true;
    }
    int validAttrs = 0;
    Set<Integer> distinctHi = new HashSet<>();
    int words = Math.min(ulen / 2, 512);
    for (int i = 0; i < words; i++) {
      int hi = data[i * 2 + 1] & 0xFF;
      distinctHi.add(hi);
      if ((hi & 0x1C) <= 0x1C) validAttrs++;
    }
    return validAttrs == words && distinctHi.size() <= 20;
  }

  // ---------------------------------------------------------------------------
  // Split 24-Bit Pointer Tables & Sibling Stage Pack Propagation
  // ---------------------------------------------------------------------------

  /**
   * Detects the canonical 65C816 split 24-bit pointer table idiom:
   * {@code LDA/LDY table_lo,X/Y -> STA dp; LDA table_hi,X/Y -> STA dp+1; LDA table_bank,X/Y -> STA dp+2}
   * where {@code table_hi - table_lo == table_bank - table_hi == N} ({@code 2 <= N <= 128}).
   */
  public static List<SplitPointerTable> detectSplit24BitPointerTables(Snes snes, byte[] rom, int bankSize) {
    List<SplitPointerTable> out = new ArrayList<>();
    int numBanks = (rom.length + bankSize - 1) / bankSize;
    for (int bIdx = 0; bIdx < numBanks; bIdx++) {
      int bStart = bIdx * bankSize;
      int bEnd = Math.min(rom.length, bStart + bankSize);
      int cpuBank = (snes.cart.romOffsetToCpuAddress(bStart) >>> 16) & 0xFF;
      for (int p = bStart; p + 15 <= bEnd; p++) {
        int op1 = rom[p] & 0xFF;
        if (op1 != 0xB9 && op1 != 0xBD) continue; // LDA abs,Y or LDA abs,X
        if ((rom[p + 3] & 0xFF) != 0x85) continue; // STA dp
        int dp0 = rom[p + 4] & 0xFF;
        if ((rom[p + 5] & 0xFF) != op1 || (rom[p + 8] & 0xFF) != 0x85 || (rom[p + 9] & 0xFF) != dp0 + 1) {
          continue;
        }
        if ((rom[p + 10] & 0xFF) != op1 || (rom[p + 13] & 0xFF) != 0x85 || (rom[p + 14] & 0xFF) != dp0 + 2) {
          continue;
        }
        int a1 = readU16LE(rom, p + 1);
        int a2 = readU16LE(rom, p + 6);
        int a3 = readU16LE(rom, p + 11);
        int count = a2 - a1;
        if (count < 2 || count > 128 || (a3 - a2) != count) continue;

        int loOff = snes.cart.toRomOffset(cpuBank, a1);
        int hiOff = snes.cart.toRomOffset(cpuBank, a2);
        int bkOff = snes.cart.toRomOffset(cpuBank, a3);
        if (loOff < 0 || hiOff < 0 || bkOff < 0 || bkOff + count > rom.length) continue;

        int[] cpuTargets = new int[count];
        int[] romTargets = new int[count];
        int valid = 0;
        for (int i = 0; i < count; i++) {
          int lo = rom[loOff + i] & 0xFF;
          int hi = rom[hiOff + i] & 0xFF;
          int bk = rom[bkOff + i] & 0xFF;
          int tCpu = (bk << 16) | (hi << 8) | lo;
          int tRom = snes.cart.toRomOffset(bk, (hi << 8) | lo);
          cpuTargets[i] = tCpu;
          romTargets[i] = tRom;
          if (tRom >= 0 && tRom < rom.length) valid++;
        }
        if (valid == count) {
          int codePc24 = snes.cart.romOffsetToCpuAddress(p);
          out.add(new SplitPointerTable(codePc24, loOff, count, cpuTargets, romTargets));
        }
      }
    }
    return out;
  }

  private static void scanStructuredStagePointerPacks(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<SplitPointerTable> splitTables,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    for (SplitPointerTable spt : splitTables) {
      String refFrom = String.format("%02X:%04X", (spt.codePc24() >>> 16) & 0xFF, spt.codePc24() & 0xFFFF);
      // Mark the 3*N-byte split pointer table itself
      int tblEnd = spt.loTableOff() + spt.count() * 3 - 1;
      if (!claimed[spt.loTableOff()] && (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, spt.loTableOff(), tblEnd, 0.4))) {
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            spt.loTableOff(), tblEnd, "POINTER_TABLE", "Split 24-Bit Stage/Asset Pointer Table", null,
            "scanned_split_ptr_table",
            "Split 24-Bit Pointer Table (" + spt.count() + " entries)", "CPU Indirect [dp],Y", refFrom,
            "Split lo[" + spt.count() + "]/hi[" + spt.count() + "]/bank[" + spt.count() + "] pointer table", true);
      }

      // Check if targets match 16KB+ structured stage packs ([0x2000 tilemap + 0x2000 grid + header/entities])
      int stageMatches = 0;
      for (int ro : spt.targetRomOff()) {
        if (ro >= 0 && ro + 0x4006 <= rom.length) {
          int w = rom[ro + 0x4000] & 0xFF;
          int h = rom[ro + 0x4001] & 0xFF;
          int nEnt = rom[ro + 0x4005] & 0xFF;
          if (w >= 12 && w <= 128 && h >= 12 && h <= 128 && nEnt <= 64
              && ro + 0x4006 + nEnt * 8 <= rom.length) {
            stageMatches++;
          }
        }
      }
      if (stageMatches >= Math.max(2, (spt.count() * 2) / 3)) {
        for (int idx = 0; idx < spt.count(); idx++) {
          int ro = spt.targetRomOff()[idx];
          if (ro < 0 || ro + 0x4006 > rom.length) continue;
          int w = rom[ro + 0x4000] & 0xFF;
          int h = rom[ro + 0x4001] & 0xFF;
          int nEnt = rom[ro + 0x4005] & 0xFF;
          int entEnd = Math.min(rom.length - 1, ro + 0x4006 + nEnt * 8 - 1);
          String stgName = "Stage " + (idx + 1) + " (" + w + "x" + h + ")";

          if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, ro, ro + 0x1FFF, 0.45)) {
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                ro, ro + 0x1FFF, "TILEMAP", "Stage BG1/BG2 Tilemap", null, "scanned_stage_tilemap",
                stgName + " BG1+BG2 Tilemaps", "VRAM BG1/BG2", refFrom,
                "Propagated via " + spt.count() + "-entry stage pointer table", false);
          }
          if (!onlyUnmapped || canUpgradeOrMapSpanIncludingZeroRuns(byteKind, ro + 0x2000, ro + 0x3FFF, 0.45)) {
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                ro + 0x2000, ro + 0x3FFF, "LEVEL_DATA", "Stage Collision & Conveyor Map", null,
                "scanned_stage_grid",
                stgName + " Collision & Attribute Grids", "WRAM Map Grid", refFrom,
                "8KB stage collision & tile-attribute grid propagated from stage pointer table", false);
          }
          if (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, ro + 0x4000, entEnd, 0.45)) {
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                ro + 0x4000, entEnd, "LEVEL_DATA", "Stage Header & Entities", null,
                "scanned_stage_entities",
                stgName + " Header & " + nEnt + " Entity Spawns", "WRAM Entity Table", refFrom,
                "Stage dimensions (" + w + "x" + h + ") & " + nEnt + " entity records", false);
          }
        }
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Static 65C816 Control-Flow, Subroutine Fingerprinting & Call-Site Asset Scan
  // ---------------------------------------------------------------------------

  private record CodeState(int pc24, boolean m8, boolean x8, int entryPc24) {}

  private static int scanStaticCodeCallGraphAndCallSiteAssets(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean proposeRoutines,
      boolean[] claimed,
      List<RoutineCandidate> routinesOut,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    boolean[] staticCode = new boolean[romSize];
    Set<Long> visitedStates = new HashSet<>();
    Deque<CodeState> queue = new ArrayDeque<>();
    Set<Integer> routineEntries = new LinkedHashSet<>();
    Map<Integer, String> vectorLabels = new LinkedHashMap<>();

    CartHeader h = snes.cart.header;
    int[][] seeds = {
      {h.resetVector, 1, 1},
      {h.nmiVectorNative, 1, 1},
      {h.irqVectorNative, 1, 1},
      {h.nmiVectorEmu, 1, 1},
      {h.irqVectorEmu, 1, 1}
    };
    String[] seedNames = {
      "reset_boot_entry", "vblank_nmi_handler", "irq_handler", "emu_nmi_handler", "emu_irq_brk_handler"
    };
    for (int i = 0; i < seeds.length; i++) {
      int vec16 = seeds[i][0] & 0xFFFF;
      if (vec16 == 0x0000 || vec16 == 0xFFFF) continue;
      int ro = snes.cart.toRomOffset(0x00, vec16);
      if (ro >= 0 && ro < romSize && !claimed[ro]) {
        int canonicalPc24 = snes.cart.romOffsetToCpuAddress(ro);
        queue.add(new CodeState(canonicalPc24, true, true, canonicalPc24));
        routineEntries.add(canonicalPc24);
        vectorLabels.putIfAbsent(canonicalPc24, seedNames[i]);
      }
    }

    // Also seed cross-bank JSL (0x22) / JML (0x5C) targets found in Bank 0 code regions (e.g. state-dispatched modules)
    int bank0End = Math.min(romSize, bankSize);
    for (int p = 0; p + 4 <= bank0End; p++) {
      if (claimed[p] || "PADDING".equals(byteKind[p]) || "HEADER".equals(byteKind[p])) continue;
      int op = rom[p] & 0xFF;
      if (op == 0x22 || op == 0x5C) {
        int tgt16 = readU16LE(rom, p + 1);
        int tbk = rom[p + 3] & 0xFF;
        int tro = snes.cart.toRomOffset(tbk, tgt16);
        if (tro >= bankSize && tro + 32 < romSize && !claimed[tro] && looksLikeValid65816Entry(snes, rom, tbk, tgt16)) {
          int canonTarget = snes.cart.romOffsetToCpuAddress(tro);
          queue.add(new CodeState(canonTarget, true, true, canonTarget));
          queue.add(new CodeState((tbk << 16) | tgt16, true, true, canonTarget));
          routineEntries.add(canonTarget);
          // Also seed the Bank 0 caller site's enclosing block
          int callerCanon = snes.cart.romOffsetToCpuAddress(p);
          queue.add(new CodeState(callerCanon, true, true, callerCanon));
        }
      }
    }

    while (!queue.isEmpty() && visitedStates.size() < 40000) {
      CodeState st = queue.poll();
      int bank = (st.pc24() >>> 16) & 0xFF;
      int pc = st.pc24() & 0xFFFF;
      boolean m8 = st.m8();
      boolean x8 = st.x8();
      long key = (((long) (st.pc24() & 0xFFFFFF)) << 2) | (m8 ? 2L : 0L) | (x8 ? 1L : 0L);
      if (!visitedStates.add(key)) continue;

      for (int steps = 0; steps < 256; steps++) {
        int ro = snes.cart.toRomOffset(bank, pc);
        if (ro < 0 || ro >= romSize || claimed[ro] || "HEADER".equals(byteKind[ro])) break;
        int op = rom[ro] & 0xFF;
        int len = Disassembler.instructionLength(op, m8, x8);
        if (ro + len > romSize) break;
        for (int b = 0; b < len; b++) {
          int bo = snes.cart.toRomOffset(bank, (pc + b) & 0xFFFF);
          if (bo >= 0 && bo < romSize && !claimed[bo]) {
            staticCode[bo] = true;
          }
        }

        // Track M/X flag changes
        if (op == 0xC2 && ro + 1 < romSize) { // REP #imm
          int imm = rom[ro + 1] & 0xFF;
          if ((imm & 0x20) != 0) m8 = false;
          if ((imm & 0x10) != 0) x8 = false;
        } else if (op == 0xE2 && ro + 1 < romSize) { // SEP #imm
          int imm = rom[ro + 1] & 0xFF;
          if ((imm & 0x20) != 0) m8 = true;
          if ((imm & 0x10) != 0) x8 = true;
        }

        int nextPc = (pc + len) & 0xFFFF;
        // Control-flow transfers
        if (op == 0x60 || op == 0x6B || op == 0x40 || op == 0x00 || op == 0xDB || op == 0xCB) {
          break; // RTS, RTL, RTI, BRK, STP, WAI
        } else if (op == 0x4C) { // JMP abs
          int tgt = readU16LE(rom, ro + 1);
          queue.add(new CodeState((bank << 16) | tgt, m8, x8, st.entryPc24()));
          break;
        } else if (op == 0x5C) { // JML long
          int tgt = readU16LE(rom, ro + 1);
          int tbk = rom[ro + 3] & 0xFF;
          int tpc24 = (tbk << 16) | tgt;
          routineEntries.add(tpc24);
          queue.add(new CodeState(tpc24, m8, x8, tpc24));
          break;
        } else if (op == 0x80 || op == 0x82) { // BRA / BRL
          int rel = (op == 0x80) ? rom[ro + 1] : (short) readU16LE(rom, ro + 1);
          queue.add(new CodeState((bank << 16) | ((nextPc + rel) & 0xFFFF), m8, x8, st.entryPc24()));
          break;
        } else if (op == 0x10 || op == 0x30 || op == 0x50 || op == 0x70
            || op == 0x90 || op == 0xB0 || op == 0xD0 || op == 0xF0) {
          int rel = rom[ro + 1];
          queue.add(new CodeState((bank << 16) | ((nextPc + rel) & 0xFFFF), m8, x8, st.entryPc24()));
          pc = nextPc;
        } else if (op == 0x20) { // JSR abs
          int tgt = readU16LE(rom, ro + 1);
          int tpc24 = (bank << 16) | tgt;
          routineEntries.add(tpc24);
          queue.add(new CodeState(tpc24, m8, x8, tpc24));
          pc = nextPc;
        } else if (op == 0x22) { // JSL long
          int tgt = readU16LE(rom, ro + 1);
          int tbk = rom[ro + 3] & 0xFF;
          int tpc24 = (tbk << 16) | tgt;
          routineEntries.add(tpc24);
          queue.add(new CodeState(tpc24, m8, x8, tpc24));
          pc = nextPc;
        } else if (op == 0x7C || op == 0xFC) { // JMP (abs,X) / JSR (abs,X)
          int tblAddr = readU16LE(rom, ro + 1);
          int tblOff = snes.cart.toRomOffset(bank, tblAddr);
          if (tblOff >= 0) {
            for (int e = 0; e < 24 && tblOff + e * 2 + 2 <= romSize; e++) {
              int dest16 = readU16LE(rom, tblOff + e * 2);
              int destOff = snes.cart.toRomOffset(bank, dest16);
              if (destOff < 0 || destOff >= romSize || claimed[destOff] || !isPlausibleOpcodeStart(rom[destOff] & 0xFF)) {
                break;
              }
              int jpc24 = (bank << 16) | dest16;
              routineEntries.add(jpc24);
              queue.add(new CodeState(jpc24, m8, x8, jpc24));
            }
          }
          if (op == 0x7C) break;
          pc = nextPc;
        } else if (op == 0x6C || op == 0xDC) { // JMP (abs) / JML [abs]
          break;
        } else {
          pc = nextPc;
        }
      }
    }

    // Fingerprint discovered subroutines by hardware register interactions
    int cgramHelperPc16 = -1;
    int cgramHelperBank = -1;
    int dmaVramHelperPc16 = -1;
    int dmaVramHelperBank = -1;
    for (int entryPc24 : routineEntries) {
      int bk = (entryPc24 >>> 16) & 0xFF;
      int p16 = entryPc24 & 0xFFFF;
      int ro = snes.cart.toRomOffset(bk, p16);
      if (ro < 0 || ro + 6 > romSize) continue;
      int span = Math.min(romSize - ro, 220);
      boolean writes420B = false;
      boolean writes2118 = false;
      boolean writes2122 = false;
      boolean writes2140 = false;
      boolean writes2180Dma = false;
      boolean readsJoy = false;
      for (int i = 0; i + 2 < span; i++) {
        int b0 = rom[ro + i] & 0xFF;
        if (b0 == 0x60 || b0 == 0x6B || b0 == 0x40) {
          if (i >= 10) break;
        }
        if (b0 == 0x8D || b0 == 0x8E || b0 == 0x8C || b0 == 0x9C) { // STA/STX/STY/STZ abs
          int hw = readU16LE(rom, ro + i + 1);
          if (hw == 0x420B) writes420B = true;
          else if (hw == 0x2118 || hw == 0x2119) writes2118 = true;
          else if (hw == 0x2122) writes2122 = true;
          else if (hw >= 0x2140 && hw <= 0x2143) writes2140 = true;
          else if ((hw & 0xFF0F) == 0x4301 && i >= 2 && (rom[ro + i - 1] & 0xFF) == 0x80) writes2180Dma = true;
        } else if (b0 == 0xAD) { // LDA abs
          int hw = readU16LE(rom, ro + i + 1);
          if (hw == 0x4016 || (hw >= 0x4218 && hw <= 0x421F)) readsJoy = true;
        }
      }

      String vecName = vectorLabels.get(entryPc24);
      String rName = vecName;
      String rRole = vecName != null ? "vector_entry" : null;
      String rSum = null;
      if (writes2140) {
        rName = vecName != null ? vecName : String.format("apu_spc_upload_%04x", p16);
        rRole = "audio_driver";
        rSum = "SPC700 APU port ($2140..$2143) driver / soundbank transfer routine";
      } else if (writes420B && writes2180Dma) {
        rName = String.format("dma_wram_transfer_%04x", p16);
        rRole = "dma_helper";
        rSum = "Hardware DMA transfer helper targeting WRAM ($2180 WMDATA)";
      } else if (writes420B) {
        rName = vecName != null ? vecName : String.format("dma_transfer_helper_%04x", p16);
        rRole = "dma_helper";
        rSum = "Hardware DMA transfer routine ($43x0..$420B)";
        if (dmaVramHelperPc16 < 0) {
          dmaVramHelperPc16 = p16;
          dmaVramHelperBank = bk;
        }
      } else if (writes2118) {
        rName = String.format("vram_stream_loader_%04x", p16);
        rRole = "decompressor";
        rSum = "Direct CPU-to-VRAM ($2118/$2119) stream / decompressor routine";
      } else if (writes2122) {
        rName = String.format("cgram_palette_loader_%04x", p16);
        rRole = "palette_loader";
        rSum = "Direct CPU-to-CGRAM ($2122) BGR555 palette upload routine";
        if (cgramHelperPc16 < 0) {
          cgramHelperPc16 = p16;
          cgramHelperBank = bk;
        }
      } else if (readsJoy && vecName == null) {
        rName = String.format("poll_joypad_%04x", p16);
        rRole = "input_poller";
        rSum = "Hardware joypad register ($4016 / $4218) polling subroutine";
      } else if (vecName != null) {
        rSum = "Hardware interrupt / reset vector entry point (" + vecName + ")";
      }

      if (rName != null && routinesOut.size() < 32) {
        int canon24 = snes.cart.romOffsetToCpuAddress(ro);
        boolean alreadyAdded = false;
        for (RoutineCandidate rc : routinesOut) {
          if (rc.pc24() == canon24) {
            alreadyAdded = true;
            break;
          }
        }
        if (!alreadyAdded) {
          String addrStr = String.format("rom:%06X", canon24 & 0xFFFFFF);
          routinesOut.add(new RoutineCandidate(canon24, addrStr, rName, rRole, rSum, 0.90));
          if (proposeRoutines && kb != null && !kb.routines().containsKey(addrStr.toLowerCase())) {
            kb.proposeRoutine(addrStr.toLowerCase(), rName, rRole, rSum, 0.90);
          }
        }
      }
    }

    // Extract static CGRAM palette call-site assets (e.g. LDY #addr; LDA #bank; LDX #words -> JSR cgram_loader)
    if (cgramHelperPc16 >= 0) {
      scanStaticPaletteHelperCalls(
          snes, kb, rom, bankSize, cgramHelperBank, cgramHelperPc16,
          byteKind, onlyUnmapped, applyToKb, claimed, found, codecCounts, codecBytes);
    }

    // Coalesce static code spans per bank (bridging <= 96B inline jump/constant pools; also full cross-bank demo modules)
    int totalStaticCode = 0;
    int numBanks = (romSize + bankSize - 1) / bankSize;
    for (int bIdx = 0; bIdx < numBanks; bIdx++) {
      int bStart = bIdx * bankSize;
      int bEnd = Math.min(romSize, bStart + bankSize);
      int bankCodeCount = 0;
      for (int i = bStart; i < bEnd; i++) {
        if (staticCode[i]) bankCodeCount++;
      }
      if (bankCodeCount == 0) continue;

      // Bridge inline tables/branches (<= 96 bytes) between statically reachable instructions
      int i = bStart;
      while (i < bEnd) {
        if (staticCode[i]) {
          int gStart = i + 1;
          while (gStart < bEnd && staticCode[gStart]) gStart++;
          int gEnd = gStart;
          while (gEnd < bEnd && !staticCode[gEnd] && !claimed[gEnd]
              && !"PADDING".equals(byteKind[gEnd]) && !"HEADER".equals(byteKind[gEnd])
              && (gEnd - gStart) <= 96) {
            gEnd++;
          }
          if (gEnd < bEnd && staticCode[gEnd] && (gEnd - gStart) <= 96) {
            for (int m = gStart; m < gEnd; m++) staticCode[m] = true;
            i = gEnd;
            continue;
          }
          i = gStart;
        } else {
          i++;
        }
      }

      // Emit exact statically reachable 65C816 code spans per bank rather than claiming the entire 32 KB bank,
      // so non-code regions in secondary banks remain visible to compression, audio, pointer-table, and 4bpp passes
      // as well as live runtime CDL/DMA segmentation!
      int p = bStart;
      while (p < bEnd) {
        if (staticCode[p] && !claimed[p] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[p]))) {
          int s = p;
          while (p < bEnd && staticCode[p] && !claimed[p] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[p]))) {
            p++;
          }
          int e = p - 1;
          if (e - s + 1 >= 16) {
            int cpuBk = (snes.cart.romOffsetToCpuAddress(s) >>> 16) & 0xFF;
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                s, e, "CODE", "Static 65C816 Code", null, "scanned_static_code",
                String.format("Bank $%02X Static 65C816 Code (%dB)", cpuBk, e - s + 1),
                "CPU Execution", null,
                "Reachable 65C816 code & inline tables traced statically from hardware vectors", true);
            totalStaticCode += (e - s + 1);
          }
        } else {
          p++;
        }
      }
    }
    return totalStaticCode;
  }

  private static void scanStaticPaletteHelperCalls(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      int helperBank,
      int helperPc16,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int bOff = snes.cart.toRomOffset(helperBank, 0x8000) >= 0
        ? (snes.cart.toRomOffset(helperBank, helperPc16) / bankSize) * bankSize
        : 0;
    int bEnd = Math.min(rom.length, bOff + bankSize);
    int lo = helperPc16 & 0xFF;
    int hi = (helperPc16 >>> 8) & 0xFF;
    for (int p = bOff + 12; p + 3 <= bEnd; p++) {
      if ((rom[p] & 0xFF) == 0x20 && (rom[p + 1] & 0xFF) == lo && (rom[p + 2] & 0xFF) == hi) {
        // Scan preceding 16 bytes for immediate bank (A9 bk), 16-bit addr (A0/A2 lo hi), and count
        int srcBank = -1;
        int srcAddr = -1;
        int palBytes = 32;
        for (int k = Math.max(bOff, p - 18); k < p - 1; k++) {
          int op = rom[k] & 0xFF;
          if (op == 0xA9 && k + 2 <= p) {
            int candBk = rom[k + 1] & 0xFF;
            if (snes.cart.toRomOffset(candBk, 0x8000) >= 0) srcBank = candBk;
          } else if ((op == 0xA0 || op == 0xA2) && k + 3 <= p) {
            int val16 = readU16LE(rom, k + 1);
            if (val16 >= 0x0008 && val16 <= 0x0100 && (val16 & 7) == 0) {
              palBytes = val16 * 2;
            } else {
              srcAddr = val16;
            }
          }
        }
        if (srcBank >= 0 && srcAddr >= 0) {
          int palOff = snes.cart.toRomOffset(srcBank, srcAddr);
          int endOff = palOff + palBytes - 1;
          if (palOff >= 0 && endOff < rom.length && !claimed[palOff]
              && isLikelyBgr555Palette(rom, palOff, palBytes)
              && (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, palOff, endOff, 0.5))) {
            int caller24 = snes.cart.romOffsetToCpuAddress(p);
            String ref = String.format("%02X:%04X", (caller24 >>> 16) & 0xFF, caller24 & 0xFFFF);
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                palOff, endOff, "PALETTE", "BGR555 Palette", null, "scanned_callsite_palette",
                "BGR555 Palette (" + (palBytes / 2) + " colors)", "CGRAM ($2122)", ref,
                "Static call-site BGR555 palette passed to CGRAM loader", true);
          }
        }
      }
    }
  }

  /**
   * Scans remaining unmapped spans (&gt;= 1024B) for uncompressed SNES 4bpp planar graphics tile sheets
   * and adjacent BGR555 palettes using vertical bitplane row-correlation + entropy invariants.
   */
  private static void scanPlanar4bppGraphicsAndPalettes(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;
    int idx = 0;
    while (idx < romSize) {
      if (!claimed[idx] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[idx]))) {
        int runStart = idx;
        int bankLimit = Math.min(romSize, ((idx / bankSize) + 1) * bankSize);
        while (idx < bankLimit && !claimed[idx] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[idx]))) {
          idx++;
        }
        int runEnd = idx - 1;
        int len = runEnd - runStart + 1;
        if (len >= 512 && isPlanar4bppTileSheet(rom, runStart, runEnd)) {
          int cpuBk = (snes.cart.romOffsetToCpuAddress(runStart) >>> 16) & 0xFF;
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              runStart, runEnd, "GFX_TILES", "Uncompressed 4bpp Tileset / GFX", null, "scanned_planar_4bpp",
              String.format("Bank $%02X Uncompressed 4bpp Tiles (%d tiles)", cpuBk, len / 32),
              "VRAM ($2118)", null,
              "Uncompressed SNES planar 4bpp graphics sheet (" + len + "B, vertical bitplane correlation verified)",
              true);
        } else if (len >= 32 && len <= 512 && (len & 31) == 0 && isLikelyBgr555Palette(rom, runStart, len)) {
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              runStart, runEnd, "PALETTE", "BGR555 Palette Block", null, "scanned_bgr555_palette",
              "BGR555 Palette (" + (len / 2) + " colors)", "CGRAM ($2122)", null,
              "Aligned SNES 15-bit BGR555 palette table (bit 15 == 0 across all color words)", true);
        }
      } else {
        idx++;
      }
    }
  }

  private static boolean isPlanar4bppTileSheet(byte[] rom, int start, int end) {
    int len = end - start + 1;
    int tiles = len / 32;
    if (tiles < 16) return false;
    int sampledTiles = Math.min(tiles, 128);
    int step = Math.max(1, tiles / sampledTiles);
    long totalBitDiff = 0;
    int rowPairs = 0;
    int nonEmptyTiles = 0;
    for (int t = 0; t < tiles; t += step) {
      int base = start + t * 32;
      if (base + 32 > rom.length) break;
      boolean hasNonZero = false;
      for (int b = 0; b < 32; b++) {
        int v = rom[base + b] & 0xFF;
        if (v != 0x00 && v != 0xFF) hasNonZero = true;
      }
      if (!hasNonZero) continue;
      nonEmptyTiles++;
      // Compare vertically adjacent scanlines across all 4 bitplanes (even/odd in 0..15 and 16..31)
      for (int planeBase : new int[] {0, 16}) {
        for (int r = 0; r < 7; r++) {
          int p0a = rom[base + planeBase + r * 2] & 0xFF;
          int p0b = rom[base + planeBase + (r + 1) * 2] & 0xFF;
          int p1a = rom[base + planeBase + r * 2 + 1] & 0xFF;
          int p1b = rom[base + planeBase + (r + 1) * 2 + 1] & 0xFF;
          totalBitDiff += Integer.bitCount(p0a ^ p0b) + Integer.bitCount(p1a ^ p1b);
          rowPairs += 2;
        }
      }
    }
    if (nonEmptyTiles < 8 || rowPairs == 0) return false;
    double avgHammingPerByte = (double) totalBitDiff / rowPairs;
    // Random / compressed data averages ~4.0 bits difference per byte; planar pixel art is < 2.65!
    return avgHammingPerByte >= 0.15 && avgHammingPerByte <= 2.68;
  }

  private static boolean isLikelyBgr555Palette(byte[] rom, int off, int byteLen) {
    if (off < 0 || off + byteLen > rom.length || byteLen < 32 || (byteLen & 1) != 0) return false;
    int words = byteLen / 2;
    int nonZero = 0;
    Set<Integer> distinct = new HashSet<>();
    for (int i = 0; i < words; i++) {
      int w = readU16LE(rom, off + i * 2);
      if ((w & 0x8000) != 0) return false; // SNES BGR555 bit 15 is 0
      if (w != 0 && w != 0x7FFF) nonZero++;
      distinct.add(w);
    }
    return nonZero >= words / 3 && distinct.size() >= Math.min(6, words / 2);
  }

  private static boolean isPlausibleOpcodeStart(int op) {
    return op != 0x02 && op != 0x42 && op != 0xDB && op != 0xFF;
  }

  private static boolean looksLikeValid65816Entry(Snes snes, byte[] rom, int bank, int pc16) {
    boolean m8 = true;
    boolean x8 = true;
    int pc = pc16 & 0xFFFF;
    int ro0 = snes.cart.toRomOffset(bank, pc);
    if (ro0 < 0 || ro0 + 16 >= rom.length) return false;
    int firstOp = rom[ro0] & 0xFF;
    // Require typical 65C816 entry prologue opcode (SEI, CLC, PHP, PHA, PHB, SEP, REP, LDA, LDX, LDY, STZ, JMP, JSR)
    if (firstOp != 0x78 && firstOp != 0x18 && firstOp != 0x08 && firstOp != 0x48 && firstOp != 0x8B
        && firstOp != 0xE2 && firstOp != 0xC2 && firstOp != 0xA9 && firstOp != 0xA2 && firstOp != 0xA0
        && firstOp != 0x9C && firstOp != 0x4C && firstOp != 0x20) {
      return false;
    }
    for (int step = 0; step < 12; step++) {
      int ro = snes.cart.toRomOffset(bank, pc);
      if (ro < 0 || ro >= rom.length) return false;
      int op = rom[ro] & 0xFF;
      if (op == 0x00 || op == 0x02 || op == 0x42 || op == 0xDB || op == 0xFF) return false;
      if (op == 0xC2 && ro + 1 < rom.length) {
        int imm = rom[ro + 1] & 0xFF;
        if ((imm & 0x20) != 0) m8 = false;
        if ((imm & 0x10) != 0) x8 = false;
      } else if (op == 0xE2 && ro + 1 < rom.length) {
        int imm = rom[ro + 1] & 0xFF;
        if ((imm & 0x20) != 0) m8 = true;
        if ((imm & 0x10) != 0) x8 = true;
      }
      int len = Disassembler.instructionLength(op, m8, x8);
      if (op == 0x60 || op == 0x6B || op == 0x40 || op == 0x4C || op == 0x5C || op == 0x80) {
        return step >= 2;
      }
      pc = (pc + len) & 0xFFFF;
    }
    return true;
  }

  // ---------------------------------------------------------------------------
  // Shared Pointer / Container / Text Helpers
  // ---------------------------------------------------------------------------

  /**
   * Collects genuine 24-bit pointer targets from multi-entry (>= 3) 24-bit ROM pointer tables
   * (avoiding single random 3-byte coincidences inside graphics or audio data).
   */
  private static Set<Integer> collectPointerTargetOffsets(Snes snes, byte[] rom, int bankSize) {
    Set<Integer> out = new HashSet<>();
    int i = 0;
    while (i + 9 <= rom.length) {
      int run = 0;
      int pos = i;
      while (pos + 3 <= rom.length) {
        int lo = rom[pos] & 0xFF;
        int hi = rom[pos + 1] & 0xFF;
        int bk = rom[pos + 2] & 0xFF;
        if ((lo == 0 && hi == 0 && bk == 0) || (lo == 0xFF && hi == 0xFF && bk == 0xFF)) break;
        boolean validRomBank = (bk >= 0xC0)
            || (snes.cart.type == CartHeader.TYPE_LOROM && (bk & 0x7F) < 0x40 && hi >= 0x80);
        if (!validRomBank) break;
        int ro = snes.cart.toRomOffset(bk, (hi << 8) | lo);
        if (ro < 0 || ro >= rom.length) break;
        run++;
        pos += 3;
      }
      if (run >= 3) {
        for (int k = 0; k < run; k++) {
          int p = i + k * 3;
          int ro = snes.cart.toRomOffset(rom[p + 2] & 0xFF, ((rom[p + 1] & 0xFF) << 8) | (rom[p] & 0xFF));
          if (ro >= 0 && ro < rom.length) out.add(ro);
        }
        i = pos;
      } else {
        i++;
      }
    }
    return out;
  }

  private static void recordContainer(
      Snes snes,
      KnowledgeBase kb,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes,
      boolean applyToKb,
      boolean[] claimed,
      String[] byteKind,
      int startOff,
      int endOff,
      String kind,
      String customLabel,
      String compression,
      String role,
      String name,
      String target,
      String refFrom,
      String description,
      boolean markManualIfApplied) {
    for (int k = startOff; k <= endOff && k < claimed.length; k++) {
      claimed[k] = true;
      byteKind[k] = kind;
    }
    int size = endOff - startOff + 1;
    String codecKey = compression != null ? compression : customLabel;
    codecCounts.put(codecKey, codecCounts.getOrDefault(codecKey, 0) + 1);
    codecBytes.put(codecKey, codecBytes.getOrDefault(codecKey, 0) + size);

    int startCpu = snes.cart.romOffsetToCpuAddress(startOff);
    int endCpu = snes.cart.romOffsetToCpuAddress(endOff);
    String span = String.format(
        "%02X:%04X..%02X:%04X",
        (startCpu >>> 16) & 0xFF, startCpu & 0xFFFF,
        (endCpu >>> 16) & 0xFF, endCpu & 0xFFFF);

    Map<String, Object> item = new LinkedHashMap<>();
    item.put("start_offset", String.format("0x%06X", startOff));
    item.put("end_offset", String.format("0x%06X", endOff));
    item.put("snes_span", span);
    item.put("size_bytes", size);
    item.put("kind", kind);
    item.put("custom_label", customLabel);
    if (compression != null) item.put("compression", compression);
    item.put("name", name);
    if (refFrom != null) item.put("referenced_from", refFrom);
    item.put("description", description);
    found.add(item);

    if (applyToKb && kb != null && !hasUserAuthoredManualOverlap(kb, startOff, endOff)) {
      if (!markManualIfApplied) {
        removePreviousScannedOverlaps(kb, startOff, endOff);
      }
      kb.putRomRegion(
          startOff,
          endOff,
          span,
          kind,
          customLabel,
          compression,
          null,
          role,
          name,
          target,
          refFrom != null ? ("Ptr @" + refFrom) : "RomPrescanner",
          "manual",
          description);
    }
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

  private static boolean canUpgradeOrMapSpanIncludingZeroRuns(
      String[] byteKind, int start, int end, double minEligibleRatio) {
    int total = Math.max(1, end - start + 1);
    int eligible = 0;
    for (int i = start; i <= end && i < byteKind.length; i++) {
      String k = byteKind[i];
      if ("UNMAPPED".equals(k) || "PADDING".equals(k) || "CPU_DATA".equals(k) || "LEVEL_DATA".equals(k)) {
        eligible++;
      }
    }
    return ((double) eligible / total) >= minEligibleRatio;
  }

  private static boolean isStartEligible(String[] byteKind, int p) {
    String k = byteKind[p];
    if ("UNMAPPED".equals(k) || "POINTER_TABLE".equals(k)) return true;
    // Allow a single leading 0x00 byte (e.g. LE16 length 0x0200 / 0x0800) absorbed into preceding zero-padding
    return "PADDING".equals(k) && (p + 1 < byteKind.length) && !"PADDING".equals(byteKind[p + 1]);
  }

  private static boolean canUpgradeOrMapSpan(String[] byteKind, int start, int end, double minEligibleRatio) {
    int total = Math.max(1, end - start + 1);
    int eligible = 0;
    for (int i = start; i <= end && i < byteKind.length; i++) {
      String k = byteKind[i];
      if ("UNMAPPED".equals(k) || "CPU_DATA".equals(k) || "COMPRESSED_GFX".equals(k)
          || "COMPRESSED_TILEMAP".equals(k) || "AUDIO_SPC".equals(k) || "POINTER_TABLE".equals(k)) {
        eligible++;
      }
    }
    return ((double) eligible / total) >= minEligibleRatio;
  }

  private static boolean isMostlyUnmappedOrScanned(String[] byteKind, int start, int end, double minRatio) {
    int total = Math.max(1, end - start + 1);
    int unmapped = 0;
    for (int i = start; i <= end && i < byteKind.length; i++) {
      if ("UNMAPPED".equals(byteKind[i])) unmapped++;
    }
    return ((double) unmapped / total) >= minRatio;
  }

  private static int readU16LE(byte[] rom, int off) {
    if (off < 0 || off + 2 > rom.length) return -1;
    return (rom[off] & 0xFF) | ((rom[off + 1] & 0xFF) << 8);
  }

  private static boolean isLz4Magic(byte[] rom, int off) {
    return off + 4 <= rom.length
        && (rom[off] & 0xFF) == 0x04
        && (rom[off + 1] & 0xFF) == 0x22
        && (rom[off + 2] & 0xFF) == 0x4D
        && (rom[off + 3] & 0xFF) == 0x18;
  }

  private static String parseLvHeaderName(byte[] rom, int i) {
    if (i + 24 > rom.length || rom[i] != 'L' || rom[i + 1] != 'V') return null;
    boolean seenNull = false;
    StringBuilder sb = new StringBuilder();
    for (int k = 2; k < 18; k++) {
      int c = rom[i + k] & 0xFF;
      if (c == 0) {
        seenNull = true;
        continue;
      }
      if (seenNull || c < 32 || c >= 127) return null;
      sb.append((char) c);
    }
    String lvName = sb.toString().trim();
    return (lvName.length() >= 3 && lvName.matches("[A-Za-z0-9_ -]+")) ? lvName : null;
  }

  private static boolean isValidSpHeader(byte[] rom, int p) {
    return computeValidSpPackLength(rom, p) > 0;
  }

  private static int computeValidSpPackLength(byte[] rom, int p) {
    if (p + 32 > rom.length || rom[p] != 'S' || rom[p + 1] != 'P') return -1;
    int verBpp = readU16LE(rom, p + 14);
    if (verBpp != 0x0202 && verBpp != 0x0402 && verBpp != 0x0802) return -1;
    int wPx = readU16LE(rom, p + 16);
    int hPx = readU16LE(rom, p + 18);
    if (wPx <= 0 || wPx > 512 || hPx <= 0 || hPx > 512) return -1;
    int nFrames = readU16LE(rom, p + 10);
    if (nFrames == 0 && readU16LE(rom, p + 26) == 0x001C && p + 0x39 <= rom.length) {
      return 0x39;
    }
    if (nFrames < 1 || nFrames > 128) return -1;
    int firstRel = readU16LE(rom, p + 26);
    if (firstRel != 26 + 2 * nFrames) return -1;
    int lastRel = readU16LE(rom, p + 26 + 2 * (nFrames - 1));
    int fAbs = p + lastRel;
    if (lastRel < firstRel || fAbs + 20 > rom.length) return -1;
    if (readU16LE(rom, fAbs + 2) != 0x0014) return -1;
    int oamLen = readU16LE(rom, fAbs + 14);
    int hitboxLen = readU16LE(rom, fAbs + 16);
    int mirrorRel = readU16LE(rom, fAbs + 18);
    int totalLen = lastRel + mirrorRel + oamLen + hitboxLen;
    if (totalLen < 32 || totalLen > 0x8000 || p + totalLen > rom.length) return -1;
    return totalLen;
  }

  private static boolean isValidPaHeader(byte[] rom, int p) {
    return computeValidPaPackLength(rom, p) > 0;
  }

  private static int computeValidPaPackLength(byte[] rom, int p) {
    if (p + 12 > rom.length || rom[p] != 'P' || rom[p + 1] != 'A') return -1;
    int palBytes = readU16LE(rom, p + 2);
    int count = readU16LE(rom, p + 4);
    if (palBytes < 16 || palBytes > 512 || (palBytes & 1) != 0) return -1;
    if (count < 1 || count > 128) return -1;
    int expectedFirstOff = 8 + 2 * count;
    if (readU16LE(rom, p + 8) != expectedFirstOff) return -1;
    int totalLen = expectedFirstOff + count * palBytes;
    return (p + totalLen <= rom.length) ? totalLen : -1;
  }

  private static byte[] peekLz4InitialLiterals(byte[] rom, int blockStart, int frameEnd, int maxBytes) {
    if (blockStart < 0 || blockStart >= frameEnd || blockStart >= rom.length) return new byte[0];
    int tok = rom[blockStart] & 0xFF;
    int litLen = tok >>> 4;
    int pos = blockStart + 1;
    if (litLen == 15) {
      while (pos <= frameEnd && pos < rom.length) {
        int extra = rom[pos++] & 0xFF;
        litLen += extra;
        if (extra != 255) break;
      }
    }
    int n = Math.max(0, Math.min(maxBytes, Math.min(litLen, frameEnd - pos + 1)));
    byte[] out = new byte[n];
    if (n > 0 && pos + n <= rom.length) {
      System.arraycopy(rom, pos, out, 0, n);
    }
    return out;
  }

  private static boolean isSpcAudioLiteralSignature(byte[] lits) {
    if (lits.length < 8) return false;
    for (int i = 0; i + 2 < lits.length; i++) {
      if ((lits[i] & 0xFF) == 0x8F && (lits[i + 2] & 0xFF) == 0xF1) return true;
    }
    int off0 = ((lits[0] & 0xFF) << 8) | (lits[1] & 0xFF);
    int flg0 = ((lits[2] & 0xFF) << 8) | (lits[3] & 0xFF);
    int off1 = ((lits[4] & 0xFF) << 8) | (lits[5] & 0xFF);
    int flg1 = ((lits[6] & 0xFF) << 8) | (lits[7] & 0xFF);
    int delta = off1 - off0;
    return off0 >= 0x0200
        && delta >= 9
        && delta <= 0x2000
        && (delta % 9 == 0)
        && (flg0 == 0x0000 || flg0 == 0x0040 || flg0 == 0x0030 || flg0 == 0x0240)
        && (flg1 == 0x0000 || flg1 == 0x0040 || flg1 == 0x0030 || flg1 == 0x0240);
  }

  private static String[] findFirst24BitPointerRef(
      Snes snes, byte[] rom, int targetRomOff, List<int[]> lvSpans, List<String> lvNames) {
    int cpu24 = snes.cart.romOffsetToCpuAddress(targetRomOff);
    int lo = cpu24 & 0xFF;
    int hi = (cpu24 >>> 8) & 0xFF;
    int bk = (cpu24 >>> 16) & 0xFF;
    int bkMirror = bk | 0x80;
    String fallbackRef = null;
    for (int r = 0; r + 3 <= rom.length; r++) {
      int rbk = rom[r + 2] & 0xFF;
      if ((rom[r] & 0xFF) == lo && (rom[r + 1] & 0xFF) == hi && (rbk == bk || rbk == bkMirror)) {
        int refCpu = snes.cart.romOffsetToCpuAddress(r);
        String refStr = String.format("%02X:%04X", ((refCpu >>> 16) & 0xFF) | 0x80, refCpu & 0xFFFF);
        for (int li = 0; li < lvSpans.size(); li++) {
          if (r >= lvSpans.get(li)[0] && r <= lvSpans.get(li)[1]) {
            return new String[] {refStr, lvNames.get(li)};
          }
        }
        if (fallbackRef == null) fallbackRef = refStr;
      }
    }
    return new String[] {fallbackRef, null};
  }

  private static void scanUnmappedSpanForTextBlocks(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean[] claimed,
      int spanStart,
      int spanEnd,
      boolean applyToKb,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int win = 64;
    int cur = spanStart;
    while (cur + win <= spanEnd + 1) {
      if (isEnglishScriptWindow(rom, cur, Math.min(spanEnd + 1, cur + win))) {
        int tStart = cur;
        int tEnd = cur + win - 1;
        cur += 16;
        while (cur + 32 <= spanEnd + 1) {
          int wEnd = Math.min(spanEnd + 1, cur + win);
          if (isEnglishScriptWindow(rom, cur, wEnd)) {
            tEnd = wEnd - 1;
            cur += 16;
          } else {
            break;
          }
        }
        if (tEnd - tStart + 1 >= 96 && countEnglishWords(rom, tStart, tEnd) >= 5) {
          String preview = extractTextPreview(rom, tStart, tEnd, 44);
          recordContainer(
              snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
              tStart, tEnd, "SCRIPT_TEXT", "Dialogue & Engine Text", null, "scanned_script_text",
              "ASCII Script / Dialogue (" + preview + ")", "WRAM / PPU Text Renderer", null,
              "Null-delimited ASCII dialogue, cutscene text, or engine strings", true);
        }
      } else {
        cur += 16;
      }
    }
  }

  private static boolean isEnglishScriptWindow(byte[] rom, int start, int endExcl) {
    int len = endExcl - start;
    if (len < 24) return false;
    int printableOrCtrl = 0;
    int lettersOrSpaces = 0;
    for (int i = start; i < endExcl; i++) {
      int c = rom[i] & 0xFF;
      if ((c >= 32 && c <= 126) || c <= 0x1F) printableOrCtrl++;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == ' ') lettersOrSpaces++;
    }
    return printableOrCtrl * 100 >= len * 72
        && lettersOrSpaces * 100 >= len * 48
        && countEnglishWords(rom, start, endExcl - 1) >= 2;
  }

  private static int countEnglishWords(byte[] rom, int start, int endIncl) {
    int words = 0;
    int curLetters = 0;
    boolean hasLowerOrVowel = false;
    for (int i = start; i <= endIncl && i < rom.length; i++) {
      int c = rom[i] & 0xFF;
      if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '\'') {
        curLetters++;
        int lc = c | 0x20;
        if (lc == 'a' || lc == 'e' || lc == 'i' || lc == 'o' || lc == 'u' || lc == 'y') {
          hasLowerOrVowel = true;
        }
      } else {
        if (curLetters >= 3 && hasLowerOrVowel
            && (c == ' ' || c == '.' || c == ',' || c == '!' || c == '?' || c == ':' || c <= 0x1F)) {
          words++;
        }
        curLetters = 0;
        hasLowerOrVowel = false;
      }
    }
    if (curLetters >= 3 && hasLowerOrVowel) words++;
    return words;
  }

  private static String extractTextPreview(byte[] rom, int start, int endIncl, int maxChars) {
    StringBuilder sb = new StringBuilder();
    boolean lastSpace = true;
    for (int i = start; i <= endIncl && i < rom.length && sb.length() < maxChars; i++) {
      int c = rom[i] & 0xFF;
      if (c >= 33 && c < 127) {
        sb.append((char) c);
        lastSpace = false;
      } else if (!lastSpace) {
        sb.append(' ');
        lastSpace = true;
      }
    }
    String s = sb.toString().trim();
    return s.length() >= maxChars ? (s.substring(0, maxChars - 3) + "...") : s;
  }

  /**
   * Detects standard embedded container magic bytes (such as developer Easter-egg GIF87a/GIF89a
   * pixel art or PNG images placed inside ROM banks).
   */
  private static void scanEmbeddedMagicContainers(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int n = rom.length;
    for (int i = 0; i + 16 <= n; i++) {
      if (claimed[i]) continue;
      // GIF87a / GIF89a: 47 49 46 38 (37|39) 61
      if (rom[i] == 'G' && rom[i + 1] == 'I' && rom[i + 2] == 'F' && rom[i + 3] == '8'
          && (rom[i + 4] == '7' || rom[i + 4] == '9') && rom[i + 5] == 'a') {
        int w = readU16LE(rom, i + 6);
        int h = readU16LE(rom, i + 8);
        if (w > 0 && w <= 512 && h > 0 && h <= 512) {
          int end = findGifEndOffset(rom, i);
          if (end > i + 12 && (!onlyUnmapped || canUpgradeOrMapSpan(byteKind, i, end, 0.5))) {
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                i, end, "GFX_TILES", "Embedded GIF Image (" + w + "x" + h + ")", "GIF",
                "scanned_embedded_gif",
                "Embedded GIF89a Image (" + w + "x" + h + "px)", "Developer Metadata / Easter Egg", null,
                "Embedded GIF8" + (char) rom[i + 4] + "a image (" + w + "x" + h + "px, " + (end - i + 1) + "B)",
                false);
            i = end;
          }
        }
      }
    }
  }

  private static int findGifEndOffset(byte[] rom, int start) {
    int n = rom.length;
    if (start + 13 >= n) return -1;
    int packed = rom[start + 10] & 0xFF;
    int pos = start + 13;
    if ((packed & 0x80) != 0) {
      int gctEntries = 1 << ((packed & 0x07) + 1);
      pos += gctEntries * 3;
    }
    int safety = 0;
    while (pos < n && safety++ < 4096) {
      int intro = rom[pos++] & 0xFF;
      if (intro == 0x3B) { // GIF Trailer
        return pos - 1;
      } else if (intro == 0x21) { // Extension block
        if (pos >= n) return -1;
        pos++; // label
        while (pos < n) {
          int subLen = rom[pos++] & 0xFF;
          if (subLen == 0) break;
          pos += subLen;
        }
      } else if (intro == 0x2C) { // Image Descriptor
        if (pos + 9 >= n) return -1;
        int imgPacked = rom[pos + 8] & 0xFF;
        pos += 9;
        if ((imgPacked & 0x80) != 0) {
          pos += (1 << ((imgPacked & 0x07) + 1)) * 3;
        }
        if (pos >= n) return -1;
        pos++; // LZW min code size
        while (pos < n) {
          int subLen = rom[pos++] & 0xFF;
          if (subLen == 0) break;
          pos += subLen;
        }
      } else {
        return -1;
      }
    }
    return -1;
  }

  /**
   * Scans unmapped spans for:
   * 1. Interleaved 24-bit ROM pointer tables (>= 5 consecutive valid `[lo, hi, bank]` entries), and
   * 2. Monotonic 16-bit / 24-bit relative offset tables (`offset[0] == 0`, >= 32 entries, e.g. string/dictionary pools).
   */
  private static void scanGeneral24BitAndOffsetPointerTables(
      Snes snes,
      KnowledgeBase kb,
      byte[] rom,
      int bankSize,
      String[] byteKind,
      boolean onlyUnmapped,
      boolean applyToKb,
      boolean[] claimed,
      List<Map<String, Object>> found,
      Map<String, Integer> codecCounts,
      Map<String, Integer> codecBytes) {
    int romSize = rom.length;

    // 1. Interleaved 24-bit ROM pointer tables (>= 5 entries)
    int i = 0;
    while (i + 15 <= romSize) {
      if (claimed[i] || (onlyUnmapped && !"UNMAPPED".equals(byteKind[i]))) {
        i++;
        continue;
      }
      int count = 0;
      int pos = i;
      Set<Integer> distinctBanks = new HashSet<>();
      while (pos + 3 <= romSize && !claimed[pos] && (!onlyUnmapped || "UNMAPPED".equals(byteKind[pos]))) {
        int lo = rom[pos] & 0xFF;
        int hi = rom[pos + 1] & 0xFF;
        int bk = rom[pos + 2] & 0xFF;
        if ((lo == 0 && hi == 0 && bk == 0) || (lo == 0xFF && hi == 0xFF && bk == 0xFF)) break;
        boolean validBank = snes.cart.type == CartHeader.TYPE_LOROM
            ? (((bk >= 0x80 && bk < 0xC0) || bk < 0x40) && hi >= 0x80)
            : (bk >= 0xC0);
        if (!validBank) break;
        int ro = snes.cart.toRomOffset(bk, (hi << 8) | lo);
        if (ro < 0 || ro >= romSize || "PADDING".equals(byteKind[ro])) break;
        distinctBanks.add(bk);
        count++;
        pos += 3;
      }
      if (count >= 5 && distinctBanks.size() >= 1) {
        int endOff = pos - 1;
        recordContainer(
            snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
            i, endOff, "POINTER_TABLE", "24-Bit ROM Pointer Table (" + count + " entries)", null,
            "scanned_24bit_ptr_table",
            "24-Bit Far Pointer Table (" + count + " entries)", "Cross-Bank Asset / Track Table", null,
            "Contiguous 24-bit SNES ROM pointer directory (" + count + " x 3B entries)", true);
        i = pos;
      } else {
        i++;
      }
    }

    // 2. Monotonic 16-bit / 24-bit relative offset tables (`offset[0] == 0`, >= 32 entries)
    for (int entryBytes : new int[] {2, 3}) {
      int p = 0;
      while (p + entryBytes * 32 <= romSize) {
        if (claimed[p] || (onlyUnmapped && !"UNMAPPED".equals(byteKind[p]))) {
          p += 2;
          continue;
        }
        int v0 = entryBytes == 2 ? readU16LE(rom, p) : (readU16LE(rom, p) | ((rom[p + 2] & 0xFF) << 16));
        if (v0 == 0) {
          int count = 1;
          int prev = 0;
          int pos = p + entryBytes;
          int zeroDeltas = 0;
          while (pos + entryBytes <= romSize && !claimed[pos]
              && (!onlyUnmapped || "UNMAPPED".equals(byteKind[pos]) || "POINTER_TABLE".equals(byteKind[pos]))) {
            int cur = entryBytes == 2 ? readU16LE(rom, pos) : (readU16LE(rom, pos) | ((rom[pos + 2] & 0xFF) << 16));
            int delta = cur - prev;
            if (delta < 0 || delta > 320 || cur > 0x20000) break;
            if (delta == 0 && ++zeroDeltas > count / 3 + 2) break;
            prev = cur;
            count++;
            pos += entryBytes;
          }
          double avg = (double) prev / count;
          if (count >= 32 && prev >= count * 2 && avg >= 2.0 && avg <= 96.0) {
            int endOff = pos - 1;
            recordContainer(
                snes, kb, found, codecCounts, codecBytes, applyToKb, claimed, byteKind,
                p, endOff, "POINTER_TABLE",
                (entryBytes * 8) + "-Bit Offset Pointer Table (" + count + " entries)", null,
                "scanned_offset_ptr_table",
                "Monotonic " + (entryBytes * 8) + "-Bit Offset Table (" + count + " entries, span " + prev + "B)",
                "String / Dictionary / Asset Pool", null,
                "Monotonically non-decreasing relative offset table (" + count + " entries)", true);
            p = pos;
            continue;
          }
        }
        p += 2;
      }
    }
  }
}
