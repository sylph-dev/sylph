package sylph.core;

import java.util.Arrays;

/**
 * SNES Picture Processing Unit (PPU1 + PPU2).
 * Ported from LakeSnes ppu.c (MIT License), with direct 256x224 ARGB framebuffer output
 * and structured sprite/tilemap inspection helpers for sylph-agent.
 */
public final class Ppu {
  private static final int[][] LAYERS_PER_MODE = {
    {4, 0, 1, 4, 0, 1, 4, 2, 3, 4, 2, 3},
    {4, 0, 1, 4, 0, 1, 4, 2, 4, 2, 5, 5},
    {4, 0, 4, 1, 4, 0, 4, 1, 5, 5, 5, 5},
    {4, 0, 4, 1, 4, 0, 4, 1, 5, 5, 5, 5},
    {4, 0, 4, 1, 4, 0, 4, 1, 5, 5, 5, 5},
    {4, 0, 4, 1, 4, 0, 4, 1, 5, 5, 5, 5},
    {4, 0, 4, 4, 0, 4, 5, 5, 5, 5, 5, 5},
    {4, 4, 4, 0, 4, 5, 5, 5, 5, 5, 5, 5},
    {2, 4, 0, 1, 4, 0, 1, 4, 4, 2, 5, 5},
    {4, 4, 1, 4, 0, 4, 1, 5, 5, 5, 5, 5}
  };

  private static final int[][] PRIORITYS_PER_MODE = {
    {3, 1, 1, 2, 0, 0, 1, 1, 1, 0, 0, 0},
    {3, 1, 1, 2, 0, 0, 1, 1, 0, 0, 5, 5},
    {3, 1, 2, 1, 1, 0, 0, 0, 5, 5, 5, 5},
    {3, 1, 2, 1, 1, 0, 0, 0, 5, 5, 5, 5},
    {3, 1, 2, 1, 1, 0, 0, 0, 5, 5, 5, 5},
    {3, 1, 2, 1, 1, 0, 0, 0, 5, 5, 5, 5},
    {3, 1, 2, 1, 0, 0, 5, 5, 5, 5, 5, 5},
    {3, 2, 1, 0, 0, 5, 5, 5, 5, 5, 5, 5},
    {1, 3, 1, 1, 2, 0, 0, 1, 0, 0, 5, 5},
    {3, 2, 1, 1, 0, 0, 0, 5, 5, 5, 5, 5}
  };

  private static final int[] LAYER_COUNT_PER_MODE = {12, 10, 8, 8, 8, 8, 6, 5, 10, 7};

  private static final int[][] BIT_DEPTHS_PER_MODE = {
    {2, 2, 2, 2},
    {4, 4, 2, 5},
    {4, 4, 5, 5},
    {8, 4, 5, 5},
    {8, 2, 5, 5},
    {4, 2, 5, 5},
    {4, 5, 5, 5},
    {8, 5, 5, 5},
    {4, 4, 2, 5},
    {8, 7, 5, 5}
  };

  public static final int[][] SPRITE_SIZES = {
    {8, 16}, {8, 32}, {8, 64}, {16, 32},
    {16, 64}, {32, 64}, {16, 32}, {16, 32}
  };

  public static final class BgLayer {
    public int hScroll;
    public int vScroll;
    public boolean tilemapWider;
    public boolean tilemapHigher;
    public int tilemapAdr;
    public int tileAdr;
    public boolean bigTiles;
    public boolean mosaicEnabled;
  }

  public static final class Layer {
    public boolean mainScreenEnabled;
    public boolean subScreenEnabled;
    public boolean mainScreenWindowed;
    public boolean subScreenWindowed;
  }

  public static final class WindowLayer {
    public boolean window1enabled;
    public boolean window2enabled;
    public boolean window1inversed;
    public boolean window2inversed;
    public int maskLogic;
  }

  private final Snes snes;

  // VRAM (32K words = 64KB)
  public final int[] vram = new int[0x8000];
  public int vramPointer;
  public boolean vramIncrementOnHigh;
  public int vramIncrement;
  public int vramRemapMode;
  public int vramReadBuffer;

  // CGRAM (256 words = 512B)
  public final int[] cgram = new int[0x100];
  public int cgramPointer;
  public boolean cgramSecondWrite;
  public int cgramBuffer;

  // OAM (256 words + 32 bytes high OAM = 544B)
  public final int[] oam = new int[0x100];
  public final int[] highOam = new int[0x20];
  public int oamAdr;
  public int oamAdrWritten;
  public boolean oamInHigh;
  public boolean oamInHighWritten;
  public boolean oamSecondWrite;
  public int oamBuffer;

  // Sprites
  public boolean objPriority;
  public int objTileAdr1;
  public int objTileAdr2;
  public int objSize;
  public final int[] objPixelBuffer = new int[256];
  public final int[] objPriorityBuffer = new int[256];
  public boolean timeOver;
  public boolean rangeOver;
  public boolean objInterlace;

  // Background layers
  public final BgLayer[] bgLayer = new BgLayer[4];
  public int scrollPrev;
  public int scrollPrev2;
  public int mosaicSize;
  public int mosaicStartLine;

  // Screen layers (0-3 = BG1-4, 4 = OBJ)
  public final Layer[] layer = new Layer[5];

  // Mode 7
  public final short[] m7matrix = new short[8];
  public int m7prev;
  public boolean m7largeField;
  public boolean m7charFill;
  public boolean m7xFlip;
  public boolean m7yFlip;
  public boolean m7extBg;
  public int m7startX;
  public int m7startY;

  // Windows
  public final WindowLayer[] windowLayer = new WindowLayer[6];
  public int window1left;
  public int window1right;
  public int window2left;
  public int window2right;

  // Color math
  public int clipMode;
  public int preventMathMode;
  public boolean addSubscreen;
  public boolean subtractColor;
  public boolean halfColor;
  public final boolean[] mathEnabled = new boolean[6];
  public int fixedColorR;
  public int fixedColorG;
  public int fixedColorB;

  // Settings
  public boolean forcedBlank;
  public int brightness;
  public int mode;
  public boolean bg3priority;
  public boolean evenFrame;
  public boolean pseudoHires;
  public boolean overscan;
  public boolean frameOverscan;
  public boolean interlace;
  public boolean frameInterlace;
  public boolean directColor;

  // Latching
  public int hCount;
  public int vCount;
  public boolean hCountSecond;
  public boolean vCountSecond;
  public boolean countersLatched;
  public int ppu1openBus;
  public int ppu2openBus;

  // 256x224 standard resolution ARGB (0xFFRRGGBB) framebuffer for fast screenshot & web viewer
  public final int[] argbFrameBuffer = new int[256 * 224];
  private final int[] rgbScratch = new int[6];
  private final int[] foundSpritesScratch = new int[32];

  /**
   * Turbo / fast-forward switch. When {@code false}, {@link #runLine} skips per-pixel composition
   * (≈60% of emulation time) but still evaluates sprite range/time-over limits ($213E), so the
   * emulated machine state stays bit-identical; only {@link #argbFrameBuffer} is left stale.
   * Callers (AgentSession) set it per frame and restore it to {@code true} afterwards.
   */
  public boolean renderEnabled = true;

  public Ppu(Snes snes) {
    this.snes = snes;
    for (int i = 0; i < 4; i++) {
      bgLayer[i] = new BgLayer();
    }
    for (int i = 0; i < 5; i++) {
      layer[i] = new Layer();
    }
    for (int i = 0; i < 6; i++) {
      windowLayer[i] = new WindowLayer();
    }
  }

  public void reset() {
    Arrays.fill(vram, 0);
    vramPointer = 0;
    vramIncrementOnHigh = false;
    vramIncrement = 1;
    vramRemapMode = 0;
    vramReadBuffer = 0;

    Arrays.fill(cgram, 0);
    cgramPointer = 0;
    cgramSecondWrite = false;
    cgramBuffer = 0;

    Arrays.fill(oam, 0);
    Arrays.fill(highOam, 0);
    oamAdr = 0;
    oamAdrWritten = 0;
    oamInHigh = false;
    oamInHighWritten = false;
    oamSecondWrite = false;
    oamBuffer = 0;

    objPriority = false;
    objTileAdr1 = 0;
    objTileAdr2 = 0;
    objSize = 0;
    Arrays.fill(objPixelBuffer, 0);
    Arrays.fill(objPriorityBuffer, 0);
    timeOver = false;
    rangeOver = false;
    objInterlace = false;

    for (int i = 0; i < 4; i++) {
      BgLayer bg = bgLayer[i];
      bg.hScroll = 0;
      bg.vScroll = 0;
      bg.tilemapWider = false;
      bg.tilemapHigher = false;
      bg.tilemapAdr = 0;
      bg.tileAdr = 0;
      bg.bigTiles = false;
      bg.mosaicEnabled = false;
    }
    scrollPrev = 0;
    scrollPrev2 = 0;
    mosaicSize = 1;
    mosaicStartLine = 1;

    for (int i = 0; i < 5; i++) {
      Layer l = layer[i];
      l.mainScreenEnabled = false;
      l.subScreenEnabled = false;
      l.mainScreenWindowed = false;
      l.subScreenWindowed = false;
    }

    Arrays.fill(m7matrix, (short) 0);
    m7prev = 0;
    m7largeField = false;
    m7charFill = false;
    m7xFlip = false;
    m7yFlip = false;
    m7extBg = false;
    m7startX = 0;
    m7startY = 0;

    for (int i = 0; i < 6; i++) {
      WindowLayer wl = windowLayer[i];
      wl.window1enabled = false;
      wl.window2enabled = false;
      wl.window1inversed = false;
      wl.window2inversed = false;
      wl.maskLogic = 0;
    }
    window1left = 0;
    window1right = 0;
    window2left = 0;
    window2right = 0;

    clipMode = 0;
    preventMathMode = 0;
    addSubscreen = false;
    subtractColor = false;
    halfColor = false;
    Arrays.fill(mathEnabled, false);
    fixedColorR = 0;
    fixedColorG = 0;
    fixedColorB = 0;

    forcedBlank = true;
    brightness = 0;
    mode = 0;
    bg3priority = false;
    evenFrame = false;
    pseudoHires = false;
    overscan = false;
    frameOverscan = false;
    interlace = false;
    frameInterlace = false;
    directColor = false;

    hCount = 0;
    vCount = 0;
    hCountSecond = false;
    vCountSecond = false;
    countersLatched = false;
    ppu1openBus = 0;
    ppu2openBus = 0;

    Arrays.fill(argbFrameBuffer, 0xFF000000);
  }

  public boolean checkOverscan() {
    frameOverscan = overscan;
    return frameOverscan;
  }

  public void handleVblank() {
    if (!forcedBlank) {
      oamAdr = oamAdrWritten;
      oamInHigh = oamInHighWritten;
      oamSecondWrite = false;
    }
    frameInterlace = interlace;
  }

  public void handleFrameStart() {
    mosaicStartLine = 1;
    rangeOver = false;
    timeOver = false;
    evenFrame = !evenFrame;
  }

  public void runLine(int line) {
    if (!renderEnabled) {
      // Turbo: keep hardware-visible side effects (STAT77 range/time-over flags, mode-7 latch math)
      // exact, skip the 256-pixel composition loop.
      if (!forcedBlank) {
        evaluateSpriteLimits(line - 1);
      }
      if (mode == 7) {
        calculateMode7Starts(line);
      }
      return;
    }
    Arrays.fill(objPixelBuffer, 0);
    if (!forcedBlank) {
      evaluateSprites(line - 1);
    }
    if (mode == 7) {
      calculateMode7Starts(line);
    }
    for (int x = 0; x < 256; x++) {
      handlePixel(x, line);
    }
  }

  /**
   * Flags-only twin of {@link #evaluateSprites}: identical range-over (&gt;32 sprites) and
   * time-over (&gt;34 tiles) accounting, without decoding any sprite pixels.
   */
  private void evaluateSpriteLimits(int line) {
    int index = objPriority ? (oamAdr & 0xfe) : 0;
    int spritesFound = 0;
    int tilesFound = 0;
    int[] foundSprites = foundSpritesScratch;
    for (int i = 0; i < 128; i++) {
      int y = (oam[index] >>> 8) & 0xff;
      int row = (line - y) & 0xff;
      int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
      int spriteHeight = objInterlace ? spriteSize / 2 : spriteSize;
      if (row < spriteHeight) {
        int x = oam[index] & 0xff;
        x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
        if (x > 255) {
          x -= 512;
        }
        if (x > -spriteSize) {
          spritesFound++;
          if (spritesFound > 32) {
            rangeOver = true;
            spritesFound = 32;
            break;
          }
          foundSprites[spritesFound - 1] = index;
        }
      }
      index = (index + 2) & 0xff;
    }
    for (int i = spritesFound; i > 0; i--) {
      index = foundSprites[i - 1];
      int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
      int x = oam[index] & 0xff;
      x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
      if (x > 255) {
        x -= 512;
      }
      if (x > -spriteSize) {
        for (int col = 0; col < spriteSize; col += 8) {
          if (col + x > -8 && col + x < 256) {
            tilesFound++;
            if (tilesFound > 34) {
              timeOver = true;
              break;
            }
          }
        }
        if (tilesFound > 34) {
          break;
        }
      }
    }
  }

  private void handlePixel(int x, int y) {
    int r = 0;
    int g = 0;
    int b = 0;
    int r2 = 0;
    int g2 = 0;
    int b2 = 0;
    if (!forcedBlank) {
      int mainLayer = getPixel(x, y, false, 0);
      r = rgbScratch[0];
      g = rgbScratch[1];
      b = rgbScratch[2];
      boolean colorWindowState = getWindowState(5, x);
      boolean clipped =
          clipMode == 3
              || (clipMode == 2 && colorWindowState)
              || (clipMode == 1 && !colorWindowState);
      if (clipped) {
        r = 0;
        g = 0;
        b = 0;
      }
      int secondLayer = 5;
      boolean math =
          mainLayer < 6
              && mathEnabled[mainLayer]
              && !(preventMathMode == 3
                  || (preventMathMode == 2 && colorWindowState)
                  || (preventMathMode == 1 && !colorWindowState));
      if ((math && addSubscreen) || pseudoHires || mode == 5 || mode == 6) {
        secondLayer = getPixel(x, y, true, 3);
        r2 = rgbScratch[3];
        g2 = rgbScratch[4];
        b2 = rgbScratch[5];
      }
      if (math) {
        if (subtractColor) {
          r -= (addSubscreen && secondLayer != 5) ? r2 : fixedColorR;
          g -= (addSubscreen && secondLayer != 5) ? g2 : fixedColorG;
          b -= (addSubscreen && secondLayer != 5) ? b2 : fixedColorB;
        } else {
          r += (addSubscreen && secondLayer != 5) ? r2 : fixedColorR;
          g += (addSubscreen && secondLayer != 5) ? g2 : fixedColorG;
          b += (addSubscreen && secondLayer != 5) ? b2 : fixedColorB;
        }
        // SNES PPU suppresses CGADSUB half-color division when CGWSEL clipped main screen to black.
        if (halfColor && !clipped && (secondLayer != 5 || !addSubscreen)) {
          r >>= 1;
          g >>= 1;
          b >>= 1;
        }
        if (r > 31) r = 31;
        if (g > 31) g = 31;
        if (b > 31) b = 31;
        if (r < 0) r = 0;
        if (g < 0) g = 0;
        if (b < 0) b = 0;
      }
    }
    int row = y - 1;
    if (row >= 0 && row < 224) {
      int r5 = (r * brightness) / 15;
      int g5 = (g * brightness) / 15;
      int b5 = (b * brightness) / 15;
      int r8 = (r5 << 3) | (r5 >>> 2);
      int g8 = (g5 << 3) | (g5 >>> 2);
      int b8 = (b5 << 3) | (b5 >>> 2);
      argbFrameBuffer[row * 256 + x] = 0xFF000000 | (r8 << 16) | (g8 << 8) | b8;
    }
  }

  private int getPixel(int x, int y, boolean sub, int scratchBase) {
    int actMode = (mode == 1 && bg3priority) ? 8 : mode;
    actMode = (mode == 7 && m7extBg) ? 9 : actMode;
    int matchedLayer = 5;
    int pixel = 0;
    int count = LAYER_COUNT_PER_MODE[actMode];
    for (int i = 0; i < count; i++) {
      int curLayer = LAYERS_PER_MODE[actMode][i];
      int curPriority = PRIORITYS_PER_MODE[actMode][i];
      boolean layerActive;
      if (!sub) {
        layerActive =
            layer[curLayer].mainScreenEnabled
                && (!layer[curLayer].mainScreenWindowed || !getWindowState(curLayer, x));
      } else {
        layerActive =
            layer[curLayer].subScreenEnabled
                && (!layer[curLayer].subScreenWindowed || !getWindowState(curLayer, x));
      }
      if (layerActive) {
        if (curLayer < 4) {
          int lx = x;
          int ly = y;
          if (bgLayer[curLayer].mosaicEnabled && mosaicSize > 1) {
            lx -= lx % mosaicSize;
            ly -= (ly - mosaicStartLine) % mosaicSize;
          }
          if (mode == 7) {
            pixel = getPixelForMode7(lx, curLayer, curPriority != 0);
          } else {
            lx += bgLayer[curLayer].hScroll;
            if (mode == 5 || mode == 6) {
              lx *= 2;
              lx += (sub || bgLayer[curLayer].mosaicEnabled) ? 0 : 1;
              if (interlace) {
                ly *= 2;
                ly += (evenFrame || bgLayer[curLayer].mosaicEnabled) ? 0 : 1;
              }
            }
            ly += bgLayer[curLayer].vScroll;
            if (mode == 2 || mode == 4 || mode == 6) {
              int[] opt = handleOPT(curLayer, lx, ly);
              lx = opt[0];
              ly = opt[1];
            }
            pixel = getPixelForBgLayer(lx & 0x3ff, ly & 0x3ff, curLayer, curPriority != 0);
          }
        } else {
          pixel = 0;
          if (objPriorityBuffer[x] == curPriority) {
            pixel = objPixelBuffer[x];
          }
        }
      }
      if (pixel > 0) {
        matchedLayer = curLayer;
        break;
      }
    }
    int r;
    int g;
    int b;
    if (directColor && matchedLayer < 4 && BIT_DEPTHS_PER_MODE[actMode][matchedLayer] == 8) {
      r = ((pixel & 0x7) << 2) | ((pixel & 0x100) >>> 7);
      g = ((pixel & 0x38) >>> 1) | ((pixel & 0x200) >>> 8);
      b = ((pixel & 0xc0) >>> 3) | ((pixel & 0x400) >>> 8);
    } else {
      int color = cgram[pixel & 0xff];
      r = color & 0x1f;
      g = (color >>> 5) & 0x1f;
      b = (color >>> 10) & 0x1f;
    }
    rgbScratch[scratchBase] = r;
    rgbScratch[scratchBase + 1] = g;
    rgbScratch[scratchBase + 2] = b;
    if (matchedLayer == 4 && pixel < 0xc0) {
      matchedLayer = 6;
    }
    return matchedLayer;
  }

  private int[] handleOPT(int layerIdx, int lx, int ly) {
    int x = lx;
    int y = ly;
    int column;
    if (mode == 6) {
      column = ((x - (x & 0xf)) - ((bgLayer[layerIdx].hScroll * 2) & 0xfff0)) >> 4;
    } else {
      column = ((x - (x & 0x7)) - (bgLayer[layerIdx].hScroll & 0xfff8)) >> 3;
    }
    if (column > 0) {
      int valid = layerIdx == 0 ? 0x2000 : 0x4000;
      int hOffset = getOffsetValue(column - 1, 0);
      int vOffset = 0;
      if (mode == 4) {
        if ((hOffset & 0x8000) != 0) {
          vOffset = hOffset;
          hOffset = 0;
        }
      } else {
        vOffset = getOffsetValue(column - 1, 1);
      }
      if (mode == 6) {
        if ((hOffset & valid) != 0) {
          lx = (((hOffset & 0x3f8) + (column * 8)) * 2) | (x & 0xf);
        }
      } else {
        if ((hOffset & valid) != 0) {
          lx = ((hOffset & 0x3f8) + (column * 8)) | (x & 0x7);
        }
      }
      if ((vOffset & valid) != 0) {
        ly = (vOffset & 0x3ff) + (y - bgLayer[layerIdx].vScroll);
      }
    }
    return new int[] {lx, ly};
  }

  private int getOffsetValue(int col, int row) {
    int x = col * 8 + bgLayer[2].hScroll;
    int y = row * 8 + bgLayer[2].vScroll;
    int tileBits = bgLayer[2].bigTiles ? 4 : 3;
    int tileHighBit = bgLayer[2].bigTiles ? 0x200 : 0x100;
    int tilemapAdr =
        bgLayer[2].tilemapAdr + (((y >> tileBits) & 0x1f) << 5 | ((x >> tileBits) & 0x1f));
    if ((x & tileHighBit) != 0 && bgLayer[2].tilemapWider) {
      tilemapAdr += 0x400;
    }
    if ((y & tileHighBit) != 0 && bgLayer[2].tilemapHigher) {
      tilemapAdr += bgLayer[2].tilemapWider ? 0x800 : 0x400;
    }
    return vram[tilemapAdr & 0x7fff];
  }

  private int getPixelForBgLayer(int x, int y, int layerIdx, boolean priority) {
    BgLayer bg = bgLayer[layerIdx];
    boolean wideTiles = bg.bigTiles || mode == 5 || mode == 6;
    int tileBitsX = wideTiles ? 4 : 3;
    int tileHighBitX = wideTiles ? 0x200 : 0x100;
    int tileBitsY = bg.bigTiles ? 4 : 3;
    int tileHighBitY = bg.bigTiles ? 0x200 : 0x100;
    int tilemapAdr = bg.tilemapAdr + (((y >> tileBitsY) & 0x1f) << 5 | ((x >> tileBitsX) & 0x1f));
    if ((x & tileHighBitX) != 0 && bg.tilemapWider) {
      tilemapAdr += 0x400;
    }
    if ((y & tileHighBitY) != 0 && bg.tilemapHigher) {
      tilemapAdr += bg.tilemapWider ? 0x800 : 0x400;
    }
    int tile = vram[tilemapAdr & 0x7fff];
    if (((tile & 0x2000) != 0) != priority) {
      return 0;
    }
    int paletteNum = (tile & 0x1c00) >>> 10;
    int row = (tile & 0x8000) != 0 ? 7 - (y & 0x7) : (y & 0x7);
    int col = (tile & 0x4000) != 0 ? (x & 0x7) : 7 - (x & 0x7);
    int tileNum = tile & 0x3ff;
    if (wideTiles) {
      if (((x & 8) != 0) ^ ((tile & 0x4000) != 0)) {
        tileNum += 1;
      }
    }
    if (bg.bigTiles) {
      if (((y & 8) != 0) ^ ((tile & 0x8000) != 0)) {
        tileNum += 0x10;
      }
    }
    int bitDepth = BIT_DEPTHS_PER_MODE[mode][layerIdx];
    if (mode == 0) {
      paletteNum += 8 * layerIdx;
    }
    int paletteSize = 4;
    int plane1 = vram[(bg.tileAdr + ((tileNum & 0x3ff) * 4 * bitDepth) + row) & 0x7fff];
    int pixel = (plane1 >>> col) & 1;
    pixel |= ((plane1 >>> (8 + col)) & 1) << 1;
    if (bitDepth > 2) {
      paletteSize = 16;
      int plane2 = vram[(bg.tileAdr + ((tileNum & 0x3ff) * 4 * bitDepth) + 8 + row) & 0x7fff];
      pixel |= ((plane2 >>> col) & 1) << 2;
      pixel |= ((plane2 >>> (8 + col)) & 1) << 3;
    }
    if (bitDepth > 4) {
      paletteSize = 256;
      int plane3 = vram[(bg.tileAdr + ((tileNum & 0x3ff) * 4 * bitDepth) + 16 + row) & 0x7fff];
      pixel |= ((plane3 >>> col) & 1) << 4;
      pixel |= ((plane3 >>> (8 + col)) & 1) << 5;
      int plane4 = vram[(bg.tileAdr + ((tileNum & 0x3ff) * 4 * bitDepth) + 24 + row) & 0x7fff];
      pixel |= ((plane4 >>> col) & 1) << 6;
      pixel |= ((plane4 >>> (8 + col)) & 1) << 7;
    }
    return pixel == 0 ? 0 : paletteSize * paletteNum + pixel;
  }

  private void calculateMode7Starts(int y) {
    int hScroll = ((short) (m7matrix[6] << 3)) >> 3;
    int vScroll = ((short) (m7matrix[7] << 3)) >> 3;
    int xCenter = ((short) (m7matrix[4] << 3)) >> 3;
    int yCenter = ((short) (m7matrix[5] << 3)) >> 3;
    int clippedH = hScroll - xCenter;
    int clippedV = vScroll - yCenter;
    clippedH = (clippedH & 0x2000) != 0 ? (clippedH | ~1023) : (clippedH & 1023);
    clippedV = (clippedV & 0x2000) != 0 ? (clippedV | ~1023) : (clippedV & 1023);
    if (bgLayer[0].mosaicEnabled && mosaicSize > 1) {
      y -= (y - mosaicStartLine) % mosaicSize;
    }
    int ry = (m7yFlip ? 255 - y : y) & 0xff;
    m7startX =
        ((m7matrix[0] * clippedH) & ~63)
            + ((m7matrix[1] * ry) & ~63)
            + ((m7matrix[1] * clippedV) & ~63)
            + (xCenter << 8);
    m7startY =
        ((m7matrix[2] * clippedH) & ~63)
            + ((m7matrix[3] * ry) & ~63)
            + ((m7matrix[3] * clippedV) & ~63)
            + (yCenter << 8);
  }

  private int getPixelForMode7(int x, int layerIdx, boolean priority) {
    int rx = (m7xFlip ? 255 - x : x) & 0xff;
    int xPos = (m7startX + m7matrix[0] * rx) >> 8;
    int yPos = (m7startY + m7matrix[2] * rx) >> 8;
    boolean outsideMap = xPos < 0 || xPos >= 1024 || yPos < 0 || yPos >= 1024;
    xPos &= 0x3ff;
    yPos &= 0x3ff;
    if (!m7largeField) {
      outsideMap = false;
    }
    int tile = outsideMap ? 0 : vram[(yPos >> 3) * 128 + (xPos >> 3)] & 0xff;
    int pixel =
        (outsideMap && !m7charFill)
            ? 0
            : (vram[tile * 64 + (yPos & 7) * 8 + (xPos & 7)] >>> 8) & 0xff;
    if (layerIdx == 1) {
      if (((pixel & 0x80) != 0) != priority) {
        return 0;
      }
      return pixel & 0x7f;
    }
    return pixel;
  }

  private boolean getWindowState(int layerIdx, int x) {
    WindowLayer wl = windowLayer[layerIdx];
    if (!wl.window1enabled && !wl.window2enabled) {
      return false;
    }
    if (wl.window1enabled && !wl.window2enabled) {
      boolean test = x >= window1left && x <= window1right;
      return wl.window1inversed ? !test : test;
    }
    if (!wl.window1enabled && wl.window2enabled) {
      boolean test = x >= window2left && x <= window2right;
      return wl.window2inversed ? !test : test;
    }
    boolean test1 = x >= window1left && x <= window1right;
    boolean test2 = x >= window2left && x <= window2right;
    if (wl.window1inversed) test1 = !test1;
    if (wl.window2inversed) test2 = !test2;
    return switch (wl.maskLogic) {
      case 0 -> test1 || test2;
      case 1 -> test1 && test2;
      case 2 -> test1 != test2;
      case 3 -> test1 == test2;
      default -> false;
    };
  }

  private void evaluateSprites(int line) {
    int index = objPriority ? (oamAdr & 0xfe) : 0;
    int spritesFound = 0;
    int tilesFound = 0;
    int[] foundSprites = new int[32];
    for (int i = 0; i < 128; i++) {
      int y = (oam[index] >>> 8) & 0xff;
      int row = (line - y) & 0xff;
      int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
      int spriteHeight = objInterlace ? spriteSize / 2 : spriteSize;
      if (row < spriteHeight) {
        int x = oam[index] & 0xff;
        x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
        if (x > 255) {
          x -= 512;
        }
        if (x > -spriteSize) {
          spritesFound++;
          if (spritesFound > 32) {
            rangeOver = true;
            spritesFound = 32;
            break;
          }
          foundSprites[spritesFound - 1] = index;
        }
      }
      index = (index + 2) & 0xff;
    }
    for (int i = spritesFound; i > 0; i--) {
      index = foundSprites[i - 1];
      int y = (oam[index] >>> 8) & 0xff;
      int row = (line - y) & 0xff;
      int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
      int x = oam[index] & 0xff;
      x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
      if (x > 255) {
        x -= 512;
      }
      if (x > -spriteSize) {
        if (objInterlace) {
          row = row * 2 + (evenFrame ? 0 : 1);
        }
        int attrWord = oam[index + 1];
        int tile = attrWord & 0xff;
        int palette = (attrWord & 0xe00) >>> 9;
        boolean hFlipped = (attrWord & 0x4000) != 0;
        if ((attrWord & 0x8000) != 0) {
          row = spriteSize - 1 - row;
        }
        for (int col = 0; col < spriteSize; col += 8) {
          if (col + x > -8 && col + x < 256) {
            tilesFound++;
            if (tilesFound > 34) {
              timeOver = true;
              break;
            }
            int usedCol = hFlipped ? spriteSize - 1 - col : col;
            int usedTile =
                ((((tile >>> 4) + (row / 8)) << 4) | (((tile & 0xf) + (usedCol / 8)) & 0xf))
                    & 0xff;
            int objAdr = (attrWord & 0x100) != 0 ? objTileAdr2 : objTileAdr1;
            int plane1 = vram[(objAdr + usedTile * 16 + (row & 0x7)) & 0x7fff];
            int plane2 = vram[(objAdr + usedTile * 16 + 8 + (row & 0x7)) & 0x7fff];
            for (int px = 0; px < 8; px++) {
              int shift = hFlipped ? px : 7 - px;
              int pixel = (plane1 >>> shift) & 1;
              pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
              pixel |= ((plane2 >>> shift) & 1) << 2;
              pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
              int screenCol = col + x + px;
              if (pixel > 0 && screenCol >= 0 && screenCol < 256) {
                objPixelBuffer[screenCol] = 0x80 + 16 * palette + pixel;
                objPriorityBuffer[screenCol] = (attrWord & 0x3000) >>> 12;
              }
            }
          }
        }
        if (tilesFound > 34) {
          break;
        }
      }
    }
  }

  private int getVramRemap() {
    int adr = vramPointer & 0xffff;
    return switch (vramRemapMode) {
      case 0 -> adr;
      case 1 -> (adr & 0xff00) | ((adr & 0xe0) >>> 5) | ((adr & 0x1f) << 3);
      case 2 -> (adr & 0xfe00) | ((adr & 0x1c0) >>> 6) | ((adr & 0x3f) << 3);
      case 3 -> (adr & 0xfc00) | ((adr & 0x380) >>> 7) | ((adr & 0x7f) << 3);
      default -> adr;
    };
  }

  public int read(int adr) {
    adr &= 0xff;
    switch (adr) {
      case 0x04,
          0x14,
          0x24,
          0x05,
          0x15,
          0x25,
          0x06,
          0x16,
          0x26,
          0x08,
          0x18,
          0x28,
          0x09,
          0x19,
          0x29,
          0x0a,
          0x1a,
          0x2a -> {
        return ppu1openBus;
      }
      case 0x34, 0x35, 0x36 -> {
        int result = m7matrix[0] * (m7matrix[1] >> 8);
        ppu1openBus = (result >>> (8 * (adr - 0x34))) & 0xff;
        return ppu1openBus;
      }
      case 0x37 -> {
        hCount = snes.hPos / 4;
        vCount = snes.vPos;
        countersLatched = true;
        return snes.openBus;
      }
      case 0x38 -> {
        int ret;
        if (oamInHigh) {
          ret = highOam[((oamAdr & 0xf) << 1) | (oamSecondWrite ? 1 : 0)];
          if (oamSecondWrite) {
            oamAdr = (oamAdr + 1) & 0xff;
            if (oamAdr == 0) {
              oamInHigh = false;
            }
          }
        } else {
          if (!oamSecondWrite) {
            ret = oam[oamAdr] & 0xff;
          } else {
            ret = (oam[oamAdr] >>> 8) & 0xff;
            oamAdr = (oamAdr + 1) & 0xff;
            if (oamAdr == 0) {
              oamInHigh = true;
            }
          }
        }
        oamSecondWrite = !oamSecondWrite;
        ppu1openBus = ret;
        return ret;
      }
      case 0x39 -> {
        int val = vramReadBuffer;
        if (!vramIncrementOnHigh) {
          vramReadBuffer = vram[getVramRemap() & 0x7fff];
          vramPointer = (vramPointer + vramIncrement) & 0xffff;
        }
        ppu1openBus = val & 0xff;
        return ppu1openBus;
      }
      case 0x3a -> {
        int val = vramReadBuffer;
        if (vramIncrementOnHigh) {
          vramReadBuffer = vram[getVramRemap() & 0x7fff];
          vramPointer = (vramPointer + vramIncrement) & 0xffff;
        }
        ppu1openBus = (val >>> 8) & 0xff;
        return ppu1openBus;
      }
      case 0x3b -> {
        int ret;
        if (!cgramSecondWrite) {
          ret = cgram[cgramPointer] & 0xff;
        } else {
          ret = ((cgram[cgramPointer] >>> 8) & 0x7f) | (ppu2openBus & 0x80);
          cgramPointer = (cgramPointer + 1) & 0xff;
        }
        cgramSecondWrite = !cgramSecondWrite;
        ppu2openBus = ret;
        return ret;
      }
      case 0x3c -> {
        int val;
        if (hCountSecond) {
          val = ((hCount >>> 8) & 1) | (ppu2openBus & 0xfe);
        } else {
          val = hCount & 0xff;
        }
        hCountSecond = !hCountSecond;
        ppu2openBus = val;
        return val;
      }
      case 0x3d -> {
        int val;
        if (vCountSecond) {
          val = ((vCount >>> 8) & 1) | (ppu2openBus & 0xfe);
        } else {
          val = vCount & 0xff;
        }
        vCountSecond = !vCountSecond;
        ppu2openBus = val;
        return val;
      }
      case 0x3e -> {
        int val = 0x1;
        val |= ppu1openBus & 0x10;
        if (rangeOver) val |= 1 << 6;
        if (timeOver) val |= 1 << 7;
        ppu1openBus = val;
        return val;
      }
      case 0x3f -> {
        int val = 0x3;
        if (snes.palTiming) val |= 1 << 4;
        val |= ppu2openBus & 0x20;
        if (countersLatched) val |= 1 << 6;
        if (evenFrame) val |= 1 << 7;
        countersLatched = false;
        hCountSecond = false;
        vCountSecond = false;
        ppu2openBus = val;
        return val;
      }
      default -> {
        return snes.openBus;
      }
    }
  }

  public void write(int adr, int val) {
    adr &= 0xff;
    val &= 0xff;
    switch (adr) {
      case 0x00 -> {
        int oldBrightness = brightness;
        int newBrightness = val & 0xf;
        boolean newForcedBlank = (val & 0x80) != 0;
        brightness = newBrightness;
        forcedBlank = newForcedBlank;
        if (snes.debugHooks != null && oldBrightness != newBrightness) {
          snes.debugHooks.onBrightnessChange(
              oldBrightness, newBrightness, newForcedBlank, snes.frames);
        }
      }
      case 0x01 -> {
        objSize = val >>> 5;
        objTileAdr1 = (val & 7) << 13;
        objTileAdr2 = (objTileAdr1 + (((val & 0x18) + 8) << 9)) & 0xffff;
      }
      case 0x02 -> {
        oamAdr = val;
        oamAdrWritten = oamAdr;
        oamInHigh = oamInHighWritten;
        oamSecondWrite = false;
      }
      case 0x03 -> {
        objPriority = (val & 0x80) != 0;
        oamInHigh = (val & 1) != 0;
        oamInHighWritten = oamInHigh;
        oamAdr = oamAdrWritten;
        oamSecondWrite = false;
      }
      case 0x04 -> {
        if (oamInHigh) {
          highOam[((oamAdr & 0xf) << 1) | (oamSecondWrite ? 1 : 0)] = val;
          if (oamSecondWrite) {
            oamAdr = (oamAdr + 1) & 0xff;
            if (oamAdr == 0) {
              oamInHigh = false;
            }
          }
        } else {
          if (!oamSecondWrite) {
            oamBuffer = val;
          } else {
            oam[oamAdr] = (val << 8) | oamBuffer;
            oamAdr = (oamAdr + 1) & 0xff;
            if (oamAdr == 0) {
              oamInHigh = true;
            }
          }
        }
        oamSecondWrite = !oamSecondWrite;
      }
      case 0x05 -> {
        int oldMode = mode;
        mode = val & 0x7;
        bg3priority = (val & 0x8) != 0;
        bgLayer[0].bigTiles = (val & 0x10) != 0;
        bgLayer[1].bigTiles = (val & 0x20) != 0;
        bgLayer[2].bigTiles = (val & 0x40) != 0;
        bgLayer[3].bigTiles = (val & 0x80) != 0;
        if (snes.debugHooks != null && oldMode != mode) {
          snes.debugHooks.onPpuModeChange(oldMode, mode, snes.frames, snes.vPos);
        }
      }
      case 0x06 -> {
        bgLayer[0].mosaicEnabled = (val & 0x1) != 0;
        bgLayer[1].mosaicEnabled = (val & 0x2) != 0;
        bgLayer[2].mosaicEnabled = (val & 0x4) != 0;
        bgLayer[3].mosaicEnabled = (val & 0x8) != 0;
        mosaicSize = (val >>> 4) + 1;
        mosaicStartLine = snes.vPos & 0xff;
      }
      case 0x07, 0x08, 0x09, 0x0a -> {
        BgLayer bg = bgLayer[adr - 7];
        bg.tilemapWider = (val & 0x1) != 0;
        bg.tilemapHigher = (val & 0x2) != 0;
        bg.tilemapAdr = (val & 0xfc) << 8;
      }
      case 0x0b -> {
        bgLayer[0].tileAdr = (val & 0xf) << 12;
        bgLayer[1].tileAdr = (val & 0xf0) << 8;
      }
      case 0x0c -> {
        bgLayer[2].tileAdr = (val & 0xf) << 12;
        bgLayer[3].tileAdr = (val & 0xf0) << 8;
      }
      case 0x0d -> {
        m7matrix[6] = (short) (((val << 8) | m7prev) & 0x1fff);
        m7prev = val;
        bgLayer[0].hScroll = ((val << 8) | (scrollPrev & 0xf8) | (scrollPrev2 & 0x7)) & 0x3ff;
        scrollPrev = val;
        scrollPrev2 = val;
      }
      case 0x0f, 0x11, 0x13 -> {
        bgLayer[(adr - 0xd) / 2].hScroll =
            ((val << 8) | (scrollPrev & 0xf8) | (scrollPrev2 & 0x7)) & 0x3ff;
        scrollPrev = val;
        scrollPrev2 = val;
      }
      case 0x0e -> {
        m7matrix[7] = (short) (((val << 8) | m7prev) & 0x1fff);
        m7prev = val;
        bgLayer[0].vScroll = ((val << 8) | scrollPrev) & 0x3ff;
        scrollPrev = val;
      }
      case 0x10, 0x12, 0x14 -> {
        bgLayer[(adr - 0xe) / 2].vScroll = ((val << 8) | scrollPrev) & 0x3ff;
        scrollPrev = val;
      }
      case 0x15 -> {
        if ((val & 3) == 0) {
          vramIncrement = 1;
        } else if ((val & 3) == 1) {
          vramIncrement = 32;
        } else {
          vramIncrement = 128;
        }
        vramRemapMode = (val & 0xc) >>> 2;
        vramIncrementOnHigh = (val & 0x80) != 0;
      }
      case 0x16 -> {
        vramPointer = (vramPointer & 0xff00) | val;
        vramReadBuffer = vram[getVramRemap() & 0x7fff];
      }
      case 0x17 -> {
        vramPointer = (vramPointer & 0x00ff) | (val << 8);
        vramReadBuffer = vram[getVramRemap() & 0x7fff];
      }
      case 0x18 -> {
        int vramAdr = getVramRemap() & 0x7fff;
        vram[vramAdr] = (vram[vramAdr] & 0xff00) | val;
        if (!vramIncrementOnHigh) {
          vramPointer = (vramPointer + vramIncrement) & 0xffff;
        }
      }
      case 0x19 -> {
        int vramAdr = getVramRemap() & 0x7fff;
        vram[vramAdr] = (vram[vramAdr] & 0x00ff) | (val << 8);
        if (vramIncrementOnHigh) {
          vramPointer = (vramPointer + vramIncrement) & 0xffff;
        }
      }
      case 0x1a -> {
        m7largeField = (val & 0x80) != 0;
        m7charFill = (val & 0x40) != 0;
        m7yFlip = (val & 0x2) != 0;
        m7xFlip = (val & 0x1) != 0;
      }
      case 0x1b, 0x1c, 0x1d, 0x1e -> {
        m7matrix[adr - 0x1b] = (short) ((val << 8) | m7prev);
        m7prev = val;
      }
      case 0x1f, 0x20 -> {
        m7matrix[adr - 0x1b] = (short) (((val << 8) | m7prev) & 0x1fff);
        m7prev = val;
      }
      case 0x21 -> {
        cgramPointer = val;
        cgramSecondWrite = false;
      }
      case 0x22 -> {
        if (!cgramSecondWrite) {
          cgramBuffer = val;
        } else {
          cgram[cgramPointer] = ((val << 8) | cgramBuffer) & 0x7fff;
          cgramPointer = (cgramPointer + 1) & 0xff;
        }
        cgramSecondWrite = !cgramSecondWrite;
      }
      case 0x23, 0x24, 0x25 -> {
        int base = (adr - 0x23) * 2;
        windowLayer[base].window1inversed = (val & 0x1) != 0;
        windowLayer[base].window1enabled = (val & 0x2) != 0;
        windowLayer[base].window2inversed = (val & 0x4) != 0;
        windowLayer[base].window2enabled = (val & 0x8) != 0;
        windowLayer[base + 1].window1inversed = (val & 0x10) != 0;
        windowLayer[base + 1].window1enabled = (val & 0x20) != 0;
        windowLayer[base + 1].window2inversed = (val & 0x40) != 0;
        windowLayer[base + 1].window2enabled = (val & 0x80) != 0;
      }
      case 0x26 -> window1left = val;
      case 0x27 -> window1right = val;
      case 0x28 -> window2left = val;
      case 0x29 -> window2right = val;
      case 0x2a -> {
        windowLayer[0].maskLogic = val & 0x3;
        windowLayer[1].maskLogic = (val >>> 2) & 0x3;
        windowLayer[2].maskLogic = (val >>> 4) & 0x3;
        windowLayer[3].maskLogic = (val >>> 6) & 0x3;
      }
      case 0x2b -> {
        windowLayer[4].maskLogic = val & 0x3;
        windowLayer[5].maskLogic = (val >>> 2) & 0x3;
      }
      case 0x2c -> {
        layer[0].mainScreenEnabled = (val & 0x1) != 0;
        layer[1].mainScreenEnabled = (val & 0x2) != 0;
        layer[2].mainScreenEnabled = (val & 0x4) != 0;
        layer[3].mainScreenEnabled = (val & 0x8) != 0;
        layer[4].mainScreenEnabled = (val & 0x10) != 0;
      }
      case 0x2d -> {
        layer[0].subScreenEnabled = (val & 0x1) != 0;
        layer[1].subScreenEnabled = (val & 0x2) != 0;
        layer[2].subScreenEnabled = (val & 0x4) != 0;
        layer[3].subScreenEnabled = (val & 0x8) != 0;
        layer[4].subScreenEnabled = (val & 0x10) != 0;
      }
      case 0x2e -> {
        layer[0].mainScreenWindowed = (val & 0x1) != 0;
        layer[1].mainScreenWindowed = (val & 0x2) != 0;
        layer[2].mainScreenWindowed = (val & 0x4) != 0;
        layer[3].mainScreenWindowed = (val & 0x8) != 0;
        layer[4].mainScreenWindowed = (val & 0x10) != 0;
      }
      case 0x2f -> {
        layer[0].subScreenWindowed = (val & 0x1) != 0;
        layer[1].subScreenWindowed = (val & 0x2) != 0;
        layer[2].subScreenWindowed = (val & 0x4) != 0;
        layer[3].subScreenWindowed = (val & 0x8) != 0;
        layer[4].subScreenWindowed = (val & 0x10) != 0;
      }
      case 0x30 -> {
        directColor = (val & 0x1) != 0;
        addSubscreen = (val & 0x2) != 0;
        preventMathMode = (val & 0x30) >>> 4;
        clipMode = (val & 0xc0) >>> 6;
      }
      case 0x31 -> {
        subtractColor = (val & 0x80) != 0;
        halfColor = (val & 0x40) != 0;
        for (int i = 0; i < 6; i++) {
          mathEnabled[i] = (val & (1 << i)) != 0;
        }
      }
      case 0x32 -> {
        if ((val & 0x80) != 0) fixedColorB = val & 0x1f;
        if ((val & 0x40) != 0) fixedColorG = val & 0x1f;
        if ((val & 0x20) != 0) fixedColorR = val & 0x1f;
      }
      case 0x33 -> {
        interlace = (val & 0x1) != 0;
        objInterlace = (val & 0x2) != 0;
        overscan = (val & 0x4) != 0;
        pseudoHires = (val & 0x8) != 0;
        m7extBg = (val & 0x40) != 0;
      }
      default -> {}
    }
  }

  /**
   * Returns a decoded OAM sprite entry (0..127).
   */
  public SpriteEntry getSpriteEntry(int oamIndex) {
    int idx = (oamIndex & 0x7f) * 2;
    int word0 = oam[idx];
    int word1 = oam[idx + 1];
    int y = (word0 >>> 8) & 0xff;
    int x = word0 & 0xff;
    int highByte = highOam[idx >>> 3];
    int xBit = (highByte >>> (idx & 7)) & 1;
    int sizeBit = (highByte >>> ((idx & 7) + 1)) & 1;
    x |= xBit << 8;
    if (x > 255) {
      x -= 512;
    }
    int size = SPRITE_SIZES[objSize][sizeBit];
    int tile = word1 & 0x1ff;
    int palette = (word1 >>> 9) & 0x7;
    int priority = (word1 >>> 12) & 0x3;
    boolean hFlip = (word1 & 0x4000) != 0;
    boolean vFlip = (word1 & 0x8000) != 0;
    boolean visible =
        !forcedBlank
            && layer[4].mainScreenEnabled
            && (y < 224 || y >= 256 - size)
            && y != 0xe0
            && y != 0xf0
            && (x + size > 0 && x < 256);
    return new SpriteEntry(oamIndex, x, y, size, tile, palette, priority, hFlip, vFlip, visible);
  }

  public int cgramToArgb(int colorIndex) {
    int c = cgram[colorIndex & 0xff] & 0x7fff;
    int r5 = c & 0x1f;
    int g5 = (c >>> 5) & 0x1f;
    int b5 = (c >>> 10) & 0x1f;
    int r8 = (r5 << 3) | (r5 >>> 2);
    int g8 = (g5 << 3) | (g5 >>> 2);
    int b8 = (b5 << 3) | (b5 >>> 2);
    return 0xff000000 | (r8 << 16) | (g8 << 8) | b8;
  }

  /**
   * Renders a 256x224 ARGB image containing only the visible OAM sprite layer
   * on a transparent background (0x00000000), without mutating any PPU state.
   */
  public int[] renderSpriteLayerArgb() {
    return renderSpritePriorityLayerArgb(-1);
  }

  /**
   * Renders a 256x224 ARGB image containing only visible OAM sprites matching `targetPriority` (0..3),
   * or all visible sprites if `targetPriority < 0`, on a transparent background (0x00000000).
   */
  public int[] renderSpritePriorityLayerArgb(int targetPriority) {
    if (targetPriority < 0) {
      return renderSpritePriorityRangeArgb(0, 3);
    }
    return renderSpritePriorityRangeArgb(targetPriority, targetPriority);
  }

  /**
   * Renders a 256x224 ARGB image containing visible OAM sprites whose priority lies in
   * `[minPriority..maxPriority]` (inclusive, 0..3), preserving exact hardware OAM front-to-back
   * occlusion order without mutating any PPU state.
   */
  public int[] renderSpritePriorityRangeArgb(int minPriority, int maxPriority) {
    int[] out = new int[256 * 224];
    if (forcedBlank || !layer[4].mainScreenEnabled) {
      return out;
    }
    int startIdx = objPriority ? (oamAdr & 0xfe) : 0;
    int[] foundSprites = new int[32];
    int[] linePrio = new int[256];
    for (int line = 0; line < 224; line++) {
      java.util.Arrays.fill(linePrio, -1);
      int index = startIdx;
      int spritesFound = 0;
      for (int i = 0; i < 128; i++) {
        int y = (oam[index] >>> 8) & 0xff;
        int row = (line - y) & 0xff;
        int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
        int spriteHeight = objInterlace ? spriteSize / 2 : spriteSize;
        if (row < spriteHeight && y < 224 && y != 0xe0 && y != 0xf0) {
          int x = oam[index] & 0xff;
          x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
          if (x > 255) x -= 512;
          if (x > -spriteSize && x < 256) {
            foundSprites[spritesFound++] = index;
            if (spritesFound >= 32) break;
          }
        }
        index = (index + 2) & 0xff;
      }
      // Evaluate in hardware back-to-front OAM order first so a higher-OAM-priority (lower index)
      // opaque pixel from another priority group properly masks lower-index sprites, then filter
      for (int i = spritesFound; i > 0; i--) {
        index = foundSprites[i - 1];
        int attrWord = oam[index + 1];
        int prio = (attrWord >>> 12) & 0x3;
        int y = (oam[index] >>> 8) & 0xff;
        int row = (line - y) & 0xff;
        int spriteSize = SPRITE_SIZES[objSize][(highOam[index >>> 3] >>> ((index & 7) + 1)) & 1];
        int x = oam[index] & 0xff;
        x |= ((highOam[index >>> 3] >>> (index & 7)) & 1) << 8;
        if (x > 255) x -= 512;
        int tile = attrWord & 0xff;
        int palette = (attrWord & 0xe00) >>> 9;
        boolean hFlipped = (attrWord & 0x4000) != 0;
        if ((attrWord & 0x8000) != 0) {
          row = spriteSize - 1 - row;
        }
        int objAdr = (attrWord & 0x100) != 0 ? objTileAdr2 : objTileAdr1;
        for (int col = 0; col < spriteSize; col += 8) {
          if (col + x > -8 && col + x < 256) {
            int usedCol = hFlipped ? spriteSize - 1 - col : col;
            int usedTile =
                ((((tile >>> 4) + (row / 8)) << 4) | (((tile & 0xf) + (usedCol / 8)) & 0xf))
                    & 0xff;
            int plane1 = vram[(objAdr + usedTile * 16 + (row & 0x7)) & 0x7fff];
            int plane2 = vram[(objAdr + usedTile * 16 + 8 + (row & 0x7)) & 0x7fff];
            for (int px = 0; px < 8; px++) {
              int shift = hFlipped ? px : 7 - px;
              int pixel = (plane1 >>> shift) & 1;
              pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
              pixel |= ((plane2 >>> shift) & 1) << 2;
              pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
              int screenCol = col + x + px;
              if (pixel > 0 && screenCol >= 0 && screenCol < 256) {
                linePrio[screenCol] = prio;
                if (prio >= minPriority && prio <= maxPriority) {
                  out[line * 256 + screenCol] = cgramToArgb(0x80 + 16 * palette + pixel);
                } else {
                  out[line * 256 + screenCol] = 0;
                }
              }
            }
          }
        }
      }
    }
    return out;
  }

  /**
   * Renders a 256x224 ARGB image of a single BG layer (`layerIdx` 0=BG1, 1=BG2, 2=BG3)
   * on a transparent background (0x00000000 for color index 0), including affine Mode 7
   * (`mode == 7`), without mutating any PPU state.
   */
  public int[] renderBgLayerArgb(int layerIdx) {
    int[] out = new int[256 * 224];
    int l = Math.max(0, Math.min(3, layerIdx));
    if (forcedBlank || !layer[l].mainScreenEnabled) {
      return out;
    }
    if ((mode & 7) == 7) {
      if (l != 0 && !(l == 1 && m7extBg)) {
        return out;
      }
      int hScroll = ((short) (m7matrix[6] << 3)) >> 3;
      int vScroll = ((short) (m7matrix[7] << 3)) >> 3;
      int xCenter = ((short) (m7matrix[4] << 3)) >> 3;
      int yCenter = ((short) (m7matrix[5] << 3)) >> 3;
      int clippedH = hScroll - xCenter;
      int clippedV = vScroll - yCenter;
      clippedH = (clippedH & 0x2000) != 0 ? (clippedH | ~1023) : (clippedH & 1023);
      clippedV = (clippedV & 0x2000) != 0 ? (clippedV | ~1023) : (clippedV & 1023);
      for (int sy = 0; sy < 224; sy++) {
        int effY = sy;
        if (bgLayer[0].mosaicEnabled && mosaicSize > 1) {
          effY -= (effY - mosaicStartLine) % mosaicSize;
        }
        int ry = (m7yFlip ? 255 - effY : effY) & 0xff;
        int startX =
            ((m7matrix[0] * clippedH) & ~63)
                + ((m7matrix[1] * ry) & ~63)
                + ((m7matrix[1] * clippedV) & ~63)
                + (xCenter << 8);
        int startY =
            ((m7matrix[2] * clippedH) & ~63)
                + ((m7matrix[3] * ry) & ~63)
                + ((m7matrix[3] * clippedV) & ~63)
                + (yCenter << 8);
        for (int sx = 0; sx < 256; sx++) {
          int rx = (m7xFlip ? 255 - sx : sx) & 0xff;
          int xPos = (startX + m7matrix[0] * rx) >> 8;
          int yPos = (startY + m7matrix[2] * rx) >> 8;
          boolean outsideMap = m7largeField && (xPos < 0 || xPos >= 1024 || yPos < 0 || yPos >= 1024);
          xPos &= 0x3ff;
          yPos &= 0x3ff;
          int tile = outsideMap ? 0 : (vram[(yPos >> 3) * 128 + (xPos >> 3)] & 0xff);
          int pixel =
              (outsideMap && !m7charFill)
                  ? 0
                  : ((vram[tile * 64 + (yPos & 7) * 8 + (xPos & 7)] >>> 8) & 0xff);
          if (l == 1) {
            pixel &= 0x7f;
          }
          if (pixel > 0) {
            out[sy * 256 + sx] = cgramToArgb(pixel & 0xff);
          }
        }
      }
      return out;
    }
    int actMode = mode == 1 && bg3priority ? 8 : mode;
    int bitDepth = BIT_DEPTHS_PER_MODE[actMode][l];
    if (bitDepth != 2 && bitDepth != 4 && bitDepth != 8) {
      return out;
    }
    BgLayer bg = bgLayer[l];
    int bgBase = bg.tileAdr & 0x7fff;
    int wordsPerTile = bitDepth * 4;
    for (int sy = 0; sy < 224; sy++) {
      int y = (sy + bg.vScroll) & 0x3ff;
      for (int sx = 0; sx < 256; sx++) {
        int x = (sx + bg.hScroll) & 0x3ff;
        int word = getBgTileWordAtScreen(l, sx, sy, true);
        int tileNum = word & 0x3ff;
        int pal = (word >>> 10) & 0x7;
        boolean hFlip = (word & 0x4000) != 0;
        boolean vFlip = (word & 0x8000) != 0;
        int px = x & 7;
        int py = y & 7;
        if (bg.bigTiles) {
          int subX = (x >>> 3) & 1;
          int subY = (y >>> 3) & 1;
          if (hFlip) subX ^= 1;
          if (vFlip) subY ^= 1;
          tileNum = (tileNum + subX + (subY << 4)) & 0x3ff;
        }
        int row = vFlip ? (7 - py) : py;
        int shift = hFlip ? px : (7 - px);
        int baseWord = (bgBase + tileNum * wordsPerTile + row) & 0x7fff;
        int plane1 = vram[baseWord];
        int pixel = (plane1 >>> shift) & 1;
        pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
        if (bitDepth >= 4) {
          int plane2 = vram[(baseWord + 8) & 0x7fff];
          pixel |= ((plane2 >>> shift) & 1) << 2;
          pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
        }
        if (bitDepth == 8) {
          int plane3 = vram[(baseWord + 16) & 0x7fff];
          int plane4 = vram[(baseWord + 24) & 0x7fff];
          pixel |= ((plane3 >>> shift) & 1) << 4;
          pixel |= ((plane3 >>> (8 + shift)) & 1) << 5;
          pixel |= ((plane4 >>> shift) & 1) << 6;
          pixel |= ((plane4 >>> (8 + shift)) & 1) << 7;
        }
        if (pixel > 0) {
          int cgramIdx =
              bitDepth == 2
                  ? ((mode == 0 ? l * 32 : 0) + pal * 4 + pixel)
                  : (bitDepth == 4 ? (pal * 16 + pixel) : pixel);
          out[sy * 256 + sx] = cgramToArgb(cgramIdx & 0xff);
        }
      }
    }
    return out;
  }

  /**
   * Renders a 128x256 ARGB image of all 512 8x8 4bpp OBJ tiles in VRAM
   * (tiles 0x000..0x0FF from objTileAdr1, tiles 0x100..0x1FF from objTileAdr2)
   * using OBJ palette `paletteIndex` (0..7).
   */
  public int[] renderObjVramSheetArgb(int paletteIndex) {
    int pal = paletteIndex & 7;
    int[] out = new int[128 * 256];
    for (int tileIdx = 0; tileIdx < 512; tileIdx++) {
      int objBase = (tileIdx >= 256) ? objTileAdr2 : objTileAdr1;
      int localTile = tileIdx & 0xff;
      int tileCol = tileIdx & 0xf;
      int tileRow = tileIdx >>> 4;
      for (int r = 0; r < 8; r++) {
        int plane1 = vram[(objBase + localTile * 16 + r) & 0x7fff];
        int plane2 = vram[(objBase + localTile * 16 + 8 + r) & 0x7fff];
        int py = tileRow * 8 + r;
        for (int px = 0; px < 8; px++) {
          int shift = 7 - px;
          int pixel = (plane1 >>> shift) & 1;
          pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
          pixel |= ((plane2 >>> shift) & 1) << 2;
          pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
          if (pixel > 0) {
            out[py * 128 + (tileCol * 8 + px)] = cgramToArgb(0x80 + 16 * pal + pixel);
          }
        }
      }
    }
    return out;
  }

  /**
   * Renders a single OAM sprite (0..127) into a `size x size` ARGB pixel array.
   */
  public int[] renderSingleSpriteArgb(int oamIndex) {
    int idx = (oamIndex & 0x7f) * 2;
    int sizeBit = (highOam[idx >>> 3] >>> ((idx & 7) + 1)) & 1;
    int spriteSize = SPRITE_SIZES[objSize][sizeBit];
    int[] out = new int[spriteSize * spriteSize];
    int attrWord = oam[idx + 1];
    int tile = attrWord & 0xff;
    int palette = (attrWord & 0xe00) >>> 9;
    boolean hFlipped = (attrWord & 0x4000) != 0;
    boolean vFlipped = (attrWord & 0x8000) != 0;
    int objAdr = (attrWord & 0x100) != 0 ? objTileAdr2 : objTileAdr1;

    for (int line = 0; line < spriteSize; line++) {
      int row = vFlipped ? (spriteSize - 1 - line) : line;
      for (int col = 0; col < spriteSize; col += 8) {
        int usedCol = hFlipped ? (spriteSize - 1 - col) : col;
        int usedTile =
            ((((tile >>> 4) + (row / 8)) << 4) | (((tile & 0xf) + (usedCol / 8)) & 0xf)) & 0xff;
        int plane1 = vram[(objAdr + usedTile * 16 + (row & 0x7)) & 0x7fff];
        int plane2 = vram[(objAdr + usedTile * 16 + 8 + (row & 0x7)) & 0x7fff];
        for (int px = 0; px < 8; px++) {
          int shift = hFlipped ? px : (7 - px);
          int pixel = (plane1 >>> shift) & 1;
          pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
          pixel |= ((plane2 >>> shift) & 1) << 2;
          pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
          if (pixel > 0) {
            out[line * spriteSize + col + px] = cgramToArgb(0x80 + 16 * palette + pixel);
          }
        }
      }
    }
    return out;
  }

  public record SpriteEntry(
      int index,
      int x,
      int y,
      int size,
      int tile,
      int palette,
      int priority,
      boolean hFlip,
      boolean vFlip,
      boolean visible) {}

  /**
   * Resolves the 16-bit VRAM tilemap word for `layerIdx` (0=BG1, 1=BG2, 2=BG3, 3=BG4) at screen
   * pixel coordinate `(screenX, screenY)`. When `applyScroll` is true, adds `(hScroll, vScroll)`
   * and wraps across multi-screen nametable quadrants (`64x32`, `32x64`, `64x64`) and `16x16` bigTiles.
   */
  public int getBgTileWordAtScreen(int layerIdx, int screenX, int screenY, boolean applyScroll) {
    int l = Math.max(0, Math.min(3, layerIdx));
    BgLayer bg = bgLayer[l];
    int x = (screenX + (applyScroll ? bg.hScroll : 0)) & 0x3ff;
    int y = (screenY + (applyScroll ? bg.vScroll : 0)) & 0x3ff;
    boolean wideTiles = bg.bigTiles || mode == 5 || mode == 6;
    int tileBitsX = wideTiles ? 4 : 3;
    int tileHighBitX = wideTiles ? 0x200 : 0x100;
    int tileBitsY = bg.bigTiles ? 4 : 3;
    int tileHighBitY = bg.bigTiles ? 0x200 : 0x100;
    int tilemapAdr = bg.tilemapAdr + (((y >> tileBitsY) & 0x1f) << 5 | ((x >> tileBitsX) & 0x1f));
    if ((x & tileHighBitX) != 0 && bg.tilemapWider) {
      tilemapAdr += 0x400;
    }
    if ((y & tileHighBitY) != 0 && bg.tilemapHigher) {
      tilemapAdr += bg.tilemapWider ? 0x800 : 0x400;
    }
    return vram[tilemapAdr & 0x7fff];
  }

  /**
   * Renders a 128x256 ARGB image of 512 8x8 BG tiles starting at `bgLayer[layerIdx].tileAdr`
   * using BG palette `paletteIndex` (0..7).
   */
  public int[] renderBgVramSheetArgb(int layerIdx, int paletteIndex) {
    int l = Math.max(0, Math.min(3, layerIdx));
    int pal = paletteIndex & 7;
    int bgBase = bgLayer[l].tileAdr & 0x7fff;
    int actMode = mode == 1 && bg3priority ? 8 : mode;
    int bitDepth = BIT_DEPTHS_PER_MODE[actMode][l];
    if (bitDepth != 2 && bitDepth != 4 && bitDepth != 8) {
      bitDepth = 4;
    }
    int wordsPerTile = bitDepth * 4;
    int[] out = new int[128 * 256];
    for (int tileIdx = 0; tileIdx < 512; tileIdx++) {
      int tileCol = tileIdx & 0xf;
      int tileRow = tileIdx >>> 4;
      for (int r = 0; r < 8; r++) {
        int baseWord = (bgBase + tileIdx * wordsPerTile + r) & 0x7fff;
        int plane1 = vram[baseWord];
        int plane2 = bitDepth >= 4 ? vram[(baseWord + 8) & 0x7fff] : 0;
        int py = tileRow * 8 + r;
        for (int px = 0; px < 8; px++) {
          int shift = 7 - px;
          int pixel = (plane1 >>> shift) & 1;
          pixel |= ((plane1 >>> (8 + shift)) & 1) << 1;
          if (bitDepth >= 4) {
            pixel |= ((plane2 >>> shift) & 1) << 2;
            pixel |= ((plane2 >>> (8 + shift)) & 1) << 3;
          }
          if (pixel > 0) {
            int cgramIdx = (bitDepth == 2 ? (pal * 4) : (pal * 16)) + pixel;
            out[py * 128 + (tileCol * 8 + px)] = cgramToArgb(cgramIdx & 0xff);
          }
        }
      }
    }
    return out;
  }
}
