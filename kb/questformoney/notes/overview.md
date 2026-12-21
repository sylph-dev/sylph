# UWOL: Quest for Money (`questformoney.sfc`) — Discovery Overview

- **Slug:** `questformoney`
- **Title:** `UWOLQUESTFORMONEY` (by The Mojon Twins / SNES port by Alekmaul using PVSnesLib)
- **SHA-256:** `dde3159ee982715d7932a96344994b75798676f7df5411f3517eb0c3b6061e90`
- **CRC32:** `e3bf975f`
- **Mapper:** `LoROM` (256 KB, no expansion chips)
- **Confirmed WRAM Symbols:** 40 / 40 (`state/memory.toml`)
- **Confirmed 65816 Routines:** 15 (`code/routines.toml`)
- **Experiments Logged:** 40 (`experiments.jsonl`)
- **Live Playthrough Progress:** 5 Levels Completed (**Level 1-1**, **Level 2-1**, **Level 3-1**, **Level 4-2**, **Level 5-3**) -> Reached **Level 6-3** (`pyramid_row = 6`, `lives = 3`, `total_coins = 47`, `score = 677`)

## Discovered WRAM Memory Map (`$7E:0000..$7E:FFFF`)

| Address | Name | Type | Role | Description |
|---|---|---|---|---|
| `wram:002401` (`$7E:2401`) | `collision_map` | `u8[768]` | `room_state` | 32×28 room collision tilemap (`WRAM[$7E:2401 + (tile_y << 5) + tile_x]`, values `>= 0x40` solid, queried by `$00:A8CF`) |
| `wram:003757` (`$7E:3757`) | `player_x_subpx` | `u16` | `physics` | Player 16-bit fixed-point X (`>> 6` = pixel X; wraps at `0x0440`..`0x37C0`, i.e. pixel X `17 <-> 223`) |
| `wram:003759` (`$7E:3759`) | `player_y_subpx` | `u16` | `physics` | Player 16-bit fixed-point Y (`>> 6` = pixel Y) |
| `wram:00375b` (`$7E:375B`) | `player_vx` | `i16` | `physics` | Horizontal subpixel velocity (clamped to `±117` ground, `±121` air) |
| `wram:00375d` (`$7E:375D`) | `player_vy` | `i16` | `physics` | Vertical subpixel velocity (positive = downward, capped at `+292`) |
| `wram:00375f` (`$7E:375F`) | `gravity` | `u8` | `physics_const` | Vertical gravity increment per frame (`18`) |
| `wram:003760` (`$7E:3760`) | `accel_x` | `u8` | `physics_const` | Horizontal acceleration per frame (`13`) |
| `wram:003761` (`$7E:3761`) | `friction_x` | `u8` | `physics_const` | Horizontal friction deceleration per frame (`18`) |
| `wram:003762` (`$7E:3762`) | `jump_impulse` | `u8` | `physics_const` | Initial upward jump impulse (`36`) |
| `wram:003763` (`$7E:3763`) | `jump_frames` | `u8` | `player_state` | Upward jump hold frame counter (`0..6`; only resets to `0` after reaching `6`) |
| `wram:003764` (`$7E:3764`) | `is_jumping` | `u8` | `player_state` | `1` while upward jump boost is active, `0` otherwise |
| `wram:00376b` (`$7E:376B`) | `room_flags` | `u8` | `room_state` | Bitmask: `0x01`=unarmored, `0x02`=invulnerable blinking, `0x04`=life lost, `0x08`=all coins collected, `0x10`=left exit, `0x20`=right exit |
| `wram:00376c` (`$7E:376C`) | `invuln_timer` | `u8` | `player_state` | Post-hit invulnerability countdown timer (`48` frames, set at `$00:BF22`) |
| `wram:00376d` (`$7E:376D`) | `on_ground` | `u8` | `player_state` | `0xFF` (`255`) when standing on floor/platform, `0x00` in air |
| `wram:00376f` (`$7E:376F`) | `jump_btn_latch` | `u16` | `input_state` | Set to `0x00FF` on landing; cleared to `0` when Jump button is released |
| `wram:0037a9` (`$7E:37A9`) | `lives` | `u8` | `hud_stat` | Remaining player lives (starts at `3`, decremented at `$00:C1D0`) |
| `wram:0037aa` (`$7E:37AA`) | `enemy_0_x`..`enemy_2_type` | `struct[3]` | `entity_table` | 3×16-byte enemy descriptors (`+0`: `u8 x`, `+1`: `u8 y`, `+2`: `i8 vx`, `+3`: `i8 vy`, `+4`: `u8 min_x`, `+5`: `u8 max_x`, `+6`: `u16 subpx_x`, `+8`: `u16 subpx_y`, `+10`: `u16 anim`, `+12`: `u16 tile_base`, `+14`: `u16 type`) |
| `wram:0037da` (`$7E:37DA`) | `enemy_oam_ptrs` | `u32[3]` | `entity_table` | 3×4-byte 24-bit pointers into OAM shadow buffer (`$7E:415F`) for enemies `0..2` |
| `wram:0037e6` (`$7E:37E6`) | `coin_table` | `struct[10]` | `entity_table` | 10×12-byte coin descriptors (`+0`: `u16 active`, `+2`: `u16 x`, `+4`: `u16 y`, `+6`: `u16 anim`, `+8`: `u32 oam_ptr`) |
| `wram:00385e` (`$7E:385E`) | `coins_remaining` | `u8` | `room_state` | Coins left in current room (when `0`, sets `$376B |= 0x08` to spawn exit arrows) |
| `wram:003861` (`$7E:3861`) | `exit_choice` | `u8` | `progression` | `0` = exited via left arrow (`34 < x < 45`), `1` = exited via right arrow (`195 < x < 206`) |
| `wram:003862` (`$7E:3862`) | `pyramid_row` | `u8` | `progression` | Current pyramid level row (`1..10`) |
| `wram:00386c` (`$7E:386C`) | `rooms_visited_count` | `u8` | `progression` | Count of rooms completed in the current run (`0` in Level 1-1 .. `5` in Level 6-3) |
| `wram:00386d` (`$7E:386D`) | `player_x` | `u8` | `player_pos` | Player pixel X (`$3757 >> 6`) |
| `wram:00386e` (`$7E:386E`) | `player_y` | `u8` | `player_pos` | Player pixel Y (`$3759 >> 6`) |
| `wram:003886` (`$7E:3886`) | `score` | `u16` | `hud_stat` | Player score (incremented on coin pickup at `$00:C9C9`, `+15` on item pickup, and time bonus on room exit) |
| `wram:003888` (`$7E:3888`) | `total_coins` | `u16` | `hud_stat` | Total Euro coins collected across the run (incremented at `$00:C9AD`) |
| `wram:00388a` (`$7E:388A`) | `time_remaining` | `u8` | `hud_stat` | Room countdown timer in seconds (decremented at `$00:B89E`; wraps `0 -> 255` to spawn Fantasma) |
| `wram:00388b` (`$7E:388B`) | `item_x` | `u8` | `entity_pos` | Spawned armor recovery pickup item pixel X (`$00:C050`) |
| `wram:00388c` (`$7E:388C`) | `item_y` | `u8` | `entity_pos` | Spawned armor recovery pickup item pixel Y (`$00:C056`) |
| `wram:0038aa` (`$7E:38AA`) | `joypad_raw` | `u16` | `input_state` | Raw 16-bit SNES joypad state copied from `$7F:01C3` (`$00:83B5`) |
| `wram:0038ae` (`$7E:38AE`) | `joypad_mapped` | `u16` | `input_state` | Mapped input mask: `0x01`=Up, `0x02`=Down, `0x04`=Left, `0x08`=Right, `0x80`=Jump (`A`/`B`/`X`/`Y`) |

## Key Mechanics & Reverse-Engineered Formulas

1. **Tilemap Collision (`$00:A8CF` & `$01:8D85`):**
   - Each room unpacks a 32×28 collision map at `$7E:2401` (`tile_x = px >> 3`, `tile_y = py >> 3`). Any byte `>= 0x40` (`64`) is solid.
   - Ground collision checks `tile_x1 = (px + 4) >> 3` and `tile_x2 = (px + 11) >> 3` at `tile_y = (py + 16) >> 3`. Thus UWOL remains supported on a platform `[X_min, X_max]` for `X_min - 11 <= px <= X_max - 4`.
   - Bottomless floor pits (`py >= 160`, e.g. `x = 128..191` in Level 5-3) trigger instant life loss (`$376B |= 0x04`).

2. **Variable Jump Counter Quirk (`$7E:3763` `jump_frames`):**
   - Holding Jump (`B`) applies an initial impulse of `-36` (`$3762`) followed by up to 6 frames of `-36` boost while `jump_frames` increments `0 -> 6`.
   - `$3763` only resets to `0` when a jump reaches `jump_frames == 6`. Releasing `B` early leaves `jump_frames` at `1..5`, which truncates the next jump's upward boost unless `B` is held until `jump_frames == 6`.
   - A full jump (`B*9` accounting for lag frames) rises `34` pixels (`py - 34`), sufficient to clear `32`-pixel (`4`-tile) vertical steps.

3. **Enemy Descriptors, Hitbox, and Timeout Ghost (`$7E:37AA`, `$00:BEC0`, `$00:B960`):**
   - Enemy hitbox is `|player_x - enemy_x| <= 14` and `|player_y - enemy_y| <= 14`. Because platform spacing is a multiple of `16` pixels, standing on a platform `16` pixels below an enemy (`|py - ey| == 16 > 14`) allows the enemy to pass harmlessly overhead as long as the player does not jump.
   - Enemy types: `0` = Wolf (`tile_base = 6`), `1` = Franky (`tile_base = 8`), `2` = Vampiro (`tile_base = 10`), `3` = Fantasma homing ghost (`tile_base = 12`), `255` = inactive.
   - When `time_remaining` (`$7E:388A`) wraps `0 -> 255`, `$00:B960` spawns `Fantasma` (`type = 3`) in Enemy Slot 2 (`$7E:37CA`) at `(127, 87)`.

## 5-Level Playthrough Summary

| Level | Pyramid Pos | Coins Collected | Exit Taken | Score After Exit | Lives |
|---|---|---|---|---|---|
| **Level 1-1** | Row 1, Col 1 | `10 / 10` (`total = 10`) | Left Arrow (`x = 40, y = 144`) | `190` | `3` |
| **Level 2-1** | Row 2, Col 1 | `10 / 10` (`total = 20`) | Left Arrow (`x = 40, y = 144`) | `325` | `3` |
| **Level 3-1** | Row 3, Col 1 | `10 / 10` (`total = 30`) | Right Arrow (`x = 200, y = 144`) | `460` | `3` |
| **Level 4-2** | Row 4, Col 2 | `7 / 7` (`total = 37`) | Right Arrow (`x = 200, y = 144`) | `562` | `3` |
| **Level 5-3** | Row 5, Col 3 | `10 / 10` (`total = 47`) | Left Arrow (`x = 40, y = 144`) | `677` | `3` |
