package sylph.plugins.s7;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.plugin.Capabilities;
import sylph.plugin.Panels;
import sylph.plugin.PluginContext;
import sylph.plugin.PluginPanel;
import sylph.plugin.PluginTool;
import sylph.plugin.Schema;
import sylph.plugin.SylphPlugin;
import sylph.plugins.s7.control.Budget;
import sylph.plugins.s7.control.GorsiaDriver;
import sylph.plugins.s7.control.GorsiaPlanner;
import sylph.plugins.s7.control.Locations;
import sylph.plugins.s7.control.PlayerController;
import sylph.plugins.s7.control.SelfTest;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.DungeonLeg;
import sylph.plugins.s7.rom.RomCatalog.ItemDef;
import sylph.plugins.s7.rom.RomCatalog.TownDef;
import sylph.plugins.s7.state.GameWorld;
import sylph.plugins.s7.state.GameWorld.EnemyCombatant;
import sylph.plugins.s7.state.GameWorld.InventorySlot;

/**
 * The 7th Saga (SNES) Object-Oriented Plugin v2.0.0.
 *
 * <p>Layered architecture shared with the Android behavior port:
 * <ul>
 *   <li>{@link RomCatalog} ({@code sylph.plugins.s7.rom}): immutable ROM domain objects
 *       ({@code ItemDef}, {@code SpellDef}, {@code MonsterDef}, {@code TownDef}, {@code RoomMap}).
 *   <li>{@link GameWorld} ({@code sylph.plugins.s7.state}): live OO state model
 *       ({@code HeroState}, {@code InventorySlot}, {@code StoryFlags}, {@code BattleState},
 *       {@code LocationState}).
 *   <li>{@link PlayerController} ({@code sylph.plugins.s7.control}): high-level intent controller
 *       for warping, equipping, field healing, dungeon routing, and Oracle boss combat.
 * </ul>
 */
public final class SeventhSagaPlugin implements SylphPlugin {

  private PluginContext ctx;
  private RomCatalog catalog;
  private GameWorld world;
  private PlayerController player;
  private GorsiaDriver gorsia;
  private Locations locations;
  private String overworldPng;
  private final Map<String, String> townPngCache = new HashMap<>();

  @Override
  public String id() {
    return "s7";
  }

  @Override
  public String version() {
    return "3.0.0";
  }

  @Override
  public String description() {
    return "The 7th Saga OO Engine & Player Plugin v3 (ROM catalog, RAM-verified field UI, locations, Gorsia planner, selftest)";
  }

  @Override
  public Set<String> capabilities() {
    return Set.of(Capabilities.READ, Capabilities.STEP, Capabilities.STATE);
  }

  @Override
  public void onLoad(PluginContext ctx) {
    this.ctx = ctx;
    byte[] rom = ctx.readRom(0, ctx.physicalRomSize());
    this.catalog = new RomCatalog(rom);
    this.world = new GameWorld(GameWorld.fromPluginContext(ctx), catalog);
    this.player = new PlayerController(ctx, world);
    this.gorsia = new GorsiaDriver(player);
    this.locations = new Locations(player);
    ctx.log("loaded OO s7 v" + version() + " for '" + ctx.romTitle() + "' ("
        + catalog.allStrings().size() + " strings, " + catalog.allMonsters().size() + " monsters, "
        + catalog.allSpells().size() + " spells, " + catalog.shops().size() + " shops)");
  }

  // ------------------------------------------------------------------------------------------
  // Map Rendering (Overworld + Town/Dungeon Quadtree)
  // ------------------------------------------------------------------------------------------

  private String overworldPng() {
    if (overworldPng == null) {
      int[] px = new int[512 * 512];
      for (int ty = 0; ty < 512; ty++) {
        for (int tx = 0; tx < 512; tx++) {
          px[ty * 512 + tx] = catalog.isOverworldSolid(tx * 32, ty * 32) ? 0xFF1B2A41 : 0xFF3E7D46;
        }
      }
      overworldPng = ctx.encodePng(px, 512, 512);
    }
    return overworldPng;
  }

  private Map<String, Object> townMapSection() {
    byte[] raw = ctx.readWram(0x0790, 20);
    int mw = (raw[0] & 0xFF) | ((raw[1] & 0xFF) << 8);
    int mh = (raw[2] & 0xFF) | ((raw[3] & 0xFF) << 8);
    int p0 = RomCatalog.hirom(raw[6] & 0xFF, (raw[4] & 0xFF) | ((raw[5] & 0xFF) << 8));
    int p1 = RomCatalog.hirom(raw[9] & 0xFF, (raw[7] & 0xFF) | ((raw[8] & 0xFF) << 8));
    int p2 = RomCatalog.hirom(raw[12] & 0xFF, (raw[10] & 0xFF) | ((raw[11] & 0xFF) << 8));
    int p3 = RomCatalog.hirom(raw[15] & 0xFF, (raw[13] & 0xFF) | ((raw[14] & 0xFF) << 8));
    if (mw <= 0 || mh <= 0 || mw > 256 || mh > 256) {
      return Panels.text("No town/dungeon map data");
    }
    int tilesW = mw * 4;
    int tilesH = mh * 4;
    String key = tilesW + "x" + tilesH + "@" + p0 + "/" + p1 + "/" + p2 + "/" + p3;
    final int cell = 4;
    String png = townPngCache.get(key);
    if (png == null) {
      int w = tilesW * cell;
      int h = tilesH * cell;
      int[] px = new int[w * h];
      java.util.Arrays.fill(px, 0xFF101722);
      for (int ty = 0; ty < tilesH; ty++) {
        for (int tx = 0; tx < tilesW; tx++) {
          int m = catalog.mapEdgeMask32(tx * 32, ty * 32, mw, p0, p1, p2, p3);
          int fill = m == 0x0F ? 0xFF1B2A41 : 0xFF5C6B7D;
          for (int yy = 0; yy < cell; yy++) {
            for (int xx = 0; xx < cell; xx++) {
              int c = fill;
              if (m != 0x0F) {
                if ((m & 8) != 0 && yy == 0) c = 0xFF0B0F15;
                if ((m & 4) != 0 && yy == cell - 1) c = 0xFF0B0F15;
                if ((m & 2) != 0 && xx == 0) c = 0xFF0B0F15;
                if ((m & 1) != 0 && xx == cell - 1) c = 0xFF0B0F15;
              }
              px[(ty * cell + yy) * w + tx * cell + xx] = c;
            }
          }
        }
      }
      png = ctx.encodePng(px, w, h);
      if (townPngCache.size() > 64) townPngCache.clear();
      townPngCache.put(key, png);
    }
    List<Map<String, Object>> markers = new ArrayList<>();
    int hx = world.location().tileX();
    int hy = world.location().tileY();
    markers.add(Panels.marker(hx * cell + cell / 2, hy * cell + cell / 2, "Kamil", "lime"));
    for (long k : world.location().activeNpcTiles()) {
      int nx = (int) (k >> 32);
      int ny = (int) k;
      markers.add(Panels.marker(nx * cell + cell / 2, ny * cell + cell / 2, "", "orange"));
    }
    return Panels.image(png, tilesW * cell, tilesH * cell,
        String.format("%dx%d tiles, %s", tilesW, tilesH, world.location().summary()), markers);
  }

  private Map<String, Object> mapSection() {
    if (world.location().isOverworld()) {
      int hx = world.location().tileX();
      int hy = world.location().tileY();
      return Panels.image(overworldPng(), 512, 512,
          String.format("Overworld 512x512 tiles — Kamil at (%d, %d)", hx, hy),
          List.of(Panels.marker(hx, hy, "Kamil", "red")));
    }
    return townMapSection();
  }

  // ------------------------------------------------------------------------------------------
  // Web Console Panels (Powered by OO GameWorld & RomCatalog)
  // ------------------------------------------------------------------------------------------

  private static String hpColor(int hp, int max) {
    if (max <= 0) return "gray";
    double r = hp / (double) max;
    return r > 0.5 ? "green" : (r > 0.25 ? "amber" : "red");
  }

  private Map<String, Object> heroHud() {
    var h = world.hero();
    int hp = h.hp(), maxHp = h.maxHp();
    List<Object> sections = new ArrayList<>();
    sections.add(Panels.bars(
        Panels.bar("HP", hp, maxHp, hpColor(hp, maxHp)),
        Panels.bar("MP", h.mp(), h.maxMp(), "blue")));
    sections.add(Panels.kv(
        "ATK / GRD", h.effectiveAttack() + " / " + h.effectiveGuard(),
        "Gold", String.format("%,d", h.gold())));
    List<EnemyCombatant> en = world.battle().enemies();
    if (!en.isEmpty()) {
      List<Map<String, Object>> bars = new ArrayList<>();
      for (EnemyCombatant e : en) {
        String label = e.displayName() + " (Grd " + e.guard() + (e.monsterDef() != null && e.monsterDef().isWeakToFire() ? " \uD83D\uDD25" : "") + ")";
        bars.add(Panels.bar(label, e.hp(), Math.max(e.hp(), e.maxHp()), e.hp() == 0 ? "gray" : "red"));
      }
      @SuppressWarnings("unchecked")
      Map<String, Object>[] arr = bars.toArray(new Map[0]);
      sections.add(Panels.bars(arr));
    }
    List<String> bf = h.buffsAndStatuses();
    if (!bf.isEmpty()) {
      List<Object> chips = new ArrayList<>();
      for (String b : bf) {
        chips.add(b);
        chips.add(b.contains("Poison") || b.contains("Sealed") || b.contains("Paralyze") ? "red" : "cyan");
      }
      sections.add(Panels.badges(chips.toArray()));
    }
    return Panels.panelWithSubtitle("Lv " + h.level() + " \u00B7 " + world.location().summary(), sections.toArray());
  }

  private Map<String, Object> statsCard() {
    var h = world.hero();
    Map<String, Object> kv = new LinkedHashMap<>();
    kv.put("Level", h.level());
    kv.put("HP", h.hp() + " / " + h.maxHp());
    kv.put("MP", h.mp() + " / " + h.maxMp());
    kv.put("Attack", h.effectiveAttack() + " (base " + h.basePower() + ")");
    kv.put("Guard", h.effectiveGuard() + " (base " + h.baseGuard() + ")");
    kv.put("Magic / Speed", h.magic() + " / " + h.speed());
    ItemDef w = h.equippedWeapon(), a = h.equippedArmor(), s = h.equippedShield();
    kv.put("Weapon", w != null ? w.name() + " (+" + w.statBonus() + ")" : "-");
    kv.put("Armor", a != null ? a.name() + " (+" + a.statBonus() + ")" : "-");
    kv.put("Shield", s != null ? s.name() + " (+" + s.statBonus() + ")" : "-");
    kv.put("EXP", String.format("%,d", h.exp()));
    kv.put("Gold", String.format("%,d", h.gold()));
    kv.put("Location", world.location().summary());
    kv.put("Story Flags", String.join(", ", world.flags().activeSummary()));
    List<String> towns = world.location().visitedTowns().stream().map(TownDef::name).toList();
    return Panels.panel(Panels.kv(kv), Panels.text("Warp towns (" + towns.size() + "): " + String.join(", ", towns)));
  }

  private Map<String, Object> inventoryCard() {
    List<List<Object>> rows = new ArrayList<>();
    for (InventorySlot s : world.hero().inventory()) {
      ItemDef it = s.item();
      rows.add(List.of(
          s.slotIndex(),
          it.name(),
          String.format("0x%02X", it.id()),
          it.kind().name(),
          s.count()));
    }
    return Panels.panelWithSubtitle(rows.size() + " / 24 slots",
        Panels.table(List.of("#", "Item", "ID", "Kind", "Qty"), rows));
  }

  @Override
  public List<PluginPanel> panels() {
    return List.of(
        PluginPanel.hud("hero", "Kamil", this::heroHud).withRefreshMs(400),
        PluginPanel.card("stats", "Kamil \u2014 OO Stats", this::statsCard),
        PluginPanel.card("inventory", "Inventory", this::inventoryCard).withRefreshMs(1500),
        PluginPanel.card("map", "Map", () -> Panels.panel(mapSection())).withRefreshMs(1500));
  }

  // ------------------------------------------------------------------------------------------
  // Agent Tools (Read Queries + High-Level OO Player Actions)
  // ------------------------------------------------------------------------------------------

  private static Set<Integer> intSet(Object raw) {
    Set<Integer> out = new LinkedHashSet<>();
    if (raw instanceof List<?> lst) {
      for (Object o : lst) {
        if (o instanceof Number n) out.add(n.intValue());
        else if (o instanceof String s && !s.isBlank()) out.add(Budget.intArg(Map.of("v", s), "v", -1));
      }
    }
    out.remove(-1);
    return out;
  }

  /** {"0x29": 9, "53": 9} or [[41, 9], [53, 9]] -> {id: qty}. */
  private Map<Integer, Integer> itemQty(Object raw) {
    Map<Integer, Integer> out = new LinkedHashMap<>();
    if (raw instanceof Map<?, ?> m) {
      for (Map.Entry<?, ?> e : m.entrySet()) {
        ItemDef it = catalog.findItem(String.valueOf(e.getKey()));
        if (it != null && e.getValue() instanceof Number n) out.put(it.id(), n.intValue());
      }
    } else if (raw instanceof List<?> lst) {
      for (Object o : lst) {
        if (o instanceof List<?> pair && pair.size() == 2) {
          ItemDef it = catalog.findItem(String.valueOf(pair.get(0) instanceof Number n0 ? n0.intValue() : pair.get(0)));
          if (it != null && pair.get(1) instanceof Number q) out.put(it.id(), q.intValue());
        }
      }
    }
    return out;
  }

  private Locations.Location location(Map<String, Object> args) {
    Locations.Location loc = Locations.find(Budget.strArg(args, "location", "airship"));
    if (loc == null) throw new IllegalArgumentException("unknown location; known: "
        + Locations.ALL.stream().map(Locations.Location::id).toList());
    return loc;
  }

  @Override
  public List<PluginTool> tools() {
    List<PluginTool> t = new ArrayList<>();
    // ---------------- read-only queries ----------------
    t.add(PluginTool.of("status", "Full OO GameWorld snapshot: HeroState, LocationState, BattleState (enemy names from the battle ID), StoryFlags & Warp Towns",
        args -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("hero", world.hero().toMap());
          m.put("location", world.location().summary());
          m.put("game_mode", world.location().gameMode());
          m.put("battle_mode", world.battle().battleMode());
          m.put("enemies", world.battle().enemies().stream().map(EnemyCombatant::toMap).toList());
          m.put("story_flags", world.flags().activeSummary());
          m.put("magic_sealed", world.flags().isMagicSealed());
          m.put("warp_towns", world.location().visitedTowns().stream().map(TownDef::name).toList());
          m.put("p2", String.format("%04X", world.battle().prng2()));
          m.put("frame", ctx.frame());
          return m;
        }));
    t.add(PluginTool.of("inventory", "Decoded OO InventoryBag ($7E:4C00) with ItemDef kind, stat bonus & battle usability",
        args -> {
          Map<String, Object> m = new LinkedHashMap<>();
          m.put("items", world.hero().inventory().stream().map(InventorySlot::toMap).toList());
          m.put("free_slots", 24 - world.hero().inventory().size());
          return m;
        }));
    t.add(PluginTool.of("item_name", "Lookup ItemDef metadata by ID or name from RomCatalog",
        Schema.object("id", Schema.prop("integer", "Item ID, e.g. 191 (0xBF Immo shield)"),
            "name", Schema.prop("string", "", "Alternatively an item name, e.g. 'Immo'")),
        args -> {
          ItemDef it = args.get("id") != null ? catalog.item(Budget.intArg(args, "id", 0))
              : catalog.findItem(Budget.strArg(args, "name", ""));
          if (it == null) throw new IllegalArgumentException("unknown item");
          return it.toMap();
        }));
    t.add(PluginTool.of("monster", "Lookup a ROM monster by battle ID ($C0:7348 + (id-2)*42): stats, spells+weights, resists, gold, EXP",
        Schema.object("id", Schema.prop("integer", "Battle ID, e.g. 71 (0x47 Serpint), 40 (0x28 Gorsia)")),
        args -> {
          RomCatalog.MonsterDef m = catalog.monsterByBattleId(Budget.intArg(args, "id", -1));
          if (m == null) throw new IllegalArgumentException("battle ID out of range 0x02..0x61");
          Map<String, Object> r = new LinkedHashMap<>(m.toMap());
          List<String> sp = new ArrayList<>();
          for (int i = 0; i < 8; i++) {
            if (m.spellIds()[i] != 0) sp.add(catalog.spell(m.spellIds()[i]).name() + " w" + m.spellWeights()[i]);
          }
          r.put("spell_names", sp);
          return r;
        }));
    t.add(PluginTool.of("names", "Query RomCatalog tables: towns | monsters | spells | items | shops | strings",
        Schema.object("table", Schema.prop("string", "towns", "towns | monsters | spells | items | shops | strings")),
        args -> {
          String tb = Budget.strArg(args, "table", "towns");
          Object out = switch (tb) {
            case "monsters" -> catalog.allMonsters().stream()
                .map(m -> String.format("0x%02X %s Lv%d HP%d", m.battleId(), m.name(), m.level(), m.hp())).toList();
            case "spells" -> catalog.allSpells().stream().map(RomCatalog.SpellDef::toMap).toList();
            case "items" -> catalog.allItems().stream().map(i -> String.format("0x%02X %s %s", i.id(), i.name(), i.kind())).toList();
            case "shops" -> catalog.shops().stream().filter(s -> !s.items().isEmpty() || !s.equipment().isEmpty())
                .map(s -> s.toMap(catalog)).toList();
            case "strings" -> new ArrayList<>(catalog.allStrings());
            default -> new ArrayList<>(catalog.allStrings().subList(0, Math.min(40, catalog.allStrings().size())));
          };
          return Map.of("table", tb, "names", out);
        }));
    t.add(PluginTool.of("map", "Current overworld or town/dungeon map as a base64 PNG with Kamil & NPC markers",
        args -> mapSection()));
    t.add(PluginTool.of("locations", "Data-driven service locations (inn/item/weapon/armor rooms) with ROM shop lists and inn price",
        args -> Map.of("locations", Locations.ALL.stream().map(l -> l.toMap(catalog)).toList())));
    t.add(PluginTool.of("gorsia_script", "Predict Gorsia's next N actions from PRNG-2 ($7E:0070) and his current MP (ROM AI $C4:5741)",
        Schema.object("n", Schema.prop("integer", 20, "Number of actions")),
        args -> {
          int n = Budget.intArg(args, "n", 20);
          GorsiaPlanner.S s = gorsia.readState();
          return Map.of("p2", String.format("0x%04X", s.p2), "gorsia_mp", s.gMp, "actions", GorsiaPlanner.scriptNames(s, n));
        }));
    t.add(PluginTool.of("gorsia_plan", "Gorsia planner verdict for the current PRNG-2 seed/state: setup-safe, worst-case result, simulated win rate, script, next move",
        Schema.object(
            "seeds", Schema.prop("integer", 40, "Random-roll simulations for the win-rate estimate"),
            "depth", Schema.prop("integer", 3, "Planner lookahead depth")),
        args -> gorsia.verdict(Budget.intArg(args, "seeds", 40), Budget.intArg(args, "depth", 3))));

    // ---------------- field actions ----------------
    t.add(PluginTool.of("warp", "Warp to a visited town by name or ID using the Wind Rune",
        Schema.object("town", Schema.prop("string", "Town name (e.g. 'Guanta', 'Padal', 'Tiffana') or hex ID ('0x1A')")),
        args -> player.warpToTown(String.valueOf(args.get("town")))));
    t.add(PluginTool.of("equip", "Equip a weapon, armor, shield, or accessory from the bag by name or ID",
        Schema.object("item", Schema.prop("string", "Item name (e.g. 'Vict', 'Kryn') or hex ID ('0xBF')")),
        args -> player.equipItem(String.valueOf(args.get("item")))));
    t.add(PluginTool.of("heal", "Field heal with RAM-verified menus: cure poison, then HEAL 3/2/1 (or potions) until HP >= 88%; works on the overworld, in towns and dungeons",
        Schema.object("preserve_mp", Schema.prop("boolean", false, "If true, use potions instead of MP spells"),
            "mode", Schema.prop("string", "auto", "auto (>= 88% HP) | efficient (HEAL 2 top-ups while >= 60 HP missing)")),
        args -> "efficient".equals(Budget.strArg(args, "mode", "auto")) ? player.fieldHealEfficient()
            : player.autoFieldHeal(Budget.boolArg(args, "preserve_mp", false))));
    t.add(PluginTool.of("cast", "Cast one field spell by ID or name (e.g. 0x19 HEAL 2, 0x1A HEAL 3, 0x2D PURIFY); verified by the MP drop",
        Schema.object("spell", Schema.prop("string", "Spell ID or name")),
        args -> {
          RomCatalog.SpellDef sp = catalog.findSpell(Budget.strArg(args, "spell", ""));
          if (sp == null) throw new IllegalArgumentException("unknown spell");
          return player.ui.castFieldSpell(sp.id());
        }));
    t.add(PluginTool.of("use_item", "Use one bag item in the field (Item -> Use), e.g. 0x12 MHerb 2; verified by the count drop",
        Schema.object("item", Schema.prop("string", "Item ID or name")),
        args -> {
          ItemDef it = catalog.findItem(Budget.strArg(args, "item", ""));
          if (it == null) throw new IllegalArgumentException("unknown item");
          return player.ui.useFieldItem(it.id());
        }));
    t.add(PluginTool.of("search", "Face a direction and Search the tile/chest (town/dungeon menu; the overworld has no Search)",
        Schema.object("dir", Schema.prop("string", "Up", "Facing direction: Up | Down | Left | Right")),
        args -> player.searchTile(Budget.strArg(args, "dir", Budget.strArg(args, "facing", "Up")))));
    t.add(PluginTool.of("settle", "Wait until the map transition/fade finished and the hero position is stable (use after doors and warps)",
        Schema.object("max_frames", Schema.prop("integer", 300, "Frame cap")),
        args -> {
          boolean ok = player.ui.waitMapSettled(Budget.intArg(args, "max_frames", 300));
          return Map.of("ok", ok, "x", world.location().pixelX(), "y", world.location().pixelY(),
              "location", world.location().summary());
        }));
    t.add(PluginTool.of("talk", "Talk to an NPC (verified: idle hero, Talk cursor, conversation flag; retries) or step onto a trigger, then advance dialogue",
        Schema.object(
            "dir", Schema.prop("string", "Up", "Facing direction for Talk: Up | Down | Left | Right"),
            "presses", Schema.prop("integer", 35, "Number of A button presses to advance dialogue"),
            "step_dir", Schema.prop("string", "", "Optional step direction onto a step-on trigger before dialogue"),
            "step_frames", Schema.prop("integer", 0, "Optional step frames onto a step-on trigger"),
            "until_battle", Schema.prop("boolean", false, "If true, stop as soon as battle starts and wait for battle menu")),
        args -> player.talkToNpc(Budget.strArg(args, "dir", Budget.strArg(args, "facing", "Up")),
            Budget.intArg(args, "presses", 35), Budget.strArg(args, "step_dir", ""), Budget.intArg(args, "step_frames", 0),
            Budget.boolArg(args, "until_battle", false))));
    t.add(PluginTool.of("shop", "Buy or sell with the clerk in front of Kamil (verified talk + RAM cursors; equipment: description, Yes, trade-in Yes/No; stacks cap at 9)",
        Schema.object(
            "mode", Schema.prop("string", "buy", "buy | sell"),
            "item", Schema.prop("integer", "Item ID"),
            "count", Schema.prop("integer", 1, "Quantity"),
            "list_index", Schema.prop("integer", -1, "Row in the clerk's buy list (default: looked up in the location's ROM shop table)"),
            "location", Schema.prop("string", "airship", "Location used to look up list_index"),
            "trade_in", Schema.prop("boolean", true, "Equipment: trade in the currently equipped piece (Yes) or keep it (No)"),
            "facing", Schema.prop("string", "Up", "Direction to face the clerk"),
            "max_seconds", Schema.prop("integer", 300, "Wall-clock budget")),
        args -> {
          int item = Budget.intArg(args, "item", -1);
          int idx = Budget.intArg(args, "list_index", -1);
          if (idx < 0 && !"sell".equals(Budget.strArg(args, "mode", "buy"))) {
            RomCatalog.ShopDef s = catalog.shop(location(args).shopIndex());
            idx = s != null ? s.listIndexOf(item) : -1;
            if (idx < 0) throw new IllegalArgumentException("item not in the location's shop list; pass list_index");
          }
          return player.shopTransaction(Budget.strArg(args, "mode", "buy"), item, Budget.intArg(args, "count", 1),
              Math.max(0, idx), Budget.strArg(args, "facing", "Up"), Budget.boolArg(args, "trade_in", true),
              Budget.intArg(args, "max_seconds", 300));
        }));
    t.add(PluginTool.of("rest", "Rest at a location's inn (walks there from the overworld/main room/corridor/rooms; verified by gold and full HP/MP)",
        Schema.object(
            "location", Schema.prop("string", "airship", "Location id (see plugin_s7_locations)"),
            "leave", Schema.prop("boolean", false, "Walk back out to the overworld afterwards"),
            "on_battle", Schema.prop("string", "fight", "Overworld battles on the way: fight | escape | reroll"),
            "max_seconds", Schema.prop("integer", 300, "Wall-clock budget")),
        args -> {
          Budget b = new Budget(Budget.intArg(args, "max_seconds", 300));
          Locations.Location loc = location(args);
          Map<String, Object> r = locations.rest(loc, Budget.strArg(args, "on_battle", "fight"), b);
          if (Budget.boolArg(args, "leave", false)) r.put("leave", locations.leaveToOverworld(loc, b).get("ok"));
          return r;
        }));
    t.add(PluginTool.of("restock", "Buy items up to target counts at a location (rows from the ROM shop table; equipment via the weapon/armor clerk with trade-in)",
        Schema.object(
            "items", Schema.prop("object", "Targets, e.g. {\"0x29\": 9, \"0x35\": 9} or [[41, 9], [53, 9]] (item ID or name -> count)"),
            "absolute", Schema.prop("boolean", true, "true: buy up to the target count; false: buy that many more"),
            "trade_in", Schema.prop("boolean", true, "Equipment purchases trade in the equipped piece"),
            "location", Schema.prop("string", "airship", "Location id"),
            "leave", Schema.prop("boolean", false, "Walk back out to the overworld afterwards"),
            "on_battle", Schema.prop("string", "fight", "Overworld battles on the way: fight | escape | reroll"),
            "max_seconds", Schema.prop("integer", 600, "Wall-clock budget")),
        args -> {
          Budget b = new Budget(Budget.intArg(args, "max_seconds", 600));
          Locations.Location loc = location(args);
          Map<Integer, Integer> want = itemQty(args.get("items"));
          if (want.isEmpty()) throw new IllegalArgumentException("items is empty");
          Map<String, Object> r = locations.buyMany(loc, want, Budget.boolArg(args, "absolute", true),
              Budget.boolArg(args, "trade_in", true), Budget.strArg(args, "on_battle", "fight"), b);
          if (Budget.boolArg(args, "leave", false)) r.put("leave", locations.leaveToOverworld(loc, b).get("ok"));
          return r;
        }));
    t.add(PluginTool.of("goto_spot", "Walk to a location's service spot (inn | item | weapon | armor | overworld) with settled transitions",
        Schema.object(
            "location", Schema.prop("string", "airship", "Location id"),
            "role", Schema.prop("string", "inn", "inn | item | weapon | armor | overworld (leave to the overworld)"),
            "on_battle", Schema.prop("string", "fight", "fight | escape | reroll"),
            "max_seconds", Schema.prop("integer", 300, "Wall-clock budget")),
        args -> {
          Budget b = new Budget(Budget.intArg(args, "max_seconds", 300));
          Locations.Location loc = location(args);
          String role = Budget.strArg(args, "role", "inn");
          return "overworld".equals(role) ? locations.leaveToOverworld(loc, b)
              : locations.gotoSpot(loc, role, Budget.strArg(args, "on_battle", "fight"), b);
        }));

    // ---------------- navigation ----------------
    t.add(PluginTool.of("route_dungeon", "Compute multi-room BFS dungeon route from current room header to goal header offset(s)",
        Schema.object("goals", Schema.prop("array", "Target room header offsets in Bank $D5/$C5 (e.g. [60596])")),
        args -> {
          List<DungeonLeg> route = catalog.solveDungeonRoute(
              world.location().headerBank(), world.location().headerOffset(),
              world.location().pixelX(), world.location().pixelY(), intSet(args.get("goals")));
          List<Map<String, Object>> legs = new ArrayList<>();
          for (DungeonLeg leg : route) {
            legs.add(Map.of(
                "from", String.format("$%02X:%04X", leg.fromBank(), leg.fromOffset()),
                "warp_x", leg.warp().pixelX(),
                "warp_y", leg.warp().pixelY(),
                "op", leg.warp().op(),
                "to", String.format("$%02X:%04X", leg.toBank(), leg.toOffset())));
          }
          return Map.of("legs", legs, "count", legs.size());
        }));
    t.add(PluginTool.of("walk_to", "Walk/ratchet to (x, y) in the current town or dungeon room with automatic encounter escape & field heal",
        Schema.object(
            "x", Schema.prop("integer", "Target pixel X (32-pixel aligned)"),
            "y", Schema.prop("integer", "Target pixel Y (32-pixel aligned)"),
            "avoid_npcs", Schema.prop("boolean", false, "Avoid wandering NPCs")),
        args -> player.ratchetDungeonTo(Budget.intArg(args, "x", 0), Budget.intArg(args, "y", 0),
            Budget.boolArg(args, "avoid_npcs", false))));
    t.add(PluginTool.of("enter_door", "Walk to a door or stair at (x, y), step onto it and wait until the new map has settled",
        Schema.object(
            "x", Schema.prop("integer", "Door/stair pixel X"),
            "y", Schema.prop("integer", "Door/stair pixel Y"),
            "dir", Schema.prop("string", "", "Optional explicit entry direction: Up | Down | Left | Right"),
            "avoid_npcs", Schema.prop("boolean", false, "Avoid wandering NPCs"),
            "stair", Schema.prop("boolean", false, "If true, use dungeon stair ratchet")),
        args -> {
          int x = Budget.intArg(args, "x", 0);
          int y = Budget.intArg(args, "y", 0);
          Object dirObj = args.getOrDefault("dir", args.get("facing"));
          String dir = dirObj != null ? String.valueOf(dirObj) : null;
          boolean avoid = Budget.boolArg(args, "avoid_npcs", false);
          if (Budget.boolArg(args, "stair", false) || world.location().isDungeon()) {
            Map<String, Object> r = new LinkedHashMap<>(player.ratchetToStair(x, y, avoid));
            r.put("settled", player.ui.waitMapSettled(240));
            return r;
          }
          int hdr0 = player.ui.header();
          player.enterDoor(x, y, dir, avoid);
          Map<String, Object> r = new LinkedHashMap<>();
          r.put("ok", player.ui.header() != hdr0);
          r.put("x", world.location().pixelX());
          r.put("y", world.location().pixelY());
          r.put("game_mode", world.location().gameMode());
          r.put("header", String.format("$%02X:%04X", world.location().headerBank(), world.location().headerOffset()));
          return r;
        }));
    t.add(PluginTool.of("navigate_dungeon", "Traverse a multi-floor dungeon to any target room header offset(s)",
        Schema.object("goals", Schema.prop("array", "Target room header offsets in Bank $D5/$C5 (e.g. [62618] for $D5:F49A)")),
        args -> player.navigateDungeonToHeader(intSet(args.get("goals")))));
    t.add(PluginTool.of("travel_overworld", "Travel across the overworld to (x, y): mode fast (BFS + 4-tile legs, on_battle fight|escape|reroll, settled arrival) or lookahead (legacy sim-lookahead walker)",
        Schema.object(
            "x", Schema.prop("integer", "Target overworld pixel X"),
            "y", Schema.prop("integer", "Target overworld pixel Y"),
            "mode", Schema.prop("string", "fast", "fast | lookahead (legacy)"),
            "on_battle", Schema.prop("string", "fight", "fast mode: fight | escape | reroll (parallel sylph_sim picks a battle-free leg timing)"),
            "enter_wait", Schema.prop("integer", 0, "Frames to wait on the goal tile (entrances, e.g. 150 for Saro's Airship)"),
            "avoid_entrances", Schema.prop("boolean", true, "fast mode: route around other town/dungeon entrances"),
            "max_legs", Schema.prop("integer", 120, "fast mode: leg cap"),
            "max_seconds", Schema.prop("integer", 600, "Wall-clock budget")),
        args -> {
          int x = Budget.intArg(args, "x", 0);
          int y = Budget.intArg(args, "y", 0);
          if ("lookahead".equals(Budget.strArg(args, "mode", "fast"))) return player.travelOverworldTo(x, y);
          return player.travelOverworldFast(x, y, Budget.strArg(args, "on_battle", "fight"),
              Budget.intArg(args, "max_legs", 120), Budget.intArg(args, "enter_wait", 0),
              Budget.boolArg(args, "avoid_entrances", true), new Budget(Budget.intArg(args, "max_seconds", 600)));
        }));
    t.add(PluginTool.of("save_checkpoint", "Close open field menus, verify untainted status, and save a playthrough checkpoint",
        Schema.object(
            "slot", Schema.prop("string", "Checkpoint slot name"),
            "title", Schema.prop("string", "Checkpoint title"),
            "description", Schema.prop("string", "Checkpoint description")),
        args -> player.saveClean(
            String.valueOf(args.get("slot")),
            Budget.strArg(args, "title", ""),
            Budget.strArg(args, "description", ""))));

    // ---------------- battles ----------------
    t.add(PluginTool.of("battle_action", "Execute one battle command for Kamil and wait for the next command menu (attack | defend | escape | item | spell)",
        Schema.object(
            "kind", Schema.prop("string", "attack", "attack | defend | escape | item | spell"),
            "arg", Schema.prop("integer", 0, "Item ID (item) or spell ID (spell)")),
        args -> player.battleAction(Budget.strArg(args, "kind", "attack"), Budget.intArg(args, "arg", 0))));
    t.add(PluginTool.of("fight_battle", "Win (or safely escape) the current random battle: heal on worst-case threat, PETRIFY/B Aglty/B Power, Defend-charge, else attack",
        Schema.object(
            "use_buffs", Schema.prop("boolean", true, "Use B Aglty / B Power against tough or fast enemies"),
            "max_turns", Schema.prop("integer", 40, "Turn cap"),
            "recover", Schema.prop("boolean", false, "Save-state recovery: re-fight with potions, then escape, if Kamil would fall")),
        args -> Budget.boolArg(args, "recover", false)
            ? player.fightWithRecovery(Budget.boolArg(args, "use_buffs", true), Budget.intArg(args, "max_turns", 40))
            : player.fightNormalBattle(Budget.boolArg(args, "use_buffs", true), Budget.intArg(args, "max_turns", 40))));
    t.add(PluginTool.of("fight_boss", "Story-boss oracle (save-state backtracking with heals/buffs/fire magic). Emperor Gorsia is delegated to fight_gorsia v3",
        Schema.object(
            "buffs", Schema.prop("array", "Optional list of buff item IDs (e.g. [95, 96] for Star & Moon Runes)"),
            "allow_town_mode", Schema.prop("boolean", false, "Allow battle ending in game.mode == 4")),
        args -> {
          if (gorsia.gorsiaBattle()) return gorsia.fight(3, 200, 30, 1500);
          List<Integer> buffs = new ArrayList<>(intSet(args.get("buffs")));
          return player.fightBossBattle(buffs, Budget.boolArg(args, "allow_town_mode", false));
        }));
    t.add(PluginTool.of("fight_gorsia", "Gorsia v3: worst-case-safe depth-3 planner (Kamil acts first, PRNG-2 script known) + battle_action loop; per-round save state only as bounded fallback",
        Schema.object(
            "depth", Schema.prop("integer", 3, "Planner lookahead depth"),
            "max_turns", Schema.prop("integer", 200, "Round cap"),
            "max_reloads", Schema.prop("integer", 30, "Reloads allowed after Kamil falls (forced risks only)"),
            "max_seconds", Schema.prop("integer", 1500, "Wall-clock budget")),
        args -> gorsia.fight(Budget.intArg(args, "depth", 3), Budget.intArg(args, "max_turns", 200),
            Budget.intArg(args, "max_reloads", 30), Budget.intArg(args, "max_seconds", 1500))));
    t.add(PluginTool.of("tune_gorsia_seed", "Tune PRNG-2 near Gorsia's door: random battle, B Aglty + Defend, escape when the seed is setup-safe, walk back, verify p2 unchanged",
        Schema.object(
            "door_x", Schema.prop("integer", 4288, "Door stand X (Final Fortress top floor)"),
            "door_y", Schema.prop("integer", 3584, "Door stand Y"),
            "max_battles", Schema.prop("integer", 6, "Battles to try"),
            "max_laps", Schema.prop("integer", 40, "Walking laps per battle search"),
            "window", Schema.prop("integer", 400, "Max PRNG-2 cycle offset to search per battle"),
            "mp_target", Schema.prop("integer", 0, "After returning, drink MHerb 2 until MP reaches this (0 = off)"),
            "max_seconds", Schema.prop("integer", 900, "Wall-clock budget")),
        args -> gorsia.tuneSeed(Budget.intArg(args, "door_x", 4288), Budget.intArg(args, "door_y", 3584),
            Budget.intArg(args, "max_battles", 6), Budget.intArg(args, "max_laps", 40), Budget.intArg(args, "window", 400),
            Budget.intArg(args, "mp_target", 0), Budget.intArg(args, "max_seconds", 900))));
    t.add(PluginTool.of("grind", "Grind overworld random battles near the current spot (save-state safe; formation re-rolls; stops on budget, level, or supplies)",
        Schema.object(
            "battles", Schema.prop("integer", 10, "Max battles"),
            "max_seconds", Schema.prop("integer", 600, "Wall-clock budget"),
            "use_buffs", Schema.prop("boolean", true, "Use B Aglty / B Power"),
            "stop_at_level", Schema.prop("integer", 0, "Stop when Kamil reaches this level (0 = off)"),
            "min_buffs", Schema.prop("integer", 1, "Stop when B Power count drops below this"),
            "avoid_ids", Schema.prop("array", "Battle IDs whose formations are re-rolled (default Dogun 0x57, K.Night 0x52, Reaper 0x0F, S.Demon 0x42, F.Witch 0x54)"),
            "max_rerolls", Schema.prop("integer", 24, "Max formation re-rolls per encounter"),
            "max_enemies", Schema.prop("integer", 3, "Re-roll formations with more monsters than this")),
        args -> {
          Set<Integer> avoid = args.get("avoid_ids") instanceof List<?> ? intSet(args.get("avoid_ids"))
              : new HashSet<>(Set.of(0x57, 0x52, 0x0F, 0x42, 0x54));
          return player.grindBattles(Budget.intArg(args, "battles", 10), Budget.intArg(args, "max_seconds", 600),
              Budget.boolArg(args, "use_buffs", true), Budget.intArg(args, "stop_at_level", 0),
              Budget.intArg(args, "min_buffs", 1), avoid, Budget.intArg(args, "max_rerolls", 24),
              Budget.intArg(args, "max_enemies", 3));
        }));
    t.add(PluginTool.of("grind_session", "Grind near a location with inn/restock trips: grind calls + rest (+ restock B Power/B Aglty) until a level or time cap",
        Schema.object(
            "location", Schema.prop("string", "airship", "Location id for rest/restock trips"),
            "spot_x", Schema.prop("integer", 2752, "Grind spot overworld pixel X (default tile 86,140 near Saro's Airship)"),
            "spot_y", Schema.prop("integer", 4480, "Grind spot overworld pixel Y"),
            "stop_at_level", Schema.prop("integer", 0, "Stop at this level (0 = off)"),
            "battles_per_call", Schema.prop("integer", 12, "Battles per grind call"),
            "avoid_ids", Schema.prop("array", "Battle IDs to re-roll (default by level: K.Night 0x52 below Lv 56, Reaper 0x0F, S.Demon 0x42, F.Witch 0x54)"),
            "max_enemies", Schema.prop("integer", 0, "Re-roll formations with more monsters (default 1 below Lv 52, else 2)"),
            "restock", Schema.prop("object", "Restock targets, default {\"0x29\": 9, \"0x35\": 9}"),
            "max_seconds", Schema.prop("integer", 1800, "Wall-clock budget")),
        args -> grindSession(args)));

    // ---------------- verification ----------------
    t.add(PluginTool.of("selftest", "Save the live state, run scenario checks from checkpoints (catalog, airship shop buy/sell, equipment buy+trade-in, field heals, 2 grind battles, fight_gorsia v3), restore, report pass/fail",
        Schema.object(
            "checks", Schema.prop("array", "Subset of " + SelfTest.ALL_CHECKS + " (default: all)"),
            "max_seconds", Schema.prop("integer", 2400, "Wall-clock budget for the whole run")),
        args -> {
          List<String> checks = new ArrayList<>();
          if (args.get("checks") instanceof List<?> lst) for (Object o : lst) checks.add(String.valueOf(o));
          if (checks.isEmpty()) checks.addAll(SelfTest.ALL_CHECKS);
          return new SelfTest(player, locations, gorsia).run(checks, Budget.intArg(args, "max_seconds", 2400));
        }));
    List<PluginTool> guarded = new ArrayList<>();
    for (PluginTool pt : t) {
      int[] g = GUARDS.get(pt.name());
      guarded.add(g == null ? pt : guard(pt, g[0], g[1] != 0));
    }
    return guarded;
  }

  /**
   * Action tools: {default max_seconds, self-budgeted (1 = the tool stops itself at max_seconds; the hard guard then
   * adds 60 s of grace)}. Read-only queries are not guarded.
   */
  private static final Map<String, int[]> GUARDS = Map.ofEntries(
      Map.entry("warp", new int[] {120, 0}),
      Map.entry("equip", new int[] {120, 0}),
      Map.entry("heal", new int[] {180, 0}),
      Map.entry("cast", new int[] {60, 0}),
      Map.entry("use_item", new int[] {60, 0}),
      Map.entry("search", new int[] {60, 0}),
      Map.entry("settle", new int[] {60, 0}),
      Map.entry("talk", new int[] {180, 0}),
      Map.entry("shop", new int[] {300, 1}),
      Map.entry("rest", new int[] {300, 1}),
      Map.entry("restock", new int[] {600, 1}),
      Map.entry("goto_spot", new int[] {300, 1}),
      Map.entry("walk_to", new int[] {300, 0}),
      Map.entry("enter_door", new int[] {180, 0}),
      Map.entry("navigate_dungeon", new int[] {900, 0}),
      Map.entry("travel_overworld", new int[] {600, 1}),
      Map.entry("save_checkpoint", new int[] {60, 0}),
      Map.entry("battle_action", new int[] {120, 0}),
      Map.entry("fight_battle", new int[] {300, 0}),
      Map.entry("fight_boss", new int[] {1500, 0}),
      Map.entry("fight_gorsia", new int[] {1500, 1}),
      Map.entry("tune_gorsia_seed", new int[] {900, 1}),
      Map.entry("grind", new int[] {600, 1}),
      Map.entry("grind_session", new int[] {1800, 1}),
      Map.entry("selftest", new int[] {2400, 1}));

  /**
   * Wraps an action tool with a hard {@code max_seconds} deadline (checked before every emulator step) and structured
   * results: expected failures ({@link IllegalStateException}, {@link IllegalArgumentException}, deadline) come back as
   * {@code {ok:false, reason, location, hero}}; results without an {@code ok} key get {@code ok:true}. Cancellation
   * ({@code POST /api/cancel}, {@code _timeout_s}) still propagates. The last ctx.log lines are attached by Sylph as
   * {@code plugin_log}.
   */
  @SuppressWarnings("unchecked")
  private PluginTool guard(PluginTool pt, int defSeconds, boolean selfBudgeted) {
    Map<String, Object> schema = pt.inputSchema();
    if (schema.get("properties") instanceof Map<?, ?> props && !props.containsKey("max_seconds")) {
      ((Map<String, Object>) props).put("max_seconds",
          Schema.prop("integer", defSeconds, "Hard wall-clock budget; on expiry the tool returns ok:false"));
    }
    PluginTool.Handler h = pt.handler();
    return PluginTool.of(pt.name(), pt.summary(), schema, args -> {
      int sec = Budget.intArg(args, "max_seconds", defSeconds);
      long[] prev = Budget.armDeadline(sec <= 0 ? 0 : sec + (selfBudgeted ? 60 : 0));
      try {
        Map<String, Object> r = h.call(args);
        if (r == null) r = new LinkedHashMap<>();
        if (!r.containsKey("ok")) {
          r = new LinkedHashMap<>(r);
          r.put("ok", true);
        }
        return r;
      } catch (Budget.DeadlineExceeded | IllegalStateException | IllegalArgumentException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("reason", String.valueOf(e.getMessage()));
        m.put("location", world.location().summary());
        m.put("battle_mode", world.battle().battleMode());
        m.put("hero", world.hero().toMap());
        return m;
      } finally {
        Budget.restoreDeadline(prev);
      }
    });
  }

  /** Grind + inn/restock loop (port of scratch/grind_loop.py cycle()). */
  private Map<String, Object> grindSession(Map<String, Object> args) {
    Budget b = new Budget(Budget.intArg(args, "max_seconds", 1800));
    Locations.Location loc = location(args);
    int spotX = Budget.intArg(args, "spot_x", 86 * 32);
    int spotY = Budget.intArg(args, "spot_y", 140 * 32);
    int stopAt = Budget.intArg(args, "stop_at_level", 0);
    int perCall = Budget.intArg(args, "battles_per_call", 12);
    Map<Integer, Integer> restock = itemQty(args.get("restock"));
    if (restock.isEmpty()) restock = new LinkedHashMap<>(Map.of(0x29, 9, 0x35, 9));
    int exp0 = world.hero().exp();
    int lv0 = world.hero().level();
    int trips = 0;
    int calls = 0;
    String reason = null;
    while (!b.expired() && calls < 200) {
      ctx.checkCancelled();
      if (stopAt > 0 && world.hero().level() >= stopAt) {
        reason = "level target reached";
        break;
      }
      if (world.battle().isActive()) {
        Map<String, Object> f = player.fightWithRecovery(true, 40);
        if (!Boolean.TRUE.equals(f.get("ok"))) {
          reason = "unrecoverable battle";
          break;
        }
        continue;
      }
      if (!world.location().isOverworld()) {
        Map<String, Object> lv = locations.leaveToOverworld(loc, b);
        if (!Boolean.TRUE.equals(lv.get("ok"))) {
          reason = "could not reach the overworld: " + lv.get("reason");
          break;
        }
      }
      int tx = world.location().pixelX() / 32;
      int ty = world.location().pixelY() / 32;
      if (Math.abs(tx - spotX / 32) + Math.abs(ty - spotY / 32) > 3) {
        player.travelOverworldFast(spotX, spotY, "fight", 80, 0, true, b);
        continue;
      }
      int left = (int) Math.max(30, Budget.intArg(args, "max_seconds", 1800) - b.seconds());
      // Formation filter by level (grind_loop.py filter_for): singles only below Lv 52, pairs below Lv 56, and never
      // K.Night (until Lv 56), Reaper, S.Demon or F.Witch.
      int lv = world.hero().level();
      Set<Integer> avoid = args.get("avoid_ids") instanceof List<?> ? intSet(args.get("avoid_ids"))
          : (lv < 56 ? Set.of(0x52, 0x0F, 0x42, 0x54) : Set.of(0x0F, 0x42, 0x54));
      int me = Budget.intArg(args, "max_enemies", 0);
      int maxEnemies = me > 0 ? me : (lv < 52 ? 1 : 2);
      int maxRerolls = lv < 56 ? 16 : 12;
      Map<String, Object> g = player.grindBattles(perCall, Math.min(600, left), true, stopAt, 1, avoid, maxRerolls, maxEnemies);
      calls++;
      String stop = String.valueOf(g.get("stop_reason"));
      b.log(String.format("grind: %s won=%s fled=%s exp+%s -> Lv%d HP %d/%d MP %d", stop, g.get("won"), g.get("fled"),
          g.get("exp_gained"), world.hero().level(), world.hero().hp(), world.hero().maxHp(), world.hero().mp()));
      if (stop.startsWith("unrecoverable")) {
        reason = stop;
        break;
      }
      if ("level target reached".equals(stop)) {
        reason = stop;
        break;
      }
      boolean needTrip = stop.equals("need rest") || stop.equals("low B Power") || stop.equals("no encounters")
          || stop.equals("left the overworld") || world.hero().mp() < 60;
      if (needTrip && !b.expired()) {
        trips++;
        Map<String, Object> rr = locations.rest(loc, "fight", b);
        b.log("rest: " + rr.get("ok") + " " + rr.getOrDefault("reason", ""));
        Map<String, Object> bm = locations.buyMany(loc, restock, true, true, "fight", b);
        b.log("restock: " + bm.get("ok"));
        locations.leaveToOverworld(loc, b);
      }
    }
    if (reason == null) reason = b.expired() ? "time budget" : "call cap";
    Map<String, Object> res = b.result(!reason.startsWith("unrecoverable") && !reason.startsWith("could not"), reason);
    res.put("levels_gained", world.hero().level() - lv0);
    res.put("exp_gained", world.hero().exp() - exp0);
    res.put("trips", trips);
    res.put("grind_calls", calls);
    res.put("hero", world.hero().toMap());
    return res;
  }
}
