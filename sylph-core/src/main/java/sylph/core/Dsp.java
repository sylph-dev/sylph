package sylph.core;

import java.util.Arrays;

/**
 * SNES S-DSP audio processor.
 * Ported from LakeSnes dsp.c (MIT License).
 */
public final class Dsp {
  private static final int[] RATE_VALUES = {
    0, 2048, 1536, 1280, 1024, 768, 640, 512,
    384, 320, 256, 192, 160, 128, 96, 80,
    64, 48, 40, 32, 24, 20, 16, 12,
    10, 8, 6, 5, 4, 3, 2, 1
  };

  private static final int[] RATE_OFFSETS = {
    0, 0, 1040, 536, 0, 1040, 536, 0, 1040, 536, 0, 1040, 536, 0, 1040, 536,
    0, 1040, 536, 0, 1040, 536, 0, 1040, 536, 0, 1040, 536, 0, 1040, 536, 0
  };

  private static final int[] GAUSS_VALUES = {
    0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000, 0x000,
    0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x001, 0x002, 0x002, 0x002, 0x002, 0x002,
    0x002, 0x002, 0x003, 0x003, 0x003, 0x003, 0x003, 0x004, 0x004, 0x004, 0x004, 0x004, 0x005, 0x005, 0x005, 0x005,
    0x006, 0x006, 0x006, 0x006, 0x007, 0x007, 0x007, 0x008, 0x008, 0x008, 0x009, 0x009, 0x009, 0x00a, 0x00a, 0x00a,
    0x00b, 0x00b, 0x00b, 0x00c, 0x00c, 0x00d, 0x00d, 0x00e, 0x00e, 0x00f, 0x00f, 0x00f, 0x010, 0x010, 0x011, 0x011,
    0x012, 0x013, 0x013, 0x014, 0x014, 0x015, 0x015, 0x016, 0x017, 0x017, 0x018, 0x018, 0x019, 0x01a, 0x01b, 0x01b,
    0x01c, 0x01d, 0x01d, 0x01e, 0x01f, 0x020, 0x020, 0x021, 0x022, 0x023, 0x024, 0x024, 0x025, 0x026, 0x027, 0x028,
    0x029, 0x02a, 0x02b, 0x02c, 0x02d, 0x02e, 0x02f, 0x030, 0x031, 0x032, 0x033, 0x034, 0x035, 0x036, 0x037, 0x038,
    0x03a, 0x03b, 0x03c, 0x03d, 0x03e, 0x040, 0x041, 0x042, 0x043, 0x045, 0x046, 0x047, 0x049, 0x04a, 0x04c, 0x04d,
    0x04e, 0x050, 0x051, 0x053, 0x054, 0x056, 0x057, 0x059, 0x05a, 0x05c, 0x05e, 0x05f, 0x061, 0x063, 0x064, 0x066,
    0x068, 0x06a, 0x06b, 0x06d, 0x06f, 0x071, 0x073, 0x075, 0x076, 0x078, 0x07a, 0x07c, 0x07e, 0x080, 0x082, 0x084,
    0x086, 0x089, 0x08b, 0x08d, 0x08f, 0x091, 0x093, 0x096, 0x098, 0x09a, 0x09c, 0x09f, 0x0a1, 0x0a3, 0x0a6, 0x0a8,
    0x0ab, 0x0ad, 0x0af, 0x0b2, 0x0b4, 0x0b7, 0x0ba, 0x0bc, 0x0bf, 0x0c1, 0x0c4, 0x0c7, 0x0c9, 0x0cc, 0x0cf, 0x0d2,
    0x0d4, 0x0d7, 0x0da, 0x0dd, 0x0e0, 0x0e3, 0x0e6, 0x0e9, 0x0ec, 0x0ef, 0x0f2, 0x0f5, 0x0f8, 0x0fb, 0x0fe, 0x101,
    0x104, 0x107, 0x10b, 0x10e, 0x111, 0x114, 0x118, 0x11b, 0x11e, 0x122, 0x125, 0x129, 0x12c, 0x130, 0x133, 0x137,
    0x13a, 0x13e, 0x141, 0x145, 0x148, 0x14c, 0x150, 0x153, 0x157, 0x15b, 0x15f, 0x162, 0x166, 0x16a, 0x16e, 0x172,
    0x176, 0x17a, 0x17d, 0x181, 0x185, 0x189, 0x18d, 0x191, 0x195, 0x19a, 0x19e, 0x1a2, 0x1a6, 0x1aa, 0x1ae, 0x1b2,
    0x1b7, 0x1bb, 0x1bf, 0x1c3, 0x1c8, 0x1cc, 0x1d0, 0x1d5, 0x1d9, 0x1dd, 0x1e2, 0x1e6, 0x1eb, 0x1ef, 0x1f3, 0x1f8,
    0x1fc, 0x201, 0x205, 0x20a, 0x20f, 0x213, 0x218, 0x21c, 0x221, 0x226, 0x22a, 0x22f, 0x233, 0x238, 0x23d, 0x241,
    0x246, 0x24b, 0x250, 0x254, 0x259, 0x25e, 0x263, 0x267, 0x26c, 0x271, 0x276, 0x27b, 0x280, 0x284, 0x289, 0x28e,
    0x293, 0x298, 0x29d, 0x2a2, 0x2a6, 0x2ab, 0x2b0, 0x2b5, 0x2ba, 0x2bf, 0x2c4, 0x2c9, 0x2ce, 0x2d3, 0x2d8, 0x2dc,
    0x2e1, 0x2e6, 0x2eb, 0x2f0, 0x2f5, 0x2fa, 0x2ff, 0x304, 0x309, 0x30e, 0x313, 0x318, 0x31d, 0x322, 0x326, 0x32b,
    0x330, 0x335, 0x33a, 0x33f, 0x344, 0x349, 0x34e, 0x353, 0x357, 0x35c, 0x361, 0x366, 0x36b, 0x370, 0x374, 0x379,
    0x37e, 0x383, 0x388, 0x38c, 0x391, 0x396, 0x39b, 0x39f, 0x3a4, 0x3a9, 0x3ad, 0x3b2, 0x3b7, 0x3bb, 0x3c0, 0x3c5,
    0x3c9, 0x3ce, 0x3d2, 0x3d7, 0x3dc, 0x3e0, 0x3e5, 0x3e9, 0x3ed, 0x3f2, 0x3f6, 0x3fb, 0x3ff, 0x403, 0x408, 0x40c,
    0x410, 0x415, 0x419, 0x41d, 0x421, 0x425, 0x42a, 0x42e, 0x432, 0x436, 0x43a, 0x43e, 0x442, 0x446, 0x44a, 0x44e,
    0x452, 0x455, 0x459, 0x45d, 0x461, 0x465, 0x468, 0x46c, 0x470, 0x473, 0x477, 0x47a, 0x47e, 0x481, 0x485, 0x488,
    0x48c, 0x48f, 0x492, 0x496, 0x499, 0x49c, 0x49f, 0x4a2, 0x4a6, 0x4a9, 0x4ac, 0x4af, 0x4b2, 0x4b5, 0x4b7, 0x4ba,
    0x4bd, 0x4c0, 0x4c3, 0x4c5, 0x4c8, 0x4cb, 0x4cd, 0x4d0, 0x4d2, 0x4d5, 0x4d7, 0x4d9, 0x4dc, 0x4de, 0x4e0, 0x4e3,
    0x4e5, 0x4e7, 0x4e9, 0x4eb, 0x4ed, 0x4ef, 0x4f1, 0x4f3, 0x4f5, 0x4f6, 0x4f8, 0x4fa, 0x4fb, 0x4fd, 0x4ff, 0x500,
    0x502, 0x503, 0x504, 0x506, 0x507, 0x508, 0x50a, 0x50b, 0x50c, 0x50d, 0x50e, 0x50f, 0x510, 0x511, 0x511, 0x512,
    0x513, 0x514, 0x514, 0x515, 0x516, 0x516, 0x517, 0x517, 0x517, 0x518, 0x518, 0x518, 0x518, 0x518, 0x519, 0x519
  };

  public static final class Channel {
    public int pitch;
    public int pitchCounter;
    public boolean pitchModulation;
    public final short[] decodeBuffer = new short[12];
    public int bufferOffset;
    public int srcn;
    public int decodeOffset;
    public int blockOffset;
    public int brrHeader;
    public boolean useNoise;
    public int startDelay;
    public final int[] adsrRates = new int[4];
    public int adsrState;
    public int sustainLevel;
    public int gainSustainLevel;
    public boolean useGain;
    public int gainMode;
    public boolean directGain;
    public int gainValue;
    public int preclampGain;
    public int gain;
    public boolean keyOn;
    public boolean keyOff;
    public short sampleOut;
    public byte volumeL;
    public byte volumeR;
    public boolean echoEnable;
  }

  private final Apu apu;
  public final int[] ram = new int[0x80];
  public final Channel[] channel = new Channel[8];
  public int counter;
  public int dirPage;
  public boolean evenCycle;
  public boolean mute;
  public boolean reset;
  public byte masterVolumeL;
  public byte masterVolumeR;
  public short sampleOutL;
  public short sampleOutR;
  public short echoOutL;
  public short echoOutR;
  public short noiseSample;
  public int noiseRate;
  public boolean echoWrites;
  public byte echoVolumeL;
  public byte echoVolumeR;
  public byte feedbackVolume;
  public int echoBufferAdr;
  public int echoDelay;
  public int echoLength;
  public int echoBufferIndex;
  public int firBufferIndex;
  public final byte[] firValues = new byte[8];
  public final short[] firBufferL = new short[8];
  public final short[] firBufferR = new short[8];
  public final short[] sampleBuffer = new short[0x400 * 2];
  public int sampleOffset;

  public Dsp(Apu apu) {
    this.apu = apu;
    for (int i = 0; i < 8; i++) {
      channel[i] = new Channel();
    }
  }

  public void reset() {
    Arrays.fill(ram, 0);
    ram[0x7c] = 0xff;
    for (int i = 0; i < 8; i++) {
      Channel ch = channel[i];
      ch.pitch = 0;
      ch.pitchCounter = 0;
      ch.pitchModulation = false;
      Arrays.fill(ch.decodeBuffer, (short) 0);
      ch.bufferOffset = 0;
      ch.srcn = 0;
      ch.decodeOffset = 0;
      ch.blockOffset = 0;
      ch.brrHeader = 0;
      ch.useNoise = false;
      ch.startDelay = 0;
      Arrays.fill(ch.adsrRates, 0);
      ch.adsrState = 0;
      ch.sustainLevel = 0;
      ch.gainSustainLevel = 0;
      ch.useGain = false;
      ch.gainMode = 0;
      ch.directGain = false;
      ch.gainValue = 0;
      ch.preclampGain = 0;
      ch.gain = 0;
      ch.keyOn = false;
      ch.keyOff = false;
      ch.sampleOut = 0;
      ch.volumeL = 0;
      ch.volumeR = 0;
      ch.echoEnable = false;
    }
    counter = 0;
    dirPage = 0;
    evenCycle = true;
    mute = true;
    reset = true;
    masterVolumeL = 0;
    masterVolumeR = 0;
    sampleOutL = 0;
    sampleOutR = 0;
    echoOutL = 0;
    echoOutR = 0;
    noiseSample = 0x4000;
    noiseRate = 0;
    echoWrites = false;
    echoVolumeL = 0;
    echoVolumeR = 0;
    feedbackVolume = 0;
    echoBufferAdr = 0;
    echoDelay = 0;
    echoLength = 0;
    echoBufferIndex = 0;
    firBufferIndex = 0;
    Arrays.fill(firValues, (byte) 0);
    Arrays.fill(firBufferL, (short) 0);
    Arrays.fill(firBufferR, (short) 0);
    Arrays.fill(sampleBuffer, (short) 0);
    sampleOffset = 0;
  }

  public void cycle() {
    sampleOutL = 0;
    sampleOutR = 0;
    echoOutL = 0;
    echoOutR = 0;
    for (int i = 0; i < 8; i++) {
      cycleChannel(i);
    }
    handleEcho();
    counter = counter == 0 ? 30720 : counter - 1;
    handleNoise();
    evenCycle = !evenCycle;
    if (mute) {
      sampleOutL = 0;
      sampleOutR = 0;
    }
    sampleBuffer[(sampleOffset & 0x3ff) * 2] = sampleOutL;
    sampleBuffer[(sampleOffset & 0x3ff) * 2 + 1] = sampleOutR;
    sampleOffset = (sampleOffset + 1) & 0xffff;
  }

  private static int clamp16(int val) {
    return val < -0x8000 ? -0x8000 : (val > 0x7fff ? 0x7fff : val);
  }

  private static int clip16(int val) {
    return (short) (val & 0xffff);
  }

  private boolean checkCounter(int rate) {
    if (rate == 0) {
      return false;
    }
    return ((counter + RATE_OFFSETS[rate]) % RATE_VALUES[rate]) == 0;
  }

  private void handleEcho() {
    firBufferIndex = (firBufferIndex + 1) & 0x7;
    int adr = (echoBufferAdr + echoBufferIndex) & 0xffff;
    short ramSample =
        (short) ((apu.ram[adr] & 0xff) | ((apu.ram[(adr + 1) & 0xffff] & 0xff) << 8));
    firBufferL[firBufferIndex] = (short) (ramSample >> 1);
    ramSample =
        (short)
            ((apu.ram[(adr + 2) & 0xffff] & 0xff)
                | ((apu.ram[(adr + 3) & 0xffff] & 0xff) << 8));
    firBufferR[firBufferIndex] = (short) (ramSample >> 1);
    int sumL = 0;
    int sumR = 0;
    for (int i = 0; i < 8; i++) {
      sumL += (firBufferL[(firBufferIndex + i + 1) & 0x7] * firValues[i]) >> 6;
      sumR += (firBufferR[(firBufferIndex + i + 1) & 0x7] * firValues[i]) >> 6;
      if (i == 6) {
        sumL = clip16(sumL);
        sumR = clip16(sumR);
      }
    }
    sumL = clamp16(sumL) & ~1;
    sumR = clamp16(sumR) & ~1;
    sampleOutL =
        (short) clamp16(((sampleOutL * masterVolumeL) >> 7) + ((sumL * echoVolumeL) >> 7));
    sampleOutR =
        (short) clamp16(((sampleOutR * masterVolumeR) >> 7) + ((sumR * echoVolumeR) >> 7));
    int echoL = clamp16(echoOutL + clip16((sumL * feedbackVolume) >> 7)) & ~1;
    int echoR = clamp16(echoOutR + clip16((sumR * feedbackVolume) >> 7)) & ~1;
    if (echoWrites) {
      apu.ram[adr] = (byte) (echoL & 0xff);
      apu.ram[(adr + 1) & 0xffff] = (byte) (echoL >> 8);
      apu.ram[(adr + 2) & 0xffff] = (byte) (echoR & 0xff);
      apu.ram[(adr + 3) & 0xffff] = (byte) (echoR >> 8);
    }
    if (echoBufferIndex == 0) {
      echoLength = (echoDelay * 4) & 0xffff;
    }
    echoBufferIndex = (echoBufferIndex + 4) & 0xffff;
    if (echoBufferIndex >= echoLength) {
      echoBufferIndex = 0;
    }
  }

  private void cycleChannel(int chIdx) {
    Channel ch = channel[chIdx];
    int pitch = ch.pitch;
    if (chIdx > 0 && ch.pitchModulation) {
      pitch += ((channel[chIdx - 1].sampleOut >> 5) * pitch) >> 10;
    }
    ch.brrHeader = apu.ram[ch.decodeOffset & 0xffff] & 0xff;
    int samplePointer = (dirPage + 4 * ch.srcn) & 0xffff;
    if (ch.startDelay == 0) {
      samplePointer = (samplePointer + 2) & 0xffff;
    }
    int sampleAdr =
        (apu.ram[samplePointer] & 0xff) | ((apu.ram[(samplePointer + 1) & 0xffff] & 0xff) << 8);
    if (ch.startDelay > 0) {
      if (ch.startDelay == 5) {
        ch.decodeOffset = sampleAdr;
        ch.blockOffset = 1;
        ch.bufferOffset = 0;
        ch.brrHeader = 0;
        ram[0x7c] &= ~(1 << chIdx);
      }
      ch.gain = 0;
      ch.startDelay--;
      ch.pitchCounter = 0;
      if (ch.startDelay > 0 && ch.startDelay < 4) {
        ch.pitchCounter = 0x4000;
      }
      pitch = 0;
    }
    int sample;
    if (ch.useNoise) {
      sample = clip16(noiseSample * 2);
    } else {
      sample = getSample(chIdx);
    }
    sample = ((sample * ch.gain) >> 11) & ~1;
    if (reset || (ch.brrHeader & 0x03) == 1) {
      ch.adsrState = 3;
      ch.gain = 0;
    }
    if (evenCycle) {
      if (ch.keyOff) {
        ch.adsrState = 3;
      }
      if (ch.keyOn) {
        ch.startDelay = 5;
        ch.adsrState = 0;
        ch.keyOn = false;
      }
    }
    if (ch.startDelay == 0) {
      handleGain(chIdx);
    }
    if (ch.pitchCounter >= 0x4000) {
      decodeBrr(chIdx);
      if (ch.blockOffset >= 7) {
        if ((ch.brrHeader & 0x1) != 0) {
          ch.decodeOffset = sampleAdr;
          ram[0x7c] |= 1 << chIdx;
        } else {
          ch.decodeOffset = (ch.decodeOffset + 9) & 0xffff;
        }
        ch.blockOffset = 1;
      } else {
        ch.blockOffset += 2;
      }
    }
    ch.pitchCounter &= 0x3fff;
    ch.pitchCounter += pitch;
    if (ch.pitchCounter > 0x7fff) {
      ch.pitchCounter = 0x7fff;
    }
    ram[(chIdx << 4) | 8] = (ch.gain >>> 4) & 0xff;
    ram[(chIdx << 4) | 9] = (sample >>> 8) & 0xff;
    ch.sampleOut = (short) sample;
    sampleOutL = (short) clamp16(sampleOutL + ((sample * ch.volumeL) >> 7));
    sampleOutR = (short) clamp16(sampleOutR + ((sample * ch.volumeR) >> 7));
    if (ch.echoEnable) {
      echoOutL = (short) clamp16(echoOutL + ((sample * ch.volumeL) >> 7));
      echoOutR = (short) clamp16(echoOutR + ((sample * ch.volumeR) >> 7));
    }
  }

  private void handleGain(int chIdx) {
    Channel ch = channel[chIdx];
    int newGain = ch.gain;
    int rate = 0;
    if (ch.adsrState == 3) {
      rate = 31;
      newGain -= 8;
    } else {
      if (!ch.useGain) {
        rate = ch.adsrRates[ch.adsrState];
        switch (ch.adsrState) {
          case 0 -> newGain += rate == 31 ? 1024 : 32;
          case 1, 2 -> newGain -= ((newGain - 1) >> 8) + 1;
          default -> {}
        }
      } else {
        if (!ch.directGain) {
          rate = ch.adsrRates[3];
          switch (ch.gainMode) {
            case 0 -> newGain -= 32;
            case 1 -> newGain -= ((newGain - 1) >> 8) + 1;
            case 2 -> newGain += 32;
            case 3 -> newGain += (ch.preclampGain < 0x600) ? 32 : 8;
            default -> {}
          }
        } else {
          rate = 31;
          newGain = ch.gainValue;
        }
      }
    }
    int sustain = ch.useGain ? ch.gainSustainLevel : ch.sustainLevel;
    if (ch.adsrState == 1 && (newGain >> 8) == sustain) {
      ch.adsrState = 2;
    }
    ch.preclampGain = newGain & 0xffff;
    if (newGain < 0 || newGain > 0x7ff) {
      newGain = newGain < 0 ? 0 : 0x7ff;
      if (ch.adsrState == 0) {
        ch.adsrState = 1;
      }
    }
    if (checkCounter(rate)) {
      ch.gain = newGain;
    }
  }

  private short getSample(int chIdx) {
    Channel ch = channel[chIdx];
    int pos = (ch.pitchCounter >>> 12) + ch.bufferOffset;
    int offset = (ch.pitchCounter >>> 4) & 0xff;
    short news = ch.decodeBuffer[(pos + 3) % 12];
    short olds = ch.decodeBuffer[(pos + 2) % 12];
    short olders = ch.decodeBuffer[(pos + 1) % 12];
    short oldests = ch.decodeBuffer[pos % 12];
    int out = (GAUSS_VALUES[0xff - offset] * oldests) >> 11;
    out += (GAUSS_VALUES[0x1ff - offset] * olders) >> 11;
    out += (GAUSS_VALUES[0x100 + offset] * olds) >> 11;
    out = clip16(out) + ((GAUSS_VALUES[offset] * news) >> 11);
    return (short) (clamp16(out) & ~1);
  }

  private void decodeBrr(int chIdx) {
    Channel ch = channel[chIdx];
    int shift = ch.brrHeader >>> 4;
    int filter = (ch.brrHeader & 0xc) >>> 2;
    int bOff = ch.bufferOffset;
    int old = ch.decodeBuffer[bOff == 0 ? 11 : bOff - 1] >> 1;
    int older = ch.decodeBuffer[bOff == 0 ? 10 : bOff - 2] >> 1;
    int curByte = 0;
    for (int i = 0; i < 4; i++) {
      int s;
      if ((i & 1) != 0) {
        s = curByte & 0xf;
      } else {
        curByte = apu.ram[(ch.decodeOffset + ch.blockOffset + (i >> 1)) & 0xffff] & 0xff;
        s = curByte >>> 4;
      }
      if (s > 7) {
        s -= 16;
      }
      if (shift <= 0xc) {
        s = (s << shift) >> 1;
      } else {
        s = (s >> 3) << 12;
      }
      switch (filter) {
        case 1 -> s += old + (-old >> 4);
        case 2 -> s += 2 * old + ((3 * -old) >> 5) - older + (older >> 4);
        case 3 -> s += 2 * old + ((13 * -old) >> 6) - older + ((3 * older) >> 4);
        default -> {}
      }
      ch.decodeBuffer[bOff + i] = (short) (clamp16(s) * 2);
      older = old;
      old = ch.decodeBuffer[bOff + i] >> 1;
    }
    ch.bufferOffset += 4;
    if (ch.bufferOffset >= 12) {
      ch.bufferOffset = 0;
    }
  }

  private void handleNoise() {
    if (checkCounter(noiseRate)) {
      int bit = (noiseSample & 1) ^ ((noiseSample >> 1) & 1);
      noiseSample = (short) (((noiseSample >> 1) & 0x3fff) | (bit << 14));
    }
  }

  public int read(int adr) {
    return ram[adr & 0x7f];
  }

  public void write(int adr, int val) {
    adr &= 0x7f;
    val &= 0xff;
    int ch = adr >>> 4;
    switch (adr) {
      case 0x00, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70 -> channel[ch].volumeL = (byte) val;
      case 0x01, 0x11, 0x21, 0x31, 0x41, 0x51, 0x61, 0x71 -> channel[ch].volumeR = (byte) val;
      case 0x02, 0x12, 0x22, 0x32, 0x42, 0x52, 0x62, 0x72 ->
          channel[ch].pitch = (channel[ch].pitch & 0x3f00) | val;
      case 0x03, 0x13, 0x23, 0x33, 0x43, 0x53, 0x63, 0x73 ->
          channel[ch].pitch = ((channel[ch].pitch & 0x00ff) | (val << 8)) & 0x3fff;
      case 0x04, 0x14, 0x24, 0x34, 0x44, 0x54, 0x64, 0x74 -> channel[ch].srcn = val;
      case 0x05, 0x15, 0x25, 0x35, 0x45, 0x55, 0x65, 0x75 -> {
        channel[ch].adsrRates[0] = (val & 0xf) * 2 + 1;
        channel[ch].adsrRates[1] = ((val & 0x70) >>> 4) * 2 + 16;
        channel[ch].useGain = (val & 0x80) == 0;
      }
      case 0x06, 0x16, 0x26, 0x36, 0x46, 0x56, 0x66, 0x76 -> {
        channel[ch].adsrRates[2] = val & 0x1f;
        channel[ch].sustainLevel = (val & 0xe0) >>> 5;
      }
      case 0x07, 0x17, 0x27, 0x37, 0x47, 0x57, 0x67, 0x77 -> {
        channel[ch].directGain = (val & 0x80) == 0;
        channel[ch].gainMode = (val & 0x60) >>> 5;
        channel[ch].adsrRates[3] = val & 0x1f;
        channel[ch].gainValue = (val & 0x7f) * 16;
        channel[ch].gainSustainLevel = (val & 0xe0) >>> 5;
      }
      case 0x0c -> masterVolumeL = (byte) val;
      case 0x1c -> masterVolumeR = (byte) val;
      case 0x2c -> echoVolumeL = (byte) val;
      case 0x3c -> echoVolumeR = (byte) val;
      case 0x4c -> {
        for (int i = 0; i < 8; i++) {
          channel[i].keyOn = (val & (1 << i)) != 0;
        }
      }
      case 0x5c -> {
        for (int i = 0; i < 8; i++) {
          channel[i].keyOff = (val & (1 << i)) != 0;
        }
      }
      case 0x6c -> {
        reset = (val & 0x80) != 0;
        mute = (val & 0x40) != 0;
        echoWrites = (val & 0x20) == 0;
        noiseRate = val & 0x1f;
      }
      case 0x7c -> val = 0;
      case 0x0d -> feedbackVolume = (byte) val;
      case 0x2d -> {
        for (int i = 0; i < 8; i++) {
          channel[i].pitchModulation = (val & (1 << i)) != 0;
        }
      }
      case 0x3d -> {
        for (int i = 0; i < 8; i++) {
          channel[i].useNoise = (val & (1 << i)) != 0;
        }
      }
      case 0x4d -> {
        for (int i = 0; i < 8; i++) {
          channel[i].echoEnable = (val & (1 << i)) != 0;
        }
      }
      case 0x5d -> dirPage = val << 8;
      case 0x6d -> echoBufferAdr = val << 8;
      case 0x7d -> echoDelay = (val & 0xf) * 512;
      case 0x0f, 0x1f, 0x2f, 0x3f, 0x4f, 0x5f, 0x6f, 0x7f -> firValues[ch] = (byte) val;
      default -> {}
    }
    ram[adr] = val;
  }
}
