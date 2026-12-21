package sylph.plugins.s7.rom;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Immutable Object-Oriented ROM Domain Catalog for The 7th Saga (SNES).
 *
 * <p>Parses the 1.5 MB physical ROM dump into strongly-typed domain objects: {@link ItemDef},
 * {@link SpellDef}, {@link MonsterDef}, {@link ShopDef}, {@link TownDef}, {@link RoomMap}, and the 512x512
 * Overworld solidity quadtree. Designed to be shared directly with the Android behavior port.
 *
 * <p>ROM tables (HiROM, file offset = {@code (bank-0xC0)<<16 | addr}; verified 2026-11-16):
 * <ul>
 *   <li>Item pointer directory {@code $C0:4F3A + id*3} (u24 per item 0x01..0xC2). Consumables (0x01..0x63):
 *       +2 price, +4 equip mask, +6 u24 name. Weapons (0x65..0x96, 10-byte records): +0 attack bonus, +2 price,
 *       +4 mask, +5 u24 name. Armor/shields (0x97..0xC2, 17-byte records): +0 guard bonus, +2 price, +4 mask,
 *       +5..+11 seven resists, +12 u24 name.</li>
 *   <li>Spell table {@code $C0:7018 + id*12}: +0 power, +2 target (0 single, 1 group, 2 self, 4 field), +3 u16 MP,
 *       +5 context (0 field+battle, 1 battle, 2 field), +6 element (1 thunder/laser, 4 fire, 5 ice, 6 vacuum,
 *       7 status, 0 heal/other), +9 u24 name.</li>
 *   <li>Monster structs {@code $C0:7348 + i*42} (i = 0..95, battle ID = i + 2): +0 Lv, +1 HP, +3 MP, +5 Pow,
 *       +7 Grd, +9 Mag, +10 Spd, +11..18 spells, +19..26 weights, +27..33 resists (index = element - 1),
 *       +34 u16 gold (EXP = gold*564/256), +38 boss flag, +39 u24 name.</li>
 *   <li>Shop table {@code $C0:8308 + i*27}: 13 equipment IDs, 9 item IDs, +22 inn price, +24 u24 town name.</li>
 * </ul>
 */
public final class RomCatalog {

  public static final int STRING_LIST_OFFSET = 0x0733C2;
  public static final int ITEM_PTR_DIR = 0x004F3A;
  public static final int SPELL_TABLE = 0x007018;
  public static final int SPELL_REC = 12;
  public static final int MONSTER_TABLE = 0x007348;
  public static final int MONSTER_REC = 42;
  public static final int MONSTER_COUNT = 96;
  public static final int SHOP_TABLE = 0x008308;
  public static final int SHOP_REC = 27;
  public static final int SHOP_COUNT = 40;
  public static final int FIRST_WEAPON = 0x65;
  public static final int LAST_WEAPON = 0x96;
  public static final int FIRST_ARMOR = 0x97;
  public static final int FIRST_SHIELD = 0xB4;
  public static final int FIRST_ACCESSORY = 0xC1;
  public static final int LAST_EQUIP = 0xC2;
  public static final int OW_P0 = 0x0E7134;
  public static final int OW_P1 = 0x0E6154;
  public static final int OW_P2 = 0x0E0000;
  public static final int OW_P3 = 0x0E48E0;

  public enum ItemKind {
    WEAPON,
    ARMOR,
    SHIELD,
    ACCESSORY,
    HEAL_HP,
    HEAL_MP,
    HEAL_FULL,
    CURE_STATUS,
    REVIVE_PARTNER,
    STAT_SEED,
    BATTLE_BUFF,
    BATTLE_OFFENSE,
    FIELD_UTILITY,
    RUNE_PRESENT,
    RUNE_HISTORICAL,
    KEY_ITEM
  }

  public record ItemDef(
      int id,
      String name,
      ItemKind kind,
      int statBonus,
      int price,
      int equipMask,
      int[] elementResist) {

    public boolean isEquipment() {
      return kind == ItemKind.WEAPON || kind == ItemKind.ARMOR || kind == ItemKind.SHIELD || kind == ItemKind.ACCESSORY;
    }

    /** Hero struct slot the item occupies when equipped: 0x12 weapon, 0x13 armor, 0x14 shield/accessory, -1 none. */
    public int equipSlotOffset() {
      return switch (kind) {
        case WEAPON -> 0x12;
        case ARMOR -> 0x13;
        case SHIELD, ACCESSORY -> 0x14;
        default -> -1;
      };
    }

    public boolean canKamilEquip() {
      return (equipMask & 0x01) != 0 && isEquipment();
    }

    public boolean usableInBattle() {
      return switch (kind) {
        case HEAL_HP, HEAL_MP, HEAL_FULL, CURE_STATUS, BATTLE_BUFF, BATTLE_OFFENSE, RUNE_HISTORICAL -> true;
        case RUNE_PRESENT -> id != 0x5E && id != 0x63; // Wind Rune (0x5E) & Present Wizard Rune (0x63) are field-only
        case KEY_ITEM -> id == 0x51 || id == 0x52 || id == 0x5C; // Whistle (0x51), Moonlight (0x52), Star (0x5C)
        default -> false; // M Water (0x14 = REVIVE_PARTNER) cannot be used solo in battle!
      };
    }

    public boolean usableInField() {
      return switch (kind) {
        case HEAL_HP, HEAL_MP, HEAL_FULL, CURE_STATUS, STAT_SEED, FIELD_UTILITY -> true;
        case RUNE_PRESENT -> id == 0x5E; // Wind Rune
        case KEY_ITEM -> id == 0x55; // Jail Key
        default -> false;
      };
    }

    /** Name without the leading equipment icon. */
    public String plainName() {
      String n = name;
      int i = 0;
      while (i < n.length() && !Character.isLetterOrDigit(n.charAt(i))) i++;
      return n.substring(i).trim();
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", String.format("0x%02X", id));
      m.put("id_int", id);
      m.put("name", name);
      m.put("kind", kind.name());
      if (statBonus > 0) m.put("stat_bonus", statBonus);
      if (price > 0) m.put("price", price);
      if (equipMask > 0 && isEquipment()) m.put("kamil_equippable", canKamilEquip());
      if (isEquipment() && kind != ItemKind.WEAPON) {
        List<Integer> r = new ArrayList<>();
        for (int x : elementResist) r.add(x);
        m.put("resist", r);
      }
      m.put("usable_in_battle", usableInBattle());
      return m;
    }
  }

  public enum SpellKind {
    HEAL,
    CURE_STATUS,
    OFFENSE_FIRE,
    OFFENSE_ICE,
    OFFENSE_THUNDER,
    OFFENSE_VACUUM,
    BUFF,
    DEBUFF,
    FIELD_WARP,
    NONE
  }

  /** Spell element codes (spell table +6). Resist index = element - 1. */
  public static final int ELEM_THUNDER = 1;
  public static final int ELEM_FIRE = 4;
  public static final int ELEM_ICE = 5;
  public static final int ELEM_VACUUM = 6;
  public static final int ELEM_STATUS = 7;

  public record SpellDef(
      int id,
      String name,
      int power,
      int target,
      int mpCost,
      int context,
      int element,
      SpellKind kind,
      boolean needsEnemyTarget,
      boolean usableInField) {

    /** Damage-dealing element spell (thunder/laser, fire, ice) with power > 0. */
    public boolean isDamaging() {
      return power > 0 && (element == ELEM_THUNDER || element == ELEM_FIRE || element == ELEM_ICE);
    }

    /** Resist index (0..6) used against this spell, or -1. */
    public int resistIndex() {
      return element >= 1 && element <= 7 ? element - 1 : -1;
    }

    public boolean usableInBattle() {
      return context == 0 || context == 1;
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", String.format("0x%02X", id));
      m.put("id_int", id);
      m.put("name", name);
      m.put("power", power);
      m.put("target", switch (target) { case 0 -> "single"; case 1 -> "group"; case 2 -> "self"; case 4 -> "field"; default -> String.valueOf(target); });
      m.put("mp_cost", mpCost);
      m.put("element", element);
      m.put("kind", kind.name());
      m.put("needs_enemy_target", needsEnemyTarget);
      m.put("field", usableInField);
      m.put("battle", usableInBattle());
      return m;
    }
  }

  public record MonsterDef(
      int battleId,
      String name,
      int level,
      int hp,
      int mp,
      int power,
      int guard,
      int magic,
      int speed,
      int[] spellIds,
      int[] spellWeights,
      int[] elementResist,
      int exp,
      int gold,
      boolean boss) {

    /** Legacy accessor: monster struct index (battle ID - 2). */
    public int id() {
      return battleId - 2;
    }

    /** Non-zero spell IDs with a non-zero weight. */
    public List<Integer> spells() {
      List<Integer> out = new ArrayList<>();
      for (int i = 0; i < spellIds.length; i++) {
        if (spellIds[i] != 0 && spellWeights[i] != 0) out.add(spellIds[i]);
      }
      return out;
    }

    public int statusResist() {
      return elementResist != null && elementResist.length > 6 ? elementResist[6] : 100;
    }

    public boolean isHighPhysicalGuard() {
      return guard >= 900;
    }

    public boolean isWeakToFire() {
      return elementResist != null && elementResist.length > 3 && elementResist[3] <= 60;
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("battle_id", String.format("0x%02X", battleId));
      m.put("name", name);
      m.put("level", level);
      m.put("hp", hp);
      m.put("mp", mp);
      m.put("power", power);
      m.put("guard", guard);
      m.put("magic", magic);
      m.put("speed", speed);
      List<String> sp = new ArrayList<>();
      for (int i = 0; i < spellIds.length; i++) {
        if (spellIds[i] != 0) sp.add(String.format("0x%02X:%d", spellIds[i], spellWeights[i]));
      }
      m.put("spells", sp);
      List<Integer> resList = new ArrayList<>();
      for (int r : elementResist) resList.add(r);
      m.put("element_resist", resList);
      m.put("exp", exp);
      m.put("gold", gold);
      m.put("boss", boss);
      return m;
    }
  }

  /** One row of the shop table ($C0:8308 + i*27). */
  public record ShopDef(int index, String town, List<Integer> equipment, List<Integer> items, int innPrice) {

    /** Equipment sold by the weapon clerk (IDs < 0x97), in list order. */
    public List<Integer> weapons() {
      List<Integer> out = new ArrayList<>();
      for (int id : equipment) if (id >= FIRST_WEAPON && id <= LAST_WEAPON) out.add(id);
      return out;
    }

    /** Equipment sold by the armor clerk (armor, shields, accessories 0x97..0xC2), in list order. */
    public List<Integer> armor() {
      List<Integer> out = new ArrayList<>();
      for (int id : equipment) if (id >= FIRST_ARMOR && id <= LAST_EQUIP) out.add(id);
      return out;
    }

    /** Row of {@code itemId} in the list of the clerk that sells it (item / weapon / armor), or -1. */
    public int listIndexOf(int itemId) {
      if (itemId < FIRST_WEAPON) return items.indexOf(itemId);
      if (itemId <= LAST_WEAPON) return weapons().indexOf(itemId);
      return armor().indexOf(itemId);
    }

    public Map<String, Object> toMap(RomCatalog cat) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("index", index);
      m.put("town", town);
      m.put("inn_price", innPrice);
      m.put("items", items.stream().map(i -> String.format("%d:%s", items.indexOf(i), cat.item(i).name())).toList());
      m.put("weapons", weapons().stream().map(i -> cat.item(i).name()).toList());
      m.put("armor", armor().stream().map(i -> cat.item(i).name()).toList());
      return m;
    }
  }

  public record TownDef(
      int id,
      String name,
      int overworldHeader,
      int overworldX,
      int overworldY,
      int innCost,
      List<Integer> equipmentShop,
      List<Integer> itemShop) {

    public Map<String, Object> toMap(RomCatalog cat) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("id", String.format("0x%02X", id));
      m.put("id_int", id);
      m.put("name", name);
      if (overworldHeader > 0) {
        m.put("overworld_header", String.format("$C5:%04X", overworldHeader));
        m.put("overworld_x", overworldX);
        m.put("overworld_y", overworldY);
      }
      m.put("inn_cost", innCost);
      m.put("equipment_shop", equipmentShop.stream().map(i -> cat.item(i).name()).toList());
      m.put("item_shop", itemShop.stream().map(i -> cat.item(i).name()).toList());
      return m;
    }
  }

  public record DescriptorEntry(
      int tileX,
      int tileY,
      int pixelX,
      int pixelY,
      int op,
      int targetBank,
      int targetOffset) {

    public boolean isDoorOrWarp() {
      return (op >= 0x08 && op <= 0x17 && (targetBank == 0xC5 || targetBank == 0xD5))
          || op == 7 || op == 140 || op == 0x8B;
    }

    public boolean isExitDoor() {
      return (op == 0x08 || op == 0x0B || op == 0x11 || op == 0x12)
          && (targetBank == 0xC5 || targetBank == 0xD5);
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("x", pixelX);
      m.put("y", pixelY);
      m.put("op", op);
      m.put("target", String.format("$%02X:%04X", targetBank, targetOffset));
      return m;
    }
  }

  public record RoomMap(
      int bank,
      int offset,
      int type,
      int subType,
      int camX,
      int camY,
      int heroSpawnX,
      int heroSpawnY,
      int descBank,
      int descOffset,
      int geomBank,
      int geomOffset,
      int width,
      int height,
      int p0,
      int p1,
      int p2,
      int p3,
      List<DescriptorEntry> entries) {}

  private final byte[] rom;
  private final List<String> strings = new ArrayList<>();
  private final Map<Integer, ItemDef> items = new LinkedHashMap<>();
  private final Map<Integer, SpellDef> spells = new LinkedHashMap<>();
  private final Map<Integer, TownDef> towns = new LinkedHashMap<>();
  private final Map<Integer, MonsterDef> monsters = new LinkedHashMap<>();
  private final List<ShopDef> shops = new ArrayList<>();

  public RomCatalog(byte[] rom) {
    this.rom = rom != null ? rom : new byte[0];
    decodeStrings();
    buildSpells();
    buildItems();
    buildShops();
    buildTowns();
    buildMonsters();
  }

  public byte[] rawRom() {
    return rom;
  }

  public int u8(int off) {
    return (off >= 0 && off < rom.length) ? (rom[off] & 0xFF) : 0xFF;
  }

  public int u16(int off) {
    return u8(off) | (u8(off + 1) << 8);
  }

  public int u24(int off) {
    return u8(off) | (u8(off + 1) << 8) | (u8(off + 2) << 16);
  }

  public static int hirom(int bank, int addr) {
    return ((bank - 0xC0) << 16) + (addr & 0xFFFF);
  }

  /** Decodes the $C7 (or any $C0+ bank) string a u24 pointer at {@code ptrOff} refers to ("" if invalid). */
  public String textAtPointer(int ptrOff, int maxLen) {
    int p = u24(ptrOff);
    int bank = (p >> 16) & 0xFF;
    if (bank < 0xC0 || bank > 0xD7) return "";
    int o = hirom(bank, p & 0xFFFF);
    return decodeText(o, Math.min(rom.length, o + maxLen));
  }

  private void decodeStrings() {
    strings.clear();
    int p = STRING_LIST_OFFSET;
    for (int n = 0; n < 640 && p < rom.length; n++) {
      int start = p;
      while (p < rom.length && (rom[p] & 0xFF) != 0xF7) {
        p++;
      }
      strings.add(decodeText(start, p));
      p++;
    }
  }

  public String decodeText(int from, int to) {
    StringBuilder sb = new StringBuilder();
    for (int i = from; i < to && i < rom.length; i++) {
      int b = rom[i] & 0xFF;
      if (b == 0xF7) break;
      if (b >= 0x20 && b <= 0x39) {
        sb.append((char) ('A' + b - 0x20));
      } else if (b >= 0x3A && b <= 0x53) {
        sb.append((char) ('a' + b - 0x3A));
      } else if (b >= 0x57 && b <= 0x5F) {
        sb.append((char) ('1' + b - 0x57));
      } else if (b == 0x56) {
        sb.append('0');
      } else if (b == 0x0D) {
        sb.append(' ');
      } else if (b == 0x66) {
        sb.append('\'');
      } else if (b == 0x68 || b == 0x6A) {
        sb.append('.');
      } else if (b >= 0x6B && b <= 0x7F) {
        sb.append(iconPrefix(b));
      }
    }
    return sb.toString().trim();
  }

  private static String iconPrefix(int b) {
    return switch (b) {
      case 0x6C, 0x6F, 0x70, 0x71, 0x72, 0x73 -> "\u2694 ";
      case 0x74, 0x7E -> "\uD83E\uDD4B ";
      case 0x75 -> "\uD83D\uDEE1 ";
      case 0x76, 0x7F, 0x7D -> "\uD83E\uDDE5 ";
      case 0x7A -> "\uD83D\uDC8D ";
      default -> "\u25C6 ";
    };
  }

  public String rawString(int idx) {
    return idx >= 0 && idx < strings.size() ? strings.get(idx) : "";
  }

  public List<String> allStrings() {
    return Collections.unmodifiableList(strings);
  }

  // ------------------------------------------------------------------------------------------
  // Spells ($C0:7018 + id*12)
  // ------------------------------------------------------------------------------------------

  private static SpellKind classifySpell(int id, int power, int target, int element) {
    switch (id) {
      case 0x1F, 0x20: return SpellKind.FIELD_WARP;                 // EXIT, RANER
      case 0x2D: return SpellKind.CURE_STATUS;                      // PURIFY
      case 0x18, 0x19, 0x1A, 0x23, 0x2E, 0x2F: return SpellKind.HEAL; // HEAL 1-3, ELIXIR, REVIVE 1-2
      case 0x1C, 0x1D, 0x1E, 0x21: return SpellKind.BUFF;           // AGILITY, F SHID, PROTECT, POWER
      default: break;
    }
    if (element == ELEM_FIRE) return SpellKind.OFFENSE_FIRE;
    if (element == ELEM_ICE) return SpellKind.OFFENSE_ICE;
    if (element == ELEM_THUNDER) return SpellKind.OFFENSE_THUNDER;
    if (element == ELEM_VACUUM) return SpellKind.OFFENSE_VACUUM;
    if (element == ELEM_STATUS) return target == 2 ? SpellKind.BUFF : SpellKind.DEBUFF;
    return SpellKind.NONE;
  }

  private void buildSpells() {
    for (int id = 1; id < 0x30; id++) {
      int o = SPELL_TABLE + id * SPELL_REC;
      String nm = textAtPointer(o + 9, 16);
      if (nm.isBlank()) continue;
      int power = u16(o);
      int target = u8(o + 2);
      int mp = u16(o + 3);
      int context = u8(o + 5);
      int element = u8(o + 6);
      SpellKind kind = classifySpell(id, power, target, element);
      boolean enemyTgt = target == 0 && element != 0 && kind != SpellKind.HEAL && kind != SpellKind.CURE_STATUS;
      boolean field = context == 0 || context == 2;
      spells.put(id, new SpellDef(id, nm, power, target, mp, context, element, kind, enemyTgt, field));
    }
  }

  // ------------------------------------------------------------------------------------------
  // Items (pointer directory $C0:4F3A)
  // ------------------------------------------------------------------------------------------

  private int itemRecord(int id) {
    return u24(ITEM_PTR_DIR + id * 3) & 0x3FFFFF;
  }

  private void buildItems() {
    for (int id = 1; id <= LAST_EQUIP; id++) {
      if (id == 0x64) continue;
      int p = itemRecord(id);
      if (p <= 0 || p + 17 > rom.length) continue;
      if (id < 0x64) {
        int price = u16(p + 2);
        int mask = u8(p + 4);
        String nm = textAtPointer(p + 6, 32);
        if (nm.isBlank()) nm = rawString(id + 64);
        if (nm.isBlank()) nm = String.format("Item %02X", id);
        items.put(id, new ItemDef(id, nm, classifyConsumable(id), 0, price, mask, new int[7]));
      } else if (id <= LAST_WEAPON) {
        String nm = textAtPointer(p + 5, 32);
        if (nm.isBlank()) nm = String.format("Weapon %02X", id);
        items.put(id, new ItemDef(id, nm, ItemKind.WEAPON, u8(p), u16(p + 2), u8(p + 4), new int[7]));
      } else {
        String nm = textAtPointer(p + 12, 32);
        if (nm.isBlank()) nm = String.format("Armor %02X", id);
        int[] res = new int[7];
        for (int i = 0; i < 7; i++) res[i] = u8(p + 5 + i);
        ItemKind kind = id >= FIRST_ACCESSORY ? ItemKind.ACCESSORY : (id >= FIRST_SHIELD ? ItemKind.SHIELD : ItemKind.ARMOR);
        items.put(id, new ItemDef(id, nm, kind, u8(p), u16(p + 2), u8(p + 4), res));
      }
    }
  }

  private static ItemKind classifyConsumable(int id) {
    return switch (id) {
      case 0x01, 0x02, 0x03 -> ItemKind.FIELD_UTILITY; // Exigate, Winball, Map
      case 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A -> ItemKind.RUNE_HISTORICAL; // 7 Historical Runes
      case 0x0B, 0x0C, 0x0D -> ItemKind.HEAL_HP; // Potn 1, Potn 2, Potn 3
      case 0x11, 0x12 -> ItemKind.HEAL_MP; // MHerb 1, MHerb 2
      case 0x13 -> ItemKind.CURE_STATUS; // Antid
      case 0x14 -> ItemKind.REVIVE_PARTNER; // M Water (revives dead partner; "Can't use now." solo)
      case 0x15 -> ItemKind.HEAL_FULL; // Recvry
      case 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B -> ItemKind.STAT_SEED;
      case 0x29, 0x35, 0x38, 0x43 -> ItemKind.BATTLE_BUFF; // B Power, B Aglty, B Prtct, Mirror
      case 0x2D, 0x2E, 0x30, 0x32, 0x34, 0x39, 0x3A -> ItemKind.BATTLE_OFFENSE; // B Fire, B Ice, etc.
      case 0x5D, 0x5E, 0x5F, 0x60, 0x61, 0x62, 0x63 -> ItemKind.RUNE_PRESENT; // 7 Present Runes
      default -> ItemKind.KEY_ITEM;
    };
  }

  // ------------------------------------------------------------------------------------------
  // Shops ($C0:8308 + i*27) and towns
  // ------------------------------------------------------------------------------------------

  private void buildShops() {
    for (int i = 0; i < SHOP_COUNT; i++) {
      int o = SHOP_TABLE + i * SHOP_REC;
      if (o + SHOP_REC > rom.length) break;
      List<Integer> eq = new ArrayList<>();
      for (int k = 0; k < 13; k++) {
        int v = u8(o + k);
        if (v != 0 && v != 0xFF && v <= LAST_EQUIP) eq.add(v);
      }
      List<Integer> it = new ArrayList<>();
      for (int k = 13; k < 22; k++) {
        int v = u8(o + k);
        if (v != 0 && v != 0xFF) it.add(v);
      }
      int inn = u8(o + 22);
      String town = textAtPointer(o + 24, 16);
      shops.add(new ShopDef(i, town, List.copyOf(eq), List.copyOf(it), inn));
    }
  }

  public List<ShopDef> shops() {
    return Collections.unmodifiableList(shops);
  }

  public ShopDef shop(int index) {
    return index >= 0 && index < shops.size() ? shops.get(index) : null;
  }

  private static final Map<Integer, int[]> TOWN_OVERWORLD_COORDS = Map.ofEntries(
      Map.entry(0x03, new int[] {0x865D, 11008, 9152}),
      Map.entry(0x04, new int[] {0x8675, 8576, 9600}),
      Map.entry(0x06, new int[] {0x868D, 1600, 7296}),
      Map.entry(0x07, new int[] {0x8699, 7488, 10752}),
      Map.entry(0x08, new int[] {0x86A5, 8000, 11392}),
      Map.entry(0x09, new int[] {0x86B1, 11968, 11136}),
      Map.entry(0x0A, new int[] {0x86BD, 13440, 8576}),
      Map.entry(0x0B, new int[] {0x86C9, 14080, 6976}),
      Map.entry(0x0C, new int[] {0x86D5, 14272, 3968}),
      Map.entry(0x0D, new int[] {0x86E1, 14720, 3072}),
      Map.entry(0x0E, new int[] {0x86ED, 15424, 4160}),
      Map.entry(0x0F, new int[] {0x86F9, 11712, 3648}),
      Map.entry(0x10, new int[] {0x8705, 13440, 2688}),
      Map.entry(0x12, new int[] {0x871D, 9536, 1024}),
      Map.entry(0x13, new int[] {0x8729, 8832, 3968}),
      Map.entry(0x14, new int[] {0x8735, 9792, 3520}),
      Map.entry(0x15, new int[] {0x8741, 9856, 6592}),
      Map.entry(0x16, new int[] {0x8759, 7360, 4992}),
      Map.entry(0x17, new int[] {0x8765, 1664, 2112}),
      Map.entry(0x18, new int[] {0x877D, 3264, 4544}),
      Map.entry(0x1A, new int[] {0x8795, 3200, 2816}));

  private void buildTowns() {
    // Town IDs follow the shop table order (town id = shop index + 1); names from the ROM string list.
    for (int k = 0; k < shops.size(); k++) {
      ShopDef s = shops.get(k);
      int townId = k + 1;
      String nm = rawString(k);
      if (nm.isBlank()) nm = s.town().isBlank() ? String.format("Town %02X", townId) : s.town();
      int[] ow = TOWN_OVERWORLD_COORDS.getOrDefault(townId, new int[] {0, 0, 0});
      towns.put(townId, new TownDef(townId, nm, ow[0], ow[1], ow[2], s.innPrice(), s.equipment(), s.items()));
    }
  }

  // ------------------------------------------------------------------------------------------
  // Monsters ($C0:7348 + i*42, battle ID = i + 2)
  // ------------------------------------------------------------------------------------------

  private void buildMonsters() {
    for (int i = 0; i < MONSTER_COUNT; i++) {
      int p = MONSTER_TABLE + i * MONSTER_REC;
      if (p + MONSTER_REC > rom.length) break;
      int battleId = i + 2;
      String nm = textAtPointer(p + 39, 16);
      if (nm.isBlank()) nm = String.format("Monster %02X", battleId);
      int[] sp = new int[8];
      int[] w = new int[8];
      for (int k = 0; k < 8; k++) {
        sp[k] = u8(p + 11 + k);
        w[k] = u8(p + 19 + k);
      }
      int[] res = new int[7];
      for (int k = 0; k < 7; k++) res[k] = u8(p + 27 + k);
      int gold = u16(p + 34);
      int exp = gold * 564 / 256;
      monsters.put(battleId, new MonsterDef(battleId, nm, u8(p), u16(p + 1), u16(p + 3), u16(p + 5), u16(p + 7),
          u8(p + 9), u8(p + 10), sp, w, res, exp, gold, u8(p + 38) != 0));
    }
  }

  /** Monster definition for a battle ID ({@code $7E:1E81} etc.), or null. */
  public MonsterDef monsterByBattleId(int battleId) {
    return monsters.get(battleId);
  }

  public List<MonsterDef> allMonsters() {
    return List.copyOf(monsters.values());
  }

  public ItemDef item(int id) {
    return items.getOrDefault(id, new ItemDef(id, String.format("Item %02X", id), ItemKind.KEY_ITEM, 0, 0, 0, new int[7]));
  }

  public List<ItemDef> allItems() {
    return List.copyOf(items.values());
  }

  /** Item by hex/decimal ID or name: exact (icon-less, case-insensitive) match first, then prefix, then substring. */
  public ItemDef findItem(String nameOrId) {
    if (nameOrId == null || nameOrId.isBlank()) return null;
    String s = nameOrId.trim();
    try {
      int id = s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      return item(id);
    } catch (NumberFormatException ignored) {}
    String q = s.toLowerCase();
    for (ItemDef it : items.values()) {
      if (it.plainName().equalsIgnoreCase(s) || it.name().equalsIgnoreCase(s)) return it;
    }
    for (ItemDef it : items.values()) {
      if (it.plainName().toLowerCase().startsWith(q)) return it;
    }
    for (ItemDef it : items.values()) {
      if (it.name().toLowerCase().contains(q)) return it;
    }
    return null;
  }

  public SpellDef spell(int id) {
    return spells.getOrDefault(id, new SpellDef(id, String.format("Spell %02X", id), 0, 0, 0, 1, 0, SpellKind.NONE, true, false));
  }

  public List<SpellDef> allSpells() {
    return List.copyOf(spells.values());
  }

  public SpellDef findSpell(String nameOrId) {
    if (nameOrId == null || nameOrId.isBlank()) return null;
    String s = nameOrId.trim();
    try {
      int id = s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      return spell(id);
    } catch (NumberFormatException ignored) {}
    for (SpellDef sp : spells.values()) {
      if (sp.name().equalsIgnoreCase(s)) return sp;
    }
    for (SpellDef sp : spells.values()) {
      if (sp.name().toLowerCase().replace(" ", "").contains(s.toLowerCase().replace(" ", ""))) return sp;
    }
    return null;
  }

  public TownDef town(int townId) {
    return towns.getOrDefault(townId, new TownDef(townId, rawString(townId - 1), 0, 0, 0, 0, List.of(), List.of()));
  }

  public TownDef findTown(String nameOrId) {
    if (nameOrId == null || nameOrId.isBlank()) return null;
    String s = nameOrId.trim();
    try {
      int id = s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
      return town(id);
    } catch (NumberFormatException ignored) {}
    for (TownDef t : towns.values()) {
      if (t.name().equalsIgnoreCase(s)) return t;
    }
    for (TownDef t : towns.values()) {
      if (t.name().toLowerCase().contains(s.toLowerCase())) return t;
    }
    return null;
  }

  /** Fallback stat matcher (only used when the battle ID is unknown). */
  public MonsterDef matchMonster(int maxHp, int power, int guard) {
    for (MonsterDef m : monsters.values()) {
      if (m.hp() == maxHp && m.power() == power && m.guard() == guard) {
        return m;
      }
    }
    for (MonsterDef m : monsters.values()) {
      if (m.hp() == maxHp && m.guard() == guard) {
        return m;
      }
    }
    return null;
  }

  // ------------------------------------------------------------------------------------------
  // Overworld & Town/Dungeon Quadtree Geometry ($C4:E9DC / $C2:AB4D)
  // ------------------------------------------------------------------------------------------

  public boolean isOverworldSolid(int px, int py) {
    px &= 0x3FFF;
    py &= 0x3FFF;
    int s0 = u8(OW_P0 + (((py >> 10) & 0xF) << 4) + ((px >> 10) & 0xF));
    int b1 = u16(OW_P1 + (s0 << 5) + (((py >> 8) & 3) << 3) + (((px >> 8) & 3) << 1));
    int b2 = u8(OW_P2 + (b1 << 4) + ((py & 0xC0) >> 4) + ((px & 0xC0) >> 6));
    int attr = u8(OW_P3 + (b2 << 5) + 1) & 0x3C;
    int sub = ((py & 0x20) >> 4) | ((px & 0x20) >> 5);
    return ((attr >> (5 - sub)) & 1) != 0;
  }

  public int mapEdgeMask32(int px, int py, int mw, int p0, int p1, int p2, int p3) {
    if (px < 0 || py < 0 || mw <= 0) return 0x0F;
    int stride = mw >> 1;
    int b0 = u16(p0 + (py >> 7) * stride + ((px & 0xFF80) >> 6));
    int b1 = u16(p1 + (b0 << 3) + ((py & 0x40) >> 4) + ((px & 0x40) >> 5));
    int b2 = u16(p2 + (b1 << 3) + ((py & 0x20) >> 3) + ((px & 0x20) >> 4));
    return (u8(p3 + (b2 << 3) + 1) >> 2) & 0x0F;
  }

  public List<DescriptorEntry> parseDescriptor(int bank, int off) {
    int p = hirom(bank, off);
    List<DescriptorEntry> entries = new ArrayList<>();
    while (p >= 0 && p + 6 <= rom.length) {
      if (u8(p) == 0xFF && u8(p + 1) == 0xFF) break;
      int gx = u8(p);
      int gy = u8(p + 1);
      int op = u8(p + 2);
      int poff = u16(p + 3);
      int pbnk = u8(p + 5);
      entries.add(new DescriptorEntry(gx, gy, gx * 32, gy * 32, op, pbnk, poff));
      p += 6;
    }
    return entries;
  }

  public RoomMap inspectRoom(int bank, int off) {
    int p = hirom(bank, off);
    int tp = u8(p);
    int sub, cx, cy, dOff, dBnk, gOff, gBnk;
    if (tp == 0x01) {
      sub = 0;
      cx = u16(p + 1);
      cy = u16(p + 3);
      dOff = u16(p + 5);
      dBnk = u8(p + 7);
      gOff = u16(p + 8);
      gBnk = u8(p + 10);
    } else {
      sub = u8(p + 1);
      cx = u16(p + 2);
      cy = u16(p + 4);
      dOff = u16(p + 6);
      dBnk = u8(p + 8);
      gOff = u16(p + 9);
      gBnk = u8(p + 11);
    }
    int gp = hirom(gBnk, gOff);
    int mw = u16(gp);
    int mh = u16(gp + 2);
    int p0 = hirom(u8(gp + 6), u16(gp + 4));
    int p1 = hirom(u8(gp + 9), u16(gp + 7));
    int p2 = hirom(u8(gp + 12), u16(gp + 10));
    int p3 = hirom(u8(gp + 15), u16(gp + 13));
    return new RoomMap(
        bank, off, tp, sub, cx, cy, cx + 128, cy + 128,
        dBnk, dOff, gBnk, gOff, mw, mh, p0, p1, p2, p3,
        parseDescriptor(dBnk, dOff));
  }

  private static final int[][] DIRS = {
    {0, -1, 0x8, 0x4}, // Up
    {0, 1, 0x4, 0x8},  // Down
    {-1, 0, 0x2, 0x1}, // Left
    {1, 0, 0x1, 0x2}   // Right
  };
  private static final String[] DIR_NAMES = {"Up", "Down", "Left", "Right"};

  public static long tileKey(int tx, int ty) {
    return (((long) tx) << 32) | (ty & 0xFFFFFFFFL);
  }

  public List<String> mapBfs32(
      int startPx, int startPy, int goalPx, int goalPy,
      int mw, int mh, int p0, int p1, int p2, int p3,
      Set<Long> blockedTiles) {
    int sx = startPx / 32, sy = startPy / 32;
    int gx = goalPx / 32, gy = goalPy / 32;
    int maxGx = mw * 4, maxGy = mh * 4;
    long startK = tileKey(sx, sy), goalK = tileKey(gx, gy);
    Deque<int[]> q = new ArrayDeque<>();
    Map<Long, long[]> prev = new HashMap<>();
    q.add(new int[] {sx, sy});
    prev.put(startK, null);
    while (!q.isEmpty()) {
      int[] cur = q.poll();
      int x = cur[0], y = cur[1];
      long ck = tileKey(x, y);
      if (ck == goalK) {
        List<String> path = new ArrayList<>();
        long k = goalK;
        while (prev.get(k) != null) {
          long[] pr = prev.get(k);
          path.add(DIR_NAMES[(int) pr[1]]);
          k = pr[0];
        }
        Collections.reverse(path);
        return path;
      }
      int cm = mapEdgeMask32(x * 32, y * 32, mw, p0, p1, p2, p3);
      for (int d = 0; d < 4; d++) {
        int nx = x + DIRS[d][0], ny = y + DIRS[d][1];
        if (nx < 0 || ny < 0 || nx >= maxGx || ny >= maxGy) continue;
        long nk = tileKey(nx, ny);
        if (prev.containsKey(nk)) continue;
        if ((cm & DIRS[d][2]) != 0) continue;
        int dm = mapEdgeMask32(nx * 32, ny * 32, mw, p0, p1, p2, p3);
        if ((dm & DIRS[d][3]) != 0) continue;
        if (nk != goalK && blockedTiles != null && blockedTiles.contains(nk)) continue;
        prev.put(nk, new long[] {ck, d});
        q.add(new int[] {nx, ny});
      }
    }
    return null;
  }

  public List<String> overworldBfs32(int startPx, int startPy, int goalPx, int goalPy, Set<Long> avoidTiles, int maxNodes) {
    int sx = (startPx / 32) & 0x1FF, sy = (startPy / 32) & 0x1FF;
    int gx = (goalPx / 32) & 0x1FF, gy = (goalPy / 32) & 0x1FF;
    long startK = tileKey(sx, sy), goalK = tileKey(gx, gy);
    Deque<int[]> q = new ArrayDeque<>();
    Map<Long, long[]> prev = new HashMap<>();
    q.add(new int[] {sx, sy});
    prev.put(startK, null);
    int visited = 0;
    while (!q.isEmpty() && visited < maxNodes) {
      int[] cur = q.poll();
      visited++;
      int x = cur[0], y = cur[1];
      long ck = tileKey(x, y);
      if (ck == goalK) {
        List<String> path = new ArrayList<>();
        long k = goalK;
        while (prev.get(k) != null) {
          long[] pr = prev.get(k);
          path.add(DIR_NAMES[(int) pr[1]]);
          k = pr[0];
        }
        Collections.reverse(path);
        return path;
      }
      for (int d = 0; d < 4; d++) {
        int nx = (x + DIRS[d][0]) & 0x1FF, ny = (y + DIRS[d][1]) & 0x1FF;
        long nk = tileKey(nx, ny);
        if (prev.containsKey(nk)) continue;
        if (nk != goalK && isOverworldSolid(nx * 32, ny * 32)) continue;
        if (nk != goalK && avoidTiles != null && avoidTiles.contains(nk)) continue;
        prev.put(nk, new long[] {ck, d});
        q.add(new int[] {nx, ny});
      }
    }
    return null;
  }

  public record DungeonLeg(int fromBank, int fromOffset, DescriptorEntry warp, int toBank, int toOffset) {}

  /** Multi-room BFS across ROM spawn headers from (startBank, startOff) to any offset in goalOffsets. */
  public List<DungeonLeg> solveDungeonRoute(int startBank, int startOff, int startPx, int startPy, Set<Integer> goalOffsets) {
    Set<Integer> warpOps = Set.of(7, 9, 15, 16, 17, 18, 19, 0x8B, 140);
    long startHdr = (((long) startBank) << 16) | (startOff & 0xFFFF);
    Deque<long[]> q = new ArrayDeque<>();
    Map<Long, DungeonLeg> parentLeg = new HashMap<>();
    q.add(new long[] {startBank, startOff});
    parentLeg.put(startHdr, null);
    while (!q.isEmpty() && parentLeg.size() < 400) {
      long[] cur = q.poll();
      int b = (int) cur[0], o = (int) cur[1];
      long hk = (((long) b) << 16) | (o & 0xFFFF);
      if (goalOffsets.contains(o) && hk != startHdr) {
        List<DungeonLeg> route = new ArrayList<>();
        long k = hk;
        while (parentLeg.get(k) != null) {
          DungeonLeg leg = parentLeg.get(k);
          route.add(leg);
          k = (((long) leg.fromBank()) << 16) | (leg.fromOffset() & 0xFFFF);
        }
        Collections.reverse(route);
        return route;
      }
      RoomMap rm;
      try {
        rm = inspectRoom(b, o);
      } catch (Exception e) {
        continue;
      }
      int hx = (hk == startHdr && startPx >= 0) ? startPx : rm.heroSpawnX();
      int hy = (hk == startHdr && startPy >= 0) ? startPy : rm.heroSpawnY();
      Set<Long> warpSet = new java.util.HashSet<>();
      for (DescriptorEntry e : rm.entries()) {
        if (warpOps.contains(e.op())) warpSet.add(tileKey(e.tileX(), e.tileY()));
      }
      // Flood fill room from (hx, hy) stopping at warp tiles
      int sx = hx / 32, sy = hy / 32;
      long sk = tileKey(sx, sy);
      Set<Long> reached = new java.util.HashSet<>();
      Deque<int[]> rq = new ArrayDeque<>();
      rq.add(new int[] {sx, sy});
      reached.add(sk);
      while (!rq.isEmpty()) {
        int[] t = rq.poll();
        int tx = t[0], ty = t[1];
        long tk = tileKey(tx, ty);
        if (warpSet.contains(tk) && tk != sk) continue;
        int cm = mapEdgeMask32(tx * 32, ty * 32, rm.width(), rm.p0(), rm.p1(), rm.p2(), rm.p3());
        for (int d = 0; d < 4; d++) {
          int nx = tx + DIRS[d][0], ny = ty + DIRS[d][1];
          if (nx < 0 || ny < 0 || nx >= rm.width() * 4 || ny >= rm.height() * 4) continue;
          long nk = tileKey(nx, ny);
          if (reached.contains(nk)) continue;
          if ((cm & DIRS[d][2]) != 0) continue;
          int dm = mapEdgeMask32(nx * 32, ny * 32, rm.width(), rm.p0(), rm.p1(), rm.p2(), rm.p3());
          if ((dm & DIRS[d][3]) != 0) continue;
          reached.add(nk);
          rq.add(new int[] {nx, ny});
        }
      }
      for (DescriptorEntry e : rm.entries()) {
        if (!warpOps.contains(e.op())) continue;
        if (e.targetBank() != 0xD5 && e.targetBank() != 0xC5) continue;
        if (!reached.contains(tileKey(e.tileX(), e.tileY()))) continue;
        long nk = (((long) e.targetBank()) << 16) | (e.targetOffset() & 0xFFFF);
        if (!parentLeg.containsKey(nk)) {
          parentLeg.put(nk, new DungeonLeg(b, o, e, e.targetBank(), e.targetOffset()));
          q.add(new long[] {e.targetBank(), e.targetOffset()});
        }
      }
    }
    return List.of();
  }
}
