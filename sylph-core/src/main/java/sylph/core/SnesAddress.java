package sylph.core;

/**
 * Unified, strict SNES 24-bit bus &amp; WRAM address parser shared across all Sylph tools.
 *
 * <p>Accepts canonical and human-written formats identically:
 * <ul>
 *   <li>WRAM: {@code "wram:011680"}, {@code "$7F:1680"}, {@code "7E:2000"}, {@code "0x7F1680"},
 *       {@code "$0896"}, {@code "0x2000"}</li>
 *   <li>ROM / 24-bit CPU: {@code "rom:80:C130"}, {@code "rom:80C130"}, {@code "$80:C130"},
 *       {@code "00:8000"}, {@code "0x80C130"}, {@code "$C10000"}</li>
 * </ul>
 */
public final class SnesAddress {

  private SnesAddress() {}

  /**
   * Parses any SNES 24-bit bus/ROM address token. Throws {@link IllegalArgumentException} on
   * malformed hex rather than silently truncating or returning empty results.
   */
  public static int parseCpu24(String rawToken, int defaultBank) {
    if (rawToken == null || rawToken.isBlank()) {
      throw new IllegalArgumentException("Address cannot be empty");
    }
    String s = rawToken.trim();
    String low = s.toLowerCase();
    if (low.startsWith("rom:")) {
      s = s.substring(4).trim();
    } else if (low.startsWith("wram:")) {
      int wramOff = parseHexStrict(s.substring(5).replace(":", "").replace("$", "").replace("0x", ""), rawToken);
      if (wramOff < 0 || wramOff > 0x1FFFF) {
        throw new IllegalArgumentException("WRAM offset out of 128KB range (0x00000..0x1FFFF): " + rawToken);
      }
      int bank = 0x7E + ((wramOff >>> 16) & 1);
      return (bank << 16) | (wramOff & 0xFFFF);
    }

    if (s.startsWith("$")) {
      s = s.substring(1).trim();
    } else if (s.startsWith("0x") || s.startsWith("0X")) {
      s = s.substring(2).trim();
    }

    if (s.contains(":")) {
      String[] parts = s.split(":", -1);
      if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
        throw new IllegalArgumentException("Invalid bank:offset address format: '" + rawToken + "'");
      }
      String bStr = stripHexPrefix(parts[0].trim());
      String oStr = stripHexPrefix(parts[1].trim());
      int bank = parseHexStrict(bStr, rawToken);
      int off = parseHexStrict(oStr, rawToken);
      if (bank < 0 || bank > 0xFF || off < 0 || off > 0xFFFF) {
        throw new IllegalArgumentException("SNES bank:offset out of range ($00:0000..$FF:FFFF): '" + rawToken + "'");
      }
      return (bank << 16) | off;
    }

    int val = parseHexStrict(s, rawToken);
    if (s.length() > 4 || val > 0xFFFF) {
      if (val < 0 || val > 0xFFFFFF) {
        throw new IllegalArgumentException("24-bit SNES address out of range: '" + rawToken + "'");
      }
      return val & 0xFFFFFF;
    }
    return ((defaultBank & 0xFF) << 16) | (val & 0xFFFF);
  }

  /**
   * Parses a WRAM offset (`0x00000..0x1FFFF`) from any WRAM or SNES bus representation
   * (`wram:011680`, `$7F:1680`, `0x7E2000`, `0x11680`, `$0896`, or decimal when unprefixed).
   */
  public static int parseWramOffset(Object rawObj) {
    if (rawObj == null) {
      throw new IllegalArgumentException("WRAM address cannot be null");
    }
    if (rawObj instanceof Number n) {
      int v = n.intValue();
      if (v >= 0x7E0000 && v <= 0x7FFFFF) {
        return v - 0x7E0000;
      }
      if (v < 0 || v > 0x1FFFF) {
        throw new IllegalArgumentException("WRAM offset out of range (0..0x1FFFF): " + v);
      }
      return v;
    }
    String raw = String.valueOf(rawObj).trim();
    if (raw.isEmpty()) {
      throw new IllegalArgumentException("WRAM address cannot be empty");
    }
    String low = raw.toLowerCase();
    if (low.startsWith("wram:")) {
      String rest = raw.substring(5).trim();
      if (rest.contains(":") || rest.toLowerCase().startsWith("$7e") || rest.toLowerCase().startsWith("$7f")
          || rest.toLowerCase().startsWith("0x7e") || rest.toLowerCase().startsWith("0x7f")) {
        return parseWramOffset(rest);
      }
      int v = parseHexStrict(stripHexPrefix(rest), raw);
      if (v >= 0x7E0000 && v <= 0x7FFFFF) {
        return v - 0x7E0000;
      }
      if (v < 0 || v > 0x1FFFF) {
        throw new IllegalArgumentException("WRAM offset out of range (wram:000000..wram:01ffff): '" + raw + "'");
      }
      return v;
    }
    if (raw.contains(":")) {
      int cpu24 = parseCpu24(raw, 0x7E);
      int bank = (cpu24 >>> 16) & 0xFF;
      int off = cpu24 & 0xFFFF;
      if (bank == 0x7E || bank == 0x7F) {
        return ((bank - 0x7E) << 16) | off;
      }
      if ((bank < 0x40 || (bank >= 0x80 && bank < 0xC0)) && off < 0x2000) {
        return off;
      }
      throw new IllegalArgumentException("Bus address does not map to WRAM ($7E/$7F or LowRAM <$2000): '" + raw + "'");
    }
    if (low.startsWith("0x") || low.startsWith("$")) {
      int v = parseHexStrict(stripHexPrefix(raw), raw);
      if (v >= 0x7E0000 && v <= 0x7FFFFF) {
        return v - 0x7E0000;
      }
      if (v < 0 || v > 0x1FFFF) {
        throw new IllegalArgumentException("WRAM offset out of range: '" + raw + "'");
      }
      return v;
    }
    // Check if pure hex with A-F letters (e.g. "011680" or "7F1680") vs pure decimal
    if (raw.matches("(?i)^[0-9a-f]+$") && (raw.matches("(?i).*[a-f].*") || raw.length() == 6)) {
      int v = parseHexStrict(raw, raw);
      if (v >= 0x7E0000 && v <= 0x7FFFFF) {
        return v - 0x7E0000;
      }
      if (v >= 0 && v <= 0x1FFFF) {
        return v;
      }
    }
    try {
      int dec = Integer.parseInt(raw);
      if (dec >= 0x7E0000 && dec <= 0x7FFFFF) return dec - 0x7E0000;
      if (dec < 0 || dec > 0x1FFFF) {
        throw new IllegalArgumentException("WRAM offset out of range: '" + raw + "'");
      }
      return dec;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid WRAM address: '" + raw + "'");
    }
  }

  private static String stripHexPrefix(String s) {
    if (s.startsWith("$")) return s.substring(1);
    if (s.startsWith("0x") || s.startsWith("0X")) return s.substring(2);
    return s;
  }

  private static int parseHexStrict(String hex, String originalToken) {
    if (hex == null || hex.isEmpty()) {
      throw new IllegalArgumentException("Invalid hexadecimal address: '" + originalToken + "'");
    }
    try {
      return Integer.parseUnsignedInt(hex, 16);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid hexadecimal address: '" + originalToken + "'");
    }
  }
}
