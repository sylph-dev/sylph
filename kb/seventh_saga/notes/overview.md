# THE 7TH SAGA — Discovery Overview

- **Slug:** `seventh_saga`
- **SHA-256:** `4dd631433c867ba920997fd3add2c838b62e70e06e0ef55c53884b8b68b0dd27`
- **ROM:** `roms/seventh_saga.sfc` — 1.5 MB HiROM, banks `$C0..$D7` (file offset = `(bank − 0xC0) << 16 | addr`; `$D8..$DF` mirror `$D0..$D7`)
- **Confirmed Symbols:** 38 / 38 · **Experiments Logged:** 40 *(as of 2026-11-16; this file is hand-written, so Sylph no longer regenerates these counts)*
- **Status (2026-11-16): game completed.** Solo Kamil beat Emperor Gorsia at Lv 64 in 35 rounds with 0 reloads and reached the credits (`21_credits_roll`, frame 7,708,473), untainted in `play` mode.

## Where things are

| What | Where |
| :--- | :--- |
| Game plugin (`plugin_s7_*` tools: travel, dungeon navigation, battles, shops) | [plugins/s7/README.md](../plugins/s7/README.md) |
| Sylph tooling (expressions, parallel `sylph_sim` branch search, plugin API incl. `ctx.simulate` / `ctx.value`) | [sylph/docs/11-tool-reference.md](../../../docs/11-tool-reference.md) §3.3 / §4.3, [sylph/docs/12-plugins.md](../../../docs/12-plugins.md) |
| Save states | `states/*.state` + `states/state_tree.toml` (slots starting with `_` are scratch) |
| Symbols / enums / routines | `state/memory.toml`, `state/enums.toml`, `code/routines.toml` |
| ROM map, CDL, asset provenance | `world/rom_map.toml`, `world/cdl.bin`, `world/asset_catalog.json` |
| Text tables, logs | `text/tables.toml`, `experiments.jsonl`, `changes.jsonl` |

## Milestone checkpoints

| Slot | Frame | Milestone |
| :--- | ---: | :--- |
| `00_title` | 995 | Title screen |
| `08_key_of_earth` | 78,892 | Romus cured with the Whistle |
| `12_wind_rune` | 265,593 | 1st rune (Cave of Melenam) |
| `14_water_rune` | 1,198,988 | Guntz well |
| `15_star_rune` | 1,640,354 | Wilme duel, Patrof |
| `16_moon_rune` | 2,778,922 | Serpent, then Prosa in Telaine |
| `17_light_rune` | 2,950,857 | Doros, Bilthem |
| `18_sky_rune` | 3,684,047 | Sky Rune thief (Lux) |
| `19_past_ticondera` | 4,021,764 | Time warp (Lv 43) |
| `19a_airship_geared` | 4,186,463 | Vict sword + Kryn armor |
| `19b_all_7_runes` | 5,472,624 | Past runes from the Shrine of Saro |
| `19c_before_gorsia` | 5,486,499 | First visit, Lv 44 (no winnable start) |
| `19g_lv64` | 7,587,142 | Grind done, 130,260 G |
| `19h_final_prep` | 7,632,986 | Immo shield, full supplies |
| `19j_p2_tuned` / `19k_ready_gorsia` | 7,654,149 / 7,658,066 | AI seed p2 = `D4B1` |
| `19l_gorsia_battle_start` | 7,659,143 | Battle start |
| `20_gorsia_defeated` | 7,686,872 | Win |
| `21_credits_roll` | 7,708,473 | Credits |

## Quick facts (verified unless marked)

- **Hero struct `$7E:1DC0`:** `+2` Lv, `+4` HP, `+6` max HP, `+8` MP, `+0x0A` max MP, `+0x0C` Pow, `+0x0E` Mag, `+0x0F` Spd, `+0x12/13/14` weapon/armor/shield, `+0x15` EXP (u24), `+0x18` gold (u24), `+0x1C` base Guard, `+0x1E` status (`$7E:1DDE`: `0x0004` B Prtct, `0x0010` B Aglty, `0x0020` B Power, `0x0800` Defend charge, `0x1000` Defend selected), `+0x20..2F` spells.
- **Enemy structs `$7E:1E80/$1F00/$1F80`:** `+1` battle ID (= monster record index + 2), `+4` HP, `+0x18` Gorsia's rune mask, `+0x1C` Guard, `+0x1E` status (`0x0001` = active; PETRIFY clears it).
- **Other RAM:** inventory `$7E:4C00` (ID, count | `0x80` equipped; stacks cap at 9); event flags `$7E:4E00`; PRNG‑1 `$7E:006C/6E` (`rand` `$C2:95F2`); **PRNG‑2 `$7E:0070/72`** (monster AI, static on the field).
- **ROM tables:** monsters `$C0:7348 + i*42` (gold `+34`, EXP = gold × 564 / 256); spells `$C0:7018 + N*12`; items via `$C0:4F3A` (`+0` tier = attack/guard bonus); shops `$C0:8308 + i*27` (inn price `+22`); EXP `$C0:8CC5` (index = Lv − 1); formations `$C0:58DF` (main) / `$C0:5F6F` (past overworld, flag `0x001A`); overworld zone grid `$CE:7234`.
- **Battle:** `Atk = Pow (×2 B Power) + weapon tier`; physical `Atk − Guard/2`, 75–125 % roll; Defend ×1.5 on the next attack and halves physical damage that round only; evasion from the Spd difference (`$C4:A355`); Kamil always acts before Gorsia; bosses never crit; carried Harp blocks VACUUM 1, carried Mirror blocks PETRIFY (using a Mirror does nothing).
- **Gorsia** (`0x28`; 4000 HP): Wizard rune → form `0x35`, Light rune → `0x36`, then Water halves current HP, Moon halves Pow, Star halves Guard, Sky sets Mag 200, Wind sets Spd 200. AI `$C4:5741` reads PRNG‑2; the seed left by the last random battle is his whole script, so tune it by escaping a random battle on a good value.

## Gotchas for agents

- Notes written before 2026-11-16 may use the old `s7` monster catalog, which was misaligned by two records (Serpint showed as "D.Trick", F.Night + D.Night as "Undeed + V.Night").
- The weapon `+0x08` and armor `+0x0F` fields are **not** the attack/guard bonus; older docs quoted them ("Brill Sword +400").
- Older notes are also wrong that Gorsia acts first, that the Mirror reflects spells, and that S.Brain gives 4,000–8,000 EXP (it gives 1,762 EXP and 800 G).
- Saro's Airship: wait about 150 frames on the entrance tile, and let the fade finish before using doors. The first shop talk right after entering a room sometimes does nothing; retry it.
- Field menus keep their cursor positions; overworld menus have no Talk.
- Known plugin leftover: field healing in `grindBattles` never casts outside battle (the run used the 2 G inn instead).

## Open questions

- Present-rune battle effects (Water amount, Star, Moon, Light, Sky) and whether the present Wind Rune does anything in battle.
- Meaning of spell byte `+5`, item byte `+0`, weapon `+0x08`, armor `+0x0F`; the role of `$C3:0000..$C3:EDAF`; whether `$D5:DBCE` is the Polasu cave.
- Which monster records the Dying Saro's Cave guards use (guard 2 had 3,400 HP).

## Revision log — 2026-11-16

- Replaced the auto-generated 6-line stub with a hand-written overview (completion status, KB layout, milestone checkpoints, verified quick facts, gotchas, open questions). Because it is now longer than 12 lines, Sylph's `KnowledgeBase` export keeps it instead of regenerating it.
