# s7 — The 7th Saga plugin for Sylph (v3.0.0)

Game-specific tools and web-console panels for **The 7th Saga** (SNES, HiROM). Everything runs in-process through
`ctx.call(...)`, stays in untainted **play mode** (no memory writes; only inputs, reads, save/load and simulation),
and is exposed as `plugin_s7_<tool>` on every Sylph transport.

```python
call("sylph_plugin", op="build", dir="s7")      # compile + hot-load after editing the sources
call("plugin_s7_selftest")                       # scenario checks from the late-game checkpoints (restores state)
```

## Layout

| Source | Role |
| :--- | :--- |
| `rom/RomCatalog.java` | Immutable ROM model: items (pointer directory `$C0:4F3A`), spells (`$C0:7018 + id*12`), monsters (`$C0:7348 + i*42`, battle ID = i + 2), shops/inns (`$C0:8308 + i*27`), towns, room descriptors, overworld/town collision, BFS. |
| `state/GameWorld.java` | Live RAM model: hero (`$7E:1DC0`), bag (`$7E:4C00`), enemies (`$7E:1E80/1F00/1F80`, names from the battle ID), location, story flags, PRNG-2. |
| `control/FieldUi.java` | RAM-verified field UI: map-settle detection, command menu, list cursors, verified Talk, field spells/items, shops (consumables, equipment with trade-in, selling), inns. |
| `control/PlayerController.java` | Doors, walking, dungeon routing, overworld travel (fast + legacy), battles (`battle_action`, `fight_battle`, recovery), grinding, story-boss oracle. |
| `control/Locations.java` | Data-driven service locations (inn / item / weapon / armor rooms), navigation, `rest`, `restock`. |
| `control/GorsiaPlanner.java` | Pure Java port of `gorsia_plan.py` (worst-case-safe depth-3 lookahead, simulator, worst-case check). |
| `control/GorsiaDriver.java` | Live Gorsia tooling: verdict, `fight_gorsia` v3, `tune_gorsia_seed`. |
| `control/SelfTest.java` | `selftest` scenarios. |
| `control/Budget.java` | `max_seconds` budgets + structured results. |

## Conventions

- **Structured results.** Every action tool returns `{ok, reason?, ...}`; long-running ones add `seconds` and a `log`.
  Expected failures (no clerk, not enough gold, no path, time budget) come back as `ok:false` + `reason` (plus
  `location`, `battle_mode`, `hero`); only real bugs raise. Sylph also attaches `plugin_log` (the last 40 `ctx.log`
  lines of the call) to every plugin result.
- **Guardrails.** Every action tool accepts `max_seconds` (defaults per tool below). A hard deadline is checked before
  every emulator step, so even the legacy walkers stop with `ok:false, reason:"time budget exceeded (max_seconds=N)"`;
  self-budgeted tools (shop, rest, restock, goto_spot, travel_overworld, fight_gorsia, tune_gorsia_seed, grind,
  grind_session, selftest) stop themselves at `max_seconds` and get 60 s of grace. All loops call
  `ctx.checkCancelled()` and have iteration caps, so `POST /api/cancel` and `_timeout_s` work too.
  Default `max_seconds` of the other action tools: warp 120, equip 120, heal 180, cast 60, use_item 60, search 60,
  settle 60, talk 180, walk_to 300, enter_door 180, navigate_dungeon 900, save_checkpoint 60, battle_action 120,
  fight_battle 300, fight_boss 1500.
- **Scratch save states** use memory-only `tmp:` slots (`_name` in the code maps to `tmp:name`); nothing is written to
  `kb/seventh_saga/states/` except by `save_checkpoint`.
- **Coordinates** are world pixels; tiles are 32 px (`tile = px / 32`). Overworld tile (80, 136) = px (2560, 4352).

## UI facts the plugin relies on (verified 2026-11-16)

| RAM | Meaning |
| :--- | :--- |
| `$7E:0722` | UI mode: 0 free, 1 field menu/dialog, 2 or 5 battle |
| `$7E:08B6` | Command-menu cursor. Overworld menu = Magic/Item/Status, town/dungeon = Talk/Magic/Item/Status/Search. **Both wrap around** (the old fixed `Up×5` resets landed on the wrong entry, which is why field healing never cast). |
| `$7E:08B8` | 0 menu active · 1 sub-menu or NPC conversation opened · 2 closed / plain message ("Nobody is in that direction.") |
| `$7E:08F6/7` | Field item list row / scroll (list index = row + scroll; lists do not wrap) |
| `$7E:0936/7` | Field spell list row / scroll; also the Use/Discard sub-menu |
| `$7E:0976` | Shop buy/sell/Quit cursor |
| `$7E:09F6/7` | Shop buy or sell list row / scroll |
| `$7E:09B8`, `$7E:09F8` | 1 while a shop list is active / an entry is selected |
| `$7E:0094`, `$7E:0096` | Text engine: `0094 != 0` message finished (waiting for A or a menu), `0096 == 1` Yes/No prompt up. Both are 0 while a message prints; A presses are ignored then. |
| step result `screen.brightness/forced_blank` | Used by `settle`: after a door the hero position only updates after the fade-out. |

Shop dialogue flows (Saro's Airship): consumable `select → "I will buy X for N G." → Yes`; equipment
`select → "X will increase your Defense Power by N." (or "won't be better") → Yes → "If you trade in what you have,
the price will be N G." → Yes (old piece sold, new one equipped) / No (full price, new piece to the bag)`; sell
`sell → bag list (active at once) → select → Yes`. Inn: `Talk → "It costs 2 G ... Would you like a room?" → Yes`.

## Tool reference

Defaults are shown as `name=default`. All tools are called as `plugin_s7_<name>`.

### Read-only queries

| Tool | Args | Returns |
| :--- | :--- | :--- |
| `status` | — | `hero` (level, HP/MP, attack/guard, gear, buffs, spells), `location`, `game_mode`, `battle_mode`, `enemies` (slot, battle `id`, ROM `name`, HP, stats, `active`, `status_resist`, `exp`, `gold`), `story_flags`, `warp_towns`, `p2` (PRNG-2), `frame` |
| `inventory` | — | `items` [{slot, id, name, kind, count, stat_bonus}], `free_slots` |
| `item_name` | `id` or `name` | ItemDef: id, name, kind, stat_bonus, price, kamil_equippable, resist, usable_in_battle |
| `monster` | `id` (battle ID) | MonsterDef from the ROM table: level, HP, MP, Pow, Grd, Mag, Spd, `spells` (`id:weight`), `spell_names`, `element_resist` (index = element − 1), gold, EXP (= gold × 564 / 256), boss |
| `names` | `table=towns` (`towns`/`monsters`/`spells`/`items`/`shops`/`strings`) | name lists / table rows |
| `map` | — | base64 PNG of the overworld or current room with Kamil/NPC markers |
| `locations` | — | the location table with ROM shop lists (row numbers) and inn price |
| `gorsia_script` | `n=20` | Gorsia's next `n` scripted actions from the live PRNG-2 and his MP |
| `gorsia_plan` | `seeds=40`, `depth=3` | verdict for the current p2/state (works at the door and mid-battle): `setup_safe`, `setup_rounds`, `worst_case_win`, `sim_win_rate` (%), `sim_deaths`, `script`, `next_decision` (in battle), `kamil` build, `advice` |

Example: `call("plugin_s7_monster", id=0x47)` → `{"name": "Serpint", "hp": 320, "spell_names": ["MPCTCHR w20", "PETRIFY w80", "REVIVE1 w50"], "exp": 1476, "gold": 670, ...}`.

### Field actions

| Tool | Args | Returns / notes |
| :--- | :--- | :--- |
| `heal` | `preserve_mp=false`, `mode=auto` (`auto`: until HP ≥ 88 %; `efficient`: HEAL 2 top-ups while ≥ 60 HP missing) | `{ok, actions[], hp/mp before/after, hero}`. Cures poison (PURIFY → Antid), HEAL 3 when ≥ 140 HP missing else HEAL 2/1, potions with `preserve_mp` or no MP, MHerb when HEAL 3 is needed but MP is short. Works on the overworld, in towns and dungeons. |
| `cast` | `spell` (ID or name) | `{ok, reason?, spell, hp/mp before/after}`; verified by the MP drop |
| `use_item` | `item` (ID or name) | `{ok, reason?, count/hp/mp before/after}`; verified by the count drop |
| `search` | `dir=Up` | town/dungeon Search (the overworld menu has no Search) |
| `settle` | `max_frames=300` | waits for fade-in + stable hero position/header; `{ok, x, y, location}` |
| `talk` | `dir=Up`, `presses=35`, `step_dir`, `step_frames`, `until_battle=false` | verified Talk (idle hero, Talk cursor, conversation flag, 3 tries) then A presses; with `step_dir` it steps onto an event trigger instead. `{ok, reason?, battle_mode, enemies, hero, flags}` |
| `warp` | `town` | Wind Rune warp to a visited town |
| `equip` | `item` | equip from the bag |
| `save_checkpoint` | `slot`, `title`, `description` | closes menus, refuses tainted sessions, saves a persistent checkpoint |

Example: `call("plugin_s7_heal")` on the overworld at `19g_lv64` → HP 278 → 333, MP 200 → 182.

### Shops, inns and locations

| Tool | Args | Returns / notes |
| :--- | :--- | :--- |
| `shop` | `mode=buy` (`buy`/`sell`), `item`, `count=1`, `list_index` (default: looked up in the location's ROM shop list), `location=airship`, `trade_in=true`, `facing=Up`, `max_seconds=300` | Clerk must be in front of Kamil. `{ok, reason?, done, count_before/after, gold_before/after, slot_before/after (equipment), log}`. Stacks cap at 9. |
| `rest` | `location=airship`, `leave=false`, `on_battle=fight`, `max_seconds=300` | walks to the inn from the overworld / main room / corridor / any room, rests, verifies gold and full HP/MP |
| `restock` | `items` (`{"0x29": 9, "B Aglty": 9}` or `[[41, 9]]`), `absolute=true`, `trade_in=true`, `location=airship`, `leave=false`, `on_battle=fight`, `max_seconds=600` | buys up to the target counts (or that many more with `absolute=false`); rows come from the ROM shop table; equipment goes to the weapon/armor clerk. `{ok, purchases[], gold, log}` |
| `goto_spot` | `location=airship`, `role=inn` (`inn`/`item`/`weapon`/`armor`/`overworld`), `on_battle=fight`, `max_seconds=300` | navigation only |

Examples:

```python
call("plugin_s7_restock", items={"0x29": 9, "0x35": 9, "0x0D": 9})      # B Power, B Aglty, Potn 3 up to 9
call("plugin_s7_restock", items={"0xBF": 1})                              # Immo shield, trading in the equipped shield
call("plugin_s7_rest", leave=True)                                        # inn (2 G) and back to the overworld
call("plugin_s7_shop", mode="sell", item=0x47, count=9)                   # clerk in front of Kamil
```

**Location table.** `Locations.ALL` currently holds Saro's Airship (overworld entrance (2560, 4352) with a 150-frame
entry wait, main room `$D5:D010/D070`, corridor door (6656, 2496), inn door (7808, 2240), item store (7968, 2240),
weapon/armor shop (7808, 2048) with the weapon clerk stand (6240, 2496) and armor clerk stand (6304, 2496), room exit
(6272, 2592), corridor exit (7872, 2336), airship exit (6656, 2624), shop table #33). To add a town, append a
`Location` with its entrance, doors, exits and one `Room` per service (corridor door, room header, clerk stand +
facing) and the ROM shop index; maps are classified by header and by the exits in the ROM room descriptors.

### Navigation

| Tool | Args | Returns / notes |
| :--- | :--- | :--- |
| `travel_overworld` | `x`, `y`, `mode=fast` (`fast`/`lookahead`), `on_battle=fight` (`fight`/`escape`/`reroll`), `enter_wait=0`, `avoid_entrances=true`, `max_legs=120`, `max_seconds=600` | fast: BFS over the walkable overworld + legs of ≤ 4 tiles, stops on battles/map changes, settled arrival (`enter_wait` frames on the goal tile for entrances). `reroll` simulates 8 pre-waits of the leg on parallel workers (`sylph_sim` v2) and commits the first battle-free one; battles that cannot be avoided are fought. `lookahead` = legacy walker. `{ok, arrived, legs, battles, rerolled_legs, x, y, location, log}` |
| `walk_to` | `x`, `y`, `avoid_npcs=false` | town/dungeon walker with battle escape and field heal |
| `enter_door` | `x`, `y`, `dir`, `avoid_npcs=false`, `stair=false` | walks next to the door, steps on, waits until the new map settled; `{ok, x, y, game_mode, header}` |
| `route_dungeon` | `goals` (header offsets) | multi-room BFS route |
| `navigate_dungeon` | `goals` | executes the route leg by leg (e.g. `[0xF49A]` = Final Fortress top floor, 9 legs) |

Example: `call("plugin_s7_travel_overworld", x=2560, y=4352, enter_wait=150, on_battle="reroll")` walks into Saro's Airship.

### Battles

| Tool | Args | Returns / notes |
| :--- | :--- | :--- |
| `battle_action` | `kind=attack` (`attack`/`defend`/`escape`/`item`/`spell`), `arg` | one command, waits for the next menu; `{ok, hero_hp/mp before/after, enemy0_hp, battle_active, menu_open}` |
| `fight_battle` | `use_buffs=true`, `max_turns=40`, `recover=false` | heal on worst-case threat (ROM spell table + Kamil's resists), PETRIFY when Mag allows, B Aglty/B Power, Defend-charge, attack. `recover=true` re-fights with potions / escapes from a save state if Kamil would fall. |
| `fight_boss` | `buffs`, `allow_town_mode` | story-boss save-state oracle; Gorsia is delegated to `fight_gorsia` |
| `grind` | `battles=10`, `max_seconds=600`, `use_buffs`, `stop_at_level`, `min_buffs=1`, `avoid_ids`, `max_rerolls=24`, `max_enemies=3` | overworld grinding with formation re-rolls and death recovery; `{stop_reason, won, fled, reloads, exp_gained, level, recent}` |
| `grind_session` | `location=airship`, `spot_x=2752`, `spot_y=4480`, `stop_at_level`, `battles_per_call=12`, `restock={"0x29":9,"0x35":9}`, `max_seconds=1800` | grind calls + inn/restock trips until a level or time cap |

### Emperor Gorsia

| Tool | Args | Returns / notes |
| :--- | :--- | :--- |
| `fight_gorsia` | `depth=3`, `max_turns=200`, `max_reloads=30`, `max_seconds=1500` | **v3**: each round reads Kamil's build and the battle from RAM, runs the worst-case-safe depth-3 planner against Gorsia's PRNG-2 script (Kamil acts first) and executes the chosen command with `battle_action`. A per-round save state (ring of 4 `tmp:` slots) is used only if Kamil falls after a forced risk (reload, ban the command, retry; 6 bans → replay the previous round). `{ok, won, rounds, actions, reloads, forced_risks, gorsia_hp, hero, log}` |
| `gorsia_plan` | see above | verdict before or during the fight |
| `tune_gorsia_seed` | `door_x=4288`, `door_y=3584`, `max_battles=6`, `max_laps=40`, `window=400`, `mp_target=0`, `max_seconds=900` | near Gorsia's door: walk laps until a random battle, B Aglty once then Defend (HEAL 3 below 45 %), escape as soon as p2 is worst-case setup-safe for the current build (save before; failed escapes are reloaded), walk back, field-heal, optionally drink MHerb 2 up to `mp_target`, verify p2 unchanged and still setup-safe. On failure the start state is restored. |

Typical endgame sequence from `19i_before_gorsia`:

```python
call("plugin_s7_gorsia_plan")                       # setup_safe false -> tune
call("plugin_s7_tune_gorsia_seed", mp_target=190)   # escape on a safe p2, back to the door, MHerbs
call("plugin_s7_talk", step_dir="Up", step_frames=16, presses=45, until_battle=True)
call("plugin_s7_fight_gorsia")                       # won in 35 rounds from 19l_gorsia_battle_start
```

### Verification

| Tool | Args | Returns |
| :--- | :--- | :--- |
| `selftest` | `checks` (subset of `catalog`, `shop_buy`, `shop_sell`, `equip_buy`, `field_heal_overworld`, `field_heal_dungeon`, `grind`, `gorsia`), `max_seconds=2400` | saves the live state to `tmp:selftest_live`, runs each check from its checkpoint, restores the state; `{ok, passed, total, results[{check, pass, detail, seconds, ...}]}` |

Checks: catalog sanity (0x47 Serpint, 0x57 Dogun, 0x18 Crab, 0x28 Gorsia, spells, Immo/Vict, shop #33); M Water purchase
and Harp sale at Saro's Airship from `19h_final_prep` (first call); Immo shield purchase with the Amulet trade-in from
`19g_lv64` (overworld → airship → armor clerk, 46,000 G); field heal on the overworld (`19g_lv64`) and in the Final
Fortress after a roaming battle (`19i_before_gorsia`); 2 grind battles from `19f_grind_start`; `fight_gorsia` from
`19l_gorsia_battle_start` (must win).

Last full run (2026-11-16, Sylph core with sim v2): **8/8 passed in 171 s**.

| Check | Result |
| :--- | :--- |
| catalog | monsters 0x47/0x57/0x18/0x28, spells, items, shop #33 OK |
| shop_buy | M Water 0 → 1, gold 74,856 → 73,656 on the first call (3.0 s) |
| shop_sell | Harp 9 → 8, gold +250 on the first call (3.3 s) |
| equip_buy | Amulet → Immo shield, paid 46,000 (overworld travel incl. one battle, 3 doors; 16.5 s) |
| field_heal_overworld | HP 278 → 333, MP 200 → 182 (1.2 s) |
| field_heal_dungeon | HEAL 2 in the Final Fortress: HP 283 → 333, MP 169 → 151 (37.7 s incl. 4 battles) |
| grind | 3 travel legs, 2 battles won, EXP +2,643 (25.1 s) |
| gorsia | won in 35 rounds, 0 reloads, 0 forced risks, Kamil at 204 HP (84.1 s) — identical to the Python driver |

Also verified manually: `rest leave=true` from `19g_lv64` (battle on the way, gold −2, HP/MP full, back on the
overworld, 14 s); `tune_gorsia_seed mp_target=190` from `19i_before_gorsia` (p2 DD5B, 5 % → escaped on D4B1 after 13
rounds, 3 MHerbs, setup-safe, 32 s); `travel_overworld on_battle=reroll` (8 of 9 legs re-timed battle-free);
`shop trade_in=false` (51,000 G, new shield to the bag).

## Known limitations

- The location table only contains Saro's Airship; other towns need entries (the ROM shop table is already parsed for
  all 40 shops, so only geometry is needed).
- `trade_in=false` waits for the trade-in text and then picks No by timing; it is verified afterwards (gold = full
  price, new piece in the bag).
- The Yes/No cursor itself has no known RAM address; Yes is the default and No is chosen with one Down press.
- `warp` and `equip` still use fixed menu scripts (they open the menu at its first entry, which matched every test).
- `fight_boss` (story bosses) keeps the old save-state oracle; only Gorsia moved to the planner.
- The Gorsia planner assumes Kamil fights alone with the endgame kit (Vict/Kryn/Immo); missing runes or buffs are
  treated as unavailable, and without the Wizard and Light runes Gorsia cannot be hurt.
- Field messages such as "HP55 healed" do not set the text-done flags, so field casts wait a fixed time for them.
- Formation re-rolls in `grind` still use save/load timing shifts; `travel_overworld on_battle=reroll` uses the
  parallel simulator.

## Changelog

- **3.0.0 (2026-11-16)**: monster table rebuilt from `$C0:7348` (fixes names off by two, e.g. Serpint shown as
  "D.Trick"); spell table from the ROM; weapon range fixed to 0x65..0x96; shop/inn table; RAM-verified field UI (field
  healing works on the overworld and in dungeons; first shop call after a door works; selling works on the first try;
  equipment purchases with trade-in); door/transition settling; fast overworld travel; location table with `rest` /
  `restock` / `goto_spot`; Gorsia planner port with `gorsia_plan`, `fight_gorsia` v3 and `tune_gorsia_seed`;
  `grind_session`; `selftest`; `tmp:` scratch slots. Removed: `fightGorsiaV2` and the Gorsia branches of the boss
  oracle.
