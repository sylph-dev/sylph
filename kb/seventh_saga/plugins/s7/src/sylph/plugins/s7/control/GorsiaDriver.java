package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.plugin.PluginContext;
import sylph.plugins.s7.control.GorsiaPlanner.Decision;
import sylph.plugins.s7.control.GorsiaPlanner.K;
import sylph.plugins.s7.control.GorsiaPlanner.S;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.ItemDef;
import sylph.plugins.s7.state.GameWorld;

/**
 * Live Emperor Gorsia tooling on top of {@link GorsiaPlanner}: planner verdict for the current PRNG-2 seed,
 * fight_gorsia v3 (port of scratch/gorsia_fight.py) and tune_gorsia_seed (port of scratch/tune2.py).
 */
public final class GorsiaDriver {

  static final int ITEM_POTN3 = 0x0D;
  static final int ITEM_MHERB2 = 0x12;
  static final int ITEM_HARP = 0x44;
  static final int ITEM_MIRROR = 0x43;
  static final int ITEM_BPOWER = 0x29;
  static final int ITEM_BAGLTY = 0x35;
  /** Setup command -> item that applies it (WIZARD..BAGLTY). */
  static final int[] SETUP_ITEM = {0x0A, 0x08, 0x07, 0x09, 0x04, 0x06, 0x29, 0x05, 0x35};

  private final PlayerController player;
  private final PluginContext ctx;
  private final GameWorld world;
  private final RomCatalog catalog;

  public GorsiaDriver(PlayerController player) {
    this.player = player;
    this.ctx = player.ctx();
    this.world = player.world();
    this.catalog = world.catalog();
  }

  private int r8(int a) {
    return world.backend().read8(a);
  }

  private int r16(int a) {
    return world.backend().read16(a);
  }

  public boolean gorsiaBattle() {
    int id = r8(0x7E1E81);
    return world.battle().isActive() && (id == 0x28 || id == 0x35 || id == 0x36 || id == 0x37);
  }

  /** Kamil's build from RAM ($7E:1DC0 block + ROM equipment records). */
  public K buildK() {
    K k = new K();
    k.level = r8(0x7E1DC2);
    k.maxhp = r16(0x7E1DC6);
    k.maxmp = r16(0x7E1DCA);
    k.pow = r16(0x7E1DCC);
    k.mag = r8(0x7E1DCE);
    k.spd = r8(0x7E1DCF);
    int wpn = r8(0x7E1DD2);
    int arm = r8(0x7E1DD3);
    int shd = r8(0x7E1DD4);
    k.weapon = wpn != 0 && wpn != 0xFF ? catalog.item(wpn).statBonus() : 0;
    int grd = r16(0x7E1DDC);
    int[] res = new int[7];
    for (int id : new int[] {arm, shd}) {
      if (id == 0 || id == 0xFF) continue;
      ItemDef it = catalog.item(id);
      grd += it.statBonus();
      for (int i = 0; i < 7; i++) res[i] += it.elementResist()[i];
    }
    for (int i = 0; i < 7; i++) res[i] = Math.min(100, res[i]);
    k.grd = grd;
    k.res = res;
    return k;
  }

  /**
   * Planner state from RAM. In a Gorsia battle Gorsia's live struct is used; otherwise a fresh battle (form 0x28,
   * 4000 HP) with the current PRNG-2. Setup steps whose item Kamil lacks are pre-marked done (unavailable).
   */
  public S readState() {
    S s = new S();
    s.hp = world.hero().hp();
    s.mp = world.hero().mp();
    s.potn3 = world.hero().bagCount(ITEM_POTN3);
    s.mherb2 = world.hero().bagCount(ITEM_MHERB2);
    s.harps = world.hero().bagCount(ITEM_HARP);
    s.mirrors = world.hero().bagCount(ITEM_MIRROR);
    s.p2 = world.battle().prng2();
    int done = 0;
    if (gorsiaBattle()) {
      int kst = world.hero().statusBits();
      s.charge = (kst & 0x0800) != 0;
      s.bpow = (kst & 0x0020) != 0;
      s.bagl = (kst & 0x0010) != 0;
      int form = r8(0x7E1E81);
      s.form = (form == 0x28 || form == 0x37) ? 0x28 : form;
      s.gHp = r16(0x7E1E84);
      s.gMp = r16(0x7E1E88);
      s.gPow = r16(0x7E1E8C);
      s.gMag = r8(0x7E1E8E);
      s.gSpd = r8(0x7E1E8F);
      s.gGrd = r16(0x7E1E9C);
      int mask = r8(0x7E1E98);
      if (s.form == 0x35 || s.form == 0x36) done |= 1 << GorsiaPlanner.WIZARD;
      if (s.form == 0x36) done |= 1 << GorsiaPlanner.LIGHT;
      if ((mask & 0x01) != 0) done |= 1 << GorsiaPlanner.WATER;
      if ((mask & 0x02) != 0) done |= 1 << GorsiaPlanner.WIND;
      if ((mask & 0x04) != 0) done |= 1 << GorsiaPlanner.STAR;
      if ((mask & 0x08) != 0) done |= 1 << GorsiaPlanner.MOON;
      if ((mask & 0x20) != 0) done |= 1 << GorsiaPlanner.SKY;
      if (s.bagl) done |= 1 << GorsiaPlanner.BAGLTY;
      if (s.bpow) done |= 1 << GorsiaPlanner.BPOWER;
    } else {
      s.form = 0x28;
      s.gHp = 4000;
      s.gMp = 255;
      s.gPow = 600;
      s.gGrd = 1400;
      s.gMag = 250;
      s.gSpd = 250;
    }
    for (int c = GorsiaPlanner.MOON; c <= GorsiaPlanner.BAGLTY; c++) {
      if ((done & (1 << c)) == 0 && world.hero().bagCount(SETUP_ITEM[c]) == 0) done |= 1 << c;
    }
    s.done = done;
    return s;
  }

  private List<String> missingRunes() {
    List<String> out = new ArrayList<>();
    if (world.hero().bagCount(0x0A) == 0 && !(gorsiaBattle() && r8(0x7E1E81) != 0x28 && r8(0x7E1E81) != 0x37)) out.add("Wzrd Rn (0x0A)");
    if (world.hero().bagCount(0x08) == 0 && !(gorsiaBattle() && r8(0x7E1E81) == 0x36)) out.add("Lght Rn (0x08)");
    return out;
  }

  /** Planner verdict for the current state: setup-safe, worst-case result, simulated win rate, script. */
  public Map<String, Object> verdict(int seeds, int depth) {
    K k = buildK();
    S s = readState();
    GorsiaPlanner.WcResult wc = GorsiaPlanner.wcCheck(k, s, depth, 220, false);
    int wins = 0;
    int deaths = 0;
    double rounds = 0;
    for (int i = 0; i < seeds; i++) {
      Map<String, Object> r = GorsiaPlanner.simulate(k, s, 31337L + i, depth, 260);
      if (Boolean.TRUE.equals(r.get("win"))) {
        wins++;
        rounds += ((Number) r.get("rounds")).intValue();
      }
      if (Boolean.TRUE.equals(r.get("death"))) deaths++;
    }
    Map<String, Object> m = new LinkedHashMap<>();
    List<String> missing = missingRunes();
    m.put("ok", missing.isEmpty());
    if (!missing.isEmpty()) m.put("reason", "cannot hurt Gorsia without " + missing);
    m.put("p2", String.format("%04X", s.p2));
    m.put("in_battle", gorsiaBattle());
    m.put("setup_safe", wc.setupSafe());
    m.put("setup_rounds", wc.setupRounds());
    m.put("worst_case_win", wc.ok());
    m.put("worst_case_rounds", wc.rounds());
    m.put("sim_seeds", seeds);
    m.put("sim_win_rate", seeds > 0 ? Math.round(1000.0 * wins / seeds) / 10.0 : null);
    m.put("sim_deaths", deaths);
    m.put("sim_avg_rounds", wins > 0 ? Math.round(rounds / wins) : null);
    m.put("script", GorsiaPlanner.scriptNames(s, 12));
    if (gorsiaBattle()) m.put("next_decision", GorsiaPlanner.choose(k, s, depth, null).describe());
    m.put("kamil", k.toMap());
    m.put("state", s.toMap());
    m.put("advice", wc.setupSafe() ? "setup-safe: fight (fight_gorsia)" : "not setup-safe: re-tune PRNG-2 (tune_gorsia_seed)");
    return m;
  }

  /** True when the given p2 is worst-case setup-safe for the current build, HP/MP and items. */
  public boolean setupSafe(int p2, Integer hp, Integer mp) {
    K k = buildK();
    S s = GorsiaPlanner.newState(k, p2, world.hero().bagCount(ITEM_POTN3), world.hero().bagCount(ITEM_MHERB2),
        world.hero().bagCount(ITEM_HARP), world.hero().bagCount(ITEM_MIRROR), hp, mp);
    for (int c = GorsiaPlanner.MOON; c <= GorsiaPlanner.BAGLTY; c++) {
      if (world.hero().bagCount(SETUP_ITEM[c]) == 0) s.done |= 1 << c;
    }
    return GorsiaPlanner.wcCheck(k, s, 3, 220, false).setupSafe();
  }

  // ------------------------------------------------------------------------------------------
  // fight_gorsia v3
  // ------------------------------------------------------------------------------------------

  /**
   * Fights Gorsia: each round the worst-case-safe depth-{@code depth} planner picks Kamil's command (Kamil acts first;
   * Gorsia's actions come from PRNG-2), executed with {@link PlayerController#battleAction}. A save state is kept per
   * round (ring of 4) and used only if Kamil dies after a forced risk: reload, ban that command, retry (bounded by
   * {@code maxReloads}; after 6 bans the previous round is replayed).
   */
  public Map<String, Object> fight(int depth, int maxTurns, int maxReloads, int maxSeconds) {
    Budget b = new Budget(maxSeconds);
    player.waitBattleMenu();
    if (!gorsiaBattle()) {
      Map<String, Object> r = b.result(false, "not in a Gorsia battle (enemy id " + String.format("0x%02X", r8(0x7E1E81))
          + ", battle mode " + world.battle().battleMode() + ")");
      return r;
    }
    List<String> missing = missingRunes();
    if (!missing.isEmpty()) return b.result(false, "cannot hurt Gorsia without " + missing);
    Map<Integer, Set<Integer>> banned = new HashMap<>();
    int turn = 0;
    int reloads = 0;
    int forced = 0;
    int actions = 0;
    String reason = null;
    b.log(String.format("start p2 %04X Kamil %d/%d MP %d", world.battle().prng2(), world.hero().hp(),
        world.hero().maxHp(), world.hero().mp()));
    while (turn < maxTurns) {
      ctx.checkCancelled();
      if (b.expired()) {
        reason = "time budget";
        break;
      }
      if (!world.battle().isActive()) break;
      if (r16(0x7E1E84) == 0) break;
      K k = buildK();
      S s = readState();
      Decision d = GorsiaPlanner.choose(k, s, depth, banned.get(turn));
      if (d.forced()) forced++;
      String slot = "_gf3_r" + (turn % 4);
      player.saveState(slot, "tmp gorsia v3 round");
      Map<String, Object> r = player.battleAction(GorsiaPlanner.cmdKind(d.cmd()), GorsiaPlanner.cmdArg(d.cmd()));
      actions++;
      int heroHp = r.get("hero_hp") instanceof Number n ? n.intValue() : world.hero().hp();
      String line = String.format("T%03d %-12s | K hp %d->%d mp %d->%d | G hp %d->%d mp %d form %02X mask %02X | P3=%d MH=%d H=%d M=%d",
          turn, d.describe(), s.hp, heroHp, s.mp, world.hero().mp(), (int) Math.round(s.gHp), r16(0x7E1E84), r16(0x7E1E88),
          r8(0x7E1E81), r8(0x7E1E98), world.hero().bagCount(ITEM_POTN3), world.hero().bagCount(ITEM_MHERB2),
          world.hero().bagCount(ITEM_HARP), world.hero().bagCount(ITEM_MIRROR));
      b.log(line);
      ctx.log(line);
      if (heroHp <= 0 || world.hero().hp() <= 0 || (!Boolean.TRUE.equals(r.get("ok")) && world.battle().isActive())) {
        reloads++;
        b.log(String.format("  Kamil down / action failed -> reload round %d (reload %d/%d), ban %s", turn, reloads,
            maxReloads, GorsiaPlanner.cmdName(d.cmd())));
        if (reloads > maxReloads) {
          reason = "reload budget exhausted";
          break;
        }
        player.loadState(slot);
        banned.computeIfAbsent(turn, x -> new HashSet<>()).add(d.cmd());
        if (banned.get(turn).size() >= 6 && turn > 0) {
          banned.remove(turn);
          turn--;
          player.loadState("_gf3_r" + (turn % 4));
        }
        continue;
      }
      if (!Boolean.TRUE.equals(r.get("battle_active"))) break;
      turn++;
    }
    boolean battleOver = !world.battle().isActive();
    boolean won = world.hero().hp() > 0 && (r16(0x7E1E84) == 0 || battleOver);
    if (!won && reason == null) reason = turn >= maxTurns ? "turn cap" : "battle not won";
    Map<String, Object> res = b.result(won, won ? null : reason);
    res.put("won", won);
    res.put("rounds", turn + (battleOver ? 1 : 0));
    res.put("actions", actions);
    res.put("reloads", reloads);
    res.put("forced_risks", forced);
    res.put("gorsia_hp", r16(0x7E1E84));
    res.put("battle_mode", world.battle().battleMode());
    res.put("hero", world.hero().toMap());
    return res;
  }

  // ------------------------------------------------------------------------------------------
  // tune_gorsia_seed
  // ------------------------------------------------------------------------------------------

  /** Cycle offset of {@code p} from {@code p0} along PRNG-2 (cycle length 16384), or -1. */
  static int cycleOffset(int p0, int p) {
    int q = p0;
    for (int i = 0; i < 16400; i++) {
      if (q == p) return i;
      q = GorsiaModel.p2Next(q);
    }
    return -1;
  }

  /**
   * Tunes PRNG-2 (Gorsia's script seed) near his door: walk laps until a random battle starts, use B Aglty once and
   * Defend (HEAL 3 below 45%) while watching p2 after every round, and escape as soon as p2 is worst-case setup-safe
   * for the current build (save before the escape; a failed escape is reloaded). Then walk back to the door
   * ({@code doorX, doorY}), field-heal, optionally drink MHerb 2 up to {@code mpTarget}, and verify p2 is unchanged and
   * still setup-safe. p2 is static on the field, so it is preserved on the way back unless another battle starts.
   */
  public Map<String, Object> tuneSeed(int doorX, int doorY, int maxBattles, int maxLaps, int window, int mpTarget,
      int maxSeconds) {
    Budget b = new Budget(maxSeconds);
    FieldUi ui = player.ui;
    if (world.battle().isActive()) return b.result(false, "start outside battle (at Gorsia's door)");
    ui.closeMenus();
    int p0 = world.battle().prng2();
    b.log(String.format("start p2 %04X at %s", p0, world.location().summary()));
    if (setupSafe(p0, world.hero().maxHp(), world.hero().mp())) b.log("current p2 is already setup-safe");
    player.saveState("_tune_base", "tmp tune base");
    for (int lapset = 0; lapset < maxBattles; lapset++) {
      if (b.expired()) break;
      player.loadState("_tune_base");
      if (lapset > 0) player.step("-*" + (13 * lapset));
      boolean started = false;
      for (int lap = 0; lap < maxLaps && !started; lap++) {
        player.stepUntil("Down*48, -*2, Up*48, -*2", "sys.battle_mode == 2 || sys.battle_mode == 5");
        started = world.battle().isActive();
      }
      if (!started) {
        b.log("no battle in " + maxLaps + " laps");
        continue;
      }
      ctx.call("sylph_run_until", Map.of("until", "battle.menu_closed == 0", "max_frames", 1500, "timeline", "-*4"));
      player.step("-*40");
      b.log("battle " + lapset + ": " + world.battle().enemies().stream().map(e -> e.displayName()).toList()
          + String.format(" p2 %04X (offset %d)", world.battle().prng2(), cycleOffset(p0, world.battle().prng2())));
      boolean usedAgility = false;
      for (int rnd = 0; rnd < 80; rnd++) {
        ctx.checkCancelled();
        if (b.expired()) break;
        if (!world.battle().isActive()) {
          b.log("battle ended by itself");
          break;
        }
        int p = world.battle().prng2();
        int off = cycleOffset(p0, p);
        if (setupSafe(p, world.hero().maxHp(), world.hero().mp())) {
          player.saveState("_t2_esc", "tmp tune escape");
          player.battleAction("escape", 0);
          player.stepUntil("-*4, (A*4, -*30)*10", "sys.battle_mode == 0");
          player.step("-*30");
          if (world.battle().battleMode() == 0 && world.battle().prng2() == p) {
            b.log(String.format("escaped with p2 %04X (offset %d) hp %d mp %d", p, off, world.hero().hp(), world.hero().mp()));
            Map<String, Object> back = backToDoor(p, doorX, doorY, mpTarget, b);
            if (Boolean.TRUE.equals(back.get("ok"))) return back;
            b.log("back to door failed: " + back.get("reason"));
            break;
          }
          b.log(String.format("escape failed (bm %d, p2 %04X); reload and Defend", world.battle().battleMode(), world.battle().prng2()));
          player.loadState("_t2_esc");
        }
        String kind = "defend";
        int arg = 0;
        if (!usedAgility && (world.hero().statusBits() & 0x10) == 0 && world.hero().bagCount(ITEM_BAGLTY) > 0) {
          kind = "item";
          arg = ITEM_BAGLTY;
          usedAgility = true;
        } else if (world.hero().hp() < world.hero().maxHp() * 45 / 100 && world.hero().mp() >= 34) {
          kind = "spell";
          arg = 0x1A;
        }
        Map<String, Object> r = player.battleAction(kind, arg);
        int p2n = world.battle().prng2();
        b.log(String.format("  r%02d %-6s p2 %04X -> %04X (offset %d -> %d) hp %d", rnd, kind, p, p2n, off,
            cycleOffset(p0, p2n), world.hero().hp()));
        if (world.hero().hp() <= 0) return b.result(false, "Kamil fell while tuning");
        if (cycleOffset(p0, p2n) > window) {
          b.log("overshot the search window");
          break;
        }
      }
    }
    player.loadState("_tune_base");
    return b.result(false, "no setup-safe seed reached within " + maxBattles + " battles (state restored)");
  }

  private Map<String, Object> backToDoor(int p, int doorX, int doorY, int mpTarget, Budget b) {
    player.ratchetDungeonTo(doorX, doorY, false);
    if (world.battle().isActive()) return b.result(false, "battle on the way back (p2 moved)");
    if (world.hero().hp() < world.hero().maxHp()) {
      Map<String, Object> h = player.autoFieldHeal(false);
      b.log("field heal -> hp " + world.hero().hp() + " mp " + world.hero().mp() + " ok=" + h.get("ok"));
    }
    FieldUi ui = player.ui;
    for (int k = 0; k < 9 && mpTarget > 0 && world.hero().mp() < Math.min(mpTarget, world.hero().maxMp() - 30)
        && world.hero().bagCount(ITEM_MHERB2) > 0; k++) {
      Map<String, Object> u = ui.useFieldItem(ITEM_MHERB2);
      b.log("MHerb 2 -> mp " + world.hero().mp() + " ok=" + u.get("ok"));
      if (!Boolean.TRUE.equals(u.get("ok"))) break;
    }
    int now = world.battle().prng2();
    boolean safe = now == p && setupSafe(now, world.hero().hp(), world.hero().mp());
    Map<String, Object> res = b.result(safe, safe ? null
        : (now != p ? String.format("p2 changed %04X -> %04X", p, now) : "not setup-safe with the current HP/MP"));
    res.put("p2", String.format("%04X", now));
    res.put("x", world.location().pixelX());
    res.put("y", world.location().pixelY());
    res.put("hero", world.hero().toMap());
    return res;
  }
}
