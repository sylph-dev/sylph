package sylph.core;

import java.util.Arrays;

/**
 * Deterministic SNES (Super Famicom) machine coordinator.
 * Ported from LakeSnes snes.c (MIT License) with side-effect-free peek/poke,
 * overclock mode, deterministic RAM initialization, and state hashing.
 */
public final class Snes {
  // SPC700 runs at ~32040 * 32 Hz (1,025,280 Hz); real NTSC/PAL SNES master clocks are
  // 21,477,272 Hz (~60.0988 Hz, not 1364*262*60) and 21,281,370 Hz (~50.007 Hz).
  private static final double APU_CYCLES_PER_MASTER = (32040.0 * 32.0) / 21_477_272.0;
  private static final double APU_CYCLES_PER_MASTER_PAL = (32040.0 * 32.0) / 21_281_370.0;

  public final Cpu65816 cpu;
  public final Apu apu;
  public final Ppu ppu;
  public final Dma dma;
  public final Cart cart;
  public final Input input1;
  public final Input input2;

  public boolean palTiming;

  // 128 KB Work RAM ($7E0000-$7FFFFF)
  public final byte[] ram = new byte[0x20000];
  public int ramAdr;

  // Frame / positional timing
  public int hPos;
  public int vPos;
  public int frames;
  public long cycles;
  public long syncCycle;
  public double apuCatchupCycles;

  // NMI / IRQ
  public boolean hIrqEnabled;
  public boolean vIrqEnabled;
  public boolean nmiEnabled;
  public int hTimer;
  public int vTimer;
  public boolean inNmi;
  public boolean irqCondition;
  public boolean inIrq;
  public boolean inVblank;

  // Joypad auto-read ($4218-$421F)
  public final int[] portAutoRead = new int[4];
  public boolean autoJoyRead;
  public int autoJoyTimer;
  public boolean ppuLatch;

  // Hardware multiply/divide ($4202-$4206, $4214-$4217)
  public int multiplyA;
  public int multiplyResult;
  public int divideA;
  public int divideResult;

  // Bus / speed
  public boolean fastMem;
  public int openBus;
  public int cpuOverclock = 1; // 1 = normal, 2 = 2x, 4 = 4x (lag-free reference mode)
  public byte powerOnRamFill = 0x55;

  // Optional instrumentation hooks
  public DebugHooks debugHooks;

  public void setDebugHooks(DebugHooks hooks) {
    this.debugHooks = hooks;
  }

  public Snes() {
    this.cpu = new Cpu65816(this);
    this.apu = new Apu(this);
    this.dma = new Dma(this);
    this.ppu = new Ppu(this);
    this.cart = new Cart(this);
    this.input1 = new Input();
    this.input2 = new Input();
    this.palTiming = false;
  }

  /**
   * Creates an independent machine that shares {@code live}'s ROM image (read-only) and timing
   * configuration. The clone's state is undefined until {@link SaveState#load} is applied; it is
   * meant for headless branch workers (e.g. parallel {@code sylph_sim}), never for the live session.
   */
  public static Snes forkFrom(Snes live) {
    Snes s = new Snes();
    s.cart.shareFrom(live.cart);
    s.palTiming = live.palTiming;
    s.cpuOverclock = live.cpuOverclock;
    s.powerOnRamFill = live.powerOnRamFill;
    s.reset(true);
    return s;
  }

  /** True when this machine runs the same ROM image instance as {@code other} (fork compatible). */
  public boolean sharesRomWith(Snes other) {
    return other != null && cart.rom == other.cart.rom && cart.type == other.cart.type
        && cart.ramSize == other.cart.ramSize;
  }

  public CartHeader loadRom(byte[] rawData) {
    CartHeader header = CartHeader.parse(rawData);
    cart.load(header, rawData);
    reset(true);
    palTiming = header.pal;
    return header;
  }

  public void reset(boolean hard) {
    cpu.reset(hard);
    apu.reset();
    dma.reset();
    ppu.reset();
    input1.reset();
    input2.reset();
    cart.reset();
    if (hard) {
      Arrays.fill(ram, powerOnRamFill);
    }
    ramAdr = 0;
    hPos = 0;
    vPos = 0;
    frames = 0;
    cycles = 0;
    syncCycle = 0;
    apuCatchupCycles = 0.0;
    hIrqEnabled = false;
    vIrqEnabled = false;
    nmiEnabled = false;
    hTimer = 0x1ff;
    vTimer = 0x1ff;
    inNmi = false;
    irqCondition = false;
    inIrq = false;
    inVblank = false;
    Arrays.fill(portAutoRead, 0);
    autoJoyRead = false;
    autoJoyTimer = 0;
    ppuLatch = false;
    multiplyA = 0xff;
    multiplyResult = 0xfe01;
    divideA = 0xffff;
    divideResult = 0x101;
    fastMem = false;
    openBus = 0;
  }

  /**
   * Advances emulation by exactly one frame, stopping at the start of VBlank
   * (right as inVblank becomes true and auto-joypad read has latched).
   */
  public void runFrame() {
    while (inVblank) {
      cpu.runOpcode();
    }
    int frame = frames;
    while (!inVblank && frame == frames) {
      cpu.runOpcode();
    }
    catchupApu();
  }

  public void setButtonState(int player, String buttonName, boolean pressed) {
    int bit = Input.buttonBitIndex(buttonName);
    setButtonBit(player, bit, pressed);
  }

  public void setButtonBit(int player, int bitIndex, boolean pressed) {
    if (player == 1) {
      input1.setButton(bitIndex, pressed);
    } else if (player == 2) {
      input2.setButton(bitIndex, pressed);
    }
  }

  public void setControllerMask(int player, int mask) {
    if (player == 1) {
      input1.currentState = mask & 0xffff;
    } else if (player == 2) {
      input2.currentState = mask & 0xffff;
    }
  }

  public void runCycles(int masterCycles) {
    if (hPos + masterCycles >= 536 && hPos < 536) {
      masterCycles += 40;
    }
    for (int i = 0; i < masterCycles; i += 2) {
      runCycle();
    }
  }

  public void syncCycles(boolean start, int syncCycles) {
    if (start) {
      syncCycle = cycles;
      int count = syncCycles - (int) (cycles % syncCycles);
      runCycles(count);
    } else {
      int count = syncCycles - (int) ((cycles - syncCycle) % syncCycles);
      runCycles(count);
    }
  }

  private void runCycle() {
    apuCatchupCycles += (palTiming ? APU_CYCLES_PER_MASTER_PAL : APU_CYCLES_PER_MASTER) * 2.0;
    cycles += 2;
    boolean condition =
        (vIrqEnabled || hIrqEnabled)
            && (vPos == vTimer || !vIrqEnabled)
            && (hPos == hTimer * 4 || !hIrqEnabled);
    if (!irqCondition && condition) {
      inIrq = true;
      cpu.setIrq(true);
    }
    irqCondition = condition;

    if (hPos == 0) {
      boolean startingVblank = false;
      if (vPos == 0) {
        inVblank = false;
        inNmi = false;
        ppu.handleFrameStart();
      } else if (vPos == 225) {
        startingVblank = !ppu.checkOverscan();
      } else if (vPos == 240) {
        if (!inVblank) {
          startingVblank = true;
        }
      }
      if (startingVblank) {
        ppu.handleVblank();
        inVblank = true;
        inNmi = true;
        if (nmiEnabled) {
          cpu.nmi();
        }
      }
    } else if (hPos == 128) {
      if (vPos == 225 && inVblank && autoJoyRead) {
        autoJoyTimer = 4224;
        doAutoJoypad();
      }
    } else if (hPos == 16) {
      if (vPos == 0) {
        dma.hdmaInitRequested = true;
      }
    } else if (hPos == 512) {
      if (!inVblank && vPos > 0) {
        ppu.runLine(vPos);
      }
    } else if (hPos == 1104) {
      if (!inVblank) {
        dma.hdmaRunRequested = true;
      }
    }

    if (autoJoyTimer > 0) {
      autoJoyTimer -= 2;
    }
    hPos += 2;
    if (!palTiming) {
      if ((hPos == 1360 && vPos == 240 && !ppu.evenFrame && !ppu.frameInterlace)
          || hPos == 1364) {
        hPos = 0;
        vPos++;
        if ((vPos == 262 && (!ppu.frameInterlace || !ppu.evenFrame)) || vPos == 263) {
          vPos = 0;
          frames++;
        }
      }
    } else {
      if ((hPos == 1364 && (vPos != 311 || ppu.evenFrame || !ppu.frameInterlace))
          || hPos == 1368) {
        hPos = 0;
        vPos++;
        if ((vPos == 312 && (!ppu.frameInterlace || !ppu.evenFrame)) || vPos == 313) {
          vPos = 0;
          frames++;
        }
      }
    }
  }

  /**
   * Runs the APU up to the CPU's current master-cycle position. {@link #runFrame()} calls this at
   * every frame boundary; instruction-level steppers (e.g. {@code sylph.debug.exec.ExecSession})
   * call it at the same boundary so stepped and frame-run execution stay bit-identical.
   */
  public void catchupApu() {
    int catchup = (int) apuCatchupCycles;
    if (catchup > 0) {
      int ran = apu.runCycles(catchup);
      apuCatchupCycles -= ran;
    }
  }

  public void doAutoJoypad() {
    Arrays.fill(portAutoRead, 0);
    input1.latch(true);
    input2.latch(true);
    input1.latch(false);
    input2.latch(false);
    for (int i = 0; i < 16; i++) {
      int val1 = input1.read();
      portAutoRead[0] |= (val1 & 1) << (15 - i);
      portAutoRead[2] |= ((val1 >>> 1) & 1) << (15 - i);
      int val2 = input2.read();
      portAutoRead[1] |= (val2 & 1) << (15 - i);
      portAutoRead[3] |= ((val2 >>> 1) & 1) << (15 - i);
    }
  }

  public int readBBus(int adr) {
    adr &= 0xff;
    if (adr < 0x40) {
      return ppu.read(adr);
    }
    if (adr < 0x80) {
      catchupApu();
      int port = adr & 0x3;
      if (apuCatchupCycles < 0.0) {
        int delta = apu.outPortWriteCycle[port] - apu.cycles;
        if (delta <= 0 && delta > -32 && apuCatchupCycles < delta) {
          return apu.outPortPrev[port];
        }
      }
      return apu.outPorts[port];
    }
    if (adr == 0x80) {
      int ret = ram[ramAdr] & 0xff;
      ramAdr = (ramAdr + 1) & 0x1ffff;
      return ret;
    }
    return openBus;
  }

  public void writeBBus(int adr, int val) {
    adr &= 0xff;
    val &= 0xff;
    if (adr < 0x40) {
      ppu.write(adr, val);
      return;
    }
    if (adr < 0x80) {
      catchupApu();
      apu.inPorts[adr & 0x3] = val;
      return;
    }
    switch (adr) {
      case 0x80 -> {
        ram[ramAdr] = (byte) val;
        ramAdr = (ramAdr + 1) & 0x1ffff;
      }
      case 0x81 -> ramAdr = (ramAdr & 0x1ff00) | val;
      case 0x82 -> ramAdr = (ramAdr & 0x100ff) | (val << 8);
      case 0x83 -> ramAdr = (ramAdr & 0x0ffff) | ((val & 1) << 16);
      default -> {}
    }
  }

  private int readReg(int adr) {
    return switch (adr) {
      case 0x4210 -> {
        int val = 0x2;
        if (inNmi) val |= 1 << 7;
        inNmi = false;
        yield val | (openBus & 0x70);
      }
      case 0x4211 -> {
        int val = inIrq ? (1 << 7) : 0;
        inIrq = false;
        cpu.setIrq(false);
        yield val | (openBus & 0x7f);
      }
      case 0x4212 -> {
        int val = autoJoyTimer > 0 ? 1 : 0;
        if (hPos < 4 || hPos >= 1096) val |= 1 << 6;
        if (inVblank) val |= 1 << 7;
        yield val | (openBus & 0x3e);
      }
      case 0x4213 -> ppuLatch ? (1 << 7) : 0;
      case 0x4214 -> divideResult & 0xff;
      case 0x4215 -> (divideResult >>> 8) & 0xff;
      case 0x4216 -> multiplyResult & 0xff;
      case 0x4217 -> (multiplyResult >>> 8) & 0xff;
      case 0x4218, 0x421a, 0x421c, 0x421e -> portAutoRead[(adr - 0x4218) / 2] & 0xff;
      case 0x4219, 0x421b, 0x421d, 0x421f -> (portAutoRead[(adr - 0x4219) / 2] >>> 8) & 0xff;
      default -> openBus;
    };
  }

  private void writeReg(int adr, int val) {
    val &= 0xff;
    switch (adr) {
      case 0x4200 -> {
        autoJoyRead = (val & 0x1) != 0;
        if (!autoJoyRead) {
          autoJoyTimer = 0;
        }
        hIrqEnabled = (val & 0x10) != 0;
        vIrqEnabled = (val & 0x20) != 0;
        if (!hIrqEnabled && !vIrqEnabled) {
          inIrq = false;
          cpu.setIrq(false);
        }
        if (!nmiEnabled && (val & 0x80) != 0 && inNmi) {
          cpu.nmi();
        }
        nmiEnabled = (val & 0x80) != 0;
      }
      case 0x4201 -> {
        if ((val & 0x80) == 0 && ppuLatch) {
          ppu.read(0x37);
        }
        ppuLatch = (val & 0x80) != 0;
      }
      case 0x4202 -> multiplyA = val;
      case 0x4203 -> multiplyResult = (multiplyA * val) & 0xffff;
      case 0x4204 -> divideA = (divideA & 0xff00) | val;
      case 0x4205 -> divideA = (divideA & 0x00ff) | (val << 8);
      case 0x4206 -> {
        if (val == 0) {
          divideResult = 0xffff;
          multiplyResult = divideA;
        } else {
          divideResult = (divideA / val) & 0xffff;
          multiplyResult = (divideA % val) & 0xffff;
        }
      }
      case 0x4207 -> hTimer = (hTimer & 0x100) | val;
      case 0x4208 -> hTimer = (hTimer & 0x0ff) | ((val & 1) << 8);
      case 0x4209 -> vTimer = (vTimer & 0x100) | val;
      case 0x420a -> vTimer = (vTimer & 0x0ff) | ((val & 1) << 8);
      case 0x420b -> dma.startDma(val, false);
      case 0x420c -> dma.startDma(val, true);
      case 0x420d -> fastMem = (val & 0x1) != 0;
      default -> {}
    }
  }

  private int rread(int adr) {
    int bank = (adr >>> 16) & 0xff;
    int offset = adr & 0xffff;
    if (bank == 0x7e || bank == 0x7f) {
      return ram[((bank & 1) << 16) | offset] & 0xff;
    }
    if (bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) {
      if (offset < 0x2000) {
        return ram[offset] & 0xff;
      }
      if (offset >= 0x2100 && offset < 0x2200) {
        return readBBus(offset & 0xff);
      }
      if (offset == 0x4016) {
        return input1.read() | (openBus & 0xfc);
      }
      if (offset == 0x4017) {
        return input2.read() | (openBus & 0xe0) | 0x1c;
      }
      if (offset >= 0x4200 && offset < 0x4220) {
        return readReg(offset);
      }
      if (offset >= 0x4300 && offset < 0x4380) {
        return dma.read(offset);
      }
    }
    return cart.read(bank, offset);
  }

  /**
   * Side-effect-free memory peek for agent/debugger/condition inspection.
   */
  public int peek(int adr) {
    int bank = (adr >>> 16) & 0xff;
    int offset = adr & 0xffff;
    if (bank == 0x7e || bank == 0x7f) {
      return ram[((bank & 1) << 16) | offset] & 0xff;
    }
    if (bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) {
      if (offset < 0x2000) {
        return ram[offset] & 0xff;
      }
      if (offset >= 0x4218 && offset <= 0x421f) {
        int idx = (offset - 0x4218) / 2;
        return ((offset & 1) == 0)
            ? (portAutoRead[idx] & 0xff)
            : ((portAutoRead[idx] >>> 8) & 0xff);
      }
      if (offset >= 0x4300 && offset < 0x4380) {
        return dma.read(offset);
      }
    }
    return cart.read(bank, offset);
  }

  public int peek16(int adr) {
    return peek(adr) | (peek(adr + 1) << 8);
  }

  public void poke16(int adr, int val) {
    poke(adr, val & 0xff);
    poke(adr + 1, (val >>> 8) & 0xff);
  }

  /**
   * Direct memory poke for examine-mode experiments.
   */
  public void poke(int adr, int val) {
    val &= 0xff;
    int bank = (adr >>> 16) & 0xff;
    int offset = adr & 0xffff;
    if (bank == 0x7e || bank == 0x7f) {
      ram[((bank & 1) << 16) | offset] = (byte) val;
      return;
    }
    if (bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) {
      if (offset < 0x2000) {
        ram[offset] = (byte) val;
        return;
      }
    }
    cart.write(bank, offset, val);
  }

  public int read(int adr) {
    int val = rread(adr);
    openBus = val & 0xff;
    if (debugHooks != null) {
      debugHooks.onMemoryRead(adr & 0xffffff, openBus, cpu.lastOpcodeBank, cpu.lastOpcodePc);
    }
    return openBus;
  }

  public void write(int adr, int val) {
    val &= 0xff;
    openBus = val;
    int bank = (adr >>> 16) & 0xff;
    int offset = adr & 0xffff;
    int oldVal = peek(adr);
    if (bank == 0x7e || bank == 0x7f) {
      ram[((bank & 1) << 16) | offset] = (byte) val;
    }
    if (bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) {
      if (offset < 0x2000) {
        ram[offset] = (byte) val;
      }
      if (offset >= 0x2100 && offset < 0x2200) {
        writeBBus(offset & 0xff, val);
      }
      if (offset == 0x4016) {
        input1.latch((val & 1) != 0);
        input2.latch((val & 1) != 0);
      }
      if (offset >= 0x4200 && offset < 0x4220) {
        writeReg(offset, val);
      }
      if (offset >= 0x4300 && offset < 0x4380) {
        dma.write(offset, val);
      }
    }
    cart.write(bank, offset, val);
    if (debugHooks != null) {
      debugHooks.onMemoryWrite(adr & 0xffffff, oldVal, val, cpu.lastOpcodeBank, cpu.lastOpcodePc);
    }
  }

  private int getAccessTime(int adr) {
    int bank = (adr >>> 16) & 0xff;
    int offset = adr & 0xffff;
    int base;
    if ((bank < 0x40 || (bank >= 0x80 && bank < 0xc0)) && offset < 0x8000) {
      if (offset < 0x2000 || offset >= 0x6000) {
        base = 8;
      } else if (offset < 0x4000 || offset >= 0x4200) {
        base = 6;
      } else {
        base = 12;
      }
    } else {
      base = (fastMem && bank >= 0x80) ? 6 : 8;
    }
    if (cpuOverclock > 1) {
      int scaled = (base / cpuOverclock) & ~1;
      return Math.max(2, scaled);
    }
    return base;
  }

  public void cpuIdle(boolean waiting) {
    int cyc = cpuOverclock > 1 ? Math.max(2, (6 / cpuOverclock) & ~1) : 6;
    dma.handleDma(cyc);
    runCycles(cyc);
  }

  public int cpuRead(int adr) {
    int cyc = getAccessTime(adr);
    dma.handleDma(cyc);
    runCycles(cyc);
    return read(adr);
  }

  public void cpuWrite(int adr, int val) {
    int cyc = getAccessTime(adr);
    dma.handleDma(cyc);
    runCycles(cyc);
    write(adr, val);
  }

  public long wramHash() {
    long h = 0xcbf29ce484222325L;
    for (byte b : ram) {
      h ^= (b & 0xff);
      h *= 0x100000001b3L;
    }
    return h;
  }

  public long vramHash() {
    long h = 0xcbf29ce484222325L;
    for (int w : ppu.vram) {
      h ^= (w & 0xffff);
      h *= 0x100000001b3L;
    }
    return h;
  }

  public long cgramHash() {
    long h = 0xcbf29ce484222325L;
    for (int w : ppu.cgram) {
      h ^= (w & 0xffff);
      h *= 0x100000001b3L;
    }
    return h;
  }

  public long oamHash() {
    long h = 0xcbf29ce484222325L;
    for (int w : ppu.oam) {
      h ^= (w & 0xffff);
      h *= 0x100000001b3L;
    }
    for (int b : ppu.highOam) {
      h ^= (b & 0xff);
      h *= 0x100000001b3L;
    }
    return h;
  }

  public String stateHashHex() {
    long h = 0xcbf29ce484222325L;
    h = mix(h, wramHash());
    h = mix(h, vramHash());
    h = mix(h, cgramHash());
    h = mix(h, oamHash());
    h = mix(h, cpu.pc | (cpu.k << 16));
    h = mix(h, cpu.a | (cpu.x << 16));
    h = mix(h, cpu.y | (cpu.sp << 16));
    h = mix(h, cpu.dp | (cpu.db << 16) | (cpu.getFlags() << 24));
    h = mix(h, frames);
    h = mix(h, cycles);
    return String.format("%016x", h);
  }

  private static long mix(long h, long val) {
    h ^= val;
    h *= 0x100000001b3L;
    return h;
  }
}
