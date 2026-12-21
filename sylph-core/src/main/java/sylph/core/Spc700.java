package sylph.core;

/**
 * Sony SPC700 8-bit audio CPU.
 * Ported from LakeSnes spc.c (MIT License).
 */
public final class Spc700 {
  private final Apu apu;
  public int a;
  public int x;
  public int y;
  public int sp;
  public int pc;
  public boolean c;
  public boolean z;
  public boolean v;
  public boolean n;
  public boolean i;
  public boolean h;
  public boolean p;
  public boolean b;
  public boolean stopped;
  public boolean resetWanted;

  private int srcValScratch;
  private int adrScratch;

  public Spc700(Apu apu) {
    this.apu = apu;
  }

  public void reset(boolean hard) {
    if (hard) {
      a = 0;
      x = 0;
      y = 0;
      sp = 0;
      pc = 0;
      c = false;
      z = false;
      v = false;
      n = false;
      i = false;
      h = false;
      p = false;
      b = false;
    }
    stopped = false;
    resetWanted = true;
  }

  public void runOpcode() {
    if (resetWanted) {
      resetWanted = false;
      read(pc);
      read(pc);
      read(0x100 | sp);
      sp = (sp - 1) & 0xff;
      read(0x100 | sp);
      sp = (sp - 1) & 0xff;
      read(0x100 | sp);
      sp = (sp - 1) & 0xff;
      idle();
      i = false;
      pc = readWord(0xfffe, 0xffff);
      return;
    }
    if (stopped) {
      idleWait();
      return;
    }
    int opcode = readOpcode();
    doOpcode(opcode);
  }

  private int read(int adr) {
    return apu.spcRead(adr & 0xffff);
  }

  private void write(int adr, int val) {
    apu.spcWrite(adr & 0xffff, val & 0xff);
  }

  private void idle() {
    apu.spcIdle(false);
  }

  private void idleWait() {
    apu.spcIdle(true);
  }

  private int readOpcode() {
    int val = read(pc);
    pc = (pc + 1) & 0xffff;
    return val;
  }

  private int readOpcodeWord() {
    int low = readOpcode();
    return low | (readOpcode() << 8);
  }

  public int getFlags() {
    int val = (n ? 1 : 0) << 7;
    val |= (v ? 1 : 0) << 6;
    val |= (p ? 1 : 0) << 5;
    val |= (b ? 1 : 0) << 4;
    val |= (h ? 1 : 0) << 3;
    val |= (i ? 1 : 0) << 2;
    val |= (z ? 1 : 0) << 1;
    val |= (c ? 1 : 0);
    return val;
  }

  public void setFlags(int val) {
    n = (val & 0x80) != 0;
    v = (val & 0x40) != 0;
    p = (val & 0x20) != 0;
    b = (val & 0x10) != 0;
    h = (val & 8) != 0;
    i = (val & 4) != 0;
    z = (val & 2) != 0;
    c = (val & 1) != 0;
  }

  private void setZN(int value) {
    value &= 0xff;
    z = value == 0;
    n = (value & 0x80) != 0;
  }

  private void doBranch(int value, boolean check) {
    if (check) {
      idle();
      idle();
      pc = (pc + (byte) value) & 0xffff;
    }
  }

  private int pullByte() {
    sp = (sp + 1) & 0xff;
    return read(0x100 | sp);
  }

  private void pushByte(int value) {
    write(0x100 | sp, value & 0xff);
    sp = (sp - 1) & 0xff;
  }

  private int pullWord() {
    int value = pullByte();
    return value | (pullByte() << 8);
  }

  private void pushWord(int value) {
    pushByte((value >>> 8) & 0xff);
    pushByte(value & 0xff);
  }

  private int readWord(int adrl, int adrh) {
    int value = read(adrl);
    return value | (read(adrh) << 8);
  }

  private int adrDp() {
    return readOpcode() | ((p ? 1 : 0) << 8);
  }

  private int adrAbs() {
    return readOpcodeWord();
  }

  private int adrInd() {
    read(pc);
    return x | ((p ? 1 : 0) << 8);
  }

  private int adrIdx() {
    int pointer = readOpcode();
    idle();
    int pHi = (p ? 1 : 0) << 8;
    return readWord(((pointer + x) & 0xff) | pHi, ((pointer + x + 1) & 0xff) | pHi);
  }

  private int adrImm() {
    int adr = pc;
    pc = (pc + 1) & 0xffff;
    return adr;
  }

  private int adrDpx() {
    int res = ((readOpcode() + x) & 0xff) | ((p ? 1 : 0) << 8);
    idle();
    return res;
  }

  private int adrDpy() {
    int res = ((readOpcode() + y) & 0xff) | ((p ? 1 : 0) << 8);
    idle();
    return res;
  }

  private int adrAbx() {
    int res = (readOpcodeWord() + x) & 0xffff;
    idle();
    return res;
  }

  private int adrAby() {
    int res = (readOpcodeWord() + y) & 0xffff;
    idle();
    return res;
  }

  private int adrIdy() {
    int pointer = readOpcode();
    int pHi = (p ? 1 : 0) << 8;
    int adr = readWord(pointer | pHi, ((pointer + 1) & 0xff) | pHi);
    idle();
    return (adr + y) & 0xffff;
  }

  private int adrDpDp() {
    int pHi = (p ? 1 : 0) << 8;
    srcValScratch = read(readOpcode() | pHi);
    return readOpcode() | pHi;
  }

  private int adrDpImm() {
    srcValScratch = readOpcode();
    return readOpcode() | ((p ? 1 : 0) << 8);
  }

  private int adrIndInd() {
    read(pc);
    int pHi = (p ? 1 : 0) << 8;
    srcValScratch = read(y | pHi);
    return x | pHi;
  }

  private int adrAbsBit() {
    int adrBit = readOpcodeWord();
    adrScratch = adrBit & 0x1fff;
    return adrBit >>> 13;
  }

  private int adrDpWord() {
    int adr = readOpcode();
    int pHi = (p ? 1 : 0) << 8;
    adrScratch = adr | pHi;
    return ((adr + 1) & 0xff) | pHi;
  }

  private int adrIndP() {
    read(pc);
    int res = x | ((p ? 1 : 0) << 8);
    x = (x + 1) & 0xff;
    return res;
  }

  private void and(int adr) {
    a &= read(adr);
    setZN(a);
  }

  private void andm(int dst, int value) {
    int result = read(dst) & value;
    write(dst, result);
    setZN(result);
  }

  private void or(int adr) {
    a |= read(adr);
    setZN(a);
  }

  private void orm(int dst, int value) {
    int result = read(dst) | value;
    write(dst, result);
    setZN(result);
  }

  private void eor(int adr) {
    a ^= read(adr);
    setZN(a);
  }

  private void eorm(int dst, int value) {
    int result = read(dst) ^ value;
    write(dst, result);
    setZN(result);
  }

  private void adc(int adr) {
    int value = read(adr);
    int result = a + value + (c ? 1 : 0);
    v = (a & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
    h = ((a & 0xf) + (value & 0xf) + (c ? 1 : 0)) > 0xf;
    c = result > 0xff;
    a = result & 0xff;
    setZN(a);
  }

  private void adcm(int dst, int value) {
    int applyOn = read(dst);
    int result = applyOn + value + (c ? 1 : 0);
    v = (applyOn & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
    h = ((applyOn & 0xf) + (value & 0xf) + (c ? 1 : 0)) > 0xf;
    c = result > 0xff;
    write(dst, result);
    setZN(result);
  }

  private void sbc(int adr) {
    int value = read(adr) ^ 0xff;
    int result = a + value + (c ? 1 : 0);
    v = (a & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
    h = ((a & 0xf) + (value & 0xf) + (c ? 1 : 0)) > 0xf;
    c = result > 0xff;
    a = result & 0xff;
    setZN(a);
  }

  private void sbcm(int dst, int value) {
    value ^= 0xff;
    int applyOn = read(dst);
    int result = applyOn + value + (c ? 1 : 0);
    v = (applyOn & 0x80) == (value & 0x80) && (value & 0x80) != (result & 0x80);
    h = ((applyOn & 0xf) + (value & 0xf) + (c ? 1 : 0)) > 0xf;
    c = result > 0xff;
    write(dst, result);
    setZN(result);
  }

  private void cmp(int adr) {
    int value = read(adr) ^ 0xff;
    int result = a + value + 1;
    c = result > 0xff;
    setZN(result);
  }

  private void cmpx(int adr) {
    int value = read(adr) ^ 0xff;
    int result = x + value + 1;
    c = result > 0xff;
    setZN(result);
  }

  private void cmpy(int adr) {
    int value = read(adr) ^ 0xff;
    int result = y + value + 1;
    c = result > 0xff;
    setZN(result);
  }

  private void cmpm(int dst, int value) {
    value ^= 0xff;
    int result = read(dst) + value + 1;
    c = result > 0xff;
    idle();
    setZN(result);
  }

  private void mov(int adr) {
    a = read(adr);
    setZN(a);
  }

  private void movx(int adr) {
    x = read(adr);
    setZN(x);
  }

  private void movy(int adr) {
    y = read(adr);
    setZN(y);
  }

  private void movs(int adr) {
    read(adr);
    write(adr, a);
  }

  private void movsx(int adr) {
    read(adr);
    write(adr, x);
  }

  private void movsy(int adr) {
    read(adr);
    write(adr, y);
  }

  private void asl(int adr) {
    int val = read(adr);
    c = (val & 0x80) != 0;
    val = (val << 1) & 0xff;
    write(adr, val);
    setZN(val);
  }

  private void lsr(int adr) {
    int val = read(adr);
    c = (val & 1) != 0;
    val >>>= 1;
    write(adr, val);
    setZN(val);
  }

  private void rol(int adr) {
    int val = read(adr);
    boolean newC = (val & 0x80) != 0;
    val = ((val << 1) | (c ? 1 : 0)) & 0xff;
    c = newC;
    write(adr, val);
    setZN(val);
  }

  private void ror(int adr) {
    int val = read(adr);
    boolean newC = (val & 1) != 0;
    val = ((val >>> 1) | ((c ? 1 : 0) << 7)) & 0xff;
    c = newC;
    write(adr, val);
    setZN(val);
  }

  private void inc(int adr) {
    int val = (read(adr) + 1) & 0xff;
    write(adr, val);
    setZN(val);
  }

  private void dec(int adr) {
    int val = (read(adr) - 1) & 0xff;
    write(adr, val);
    setZN(val);
  }

  private void doOpcode(int opcode) {
    switch (opcode) {
      case 0x00 -> read(pc);
      case 0x01,
          0x11,
          0x21,
          0x31,
          0x41,
          0x51,
          0x61,
          0x71,
          0x81,
          0x91,
          0xa1,
          0xb1,
          0xc1,
          0xd1,
          0xe1,
          0xf1 -> {
        read(pc);
        idle();
        pushWord(pc);
        idle();
        int adr = 0xffde - (2 * (opcode >>> 4));
        pc = readWord(adr, adr + 1);
      }
      case 0x02, 0x22, 0x42, 0x62, 0x82, 0xa2, 0xc2, 0xe2 -> {
        int adr = adrDp();
        write(adr, read(adr) | (1 << (opcode >>> 5)));
      }
      case 0x12, 0x32, 0x52, 0x72, 0x92, 0xb2, 0xd2, 0xf2 -> {
        int adr = adrDp();
        write(adr, read(adr) & ~(1 << (opcode >>> 5)));
      }
      case 0x03, 0x23, 0x43, 0x63, 0x83, 0xa3, 0xc3, 0xe3 -> {
        int val = read(adrDp());
        idle();
        doBranch(readOpcode(), (val & (1 << (opcode >>> 5))) != 0);
      }
      case 0x13, 0x33, 0x53, 0x73, 0x93, 0xb3, 0xd3, 0xf3 -> {
        int val = read(adrDp());
        idle();
        doBranch(readOpcode(), (val & (1 << (opcode >>> 5))) == 0);
      }
      case 0x04 -> or(adrDp());
      case 0x05 -> or(adrAbs());
      case 0x06 -> or(adrInd());
      case 0x07 -> or(adrIdx());
      case 0x08 -> or(adrImm());
      case 0x09 -> {
        int dst = adrDpDp();
        orm(dst, srcValScratch);
      }
      case 0x0a -> {
        int bit = adrAbsBit();
        c = c || (((read(adrScratch) >>> bit) & 1) != 0);
        idle();
      }
      case 0x0b -> asl(adrDp());
      case 0x0c -> asl(adrAbs());
      case 0x0d -> {
        read(pc);
        pushByte(getFlags());
        idle();
      }
      case 0x0e -> {
        int adr = adrAbs();
        int val = read(adr);
        read(adr);
        int result = (a + (val ^ 0xff) + 1) & 0xff;
        setZN(result);
        write(adr, val | a);
      }
      case 0x0f -> {
        read(pc);
        pushWord(pc);
        pushByte(getFlags());
        idle();
        i = false;
        b = true;
        pc = readWord(0xffde, 0xffdf);
      }
      case 0x10 -> doBranch(readOpcode(), !n);
      case 0x14 -> or(adrDpx());
      case 0x15 -> or(adrAbx());
      case 0x16 -> or(adrAby());
      case 0x17 -> or(adrIdy());
      case 0x18 -> {
        int dst = adrDpImm();
        orm(dst, srcValScratch);
      }
      case 0x19 -> {
        int dst = adrIndInd();
        orm(dst, srcValScratch);
      }
      case 0x1a -> {
        int high = adrDpWord();
        int low = adrScratch;
        int value = (read(low) - 1) & 0xffff;
        write(low, value & 0xff);
        value = (value + (read(high) << 8)) & 0xffff;
        write(high, (value >>> 8) & 0xff);
        z = value == 0;
        n = (value & 0x8000) != 0;
      }
      case 0x1b -> asl(adrDpx());
      case 0x1c -> {
        read(pc);
        c = (a & 0x80) != 0;
        a = (a << 1) & 0xff;
        setZN(a);
      }
      case 0x1d -> {
        read(pc);
        x = (x - 1) & 0xff;
        setZN(x);
      }
      case 0x1e -> cmpx(adrAbs());
      case 0x1f -> {
        int pointer = readOpcodeWord();
        idle();
        pc = readWord((pointer + x) & 0xffff, (pointer + x + 1) & 0xffff);
      }
      case 0x20 -> {
        read(pc);
        p = false;
      }
      case 0x24 -> and(adrDp());
      case 0x25 -> and(adrAbs());
      case 0x26 -> and(adrInd());
      case 0x27 -> and(adrIdx());
      case 0x28 -> and(adrImm());
      case 0x29 -> {
        int dst = adrDpDp();
        andm(dst, srcValScratch);
      }
      case 0x2a -> {
        int bit = adrAbsBit();
        c = c || (((~(read(adrScratch) >>> bit)) & 1) != 0);
        idle();
      }
      case 0x2b -> rol(adrDp());
      case 0x2c -> rol(adrAbs());
      case 0x2d -> {
        read(pc);
        pushByte(a);
        idle();
      }
      case 0x2e -> {
        int val = read(adrDp()) ^ 0xff;
        idle();
        int result = (a + val + 1) & 0xff;
        doBranch(readOpcode(), result != 0);
      }
      case 0x2f -> doBranch(readOpcode(), true);
      case 0x30 -> doBranch(readOpcode(), n);
      case 0x34 -> and(adrDpx());
      case 0x35 -> and(adrAbx());
      case 0x36 -> and(adrAby());
      case 0x37 -> and(adrIdy());
      case 0x38 -> {
        int dst = adrDpImm();
        andm(dst, srcValScratch);
      }
      case 0x39 -> {
        int dst = adrIndInd();
        andm(dst, srcValScratch);
      }
      case 0x3a -> {
        int high = adrDpWord();
        int low = adrScratch;
        int value = (read(low) + 1) & 0xffff;
        write(low, value & 0xff);
        value = (value + (read(high) << 8)) & 0xffff;
        write(high, (value >>> 8) & 0xff);
        z = value == 0;
        n = (value & 0x8000) != 0;
      }
      case 0x3b -> rol(adrDpx());
      case 0x3c -> {
        read(pc);
        boolean newC = (a & 0x80) != 0;
        a = ((a << 1) | (c ? 1 : 0)) & 0xff;
        c = newC;
        setZN(a);
      }
      case 0x3d -> {
        read(pc);
        x = (x + 1) & 0xff;
        setZN(x);
      }
      case 0x3e -> cmpx(adrDp());
      case 0x3f -> {
        int dst = readOpcodeWord();
        idle();
        pushWord(pc);
        idle();
        idle();
        pc = dst;
      }
      case 0x40 -> {
        read(pc);
        p = true;
      }
      case 0x44 -> eor(adrDp());
      case 0x45 -> eor(adrAbs());
      case 0x46 -> eor(adrInd());
      case 0x47 -> eor(adrIdx());
      case 0x48 -> eor(adrImm());
      case 0x49 -> {
        int dst = adrDpDp();
        eorm(dst, srcValScratch);
      }
      case 0x4a -> {
        int bit = adrAbsBit();
        c = c && (((read(adrScratch) >>> bit) & 1) != 0);
      }
      case 0x4b -> lsr(adrDp());
      case 0x4c -> lsr(adrAbs());
      case 0x4d -> {
        read(pc);
        pushByte(x);
        idle();
      }
      case 0x4e -> {
        int adr = adrAbs();
        int val = read(adr);
        read(adr);
        int result = (a + (val ^ 0xff) + 1) & 0xff;
        setZN(result);
        write(adr, val & ~a);
      }
      case 0x4f -> {
        int dst = readOpcode();
        idle();
        pushWord(pc);
        idle();
        pc = 0xff00 | dst;
      }
      case 0x50 -> doBranch(readOpcode(), !v);
      case 0x54 -> eor(adrDpx());
      case 0x55 -> eor(adrAbx());
      case 0x56 -> eor(adrAby());
      case 0x57 -> eor(adrIdy());
      case 0x58 -> {
        int dst = adrDpImm();
        eorm(dst, srcValScratch);
      }
      case 0x59 -> {
        int dst = adrIndInd();
        eorm(dst, srcValScratch);
      }
      case 0x5a -> {
        int high = adrDpWord();
        int low = adrScratch;
        int value = readWord(low, high) ^ 0xffff;
        int ya = a | (y << 8);
        int result = ya + value + 1;
        c = result > 0xffff;
        z = (result & 0xffff) == 0;
        n = (result & 0x8000) != 0;
      }
      case 0x5b -> lsr(adrDpx());
      case 0x5c -> {
        read(pc);
        c = (a & 1) != 0;
        a >>>= 1;
        setZN(a);
      }
      case 0x5d -> {
        read(pc);
        x = a;
        setZN(x);
      }
      case 0x5e -> cmpy(adrAbs());
      case 0x5f -> pc = readOpcodeWord();
      case 0x60 -> {
        read(pc);
        c = false;
      }
      case 0x64 -> cmp(adrDp());
      case 0x65 -> cmp(adrAbs());
      case 0x66 -> cmp(adrInd());
      case 0x67 -> cmp(adrIdx());
      case 0x68 -> cmp(adrImm());
      case 0x69 -> {
        int dst = adrDpDp();
        cmpm(dst, srcValScratch);
      }
      case 0x6a -> {
        int bit = adrAbsBit();
        c = c && (((~(read(adrScratch) >>> bit)) & 1) != 0);
      }
      case 0x6b -> ror(adrDp());
      case 0x6c -> ror(adrAbs());
      case 0x6d -> {
        read(pc);
        pushByte(y);
        idle();
      }
      case 0x6e -> {
        int adr = adrDp();
        int result = (read(adr) - 1) & 0xff;
        write(adr, result);
        doBranch(readOpcode(), result != 0);
      }
      case 0x6f -> {
        read(pc);
        idle();
        pc = pullWord();
      }
      case 0x70 -> doBranch(readOpcode(), v);
      case 0x74 -> cmp(adrDpx());
      case 0x75 -> cmp(adrAbx());
      case 0x76 -> cmp(adrAby());
      case 0x77 -> cmp(adrIdy());
      case 0x78 -> {
        int dst = adrDpImm();
        cmpm(dst, srcValScratch);
      }
      case 0x79 -> {
        int dst = adrIndInd();
        cmpm(dst, srcValScratch);
      }
      case 0x7a -> {
        int high = adrDpWord();
        int low = adrScratch;
        int vall = read(low);
        idle();
        int value = vall | (read(high) << 8);
        int ya = a | (y << 8);
        int result = ya + value;
        v = (ya & 0x8000) == (value & 0x8000) && (value & 0x8000) != (result & 0x8000);
        h = ((ya & 0xfff) + (value & 0xfff)) > 0xfff;
        c = result > 0xffff;
        z = (result & 0xffff) == 0;
        n = (result & 0x8000) != 0;
        a = result & 0xff;
        y = (result >>> 8) & 0xff;
      }
      case 0x7b -> ror(adrDpx());
      case 0x7c -> {
        read(pc);
        boolean newC = (a & 1) != 0;
        a = ((a >>> 1) | ((c ? 1 : 0) << 7)) & 0xff;
        c = newC;
        setZN(a);
      }
      case 0x7d -> {
        read(pc);
        a = x;
        setZN(a);
      }
      case 0x7e -> cmpy(adrDp());
      case 0x7f -> {
        read(pc);
        idle();
        setFlags(pullByte());
        pc = pullWord();
      }
      case 0x80 -> {
        read(pc);
        c = true;
      }
      case 0x84 -> adc(adrDp());
      case 0x85 -> adc(adrAbs());
      case 0x86 -> adc(adrInd());
      case 0x87 -> adc(adrIdx());
      case 0x88 -> adc(adrImm());
      case 0x89 -> {
        int dst = adrDpDp();
        adcm(dst, srcValScratch);
      }
      case 0x8a -> {
        int bit = adrAbsBit();
        c = c ^ (((read(adrScratch) >>> bit) & 1) != 0);
        idle();
      }
      case 0x8b -> dec(adrDp());
      case 0x8c -> dec(adrAbs());
      case 0x8d -> movy(adrImm());
      case 0x8e -> {
        read(pc);
        idle();
        setFlags(pullByte());
      }
      case 0x8f -> {
        int dst = adrDpImm();
        int val = srcValScratch;
        read(dst);
        write(dst, val);
      }
      case 0x90 -> doBranch(readOpcode(), !c);
      case 0x94 -> adc(adrDpx());
      case 0x95 -> adc(adrAbx());
      case 0x96 -> adc(adrAby());
      case 0x97 -> adc(adrIdy());
      case 0x98 -> {
        int dst = adrDpImm();
        adcm(dst, srcValScratch);
      }
      case 0x99 -> {
        int dst = adrIndInd();
        adcm(dst, srcValScratch);
      }
      case 0x9a -> {
        int high = adrDpWord();
        int low = adrScratch;
        int vall = read(low);
        idle();
        int value = (vall | (read(high) << 8)) ^ 0xffff;
        int ya = a | (y << 8);
        int result = ya + value + 1;
        v = (ya & 0x8000) == (value & 0x8000) && (value & 0x8000) != (result & 0x8000);
        h = ((ya & 0xfff) + (value & 0xfff) + 1) > 0xfff;
        c = result > 0xffff;
        z = (result & 0xffff) == 0;
        n = (result & 0x8000) != 0;
        a = result & 0xff;
        y = (result >>> 8) & 0xff;
      }
      case 0x9b -> dec(adrDpx());
      case 0x9c -> {
        read(pc);
        a = (a - 1) & 0xff;
        setZN(a);
      }
      case 0x9d -> {
        read(pc);
        x = sp;
        setZN(x);
      }
      case 0x9e -> {
        read(pc);
        for (int k = 0; k < 10; k++) {
          idle();
        }
        h = (x & 0xf) <= (y & 0xf);
        int yva = (y << 8) | a;
        int xShift = x << 9;
        for (int k = 0; k < 9; k++) {
          yva <<= 1;
          yva |= (yva & 0x20000) != 0 ? 1 : 0;
          yva &= 0x1ffff;
          if (yva >= xShift) {
            yva ^= 1;
          }
          if ((yva & 1) != 0) {
            yva -= xShift;
          }
          yva &= 0x1ffff;
        }
        y = (yva >>> 9) & 0xff;
        v = (yva & 0x100) != 0;
        a = yva & 0xff;
        setZN(a);
      }
      case 0x9f -> {
        read(pc);
        idle();
        idle();
        idle();
        a = ((a >>> 4) | (a << 4)) & 0xff;
        setZN(a);
      }
      case 0xa0 -> {
        read(pc);
        idle();
        i = true;
      }
      case 0xa4 -> sbc(adrDp());
      case 0xa5 -> sbc(adrAbs());
      case 0xa6 -> sbc(adrInd());
      case 0xa7 -> sbc(adrIdx());
      case 0xa8 -> sbc(adrImm());
      case 0xa9 -> {
        int dst = adrDpDp();
        sbcm(dst, srcValScratch);
      }
      case 0xaa -> {
        int bit = adrAbsBit();
        c = ((read(adrScratch) >>> bit) & 1) != 0;
      }
      case 0xab -> inc(adrDp());
      case 0xac -> inc(adrAbs());
      case 0xad -> cmpy(adrImm());
      case 0xae -> {
        read(pc);
        idle();
        a = pullByte();
      }
      case 0xaf -> {
        int adr = adrIndP();
        idle();
        write(adr, a);
      }
      case 0xb0 -> doBranch(readOpcode(), c);
      case 0xb4 -> sbc(adrDpx());
      case 0xb5 -> sbc(adrAbx());
      case 0xb6 -> sbc(adrAby());
      case 0xb7 -> sbc(adrIdy());
      case 0xb8 -> {
        int dst = adrDpImm();
        sbcm(dst, srcValScratch);
      }
      case 0xb9 -> {
        int dst = adrIndInd();
        sbcm(dst, srcValScratch);
      }
      case 0xba -> {
        int high = adrDpWord();
        int low = adrScratch;
        int vall = read(low);
        idle();
        int val = vall | (read(high) << 8);
        a = val & 0xff;
        y = (val >>> 8) & 0xff;
        z = val == 0;
        n = (val & 0x8000) != 0;
      }
      case 0xbb -> inc(adrDpx());
      case 0xbc -> {
        read(pc);
        a = (a + 1) & 0xff;
        setZN(a);
      }
      case 0xbd -> {
        read(pc);
        sp = x;
      }
      case 0xbe -> {
        read(pc);
        idle();
        if (a > 0x99 || !c) {
          a = (a - 0x60) & 0xff;
          c = false;
        }
        if ((a & 0xf) > 9 || !h) {
          a = (a - 6) & 0xff;
        }
        setZN(a);
      }
      case 0xbf -> {
        int adr = adrIndP();
        a = read(adr);
        idle();
        setZN(a);
      }
      case 0xc0 -> {
        read(pc);
        idle();
        i = false;
      }
      case 0xc4 -> movs(adrDp());
      case 0xc5 -> movs(adrAbs());
      case 0xc6 -> movs(adrInd());
      case 0xc7 -> movs(adrIdx());
      case 0xc8 -> cmpx(adrImm());
      case 0xc9 -> movsx(adrAbs());
      case 0xca -> {
        int bit = adrAbsBit();
        int result = (read(adrScratch) & ~(1 << bit)) | ((c ? 1 : 0) << bit);
        idle();
        write(adrScratch, result);
      }
      case 0xcb -> movsy(adrDp());
      case 0xcc -> movsy(adrAbs());
      case 0xcd -> movx(adrImm());
      case 0xce -> {
        read(pc);
        idle();
        x = pullByte();
      }
      case 0xcf -> {
        read(pc);
        for (int k = 0; k < 7; k++) {
          idle();
        }
        int result = a * y;
        a = result & 0xff;
        y = (result >>> 8) & 0xff;
        setZN(y);
      }
      case 0xd0 -> doBranch(readOpcode(), !z);
      case 0xd4 -> movs(adrDpx());
      case 0xd5 -> movs(adrAbx());
      case 0xd6 -> movs(adrAby());
      case 0xd7 -> movs(adrIdy());
      case 0xd8 -> movsx(adrDp());
      case 0xd9 -> movsx(adrDpy());
      case 0xda -> {
        int high = adrDpWord();
        int low = adrScratch;
        read(low);
        write(low, a);
        write(high, y);
      }
      case 0xdb -> movsy(adrDpx());
      case 0xdc -> {
        read(pc);
        y = (y - 1) & 0xff;
        setZN(y);
      }
      case 0xdd -> {
        read(pc);
        a = y;
        setZN(a);
      }
      case 0xde -> {
        int val = read(adrDpx()) ^ 0xff;
        idle();
        int result = (a + val + 1) & 0xff;
        doBranch(readOpcode(), result != 0);
      }
      case 0xdf -> {
        read(pc);
        idle();
        if (a > 0x99 || c) {
          a = (a + 0x60) & 0xff;
          c = true;
        }
        if ((a & 0xf) > 9 || h) {
          a = (a + 6) & 0xff;
        }
        setZN(a);
      }
      case 0xe0 -> {
        read(pc);
        v = false;
        h = false;
      }
      case 0xe4 -> mov(adrDp());
      case 0xe5 -> mov(adrAbs());
      case 0xe6 -> mov(adrInd());
      case 0xe7 -> mov(adrIdx());
      case 0xe8 -> mov(adrImm());
      case 0xe9 -> movx(adrAbs());
      case 0xea -> {
        int bit = adrAbsBit();
        int result = read(adrScratch) ^ (1 << bit);
        write(adrScratch, result);
      }
      case 0xeb -> movy(adrDp());
      case 0xec -> movy(adrAbs());
      case 0xed -> {
        read(pc);
        idle();
        c = !c;
      }
      case 0xee -> {
        read(pc);
        idle();
        y = pullByte();
      }
      case 0xef -> {
        read(pc);
        idle();
        stopped = true;
      }
      case 0xf0 -> doBranch(readOpcode(), z);
      case 0xf4 -> mov(adrDpx());
      case 0xf5 -> mov(adrAbx());
      case 0xf6 -> mov(adrAby());
      case 0xf7 -> mov(adrIdy());
      case 0xf8 -> movx(adrDp());
      case 0xf9 -> movx(adrDpy());
      case 0xfa -> {
        int dst = adrDpDp();
        write(dst, srcValScratch);
      }
      case 0xfb -> movy(adrDpx());
      case 0xfc -> {
        read(pc);
        y = (y + 1) & 0xff;
        setZN(y);
      }
      case 0xfd -> {
        read(pc);
        y = a;
        setZN(y);
      }
      case 0xfe -> {
        read(pc);
        idle();
        y = (y - 1) & 0xff;
        doBranch(readOpcode(), y != 0);
      }
      case 0xff -> {
        read(pc);
        idle();
        stopped = true;
      }
      default -> {}
    }
  }
}
