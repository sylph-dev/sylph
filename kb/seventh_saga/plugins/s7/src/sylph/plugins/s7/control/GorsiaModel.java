package sylph.plugins.s7.control;

import java.util.HashSet;
import java.util.Set;

/**
 * ROM-verified battle model for Emperor Gorsia (2026-11-16 disassembly).
 *
 * <ul>
 *   <li>Turn order: the hero always acts first; Gorsia acts after (verified live in 3 states).</li>
 *   <li>Gorsia AI ($C4:564A..$C4:57EB): each turn rolls PRNG-2 ($7E:0070/$72, s=((s|1)*0x383)&0xFFFF);
 *       r100 = (100*hi)>>8; r100 >= 70 -> physical attack, else spell index r100/10 from
 *       [FIRE2, BLZRD2, VACUUM1, F BALL, ICE2, THNDER1, PETRIFY]; if MP is short he re-rolls (another
 *       PRNG-2 step); repeating an already-tried spell falls back to the physical attack.
 *       When HP*3 < MaxHP a PRNG-1 heal branch may cast HEAL 2 instead (no PRNG-2 step).</li>
 *   <li>Enemy physical damage ($C2:7AF6): d = Pow - (Grd + armorTier + shieldTier)/2,
 *       dmg = d - d/4 + rand(d/2), halved by Defend (status 0x1000, applied at selection).</li>
 *   <li>Enemy spell damage ($C4:D446): (pow + Mag/2) * (100 - resist)% + (Mag - KamilMag), same variance.</li>
 *   <li>Evasion ($C4:A355): D = target speed(+30 B Aglty) + 21 - attacker speed; thresholds 5..230/256.</li>
 *   <li>Runes ($C4:8318..$C4:850B): Wizard 0x28->0x35, Light 0x35->0x36; at 0x36: Water halves current HP,
 *       Star halves Guard, Moon halves Pow, Sky sets Mag=200, Wind sets Spd=200.</li>
 *   <li>Carrying a Mirror (0x43) blocks PETRIFY (consumed); carrying a Harp (0x44) blocks VACUUM 1 (consumed).</li>
 * </ul>
 */
public final class GorsiaModel {

  private GorsiaModel() {}

  /** Gorsia spell table: {spellId, power, mpCost, resistIndex}. Order matches the AI weight slots. */
  public static final int[][] SPELLS = {
    {0x02, 70, 12, 3}, // FIRE 2
    {0x0F, 60, 32, 4}, // BLZRD 2
    {0x28, 0, 30, 5},  // VACUUM 1 (instant death unless Harp)
    {0x0D, 50, 32, 3}, // F BALL
    {0x04, 80, 12, 4}, // ICE 2
    {0x10, 40, 10, 0}, // THNDER 1
    {0x15, 0, 10, 6},  // PETRIFY (blocked by carried Mirror / status resist)
  };

  public static final int PHYS = -1;

  public static int p2Next(int p) {
    return ((p | 1) * 0x0383) & 0xFFFF;
  }

  /** Predicts Gorsia's action from PRNG-2 and his MP. Returns {action (spellId or PHYS), newP2, p2Steps}. */
  public static int[] predict(int p2, int gMp) {
    Set<Integer> tried = new HashSet<>();
    int steps = 0;
    while (steps < 16) {
      p2 = p2Next(p2);
      steps++;
      int r100 = (100 * (p2 >> 8)) >> 8;
      if (r100 >= 70) return new int[] {PHYS, p2, steps};
      int[] sp = SPELLS[r100 / 10];
      if (!tried.add(sp[0])) return new int[] {PHYS, p2, steps};
      if (gMp >= sp[2]) return new int[] {sp[0], p2, steps};
    }
    return new int[] {PHYS, p2, steps};
  }

  public static int[] spellInfo(int spellId) {
    for (int[] s : SPELLS) {
      if (s[0] == spellId) return s;
    }
    return null;
  }

  public static String actionName(int action) {
    switch (action) {
      case PHYS: return "PHYS";
      case 0x02: return "FIRE2";
      case 0x0F: return "BLZRD2";
      case 0x28: return "VACUUM1";
      case 0x0D: return "FBALL";
      case 0x04: return "ICE2";
      case 0x10: return "THNDR1";
      case 0x15: return "PETRIFY";
      case 0x19: return "HEAL2";
      default: return String.format("0x%02X", action);
    }
  }

  /** Max of the 75..125% variance band: d - d/4 + (d/2 - 1). */
  public static int varMax(int d) {
    if (d <= 0) return 1;
    return d - (d >> 2) + Math.max(0, (d >> 1) - 1);
  }

  /** Damage at a fractional position q in [0,1] of the variance band. */
  public static int varAt(int d, double q) {
    if (d <= 0) return 1;
    return d - (d >> 2) + (int) Math.floor((d >> 1) * q);
  }

  public static int physBase(int gPow, int kGuardTotal) {
    return gPow - (kGuardTotal >> 1);
  }

  public static int spellBase(int spellId, int gMag, int kMag, int resistPct) {
    int[] sp = spellInfo(spellId);
    if (sp == null || sp[1] == 0) return 0;
    int b = ((sp[1] + (gMag >> 1)) * (100 - resistPct)) / 100;
    return b + gMag - kMag;
  }

  /** Evasion threshold (out of 256) for D = targetSpd + 21 - attackerSpd ($C4:A3F3..$C4:A4B6). */
  public static int evadeThreshold(int d) {
    if (d < 0) return 5;
    if (d < 10) return 12;
    if (d < 15) return 25;
    if (d < 20) return 38;
    if (d < 25) return 43;
    if (d < 30) return 51;
    if (d < 40) return 76;
    if (d < 50) return 102;
    if (d < 80) return 128;
    if (d < 110) return 179;
    return 230;
  }
}
