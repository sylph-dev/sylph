package sylph.core;

/**
 * WDC 65C816 16-bit CPU for the Ricoh 5A22.
 * Ported from LakeSnes cpu.c (MIT License).
 */
public final class Cpu65816 {
  private final Snes snes;

  // Registers (unsigned 16-bit / 8-bit values stored in int)
  public int a;
  public int x;
  public int y;
  public int sp;
  public int pc;
  public int dp;
  public int k; // Program Bank (PB)
  public int db; // Data Bank (DB)

  // Flags
  public boolean c;
  public boolean z;
  public boolean v;
  public boolean n;
  public boolean i;
  public boolean d;
  public boolean xf;
  public boolean mf;
  public boolean e;

  // Power state (WAI/STP)
  public boolean waiting;
  public boolean stopped;

  // Interrupts
  public boolean irqWanted;
  public boolean nmiWanted;
  public boolean intWanted;
  public boolean resetWanted;

  // Attribution tracking for sylph-debug
  public int lastOpcodeBank;
  public int lastOpcodePc;

  // Scratch low address for addressing mode helpers
  private int lowAdr;

  public Cpu65816(Snes snes) {
    this.snes = snes;
  }

  public void reset(boolean hard) {
    if (hard) {
      a = 0;
      x = 0;
      y = 0;
      sp = 0;
      pc = 0;
      dp = 0;
      k = 0;
      db = 0;
      c = false;
      z = false;
      v = false;
      n = false;
      i = false;
      d = false;
      xf = false;
      mf = false;
      e = false;
      irqWanted = false;
      lastOpcodeBank = 0;
      lastOpcodePc = 0;
    }
    waiting = false;
    stopped = false;
    nmiWanted = false;
    intWanted = false;
    resetWanted = true;
  }

  public void runOpcode() {
    if (resetWanted) {
      resetWanted = false;
      read((k << 16) | pc);
      idle();
      read(0x100 | (sp & 0xff));
      sp = (sp - 1) & 0xffff;
      read(0x100 | (sp & 0xff));
      sp = (sp - 1) & 0xffff;
      read(0x100 | (sp & 0xff));
      sp = (sp - 1) & 0xffff;
      sp = (sp & 0xff) | 0x100;
      e = true;
      i = true;
      d = false;
      setFlags(getFlags());
      k = 0;
      pc = readWord(0xfffc, 0xfffd, false);
      return;
    }
    if (stopped) {
      idleWait();
      return;
    }
    if (waiting) {
      if (irqWanted || nmiWanted) {
        waiting = false;
        idle();
        checkInt();
        idle();
        return;
      } else {
        idleWait();
        return;
      }
    }
    if (intWanted) {
      read((k << 16) | pc);
      doInterrupt();
    } else {
      lastOpcodeBank = k;
      lastOpcodePc = pc;
      int opcode = readOpcode();
      if (snes.debugHooks != null) {
        snes.debugHooks.onOpcodeFetch(lastOpcodeBank, lastOpcodePc, opcode, mf, xf);
      }
      doOpcode(opcode);
    }
  }

  public void nmi() {
    nmiWanted = true;
  }

  public void setIrq(boolean state) {
    irqWanted = state;
  }

  private int read(int adr) {
    return snes.cpuRead(adr & 0xffffff);
  }

  private void write(int adr, int val) {
    snes.cpuWrite(adr & 0xffffff, val & 0xff);
  }

  private void idle() {
    snes.cpuIdle(false);
  }

  private void idleWait() {
    snes.cpuIdle(true);
  }

  private void checkInt() {
    intWanted = nmiWanted || (irqWanted && !i);
  }

  private int readOpcode() {
    int val = read((k << 16) | pc);
    pc = (pc + 1) & 0xffff;
    return val;
  }

  private int readOpcodeWord(boolean intCheck) {
    int low = readOpcode();
    if (intCheck) {
      checkInt();
    }
    return low | (readOpcode() << 8);
  }

  public int getFlags() {
    int val = (n ? 1 : 0) << 7;
    val |= (v ? 1 : 0) << 6;
    val |= (mf ? 1 : 0) << 5;
    val |= (xf ? 1 : 0) << 4;
    val |= (d ? 1 : 0) << 3;
    val |= (i ? 1 : 0) << 2;
    val |= (z ? 1 : 0) << 1;
    val |= (c ? 1 : 0);
    return val;
  }

  public void setFlags(int val) {
    n = (val & 0x80) != 0;
    v = (val & 0x40) != 0;
    mf = (val & 0x20) != 0;
    xf = (val & 0x10) != 0;
    d = (val & 8) != 0;
    i = (val & 4) != 0;
    z = (val & 2) != 0;
    c = (val & 1) != 0;
    if (e) {
      mf = true;
      xf = true;
      sp = (sp & 0xff) | 0x100;
    }
    if (xf) {
      x &= 0xff;
      y &= 0xff;
    }
  }

  private void setZN(int value, boolean isByte) {
    if (isByte) {
      z = (value & 0xff) == 0;
      n = (value & 0x80) != 0;
    } else {
      z = (value & 0xffff) == 0;
      n = (value & 0x8000) != 0;
    }
  }

  private void doBranch(boolean check) {
    if (!check) {
      checkInt();
    }
    int value = readOpcode();
    if (check) {
      checkInt();
      idle();
      pc = (pc + (byte) value) & 0xffff;
    }
  }

  private int pullByte() {
    sp = (sp + 1) & 0xffff;
    if (e) {
      sp = (sp & 0xff) | 0x100;
    }
    return read(sp);
  }

  private void pushByte(int value) {
    write(sp, value & 0xff);
    sp = (sp - 1) & 0xffff;
    if (e) {
      sp = (sp & 0xff) | 0x100;
    }
  }

  private int pullWord(boolean intCheck) {
    int value = pullByte();
    if (intCheck) {
      checkInt();
    }
    return value | (pullByte() << 8);
  }

  private void pushWord(int value, boolean intCheck) {
    pushByte((value >>> 8) & 0xff);
    if (intCheck) {
      checkInt();
    }
    pushByte(value & 0xff);
  }

  private int readWord(int adrl, int adrh, boolean intCheck) {
    int value = read(adrl);
    if (intCheck) {
      checkInt();
    }
    return value | (read(adrh) << 8);
  }

  private void writeWord(int adrl, int adrh, int value, boolean reversed, boolean intCheck) {
    if (reversed) {
      write(adrh, (value >>> 8) & 0xff);
      if (intCheck) {
        checkInt();
      }
      write(adrl, value & 0xff);
    } else {
      write(adrl, value & 0xff);
      if (intCheck) {
        checkInt();
      }
      write(adrh, (value >>> 8) & 0xff);
    }
  }

  private void doInterrupt() {
    idle();
    if (!e) {
      pushByte(k);
    }
    pushWord(pc, false);
    pushByte(getFlags());
    i = true;
    d = false;
    k = 0;
    intWanted = false;
    if (nmiWanted) {
      nmiWanted = false;
      pc = e ? readWord(0xfffa, 0xfffb, false) : readWord(0xffea, 0xffeb, false);
    } else {
      pc = e ? readWord(0xfffe, 0xffff, false) : readWord(0xffee, 0xffef, false);
    }
  }

  // Addressing modes

  private void adrImp() {
    checkInt();
    if (intWanted) {
      read((k << 16) | pc);
    } else {
      idle();
    }
  }

  private int adrImm(boolean xFlag) {
    if ((xFlag && xf) || (!xFlag && mf)) {
      lowAdr = (k << 16) | pc;
      pc = (pc + 1) & 0xffff;
      return 0;
    } else {
      lowAdr = (k << 16) | pc;
      pc = (pc + 1) & 0xffff;
      int high = (k << 16) | pc;
      pc = (pc + 1) & 0xffff;
      return high;
    }
  }

  private int adrDp() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    lowAdr = (dp + adr) & 0xffff;
    return (dp + adr + 1) & 0xffff;
  }

  private int adrDpx() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    idle();
    lowAdr = (dp + adr + x) & 0xffff;
    return (dp + adr + x + 1) & 0xffff;
  }

  private int adrDpy() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    idle();
    lowAdr = (dp + adr + y) & 0xffff;
    return (dp + adr + y + 1) & 0xffff;
  }

  private int adrIdp() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    int pointer = readWord((dp + adr) & 0xffff, (dp + adr + 1) & 0xffff, false);
    lowAdr = ((db << 16) + pointer) & 0xffffff;
    return ((db << 16) + pointer + 1) & 0xffffff;
  }

  private int adrIdx() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    idle();
    int pointer = readWord((dp + adr + x) & 0xffff, (dp + adr + x + 1) & 0xffff, false);
    lowAdr = ((db << 16) + pointer) & 0xffffff;
    return ((db << 16) + pointer + 1) & 0xffffff;
  }

  private int adrIdy(boolean write) {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    int pointer = readWord((dp + adr) & 0xffff, (dp + adr + 1) & 0xffff, false);
    if (write || !xf || ((pointer >>> 8) != (((pointer + y) & 0xffff) >>> 8))) {
      idle();
    }
    lowAdr = ((db << 16) + pointer + y) & 0xffffff;
    return ((db << 16) + pointer + y + 1) & 0xffffff;
  }

  private int adrIdl() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    int pointer = readWord((dp + adr) & 0xffff, (dp + adr + 1) & 0xffff, false);
    pointer |= read((dp + adr + 2) & 0xffff) << 16;
    lowAdr = pointer & 0xffffff;
    return (pointer + 1) & 0xffffff;
  }

  private int adrIly() {
    int adr = readOpcode();
    if ((dp & 0xff) != 0) {
      idle();
    }
    int pointer = readWord((dp + adr) & 0xffff, (dp + adr + 1) & 0xffff, false);
    pointer |= read((dp + adr + 2) & 0xffff) << 16;
    lowAdr = (pointer + y) & 0xffffff;
    return (pointer + y + 1) & 0xffffff;
  }

  private int adrSr() {
    int adr = readOpcode();
    idle();
    lowAdr = (sp + adr) & 0xffff;
    return (sp + adr + 1) & 0xffff;
  }

  private int adrIsy() {
    int adr = readOpcode();
    idle();
    int pointer = readWord((sp + adr) & 0xffff, (sp + adr + 1) & 0xffff, false);
    idle();
    lowAdr = ((db << 16) + pointer + y) & 0xffffff;
    return ((db << 16) + pointer + y + 1) & 0xffffff;
  }

  private int adrAbs() {
    int adr = readOpcodeWord(false);
    lowAdr = ((db << 16) + adr) & 0xffffff;
    return ((db << 16) + adr + 1) & 0xffffff;
  }

  private int adrAbx(boolean write) {
    int adr = readOpcodeWord(false);
    if (write || !xf || ((adr >>> 8) != (((adr + x) & 0xffff) >>> 8))) {
      idle();
    }
    lowAdr = ((db << 16) + adr + x) & 0xffffff;
    return ((db << 16) + adr + x + 1) & 0xffffff;
  }

  private int adrAby(boolean write) {
    int adr = readOpcodeWord(false);
    if (write || !xf || ((adr >>> 8) != (((adr + y) & 0xffff) >>> 8))) {
      idle();
    }
    lowAdr = ((db << 16) + adr + y) & 0xffffff;
    return ((db << 16) + adr + y + 1) & 0xffffff;
  }

  private int adrAbl() {
    int adr = readOpcodeWord(false);
    adr |= readOpcode() << 16;
    lowAdr = adr & 0xffffff;
    return (adr + 1) & 0xffffff;
  }

  private int adrAlx() {
    int adr = readOpcodeWord(false);
    adr |= readOpcode() << 16;
    lowAdr = (adr + x) & 0xffffff;
    return (adr + x + 1) & 0xffffff;
  }

  // ALU & Read/Modify/Write Operations

  private void and(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low);
      a = (a & 0xff00) | ((a & value) & 0xff);
    } else {
      int value = readWord(low, high, true);
      a &= value;
    }
    setZN(a, mf);
  }

  private void ora(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low);
      a = (a & 0xff00) | ((a | value) & 0xff);
    } else {
      int value = readWord(low, high, true);
      a |= value;
    }
    setZN(a, mf);
  }

  private void eor(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low);
      a = (a & 0xff00) | ((a ^ value) & 0xff);
    } else {
      int value = readWord(low, high, true);
      a ^= value;
    }
    setZN(a, mf);
  }

  private void adc(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low);
      int result;
      if (d) {
        result = (a & 0xf) + (value & 0xf) + (c ? 1 : 0);
        if (result > 0x9) {
          result = ((result + 0x6) & 0xf) + 0x10;
        }
        result = (a & 0xf0) + (value & 0xf0) + result;
      } else {
        result = (a & 0xff) + value + (c ? 1 : 0);
      }
      v = (a & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
      if (d && result > 0x9f) {
        result += 0x60;
      }
      c = result > 0xff;
      a = (a & 0xff00) | (result & 0xff);
    } else {
      int value = readWord(low, high, true);
      int result;
      if (d) {
        result = (a & 0xf) + (value & 0xf) + (c ? 1 : 0);
        if (result > 0x9) result = ((result + 0x6) & 0xf) + 0x10;
        result = (a & 0xf0) + (value & 0xf0) + result;
        if (result > 0x9f) result = ((result + 0x60) & 0xff) + 0x100;
        result = (a & 0xf00) + (value & 0xf00) + result;
        if (result > 0x9ff) result = ((result + 0x600) & 0xfff) + 0x1000;
        result = (a & 0xf000) + (value & 0xf000) + result;
      } else {
        result = a + value + (c ? 1 : 0);
      }
      v = (a & 0x8000) == (value & 0x8000) && (value & 0x8000) != (result & 0x8000);
      if (d && result > 0x9fff) {
        result += 0x6000;
      }
      c = result > 0xffff;
      a = result & 0xffff;
    }
    setZN(a, mf);
  }

  private void sbc(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low) ^ 0xff;
      int result;
      if (d) {
        result = (a & 0xf) + (value & 0xf) + (c ? 1 : 0);
        if (result < 0x10) {
          result = (result - 0x6) & ((result - 0x6 < 0) ? 0xf : 0x1f);
        }
        result = (a & 0xf0) + (value & 0xf0) + result;
      } else {
        result = (a & 0xff) + value + (c ? 1 : 0);
      }
      v = (a & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
      if (d && result < 0x100) {
        result -= 0x60;
      }
      c = result > 0xff;
      a = (a & 0xff00) | (result & 0xff);
    } else {
      int value = readWord(low, high, true) ^ 0xffff;
      int result;
      if (d) {
        result = (a & 0xf) + (value & 0xf) + (c ? 1 : 0);
        if (result < 0x10) result = (result - 0x6) & ((result - 0x6 < 0) ? 0xf : 0x1f);
        result = (a & 0xf0) + (value & 0xf0) + result;
        if (result < 0x100) result = (result - 0x60) & ((result - 0x60 < 0) ? 0xff : 0x1ff);
        result = (a & 0xf00) + (value & 0xf00) + result;
        if (result < 0x1000) result = (result - 0x600) & ((result - 0x600 < 0) ? 0xfff : 0x1fff);
        result = (a & 0xf000) + (value & 0xf000) + result;
      } else {
        result = a + value + (c ? 1 : 0);
      }
      v = (a & 0x8000) == (value & 0x8000) && (value & 0x8000) != (result & 0x8000);
      if (d && result < 0x10000) {
        result -= 0x6000;
      }
      c = result > 0xffff;
      a = result & 0xffff;
    }
    setZN(a, mf);
  }

  private void cmp(int low, int high) {
    int result;
    if (mf) {
      checkInt();
      int value = read(low) ^ 0xff;
      result = (a & 0xff) + value + 1;
      c = result > 0xff;
    } else {
      int value = readWord(low, high, true) ^ 0xffff;
      result = a + value + 1;
      c = result > 0xffff;
    }
    setZN(result, mf);
  }

  private void cpx(int low, int high) {
    int result;
    if (xf) {
      checkInt();
      int value = read(low) ^ 0xff;
      result = (x & 0xff) + value + 1;
      c = result > 0xff;
    } else {
      int value = readWord(low, high, true) ^ 0xffff;
      result = x + value + 1;
      c = result > 0xffff;
    }
    setZN(result, xf);
  }

  private void cpy(int low, int high) {
    int result;
    if (xf) {
      checkInt();
      int value = read(low) ^ 0xff;
      result = (y & 0xff) + value + 1;
      c = result > 0xff;
    } else {
      int value = readWord(low, high, true) ^ 0xffff;
      result = y + value + 1;
      c = result > 0xffff;
    }
    setZN(result, xf);
  }

  private void bit(int low, int high) {
    if (mf) {
      checkInt();
      int value = read(low);
      int result = (a & 0xff) & value;
      z = result == 0;
      n = (value & 0x80) != 0;
      v = (value & 0x40) != 0;
    } else {
      int value = readWord(low, high, true);
      int result = a & value;
      z = result == 0;
      n = (value & 0x8000) != 0;
      v = (value & 0x4000) != 0;
    }
  }

  private void lda(int low, int high) {
    if (mf) {
      checkInt();
      a = (a & 0xff00) | read(low);
    } else {
      a = readWord(low, high, true);
    }
    setZN(a, mf);
  }

  private void ldx(int low, int high) {
    if (xf) {
      checkInt();
      x = read(low);
    } else {
      x = readWord(low, high, true);
    }
    setZN(x, xf);
  }

  private void ldy(int low, int high) {
    if (xf) {
      checkInt();
      y = read(low);
    } else {
      y = readWord(low, high, true);
    }
    setZN(y, xf);
  }

  private void sta(int low, int high) {
    if (mf) {
      checkInt();
      write(low, a & 0xff);
    } else {
      writeWord(low, high, a, false, true);
    }
  }

  private void stx(int low, int high) {
    if (xf) {
      checkInt();
      write(low, x & 0xff);
    } else {
      writeWord(low, high, x, false, true);
    }
  }

  private void sty(int low, int high) {
    if (xf) {
      checkInt();
      write(low, y & 0xff);
    } else {
      writeWord(low, high, y, false, true);
    }
  }

  private void stz(int low, int high) {
    if (mf) {
      checkInt();
      write(low, 0);
    } else {
      writeWord(low, high, 0, false, true);
    }
  }

  private void ror(int low, int high) {
    boolean carry;
    int result;
    if (mf) {
      int value = read(low);
      idle();
      carry = (value & 1) != 0;
      result = ((value >>> 1) | ((c ? 1 : 0) << 7)) & 0xff;
      checkInt();
      write(low, result);
    } else {
      int value = readWord(low, high, false);
      idle();
      carry = (value & 1) != 0;
      result = ((value >>> 1) | ((c ? 1 : 0) << 15)) & 0xffff;
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
    c = carry;
  }

  private void rol(int low, int high) {
    int result;
    if (mf) {
      result = (read(low) << 1) | (c ? 1 : 0);
      idle();
      c = (result & 0x100) != 0;
      result &= 0xff;
      checkInt();
      write(low, result);
    } else {
      result = (readWord(low, high, false) << 1) | (c ? 1 : 0);
      idle();
      c = (result & 0x10000) != 0;
      result &= 0xffff;
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
  }

  private void lsr(int low, int high) {
    int result;
    if (mf) {
      int value = read(low);
      idle();
      c = (value & 1) != 0;
      result = value >>> 1;
      checkInt();
      write(low, result);
    } else {
      int value = readWord(low, high, false);
      idle();
      c = (value & 1) != 0;
      result = value >>> 1;
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
  }

  private void asl(int low, int high) {
    int result;
    if (mf) {
      result = read(low) << 1;
      idle();
      c = (result & 0x100) != 0;
      result &= 0xff;
      checkInt();
      write(low, result);
    } else {
      result = readWord(low, high, false) << 1;
      idle();
      c = (result & 0x10000) != 0;
      result &= 0xffff;
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
  }

  private void inc(int low, int high) {
    int result;
    if (mf) {
      result = (read(low) + 1) & 0xff;
      idle();
      checkInt();
      write(low, result);
    } else {
      result = (readWord(low, high, false) + 1) & 0xffff;
      idle();
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
  }

  private void dec(int low, int high) {
    int result;
    if (mf) {
      result = (read(low) - 1) & 0xff;
      idle();
      checkInt();
      write(low, result);
    } else {
      result = (readWord(low, high, false) - 1) & 0xffff;
      idle();
      writeWord(low, high, result, true, true);
    }
    setZN(result, mf);
  }

  private void tsb(int low, int high) {
    if (mf) {
      int value = read(low);
      idle();
      z = ((a & 0xff) & value) == 0;
      checkInt();
      write(low, value | (a & 0xff));
    } else {
      int value = readWord(low, high, false);
      idle();
      z = (a & value) == 0;
      writeWord(low, high, value | a, true, true);
    }
  }

  private void trb(int low, int high) {
    if (mf) {
      int value = read(low);
      idle();
      z = ((a & 0xff) & value) == 0;
      checkInt();
      write(low, value & ~(a & 0xff));
    } else {
      int value = readWord(low, high, false);
      idle();
      z = (a & value) == 0;
      writeWord(low, high, value & ~a, true, true);
    }
  }

  private void doOpcode(int opcode) {
    int high;
    switch (opcode) {
      case 0x00 -> {
        readOpcode();
        if (!e) pushByte(k);
        pushWord(pc, false);
        pushByte(getFlags());
        i = true;
        d = false;
        k = 0;
        pc = e ? readWord(0xfffe, 0xffff, true) : readWord(0xffe6, 0xffe7, true);
      }
      case 0x01 -> {
        high = adrIdx();
        ora(lowAdr, high);
      }
      case 0x02 -> {
        readOpcode();
        if (!e) pushByte(k);
        pushWord(pc, false);
        pushByte(getFlags());
        i = true;
        d = false;
        k = 0;
        pc = e ? readWord(0xfff4, 0xfff5, true) : readWord(0xffe4, 0xffe5, true);
      }
      case 0x03 -> {
        high = adrSr();
        ora(lowAdr, high);
      }
      case 0x04 -> {
        high = adrDp();
        tsb(lowAdr, high);
      }
      case 0x05 -> {
        high = adrDp();
        ora(lowAdr, high);
      }
      case 0x06 -> {
        high = adrDp();
        asl(lowAdr, high);
      }
      case 0x07 -> {
        high = adrIdl();
        ora(lowAdr, high);
      }
      case 0x08 -> {
        idle();
        checkInt();
        pushByte(getFlags());
      }
      case 0x09 -> {
        high = adrImm(false);
        ora(lowAdr, high);
      }
      case 0x0a -> {
        adrImp();
        if (mf) {
          c = (a & 0x80) != 0;
          a = (a & 0xff00) | ((a << 1) & 0xff);
        } else {
          c = (a & 0x8000) != 0;
          a = (a << 1) & 0xffff;
        }
        setZN(a, mf);
      }
      case 0x0b -> {
        idle();
        pushWord(dp, true);
      }
      case 0x0c -> {
        high = adrAbs();
        tsb(lowAdr, high);
      }
      case 0x0d -> {
        high = adrAbs();
        ora(lowAdr, high);
      }
      case 0x0e -> {
        high = adrAbs();
        asl(lowAdr, high);
      }
      case 0x0f -> {
        high = adrAbl();
        ora(lowAdr, high);
      }
      case 0x10 -> doBranch(!n);
      case 0x11 -> {
        high = adrIdy(false);
        ora(lowAdr, high);
      }
      case 0x12 -> {
        high = adrIdp();
        ora(lowAdr, high);
      }
      case 0x13 -> {
        high = adrIsy();
        ora(lowAdr, high);
      }
      case 0x14 -> {
        high = adrDp();
        trb(lowAdr, high);
      }
      case 0x15 -> {
        high = adrDpx();
        ora(lowAdr, high);
      }
      case 0x16 -> {
        high = adrDpx();
        asl(lowAdr, high);
      }
      case 0x17 -> {
        high = adrIly();
        ora(lowAdr, high);
      }
      case 0x18 -> {
        adrImp();
        c = false;
      }
      case 0x19 -> {
        high = adrAby(false);
        ora(lowAdr, high);
      }
      case 0x1a -> {
        adrImp();
        if (mf) {
          a = (a & 0xff00) | ((a + 1) & 0xff);
        } else {
          a = (a + 1) & 0xffff;
        }
        setZN(a, mf);
      }
      case 0x1b -> {
        adrImp();
        sp = e ? ((a & 0xff) | 0x100) : a;
      }
      case 0x1c -> {
        high = adrAbs();
        trb(lowAdr, high);
      }
      case 0x1d -> {
        high = adrAbx(false);
        ora(lowAdr, high);
      }
      case 0x1e -> {
        high = adrAbx(true);
        asl(lowAdr, high);
      }
      case 0x1f -> {
        high = adrAlx();
        ora(lowAdr, high);
      }
      case 0x20 -> {
        int value = readOpcodeWord(false);
        idle();
        pushWord((pc - 1) & 0xffff, true);
        pc = value;
      }
      case 0x21 -> {
        high = adrIdx();
        and(lowAdr, high);
      }
      case 0x22 -> {
        int value = readOpcodeWord(false);
        pushByte(k);
        idle();
        int newK = readOpcode();
        pushWord((pc - 1) & 0xffff, true);
        pc = value;
        k = newK;
      }
      case 0x23 -> {
        high = adrSr();
        and(lowAdr, high);
      }
      case 0x24 -> {
        high = adrDp();
        bit(lowAdr, high);
      }
      case 0x25 -> {
        high = adrDp();
        and(lowAdr, high);
      }
      case 0x26 -> {
        high = adrDp();
        rol(lowAdr, high);
      }
      case 0x27 -> {
        high = adrIdl();
        and(lowAdr, high);
      }
      case 0x28 -> {
        idle();
        idle();
        checkInt();
        setFlags(pullByte());
      }
      case 0x29 -> {
        high = adrImm(false);
        and(lowAdr, high);
      }
      case 0x2a -> {
        adrImp();
        int result = (a << 1) | (c ? 1 : 0);
        if (mf) {
          c = (result & 0x100) != 0;
          a = (a & 0xff00) | (result & 0xff);
        } else {
          c = (result & 0x10000) != 0;
          a = result & 0xffff;
        }
        setZN(a, mf);
      }
      case 0x2b -> {
        idle();
        idle();
        dp = pullWord(true);
        setZN(dp, false);
      }
      case 0x2c -> {
        high = adrAbs();
        bit(lowAdr, high);
      }
      case 0x2d -> {
        high = adrAbs();
        and(lowAdr, high);
      }
      case 0x2e -> {
        high = adrAbs();
        rol(lowAdr, high);
      }
      case 0x2f -> {
        high = adrAbl();
        and(lowAdr, high);
      }
      case 0x30 -> doBranch(n);
      case 0x31 -> {
        high = adrIdy(false);
        and(lowAdr, high);
      }
      case 0x32 -> {
        high = adrIdp();
        and(lowAdr, high);
      }
      case 0x33 -> {
        high = adrIsy();
        and(lowAdr, high);
      }
      case 0x34 -> {
        high = adrDpx();
        bit(lowAdr, high);
      }
      case 0x35 -> {
        high = adrDpx();
        and(lowAdr, high);
      }
      case 0x36 -> {
        high = adrDpx();
        rol(lowAdr, high);
      }
      case 0x37 -> {
        high = adrIly();
        and(lowAdr, high);
      }
      case 0x38 -> {
        adrImp();
        c = true;
      }
      case 0x39 -> {
        high = adrAby(false);
        and(lowAdr, high);
      }
      case 0x3a -> {
        adrImp();
        if (mf) {
          a = (a & 0xff00) | ((a - 1) & 0xff);
        } else {
          a = (a - 1) & 0xffff;
        }
        setZN(a, mf);
      }
      case 0x3b -> {
        adrImp();
        a = sp;
        setZN(a, false);
      }
      case 0x3c -> {
        high = adrAbx(false);
        bit(lowAdr, high);
      }
      case 0x3d -> {
        high = adrAbx(false);
        and(lowAdr, high);
      }
      case 0x3e -> {
        high = adrAbx(true);
        rol(lowAdr, high);
      }
      case 0x3f -> {
        high = adrAlx();
        and(lowAdr, high);
      }
      case 0x40 -> {
        idle();
        idle();
        setFlags(pullByte());
        pc = pullWord(false);
        checkInt();
        if (!e) {
          k = pullByte();
        }
      }
      case 0x41 -> {
        high = adrIdx();
        eor(lowAdr, high);
      }
      case 0x42 -> {
        checkInt();
        readOpcode();
      }
      case 0x43 -> {
        high = adrSr();
        eor(lowAdr, high);
      }
      case 0x44 -> {
        int dest = readOpcode();
        int src = readOpcode();
        db = dest;
        write((dest << 16) | y, read((src << 16) | x));
        a = (a - 1) & 0xffff;
        x = (x - 1) & 0xffff;
        y = (y - 1) & 0xffff;
        if (a != 0xffff) {
          pc = (pc - 3) & 0xffff;
        }
        if (xf) {
          x &= 0xff;
          y &= 0xff;
        }
        idle();
        checkInt();
        idle();
      }
      case 0x45 -> {
        high = adrDp();
        eor(lowAdr, high);
      }
      case 0x46 -> {
        high = adrDp();
        lsr(lowAdr, high);
      }
      case 0x47 -> {
        high = adrIdl();
        eor(lowAdr, high);
      }
      case 0x48 -> {
        idle();
        if (mf) {
          checkInt();
          pushByte(a & 0xff);
        } else {
          pushWord(a, true);
        }
      }
      case 0x49 -> {
        high = adrImm(false);
        eor(lowAdr, high);
      }
      case 0x4a -> {
        adrImp();
        c = (a & 1) != 0;
        if (mf) {
          a = (a & 0xff00) | ((a >>> 1) & 0x7f);
        } else {
          a >>>= 1;
        }
        setZN(a, mf);
      }
      case 0x4b -> {
        idle();
        checkInt();
        pushByte(k);
      }
      case 0x4c -> pc = readOpcodeWord(true);
      case 0x4d -> {
        high = adrAbs();
        eor(lowAdr, high);
      }
      case 0x4e -> {
        high = adrAbs();
        lsr(lowAdr, high);
      }
      case 0x4f -> {
        high = adrAbl();
        eor(lowAdr, high);
      }
      case 0x50 -> doBranch(!v);
      case 0x51 -> {
        high = adrIdy(false);
        eor(lowAdr, high);
      }
      case 0x52 -> {
        high = adrIdp();
        eor(lowAdr, high);
      }
      case 0x53 -> {
        high = adrIsy();
        eor(lowAdr, high);
      }
      case 0x54 -> {
        int dest = readOpcode();
        int src = readOpcode();
        db = dest;
        write((dest << 16) | y, read((src << 16) | x));
        a = (a - 1) & 0xffff;
        x = (x + 1) & 0xffff;
        y = (y + 1) & 0xffff;
        if (a != 0xffff) {
          pc = (pc - 3) & 0xffff;
        }
        if (xf) {
          x &= 0xff;
          y &= 0xff;
        }
        idle();
        checkInt();
        idle();
      }
      case 0x55 -> {
        high = adrDpx();
        eor(lowAdr, high);
      }
      case 0x56 -> {
        high = adrDpx();
        lsr(lowAdr, high);
      }
      case 0x57 -> {
        high = adrIly();
        eor(lowAdr, high);
      }
      case 0x58 -> {
        adrImp();
        i = false;
      }
      case 0x59 -> {
        high = adrAby(false);
        eor(lowAdr, high);
      }
      case 0x5a -> {
        idle();
        if (xf) {
          checkInt();
          pushByte(y & 0xff);
        } else {
          pushWord(y, true);
        }
      }
      case 0x5b -> {
        adrImp();
        dp = a;
        setZN(dp, false);
      }
      case 0x5c -> {
        int value = readOpcodeWord(false);
        checkInt();
        k = readOpcode();
        pc = value;
      }
      case 0x5d -> {
        high = adrAbx(false);
        eor(lowAdr, high);
      }
      case 0x5e -> {
        high = adrAbx(true);
        lsr(lowAdr, high);
      }
      case 0x5f -> {
        high = adrAlx();
        eor(lowAdr, high);
      }
      case 0x60 -> {
        idle();
        idle();
        pc = (pullWord(false) + 1) & 0xffff;
        checkInt();
        idle();
      }
      case 0x61 -> {
        high = adrIdx();
        adc(lowAdr, high);
      }
      case 0x62 -> {
        int value = readOpcodeWord(false);
        idle();
        pushWord((pc + (short) value) & 0xffff, true);
      }
      case 0x63 -> {
        high = adrSr();
        adc(lowAdr, high);
      }
      case 0x64 -> {
        high = adrDp();
        stz(lowAdr, high);
      }
      case 0x65 -> {
        high = adrDp();
        adc(lowAdr, high);
      }
      case 0x66 -> {
        high = adrDp();
        ror(lowAdr, high);
      }
      case 0x67 -> {
        high = adrIdl();
        adc(lowAdr, high);
      }
      case 0x68 -> {
        idle();
        idle();
        if (mf) {
          checkInt();
          a = (a & 0xff00) | pullByte();
        } else {
          a = pullWord(true);
        }
        setZN(a, mf);
      }
      case 0x69 -> {
        high = adrImm(false);
        adc(lowAdr, high);
      }
      case 0x6a -> {
        adrImp();
        boolean carry = (a & 1) != 0;
        if (mf) {
          a = (a & 0xff00) | ((a >>> 1) & 0x7f) | ((c ? 1 : 0) << 7);
        } else {
          a = ((a >>> 1) | ((c ? 1 : 0) << 15)) & 0xffff;
        }
        c = carry;
        setZN(a, mf);
      }
      case 0x6b -> {
        idle();
        idle();
        pc = (pullWord(false) + 1) & 0xffff;
        checkInt();
        k = pullByte();
      }
      case 0x6c -> {
        int adr = readOpcodeWord(false);
        pc = readWord(adr, (adr + 1) & 0xffff, true);
      }
      case 0x6d -> {
        high = adrAbs();
        adc(lowAdr, high);
      }
      case 0x6e -> {
        high = adrAbs();
        ror(lowAdr, high);
      }
      case 0x6f -> {
        high = adrAbl();
        adc(lowAdr, high);
      }
      case 0x70 -> doBranch(v);
      case 0x71 -> {
        high = adrIdy(false);
        adc(lowAdr, high);
      }
      case 0x72 -> {
        high = adrIdp();
        adc(lowAdr, high);
      }
      case 0x73 -> {
        high = adrIsy();
        adc(lowAdr, high);
      }
      case 0x74 -> {
        high = adrDpx();
        stz(lowAdr, high);
      }
      case 0x75 -> {
        high = adrDpx();
        adc(lowAdr, high);
      }
      case 0x76 -> {
        high = adrDpx();
        ror(lowAdr, high);
      }
      case 0x77 -> {
        high = adrIly();
        adc(lowAdr, high);
      }
      case 0x78 -> {
        adrImp();
        i = true;
      }
      case 0x79 -> {
        high = adrAby(false);
        adc(lowAdr, high);
      }
      case 0x7a -> {
        idle();
        idle();
        if (xf) {
          checkInt();
          y = pullByte();
        } else {
          y = pullWord(true);
        }
        setZN(y, xf);
      }
      case 0x7b -> {
        adrImp();
        a = dp;
        setZN(a, false);
      }
      case 0x7c -> {
        int adr = readOpcodeWord(false);
        idle();
        pc =
            readWord(
                (k << 16) | ((adr + x) & 0xffff),
                (k << 16) | ((adr + x + 1) & 0xffff),
                true);
      }
      case 0x7d -> {
        high = adrAbx(false);
        adc(lowAdr, high);
      }
      case 0x7e -> {
        high = adrAbx(true);
        ror(lowAdr, high);
      }
      case 0x7f -> {
        high = adrAlx();
        adc(lowAdr, high);
      }
      case 0x80 -> doBranch(true);
      case 0x81 -> {
        high = adrIdx();
        sta(lowAdr, high);
      }
      case 0x82 -> {
        int offset = (short) readOpcodeWord(false);
        checkInt();
        idle();
        pc = (pc + offset) & 0xffff;
      }
      case 0x83 -> {
        high = adrSr();
        sta(lowAdr, high);
      }
      case 0x84 -> {
        high = adrDp();
        sty(lowAdr, high);
      }
      case 0x85 -> {
        high = adrDp();
        sta(lowAdr, high);
      }
      case 0x86 -> {
        high = adrDp();
        stx(lowAdr, high);
      }
      case 0x87 -> {
        high = adrIdl();
        sta(lowAdr, high);
      }
      case 0x88 -> {
        adrImp();
        if (xf) {
          y = (y - 1) & 0xff;
        } else {
          y = (y - 1) & 0xffff;
        }
        setZN(y, xf);
      }
      case 0x89 -> {
        if (mf) {
          checkInt();
          int result = (a & 0xff) & readOpcode();
          z = result == 0;
        } else {
          int result = a & readOpcodeWord(true);
          z = result == 0;
        }
      }
      case 0x8a -> {
        adrImp();
        if (mf) {
          a = (a & 0xff00) | (x & 0xff);
        } else {
          a = x;
        }
        setZN(a, mf);
      }
      case 0x8b -> {
        idle();
        checkInt();
        pushByte(db);
      }
      case 0x8c -> {
        high = adrAbs();
        sty(lowAdr, high);
      }
      case 0x8d -> {
        high = adrAbs();
        sta(lowAdr, high);
      }
      case 0x8e -> {
        high = adrAbs();
        stx(lowAdr, high);
      }
      case 0x8f -> {
        high = adrAbl();
        sta(lowAdr, high);
      }
      case 0x90 -> doBranch(!c);
      case 0x91 -> {
        high = adrIdy(true);
        sta(lowAdr, high);
      }
      case 0x92 -> {
        high = adrIdp();
        sta(lowAdr, high);
      }
      case 0x93 -> {
        high = adrIsy();
        sta(lowAdr, high);
      }
      case 0x94 -> {
        high = adrDpx();
        sty(lowAdr, high);
      }
      case 0x95 -> {
        high = adrDpx();
        sta(lowAdr, high);
      }
      case 0x96 -> {
        high = adrDpy();
        stx(lowAdr, high);
      }
      case 0x97 -> {
        high = adrIly();
        sta(lowAdr, high);
      }
      case 0x98 -> {
        adrImp();
        if (mf) {
          a = (a & 0xff00) | (y & 0xff);
        } else {
          a = y;
        }
        setZN(a, mf);
      }
      case 0x99 -> {
        high = adrAby(true);
        sta(lowAdr, high);
      }
      case 0x9a -> {
        adrImp();
        sp = e ? ((x & 0xff) | 0x100) : x;
      }
      case 0x9b -> {
        adrImp();
        if (xf) {
          y = x & 0xff;
        } else {
          y = x;
        }
        setZN(y, xf);
      }
      case 0x9c -> {
        high = adrAbs();
        stz(lowAdr, high);
      }
      case 0x9d -> {
        high = adrAbx(true);
        sta(lowAdr, high);
      }
      case 0x9e -> {
        high = adrAbx(true);
        stz(lowAdr, high);
      }
      case 0x9f -> {
        high = adrAlx();
        sta(lowAdr, high);
      }
      case 0xa0 -> {
        high = adrImm(true);
        ldy(lowAdr, high);
      }
      case 0xa1 -> {
        high = adrIdx();
        lda(lowAdr, high);
      }
      case 0xa2 -> {
        high = adrImm(true);
        ldx(lowAdr, high);
      }
      case 0xa3 -> {
        high = adrSr();
        lda(lowAdr, high);
      }
      case 0xa4 -> {
        high = adrDp();
        ldy(lowAdr, high);
      }
      case 0xa5 -> {
        high = adrDp();
        lda(lowAdr, high);
      }
      case 0xa6 -> {
        high = adrDp();
        ldx(lowAdr, high);
      }
      case 0xa7 -> {
        high = adrIdl();
        lda(lowAdr, high);
      }
      case 0xa8 -> {
        adrImp();
        if (xf) {
          y = a & 0xff;
        } else {
          y = a;
        }
        setZN(y, xf);
      }
      case 0xa9 -> {
        high = adrImm(false);
        lda(lowAdr, high);
      }
      case 0xaa -> {
        adrImp();
        if (xf) {
          x = a & 0xff;
        } else {
          x = a;
        }
        setZN(x, xf);
      }
      case 0xab -> {
        idle();
        idle();
        checkInt();
        db = pullByte();
        setZN(db, true);
      }
      case 0xac -> {
        high = adrAbs();
        ldy(lowAdr, high);
      }
      case 0xad -> {
        high = adrAbs();
        lda(lowAdr, high);
      }
      case 0xae -> {
        high = adrAbs();
        ldx(lowAdr, high);
      }
      case 0xaf -> {
        high = adrAbl();
        lda(lowAdr, high);
      }
      case 0xb0 -> doBranch(c);
      case 0xb1 -> {
        high = adrIdy(false);
        lda(lowAdr, high);
      }
      case 0xb2 -> {
        high = adrIdp();
        lda(lowAdr, high);
      }
      case 0xb3 -> {
        high = adrIsy();
        lda(lowAdr, high);
      }
      case 0xb4 -> {
        high = adrDpx();
        ldy(lowAdr, high);
      }
      case 0xb5 -> {
        high = adrDpx();
        lda(lowAdr, high);
      }
      case 0xb6 -> {
        high = adrDpy();
        ldx(lowAdr, high);
      }
      case 0xb7 -> {
        high = adrIly();
        lda(lowAdr, high);
      }
      case 0xb8 -> {
        adrImp();
        v = false;
      }
      case 0xb9 -> {
        high = adrAby(false);
        lda(lowAdr, high);
      }
      case 0xba -> {
        adrImp();
        if (xf) {
          x = sp & 0xff;
        } else {
          x = sp;
        }
        setZN(x, xf);
      }
      case 0xbb -> {
        adrImp();
        if (xf) {
          x = y & 0xff;
        } else {
          x = y;
        }
        setZN(x, xf);
      }
      case 0xbc -> {
        high = adrAbx(false);
        ldy(lowAdr, high);
      }
      case 0xbd -> {
        high = adrAbx(false);
        lda(lowAdr, high);
      }
      case 0xbe -> {
        high = adrAby(false);
        ldx(lowAdr, high);
      }
      case 0xbf -> {
        high = adrAlx();
        lda(lowAdr, high);
      }
      case 0xc0 -> {
        high = adrImm(true);
        cpy(lowAdr, high);
      }
      case 0xc1 -> {
        high = adrIdx();
        cmp(lowAdr, high);
      }
      case 0xc2 -> {
        int val = readOpcode();
        checkInt();
        setFlags(getFlags() & ~val);
        idle();
      }
      case 0xc3 -> {
        high = adrSr();
        cmp(lowAdr, high);
      }
      case 0xc4 -> {
        high = adrDp();
        cpy(lowAdr, high);
      }
      case 0xc5 -> {
        high = adrDp();
        cmp(lowAdr, high);
      }
      case 0xc6 -> {
        high = adrDp();
        dec(lowAdr, high);
      }
      case 0xc7 -> {
        high = adrIdl();
        cmp(lowAdr, high);
      }
      case 0xc8 -> {
        adrImp();
        if (xf) {
          y = (y + 1) & 0xff;
        } else {
          y = (y + 1) & 0xffff;
        }
        setZN(y, xf);
      }
      case 0xc9 -> {
        high = adrImm(false);
        cmp(lowAdr, high);
      }
      case 0xca -> {
        adrImp();
        if (xf) {
          x = (x - 1) & 0xff;
        } else {
          x = (x - 1) & 0xffff;
        }
        setZN(x, xf);
      }
      case 0xcb -> {
        waiting = true;
        idle();
        idle();
      }
      case 0xcc -> {
        high = adrAbs();
        cpy(lowAdr, high);
      }
      case 0xcd -> {
        high = adrAbs();
        cmp(lowAdr, high);
      }
      case 0xce -> {
        high = adrAbs();
        dec(lowAdr, high);
      }
      case 0xcf -> {
        high = adrAbl();
        cmp(lowAdr, high);
      }
      case 0xd0 -> doBranch(!z);
      case 0xd1 -> {
        high = adrIdy(false);
        cmp(lowAdr, high);
      }
      case 0xd2 -> {
        high = adrIdp();
        cmp(lowAdr, high);
      }
      case 0xd3 -> {
        high = adrIsy();
        cmp(lowAdr, high);
      }
      case 0xd4 -> {
        high = adrDp();
        pushWord(readWord(lowAdr, high, false), true);
      }
      case 0xd5 -> {
        high = adrDpx();
        cmp(lowAdr, high);
      }
      case 0xd6 -> {
        high = adrDpx();
        dec(lowAdr, high);
      }
      case 0xd7 -> {
        high = adrIly();
        cmp(lowAdr, high);
      }
      case 0xd8 -> {
        adrImp();
        d = false;
      }
      case 0xd9 -> {
        high = adrAby(false);
        cmp(lowAdr, high);
      }
      case 0xda -> {
        idle();
        if (xf) {
          checkInt();
          pushByte(x & 0xff);
        } else {
          pushWord(x, true);
        }
      }
      case 0xdb -> {
        stopped = true;
        idle();
        idle();
      }
      case 0xdc -> {
        int adr = readOpcodeWord(false);
        pc = readWord(adr, (adr + 1) & 0xffff, false);
        checkInt();
        k = read((adr + 2) & 0xffff);
      }
      case 0xdd -> {
        high = adrAbx(false);
        cmp(lowAdr, high);
      }
      case 0xde -> {
        high = adrAbx(true);
        dec(lowAdr, high);
      }
      case 0xdf -> {
        high = adrAlx();
        cmp(lowAdr, high);
      }
      case 0xe0 -> {
        high = adrImm(true);
        cpx(lowAdr, high);
      }
      case 0xe1 -> {
        high = adrIdx();
        sbc(lowAdr, high);
      }
      case 0xe2 -> {
        int val = readOpcode();
        checkInt();
        setFlags(getFlags() | val);
        idle();
      }
      case 0xe3 -> {
        high = adrSr();
        sbc(lowAdr, high);
      }
      case 0xe4 -> {
        high = adrDp();
        cpx(lowAdr, high);
      }
      case 0xe5 -> {
        high = adrDp();
        sbc(lowAdr, high);
      }
      case 0xe6 -> {
        high = adrDp();
        inc(lowAdr, high);
      }
      case 0xe7 -> {
        high = adrIdl();
        sbc(lowAdr, high);
      }
      case 0xe8 -> {
        adrImp();
        if (xf) {
          x = (x + 1) & 0xff;
        } else {
          x = (x + 1) & 0xffff;
        }
        setZN(x, xf);
      }
      case 0xe9 -> {
        high = adrImm(false);
        sbc(lowAdr, high);
      }
      case 0xea -> adrImp();
      case 0xeb -> {
        int low = a & 0xff;
        int hi = (a >>> 8) & 0xff;
        a = (low << 8) | hi;
        setZN(hi, true);
        idle();
        checkInt();
        idle();
      }
      case 0xec -> {
        high = adrAbs();
        cpx(lowAdr, high);
      }
      case 0xed -> {
        high = adrAbs();
        sbc(lowAdr, high);
      }
      case 0xee -> {
        high = adrAbs();
        inc(lowAdr, high);
      }
      case 0xef -> {
        high = adrAbl();
        sbc(lowAdr, high);
      }
      case 0xf0 -> doBranch(z);
      case 0xf1 -> {
        high = adrIdy(false);
        sbc(lowAdr, high);
      }
      case 0xf2 -> {
        high = adrIdp();
        sbc(lowAdr, high);
      }
      case 0xf3 -> {
        high = adrIsy();
        sbc(lowAdr, high);
      }
      case 0xf4 -> pushWord(readOpcodeWord(false), true);
      case 0xf5 -> {
        high = adrDpx();
        sbc(lowAdr, high);
      }
      case 0xf6 -> {
        high = adrDpx();
        inc(lowAdr, high);
      }
      case 0xf7 -> {
        high = adrIly();
        sbc(lowAdr, high);
      }
      case 0xf8 -> {
        adrImp();
        d = true;
      }
      case 0xf9 -> {
        high = adrAby(false);
        sbc(lowAdr, high);
      }
      case 0xfa -> {
        idle();
        idle();
        if (xf) {
          checkInt();
          x = pullByte();
        } else {
          x = pullWord(true);
        }
        setZN(x, xf);
      }
      case 0xfb -> {
        adrImp();
        boolean temp = c;
        c = e;
        e = temp;
        setFlags(getFlags());
      }
      case 0xfc -> {
        int adrl = readOpcode();
        pushWord(pc, false);
        int adr = adrl | (readOpcode() << 8);
        idle();
        int value =
            readWord(
                (k << 16) | ((adr + x) & 0xffff),
                (k << 16) | ((adr + x + 1) & 0xffff),
                true);
        pc = value;
      }
      case 0xfd -> {
        high = adrAbx(false);
        sbc(lowAdr, high);
      }
      case 0xfe -> {
        high = adrAbx(true);
        inc(lowAdr, high);
      }
      case 0xff -> {
        high = adrAlx();
        sbc(lowAdr, high);
      }
      default -> {}
    }
  }
}
