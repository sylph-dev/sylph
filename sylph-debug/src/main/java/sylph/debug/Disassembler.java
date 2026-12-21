package sylph.debug;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import sylph.core.Snes;

/**
 * WDC 65C816 instruction disassembler, static 8/16-bit M/X width dataflow analyzer,
 * and built-in instruction/addressing-mode encyclopedia.
 */
public final class Disassembler {
  public enum Mode {
    IMP,
    IMM_M,
    IMM_X,
    IMM_8,
    IMM_16,
    DP,
    DPX,
    DPY,
    IDP,
    IDX,
    IDY,
    IDL,
    ILY,
    SR,
    ISY,
    ABS,
    ABX,
    ABY,
    ABL,
    ALX,
    IND,
    IAX,
    IAL,
    REL8,
    REL16,
    BM
  }

  private static final String[] MNEMONICS = new String[256];
  private static final Mode[] MODES = new Mode[256];

  static {
    op(0x00, "BRK", Mode.IMM_8);
    op(0x01, "ORA", Mode.IDX);
    op(0x02, "COP", Mode.IMM_8);
    op(0x03, "ORA", Mode.SR);
    op(0x04, "TSB", Mode.DP);
    op(0x05, "ORA", Mode.DP);
    op(0x06, "ASL", Mode.DP);
    op(0x07, "ORA", Mode.IDL);
    op(0x08, "PHP", Mode.IMP);
    op(0x09, "ORA", Mode.IMM_M);
    op(0x0a, "ASL", Mode.IMP);
    op(0x0b, "PHD", Mode.IMP);
    op(0x0c, "TSB", Mode.ABS);
    op(0x0d, "ORA", Mode.ABS);
    op(0x0e, "ASL", Mode.ABS);
    op(0x0f, "ORA", Mode.ABL);

    op(0x10, "BPL", Mode.REL8);
    op(0x11, "ORA", Mode.IDY);
    op(0x12, "ORA", Mode.IDP);
    op(0x13, "ORA", Mode.ISY);
    op(0x14, "TRB", Mode.DP);
    op(0x15, "ORA", Mode.DPX);
    op(0x16, "ASL", Mode.DPX);
    op(0x17, "ORA", Mode.ILY);
    op(0x18, "CLC", Mode.IMP);
    op(0x19, "ORA", Mode.ABY);
    op(0x1a, "INC", Mode.IMP);
    op(0x1b, "TCS", Mode.IMP);
    op(0x1c, "TRB", Mode.ABS);
    op(0x1d, "ORA", Mode.ABX);
    op(0x1e, "ASL", Mode.ABX);
    op(0x1f, "ORA", Mode.ALX);

    op(0x20, "JSR", Mode.ABS);
    op(0x21, "AND", Mode.IDX);
    op(0x22, "JSL", Mode.ABL);
    op(0x23, "AND", Mode.SR);
    op(0x24, "BIT", Mode.DP);
    op(0x25, "AND", Mode.DP);
    op(0x26, "ROL", Mode.DP);
    op(0x27, "AND", Mode.IDL);
    op(0x28, "PLP", Mode.IMP);
    op(0x29, "AND", Mode.IMM_M);
    op(0x2a, "ROL", Mode.IMP);
    op(0x2b, "PLD", Mode.IMP);
    op(0x2c, "BIT", Mode.ABS);
    op(0x2d, "AND", Mode.ABS);
    op(0x2e, "ROL", Mode.ABS);
    op(0x2f, "AND", Mode.ABL);

    op(0x30, "BMI", Mode.REL8);
    op(0x31, "AND", Mode.IDY);
    op(0x32, "AND", Mode.IDP);
    op(0x33, "AND", Mode.ISY);
    op(0x34, "BIT", Mode.DPX);
    op(0x35, "AND", Mode.DPX);
    op(0x36, "ROL", Mode.DPX);
    op(0x37, "AND", Mode.ILY);
    op(0x38, "SEC", Mode.IMP);
    op(0x39, "AND", Mode.ABY);
    op(0x3a, "DEC", Mode.IMP);
    op(0x3b, "TSC", Mode.IMP);
    op(0x3c, "BIT", Mode.ABX);
    op(0x3d, "AND", Mode.ABX);
    op(0x3e, "ROL", Mode.ABX);
    op(0x3f, "AND", Mode.ALX);

    op(0x40, "RTI", Mode.IMP);
    op(0x41, "EOR", Mode.IDX);
    op(0x42, "WDM", Mode.IMM_8);
    op(0x43, "EOR", Mode.SR);
    op(0x44, "MVP", Mode.BM);
    op(0x45, "EOR", Mode.DP);
    op(0x46, "LSR", Mode.DP);
    op(0x47, "EOR", Mode.IDL);
    op(0x48, "PHA", Mode.IMP);
    op(0x49, "EOR", Mode.IMM_M);
    op(0x4a, "LSR", Mode.IMP);
    op(0x4b, "PHK", Mode.IMP);
    op(0x4c, "JMP", Mode.ABS);
    op(0x4d, "EOR", Mode.ABS);
    op(0x4e, "LSR", Mode.ABS);
    op(0x4f, "EOR", Mode.ABL);

    op(0x50, "BVC", Mode.REL8);
    op(0x51, "EOR", Mode.IDY);
    op(0x52, "EOR", Mode.IDP);
    op(0x53, "EOR", Mode.ISY);
    op(0x54, "MVN", Mode.BM);
    op(0x55, "EOR", Mode.DPX);
    op(0x56, "LSR", Mode.DPX);
    op(0x57, "EOR", Mode.ILY);
    op(0x58, "CLI", Mode.IMP);
    op(0x59, "EOR", Mode.ABY);
    op(0x5a, "PHY", Mode.IMP);
    op(0x5b, "TCD", Mode.IMP);
    op(0x5c, "JML", Mode.ABL);
    op(0x5d, "EOR", Mode.ABX);
    op(0x5e, "LSR", Mode.ABX);
    op(0x5f, "EOR", Mode.ALX);

    op(0x60, "RTS", Mode.IMP);
    op(0x61, "ADC", Mode.IDX);
    op(0x62, "PER", Mode.REL16);
    op(0x63, "ADC", Mode.SR);
    op(0x64, "STZ", Mode.DP);
    op(0x65, "ADC", Mode.DP);
    op(0x66, "ROR", Mode.DP);
    op(0x67, "ADC", Mode.IDL);
    op(0x68, "PLA", Mode.IMP);
    op(0x69, "ADC", Mode.IMM_M);
    op(0x6a, "ROR", Mode.IMP);
    op(0x6b, "RTL", Mode.IMP);
    op(0x6c, "JMP", Mode.IND);
    op(0x6d, "ADC", Mode.ABS);
    op(0x6e, "ROR", Mode.ABS);
    op(0x6f, "ADC", Mode.ABL);

    op(0x70, "BVS", Mode.REL8);
    op(0x71, "ADC", Mode.IDY);
    op(0x72, "ADC", Mode.IDP);
    op(0x73, "ADC", Mode.ISY);
    op(0x74, "STZ", Mode.DPX);
    op(0x75, "ADC", Mode.DPX);
    op(0x76, "ROR", Mode.DPX);
    op(0x77, "ADC", Mode.ILY);
    op(0x78, "SEI", Mode.IMP);
    op(0x79, "ADC", Mode.ABY);
    op(0x7a, "PLY", Mode.IMP);
    op(0x7b, "TDC", Mode.IMP);
    op(0x7c, "JMP", Mode.IAX);
    op(0x7d, "ADC", Mode.ABX);
    op(0x7e, "ROR", Mode.ABX);
    op(0x7f, "ADC", Mode.ALX);

    op(0x80, "BRA", Mode.REL8);
    op(0x81, "STA", Mode.IDX);
    op(0x82, "BRL", Mode.REL16);
    op(0x83, "STA", Mode.SR);
    op(0x84, "STY", Mode.DP);
    op(0x85, "STA", Mode.DP);
    op(0x86, "STX", Mode.DP);
    op(0x87, "STA", Mode.IDL);
    op(0x88, "DEY", Mode.IMP);
    op(0x89, "BIT", Mode.IMM_M);
    op(0x8a, "TXA", Mode.IMP);
    op(0x8b, "PHB", Mode.IMP);
    op(0x8c, "STY", Mode.ABS);
    op(0x8d, "STA", Mode.ABS);
    op(0x8e, "STX", Mode.ABS);
    op(0x8f, "STA", Mode.ABL);

    op(0x90, "BCC", Mode.REL8);
    op(0x91, "STA", Mode.IDY);
    op(0x92, "STA", Mode.IDP);
    op(0x93, "STA", Mode.ISY);
    op(0x94, "STY", Mode.DPX);
    op(0x95, "STA", Mode.DPX);
    op(0x96, "STX", Mode.DPY);
    op(0x97, "STA", Mode.ILY);
    op(0x98, "TYA", Mode.IMP);
    op(0x99, "STA", Mode.ABY);
    op(0x9a, "TXS", Mode.IMP);
    op(0x9b, "TXY", Mode.IMP);
    op(0x9c, "STZ", Mode.ABS);
    op(0x9d, "STA", Mode.ABX);
    op(0x9e, "STZ", Mode.ABX);
    op(0x9f, "STA", Mode.ALX);

    op(0xa0, "LDY", Mode.IMM_X);
    op(0xa1, "LDA", Mode.IDX);
    op(0xa2, "LDX", Mode.IMM_X);
    op(0xa3, "LDA", Mode.SR);
    op(0xa4, "LDY", Mode.DP);
    op(0xa5, "LDA", Mode.DP);
    op(0xa6, "LDX", Mode.DP);
    op(0xa7, "LDA", Mode.IDL);
    op(0xa8, "TAY", Mode.IMP);
    op(0xa9, "LDA", Mode.IMM_M);
    op(0xaa, "TAX", Mode.IMP);
    op(0xab, "PLB", Mode.IMP);
    op(0xac, "LDY", Mode.ABS);
    op(0xad, "LDA", Mode.ABS);
    op(0xae, "LDX", Mode.ABS);
    op(0xaf, "LDA", Mode.ABL);

    op(0xb0, "BCS", Mode.REL8);
    op(0xb1, "LDA", Mode.IDY);
    op(0xb2, "LDA", Mode.IDP);
    op(0xb3, "LDA", Mode.ISY);
    op(0xb4, "LDY", Mode.DPX);
    op(0xb5, "LDA", Mode.DPX);
    op(0xb6, "LDX", Mode.DPY);
    op(0xb7, "LDA", Mode.ILY);
    op(0xb8, "CLV", Mode.IMP);
    op(0xb9, "LDA", Mode.ABY);
    op(0xba, "TSX", Mode.IMP);
    op(0xbb, "TYX", Mode.IMP);
    op(0xbc, "LDY", Mode.ABX);
    op(0xbd, "LDA", Mode.ABX);
    op(0xbe, "LDX", Mode.ABY);
    op(0xbf, "LDA", Mode.ALX);

    op(0xc0, "CPY", Mode.IMM_X);
    op(0xc1, "CMP", Mode.IDX);
    op(0xc2, "REP", Mode.IMM_8);
    op(0xc3, "CMP", Mode.SR);
    op(0xc4, "CPY", Mode.DP);
    op(0xc5, "CMP", Mode.DP);
    op(0xc6, "DEC", Mode.DP);
    op(0xc7, "CMP", Mode.IDL);
    op(0xc8, "INY", Mode.IMP);
    op(0xc9, "CMP", Mode.IMM_M);
    op(0xca, "DEX", Mode.IMP);
    op(0xcb, "WAI", Mode.IMP);
    op(0xcc, "CPY", Mode.ABS);
    op(0xcd, "CMP", Mode.ABS);
    op(0xce, "DEC", Mode.ABS);
    op(0xcf, "CMP", Mode.ABL);

    op(0xd0, "BNE", Mode.REL8);
    op(0xd1, "CMP", Mode.IDY);
    op(0xd2, "CMP", Mode.IDP);
    op(0xd3, "CMP", Mode.ISY);
    op(0xd4, "PEI", Mode.DP);
    op(0xd5, "CMP", Mode.DPX);
    op(0xd6, "DEC", Mode.DPX);
    op(0xd7, "CMP", Mode.ILY);
    op(0xd8, "CLD", Mode.IMP);
    op(0xd9, "CMP", Mode.ABY);
    op(0xda, "PHX", Mode.IMP);
    op(0xdb, "STP", Mode.IMP);
    op(0xdc, "JML", Mode.IAL);
    op(0xdd, "CMP", Mode.ABX);
    op(0xde, "DEC", Mode.ABX);
    op(0xdf, "CMP", Mode.ALX);

    op(0xe0, "CPX", Mode.IMM_X);
    op(0xe1, "SBC", Mode.IDX);
    op(0xe2, "SEP", Mode.IMM_8);
    op(0xe3, "SBC", Mode.SR);
    op(0xe4, "CPX", Mode.DP);
    op(0xe5, "SBC", Mode.DP);
    op(0xe6, "INC", Mode.DP);
    op(0xe7, "SBC", Mode.IDL);
    op(0xe8, "INX", Mode.IMP);
    op(0xe9, "SBC", Mode.IMM_M);
    op(0xea, "NOP", Mode.IMP);
    op(0xeb, "XBA", Mode.IMP);
    op(0xec, "CPX", Mode.ABS);
    op(0xed, "SBC", Mode.ABS);
    op(0xee, "INC", Mode.ABS);
    op(0xef, "SBC", Mode.ABL);

    op(0xf0, "BEQ", Mode.REL8);
    op(0xf1, "SBC", Mode.IDY);
    op(0xf2, "SBC", Mode.IDP);
    op(0xf3, "SBC", Mode.ISY);
    op(0xf4, "PEA", Mode.IMM_16);
    op(0xf5, "SBC", Mode.DPX);
    op(0xf6, "INC", Mode.DPX);
    op(0xf7, "SBC", Mode.ILY);
    op(0xf8, "SED", Mode.IMP);
    op(0xf9, "SBC", Mode.ABY);
    op(0xfa, "PLX", Mode.IMP);
    op(0xfb, "XCE", Mode.IMP);
    op(0xfc, "JSR", Mode.IAX);
    op(0xfd, "SBC", Mode.ABX);
    op(0xfe, "INC", Mode.ABX);
    op(0xff, "SBC", Mode.ALX);
  }

  private static void op(int code, String mnemonic, Mode mode) {
    MNEMONICS[code] = mnemonic;
    MODES[code] = mode;
  }

  public static int instructionLength(int opcode, boolean mFlag, boolean xFlag) {
    Mode mode = MODES[opcode & 0xff];
    return switch (mode) {
      case IMP -> 1;
      case IMM_M -> mFlag ? 2 : 3;
      case IMM_X -> xFlag ? 2 : 3;
      case IMM_8, DP, DPX, DPY, IDP, IDX, IDY, IDL, ILY, SR, ISY, REL8 -> 2;
      case IMM_16, ABS, ABX, ABY, IND, IAX, IAL, REL16, BM -> 3;
      case ABL, ALX -> 4;
    };
  }

  public record DisasmLine(int bank, int pc, String bytesHex, String text, int byteLength) {
    public String formatted() {
      return String.format("%02X:%04X  %-11s %s", bank, pc, bytesHex, text);
    }
  }

  public static List<DisasmLine> disassemble(
      Snes snes, int startAddr24, int count, boolean initialM, boolean initialX) {
    List<DisasmLine> result = new ArrayList<>(count);
    int bank = (startAddr24 >>> 16) & 0xff;
    int pc = startAddr24 & 0xffff;
    boolean m = initialM;
    boolean x = initialX;

    for (int i = 0; i < count; i++) {
      int op = snes.peek((bank << 16) | pc);
      int len = instructionLength(op, m, x);
      int b1 = len >= 2 ? snes.peek((bank << 16) | ((pc + 1) & 0xffff)) : 0;
      int b2 = len >= 3 ? snes.peek((bank << 16) | ((pc + 2) & 0xffff)) : 0;
      int b3 = len >= 4 ? snes.peek((bank << 16) | ((pc + 3) & 0xffff)) : 0;

      StringBuilder hex = new StringBuilder();
      hex.append(String.format("%02X", op));
      if (len >= 2) hex.append(String.format(" %02X", b1));
      if (len >= 3) hex.append(String.format(" %02X", b2));
      if (len >= 4) hex.append(String.format(" %02X", b3));

      String mnem = MNEMONICS[op];
      Mode mode = MODES[op];
      int w16 = b1 | (b2 << 8);
      int l24 = b1 | (b2 << 8) | (b3 << 16);
      String operand =
          switch (mode) {
            case IMP -> "";
            case IMM_M -> m ? String.format("#$%02X", b1) : String.format("#$%04X", w16);
            case IMM_X -> x ? String.format("#$%02X", b1) : String.format("#$%04X", w16);
            case IMM_8 -> String.format("#$%02X", b1);
            case IMM_16 -> String.format("#$%04X", w16);
            case DP -> String.format("$%02X", b1);
            case DPX -> String.format("$%02X,X", b1);
            case DPY -> String.format("$%02X,Y", b1);
            case IDP -> String.format("($%02X)", b1);
            case IDX -> String.format("($%02X,X)", b1);
            case IDY -> String.format("($%02X),Y", b1);
            case IDL -> String.format("[$%02X]", b1);
            case ILY -> String.format("[$%02X],Y", b1);
            case SR -> String.format("$%02X,S", b1);
            case ISY -> String.format("($%02X,S),Y", b1);
            case ABS -> String.format("$%04X", w16);
            case ABX -> String.format("$%04X,X", w16);
            case ABY -> String.format("$%04X,Y", w16);
            case ABL -> String.format("$%06X", l24);
            case ALX -> String.format("$%06X,X", l24);
            case IND -> String.format("($%04X)", w16);
            case IAX -> String.format("($%04X,X)", w16);
            case IAL -> String.format("[$%04X]", w16);
            case REL8 -> String.format("$%04X", (pc + 2 + (byte) b1) & 0xffff);
            case REL16 -> String.format("$%04X", (pc + 3 + (short) w16) & 0xffff);
            case BM -> String.format("$%02X,$%02X", b2, b1);
          };

      String text = operand.isEmpty() ? mnem : (mnem + " " + operand);
      result.add(new DisasmLine(bank, pc, hex.toString(), text, len));

      // Track static REP/SEP width flag transitions in disassembly stream
      if (op == 0xc2) { // REP
        if ((b1 & 0x20) != 0) m = false;
        if ((b1 & 0x10) != 0) x = false;
      } else if (op == 0xe2) { // SEP
        if ((b1 & 0x20) != 0) m = true;
        if ((b1 & 0x10) != 0) x = true;
      }

      pc = (pc + len) & 0xffff;
    }
    return result;
  }

  public record OpcodeDoc(
      String mnemonic,
      String title,
      String operation,
      String flagsAffected,
      String widthRole,
      String notes) {}

  public static final int LAT_UNKNOWN = 0;
  public static final int LAT_STATIC_8 = 1;
  public static final int LAT_STATIC_16 = 2;
  public static final int LAT_CONFLICT = 3;

  public record AnalyzedLine(
      DisasmLine line,
      int opcode,
      String mnemonic,
      String operand,
      Mode mode,
      int blockId,
      boolean isBlockStart,
      String blockSpan,
      boolean decodedM8,
      boolean decodedX8,
      int staticM,
      int staticX,
      String mProvenance,
      String xProvenance,
      String mReason,
      String xReason,
      String widthTransition,
      boolean cdlExecuted,
      OpcodeDoc doc) {}

  public record BasicBlockSummary(
      int blockId,
      String startAddr,
      String endAddr,
      int instructionCount,
      int staticM,
      int staticX,
      boolean decodedM8,
      boolean decodedX8,
      String mProvenance,
      String xProvenance,
      String summaryLabel) {}

  public record StaticAnalysisResult(
      List<AnalyzedLine> lines,
      List<BasicBlockSummary> blocks) {}

  private static final Map<String, OpcodeDoc> OPCODE_DOCS = new LinkedHashMap<>();

  private static void doc(
      String mnem, String title, String op, String flags, String widthRole, String notes) {
    OPCODE_DOCS.put(mnem, new OpcodeDoc(mnem, title, op, flags, widthRole, notes));
  }

  static {
    // Loads & Stores
    doc("LDA", "Load Accumulator from Memory", "A ← [ea]", "N, Z", "USES_M",
        "Loads 8-bit A when M=1 or 16-bit C (full accumulator) when M=0. Primary data read instruction for WRAM, ROM tables, and PPU/CPU registers.");
    doc("LDX", "Load Index Register X from Memory", "X ← [ea]", "N, Z", "USES_X",
        "Loads 8-bit X when X=1 or 16-bit X when X=0. Often used for OOP slot offsets, loop counters, or VRAM/DMA pointers.");
    doc("LDY", "Load Index Register Y from Memory", "Y ← [ea]", "N, Z", "USES_X",
        "Loads 8-bit Y when X=1 or 16-bit Y when X=0. Commonly paired with indirect `($dp),Y` or long `[$dp],Y` pointer dereferences.");
    doc("STA", "Store Accumulator to Memory", "[ea] ← A", "None", "USES_M",
        "Writes 8-bit A (M=1) or 16-bit C (M=0) to WRAM or hardware MMIO ($21xx PPU, $42xx/$43xx CPU/DMA). Does not affect CPU flags.");
    doc("STX", "Store Index Register X to Memory", "[ea] ← X", "None", "USES_X",
        "Writes 8-bit (X=1) or 16-bit (X=0) index register X to memory.");
    doc("STY", "Store Index Register Y to Memory", "[ea] ← Y", "None", "USES_X",
        "Writes 8-bit (X=1) or 16-bit (X=0) index register Y to memory.");
    doc("STZ", "Store Zero to Memory", "[ea] ← 0", "None", "USES_M",
        "Clears 1 byte (when M=1) or 2 bytes (when M=0) at the target address to zero without clobbering A/X/Y.");

    // Arithmetic & Bitwise ALU
    doc("ADC", "Add Memory to Accumulator with Carry", "A ← A + [ea] + C", "N, V, Z, C", "USES_M",
        "8-bit (M=1) or 16-bit (M=0) addition. Always preceded by `CLC` for standard addition, or chained without `CLC` for 24/32-bit subpixel math.");
    doc("SBC", "Subtract Memory from Accumulator with Borrow", "A ← A - [ea] - (1 - C)", "N, V, Z, C", "USES_M",
        "8-bit (M=1) or 16-bit (M=0) subtraction. Preceded by `SEC` (C=1 means no borrow) for normal subtraction.");
    doc("CMP", "Compare Accumulator with Memory", "Temp ← A - [ea]", "N, Z, C", "USES_M",
        "Subtracts [ea] from A (8-bit if M=1, 16-bit if M=0) without modifying A. Sets Z=1 if equal, C=1 if A >= [ea] (unsigned).");
    doc("CPX", "Compare Index X with Memory", "Temp ← X - [ea]", "N, Z, C", "USES_X",
        "Compares X (8-bit if X=1, 16-bit if X=0) against [ea]; sets Z=1 on equality and C=1 when X >= [ea].");
    doc("CPY", "Compare Index Y with Memory", "Temp ← Y - [ea]", "N, Z, C", "USES_X",
        "Compares Y (8-bit if X=1, 16-bit if X=0) against [ea]; sets Z=1 on equality and C=1 when Y >= [ea].");
    doc("INC", "Increment Accumulator or Memory", "Target ← Target + 1", "N, Z", "USES_M",
        "Adds 1 to A (`INC A`) or memory `[ea]` (8-bit if M=1, 16-bit if M=0). Does NOT modify Carry flag C.");
    doc("DEC", "Decrement Accumulator or Memory", "Target ← Target - 1", "N, Z", "USES_M",
        "Subtracts 1 from A (`DEC A`) or memory `[ea]` (8-bit if M=1, 16-bit if M=0). Used constantly for countdown timers.");
    doc("INX", "Increment Index Register X", "X ← X + 1", "N, Z", "USES_X",
        "Adds 1 to X (wraps at 8 bits if X=1, 16 bits if X=0).");
    doc("DEX", "Decrement Index Register X", "X ← X - 1", "N, Z", "USES_X",
        "Subtracts 1 from X; typically followed by `BPL` or `BNE` at the bottom of a loop.");
    doc("INY", "Increment Index Register Y", "Y ← Y + 1", "N, Z", "USES_X",
        "Adds 1 to Y (8-bit if X=1, 16-bit if X=0).");
    doc("DEY", "Decrement Index Register Y", "Y ← Y - 1", "N, Z", "USES_X",
        "Subtracts 1 from Y (8-bit if X=1, 16-bit if X=0).");
    doc("AND", "Bitwise Logical AND with Accumulator", "A ← A & [ea]", "N, Z", "USES_M",
        "Masks bits in 8-bit A (M=1) or 16-bit C (M=0). Heavily used to test joypad button masks and entity status flags.");
    doc("ORA", "Bitwise Inclusive OR with Accumulator", "A ← A | [ea]", "N, Z", "USES_M",
        "Sets bits in 8-bit A (M=1) or 16-bit C (M=0), e.g., combining OAM attribute/palette bits or setting state flags.");
    doc("EOR", "Bitwise Exclusive OR with Accumulator", "A ← A ^ [ea]", "N, Z", "USES_M",
        "Toggles bits in A (8-bit if M=1, 16-bit if M=0), e.g., flipping facing direction (`EOR #$01`) or computing PRNG/checksums.");
    doc("BIT", "Test Bits in Memory with Accumulator", "Z ← (A & [ea]) == 0; N ← b7/b15; V ← b6/b14", "N, V, Z (Z only for #imm)", "USES_M",
        "Non-destructively tests bits without changing A. `BIT $4212` / `BIT $4210` is the idiomatic SNES check for VBlank (bit 7 -> N) and HBlank (bit 6 -> V)!");
    doc("TSB", "Test and Set Memory Bits with Accumulator", "Z ← (A & [ea]) == 0; [ea] ← [ea] | A", "Z", "USES_M",
        "Atomically tests `[ea] & A` into Z and sets all 1-bits of A into `[ea]` (8-bit if M=1, 16-bit if M=0).");
    doc("TRB", "Test and Reset Memory Bits with Accumulator", "Z ← (A & [ea]) == 0; [ea] ← [ea] & ~A", "Z", "USES_M",
        "Atomically tests `[ea] & A` into Z and clears all 1-bits of A from `[ea]` (8-bit if M=1, 16-bit if M=0).");

    // Shifts & Rotates
    doc("ASL", "Arithmetic Shift Left", "C ← MSB; Target ← Target << 1", "N, Z, C", "USES_M",
        "Multiplies unsigned/signed value by 2 (`<< 1`), shifting the top bit (bit 7 if M=1, bit 15 if M=0) into Carry C. Often used to index 16-bit pointer jump tables (`ASL A : TAX : JMP ($table,X)`).");
    doc("LSR", "Logical Shift Right", "C ← bit0; Target ← Target >>> 1", "N=0, Z, C", "USES_M",
        "Unsigned divide by 2 (`>>> 1`); shifts 0 into the MSB and bit 0 into Carry C. Used to convert subpixel coordinates to pixels.");
    doc("ROL", "Rotate Left through Carry", "NewBit0 ← OldC; C ← OldMSB", "N, Z, C", "USES_M",
        "9-bit (M=1) or 17-bit (M=0) left rotation through Carry. Paired after `ASL` for multi-word shifts (`<< 1` across 24/32 bits).");
    doc("ROR", "Rotate Right through Carry", "NewMSB ← OldC; C ← OldBit0", "N, Z, C", "USES_M",
        "9-bit (M=1) or 17-bit (M=0) right rotation through Carry. Paired after `CMP` or `LSR` for signed/multi-word division by 2.");

    // Branches & Jumps / Calls / Returns
    doc("BCC", "Branch if Carry Clear (Unsigned <)", "if (C == 0) PC ← PC + rel8", "None", "FIXED",
        "Branches within ±128 bytes when Carry is 0 (alias `BLT`: unsigned `A < operand` after `CMP`).");
    doc("BCS", "Branch if Carry Set (Unsigned >=)", "if (C == 1) PC ← PC + rel8", "None", "FIXED",
        "Branches within ±128 bytes when Carry is 1 (alias `BGE`: unsigned `A >= operand` after `CMP`).");
    doc("BEQ", "Branch if Equal / Zero Set", "if (Z == 1) PC ← PC + rel8", "None", "FIXED",
        "Branches when the previous result was zero (`Z=1`) or `CMP` operands were equal.");
    doc("BNE", "Branch if Not Equal / Zero Clear", "if (Z == 0) PC ← PC + rel8", "None", "FIXED",
        "Branches when the previous result was non-zero (`Z=0`) or `CMP` operands differed.");
    doc("BMI", "Branch if Minus / Negative Set", "if (N == 1) PC ← PC + rel8", "None", "FIXED",
        "Branches when sign bit (bit 7 in 8-bit mode, bit 15 in 16-bit mode) is 1.");
    doc("BPL", "Branch if Plus / Negative Clear", "if (N == 0) PC ← PC + rel8", "None", "FIXED",
        "Branches when sign bit is 0 (>= 0 in signed two's complement).");
    doc("BVC", "Branch if Overflow Clear", "if (V == 0) PC ← PC + rel8", "None", "FIXED",
        "Branches when signed overflow flag V is 0 (or bit 6 was 0 after `BIT`).");
    doc("BVS", "Branch if Overflow Set", "if (V == 1) PC ← PC + rel8", "None", "FIXED",
        "Branches when signed overflow flag V is 1 (or bit 6 was 1 after `BIT`).");
    doc("BRA", "Branch Always (8-bit Relative)", "PC ← PC + rel8", "None", "FIXED",
        "Unconditional short jump (-128..+127 bytes) within the current Program Bank K. Faster and 1 byte shorter than `JMP`.");
    doc("BRL", "Branch Always Long (16-bit Relative)", "PC ← PC + rel16", "None", "ALWAYS_16",
        "Unconditional relocatable jump anywhere inside the current 64 KB Program Bank K.");
    doc("JMP", "Jump to New Location", "PC ← target16", "None", "FIXED",
        "Unconditional jump within current Program Bank K (`JMP $xxxx`), indirect (`JMP ($xxxx)` in Bank $00), or indexed indirect jump table (`JMP ($xxxx,X)` in Bank K).");
    doc("JML", "Jump Long (24-bit Inter-Bank)", "K:PC ← target24", "None", "FIXED",
        "Loads both the 8-bit Program Bank register `K` (PBR) and 16-bit `PC`. Used at boot (`JML $80xxxx`) to enter 3.58 MHz FastROM banks `$80..$FF` and in Bank `$00` NMI/IRQ vector trampolines!");
    doc("JSR", "Jump to Subroutine (Near, Same Bank)", "Push(PC + 2); PC ← target16", "None", "FIXED",
        "Pushes 16-bit `(return_address - 1)` onto the stack and jumps within current Program Bank K. Must return with `RTS` (not `RTL`!).");
    doc("JSL", "Jump to Subroutine Long (24-bit Inter-Bank)", "Push(K); Push(PC + 3); K:PC ← target24", "None", "FIXED",
        "Pushes 24-bit `K:(return_address - 1)` (3 bytes) onto the stack and calls a routine in any ROM bank. Must return with `RTL` (not `RTS`!).");
    doc("RTS", "Return from Subroutine (Near, 16-bit)", "PC ← Pull16() + 1", "None", "FIXED",
        "Pulls a 16-bit address from the stack and adds 1, returning to the instruction after `JSR` in the SAME Program Bank K. Also used for stack-dispatched OOP/state-machine calls (`PEA`/`PHA` + `RTS`).");
    doc("RTL", "Return from Subroutine Long (24-bit)", "PC ← Pull16() + 1; K ← Pull8()", "None", "FIXED",
        "Pulls 16-bit PC (+1) AND 8-bit Program Bank `K` (3 bytes total), returning across ROM banks to the caller's `JSL`.");
    doc("RTI", "Return from Hardware/Software Interrupt", "P ← Pull8(); PC ← Pull16(); [K ← Pull8() if E=0]", "All (restored)", "MODIFIES_MX",
        "Restores Processor Status `P` (including M and X widths!) and `K:PC` saved on entry to NMI (`VBlank`), IRQ, `BRK`, or `COP`.");

    // Processor Status Flag & Width Control
    doc("CLC", "Clear Carry Flag", "C ← 0", "C=0", "FIXED",
        "Clears the Carry bit (`C=0`). Required before `ADC` so no leftover carry is added, and executed right before `XCE` (`CLC ; XCE`) at `RESET` to switch the SNES CPU from 6502 Emulation mode into 16-bit Native mode!");
    doc("SEC", "Set Carry Flag", "C ← 1", "C=1", "FIXED",
        "Sets Carry (`C=1`, meaning 'no borrow'). Executed before `SBC` for normal subtraction, or before `XCE` (`SEC ; XCE`) to enter 8-bit 6502 Emulation mode.");
    doc("CLI", "Clear Interrupt Disable Flag", "I ← 0", "I=0", "FIXED",
        "Enables maskable H/V-Timer hardware interrupts (`IRQ`). Note: VBlank `NMI` is non-maskable by `I` (controlled via `$4200` bit 7 instead).");
    doc("SEI", "Set Interrupt Disable Flag", "I ← 1", "I=1", "FIXED",
        "Masks hardware `IRQ` interrupts. Always one of the first instructions at `RESET` during hardware initialization.");
    doc("CLD", "Clear Decimal Mode Flag", "D ← 0", "D=0", "FIXED",
        "Selects standard binary arithmetic for `ADC`/`SBC` (clearing BCD mode).");
    doc("SED", "Set Decimal (BCD) Mode Flag", "D ← 1", "D=1", "FIXED",
        "Switches `ADC`/`SBC` to Binary-Coded Decimal (2 digits per byte, `00..99`), often used for score and timer HUD counters!");
    doc("CLV", "Clear Overflow Flag", "V ← 0", "V=0", "FIXED",
        "Clears signed arithmetic overflow flag `V` (sometimes paired with `BVC` as a relocatable branch when `BRA` isn't used).");
    doc("REP", "Reset (Clear) Processor Status Bits -> 16-Bit Mode!", "P ← P & ~imm8", "Cleared per mask", "MODIFIES_MX",
        "CRITICAL 65C816 WIDTH OP: Clears masked bits in `P`. Clearing `M` (`REP #$20`) switches Accumulator `A` to **16-bit**; clearing `X` (`REP #$10`) switches Index `X/Y` to **16-bit**; `REP #$30` sets **both A and X/Y to 16-bit**!");
    doc("SEP", "Set Processor Status Bits -> 8-Bit Mode!", "P ← P | imm8", "Set per mask", "MODIFIES_MX",
        "CRITICAL 65C816 WIDTH OP: Sets masked bits in `P`. Setting `M` (`SEP #$20`) switches Accumulator `A` to **8-bit**; setting `X` (`SEP #$10`) switches Index `X/Y` to **8-bit** (truncating high bytes `XH=0, YH=0`!); `SEP #$30` sets **both to 8-bit**!");
    doc("XCE", "Exchange Carry and Emulation Mode Bits", "C ↔ E (if E=1: forces M=1, X=1, SH=$01)", "C, E, M, X", "MODIFIES_MX",
        "Swaps Carry `C` with hidden 6502 Emulation bit `E`. At boot (`RESET` starts with `E=1`), `CLC` (`C=0`) followed by `XCE` puts `E ← 0`, unlocking 65C816 16-bit Native Mode!");

    // Stack Operations
    doc("PHA", "Push Accumulator onto Stack", "Push(A)", "None", "USES_M",
        "Pushes 1 byte (if M=1) or 2 bytes (if M=0) from A onto `[SP]`.");
    doc("PLA", "Pull Accumulator from Stack", "A ← Pull()", "N, Z", "USES_M",
        "Pulls 1 byte (if M=1) or 2 bytes (if M=0) from stack into A. Must match the M-width used when pushed!");
    doc("PHX", "Push Index X onto Stack", "Push(X)", "None", "USES_X",
        "Pushes 1 byte (X=1) or 2 bytes (X=0) from X onto stack.");
    doc("PLX", "Pull Index X from Stack", "X ← Pull()", "N, Z", "USES_X",
        "Pulls 1 byte (X=1) or 2 bytes (X=0) from stack into X.");
    doc("PHY", "Push Index Y onto Stack", "Push(Y)", "None", "USES_X",
        "Pushes 1 byte (X=1) or 2 bytes (X=0) from Y onto stack.");
    doc("PLY", "Pull Index Y from Stack", "Y ← Pull()", "N, Z", "USES_X",
        "Pulls 1 byte (X=1) or 2 bytes (X=0) from stack into Y.");
    doc("PHP", "Push Processor Status Register P", "Push8(P)", "None", "ALWAYS_8",
        "Pushes 1-byte flags register `P` (`NVMXDIZC`), commonly used at function entry to save caller's 8/16-bit M/X mode before `REP`/`SEP`.");
    doc("PLP", "Pull Processor Status Register P", "P ← Pull8()", "All (restored)", "MODIFIES_MX",
        "Restores 1-byte `P` (`NVMXDIZC`) from stack, dynamically restoring whatever M/X 8-bit or 16-bit mode was pushed by a prior `PHP`!");
    doc("PHB", "Push Data Bank Register DB", "Push8(DB)", "None", "ALWAYS_8",
        "Pushes 1-byte Data Bank `DB` (DBR). Idiom `PHK ; PLB` sets `DB = K` so 16-bit absolute reads come from the current code bank!");
    doc("PLB", "Pull Data Bank Register DB", "DB ← Pull8()", "N, Z", "ALWAYS_8",
        "Pulls 1-byte Data Bank `DB` (sets default bank for `$xxxx` 16-bit memory accesses, e.g. `$7E` for WRAM or `$80+` for FastROM tables).");
    doc("PHD", "Push Direct Page Register D", "Push16(D)", "None", "ALWAYS_16",
        "Pushes 16-bit Direct Page base `D` onto stack (used by OOP virtual calls and NMI handlers before `TCD`).");
    doc("PLD", "Pull Direct Page Register D", "D ← Pull16()", "N, Z", "ALWAYS_16",
        "Restores 16-bit Direct Page base `D` from stack.");
    doc("PHK", "Push Program Bank Register K", "Push8(K)", "None", "ALWAYS_8",
        "Pushes current 8-bit code bank `K` (PBR). Almost always followed by `PLB` (`PHK ; PLB`) to align Data Bank with Program Bank.");
    doc("PEA", "Push Effective Absolute Address (16-bit Immediate)", "Push16(imm16)", "None", "ALWAYS_16",
        "Pushes a 16-bit constant directly onto the stack without touching A/X/Y (used for stack parameters or `RTS` return-address tricks).");
    doc("PEI", "Push Effective Indirect Address", "Push16([D + dp])", "None", "ALWAYS_16",
        "Pushes the 16-bit word stored at Direct Page `D + dp` onto the stack.");
    doc("PER", "Push Effective PC-Relative Address", "Push16(PC + 3 + rel16)", "None", "ALWAYS_16",
        "Pushes a 16-bit PC-relative address onto the stack.");

    // Register Transfers & Swaps
    doc("TAX", "Transfer Accumulator to Index X", "X ← A", "N, Z", "USES_X",
        "Copies A to X (copies 8 bits if X=1, or full 16-bit C if X=0 regardless of M!).");
    doc("TAY", "Transfer Accumulator to Index Y", "Y ← A", "N, Z", "USES_X",
        "Copies A to Y (copies 8 bits if X=1, or full 16-bit C if X=0 regardless of M!).");
    doc("TXA", "Transfer Index X to Accumulator", "A ← X", "N, Z", "USES_M",
        "Copies X to A (8 bits if M=1, 16 bits zero-extended if X=1 & M=0, or full 16 bits if X=0 & M=0).");
    doc("TYA", "Transfer Index Y to Accumulator", "A ← Y", "N, Z", "USES_M",
        "Copies Y to A (width governed by destination M flag).");
    doc("TXY", "Transfer Index X to Index Y", "Y ← X", "N, Z", "USES_X",
        "Copies X to Y (8-bit if X=1, 16-bit if X=0).");
    doc("TYX", "Transfer Index Y to Index X", "X ← Y", "N, Z", "USES_X",
        "Copies Y to X (8-bit if X=1, 16-bit if X=0).");
    doc("TSX", "Transfer Stack Pointer to Index X", "X ← SP", "N, Z", "USES_X",
        "Copies SP into X (low byte if X=1, full 16-bit SP if X=0) for stack-frame inspection.");
    doc("TXS", "Transfer Index X to Stack Pointer", "SP ← X", "None", "FIXED",
        "Sets Stack Pointer `SP` from X (in Native mode `E=0`, copies 16-bit X; in Emulation mode `E=1`, forces `SH = $01`).");
    doc("TCD", "Transfer 16-bit Accumulator C to Direct Page D", "D ← C (16-bit)", "N, Z", "ALWAYS_16",
        "Always transfers full 16-bit `C` into Direct Page register `D` regardless of `M`! Core to SNES OOP engines: setting `D` to an actor's WRAM struct turns `$xx` Direct Page ops into fast `this->field` accesses!");
    doc("TDC", "Transfer Direct Page D to 16-bit Accumulator C", "C ← D (16-bit)", "N, Z", "ALWAYS_16",
        "Always copies full 16-bit `D` (`this` pointer / Direct Page base) into `C`.");
    doc("TCS", "Transfer 16-bit Accumulator C to Stack Pointer SP", "SP ← C (16-bit)", "None", "ALWAYS_16",
        "Initializes 16-bit Stack Pointer `SP` from `C` (e.g. `LDA #$1FFF ; TCS` at boot).");
    doc("TSC", "Transfer Stack Pointer SP to 16-bit Accumulator C", "C ← SP (16-bit)", "N, Z", "ALWAYS_16",
        "Copies full 16-bit Stack Pointer `SP` into `C`.");
    doc("XBA", "Exchange B and A Accumulator Halves", "AH (B) ↔ AL (A)", "N, Z (from new AL)", "ALWAYS_8",
        "Swaps the high byte `B` and low byte `A` of the 16-bit `C` accumulator (`*256` / `/256` byte swap). Sets N/Z from the new low byte `AL`.");

    // Block Moves, System & Misc
    doc("MVN", "Block Move Next (Ascending Copy)", "while (C != $FFFF) { [dstBank:Y++] ← [srcBank:X++]; C--; } DB ← dstBank", "None", "ALWAYS_16",
        "Hardware memory copy (`memcpy` forward): copies `C + 1` bytes from `srcBank:X` to `dstBank:Y` and sets `DB = dstBank`.");
    doc("MVP", "Block Move Previous (Descending Copy)", "while (C != $FFFF) { [dstBank:Y--] ← [srcBank:X--]; C--; } DB ← dstBank", "None", "ALWAYS_16",
        "Descending block memory copy (safe for overlapping upward moves): copies `C + 1` bytes and sets `DB = dstBank`.");
    doc("NOP", "No Operation", "(2 CPU cycles)", "None", "FIXED",
        "Advances PC by 1 byte with no register or flag side effects; used for timing delays or hot-patched code.");
    doc("WAI", "Wait for Hardware Interrupt", "Halt CPU clock until NMI or IRQ", "None", "FIXED",
        "Low-power CPU halt that resumes immediately on VBlank `NMI` or H/V `IRQ` — the cleanest way to wait for the next 60 Hz frame!");
    doc("STP", "Stop Processor Clock", "Halt CPU until hardware RESET", "None", "FIXED",
        "Freezes the 65C816 completely until physical reset; typically seen only in crash handlers or uninitialized data.");
    doc("BRK", "Software Break Interrupt", "Push(K, PC+2, P); I ← 1; K:PC ← [00:FFE6 / FFFE]", "I=1, D=0", "FIXED",
        "Opcode `$00`: triggers software interrupt vector (`$00:FFE6` in Native mode). A run of `BRK #$00` usually indicates zero-filled padding or data, or a deliberate crash trap.");
    doc("COP", "Co-Processor Software Trap", "Push(K, PC+2, P); I ← 1; K:PC ← [00:FFE4 / FFF4]", "I=1, D=0", "FIXED",
        "Opcode `$02`: vectors through `$00:FFE4` (Native) / `$00:FFF4` (Emu), sometimes used by SNES engines as a syscall/coroutine yield trap.");
    doc("WDM", "Reserved WDC Expansion Opcode", "2-byte NOP", "None", "FIXED",
        "William D. Mensch reserved 2-byte opcode (`$42`); behaves as a 2-byte `NOP` on SNES hardware.");
  }

  public static OpcodeDoc opcodeDoc(String mnem) {
    if (mnem == null) return null;
    return OPCODE_DOCS.get(mnem.toUpperCase());
  }

  public static String modeName(Mode m) {
    if (m == null) return "Implied";
    return switch (m) {
      case IMP -> "Implied / Accumulator";
      case IMM_M -> "Immediate (M-width: 8b if M=1, 16b if M=0)";
      case IMM_X -> "Immediate (X-width: 8b if X=1, 16b if X=0)";
      case IMM_8 -> "Immediate 8-bit";
      case IMM_16 -> "Immediate 16-bit";
      case DP -> "Direct Page (D + $dp)";
      case DPX -> "Direct Page Indexed X (D + $dp + X)";
      case DPY -> "Direct Page Indexed Y (D + $dp + Y)";
      case IDP -> "Direct Page Indirect (DB:[D + $dp])";
      case IDX -> "DP Indexed Indirect (DB:[D + $dp + X])";
      case IDY -> "DP Indirect Indexed Y (DB:[D + $dp] + Y)";
      case IDL -> "DP Indirect Long 24-bit ([D + $dp])";
      case ILY -> "DP Indirect Long Indexed Y ([D + $dp] + Y)";
      case SR -> "Stack Relative (SP + $sr)";
      case ISY -> "Stack Relative Indirect Indexed Y (DB:[SP + $sr] + Y)";
      case ABS -> "Absolute 16-bit (DB:$addr)";
      case ABX -> "Absolute Indexed X (DB:$addr + X)";
      case ABY -> "Absolute Indexed Y (DB:$addr + Y)";
      case ABL -> "Absolute Long 24-bit ($bank:addr)";
      case ALX -> "Absolute Long Indexed X ($bank:addr + X)";
      case IND -> "Absolute Indirect ($00:[$addr])";
      case IAX -> "Absolute Indexed Indirect (K:[$addr + X])";
      case IAL -> "Absolute Indirect Long 24-bit ($00:[$addr])";
      case REL8 -> "PC-Relative 8-bit Branch (K:PC + rel8)";
      case REL16 -> "PC-Relative 16-bit Long Branch (K:PC + rel16)";
      case BM -> "Block Move ($dstBank, $srcBank)";
    };
  }

  public static String modeDoc(Mode m) {
    if (m == null) return "";
    return switch (m) {
      case IMP -> "Operates directly on CPU registers or flags with no memory operand.";
      case IMM_M -> "Constant immediate value embedded after opcode: 1 byte (#$xx) when M=1 (8-bit A), or 2 bytes (#$xxxx) when M=0 (16-bit A)!";
      case IMM_X -> "Constant immediate value embedded after opcode: 1 byte (#$xx) when X=1 (8-bit X/Y), or 2 bytes (#$xxxx) when X=0 (16-bit X/Y)!";
      case IMM_8 -> "Always a 1-byte immediate mask/constant regardless of M/X flags.";
      case IMM_16 -> "Always a 2-byte 16-bit constant regardless of M/X flags.";
      case DP -> "Reads/writes Bank $00 at offset `D + $dp`. When Direct Page `D` points to an OOP actor struct in WRAM, `$dp` is a struct field offset!";
      case DPX -> "Reads/writes Bank $00 at `D + $dp + X` (array or slot indexing inside Direct Page).";
      case DPY -> "Reads/writes Bank $00 at `D + $dp + Y`.";
      case IDP -> "Reads a 16-bit pointer from `00:(D + $dp)` and accesses `DB:ptr`.";
      case IDX -> "Adds X to `D + $dp`, reads a 16-bit pointer, and accesses `DB:ptr`.";
      case IDY -> "Reads a 16-bit base pointer from `00:(D + $dp)`, adds Y, and accesses `DB:(ptr + Y)`.";
      case IDL -> "Reads a 24-bit pointer (`bank:addr`) from `00:(D + $dp)..(D + $dp + 2)` and accesses that 24-bit address across any bank!";
      case ILY -> "Reads a 24-bit base pointer from `00:(D + $dp)` and adds index Y — standard SNES idiom for reading compressed/level data in any ROM/WRAM bank!";
      case SR -> "Stack-frame local variable access at `00:(SP + $sr)` (used by C compilers and coroutine frames).";
      case ISY -> "Dereferences a 16-bit pointer on the stack `00:(SP + $sr)` plus Y inside Data Bank `DB`.";
      case ABS -> "16-bit address `$xxxx`: for Jumps/Calls uses Program Bank `K`; for Data accesses uses Data Bank `DB` (`$00..$3F`/`$80..$BF` mirrors `$0000..$1FFF` LowWRAM and `$21xx`/`$42xx` MMIO!).";
      case ABX -> "16-bit base `$xxxx` + X inside Data Bank `DB` (used for entity arrays and OOP pools like `$F00A,X`).";
      case ABY -> "16-bit base `$xxxx` + Y inside Data Bank `DB`.";
      case ABL -> "Full 24-bit address `$bbxxxx` specifying the exact bank (`$7E`/`$7F` WRAM or `$00..$FF` ROM) independent of `DB` or `K`.";
      case ALX -> "Full 24-bit base `$bbxxxx` + X — used heavily to index 64KB tables in Bank `$7F` (`$7F0000,X`) or ROM asset banks!";
      case IND -> "Reads new 16-bit `PC` from `$00:xxxx` (stays in current bank or `$00`).";
      case IAX -> "Jump-table dispatch! Reads 16-bit target `PC` from `K:($xxxx + X)` inside the current Program Bank `K`.";
      case IAL -> "Reads full 24-bit `K:PC` from `$00:xxxx..xxxx+2` (`JML [$xxxx]`).";
      case REL8 -> "Signed 8-bit offset (`-128..+127`) added to `PC + 2` when branch condition holds.";
      case REL16 -> "Signed 16-bit offset (`-32768..+32767`) added to `PC + 3`.";
      case BM -> "Transfers `C + 1` bytes between `$srcBank:X` and `$dstBank:Y`.";
    };
  }

  private static int meetWidth(int a, int b) {
    if (a == b) return a;
    if (a == LAT_UNKNOWN) return b;
    if (b == LAT_UNKNOWN) return a;
    return LAT_CONFLICT;
  }

  /**
   * Performs intra-procedural basic-block partitioning and fixed-point static dataflow analysis
   * of 65C816 M (Accumulator) and X (Index) register widths (8-bit vs 16-bit).
   *
   * Distinguishes instructions/blocks whose 8/16-bit width is STATICALLY PROVEN by code
   * (`REP`, `SEP`, `CLC/SEC + XCE`, matched `PHP..PLP`, or hardware `RESET` E=1 entry)
   * from those that inherit caller state (`CDL_RUNTIME` if executed, `ASSUMED_CPU` if unexecuted,
   * or `CONFLICT` if control-flow paths merge incompatible static widths).
   */
  public static StaticAnalysisResult analyzeStaticWidths(
      Snes snes,
      int startAddr24,
      int count,
      boolean fallbackM8,
      boolean fallbackX8,
      Boolean explicitMOverride,
      Boolean explicitXOverride,
      byte[] cdl,
      boolean isEmulationResetEntry) {
    int bank = (startAddr24 >>> 16) & 0xff;
    int startPc = startAddr24 & 0xffff;

    // Pass 1: Linear instruction decode seeded by CDL per-PC width (when available) + REP/SEP tracking,
    // so immediate lengths (#$xx vs #$xxxx) stay synchronized even across unannotated blocks.
    record RawInsn(
        int idx,
        int pc,
        int op,
        int len,
        int b1,
        int b2,
        int b3,
        String mnem,
        Mode mode,
        String operand,
        String hex,
        boolean decM8,
        boolean decX8,
        boolean cdlExec,
        boolean cdlM8,
        boolean cdlX8,
        int branchTargetPc) {}

    List<RawInsn> raw = new ArrayList<>(count);
    Map<Integer, Integer> pcToIdx = new LinkedHashMap<>();
    boolean curM = explicitMOverride != null ? explicitMOverride : (isEmulationResetEntry || fallbackM8);
    boolean curX = explicitXOverride != null ? explicitXOverride : (isEmulationResetEntry || fallbackX8);
    boolean haveLocalRepSepM = isEmulationResetEntry || explicitMOverride != null;
    boolean haveLocalRepSepX = isEmulationResetEntry || explicitXOverride != null;
    int lastCarry = -1; // -1 unknown, 0 clear (CLC), 1 set (SEC)
    int pc = startPc;

    for (int i = 0; i < count; i++) {
      int romOff = snes.cart.toRomOffset(bank, pc);
      boolean cdlExec = false;
      boolean cdlM8 = curM;
      boolean cdlX8 = curX;
      if (cdl != null && romOff >= 0 && romOff < cdl.length
          && (cdl[romOff] & DebugTracer.CDL_EXEC_OPCODE) != 0) {
        cdlExec = true;
        cdlM8 = (cdl[romOff] & DebugTracer.CDL_M_8BIT) != 0;
        cdlX8 = (cdl[romOff] & DebugTracer.CDL_X_8BIT) != 0;
        if (explicitMOverride == null && !haveLocalRepSepM) curM = cdlM8;
        if (explicitXOverride == null && !haveLocalRepSepX) curX = cdlX8;
      }

      int op = snes.peek((bank << 16) | pc);
      int len = instructionLength(op, curM, curX);
      int b1 = len >= 2 ? snes.peek((bank << 16) | ((pc + 1) & 0xffff)) : 0;
      int b2 = len >= 3 ? snes.peek((bank << 16) | ((pc + 2) & 0xffff)) : 0;
      int b3 = len >= 4 ? snes.peek((bank << 16) | ((pc + 3) & 0xffff)) : 0;

      StringBuilder hex = new StringBuilder();
      hex.append(String.format("%02X", op));
      if (len >= 2) hex.append(String.format(" %02X", b1));
      if (len >= 3) hex.append(String.format(" %02X", b2));
      if (len >= 4) hex.append(String.format(" %02X", b3));

      String mnem = MNEMONICS[op];
      Mode mode = MODES[op];
      int w16 = b1 | (b2 << 8);
      int l24 = b1 | (b2 << 8) | (b3 << 16);
      int targetPc = -1;
      String operand =
          switch (mode) {
            case IMP -> "";
            case IMM_M -> curM ? String.format("#$%02X", b1) : String.format("#$%04X", w16);
            case IMM_X -> curX ? String.format("#$%02X", b1) : String.format("#$%04X", w16);
            case IMM_8 -> String.format("#$%02X", b1);
            case IMM_16 -> String.format("#$%04X", w16);
            case DP -> String.format("$%02X", b1);
            case DPX -> String.format("$%02X,X", b1);
            case DPY -> String.format("$%02X,Y", b1);
            case IDP -> String.format("($%02X)", b1);
            case IDX -> String.format("($%02X,X)", b1);
            case IDY -> String.format("($%02X),Y", b1);
            case IDL -> String.format("[$%02X]", b1);
            case ILY -> String.format("[$%02X],Y", b1);
            case SR -> String.format("$%02X,S", b1);
            case ISY -> String.format("($%02X,S),Y", b1);
            case ABS -> {
              if (op == 0x4c) targetPc = w16 & 0xffff; // JMP $xxxx
              yield String.format("$%04X", w16);
            }
            case ABX -> String.format("$%04X,X", w16);
            case ABY -> String.format("$%04X,Y", w16);
            case ABL -> String.format("$%06X", l24);
            case ALX -> String.format("$%06X,X", l24);
            case IND -> String.format("($%04X)", w16);
            case IAX -> String.format("($%04X,X)", w16);
            case IAL -> String.format("[$%04X]", w16);
            case REL8 -> {
              targetPc = (pc + 2 + (byte) b1) & 0xffff;
              yield String.format("$%04X", targetPc);
            }
            case REL16 -> {
              if (op == 0x82) targetPc = (pc + 3 + (short) w16) & 0xffff; // BRL
              yield String.format("$%04X", (pc + 3 + (short) w16) & 0xffff);
            }
            case BM -> String.format("$%02X,$%02X", b2, b1);
          };

      pcToIdx.putIfAbsent(pc, i);
      raw.add(new RawInsn(
          i, pc, op, len, b1, b2, b3, mnem, mode, operand, hex.toString(),
          curM, curX, cdlExec, cdlM8, cdlX8, targetPc));

      if (op == 0x18) lastCarry = 0;      // CLC
      else if (op == 0x38) lastCarry = 1; // SEC
      else if (op == 0xfb) {              // XCE
        if (lastCarry == 1) {
          curM = true;
          curX = true;
          haveLocalRepSepM = true;
          haveLocalRepSepX = true;
        }
        lastCarry = -1;
      } else if (op == 0xc2) {            // REP
        if ((b1 & 0x20) != 0) { curM = false; haveLocalRepSepM = true; }
        if ((b1 & 0x10) != 0) { curX = false; haveLocalRepSepX = true; }
      } else if (op == 0xe2) {            // SEP
        if ((b1 & 0x20) != 0) { curM = true; haveLocalRepSepM = true; }
        if ((b1 & 0x10) != 0) { curX = true; haveLocalRepSepX = true; }
      } else if (op == 0x28) {            // PLP
        haveLocalRepSepM = false;
        haveLocalRepSepX = false;
      }

      pc = (pc + len) & 0xffff;
    }

    if (raw.isEmpty()) {
      return new StaticAnalysisResult(List.of(), List.of());
    }

    // Pass 2: Identify Basic Block leaders (entry, intra-window branch targets, and post-terminator / post-width-switch)
    TreeSet<Integer> leaders = new TreeSet<>();
    leaders.add(0);
    for (int i = 0; i < raw.size(); i++) {
      RawInsn r = raw.get(i);
      if (r.branchTargetPc >= 0 && pcToIdx.containsKey(r.branchTargetPc)) {
        leaders.add(pcToIdx.get(r.branchTargetPc));
      }
      boolean isTerminator =
          r.mode == Mode.REL8
              || r.op == 0x82 // BRL
              || r.op == 0x4c || r.op == 0x5c || r.op == 0x6c || r.op == 0x7c || r.op == 0xdc // JMP/JML
              || r.op == 0x60 || r.op == 0x6b || r.op == 0x40 || r.op == 0xdb; // RTS/RTL/RTI/STP
      boolean isWidthMutator =
          ((r.op == 0xc2 || r.op == 0xe2) && (r.b1 & 0x30) != 0)
              || r.op == 0x28 // PLP
              || r.op == 0xfb; // XCE
      if ((isTerminator || isWidthMutator) && i + 1 < raw.size()) {
        leaders.add(i + 1);
      }
    }

    List<Integer> blockStarts = new ArrayList<>(leaders);
    int numBlocks = blockStarts.size();
    int[] insnToBlock = new int[raw.size()];
    int[] blockEndIdx = new int[numBlocks];
    for (int b = 0; b < numBlocks; b++) {
      int s = blockStarts.get(b);
      int e = (b + 1 < numBlocks ? blockStarts.get(b + 1) : raw.size()) - 1;
      blockEndIdx[b] = e;
      for (int i = s; i <= e; i++) insnToBlock[i] = b;
    }

    // Pass 3: Fixed-point Static Width Dataflow across CFG edges
    int[] inM = new int[numBlocks];
    int[] inX = new int[numBlocks];
    String[] inMReason = new String[numBlocks];
    String[] inXReason = new String[numBlocks];
    if (isEmulationResetEntry) {
      inM[0] = LAT_STATIC_8;
      inX[0] = LAT_STATIC_8;
      inMReason[0] = "Statically 8-bit: SNES CPU powers on in 6502 Emulation Mode (E=1 -> M=1)";
      inXReason[0] = "Statically 8-bit: SNES CPU powers on in 6502 Emulation Mode (E=1 -> X=1)";
    }

    // Track single intra-routine PHP -> PLP save/restore along linear paths
    int[] savedPhpM = new int[numBlocks];
    int[] savedPhpX = new int[numBlocks];
    String[] savedPhpMReason = new String[numBlocks];
    String[] savedPhpXReason = new String[numBlocks];

    boolean changed = true;
    int guard = 0;
    while (changed && guard++ < 32) {
      changed = false;
      for (int b = 0; b < numBlocks; b++) {
        int curLatM = inM[b];
        int curLatX = inX[b];
        String rsnM = inMReason[b];
        String rsnX = inXReason[b];
        int phpM = savedPhpM[b];
        int phpX = savedPhpX[b];
        String phpRsnM = savedPhpMReason[b];
        String phpRsnX = savedPhpXReason[b];
        int carry = -1;

        for (int i = blockStarts.get(b); i <= blockEndIdx[b]; i++) {
          RawInsn ins = raw.get(i);
          String atAddr = String.format("%02X:%04X", bank, ins.pc);
          if (ins.op == 0x18) carry = 0;
          else if (ins.op == 0x38) carry = 1;
          else if (ins.op == 0x08) { // PHP
            phpM = curLatM;
            phpX = curLatX;
            phpRsnM = rsnM != null ? (rsnM + " (saved via PHP @ " + atAddr + ")") : ("Caller M saved via PHP @ " + atAddr);
            phpRsnX = rsnX != null ? (rsnX + " (saved via PHP @ " + atAddr + ")") : ("Caller X saved via PHP @ " + atAddr);
          } else if (ins.op == 0x28) { // PLP
            if (phpM != LAT_UNKNOWN) {
              curLatM = phpM;
              rsnM = phpRsnM + " -> restored by PLP @ " + atAddr;
            } else {
              curLatM = LAT_UNKNOWN;
              rsnM = "Dynamic: pulled from stack by PLP @ " + atAddr;
            }
            if (phpX != LAT_UNKNOWN) {
              curLatX = phpX;
              rsnX = phpRsnX + " -> restored by PLP @ " + atAddr;
            } else {
              curLatX = LAT_UNKNOWN;
              rsnX = "Dynamic: pulled from stack by PLP @ " + atAddr;
            }
          } else if (ins.op == 0xfb) { // XCE
            if (carry == 1) {
              curLatM = LAT_STATIC_8;
              curLatX = LAT_STATIC_8;
              rsnM = "Statically 8-bit: SEC + XCE @ " + atAddr + " enters Emulation Mode (E=1)";
              rsnX = "Statically 8-bit: SEC + XCE @ " + atAddr + " enters Emulation Mode (E=1)";
            }
            carry = -1;
          } else if (ins.op == 0xc2) { // REP
            if ((ins.b1 & 0x20) != 0) {
              curLatM = LAT_STATIC_16;
              rsnM = String.format("Statically 16-bit: REP #$%02X @ %s clears M flag (bit 5)", ins.b1, atAddr);
            }
            if ((ins.b1 & 0x10) != 0) {
              curLatX = LAT_STATIC_16;
              rsnX = String.format("Statically 16-bit: REP #$%02X @ %s clears X flag (bit 4)", ins.b1, atAddr);
            }
          } else if (ins.op == 0xe2) { // SEP
            if ((ins.b1 & 0x20) != 0) {
              curLatM = LAT_STATIC_8;
              rsnM = String.format("Statically 8-bit: SEP #$%02X @ %s sets M flag (bit 5)", ins.b1, atAddr);
            }
            if ((ins.b1 & 0x10) != 0) {
              curLatX = LAT_STATIC_8;
              rsnX = String.format("Statically 8-bit: SEP #$%02X @ %s sets X flag (bit 4)", ins.b1, atAddr);
            }
          }
        }

        // Propagate to successor blocks
        RawInsn last = raw.get(blockEndIdx[b]);
        List<Integer> succBlocks = new ArrayList<>(2);
        boolean UncondStop =
            last.op == 0x80 || last.op == 0x82 // BRA / BRL
                || last.op == 0x4c || last.op == 0x5c || last.op == 0x6c || last.op == 0x7c || last.op == 0xdc
                || last.op == 0x60 || last.op == 0x6b || last.op == 0x40 || last.op == 0xdb;
        if (!UncondStop && b + 1 < numBlocks) {
          succBlocks.add(b + 1);
        }
        if (last.branchTargetPc >= 0 && pcToIdx.containsKey(last.branchTargetPc)) {
          int tb = insnToBlock[pcToIdx.get(last.branchTargetPc)];
          if (!succBlocks.contains(tb)) succBlocks.add(tb);
        }

        for (int sb : succBlocks) {
          int nextM = meetWidth(inM[sb], curLatM);
          int nextX = meetWidth(inX[sb], curLatX);
          if (nextM != inM[sb]) {
            inM[sb] = nextM;
            inMReason[sb] = nextM == LAT_CONFLICT
                ? "Ambiguous static M width: conflicting 8-bit and 16-bit paths merge at block entry"
                : rsnM;
            changed = true;
          } else if (inMReason[sb] == null && rsnM != null) {
            inMReason[sb] = rsnM;
          }
          if (nextX != inX[sb]) {
            inX[sb] = nextX;
            inXReason[sb] = nextX == LAT_CONFLICT
                ? "Ambiguous static X width: conflicting 8-bit and 16-bit paths merge at block entry"
                : rsnX;
            changed = true;
          } else if (inXReason[sb] == null && rsnX != null) {
            inXReason[sb] = rsnX;
          }
          if (phpM != LAT_UNKNOWN && savedPhpM[sb] == LAT_UNKNOWN) {
            savedPhpM[sb] = phpM;
            savedPhpMReason[sb] = phpRsnM;
          }
          if (phpX != LAT_UNKNOWN && savedPhpX[sb] == LAT_UNKNOWN) {
            savedPhpX[sb] = phpX;
            savedPhpXReason[sb] = phpRsnX;
          }
        }
      }
    }

    // Pass 4: Build per-instruction AnalyzedLine and per-block BasicBlockSummary
    List<AnalyzedLine> outLines = new ArrayList<>(raw.size());
    List<BasicBlockSummary> outBlocks = new ArrayList<>(numBlocks);

    for (int b = 0; b < numBlocks; b++) {
      int sIdx = blockStarts.get(b);
      int eIdx = blockEndIdx[b];
      String bStartAddr = String.format("%02X:%04X", bank, raw.get(sIdx).pc);
      String bEndAddr = String.format("%02X:%04X", bank, raw.get(eIdx).pc);
      String blockSpan = bStartAddr.equals(bEndAddr) ? bStartAddr : (bStartAddr + ".." + bEndAddr);

      int latM = inM[b];
      int latX = inX[b];
      RawInsn first = raw.get(sIdx);
      String bProvM = provenanceTag(latM, first.cdlExec, explicitMOverride != null);
      String bProvX = provenanceTag(latX, first.cdlExec, explicitXOverride != null);
      String bReasonM = buildReason(latM, inMReason[b], first.decM8, first.cdlExec, explicitMOverride != null, "M (Accumulator)");
      String bReasonX = buildReason(latX, inXReason[b], first.decX8, first.cdlExec, explicitXOverride != null, "X/Y (Index)");

      String blockSummary = String.format(
          "A=%db [%s] • X/Y=%db [%s]",
          first.decM8 ? 8 : 16, shortProvLabel(bProvM),
          first.decX8 ? 8 : 16, shortProvLabel(bProvX));
      outBlocks.add(new BasicBlockSummary(
          b, bStartAddr, bEndAddr, (eIdx - sIdx + 1),
          latM, latX, first.decM8, first.decX8, bProvM, bProvX, blockSummary));

      for (int i = sIdx; i <= eIdx; i++) {
        RawInsn ins = raw.get(i);
        String pM = provenanceTag(latM, ins.cdlExec, explicitMOverride != null);
        String pX = provenanceTag(latX, ins.cdlExec, explicitXOverride != null);
        String rM = buildReason(latM, inMReason[b], ins.decM8, ins.cdlExec, explicitMOverride != null, "M (Accumulator)");
        String rX = buildReason(latX, inXReason[b], ins.decX8, ins.cdlExec, explicitXOverride != null, "X/Y (Index)");

        String transition = null;
        if (ins.op == 0xc2 && (ins.b1 & 0x30) != 0) {
          List<String> ch = new ArrayList<>(2);
          if ((ins.b1 & 0x20) != 0) ch.add("A → 16-bit (M=0)");
          if ((ins.b1 & 0x10) != 0) ch.add("X/Y → 16-bit (X=0)");
          transition = "STATIC WIDTH SWITCH: " + String.join(", ", ch);
        } else if (ins.op == 0xe2 && (ins.b1 & 0x30) != 0) {
          List<String> ch = new ArrayList<>(2);
          if ((ins.b1 & 0x20) != 0) ch.add("A → 8-bit (M=1)");
          if ((ins.b1 & 0x10) != 0) ch.add("X/Y → 8-bit (X=1)");
          transition = "STATIC WIDTH SWITCH: " + String.join(", ", ch);
        } else if (ins.op == 0xfb) {
          transition = "MODE SWITCH (XCE): Carry ↔ Emulation Flag E";
        } else if (ins.op == 0x28) {
          transition = "STACK FLAGS RESTORE (PLP): Restores M/X widths from stack";
        }

        String text = ins.operand.isEmpty() ? ins.mnem : (ins.mnem + " " + ins.operand);
        DisasmLine dl = new DisasmLine(bank, ins.pc, ins.hex, text, ins.len);
        outLines.add(new AnalyzedLine(
            dl,
            ins.op,
            ins.mnem,
            ins.operand,
            ins.mode,
            b,
            i == sIdx,
            blockSpan,
            ins.decM8,
            ins.decX8,
            latM,
            latX,
            pM,
            pX,
            rM,
            rX,
            transition,
            ins.cdlExec,
            opcodeDoc(ins.mnem)));
      }
    }

    return new StaticAnalysisResult(outLines, outBlocks);
  }

  private static String provenanceTag(int lat, boolean cdlExec, boolean hasOverride) {
    if (hasOverride) return "OVERRIDE";
    return switch (lat) {
      case LAT_STATIC_8, LAT_STATIC_16 -> "STATIC";
      case LAT_CONFLICT -> "CONFLICT";
      default -> cdlExec ? "CDL_RUNTIME" : "ASSUMED_CPU";
    };
  }

  private static String shortProvLabel(String prov) {
    return switch (prov) {
      case "STATIC" -> "Static";
      case "CONFLICT" -> "Conflict!";
      case "CDL_RUNTIME" -> "Runtime CDL";
      case "OVERRIDE" -> "Forced";
      default -> "Entry/CPU";
    };
  }

  private static String buildReason(
      int lat, String staticWhy, boolean dec8, boolean cdlExec, boolean hasOverride, String regLabel) {
    int bits = dec8 ? 8 : 16;
    if (hasOverride) {
      return regLabel + " forced to " + bits + "-bit via explicit manual disassembler override.";
    }
    if (lat == LAT_STATIC_8 || lat == LAT_STATIC_16) {
      return staticWhy != null ? staticWhy : ("Statically proven " + bits + "-bit");
    }
    if (lat == LAT_CONFLICT) {
      return (staticWhy != null ? staticWhy : "Conflicting static paths")
          + " (decoded as " + bits + "-bit via " + (cdlExec ? "CDL runtime trace" : "live CPU flag") + ")";
    }
    if (cdlExec) {
      return "Not statically set before this point in routine (inherited from caller); verified "
          + bits + "-bit at runtime by Code/Data Logger (CDL).";
    }
    return "Not statically set before this point in routine and not yet executed; assuming "
        + bits + "-bit from current CPU P register.";
  }
}
