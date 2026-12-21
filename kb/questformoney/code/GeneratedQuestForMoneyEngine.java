package com.sylph.generated;

/**
 * Auto-Generated SNES 65C816 -> Modern Java Game Engine produced by Sylph Workbench.
 * Contains all confirmed global WRAM symbols and decompiled/annotated 65C816 routines.
 */
public class GeneratedQuestForMoneyEngine {

  // ==========================================================================
  // 1. GLOBAL WRAM MEMORY SYMBOLS (state/memory.toml)
  // ==========================================================================
  /** $7E:3757 (u16, Player Physics) — Player 16-bit 10.6 fixed-point horizontal coordinate ($7E:3757). Dividing by 64 (player_x_subpx >> 6) yields pixel coordinate player_x. Clamped/wrapped across horizontal screen tunnels at 0x0440 <-> 0x37BE ($01:8A05). */
  public int player_x_subpx = 2178;

  /** $7E:3759 (u16, Player Physics) — Player 16-bit 10.6 fixed-point vertical coordinate ($7E:3759). Dividing by 64 (player_y_subpx >> 6) yields pixel coordinate player_y. Snaps to (tile_y << 9) when landing on a solid platform tile ($01:8378). */
  public int player_y_subpx = 7888;

  /** $7E:375B (i16, Player Physics) — Player signed 16-bit horizontal velocity in subpixels/frame ($7E:375B). Accelerates by ±accel_x (13) while Left/Right held (clamped to ±128 = ±2.0 px/frame) and decelerates toward 0 by friction_x (18) when released ($01:86F1). */
  public int player_vx = 0;

  /** $7E:375D (i16, Player Physics) — Player signed 16-bit vertical velocity in subpixels/frame ($7E:375D). Increases by gravity (+18) each frame up to terminal falling velocity (+256 = +4.0 px/frame). Negative values move upward during jumps or enemy knockback ($01:8356). */
  public int player_vy = -202;

  /** $7E:375F (u8, Player Physics) — Vertical gravity constant added to player_vy every frame (18 = +0.28125 px/frame², read at $01:8326). */
  public int gravity = 18;

  /** $7E:3760 (u8, Player Physics) — Horizontal acceleration increment per frame when holding Left or Right on D-Pad (13 = 0.203125 px/frame², read at $01:8780). */
  public int accel_x = 13;

  /** $7E:3761 (u8, Player Physics) — Horizontal ground/air friction deceleration per frame when neither Left nor Right is pressed (18 = 0.28125 px/frame², read at $01:86E3). */
  public int friction_x = 18;

  /** $7E:3762 (u8, Player Physics) — Base upward jump velocity impulse parameter (36, combined with +27 boost = 63 subpx/frame upward boost on first jump frame, read at $01:85DB). */
  public int jump_impulse = 36;

  /** $7E:386D (u8, Player State) — Player integer X pixel coordinate on screen ($7E:386D), computed each frame as (player_x_subpx >> 6) at $00:BC6C and used for coin, item, enemy, and OAM sprite placement. */
  public int player_x = 34;

  /** $7E:386E (u8, Player State) — Player integer Y pixel coordinate on screen ($7E:386E), computed each frame as (player_y_subpx >> 6) at $00:BC7D and used for hitbox tests and OAM sprite placement. */
  public int player_y = 123;

  /** $7E:3767 (u8, Player State) — Active upward jump boost frame counter ($7E:3767, range 0..6). Reset to 0 on jump initiation; while is_jumping == 1 and jump_frames < 6, subtracts (63 - (jump_frames >> 1)) from player_vy each frame ($01:85D0). */
  public int jump_frames = 4;

  /** $7E:3769 (u8, Player State) — Active jump boost phase flag ($7E:3769): set to 1 when Jump is pressed on solid ground, remains 1 for up to 6 frames while Jump button stays held, cleared to 0 on release or when jump_frames reaches 6 ($01:859E). */
  public int is_jumping = 1;

  /** $7E:3894 (u8, Player State) — Player grounded state flag ($7E:3894): 0xFF (255) when standing on a solid floor/platform tile, 0x00 when airborne or falling ($01:8510). */
  public int on_ground = 0;

  /** $7E:3896 (u8, Input & Controls) — Jump button edge-detection latch ($7E:3896): set to 0xFF while Jump button is held so holding Jump after landing cannot auto-pogo; cleared to 0 only when Jump button is released ($01:8539). */
  public int jump_btn_latch = 0;

  /** $7E:376B (u8, Room & Progression) — Room & player state bitmask ($7E:376B): 0x01=UNARMORED (shirt lost after hit), 0x02=INVULNERABLE (blinking post-hit/pickup), 0x04=LIFE_LOST (death sequence), 0x08=ALL_COINS (exit arrows unlocked), 0x10=LEFT_EXIT taken, 0x20=RIGHT_EXIT taken. */
  public int room_flags = 0;

  /** $7E:376C (u8, Player State) — Post-hit or post-shirt-pickup blinking invulnerability countdown timer ($7E:376C). Initialized to 48 frames (0.8s) on armor loss ($00:BF22) or shirt pickup ($00:C2C5) and decremented each frame at $00:BC98; clears room_flags bit 0x02 when reaching 0. */
  public int invuln_timer = 0;

  /** $7E:4153 (u16, Player State) — Remaining player lives ($7E:4153, initialized to 3 at new game start). Decremented when hit by an enemy while unarmored (room_flags & 0x01) or when falling into a bottomless pit. */
  public int lives = 0;

  /** $7E:3867 (u8, Coin & Item Entities) — Number of uncollected Euro coins remaining in the current room ($7E:3867). Decremented on each coin pickup ($00:C999); when it reaches 0, room_flags |= 0x08 (FLAG_ALL_COINS) unlocks the Left and Right Exit Arrows. */
  public int coins_remaining = 0;

  /** $7E:4157 (u16, Coin & Item Entities) — Cumulative Euro coins collected across the entire pyramid run ($7E:4157). Collecting >= 47 coins and exiting Level 5 triggers the Victory ending. */
  public int total_coins = 1167;

  /** $7E:4155 (u16, Coin & Item Entities) — Cumulative player score ($7E:4155): +1 per coin collected, +15 per recovery shirt picked up, and +(time_remaining * 5) time bonus upon exiting a room. */
  public int score = 0;

  /** $7E:3868 (u8, Room & Progression) — Room countdown timer ($7E:3868). Decrements once every 32 logic steps ((room_frame_counter & 0x1F) == 0) via update_room_timer ($00:B852). When wrapping 0 -> 255, spawns the Fantasma homing ghost ($00:B960). */
  public int time_remaining = 0;

  /** $7E:3884 (u8, Room & Progression) — Per-room 8-bit frame counter ($7E:3884) incremented every room loop iteration at $00:B769. Drives coin spin animation ((room_frame_counter & 3) == 0) and the 32-frame room timer prescaler ((room_frame_counter & 0x1F) == 0). */
  public int room_frame_counter = 80;

  /** $7E:3863 (u8, Room & Progression) — Selected exit door direction ($7E:3863): set to 0 when pressing Down on Left Exit Arrow (advances to pyramid_row+1, pyramid_col), or 1 on Right Exit Arrow (advances to pyramid_row+1, pyramid_col+1) at $01:8BAE. */
  public int exit_choice = 0;

  /** $7E:3862 (u8, Room & Progression) — Current pyramid tier/row depth (1 at top room 1-1 down to 5 at base rooms 5-1..5-5, $7E:3862). */
  public int pyramid_row = 1;

  /** $7E:386C (u8, Room & Progression) — Count of pyramid rooms completed in the current run ($7E:386C). */
  public int rooms_visited_count = 6;

  /** $7E:38AA (u16, Input & Controls) — Raw 16-bit SNES joypad 1 state copied from PVSnesLib pad_keys ($7F:01C3) inside poll_and_map_joypad ($00:83AD). */
  public int joypad_raw = 256;

  /** $7E:38AE (u16, Input & Controls) — Mapped gameplay input bitmask ($7E:38AE) polled at the end of each room loop iteration ($00:B7A7): 0x01=Up, 0x02=Down, 0x04=Left, 0x08=Right, 0x10..0x80=Jump (B/A/Y/X). */
  public int joypad_mapped = 8;

  /** $7E:388B (u8, Coin & Item Entities) — Armor recovery T-shirt pickup pixel X coordinate ($7E:388B), randomized via next_random_lfsr16 ($00:99B0) when UWOL loses his shirt on an armored enemy hit ($00:BF2E). */
  public int item_x = 0;

  /** $7E:388C (u8, Coin & Item Entities) — Armor recovery T-shirt pickup pixel Y coordinate ($7E:388C), randomized via next_random_lfsr16 ($00:99B0) when UWOL loses his shirt on an armored enemy hit ($00:C056). */
  public int item_y = 0;

  /** $7E:415B (u16, Collision, PRNG & PPU) — Primary 16-bit LFSR PRNG state word ($7E:415B) updated by next_random_lfsr16 ($00:99B0): prng_seed1 = (prng_seed1 + (prng_seed2 >>> 1)) & 0xFFFF. */
  public int prng_seed1 = 1;

  /** $7E:415D (u16, Collision, PRNG & PPU) — Secondary 16-bit LFSR PRNG state word ($7E:415D) updated by next_random_lfsr16 ($00:99B0): prng_seed2 = (prng_seed2 - (prng_seed1 ^ 0x000F)) & 0xFFFF. */
  public int prng_seed2 = 5;

  /** $7E:37AA (u8, Enemy AI Table) — Enemy Slot 0 pixel X coordinate ($7E:37AA), updated from (enemy_0_subx >> 6) inside update_room_enemies ($00:E25F). */
  public int enemy_0_x = 127;

  /** $7E:37AC (u8, Enemy AI Table) — Enemy Slot 0 pixel Y coordinate ($7E:37AC), updated from (enemy_0_suby >> 6) inside update_room_enemies ($00:E25F). */
  public int enemy_0_y = 1;

  /** $7E:37AE (i16, Enemy AI Table) — Enemy Slot 0 signed 16-bit subpixel X velocity ($7E:37AE). Reverses sign at patrol bounds [min_x, max_x] or when colliding with armored UWOL. */
  public int enemy_0_vx = -16336;

  /** $7E:37B0 (i16, Enemy AI Table) — Enemy Slot 0 signed 16-bit subpixel Y velocity ($7E:37B0). Reverses sign at vertical patrol bounds [min_y, max_y]. */
  public int enemy_0_vy = 0;

  /** $7E:37BC (u8, Enemy AI Table) — Enemy Slot 0 AI & sprite archetype ($7E:37BC): 0=Wolf (horizontal patrol), 1=Franky (vertical patrol), 2=Vampiro (diagonal patrol), 3=Fantasma (homing ghost), 255=Inactive. */
  public int enemy_0_type = 1;

  /** $7E:37BE (u8, Enemy AI Table) — Enemy Slot 1 pixel X coordinate ($7E:37BE), updated from (enemy_1_subx >> 6) inside update_room_enemies ($00:E25F). */
  public int enemy_1_x = 48;

  /** $7E:37C0 (u8, Enemy AI Table) — Enemy Slot 1 pixel Y coordinate ($7E:37C0), updated from (enemy_1_suby >> 6) inside update_room_enemies ($00:E25F). */
  public int enemy_1_y = 0;

  /** $7E:37C2 (i16, Enemy AI Table) — Enemy Slot 1 signed 16-bit subpixel X velocity ($7E:37C2). Reverses sign at patrol bounds or on armored player hit. */
  public int enemy_1_vx = 0;

  /** $7E:37C4 (i16, Enemy AI Table) — Enemy Slot 1 signed 16-bit subpixel Y velocity ($7E:37C4). */
  public int enemy_1_vy = 8;

  /** $7E:37D0 (u8, Enemy AI Table) — Enemy Slot 1 AI & sprite archetype ($7E:37D0): 0=Wolf, 1=Franky, 2=Vampiro, 3=Fantasma, 255=Inactive. */
  public int enemy_1_type = 0;

  /** $7E:37D2 (u8, Enemy AI Table) — Enemy Slot 2 / Fantasma pixel X coordinate ($7E:37D2). In 2-enemy rooms, spawns at X=127 when room timer expires ($00:B960); in 3-enemy rooms, transforms in-place at its current X. */
  public int enemy_2_x = 0;

  /** $7E:37D4 (u8, Enemy AI Table) — Enemy Slot 2 / Fantasma pixel Y coordinate ($7E:37D4). In 2-enemy rooms, spawns at Y=87 when room timer expires ($00:B960); in 3-enemy rooms, transforms in-place at its current Y. */
  public int enemy_2_y = 6;

  /** $7E:37D6 (i16, Enemy AI Table) — Enemy Slot 2 / Fantasma signed 16-bit subpixel X velocity ($7E:37D6). When enemy_2_type == 3 (Fantasma), accelerates by ±2 subpx/frame² (clamped to ±64) toward player_x_subpx. */
  public int enemy_2_vx = 0;

  /** $7E:37D8 (i16, Enemy AI Table) — Enemy Slot 2 / Fantasma signed 16-bit subpixel Y velocity ($7E:37D8). When enemy_2_type == 3 (Fantasma), accelerates by ±2 subpx/frame² (clamped to ±64) toward player_y_subpx. */
  public int enemy_2_vy = 255;

  /** $7E:37E4 (u8, Enemy AI Table) — Enemy Slot 2 AI & sprite archetype ($7E:37E4): set to 3 (Fantasma homing ghost) when time_remaining expires ($00:B960). */
  public int enemy_2_type = 126;

  /** $7E:2401 (u8, Collision, PRNG & PPU) — 32x28 room collision attribute map ($7E:2401..$7E:2780), indexed by get_collision_tile ($00:A8CF) at offset (tile_y << 5) + tile_x. Tile values >= 0x40 (64) represent solid walls and platforms. */
  public final byte[] collision_map = new byte[896];

  /** $7E:415F (u8, Collision, PRNG & PPU) — 544-byte WRAM shadow OAM buffer ($7E:415F..$7E:437E: 128 x 4-byte low OAM entries + 32-byte high X/size bit table) transferred to PPU OAM via DMA Channel 0 during nmi_vblank_isr ($00:8091). */
  public final byte[] oam_shadow_buffer = new byte[544];

  /** $7E:37E6 (struct[10x12], Coin & Item Entities) — 10x12-byte room coin descriptor table at $7E:37E6 (+0:active flag, +2:pixel X, +4:pixel Y, +6:spin animation frame 0..7, +8:OAM shadow pointer). Iterated each frame by check_coin_collection_loop ($00:C480). */
  public static final class CoinEntry { public int active, x, y, anim; }
  public final CoinEntry[] coin_table = new CoinEntry[10];

  // ==========================================================================
  // 2. DECOMPILED & ANNOTATED 65C816 ROUTINES (code/routines.toml)
  // ==========================================================================

  /**
   * Routine: update_player_physics_and_input (rom:018320)
   * Category: Player Physics
   * Core per-frame player physics and control state machine ($01:8320). First adds `gravity` (+18 subpx/frame²) to `player_vy` (clamped at terminal fall speed +256) and advances `player_y_subpx`. Resolves ceiling collisions (`player_vy < 0`) and floor landings (`player_vy > 0`) via `check_platform_collision`, snapping `player_y_subpx` to `(tile_y << 9)` and setting `on_ground = 0xFF`. Next evaluates the Jump button (`joypad_mapped & 0xF0`): pressing Jump on solid ground with `jump_btn_latch == 0` sets `is_jumping = 1` and `jump_frames = 0`, while the subsequent 6 frames subtract `(63 - (jump_frames >> 1))` from `player_vy`. Then applies horizontal `accel_x` (13) or `friction_x` (18) to `player_vx` (clamped to ±128), resolves horizontal wall collisions via `check_vertical_wall_collision`, wraps across screen-edge tunnels (`0x0440 <-> 0x37BE`), and delegates to `check_exit_arrow_input`.
   */
  public void updatePlayerPhysicsAndInput() {
    // 1. Apply vertical gravity ($7E:375F = 18) and clamp terminal falling velocity at +256
    if (player_vy < 256) {
      player_vy += gravity;
    } else {
      player_vy = 256;
    }
    player_y_subpx = Math.max(0, player_y_subpx + player_vy);
  
    int lPx = player_x_subpx >> 6;
    int lPy = player_y_subpx >> 6;
    int lTy = lPy >> 3;
  
    // 2. Vertical ceiling & floor platform collision ($01:839B..$01:8538)
    if (player_vy < 0) {
      if (player_y_subpx >= 0x0400 && check_platform_collision(lPx + 2, 12, lPy + 4)) {
        player_y_subpx -= player_vy;
        player_vy = 0;
      }
      on_ground = 0;
    } else if (player_vy > 0) {
      if (check_platform_collision(lPx + 2, 12, lPy + 16)) {
        player_vy = 0;
        player_y_subpx = ((lTy + 1) << 9);
        on_ground = 0xFF;
        if ((joypad_mapped & 0xF0) == 0) {
          jump_btn_latch = 0;
        }
      } else {
        on_ground = 0;
      }
    }
  
    // 3. 6-frame variable jump impulse machine ($01:8539..$01:8676)
    if ((joypad_mapped & 0xF0) != 0) {
      if (jump_btn_latch == 0 && player_vy == 0 && is_jumping == 0 && on_ground != 0) {
        is_jumping = 1;
        jump_frames = 0;
        spc_play_sound_effect(4, 2);
      } else if (is_jumping != 0) {
        player_vy -= (jump_impulse + 27) - (jump_frames >> 1);
        if (player_vy < -256) {
          player_vy = -256;
        }
        jump_frames++;
        if (jump_frames == 6) {
          is_jumping = 0;
          jump_btn_latch = 0xFF;
        }
      }
    } else {
      jump_btn_latch = 0;
      is_jumping = 0;
    }
  
    // 4. Horizontal acceleration, friction & wall collision ($01:8677..$01:8B33)
    boolean moveLeft = (joypad_mapped & 0x04) != 0;
    boolean moveRight = (joypad_mapped & 0x08) != 0;
    if (!moveLeft && !moveRight) {
      if (player_vx > 0) player_vx = Math.max(0, player_vx - friction_x);
      else if (player_vx < 0) player_vx = Math.min(0, player_vx + friction_x);
    }
    if (moveLeft) {
      player_vx = Math.max(-128, player_vx - accel_x);
    }
    if (moveRight) {
      player_vx = Math.min(128, player_vx + accel_x);
    }
  
    player_x_subpx += player_vx;
    lPx = player_x_subpx >> 6;
    if (lPx >= 8 && lPx <= 232) {
      if (player_vx < 0 && check_vertical_wall_collision(lPx + 2, lPy + 4, 12)) {
        player_x_subpx -= player_vx;
        player_vx = 0;
      } else if (player_vx > 0 && check_vertical_wall_collision(lPx + 14, lPy + 4, 12)) {
        player_x_subpx -= player_vx;
        player_vx = 0;
      }
    }
  
    // Horizontal tunnel wrap-around
    if (player_x_subpx <= 0x0440) player_x_subpx = 0x37BE;
    else if (player_x_subpx > 0x37C0) player_x_subpx = 0x0442;
  
    check_exit_arrow_input();
  }

  /**
   * Routine: update_room_entities (rom:00bc32)
   * Category: Room Loop
   * Executed once per iteration of `run_room_main_loop` ($00:BC32). If the player has not lost a life (`(room_flags & 0x04) == 0`), calls `update_player_physics_and_input` ($01:8320). Next calls `update_room_enemies` ($00:E25F), converts 10.6 subpixel positions into integer pixel coordinates `player_x = player_x_subpx >> 6` and `player_y = player_y_subpx >> 6`, decrements `invuln_timer` (clearing `room_flags` bit `0x02` when it hits 0), and runs `check_enemy_collision_and_knockback`, `check_recovery_shirt_pickup`, and `check_coin_collection_loop`.
   */
  public void updateRoomEntities() {
    if ((room_flags & 0x04) == 0) {
      update_player_physics_and_input();
    }
    update_room_enemies();
  
    // Convert 10.6 fixed-point subpixels to screen pixel coordinates
    player_x = player_x_subpx >> 6;
    player_y = player_y_subpx >> 6;
  
    // Tick post-hit / post-pickup blinking invulnerability timer
    if ((room_flags & 0x02) != 0) {
      invuln_timer = (invuln_timer - 1) & 0xFF;
      if (invuln_timer == 0) {
        room_flags &= ~0x02;
      }
    }
  
    check_enemy_collision_and_knockback();
    check_recovery_shirt_pickup();
    check_coin_collection_loop();
  }

  /**
   * Routine: run_room_main_loop (rom:00b751)
   * Category: Room Loop
   * Outer per-frame room loop ($00:B751). On each iteration, invokes `update_room_entities` ($00:BC32) using the `joypad_mapped` mask latched at the end of the previous iteration. If no room-ending flag (`0x04` life lost, `0x10` left exit, `0x20` right exit) is set, increments `room_frame_counter` ($7E:3884), calls `poll_and_map_joypad` ($00:83AD) to latch the next frame's `joypad_mapped`, and when `(room_frame_counter & 0x1F) == 0` (every 32 frames) calls `update_room_timer` ($00:B852). Finally syncs OAM sprites and calls `wait_for_vblank`.
   */
  public void runRoomMainLoop() {
    while ((room_flags & 0x34) == 0) {
      update_room_entities();
      if ((room_flags & 0x34) == 0) {
        room_frame_counter = (room_frame_counter + 1) & 0xFF;
        poll_and_map_joypad();
        if ((room_frame_counter & 0x1F) == 0) {
          update_room_timer();
        }
      }
      spc_process_audio_frame();
      wait_for_vblank();
    }
  }

  /**
   * Routine: update_room_enemies (rom:00e25f)
   * Category: Enemy AI
   * Iterates over the 3 enemy descriptor slots at `$7E:37AA` (`enemy_0_x`..`enemy_2_x`). For standard patrolling monsters (`enemy_0_type` 0=Wolf, 1=Franky, 2=Vampiro), adds `(vx, vy)` to the enemy's 10.6 subpixel position, updates pixel `(x, y) = (subX >> 6, subY >> 6)`, and negates `vx`/`vy` when reaching the slot's patrol bounds `[minX, maxX]` or `[minY, maxY]`. When a slot has `type == 3` (`Fantasma` timeout ghost), accelerates `enemy_2_vx` and `enemy_2_vy` by ±2 subpx/frame² (clamped to ±64) toward `player_x_subpx` and `player_y_subpx`.
   */
  public void updateRoomEnemies() {
    // Slot 0 & Slot 1: Linear subpixel patrol with boundary bounce
    enemy_0_x = stepPatrolEnemyX(0, enemy_0_x, enemy_0_vx);
    enemy_1_x = stepPatrolEnemyX(1, enemy_1_x, enemy_1_vx);
  
    // Slot 2: Either standard patrol (type 0..2) or Fantasma homing ghost (type == 3)
    if (enemy_2_type == 3) {
      if (player_x_subpx > (enemy_2_x << 6) && enemy_2_vx < 64) enemy_2_vx += 2;
      else if (player_x_subpx < (enemy_2_x << 6) && enemy_2_vx > -64) enemy_2_vx -= 2;
  
      if (player_y_subpx > (enemy_2_y << 6) && enemy_2_vy < 64) enemy_2_vy += 2;
      else if (player_y_subpx < (enemy_2_y << 6) && enemy_2_vy > -64) enemy_2_vy -= 2;
  
      enemy_2_x = ((enemy_2_x << 6) + enemy_2_vx) >> 6;
      enemy_2_y = ((enemy_2_y << 6) + enemy_2_vy) >> 6;
    } else if (enemy_2_type != 255) {
      enemy_2_x = stepPatrolEnemyX(2, enemy_2_x, enemy_2_vx);
    }
  }

  /**
   * Routine: check_enemy_collision_and_knockback (rom:00bec0)
   * Category: Combat & Items
   * Checks whether UWOL (`player_x`, `player_y`) overlaps any active enemy slot (`|player_x - enemy_x| <= 14 && |player_y - enemy_y| <= 14`) while not blinking invulnerable (`(room_flags & 0x02) == 0`). On a first hit while armored (`(room_flags & 0x01) == 0`), sets `room_flags |= 0x03` (`UNARMORED | INVULNERABLE`), starts a 48-frame `invuln_timer`, launches UWOL upward (`player_vy = -72`) and horizontally away from the enemy (`player_vx = (player_x - enemy_x) * 9`), reverses the enemy's horizontal velocity, and calls `next_random_lfsr16` ($00:99B0) to place the recovery T-shirt at `(item_x, item_y)`. If hit again while already unarmored, sets `room_flags |= 0x04` (`LIFE_LOST`) and decrements `lives`.
   */
  public void checkEnemyCollisionAndKnockback() {
    if ((room_flags & 0x06) != 0) return; // Skip if invulnerable or life already lost
  
    for (int i = 0; i < 3; i++) {
      if (isEnemyHit(i, player_x, player_y)) {
        if ((room_flags & 0x01) == 0) {
          // First hit: strip armor, grant 48 frames invulnerability, apply knockback
          room_flags |= 0x03;
          invuln_timer = 48;
          player_vy = -(jump_impulse * 2); // -72 subpx/frame
          player_vx = ((player_x_subpx >> 6) - getEnemyX(i)) * 9;
          reverseEnemyVx(i);
  
          // Spawn recovery shirt at pseudo-random unoccupied tile via 16-bit LFSR
          do {
            item_x = (1 + (next_random_lfsr16() % 14)) << 4;
            item_y = (1 + (next_random_lfsr16() % 10)) << 4;
          } while (get_collision_tile(item_x >> 3, item_y >> 3) >= 0x40);
        } else {
          // Second hit while unarmored: lose a life
          room_flags |= 0x04;
          if (lives > 0) lives--;
        }
        break;
      }
    }
  }

  /**
   * Routine: check_recovery_shirt_pickup (rom:00c2c5)
   * Category: Combat & Items
   * When UWOL is unarmored (`(room_flags & 0x01) != 0`) and not currently in post-hit blinking invulnerability (`(room_flags & 0x02) == 0`), tests whether `|player_x - item_x| <= 12` and `|player_y - item_y| <= 12` ($00:C2C5). On pickup, clears the `UNARMORED` bit (`0x01`), sets `INVULNERABLE` (`0x02`) with `invuln_timer = 48`, adds `+15` points to `score`, and plays the pickup sound effect.
   */
  public void checkRecoveryShirtPickup() {
    if ((room_flags & 0x01) != 0 && (room_flags & 0x02) == 0) {
      if (Math.abs(player_x - item_x) <= 12 && Math.abs(player_y - item_y) <= 12) {
        score += 15;
        room_flags = (room_flags & ~0x01) | 0x02;
        invuln_timer = 48;
        spc_play_sound_effect(5, 2);
      }
    }
  }

  /**
   * Routine: check_coin_collection_loop (rom:00c480)
   * Category: Combat & Items
   * Loops through the 10 room coin descriptors in `coin_table` ($7E:37E6, stride 12 bytes). Every 4 frames (`(room_frame_counter & 3) == 0`), advances each active coin's spin animation frame (`0..7`). Tests whether `|player_x - coin.x| <= 10` and `|player_y - coin.y| <= 10`; when touched, marks `coin.active = 0`, decrements `coins_remaining`, and increments `total_coins` and `score`. Once `coins_remaining == 0`, sets `room_flags |= 0x08` (`FLAG_ALL_COINS`) to reveal the Left and Right Exit Arrows.
   */
  public void checkCoinCollectionLoop() {
    for (int i = 0; i < 10; i++) {
      if (coin_table[i].active == 0) continue;
      if ((room_frame_counter & 3) == 0) {
        coin_table[i].anim = (coin_table[i].anim + 1) & 7;
      }
      if (Math.abs(player_x - coin_table[i].x) <= 10 && Math.abs(player_y - coin_table[i].y) <= 10) {
        coin_table[i].active = 0;
        coins_remaining--;
        total_coins++;
        score++;
        spc_play_sound_effect(2, 2);
      }
    }
    if (coins_remaining == 0 && (room_flags & 0x08) == 0) {
      room_flags |= 0x08; // Unlock Left & Right Exit Arrows
    }
  }

  /**
   * Routine: check_exit_arrow_input (rom:018b34)
   * Category: Room Loop
   * Called at the end of `update_player_physics_and_input` ($01:8B34). Verifies that Down is held on the D-Pad (`(joypad_mapped & 0x02) != 0`) and all coins in the room have been collected (`(room_flags & 0x08) != 0`). If `player_x_subpx` is within `(0x089C, 0x0B40)` (pixel X 34..45), sets `room_flags |= 0x10` (`LEFT_EXIT`) and `exit_choice = 0`. If `player_x_subpx` is within `(0x30C0, 0x3340)` (pixel X 195..205), sets `room_flags |= 0x20` (`RIGHT_EXIT`) and `exit_choice = 1`.
   */
  public void checkExitArrowInput() {
    if ((joypad_mapped & 0x02) != 0 && (room_flags & 0x08) != 0) {
      if (player_x_subpx > 0x089C && player_x_subpx < 0x0B40) {
        room_flags |= 0x10; // Left Exit Arrow taken
        exit_choice = 0;
      } else if (player_x_subpx > 0x30C0 && player_x_subpx < 0x3340) {
        room_flags |= 0x20; // Right Exit Arrow taken
        exit_choice = 1;
      }
    }
  }

  /**
   * Routine: check_platform_collision (rom:018d85)
   * Category: Collision
   * Horizontal span tile collision query ($01:8D85). Converts pixel span `[xStart .. xStart + width - 1]` at vertical pixel `y` into 8x8 tile coordinates `tx1 = xStart >> 3`, `tx2 = (xStart + width - 1) >> 3`, and `ty = y >> 3`, then queries `get_collision_tile(tx, ty)` across the horizontal span. Returns `true` (1) if any tile in `collision_map` has value `>= 0x40` (solid platform or wall).
   */
  public boolean checkPlatformCollision(int xStart, int width, int y) {
    int ty = y >> 3;
    int tx1 = xStart >> 3;
    int tx2 = (xStart + width - 1) >> 3;
    for (int tx = tx1; tx <= tx2; tx++) {
      if (get_collision_tile(tx, ty) >= 0x40) {
        return true;
      }
    }
    return false;
  }

  /**
   * Routine: check_vertical_wall_collision (rom:018eea)
   * Category: Collision
   * Vertical wall collision query ($01:8EEA). Given a left or right hitbox edge `x` (`lPx + 2` when moving left, `lPx + 14` when moving right) and vertical span `[yStart .. yStart + height - 1]` (`lPy + 4 .. lPy + 15`), converts to tile coordinates `tx = x >> 3` and `ty1..ty2 = (yStart >> 3)..((yStart + height - 1) >> 3)` and calls `get_collision_tile(tx, ty)`. Returns `true` if any tile is solid (`>= 0x40`).
   */
  public boolean checkVerticalWallCollision(int x, int yStart, int height) {
    int tx = x >> 3;
    int ty1 = yStart >> 3;
    int ty2 = (yStart + height - 1) >> 3;
    for (int ty = ty1; ty <= ty2; ty++) {
      if (get_collision_tile(tx, ty) >= 0x40) {
        return true;
      }
    }
    return false;
  }

  /**
   * Routine: get_collision_tile (rom:00a8cf)
   * Category: Collision
   * Low-level room collision lookup ($00:A8CF). Computes linear index `(tileY << 5) + tileX` into the 32x28 `collision_map` array at `$7E:2401` and returns the unsigned byte (`0x00` = empty air, `>= 0x40` = solid wall/floor block).
   */
  public int getCollisionTile(int tileX, int tileY) {
    if (tileX < 0 || tileX >= 32 || tileY < 0 || tileY >= 28) {
      return 0;
    }
    return collision_map[(tileY << 5) + tileX] & 0xFF;
  }

  /**
   * Routine: update_room_timer (rom:00b852)
   * Category: Timer & HUD
   * Room countdown timer handler ($00:B852), invoked whenever `(room_frame_counter & 0x1F) == 0`. While `time_remaining` is positive (`1..127`), decrements `time_remaining` and calls `render_hud_two_digits` ($01:9344) to redraw the clock on the BG1 HUD. When `time_remaining` reaches 0, wraps it to `255` (`0xFF`) and calls `spawn_fantasma_timeout_ghost` ($00:B960) to unleash the homing ghost.
   */
  public void updateRoomTimer() {
    if (time_remaining > 0 && time_remaining < 128) {
      time_remaining--;
      render_hud_two_digits(time_remaining);
    } else if (time_remaining == 0) {
      time_remaining = 255;
      spawn_fantasma_timeout_ghost();
    }
  }

  /**
   * Routine: spawn_fantasma_timeout_ghost (rom:00b960)
   * Category: Enemy AI
   * Triggered when `time_remaining` wraps from `0` to `255` ($00:B960). Loops across enemy slots `0..2`: for any inactive slot (`type == 255`), sets its initial spawn coordinate to screen center `(127, 87)`. Finally converts the selected slot (Slot 2) into `Fantasma` (`enemy_2_type = 3`) and initializes its 10.6 fixed-point subpixel coordinates (`subX = enemy_2_x << 6`, `subY = enemy_2_y << 6`).
   */
  public void spawnFantasmaTimeoutGhost() {
    if (enemy_2_type == 255) {
      enemy_2_x = 127;
      enemy_2_y = 87;
    }
    enemy_2_type = 3; // Activate Fantasma homing pursuit AI
    spc_play_sound_effect(7, 2);
  }

  /**
   * Routine: next_random_lfsr16 (rom:0099b0)
   * Category: Math & PRNG
   * Hardware-deterministic 16-bit pseudo-random number generator (`rand()` at $00:99B0). Shifts `prng_seed2` right by 1 bit, adds it to `prng_seed1`, then subtracts `(prng_seed1 ^ 0x000F)` from `prng_seed2` and returns the new 16-bit `prng_seed1`. Used to randomize `item_x` and `item_y` when spawning the recovery T-shirt after an armored enemy hit.
   */
  public int nextRandomLfsr16() {
    int t0 = (prng_seed2 & 0xFFFF) >>> 1;
    prng_seed1 = (prng_seed1 + t0) & 0xFFFF;
    prng_seed2 = (prng_seed2 - (prng_seed1 ^ 0x000F)) & 0xFFFF;
    return prng_seed1;
  }

  /**
   * Routine: poll_and_map_joypad (rom:0083ad)
   * Category: Input & Hardware
   * Reads the 16-bit hardware joypad word captured by `scan_hardware_joypads` into `joypad_raw` ($7E:38AA) and translates SNES button bits into the compact 8-bit gameplay input mask `joypad_mapped` ($7E:38AE): `0x01`=Up, `0x02`=Down, `0x04`=Left, `0x08`=Right, and `0x80`/`0x40`/`0x20`/`0x10`=Jump.
   */
  public void pollAndMapJoypad() {
    scan_hardware_joypads();
    int mask = 0;
    if ((joypad_raw & 0x0800) != 0) mask |= 0x01; // Up
    if ((joypad_raw & 0x0400) != 0) mask |= 0x02; // Down
    if ((joypad_raw & 0x0200) != 0) mask |= 0x04; // Left
    if ((joypad_raw & 0x0100) != 0) mask |= 0x08; // Right
    if ((joypad_raw & 0x8000) != 0) mask |= 0x80; // B (Jump)
    if ((joypad_raw & 0x0080) != 0) mask |= 0x40; // A (Jump)
    if ((joypad_raw & 0x4000) != 0) mask |= 0x20; // Y (Jump)
    if ((joypad_raw & 0x0040) != 0) mask |= 0x10; // X (Jump)
    joypad_mapped = mask;
  }

  /**
   * Routine: scan_hardware_joypads (rom:00959e)
   * Category: Input & Hardware
   * Low-level PVSnesLib controller polling routine ($00:959E). Polls `HVBJOY` (`$4212 & 0x01`) until the SNES hardware finishes its automatic VBlank serial controller read, then copies `$4218` (Joypad 1) into `$7F:01C3` and computes newly pressed button edges.
   */
  public void scanHardwareJoypads() {
    while ((readHwReg8(0x4212) & 0x01) != 0) {
      // Wait for SNES auto-joypad read to complete
    }
    joypad_raw = readHwReg16(0x4218);
  }

  /**
   * Routine: oam_set_sprite_slot (rom:0090cc)
   * Category: Collision, PRNG & PPU
   * PVSnesLib `oamSet()` implementation ($00:90CC, called >1,700 times during gameplay). Writes `(x & 0xFF)`, `y`, `tile`, and `(priority << 4) | (palette << 1) | flip` into the 512-byte low OAM table in `oam_shadow_buffer` (`$7E:415F + oamByteOffset`), and updates the packed 2-bit high X/size bit in `$7E:435F`.
   */
  public void oamSetSpriteSlot(int oamByteOffset, int x, int y, int tile, int attr, int sizeBit) {
    int slot = oamByteOffset & 0x1FC;
    oam_shadow_buffer[slot] = (byte) (x & 0xFF);
    oam_shadow_buffer[slot + 1] = (byte) (y & 0xFF);
    oam_shadow_buffer[slot + 2] = (byte) (tile & 0xFF);
    oam_shadow_buffer[slot + 3] = (byte) (attr & 0xFF);
  
    int highIdx = 0x200 + (slot >> 4);
    int shift = (slot >> 1) & 6;
    int highBits = ((sizeBit & 1) << 1) | ((x >> 8) & 1);
    oam_shadow_buffer[highIdx] = (byte) ((oam_shadow_buffer[highIdx] & ~(3 << shift)) | (highBits << shift));
  }

  /**
   * Routine: oam_hide_remaining_sprites (rom:00979b)
   * Category: Collision, PRNG & PPU
   * Iterates over unused OAM slots in `oam_shadow_buffer` (`$7E:415F`) and sets their vertical coordinate to `0xF0` (240, below the 224-line visible scanline area) so inactive coins, recovery shirts, or enemies are hidden cleanly.
   */
  public void oamHideRemainingSprites(int startByteOffset, int count) {
    for (int i = 0; i < count; i++) {
      int off = (startByteOffset + (i << 2)) & 0x1FC;
      oam_shadow_buffer[off + 1] = (byte) 0xF0; // Y = 240 (off-screen)
    }
  }

  /**
   * Routine: nmi_vblank_isr (rom:008091)
   * Category: Input & Hardware
   * Hardware Non-Maskable Interrupt (NMI) handler triggered at scanline 225 (VBlank) every 60 Hz frame ($00:8091). Transfers the 544-byte `oam_shadow_buffer` (`$7E:415F`) to PPU OAM via DMA Channel 0, flushes any pending HUD/room tilemap updates to VRAM, and increments the VBlank frame counter.
   */
  public void nmiVblankIsr() {
    dmaCopyOam(oam_shadow_buffer, 0, 544);
    flushPendingVramTilemapTransfers();
    acknowledgeNmiFlag(); // Read $4210 RDNMI
  }

  /**
   * Routine: wait_for_vblank (rom:00ff9c)
   * Category: Input & Hardware
   * Paces the main game loop to 60.0988 Hz by executing the 65C816 `WAI` (Wait for Interrupt) opcode ($00:FF9C), halting the CPU until `nmi_vblank_isr` completes OAM/VRAM DMA transfers.
   */
  public void waitForVblank() {
    cpuWaitForInterrupt(); // WAI until next 60 Hz NMI VBlank
  }

  /**
   * Routine: render_hud_two_digits (rom:019344)
   * Category: Timer & HUD
   * Divides a 2-digit HUD value (such as `time_remaining`, `lives`, or `coins_remaining`) by 10 using `math_sdiv16` ($00:8180) and writes the tens and ones digit tile entries into the BG1 HUD tilemap buffer via `write_bg_tile_entry` ($00:928F).
   */
  public void renderHudTwoDigits(int tileX, int tileY, int value) {
    int clamped = Math.max(0, Math.min(99, value));
    int tens = clamped / 10;
    int ones = clamped % 10;
    write_bg_tile_entry(tileX, tileY, 0x2010 + tens);
    write_bg_tile_entry(tileX + 1, tileY, 0x2010 + ones);
  }

  /**
   * Routine: render_hud_three_digits (rom:019467)
   * Category: Timer & HUD
   * Formats a 3-digit integer (such as `total_coins` or `rooms_visited_count`) into three decimal digit tiles on the top HUD bar ($01:9467).
   */
  public void renderHudThreeDigits(int tileX, int tileY, int value) {
    int v = Math.max(0, Math.min(999, value));
    write_bg_tile_entry(tileX, tileY, 0x2010 + (v / 100));
    write_bg_tile_entry(tileX + 1, tileY, 0x2010 + ((v / 10) % 10));
    write_bg_tile_entry(tileX + 2, tileY, 0x2010 + (v % 10));
  }

  /**
   * Routine: render_hud_five_digits (rom:0197e7)
   * Category: Timer & HUD
   * Decomposes the 16-bit `score` (`0..65535`) into five base-10 digits and writes them to the BG1 HUD tilemap via `write_bg_tile_entry` ($00:928F).
   */
  public void renderHudFiveDigits(int tileX, int tileY, int scoreValue) {
    int v = scoreValue & 0xFFFF;
    for (int d = 4; d >= 0; d--) {
      write_bg_tile_entry(tileX + d, tileY, 0x2010 + (v % 10));
      v /= 10;
    }
  }

  /**
   * Routine: write_bg_tile_entry (rom:00928f)
   * Category: Collision, PRNG & PPU
   * Computes the nametable index `(tileY << 5) + tileX` and writes the 16-bit tile attribute word (`palette | priority | tile_id`) into the WRAM tilemap staging buffer for transfer to VRAM during VBlank ($00:928F).
   */
  public void writeBgTileEntry(int tileX, int tileY, int tileWord) {
    int idx = ((tileY & 0x1F) << 5) | (tileX & 0x1F);
    bgTilemapStaging[idx] = (short) tileWord;
  }

  /**
   * Routine: draw_metatile_16x16 (rom:00964a)
   * Category: Collision, PRNG & PPU
   * Used during room construction ($00:964A) to stamp a 16x16 platform/wall block at `(metaX * 2, metaY * 2)` into both the visual BG1 tilemap and the 32x28 `collision_map` (`$7E:2401`).
   */
  public void drawMetatile16x16(int metaX, int metaY, int metatileId) {
    int tx = metaX << 1;
    int ty = metaY << 1;
    byte attr = (byte) (metatileId >= 16 ? 0x40 : 0x00);
    collision_map[(ty << 5) + tx] = attr;
    collision_map[(ty << 5) + tx + 1] = attr;
    collision_map[((ty + 1) << 5) + tx] = attr;
    collision_map[((ty + 1) << 5) + tx + 1] = attr;
  }

  /**
   * Routine: spc_process_audio_frame (rom:019f2c)
   * Category: Audio & DMA
   * Per-frame audio driver handshake ($01:9F2C). Synchronizes with the Sony SPC700 sound CPU over I/O ports `$2140..$2143` to dispatch queued sound effects (`spc_play_sound_effect`) and stream tracker music blocks.
   */
  public void spcProcessAudioFrame() {
    if (pendingSfxCount > 0) {
      sendSpcCommandOnPort0(pendingSfxQueue[0]);
      pendingSfxCount--;
    }
  }

  /**
   * Routine: spc_play_sound_effect (rom:01a042)
   * Category: Audio & DMA
   * Enqueues a sound effect ID (`sfxIndex`) into the SPC700 command ring buffer ($01:A042), which is transmitted on the next frame by `spc_process_audio_frame`.
   */
  public void spcPlaySoundEffect(int sfxIndex, int channel) {
    pendingSfxQueue[pendingSfxCount++] = ((channel & 0xFF) << 8) | (sfxIndex & 0xFF);
  }

  /**
   * Routine: dma_copy_vram (rom:01d980)
   * Category: Audio & DMA
   * PVSnesLib `dmaCopyVram()` ($01:D980). Sets `VMADDL/H` (`$2116`) to `vramWordDest`, configures `VMAIN` (`$2115 = 0x80`) for word-increment mode, loads `srcAddr24` and `byteCount` into DMA Channel 0 (`$4302..$4305`), and triggers `MDMAEN` (`$420B = 0x01`).
   */
  public void dmaCopyVram(int srcAddr24, int vramWordDest, int byteCount) {
    writeHwReg16(0x2116, vramWordDest);
    writeHwReg8(0x2115, 0x80);
    writeHwReg16(0x4300, 0x1801); // 2-register write to $2118/$2119
    writeHwReg24(0x4302, srcAddr24);
    writeHwReg16(0x4305, byteCount);
    writeHwReg8(0x420B, 0x01);   // Trigger DMA Channel 0
  }

  /**
   * Routine: math_udiv16 (rom:008161)
   * Category: Math & PRNG
   * Compiler runtime helper ($00:8161) performing 16-bit unsigned shift-and-subtract division (`dividend / divisor` and `dividend % divisor`). Called by `check_enemy_collision_and_knockback` (`rand() % 14`, `rand() % 10`) and HUD decimal digit routines.
   */
  public int mathUdiv16(int dividend, int divisor) {
    if (divisor == 0) return 0;
    return (dividend & 0xFFFF) / (divisor & 0xFFFF);
  }

  /**
   * Routine: math_sdiv16 (rom:008180)
   * Category: Math & PRNG
   * Signed 16-bit division wrapper ($00:8180) around `math_udiv16` ($00:8161). Takes the absolute values of `dividend` and `divisor`, performs unsigned 16-bit division, and negates the quotient/remainder if the signs differed.
   */
  public int mathSdiv16(short dividend, short divisor) {
    if (divisor == 0) return 0;
    return dividend / divisor;
  }

  /**
   * Routine: math_mul16 (rom:00812c)
   * Category: Math & PRNG
   * Compiler 16-bit multiplication routine ($00:812C). Multiplies two 16-bit values in direct page `$18` and `$1C` via shift-and-add. Used when computing knockback velocity (`dx * 9`) and time bonus (`time_remaining * 5`).
   */
  public int mathMul16(int a, int b) {
    return (short) (a * b);
  }

  /**
   * Routine: main (rom:019a4d)
   * Category: Room Loop
   * Top-level C `main()` entry point ($01:9A4D). Uploads the SPC700 audio driver (`spc_boot_upload`), initializes the PPU (`console_init`), and orchestrates transitions between the Title Screen, Pyramid Map Screen, Room Loader, and `run_room_main_loop` ($00:B751).
   */
  public void main() {
    spc_boot_upload();
    console_init();
    while (true) {
      runTitleScreen();
      lives = 3;
      total_coins = 0;
      score = 0;
      pyramid_row = 1;
      while (lives > 0 && pyramid_row <= 5) {
        loadRoom(pyramid_row, pyramidCol);
        run_room_main_loop();
        if ((room_flags & 0x30) != 0) {
          score += time_remaining * 5;
          pyramid_row++;
          if (exit_choice != 0) pyramidCol++;
        }
      }
    }
  }

  /**
   * Routine: reset_vector (rom:0080b7)
   * Category: Input & Hardware
   * Hardware power-on/reset entry point ($00:80B7). Executes `CLC; XCE` to enter 65C816 native mode, initializes the stack pointer to `$1FFF`, clears WRAM banks `$7E` and `$7F`, and jumps to `main` ($01:9A4D).
   */
  public void resetVector() {
    enterNative65816Mode();
    clearWramBanks();
    main();
  }

  /**
   * Routine: spc_boot_upload (rom:019bad)
   * Category: Audio & DMA
   * Performs the standard IPL ROM handshake (`$AA/$BB` on `$2140/$2141`) with the Sony SPC700 sound processor and transfers the sound driver and tracker music data into 64 KB ARAM ($01:9BAD).
   */
  public void spcBootUpload() {
    waitSpcIplReady(0xBBAA);
    uploadAramBlock(spcDriverRomData, 0x0200, 0x15AA);
  }

  /**
   * Routine: console_init (rom:009850)
   * Category: Input & Hardware
   * Initializes all SNES PPU registers, clears `oam_shadow_buffer` ($7E:415F), sets up BG Mode 1 tilemap/character base addresses, and writes `$4200 = 0x81` (`NMITIMEN`) to enable 60 Hz VBlank interrupts and automatic hardware controller polling.
   */
  public void consoleInit() {
    resetPpuRegisters();
    oam_hide_remaining_sprites(0, 128);
    prng_seed1 = 0x0159;
    prng_seed2 = 0x524D;
    writeHwReg8(0x4200, 0x81); // Enable NMI + Auto-Joypad Read
  }

  /**
   * Routine: load_room_layout_and_entities (rom:008b5e)
   * Category: Room Loop
   * Room initializer ($00:8B5E). Given `pyramid_row` and column, unpacks the room's metatile layout into BG1 and `collision_map` ($7E:2401), initializes up to 10 Euro coins in `coin_table` ($7E:37E6) and `coins_remaining`, populates the 3 enemy slots (`enemy_0_x`..`enemy_2_x`), resets `time_remaining = 24`, clears `room_flags = 0`, and places UWOL at `(player_x_subpx = 0x0800, player_y_subpx = 0x2400)` -> pixel `(32, 144)`.
   */
  public void loadRoomLayoutAndEntities(int row, int col) {
    unpackRoomMetatilesToCollisionMap(row, col, collision_map);
    initRoomCoins(row, col, coin_table);
    initRoomEnemies(row, col);
    player_x_subpx = 32 << 6;  // 0x0800 (32 px)
    player_y_subpx = 144 << 6; // 0x2400 (144 px)
    player_vx = 0;
    player_vy = 0;
    on_ground = 0xFF;
    room_flags = 0;
    time_remaining = 24;
  }

  /**
   * Routine: indirect_long_call_trampoline (rom:00830a)
   * Category: Input & Hardware
   * Compiler runtime helper ($00:830A) used to invoke 24-bit far function pointers stored in direct page `$1C..$1E` by pushing `(bank, addr - 1)` onto the hardware stack and executing `RTL`.
   */
  public void indirectLongCallTrampoline(Runnable callback) {
    if (callback != null) {
      callback.run();
    }
  }

  /**
   * Routine: fade_screen_brightness (rom:00fe2c)
   * Category: Collision, PRNG & PPU
   * Screen transition effect ($00:FE2C). Steps the PPU master brightness register (`$2100`) up or down once per VBlank frame (`wait_for_vblank`) when entering or leaving a pyramid room.
   */
  public void fadeScreenBrightness(int targetBrightness) {
    while (currentBrightness != targetBrightness) {
      currentBrightness += (currentBrightness < targetBrightness) ? 1 : -1;
      writeHwReg8(0x2100, currentBrightness & 0x0F);
      wait_for_vblank();
    }
  }

  /**
   * Routine: set_screen_display_mode (rom:00906f)
   * Category: Collision, PRNG & PPU
   * Sets or clears bit 7 (`0x80` forced blank) and bits `0..3` (brightness `0..15`) of PPU `INIDISP` (`$2100`) before and after bulk room VRAM DMA transfers ($00:906F).
   */
  public void setScreenDisplayMode(boolean forcedBlank, int brightness) {
    int val = (forcedBlank ? 0x80 : 0x00) | (brightness & 0x0F);
    writeHwReg8(0x2100, val);
  }

  /**
   * Routine: decompress_rle_nametable (rom:008d18)
   * Category: Audio & DMA
   * Unpacks Run-Length Encoded (RLE) background tilemaps from ROM into WRAM staging buffers prior to calling `dma_copy_vram` ($01:D980).
   */
  public void decompressRleNametable(byte[] romSrc, short[] wramDest) {
    // Unpack RLE runs of 16-bit BG tilemap words into WRAM staging buffer
    unpackRleStream(romSrc, wramDest);
  }

  /**
   * Routine: decompress_lzss_tiles (rom:018000)
   * Category: Audio & DMA
   * LZSS sliding-window decompressor ($01:8000). Reads compressed 4bpp graphics streams from Bank `$01`/`$02` and reconstructs raw 4bpp tiles in WRAM before DMA upload to VRAM.
   */
  public void decompressLzssTiles(byte[] romSrc, byte[] wramDest) {
    unpackLzssSlidingWindow(romSrc, wramDest);
  }

  /**
   * Routine: decompression_clear_buffer (rom:008a4c)
   * Category: Audio & DMA
   * Clears the decompression state header in WRAM before `decompress_rle_nametable` or `decompress_lzss_tiles` runs ($00:8A4C).
   */
  public void decompressionClearBuffer(byte[] wramBuffer, int offset) {
    wramBuffer[offset] = 0;
  }

  /**
   * Routine: set_screen_fade_effect (rom:01d6ec)
   * Category: Collision, PRNG & PPU
   * Hardware screen brightness fade routine ($01:D6EC). Loops `X` across 16 brightness levels (`0..15` for fade-in, `15..0` at `$01:D701` for fade-out), calling `wait_vblank_poll_4210` ($01:D746) on each step and writing `X` to PPU `INIDISP` (`$002100`).
   */
  public void setScreenFadeEffect(int fadeDirection) {
    if (fadeDirection == 0) {
      for (int x = 0; x <= 15; x++) {
        wait_vblank_poll_4210();
        writeHwReg8(0x2100, x);
      }
    } else {
      for (int x = 15; x >= 0; x--) {
        wait_vblank_poll_4210();
        writeHwReg8(0x2100, x);
      }
    }
  }

  /**
   * Routine: set_mosaic_transition (rom:01d710)
   * Category: Collision, PRNG & PPU
   * Room entry/exit mosaic pixelation effect ($01:D710). When `mosaicDirection == 0` (fade out), increments `X` from `0` to `15`; when `mosaicDirection == 1` (room entry fade-in at `$01:D731`), decrements `X` from `14` down to `0`. On each frame, calls `wait_vblank_poll_4210` ($01:D746) and writes `(X << 4) | 0x01` to the PPU `MOSAIC` register (`$002106`).
   */
  public void setMosaicTransition(int mosaicDirection) {
    if (mosaicDirection != 1) {
      for (int x = 0; x < 16; x++) {
        wait_vblank_poll_4210();
        writeHwReg8(0x2106, (x << 4) | 0x01);
      }
    } else {
      for (int x = 14; x >= 0; x--) {
        wait_vblank_poll_4210();
        writeHwReg8(0x2106, (x << 4) | 0x01);
      }
    }
  }

  /**
   * Routine: wait_vblank_poll_4210 (rom:01d746)
   * Category: Input & Hardware
   * Synchronous VBlank spin-wait helper ($01:D746..$01:D756) called by `set_screen_fade_effect` ($01:D6EC) and `set_mosaic_transition` ($01:D710). First spins at `$01:D749` (`BMI $D749`) until any currently active VBlank ends (`$4210` bit 7 == 0), then spins at `$01:D74F..$01:D753` (`LDA $004210; BPL $D74F`) until the next VBlank interval begins (`$4210` bit 7 == 1).
   */
  public void waitVblankPoll4210() {
    // 1. Wait until current VBlank ends ($01:D749..$01:D74D)
    while ((readHwReg8(0x4210) & 0x80) != 0) {
      // spin while bit 7 is high
    }
    // 2. Spin at $01:D74F..$01:D753 until next VBlank starts
    while ((readHwReg8(0x4210) & 0x80) == 0) {
      // spin while bit 7 is low
    }
  }

  /**
   * Routine: dma_copy_cgram (rom:01d757)
   * Category: Audio & DMA
   * Palette DMA transfer routine ($01:D757). Sets the destination CGRAM color index (`$2121`) and triggers a DMA transfer into `CGDATA` (`$2122`) to load room or sprite palettes.
   */
  public void dmaCopyCgram(int srcAddr24, int cgramColorIndex, int byteCount) {
    writeHwReg8(0x2121, cgramColorIndex & 0xFF);
    triggerCgramDma(srcAddr24, byteCount);
  }

}
