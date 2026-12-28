package sylph.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import sylph.core.CartHeader;
import sylph.core.Patcher;
import sylph.core.SaveState;
import sylph.core.Snes;

/**
 * Lightweight, zero-copy in-process lockstep wrapper around a headless {@link Snes} with no
 * {@code DebugTracer}, {@code HookBus}, {@code AgentSession}, or JSON serialization overhead.
 *
 * <p>Designed for high-speed Java differential runners that step frame by frame with raw controller
 * bitmasks and inspect WRAM, OAM, VRAM, CGRAM, and SRAM directly in memory.
 *
 * <p>PPU pixel composition is disabled by default ({@link #setRenderEnabled(boolean)}) for maximum
 * throughput while preserving bit-exact CPU/WRAM/VRAM/CGRAM/OAM/APU state; enable it when reading
 * {@link #framebuffer()}.
 */
public final class LockstepSession implements AutoCloseable {

  public static final int WRAM_BYTES = 0x20000;
  public static final int VRAM_BYTES = 0x10000;
  public static final int CGRAM_BYTES = 0x200;
  public static final int OAM_BYTES = 544;

  private final Snes snes;
  private final boolean allowRomMismatch;
  private boolean renderEnabled;
  private boolean closed;

  private LockstepSession(Snes snes, boolean allowRomMismatch, boolean renderEnabled) {
    this.snes = snes;
    this.allowRomMismatch = allowRomMismatch;
    this.renderEnabled = renderEnabled;
  }

  /** Opens a lockstep session for the ROM at {@code romPath}. */
  public static LockstepSession open(Path romPath) throws IOException {
    return open(romPath, false);
  }

  /** Opens a lockstep session for {@code romPath}, optionally permitting ROM-mismatch states. */
  public static LockstepSession open(Path romPath, boolean allowRomMismatch) throws IOException {
    byte[] romBytes = Files.readAllBytes(Objects.requireNonNull(romPath, "romPath"));
    return fromRomBytes(romBytes, allowRomMismatch);
  }

  /** Opens a lockstep session with an in-memory BPS/IPS/IPS32 patch applied over {@code romPath}. */
  public static LockstepSession open(Path romPath, Path patchPath) throws IOException {
    byte[] romBytes = Files.readAllBytes(Objects.requireNonNull(romPath, "romPath"));
    if (patchPath != null) {
      romBytes = Patcher.apply(romBytes, Files.readAllBytes(patchPath));
    }
    return fromRomBytes(romBytes, false);
  }

  /** Opens a lockstep session directly from raw ROM bytes. */
  public static LockstepSession fromRomBytes(byte[] romBytes) {
    return fromRomBytes(romBytes, false);
  }

  /** Opens a lockstep session from raw ROM bytes, optionally permitting ROM-mismatch states. */
  public static LockstepSession fromRomBytes(byte[] romBytes, boolean allowRomMismatch) {
    Objects.requireNonNull(romBytes, "romBytes");
    Snes snes = new Snes();
    snes.loadRom(romBytes);
    return new LockstepSession(snes, allowRomMismatch, false);
  }

  /** Enables or disables scanline ARGB pixel composition (default {@code false}). */
  public LockstepSession setRenderEnabled(boolean enabled) {
    this.renderEnabled = enabled;
    return this;
  }

  public boolean isRenderEnabled() {
    return renderEnabled;
  }

  /** Loads a {@code .state} save-state file from disk and clears held controller inputs. */
  public LockstepSession loadState(Path stateFile) throws IOException {
    ensureOpen();
    return loadStateBytes(Files.readAllBytes(Objects.requireNonNull(stateFile, "stateFile")));
  }

  /** Loads serialized {@link SaveState} bytes and clears held controller inputs. */
  public LockstepSession loadStateBytes(byte[] stateBytes) {
    ensureOpen();
    SaveState.load(snes, Objects.requireNonNull(stateBytes, "stateBytes"), allowRomMismatch);
    snes.setControllerMask(1, 0);
    snes.setControllerMask(2, 0);
    return this;
  }

  /** Writes the current exact emulator state to {@code stateFile}. */
  public LockstepSession saveState(Path stateFile) throws IOException {
    ensureOpen();
    Objects.requireNonNull(stateFile, "stateFile");
    if (stateFile.getParent() != null) {
      Files.createDirectories(stateFile.getParent());
    }
    Files.write(stateFile, SaveState.save(snes));
    return this;
  }

  /** Returns serialized {@link SaveState} bytes for the current exact emulator state. */
  public byte[] saveStateBytes() {
    ensureOpen();
    return SaveState.save(snes);
  }

  /** Resets the emulated machine (hard reset re-fills WRAM with deterministic power-on byte). */
  public LockstepSession reset(boolean hard) {
    ensureOpen();
    snes.reset(hard);
    return this;
  }

  /** Creates an independent clone sharing the read-only ROM image at the exact current state. */
  public LockstepSession fork() {
    ensureOpen();
    Snes clone = Snes.forkFrom(snes);
    SaveState.load(clone, SaveState.save(snes), allowRomMismatch);
    clone.setControllerMask(1, 0);
    clone.setControllerMask(2, 0);
    return new LockstepSession(clone, allowRomMismatch, renderEnabled);
  }

  /** Advances exactly one frame with Player 1 controller mask {@code pad1Mask}. */
  public int stepFrame(int pad1Mask) {
    return stepFrame(pad1Mask, 0);
  }

  /** Advances exactly one frame with Player 1 and Player 2 controller masks. */
  public int stepFrame(int pad1Mask, int pad2Mask) {
    ensureOpen();
    boolean prev = snes.ppu.renderEnabled;
    snes.ppu.renderEnabled = renderEnabled;
    try {
      snes.setControllerMask(1, pad1Mask & 0x0FFF);
      snes.setControllerMask(2, pad2Mask & 0x0FFF);
      snes.runFrame();
    } finally {
      snes.ppu.renderEnabled = prev;
    }
    return snes.frames;
  }

  /** Advances {@code count} frames holding {@code pad1Mask} on Player 1. */
  public int stepFrames(int count, int pad1Mask) {
    return stepFrames(count, pad1Mask, 0);
  }

  /** Advances {@code count} frames holding {@code pad1Mask} and {@code pad2Mask}. */
  public int stepFrames(int count, int pad1Mask, int pad2Mask) {
    ensureOpen();
    if (count < 0) {
      throw new IllegalArgumentException("count must be >= 0");
    }
    boolean prev = snes.ppu.renderEnabled;
    snes.ppu.renderEnabled = renderEnabled;
    try {
      snes.setControllerMask(1, pad1Mask & 0x0FFF);
      snes.setControllerMask(2, pad2Mask & 0x0FFF);
      for (int i = 0; i < count; i++) {
        snes.runFrame();
      }
    } finally {
      snes.ppu.renderEnabled = prev;
    }
    return snes.frames;
  }

  /** Direct zero-copy view of 128 KiB WRAM ({@code $7E:0000..$7F:FFFF}). Treat as read-only. */
  public byte[] wram() {
    return snes.ram;
  }

  /** Defensive 128 KiB copy of WRAM. */
  public byte[] copyWram() {
    return snes.ram.clone();
  }

  /** Direct zero-copy view of cartridge SRAM (length 0 if absent). Treat as read-only. */
  public byte[] sram() {
    return snes.cart.ram;
  }

  /** Defensive copy of cartridge SRAM (length 0 if absent). */
  public byte[] copySram() {
    return snes.cart.copySram();
  }

  /** Direct zero-copy view of 32,768 PPU VRAM 16-bit words. Treat as read-only. */
  public int[] vramWords() {
    return snes.ppu.vram;
  }

  /** Returns a 64 KiB little-endian byte copy of PPU VRAM. */
  public byte[] copyVram() {
    byte[] dst = new byte[VRAM_BYTES];
    copyVramInto(dst);
    return dst;
  }

  /** Copies 64 KiB little-endian PPU VRAM bytes into {@code dst} (zero allocation). */
  public void copyVramInto(byte[] dst) {
    if (dst == null || dst.length < VRAM_BYTES) {
      throw new IllegalArgumentException("dst must be at least " + VRAM_BYTES + " bytes");
    }
    int[] vram = snes.ppu.vram;
    for (int i = 0; i < vram.length; i++) {
      int w = vram[i];
      dst[i * 2] = (byte) (w & 0xFF);
      dst[i * 2 + 1] = (byte) ((w >>> 8) & 0xFF);
    }
  }

  /** Direct zero-copy view of 256 PPU CGRAM 15-bit BGR555 words. Treat as read-only. */
  public int[] cgramWords() {
    return snes.ppu.cgram;
  }

  /** Returns a 512-byte little-endian copy of PPU CGRAM. */
  public byte[] copyCgram() {
    byte[] dst = new byte[CGRAM_BYTES];
    copyCgramInto(dst);
    return dst;
  }

  /** Copies 512 little-endian PPU CGRAM bytes into {@code dst} (zero allocation). */
  public void copyCgramInto(byte[] dst) {
    if (dst == null || dst.length < CGRAM_BYTES) {
      throw new IllegalArgumentException("dst must be at least " + CGRAM_BYTES + " bytes");
    }
    int[] cgram = snes.ppu.cgram;
    for (int i = 0; i < cgram.length; i++) {
      int w = cgram[i] & 0x7FFF;
      dst[i * 2] = (byte) (w & 0xFF);
      dst[i * 2 + 1] = (byte) ((w >>> 8) & 0xFF);
    }
  }

  /** Returns a 544-byte copy of PPU OAM (512 low-table bytes LE + 32 high-table bytes). */
  public byte[] copyOam() {
    byte[] dst = new byte[OAM_BYTES];
    copyOamInto(dst);
    return dst;
  }

  /** Copies 544 bytes of PPU OAM (512 low LE + 32 high) into {@code dst} (zero allocation). */
  public void copyOamInto(byte[] dst) {
    if (dst == null || dst.length < OAM_BYTES) {
      throw new IllegalArgumentException("dst must be at least " + OAM_BYTES + " bytes");
    }
    int[] oam = snes.ppu.oam;
    for (int i = 0; i < oam.length; i++) {
      int w = oam[i];
      dst[i * 2] = (byte) (w & 0xFF);
      dst[i * 2 + 1] = (byte) ((w >>> 8) & 0xFF);
    }
    int[] high = snes.ppu.highOam;
    for (int i = 0; i < high.length; i++) {
      dst[512 + i] = (byte) (high[i] & 0xFF);
    }
  }

  /** Direct zero-copy view of the 256x224 ARGB framebuffer (populated when render is enabled). */
  public int[] framebuffer() {
    return snes.ppu.argbFrameBuffer;
  }

  /** Current emulated frame counter. */
  public int frameCounter() {
    return snes.frames;
  }

  /** Total master cycles elapsed. */
  public long cycles() {
    return snes.cycles;
  }

  /** Bit-exact 64-bit hex state hash covering CPU, WRAM, VRAM, CGRAM, OAM, PPU, and APU. */
  public String stateHash() {
    return snes.stateHashHex();
  }

  /** Parsed cartridge header for the loaded ROM. */
  public CartHeader header() {
    return snes.cart.header;
  }

  /** Underlying {@link Snes} instance. */
  public Snes snes() {
    return snes;
  }

  @Override
  public void close() {
    closed = true;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("LockstepSession is closed");
    }
  }
}
