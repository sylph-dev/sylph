# Super Boss Gaiden (`superbossgaiden.sfc`) — Sylph Discovery Overview

- **Slug:** `superbossgaiden`
- **Title:** `SUPER BOSS GAIDEN` (2018 SNES Homebrew Action-Platformer / Beat-'Em-Up by **Dieter von Laser (D4S)** & **ChronoMoogle**)
- **Mapper:** **FastROM LoROM** (`512 KB`, 16 × 32 KB banks at `$80:8000..$8F:FFFF`, 3.58 MHz CPU clock via `$420D = 0x01`)
- **SHA-256:** `4cdb38a4309690fb60369fc865aade000e7e791b8f979612ae7fedc0c9127486`
- **CRC32:** `188f152b`
- **Confirmed WRAM Symbols:** 30 (`state/memory.toml`)
- **Confirmed 65816 Routines:** 19 (`code/routines.toml`)
- **Annotated Save State Tree Checkpoints:** 19 (`states/state_tree.toml`)

## Architectural Highlights
1. **`0xFACE` Direct-Page OOP Runtime (`$80:8DDF` & `$7E:F00A`):** 60+ classes in `$80:F49F` with `0xFACE` magic headers, dynamic WRAM Direct-Page (`TCD`) heap structs, and generation-checked object handles (`$80:8B40`) preventing use-after-free bugs.
2. **`0xBADE` Coroutine Script Engine (`Class 0x0C`, Bank `$82`):** Cooperative stage/cutscene coroutines including a hidden **2–3 Player Multitap Drop-In Co-Op** spawner (`Class 0x3E` at `$82:8A09..$82:8AE6`).
3. **Heart Rate & Berserk Rage System (`DP+$97` `$7E:07B1` & `DP+$9D` `$7E:07B7`):** Smashing office props and Sony/Nintendo mascots raises Heart Rate (`0..511`); `0` causes a fatal Heart Attack (`State 0x0A`), while `511` (`0x01FF`) ignites **Berserk Mode** (`2.8 px/frame` speed, `2×` damage, steam particles) until Heart Rate decays below `306` (`0x0132`).
4. **Chunked `256×256` Collision Engine (`$80:872A`):** 7 `'LV'`-headered `2048×2048` px maps at `$8F:E730` indexed by 4,096 horizontal 16-tile strip pointers (`$7E:200A`) into deduplicated Bank `$7F` collision strips (`Tile Types 0..8`, including `Type 7/8` *Ninja Gaiden* wall-jump walls and mutable `Class 0x29` Blast Doors).
