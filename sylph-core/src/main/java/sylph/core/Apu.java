package sylph.core;

import java.util.Arrays;

/**
 * SNES Audio Processing Unit (SPC700 + S-DSP + 64KB ARAM + 3 timers + IPL boot ROM).
 * Ported from LakeSnes apu.c (MIT License).
 */
public final class Apu {
  private static final int[] BOOT_ROM = {
    0xcd, 0xef, 0xbd, 0xe8, 0x00, 0xc6, 0x1d, 0xd0, 0xfc, 0x8f, 0xaa, 0xf4, 0x8f, 0xbb, 0xf5, 0x78,
    0xcc, 0xf4, 0xd0, 0xfb, 0x2f, 0x19, 0xeb, 0xf4, 0xd0, 0xfc, 0x7e, 0xf4, 0xd0, 0x0b, 0xe4, 0xf5,
    0xcb, 0xf4, 0xd7, 0x00, 0xfc, 0xd0, 0xf3, 0xab, 0x01, 0x10, 0xef, 0x7e, 0xf4, 0x10, 0xeb, 0xba,
    0xf6, 0xda, 0x00, 0xba, 0xf4, 0xc4, 0xf4, 0xdd, 0x5d, 0xd0, 0xdb, 0x1f, 0x00, 0x00, 0xc0, 0xff
  };

  public static final class Timer {
    public int cycles;
    public int divider;
    public int target;
    public int counter;
    public boolean enabled;
  }

  public final Snes snes;
  public final Spc700 spc;
  public final Dsp dsp;
  public final byte[] ram = new byte[0x10000];
  public boolean romReadable;
  public int dspAdr;
  public int cycles;
  public final int[] inPorts = new int[6];
  public final int[] outPorts = new int[4];
  public final int[] outPortPrev = new int[4];
  public final int[] outPortWriteCycle = new int[4];
  public final Timer[] timer = new Timer[3];

  public Apu(Snes snes) {
    this.snes = snes;
    for (int i = 0; i < 3; i++) {
      timer[i] = new Timer();
    }
    this.spc = new Spc700(this);
    this.dsp = new Dsp(this);
  }

  public void reset() {
    spc.reset(true);
    dsp.reset();
    Arrays.fill(ram, (byte) 0);
    dspAdr = 0;
    romReadable = true;
    cycles = 0;
    Arrays.fill(inPorts, 0);
    Arrays.fill(outPorts, 0);
    Arrays.fill(outPortPrev, 0);
    Arrays.fill(outPortWriteCycle, Integer.MIN_VALUE);
    for (int i = 0; i < 3; i++) {
      timer[i].cycles = 0;
      timer[i].divider = 0;
      timer[i].target = 0;
      timer[i].counter = 0;
      timer[i].enabled = false;
    }
  }

  public int runCycles(int wantedCycles) {
    int runCycles = 0;
    int startCycles = cycles;
    while (runCycles < wantedCycles) {
      spc.runOpcode();
      runCycles += (cycles - startCycles);
      startCycles = cycles;
    }
    return runCycles;
  }

  public void cycle() {
    if ((cycles & 0x1f) == 0) {
      dsp.cycle();
    }
    for (int i = 0; i < 3; i++) {
      Timer t = timer[i];
      if (t.cycles == 0) {
        t.cycles = i == 2 ? 16 : 128;
        if (t.enabled) {
          t.divider = (t.divider + 1) & 0xff;
          if (t.divider == t.target) {
            t.divider = 0;
            t.counter = (t.counter + 1) & 0xf;
          }
        }
      }
      t.cycles = (t.cycles - 1) & 0xff;
    }
    cycles++;
  }

  public int read(int adr) {
    adr &= 0xffff;
    switch (adr) {
      case 0xf0, 0xf1, 0xfa, 0xfb, 0xfc -> {
        return 0;
      }
      case 0xf2 -> {
        return dspAdr;
      }
      case 0xf3 -> {
        return dsp.read(dspAdr & 0x7f);
      }
      case 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9 -> {
        return inPorts[adr - 0xf4];
      }
      case 0xfd, 0xfe, 0xff -> {
        int ret = timer[adr - 0xfd].counter;
        timer[adr - 0xfd].counter = 0;
        return ret;
      }
      default -> {}
    }
    if (romReadable && adr >= 0xffc0) {
      return BOOT_ROM[adr - 0xffc0];
    }
    return ram[adr] & 0xff;
  }

  public void write(int adr, int val) {
    adr &= 0xffff;
    val &= 0xff;
    switch (adr) {
      case 0xf0 -> {}
      case 0xf1 -> {
        for (int i = 0; i < 3; i++) {
          boolean en = (val & (1 << i)) != 0;
          if (!timer[i].enabled && en) {
            timer[i].divider = 0;
            timer[i].counter = 0;
          }
          timer[i].enabled = en;
        }
        if ((val & 0x10) != 0) {
          inPorts[0] = 0;
          inPorts[1] = 0;
        }
        if ((val & 0x20) != 0) {
          inPorts[2] = 0;
          inPorts[3] = 0;
        }
        romReadable = (val & 0x80) != 0;
      }
      case 0xf2 -> dspAdr = val;
      case 0xf3 -> {
        if (dspAdr < 0x80) {
          dsp.write(dspAdr, val);
        }
      }
      case 0xf4, 0xf5, 0xf6, 0xf7 -> {
        int port = adr - 0xf4;
        outPortPrev[port] = outPorts[port];
        outPortWriteCycle[port] = cycles;
        outPorts[port] = val;
      }
      case 0xf8, 0xf9 -> inPorts[adr - 0xf4] = val;
      case 0xfa, 0xfb, 0xfc -> timer[adr - 0xfa].target = val;
      default -> {}
    }
    ram[adr] = (byte) val;
  }

  public int spcRead(int adr) {
    cycle();
    return read(adr);
  }

  public void spcWrite(int adr, int val) {
    cycle();
    write(adr, val);
  }

  public void spcIdle(boolean waiting) {
    cycle();
  }
}
