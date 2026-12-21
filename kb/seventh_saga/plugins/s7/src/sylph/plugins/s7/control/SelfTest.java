package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.plugin.PluginContext;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.MonsterDef;
import sylph.plugins.s7.state.GameWorld;

/**
 * Scenario self-test: saves the live state to {@code tmp:selftest_live}, runs quick checks from the late-game
 * checkpoints, restores the live state and reports pass/fail per check (with details and timings).
 */
public final class SelfTest {

  public static final List<String> ALL_CHECKS = List.of(
      "catalog", "shop_buy", "shop_sell", "equip_buy", "field_heal_overworld", "field_heal_dungeon", "grind", "gorsia");

  private final PlayerController player;
  private final Locations locations;
  private final GorsiaDriver gorsia;
  private final PluginContext ctx;
  private final GameWorld world;
  private final RomCatalog catalog;

  public SelfTest(PlayerController player, Locations locations, GorsiaDriver gorsia) {
    this.player = player;
    this.locations = locations;
    this.gorsia = gorsia;
    this.ctx = player.ctx();
    this.world = player.world();
    this.catalog = world.catalog();
  }

  private void load(String slot) {
    ctx.call("sylph_state", Map.of("op", "load", "slot", slot));
    player.step("-*2");
  }

  public Map<String, Object> run(List<String> checks, int maxSeconds) {
    Budget total = new Budget(maxSeconds);
    List<Map<String, Object>> results = new ArrayList<>();
    ctx.call("sylph_state", Map.of("op", "save", "slot", "tmp:selftest_live", "title", "selftest live state"));
    int passed = 0;
    try {
      for (String c : checks) {
        ctx.checkCancelled();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("check", c);
        if (total.expired()) {
          r.put("pass", false);
          r.put("detail", "skipped: selftest time budget exhausted");
          results.add(r);
          continue;
        }
        Budget b = new Budget(Math.max(60, maxSeconds));
        try {
          Map<String, Object> d = runOne(c, b);
          boolean pass = Boolean.TRUE.equals(d.remove("pass"));
          r.put("pass", pass);
          r.putAll(d);
        } catch (sylph.plugin.PluginCancelledException e) {
          throw e;
        } catch (Exception e) {
          r.put("pass", false);
          r.put("detail", "exception: " + e);
        }
        r.put("seconds", b.seconds());
        if (Boolean.TRUE.equals(r.get("pass"))) passed++;
        ctx.log("selftest " + c + ": " + (Boolean.TRUE.equals(r.get("pass")) ? "PASS" : "FAIL") + " " + r.get("detail"));
        results.add(r);
      }
    } finally {
      ctx.call("sylph_state", Map.of("op", "load", "slot", "tmp:selftest_live"));
    }
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("ok", passed == checks.size());
    res.put("passed", passed);
    res.put("total", checks.size());
    res.put("seconds", total.seconds());
    res.put("results", results);
    res.put("restored", "tmp:selftest_live");
    return res;
  }

  private Map<String, Object> runOne(String check, Budget b) {
    return switch (check) {
      case "catalog" -> catalog();
      case "shop_buy" -> shopBuy(b);
      case "shop_sell" -> shopSell(b);
      case "equip_buy" -> equipBuy(b);
      case "field_heal_overworld" -> healOverworld();
      case "field_heal_dungeon" -> healDungeon(b);
      case "grind" -> grind(b);
      case "gorsia" -> gorsiaFight();
      default -> Map.of("pass", false, "detail", "unknown check");
    };
  }

  private static Map<String, Object> out(boolean pass, String detail) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("pass", pass);
    m.put("detail", detail);
    return m;
  }

  private Map<String, Object> catalog() {
    List<String> bad = new ArrayList<>();
    String[][] want = {{"47", "serpint"}, {"57", "dogun"}, {"18", "crab"}, {"28", "gorsia"}};
    for (String[] w : want) {
      MonsterDef m = catalog.monsterByBattleId(Integer.parseInt(w[0], 16));
      if (m == null || !m.name().toLowerCase().contains(w[1])) bad.add("0x" + w[0] + "=" + (m == null ? "null" : m.name()));
    }
    MonsterDef g = catalog.monsterByBattleId(0x28);
    if (g == null || g.hp() != 4000 || g.power() != 600 || g.guard() != 1400) bad.add("Gorsia stats");
    MonsterDef serp = catalog.monsterByBattleId(0x47);
    if (serp == null || serp.gold() != 670 || serp.exp() != 670 * 564 / 256) bad.add("Serpint gold/exp");
    if (catalog.spell(0x1A).mpCost() != 34 || !catalog.spell(0x1A).name().contains("HEAL")) bad.add("HEAL 3 MP");
    if (catalog.spell(0x02).power() != 70) bad.add("FIRE 2 power");
    if (catalog.spell(0x04).element() != RomCatalog.ELEM_ICE) bad.add("ICE 2 element");
    if (catalog.item(0xBF).statBonus() != 56 || catalog.item(0xBF).price() != 51000) bad.add("Immo shield");
    if (catalog.item(0x71).statBonus() != 100) bad.add("Vict attack");
    if (catalog.item(0x96).kind() != RomCatalog.ItemKind.WEAPON) bad.add("0x96 kind");
    RomCatalog.ShopDef s = catalog.shop(33);
    if (s == null || s.listIndexOf(0x29) != 3 || s.listIndexOf(0xBF) != 4 || s.innPrice() != 2) bad.add("airship shop table");
    return out(bad.isEmpty(), bad.isEmpty() ? "monsters 0x47/0x57/0x18/0x28, spells, items, shop #33 OK" : "mismatch: " + bad);
  }

  private Map<String, Object> shopBuy(Budget b) {
    load("19h_final_prep");
    int g0 = world.hero().gold();
    int c0 = world.hero().bagCount(0x14);
    Map<String, Object> r = locations.buyMany(Locations.AIRSHIP, Map.of(0x14, 1), false, true, "fight", b);
    int g1 = world.hero().gold();
    int c1 = world.hero().bagCount(0x14);
    boolean pass = c1 == c0 + 1 && g1 == g0 - 1200;
    Map<String, Object> m = out(pass, String.format("M Water %d->%d gold %d->%d (first call)", c0, c1, g0, g1));
    m.put("result", r);
    return m;
  }

  private Map<String, Object> shopSell(Budget b) {
    load("19h_final_prep");
    Map<String, Object> go = locations.gotoSpot(Locations.AIRSHIP, "item", "fight", b);
    if (!Boolean.TRUE.equals(go.get("ok"))) return out(false, "goto item clerk: " + go.get("reason"));
    int g0 = world.hero().gold();
    int c0 = world.hero().bagCount(0x44);
    Map<String, Object> r = player.ui.shop("sell", 0x44, 1, 0, "Up", true, b);
    int g1 = world.hero().gold();
    int c1 = world.hero().bagCount(0x44);
    boolean pass = c1 == c0 - 1 && g1 == g0 + 250;
    Map<String, Object> m = out(pass, String.format("sold Harp %d->%d gold %d->%d (first call)", c0, c1, g0, g1));
    m.put("result", r);
    return m;
  }

  private Map<String, Object> equipBuy(Budget b) {
    load("19g_lv64");
    int s0 = world.hero().equipSlot(0x14);
    Map<String, Object> r = locations.buyMany(Locations.AIRSHIP, Map.of(0xBF, 1), true, true, "fight", b);
    int s1 = world.hero().equipSlot(0x14);
    // battles on the way pay gold, so compare the purchase's own before/after
    int paid = -1;
    if (r.get("purchases") instanceof List<?> ps && !ps.isEmpty() && ps.get(0) instanceof Map<?, ?> p0
        && p0.get("gold_before") instanceof Number gb && p0.get("gold_after") instanceof Number ga) {
      paid = gb.intValue() - ga.intValue();
    }
    boolean pass = s1 == 0xBF && paid == 46000;
    Map<String, Object> m = out(pass, String.format("shield 0x%02X->0x%02X paid %d (expected 46000 = 51000 - Amulet trade-in)",
        s0, s1, paid));
    m.put("result", r);
    return m;
  }

  private Map<String, Object> healOverworld() {
    load("19g_lv64");
    int hp0 = world.hero().hp();
    int mp0 = world.hero().mp();
    Map<String, Object> r = player.autoFieldHeal(false);
    int hp1 = world.hero().hp();
    int mp1 = world.hero().mp();
    boolean pass = world.location().isOverworld() && hp1 > hp0 && mp1 < mp0;
    Map<String, Object> m = out(pass, String.format("overworld HP %d->%d MP %d->%d", hp0, hp1, mp0, mp1));
    m.put("result", r);
    return m;
  }

  private Map<String, Object> healDungeon(Budget b) {
    load("19i_before_gorsia");
    List<String> notes = new ArrayList<>();
    // Fight roaming fortress monsters (F.Night) until Kamil has taken damage (max 4 battles).
    for (int fight = 0; fight < 4 && world.hero().hp() >= world.hero().maxHp() && !b.expired(); fight++) {
      for (int lap = 0; lap < 30 && !world.battle().isActive(); lap++) {
        player.stepUntil("Down*32, -*2, Up*32, -*2", "sys.battle_mode == 2 || sys.battle_mode == 5");
      }
      if (!world.battle().isActive()) break;
      Map<String, Object> f = player.fightWithRecovery(false, 40);
      notes.add("battle " + fight + ": " + (Boolean.TRUE.equals(f.get("ok")) ? "ok" : f.get("reason")) + " hp " + world.hero().hp());
      player.stepUntil("-*120", "sys.battle_mode == 0");
    }
    if (!world.location().isDungeon()) return out(false, "not in the dungeon after the battle: " + world.location().summary());
    int hp0 = world.hero().hp();
    int mp0 = world.hero().mp();
    if (hp0 >= world.hero().maxHp()) return out(false, "Kamil took no damage; cannot verify a dungeon heal " + notes);
    int spell = world.hero().maxHp() - hp0 >= 140 && mp0 >= 34 ? 0x1A : 0x19;
    Map<String, Object> r = player.ui.castFieldSpell(spell);
    int hp1 = world.hero().hp();
    int mp1 = world.hero().mp();
    boolean pass = hp1 > hp0 && mp1 < mp0 && world.location().isDungeon();
    Map<String, Object> m = out(pass, String.format("dungeon %s HP %d->%d MP %d->%d %s", catalog.spell(spell).name(), hp0, hp1, mp0, mp1, notes));
    m.put("result", r);
    return m;
  }

  private Map<String, Object> grind(Budget b) {
    load("19f_grind_start");
    // 19f_grind_start stands on the airship entrance tile: walk to the grind spot (tile 86,140) first.
    Map<String, Object> t = player.travelOverworldFast(86 * 32, 140 * 32, "reroll", 60, 0, true, b);
    if (!world.location().isOverworld() || world.battle().isActive()) {
      return out(false, "travel to the grind spot failed: " + t.get("reason") + " at " + world.location().summary());
    }
    // Lv 44 filter from grind_loop.py: singles only, no K.Night / Reaper / S.Demon / F.Witch.
    Map<String, Object> r = player.grindBattles(2, 420, true, 0, 1, java.util.Set.of(0x52, 0x0F, 0x42, 0x54), 16, 1);
    int won = ((Number) r.get("won")).intValue();
    int fled = ((Number) r.get("fled")).intValue();
    String stop = String.valueOf(r.get("stop_reason"));
    boolean pass = won + fled >= 2 && !stop.startsWith("unrecoverable") && world.hero().hp() > 0;
    Map<String, Object> m = out(pass, String.format("travel legs=%s rerolled=%s battles=%s; grind won %d fled %d reloads %s exp+%s stop=%s",
        t.get("legs"), t.get("rerolled_legs"), t.get("battles"), won, fled, r.get("reloads"), r.get("exp_gained"), stop));
    m.put("recent", r.get("recent"));
    return m;
  }

  private Map<String, Object> gorsiaFight() {
    load("19l_gorsia_battle_start");
    Map<String, Object> r = gorsia.fight(3, 200, 30, 1500);
    boolean pass = Boolean.TRUE.equals(r.get("won"));
    Map<String, Object> m = out(pass, String.format("won=%s rounds=%s reloads=%s forced=%s Kamil HP %s", r.get("won"),
        r.get("rounds"), r.get("reloads"), r.get("forced_risks"), world.hero().hp()));
    List<?> log = (List<?>) r.get("log");
    if (log != null) m.put("log_tail", log.subList(Math.max(0, log.size() - 8), log.size()));
    if (!pass) m.put("reason", r.get("reason"));
    return m;
  }
}
