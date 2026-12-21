package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Worst-case-safe Gorsia planner: a faithful Java port of {@code scratch/gorsia_plan.py} (v10, 2026-11-16).
 *
 * <p>Model (ROM-verified, see the s7 README): Kamil always acts first; Gorsia's action each round comes from PRNG-2
 * ({@link GorsiaModel#p2Next}), so the next few actions are known. Each round the planner searches Kamil's command
 * sequences to depth {@code D} against the scripted actions, assuming Gorsia's hits roll their MAXIMUM and are never
 * evaded, while Kamil's attacks deal their expected value, and picks the first command of the best sequence that
 * keeps Kamil alive throughout (progress = runes/buffs applied, damage dealt, resources, HP). When no sequence is
 * safe the caller falls back to the command with the lowest death probability this round ("forced risk").
 *
 * <p>Pure model, no emulator access: the live driver builds {@link K} and {@link S} from RAM.
 */
public final class GorsiaPlanner {

  private GorsiaPlanner() {}

  // ---------------------------------------------------------------------------------------------
  // Gorsia actions
  // ---------------------------------------------------------------------------------------------
  public static final int PHYS = 0;
  public static final int FIRE2 = 1;
  public static final int BLZRD2 = 2;
  public static final int VACUUM1 = 3;
  public static final int FBALL = 4;
  public static final int ICE2 = 5;
  public static final int THNDR1 = 6;
  public static final int PETRIFY = 7;
  public static final int HEAL2 = 8;
  /** AI spell order for r100/10 = 0..6. */
  static final int[] ORDER = {FIRE2, BLZRD2, VACUUM1, FBALL, ICE2, THNDR1, PETRIFY};
  static final int[] SP_POW = {0, 70, 60, 0, 50, 80, 40, 0, 90};
  static final int[] SP_MP = {0, 12, 32, 30, 32, 12, 10, 10, 18};
  static final int[] SP_RES = {0, 3, 4, 5, 3, 4, 0, 6, 0};
  static final String[] ACT_NAMES = {"PHYS", "FIRE2", "BLZRD2", "VACUUM1", "FBALL", "ICE2", "THNDR1", "PETRIFY", "HEAL2"};

  static boolean isSpell(int a) {
    return a >= FIRE2 && a <= PETRIFY;
  }

  static boolean isDmgSpell(int a) {
    return a == FIRE2 || a == BLZRD2 || a == FBALL || a == ICE2 || a == THNDR1;
  }

  public static String actName(int a) {
    return a >= 0 && a < ACT_NAMES.length ? ACT_NAMES[a] : "?";
  }

  // ---------------------------------------------------------------------------------------------
  // Kamil commands. Setup commands double as bits of S.done.
  // ---------------------------------------------------------------------------------------------
  public static final int WIZARD = 0;
  public static final int LIGHT = 1;
  public static final int MOON = 2;
  public static final int SKY = 3;
  public static final int WATER = 4;
  public static final int STAR = 5;
  public static final int BPOWER = 6;
  public static final int WIND = 7;
  public static final int BAGLTY = 8;
  public static final int D = 9;
  public static final int A = 10;
  public static final int H3 = 11;
  public static final int P3 = 12;
  public static final int H2 = 13;
  public static final int MH = 14;
  public static final int ALL_SETUP = 0x1FF;
  static final String[] CMD_NAMES = {"WIZARD", "LIGHT", "MOON", "SKY", "WATER", "STAR", "BPOWER", "WIND", "BAGLTY",
      "D", "A", "H3", "P3", "H2", "MH"};
  /** Item ID (or spell ID for H3/H2) and battle_action kind per command. */
  static final int[] CMD_ARG = {0x0A, 0x08, 0x07, 0x09, 0x04, 0x06, 0x29, 0x05, 0x35, 0, 0, 0x1A, 0x0D, 0x19, 0x12};

  public static String cmdName(int c) {
    return c >= 0 && c < CMD_NAMES.length ? CMD_NAMES[c] : "?";
  }

  /** battle_action kind for a command: attack | defend | item | spell. */
  public static String cmdKind(int c) {
    if (c == D) return "defend";
    if (c == A) return "attack";
    if (c == H3 || c == H2) return "spell";
    return "item";
  }

  public static int cmdArg(int c) {
    return CMD_ARG[c];
  }

  public static int cmdFromName(String n) {
    for (int i = 0; i < CMD_NAMES.length; i++) {
      if (CMD_NAMES[i].equalsIgnoreCase(n)) return i;
    }
    return -1;
  }

  // ---------------------------------------------------------------------------------------------
  // Build and state
  // ---------------------------------------------------------------------------------------------

  /** Kamil's build (stats incl. equipment). */
  public static final class K {
    public int level;
    public int maxhp;
    public int maxmp;
    public int pow;
    public int grd;
    public int mag;
    public int spd;
    public int[] res = new int[7];
    public int weapon;

    /** The planner's reference build: Lv {@code level}, Vict (+100), Kryn (+88) and the given shield. */
    public static K reference(int level, int shieldTier, int[] shieldRes) {
      K k = new K();
      int dl = level - 44;
      k.level = level;
      k.maxhp = 232 + 5 * dl;
      k.maxmp = 136 + 3 * dl;
      k.pow = 132 + 3 * dl;
      k.grd = 133 + 3 * dl + 88 + shieldTier;
      k.mag = 133 + 3 * dl;
      k.spd = 133 + 3 * dl;
      k.res = shieldRes.clone();
      k.weapon = 100;
      return k;
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("lv", level);
      m.put("max_hp", maxhp);
      m.put("max_mp", maxmp);
      m.put("pow", pow);
      m.put("grd", grd);
      m.put("mag", mag);
      m.put("spd", spd);
      m.put("weapon", weapon);
      List<Integer> r = new ArrayList<>();
      for (int x : res) r.add(x);
      m.put("res", r);
      return m;
    }
  }

  /** Battle state (Kamil + Gorsia). {@code done} is a bitmask of setup commands already applied. */
  public static final class S {
    public int hp;
    public int mp;
    public int potn3;
    public int mherb2;
    public int harps;
    public int mirrors;
    public boolean charge;
    public boolean bpow;
    public boolean bagl;
    public int form;
    public double gHp;
    public int gMp;
    public int gPow;
    public int gGrd;
    public int gMag;
    public int gSpd;
    public int p2;
    public int done;

    public S copy() {
      S t = new S();
      t.hp = hp;
      t.mp = mp;
      t.potn3 = potn3;
      t.mherb2 = mherb2;
      t.harps = harps;
      t.mirrors = mirrors;
      t.charge = charge;
      t.bpow = bpow;
      t.bagl = bagl;
      t.form = form;
      t.gHp = gHp;
      t.gMp = gMp;
      t.gPow = gPow;
      t.gGrd = gGrd;
      t.gMag = gMag;
      t.gSpd = gSpd;
      t.p2 = p2;
      t.done = done;
      return t;
    }

    public boolean isDone(int setup) {
      return (done & (1 << setup)) != 0;
    }

    public int doneCount() {
      return Integer.bitCount(done & ALL_SETUP);
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("hp", hp);
      m.put("mp", mp);
      m.put("potn3", potn3);
      m.put("mherb2", mherb2);
      m.put("harps", harps);
      m.put("mirrors", mirrors);
      m.put("charge", charge);
      m.put("form", String.format("0x%02X", form));
      m.put("g_hp", (int) Math.round(gHp));
      m.put("g_mp", gMp);
      m.put("g_pow", gPow);
      m.put("g_grd", gGrd);
      m.put("g_mag", gMag);
      m.put("g_spd", gSpd);
      m.put("p2", String.format("%04X", p2));
      List<String> d = new ArrayList<>();
      for (int i = 0; i <= BAGLTY; i++) if (isDone(i)) d.add(CMD_NAMES[i]);
      m.put("done", d);
      return m;
    }
  }

  /** Fresh battle state (Gorsia at full strength, form 0x28). */
  public static S newState(K k, int p2, int potn3, int mherb2, int harps, int mirrors, Integer hp, Integer mp) {
    S s = new S();
    s.hp = hp == null ? k.maxhp : hp;
    s.mp = mp == null ? k.maxmp : mp;
    s.potn3 = potn3;
    s.mherb2 = mherb2;
    s.harps = harps;
    s.mirrors = mirrors;
    s.form = 0x28;
    s.gHp = 4000;
    s.gMp = 255;
    s.gPow = 600;
    s.gGrd = 1400;
    s.gMag = 250;
    s.gSpd = 250;
    s.p2 = p2;
    s.done = 0;
    return s;
  }

  // ---------------------------------------------------------------------------------------------
  // Damage helpers
  // ---------------------------------------------------------------------------------------------

  static int evadeThresh(int d) {
    return GorsiaModel.evadeThreshold(d);
  }

  static int varMax(int d) {
    if (d <= 0) return 1;
    int h = d >> 1;
    return d - (d >> 2) + Math.max(0, h - 1);
  }

  static double varAvg(int d) {
    if (d <= 0) return 1;
    return d - (d >> 2) + Math.max(0, (d >> 1) - 1) / 2.0;
  }

  static int varRoll(int d, Random rng) {
    if (d <= 0) return 1;
    int h = d >> 1;
    return Math.max(1, d - (d >> 2) + (h > 0 ? rng.nextInt(h) : 0));
  }

  /** P(varRoll(d) >= hp) for a uniform roll. */
  static double pDmgAtLeast(int d, int hp) {
    if (d <= 0) return hp <= 1 ? 1.0 : 0.0;
    int lo = d - (d >> 2);
    int n = Math.max(1, d >> 1);
    if (hp <= lo) return 1.0;
    if (hp > lo + n - 1) return 0.0;
    return (lo + n - hp) / (double) n;
  }

  static int physBase(K k, S s) {
    return s.gPow - (k.grd >> 1);
  }

  static int spellBase(K k, S s, int sp) {
    return ((SP_POW[sp] + (s.gMag >> 1)) * (100 - k.res[SP_RES[sp]])) / 100 + s.gMag - k.mag;
  }

  static int maxDmg(K k, S s, int act, boolean defend) {
    if (act == PHYS) {
      int d = varMax(physBase(k, s));
      return defend ? (d >> 1) : d;
    }
    if (isDmgSpell(act)) return varMax(spellBase(k, s, act));
    if (act == VACUUM1) return s.harps > 0 ? 0 : 9999;
    return 0;
  }

  /** Probability that Gorsia's action kills Kamil this round (state AFTER Kamil's action). */
  static double deathProb(K k, S s, int act, boolean defend) {
    double ev = evadeThresh((k.spd + (s.bagl ? 30 : 0)) + 21 - s.gSpd) / 256.0;
    if (act == PHYS) {
      int d = physBase(k, s);
      if (defend) return (1 - ev) * pDmgAtLeast(d, 2 * s.hp - 1);
      return (1 - ev) * pDmgAtLeast(d, s.hp);
    }
    if (isDmgSpell(act)) return (1 - ev) * pDmgAtLeast(spellBase(k, s, act), s.hp);
    if (act == VACUUM1) return s.harps > 0 ? 0.0 : (100 - k.res[5]) / 100.0;
    return 0.0;
  }

  // ---------------------------------------------------------------------------------------------
  // Gorsia AI ($C4:5741)
  // ---------------------------------------------------------------------------------------------

  /** Returns {action, newP2}. HEAL2 branch uses PRNG-1 (p1hi, null = never). */
  static int[] gorsiaChoose(S s, Integer p1hi) {
    if (p1hi != null && p1hi <= 60 && s.gMp >= 18 && s.gHp * 3 < 4000) return new int[] {HEAL2, s.p2};
    int p2 = s.p2;
    int tried = 0;
    while (true) {
      p2 = GorsiaModel.p2Next(p2);
      int r100 = (100 * (p2 >> 8)) >> 8;
      if (r100 >= 70) return new int[] {PHYS, p2};
      int sp = ORDER[r100 / 10];
      if ((tried & (1 << sp)) != 0) return new int[] {PHYS, p2};
      tried |= 1 << sp;
      if (s.gMp >= SP_MP[sp]) return new int[] {sp, p2};
    }
  }

  /** Next {@code n} scripted actions assuming no HEAL2 interruptions. */
  public static int[] script(S s, int n) {
    S t = s.copy();
    int[] out = new int[n];
    for (int i = 0; i < n; i++) {
      int[] r = gorsiaChoose(t, null);
      t.p2 = r[1];
      if (isSpell(r[0])) t.gMp -= SP_MP[r[0]];
      out[i] = r[0];
    }
    return out;
  }

  public static List<String> scriptNames(S s, int n) {
    List<String> out = new ArrayList<>();
    for (int a : script(s, n)) out.add(actName(a));
    return out;
  }

  static S afterAct(S s, int act, int newP2) {
    S t = s.copy();
    t.p2 = newP2;
    if (isSpell(act)) t.gMp -= SP_MP[act];
    return t;
  }

  // ---------------------------------------------------------------------------------------------
  // Kamil's options
  // ---------------------------------------------------------------------------------------------

  static int[] nextSetup(S s) {
    if (s.form == 0x28) return new int[] {WIZARD};
    if (s.form == 0x35) return new int[] {LIGHT};
    if (!s.isDone(MOON) && !s.isDone(SKY)) return new int[] {MOON, SKY};
    if (!s.isDone(MOON)) return new int[] {MOON};
    if (!s.isDone(SKY)) return new int[] {SKY};
    for (int r : new int[] {WATER, STAR, BPOWER, WIND, BAGLTY}) {
      if (!s.isDone(r)) return new int[] {r};
    }
    return new int[0];
  }

  /** Mutates s. Returns damage dealt (expected value when rng == null). */
  static double applyKamil(K k, S s, int cmd, Random rng) {
    double dealt = 0;
    if (cmd <= BAGLTY) {
      s.done |= 1 << cmd;
      switch (cmd) {
        case WIZARD -> s.form = 0x35;
        case LIGHT -> s.form = 0x36;
        case MOON -> s.gPow /= 2;
        case SKY -> s.gMag = 200;
        case WATER -> s.gHp = Math.floor(s.gHp / 2);
        case STAR -> s.gGrd /= 2;
        case WIND -> s.gSpd = 200;
        case BAGLTY -> s.bagl = true;
        case BPOWER -> s.bpow = true;
        default -> { }
      }
    } else if (cmd == A) {
      if (s.form == 0x36) {
        int atk = (s.bpow ? 2 * k.pow : k.pow) + k.weapon;
        if (s.charge) atk += atk >> 1;
        int dd = atk - (s.gGrd >> 1);
        double ph = 1 - evadeThresh(s.gSpd + 21 - (k.spd + (s.bagl ? 30 : 0))) / 256.0;
        if (rng == null) {
          dealt = ph * (dd > 0 ? varAvg(dd) : 1);
          s.gHp -= dealt;
        } else if (rng.nextDouble() < ph) {
          dealt = dd > 0 ? varRoll(dd, rng) : 1;
          s.gHp -= dealt;
        }
      }
    } else if (cmd == H3) {
      s.mp -= 34;
      s.hp = k.maxhp;
    } else if (cmd == P3) {
      s.potn3 -= 1;
      s.hp = k.maxhp;
    } else if (cmd == H2) {
      s.mp -= 18;
      s.hp = Math.min(k.maxhp, s.hp + 90);
    } else if (cmd == MH) {
      s.mherb2 -= 1;
      s.mp = Math.min(k.maxmp, s.mp + 40);
    }
    return dealt;
  }

  static List<Integer> legal(K k, S s) {
    List<Integer> c = new ArrayList<>();
    for (int x : nextSetup(s)) c.add(x);
    c.add(D);
    if (s.form == 0x36) c.add(A);
    if (s.hp < k.maxhp) {
      if (s.mp >= 34) c.add(H3);
      if (s.potn3 > 0) c.add(P3);
      if (s.mp >= 18) c.add(H2);
    }
    if (s.mherb2 > 0 && s.mp <= k.maxmp - 30) c.add(MH);
    return c;
  }

  static double resources(S s) {
    return s.mp / 34.0 + s.potn3 + s.mherb2 * (40.0 / 34.0) * 0.8;
  }

  static double progress(K k, S s0, S s) {
    return s.doneCount() * 1000.0 + (s0.gHp - s.gHp) + resources(s) * 3.0 + (s.hp / (double) k.maxhp) * 5.0
        + (s.charge ? 40 : 0);
  }

  /** Depth-limited worst-case-safe search. Returns the best first command or -1 (no safe sequence). */
  public static int plan(K k, S s, int[] acts, int depth, Set<Integer> bannedFirst) {
    double[] bestV = {-1e18};
    int[] best = {-1};
    rec(k, s, s, acts, depth, 0, -1, bestV, best, bannedFirst);
    return best[0];
  }

  private static void rec(K k, S s0, S t, int[] acts, int depth, int i, int first, double[] bestV, int[] best,
      Set<Integer> bannedFirst) {
    if (i >= depth || i >= acts.length) {
      double v = progress(k, s0, t);
      if (v > bestV[0]) {
        bestV[0] = v;
        best[0] = first;
      }
      return;
    }
    int a = acts[i];
    for (int cmd : legal(k, t)) {
      if (i == 0 && bannedFirst != null && bannedFirst.contains(cmd)) continue;
      S u = t.copy();
      applyKamil(k, u, cmd, null);
      boolean dfd = cmd == D;
      int m = maxDmg(k, u, a, dfd);
      if (a == PETRIFY && u.mirrors == 0 && k.res[6] < 95) continue; // unblocked petrify: unsafe
      if (u.hp - m < 1) continue;
      u.hp -= m;
      if (a == VACUUM1 && u.harps > 0) u.harps -= 1;
      if (a == PETRIFY && u.mirrors > 0) u.mirrors -= 1;
      if (isSpell(a)) u.gMp -= SP_MP[a];
      u.charge = dfd;
      rec(k, s0, u, acts, depth, i + 1, first >= 0 ? first : cmd, bestV, best, bannedFirst);
    }
  }

  /** Command with the lowest death probability this round (ties: most progress). Returns {cmd, prob*1e6}. */
  public static double[] leastRisky(K k, S s, int act, Set<Integer> banned) {
    double bestP = 2;
    double bestProg = -1e18;
    int bestCmd = -1;
    for (int cmd : legal(k, s)) {
      if (banned != null && banned.contains(cmd)) continue;
      S u = s.copy();
      applyKamil(k, u, cmd, null);
      double p = deathProb(k, u, act, cmd == D);
      double prog = progress(k, s, u);
      if (bestCmd < 0 || p < bestP || (p == bestP && prog > bestProg)) {
        bestP = p;
        bestProg = prog;
        bestCmd = cmd;
      }
    }
    return new double[] {bestCmd, bestP};
  }

  /** One live decision: {cmd, forced(0/1), deathProb, act0, act1, act2}. */
  public static Decision choose(K k, S s, int depth, Set<Integer> banned) {
    int[] r = gorsiaChoose(s, null);
    int act = r[0];
    int[] rest = depth > 1 ? script(afterAct(s, act, r[1]), depth - 1) : new int[0];
    int[] acts = new int[1 + rest.length];
    acts[0] = act;
    System.arraycopy(rest, 0, acts, 1, rest.length);
    int cmd = plan(k, s, acts, depth, banned);
    if (cmd >= 0) return new Decision(cmd, false, 0.0, acts);
    double[] lr = leastRisky(k, s, act, banned);
    if (lr[0] < 0) return new Decision(D, true, 1.0, acts);
    return new Decision((int) lr[0], true, lr[1], acts);
  }

  public record Decision(int cmd, boolean forced, double deathProb, int[] acts) {
    public String describe() {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < Math.min(3, acts.length); i++) {
        if (i > 0) sb.append(",");
        sb.append(actName(acts[i]));
      }
      return cmdName(cmd) + (forced ? String.format("! (risk %.3f)", deathProb) : "") + " vs " + sb;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Offline evaluation
  // ---------------------------------------------------------------------------------------------

  /** Random-roll simulation from state {@code s0} (copied). Returns {win, rounds, risks, riskP, death}. */
  public static Map<String, Object> simulate(K k, S s0, long seed, int depth, int maxRounds) {
    Random rng = new Random(seed);
    S s = s0.copy();
    int risks = 0;
    double riskP = 0;
    for (int rnd = 0; rnd < maxRounds; rnd++) {
      int p1hi = rng.nextInt(256);
      int[] ch = gorsiaChoose(s, p1hi);
      int act = ch[0];
      int[] rest = depth > 1 ? script(afterAct(s, act, ch[1]), depth - 1) : new int[0];
      int[] acts = new int[1 + rest.length];
      acts[0] = act;
      System.arraycopy(rest, 0, acts, 1, rest.length);
      int cmd = plan(k, s, acts, depth, null);
      if (cmd < 0) {
        double[] lr = leastRisky(k, s, act, null);
        cmd = (int) lr[0];
        risks++;
        riskP += lr[1];
      }
      s.p2 = ch[1];
      applyKamil(k, s, cmd, rng);
      int dmg = 0;
      int ev = evadeThresh((k.spd + (s.bagl ? 30 : 0)) + 21 - s.gSpd);
      if (act == PHYS) {
        dmg = varRoll(physBase(k, s), rng);
        if (cmd == D) dmg >>= 1;
        if (rng.nextInt(256) < ev) dmg = 0;
      } else if (isDmgSpell(act)) {
        s.gMp -= SP_MP[act];
        dmg = varRoll(spellBase(k, s, act), rng);
        if (rng.nextInt(256) < ev) dmg = 0;
      } else if (act == PETRIFY) {
        s.gMp -= 10;
        if (s.mirrors > 0) {
          s.mirrors -= 1;
        } else if (rng.nextInt(100) >= k.res[6]) {
          risks++;
        }
      } else if (act == VACUUM1) {
        s.gMp -= 30;
        if (s.harps > 0) {
          s.harps -= 1;
        } else if (rng.nextInt(100) >= k.res[5]) {
          dmg = 9999;
        }
      } else if (act == HEAL2) {
        s.gMp -= 18;
        s.gHp = Math.min(4000, s.gHp + 90);
      }
      s.hp -= dmg;
      s.charge = cmd == D;
      if (s.hp <= 0) return simResult(false, rnd, risks, riskP, true);
      if (s.gHp <= 0) return simResult(true, rnd, risks, riskP, false);
    }
    return simResult(false, maxRounds, risks, riskP, false);
  }

  private static Map<String, Object> simResult(boolean win, int rounds, int risks, double riskP, boolean death) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("win", win);
    m.put("rounds", rounds);
    m.put("risks", risks);
    m.put("risk_p", riskP);
    m.put("death", death);
    return m;
  }

  /** Result of {@link #wcCheck}. setupRounds == null means no worst-case-safe opening. */
  public record WcResult(boolean ok, Integer setupRounds, int rounds, List<String> log) {
    public boolean setupSafe() {
      return setupRounds != null;
    }
  }

  /**
   * Deterministic worst-case run from {@code s0}: every Gorsia hit rolls MAX and is never evaded, Kamil's attacks deal
   * their expected value, Gorsia never takes the HEAL2 branch.
   */
  public static WcResult wcCheck(K k, S s0, int depth, int maxRounds, boolean verbose) {
    S s = s0.copy();
    List<String> log = new ArrayList<>();
    Integer setupRounds = null;
    for (int rnd = 0; rnd < maxRounds; rnd++) {
      int[] ch = gorsiaChoose(s, null);
      int act = ch[0];
      int[] rest = depth > 1 ? script(afterAct(s, act, ch[1]), depth - 1) : new int[0];
      int[] acts = new int[1 + rest.length];
      acts[0] = act;
      System.arraycopy(rest, 0, acts, 1, rest.length);
      int cmd = plan(k, s, acts, depth, null);
      if (cmd < 0) {
        if (verbose) log.add(String.format("R%02d FORCED vs %s HP=%d MP=%d P3=%d", rnd, actName(act), s.hp, s.mp, s.potn3));
        return new WcResult(false, setupRounds, rnd, log);
      }
      s.p2 = ch[1];
      applyKamil(k, s, cmd, null);
      int m = maxDmg(k, s, act, cmd == D);
      if (act == VACUUM1 && s.harps > 0) s.harps -= 1;
      if (act == PETRIFY && s.mirrors > 0) s.mirrors -= 1;
      if (isSpell(act)) s.gMp -= SP_MP[act];
      s.hp -= m;
      s.charge = cmd == D;
      if (verbose) {
        log.add(String.format("R%02d K:%-6s | G:%-7s max=%3d | HP=%3d MP=%3d P3=%d MH=%d H=%d M=%d | G hp=%5.0f mp=%3d",
            rnd, cmdName(cmd), actName(act), m, s.hp, s.mp, s.potn3, s.mherb2, s.harps, s.mirrors, s.gHp, s.gMp));
      }
      if (setupRounds == null && s.doneCount() == 9) setupRounds = rnd + 1;
      if (s.gHp <= 0) return new WcResult(true, setupRounds, rnd + 1, log);
    }
    return new WcResult(false, setupRounds, maxRounds, log);
  }
}
