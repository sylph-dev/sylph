package sylph.core;

/**
 * Optional instrumentation callbacks for sylph-debug.
 * When no debugger is attached, Snes.debugHooks is null and incurs zero overhead.
 */
public interface DebugHooks {
  void onOpcodeFetch(int bank, int pc, int opcode, boolean mFlag, boolean xFlag);

  /**
   * Invoked on every 24-bit A-bus read routed through {@link Snes#read(int)}.
   *
   * <p>General DMA and HDMA A-bus reads (including {@code $2180} WRAM-port transfers and HDMA table
   * fetches) also go through {@link Snes#read(int)} and therefore fire this callback with the CPU's
   * most recent {@code lastOpcodeBank}/{@code lastOpcodePc}. This behavior is preserved for CDL,
   * provenance, and lockstep data-read tracers; callers that want CPU-only reads must filter active
   * DMA/HDMA channel A-bus addresses (note that {@link Dma.Channel#hdmaActive} stays {@code true}
   * across the whole frame while a channel is armed, not only during the active HDMA transfer).
   */
  void onMemoryRead(int fullAddress, int value, int pcBank, int pcAddr);

  /**
   * Invoked on every 24-bit A-bus write routed through {@link Snes#write(int, int)}. As with {@link
   * #onMemoryRead}, B-to-A DMA and HDMA writes report the CPU's most recent opcode PC.
   */
  void onMemoryWrite(int fullAddress, int oldValue, int newValue, int pcBank, int pcAddr);

  void onDmaTransfer(
      int channel,
      boolean hdma,
      boolean fromB,
      int aBank,
      int aAddr,
      int bAddr,
      int byteCount,
      int vramAddr,
      int cgramAddr,
      int oamAddr);

  void onPpuModeChange(int oldMode, int newMode, int frame, int vPos);

  void onBrightnessChange(int oldBrightness, int newBrightness, boolean forcedBlank, int frame);
}
