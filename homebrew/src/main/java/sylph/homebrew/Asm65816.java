package sylph.homebrew;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fluent 65C816 machine-code assembler for building deterministic SNES homebrew test ROMs in-tree.
 * Operates within a 32 KB LoROM bank ($8000-$FFFF) with label resolution for branches and jumps.
 */
public final class Asm65816 {
  private final byte[] rom;
  private int pc; // CPU address in $8000..$FFFF

  private record Fixup(int romOffset, int instrPc, String label, FixupType type) {}

  private enum FixupType {
    REL8,
    ABS16
  }

  private final Map<String, Integer> labels = new HashMap<>();
  private final List<Fixup> fixups = new ArrayList<>();

  public Asm65816(byte[] rom) {
    this.rom = rom;
    this.pc = 0x8000;
  }

  public Asm65816 org(int cpuAddress) {
    if (cpuAddress < 0x8000 || cpuAddress > 0xFFFF) {
      throw new IllegalArgumentException("LoROM bank 0 address out of range: $"
          + Integer.toHexString(cpuAddress));
    }
    if (cpuAddress < this.pc) {
      throw new IllegalStateException(String.format(
          "Section overlap: org($%04X) is behind current PC ($%04X)", cpuAddress, this.pc));
    }
    this.pc = cpuAddress;
    return this;
  }

  public int pc() {
    return pc;
  }

  public Asm65816 label(String name) {
    labels.put(name, pc);
    return this;
  }

  public int labelAddress(String name) {
    Integer addr = labels.get(name);
    if (addr == null) {
      throw new IllegalStateException("Unknown label: " + name);
    }
    return addr;
  }

  public Asm65816 emitByte(int b) {
    rom[pc - 0x8000] = (byte) (b & 0xFF);
    pc++;
    return this;
  }

  public Asm65816 emitWord(int w) {
    emitByte(w & 0xFF);
    emitByte((w >> 8) & 0xFF);
    return this;
  }

  public Asm65816 emitBytes(byte[] data) {
    for (byte b : data) {
      emitByte(b & 0xFF);
    }
    return this;
  }

  // System / flag instructions
  public Asm65816 sei() { return emitByte(0x78); }
  public Asm65816 clc() { return emitByte(0x18); }
  public Asm65816 sec() { return emitByte(0x38); }
  public Asm65816 xce() { return emitByte(0xFB); }
  public Asm65816 nop() { return emitByte(0xEA); }
  public Asm65816 wai() { return emitByte(0xCB); }
  public Asm65816 rti() { return emitByte(0x40); }
  public Asm65816 rts() { return emitByte(0x60); }
  public Asm65816 txs() { return emitByte(0x9A); }
  public Asm65816 tax() { return emitByte(0xAA); }
  public Asm65816 tay() { return emitByte(0xA8); }
  public Asm65816 txa() { return emitByte(0x8A); }
  public Asm65816 tya() { return emitByte(0x98); }
  public Asm65816 pha() { return emitByte(0x48); }
  public Asm65816 pla() { return emitByte(0x68); }
  public Asm65816 phx() { return emitByte(0xDA); }
  public Asm65816 plx() { return emitByte(0xFA); }
  public Asm65816 phy() { return emitByte(0x5A); }
  public Asm65816 ply() { return emitByte(0x7A); }
  public Asm65816 php() { return emitByte(0x08); }
  public Asm65816 plp() { return emitByte(0x28); }

  public Asm65816 rep(int mask) { return emitByte(0xC2).emitByte(mask); }
  public Asm65816 sep(int mask) { return emitByte(0xE2).emitByte(mask); }

  // Load / Store 8-bit immediate
  public Asm65816 ldaImm8(int val) { return emitByte(0xA9).emitByte(val); }
  public Asm65816 ldaImm16(int val) { return emitByte(0xA9).emitWord(val); }
  public Asm65816 ldxImm16(int val) { return emitByte(0xA2).emitWord(val); }
  public Asm65816 ldyImm16(int val) { return emitByte(0xA0).emitWord(val); }

  // Direct Page ($00..$FF)
  public Asm65816 ldaDp(int dp) { return emitByte(0xA5).emitByte(dp); }
  public Asm65816 staDp(int dp) { return emitByte(0x85).emitByte(dp); }
  public Asm65816 stzDp(int dp) { return emitByte(0x64).emitByte(dp); }
  public Asm65816 incDp(int dp) { return emitByte(0xE6).emitByte(dp); }
  public Asm65816 decDp(int dp) { return emitByte(0xC6).emitByte(dp); }
  public Asm65816 adcDp(int dp) { return emitByte(0x65).emitByte(dp); }
  public Asm65816 sbcDp(int dp) { return emitByte(0xE5).emitByte(dp); }
  public Asm65816 andDp(int dp) { return emitByte(0x25).emitByte(dp); }
  public Asm65816 oraDp(int dp) { return emitByte(0x05).emitByte(dp); }
  public Asm65816 eorDp(int dp) { return emitByte(0x45).emitByte(dp); }
  public Asm65816 cmpDp(int dp) { return emitByte(0xC5).emitByte(dp); }

  // Absolute ($0000..$FFFF)
  public Asm65816 ldaAbs(int addr) { return emitByte(0xAD).emitWord(addr); }
  public Asm65816 ldaAbsX(int addr) { return emitByte(0xBD).emitWord(addr); }
  public Asm65816 staAbs(int addr) { return emitByte(0x8D).emitWord(addr); }
  public Asm65816 staAbsX(int addr) { return emitByte(0x9D).emitWord(addr); }
  public Asm65816 stzAbs(int addr) { return emitByte(0x9C).emitWord(addr); }
  public Asm65816 stzAbsX(int addr) { return emitByte(0x9E).emitWord(addr); }
  public Asm65816 bitAbs(int addr) { return emitByte(0x2C).emitWord(addr); }

  // ALU Immediate
  public Asm65816 andImm8(int val) { return emitByte(0x29).emitByte(val); }
  public Asm65816 andImm16(int val) { return emitByte(0x29).emitWord(val); }
  public Asm65816 oraImm8(int val) { return emitByte(0x09).emitByte(val); }
  public Asm65816 oraImm16(int val) { return emitByte(0x09).emitWord(val); }
  public Asm65816 eorImm16(int val) { return emitByte(0x49).emitWord(val); }
  public Asm65816 adcImm8(int val) { return emitByte(0x69).emitByte(val); }
  public Asm65816 adcImm16(int val) { return emitByte(0x69).emitWord(val); }
  public Asm65816 sbcImm8(int val) { return emitByte(0xE9).emitByte(val); }
  public Asm65816 sbcImm16(int val) { return emitByte(0xE9).emitWord(val); }
  public Asm65816 cmpImm8(int val) { return emitByte(0xC9).emitByte(val); }
  public Asm65816 cmpImm16(int val) { return emitByte(0xC9).emitWord(val); }
  public Asm65816 cpxImm16(int val) { return emitByte(0xE0).emitWord(val); }
  public Asm65816 cpyImm16(int val) { return emitByte(0xC0).emitWord(val); }

  // Index increments / decrements
  public Asm65816 inx() { return emitByte(0xE8); }
  public Asm65816 dex() { return emitByte(0xCA); }
  public Asm65816 iny() { return emitByte(0xC8); }
  public Asm65816 dey() { return emitByte(0x88); }

  // Branches (8-bit relative)
  public Asm65816 bra(String label) { return emitBranch(0x80, label); }
  public Asm65816 beq(String label) { return emitBranch(0xF0, label); }
  public Asm65816 bne(String label) { return emitBranch(0xD0, label); }
  public Asm65816 bcc(String label) { return emitBranch(0x90, label); }
  public Asm65816 bcs(String label) { return emitBranch(0xB0, label); }
  public Asm65816 bmi(String label) { return emitBranch(0x30, label); }
  public Asm65816 bpl(String label) { return emitBranch(0x10, label); }

  private Asm65816 emitBranch(int opcode, String label) {
    emitByte(opcode);
    int offsetPos = pc - 0x8000;
    emitByte(0x00);
    fixups.add(new Fixup(offsetPos, pc, label, FixupType.REL8));
    return this;
  }

  // Jumps & Calls (16-bit absolute)
  public Asm65816 jmp(String label) {
    emitByte(0x4C);
    int offsetPos = pc - 0x8000;
    emitWord(0x0000);
    fixups.add(new Fixup(offsetPos, pc, label, FixupType.ABS16));
    return this;
  }

  public Asm65816 jsr(String label) {
    emitByte(0x20);
    int offsetPos = pc - 0x8000;
    emitWord(0x0000);
    fixups.add(new Fixup(offsetPos, pc, label, FixupType.ABS16));
    return this;
  }

  public void resolveFixups() {
    for (Fixup f : fixups) {
      Integer target = labels.get(f.label);
      if (target == null) {
        throw new IllegalStateException("Unresolved label: " + f.label);
      }
      if (f.type == FixupType.REL8) {
        int delta = target - f.instrPc;
        if (delta < -128 || delta > 127) {
          throw new IllegalStateException(
              "Branch out of 8-bit range to label '" + f.label + "': delta=" + delta);
        }
        rom[f.romOffset] = (byte) (delta & 0xFF);
      } else if (f.type == FixupType.ABS16) {
        rom[f.romOffset] = (byte) (target & 0xFF);
        rom[f.romOffset + 1] = (byte) ((target >> 8) & 0xFF);
      }
    }
  }
}
