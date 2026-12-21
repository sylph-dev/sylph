package sylph.plugins.s7.control;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.DescriptorEntry;
import sylph.plugins.s7.rom.RomCatalog.RoomMap;
import sylph.plugins.s7.rom.RomCatalog.ShopDef;
import sylph.plugins.s7.state.GameWorld;

/**
 * Small data-driven table of service locations (inn, item store, weapon and armor clerks) and the navigation between
 * the overworld, a location's main room, its corridor and its rooms. Shop lists and inn prices come from the ROM shop
 * table ({@link RomCatalog#shop}); list rows are looked up by item ID, so restocking never hardcodes row numbers.
 *
 * <p>To add a location, add a {@link Location} to {@link #ALL}: overworld entrance tile, the door from the main room to
 * the corridor, the exits, and one {@link Room} per service (corridor door, room header(s), clerk stand position +
 * facing). Coordinates are 32-pixel tile corners as used by {@code walk_to}/{@code enter_door}.
 */
public final class Locations {

  /** One service room: entered from the corridor door; Kamil stands at (standX, standY) facing the clerk. */
  public record Room(String role, int doorX, int doorY, List<Integer> headers, int standX, int standY, String facing) {}

  public record Location(
      String id,
      String name,
      int owX,
      int owY,
      int enterWait,
      int shopIndex,
      int mainDoorX,
      int mainDoorY,
      int mainExitX,
      int mainExitY,
      int corridorExitX,
      int corridorExitY,
      int roomExitX,
      int roomExitY,
      Map<String, Room> rooms) {

    public Map<String, Object> toMap(RomCatalog cat) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", id);
      m.put("name", name);
      m.put("overworld", List.of(owX, owY));
      m.put("main_door", List.of(mainDoorX, mainDoorY));
      m.put("rooms", rooms.keySet());
      ShopDef s = cat.shop(shopIndex);
      if (s != null) m.put("shop", s.toMap(cat));
      return m;
    }
  }

  /** Saro's Airship (past world), verified 2026-11-16 (headers from the ROM room descriptors). */
  public static final Location AIRSHIP = new Location(
      "airship", "Saro's Airship", 2560, 4352, 150, 33,
      6656, 2496,      // main room -> corridor door ($D5:D010 / $D5:D070)
      6656, 2624,      // main room -> overworld
      7872, 2336,      // corridor -> main room
      6272, 2592,      // any room -> corridor
      Map.of(
          "inn", new Room("inn", 7808, 2240, List.of(0xD5D196), 6272, 2496, "Up"),
          "item", new Room("item", 7968, 2240, List.of(0xD5D1CC), 6272, 2496, "Up"),
          "weapon", new Room("weapon", 7808, 2048, List.of(0xD5D136), 6240, 2496, "Up"),
          "armor", new Room("armor", 7808, 2048, List.of(0xD5D136), 6304, 2496, "Up")));

  public static final List<Location> ALL = List.of(AIRSHIP);

  public static Location find(String id) {
    String q = id == null || id.isBlank() ? "airship" : id.trim().toLowerCase();
    for (Location l : ALL) {
      if (l.id().equals(q) || l.name().toLowerCase().contains(q)) return l;
    }
    return null;
  }

  private final PlayerController player;
  private final FieldUi ui;
  private final GameWorld world;
  private final RomCatalog catalog;

  public Locations(PlayerController player) {
    this.player = player;
    this.ui = player.ui;
    this.world = player.world();
    this.catalog = world.catalog();
  }

  private boolean hasWarpAt(RoomMap rm, int x, int y) {
    for (DescriptorEntry e : rm.entries()) {
      if (e.pixelX() == x && e.pixelY() == y && e.isDoorOrWarp()) return true;
    }
    return false;
  }

  /** overworld | main | corridor | room:&lt;role&gt; | room:? | unknown. */
  public String classify(Location loc) {
    if (world.location().isOverworld()) return "overworld";
    int hdr = ui.header();
    for (Room r : loc.rooms().values()) {
      if (r.headers().contains(hdr)) return "room:" + r.role();
    }
    RoomMap rm;
    try {
      rm = catalog.inspectRoom(world.location().headerBank(), world.location().headerOffset());
    } catch (Exception e) {
      return "unknown";
    }
    if (hasWarpAt(rm, loc.mainExitX(), loc.mainExitY()) && hasWarpAt(rm, loc.mainDoorX(), loc.mainDoorY())) return "main";
    if (hasWarpAt(rm, loc.corridorExitX(), loc.corridorExitY())) return "corridor";
    if (hasWarpAt(rm, loc.roomExitX(), loc.roomExitY())) return "room:?";
    return "unknown";
  }

  private boolean sameRoom(Location loc, String cls, String role) {
    if (!cls.startsWith("room:")) return false;
    Room want = loc.rooms().get(role);
    Room have = loc.rooms().get(cls.substring(5));
    return want != null && have != null && want.headers().equals(have.headers());
  }

  /**
   * Walks from wherever Kamil is (overworld near the location, main room, corridor, any room) to the clerk stand
   * position of {@code role} and faces the clerk. Each map transition is settled before the next action.
   */
  public Map<String, Object> gotoSpot(Location loc, String role, String onBattle, Budget b) {
    Room room = loc.rooms().get(role);
    if (room == null) return b.result(false, "unknown role '" + role + "' (have " + loc.rooms().keySet() + ")");
    for (int stepNo = 0; stepNo < 12; stepNo++) {
      player.ctx().checkCancelled();
      if (b.expired()) return b.result(false, "time budget");
      if (ui.inBattle()) {
        Map<String, Object> br = player.handleFieldBattle(onBattle);
        if (!Boolean.TRUE.equals(br.get("ok"))) return b.result(false, "battle: " + br.get("reason"));
        continue;
      }
      if (ui.bm() == 1) ui.closeMenus();
      String cls = classify(loc);
      b.log("at " + cls + " " + world.location().summary());
      switch (cls) {
        case "overworld" -> {
          Map<String, Object> t = player.travelOverworldFast(loc.owX(), loc.owY(), onBattle, 80, loc.enterWait(), true, b);
          if (!Boolean.TRUE.equals(t.get("ok"))) b.log("travel: " + t.get("reason"));
        }
        case "main" -> player.enterDoor(loc.mainDoorX(), loc.mainDoorY(), null, false);
        case "corridor" -> player.enterDoor(room.doorX(), room.doorY(), null, false);
        case "unknown" -> {
          return b.result(false, "not at " + loc.name() + " (" + world.location().summary() + ")");
        }
        default -> {
          if (sameRoom(loc, cls, role)) {
            if (world.location().pixelX() != room.standX() || world.location().pixelY() != room.standY()) {
              player.ratchetDungeonTo(room.standX(), room.standY(), false);
            }
            ui.waitMapSettled(60);
            boolean there = world.location().pixelX() == room.standX() && world.location().pixelY() == room.standY();
            Map<String, Object> res = b.result(there, there ? null : "could not reach the clerk stand position");
            res.put("role", role);
            res.put("x", world.location().pixelX());
            res.put("y", world.location().pixelY());
            res.put("facing", room.facing());
            return res;
          }
          player.enterDoor(loc.roomExitX(), loc.roomExitY(), null, false);
        }
      }
    }
    return b.result(false, "navigation step cap reached at " + world.location().summary());
  }

  /** Leaves the location to the overworld (room -> corridor -> main room -> overworld). */
  public Map<String, Object> leaveToOverworld(Location loc, Budget b) {
    for (int stepNo = 0; stepNo < 8; stepNo++) {
      player.ctx().checkCancelled();
      if (b.expired()) return b.result(false, "time budget");
      if (ui.bm() == 1) ui.closeMenus();
      String cls = classify(loc);
      b.log("leave: at " + cls);
      switch (cls) {
        case "overworld" -> {
          ui.waitMapSettled(90);
          return b.result(true, null);
        }
        case "main" -> player.enterDoor(loc.mainExitX(), loc.mainExitY(), null, false);
        case "corridor" -> player.enterDoor(loc.corridorExitX(), loc.corridorExitY(), null, false);
        case "unknown" -> {
          return b.result(false, "unknown map " + world.location().summary());
        }
        default -> player.enterDoor(loc.roomExitX(), loc.roomExitY(), null, false);
      }
    }
    return b.result(false, "could not leave " + loc.name());
  }

  /** Rest at the location's inn (walks there first). Returns {ok, gold/hp/mp before/after, log}. */
  public Map<String, Object> rest(Location loc, String onBattle, Budget b) {
    Map<String, Object> go = gotoSpot(loc, "inn", onBattle, b);
    if (!Boolean.TRUE.equals(go.get("ok"))) return go;
    Room r = loc.rooms().get("inn");
    Map<String, Object> inn = ui.innRest(r.facing(), b);
    Map<String, Object> res = b.result(Boolean.TRUE.equals(inn.get("ok")), (String) inn.get("reason"));
    res.putAll(withoutLog(inn));
    ShopDef s = catalog.shop(loc.shopIndex());
    if (s != null) res.put("inn_price", s.innPrice());
    return res;
  }

  /**
   * Buys items until each reaches its target count (or buys {@code qty} more when {@code absolute} is false). Items
   * are looked up in the location's ROM shop lists; equipment goes to the weapon/armor clerk (with trade-in).
   */
  public Map<String, Object> buyMany(Location loc, Map<Integer, Integer> wanted, boolean absolute, boolean tradeIn,
      String onBattle, Budget b) {
    ShopDef shop = catalog.shop(loc.shopIndex());
    List<Object> results = new ArrayList<>();
    boolean allOk = true;
    if (shop == null) return b.result(false, "no ROM shop table entry " + loc.shopIndex());
    for (Map.Entry<Integer, Integer> e : wanted.entrySet()) {
      if (b.expired()) {
        allOk = false;
        break;
      }
      int id = e.getKey();
      RomCatalog.ItemDef it = catalog.item(id);
      int row = shop.listIndexOf(id);
      if (row < 0) {
        results.add(Map.of("item", it.name(), "ok", false, "reason", "not sold at " + loc.name()));
        allOk = false;
        continue;
      }
      String role = !it.isEquipment() ? "item" : (it.kind() == RomCatalog.ItemKind.WEAPON ? "weapon" : "armor");
      int have = it.isEquipment()
          ? (world.hero().equipSlot(it.equipSlotOffset()) == id ? 1 : 0) + world.hero().bagCount(id)
          : world.hero().bagCount(id);
      int need = absolute ? e.getValue() - have : e.getValue();
      if (!it.isEquipment()) need = Math.min(need, 9 - world.hero().bagCount(id));
      if (need <= 0) {
        results.add(Map.of("item", it.name(), "ok", true, "done", 0, "note", "already have " + have));
        continue;
      }
      Map<String, Object> go = gotoSpot(loc, role, onBattle, b);
      if (!Boolean.TRUE.equals(go.get("ok"))) {
        results.add(Map.of("item", it.name(), "ok", false, "reason", "goto " + role + ": " + go.get("reason")));
        allOk = false;
        continue;
      }
      Room r = loc.rooms().get(role);
      Map<String, Object> tr = null;
      for (int attempt = 0; attempt < 3 && need > 0; attempt++) {
        tr = ui.shop("buy", id, need, row, r.facing(), tradeIn, b);
        int now = it.isEquipment()
            ? (world.hero().equipSlot(it.equipSlotOffset()) == id ? 1 : 0) + world.hero().bagCount(id)
            : world.hero().bagCount(id);
        need = absolute ? e.getValue() - now : need - ((Number) tr.getOrDefault("done", 0)).intValue();
        if (!it.isEquipment()) need = Math.min(need, 9 - world.hero().bagCount(id));
        if (Boolean.TRUE.equals(tr.get("ok")) && need <= 0) break;
      }
      Map<String, Object> one = new LinkedHashMap<>();
      one.put("item", it.name());
      one.put("row", row);
      one.put("ok", need <= 0);
      if (tr != null) one.putAll(withoutLog(tr));
      results.add(one);
      allOk &= need <= 0;
    }
    Map<String, Object> res = b.result(allOk, allOk ? null : "some purchases failed");
    res.put("purchases", results);
    res.put("gold", world.hero().gold());
    return res;
  }

  private static Map<String, Object> withoutLog(Map<String, Object> m) {
    Map<String, Object> out = new LinkedHashMap<>(m);
    out.remove("log");
    out.remove("ok");
    out.remove("reason");
    out.remove("seconds");
    return out;
  }
}
