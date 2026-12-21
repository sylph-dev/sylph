package sylph.core;

/**
 * SNES 8-channel General DMA and HDMA controller ($4300-$437F, $420B, $420C).
 * Ported from LakeSnes dma.c (MIT License).
 */
public final class Dma {
  private static final int[][] B_ADR_OFFSETS = {
    {0, 0, 0, 0},
    {0, 1, 0, 1},
    {0, 0, 0, 0},
    {0, 0, 1, 1},
    {0, 1, 2, 3},
    {0, 1, 0, 1},
    {0, 0, 0, 0},
    {0, 0, 1, 1}
  };

  private static final int[] TRANSFER_LENGTH = {1, 2, 2, 4, 4, 4, 2, 4};

  public static final class Channel {
    public int bAdr;
    public int aAdr;
    public int aBank;
    public int size;
    public int indBank;
    public int tableAdr;
    public int repCount;
    public int unusedByte;
    public boolean dmaActive;
    public boolean hdmaActive;
    public int mode;
    public boolean fixed;
    public boolean decrement;
    public boolean indirect;
    public boolean fromB;
    public boolean unusedBit;
    public boolean doTransfer;
    public boolean terminated;
  }

  private final Snes snes;
  public final Channel[] channel = new Channel[8];
  public int dmaState;
  public boolean hdmaInitRequested;
  public boolean hdmaRunRequested;

  public Dma(Snes snes) {
    this.snes = snes;
    for (int i = 0; i < 8; i++) {
      channel[i] = new Channel();
    }
  }

  public void reset() {
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      ch.bAdr = 0xff;
      ch.aAdr = 0xffff;
      ch.aBank = 0xff;
      ch.size = 0xffff;
      ch.indBank = 0xff;
      ch.tableAdr = 0xffff;
      ch.repCount = 0xff;
      ch.unusedByte = 0xff;
      ch.dmaActive = false;
      ch.hdmaActive = false;
      ch.mode = 7;
      ch.fixed = true;
      ch.decrement = true;
      ch.indirect = true;
      ch.fromB = true;
      ch.unusedBit = true;
      ch.doTransfer = false;
      ch.terminated = false;
    }
    dmaState = 0;
    hdmaInitRequested = false;
    hdmaRunRequested = false;
  }

  public int read(int adr) {
    int c = (adr & 0x70) >>> 4;
    Channel ch = channel[c];
    return switch (adr & 0xf) {
      case 0x0 -> {
        int val = ch.mode;
        if (ch.fixed) val |= 1 << 3;
        if (ch.decrement) val |= 1 << 4;
        if (ch.unusedBit) val |= 1 << 5;
        if (ch.indirect) val |= 1 << 6;
        if (ch.fromB) val |= 1 << 7;
        yield val;
      }
      case 0x1 -> ch.bAdr;
      case 0x2 -> ch.aAdr & 0xff;
      case 0x3 -> (ch.aAdr >>> 8) & 0xff;
      case 0x4 -> ch.aBank;
      case 0x5 -> ch.size & 0xff;
      case 0x6 -> (ch.size >>> 8) & 0xff;
      case 0x7 -> ch.indBank;
      case 0x8 -> ch.tableAdr & 0xff;
      case 0x9 -> (ch.tableAdr >>> 8) & 0xff;
      case 0xa -> ch.repCount;
      case 0xb, 0xf -> ch.unusedByte;
      default -> snes.openBus;
    };
  }

  public void write(int adr, int val) {
    val &= 0xff;
    int c = (adr & 0x70) >>> 4;
    Channel ch = channel[c];
    switch (adr & 0xf) {
      case 0x0 -> {
        ch.mode = val & 0x7;
        ch.fixed = (val & 0x8) != 0;
        ch.decrement = (val & 0x10) != 0;
        ch.unusedBit = (val & 0x20) != 0;
        ch.indirect = (val & 0x40) != 0;
        ch.fromB = (val & 0x80) != 0;
      }
      case 0x1 -> ch.bAdr = val;
      case 0x2 -> ch.aAdr = (ch.aAdr & 0xff00) | val;
      case 0x3 -> ch.aAdr = (ch.aAdr & 0x00ff) | (val << 8);
      case 0x4 -> ch.aBank = val;
      case 0x5 -> ch.size = (ch.size & 0xff00) | val;
      case 0x6 -> ch.size = (ch.size & 0x00ff) | (val << 8);
      case 0x7 -> ch.indBank = val;
      case 0x8 -> ch.tableAdr = (ch.tableAdr & 0xff00) | val;
      case 0x9 -> ch.tableAdr = (ch.tableAdr & 0x00ff) | (val << 8);
      case 0xa -> ch.repCount = val;
      case 0xb, 0xf -> ch.unusedByte = val;
      default -> {}
    }
  }

  private void waitCycle() {
    if (hdmaInitRequested) {
      initHdma(false, 0);
    }
    if (hdmaRunRequested) {
      doHdma(false, 0);
    }
    snes.runCycles(8);
  }

  private void doDma(int cpuCycles) {
    snes.syncCycles(true, 8);
    waitCycle();
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      if (!ch.dmaActive) {
        continue;
      }
      int startAAdr = ch.aAdr;
      int startABank = ch.aBank;
      int startBAdr = ch.bAdr;
      int byteCount = ch.size == 0 ? 0x10000 : ch.size;
      int startVram = snes.ppu.vramPointer;
      int startCgram = snes.ppu.cgramPointer;
      int startOam = snes.ppu.oamAdr;

      waitCycle();
      int offIndex = 0;
      while (ch.dmaActive) {
        waitCycle();
        transferByte(
            ch.aAdr,
            ch.aBank,
            (ch.bAdr + B_ADR_OFFSETS[ch.mode][offIndex++]) & 0xff,
            ch.fromB);
        offIndex &= 3;
        if (!ch.fixed) {
          ch.aAdr = (ch.aAdr + (ch.decrement ? -1 : 1)) & 0xffff;
        }
        ch.size = (ch.size - 1) & 0xffff;
        if (ch.size == 0) {
          ch.dmaActive = false;
        }
      }
      if (snes.debugHooks != null) {
        snes.debugHooks.onDmaTransfer(
            i,
            false,
            ch.fromB,
            startABank,
            startAAdr,
            startBAdr,
            byteCount,
            startVram,
            startCgram,
            startOam);
      }
    }
    snes.syncCycles(false, cpuCycles);
  }

  private void initHdma(boolean doSync, int cpuCycles) {
    hdmaInitRequested = false;
    boolean hdmaEnabled = false;
    for (int i = 0; i < 8; i++) {
      if (channel[i].hdmaActive) {
        hdmaEnabled = true;
      }
      channel[i].doTransfer = false;
      channel[i].terminated = false;
    }
    if (!hdmaEnabled) {
      return;
    }
    if (doSync) {
      snes.syncCycles(true, 8);
    }
    snes.runCycles(8);
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      if (ch.hdmaActive) {
        ch.dmaActive = false;
        snes.runCycles(8);
        ch.tableAdr = ch.aAdr;
        ch.repCount = snes.read((ch.aBank << 16) | ch.tableAdr);
        ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
        if (ch.repCount == 0) {
          ch.terminated = true;
        }
        if (ch.indirect) {
          snes.runCycles(8);
          ch.size = snes.read((ch.aBank << 16) | ch.tableAdr);
          ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
          snes.runCycles(8);
          ch.size |= snes.read((ch.aBank << 16) | ch.tableAdr) << 8;
          ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
        }
        ch.doTransfer = true;
      }
    }
    if (doSync) {
      snes.syncCycles(false, cpuCycles);
    }
  }

  private void doHdma(boolean doSync, int cpuCycles) {
    hdmaRunRequested = false;
    boolean hdmaActive = false;
    int lastActive = 0;
    for (int i = 0; i < 8; i++) {
      if (channel[i].hdmaActive) {
        hdmaActive = true;
        if (!channel[i].terminated) {
          lastActive = i;
        }
      }
    }
    if (!hdmaActive) {
      return;
    }
    if (doSync) {
      snes.syncCycles(true, 8);
    }
    snes.runCycles(8);
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      if (ch.hdmaActive) {
        ch.dmaActive = false;
      }
      if (ch.hdmaActive && !ch.terminated) {
        if (ch.doTransfer) {
          int len = TRANSFER_LENGTH[ch.mode];
          for (int j = 0; j < len; j++) {
            snes.runCycles(8);
            if (ch.indirect) {
              transferByte(
                  ch.size,
                  ch.indBank,
                  (ch.bAdr + B_ADR_OFFSETS[ch.mode][j]) & 0xff,
                  ch.fromB);
              ch.size = (ch.size + 1) & 0xffff;
            } else {
              transferByte(
                  ch.tableAdr,
                  ch.aBank,
                  (ch.bAdr + B_ADR_OFFSETS[ch.mode][j]) & 0xff,
                  ch.fromB);
              ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
            }
          }
        }
      }
    }
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      if (ch.hdmaActive && !ch.terminated) {
        ch.repCount = (ch.repCount - 1) & 0xff;
        ch.doTransfer = (ch.repCount & 0x80) != 0;
        snes.runCycles(8);
        int newRepCount = snes.read((ch.aBank << 16) | ch.tableAdr);
        if ((ch.repCount & 0x7f) == 0) {
          ch.repCount = newRepCount;
          ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
          if (ch.indirect) {
            if (ch.repCount == 0 && i == lastActive) {
              ch.size = 0;
            } else {
              snes.runCycles(8);
              ch.size = snes.read((ch.aBank << 16) | ch.tableAdr);
              ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
            }
            snes.runCycles(8);
            ch.size |= snes.read((ch.aBank << 16) | ch.tableAdr) << 8;
            ch.tableAdr = (ch.tableAdr + 1) & 0xffff;
          }
          if (ch.repCount == 0) {
            ch.terminated = true;
          }
          ch.doTransfer = true;
        }
      }
    }
    if (doSync) {
      snes.syncCycles(false, cpuCycles);
    }
  }

  // Routes A-bus accesses through Snes.read/write so DebugHooks.onMemoryRead/Write fire as
  // documented on DebugHooks (reporting the CPU's lastOpcodeBank/lastOpcodePc).
  private void transferByte(int aAdr, int aBank, int bAdr, boolean fromB) {
    boolean validB =
        !(bAdr == 0x80
            && (aBank == 0x7e
                || aBank == 0x7f
                || ((aBank < 0x40 || (aBank >= 0x80 && aBank < 0xc0)) && aAdr < 0x2000)));
    boolean validA =
        !((aBank < 0x40 || (aBank >= 0x80 && aBank < 0xc0))
            && (aAdr == 0x420b
                || aAdr == 0x420c
                || (aAdr >= 0x4300 && aAdr < 0x4380)
                || (aAdr >= 0x2100 && aAdr < 0x2200)));
    if (fromB) {
      int val = validB ? snes.readBBus(bAdr) : snes.openBus;
      if (validA) {
        snes.write((aBank << 16) | aAdr, val);
      }
    } else {
      int val = validA ? snes.read((aBank << 16) | aAdr) : snes.openBus;
      if (validB) {
        snes.writeBBus(bAdr, val);
      }
    }
  }

  public void handleDma(int cpuCycles) {
    if (hdmaInitRequested && dmaState != 2) {
      initHdma(true, cpuCycles);
    }
    if (hdmaRunRequested && dmaState != 2) {
      doHdma(true, cpuCycles);
    }
    if (dmaState == 1) {
      dmaState = 2;
      return;
    }
    if (dmaState == 2) {
      doDma(cpuCycles);
      dmaState = 0;
    }
  }

  public void startDma(int val, boolean hdma) {
    val &= 0xff;
    for (int i = 0; i < 8; i++) {
      if (hdma) {
        channel[i].hdmaActive = (val & (1 << i)) != 0;
      } else {
        channel[i].dmaActive = (val & (1 << i)) != 0;
      }
    }
    if (!hdma) {
      dmaState = val != 0 ? 1 : 0;
    }
  }
}
