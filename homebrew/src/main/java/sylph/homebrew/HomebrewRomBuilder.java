package sylph.homebrew;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Builds the deterministic 32 KB LoROM SNES test game ("SYLPH HOMEBREW QUEST")
 * and its ground-truth knowledge base answer key (`homebrew/answer-key.toml`).
 */
public final class HomebrewRomBuilder {

  public static final int ROM_SIZE = 0x8000; // 32 KB LoROM (Bank $00: $8000-$FFFF)

  // Ground-truth WRAM addresses
  public static final int ADDR_HERO_X = 0x0010;        // u16
  public static final int ADDR_HERO_Y = 0x0012;        // u16
  public static final int ADDR_HERO_HP = 0x0014;       // u16
  public static final int ADDR_GAME_MODE = 0x0016;     // u8 (0=title, 1=field, 2=dialogue)
  public static final int ADDR_NPC_X = 0x0018;         // u16
  public static final int ADDR_NPC_Y = 0x001A;         // u16
  public static final int ADDR_FRAME_COUNTER = 0x001C; // u16
  public static final int ADDR_DIALOGUE_DIRTY = 0x001E;// u8
  public static final int ADDR_JOY_CURRENT = 0x0020;   // u16
  public static final int ADDR_OAM_SHADOW = 0x0200;    // 544 bytes

  // Ground-truth ROM addresses (Bank $00 CPU addresses)
  public static final int PC_RESET_INIT = 0x8000;
  public static final int PC_MAIN_LOOP = 0x8200;
  public static final int PC_UPDATE_HERO = 0x8280;
  public static final int PC_OPEN_DIALOGUE = 0x8340;
  public static final int PC_UPDATE_OAM_SHADOW = 0x8380;
  public static final int PC_VBLANK_UPLOAD = 0x8400;
  public static final int PC_NMI_HANDLER = 0x8500;
  public static final int PC_IRQ_HANDLER = 0x8580;
  public static final int PC_DIALOGUE_TEXT = 0x8600;
  public static final int PC_PALETTE_DATA = 0x8700;
  public static final int PC_TILE_GRAPHICS = 0x9000;

  private HomebrewRomBuilder() {}

  public static byte[] buildRomBytes() {
    byte[] rom = new byte[ROM_SIZE];
    Asm65816 asm = new Asm65816(rom);

    // =========================================================================
    // 1. RESET / INIT ($8000)
    // =========================================================================
    asm.org(PC_RESET_INIT).label("reset_init")
        .sei()
        .clc()
        .xce()                 // Enter native 65816 mode
        .rep(0x30)             // 16-bit A, 16-bit X/Y
        .ldxImm16(0x1FFF)
        .txs()                 // Stack pointer = $1FFF
        .sep(0x20)             // 8-bit A, 16-bit X/Y
        .ldaImm8(0x80)
        .staAbs(0x2100)        // Force blank (INIDISP = $80)
        .stzAbs(0x4200)        // Disable NMI/IRQ during init

        // Clear WRAM $0000..$04FF using 16-bit stores
        .rep(0x20)
        .ldxImm16(0x0000)
        .label("clear_wram_loop")
        .stzAbsX(0x0000)
        .inx().inx()
        .cpxImm16(0x0500)
        .bne("clear_wram_loop")
        .sep(0x20)

        // Initialize OAM shadow $0200..$03FF so all 128 sprites default to Y=$F0 (offscreen)
        .ldxImm16(0x0000)
        .ldaImm8(0xF0)
        .label("init_oam_loop")
        .staAbsX(0x0201)
        .inx().inx().inx().inx()
        .cpxImm16(0x0200)
        .bne("init_oam_loop")

        // Clear BG1 tilemap at VRAM word $1000..$13FF via fixed-address DMA from zero word at $0000
        .ldaImm8(0x80).staAbs(0x2115) // VMAIN: increment word address after $2119 write
        .stzAbs(0x2116)
        .ldaImm8(0x10).staAbs(0x2117) // VMADD = $1000
        .ldaImm8(0x09).staAbs(0x4300) // DMAP0: mode 1 (2 regs $2118/$2119), fixed source ($08)
        .ldaImm8(0x18).staAbs(0x4301) // BBAD0: $2118
        .stzAbs(0x4302).stzAbs(0x4303).stzAbs(0x4304) // Source: $00:0000 (which is 0)
        .stzAbs(0x4305)
        .ldaImm8(0x08).staAbs(0x4306) // DAS0 = $0800 (2048 bytes)
        .ldaImm8(0x01).staAbs(0x420B) // Trigger DMA 0

        // Upload 64 4bpp 8x8 tiles (2048 bytes) from ROM $9000 to VRAM word $0000 (BG1 tiles) via DMA
        .stzAbs(0x2116).stzAbs(0x2117) // VMADD = $0000
        .ldaImm8(0x01).staAbs(0x4300)  // DMAP0: mode 1 (2 regs $2118/$2119), incrementing source
        .ldaImm8(0x18).staAbs(0x4301)  // BBAD0: $2118
        .stzAbs(0x4302)
        .ldaImm8(0x90).staAbs(0x4303)  // Source: $00:9000 (PC_TILE_GRAPHICS)
        .stzAbs(0x4304)
        .stzAbs(0x4305)
        .ldaImm8(0x08).staAbs(0x4306)  // DAS0 = $0800 (2048 bytes)
        .ldaImm8(0x01).staAbs(0x420B)  // Trigger DMA 0

        // Upload same 64 4bpp tiles to VRAM word $4000 (OBJ sprite tiles) via DMA
        .stzAbs(0x2116)
        .ldaImm8(0x40).staAbs(0x2117)  // VMADD = $4000
        .stzAbs(0x4302)
        .ldaImm8(0x90).staAbs(0x4303)  // Source: $00:9000
        .stzAbs(0x4305)
        .ldaImm8(0x08).staAbs(0x4306)  // DAS0 = $0800 (2048 bytes)
        .ldaImm8(0x01).staAbs(0x420B)  // Trigger DMA 0

        // Upload CGRAM palettes ($2121/$2122)
        // BG Palette 0 (CGRAM 0..3)
        .stzAbs(0x2121)
        .ldxImm16(0x0000)
        .label("upload_bg_pal")
        .ldaAbsX(PC_PALETTE_DATA)
        .staAbs(0x2122)
        .inx()
        .cpxImm16(0x0010)      // 8 colors (16 bytes)
        .bne("upload_bg_pal")

        // OBJ Palette 0 & 1 (CGRAM 128..147 -> byte offset $10..$2F in PC_PALETTE_DATA)
        .ldaImm8(0x80)
        .staAbs(0x2121)        // CGRAM color index 128 (Sprite Palette 0)
        .ldxImm16(0x0010)
        .label("upload_obj_pal0")
        .ldaAbsX(PC_PALETTE_DATA)
        .staAbs(0x2122)
        .inx()
        .cpxImm16(0x0018)
        .bne("upload_obj_pal0")

        .ldaImm8(0x90)
        .staAbs(0x2121)        // CGRAM color index 144 (Sprite Palette 1)
        .ldxImm16(0x0018)
        .label("upload_obj_pal1")
        .ldaAbsX(PC_PALETTE_DATA)
        .staAbs(0x2122)
        .inx()
        .cpxImm16(0x0020)
        .bne("upload_obj_pal1")

        // Configure PPU registers
        .ldaImm8(0x01).staAbs(0x2105) // BGMODE = Mode 1 (8x8 tiles)
        .ldaImm8(0x10).staAbs(0x2107) // BG1SC = VRAM $1000, 32x32
        .stzAbs(0x210B)               // BG12NBA = VRAM $0000
        .ldaImm8(0x02).staAbs(0x2101) // OBSEL = VRAM $4000 (8x8 / 16x16 sprites)
        .ldaImm8(0x11).staAbs(0x212C) // TM = BG1 + OBJ enabled on main screen
        .stzAbs(0x212D)               // TS = subscreen disabled

        // Initialize game state variables in WRAM
        .rep(0x20)                    // 16-bit A
        .ldaImm16(64).staDp(ADDR_HERO_X)
        .ldaImm16(96).staDp(ADDR_HERO_Y)
        .ldaImm16(100).staDp(ADDR_HERO_HP)
        .ldaImm16(96).staDp(ADDR_NPC_X)
        .ldaImm16(96).staDp(ADDR_NPC_Y)
        .stzDp(ADDR_FRAME_COUNTER)
        .stzDp(ADDR_JOY_CURRENT)
        .sep(0x20)                    // 8-bit A
        .stzDp(ADDR_GAME_MODE)        // game_mode = 0 (title)
        .stzDp(ADDR_DIALOGUE_DIRTY)   // dialogue_dirty = 0

        // Sync initial OAM shadow and upload to OAM
        .jsr("update_oam_shadow")
        .jsr("vblank_upload")

        // Enable screen (brightness 15) and NMI + Auto-Joypad
        .ldaImm8(0x0F).staAbs(0x2100)
        .ldaImm8(0x81).staAbs(0x4200)
        .jmp("main_loop");

    // =========================================================================
    // 2. MAIN FRAME LOOP ($8100)
    // =========================================================================
    asm.org(PC_MAIN_LOOP).label("main_loop")
        .wai()                        // Wait for NMI (wakes during early VBlank, vPos == 225)
        .rep(0x20)                    // 16-bit A
        .incDp(ADDR_FRAME_COUNTER)
        .ldaAbs(0x4218)               // Read 16-bit auto-joypad port 1
        .staDp(ADDR_JOY_CURRENT)
        .sep(0x20)                    // 8-bit A

        // Dispatch on game_mode ($0016): 0=title, 1=field, 2=dialogue
        .ldaDp(ADDR_GAME_MODE)
        .beq("mode_title")
        .cmpImm8(0x01)
        .beq("mode_field")
        .bra("mode_dialogue")

        // --- Mode 0: Title Screen ---
        .label("mode_title")
        .rep(0x20)
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x1000)             // Start button ($1000)
        .sep(0x20)
        .beq("frame_finish")
        .ldaImm8(0x01)
        .staDp(ADDR_GAME_MODE)        // Transition to game_mode = 1 (field)
        .bra("frame_finish")

        // --- Mode 1: Field Gameplay ---
        .label("mode_field")
        .jsr("update_hero_movement")
        .bra("frame_finish")

        // --- Mode 2: Dialogue Box Open ---
        .label("mode_dialogue")
        .rep(0x20)
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x8000)             // B button ($8000) closes dialogue
        .sep(0x20)
        .beq("frame_finish")
        .ldaImm8(0x01)
        .staDp(ADDR_GAME_MODE)        // Return to game_mode = 1 (field)
        .ldaImm8(0x02)
        .staDp(ADDR_DIALOGUE_DIRTY)   // Request NMI/VBlank to clear dialogue tiles

        .label("frame_finish")
        .jsr("update_oam_shadow")
        .jsr("vblank_upload")
        .jmp("main_loop");

    // =========================================================================
    // 3. HERO MOVEMENT & NPC INTERACTION ($8150)
    // =========================================================================
    // Direct page scratch $0026 = movement step (1 normal, 2 when holding B)
    asm.org(PC_UPDATE_HERO).label("update_hero_movement")
        .rep(0x20)                    // 16-bit A
        .ldaImm16(0x0001)
        .staDp(0x26)                  // step = 1
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x8000)             // Holding B ($8000)?
        .beq("check_right")
        .incDp(0x26)                  // step = 2 (dash)

        .label("check_right")
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x0100)             // Right ($0100)
        .beq("check_left")
        .ldaDp(ADDR_HERO_X)
        .clc()
        .adcDp(0x26)
        .staDp(ADDR_HERO_X)

        .label("check_left")
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x0200)             // Left ($0200)
        .beq("check_down")
        .ldaDp(ADDR_HERO_X)
        .sec()
        .sbcDp(0x26)
        .staDp(ADDR_HERO_X)

        .label("check_down")
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x0400)             // Down ($0400)
        .beq("check_up")
        .ldaDp(ADDR_HERO_Y)
        .clc()
        .adcDp(0x26)
        .staDp(ADDR_HERO_Y)

        .label("check_up")
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x0800)             // Up ($0800)
        .beq("check_talk")
        .ldaDp(ADDR_HERO_Y)
        .sec()
        .sbcDp(0x26)
        .staDp(ADDR_HERO_Y)

        .label("check_talk")
        .ldaDp(ADDR_JOY_CURRENT)
        .andImm16(0x0080)             // A button ($0080)
        .beq("hero_done")
        // Check proximity to NPC at (96, 96): hero.x in [80, 112]
        .ldaDp(ADDR_HERO_X)
        .cmpImm16(80)
        .bcc("hero_done")
        .cmpImm16(113)
        .bcs("hero_done")
        .sep(0x20)
        .jsr("open_dialogue")

        .label("hero_done")
        .sep(0x20)
        .rts();

    // =========================================================================
    // 4. OPEN DIALOGUE SUBROUTINE ($8200)
    // =========================================================================
    asm.org(PC_OPEN_DIALOGUE).label("open_dialogue")
        .sep(0x20)
        .ldaImm8(0x02)
        .staDp(ADDR_GAME_MODE)        // game_mode = 2 (dialogue)
        .ldaImm8(0x01)
        .staDp(ADDR_DIALOGUE_DIRTY)   // dialogue_dirty = 1 (draw "HELLO SYLPH")
        .rts();

    // =========================================================================
    // 5. UPDATE OAM SHADOW SUBROUTINE ($8240)
    // =========================================================================
    asm.org(PC_UPDATE_OAM_SHADOW).label("update_oam_shadow")
        .sep(0x20)
        .ldaDp(ADDR_GAME_MODE)
        .bne("oam_visible")
        // Title screen: hide sprites offscreen at Y = $F0
        .ldaImm8(0xF0)
        .staAbs(ADDR_OAM_SHADOW + 1)
        .staAbs(ADDR_OAM_SHADOW + 5)
        .rts()

        .label("oam_visible")
        // OAM #0: Hero sprite
        .ldaDp(ADDR_HERO_X)
        .staAbs(ADDR_OAM_SHADOW)      // OAM[0].X
        .ldaDp(ADDR_HERO_Y)
        .staAbs(ADDR_OAM_SHADOW + 1)  // OAM[0].Y
        .ldaImm8(0x01)
        .staAbs(ADDR_OAM_SHADOW + 2)  // OAM[0].tile = 1
        .ldaImm8(0x20)
        .staAbs(ADDR_OAM_SHADOW + 3)  // OAM[0].attr = priority 2, palette 0

        // OAM #1: NPC sprite
        .ldaDp(ADDR_NPC_X)
        .staAbs(ADDR_OAM_SHADOW + 4)  // OAM[1].X
        .ldaDp(ADDR_NPC_Y)
        .staAbs(ADDR_OAM_SHADOW + 5)  // OAM[1].Y
        .ldaImm8(0x02)
        .staAbs(ADDR_OAM_SHADOW + 6)  // OAM[1].tile = 2
        .ldaImm8(0x22)
        .staAbs(ADDR_OAM_SHADOW + 7)  // OAM[1].attr = priority 2, palette 1
        .rts();

    // =========================================================================
    // 6. VBLANK DMA & DIALOGUE TILEMAP UPLOAD ($8300)
    // =========================================================================
    asm.org(PC_VBLANK_UPLOAD).label("vblank_upload")
        .sep(0x20)
        // Set OAM address to $0000
        .stzAbs(0x2102)
        .stzAbs(0x2103)
        // Configure DMA channel 0: CPU $00:0200 -> PPU $2104 (OAMDATA), 544 ($0220) bytes
        .stzAbs(0x4300)               // DMAP0: 1-register write once (mode 0), CPU->B-bus
        .ldaImm8(0x04).staAbs(0x4301) // BBAD0: $2104 (OAMDATA)
        .stzAbs(0x4302)               // A1T0L: $00
        .ldaImm8(0x02).staAbs(0x4303) // A1T0H: $02 -> $0200
        .stzAbs(0x4304)               // A1B0: bank $00
        .ldaImm8(0x20).staAbs(0x4305) // DAS0L: $20
        .ldaImm8(0x02).staAbs(0x4306) // DAS0H: $02 -> 544 bytes
        .ldaImm8(0x01).staAbs(0x420B) // MDMAEN: trigger DMA channel 0

        // Check if dialogue BG1 tilemap needs updating
        .ldaDp(ADDR_DIALOGUE_DIRTY)
        .beq("vblank_done")
        .cmpImm8(0x01)
        .beq("draw_dialogue_text")

        // Clear dialogue row at VRAM word $1084 (row 4, col 4, 12 tiles)
        .ldaImm8(0x80).staAbs(0x2115)
        .ldaImm8(0x84).staAbs(0x2116)
        .ldaImm8(0x10).staAbs(0x2117)
        .ldxImm16(0x0000)
        .label("clear_dlg_loop")
        .stzAbs(0x2118)
        .stzAbs(0x2119)
        .inx()
        .cpxImm16(0x000C)
        .bne("clear_dlg_loop")
        .stzDp(ADDR_DIALOGUE_DIRTY)
        .rts()

        // Draw "HELLO SYLPH" from ROM $8600 into BG1 tilemap at VRAM word $1084
        .label("draw_dialogue_text")
        .ldaImm8(0x80).staAbs(0x2115)
        .ldaImm8(0x84).staAbs(0x2116)
        .ldaImm8(0x10).staAbs(0x2117)
        .ldxImm16(0x0000)
        .label("draw_dlg_loop")
        .ldaAbsX(PC_DIALOGUE_TEXT)
        .cmpImm8(0xFF)                // Terminator byte $FF
        .beq("draw_dlg_done")
        .staAbs(0x2118)               // Tile index = custom encoded byte ($1F=' ', $20='A'..)
        .ldaImm8(0x20)                // Priority 1, palette 0
        .staAbs(0x2119)
        .inx()
        .bra("draw_dlg_loop")

        .label("draw_dlg_done")
        .stzDp(ADDR_DIALOGUE_DIRTY)
        .label("vblank_done")
        .rts();

    // =========================================================================
    // 7. NMI & IRQ HANDLERS ($8400, $84F0)
    // =========================================================================
    asm.org(PC_NMI_HANDLER).label("nmi_handler")
        .php()
        .pha()
        .phy()
        .sep(0x20)
        .ldaAbs(0x4210)               // Acknowledge RDNMI ($4210)
        // Wait ~32 loop iterations so Snes.doAutoJoypad() at hPos==256 has latched $4218
        .ldyImm16(0x0020)
        .label("wait_autojoy")
        .dey()
        .bne("wait_autojoy")
        .ply()
        .pla()
        .plp()
        .rti();

    asm.org(PC_IRQ_HANDLER).label("irq_handler")
        .rti();

    // Resolve all branches and jumps
    asm.resolveFixups();

    // =========================================================================
    // 8. ROM DATA: CUSTOM-ENCODED DIALOGUE STRING ($8600)
    // =========================================================================
    // Encoding: ' ' = 0x1F, 'A'..'Z' = 0x20..0x39, '<END>' = 0xFF
    String dialogue = "HELLO SYLPH";
    int dlgOffset = PC_DIALOGUE_TEXT - 0x8000;
    for (int i = 0; i < dialogue.length(); i++) {
      char c = dialogue.charAt(i);
      int encoded = (c == ' ') ? 0x1F : (0x20 + (c - 'A'));
      rom[dlgOffset + i] = (byte) encoded;
    }
    rom[dlgOffset + dialogue.length()] = (byte) 0xFF;

    // =========================================================================
    // 9. ROM DATA: PALETTES ($8700) & 4BPP 8x8 TILES ($9000)
    // =========================================================================
    writePaletteData(rom, PC_PALETTE_DATA - 0x8000);
    writeTileGraphics(rom, PC_TILE_GRAPHICS - 0x8000);

    // =========================================================================
    // 10. LOROM SNES INTERNAL HEADER ($FFB0-$FFFF -> ROM offset $7FB0-$7FFF)
    // =========================================================================
    writeLoRomHeader(rom);
    return rom;
  }

  private static void writePaletteData(byte[] rom, int offset) {
    // 15-bit BGR555 colors: (B << 10) | (G << 5) | R
    int[] bgPal0 = {
      0x2842, // Color 0: Deep midnight blue backdrop
      0x7FFF, // Color 1: Crisp white (font main)
      0x7FE0, // Color 2: Cyan (font shadow/accent)
      0x03FF, // Color 3: Gold
      0x0000, 0x0000, 0x0000, 0x0000
    };
    int[] objPal0 = {
      0x0000, // Color 0: Transparent
      0x1BE4, // Color 1: Emerald green (Hero body)
      0x7FFF, // Color 2: White (Hero eyes/highlight)
      0x03FF  // Color 3: Gold trim
    };
    int[] objPal1 = {
      0x0000, // Color 0: Transparent
      0x10DF, // Color 1: Crimson red (NPC body)
      0x7FFF, // Color 2: White (NPC eyes/highlight)
      0x03FF  // Color 3: Gold trim
    };
    int pos = offset;
    for (int c : bgPal0) {
      rom[pos++] = (byte) (c & 0xFF);
      rom[pos++] = (byte) ((c >> 8) & 0xFF);
    }
    for (int c : objPal0) {
      rom[pos++] = (byte) (c & 0xFF);
      rom[pos++] = (byte) ((c >> 8) & 0xFF);
    }
    for (int c : objPal1) {
      rom[pos++] = (byte) (c & 0xFF);
      rom[pos++] = (byte) ((c >> 8) & 0xFF);
    }
  }

  private static void writeTileGraphics(byte[] rom, int baseOffset) {
    // Tile 1: Hero 8x8 character icon (plane 0 = 1s on body, plane 1 = 1s on eyes/trim)
    int[] heroRowsPlane0 = {0x3C, 0x7E, 0x5A, 0x7E, 0x3C, 0x7E, 0x66, 0x66};
    int[] heroRowsPlane1 = {0x00, 0x00, 0x24, 0x00, 0x18, 0x18, 0x00, 0x00};
    write4bppTile(rom, baseOffset + 1 * 32, heroRowsPlane0, heroRowsPlane1);

    // Tile 2: NPC 8x8 character icon
    int[] npcRowsPlane0 = {0x3C, 0x7E, 0x5A, 0x7E, 0x7E, 0x7E, 0x5A, 0x24};
    int[] npcRowsPlane1 = {0x18, 0x00, 0x24, 0x00, 0x3C, 0x00, 0x00, 0x00};
    write4bppTile(rom, baseOffset + 2 * 32, npcRowsPlane0, npcRowsPlane1);

    // Tiles 0x20..0x39: 8x8 bitmap font for 'A'..'Z'
    int[][] fontGlyphs = {
      {0x38, 0x6C, 0xC6, 0xFE, 0xC6, 0xC6, 0xC6, 0x00}, // A (0x20)
      {0xFC, 0xC6, 0xFC, 0xC6, 0xC6, 0xC6, 0xFC, 0x00}, // B
      {0x7C, 0xC6, 0xC0, 0xC0, 0xC0, 0xC6, 0x7C, 0x00}, // C
      {0xF8, 0xCC, 0xC6, 0xC6, 0xC6, 0xCC, 0xF8, 0x00}, // D
      {0xFE, 0xC0, 0xFC, 0xC0, 0xC0, 0xC0, 0xFE, 0x00}, // E (0x24)
      {0xFE, 0xC0, 0xFC, 0xC0, 0xC0, 0xC0, 0xC0, 0x00}, // F
      {0x7C, 0xC6, 0xC0, 0xCE, 0xC6, 0xC6, 0x7E, 0x00}, // G
      {0xC6, 0xC6, 0xC6, 0xFE, 0xC6, 0xC6, 0xC6, 0x00}, // H (0x27)
      {0x7E, 0x18, 0x18, 0x18, 0x18, 0x18, 0x7E, 0x00}, // I
      {0x1E, 0x06, 0x06, 0x06, 0xC6, 0xC6, 0x7C, 0x00}, // J
      {0xC6, 0xCC, 0xD8, 0xF0, 0xD8, 0xCC, 0xC6, 0x00}, // K
      {0xC0, 0xC0, 0xC0, 0xC0, 0xC0, 0xC0, 0xFE, 0x00}, // L (0x2B)
      {0xC6, 0xEE, 0xFE, 0xD6, 0xC6, 0xC6, 0xC6, 0x00}, // M
      {0xC6, 0xE6, 0xF6, 0xDE, 0xCE, 0xC6, 0xC6, 0x00}, // N
      {0x7C, 0xC6, 0xC6, 0xC6, 0xC6, 0xC6, 0x7C, 0x00}, // O (0x2E)
      {0xFC, 0xC6, 0xC6, 0xFC, 0xC0, 0xC0, 0xC0, 0x00}, // P (0x2F)
      {0x7C, 0xC6, 0xC6, 0xC6, 0xD6, 0xDE, 0x7C, 0x06}, // Q
      {0xFC, 0xC6, 0xC6, 0xFC, 0xD8, 0xCC, 0xC6, 0x00}, // R
      {0x7C, 0xC6, 0xC0, 0x7C, 0x06, 0xC6, 0x7C, 0x00}, // S (0x32)
      {0x7E, 0x18, 0x18, 0x18, 0x18, 0x18, 0x18, 0x00}, // T
      {0xC6, 0xC6, 0xC6, 0xC6, 0xC6, 0xC6, 0x7C, 0x00}, // U
      {0xC6, 0xC6, 0xC6, 0xC6, 0x6C, 0x38, 0x10, 0x00}, // V
      {0xC6, 0xC6, 0xC6, 0xD6, 0xFE, 0xEE, 0xC6, 0x00}, // W
      {0xC6, 0x6C, 0x38, 0x38, 0x6C, 0xC6, 0xC6, 0x00}, // X
      {0xC6, 0xC6, 0x6C, 0x38, 0x18, 0x18, 0x18, 0x00}, // Y (0x38)
      {0xFE, 0x0C, 0x18, 0x30, 0x60, 0xC0, 0xFE, 0x00}  // Z (0x39)
    };
    int[] zeroPlane = {0, 0, 0, 0, 0, 0, 0, 0};
    for (int i = 0; i < fontGlyphs.length; i++) {
      write4bppTile(rom, baseOffset + (0x20 + i) * 32, fontGlyphs[i], zeroPlane);
    }
  }

  private static void write4bppTile(byte[] rom, int tileOffset, int[] plane0, int[] plane1) {
    for (int row = 0; row < 8; row++) {
      rom[tileOffset + row * 2] = (byte) (plane0[row] & 0xFF);
      rom[tileOffset + row * 2 + 1] = (byte) (plane1[row] & 0xFF);
      rom[tileOffset + 16 + row * 2] = 0;
      rom[tileOffset + 16 + row * 2 + 1] = 0;
    }
  }

  private static void writeLoRomHeader(byte[] rom) {
    int hdr = 0x7FC0;
    String title = "SYLPH HOMEBREW QUEST "; // 21 ASCII chars
    byte[] titleBytes = title.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(titleBytes, 0, rom, hdr, 21);

    rom[hdr + 0x15] = 0x20; // Map mode: $20 = Standard LoROM, SlowROM
    rom[hdr + 0x16] = 0x00; // Cartridge type: ROM only
    rom[hdr + 0x17] = 0x05; // ROM size: 1 << 5 = 32 KB
    rom[hdr + 0x18] = 0x00; // SRAM size: 0 KB
    rom[hdr + 0x19] = 0x01; // Country: USA (NTSC)
    rom[hdr + 0x1A] = 0x01; // Developer ID
    rom[hdr + 0x1B] = 0x00; // Version 1.0

    // Interrupt vectors ($FFE0-$FFFF -> $7FE0-$7FFF)
    putWord(rom, 0x7FEA, PC_NMI_HANDLER); // Native NMI
    putWord(rom, 0x7FEE, PC_IRQ_HANDLER); // Native IRQ
    putWord(rom, 0x7FFA, PC_NMI_HANDLER); // Emulation NMI
    putWord(rom, 0x7FFC, PC_RESET_INIT);  // Emulation RESET
    putWord(rom, 0x7FFE, PC_IRQ_HANDLER); // Emulation IRQ/BRK

    // Calculate SNES checksum & complement
    // Temporarily set complement=$FFFF, checksum=$0000 before summing
    putWord(rom, 0x7FDC, 0xFFFF);
    putWord(rom, 0x7FDE, 0x0000);
    int sum = 0;
    for (byte b : rom) {
      sum = (sum + (b & 0xFF)) & 0xFFFF;
    }
    int complement = sum ^ 0xFFFF;
    putWord(rom, 0x7FDC, complement);
    putWord(rom, 0x7FDE, sum);
  }

  private static void putWord(byte[] rom, int offset, int word) {
    rom[offset] = (byte) (word & 0xFF);
    rom[offset + 1] = (byte) ((word >> 8) & 0xFF);
  }

  public static String buildAnswerKeyToml(String sha256Hex, String crc32Hex) {
    return """
        # Ground-Truth Answer Key for SYLPH HOMEBREW QUEST
        schema_version = 1
        slug = "homebrew-quest"
        title = "SYLPH HOMEBREW QUEST"
        sha256 = "%s"
        crc32 = "%s"

        [[symbols]]
        address = "wram:000010"
        name = "hero.x"
        type = "u16"
        role = "coord_x"
        description = "Hero X coordinate in pixels on field screen"

        [[symbols]]
        address = "wram:000012"
        name = "hero.y"
        type = "u16"
        role = "coord_y"
        description = "Hero Y coordinate in pixels on field screen"

        [[symbols]]
        address = "wram:000014"
        name = "hero.hp"
        type = "u16"
        role = "stat_hp"
        description = "Hero current HP"

        [[symbols]]
        address = "wram:000016"
        name = "game_mode"
        type = "u8"
        enum = "GameMode"
        role = "game_state"
        description = "Top-level game mode (0=title, 1=field, 2=dialogue)"

        [[symbols]]
        address = "wram:000018"
        name = "npc.x"
        type = "u16"
        role = "npc_coord_x"
        description = "NPC X coordinate in pixels"

        [[symbols]]
        address = "wram:00001A"
        name = "npc.y"
        type = "u16"
        role = "npc_coord_y"
        description = "NPC Y coordinate in pixels"

        [[symbols]]
        address = "wram:000200"
        name = "oam_shadow"
        type = "u8[544]"
        role = "oam_buffer"
        description = "WRAM OAM shadow buffer DMA'd to $2104 during VBlank"

        [enums.GameMode]
        type = "u8"
        values = { 0 = "title", 1 = "field", 2 = "dialogue" }

        [[routines]]
        address = "rom:008000"
        name = "reset_init"
        role = "init"

        [[routines]]
        address = "rom:008200"
        name = "main_loop"
        role = "main_loop"

        [[routines]]
        address = "rom:008280"
        name = "update_hero_movement"
        role = "player_movement"

        [[routines]]
        address = "rom:008340"
        name = "open_dialogue"
        role = "dialogue_trigger"

        [[routines]]
        address = "rom:008500"
        name = "nmi_handler"
        role = "vblank_nmi"

        [[tables]]
        id = "main_dialogue"
        string_address = "rom:008600"
        decoded_text = "HELLO SYLPH"
        end_bytes = ["FF"]

        [tables.entries]
        "1F" = " "
        "20" = "A"
        "21" = "B"
        "22" = "C"
        "23" = "D"
        "24" = "E"
        "25" = "F"
        "26" = "G"
        "27" = "H"
        "28" = "I"
        "29" = "J"
        "2A" = "K"
        "2B" = "L"
        "2C" = "M"
        "2D" = "N"
        "2E" = "O"
        "2F" = "P"
        "30" = "Q"
        "31" = "R"
        "32" = "S"
        "33" = "T"
        "34" = "U"
        "35" = "V"
        "36" = "W"
        "37" = "X"
        "38" = "Y"
        "39" = "Z"
        """.formatted(sha256Hex, crc32Hex);
  }

  public static void buildToDirectory(Path homebrewDir) throws IOException {
    Files.createDirectories(homebrewDir);
    byte[] romBytes = buildRomBytes();
    Path romPath = homebrewDir.resolve("homebrew-quest.sfc");
    Files.write(romPath, romBytes);

    sylph.core.CartHeader header = sylph.core.CartHeader.parse(romBytes);
    Path answerKeyPath = homebrewDir.resolve("answer-key.toml");
    Files.writeString(
        answerKeyPath,
        buildAnswerKeyToml(header.sha256, header.crc32),
        StandardCharsets.UTF_8);
  }
}
