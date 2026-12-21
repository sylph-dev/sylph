package sylph.plugin;

/**
 * One journaled access recorded by a {@link ProbeSession} with journaling enabled.
 *
 * @param seq monotonically increasing sequence number
 * @param kind {@code wram_write | io_write | io_read | cart_write | dma}
 * @param address 24-bit bus address (DMA: source address)
 * @param wramIndex 128 KB WRAM offset {@code 0..0x1FFFF}, or -1 when not WRAM
 * @param oldValue byte before a write, or -1 for reads / DMA
 * @param value byte written or read (DMA: byte count)
 * @param pc24 address of the instruction that performed the access
 * @param context {@code main | nmi | irq}
 * @param frame emulator frame counter at the time
 */
public record ProbeEvent(
    long seq,
    String kind,
    int address,
    int wramIndex,
    int oldValue,
    int value,
    int pc24,
    String context,
    int frame) {}
