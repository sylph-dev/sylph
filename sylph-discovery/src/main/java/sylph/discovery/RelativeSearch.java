package sylph.discovery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.core.Cart;

/**
 * Relative pattern searcher (`find rom rel:"HELLO"`) and custom character table recovery engine.
 * Finds strings in SNES ROMs that use non-ASCII shifted character encodings and reconstructs
 * their `.tbl` mapping + decoded text.
 */
public final class RelativeSearch {

  public record Match(
      int romOffset,
      String cpuAddress,
      int baseByteForA,
      String decodedString,
      String terminatorHex,
      Map<String, String> inferredTable) {}

  private RelativeSearch() {}

  /**
   * Searches `cart.rom` for strings matching `pattern` under any constant linear shift of `'A'..'Z'`.
   */
  public static List<Match> searchRom(Cart cart, String pattern) {
    List<Match> matches = new ArrayList<>();
    if (pattern == null || pattern.length() < 2) {
      return matches;
    }
    String upper = pattern.toUpperCase();
    byte[] rom = cart.physicalRom(); // physical dump only: mirror banks would report duplicate hits
    int len = upper.length();

    for (int i = 0; i <= rom.length - len; i++) {
      char c0 = upper.charAt(0);
      if (c0 < 'A' || c0 > 'Z') continue;
      int b0 = rom[i] & 0xFF;
      int baseA = b0 - (c0 - 'A');
      if (baseA < 0 || baseA + 25 > 0xFE) continue;

      boolean ok = true;
      for (int k = 1; k < len; k++) {
        char ck = upper.charAt(k);
        int bk = rom[i + k] & 0xFF;
        if (ck >= 'A' && ck <= 'Z') {
          if (bk != baseA + (ck - 'A')) {
            ok = false;
            break;
          }
        }
      }
      if (!ok) continue;

      // Skip matches inside the ASCII internal ROM header ($7FB0..$7FFF) if baseA == 0x41 and we want custom tables,
      // or include all valid matches and decode the surrounding string.
      Match match = decodeAndInferTable(cart, i, baseA);
      matches.add(match);
    }
    return matches;
  }

  private static Match decodeAndInferTable(Cart cart, int startOffset, int baseA) {
    byte[] rom = cart.rom;
    Map<String, String> table = new LinkedHashMap<>();

    // Scan forward from startOffset to find space separator and terminator
    int spaceByte = -1;
    int termByte = 0xFF;
    StringBuilder decoded = new StringBuilder();

    int maxLen = Math.min(64, rom.length - startOffset);
    for (int j = 0; j < maxLen; j++) {
      int b = rom[startOffset + j] & 0xFF;
      if (b >= baseA && b <= baseA + 25) {
        decoded.append((char) ('A' + (b - baseA)));
      } else if (b == 0xFF || b == 0x00) {
        termByte = b;
        break;
      } else if (j > 0 && j + 1 < maxLen) {
        int nextB = rom[startOffset + j + 1] & 0xFF;
        if (nextB >= baseA && nextB <= baseA + 25 && (spaceByte == -1 || spaceByte == b)) {
          spaceByte = b;
          decoded.append(' ');
        } else {
          termByte = b;
          break;
        }
      } else {
        termByte = b;
        break;
      }
    }

    if (spaceByte != -1) {
      table.put(String.format("%02X", spaceByte), " ");
    }
    for (int ch = 0; ch < 26; ch++) {
      table.put(String.format("%02X", baseA + ch), String.valueOf((char) ('A' + ch)));
    }

    int cpuAddr = cart.romOffsetToCpuAddress(startOffset);
    String cpuFormatted = String.format("rom:%06x", cpuAddr);
    return new Match(
        startOffset,
        cpuFormatted,
        baseA,
        decoded.toString(),
        String.format("%02X", termByte),
        table);
  }

  /**
   * Scans a 32x32 BG tilemap in PPU VRAM (at word address `tilemapWordBase`, e.g. `$1000`)
   * using a KB character table to extract any visible text strings on screen.
   */
  public static List<String> decodeBgTilemapText(
      int[] vram,
      int tilemapWordBase,
      Map<String, String> charTable) {
    List<String> lines = new ArrayList<>();
    if (charTable == null || charTable.isEmpty()) return lines;

    for (int row = 0; row < 32; row++) {
      StringBuilder rowText = new StringBuilder();
      int nonSpaceCount = 0;
      for (int col = 0; col < 32; col++) {
        int word = vram[(tilemapWordBase + row * 32 + col) & 0x7FFF];
        int tileIndex = word & 0x03FF;
        if (tileIndex == 0) {
          if (!rowText.isEmpty() && rowText.charAt(rowText.length() - 1) != ' ') {
            rowText.append(' ');
          }
          continue;
        }
        String key = String.format("%02X", tileIndex & 0xFF);
        String ch = charTable.get(key);
        if (ch != null) {
          rowText.append(ch);
          if (!" ".equals(ch)) {
            nonSpaceCount++;
          }
        }
      }
      String trimmed = rowText.toString().trim();
      if (nonSpaceCount >= 2 && !trimmed.isEmpty()) {
        lines.add(trimmed);
      }
    }
    return lines;
  }
}
