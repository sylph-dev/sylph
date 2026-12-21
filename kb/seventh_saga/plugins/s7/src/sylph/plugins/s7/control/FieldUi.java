package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.plugin.PluginContext;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.ItemDef;
import sylph.plugins.s7.rom.RomCatalog.SpellDef;
import sylph.plugins.s7.state.GameWorld;

/**
 * RAM-verified field UI for The 7th Saga (2026-11-16 v3): map-settle detection, field command menu, list cursors,
 * talk verification, field spells/items, shops (consumables, equipment with trade-in, selling) and inns.
 *
 * <p>Every cursor move is verified against the RAM cursor instead of assuming a fixed menu layout:
 * <ul>
 *   <li>{@code $7E:0722} battle/UI mode: 0 free, 1 menu or dialog open in the field, 2/5 battle.</li>
 *   <li>{@code $7E:08B6} command menu cursor (field: overworld Magic/Item/Status, town and dungeon
 *       Talk/Magic/Item/Status/Search; both wrap around). {@code $7E:08B8} = 0 menu active, 1 NPC conversation
 *       after Talk, 2 closed / plain message ("Nobody is in that direction.").</li>
 *   <li>{@code $7E:08F6/7} field item list row/scroll; {@code $7E:0936/7} field spell list row/scroll (also the
 *       Use/Discard sub-menu); lists do not wrap.</li>
 *   <li>Shops: {@code $7E:0976} buy/sell/Quit cursor, {@code $7E:09F6/7} buy or sell list row/scroll,
 *       {@code $7E:09B8} = 1 while a shop list is active, {@code $7E:09F8} = 1 while an entry is selected.</li>
 *   <li>Text engine: {@code $7E:0096} = 1 once the current message finished printing (A presses are ignored while
 *       it prints, which made fixed-timing scripts flaky).</li>
 * </ul>
 */
public final class FieldUi {

  public static final int RAM_BATTLE_MODE = 0x7E0722;
  public static final int RAM_GAME_MODE = 0x7E071F;
  public static final int RAM_MENU_CURSOR = 0x7E08B6;
  public static final int RAM_MENU_STATE = 0x7E08B8;
  public static final int RAM_ITEM_ROW = 0x7E08F6;
  public static final int RAM_SUB_ROW = 0x7E0936;
  public static final int RAM_SHOP_BSQ = 0x7E0976;
  public static final int RAM_SHOP_BSQ_STATE = 0x7E0978;
  public static final int RAM_SHOP_LIST_ACTIVE = 0x7E09B8;
  public static final int RAM_SHOP_ROW = 0x7E09F6;
  public static final int RAM_SHOP_SELECTED = 0x7E09F8;
  public static final int RAM_TEXT_DONE = 0x7E0096;
  public static final int RAM_HERO_X = 0x7E0AA6;
  public static final int RAM_HERO_Y = 0x7E0AA8;
  public static final int RAM_GOLD = 0x7E1DD8;
  public static final int RAM_HP = 0x7E1DC4;
  public static final int RAM_MP = 0x7E1DC8;

  private final PluginContext ctx;
  private final GameWorld world;
  private final RomCatalog catalog;
  private Map<String, Object> lastStep = Map.of();

  public FieldUi(PluginContext ctx, GameWorld world) {
    this.ctx = ctx;
    this.world = world;
    this.catalog = world.catalog();
  }

  // ------------------------------------------------------------------------------------------
  // Low-level helpers
  // ------------------------------------------------------------------------------------------

  public Map<String, Object> step(String timeline) {
    ctx.checkCancelled();
    Budget.checkDeadline();
    lastStep = ctx.call("sylph_step", Map.of("timeline", timeline));
    return lastStep;
  }

  public Map<String, Object> stepUntil(String timeline, String until) {
    ctx.checkCancelled();
    Budget.checkDeadline();
    lastStep = ctx.call("sylph_step", Map.of("timeline", timeline, "until", until));
    return lastStep;
  }

  public int r8(int a) {
    return world.backend().read8(a);
  }

  public int bm() {
    return r8(RAM_BATTLE_MODE);
  }

  public boolean inBattle() {
    int b = bm();
    return b == 2 || b == 5;
  }

  public int px() {
    return world.backend().read16(RAM_HERO_X);
  }

  public int py() {
    return world.backend().read16(RAM_HERO_Y);
  }

  public int header() {
    return (world.location().headerBank() << 16) | world.location().headerOffset();
  }

  public int gold() {
    return world.hero().gold();
  }

  private String goldChanged(int g0) {
    return "ram16(0x7E1DD8) != " + (g0 & 0xFFFF) + " || ram8(0x7E1DDA) != " + ((g0 >> 16) & 0xFF);
  }

  private static int num(Object o, int def) {
    return o instanceof Number n ? n.intValue() : def;
  }

  // ------------------------------------------------------------------------------------------
  // Settle / idle detection
  // ------------------------------------------------------------------------------------------

  /**
   * After a door, stair or other map transition: waits until the screen is fully faded in (brightness 15, no forced
   * blank) and the hero position + map header have been stable for 12 frames. The hero position only updates after
   * the fade-out, so acting earlier walks the old coordinates. Returns false on timeout or when a battle starts.
   */
  public boolean waitMapSettled(int maxFrames) {
    int waited = 0;
    int stable = 0;
    int lx = Integer.MIN_VALUE;
    int ly = 0;
    int lh = -1;
    while (waited < maxFrames) {
      Map<String, Object> r = step("-*4");
      waited += 4;
      if (inBattle()) return false;
      int bright = 15;
      boolean blank = false;
      if (r.get("screen") instanceof Map<?, ?> sc) {
        bright = num(sc.get("brightness"), 15);
        blank = Boolean.TRUE.equals(sc.get("forced_blank"));
      }
      int x = px();
      int y = py();
      int h = header();
      boolean same = x == lx && y == ly && h == lh;
      stable = (bright >= 15 && !blank && same) ? stable + 4 : 0;
      lx = x;
      ly = y;
      lh = h;
      if (stable >= 12) return true;
    }
    return false;
  }

  // ------------------------------------------------------------------------------------------
  // Text / menus
  // ------------------------------------------------------------------------------------------

  /**
   * Text-engine "message finished" test: $7E:0094 != 0 (message complete, waiting for A or a menu choice) or
   * $7E:0096 == 1 (Yes/No prompt up). Both read 0 while a message prints (A presses are then ignored).
   */
  public static final String TEXT_DONE = "ram8(0x7E0094) != 0 || ram8(0x7E0096) == 1";

  public boolean textDone() {
    return r8(0x7E0094) != 0 || r8(RAM_TEXT_DONE) == 1;
  }

  /** Waits until the current message finished printing (see {@link #TEXT_DONE}). */
  public boolean waitText(int maxFrames) {
    step("-*6");
    if (textDone()) return true;
    stepUntil("-*" + Math.max(4, maxFrames), TEXT_DONE + " || sys.battle_mode == 2 || sys.battle_mode == 5");
    step("-*4");
    return textDone();
  }

  /** Presses A on the highlighted command and verifies that its sub-menu opened ($08B8 becomes 1). */
  private boolean openSubmenu() {
    for (int k = 0; k < 3; k++) {
      step("-*2, A*4");
      stepUntil("-*30", "ram8(0x7E08B8) == 1 || sys.battle_mode != 1");
      step("-*10");
      if (bm() == 1 && r8(RAM_MENU_STATE) == 1) return true;
      if (bm() != 1) return false;
    }
    return false;
  }

  /**
   * Closes field menus and dialogs with B (never A first, so a pending Yes/No is declined rather than accepted)
   * until the UI mode is 0. Falls back to A only for messages that ignore B.
   */
  public boolean closeMenus() {
    for (int att = 0; att < 3; att++) {
      if (bm() != 1) return bm() == 0;
      stepUntil("-*2, (B*4, -*18)*8", "sys.battle_mode != 1");
    }
    if (bm() == 1) {
      for (int att = 0; att < 6 && bm() == 1; att++) {
        waitText(120);
        stepUntil("-*2, A*4, -*20", "sys.battle_mode != 1");
      }
    }
    step("-*6");
    return bm() == 0;
  }

  /** Opens the field command menu (verified: UI mode 1 and menu state 0). Retries ignored A presses. */
  public boolean openFieldMenu() {
    if (bm() != 0 && !inBattle()) closeMenus();
    if (bm() != 0) return false;
    for (int att = 0; att < 4; att++) {
      step("-*" + (att == 0 ? 4 : 30) + ", A*4");
      stepUntil("-*36", "sys.battle_mode != 0");
      step("-*14");
      int b = bm();
      if (b == 1 && r8(RAM_MENU_STATE) == 0) return true;
      if (b == 2 || b == 5) return false;
      if (b == 1) closeMenus();
    }
    return false;
  }

  /** Moves a wrapping menu cursor to {@code target}, verifying every press (switches direction when stuck). */
  public boolean menuCursorTo(int addr, int target, int size, int maxPresses) {
    int last = -1;
    boolean flip = false;
    for (int k = 0; k <= maxPresses; k++) {
      int c = r8(addr);
      if (c == target) return true;
      if (k == maxPresses) break;
      if (c == last) flip = !flip;
      last = c;
      int down = Math.floorMod(target - c, size);
      boolean goDown = down <= size - down;
      if (flip) goDown = !goDown;
      step(goDown ? "Down*3, -*12" : "Up*3, -*12");
    }
    return r8(addr) == target;
  }

  /** Moves a (non-wrapping) list cursor (row at {@code rowAddr}, scroll at +1) to absolute index {@code target}. */
  public boolean listCursorTo(int rowAddr, int target, int maxPresses) {
    int last = -1;
    int stuck = 0;
    for (int k = 0; k <= maxPresses; k++) {
      int idx = r8(rowAddr) + r8(rowAddr + 1);
      if (idx == target) return true;
      if (k == maxPresses) break;
      if (idx == last) {
        if (++stuck >= 4) return false;
      } else {
        stuck = 0;
      }
      last = idx;
      step(idx < target ? "Down*3, -*12" : "Up*3, -*12");
    }
    return false;
  }

  /**
   * Talks to the NPC/clerk in front of Kamil (town/dungeon only): opens the menu, selects Talk with a verified cursor,
   * and checks that a conversation started ($08B8 == 1; "Nobody is in that direction." leaves it at 2). Before each
   * attempt the hero must be idle; {@code facing} (optional) is pressed briefly to turn toward the NPC.
   */
  public boolean talk(String facing, int tries, List<String> log) {
    for (int att = 0; att < tries; att++) {
      if (inBattle()) return false;
      closeMenus();
      waitMapSettled(120);
      if (world.location().isOverworld()) {
        if (log != null) log.add("talk: no Talk command on the overworld");
        return false;
      }
      if (facing != null && !facing.isBlank()) {
        if (stepWouldMove(facing)) {
          // Free tile without an NPC: pressing would walk (maybe onto a door) and nobody could answer anyway.
          if (log != null) log.add("talk: nobody " + facing + " of Kamil (the tile is free)");
          return false;
        }
        int x0 = px();
        int y0 = py();
        step(facing + "*4, -*10");
        if (px() != x0 || py() != y0) {
          String back = switch (facing) {
            case "Up" -> "Down";
            case "Down" -> "Up";
            case "Left" -> "Right";
            default -> "Left";
          };
          step(back + "*4, -*10");
          if (log != null) log.add("talk: facing press moved Kamil; aborting"
              + (px() != x0 || py() != y0 ? String.format(" (now at %d,%d)", px(), py()) : ""));
          return false;
        }
      }
      if (!openFieldMenu()) {
        if (log != null) log.add("talk: menu did not open (attempt " + att + ")");
        continue;
      }
      if (!menuCursorTo(RAM_MENU_CURSOR, 0, 5, 8)) {
        if (log != null) log.add("talk: could not select Talk");
        closeMenus();
        continue;
      }
      step("-*2, A*4, -*16");
      for (int k = 0; k < 6; k++) {
        if (bm() == 1 && r8(RAM_MENU_STATE) == 1) return true;
        if (bm() != 1) break;
        step("-*10");
      }
      if (log != null) log.add("talk: no conversation (state " + r8(RAM_MENU_STATE) + ", attempt " + att + ")");
      closeMenus();
    }
    return false;
  }

  // ------------------------------------------------------------------------------------------
  // Field spells and items
  // ------------------------------------------------------------------------------------------

  /**
   * True when pressing {@code dir} would walk Kamil onto the neighbouring tile in a town/dungeon room: no wall edge
   * between the tiles (room collision quadtree, as used by the interior BFS) and no NPC standing there. Pressing toward
   * a wall, counter or NPC only turns Kamil.
   */
  public boolean stepWouldMove(String dir) {
    if (world.location().isOverworld()) return true;
    int[] d = switch (dir) {
      case "Up" -> new int[] {0, -1, 0x8, 0x4};
      case "Down" -> new int[] {0, 1, 0x4, 0x8};
      case "Left" -> new int[] {-1, 0, 0x2, 0x1};
      default -> new int[] {1, 0, 0x1, 0x2};
    };
    byte[] raw = world.backend().readWram(0x0790, 20);
    int mw = (raw[0] & 0xFF) | ((raw[1] & 0xFF) << 8);
    int p0 = RomCatalog.hirom(raw[6] & 0xFF, (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8));
    int p1 = RomCatalog.hirom(raw[9] & 0xFF, (raw[7] & 0xFF) | ((raw[8] & 0xFF) << 8));
    int p2 = RomCatalog.hirom(raw[12] & 0xFF, (raw[10] & 0xFF) | ((raw[11] & 0xFF) << 8));
    int p3 = RomCatalog.hirom(raw[15] & 0xFF, (raw[13] & 0xFF) | ((raw[14] & 0xFF) << 8));
    int tx = px() / 32;
    int ty = py() / 32;
    int nx = tx + d[0];
    int ny = ty + d[1];
    if (nx < 0 || ny < 0) return false;
    // A door/warp on that tile would be entered: treat as "would move" so callers never press toward it.
    try {
      for (RomCatalog.DescriptorEntry e : catalog.inspectRoom(world.location().headerBank(),
          world.location().headerOffset()).entries()) {
        if (e.tileX() == nx && e.tileY() == ny && e.isDoorOrWarp()) return true;
      }
    } catch (RuntimeException ignored) {
      // unknown room layout: fall through to the collision test
    }
    if ((catalog.mapEdgeMask32(tx * 32, ty * 32, mw, p0, p1, p2, p3) & d[2]) != 0) return false;
    if ((catalog.mapEdgeMask32(nx * 32, ny * 32, mw, p0, p1, p2, p3) & d[3]) != 0) return false;
    // NPC entities ($7E:0D40 + k*0x40, +2 == 0xC1); door/warp entities carry flags 0xF0 and do not block.
    byte[] ent = world.backend().readWram(0x0D40, 0x440);
    for (int off = 0; off + 0x2A <= ent.length; off += 0x40) {
      int flags = ent[off + 3] & 0xFF;
      if ((ent[off + 2] & 0xFF) != 0xC1 || (flags & 0x80) == 0 || flags == 0xF0) continue;
      int ex = (ent[off + 0x26] & 0xFF) | ((ent[off + 0x27] & 0xFF) << 8);
      int ey = (ent[off + 0x28] & 0xFF) | ((ent[off + 0x29] & 0xFF) << 8);
      if (Math.round(ex / 32f) == nx && Math.round(ey / 32f) == ny) return false;
    }
    return true;
  }

  private int magicIndex() {
    return world.location().isOverworld() ? 0 : 1;
  }

  private int itemIndex() {
    return world.location().isOverworld() ? 1 : 2;
  }

  private int menuSize() {
    return world.location().isOverworld() ? 3 : 5;
  }

  /** Casts a field spell (HEAL 1/2/3, PURIFY, ...) through Magic; verified by Kamil's MP dropping. */
  public Map<String, Object> castFieldSpell(int spellId) {
    Map<String, Object> res = new LinkedHashMap<>();
    SpellDef sp = catalog.spell(spellId);
    res.put("spell", sp.name());
    int hp0 = world.hero().hp();
    int mp0 = world.hero().mp();
    res.put("hp_before", hp0);
    res.put("mp_before", mp0);
    String reason = null;
    int idx = world.hero().findSpellIndex(spellId);
    if (inBattle()) reason = "in battle";
    else if (idx < 0) reason = "spell not learned or magic sealed";
    else if (mp0 < sp.mpCost()) reason = "not enough MP";
    else if (!sp.usableInField()) reason = "spell not usable in the field";
    boolean ok = false;
    for (int att = 0; reason == null && att < 3 && !ok; att++) {
      if (!openFieldMenu()) {
        if (inBattle()) reason = "a battle started";
        continue;
      }
      if (!menuCursorTo(RAM_MENU_CURSOR, magicIndex(), menuSize(), 8)) {
        closeMenus();
        continue;
      }
      if (!openSubmenu()) {
        closeMenus();
        continue;
      }
      if (!listCursorTo(RAM_SUB_ROW, idx, 24)) {
        closeMenus();
        continue;
      }
      step("-*2, A*4");
      String cond = "ram16(0x7E1DC8) != " + mp0 + " || sys.battle_mode == 0 || sys.battle_mode == 2";
      stepUntil("-*150", cond);
      if (world.hero().mp() == mp0 && bm() == 1) {
        step("-*2, A*4");   // a target prompt (partner present): first entry = Kamil
        stepUntil("-*150", cond);
      }
      waitText(90);
      closeMenus();
      ok = world.hero().mp() < mp0;
    }
    res.put("ok", ok);
    if (!ok && reason == null) reason = "spell was not cast";
    if (reason != null) res.put("reason", reason);
    res.put("hp_after", world.hero().hp());
    res.put("mp_after", world.hero().mp());
    return res;
  }

  /** Uses a bag item in the field (Item -> list -> Use); verified by the item count dropping. */
  public Map<String, Object> useFieldItem(int itemId) {
    Map<String, Object> res = new LinkedHashMap<>();
    ItemDef it = catalog.item(itemId);
    res.put("item", it.name());
    int c0 = world.hero().bagCount(itemId);
    res.put("count_before", c0);
    res.put("hp_before", world.hero().hp());
    res.put("mp_before", world.hero().mp());
    String reason = null;
    if (inBattle()) reason = "in battle";
    else if (c0 <= 0) reason = "not in the bag";
    boolean ok = false;
    for (int att = 0; reason == null && att < 3 && !ok; att++) {
      int idx = world.hero().findBagIndex(itemId);
      if (!openFieldMenu()) {
        if (inBattle()) reason = "a battle started";
        continue;
      }
      if (!menuCursorTo(RAM_MENU_CURSOR, itemIndex(), menuSize(), 8)) {
        closeMenus();
        continue;
      }
      if (!openSubmenu()) {
        closeMenus();
        continue;
      }
      if (!listCursorTo(RAM_ITEM_ROW, idx, 40)) {
        closeMenus();
        continue;
      }
      step("-*2, A*4, -*20");      // Use / Discard
      if (r8(RAM_SUB_ROW) != 0) menuCursorTo(RAM_SUB_ROW, 0, 2, 4);
      step("-*2, A*4");
      int cnt = c0;
      String cond = "sys.battle_mode == 0 || sys.battle_mode == 2 || ram8(0x7E0096) == 1";
      stepUntil("-*150", cond);
      waitText(90);
      closeMenus();
      cnt = world.hero().bagCount(itemId);
      ok = cnt < c0;
    }
    res.put("ok", ok);
    if (!ok && reason == null) reason = "item was not used";
    if (reason != null) res.put("reason", reason);
    res.put("count_after", world.hero().bagCount(itemId));
    res.put("hp_after", world.hero().hp());
    res.put("mp_after", world.hero().mp());
    return res;
  }

  // ------------------------------------------------------------------------------------------
  // Shops and inns
  // ------------------------------------------------------------------------------------------

  private boolean shopIdle() {
    return bm() == 1 && r8(RAM_SHOP_BSQ_STATE) == 0 && r8(RAM_SHOP_LIST_ACTIVE) == 0 && r8(RAM_SHOP_SELECTED) == 0;
  }

  /** Waits for the buy/sell/Quit window to be active again ("What else would you like?"). */
  private boolean waitShopIdle(int maxFrames, List<String> log) {
    int waited = 0;
    while (waited < maxFrames) {
      if (bm() != 1) return false;
      if (r8(RAM_SHOP_LIST_ACTIVE) == 1 && r8(RAM_SHOP_SELECTED) == 0) {
        step("-*2, B*4, -*30");   // a list is still open: back out to buy/sell/Quit
        waited += 36;
        continue;
      }
      if (shopIdle() && waitText(60)) return true;
      if (r8(RAM_TEXT_DONE) == 1) {
        step("-*2, B*4, -*20");   // a leftover Yes/No prompt: decline it (never accept here)
        waited += 26;
        continue;
      }
      if (textDone() && !shopIdle()) {
        step("-*2, A*4, -*20");   // e.g. "Thank you. X is equipped." waits for A
        waited += 26;
        continue;
      }
      step("-*20");
      waited += 20;
    }
    if (log != null) log.add("shop: buy/sell/Quit window not ready");
    return false;
  }

  /** Presses A (each only after the text finished printing) until gold changes; returns true if it changed. */
  private boolean answerYesUntilGold(int g0, int maxPresses) {
    for (int k = 0; k < maxPresses; k++) {
      if (gold() != g0) return true;
      if (bm() != 1) return false;
      waitText(240);
      if (gold() != g0) return true;
      step("-*2, A*4");
      stepUntil("-*40", goldChanged(g0));
      if (gold() != g0) return true;
      if (shopIdle()) return false;   // the prompt was declined / closed without a sale
    }
    return gold() != g0;
  }

  /**
   * Buy or sell with the clerk in front of Kamil (talk is verified first).
   *
   * <ul>
   *   <li>buy consumables: select row {@code listIndex} of the clerk's list, confirm Yes; stacks cap at 9.</li>
   *   <li>buy equipment (ID >= 0x64): description page -> Yes -> trade-in prompt -> Yes ({@code tradeIn}) or No.
   *       With a trade-in the old piece is sold and the new one equipped. Verified by gold and the equip slot.</li>
   *   <li>sell: the bag list is active right after choosing sell; select the item's bag row and confirm Yes.</li>
   * </ul>
   */
  public Map<String, Object> shop(String mode, int itemId, int count, int listIndex, String facing, boolean tradeIn,
      Budget b) {
    boolean sell = "sell".equalsIgnoreCase(mode);
    ItemDef it = catalog.item(itemId);
    boolean equip = it.isEquipment() && !sell;
    int gold0 = gold();
    int cnt0 = world.hero().bagCount(itemId);
    int slotOff = it.equipSlotOffset();
    int slot0 = slotOff > 0 ? world.hero().equipSlot(slotOff) : -1;
    List<String> log = new ArrayList<>();
    int done = 0;
    String reason = null;
    if (!talk(facing, 3, log)) {
      reason = "no clerk answered (talk failed)";
    } else {
      waitText(180);
      for (int unit = 0; unit < count; unit++) {
        if (b != null && b.expired()) {
          reason = "time budget";
          break;
        }
        if (!sell && !equip && world.hero().bagCount(itemId) >= 9) {
          log.add("stack full (9)");
          break;
        }
        if (sell && world.hero().findBagIndex(itemId) < 0) break;
        if (!waitShopIdle(400, log)) {
          reason = "shop menu not ready";
          break;
        }
        if (!menuCursorTo(RAM_SHOP_BSQ, sell ? 1 : 0, 3, 8)) {
          reason = "could not select " + (sell ? "sell" : "buy");
          break;
        }
        for (int k = 0; k < 4 && r8(RAM_SHOP_LIST_ACTIVE) != 1; k++) {
          waitText(120);
          step("-*2, A*4");
          stepUntil("-*45", "ram8(0x7E09B8) == 1");
        }
        if (r8(RAM_SHOP_LIST_ACTIVE) != 1) {
          reason = "shop list did not open";
          break;
        }
        int target = sell ? world.hero().findBagIndex(itemId) : listIndex;
        waitText(120);                          // "Which would you like?" / "What would you like to sell?"
        if (!listCursorTo(RAM_SHOP_ROW, target, 40)) {
          reason = "could not reach list row " + target;
          break;
        }
        int g0 = gold();
        step("-*2, A*4");
        stepUntil("-*40", "ram8(0x7E09F8) == 1");
        boolean changed;
        if (equip) {
          waitText(240);                       // "X will increase your Defense Power by N." / "won't be better"
          step("-*2, A*4, -*10");              // Yes
          stepUntil("-*40", goldChanged(g0));
          if (gold() == g0 && bm() == 1 && !shopIdle()) {
            waitText(300);                     // "If you trade in what you have, the price will be N G."
            if (gold() == g0) {
              if (!tradeIn) step("-*2, Down*3, -*12");
              step("-*2, A*4");
              stepUntil("-*60", goldChanged(g0));
              if (gold() == g0 && !tradeIn && !shopIdle()) answerYesUntilGold(g0, 2);   // "buy it anyway?" -> Yes
            }
          }
          changed = gold() != g0;
        } else {
          changed = answerYesUntilGold(g0, 4);
        }
        if (!changed) {
          log.add("unit " + unit + ": gold unchanged (cannot " + (sell ? "sell" : "buy") + "?)");
          break;
        }
        log.add(String.format("unit %d: gold %d -> %d", unit, g0, gold()));
        done++;
      }
    }
    closeMenus();
    Map<String, Object> res = new LinkedHashMap<>();
    boolean ok = done >= Math.min(count, 1) && reason == null;
    if (equip && done > 0 && tradeIn && slotOff > 0) {
      ok = ok && world.hero().equipSlot(slotOff) == itemId;
      if (world.hero().equipSlot(slotOff) != itemId) reason = "bought but not equipped";
    }
    if (equip && done > 0 && !tradeIn && world.hero().bagCount(itemId) <= cnt0) {
      ok = false;
      reason = "bought without trade-in but the item is not in the bag";
    }
    res.put("ok", ok);
    if (reason != null) res.put("reason", reason);
    res.put("mode", sell ? "sell" : "buy");
    res.put("item", it.name());
    res.put("item_id", String.format("0x%02X", itemId));
    res.put("done", done);
    res.put("count_before", cnt0);
    res.put("count_after", world.hero().bagCount(itemId));
    res.put("gold_before", gold0);
    res.put("gold_after", gold());
    if (slotOff > 0) {
      res.put("slot_before", String.format("0x%02X", slot0));
      res.put("slot_after", String.format("0x%02X", world.hero().equipSlot(slotOff)));
    }
    res.put("log", log);
    return res;
  }

  /** Rests at the inn clerk in front of Kamil: Talk -> Yes -> sleep; verified by gold and full HP/MP. */
  public Map<String, Object> innRest(String facing, Budget b) {
    List<String> log = new ArrayList<>();
    int g0 = gold();
    Map<String, Object> res = new LinkedHashMap<>();
    res.put("gold_before", g0);
    res.put("hp_before", world.hero().hp());
    res.put("mp_before", world.hero().mp());
    String reason = null;
    if (!talk(facing, 3, log)) {
      reason = "innkeeper did not answer (talk failed)";
    } else {
      waitText(240);                  // "... It costs N G to stay one night. Would you like a room?" + Yes/No
      step("-*2, A*4");               // Yes
      stepUntil("-*60", goldChanged(g0));
      if (gold() == g0) {
        waitText(120);
        step("-*2, A*4");
        stepUntil("-*60", goldChanged(g0));
      }
      // sleep fade + "Your journey is recorded. Come back anytime."
      for (int k = 0; k < 8 && bm() == 1; k++) {
        if (b != null && b.expired()) break;
        waitText(300);
        stepUntil("-*2, A*4, -*30", "sys.battle_mode != 1");
      }
      closeMenus();
      if (gold() == g0) reason = "gold unchanged (not enough gold?)";
    }
    boolean full = world.hero().hp() == world.hero().maxHp() && world.hero().mp() == world.hero().maxMp();
    res.put("ok", reason == null && full);
    if (reason == null && !full) reason = "HP/MP not full after resting";
    if (reason != null) res.put("reason", reason);
    res.put("gold_after", gold());
    res.put("hp_after", world.hero().hp());
    res.put("mp_after", world.hero().mp());
    res.put("log", log);
    return res;
  }
}
