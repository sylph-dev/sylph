package sylph.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import sylph.core.CartHeader;
import sylph.core.Snes;
import sylph.debug.Disassembler;

/**
 * Cartridge Header & Vector Disassembly Probe (`sylph probe <rom.sfc>`).
 * Inspects any `.sfc` / `.smc` ROM without copyrighted data in-tree.
 */
public final class RomProbe {

  private RomProbe() {}

  public static String probeRom(Path romPath) throws IOException {
    byte[] raw = Files.readAllBytes(romPath);
    CartHeader h = CartHeader.parse(raw);
    Snes snes = new Snes();
    snes.loadRom(raw);

    StringBuilder sb = new StringBuilder();
    sb.append("=== SYLPH ROM PROBE ===\n");
    sb.append(String.format("File:          %s (%d bytes)%n", romPath.getFileName(), raw.length));
    sb.append(String.format("Title:         \"%s\"%n", h.name));
    sb.append(String.format("Mapper:        %s (%s, speed=0x%02X)%n",
        h.mappingName(), h.speed != 0 ? "FastROM" : "SlowROM", h.speed));
    sb.append(String.format("Copier Header: %s%n", h.hasCopierHeader ? "512 bytes stripped" : "None"));
    sb.append(String.format("ROM Size:      %d KB%n", h.romSize / 1024));
    sb.append(String.format("SRAM Size:     %d KB%n", h.ramSize / 1024));
    sb.append(String.format("Coprocessor:   %s%s%n",
        h.coprocessorName(),
        h.isSupportedCoprocessor() ? "" : " [WARNING: unsupported enhancement chip]"));
    sb.append(String.format("Region:        %s (0x%02X)%n", h.pal ? "PAL (50 Hz)" : "NTSC (60 Hz)", h.region));
    sb.append(String.format("Checksum:      0x%04X (computed 0x%04X), Complement: 0x%04X -> %s%n",
        h.checksum, h.calculatedChecksum, h.checksumComplement, h.isChecksumValid() ? "VALID" : "MISMATCH"));
    sb.append(String.format("SHA-256:       %s%n", h.sha256));
    sb.append(String.format("CRC32:         %s%n", h.crc32));
    sb.append(String.format("Vectors:       RESET=$%04X, NMI(native)=$%04X, IRQ(native)=$%04X%n",
        h.resetVector, h.nmiVectorNative, h.irqVectorNative));

    sb.append("\n--- Reset Vector Disassembly ($00:").append(String.format("%04X", h.resetVector)).append(") ---\n");
    List<Disassembler.DisasmLine> resetLines =
        Disassembler.disassemble(snes, h.resetVector & 0xFFFF, 12, true, true);
    for (Disassembler.DisasmLine line : resetLines) {
      sb.append("  ").append(line.formatted()).append("\n");
    }

    sb.append("\n--- NMI Handler Disassembly ($00:").append(String.format("%04X", h.nmiVectorNative)).append(") ---\n");
    List<Disassembler.DisasmLine> nmiLines =
        Disassembler.disassemble(snes, h.nmiVectorNative & 0xFFFF, 8, true, false);
    for (Disassembler.DisasmLine line : nmiLines) {
      sb.append("  ").append(line.formatted()).append("\n");
    }

    return sb.toString();
  }
}
