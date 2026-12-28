package sylph.core;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Clean-room, pure-Java soft-patcher supporting standard BPS (Beat Patch System 1.0 with full
 * source/target/patch CRC32 verification), IPS (including RLE records and EOF truncation), and
 * IPS32 (32-bit offsets with {@code EEOF} sentinel).
 *
 * <p>Patches are applied strictly in memory; the caller's source array is never mutated.
 */
public final class Patcher {

  /** Maximum permitted patched ROM output size (16 MiB). */
  public static final int MAX_OUTPUT_BYTES = 16 * 1024 * 1024;

  private static final int BPS_MIN_BYTES = 4 + 3 + 12;
  private static final int IPS_EOF = 0x454F46; // "EOF"
  private static final long IPS32_EOF = 0x45454F46L; // "EEOF"

  private Patcher() {}

  /**
   * Detects the patch format from its magic bytes: {@code "bps"}, {@code "ips"}, {@code "ips32"},
   * or {@code null} if unrecognized.
   */
  public static String detectFormat(byte[] patch) {
    if (patch == null) {
      return null;
    }
    if (hasAsciiPrefix(patch, "BPS1")) {
      return "bps";
    }
    if (hasAsciiPrefix(patch, "PATCH")) {
      return "ips";
    }
    if (hasAsciiPrefix(patch, "IPS32")) {
      return "ips32";
    }
    return null;
  }

  /** Returns true when {@code patch} starts with a recognized BPS/IPS/IPS32 signature. */
  public static boolean isPatchBytes(byte[] patch) {
    return detectFormat(patch) != null;
  }

  /** Returns true when {@code filename} ends with {@code .bps}, {@code .ips}, or {@code .ips32}. */
  public static boolean isPatchFilename(String filename) {
    if (filename == null) {
      return false;
    }
    String lower = filename.trim().toLowerCase(Locale.ROOT);
    return lower.endsWith(".bps") || lower.endsWith(".ips") || lower.endsWith(".ips32");
  }

  /**
   * Applies a BPS, IPS, or IPS32 patch to {@code source}, returning the newly allocated patched
   * byte array without modifying {@code source}.
   *
   * @throws IllegalArgumentException if the patch format is unsupported, malformed, out of bounds,
   *     exceeds {@link #MAX_OUTPUT_BYTES}, or fails BPS CRC32 verification
   */
  public static byte[] apply(byte[] source, byte[] patch) {
    if (source == null) {
      throw new IllegalArgumentException("Source ROM bytes cannot be null");
    }
    if (patch == null || patch.length == 0) {
      throw new IllegalArgumentException("Patch bytes cannot be null or empty");
    }
    String fmt = detectFormat(patch);
    if (fmt == null) {
      throw new IllegalArgumentException(
          "Unrecognized patch format (expected BPS1, PATCH, or IPS32 header)");
    }
    return switch (fmt) {
      case "bps" -> applyBps(source, patch);
      case "ips" -> applyIpsInternal(source, patch, false);
      case "ips32" -> applyIpsInternal(source, patch, true);
      default -> throw new IllegalArgumentException("Unsupported patch format: " + fmt);
    };
  }

  /** Applies a BPS1 patch with full patch, source, and target CRC32 validation. */
  public static byte[] applyBps(byte[] source, byte[] patch) {
    if (source == null) {
      throw new IllegalArgumentException("Source ROM bytes cannot be null");
    }
    if (patch == null || patch.length < BPS_MIN_BYTES || !hasAsciiPrefix(patch, "BPS1")) {
      throw new IllegalArgumentException("Invalid or truncated BPS patch header");
    }
    int payloadEnd = patch.length - 12;
    long expectedSourceCrc = readLe32(patch, payloadEnd);
    long expectedTargetCrc = readLe32(patch, payloadEnd + 4);
    long expectedPatchCrc = readLe32(patch, payloadEnd + 8);

    long actualPatchCrc = crc32(patch, 0, patch.length - 4);
    if (actualPatchCrc != expectedPatchCrc) {
      throw new IllegalArgumentException(
          String.format(
              Locale.ROOT,
              "BPS patch CRC32 mismatch: expected %08x, actual %08x",
              expectedPatchCrc,
              actualPatchCrc));
    }

    int[] pos = {4};
    long sourceSize = readVarInt(patch, pos, payloadEnd);
    long targetSize = readVarInt(patch, pos, payloadEnd);
    long metadataSize = readVarInt(patch, pos, payloadEnd);

    if (sourceSize != source.length) {
      throw new IllegalArgumentException(
          "BPS source size mismatch: expected " + sourceSize + " bytes, got " + source.length);
    }
    long actualSourceCrc = crc32(source, 0, source.length);
    if (actualSourceCrc != expectedSourceCrc) {
      throw new IllegalArgumentException(
          String.format(
              Locale.ROOT,
              "BPS source CRC32 mismatch: expected %08x, actual %08x",
              expectedSourceCrc,
              actualSourceCrc));
    }
    if (targetSize < 0 || targetSize > MAX_OUTPUT_BYTES) {
      throw new IllegalArgumentException(
          "BPS target size out of bounds (" + targetSize + " bytes; max " + MAX_OUTPUT_BYTES + ")");
    }
    if (metadataSize < 0 || pos[0] + metadataSize > payloadEnd) {
      throw new IllegalArgumentException("BPS metadata size exceeds patch bounds");
    }
    pos[0] += (int) metadataSize;

    byte[] target = new byte[(int) targetSize];
    int outputOffset = 0;
    int sourceRelativeOffset = 0;
    int targetRelativeOffset = 0;

    while (pos[0] < payloadEnd) {
      long data = readVarInt(patch, pos, payloadEnd);
      int command = (int) (data & 3L);
      long lengthLong = (data >>> 2) + 1L;
      if (lengthLong <= 0 || outputOffset + lengthLong > target.length) {
        throw new IllegalArgumentException("BPS command overflows target output size");
      }
      int length = (int) lengthLong;
      switch (command) {
        case 0 -> { // SourceRead
          if ((long) outputOffset + length > source.length) {
            throw new IllegalArgumentException("BPS SourceRead extends past end of source ROM");
          }
          System.arraycopy(source, outputOffset, target, outputOffset, length);
          outputOffset += length;
        }
        case 1 -> { // TargetRead
          if ((long) pos[0] + length > payloadEnd) {
            throw new IllegalArgumentException("BPS TargetRead extends past end of patch payload");
          }
          System.arraycopy(patch, pos[0], target, outputOffset, length);
          pos[0] += length;
          outputOffset += length;
        }
        case 2 -> { // SourceCopy
          long rel = readVarInt(patch, pos, payloadEnd);
          long delta = ((rel & 1L) != 0L) ? -(rel >>> 1) : (rel >>> 1);
          long next = sourceRelativeOffset + delta;
          if (next < 0 || next + length > source.length) {
            throw new IllegalArgumentException("BPS SourceCopy out of source bounds");
          }
          sourceRelativeOffset = (int) next;
          System.arraycopy(source, sourceRelativeOffset, target, outputOffset, length);
          sourceRelativeOffset += length;
          outputOffset += length;
        }
        case 3 -> { // TargetCopy (byte-by-byte to support overlapping forward copies)
          long rel = readVarInt(patch, pos, payloadEnd);
          long delta = ((rel & 1L) != 0L) ? -(rel >>> 1) : (rel >>> 1);
          long next = targetRelativeOffset + delta;
          if (next < 0 || next >= outputOffset) {
            throw new IllegalArgumentException("BPS TargetCopy out of written target bounds");
          }
          targetRelativeOffset = (int) next;
          for (int i = 0; i < length; i++) {
            target[outputOffset++] = target[targetRelativeOffset++];
          }
        }
        default -> throw new IllegalStateException("Unexpected BPS command: " + command);
      }
    }

    if (outputOffset != target.length) {
      throw new IllegalArgumentException(
          "BPS patch produced " + outputOffset + " bytes, expected " + target.length);
    }

    long actualTargetCrc = crc32(target, 0, target.length);
    if (actualTargetCrc != expectedTargetCrc) {
      throw new IllegalArgumentException(
          String.format(
              Locale.ROOT,
              "BPS target CRC32 mismatch: expected %08x, actual %08x",
              expectedTargetCrc,
              actualTargetCrc));
    }
    return target;
  }

  /** Applies a standard IPS ({@code PATCH}) or IPS32 ({@code IPS32}) patch. */
  public static byte[] applyIps(byte[] source, byte[] patch) {
    if (patch == null) {
      throw new IllegalArgumentException("Patch bytes cannot be null");
    }
    if (hasAsciiPrefix(patch, "PATCH")) {
      return applyIpsInternal(source, patch, false);
    }
    if (hasAsciiPrefix(patch, "IPS32")) {
      return applyIpsInternal(source, patch, true);
    }
    throw new IllegalArgumentException("Invalid IPS header (expected PATCH or IPS32)");
  }

  private static byte[] applyIpsInternal(byte[] source, byte[] patch, boolean ips32) {
    if (source == null) {
      throw new IllegalArgumentException("Source ROM bytes cannot be null");
    }
    if (source.length > MAX_OUTPUT_BYTES) {
      throw new IllegalArgumentException(
          "Source ROM exceeds maximum size (" + MAX_OUTPUT_BYTES + " bytes)");
    }
    int offsetWidth = ips32 ? 4 : 3;
    long eofMarker = ips32 ? IPS32_EOF : IPS_EOF;
    byte[] out = Arrays.copyOf(source, source.length);
    int pos = 5;
    boolean sawEof = false;

    while (pos < patch.length) {
      if (pos + offsetWidth > patch.length) {
        throw new IllegalArgumentException("Truncated IPS record offset");
      }
      long offset = ips32 ? readBe32(patch, pos) : readBe24(patch, pos);
      pos += offsetWidth;

      if (offset == eofMarker) {
        int remaining = patch.length - pos;
        if (remaining == offsetWidth) {
          long truncLen = ips32 ? readBe32(patch, pos) : readBe24(patch, pos);
          if (truncLen > MAX_OUTPUT_BYTES) {
            throw new IllegalArgumentException(
                "IPS truncation size exceeds max (" + MAX_OUTPUT_BYTES + " bytes)");
          }
          out = Arrays.copyOf(out, (int) truncLen);
        } else if (remaining != 0) {
          throw new IllegalArgumentException(
              "Unexpected trailing bytes after IPS EOF marker (" + remaining + " bytes)");
        }
        sawEof = true;
        break;
      }

      if (pos + 2 > patch.length) {
        throw new IllegalArgumentException("Truncated IPS record length");
      }
      int size = readBe16(patch, pos);
      pos += 2;

      if (size == 0) {
        // RLE record: 2-byte count + 1-byte fill value.
        if (pos + 3 > patch.length) {
          throw new IllegalArgumentException("Truncated IPS RLE record");
        }
        int rleLen = readBe16(patch, pos);
        byte fill = patch[pos + 2];
        pos += 3;
        long end = offset + rleLen;
        if (end > MAX_OUTPUT_BYTES) {
          throw new IllegalArgumentException(
              "IPS RLE record exceeds maximum output size (" + MAX_OUTPUT_BYTES + " bytes)");
        }
        if (end > out.length) {
          out = Arrays.copyOf(out, (int) end);
        }
        Arrays.fill(out, (int) offset, (int) end, fill);
      } else {
        if (pos + size > patch.length) {
          throw new IllegalArgumentException("Truncated IPS record payload");
        }
        long end = offset + size;
        if (end > MAX_OUTPUT_BYTES) {
          throw new IllegalArgumentException(
              "IPS record exceeds maximum output size (" + MAX_OUTPUT_BYTES + " bytes)");
        }
        if (end > out.length) {
          out = Arrays.copyOf(out, (int) end);
        }
        System.arraycopy(patch, pos, out, (int) offset, size);
        pos += size;
      }
    }

    if (!sawEof) {
      throw new IllegalArgumentException("IPS patch is missing EOF marker");
    }
    return out;
  }

  private static boolean hasAsciiPrefix(byte[] data, String prefix) {
    if (data.length < prefix.length()) {
      return false;
    }
    byte[] expected = prefix.getBytes(StandardCharsets.US_ASCII);
    for (int i = 0; i < expected.length; i++) {
      if (data[i] != expected[i]) {
        return false;
      }
    }
    return true;
  }

  private static long readVarInt(byte[] patch, int[] pos, int limit) {
    long data = 0L;
    long shift = 1L;
    while (true) {
      if (pos[0] >= limit) {
        throw new IllegalArgumentException("Truncated BPS variable-length integer");
      }
      int x = patch[pos[0]++] & 0xFF;
      data += (x & 0x7FL) * shift;
      if ((x & 0x80) != 0) {
        return data;
      }
      if (shift > (Long.MAX_VALUE >>> 7)) {
        throw new IllegalArgumentException("BPS variable-length integer overflow");
      }
      shift <<= 7;
      data += shift;
    }
  }

  private static long readLe32(byte[] data, int offset) {
    return (data[offset] & 0xFFL)
        | ((data[offset + 1] & 0xFFL) << 8)
        | ((data[offset + 2] & 0xFFL) << 16)
        | ((data[offset + 3] & 0xFFL) << 24);
  }

  private static int readBe16(byte[] data, int offset) {
    return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
  }

  private static long readBe24(byte[] data, int offset) {
    return ((data[offset] & 0xFFL) << 16)
        | ((data[offset + 1] & 0xFFL) << 8)
        | (data[offset + 2] & 0xFFL);
  }

  private static long readBe32(byte[] data, int offset) {
    return ((data[offset] & 0xFFL) << 24)
        | ((data[offset + 1] & 0xFFL) << 16)
        | ((data[offset + 2] & 0xFFL) << 8)
        | (data[offset + 3] & 0xFFL);
  }

  private static long crc32(byte[] data, int offset, int length) {
    CRC32 crc = new CRC32();
    crc.update(data, offset, length);
    return crc.getValue();
  }
}
