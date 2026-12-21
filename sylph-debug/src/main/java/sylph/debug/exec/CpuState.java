package sylph.debug.exec;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import sylph.core.Cpu65816;

/**
 * Immutable 65C816 register file: accumulator (full 16-bit C), index registers, stack pointer,
 * program counter + program bank, data bank, direct page, processor status byte and the emulation
 * flag.
 */
public record CpuState(int a, int x, int y, int sp, int pc, int pb, int db, int dp, int p, boolean e) {

  public CpuState {
    a &= 0xFFFF;
    x &= 0xFFFF;
    y &= 0xFFFF;
    sp &= 0xFFFF;
    pc &= 0xFFFF;
    pb &= 0xFF;
    db &= 0xFF;
    dp &= 0xFFFF;
    p &= 0xFF;
  }

  public static CpuState capture(Cpu65816 c) {
    return new CpuState(c.a, c.x, c.y, c.sp, c.pc, c.k, c.db, c.dp, c.getFlags(), c.e);
  }

  /** 24-bit address of the next instruction ({@code PB:PC}). */
  public int pc24() {
    return (pb << 16) | pc;
  }

  public boolean m8() {
    return e || (p & 0x20) != 0;
  }

  public boolean x8() {
    return e || (p & 0x10) != 0;
  }

  /**
   * Writes this register file into {@code c}. Status bits go through {@link Cpu65816#setFlags},
   * so emulation mode and 8-bit index mode apply the same truncation the CPU would.
   */
  public void applyTo(Cpu65816 c) {
    c.e = e;
    c.a = a;
    c.x = x;
    c.y = y;
    c.sp = sp;
    c.pc = pc;
    c.k = pb;
    c.db = db;
    c.dp = dp;
    c.setFlags(p);
  }

  /** Returns a copy with one register replaced (names: a x y sp pc pb k db dbr dp d p flags e pc24). */
  public CpuState with(String register, int value) {
    String r = register == null ? "" : register.trim().toLowerCase(Locale.ROOT);
    return switch (r) {
      case "a", "c" -> new CpuState(value, x, y, sp, pc, pb, db, dp, p, e);
      case "x" -> new CpuState(a, value, y, sp, pc, pb, db, dp, p, e);
      case "y" -> new CpuState(a, x, value, sp, pc, pb, db, dp, p, e);
      case "sp", "s" -> new CpuState(a, x, y, value, pc, pb, db, dp, p, e);
      case "pc" -> value > 0xFFFF
          ? new CpuState(a, x, y, sp, value, value >>> 16, db, dp, p, e)
          : new CpuState(a, x, y, sp, value, pb, db, dp, p, e);
      case "pc24" -> new CpuState(a, x, y, sp, value, value >>> 16, db, dp, p, e);
      case "pb", "k", "pbr" -> new CpuState(a, x, y, sp, pc, value, db, dp, p, e);
      case "db", "dbr" -> new CpuState(a, x, y, sp, pc, pb, value, dp, p, e);
      case "dp", "d" -> new CpuState(a, x, y, sp, pc, pb, db, value, p, e);
      case "p", "flags", "status" -> new CpuState(a, x, y, sp, pc, pb, db, dp, value, e);
      case "e" -> new CpuState(a, x, y, sp, pc, pb, db, dp, p, value != 0);
      default -> throw new IllegalArgumentException("Unknown 65C816 register '" + register
          + "' (use a, x, y, sp, pc, pb, db, dp, p, e)");
    };
  }

  /** {@code NVMXDIZC}: upper-case = set, lower-case = clear; {@code E} suffix in emulation mode. */
  public static String flagsString(int p, boolean e) {
    String names = "NVMXDIZC";
    StringBuilder sb = new StringBuilder(9);
    for (int i = 0; i < 8; i++) {
      boolean set = (p & (0x80 >>> i)) != 0;
      char ch = names.charAt(i);
      sb.append(set ? ch : Character.toLowerCase(ch));
    }
    if (e) {
      sb.append('E');
    }
    return sb.toString();
  }

  public static String formatPc24(int pc24) {
    return String.format(Locale.ROOT, "$%02X:%04X", (pc24 >>> 16) & 0xFF, pc24 & 0xFFFF);
  }

  /** JSON-friendly map (integers plus formatted {@code pc} and {@code flags}). */
  public Map<String, Object> toMap() {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("pc", formatPc24(pc24()));
    m.put("pc24", pc24());
    m.put("a", a);
    m.put("x", x);
    m.put("y", y);
    m.put("sp", sp);
    m.put("dp", dp);
    m.put("db", db);
    m.put("pb", pb);
    m.put("p", p);
    m.put("e", e);
    m.put("flags", flagsString(p, e));
    m.put("m8", m8());
    m.put("x8", x8());
    return m;
  }
}
