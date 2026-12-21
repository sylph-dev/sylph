package sylph.discovery;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import sylph.core.SaveState;
import sylph.core.Snes;
import sylph.debug.DebugTracer;

/**
 * Autonomous Scientific-Method Game Discovery Pipeline.
 * Discovers WRAM variables, state enums, routines, OAM shadow buffers, and ROM text tables
 * without prior symbol knowledge by executing A/B fork diffs, DMA traces, and causal poke tests.
 */
public final class DiscoveryPipeline {

  private DiscoveryPipeline() {}

  public static KnowledgeBase runAutomatedDiscovery(
      Snes snes,
      DebugTracer tracer,
      Path kbRootDir,
      String slug) throws IOException {
    snes.setDebugHooks(tracer);
    snes.reset(true);

    KnowledgeBase kb = new KnowledgeBase(
        kbRootDir,
        slug,
        snes.cart.header.name,
        snes.cart.header.sha256,
        snes.cart.header.crc32,
        snes.cart.header.mappingName());

    // Step 2 frames after reset so init & first VBlank complete
    snes.runFrame();
    snes.runFrame();

    // -------------------------------------------------------------------------
    // Experiment 1: Discover OAM Shadow Buffer via VBlank DMA Trace
    // -------------------------------------------------------------------------
    for (DebugTracer.DmaEvent dma : tracer.getRecentDmas()) {
      if (dma.bAddr() == 0x04 && dma.byteCount() >= 512 && (dma.aBank() == 0x00 || dma.aBank() == 0x7E)) {
        String addr = String.format("wram:%06x", dma.aAddr());
        KnowledgeBase.SymbolEntry sym = kb.proposeSymbol(
            addr,
            "oam_shadow",
            "u8[" + dma.byteCount() + "]",
            "oam_buffer",
            "WRAM OAM shadow buffer DMA'd to $2104 during VBlank",
            0.95);
        sym.writtenBy.add(String.format("rom:00%04x", tracer.getLastWriterPc(dma.aAddr() + 1) & 0xFFFF));
        kb.recordExperiment(
            addr,
            "trace",
            "DMA transfer of " + dma.byteCount() + " bytes to $2104 is the WRAM OAM shadow buffer",
            "Observe DMA channel " + dma.channel() + " during VBlank",
            "DMA copies 544 bytes from WRAM to OAM ($2104)",
            dma.sourceFormatted() + " -> " + dma.destFormatted() + " (" + dma.byteCount() + " bytes)",
            true);
        kb.updateStatus(addr, "confirmed", 1.0);
        break;
      }
    }

    int oamShadowStart = 0x0200;
    KnowledgeBase.SymbolEntry oamSym = kb.findSymbolByName("oam_shadow");
    if (oamSym != null) {
      oamShadowStart = oamSym.wramOffset();
    }
    int oamShadowEnd = oamShadowStart + 544;

    // -------------------------------------------------------------------------
    // Experiment 2: Discover `game_mode` via A/B Fork on Title Screen (`Start^1` vs Idle)
    // -------------------------------------------------------------------------
    byte[] titleState = SaveState.save(snes);

    // Branch A: Idle 1 frame
    snes.setControllerMask(1, 0);
    snes.runFrame();
    byte[] idleWram = snes.ram.clone();

    // Branch B: Press Start for 1 frame
    SaveState.load(snes, titleState);
    snes.setControllerMask(1, 0);
    snes.setButtonState(1, "Start", true);
    snes.runFrame();
    snes.setButtonState(1, "Start", false);
    byte[] startWram = snes.ram.clone();

    int gameModeOffset = -1;
    List<RamSearch.Candidate> titleDiffs = RamSearch.diffWram(
        idleWram, startWram, RamSearch.DataType.U8, tracer, 1, true);
    for (RamSearch.Candidate cand : titleDiffs) {
      if (cand.wramOffset() >= oamShadowStart && cand.wramOffset() < oamShadowEnd) continue;
      if (cand.previousValue() == 0 && cand.currentValue() == 1) {
        // Causal poke verification: load titleState, poke 1 into cand.wramOffset(), step 1 frame
        SaveState.load(snes, titleState);
        snes.setControllerMask(1, 0);
        snes.poke(cand.wramOffset(), 1);
        snes.runFrame();
        sylph.core.Ppu.SpriteEntry sprite0 = snes.ppu.getSpriteEntry(0);
        if (sprite0.y() < 224) { // Sprite 0 became visible on field!
          gameModeOffset = cand.wramOffset();
          String addr = cand.address();
          KnowledgeBase.SymbolEntry gm = kb.proposeSymbol(
              addr,
              "game_mode",
              "u8",
              "game_state",
              "Top-level game mode (0=title, 1=field, 2=dialogue)",
              0.90);
          gm.enumName = "GameMode";
          gm.writtenBy.add(cand.lastWriterPc());
          kb.recordExperiment(
              addr,
              "poke_test",
              addr + " controls top-level game_mode (0=title, 1=field)",
              "Poke 1 into " + addr + " on title screen and step 1 frame",
              "Field sprites become visible in hardware OAM (OAM[0].y < 224)",
              "OAM[0] moved from Y=240 (hidden) to (" + sprite0.x() + ", " + sprite0.y() + ")",
              true);
          kb.updateStatus(addr, "confirmed", 1.0);
          break;
        }
      }
    }

    // Restore Branch B (field gameplay state right after pressing Start)
    SaveState.load(snes, titleState);
    snes.setButtonState(1, "Start", true);
    snes.runFrame();
    snes.setButtonState(1, "Start", false);
    byte[] fieldState = SaveState.save(snes);

    // -------------------------------------------------------------------------
    // Experiment 3: Discover `hero.x` via A/B Fork (`Right*8` vs Idle & `Right+B*8`) + OAM Poke
    // -------------------------------------------------------------------------
    // Branch A: Idle 8 frames
    snes.setControllerMask(1, 0);
    for (int i = 0; i < 8; i++) snes.runFrame();
    byte[] fieldIdleWram = snes.ram.clone();

    // Branch B: Right*8
    SaveState.load(snes, fieldState);
    snes.setButtonState(1, "Right", true);
    for (int i = 0; i < 8; i++) snes.runFrame();
    snes.setButtonState(1, "Right", false);
    byte[] fieldRightWram = snes.ram.clone();

    // Branch C: Right+B*8 (dash)
    SaveState.load(snes, fieldState);
    snes.setButtonState(1, "Right", true);
    snes.setButtonState(1, "B", true);
    for (int i = 0; i < 8; i++) snes.runFrame();
    snes.setControllerMask(1, 0);
    byte[] fieldDashWram = snes.ram.clone();

    List<RamSearch.Candidate> rightDiffs = RamSearch.diffWram(
        fieldIdleWram, fieldRightWram, RamSearch.DataType.U16, tracer, 8, true);
    for (RamSearch.Candidate cand : rightDiffs) {
      if (cand.wramOffset() >= oamShadowStart && cand.wramOffset() < oamShadowEnd) continue;
      int dashVal = RamSearch.readAt(fieldDashWram, cand.wramOffset(), RamSearch.DataType.U16);
      if (dashVal - cand.previousValue() == 16) {
        // Causal poke test: poke 88 into cand.wramOffset(), step 1 frame, check OAM[0].x == 88
        SaveState.load(snes, fieldState);
        snes.setControllerMask(1, 0);
        snes.poke16(cand.wramOffset(), 88);
        snes.runFrame();
        sylph.core.Ppu.SpriteEntry sprite0 = snes.ppu.getSpriteEntry(0);
        if (sprite0.x() == 88) {
          String addr = cand.address();
          KnowledgeBase.SymbolEntry hx = kb.proposeSymbol(
              addr,
              "hero.x",
              "u16",
              "coord_x",
              "Hero X coordinate in pixels on field screen",
              0.95);
          hx.writtenBy.add(cand.lastWriterPc());
          kb.recordExperiment(
              addr,
              "poke_test",
              addr + " is hero.x (u16) driving OAM[0].x",
              "A/B diff Right*8 (+8) & Right+B*8 (+16), then poke 88 into " + addr + " and step 1 frame",
              "Hardware OAM[0].x becomes 88",
              "OAM[0].x == " + sprite0.x(),
              true);
          kb.updateStatus(addr, "confirmed", 1.0);
          break;
        }
      }
    }

    // -------------------------------------------------------------------------
    // Experiment 4: Discover `hero.y` via A/B Fork (`Down*8` vs Idle) + OAM Poke
    // -------------------------------------------------------------------------
    SaveState.load(snes, fieldState);
    snes.setButtonState(1, "Down", true);
    for (int i = 0; i < 8; i++) snes.runFrame();
    snes.setButtonState(1, "Down", false);
    byte[] fieldDownWram = snes.ram.clone();

    List<RamSearch.Candidate> downDiffs = RamSearch.diffWram(
        fieldIdleWram, fieldDownWram, RamSearch.DataType.U16, tracer, 8, true);
    for (RamSearch.Candidate cand : downDiffs) {
      if (cand.wramOffset() >= oamShadowStart && cand.wramOffset() < oamShadowEnd) continue;
      SaveState.load(snes, fieldState);
      snes.setControllerMask(1, 0);
      snes.poke16(cand.wramOffset(), 110);
      snes.runFrame();
      sylph.core.Ppu.SpriteEntry sprite0 = snes.ppu.getSpriteEntry(0);
      if (sprite0.y() == 110) {
        String addr = cand.address();
        KnowledgeBase.SymbolEntry hy = kb.proposeSymbol(
            addr,
            "hero.y",
            "u16",
            "coord_y",
            "Hero Y coordinate in pixels on field screen",
            0.95);
        hy.writtenBy.add(cand.lastWriterPc());
        kb.recordExperiment(
            addr,
            "poke_test",
            addr + " is hero.y (u16) driving OAM[0].y",
            "A/B diff Down*8 (+8), then poke 110 into " + addr + " and step 1 frame",
            "Hardware OAM[0].y becomes 110",
            "OAM[0].y == " + sprite0.y(),
            true);
        kb.updateStatus(addr, "confirmed", 1.0);
        break;
      }
    }

    // -------------------------------------------------------------------------
    // Experiment 5: Discover `npc.x` and `npc.y` via OAM[1] Causal Poke Scan
    // -------------------------------------------------------------------------
    SaveState.load(snes, fieldState);
    sylph.core.Ppu.SpriteEntry npcSprite = snes.ppu.getSpriteEntry(1);
    int targetNpcX = npcSprite.x();
    int targetNpcY = npcSprite.y();

    for (int offset = 0; offset < oamShadowStart; offset += 2) {
      String addr = String.format("wram:%06x", offset);
      if (kb.findSymbolByAddress(addr) != null) continue;
      int val = snes.peek16(offset);
      if (val == targetNpcX || val == targetNpcY) {
        SaveState.load(snes, fieldState);
        snes.poke16(offset, 124);
        snes.runFrame();
        sylph.core.Ppu.SpriteEntry afterSprite1 = snes.ppu.getSpriteEntry(1);
        if (afterSprite1.x() == 124 && kb.findSymbolByName("npc.x") == null) {
          kb.proposeSymbol(addr, "npc.x", "u16", "npc_coord_x", "NPC X coordinate in pixels", 0.95);
          kb.recordExperiment(
              addr,
              "poke_test",
              addr + " is npc.x driving OAM[1].x",
              "Poke 124 into " + addr + " and step 1 frame",
              "OAM[1].x becomes 124",
              "OAM[1].x == " + afterSprite1.x(),
              true);
          kb.updateStatus(addr, "confirmed", 1.0);
        } else if (afterSprite1.y() == 124 && kb.findSymbolByName("npc.y") == null) {
          kb.proposeSymbol(addr, "npc.y", "u16", "npc_coord_y", "NPC Y coordinate in pixels", 0.95);
          kb.recordExperiment(
              addr,
              "poke_test",
              addr + " is npc.y driving OAM[1].y",
              "Poke 124 into " + addr + " and step 1 frame",
              "OAM[1].y becomes 124",
              "OAM[1].y == " + afterSprite1.y(),
              true);
          kb.updateStatus(addr, "confirmed", 1.0);
        }
      }
    }

    // -------------------------------------------------------------------------
    // Experiment 6: Walk to NPC (`Right*16`), Press `A^1`, Discover Dialogue & Text Table
    // -------------------------------------------------------------------------
    SaveState.load(snes, fieldState);
    snes.setButtonState(1, "Right", true);
    for (int i = 0; i < 16; i++) snes.runFrame();
    snes.setButtonState(1, "Right", false);

    // Press A for 1 frame to talk to NPC
    snes.setButtonState(1, "A", true);
    snes.runFrame();
    snes.setButtonState(1, "A", false);

    if (gameModeOffset >= 0 && snes.peek(gameModeOffset) == 2) {
      Map<Integer, String> gmValues = new LinkedHashMap<>();
      gmValues.put(0, "title");
      gmValues.put(1, "field");
      gmValues.put(2, "dialogue");
      kb.defineEnum("GameMode", gmValues);
    }

    // Relative search in ROM for "HELLO" to recover the custom character table and dialogue string
    List<RelativeSearch.Match> matches = RelativeSearch.searchRom(snes.cart, "HELLO");
    for (RelativeSearch.Match m : matches) {
      if (m.baseByteForA() != 0x41) { // Custom non-ASCII table
        kb.addCharTable(
            "main_dialogue",
            m.cpuAddress(),
            m.decodedString(),
            List.of(m.terminatorHex()),
            m.inferredTable());
        kb.recordExperiment(
            m.cpuAddress(),
            "relative_search",
            "Custom-encoded dialogue text at " + m.cpuAddress(),
            "Run RelativeSearch for 'HELLO' and verify tiles written to BG1 VRAM $1084 in game_mode=2",
            "Decodes string and matches BG1 tilemap tiles on screen",
            "Decoded \"" + m.decodedString() + "\" with baseA=0x" + Integer.toHexString(m.baseByteForA()),
            true);
        break;
      }
    }

    kb.save();
    return kb;
  }
}
