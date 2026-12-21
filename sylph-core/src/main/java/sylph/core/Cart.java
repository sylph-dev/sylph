package sylph.core;

import java.util.Arrays;

/**
 * SNES Cartridge memory mapper (LoROM, HiROM, ExHiROM) + battery SRAM.
 * Ported from LakeSnes cart.c (MIT License).
 */
public final class Cart {
  private final Snes snes;
  public int type;
  /**
   * Bus-visible ROM image, expanded to a power of two by mirroring (e.g. a 12 Mbit / 1.5 MB dump
   * becomes 2 MB with banks $D8..$DF mirroring $D0..$D7). Kept at power-of-two size so masked bus
   * reads stay branch-free and save states (which record {@link #romSize}) remain compatible.
   */
  public byte[] rom = new byte[0];
  public int romSize;
  /**
   * Number of bytes physically present in the dump ("shadow"/phantom mirror banks excluded).
   * All ROM mapping, CDL coverage, and static scans are sized by this value.
   */
  public int physicalRomSize;
  public byte[] ram = new byte[0];
  public int ramSize;
  public CartHeader header;

  // Mirror steps recorded by expandToPowerOfTwo, applied in order: [dst, dst+len) <- [dst-len, dst)
  private int[] mirrorDst = new int[0];
  private int[] mirrorLen = new int[0];
  private byte[] physicalRomCache;

  public Cart(Snes snes) {
    this.snes = snes;
  }

  public void reset() {
    // SRAM is battery-backed; do not clear on soft/hard reset once loaded
  }

  public void load(CartHeader parsedHeader, byte[] rawData) {
    this.header = parsedHeader;
    this.type = parsedHeader.cartType;
    int offset = parsedHeader.hasCopierHeader ? 0x200 : 0;
    int cleanLen = rawData.length - offset;
    byte[] clean = new byte[cleanLen];
    System.arraycopy(rawData, offset, clean, 0, cleanLen);

    java.util.List<int[]> steps = new java.util.ArrayList<>();
    this.rom = expandToPowerOfTwo(clean, steps);
    this.romSize = this.rom.length;
    this.physicalRomSize = Math.min(cleanLen, this.romSize);
    this.mirrorDst = new int[steps.size()];
    this.mirrorLen = new int[steps.size()];
    for (int i = 0; i < steps.size(); i++) {
      mirrorDst[i] = steps.get(i)[0];
      mirrorLen[i] = steps.get(i)[1];
    }
    this.physicalRomCache = null;
    this.ramSize = parsedHeader.effectiveSramSize();
    if (this.ramSize > 0) {
      // Ensure ramSize is a power of two for mask indexing
      int pow2 = 1;
      while (pow2 < this.ramSize) {
        pow2 <<= 1;
      }
      this.ramSize = pow2;
      this.ram = new byte[this.ramSize];
    } else {
      this.ram = new byte[0];
    }
  }

  /**
   * Makes this cart a worker clone of {@code other}: the (read-only) ROM image and mapping are
   * shared, battery SRAM gets its own buffer (its contents come from the next save-state load).
   * Used by parallel {@code sylph_sim} workers ({@link Snes#forkFrom}).
   */
  public void shareFrom(Cart other) {
    this.header = other.header;
    this.type = other.type;
    this.rom = other.rom;
    this.romSize = other.romSize;
    this.physicalRomSize = other.physicalRomSize;
    this.mirrorDst = other.mirrorDst;
    this.mirrorLen = other.mirrorLen;
    this.physicalRomCache = null;
    this.ramSize = other.ramSize;
    this.ram = new byte[other.ram.length];
  }

  public static byte[] expandToPowerOfTwo(byte[] data) {
    return expandToPowerOfTwo(data, null);
  }

  /**
   * Expands {@code data} to a power-of-two image by mirroring trailing chunks (LakeSnes semantics),
   * optionally recording each mirror step as {dstOffset, length} into {@code steps}.
   */
  public static byte[] expandToPowerOfTwo(byte[] data, java.util.List<int[]> steps) {
    int length = data.length;
    int newLength = 0x8000;
    while (length > newLength) {
      newLength <<= 1;
    }
    byte[] newData = new byte[newLength];
    System.arraycopy(data, 0, newData, 0, length);
    int test = 1;
    while (length != newLength) {
      if ((length & test) != 0) {
        System.arraycopy(newData, length - test, newData, length, test);
        if (steps != null) {
          steps.add(new int[] {length, test});
        }
        length += test;
      }
      test <<= 1;
    }
    return newData;
  }

  /**
   * Folds a bus-image ROM offset that lands in a power-of-two mirror ("shadow" bank) back onto the
   * physical dump offset it duplicates. Offsets already inside the physical dump are returned as-is.
   */
  public int foldToPhysicalOffset(int off) {
    if (off < physicalRomSize || off < 0) {
      return off;
    }
    for (int i = mirrorDst.length - 1; i >= 0; i--) {
      if (off >= mirrorDst[i] && off < mirrorDst[i] + mirrorLen[i]) {
        off -= mirrorLen[i];
      }
    }
    return off;
  }

  /** True when {@code off} lies in the mirrored padding beyond the physical dump. */
  public boolean isMirrorOffset(int off) {
    return off >= physicalRomSize && off < romSize;
  }

  /** The physical dump bytes (no mirror banks). Cached; callers must not modify the array. */
  public byte[] physicalRom() {
    if (physicalRomSize >= rom.length) {
      return rom;
    }
    byte[] c = physicalRomCache;
    if (c == null) {
      c = Arrays.copyOf(rom, physicalRomSize);
      physicalRomCache = c;
    }
    return c;
  }

  public int read(int bank, int adr) {
    bank &= 0xff;
    adr &= 0xffff;
    return switch (type) {
      case CartHeader.TYPE_LOROM -> readLorom(bank, adr);
      case CartHeader.TYPE_HIROM -> readHirom(bank, adr);
      case CartHeader.TYPE_EXHIROM -> readExHirom(bank, adr);
      default -> snes.openBus;
    };
  }

  public void write(int bank, int adr, int val) {
    bank &= 0xff;
    adr &= 0xffff;
    val &= 0xff;
    switch (type) {
      case CartHeader.TYPE_LOROM -> writeLorom(bank, adr, val);
      case CartHeader.TYPE_HIROM -> writeHirom(bank, adr, val);
      case CartHeader.TYPE_EXHIROM -> writeExHirom(bank, adr, val);
      default -> {}
    }
  }

  /**
   * Maps a CPU bank:adr to a linear PHYSICAL ROM offset, or -1 if it does not map to ROM.
   * Addresses in power-of-two mirror banks fold onto the physical bytes they duplicate.
   */
  public int toRomOffset(int bank, int adr) {
    int off = toBusRomOffset(bank, adr);
    return off < 0 ? off : foldToPhysicalOffset(off);
  }

  /** Maps a CPU bank:adr to the (unfolded) power-of-two bus-image offset, or -1. */
  public int toBusRomOffset(int bank, int adr) {
    bank &= 0xff;
    adr &= 0xffff;
    if (romSize == 0 || bank == 0x7e || bank == 0x7f) {
      return -1;
    }
    switch (type) {
      case CartHeader.TYPE_LOROM -> {
        if (((bank >= 0x70 && bank < 0x7e) || bank >= 0xf0) && adr < 0x8000 && ramSize > 0) {
          return -1;
        }
        int b = bank & 0x7f;
        if (adr >= 0x8000 || b >= 0x40) {
          return ((b << 15) | (adr & 0x7fff)) & (romSize - 1);
        }
        return -1;
      }
      case CartHeader.TYPE_HIROM -> {
        int b = bank & 0x7f;
        if (b < 0x40 && adr >= 0x6000 && adr < 0x8000 && ramSize > 0) {
          return -1;
        }
        if (adr >= 0x8000 || b >= 0x40) {
          return (((b & 0x3f) << 16) | adr) & (romSize - 1);
        }
        return -1;
      }
      case CartHeader.TYPE_EXHIROM -> {
        if (isExHiromSram(bank, adr)) {
          return -1;
        }
        boolean secondHalf = bank < 0x80;
        int b7 = bank & 0x7f;
        if (adr >= 0x8000 || b7 >= 0x40) {
          return (((b7 & 0x3f) << 16) | (secondHalf ? 0x400000 : 0) | adr) & (romSize - 1);
        }
        return -1;
      }
      default -> {
        return -1;
      }
    }
  }

  /**
   * Maps a linear ROM offset back to canonical CPU bank:adr, or {@code -1} for the WRAM-shadowed
   * ExHiROM windows {@code 0x7E0000..0x7E7FFF} and {@code 0x7F0000..0x7F7FFF} that have no CPU bus
   * mapping.
   */
  public int romOffsetToCpuAddress(int romOffset) {
    if (type == CartHeader.TYPE_LOROM) {
      int bank = (romOffset >> 15) & 0x7f;
      int addr = 0x8000 | (romOffset & 0x7fff);
      return (bank << 16) | addr;
    } else if (type == CartHeader.TYPE_EXHIROM) {
      int addr = romOffset & 0xffff;
      int bank6 = (romOffset >> 16) & 0x3f;
      if ((romOffset & 0x400000) != 0) {
        if (bank6 >= 0x3e) {
          return addr >= 0x8000 ? (bank6 << 16) | addr : -1;
        }
        return ((0x40 | bank6) << 16) | addr;
      }
      return ((0xc0 | bank6) << 16) | addr;
    } else {
      int bank = 0xc0 | ((romOffset >> 16) & 0x3f);
      int addr = romOffset & 0xffff;
      return (bank << 16) | addr;
    }
  }

  private int readLorom(int bank, int adr) {
    if (((bank >= 0x70 && bank < 0x7e) || bank >= 0xf0) && adr < 0x8000 && ramSize > 0) {
      return ram[(((bank & 0xf) << 15) | adr) & (ramSize - 1)] & 0xff;
    }
    bank &= 0x7f;
    if (adr >= 0x8000 || bank >= 0x40) {
      return rom[((bank << 15) | (adr & 0x7fff)) & (romSize - 1)] & 0xff;
    }
    return snes.openBus;
  }

  private void writeLorom(int bank, int adr, int val) {
    if (((bank >= 0x70 && bank < 0x7e) || bank >= 0xf0) && adr < 0x8000 && ramSize > 0) {
      ram[(((bank & 0xf) << 15) | adr) & (ramSize - 1)] = (byte) val;
    }
  }

  private int readHirom(int bank, int adr) {
    bank &= 0x7f;
    if (bank < 0x40 && adr >= 0x6000 && adr < 0x8000 && ramSize > 0) {
      return ram[(((bank & 0x3f) << 13) | (adr & 0x1fff)) & (ramSize - 1)] & 0xff;
    }
    if (adr >= 0x8000 || bank >= 0x40) {
      return rom[(((bank & 0x3f) << 16) | adr) & (romSize - 1)] & 0xff;
    }
    return snes.openBus;
  }

  // ExHiROM (mode $25/$35) maps battery SRAM only in $80..$BF:$6000..$7FFF, not $00..$3F.
  private boolean isExHiromSram(int bank, int adr) {
    return bank >= 0x80 && bank < 0xc0 && adr >= 0x6000 && adr < 0x8000 && ramSize > 0;
  }

  private int readExHirom(int bank, int adr) {
    if (isExHiromSram(bank, adr)) {
      return ram[(((bank & 0x3f) << 13) | (adr & 0x1fff)) & (ramSize - 1)] & 0xff;
    }
    boolean secondHalf = bank < 0x80;
    bank &= 0x7f;
    if (adr >= 0x8000 || bank >= 0x40) {
      return rom[(((bank & 0x3f) << 16) | (secondHalf ? 0x400000 : 0) | adr) & (romSize - 1)]
          & 0xff;
    }
    return snes.openBus;
  }

  private void writeHirom(int bank, int adr, int val) {
    bank &= 0x7f;
    if (bank < 0x40 && adr >= 0x6000 && adr < 0x8000 && ramSize > 0) {
      ram[(((bank & 0x3f) << 13) | (adr & 0x1fff)) & (ramSize - 1)] = (byte) val;
    }
  }

  private void writeExHirom(int bank, int adr, int val) {
    if (isExHiromSram(bank, adr)) {
      ram[(((bank & 0x3f) << 13) | (adr & 0x1fff)) & (ramSize - 1)] = (byte) val;
    }
  }

  public byte[] copySram() {
    return Arrays.copyOf(ram, ram.length);
  }
}
