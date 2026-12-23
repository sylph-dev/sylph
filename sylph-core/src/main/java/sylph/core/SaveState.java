package sylph.core;

import java.io.EOFException;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Deterministic binary save-state serializer/deserializer for Snes.
 * Captures the complete machine state (WRAM, VRAM, CGRAM, OAM, ARAM, SRAM, CPU, PPU, DMA, APU, SPC, DSP, Input).
 */
public final class SaveState {
  private static final int MAGIC = 0x53594C50; // 'SYLP'
  private static final int VERSION = 1;

  private SaveState() {}

  public static byte[] save(Snes snes) {
    try {
      Out out = new Out(LAST_SIZE_HINT);
      writeState(snes, out);
      byte[] result = out.toByteArray();
      LAST_SIZE_HINT = Math.max(LAST_SIZE_HINT, result.length);
      return result;
    } catch (IOException e) {
      throw new IllegalStateException("SaveState serialization failed", e);
    }
  }

  /**
   * Serializes into {@code buf} without allocating (for per-frame snapshots in hot loops such as
   * {@code sylph_sim} workers). Returns the state length, or -1 when {@code buf} is too small (size
   * it with {@code save(snes).length}). Bytes past the returned length are left untouched.
   */
  public static int saveInto(Snes snes, byte[] buf) {
    try {
      Out out = new Out(buf);
      writeState(snes, out);
      return out.pos;
    } catch (IndexOutOfBoundsException e) {
      return -1;
    } catch (IOException e) {
      throw new IllegalStateException("SaveState serialization failed", e);
    }
  }

  private static void writeState(Snes snes, Out out) throws IOException {
    {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeInt(snes.cart.type);
      out.writeInt(snes.cart.romSize);
      out.writeInt(snes.cart.ramSize);

      // Snes fields
      out.writeBoolean(snes.palTiming);
      out.writeInt(snes.ramAdr);
      out.writeInt(snes.hPos);
      out.writeInt(snes.vPos);
      out.writeInt(snes.frames);
      out.writeLong(snes.cycles);
      out.writeLong(snes.syncCycle);
      out.writeDouble(snes.apuCatchupCycles);
      out.writeBoolean(snes.hIrqEnabled);
      out.writeBoolean(snes.vIrqEnabled);
      out.writeBoolean(snes.nmiEnabled);
      out.writeInt(snes.hTimer);
      out.writeInt(snes.vTimer);
      out.writeBoolean(snes.inNmi);
      out.writeBoolean(snes.irqCondition);
      out.writeBoolean(snes.inIrq);
      out.writeBoolean(snes.inVblank);
      for (int i = 0; i < 4; i++) {
        out.writeInt(snes.portAutoRead[i]);
      }
      out.writeBoolean(snes.autoJoyRead);
      out.writeInt(snes.autoJoyTimer);
      out.writeBoolean(snes.ppuLatch);
      out.writeInt(snes.multiplyA);
      out.writeInt(snes.multiplyResult);
      out.writeInt(snes.divideA);
      out.writeInt(snes.divideResult);
      out.writeBoolean(snes.fastMem);
      out.writeInt(snes.openBus);
      out.write(snes.ram);

      // CPU
      Cpu65816 cpu = snes.cpu;
      out.writeInt(cpu.a);
      out.writeInt(cpu.x);
      out.writeInt(cpu.y);
      out.writeInt(cpu.sp);
      out.writeInt(cpu.pc);
      out.writeInt(cpu.dp);
      out.writeInt(cpu.k);
      out.writeInt(cpu.db);
      out.writeBoolean(cpu.c);
      out.writeBoolean(cpu.z);
      out.writeBoolean(cpu.v);
      out.writeBoolean(cpu.n);
      out.writeBoolean(cpu.i);
      out.writeBoolean(cpu.d);
      out.writeBoolean(cpu.xf);
      out.writeBoolean(cpu.mf);
      out.writeBoolean(cpu.e);
      out.writeBoolean(cpu.waiting);
      out.writeBoolean(cpu.stopped);
      out.writeBoolean(cpu.irqWanted);
      out.writeBoolean(cpu.nmiWanted);
      out.writeBoolean(cpu.intWanted);
      out.writeBoolean(cpu.resetWanted);

      // DMA
      Dma dma = snes.dma;
      out.writeInt(dma.dmaState);
      out.writeBoolean(dma.hdmaInitRequested);
      out.writeBoolean(dma.hdmaRunRequested);
      for (int i = 0; i < 8; i++) {
        Dma.Channel ch = dma.channel[i];
        out.writeInt(ch.bAdr);
        out.writeInt(ch.aAdr);
        out.writeInt(ch.aBank);
        out.writeInt(ch.size);
        out.writeInt(ch.indBank);
        out.writeInt(ch.tableAdr);
        out.writeInt(ch.repCount);
        out.writeInt(ch.unusedByte);
        out.writeBoolean(ch.dmaActive);
        out.writeBoolean(ch.hdmaActive);
        out.writeInt(ch.mode);
        out.writeBoolean(ch.fixed);
        out.writeBoolean(ch.decrement);
        out.writeBoolean(ch.indirect);
        out.writeBoolean(ch.fromB);
        out.writeBoolean(ch.unusedBit);
        out.writeBoolean(ch.doTransfer);
        out.writeBoolean(ch.terminated);
      }

      // PPU
      Ppu ppu = snes.ppu;
      for (int w : ppu.vram) out.writeShort(w);
      out.writeInt(ppu.vramPointer);
      out.writeBoolean(ppu.vramIncrementOnHigh);
      out.writeInt(ppu.vramIncrement);
      out.writeInt(ppu.vramRemapMode);
      out.writeInt(ppu.vramReadBuffer);
      for (int w : ppu.cgram) out.writeShort(w);
      out.writeInt(ppu.cgramPointer);
      out.writeBoolean(ppu.cgramSecondWrite);
      out.writeInt(ppu.cgramBuffer);
      for (int w : ppu.oam) out.writeShort(w);
      for (int b : ppu.highOam) out.writeByte(b);
      out.writeInt(ppu.oamAdr);
      out.writeInt(ppu.oamAdrWritten);
      out.writeBoolean(ppu.oamInHigh);
      out.writeBoolean(ppu.oamInHighWritten);
      out.writeBoolean(ppu.oamSecondWrite);
      out.writeInt(ppu.oamBuffer);
      out.writeBoolean(ppu.objPriority);
      out.writeInt(ppu.objTileAdr1);
      out.writeInt(ppu.objTileAdr2);
      out.writeInt(ppu.objSize);
      for (int b : ppu.objPixelBuffer) out.writeByte(b);
      for (int b : ppu.objPriorityBuffer) out.writeByte(b);
      out.writeBoolean(ppu.timeOver);
      out.writeBoolean(ppu.rangeOver);
      out.writeBoolean(ppu.objInterlace);
      for (int i = 0; i < 4; i++) {
        Ppu.BgLayer bg = ppu.bgLayer[i];
        out.writeInt(bg.hScroll);
        out.writeInt(bg.vScroll);
        out.writeBoolean(bg.tilemapWider);
        out.writeBoolean(bg.tilemapHigher);
        out.writeInt(bg.tilemapAdr);
        out.writeInt(bg.tileAdr);
        out.writeBoolean(bg.bigTiles);
        out.writeBoolean(bg.mosaicEnabled);
      }
      out.writeInt(ppu.scrollPrev);
      out.writeInt(ppu.scrollPrev2);
      out.writeInt(ppu.mosaicSize);
      out.writeInt(ppu.mosaicStartLine);
      for (int i = 0; i < 5; i++) {
        Ppu.Layer l = ppu.layer[i];
        out.writeBoolean(l.mainScreenEnabled);
        out.writeBoolean(l.subScreenEnabled);
        out.writeBoolean(l.mainScreenWindowed);
        out.writeBoolean(l.subScreenWindowed);
      }
      for (short s : ppu.m7matrix) out.writeShort(s);
      out.writeInt(ppu.m7prev);
      out.writeBoolean(ppu.m7largeField);
      out.writeBoolean(ppu.m7charFill);
      out.writeBoolean(ppu.m7xFlip);
      out.writeBoolean(ppu.m7yFlip);
      out.writeBoolean(ppu.m7extBg);
      out.writeInt(ppu.m7startX);
      out.writeInt(ppu.m7startY);
      for (int i = 0; i < 6; i++) {
        Ppu.WindowLayer wl = ppu.windowLayer[i];
        out.writeBoolean(wl.window1enabled);
        out.writeBoolean(wl.window2enabled);
        out.writeBoolean(wl.window1inversed);
        out.writeBoolean(wl.window2inversed);
        out.writeInt(wl.maskLogic);
      }
      out.writeInt(ppu.window1left);
      out.writeInt(ppu.window1right);
      out.writeInt(ppu.window2left);
      out.writeInt(ppu.window2right);
      out.writeInt(ppu.clipMode);
      out.writeInt(ppu.preventMathMode);
      out.writeBoolean(ppu.addSubscreen);
      out.writeBoolean(ppu.subtractColor);
      out.writeBoolean(ppu.halfColor);
      for (boolean b : ppu.mathEnabled) out.writeBoolean(b);
      out.writeInt(ppu.fixedColorR);
      out.writeInt(ppu.fixedColorG);
      out.writeInt(ppu.fixedColorB);
      out.writeBoolean(ppu.forcedBlank);
      out.writeInt(ppu.brightness);
      out.writeInt(ppu.mode);
      out.writeBoolean(ppu.bg3priority);
      out.writeBoolean(ppu.evenFrame);
      out.writeBoolean(ppu.pseudoHires);
      out.writeBoolean(ppu.overscan);
      out.writeBoolean(ppu.frameOverscan);
      out.writeBoolean(ppu.interlace);
      out.writeBoolean(ppu.frameInterlace);
      out.writeBoolean(ppu.directColor);
      out.writeInt(ppu.hCount);
      out.writeInt(ppu.vCount);
      out.writeBoolean(ppu.hCountSecond);
      out.writeBoolean(ppu.vCountSecond);
      out.writeBoolean(ppu.countersLatched);
      out.writeInt(ppu.ppu1openBus);
      out.writeInt(ppu.ppu2openBus);
      for (int px : ppu.argbFrameBuffer) out.writeInt(px);

      // APU + SPC + DSP
      Apu apu = snes.apu;
      out.writeBoolean(apu.romReadable);
      out.writeInt(apu.dspAdr);
      out.writeInt(apu.cycles);
      for (int b : apu.inPorts) out.writeByte(b);
      for (int b : apu.outPorts) out.writeByte(b);
      for (int i = 0; i < 3; i++) {
        Apu.Timer t = apu.timer[i];
        out.writeInt(t.cycles);
        out.writeInt(t.divider);
        out.writeInt(t.target);
        out.writeInt(t.counter);
        out.writeBoolean(t.enabled);
      }
      out.write(apu.ram);

      Spc700 spc = apu.spc;
      out.writeInt(spc.a);
      out.writeInt(spc.x);
      out.writeInt(spc.y);
      out.writeInt(spc.sp);
      out.writeInt(spc.pc);
      out.writeBoolean(spc.c);
      out.writeBoolean(spc.z);
      out.writeBoolean(spc.v);
      out.writeBoolean(spc.n);
      out.writeBoolean(spc.i);
      out.writeBoolean(spc.h);
      out.writeBoolean(spc.p);
      out.writeBoolean(spc.b);
      out.writeBoolean(spc.stopped);
      out.writeBoolean(spc.resetWanted);

      Dsp dsp = apu.dsp;
      for (int b : dsp.ram) out.writeByte(b);
      out.writeInt(dsp.counter);
      out.writeInt(dsp.dirPage);
      out.writeBoolean(dsp.evenCycle);
      out.writeBoolean(dsp.mute);
      out.writeBoolean(dsp.reset);
      out.writeByte(dsp.masterVolumeL);
      out.writeByte(dsp.masterVolumeR);
      out.writeShort(dsp.sampleOutL);
      out.writeShort(dsp.sampleOutR);
      out.writeShort(dsp.echoOutL);
      out.writeShort(dsp.echoOutR);
      out.writeShort(dsp.noiseSample);
      out.writeInt(dsp.noiseRate);
      out.writeBoolean(dsp.echoWrites);
      out.writeByte(dsp.echoVolumeL);
      out.writeByte(dsp.echoVolumeR);
      out.writeByte(dsp.feedbackVolume);
      out.writeInt(dsp.echoBufferAdr);
      out.writeInt(dsp.echoDelay);
      out.writeInt(dsp.echoLength);
      out.writeInt(dsp.echoBufferIndex);
      out.writeInt(dsp.firBufferIndex);
      out.write(dsp.firValues);
      for (short s : dsp.firBufferL) out.writeShort(s);
      for (short s : dsp.firBufferR) out.writeShort(s);
      for (short s : dsp.sampleBuffer) out.writeShort(s);
      out.writeInt(dsp.sampleOffset);
      for (int i = 0; i < 8; i++) {
        Dsp.Channel ch = dsp.channel[i];
        out.writeInt(ch.pitch);
        out.writeInt(ch.pitchCounter);
        out.writeBoolean(ch.pitchModulation);
        for (short s : ch.decodeBuffer) out.writeShort(s);
        out.writeInt(ch.bufferOffset);
        out.writeInt(ch.srcn);
        out.writeInt(ch.decodeOffset);
        out.writeInt(ch.blockOffset);
        out.writeInt(ch.brrHeader);
        out.writeBoolean(ch.useNoise);
        out.writeInt(ch.startDelay);
        for (int r : ch.adsrRates) out.writeInt(r);
        out.writeInt(ch.adsrState);
        out.writeInt(ch.sustainLevel);
        out.writeInt(ch.gainSustainLevel);
        out.writeBoolean(ch.useGain);
        out.writeInt(ch.gainMode);
        out.writeBoolean(ch.directGain);
        out.writeInt(ch.gainValue);
        out.writeInt(ch.preclampGain);
        out.writeInt(ch.gain);
        out.writeBoolean(ch.keyOn);
        out.writeBoolean(ch.keyOff);
        out.writeShort(ch.sampleOut);
        out.writeByte(ch.volumeL);
        out.writeByte(ch.volumeR);
        out.writeBoolean(ch.echoEnable);
      }

      // Input
      writeInput(out, snes.input1);
      writeInput(out, snes.input2);

      // Cart SRAM
      if (snes.cart.ramSize > 0) {
        out.write(snes.cart.ram);
      }
    }
  }

  /**
   * Validates that {@code data} is a well-formed SaveState compatible with {@code cart}.
   * SRAM size compatibility is always strictly enforced even when {@code allowRomMismatch} is true.
   */
  public static void validateCompatibility(Cart cart, byte[] data, boolean allowRomMismatch) {
    try {
      In in = new In(data);
      int magic = in.readInt();
      int version = in.readInt();
      if (magic != MAGIC || version != VERSION) {
        throw new IllegalArgumentException("Invalid save state header");
      }
      int cartType = in.readInt();
      int romSize = in.readInt();
      int ramSize = in.readInt();
      if (ramSize != cart.ramSize
          || (!allowRomMismatch && (cartType != cart.type || romSize != cart.romSize))) {
        throw new IllegalArgumentException(
            "Save state does not match loaded cartridge (state type="
                + cartType
                + " romSize="
                + romSize
                + " ramSize="
                + ramSize
                + ", loaded type="
                + cart.type
                + " romSize="
                + cart.romSize
                + " ramSize="
                + cart.ramSize
                + ")");
      }
    } catch (IOException e) {
      throw new IllegalStateException("SaveState deserialization failed", e);
    }
  }

  public static void load(Snes snes, byte[] data) {
    load(snes, data, false);
  }

  /**
   * Restores machine state captured by {@link #save(Snes)}. When {@code allowRomMismatch} is
   * {@code false} (the default), cartridge mapping type, bus ROM size, and SRAM size must all
   * match the loaded cartridge. When {@code true}, differing cartridge type and ROM size are
   * permitted (e.g. loading a vanilla save state onto an expanded or mapper-upgraded ROM whose
   * live code and pointers have not moved); the loaded cartridge's own ROM mapping/size stays
   * intact, while header magic, format version, and SRAM size are still enforced.
   */
  public static void load(Snes snes, byte[] data, boolean allowRomMismatch) {
    try {
      In in = new In(data);
      int magic = in.readInt();
      int version = in.readInt();
      if (magic != MAGIC || version != VERSION) {
        throw new IllegalArgumentException("Invalid save state header");
      }
      int cartType = in.readInt();
      int romSize = in.readInt();
      int ramSize = in.readInt();
      if (ramSize != snes.cart.ramSize
          || (!allowRomMismatch && (cartType != snes.cart.type || romSize != snes.cart.romSize))) {
        throw new IllegalArgumentException(
            "Save state does not match loaded cartridge (state type="
                + cartType
                + " romSize="
                + romSize
                + " ramSize="
                + ramSize
                + ", loaded type="
                + snes.cart.type
                + " romSize="
                + snes.cart.romSize
                + " ramSize="
                + snes.cart.ramSize
                + ")");
      }

      snes.palTiming = in.readBoolean();
      snes.ramAdr = in.readInt();
      snes.hPos = in.readInt();
      snes.vPos = in.readInt();
      snes.frames = in.readInt();
      snes.cycles = in.readLong();
      snes.syncCycle = in.readLong();
      snes.apuCatchupCycles = in.readDouble();
      snes.hIrqEnabled = in.readBoolean();
      snes.vIrqEnabled = in.readBoolean();
      snes.nmiEnabled = in.readBoolean();
      snes.hTimer = in.readInt();
      snes.vTimer = in.readInt();
      snes.inNmi = in.readBoolean();
      snes.irqCondition = in.readBoolean();
      snes.inIrq = in.readBoolean();
      snes.inVblank = in.readBoolean();
      for (int i = 0; i < 4; i++) {
        snes.portAutoRead[i] = in.readInt();
      }
      snes.autoJoyRead = in.readBoolean();
      snes.autoJoyTimer = in.readInt();
      snes.ppuLatch = in.readBoolean();
      snes.multiplyA = in.readInt();
      snes.multiplyResult = in.readInt();
      snes.divideA = in.readInt();
      snes.divideResult = in.readInt();
      snes.fastMem = in.readBoolean();
      snes.openBus = in.readInt();
      in.readFully(snes.ram);

      // CPU
      Cpu65816 cpu = snes.cpu;
      cpu.a = in.readInt();
      cpu.x = in.readInt();
      cpu.y = in.readInt();
      cpu.sp = in.readInt();
      cpu.pc = in.readInt();
      cpu.dp = in.readInt();
      cpu.k = in.readInt();
      cpu.db = in.readInt();
      cpu.c = in.readBoolean();
      cpu.z = in.readBoolean();
      cpu.v = in.readBoolean();
      cpu.n = in.readBoolean();
      cpu.i = in.readBoolean();
      cpu.d = in.readBoolean();
      cpu.xf = in.readBoolean();
      cpu.mf = in.readBoolean();
      cpu.e = in.readBoolean();
      cpu.waiting = in.readBoolean();
      cpu.stopped = in.readBoolean();
      cpu.irqWanted = in.readBoolean();
      cpu.nmiWanted = in.readBoolean();
      cpu.intWanted = in.readBoolean();
      cpu.resetWanted = in.readBoolean();

      // DMA
      Dma dma = snes.dma;
      dma.dmaState = in.readInt();
      dma.hdmaInitRequested = in.readBoolean();
      dma.hdmaRunRequested = in.readBoolean();
      for (int i = 0; i < 8; i++) {
        Dma.Channel ch = dma.channel[i];
        ch.bAdr = in.readInt();
        ch.aAdr = in.readInt();
        ch.aBank = in.readInt();
        ch.size = in.readInt();
        ch.indBank = in.readInt();
        ch.tableAdr = in.readInt();
        ch.repCount = in.readInt();
        ch.unusedByte = in.readInt();
        ch.dmaActive = in.readBoolean();
        ch.hdmaActive = in.readBoolean();
        ch.mode = in.readInt();
        ch.fixed = in.readBoolean();
        ch.decrement = in.readBoolean();
        ch.indirect = in.readBoolean();
        ch.fromB = in.readBoolean();
        ch.unusedBit = in.readBoolean();
        ch.doTransfer = in.readBoolean();
        ch.terminated = in.readBoolean();
      }

      // PPU
      Ppu ppu = snes.ppu;
      for (int i = 0; i < ppu.vram.length; i++) ppu.vram[i] = in.readUnsignedShort();
      ppu.vramPointer = in.readInt();
      ppu.vramIncrementOnHigh = in.readBoolean();
      ppu.vramIncrement = in.readInt();
      ppu.vramRemapMode = in.readInt();
      ppu.vramReadBuffer = in.readInt();
      for (int i = 0; i < ppu.cgram.length; i++) ppu.cgram[i] = in.readUnsignedShort();
      ppu.cgramPointer = in.readInt();
      ppu.cgramSecondWrite = in.readBoolean();
      ppu.cgramBuffer = in.readInt();
      for (int i = 0; i < ppu.oam.length; i++) ppu.oam[i] = in.readUnsignedShort();
      for (int i = 0; i < ppu.highOam.length; i++) ppu.highOam[i] = in.readUnsignedByte();
      ppu.oamAdr = in.readInt();
      ppu.oamAdrWritten = in.readInt();
      ppu.oamInHigh = in.readBoolean();
      ppu.oamInHighWritten = in.readBoolean();
      ppu.oamSecondWrite = in.readBoolean();
      ppu.oamBuffer = in.readInt();
      ppu.objPriority = in.readBoolean();
      ppu.objTileAdr1 = in.readInt();
      ppu.objTileAdr2 = in.readInt();
      ppu.objSize = in.readInt();
      for (int i = 0; i < 256; i++) ppu.objPixelBuffer[i] = in.readUnsignedByte();
      for (int i = 0; i < 256; i++) ppu.objPriorityBuffer[i] = in.readUnsignedByte();
      ppu.timeOver = in.readBoolean();
      ppu.rangeOver = in.readBoolean();
      ppu.objInterlace = in.readBoolean();
      for (int i = 0; i < 4; i++) {
        Ppu.BgLayer bg = ppu.bgLayer[i];
        bg.hScroll = in.readInt();
        bg.vScroll = in.readInt();
        bg.tilemapWider = in.readBoolean();
        bg.tilemapHigher = in.readBoolean();
        bg.tilemapAdr = in.readInt();
        bg.tileAdr = in.readInt();
        bg.bigTiles = in.readBoolean();
        bg.mosaicEnabled = in.readBoolean();
      }
      ppu.scrollPrev = in.readInt();
      ppu.scrollPrev2 = in.readInt();
      ppu.mosaicSize = in.readInt();
      ppu.mosaicStartLine = in.readInt();
      for (int i = 0; i < 5; i++) {
        Ppu.Layer l = ppu.layer[i];
        l.mainScreenEnabled = in.readBoolean();
        l.subScreenEnabled = in.readBoolean();
        l.mainScreenWindowed = in.readBoolean();
        l.subScreenWindowed = in.readBoolean();
      }
      for (int i = 0; i < 8; i++) ppu.m7matrix[i] = in.readShort();
      ppu.m7prev = in.readInt();
      ppu.m7largeField = in.readBoolean();
      ppu.m7charFill = in.readBoolean();
      ppu.m7xFlip = in.readBoolean();
      ppu.m7yFlip = in.readBoolean();
      ppu.m7extBg = in.readBoolean();
      ppu.m7startX = in.readInt();
      ppu.m7startY = in.readInt();
      for (int i = 0; i < 6; i++) {
        Ppu.WindowLayer wl = ppu.windowLayer[i];
        wl.window1enabled = in.readBoolean();
        wl.window2enabled = in.readBoolean();
        wl.window1inversed = in.readBoolean();
        wl.window2inversed = in.readBoolean();
        wl.maskLogic = in.readInt();
      }
      ppu.window1left = in.readInt();
      ppu.window1right = in.readInt();
      ppu.window2left = in.readInt();
      ppu.window2right = in.readInt();
      ppu.clipMode = in.readInt();
      ppu.preventMathMode = in.readInt();
      ppu.addSubscreen = in.readBoolean();
      ppu.subtractColor = in.readBoolean();
      ppu.halfColor = in.readBoolean();
      for (int i = 0; i < 6; i++) ppu.mathEnabled[i] = in.readBoolean();
      ppu.fixedColorR = in.readInt();
      ppu.fixedColorG = in.readInt();
      ppu.fixedColorB = in.readInt();
      ppu.forcedBlank = in.readBoolean();
      ppu.brightness = in.readInt();
      ppu.mode = in.readInt();
      ppu.bg3priority = in.readBoolean();
      ppu.evenFrame = in.readBoolean();
      ppu.pseudoHires = in.readBoolean();
      ppu.overscan = in.readBoolean();
      ppu.frameOverscan = in.readBoolean();
      ppu.interlace = in.readBoolean();
      ppu.frameInterlace = in.readBoolean();
      ppu.directColor = in.readBoolean();
      ppu.hCount = in.readInt();
      ppu.vCount = in.readInt();
      ppu.hCountSecond = in.readBoolean();
      ppu.vCountSecond = in.readBoolean();
      ppu.countersLatched = in.readBoolean();
      ppu.ppu1openBus = in.readInt();
      ppu.ppu2openBus = in.readInt();
      for (int i = 0; i < ppu.argbFrameBuffer.length; i++) ppu.argbFrameBuffer[i] = in.readInt();

      // APU + SPC + DSP
      Apu apu = snes.apu;
      apu.romReadable = in.readBoolean();
      apu.dspAdr = in.readInt();
      apu.cycles = in.readInt();
      for (int i = 0; i < 6; i++) apu.inPorts[i] = in.readUnsignedByte();
      for (int i = 0; i < 4; i++) {
        apu.outPorts[i] = in.readUnsignedByte();
        apu.outPortPrev[i] = apu.outPorts[i];
        apu.outPortWriteCycle[i] = apu.cycles - 64;
      }
      for (int i = 0; i < 3; i++) {
        Apu.Timer t = apu.timer[i];
        t.cycles = in.readInt();
        t.divider = in.readInt();
        t.target = in.readInt();
        t.counter = in.readInt();
        t.enabled = in.readBoolean();
      }
      in.readFully(apu.ram);

      Spc700 spc = apu.spc;
      spc.a = in.readInt();
      spc.x = in.readInt();
      spc.y = in.readInt();
      spc.sp = in.readInt();
      spc.pc = in.readInt();
      spc.c = in.readBoolean();
      spc.z = in.readBoolean();
      spc.v = in.readBoolean();
      spc.n = in.readBoolean();
      spc.i = in.readBoolean();
      spc.h = in.readBoolean();
      spc.p = in.readBoolean();
      spc.b = in.readBoolean();
      spc.stopped = in.readBoolean();
      spc.resetWanted = in.readBoolean();

      Dsp dsp = apu.dsp;
      for (int i = 0; i < 0x80; i++) dsp.ram[i] = in.readUnsignedByte();
      dsp.counter = in.readInt();
      dsp.dirPage = in.readInt();
      dsp.evenCycle = in.readBoolean();
      dsp.mute = in.readBoolean();
      dsp.reset = in.readBoolean();
      dsp.masterVolumeL = in.readByte();
      dsp.masterVolumeR = in.readByte();
      dsp.sampleOutL = in.readShort();
      dsp.sampleOutR = in.readShort();
      dsp.echoOutL = in.readShort();
      dsp.echoOutR = in.readShort();
      dsp.noiseSample = in.readShort();
      dsp.noiseRate = in.readInt();
      dsp.echoWrites = in.readBoolean();
      dsp.echoVolumeL = in.readByte();
      dsp.echoVolumeR = in.readByte();
      dsp.feedbackVolume = in.readByte();
      dsp.echoBufferAdr = in.readInt();
      dsp.echoDelay = in.readInt();
      dsp.echoLength = in.readInt();
      dsp.echoBufferIndex = in.readInt();
      dsp.firBufferIndex = in.readInt();
      in.readFully(dsp.firValues);
      for (int i = 0; i < 8; i++) dsp.firBufferL[i] = in.readShort();
      for (int i = 0; i < 8; i++) dsp.firBufferR[i] = in.readShort();
      for (int i = 0; i < dsp.sampleBuffer.length; i++) dsp.sampleBuffer[i] = in.readShort();
      dsp.sampleOffset = in.readInt();
      for (int i = 0; i < 8; i++) {
        Dsp.Channel ch = dsp.channel[i];
        ch.pitch = in.readInt();
        ch.pitchCounter = in.readInt();
        ch.pitchModulation = in.readBoolean();
        for (int j = 0; j < 12; j++) ch.decodeBuffer[j] = in.readShort();
        ch.bufferOffset = in.readInt();
        ch.srcn = in.readInt();
        ch.decodeOffset = in.readInt();
        ch.blockOffset = in.readInt();
        ch.brrHeader = in.readInt();
        ch.useNoise = in.readBoolean();
        ch.startDelay = in.readInt();
        for (int j = 0; j < 4; j++) ch.adsrRates[j] = in.readInt();
        ch.adsrState = in.readInt();
        ch.sustainLevel = in.readInt();
        ch.gainSustainLevel = in.readInt();
        ch.useGain = in.readBoolean();
        ch.gainMode = in.readInt();
        ch.directGain = in.readBoolean();
        ch.gainValue = in.readInt();
        ch.preclampGain = in.readInt();
        ch.gain = in.readInt();
        ch.keyOn = in.readBoolean();
        ch.keyOff = in.readBoolean();
        ch.sampleOut = in.readShort();
        ch.volumeL = in.readByte();
        ch.volumeR = in.readByte();
        ch.echoEnable = in.readBoolean();
      }

      readInput(in, snes.input1);
      readInput(in, snes.input2);

      if (snes.cart.ramSize > 0) {
        in.readFully(snes.cart.ram);
      }
    } catch (IOException e) {
      throw new IllegalStateException("SaveState deserialization failed", e);
    }
  }

  private static void writeInput(Out out, Input input) throws IOException {
    out.writeInt(input.type);
    out.writeBoolean(input.latchLine);
    out.writeInt(input.currentState);
    out.writeInt(input.latchedState);
  }

  private static void readInput(In in, Input input) throws IOException {
    input.type = in.readInt();
    input.latchLine = in.readBoolean();
    input.currentState = in.readInt();
    input.latchedState = in.readInt();
  }

  // ---------------------------------------------------------------------------------------------
  // Fast, unsynchronized big-endian stream replacements. They produce/consume EXACTLY the same bytes
  // as java.io.DataOutputStream / DataInputStream (same field order, widths and endianness), so the
  // on-disk .state format is unchanged, but avoid the per-element synchronized ByteArrayOutputStream
  // calls that made SaveState.save()/load() cost ~0.85 ms each (they run once per emulated frame for
  // the rewind ring and once per sylph_sim candidate).
  // ---------------------------------------------------------------------------------------------

  private static volatile int LAST_SIZE_HINT = 1 << 19;

  private static final VarHandle SHORT_BE =
      MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle INT_BE =
      MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
  private static final VarHandle LONG_BE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

  static final class Out {
    private byte[] buf;
    private int pos;

    private final boolean fixed;

    Out(int initialCapacity) {
      buf = new byte[Math.max(1024, initialCapacity)];
      fixed = false;
    }

    /** Writes into a caller-owned buffer; overflowing it throws IndexOutOfBoundsException. */
    Out(byte[] reuse) {
      buf = reuse;
      fixed = true;
    }

    private void ensure(int n) {
      if (pos + n > buf.length) {
        if (fixed) {
          throw new IndexOutOfBoundsException("SaveState buffer too small");
        }
        buf = Arrays.copyOf(buf, Math.max(buf.length << 1, pos + n));
      }
    }

    void writeBoolean(boolean v) throws IOException {
      ensure(1);
      buf[pos++] = (byte) (v ? 1 : 0);
    }

    void writeByte(int v) throws IOException {
      ensure(1);
      buf[pos++] = (byte) v;
    }

    void writeShort(int v) throws IOException {
      ensure(2);
      SHORT_BE.set(buf, pos, (short) v);
      pos += 2;
    }

    void writeInt(int v) throws IOException {
      ensure(4);
      INT_BE.set(buf, pos, v);
      pos += 4;
    }

    void writeLong(long v) throws IOException {
      ensure(8);
      LONG_BE.set(buf, pos, v);
      pos += 8;
    }

    void writeDouble(double v) throws IOException {
      writeLong(Double.doubleToLongBits(v));
    }

    void write(byte[] b) throws IOException {
      ensure(b.length);
      System.arraycopy(b, 0, buf, pos, b.length);
      pos += b.length;
    }

    byte[] toByteArray() {
      return Arrays.copyOf(buf, pos);
    }
  }

  static final class In {
    private final byte[] buf;
    private int pos;

    In(byte[] data) {
      this.buf = data;
    }

    private void need(int n) throws IOException {
      if (pos + n > buf.length) {
        throw new EOFException("SaveState truncated at byte " + pos);
      }
    }

    boolean readBoolean() throws IOException {
      need(1);
      return buf[pos++] != 0;
    }

    byte readByte() throws IOException {
      need(1);
      return buf[pos++];
    }

    int readUnsignedByte() throws IOException {
      need(1);
      return buf[pos++] & 0xFF;
    }

    short readShort() throws IOException {
      need(2);
      short v = (short) SHORT_BE.get(buf, pos);
      pos += 2;
      return v;
    }

    int readUnsignedShort() throws IOException {
      return readShort() & 0xFFFF;
    }

    int readInt() throws IOException {
      need(4);
      int v = (int) INT_BE.get(buf, pos);
      pos += 4;
      return v;
    }

    long readLong() throws IOException {
      need(8);
      long v = (long) LONG_BE.get(buf, pos);
      pos += 8;
      return v;
    }

    double readDouble() throws IOException {
      return Double.longBitsToDouble(readLong());
    }

    void readFully(byte[] dst) throws IOException {
      need(dst.length);
      System.arraycopy(buf, pos, dst, 0, dst.length);
      pos += dst.length;
    }
  }
}
