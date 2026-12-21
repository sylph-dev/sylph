package sylph.plugins.s7.control;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.plugin.PluginContext;
import sylph.plugin.SimRequest;
import sylph.plugin.SimResult;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.DescriptorEntry;
import sylph.plugins.s7.rom.RomCatalog.DungeonLeg;
import sylph.plugins.s7.rom.RomCatalog.ItemDef;
import sylph.plugins.s7.rom.RomCatalog.RoomMap;
import sylph.plugins.s7.rom.RomCatalog.SpellDef;
import sylph.plugins.s7.rom.RomCatalog.TownDef;
import sylph.plugins.s7.state.GameWorld;
import sylph.plugins.s7.state.GameWorld.EnemyCombatant;

/**
 * Object-Oriented Player & Interaction Controller for The 7th Saga.
 *
 * <p>Translates high-level game intents (warping to a named town, equipping an item, buying from a
 * shop, routing through a multi-floor dungeon, or fighting a boss with domain-aware spell/item
 * selection) into deterministic controller timelines executed in-process via {@link PluginContext}.
 */
public final class PlayerController {

  private static final String BATTLE_TURN_UNTIL =
      "battle.menu_closed == 0 || (enemy0.hp == 0 && enemy1.hp == 0 && enemy2_real.hp == 0) || sys.battle_mode == 0 || hero.hp == 0";
  private static final String BATTLE_END_UNTIL =
      "(enemy0.hp == 0 && enemy1.hp == 0 && enemy2_real.hp == 0) || sys.battle_mode == 0 || hero.hp == 0";

  private final PluginContext ctx;
  private final GameWorld world;
  private final RomCatalog catalog;
  /** RAM-verified field UI (menus, talk, shops, inns, field spells/items). */
  public final FieldUi ui;

  public PlayerController(PluginContext ctx, GameWorld world) {
    this.ctx = ctx;
    this.world = world;
    this.catalog = world.catalog();
    this.ui = new FieldUi(ctx, world);
  }

  public PluginContext ctx() {
    return ctx;
  }

  public GameWorld world() {
    return world;
  }

  public void step(String timeline) {
    ctx.checkCancelled();
    Budget.checkDeadline();
    ctx.call("sylph_step", Map.of("timeline", timeline));
  }

  public void stepUntil(String timeline, String until) {
    ctx.checkCancelled();
    Budget.checkDeadline();
    ctx.call("sylph_step", Map.of("timeline", timeline, "until", until));
  }

  /** Scratch slots ("_name") live in memory as Sylph "tmp:name" slots (no disk clutter, faster). */
  public static String slotName(String slot) {
    return slot.startsWith("_") ? "tmp:" + slot.substring(1) : slot;
  }

  public void saveState(String slot, String title) {
    ctx.checkCancelled();
    ctx.call("sylph_state", Map.of("op", "save", "slot", slotName(slot), "title", title));
  }

  public void loadState(String slot) {
    ctx.checkCancelled();
    ctx.call("sylph_state", Map.of("op", "load", "slot", slotName(slot)));
  }

  public Map<String, Object> saveClean(String slot, String title, String description) {
    closeOpenDialogueOrMenu();
    if (ctx.tainted()) {
      throw new IllegalStateException("Refusing to save tainted state to " + slot);
    }
    return ctx.call("sylph_state", Map.of(
        "op", "save",
        "slot", slot,
        "title", title,
        "description", description != null ? description : "",
        "tags", "playthrough"));
  }

  // ------------------------------------------------------------------------------------------
  // Field Menus, Warping, Equipment, Healing & Shops
  // ------------------------------------------------------------------------------------------

  public void closeOpenDialogueOrMenu() {
    int gm = world.location().gameMode();
    if ((gm == 3 || gm == 4 || gm == 5) && world.battle().battleMode() == 1) {
      // B first (declines Yes/No prompts instead of accepting them); FieldUi falls back to A for messages.
      ui.closeMenus();
    }
  }

  public Map<String, Object> alignToGrid32() {
    for (int att = 0; att < 4; att++) {
      if (world.battle().battleMode() != 0) break;
      int cx = world.location().pixelX(), cy = world.location().pixelY();
      int rx = cx % 32, ry = cy % 32;
      if (rx == 0 && ry == 0) break;
      if (att > 0) stepUntil("-*65", "sys.battle_mode == 2");
      if (rx != 0) {
        String d = (att < 2) ? (rx <= 16 ? "Left" : "Right") : (rx <= 16 ? "Right" : "Left");
        int n = "Left".equals(d) ? (rx / 2) : ((32 - rx) / 2);
        if (n > 0) stepUntil(d + "*" + n + ", -*2", "sys.battle_mode == 2");
      }
      ry = world.location().pixelY() % 32;
      if (ry != 0) {
        String d = (att < 2) ? (ry <= 16 ? "Up" : "Down") : (ry <= 16 ? "Down" : "Up");
        int n = "Up".equals(d) ? (ry / 2) : ((32 - ry) / 2);
        if (n > 0) stepUntil(d + "*" + n + ", -*2", "sys.battle_mode == 2");
      }
    }
    return Map.of("x", world.location().pixelX(), "y", world.location().pixelY());
  }

  public Map<String, Object> warpToTown(String townNameOrId) {
    TownDef target = catalog.findTown(townNameOrId);
    if (target == null) {
      throw new IllegalArgumentException("Unknown town: " + townNameOrId);
    }
    int townIdx = world.location().findVisitedTownIndex(target.id());
    if (townIdx < 0) {
      return Map.of("warped", false, "reason", "Town not yet in visited warp list ($7E:50E0)", "town", target.name());
    }
    closeOpenDialogueOrMenu();
    int startBank = world.location().headerBank();
    int startOff = world.location().headerOffset();
    windRuneWarpByIndex(townIdx);
    if (world.battle().battleMode() != 0
        || (world.location().headerBank() == startBank
            && world.location().headerOffset() == startOff
            && startOff != target.overworldHeader())) {
      closeOpenDialogueOrMenu();
      if (world.location().isDungeon()) {
        exitDungeonFast();
        step("-*60");
      } else if (world.location().isTown()) {
        exitCurrentRoom();
        step("-*60");
      }
      townIdx = world.location().findVisitedTownIndex(target.id());
      windRuneWarpByIndex(townIdx);
    }
    boolean ok = world.location().headerBank() == 0xC5
        && (target.overworldHeader() == 0 || world.location().headerOffset() == target.overworldHeader());
    return Map.of(
        "warped", ok,
        "town", target.name(),
        "location", world.location().summary(),
        "x", world.location().pixelX(),
        "y", world.location().pixelY());
  }

  private void windRuneWarpByIndex(int townIdx) {
    closeOpenDialogueOrMenu();
    boolean isOw = world.location().isOverworld();
    String mNav = isOw ? "Down*3, -*16, " : "Down*3, -*16, Down*3, -*16, ";
    int wrIdx = world.hero().findBagIndex(0x5E);
    if (wrIdx < 0) throw new IllegalStateException("Missing Wind Rune (0x5E) in inventory");
    String wrDn = "Down*3, -*14, ".repeat(wrIdx);
    String tDn = townIdx < 0 ? "Up*3, -*16, ".repeat(-townIdx) : "Down*3, -*16, ".repeat(townIdx);
    step("-*24, A*4, -*32, " + mNav + "A*4, -*45, " + wrDn + "A*4, -*55, " + tDn + "A*4, -*380");
  }

  public Map<String, Object> equipItem(String itemNameOrId) {
    ItemDef item = catalog.findItem(itemNameOrId);
    if (item == null) throw new IllegalArgumentException("Unknown item: " + itemNameOrId);
    closeOpenDialogueOrMenu();
    for (String subDn : List.of("", "Down*3, -*12, ", "Down*3, -*12, Down*3, -*12, ")) {
      if (world.hero().isEquipped(item.id())) break;
      int bagIdx = world.hero().findBagIndex(item.id());
      if (bagIdx < 0) break;
      boolean isOw = world.location().isOverworld();
      String mNav = isOw ? "Down*3, -*14, " : "Down*3, -*12, Down*3, -*12, ";
      String rst = "Up*3, -*10, ".repeat(22);
      String dn = "Down*3, -*14, ".repeat(bagIdx);
      step("-*20, A*4, -*28, " + mNav + "A*4, -*42, " + rst + dn + "A*4, -*32, " + subDn + "A*4, -*70, (B*4, -*25)*4, -*20");
    }
    return Map.of("equipped", world.hero().isEquipped(item.id()), "item", item.name(), "hero", world.hero().toMap());
  }

  /**
   * Field healing with RAM-verified menus (2026-11-16 v3). Cures poison (PURIFY, else Antid), then heals until HP is
   * at least 88% of max: HEAL 3 when >= 140 HP are missing, else HEAL 2 / HEAL 1; with {@code preserveMp} (or no MP)
   * potions are used instead. Drinks an MHerb when HEAL 3 is needed but MP is short. Returns
   * {ok, actions, hp/mp before/after, hero}.
   */
  public Map<String, Object> autoFieldHeal(boolean preserveMp) {
    Map<String, Object> res = new LinkedHashMap<>();
    List<Object> actions = new ArrayList<>();
    res.put("hp_before", world.hero().hp());
    res.put("mp_before", world.hero().mp());
    closeOpenDialogueOrMenu();
    if (!ui.inBattle() && world.hero().isPoisoned()) {
      Map<String, Object> r = ui.castFieldSpell(0x2D);
      actions.add(r);
      if (!Boolean.TRUE.equals(r.get("ok")) && world.hero().bagCount(0x13) > 0) actions.add(ui.useFieldItem(0x13));
    }
    boolean anyFail = false;
    for (int i = 0; i < 5; i++) {
      ctx.checkCancelled();
      if (ui.inBattle() || world.hero().hp() >= (world.hero().maxHp() * 88) / 100) break;
      int missing = world.hero().maxHp() - world.hero().hp();
      boolean sealed = world.flags().isMagicSealed();
      Map<String, Object> r = null;
      if (!preserveMp && !sealed) {
        if (missing >= 140 && world.hero().mp() < 34 && world.hero().findSpellIndex(SPELL_HEAL3) >= 0) {
          for (int mid : new int[] {ITEM_MHERB2, 0x11}) {
            if (world.hero().bagCount(mid) > 0) {
              actions.add(ui.useFieldItem(mid));
              break;
            }
          }
        }
        int spell = 0;
        if (missing >= 140 && world.hero().mp() >= 34 && world.hero().findSpellIndex(SPELL_HEAL3) >= 0) spell = SPELL_HEAL3;
        else if (world.hero().mp() >= 18 && world.hero().findSpellIndex(SPELL_HEAL2) >= 0) spell = SPELL_HEAL2;
        else if (world.hero().mp() >= 4 && world.hero().findSpellIndex(0x18) >= 0) spell = 0x18;
        if (spell != 0) r = ui.castFieldSpell(spell);
      }
      if (r == null || !Boolean.TRUE.equals(r.get("ok"))) {
        if (r != null) actions.add(r);
        int pot = 0;
        for (int pid : missing >= 150 ? new int[] {0x0D, 0x0C, 0x0B} : new int[] {0x0C, 0x0D, 0x0B}) {
          if (world.hero().bagCount(pid) > 0) {
            pot = pid;
            break;
          }
        }
        if (pot == 0) break;
        r = ui.useFieldItem(pot);
      }
      actions.add(r);
      if (!Boolean.TRUE.equals(r.get("ok"))) {
        anyFail = true;
        break;
      }
    }
    res.put("ok", !anyFail && (ui.inBattle() || world.hero().hp() >= (world.hero().maxHp() * 88) / 100));
    res.put("actions", actions);
    res.put("hp_after", world.hero().hp());
    res.put("mp_after", world.hero().mp());
    res.put("hero", world.hero().toMap());
    return res;
  }

  public Map<String, Object> searchTile(String facingDir) {
    closeOpenDialogueOrMenu();
    Map<String, Object> res = new LinkedHashMap<>();
    if (world.location().isOverworld()) {
      res.put("ok", false);
      res.put("reason", "the overworld menu has no Search (Magic/Item/Status only)");
      return res;
    }
    if (facingDir != null && !facingDir.isBlank()) step("-*6, " + facingDir + "*4, -*10");
    boolean ok = ui.openFieldMenu() && ui.menuCursorTo(FieldUi.RAM_MENU_CURSOR, 4, 5, 8);
    if (ok) {
      step("-*2, A*4, -*90");
      for (int k = 0; k < 8 && world.battle().battleMode() == 1; k++) {
        ui.waitText(150);
        stepUntil("-*2, A*4, -*30", "sys.battle_mode != 1");
      }
    }
    ui.closeMenus();
    res.put("ok", ok);
    res.put("hero", world.hero().toMap());
    res.put("flags", world.flags().activeSummary());
    return res;
  }

  public void exitDungeonFast() {
    if (!world.location().isTown() && !world.location().isDungeon()) return;
    int exitSpIdx = world.hero().findSpellIndex(0x1F);
    if (exitSpIdx >= 0 && world.hero().mp() >= 30) {
      String dn = "Down*3, -*12, ".repeat(exitSpIdx);
      step("-*18, A*4, -*22, Down*3, -*12, A*4, -*28, " + dn + "A*4, -*220, (B*4, -*25)*3, -*18");
      return;
    }
    int exIdx = world.hero().findBagIndex(0x01);
    if (exIdx >= 0) {
      String dn = "Down*3, -*12, ".repeat(exIdx);
      step("-*18, A*4, -*24, Down*3, -*12, Down*3, -*12, A*4, -*38, " + dn + "A*4, -*28, A*4, -*220, (B*4, -*25)*3, -*18");
    }
  }

  public void exitCurrentRoom() {
    if (!world.location().isTown()) return;
    RoomMap rm = catalog.inspectRoom(world.location().headerBank(), world.location().headerOffset());
    DescriptorEntry lastExit = null;
    for (DescriptorEntry e : rm.entries()) {
      if (e.isExitDoor()) lastExit = e;
    }
    if (lastExit != null) {
      enterDoor(lastExit.pixelX(), lastExit.pixelY(), null, true);
    }
  }

  // ------------------------------------------------------------------------------------------
  // Interior, Dungeon & Overworld Navigation
  // ------------------------------------------------------------------------------------------

  public static String compressDirs(List<String> dirs, int framesPerStep) {
    if (dirs == null || dirs.isEmpty()) return "";
    List<String> segs = new ArrayList<>();
    String cur = dirs.get(0);
    int cnt = 1;
    for (int i = 1; i < dirs.size(); i++) {
      String d = dirs.get(i);
      if (d.equals(cur)) {
        cnt++;
      } else {
        segs.add(cur + "*" + (cnt * framesPerStep - 2) + ", -*3");
        cur = d;
        cnt = 1;
      }
    }
    segs.add(cur + "*" + (cnt * framesPerStep - 2) + ", -*3");
    return String.join(", ", segs);
  }

  private Set<Long> buildInteriorBlocked(int goalPx, int goalPy, boolean avoidNpcs, boolean avoidDoors) {
    Set<Long> blocked = new HashSet<>();
    if (avoidNpcs) blocked.addAll(world.location().activeNpcTiles());
    if (world.battle().battleMode() == 0 && world.location().headerBank() >= 0xC0) {
      try {
        RoomMap rm = catalog.inspectRoom(world.location().headerBank(), world.location().headerOffset());
        for (DescriptorEntry e : rm.entries()) {
          if (!world.flags().isSet(GameWorld.StoryFlags.DOROS_SLAIN) && e.op() == 128) {
            blocked.add(RomCatalog.tileKey(e.tileX(), e.tileY()));
          }
          if (avoidDoors && e.isDoorOrWarp() && (e.pixelX() != goalPx || e.pixelY() != goalPy)) {
            blocked.add(RomCatalog.tileKey(e.tileX(), e.tileY()));
          }
        }
      } catch (Exception ignored) {}
    }
    return blocked;
  }

  public List<String> findInteriorPath(int startPx, int startPy, int goalPx, int goalPy, boolean avoidNpcs, boolean avoidDoors, Set<Long> extraBlocked) {
    byte[] raw = world.backend().readWram(0x0790, 20);
    int mw = (raw[0] & 0xFF) | ((raw[1] & 0xFF) << 8);
    int mh = (raw[2] & 0xFF) | ((raw[3] & 0xFF) << 8);
    int p0 = RomCatalog.hirom(raw[6] & 0xFF, (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8));
    int p1 = RomCatalog.hirom(raw[9] & 0xFF, (raw[7] & 0xFF) | ((raw[8] & 0xFF) << 8));
    int p2 = RomCatalog.hirom(raw[12] & 0xFF, (raw[10] & 0xFF) | ((raw[11] & 0xFF) << 8));
    int p3 = RomCatalog.hirom(raw[15] & 0xFF, (raw[13] & 0xFF) | ((raw[14] & 0xFF) << 8));
    Set<Long> blocked = buildInteriorBlocked(goalPx, goalPy, avoidNpcs, avoidDoors);
    if (extraBlocked != null) blocked.addAll(extraBlocked);
    return catalog.mapBfs32(startPx, startPy, goalPx, goalPy, mw, mh, p0, p1, p2, p3, blocked);
  }

  public void walkInteriorTo(int goalPx, int goalPy, boolean avoidNpcs) {
    int stalled = 0;
    long lastPos = -1;
    for (int iter = 0; iter < 200; iter++) {
      ctx.checkCancelled();
      if (world.battle().isDialogueOrMenuOpenInField() && world.location().isTown()) {
        closeOpenDialogueOrMenu();
        continue;
      }
      if (world.battle().battleMode() != 0 && !world.location().isTown()) {
        if (world.battle().battleMode() == 1 || world.battle().battleMode() == 3) {
          stepUntil("-*120", "sys.battle_mode == 2 || sys.battle_mode == 0");
        }
        if (world.battle().battleMode() == 2) {
          step("-*510");
          escapeOrHealLoop(12);
          if (world.battle().battleMode() == 3) stepUntil("-*120", "sys.battle_mode == 0");
          step("-*20");
          autoFieldHeal(false);
        }
        continue;
      }
      alignToGrid32();
      int cx = world.location().pixelX(), cy = world.location().pixelY();
      if (cx == goalPx && cy == goalPy) return;
      long posKey = RomCatalog.tileKey(cx, cy);
      if (posKey == lastPos) {
        stalled++;
        if (stalled >= 1) {
          stepUntil("-*80", "sys.battle_mode == 2");
          stalled = 0;
        }
      } else {
        stalled = 0;
      }
      lastPos = posKey;
      int startBank = world.location().headerBank(), startOff = world.location().headerOffset();
      List<String> path = findInteriorPath(cx, cy, goalPx, goalPy, avoidNpcs, true, null);
      if (path == null) path = findInteriorPath(cx, cy, goalPx, goalPy, false, true, null);
      if (path == null) path = findInteriorPath(cx, cy, goalPx, goalPy, false, false, null);
      if (path == null || path.isEmpty()) {
        throw new IllegalStateException(String.format("No interior path from (%d,%d) to (%d,%d)", cx, cy, goalPx, goalPy));
      }
      int chunkLen = Math.min(path.size(), avoidNpcs ? 6 : 12);
      List<String> chunk = path.subList(0, chunkLen);
      if (path.size() > 2 && world.battle().battleMode() == 0) {
        saveState("_walk_chunk", "tmp walk chunk");
      }
      stepUntil(compressDirs(chunk, 16) + ", -*6", "sys.battle_mode == 2 || game.mode == 3");
      if (world.location().headerBank() != startBank || world.location().headerOffset() != startOff || world.location().isOverworld()) {
        if (path.size() > chunk.size()) {
          loadState("_walk_chunk");
          stepUntil("-*80", "sys.battle_mode == 2");
          continue;
        }
        step("-*75");
        return;
      }
    }
  }

  @SuppressWarnings("unchecked")
  private int simLookaheadSafeSteps(List<String> path, String untilExpr) {
    List<String> lookP = path.subList(0, Math.min(path.size(), 12));
    String tl = compressDirs(lookP, 16) + ", -*36";
    try {
      Map<String, Object> simRes = ctx.call("sylph_sim", Map.of("candidates", List.of(tl), "until", untilExpr));
      if (simRes.get("candidates") instanceof List<?> cands && !cands.isEmpty() && cands.get(0) instanceof Map<?, ?> c0) {
        Object symObj = c0.get("symbols");
        int bMode = 0;
        if (symObj instanceof Map<?, ?> syms && syms.get("sys.battle_mode") instanceof Number n) {
          bMode = n.intValue();
        }
        if (bMode == 0) {
          return Math.min(path.size(), 8);
        }
        int framesRun = (c0.get("frames_run") instanceof Number fn) ? fn.intValue() : 0;
        return Math.min(8, Math.max(0, (framesRun - 64) / 16));
      }
    } catch (Exception ignored) {}
    return Math.min(path.size(), 6);
  }

  public Map<String, Object> ratchetDungeonTo(int goalPx, int goalPy, boolean avoidNpcs) {
    if (world.location().isTown()) {
      walkInteriorTo(goalPx, goalPy, avoidNpcs);
      return Map.of(
          "x", world.location().pixelX(),
          "y", world.location().pixelY(),
          "header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()));
    }
    closeOpenDialogueOrMenu();
    alignToGrid32();
    int startBank = world.location().headerBank(), startOff = world.location().headerOffset();
    String untilExpr = String.format("sys.battle_mode == 2 || game.mode == 3 || map.header_off != %d", startOff);
    Set<Long> badWarpTiles = new HashSet<>();
    int stalled = 0;
    int retries = 0;
    long lastPos = -1;
    int lastSavedX = world.location().pixelX(), lastSavedY = world.location().pixelY();
    List<String> initP = findInteriorPath(lastSavedX, lastSavedY, goalPx, goalPy, avoidNpcs, true, badWarpTiles);
    int bestRem = (initP != null) ? initP.size() : Integer.MAX_VALUE;
    saveState("_ratchet_safe", "tmp dungeon ratchet");
    for (int iter = 0; iter < 400; iter++) {
      ctx.checkCancelled();
      if (world.battle().battleMode() != 0) {
        if (world.battle().battleMode() == 1 || world.battle().battleMode() == 3) {
          stepUntil("-*120", "sys.battle_mode == 2 || sys.battle_mode == 0");
          if (world.battle().battleMode() == 1) {
            closeOpenDialogueOrMenu();
          }
        }
        if (world.battle().battleMode() == 2) {
          step("-*510");
          try {
            escapeOrHealLoop(12, retries % 3);
            if (world.battle().battleMode() == 2 || world.battle().battleMode() == 3) {
              stepUntil("-*240", "sys.battle_mode == 0");
            }
            step("-*20");
            if (world.hero().hp() == 0 || world.battle().battleMode() != 0) {
              throw new IllegalStateException("Still in battle after escape");
            }
            if (world.location().headerBank() == startBank && world.location().headerOffset() == startOff) {
              int ex = (world.location().pixelX() / 32) * 32;
              int ey = (world.location().pixelY() / 32) * 32;
              List<String> pEsc = findInteriorPath(ex, ey, goalPx, goalPy, avoidNpcs, true, badWarpTiles);
              if (pEsc != null && !pEsc.isEmpty()) {
                stepUntil(compressDirs(pEsc.subList(0, Math.min(2, pEsc.size())), 16), untilExpr);
              }
            }
            autoFieldHeal(false);
          } catch (Exception e) {
            retries++;
            loadState("_ratchet_safe");
            List<String> pR = findInteriorPath(lastSavedX, lastSavedY, goalPx, goalPy, avoidNpcs, true, badWarpTiles);
            if (pR != null && !pR.isEmpty()) {
              int wF = 29 * ((retries % 6) + 1);
              int preLen = Math.min(pR.size(), Math.max(1, 5 - (retries % 4)));
              if (retries % 2 == 1) {
                stepUntil("-*" + wF + ", " + compressDirs(pR.subList(0, preLen), 16), untilExpr);
              } else {
                stepUntil(compressDirs(pR.subList(0, preLen), 16) + ", -*" + wF, untilExpr);
              }
            } else {
              stepUntil("-*" + (45 * ((retries % 4) + 1)), untilExpr);
            }
            continue;
          }
        }
      }
      if (world.hero().hp() == 0) {
        retries++;
        loadState("_ratchet_safe");
        stepUntil("-*" + (45 * ((retries % 4) + 1)), untilExpr);
        continue;
      }
      if (world.hero().hp() < (world.hero().maxHp() * 88) / 100 && world.battle().battleMode() == 0) {
        autoFieldHeal(false);
        if (world.battle().battleMode() != 0) continue;
      }
      alignToGrid32();
      if (world.battle().battleMode() != 0) continue;
      if (world.location().isOverworld()
          || world.location().headerBank() != startBank
          || world.location().headerOffset() != startOff) {
        int lx = (int) (lastPos >> 32), ly = (int) lastPos;
        if (lastPos != -1 && (lx != goalPx || ly != goalPy)) {
          retries++;
          loadState("_ratchet_safe");
          stepUntil("-*" + (45 * ((retries % 4) + 1)), untilExpr);
          continue;
        }
        break;
      }
      int hx = world.location().pixelX(), hy = world.location().pixelY();
      if (hx == goalPx && hy == goalPy) {
        saveState("_ratchet_safe", "tmp dungeon ratchet");
        break;
      }
      long posKey = RomCatalog.tileKey(hx, hy);
      if (posKey == lastPos) {
        stalled++;
      } else {
        stalled = 0;
      }
      lastPos = posKey;
      List<String> path = findInteriorPath(hx, hy, goalPx, goalPy, avoidNpcs || stalled >= 1, true, badWarpTiles);
      if (path == null) path = findInteriorPath(hx, hy, goalPx, goalPy, false, true, badWarpTiles);
      if (path == null) path = findInteriorPath(hx, hy, goalPx, goalPy, false, false, null);
      if (path == null || path.isEmpty()) {
        throw new IllegalStateException(String.format("No dungeon path from (%d,%d) to (%d,%d)", hx, hy, goalPx, goalPy));
      }
      if (path.size() < bestRem && world.battle().battleMode() == 0 && world.hero().hp() > 0) {
        bestRem = path.size();
        lastSavedX = hx;
        lastSavedY = hy;
        retries = 0;
        saveState("_ratchet_safe", "tmp dungeon ratchet");
      }
      int safeSteps = simLookaheadSafeSteps(path, untilExpr);
      if (safeSteps > 0) {
        List<String> chunk = path.subList(0, Math.min(path.size(), safeSteps));
        stepUntil(compressDirs(chunk, 16) + ", -*4", untilExpr);
        if (world.location().isOverworld()
            || world.location().headerBank() != startBank
            || world.location().headerOffset() != startOff) {
          if (path.size() > chunk.size()) {
            String d0 = chunk.get(0);
            int wx = hx / 32 + ("Right".equals(d0) ? 1 : ("Left".equals(d0) ? -1 : 0));
            int wy = hy / 32 + ("Down".equals(d0) ? 1 : ("Up".equals(d0) ? -1 : 0));
            badWarpTiles.add(RomCatalog.tileKey(wx, wy));
            loadState("_ratchet_safe");
            continue;
          }
          break;
        }
      } else {
        String bAll = compressDirs(path.subList(0, Math.min(4, path.size())), 16);
        List<String> jukes = List.of(
            "-*15, " + bAll,
            "-*30, " + bAll,
            "-*45, " + bAll,
            "-*75, " + bAll,
            "-*110, " + bAll,
            "-*160, " + bAll,
            "Up*16, -*2",
            "Down*16, -*2",
            "Left*16, -*2",
            "Right*16, -*2",
            "Up*48, -*4",
            "Down*48, -*4",
            "Left*48, -*4",
            "Right*48, -*4");
        String bestJuke = null;
        int bestLen = Integer.MAX_VALUE;
        try {
          List<String> simCands = jukes.stream().map(j -> j + ", -*16").toList();
          Map<String, Object> simRes = ctx.call("sylph_sim", Map.of("candidates", simCands, "until", untilExpr));
          if (simRes.get("candidates") instanceof List<?> cands) {
            for (int i = 0; i < Math.min(jukes.size(), cands.size()); i++) {
              if (cands.get(i) instanceof Map<?, ?> cj && cj.get("symbols") instanceof Map<?, ?> cs) {
                int bm = cs.get("sys.battle_mode") instanceof Number n ? n.intValue() : 2;
                int ho = cs.get("map.header_off") instanceof Number n ? n.intValue() : -1;
                int sx = cs.get("hero.x") instanceof Number n ? (n.intValue() / 32) * 32 : hx;
                int sy = cs.get("hero.y") instanceof Number n ? (n.intValue() / 32) * 32 : hy;
                if (bm != 0 || ho != startOff || (sx == hx && sy == hy)) continue;
                if (sx == goalPx && sy == goalPy) {
                  bestLen = 0;
                  bestJuke = jukes.get(i);
                  break;
                }
                List<String> rp = findInteriorPath(sx, sy, goalPx, goalPy, avoidNpcs, true, badWarpTiles);
                if (rp == null) rp = findInteriorPath(sx, sy, goalPx, goalPy, false, true, badWarpTiles);
                if (rp != null && rp.size() <= path.size() + 2 && rp.size() < bestLen) {
                  bestLen = rp.size();
                  bestJuke = jukes.get(i);
                }
              }
            }
          }
        } catch (Exception ignored) {}
        if (bestJuke != null) {
          stepUntil(bestJuke, untilExpr);
        } else {
          stepUntil(compressDirs(path.subList(0, Math.min(4, path.size())), 16) + ", -*6", untilExpr);
        }
      }
    }
    return Map.of(
        "x", world.location().pixelX(),
        "y", world.location().pixelY(),
        "header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()),
        "hero", world.hero().toMap());
  }

  public Map<String, Object> ratchetToStair(int stairPx, int stairPy, boolean avoidNpcs) {
    closeOpenDialogueOrMenu();
    alignToGrid32();
    List<String> p = findInteriorPath(world.location().pixelX(), world.location().pixelY(), stairPx, stairPy, avoidNpcs, true, null);
    if (p == null) p = findInteriorPath(world.location().pixelX(), world.location().pixelY(), stairPx, stairPy, false, false, null);
    if (p == null || p.isEmpty()) {
      throw new IllegalStateException(String.format("No path to stair (%d,%d)", stairPx, stairPy));
    }
    String lastD = p.get(p.size() - 1);
    int dx = "Left".equals(lastD) ? 32 : ("Right".equals(lastD) ? -32 : 0);
    int dy = "Up".equals(lastD) ? 32 : ("Down".equals(lastD) ? -32 : 0);
    int standX = stairPx + dx, standY = stairPy + dy;
    for (int att = 0; att < 8; att++) {
      int curX = world.location().pixelX(), curY = world.location().pixelY();
      int startOff = world.location().headerOffset();
      List<String> remP = findInteriorPath(curX, curY, stairPx, stairPy, avoidNpcs, true, null);
      if (remP != null && !remP.isEmpty() && remP.size() <= 4) {
        String stepSeq = compressDirs(remP.subList(0, remP.size() - 1), 16)
            + (remP.size() > 1 ? ", " : "")
            + remP.get(remP.size() - 1) + "*18, -*145";
        List<String> stairCands = List.of(
            stepSeq,
            "-*15, " + stepSeq,
            "-*30, " + stepSeq,
            "-*45, " + stepSeq,
            "-*65, " + stepSeq,
            "-*90, " + stepSeq,
            "-*120, " + stepSeq,
            "Up*16, " + stepSeq,
            "Down*16, " + stepSeq,
            "Left*16, " + stepSeq,
            "Right*16, " + stepSeq);
        try {
          Map<String, Object> simRes = ctx.call("sylph_sim", Map.of(
              "candidates", stairCands,
              "until", String.format("sys.battle_mode == 2 || game.mode == 3 || map.header_off != %d", startOff)));
          if (simRes.get("candidates") instanceof List<?> cands) {
            for (int i = 0; i < Math.min(stairCands.size(), cands.size()); i++) {
              if (cands.get(i) instanceof Map<?, ?> cj && cj.get("symbols") instanceof Map<?, ?> cs) {
                int bm = cs.get("sys.battle_mode") instanceof Number n ? n.intValue() : 2;
                int ho = cs.get("map.header_off") instanceof Number n ? n.intValue() : startOff;
                int gm = cs.get("game.mode") instanceof Number n ? n.intValue() : 5;
                if (bm == 0 && (ho != startOff || gm == 3)) {
                  saveState("_stair_safe", "tmp stair safe");
                  stepUntil(stairCands.get(i), "sys.battle_mode == 2");
                  if (world.location().isOverworld() || world.location().headerOffset() != startOff) {
                    return Map.of(
                        "x", world.location().pixelX(),
                        "y", world.location().pixelY(),
                        "game_mode", world.location().gameMode(),
                        "header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()));
                  }
                }
              }
            }
          }
        } catch (Exception e) {
          ctx.log("stair sim err: " + e);
        }
      }
      if (world.location().pixelX() != standX || world.location().pixelY() != standY) {
        ratchetDungeonTo(standX, standY, avoidNpcs);
      }
      startOff = world.location().headerOffset();
      saveState("_stair_safe", "tmp stair safe");
      String wp = att > 0 ? ("-*" + (19 * att) + ", ") : "";
      stepUntil(wp + lastD + "*18, -*145", "sys.battle_mode == 2");
      boolean escapedBattle = false;
      if (world.battle().battleMode() != 0) {
        if (world.battle().battleMode() == 1 || world.battle().battleMode() == 3) {
          stepUntil("-*120", "sys.battle_mode == 2 || sys.battle_mode == 0");
        }
        if (world.battle().battleMode() == 2) {
          step("-*510");
          try {
            escapeOrHealLoop(12, att % 3);
            if (world.battle().battleMode() == 2 || world.battle().battleMode() == 3) {
              stepUntil("-*240", "sys.battle_mode == 0");
            }
            step("-*20");
            autoFieldHeal(false);
            escapedBattle = true;
          } catch (Exception e) {
            loadState("_stair_safe");
            continue;
          }
        }
      }
      if (world.location().isOverworld() || world.location().headerOffset() != startOff) {
        break;
      }
      if (escapedBattle) {
        continue;
      }
      loadState("_stair_safe");
    }
    return Map.of(
        "x", world.location().pixelX(),
        "y", world.location().pixelY(),
        "game_mode", world.location().gameMode(),
        "header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()));
  }

  public Map<String, Object> navigateDungeonToHeader(Set<Integer> goalOffsets) {
    for (int stepIdx = 0; stepIdx < 24; stepIdx++) {
      ctx.checkCancelled();
      if (!world.battle().isActive()) ui.waitMapSettled(240);   // positions update only after the fade
      int curBank = world.location().headerBank(), curOff = world.location().headerOffset();
      if (goalOffsets.contains(curOff)) {
        return Map.of(
            "arrived", true,
            "steps", stepIdx,
            "header", String.format("$%02X:%04X", curBank, curOff),
            "x", world.location().pixelX(),
            "y", world.location().pixelY());
      }
      List<DungeonLeg> route = catalog.solveDungeonRoute(curBank, curOff, world.location().pixelX(), world.location().pixelY(), goalOffsets);
      if (route.isEmpty()) {
        throw new IllegalStateException(String.format("No dungeon route from $%02X:%04X to %s", curBank, curOff, goalOffsets));
      }
      DungeonLeg leg = route.get(0);
      ctx.log(String.format("Dungeon leg %d/%d: $%02X:%04X -> (%d,%d) -> $%02X:%04X",
          stepIdx + 1, stepIdx + route.size(), leg.fromBank(), leg.fromOffset(),
          leg.warp().pixelX(), leg.warp().pixelY(), leg.toBank(), leg.toOffset()));
      ratchetToStair(leg.warp().pixelX(), leg.warp().pixelY(), false);
    }
    throw new IllegalStateException("Dungeon navigation exceeded 24 legs");
  }

  private static final int[][] KNOWN_OW_ENTRANCES = {
    {11008, 9152}, {10816, 8640}, {8576, 9600}, {9152, 8512}, {7488, 10752},
    {8000, 11392}, {11968, 11136}, {10688, 12928}, {13440, 8576}, {14080, 6976},
    {13632, 6208}, {14272, 3968}, {14720, 3072}, {15424, 4160}, {11712, 3648},
    {13440, 2688}, {12224, 2496}, {9856, 6592}, {9792, 3520}, {8832, 3968},
    {9536, 1024}, {7360, 4992}, {3264, 4544}, {3200, 2816}, {1664, 2112},
    {1600, 7296}, {2560, 4352}, {2688, 2944}, {5440, 1664}
  };

  public Map<String, Object> travelOverworldTo(int goalPx, int goalPy) {
    Set<Long> avoidTiles = new HashSet<>();
    int gx = (goalPx / 32) & 0x1FF, gy = (goalPy / 32) & 0x1FF;
    for (int[] e : KNOWN_OW_ENTRANCES) {
      int ex = (e[0] / 32) & 0x1FF, ey = (e[1] / 32) & 0x1FF;
      if (Math.abs(ex - gx) + Math.abs(ey - gy) > 2) {
        avoidTiles.add(RomCatalog.tileKey(ex, ey));
        avoidTiles.add(RomCatalog.tileKey((ex - 1) & 0x1FF, ey));
        avoidTiles.add(RomCatalog.tileKey((ex + 1) & 0x1FF, ey));
      }
    }
    String untilExpr = "sys.battle_mode == 2 || game.mode != 3";
    int retries = 0;
    int bestRem = Integer.MAX_VALUE;
    saveState("_ow_safe", "tmp ow travel");
    for (int iter = 0; iter < 400; iter++) {
      ctx.checkCancelled();
      if (world.battle().battleMode() != 0) {
        if (world.battle().battleMode() == 1 || world.battle().battleMode() == 3) {
          stepUntil("-*120", "sys.battle_mode == 2 || sys.battle_mode == 0");
        }
        if (world.battle().battleMode() == 2) {
          step("-*510");
          try {
            escapeOrHealLoop(12, retries % 3);
            if (world.battle().battleMode() == 2 || world.battle().battleMode() == 3) {
              stepUntil("-*240", "sys.battle_mode == 0");
            }
            step("-*20");
            if (world.hero().hp() == 0 || world.battle().battleMode() != 0 || !world.location().isOverworld()) {
              throw new IllegalStateException("Failed overworld escape");
            }
            int ex = (world.location().pixelX() / 32) * 32;
            int ey = (world.location().pixelY() / 32) * 32;
            List<String> pEsc = catalog.overworldBfs32(ex, ey, goalPx, goalPy, avoidTiles, 40000);
            if (pEsc != null && !pEsc.isEmpty()) {
              stepUntil(compressDirs(pEsc.subList(0, Math.min(2, pEsc.size())), 16), untilExpr);
            }
            autoFieldHeal(false);
          } catch (Exception e) {
            retries++;
            loadState("_ow_safe");
            String dPerp = new String[] {"Left", "Up", "Right", "Down"}[retries % 4];
            stepUntil(dPerp + "*32, -*" + (29 * ((retries % 5) + 1)), untilExpr);
            continue;
          }
        }
      }
      if (world.hero().hp() == 0) {
        retries++;
        loadState("_ow_safe");
        stepUntil("-*" + (45 * ((retries % 4) + 1)), untilExpr);
        continue;
      }
      if (world.hero().hp() < (world.hero().maxHp() * 88) / 100 && world.battle().battleMode() == 0) {
        autoFieldHeal(false);
        if (world.battle().battleMode() != 0) continue;
      }
      alignToGrid32();
      if (world.battle().battleMode() != 0) continue;
      int hx = world.location().pixelX(), hy = world.location().pixelY();
      if (!world.location().isOverworld()) {
        if (Math.abs(hx - goalPx) <= 96 && Math.abs(hy - goalPy) <= 96) {
          break;
        }
        loadState("_ow_safe");
        continue;
      }
      if (hx == goalPx && hy == goalPy) {
        step("-*150");
        break;
      }
      List<String> path = catalog.overworldBfs32(hx, hy, goalPx, goalPy, avoidTiles, 40000);
      if (path == null) path = catalog.overworldBfs32(hx, hy, goalPx, goalPy, Set.of(), 40000);
      if (path == null || path.isEmpty()) {
        throw new IllegalStateException(String.format("No overworld path from (%d,%d) to (%d,%d)", hx, hy, goalPx, goalPy));
      }
      if (path.size() < bestRem && world.battle().battleMode() == 0 && world.hero().hp() > 0) {
        bestRem = path.size();
        retries = 0;
        saveState("_ow_safe", "tmp ow travel");
      }
      int safeSteps = simLookaheadSafeSteps(path, untilExpr);
      if (safeSteps > 0) {
        List<String> chunk = path.subList(0, Math.min(path.size(), safeSteps));
        stepUntil(compressDirs(chunk, 16) + ", -*4", untilExpr);
        if (!world.location().isOverworld()) {
          if (path.size() <= chunk.size() + 1) break;
          String d0 = chunk.get(0);
          int wx = ((hx / 32) + ("Right".equals(d0) ? 1 : ("Left".equals(d0) ? -1 : 0))) & 0x1FF;
          int wy = ((hy / 32) + ("Down".equals(d0) ? 1 : ("Up".equals(d0) ? -1 : 0))) & 0x1FF;
          avoidTiles.add(RomCatalog.tileKey(wx, wy));
          loadState("_ow_safe");
          continue;
        }
      } else {
        String b3 = compressDirs(path.subList(0, Math.min(3, path.size())), 16);
        List<String> jukes = List.of(
            "-*45, " + b3,
            "-*90, " + b3,
            "-*150, " + b3,
            "-*220, " + b3,
            "Up*16, -*2",
            "Down*16, -*2",
            "Left*16, -*2",
            "Right*16, -*2");
        String bestJuke = null;
        int bestLen = Integer.MAX_VALUE;
        try {
          List<String> simCands = jukes.stream().map(j -> j + ", -*16").toList();
          Map<String, Object> simRes = ctx.call("sylph_sim", Map.of("candidates", simCands, "until", untilExpr));
          if (simRes.get("candidates") instanceof List<?> cands) {
            for (int i = 0; i < Math.min(jukes.size(), cands.size()); i++) {
              if (cands.get(i) instanceof Map<?, ?> cj && cj.get("symbols") instanceof Map<?, ?> cs) {
                int bm = cs.get("sys.battle_mode") instanceof Number n ? n.intValue() : 2;
                int gm = cs.get("game.mode") instanceof Number n ? n.intValue() : 0;
                int sx = cs.get("hero.x") instanceof Number n ? (n.intValue() / 32) * 32 : hx;
                int sy = cs.get("hero.y") instanceof Number n ? (n.intValue() / 32) * 32 : hy;
                if (bm != 0 || gm != 3 || (sx == hx && sy == hy)) continue;
                List<String> rp = catalog.overworldBfs32(sx, sy, goalPx, goalPy, avoidTiles, 40000);
                if (rp != null && rp.size() <= path.size() + 2 && rp.size() < bestLen) {
                  bestLen = rp.size();
                  bestJuke = jukes.get(i);
                }
              }
            }
          }
        } catch (Exception ignored) {}
        if (bestJuke != null) {
          stepUntil(bestJuke, untilExpr);
        } else {
          stepUntil(compressDirs(path.subList(0, Math.min(4, path.size())), 16), untilExpr);
        }
      }
      if (world.location().isOverworld() && world.location().pixelX() == goalPx && world.location().pixelY() == goalPy) {
        step("-*150");
        break;
      }
    }
    return Map.of(
        "x", world.location().pixelX(),
        "y", world.location().pixelY(),
        "game_mode", world.location().gameMode(),
        "header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()),
        "location", world.location().summary());
  }

  public Map<String, Object> talkToNpc(String dir, int presses, String stepDir, int stepFrames, boolean untilBattle) {
    closeOpenDialogueOrMenu();
    int p = presses > 0 ? presses : 35;
    boolean talked = true;
    List<String> log = new ArrayList<>();
    if (stepDir != null && !stepDir.isBlank() && stepFrames > 0) {
      if (untilBattle) {
        stepUntil(stepDir + "*" + stepFrames + ", -*80, (A*4, -*35)*" + p + ", (B*4, -*25)*3", "sys.battle_mode == 2 || sys.battle_mode == 5");
      } else {
        stepUntil(stepDir + "*" + stepFrames + ", -*80", "sys.battle_mode == 2 || sys.battle_mode == 5");
        if (!world.battle().isActive()) {
          stepUntil("(A*4, -*35)*" + p + ", (B*4, -*25)*3", "sys.battle_mode == 0 || sys.battle_mode == 2 || sys.battle_mode == 5");
        }
      }
    } else {
      // Verified Talk: idle hero, menu cursor on Talk, conversation flag set (retries "Nobody is in that direction").
      talked = ui.talk((dir != null && !dir.isBlank()) ? dir : "Up", 3, log);
      if (talked) {
        if (untilBattle) {
          stepUntil("-*30, (A*4, -*30)*" + p, "sys.battle_mode == 2 || sys.battle_mode == 5");
        } else {
          stepUntil("-*30, (A*4, -*30)*" + p + ", (B*4, -*25)*3", "sys.battle_mode == 0 || sys.battle_mode == 2 || sys.battle_mode == 5");
        }
      }
    }
    if (world.battle().isActive()) {
      step("-*510");
      waitBattleMenu();
    }
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("ok", talked);
    if (!talked) res.put("reason", "no conversation started: " + log);
    res.put("battle_mode", world.battle().battleMode());
    res.put("enemies", world.battle().enemies().stream().map(EnemyCombatant::toMap).toList());
    res.put("hero", world.hero().toMap());
    res.put("flags", world.flags().activeSummary());
    return res;
  }

  /**
   * Walks next to the door/stair at (doorPx, doorPy), steps onto it and waits until the new map has settled (fade-in
   * complete, hero position stable: the position only updates after the fade). Retries when the map did not change.
   */
  public void enterDoor(int doorPx, int doorPy, String enterDir, boolean avoidNpcs) {
    for (int att = 0; att < 6; att++) {
      ctx.checkCancelled();
      if (world.battle().isActive()) {
        escapeOrHealLoop(12, att % 3);
        if (world.battle().battleMode() != 0) stepUntil("-*240", "sys.battle_mode == 0");
        continue;
      }
      alignToGrid32();
      String lastD = enterDir;
      if (lastD == null || lastD.isBlank()) {
        List<String> p = findInteriorPath(world.location().pixelX(), world.location().pixelY(), doorPx, doorPy, avoidNpcs, true, null);
        if (p == null) p = findInteriorPath(world.location().pixelX(), world.location().pixelY(), doorPx, doorPy, false, false, null);
        if (p == null || p.isEmpty()) {
          throw new IllegalStateException(String.format("No path to door (%d,%d)", doorPx, doorPy));
        }
        lastD = p.get(p.size() - 1);
      }
      int dx = "Left".equals(lastD) ? 32 : ("Right".equals(lastD) ? -32 : 0);
      int dy = "Up".equals(lastD) ? 32 : ("Down".equals(lastD) ? -32 : 0);
      int standX = doorPx + dx, standY = doorPy + dy;
      if (world.location().pixelX() != standX || world.location().pixelY() != standY) {
        walkInteriorTo(standX, standY, avoidNpcs);
      }
      if (world.location().pixelX() == standX && world.location().pixelY() == standY) {
        int hdr0 = ui.header();
        int gm0 = world.location().gameMode();
        step(lastD + "*18");
        ui.waitMapSettled(300);
        if (ui.header() != hdr0 || world.location().gameMode() != gm0) return;
        ctx.log(String.format("enterDoor (%d,%d): map unchanged after step (attempt %d)", doorPx, doorPy, att));
      }
      stepUntil("-*60", "sys.battle_mode == 2");
      ui.waitMapSettled(120);
    }
  }

  // ------------------------------------------------------------------------------------------
  // Combat Engine & Oracle Boss Solver
  // ------------------------------------------------------------------------------------------

  private static String menuMoveTo(int targetIdx, int curIdx) {
    int diff = ((targetIdx - (curIdx % 6)) % 6 + 6) % 6;
    if (diff == 0) return "";
    if (diff <= 3) return "Down*3, -*12, ".repeat(diff);
    return "Up*3, -*12, ".repeat(6 - diff);
  }

  public void finishBattleTurn() {
    if (world.battle().isActive() && world.hero().hp() > 0 && !world.battle().allEnemiesDead()) {
      if (world.battle().isEscapeRunningAway()) {
        stepUntil("-*240", "sys.battle_mode == 0");
      } else if (world.battle().menuClosedFlag() != 0) {
        stepUntil("-*4, (A*4, -*35)*32", BATTLE_TURN_UNTIL);
      }
    }
  }

  public void waitBattleMenu() {
    for (int i = 0; i < 12; i++) {
      int bm = world.battle().battleMode();
      if (bm == 3) {
        stepUntil("-*120", "sys.battle_mode == 0");
        return;
      }
      if (bm == 0 || world.hero().hp() == 0 || world.battle().allEnemiesDead()) return;
      if (world.battle().isEscapeRunningAway()) {
        stepUntil("-*240", "sys.battle_mode == 0");
        return;
      }
      if (world.battle().isMenuSlidingOpen()) {
        stepUntil("-*48", "sys.battle_mode == 0 || hero.hp == 0");
      }
      if (world.battle().isMenuOpen()) {
        stepUntil("-*36", "sys.battle_mode == 0 || hero.hp == 0");
        return;
      }
      if (world.battle().menuClosedFlag() == 0) {
        stepUntil("-*60", "sys.battle_mode == 0 || hero.hp == 0");
        if (world.battle().isMenuOpen()) {
          stepUntil("-*36", "sys.battle_mode == 0 || hero.hp == 0");
          return;
        }
        continue;
      }
      stepUntil("-*4, (A*4, -*35)*10", BATTLE_TURN_UNTIL);
      if (world.battle().isMenuOpen()) {
        stepUntil("-*36", "sys.battle_mode == 0 || hero.hp == 0");
        return;
      }
    }
    if (world.battle().isActive() && world.hero().hp() > 0 && !world.battle().allEnemiesDead() && !world.battle().isMenuOpen()) {
      if (world.battle().isEscapeRunningAway()) {
        stepUntil("-*240", "sys.battle_mode == 0");
        return;
      }
      stepUntil("-*4, (B*4, -*20)*5", "sys.battle_mode == 0 || hero.hp == 0");
      stepUntil("-*36", "sys.battle_mode == 0 || hero.hp == 0");
    }
  }

  public boolean executeBattleAction(String kind, int arg) {
    int cur = world.battle().cursorIndex();
    switch (kind) {
      case "defend" -> {
        step(menuMoveTo(1, cur) + "A*4, -*90");
        finishBattleTurn();
        return true;
      }
      case "attack" -> {
        step(menuMoveTo(0, cur) + "A*4, -*42, A*4, -*90");
        finishBattleTurn();
        return true;
      }
      case "escape" -> {
        step(menuMoveTo(5, cur) + "A*4, -*90");
        finishBattleTurn();
        return true;
      }
      case "item" -> {
        ItemDef item = catalog.item(arg);
        if (!item.usableInBattle()) return false;
        int bagIdx = world.hero().findBagIndex(arg);
        if (bagIdx < 0) return false;
        String rst = "Up*3, -*10, ".repeat(22);
        String dn = "Down*3, -*14, ".repeat(bagIdx);
        step(menuMoveTo(3, cur) + "A*4, -*45, " + rst + dn + "A*4, -*50, A*4, -*90");
        finishBattleTurn();
        return true;
      }
      case "spell" -> {
        int spIdx = world.hero().findSpellIndex(arg);
        if (spIdx < 0) return false;
        SpellDef sp = catalog.spell(arg);
        if (world.hero().mp() < sp.mpCost()) return false;
        String dn = "Down*3, -*14, ".repeat(spIdx);
        String tgtA = sp.needsEnemyTarget() ? "A*4, -*42, " : "";
        step(menuMoveTo(2, cur) + "A*4, -*36, " + dn + "A*4, -*42, " + tgtA + "-*60");
        finishBattleTurn();
        return true;
      }
      default -> {
        return false;
      }
    }
  }

  public void escapeOrHealLoop(int maxEscapes) {
    escapeOrHealLoop(maxEscapes, 0);
  }

  public void escapeOrHealLoop(int maxEscapes, int prngShift) {
    boolean healedPrev = false;
    boolean hasWaterRn = world.hero().findBagIndex(0x5D) >= 0;
    int startMode = world.location().gameMode();
    int startGold = world.hero().gold();
    for (int t = 0; t < maxEscapes; t++) {
      waitBattleMenu();
      if (world.hero().hp() == 0
          || world.hero().gold() < startGold
          || (startMode != 4 && world.location().isTown())) {
        throw new IllegalStateException("Hero died or wiped in battle");
      }
      if (world.battle().isEscapeRunningAway()) {
        stepUntil("-*240", "sys.battle_mode == 0");
      }
      if (!world.battle().isActive() || world.battle().allEnemiesDead()) {
        for (int k = 0; k < 4; k++) {
          if (world.battle().isActive() && world.hero().hp() > 0) {
            stepUntil("(A*4, -*28)*40, B*4, -*12", "sys.battle_mode == 0");
          }
        }
        if (world.hero().hp() == 0
            || world.hero().gold() < startGold
            || (startMode != 4 && world.location().isTown())) {
          throw new IllegalStateException("Hero died or wiped in battle");
        }
        return;
      }
      if (!world.battle().isMenuOpen()) {
        throw new IllegalStateException("Hero incapacitated in battle");
      }
      int alive = world.battle().enemies().size();
      int hPct = hasWaterRn ? (healedPrev ? 30 : (alive >= 2 ? 55 : 45)) : 65;
      if (world.hero().hp() <= (world.hero().maxHp() * hPct) / 100) {
        if (executeBattleAction("item", 0x5D)) {
          healedPrev = true;
          continue;
        }
        if (executeBattleAction("spell", 0x1A) || executeBattleAction("spell", 0x19)) {
          healedPrev = true;
          continue;
        }
        if (executeBattleAction("item", 0x0D) || executeBattleAction("item", 0x0C) || executeBattleAction("item", 0x0B)) {
          healedPrev = true;
          continue;
        }
      }
      healedPrev = false;
      if (t == 0 && prngShift == 1) {
        executeBattleAction("attack", 0);
      } else if (t == 0 && prngShift == 2) {
        executeBattleAction("defend", 0);
      } else {
        executeBattleAction("escape", 0);
      }
    }
  }

  // ==========================================================================================
  // Normal battles, grinding & shops (2026-11-16)
  // ==========================================================================================

  private static final int ITEM_POTN3 = 0x0D;
  private static final int ITEM_MHERB2 = 0x12;
  private static final int ITEM_BPOWER = 0x29;
  private static final int ITEM_BAGLTY = 0x35;
  private static final int ITEM_MIRROR = 0x43;
  private static final int ITEM_HARP = 0x44;
  private static final int SPELL_HEAL2 = 0x19;
  private static final int SPELL_HEAL3 = 0x1A;

  /** Worst-case physical hit from this enemy on Kamil ($C2:7AF6: d = Pow - Guard/2, max 125%). */
  private int enemyMaxPhysical(EnemyCombatant e) {
    return GorsiaModel.varMax(e.power() - (world.hero().effectiveGuard() >> 1));
  }

  /**
   * Worst-case damaging-spell hit from this enemy, from its ROM spell list ({@link RomCatalog#monsterByBattleId}: 8
   * spells + weights) and the ROM spell table ({@link RomCatalog#spell}: power, MP, element). Damage =
   * (power + Mag/2) * (100 - Kamil's resist[element-1])% + (Mag - Kamil's Mag), max of the 75..125% roll.
   * Non-damaging spells (heals, PETRIFY, MP/HP catchers, buffs) count as 0; vacuum counts as lethal unless Kamil
   * carries a Harp.
   */
  private int enemyMaxSpell(EnemyCombatant e) {
    if (e.mp() <= 0) return 0;
    RomCatalog.MonsterDef def = catalog.monsterByBattleId(e.battleId());
    if (def == null) return 0;
    int best = 0;
    for (int i = 0; i < 8; i++) {
      int sid = def.spellIds()[i];
      if (sid == 0 || def.spellWeights()[i] == 0) continue;
      SpellDef sp = catalog.spell(sid);
      if (sp.mpCost() > e.mp()) continue;
      if (sp.element() == RomCatalog.ELEM_VACUUM) {
        if (bagCount(ITEM_HARP) == 0) best = Math.max(best, 9999);
        continue;
      }
      if (!sp.isDamaging()) continue;
      int res = world.hero().resist(sp.resistIndex());
      int b = ((sp.power() + (e.magic() >> 1)) * (100 - res)) / 100 + e.magic() - world.hero().magic();
      best = Math.max(best, GorsiaModel.varMax(b));
    }
    return best;
  }

  /**
   * HP line under which Kamil heals: the worst case of all foes hitting at once when a full heal can cover it,
   * otherwise only the single most dangerous foe (healing every turn against an uncoverable sum is a death spiral).
   */
  private int roundThreat(List<EnemyCombatant> alive) {
    int sum = 0;
    int one = 0;
    for (EnemyCombatant e : alive) {
      // Full worst case: a Crab's ICE 2 (max ~170) can one-shot Kamil through Defend, and every death costs a
      // reload plus an MP-draining escape, which is far worse than an extra heal.
      int t = Math.max(enemyMaxPhysical(e), enemyMaxSpell(e));
      sum += t;
      one = Math.max(one, t);
    }
    return sum < world.hero().maxHp() - 24 ? sum : one;
  }

  private boolean kamilHasBuff(int bit) {
    return (world.hero().statusBits() & bit) != 0;
  }

  /**
   * Wins (or safely escapes) the current random battle with a simple robust policy: heal when the
   * worst-case round damage could kill, buff (B Aglty / B Power) against tough enemies, else attack.
   */
  public Map<String, Object> fightNormalBattle(boolean useBuffs, int maxTurns) {
    return fightNormalBattle(useBuffs, maxTurns, false);
  }

  public Map<String, Object> fightNormalBattle(boolean useBuffs, int maxTurns, boolean allowPotions) {
    int startExp = world.hero().exp();
    int startGold = world.hero().gold();
    int startLv = world.hero().level();
    List<String> log = new ArrayList<>();
    waitBattleMenu();
    log.add("ids=" + world.battle().enemies().stream().map(x -> String.format("%02X", x.battleId())).toList());
    boolean escaped = false;
    for (int turn = 0; turn < maxTurns; turn++) {
      ctx.checkCancelled();
      if (!world.battle().isActive() || world.battle().allEnemiesDead()) break;
      if (world.hero().hp() <= 0) throw new IllegalStateException("Kamil fell in battle; log=" + log);
      if (!world.battle().isMenuOpen()) {
        waitBattleMenu();
        if (!world.battle().isActive() || !world.battle().isMenuOpen()) break;
      }
      List<EnemyCombatant> alive = new ArrayList<>();
      List<EnemyCombatant> acting = new ArrayList<>();
      for (EnemyCombatant e : world.battle().enemies()) {
        if (e.hp() > 0) alive.add(e);
        if (e.isActive()) acting.add(e);   // petrified foes (status bit 0 clear) keep HP but never act
      }
      if (alive.isEmpty()) break;
      int hp = world.hero().hp();
      int maxHp = world.hero().maxHp();
      int threat = acting.isEmpty() ? 0 : roundThreat(acting);
      String kind;
      int arg = 0;
      int toughest = 0;
      int fastest = 0;
      for (EnemyCombatant e : alive) {
        toughest = Math.max(toughest, e.guard());
      }
      for (EnemyCombatant e : acting) {
        fastest = Math.max(fastest, e.speed());
      }
      boolean needPower = (world.hero().effectiveAttack() - (toughest >> 1)) < 120;
      boolean needAglty = !acting.isEmpty() && (fastest + 21 - world.hero().speed()) >= 30;
      EnemyCombatant tgt = alive.get(0);
      ItemDef wpn = world.hero().equippedWeapon();
      int atk = world.hero().basePower() * (kamilHasBuff(0x0020) ? 2 : 1) + (wpn != null ? wpn.statBonus() : 0);
      int unchargedAvg = atk - (tgt.guard() >> 1);
      boolean charged = (world.hero().statusBits() & 0x0800) != 0;
      // PETRIFY (0x15, 10 MP) only works when Kamil's Magic exceeds the target's ($C4:BE9D), then rolls against
      // the target's status resist (struct +27+6). A petrified foe stops acting (status bit 0 cleared) but must
      // still be beaten down, so cast it only on a still-active default target.
      int res6 = tgt.monsterDef() != null ? tgt.monsterDef().statusResist() : 100;
      boolean canPetrify = tgt.isActive() && world.hero().findSpellIndex(0x15) >= 0 && world.hero().magic() > tgt.magic()
          && res6 <= 60 && world.hero().mp() >= 28 && tgt.hp() * 4 > Math.max(1, unchargedAvg) * 5;
      if (hp <= threat + 8 && hp < maxHp) {
        int missing = maxHp - hp;
        if (missing >= 140 && world.hero().mp() >= 34 && world.hero().findSpellIndex(SPELL_HEAL3) >= 0) {
          kind = "spell";
          arg = SPELL_HEAL3;
        } else if (world.hero().mp() >= 18 && world.hero().findSpellIndex(SPELL_HEAL2) >= 0) {
          kind = "spell";
          arg = SPELL_HEAL2;
        } else if (allowPotions && world.hero().findBagIndex(ITEM_POTN3) >= 0) {
          kind = "item";
          arg = ITEM_POTN3;
        } else {
          kind = "escape";
        }
      } else if (canPetrify && !charged) {
        kind = "spell";
        arg = 0x15;
      } else if (useBuffs && needAglty && !kamilHasBuff(0x0010) && world.hero().findBagIndex(ITEM_BAGLTY) >= 0) {
        kind = "item";
        arg = ITEM_BAGLTY;
      } else if (useBuffs && needPower && !kamilHasBuff(0x0020) && world.hero().findBagIndex(ITEM_BPOWER) >= 0) {
        kind = "item";
        arg = ITEM_BPOWER;
      } else {
        // Defend-charge ($C2:79D3: attack x1.5 after Defend, applied before Guard/2 is subtracted): when the
        // default target (first alive slot) would survive an average uncharged hit, Defend first. Defend also
        // halves this round's physical damage.
        if (!charged && unchargedAvg > 0 && tgt.hp() * 4 > unchargedAvg * 5) {
          kind = "defend";
        } else {
          kind = "attack";
        }
      }
      if (!executeBattleAction(kind, arg)) {
        executeBattleAction("attack", 0);
        kind = "attack";
      }
      if ("escape".equals(kind)) escaped = true;
      waitBattleMenu();
      log.add(String.format("T%d %s%s hp=%d/%d mp=%d foes=%s", turn, kind,
          arg != 0 ? String.format(":0x%02X", arg) : "", world.hero().hp(), maxHp, world.hero().mp(),
          world.battle().enemies().stream().map(x -> x.hp()).toList()));
    }
    if (world.battle().battleMode() != 0) {
      stepUntil("-*4, (A*4, -*28)*45, (B*4, -*20)*3", "sys.battle_mode == 0");
    }
    step("-*2");
    if (world.hero().hp() <= 0 || world.hero().gold() < startGold) {
      throw new IllegalStateException("Kamil fell in battle (hp=" + world.hero().hp() + ", gold "
          + startGold + "->" + world.hero().gold() + ") log=" + log);
    }
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("won", !escaped);
    res.put("exp_gained", world.hero().exp() - startExp);
    res.put("gold_gained", world.hero().gold() - startGold);
    res.put("level", world.hero().level());
    res.put("leveled", world.hero().level() > startLv);
    res.put("hp", world.hero().hp());
    res.put("mp", world.hero().mp());
    res.put("log", log);
    return res;
  }

  /**
   * Field heal that prefers HEAL 2 for small top-ups (HEAL 3 only when >= 140 HP missing), with RAM-verified menus.
   * Heals while at least {@code 60} HP are missing (max 3 casts). Returns {ok, casts, hp/mp before/after}.
   */
  public Map<String, Object> fieldHealEfficient() {
    Map<String, Object> res = new LinkedHashMap<>();
    List<Object> casts = new ArrayList<>();
    res.put("hp_before", world.hero().hp());
    res.put("mp_before", world.hero().mp());
    closeOpenDialogueOrMenu();
    if (world.battle().battleMode() != 0 && !world.battle().isActive()) {
      // post-battle fade / result window: let it finish instead of skipping the heal
      stepUntil("-*120", "sys.battle_mode == 0 || sys.battle_mode == 2 || sys.battle_mode == 5");
    }
    boolean ok = true;
    for (int i = 0; i < 3; i++) {
      if (world.battle().battleMode() != 0) break;
      int missing = world.hero().maxHp() - world.hero().hp();
      if (missing < 60) break;
      int spell = (missing >= 140 && world.hero().mp() >= 34 && world.hero().findSpellIndex(SPELL_HEAL3) >= 0) ? SPELL_HEAL3
          : (world.hero().mp() >= 18 && world.hero().findSpellIndex(SPELL_HEAL2) >= 0 ? SPELL_HEAL2 : 0);
      if (spell == 0) break;
      Map<String, Object> r = ui.castFieldSpell(spell);
      casts.add(r);
      if (!Boolean.TRUE.equals(r.get("ok"))) {
        ok = false;
        break;
      }
    }
    res.put("ok", ok);
    res.put("casts", casts);
    res.put("hp_after", world.hero().hp());
    res.put("mp_after", world.hero().mp());
    return res;
  }

  /** Returns the number of items of this id in the bag (0 if none). */
  public int bagCount(int itemId) {
    for (GameWorld.InventorySlot s : world.hero().inventory()) {
      if (s.item().id() == itemId) return s.count();
    }
    return 0;
  }

  /**
   * Grinds random overworld battles near the current position (walk back and forth until a monster
   * touches Kamil, then {@link #fightNormalBattle}). Saves "_grind_pre" before each battle and reloads
   * + escapes if Kamil would fall. Stops on battle/time budget, level target, or low supplies.
   */
  public Map<String, Object> grindBattles(int battles, int maxSeconds, boolean useBuffs, int stopAtLevel,
      int minBuffs) {
    return grindBattles(battles, maxSeconds, useBuffs, stopAtLevel, minBuffs, Set.of(0x57, 0x52, 0x0F, 0x42, 0x54), 24, 3);
  }

  public Map<String, Object> grindBattles(int battles, int maxSeconds, boolean useBuffs, int stopAtLevel,
      int minBuffs, Set<Integer> avoidIds, int maxRerolls, int maxEnemies) {
    long t0 = System.currentTimeMillis();
    int startExp = world.hero().exp();
    int startGold = world.hero().gold();
    int startLv = world.hero().level();
    int won = 0;
    int fled = 0;
    int deaths = 0;
    int idleWalks = 0;
    int rerollsThisEncounter = 0;
    int skipped = 0;
    boolean vetted = false;
    boolean freshWalk = false;
    List<String> rerollLog = new ArrayList<>();
    String stopReason = "battle budget reached";
    List<String> summary = new ArrayList<>();
    String[] walks = {
      "Left*32, -*2, Right*32, -*2",
      "Up*32, -*2, Down*32, -*2",
      "Right*32, -*2, Left*32, -*2",
      "Down*32, -*2, Up*32, -*2"};
    for (int b = 0; b < battles; ) {
      ctx.checkCancelled();
      if ((System.currentTimeMillis() - t0) / 1000 > maxSeconds) {
        stopReason = "time budget reached";
        break;
      }
      if (stopAtLevel > 0 && world.hero().level() >= stopAtLevel) {
        stopReason = "level target reached";
        break;
      }
      if (useBuffs && (bagCount(ITEM_BPOWER) < minBuffs)) {
        stopReason = "low B Power";
        break;
      }
      if (!world.battle().isActive() && world.hero().hp() < (world.hero().maxHp() * 65) / 100) {
        fieldHealEfficient();
      }
      if (!world.battle().isActive()
          && (world.hero().mp() < 50 || world.hero().hp() < (world.hero().maxHp() * 55) / 100)) {
        stopReason = "need rest";
        break;
      }
      if (!world.battle().isActive()) {
        closeOpenDialogueOrMenu();
        if (world.battle().battleMode() == 0) {
          stepOffEntrance();
          saveState("_grind_walk", "tmp grind walk");
          freshWalk = true;
        }
        String walk = safeGrindWalk(walks, idleWalks);
        if (walk == null) {
          stopReason = "no safe walking pattern here (entrances/walls on all sides)";
          break;
        }
        stepUntil(walk + ", " + walk, "sys.battle_mode == 2 || sys.battle_mode == 5 || game.mode != 3");
        idleWalks++;
        if (!world.location().isOverworld() && !world.battle().isActive()) {
          stopReason = "left the overworld";
          break;
        }
        if (idleWalks > 400) {
          stopReason = "no encounters";
          break;
        }
        if (world.battle().isActive()) {
          // Encounter selection (2026-11-16 v2): the formation (rand & 7 of the zone's 8 entries at
          // $C0:5F6F + zone*24) is fixed when the battle starts, so reload the pre-walk state and shift the
          // timing to re-roll formations containing an avoided monster ID (e.g. self-healing Dogun 0x57,
          // fast K.Night 0x52) or a foe too fast to hit even with B Aglty.
          step("-*30");
          boolean bad = false;
          List<String> seenIds = new ArrayList<>();
          int nAlive = 0;
          for (EnemyCombatant e : world.battle().enemies()) {
            if (e.hp() <= 0) continue;
            nAlive++;
            seenIds.add(String.format("%02X", e.battleId()));
            if (avoidIds.contains(e.battleId())) bad = true;
            if (e.speed() + 21 - (world.hero().speed() + 30) >= 50) bad = true;
          }
          if (nAlive > maxEnemies) bad = true;
          if (bad && rerollsThisEncounter < maxRerolls) {
            rerollsThisEncounter++;
            skipped++;
            if (rerollLog.size() < 60) rerollLog.add(String.join("+", seenIds));
            loadState("_grind_walk");
            step("-*" + (7 + 23 * (rerollsThisEncounter % 11)));
            idleWalks += 1 + (rerollsThisEncounter % 3);
          } else {
            if (bad) summary.add("accepted avoided formation " + seenIds + " after " + rerollsThisEncounter + " rerolls: " + rerollLog);
            else if (rerollsThisEncounter > 0) summary.add("accepted " + seenIds + " after " + rerollsThisEncounter + " rerolls: " + rerollLog);
            rerollLog.clear();
            rerollsThisEncounter = 0;
            vetted = true;
          }
        }
        continue;
      }
      step("-*30");
      if (!vetted) {
        // A battle that did not start from a vetted walk (e.g. a roaming monster touched Kamil right after the
        // previous battle). Re-roll it from the post-battle save when that save is fresh.
        boolean bad2 = false;
        int n2 = 0;
        for (EnemyCombatant e : world.battle().enemies()) {
          if (e.hp() <= 0) continue;
          n2++;
          if (avoidIds.contains(e.battleId())) bad2 = true;
          if (e.speed() + 21 - (world.hero().speed() + 30) >= 50) bad2 = true;
        }
        if (n2 > maxEnemies) bad2 = true;
        if (bad2 && freshWalk && rerollsThisEncounter < maxRerolls) {
          rerollsThisEncounter++;
          skipped++;
          loadState("_grind_walk");
          step("-*" + (5 + 9 * (rerollsThisEncounter % 9)));
          continue;
        }
      }
      vetted = false;
      rerollsThisEncounter = 0;
      saveState("_grind_pre", "tmp grind pre-battle");
      try {
        Map<String, Object> r = fightNormalBattle(useBuffs, 40);
        if (Boolean.TRUE.equals(r.get("won"))) won++; else fled++;
        summary.add(String.format("B%d exp+%s gold+%s lv%s hp%s%s", b, r.get("exp_gained"), r.get("gold_gained"),
            r.get("level"), r.get("hp"), Boolean.TRUE.equals(r.get("won")) ? "" : " FLED log=" + r.get("log")));
      } catch (Exception e) {
        deaths++;
        String msg = String.valueOf(e.getMessage());
        summary.add("B" + b + " DIED: " + (msg.length() > 600 ? msg.substring(0, 600) : msg));
        boolean recovered = false;
        String how = "";
        for (int attempt = 0; attempt < 4 && !recovered; attempt++) {
          loadState("_grind_pre");
          try {
            if (attempt == 0) {
              Map<String, Object> r2 = fightNormalBattle(useBuffs, 40, true);
              how = "refought with potions";
              if (Boolean.TRUE.equals(r2.get("won"))) won++; else fled++;
            } else {
              escapeOrHealLoop(16, attempt - 1);
              if (world.battle().battleMode() != 0) stepUntil("-*240", "sys.battle_mode == 0");
              if (world.hero().hp() <= 0) throw new IllegalStateException("died escaping");
              how = "escaped (variant " + attempt + ")";
              fled++;
            }
            recovered = true;
          } catch (Exception e2) {
            how = e2.getMessage();
          }
        }
        if (!recovered) {
          loadState("_grind_pre");
          stopReason = "unrecoverable battle: " + how;
          break;
        }
        summary.add("B" + b + " reloaded -> " + how);
      }
      b++;
      // Keep a fresh post-battle save so an immediate re-encounter can be re-rolled without undoing this battle.
      if (!world.battle().isActive() && world.battle().battleMode() != 0) {
        stepUntil("-*90", "sys.battle_mode == 0 || sys.battle_mode == 2 || sys.battle_mode == 5");
      }
      if (!world.battle().isActive() && world.battle().battleMode() == 0 && world.hero().hp() > 0) {
        saveState("_grind_walk", "tmp grind walk");
        freshWalk = true;
      } else {
        freshWalk = false;
      }
      if (summary.size() > 40) summary.remove(0);
    }
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("stop_reason", stopReason);
    res.put("won", won);
    res.put("fled", fled);
    res.put("reloads", deaths);
    res.put("skipped_encounters", skipped);
    res.put("exp_gained", world.hero().exp() - startExp);
    res.put("gold_gained", world.hero().gold() - startGold);
    res.put("level", world.hero().level());
    res.put("levels_gained", world.hero().level() - startLv);
    res.put("seconds", (System.currentTimeMillis() - t0) / 1000);
    res.put("hero", world.hero().toMap());
    res.put("recent", summary);
    return res;
  }

  /**
   * Executes exactly one battle command for Kamil (attack | defend | escape | item | spell) and waits until the
   * command menu is open again (or the battle ended). Used by external planners (e.g. the Gorsia driver).
   */
  public Map<String, Object> battleAction(String kind, int arg) {
    Map<String, Object> res = new LinkedHashMap<>();
    waitBattleMenu();
    if (!world.battle().isActive() || !world.battle().isMenuOpen()) {
      res.put("ok", false);
      res.put("reason", world.battle().isActive() ? "menu not open" : "no battle");
      res.put("hero_hp", world.hero().hp());
      return res;
    }
    int hp0 = world.hero().hp();
    int mp0 = world.hero().mp();
    int ehp0 = world.backend().read16(0x7E1E84);
    boolean ok = executeBattleAction(kind, arg);
    waitBattleMenu();
    res.put("ok", ok);
    res.put("kind", kind);
    res.put("arg", arg);
    res.put("hero_hp_before", hp0);
    res.put("hero_mp_before", mp0);
    res.put("enemy0_hp_before", ehp0);
    res.put("hero_hp", world.hero().hp());
    res.put("hero_mp", world.hero().mp());
    res.put("enemy0_hp", world.backend().read16(0x7E1E84));
    res.put("battle_active", world.battle().isActive());
    res.put("menu_open", world.battle().isMenuOpen());
    res.put("battle_mode", world.battle().battleMode());
    return res;
  }

  /**
   * Shop transactions with the clerk in front of Kamil (FieldUi v3: verified talk, RAM-verified cursors, text-done
   * waits). mode "sell": sells {@code count} of {@code itemId}. mode "buy": buys {@code count} of the clerk's list
   * row {@code listIndex} (expected to be {@code itemId}); equipment (ID >= 0x64) goes through the description page
   * and the trade-in prompt ({@code tradeIn}). Item stacks cap at 9.
   */
  public Map<String, Object> shopTransaction(String mode, int itemId, int count, int listIndex, String facing) {
    return shopTransaction(mode, itemId, count, listIndex, facing, true, 300);
  }

  public Map<String, Object> shopTransaction(String mode, int itemId, int count, int listIndex, String facing,
      boolean tradeIn, int maxSeconds) {
    return ui.shop(mode, itemId, count, listIndex, facing == null || facing.isBlank() ? "Up" : facing, tradeIn,
        new Budget(maxSeconds));
  }

  /**
   * Save-state boss oracle for story bosses (Gariso, Griffan, Pison, ...). Emperor Gorsia is handled by
   * {@link GorsiaDriver#fight} (fight_gorsia v3); this method refuses to run against him.
   */
  public Map<String, Object> fightBossBattle(List<Integer> buffItemIds, boolean allowTownMode) {
    int gid = world.backend().read8(0x7E1E81);
    if (world.battle().isActive() && (gid == 0x28 || gid == 0x35 || gid == 0x36 || gid == 0x37)) {
      throw new IllegalStateException("Emperor Gorsia: use plugin_s7_fight_gorsia (v3 planner)");
    }
    List<Integer> buffs = new ArrayList<>();
    if (buffItemIds != null) {
      for (Integer b : buffItemIds) {
        if (b != null && catalog.item(b).usableInBattle()) buffs.add(b);
      }
    }
    int startGold = world.hero().gold();
    boolean hadWindRune = world.hero().findBagIndex(0x5E) >= 0;
    boolean defended = false;
    List<String> turnLog = new ArrayList<>();

    record TurnState(int turn, String slot, List<Integer> buffs, boolean defended, int startHp, long moveKey) {}
    Deque<TurnState> history = new ArrayDeque<>();
    Map<Integer, Set<Long>> bannedMoves = new HashMap<>();
    Map<Integer, Set<Integer>> deadEndPrngs = new HashMap<>();
    int backtracks = 0;

    for (int turn = 0; turn < 180; turn++) {
      ctx.checkCancelled();
      waitBattleMenu();
      if (world.hero().hp() == 0
          || (world.battle().isActive() && !world.battle().allEnemiesDead() && !world.battle().isMenuOpen())) {
        throw new IllegalStateException("Hero died or petrified before battle menu");
      }
      if (!world.battle().isActive() || world.battle().allEnemiesDead()) {
        if (world.battle().isActive()) {
          stepUntil("-*4, (A*4, -*28)*35, (B*4, -*20)*3", "sys.battle_mode == 0");
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("won", true);
        res.put("turns", turn);
        res.put("hero", world.hero().toMap());
        res.put("log", turnLog);
        return res;
      }
      int startPrng = world.backend().read8(0x7E006C) | (world.backend().read8(0x7E006E) << 8);
      int startHp = world.hero().hp();
      int startStateKey = (startPrng << 16) | ((startHp / 16) << 8) | (world.hero().mp() / 16);
      int prevStartHp = history.isEmpty() ? world.hero().maxHp() : history.peek().startHp();
      String curSlot = "_boss_t" + (turn % 24);
      saveState(curSlot, "tmp boss turn");

      List<int[]> moves = new ArrayList<>(); // {kindCode: 0=attack,1=defend,2=item,3=spell, arg}
      boolean hasWaterRn = world.hero().findBagIndex(0x5D) >= 0;
      boolean needBigHeal = (world.hero().hp() + 65) < (world.hero().maxHp() * 75) / 100;
      Set<Long> turnBanned = bannedMoves.computeIfAbsent(turn, k -> new HashSet<>());
      boolean hasPriorFailures = !turnBanned.isEmpty();

      List<EnemyCombatant> enemies = world.battle().enemies();
      int e0Id = world.backend().read8(0x7E1E81);
      int heroStatus = world.backend().read16(0x7E1DDE);
      defended = (heroStatus & 0x0800) != 0;
      boolean highGuardEnemy = !enemies.isEmpty() && enemies.get(0).guard() >= 900;
      boolean isGarisoInvincible = e0Id == 0x26 && world.hero().findBagIndex(0x52) >= 0;
      boolean isGriffanExposed = e0Id == 0x34 && world.hero().findBagIndex(0x52) >= 0;

      Runnable addHeals = () -> {
        if (!isGarisoInvincible && startHp >= 80) {
          if (world.hero().mp() < 60 && startHp >= 95) {
            moves.add(new int[] {2, 0x12, 85});
            moves.add(new int[] {2, 0x11, 85});
          }
          moves.add(new int[] {3, 0x18, 1});
          moves.add(new int[] {3, 0x19, 1});
        }
        if (!needBigHeal && hasWaterRn) moves.add(new int[] {2, 0x5D, 1});
        moves.add(new int[] {3, 0x1A, 1});
        moves.add(new int[] {2, 0x15, 1});
        moves.add(new int[] {2, 0x0D, 1});
        moves.add(new int[] {2, 0x0C, 1});
        if (world.hero().mp() < 34 && world.hero().findSpellIndex(0x1A) >= 0) {
          moves.add(new int[] {2, 0x12, 1});
          moves.add(new int[] {2, 0x11, 1});
        }
        moves.add(new int[] {3, 0x19, 1});
        if (hasWaterRn) moves.add(new int[] {2, 0x5D, 1});
        if (world.hero().mp() < 18 && world.hero().findSpellIndex(0x19) >= 0) {
          moves.add(new int[] {2, 0x12, 1});
          moves.add(new int[] {2, 0x11, 1});
        }
        moves.add(new int[] {2, 0x0B, 1});
        moves.add(new int[] {3, 0x18, 1});
      };
      buffs.removeIf(b ->
          world.hero().findBagIndex(b) < 0
              || b == 0x52
              || (b >= 0x04 && b <= 0x0A)
              || (highGuardEnemy && (b == 0x60 || b == 0x29)));


      Runnable addFireOffense = () -> {
        moves.add(new int[] {3, 0x02}); // FIRE 2 (pwr=70, mp=12 — single-target, highest Fire damage!)
        moves.add(new int[] {3, 0x01}); // FIRE 1 (pwr=30, mp=3)
        moves.add(new int[] {3, 0x0C}); // F BIRD (pwr=30, mp=14)
        moves.add(new int[] {3, 0x0D}); // F BALL (pwr=50, mp=32)
        moves.add(new int[] {2, 0x30}); // B Fire
        if (world.hero().mp() < 12) {
          moves.add(new int[] {2, 0x12}); // MHerb 2
          moves.add(new int[] {2, 0x11}); // MHerb 1
        }
      };

      int curE0Hp = world.backend().read16(0x7E1E84);
      if (defended && startHp >= 85 && buffs.isEmpty() && !isGarisoInvincible && !highGuardEnemy) {
        moves.add(new int[] {0, 0, 1});
      }
      if (!isGarisoInvincible && buffs.isEmpty() && curE0Hp > 0 && curE0Hp <= 250) {
        moves.add(new int[] {0, 0, 1});
      }
      if (!buffs.isEmpty() && !hasPriorFailures && startHp >= (world.hero().maxHp() * 42) / 100) {
        moves.add(new int[] {2, buffs.get(0), 1});
      }
      if ((defended || isGriffanExposed) && buffs.isEmpty() && !isGarisoInvincible && !highGuardEnemy) {
        moves.add(new int[] {0, 0, 1});
      }
      if (isGarisoInvincible && startHp <= (world.hero().maxHp() * 88) / 100) {
        addHeals.run();
      }
      if (isGarisoInvincible && buffs.isEmpty()) {
        moves.add(new int[] {2, 0x52, 1});
        addHeals.run();
        moves.add(new int[] {1, 0, 1});
      }
      if (highGuardEnemy && buffs.isEmpty()) {
        addFireOffense.run();
      }
      if (!buffs.isEmpty()) {
        moves.add(new int[] {2, buffs.get(0), 1});
        addHeals.run();
        if (highGuardEnemy) addFireOffense.run();
      }
      if (defended && !buffs.isEmpty()) {
        moves.add(new int[] {0, 0, 1});
      }
      if (buffs.isEmpty() && !isGarisoInvincible && !highGuardEnemy) {
        int dodgeHp = Math.max(85, startHp - 15);
        if (!defended && startHp >= 95) {
          moves.add(new int[] {1, 0, 85});
        }
        if (startHp >= 90) {
          moves.add(new int[] {0, 0, dodgeHp});
          if (world.hero().mp() < 65) {
            moves.add(new int[] {2, 0x12, dodgeHp});
          }
          int heal1Goal = Math.max(100, Math.min(world.hero().maxHp() - 5, startHp + 20));
          moves.add(new int[] {3, 0x18, heal1Goal});
          int heal2Goal = Math.max(135, Math.min(world.hero().maxHp() - 5, startHp + 45));
          moves.add(new int[] {3, 0x19, heal2Goal});
          moves.add(new int[] {3, 0x01, dodgeHp});
        }
        moves.add(new int[] {0, 0, 1});
      } else {
        moves.add(new int[] {0, 0, 1});
      }
      addHeals.run();
      moves.add(new int[] {1, 0, 1});
      moves.add(new int[] {3, 0x01, 1}); // FIRE 1 (3 MP) as a PRNG-shifting fallback

      boolean survived = false;
      Set<Long> seenMoveMinHp = new HashSet<>();
      Set<Long> deadActions = new HashSet<>(turnBanned);
      Set<Integer> nextDeadPrngs = deadEndPrngs.getOrDefault(turn + 1, Set.of());
      List<Integer> savedBuffs = new ArrayList<>(buffs);
      boolean savedDef = defended;

      for (int[] mv : moves) {
        int minHp = mv.length > 2 ? mv[2] : 1;
        long actionKey = (((long) mv[0]) << 16) | (mv[1] & 0xFFFFL);
        if (deadActions.contains(actionKey)) continue;
        long moveMinHpKey = (actionKey << 16) | (minHp & 0xFFFFL);
        if (!seenMoveMinHp.add(moveMinHpKey)) continue;
        loadState(curSlot);
        String kindStr = switch (mv[0]) {
          case 0 -> "attack";
          case 1 -> "defend";
          case 2 -> "item";
          default -> "spell";
        };
        if (!executeBattleAction(kindStr, mv[1])) {
          deadActions.add(actionKey);
          continue;
        }
        waitBattleMenu();
        boolean runeStolen = hadWindRune && !world.battle().isActive() && world.hero().findBagIndex(0x5E) < 0;
        boolean petrified = world.battle().isActive() && !world.battle().allEnemiesDead() && !world.battle().isMenuOpen();
        boolean wiped = (!allowTownMode && !world.battle().isActive() && world.location().isTown())
            || (world.hero().gold() < startGold) || runeStolen || petrified;
        int nextPrng = world.backend().read8(0x7E006C) | (world.backend().read8(0x7E006E) << 8);
        int nextStateKey = (nextPrng << 16) | ((world.hero().hp() / 16) << 8) | (world.hero().mp() / 16);
        int e0Hp = world.backend().read16(0x7E1E84);
        boolean missedAttack = (mv[0] == 0 && curE0Hp > 0 && e0Hp >= curE0Hp && world.battle().isActive());
        if (world.hero().hp() <= 0 || wiped || missedAttack || nextDeadPrngs.contains(nextStateKey)) {
          deadActions.add(actionKey);
          continue;
        }
        if (world.hero().hp() >= minHp) {
          String desc = kindStr + (mv[1] > 0 ? ":" + (mv[0] == 2 ? catalog.item(mv[1]).name() : catalog.spell(mv[1]).name()) : "");
          String entry = String.format("T%d %s -> HP:%d/%d MP:%d E0:%d",
              turn, desc, world.hero().hp(), world.hero().maxHp(), world.hero().mp(), e0Hp);
          ctx.log(entry);
          turnLog.add(entry);
          history.push(new TurnState(turn, curSlot, savedBuffs, savedDef, startHp, actionKey));
          while (history.size() > 23) {
            history.removeLast();
          }
          if (mv[0] == 2 && !buffs.isEmpty() && mv[1] == buffs.get(0)) {
            buffs.remove(0);
          }
          defended = (mv[0] == 1);
          survived = true;
          break;
        }
      }
      if (!survived) {
        if (moves.size() > 1 && startHp >= 90 && nextDeadPrngs.isEmpty()) {
          deadEndPrngs.computeIfAbsent(turn, k -> new HashSet<>()).add(startStateKey);
        }
        bannedMoves.remove(turn);
        if (!history.isEmpty() && backtracks < 250) {
          if (moves.size() > 1) backtracks++;
          TurnState prev = history.pop();
          bannedMoves.computeIfAbsent(prev.turn(), k -> new HashSet<>()).add(prev.moveKey());
          loadState(prev.slot());
          buffs.clear();
          buffs.addAll(prev.buffs());
          defended = prev.defended();
          if (!turnLog.isEmpty()) turnLog.remove(turnLog.size() - 1);
          turn = prev.turn() - 1;
          continue;
        }
        throw new IllegalStateException("No surviving move at T" + turn);
      }
    }
    throw new IllegalStateException("Boss battle exceeded 95 turns");
  }

  // ==========================================================================================
  // Fast overworld travel + battle recovery (port of grind_loop.ow_walk; 2026-11-16 v3)
  // ==========================================================================================

  /**
   * Fights the current battle; if Kamil would fall, reloads the battle start and re-fights with potions, then tries
   * escapes with three PRNG shifts. Returns {ok, won, recovered?, reason?, exp_gained, ...}.
   */
  public Map<String, Object> fightWithRecovery(boolean useBuffs, int maxTurns) {
    saveState("_fwr_pre", "tmp fight pre");
    try {
      Map<String, Object> r = new LinkedHashMap<>(fightNormalBattle(useBuffs, maxTurns));
      r.put("ok", true);
      return r;
    } catch (Exception e) {
      String how = String.valueOf(e.getMessage());
      for (int attempt = 0; attempt < 4; attempt++) {
        loadState("_fwr_pre");
        try {
          if (attempt == 0) {
            Map<String, Object> r2 = new LinkedHashMap<>(fightNormalBattle(useBuffs, maxTurns, true));
            r2.put("ok", true);
            r2.put("recovered", "refought with potions");
            return r2;
          }
          escapeOrHealLoop(16, attempt - 1);
          if (world.battle().battleMode() != 0) stepUntil("-*240", "sys.battle_mode == 0");
          if (world.hero().hp() <= 0 || world.battle().isActive()) throw new IllegalStateException("died escaping");
          Map<String, Object> r3 = new LinkedHashMap<>();
          r3.put("ok", true);
          r3.put("won", false);
          r3.put("recovered", "escaped (variant " + attempt + ")");
          return r3;
        } catch (Exception e2) {
          how = String.valueOf(e2.getMessage());
        }
      }
      loadState("_fwr_pre");
      Map<String, Object> bad = new LinkedHashMap<>();
      bad.put("ok", false);
      bad.put("reason", "unrecoverable battle: " + (how.length() > 300 ? how.substring(0, 300) : how));
      return bad;
    }
  }

  /** Escapes the current battle (save-state retries with three PRNG shifts). */
  public Map<String, Object> escapeWithRecovery() {
    saveState("_esc_pre", "tmp escape pre");
    String how = "";
    for (int attempt = 0; attempt < 4; attempt++) {
      if (attempt > 0) loadState("_esc_pre");
      try {
        escapeOrHealLoop(16, attempt % 3);
        if (world.battle().battleMode() != 0) stepUntil("-*240", "sys.battle_mode == 0");
        if (world.hero().hp() > 0 && !world.battle().isActive()) {
          Map<String, Object> r = new LinkedHashMap<>();
          r.put("ok", true);
          r.put("attempts", attempt + 1);
          return r;
        }
      } catch (Exception e) {
        how = String.valueOf(e.getMessage());
      }
    }
    loadState("_esc_pre");
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("ok", false);
    r.put("reason", "could not escape: " + how);
    return r;
  }

  /** Handles the current field battle by policy: fight | escape (reroll is handled before the battle starts). */
  public Map<String, Object> handleFieldBattle(String policy) {
    step("-*30");
    if ("escape".equals(policy)) {
      Map<String, Object> r = escapeWithRecovery();
      if (Boolean.TRUE.equals(r.get("ok"))) return r;
    }
    return fightWithRecovery(true, 40);
  }

  private static final List<Integer> REROLL_WAITS = List.of(0, 6, 13, 21, 30, 40, 51, 63);

  private static boolean isKnownEntrance(int tx, int ty) {
    for (int[] e : KNOWN_OW_ENTRANCES) {
      if (((e[0] / 32) & 0x1FF) == tx && ((e[1] / 32) & 0x1FF) == ty) return true;
    }
    return false;
  }

  private boolean owTileFree(int tx, int ty) {
    tx &= 0x1FF;
    ty &= 0x1FF;
    return !catalog.isOverworldSolid(tx * 32, ty * 32) && !isKnownEntrance(tx, ty);
  }

  /** On the overworld, steps off an entrance tile (walking back onto it would enter the town/dungeon). */
  private void stepOffEntrance() {
    if (!world.location().isOverworld()) return;
    int tx = world.location().tileX();
    int ty = world.location().tileY();
    if (!isKnownEntrance(tx, ty)) return;
    int[][] d = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
    String[] n = {"Right", "Down", "Left", "Up"};
    for (int i = 0; i < 4; i++) {
      if (owTileFree(tx + d[i][0], ty + d[i][1]) && owTileFree(tx + 2 * d[i][0], ty + 2 * d[i][1])) {
        stepUntil(n[i] + "*32, -*4", "sys.battle_mode == 2 || sys.battle_mode == 5 || game.mode != 3");
        return;
      }
    }
  }

  /** The idle-walk pattern for grinding, skipping directions whose tile is solid or an entrance. */
  private String safeGrindWalk(String[] walks, int idx) {
    if (!world.location().isOverworld()) return walks[idx % walks.length];
    int tx = world.location().tileX();
    int ty = world.location().tileY();
    for (int k = 0; k < walks.length; k++) {
      String w = walks[(idx + k) % walks.length];
      int dx = w.startsWith("Left") ? -1 : (w.startsWith("Right") ? 1 : 0);
      int dy = w.startsWith("Up") ? -1 : (w.startsWith("Down") ? 1 : 0);
      if (!isKnownEntrance(tx, ty) && owTileFree(tx + dx, ty + dy) && owTileFree(tx + 2 * dx, ty + 2 * dy)) return w;
    }
    return null;
  }

  /**
   * Simulates the leg with 8 pre-waits on parallel workers (sylph_sim v2) and commits the first variant that reaches
   * the end of the leg without a battle (battles are rejected with abort_if; sim v2 only accepts until-matched
   * branches, so no until is used). Returns false when every variant met a battle (or simulate is unavailable).
   */
  private boolean rerollLeg(String timeline) {
    try {
      SimResult r = ctx.simulate(SimRequest.create()
          .generate("-*{w}, " + timeline, Map.of("w", REROLL_WAITS))
          .abortIf("sys.battle_mode == 2 || sys.battle_mode == 5")
          .then("-*2")
          .probe("bm", "ram8(0x7E0722)")
          .accept("bm == 0")
          .commit("first_accepted")
          .commitMode("load"));
      return r.committed() != null;
    } catch (UnsupportedOperationException e) {
      return false;
    }
  }

  /**
   * Fast overworld travel: BFS over the walkable map ({@link RomCatalog#overworldBfs32}) and short legs of up to 4
   * tiles (16 frames each), stopping on battles and map changes; arrival is settled (optional {@code enterWait}
   * frames on the goal tile for entrances, then {@link FieldUi#waitMapSettled}).
   *
   * @param onBattle fight | escape | reroll (sylph_sim v2 picks a battle-free timing for the leg; falls back to fight)
   */
  public Map<String, Object> travelOverworldFast(int goalPx, int goalPy, String onBattle, int maxLegs, int enterWait,
      boolean avoidEntrances, Budget b) {
    String policy = onBattle == null ? "fight" : onBattle.toLowerCase();
    int gx = (goalPx / 32) & 0x1FF;
    int gy = (goalPy / 32) & 0x1FF;
    Set<Long> avoid = new HashSet<>();
    if (avoidEntrances) {
      for (int[] e : KNOWN_OW_ENTRANCES) {
        int ex = (e[0] / 32) & 0x1FF;
        int ey = (e[1] / 32) & 0x1FF;
        if (Math.abs(ex - gx) + Math.abs(ey - gy) > 1) avoid.add(RomCatalog.tileKey(ex, ey));
      }
    }
    int legs = 0;
    int battles = 0;
    int rerolled = 0;
    boolean arrived = false;
    String reason = null;
    String until = "sys.battle_mode == 2 || sys.battle_mode == 5 || game.mode != 3";
    b.log(String.format("travel fast to tile (%d,%d) policy=%s from %s", gx, gy, policy, world.location().summary()));
    for (int leg = 0; leg < maxLegs; leg++) {
      ctx.checkCancelled();
      if (b.expired()) {
        reason = "time budget";
        break;
      }
      if (world.battle().isActive()) {
        battles++;
        Map<String, Object> br = handleFieldBattle(policy);
        b.log("battle " + battles + ": " + (Boolean.TRUE.equals(br.get("ok")) ? "ok" : br.get("reason"))
            + (br.containsKey("exp_gained") ? " exp+" + br.get("exp_gained") : "")
            + (br.containsKey("recovered") ? " (" + br.get("recovered") + ")" : ""));
        if (!Boolean.TRUE.equals(br.get("ok"))) {
          reason = "battle: " + br.get("reason");
          break;
        }
        continue;
      }
      if (ui.bm() == 1) ui.closeMenus();
      if (!world.location().isOverworld()) {
        if (enterWait > 0) {
          ui.waitMapSettled(300);
          arrived = true;
        } else {
          reason = "left the overworld at " + world.location().summary();
        }
        break;
      }
      int hx = world.location().pixelX();
      int hy = world.location().pixelY();
      if (((hx / 32) & 0x1FF) == gx && ((hy / 32) & 0x1FF) == gy) {
        if (hx % 32 != 0 || hy % 32 != 0) alignToGrid32();
        if (enterWait > 0) {
          stepUntil("-*" + enterWait, "game.mode != 3 || sys.battle_mode == 2 || sys.battle_mode == 5");
          if (world.battle().isActive()) continue;
          if (!world.location().isOverworld()) ui.waitMapSettled(300);
        } else {
          ui.waitMapSettled(60);
        }
        arrived = true;
        break;
      }
      List<String> path = catalog.overworldBfs32(hx, hy, goalPx, goalPy, avoid, 120000);
      if (path == null) path = catalog.overworldBfs32(hx, hy, goalPx, goalPy, Set.of(), 120000);
      if (path == null || path.isEmpty()) {
        reason = String.format("no overworld path from (%d,%d)", hx / 32, hy / 32);
        break;
      }
      StringBuilder tl = new StringBuilder();
      for (String d : path.subList(0, Math.min(4, path.size()))) tl.append(d).append("*16, ");
      tl.append("-*2");
      legs++;
      if ("reroll".equals(policy) && rerollLeg(tl.toString())) {
        rerolled++;
        continue;
      }
      stepUntil(tl.toString(), until);
    }
    Map<String, Object> res = b.result(arrived && reason == null, reason);
    res.put("arrived", arrived);
    res.put("legs", legs);
    res.put("battles", battles);
    res.put("rerolled_legs", rerolled);
    res.put("x", world.location().pixelX());
    res.put("y", world.location().pixelY());
    res.put("game_mode", world.location().gameMode());
    res.put("location", world.location().summary());
    return res;
  }
}
