package sylph.core;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.CRC32;

/**
 * Parsed SNES cartridge header and ROM digest metadata.
 *
 * <p>Supports LoROM, HiROM, and ExHiROM detection (with or without a 512-byte copier header).
 * Note: ExLoROM (header at {@code $407FC0}, map mode {@code $24}/{@code $34}) is not currently a
 * separate mapper type and falls back to the closest standard mapping.
 */
public final class CartHeader {
  public static final int TYPE_NONE = 0;
  public static final int TYPE_LOROM = 1;
  public static final int TYPE_HIROM = 2;
  public static final int TYPE_EXHIROM = 3;

  public final int headerVersion;
  public final String name;
  public final int speed;
  public final int type;
  public final int coprocessor;
  public final int chips;
  /** Extended sub-chip byte at header offset {@code -0x01} ({@code $FFBF}) when {@code maker == 0x33}, else {@code -1}. */
  public final int subChip;
  public final int romSize;
  public final int ramSize;
  public final int region;
  public final int maker;
  public final int version;
  public final int checksumComplement;
  public final int checksum;
  public final int calculatedChecksum;
  public final String makerCode;
  public final String gameCode;
  public final int score;
  public final boolean pal;
  public final int cartType;
  public final boolean hasCopierHeader;
  public final int headerOffset;
  public final int resetVector;
  public final int nmiVectorNative;
  public final int irqVectorNative;
  public final int nmiVectorEmu;
  public final int irqVectorEmu;
  public final String sha256;
  public final String crc32;
  public final int rawFileBytes;

  private CartHeader(
      int headerVersion,
      String name,
      int speed,
      int type,
      int coprocessor,
      int chips,
      int subChip,
      int romSize,
      int ramSize,
      int region,
      int maker,
      int version,
      int checksumComplement,
      int checksum,
      int calculatedChecksum,
      String makerCode,
      String gameCode,
      int score,
      boolean pal,
      int cartType,
      boolean hasCopierHeader,
      int headerOffset,
      int resetVector,
      int nmiVectorNative,
      int irqVectorNative,
      int nmiVectorEmu,
      int irqVectorEmu,
      String sha256,
      String crc32,
      int rawFileBytes) {
    this.headerVersion = headerVersion;
    this.name = name;
    this.speed = speed;
    this.type = type;
    this.coprocessor = coprocessor;
    this.chips = chips;
    this.subChip = subChip;
    this.romSize = romSize;
    this.ramSize = ramSize;
    this.region = region;
    this.maker = maker;
    this.version = version;
    this.checksumComplement = checksumComplement;
    this.checksum = checksum;
    this.calculatedChecksum = calculatedChecksum;
    this.makerCode = makerCode;
    this.gameCode = gameCode;
    this.score = score;
    this.pal = pal;
    this.cartType = cartType;
    this.hasCopierHeader = hasCopierHeader;
    this.headerOffset = headerOffset;
    this.resetVector = resetVector;
    this.nmiVectorNative = nmiVectorNative;
    this.irqVectorNative = irqVectorNative;
    this.nmiVectorEmu = nmiVectorEmu;
    this.irqVectorEmu = irqVectorEmu;
    this.sha256 = sha256;
    this.crc32 = crc32;
    this.rawFileBytes = rawFileBytes;
  }

  public String mappingName() {
    return switch (cartType) {
      case TYPE_LOROM -> "LoROM";
      case TYPE_HIROM -> "HiROM";
      case TYPE_EXHIROM -> "ExHiROM";
      default -> "Unknown";
    };
  }

  public boolean isChecksumValid() {
    return ((checksum + checksumComplement) & 0xffff) == 0xffff
        && checksum == calculatedChecksum;
  }

  public int effectiveSramSize() {
    return chips > 0 ? ramSize : 0;
  }

  /**
   * Returns {@code true} when the cartridge uses only standard ROM/RAM/battery hardware with no
   * unemulated enhancement chip (DSP-1, SA-1, SuperFX, CX4, S-DD1, SPC7110, S-RTC, OBC1, etc.).
   */
  public boolean isSupportedCoprocessor() {
    return coprocessor == 0 && chips <= 2;
  }

  /**
   * Human-readable name for the enhancement chip declared in the cartridge header byte
   * ({@code $FFD6}, plus extended sub-chip byte {@code $FFBF} for {@code headerVersion == 3}), or
   * {@code "None"} for standard ROM/RAM/battery cartridges.
   */
  public String coprocessorName() {
    if (isSupportedCoprocessor()) {
      return "None";
    }
    int chipByte = ((coprocessor & 0x0F) << 4) | (chips & 0x0F);
    return switch (coprocessor & 0x0F) {
      case 0x0 -> (chips >= 3 && chips <= 6)
          ? "DSP-1/2/3/4"
          : String.format("Unknown (0x%02X)", chipByte);
      case 0x1 -> "SuperFX (GSU)";
      case 0x2 -> "OBC1";
      case 0x3 -> "SA-1";
      case 0x4 -> "S-DD1";
      case 0x5 -> "S-RTC";
      case 0xE -> switch (chipByte) {
        case 0xE3 -> "Super Game Boy";
        case 0xE5 -> "BS-X / Satellaview";
        default -> String.format("Other (0x%02X)", chipByte);
      };
      case 0xF -> {
        if (subChip == 0x10) {
          yield "CX4";
        }
        if (subChip == 0x00) {
          yield chipByte == 0xF9 ? "SPC7110 + RTC" : "SPC7110";
        }
        if (subChip == 0x01) {
          yield "ST010/ST011";
        }
        if (subChip == 0x02) {
          yield "ST018";
        }
        yield chipByte == 0xF9
            ? "SPC7110 + RTC"
            : String.format("Custom (0x%02X)", chipByte);
      }
      default -> String.format("Unknown (0x%02X)", chipByte);
    };
  }

  /**
   * Returns a prominent warning message if the cartridge declares an unsupported enhancement chip,
   * or {@code null} when fully supported.
   */
  public String coprocessorWarning() {
    if (isSupportedCoprocessor()) {
      return null;
    }
    int chipByte = ((coprocessor & 0x0F) << 4) | (chips & 0x0F);
    return String.format(
        "Unsupported enhancement chip detected: %s (cartridge type 0x%02X%s). "
            + "Emulation may hang or behave incorrectly.",
        coprocessorName(),
        chipByte,
        subChip >= 0 ? String.format(", sub-chip 0x%02X", subChip) : "");
  }

  public static CartHeader parse(byte[] rawData) {
    if (rawData == null || rawData.length < 0x8000) {
      throw new IllegalArgumentException(
          "ROM too small: " + (rawData == null ? 0 : rawData.length) + " bytes (min 32768)");
    }
    int length = rawData.length;
    int[] locations = {0x7fc0, 0x81c0, 0xffc0, 0x101c0, 0x40ffc0, 0x4101c0};
    int[] minSizes = {0x8000, 0x8200, 0x10000, 0x10200, 0x410000, 0x410200};
    int bestIdx = 0;
    int bestScore = Integer.MIN_VALUE;
    for (int i = 5; i >= 0; i--) {
      if (length >= minSizes[i]) {
        int s = scoreHeader(rawData, length, locations[i]);
        if (s > bestScore) {
          bestScore = s;
          bestIdx = i;
        }
      }
    }
    boolean copierHeader = (bestIdx & 1) != 0;
    int offset = copierHeader ? 0x200 : 0;
    int romLen = length - offset;
    byte[] cleanRom = new byte[romLen];
    System.arraycopy(rawData, offset, cleanRom, 0, romLen);

    int loc = locations[bestIdx] - offset;
    byte[] titleBytes = new byte[21];
    for (int i = 0; i < 21; i++) {
      int ch = cleanRom[loc + i] & 0xff;
      titleBytes[i] = (byte) ((ch >= 0x20 && ch < 0x7f) ? ch : '.');
    }
    String name = new String(titleBytes, StandardCharsets.US_ASCII).stripTrailing();
    int mapByte = cleanRom[loc + 0x15] & 0xff;
    int speed = mapByte >> 4;
    int type = mapByte & 0xf;
    int chipByte = cleanRom[loc + 0x16] & 0xff;
    int coprocessor = chipByte >> 4;
    int chips = chipByte & 0xf;
    int romSizeShift = cleanRom[loc + 0x17] & 0xff;
    int ramSizeShift = cleanRom[loc + 0x18] & 0xff;
    int romSize = romSizeShift <= 16 ? (0x400 << romSizeShift) : romLen;
    int ramSize = ramSizeShift == 0 ? 0 : (0x400 << Math.min(ramSizeShift, 10));
    int region = cleanRom[loc + 0x19] & 0xff;
    int maker = cleanRom[loc + 0x1a] & 0xff;
    int version = cleanRom[loc + 0x1b] & 0xff;
    int complement = ((cleanRom[loc + 0x1d] & 0xff) << 8) | (cleanRom[loc + 0x1c] & 0xff);
    int checksum = ((cleanRom[loc + 0x1f] & 0xff) << 8) | (cleanRom[loc + 0x1e] & 0xff);

    int headerVersion = 1;
    String makerCode = "";
    String gameCode = "";
    int subChip = -1;
    if (maker == 0x33 && loc >= 0x10) {
      headerVersion = 3;
      makerCode = readAscii(cleanRom, loc - 0x10, 2);
      gameCode = readAscii(cleanRom, loc - 0x0e, 4);
      subChip = cleanRom[loc - 0x01] & 0xff;
    } else if ((cleanRom[loc + 0x14] & 0xff) == 0) {
      headerVersion = 2;
    }

    boolean pal = (region >= 0x2 && region <= 0xc) || region == 0x11;
    int cartType = loc < 0x9000 ? TYPE_LOROM : (loc > 0x400000 ? TYPE_EXHIROM : TYPE_HIROM);

    int nmiNative = readWord(cleanRom, loc + 0x2a);
    int irqNative = readWord(cleanRom, loc + 0x2e);
    int nmiEmu = readWord(cleanRom, loc + 0x3a);
    int resetVec = readWord(cleanRom, loc + 0x3c);
    int irqEmu = readWord(cleanRom, loc + 0x3e);

    int calcSum = computeSnesChecksum(cleanRom);
    String sha256 = sha256Hex(cleanRom);
    String crc32 = crc32Hex(cleanRom);

    return new CartHeader(
        headerVersion,
        name,
        speed,
        type,
        coprocessor,
        chips,
        subChip,
        romSize,
        ramSize,
        region,
        maker,
        version,
        complement,
        checksum,
        calcSum,
        makerCode,
        gameCode,
        bestScore,
        pal,
        cartType,
        copierHeader,
        loc,
        resetVec,
        nmiNative,
        irqNative,
        nmiEmu,
        irqEmu,
        sha256,
        crc32,
        length);
  }

  public static int computeSnesChecksum(byte[] rom) {
    byte[] expanded = Cart.expandToPowerOfTwo(rom);
    int sum = 0;
    for (byte b : expanded) {
      sum = (sum + (b & 0xff)) & 0xffff;
    }
    return sum;
  }

  private static int scoreHeader(byte[] data, int length, int location) {
    int speed = (data[location + 0x15] & 0xff) >> 4;
    int type = data[location + 0x15] & 0xf;
    int coprocessor = (data[location + 0x16] & 0xff) >> 4;
    int chips = data[location + 0x16] & 0xf;
    int region = data[location + 0x19] & 0xff;
    int complement = ((data[location + 0x1d] & 0xff) << 8) | (data[location + 0x1c] & 0xff);
    int checksum = ((data[location + 0x1f] & 0xff) << 8) | (data[location + 0x1e] & 0xff);

    int score = 0;
    score += (speed == 2 || speed == 3) ? 5 : -4;
    score += (type <= 3 || type == 5) ? 5 : -2;
    score += (coprocessor <= 5 || coprocessor >= 0xe) ? 5 : -2;
    score += (chips <= 6 || chips == 9 || chips == 0xa) ? 5 : -2;
    score += (region <= 0x14) ? 5 : -2;
    score += ((checksum + complement) == 0xffff) ? 8 : -6;
    int resetVector = (data[location + 0x3c] & 0xff) | ((data[location + 0x3d] & 0xff) << 8);
    score += (resetVector >= 0x8000) ? 8 : -20;

    int opcodeLoc = location + 0x40 - 0x8000 + (resetVector & 0x7fff);
    int opcode = 0xff;
    if (opcodeLoc >= 0 && opcodeLoc < length) {
      opcode = data[opcodeLoc] & 0xff;
    } else {
      score -= 14;
    }
    if (opcode == 0x78 || opcode == 0x18) {
      score += 6;
    }
    if (opcode == 0x4c || opcode == 0x5c || opcode == 0x9c) {
      score += 3;
    }
    if (opcode == 0x00 || opcode == 0xff || opcode == 0xdb) {
      score -= 6;
    }
    return score;
  }

  private static int readWord(byte[] data, int offset) {
    return (data[offset] & 0xff) | ((data[offset + 1] & 0xff) << 8);
  }

  private static String readAscii(byte[] data, int offset, int len) {
    byte[] out = new byte[len];
    for (int i = 0; i < len; i++) {
      int ch = data[offset + i] & 0xff;
      out[i] = (byte) ((ch >= 0x20 && ch < 0x7f) ? ch : '.');
    }
    return new String(out, StandardCharsets.US_ASCII);
  }

  private static String sha256Hex(byte[] data) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String crc32Hex(byte[] data) {
    CRC32 crc = new CRC32();
    crc.update(data);
    return String.format("%08x", crc.getValue());
  }
}
