package sylph.plugins.s7.state;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import sylph.plugin.PluginContext;
import sylph.plugins.s7.rom.RomCatalog;
import sylph.plugins.s7.rom.RomCatalog.ItemDef;
import sylph.plugins.s7.rom.RomCatalog.MonsterDef;
import sylph.plugins.s7.rom.RomCatalog.SpellDef;
import sylph.plugins.s7.rom.RomCatalog.TownDef;

/**
 * Object-Oriented Live Game World Model for The 7th Saga.
 *
 * <p>Decoupled from SNES hardware via {@link StateBackend}: in Sylph it reads live WRAM via
 * {@link PluginContext}; in the Android behavior port it can be backed by native Java state.
 */
public final class GameWorld {

  public interface StateBackend {
    int read8(int busAddr);
    int read16(int busAddr);
    int read24(int busAddr);
    byte[] readWram(int offset, int length);
    int frame();
    boolean tainted();
  }

  public static StateBackend fromPluginContext(PluginContext ctx) {
    return new StateBackend() {
      @Override public int read8(int busAddr) { return ctx.read8(busAddr); }
      @Override public int read16(int busAddr) { return ctx.read16(busAddr); }
      @Override public int read24(int busAddr) { return ctx.read24(busAddr); }
      @Override public byte[] readWram(int offset, int length) { return ctx.readWram(offset, length); }
      @Override public int frame() { return ctx.frame(); }
      @Override public boolean tainted() { return ctx.tainted(); }
    };
  }

  public record InventorySlot(int slotIndex, ItemDef item, int count, boolean equippedFlag) {
    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("slot", slotIndex);
      m.put("id", String.format("0x%02X", item.id()));
      m.put("id_int", item.id());
      m.put("name", item.name());
      m.put("kind", item.kind().name());
      m.put("count", count);
      if (item.statBonus() > 0) m.put("stat_bonus", item.statBonus());
      return m;
    }
  }

  public static final class StoryFlags {
    public static final int DOROS_SLAIN = 0x20;
    public static final int SERPENT_SLAIN = 0x23;
    public static final int HAS_THE_STAR = 0x25;
    public static final int GORFUN_CLEARED = 0x27;
    public static final int LUZE_BOSS_SLAIN = 0x2E;
    public static final int RARSA_FORTUNE = 0x30;
    public static final int MOON_RUNE_GIVEN = 0x33;
    public static final int DOGUN_SLAIN = 0x35;
    public static final int MAGIC_SEALED = 0x3A;
    public static final int CURSE_ACTIVE = 0x3C;
    public static final int PALSU_TALKED = 0x47;
    public static final int METAL_PISON_SLAIN = 0x59;
    public static final int GUANAS_ELDER_TALKED = 0x85;
    public static final int DYING_SARO_TALKED = 0x86;
    public static final int MOONLIGHT_CHEST = 0x138;

    private final byte[] raw;

    public StoryFlags(byte[] raw4E00) {
      this.raw = raw4E00 != null ? raw4E00 : new byte[96];
    }

    public boolean isSet(int flagBit) {
      int byteIdx = flagBit >> 3;
      if (byteIdx < 0 || byteIdx >= raw.length) return false;
      return ((raw[byteIdx] >> (flagBit & 7)) & 1) != 0;
    }

    public boolean isMagicSealed() {
      return isSet(MAGIC_SEALED);
    }

    public List<String> activeSummary() {
      List<String> out = new ArrayList<>();
      if (isSet(SERPENT_SLAIN)) out.add("Serpent Slain");
      if (isSet(MOON_RUNE_GIVEN)) out.add("Moon Rune");
      if (isSet(DOROS_SLAIN)) out.add("Doros Slain");
      if (isSet(LUZE_BOSS_SLAIN)) out.add("Luze Cleared");
      if (isSet(RARSA_FORTUNE)) out.add("Rarsa Fortune");
      if (isSet(MAGIC_SEALED)) out.add("Curse (Magic Sealed)");
      if (isSet(MOONLIGHT_CHEST)) out.add("Moonlight");
      if (isSet(DOGUN_SLAIN)) out.add("Dogun Slain");
      if (isSet(GORFUN_CLEARED)) out.add("Past Ticondera");
      if (isSet(DYING_SARO_TALKED)) out.add("Saro Restored");
      return out;
    }
  }

  public final class HeroState {
    public int charId() { return backend.read8(0x7E1DC0); }
    public int level() { return backend.read8(0x7E1DC2); }
    public int hp() { return backend.read16(0x7E1DC4); }
    public int maxHp() { return backend.read16(0x7E1DC6); }
    public int mp() { return backend.read16(0x7E1DC8); }
    public int maxMp() { return backend.read16(0x7E1DCA); }
    public int basePower() { return backend.read16(0x7E1DCC); }
    public int magic() { return backend.read8(0x7E1DCE); }
    public int speed() { return backend.read8(0x7E1DCF); }
    public int baseGuard() { return backend.read16(0x7E1DDC); }
    public int exp() { return backend.read24(0x7E1DD5); }
    public int gold() { return backend.read24(0x7E1DD8); }
    public int statusBits() { return backend.read16(0x7E1DDE); }

    public ItemDef equippedWeapon() {
      int id = backend.read8(0x7E1DD2);
      return (id != 0 && id != 0xFF) ? catalog.item(id) : null;
    }

    public ItemDef equippedArmor() {
      int id = backend.read8(0x7E1DD3);
      return (id != 0 && id != 0xFF) ? catalog.item(id) : null;
    }

    public ItemDef equippedShield() {
      int id = backend.read8(0x7E1DD4);
      return (id != 0 && id != 0xFF) ? catalog.item(id) : null;
    }

    public boolean isEquipped(int itemId) {
      return backend.read8(0x7E1DD2) == itemId
          || backend.read8(0x7E1DD3) == itemId
          || backend.read8(0x7E1DD4) == itemId;
    }

    public int effectiveAttack() {
      ItemDef w = equippedWeapon();
      return basePower() + (w != null ? w.statBonus() : 0);
    }

    public int effectiveGuard() {
      ItemDef a = equippedArmor();
      ItemDef s = equippedShield();
      return baseGuard() + (a != null ? a.statBonus() : 0) + (s != null ? s.statBonus() : 0);
    }

    /** Kamil's resist (0..100) at index 0..6 (= spell element - 1) from equipped armor + shield. */
    public int resist(int resIdx) {
      if (resIdx < 0 || resIdx > 6) return 0;
      int r = 0;
      ItemDef a = equippedArmor();
      ItemDef s = equippedShield();
      if (a != null && a.elementResist() != null && resIdx < a.elementResist().length) r += a.elementResist()[resIdx];
      if (s != null && s.elementResist() != null && resIdx < s.elementResist().length) r += s.elementResist()[resIdx];
      return Math.min(100, r);
    }

    /** Count of {@code itemId} in the bag (0 if none). */
    public int bagCount(int itemId) {
      for (InventorySlot s : inventory()) {
        if (s.item().id() == itemId) return s.count();
      }
      return 0;
    }

    /** Hero struct equipment byte at +0x12 (weapon), +0x13 (armor), +0x14 (shield/accessory). */
    public int equipSlot(int offset) {
      return backend.read8(0x7E1DC0 + offset);
    }

    public boolean isPoisoned() {
      return (statusBits() & 0x02) != 0;
    }

    public boolean isDefending() {
      return (statusBits() & 0x0800) != 0;
    }

    public List<String> buffsAndStatuses() {
      int bits = statusBits();
      List<String> b = new ArrayList<>();
      if ((bits & 0x0800) != 0) b.add("Defend");
      if ((bits & 0x04) != 0) b.add("B Prtct");
      if ((bits & 0x10) != 0) b.add("B Aglty");
      if ((bits & 0x20) != 0) b.add("B Power");
      if ((bits & 0x0200) != 0) b.add("Light Rn");
      if ((bits & 0x02) != 0) b.add("Poison");
      if ((bits & 0x08) != 0) b.add("Paralyze");
      if (flags().isMagicSealed()) b.add("Magic Sealed");
      return b;
    }

    public List<InventorySlot> inventory() {
      byte[] raw = backend.readWram(0x4C00, 256);
      List<InventorySlot> out = new ArrayList<>();
      for (int i = 0; i < 256; i += 2) {
        int id = raw[i] & 0xFF;
        int cntByte = raw[i + 1] & 0xFF;
        if (id == 0 || id == 0xFF) continue;
        boolean eq = (cntByte & 0x80) != 0;
        int cnt = cntByte & 0x7F;
        out.add(new InventorySlot(out.size(), catalog.item(id), cnt == 0 ? 1 : cnt, eq));
      }
      return out;
    }

    public int findBagIndex(int itemId) {
      List<InventorySlot> inv = inventory();
      for (int i = 0; i < inv.size(); i++) {
        if (inv.get(i).item().id() == itemId) return i;
      }
      return -1;
    }

    public boolean ownsItem(int itemId) {
      return isEquipped(itemId) || findBagIndex(itemId) >= 0;
    }

    public List<SpellDef> learnedSpells() {
      byte[] raw = backend.readWram(0x1DE0, 16);
      List<SpellDef> out = new ArrayList<>();
      for (byte b : raw) {
        int id = b & 0xFF;
        if (id != 0 && id != 0xFF) out.add(catalog.spell(id));
      }
      return out;
    }

    public List<SpellDef> usableSpells() {
      if (flags().isMagicSealed()) return List.of();
      return learnedSpells();
    }

    public int findSpellIndex(int spellId) {
      List<SpellDef> sp = usableSpells();
      for (int i = 0; i < sp.size(); i++) {
        if (sp.get(i).id() == spellId) return i;
      }
      return -1;
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("level", level());
      m.put("hp", hp());
      m.put("max_hp", maxHp());
      m.put("mp", mp());
      m.put("max_mp", maxMp());
      m.put("base_power", basePower());
      m.put("effective_attack", effectiveAttack());
      m.put("base_guard", baseGuard());
      m.put("effective_guard", effectiveGuard());
      m.put("magic", magic());
      m.put("speed", speed());
      m.put("exp", exp());
      m.put("gold", gold());
      ItemDef w = equippedWeapon(), a = equippedArmor(), s = equippedShield();
      m.put("weapon", w != null ? w.name() + " (+" + w.statBonus() + ")" : "-");
      m.put("armor", a != null ? a.name() + " (+" + a.statBonus() + ")" : "-");
      m.put("shield", s != null ? s.name() + " (+" + s.statBonus() + ")" : "-");
      m.put("buffs", buffsAndStatuses());
      m.put("spells", usableSpells().stream().map(SpellDef::name).toList());
      return m;
    }
  }

  public final class LocationState {
    public int gameMode() { return backend.read8(0x7E071F); }
    public boolean isOverworld() { return gameMode() == 3; }
    public boolean isTown() { return gameMode() == 4; }
    public boolean isDungeon() { return gameMode() == 5; }
    public int headerBank() { return backend.read8(0x7E07CD); }
    public int headerOffset() { return backend.read16(0x7E07CB); }
    public int pixelX() { return backend.read16(0x7E0AA6); }
    public int pixelY() { return backend.read16(0x7E0AA8); }
    public int tileX() { return pixelX() / 32; }
    public int tileY() { return pixelY() / 32; }

    public List<TownDef> visitedTowns() {
      byte[] raw = backend.readWram(0x50E0, 24);
      List<TownDef> out = new ArrayList<>();
      for (byte b : raw) {
        int tid = b & 0xFF;
        if (tid != 0 && tid != 0xFF) out.add(catalog.town(tid));
      }
      return out;
    }

    public int findVisitedTownIndex(int townId) {
      List<TownDef> list = visitedTowns();
      for (int i = 0; i < list.size(); i++) {
        if (list.get(i).id() == townId) return i;
      }
      return -1;
    }

    public Set<Long> activeNpcTiles() {
      byte[] raw = backend.readWram(0x0D40, 0x440);
      Set<Long> blocked = new HashSet<>();
      for (int off = 0; off + 0x2A <= raw.length; off += 0x40) {
        if ((raw[off + 2] & 0xFF) == 0xC1 && (raw[off + 3] & 0x80) != 0) {
          int ex = (raw[off + 0x26] & 0xFF) | ((raw[off + 0x27] & 0xFF) << 8);
          int ey = (raw[off + 0x28] & 0xFF) | ((raw[off + 0x29] & 0xFF) << 8);
          if (ex > 0 || ey > 0) {
            blocked.add(RomCatalog.tileKey(Math.round(ex / 32f), Math.round(ey / 32f)));
          }
        }
      }
      return blocked;
    }

    public List<int[]> radarMonsterTiles() {
      byte[] oam = backend.readWram(0x4000, 112);
      Integer hxOam = null, hyOam = null;
      List<int[]> mdots = new ArrayList<>();
      for (int i = 0; i < 28; i++) {
        int x = oam[i * 4] & 0xFF;
        int y = oam[i * 4 + 1] & 0xFF;
        int t = oam[i * 4 + 2] & 0xFF;
        if (y >= 112) continue;
        if (t == 0xBB && hxOam == null) {
          hxOam = x;
          hyOam = y;
        } else if (t == 0xBF) {
          mdots.add(new int[] {x, y});
        }
      }
      if (hxOam == null) return List.of();
      int htx = tileX(), hty = tileY();
      boolean ow = isOverworld();
      double scale = ow ? 2.5 : 2.0;
      List<int[]> out = new ArrayList<>();
      for (int[] m : mdots) {
        int mtx = htx + (int) Math.round((m[0] - hxOam) / scale);
        int mty = hty + (int) Math.round((m[1] - hyOam) / scale);
        if (ow) {
          mtx &= 0x1FF;
          mty &= 0x1FF;
        }
        out.add(new int[] {mtx, mty, Math.abs(m[0] - hxOam) + Math.abs(m[1] - hyOam)});
      }
      return out;
    }

    public String summary() {
      if (battle().isActive()) return "\u2694 Battle";
      if (isOverworld()) return String.format("Overworld (%d, %d)", tileX(), tileY());
      return String.format("%s $%02X:%04X (%d, %d)",
          isDungeon() ? "Dungeon" : "Town", headerBank(), headerOffset(), tileX(), tileY());
    }
  }

  public record EnemyCombatant(
      int slot,
      int level,
      int hp,
      int maxHp,
      int mp,
      int maxMp,
      int power,
      int guard,
      int magic,
      int speed,
      MonsterDef monsterDef,
      int battleId,
      int status) {

    /** Status bit 0x0001 is the "active" flag; PETRIFY clears it (the monster stops acting but keeps its HP). */
    public boolean isActive() {
      return hp > 0 && (status & 0x0001) != 0;
    }

    public String displayName() {
      return (monsterDef != null && !monsterDef.name().isBlank() && !"?".equals(monsterDef.name()))
          ? monsterDef.name()
          : ("Enemy " + slot);
    }

    public Map<String, Object> toMap() {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("slot", slot);
      m.put("id", String.format("0x%02X", battleId));
      m.put("status", String.format("0x%04X", status));
      m.put("name", displayName());
      m.put("level", level);
      m.put("hp", hp);
      m.put("max_hp", maxHp);
      m.put("mp", mp);
      m.put("power", power);
      m.put("guard", guard);
      m.put("magic", magic);
      m.put("speed", speed);
      if (monsterDef != null) {
        m.put("weak_to_fire", monsterDef.isWeakToFire());
        m.put("status_resist", monsterDef.statusResist());
        m.put("exp", monsterDef.exp());
        m.put("gold", monsterDef.gold());
      }
      m.put("active", isActive());
      return m;
    }
  }

  public final class BattleState {
    private static final int[] ENEMY_BASES = {0x7E1E80, 0x7E1F00, 0x7E1F80};

    public int battleMode() { return backend.read8(0x7E0722); }
    public boolean isActive() { int bm = battleMode(); return bm == 2 || bm == 5; }
    public boolean isDialogueOrMenuOpenInField() { return battleMode() == 1 && !isActive(); }
    public int cursorIndex() { return backend.read8(0x7E08B6); }
    public int menuClosedFlag() { return backend.read8(0x7E08B8); }
    public int battleHandlerPtr() { return backend.read16(0x7E0880); }
    public int prngSeed() { return backend.read16(0x7E006C); }
    /** PRNG-2 ($7E:0070 lo, $7E:0072 hi): Gorsia's AI script seed; static on the field. */
    public int prng2() { return backend.read8(0x7E0070) | (backend.read8(0x7E0072) << 8); }

    public boolean isMenuOpen() {
      return isActive() && menuClosedFlag() == 0 && battleHandlerPtr() == 0x39F9;
    }

    public boolean isEscapeRunningAway() {
      return battleHandlerPtr() == 0x419D;
    }

    public boolean isMenuSlidingOpen() {
      return battleHandlerPtr() == 0x38D7;
    }

    public List<EnemyCombatant> enemies() {
      if (!isActive()) return List.of();
      List<EnemyCombatant> out = new ArrayList<>();
      for (int i = 0; i < ENEMY_BASES.length; i++) {
        int base = ENEMY_BASES[i];
        int hp = backend.read16(base + 0x04);
        int maxHp = backend.read16(base + 0x06);
        if (hp == 0 && maxHp == 0) continue;
        int lv = backend.read16(base + 0x02);
        int mp = backend.read16(base + 0x08);
        int maxMp = backend.read16(base + 0x0A);
        int pwr = backend.read16(base + 0x0C);
        int mag = backend.read8(base + 0x0E);
        int spd = backend.read8(base + 0x0F);
        int grd = backend.read16(base + 0x1C);
        int battleId = backend.read8(base + 0x01);
        // The battle ID at +1 indexes the ROM monster table directly (struct i = battleId - 2); the stat matcher is
        // only a fallback for unknown IDs (it confused look-alike monsters, e.g. Serpint showed as "D.Trick").
        MonsterDef def = catalog.monsterByBattleId(battleId);
        if (def == null) def = catalog.matchMonster(maxHp, pwr, grd);
        out.add(new EnemyCombatant(i, lv, hp, maxHp, mp, maxMp, pwr, grd, mag, spd, def, battleId,
            backend.read16(base + 0x1E)));
      }
      return out;
    }

    public boolean allEnemiesDead() {
      for (int base : ENEMY_BASES) {
        if (backend.read16(base + 0x04) > 0) return false;
      }
      return true;
    }
  }

  private final StateBackend backend;
  private final RomCatalog catalog;
  private final HeroState hero = new HeroState();
  private final LocationState location = new LocationState();
  private final BattleState battle = new BattleState();

  public GameWorld(StateBackend backend, RomCatalog catalog) {
    this.backend = backend;
    this.catalog = catalog;
  }

  public StateBackend backend() { return backend; }
  public RomCatalog catalog() { return catalog; }
  public HeroState hero() { return hero; }
  public LocationState location() { return location; }
  public BattleState battle() { return battle; }
  public StoryFlags flags() { return new StoryFlags(backend.readWram(0x4E00, 96)); }
}
