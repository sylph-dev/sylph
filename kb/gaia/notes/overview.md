# Illusion of Gaia (USA) — Complete 100.0% ROM & Engine Architecture (`gaia.sfc`)

- **ROM**: `ILLUSION OF GAIA USA ` (`gaia.sfc`, **2,097,152 bytes** = 2 MiB, Fast HiROM `map_mode = 0x31`, `rom_type = 0x02`, 8 KiB SRAM at `$30:6200`, Checksum `0xBEA9`, Complement `0x4156`)
- **ROM Map Coverage**: **100.000% mapped** (`2,045,437 / 2,045,437` active bytes + `51,715` padding bytes across **959 strictly non-overlapping inclusive regions**, `0` unmapped bytes in `world/rom_map.toml`)
- **KB Artifacts**:
  - `world/rom_map.toml`, `world/cdl.bin`, `world/asset_catalog.json`
  - `code/routines.toml` (**89 confirmed 65C816 routines**)
  - `state/memory.toml` (**83 confirmed WRAM symbols**) & `state/enums.toml`
  - `notes/cop_opcodes.json` (**209 verified COP VM opcodes**)
  - `notes/map_directory.json` (**231 maps** + **542 verified Quintet LZ streams** + 13 master tables)
  - `notes/audio_catalog.json` (**SPC700 driver + 60 BRR samples + 30 audio blocks**)
  - `text/gaia_text_spec.json` (**3 text engines + 4 dictionaries + 1,738 strings + 42 decoded samples**)

---

## 1. Split Half-Bank HiROM Architecture

Quintet partitions all 32 × 64 KiB HiROM banks (`$C0..$DF`) into **64 × 32 KiB half-banks**:
- **Upper Half-Banks (`:HI`, `$8000..$FFFF`, mirrored in FastROM `$80..$9F:8000..FFFF`)**:
  - `$C0:HI..$C3:HI`: Core 65C816 engine (Reset/NMI/IRQ, 209-opcode COP VM, Master Data Bank `$81`, Quintet LZSS `$82:8270`, Map Loader `$82:83BB`, SPC700 IPL/BRR Loader `$82:908E/$909B/$919B` + Driver `$C2:9210..9DE1`, Player/Inventory/Pause, OAM/Y-Sort, Entity/Coroutine Schedulers, SRAM Save/Load, 8×16 Dialogue & 8×8 Menu Text Engines).
  - `$C4:HI..$CB:HI`: Act 1–6 scene COP scripts + inline dialogue (`$C4..$C9`, Staff Credits `$C9:EC20..F6A5`), Early/Mid/Late Enemy & Boss AI (`$CA..$CB`), Prologue/Ending/Debugman (`$CB:F010`) & Diary File Select (`$CB:F3F4`).
  - `$CC:HI`: Map Entity Spawn Lists (`$8C:8000..E5E4`), BG Effect Lists (`$8C:E5E5..EB5A`), Final Boss/Ending COP scripts (`$8C:EB5B..F61E`, the only 65C816 code outside `$C0..$CB:HI`).
  - `$CD:HI`: Master Map Resource Script Table (`$8D:8000..AFFF`, 231 maps) + uncompressed tilesets.
  - `$CE:HI..$DF:HI`: Metasprite/animation banks, palette animation scripts (`$96:8000..D82B`), core form palettes (`$99:8000`), uncompressed player/entity sprites (`$DA..$DC:HI`), compressed BG tilesets/tilemaps/maps, and SPC music tracks.
- **Lower Half-Banks (`:LO`, `$0000..$7FFF`, accessed via `$C0..$DF:0000..7FFF` via `$82:8D8F` virtual-bank translation)**:
  - `$C0:LO`: Common HUD/UI/sprite 4bpp tiles (`$C0:0000..1DFF`), menu tilemap (`$C0:1E00..237F`), and compressed graphics.
  - `$C5:LO..$C9:LO` (`$C5:0000..$C9:774F`): Contiguous 60-sample S-DSP BRR sample pack wrapping across `$7FFF -> next bank $0000` (followed immediately at `$C9:7750..7FFE` by Map `$3F` compressed layout).
  - `$C1..$C4:LO`, `$CA..$DF:LO`: Quintet LZ compressed BG tilesets, 16×16 metatile sets, map layouts, per-map entity sprite/anim packs, and SPC music sequences (with `$DF:3EA0..7FFF` unused build slack).

### Byte Breakdown Across 2,097,152 Bytes

| Region Kind | Bytes | % of ROM | Notes |
| :--- | ---: | ---: | :--- |
| `COMPRESSED_GFX` | 808,839 | 38.57% | Quintet LZ BG/OBJ tilesets, sprite/anim packs, both BG3 fonts |
| `COMPRESSED_LEVEL_DATA` | 243,626 | 11.62% | 314 Quintet LZ BG/Mode 7 map layouts (`cmd 0x06`) |
| `AUDIO_SPC` | 231,671 | 11.05% | SPC700 driver (`3,026B`), 60 BRR samples (`161,616B`), 30 SPC audio blocks (`67,029B`) |
| `CPU_DATA` | 206,977 | 9.87% | Master tables (`$81`), uncompressed metasprite/anim tables, scene/COP data |
| `SCRIPT_TEXT` | 189,347 | 9.03% | 1,738 dialogue/menu/item/credit strings + 4 Bank `$C1` dictionaries |
| `GFX_TILES` | 121,731 | 5.80% | Uncompressed 4bpp HUD, Will/Freedan/Shadow & boss/entity sprite sheets |
| `COMPRESSED_TILEMAP` | 103,419 | 4.93% | 80 Quintet LZ 16×16 metatile sets (`cmd 0x05`) + direct BG tilemap (`cmd 0x17`) |
| `CODE` | 56,006 | 2.67% | Core 65C816 engine + Final Boss/Ending COP scripts (`$CC:EB5B..F61E`) |
| `PADDING` | 51,715 | 2.47% | `0xFF` half-bank tail pads, Quintet/`(Akira Ageta)` linker signatures, `$DF:LO` slack |
| `PALETTE` | 50,382 | 2.40% | 130 scene palettes (`cmd 0x04`), `$96:8100..D82B` palette cycles, `$99:8000` core pals |
| `LEVEL_DATA` | 26,459 | 1.26% | `$8C:8200..E5E4` entity spawn lists + `$8C:E7E5..EB5A` BG effect spawn lists |
| `POINTER_TABLE` | 5,492 | 0.26% | COP jump table, Master Song Table (`$81:CBA6`), scene/palette/dictionary ptr tables |
| `TILEMAP` | 1,408 | 0.07% | Uncompressed menu/status tilemap (`$C0:1E00..237F`) |
| `HEADER` | 80 | 0.00% | SNES HiROM internal header (`0x00FFB0..0x00FFFF`) |

---

## 2. Core Subsystems

1. **Quintet LZSS Decompressor (`rom:C2:8270`, 9 callers, 542 verified ROM streams)**:
   - 2-byte LE uncompressed length header (`0x0000` = raw uncompressed).
   - 256-byte ring buffer at `$7E:0200..02FF` pre-filled with `0x20`, write cursor initialized to `0xEF`.
   - MSB-first bitstream (`$72 = 0x80`): bit `1` = 8-bit literal (`$82DE`), bit `0` = 8-bit ring offset (`$82DE`) + 4-bit length (`$833B`, `copy_len = val + 2`).
2. **COP Bytecode Virtual Machine (`rom:C0:846D`, jump table `rom:C0:8485`, 209 valid opcodes)**:
   - Part 1 (`$00..$6D`, 110 opcodes): HDMA, audio, collision, warps (`$26`), tile swaps, palette cycles, joypad, metatiles, async VRAM DMA, LZSS (`$51`), gravity jumps, polar orbits.
   - Unused gap (`$6E..$7F`, 36B leftover fragment), Part 2 (`$80..$E2`, 99 opcodes): form animations, entity spawn/destroy, velocity rings, Y-sort/OAM, HUD window (`$BD`), choices (`$BE`), inline dialogue (`$BF`), coroutines, flags, inventory, camera scroll.
3. **Entity & WRAM Architecture**:
   - **84 main entity slots × 48 bytes** across 3 parallel banks (`$7E:1000..1FBF`, `$7F:1000..1FBF`, `$7F:2000..2FBF`, free stack `$0E00`) + 16 auxiliary BG task slots × 16 bytes (`$7E:0F00..0FFF`).
   - Verified live on `04_school_playable` / `05_south_cape_rooftop` / `06_dark_space`: `current_map_id` (`$0644` = 8 / 1 / 230), `player_max_hp` (`$0ACA` = 8), `player_current_hp` (`$0ACE` = 8), `player_form` (`$0AD4` = 0 Will / 1 Freedan / 2 Shadow), `player_dark_points` (`$0AD6`), `player_def`/`player_str` (`$0ADC`/`$0ADE`), `player_entity_ptr` (`$09AA` = `$1000`), OAM shadow (`$0422`), CGRAM shadow (`$7F:0A00`), collision map (`$7F:C000`).
4. **Text Engines & Fonts**:
   - **8×16 Dialogue (`$C3:E255`)**: Fixed-width BG3 tile indices (`< $C0`, top tile `$100 + byte`, bottom `+ $10`), 25 control codes (`$C0..$D8`), 3 dictionaries (`DICT_0` `$C2` 22 entries, `DICT_1` `$D6` 256 entries at `$81:EBA8`, `DICT_2` `$D7` 200 entries at `$81:F54D`).
   - **8×8 Menu/HUD (`$C3:EA62`)**: ASCII-like BG3 tiles (`$000..$0FF`) + 15-word `MENU_DICT` (`$10` at `$81:EB0F`).
   - **Credits (`$C9:EC20`)**: 30 staff screens (`$C9:ECBF..F32F`) using transparent ending font (`0x1522BF..0x152B2B`); main BG3 font at `0x1146A8..0x1156FD`.
5. **SPC700 Audio & BRR System**:
   - Driver `0x029210..0x029DE1` (`3,026B` IPL -> ARAM `$0400..$0FC9`) with custom fast uploader at ARAM `$0F89` (`$0F9F: MOV $F4, Y` before `$0FA1: MOV A, $F5` — requires sub-opcode outPort visibility timing in emulators!).
   - Master Song Pointer Table `$81:CBA6..$81:CBFF` (`30 × 3B` entries for IDs `0x01..0x1E`), 30 total audio blocks (1 resident SFX pack `0x171CAC..0x1723C1` + 29 songs), and 60 contiguous BRR samples (`0x050000..0x09774F`, 100% utilized).
