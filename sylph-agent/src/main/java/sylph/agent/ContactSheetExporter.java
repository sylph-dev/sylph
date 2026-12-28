package sylph.agent;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.imageio.ImageIO;
import sylph.core.Ppu;
import sylph.core.SaveState;
import sylph.core.Snes;

/**
 * Renders labeled PNG animation contact sheets from stepped frames or cropped OAM sprite bounding
 * boxes ({@code sylph_screenshot op="strip"}). Uses an embedded 3x5 bitmap pixel font so output is
 * deterministic and has zero OS font-configuration dependencies on headless runtimes.
 */
final class ContactSheetExporter {

  private static final int SCREEN_W = 256;
  private static final int SCREEN_H = 224;
  private static final int MAX_FRAMES = 600;
  private static final int MAX_CELLS = 128;
  private static final int LABEL_BAR_H = 9;
  private static final int CELL_GAP = 2;

  private static final int BG_COLOR = 0xFF10141C;
  private static final int CELL_BG_COLOR = 0xFF1A2230;
  private static final int LABEL_BG_COLOR = 0xFF0A0D12;
  private static final int LABEL_FG_COLOR = 0xFFE6EDF3;
  private static final int BORDER_COLOR = 0xFF2D3A4F;

  private ContactSheetExporter() {}

  private record Rect(int x, int y, int w, int h) {}

  private record CapturedCell(int frame, Rect bounds, int[] argb, String label) {}

  static Map<String, Object> export(AgentSession session, Map<String, Object> args)
      throws IOException {
    Map<String, Object> a = args == null ? Map.of() : args;
    String timeline = a.get("timeline") != null ? String.valueOf(a.get("timeline")) : null;
    List<TimelineParser.FrameInput> inputs =
        (timeline != null && !timeline.isBlank()) ? TimelineParser.parse(timeline) : List.of();
    int requestedFrames = a.get("frames") != null
        ? parseInt(a.get("frames"), 16)
        : (!inputs.isEmpty() ? inputs.size() : 16);
    int totalFrames = Math.max(0, Math.min(MAX_FRAMES, requestedFrames));
    int every = Math.max(1, parseInt(a.getOrDefault("every", a.get("step")), 1));
    boolean unique = !Boolean.FALSE.equals(a.get("unique"));
    boolean spriteOnly = Boolean.TRUE.equals(a.get("sprite_only"));
    boolean drawLabels = !Boolean.FALSE.equals(a.get("label"));
    int scale = Math.max(1, Math.min(4, parseInt(a.get("scale"), 1)));
    int padding = Math.max(0, Math.min(64, parseInt(a.get("padding"), 4)));
    int columns = Math.max(0, parseInt(a.get("columns"), 0));
    int maxCells = Math.max(1, Math.min(MAX_CELLS, parseInt(a.get("max_cells"), 64)));
    boolean commit = Boolean.TRUE.equals(a.get("commit"));
    Path outPath = a.get("path") != null && !String.valueOf(a.get("path")).isBlank()
        ? Path.of(String.valueOf(a.get("path")))
        : null;

    List<Integer> oamIndices = parseOamIndices(a);
    Rect fixedBounds = parseBounds(a.get("bounds"));
    if (oamIndices.isEmpty() && fixedBounds == null) {
      fixedBounds = new Rect(0, 0, SCREEN_W, SCREEN_H);
    }

    // Run on a private fork by default so sylph_screenshot stays strictly non-mutating.
    Snes target;
    if (commit) {
      target = session.snes();
      session.ensureFrameRendered();
    } else {
      target = Snes.forkFrom(session.snes());
      SaveState.load(target, SaveState.save(session.snes()));
    }

    List<CapturedCell> cells = new ArrayList<>();
    Set<Long> seenHashes = new HashSet<>();
    Rect lastOamBounds = fixedBounds;

    if (totalFrames == 0) {
      if (!commit) {
        session.ensureFrameRendered();
        System.arraycopy(
            session.snes().ppu.argbFrameBuffer, 0, target.ppu.argbFrameBuffer, 0, SCREEN_W * SCREEN_H);
      }
      captureIfAccepted(target, spriteOnly, oamIndices, padding, fixedBounds, lastOamBounds,
          false, seenHashes, cells);
    } else {
      boolean prevRender = target.ppu.renderEnabled;
      try {
        for (int i = 0; i < totalFrames && cells.size() < maxCells; i++) {
          TimelineParser.FrameInput fi =
              i < inputs.size() ? inputs.get(i) : new TimelineParser.FrameInput(0, 0);
          boolean sample = ((i + 1) % every) == 0;
          target.ppu.renderEnabled = (sample && !spriteOnly) || (commit && i == totalFrames - 1);
          target.setControllerMask(1, fi.p1Mask());
          target.setControllerMask(2, fi.p2Mask());
          target.runFrame();
          if (sample) {
            Rect used = captureIfAccepted(target, spriteOnly, oamIndices, padding, fixedBounds,
                lastOamBounds, unique, seenHashes, cells);
            if (!oamIndices.isEmpty() && used != null) {
              lastOamBounds = used;
            }
          }
        }
      } finally {
        target.ppu.renderEnabled = prevRender;
        target.setControllerMask(1, 0);
        target.setControllerMask(2, 0);
      }
    }

    if (cells.isEmpty()) {
      throw new IllegalStateException("No frames captured for contact sheet");
    }

    int cellW = 1;
    int cellH = 1;
    int minX = SCREEN_W;
    int minY = SCREEN_H;
    int maxX = 0;
    int maxY = 0;
    for (CapturedCell c : cells) {
      cellW = Math.max(cellW, c.bounds.w);
      cellH = Math.max(cellH, c.bounds.h);
      minX = Math.min(minX, c.bounds.x);
      minY = Math.min(minY, c.bounds.y);
      maxX = Math.max(maxX, c.bounds.x + c.bounds.w);
      maxY = Math.max(maxY, c.bounds.y + c.bounds.h);
    }

    int cols = columns > 0 ? Math.min(columns, cells.size()) : Math.min(cells.size(), 8);
    int rows = (cells.size() + cols - 1) / cols;
    int scaledW = cellW * scale;
    int scaledH = cellH * scale;
    int labelH = drawLabels ? LABEL_BAR_H : 0;
    int slotW = scaledW + 2; // 1px border each side
    int slotH = scaledH + labelH + 2;
    int sheetW = cols * slotW + (cols + 1) * CELL_GAP;
    int sheetH = rows * slotH + (rows + 1) * CELL_GAP;

    int[] sheet = new int[sheetW * sheetH];
    Arrays.fill(sheet, BG_COLOR);

    List<Integer> frameIndices = new ArrayList<>(cells.size());
    List<Map<String, Object>> cellBoundsList = new ArrayList<>(cells.size());
    for (int idx = 0; idx < cells.size(); idx++) {
      CapturedCell c = cells.get(idx);
      frameIndices.add(c.frame);
      Map<String, Object> cb = new LinkedHashMap<>();
      cb.put("frame", c.frame);
      cb.put("x", c.bounds.x);
      cb.put("y", c.bounds.y);
      cb.put("w", c.bounds.w);
      cb.put("h", c.bounds.h);
      cellBoundsList.add(cb);

      int col = idx % cols;
      int row = idx / cols;
      int ox = CELL_GAP + col * (slotW + CELL_GAP);
      int oy = CELL_GAP + row * (slotH + CELL_GAP);

      fillRect(sheet, sheetW, sheetH, ox, oy, slotW, slotH, BORDER_COLOR);
      if (drawLabels) {
        fillRect(sheet, sheetW, sheetH, ox + 1, oy + 1, scaledW, labelH, LABEL_BG_COLOR);
        drawText(sheet, sheetW, sheetH, ox + 3, oy + 3, c.label, LABEL_FG_COLOR, scaledW - 4);
      }
      int imgX = ox + 1;
      int imgY = oy + 1 + labelH;
      fillRect(sheet, sheetW, sheetH, imgX, imgY, scaledW, scaledH, CELL_BG_COLOR);

      // Center smaller OAM crops inside uniform cell dimensions.
      int padX = ((cellW - c.bounds.w) / 2) * scale;
      int padY = ((cellH - c.bounds.h) / 2) * scale;
      for (int y = 0; y < c.bounds.h; y++) {
        for (int x = 0; x < c.bounds.w; x++) {
          int px = c.argb[y * c.bounds.w + x];
          int alpha = (px >>> 24) & 0xFF;
          if (alpha == 0) {
            continue;
          }
          int outPx = 0xFF000000 | (px & 0x00FFFFFF);
          for (int dy = 0; dy < scale; dy++) {
            int sy = imgY + padY + y * scale + dy;
            int rowOff = sy * sheetW + imgX + padX + x * scale;
            for (int dx = 0; dx < scale; dx++) {
              sheet[rowOff + dx] = outPx;
            }
          }
        }
      }
    }

    BufferedImage img = new BufferedImage(sheetW, sheetH, BufferedImage.TYPE_INT_ARGB);
    img.setRGB(0, 0, sheetW, sheetH, sheet, 0, sheetW);
    byte[] png;
    try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
      ImageIO.write(img, "png", baos);
      png = baos.toByteArray();
    }

    Map<String, Object> unionBounds = new LinkedHashMap<>();
    unionBounds.put("x", minX);
    unionBounds.put("y", minY);
    unionBounds.put("w", Math.max(0, maxX - minX));
    unionBounds.put("h", Math.max(0, maxY - minY));

    Map<String, Object> res = new LinkedHashMap<>();
    res.put("op", "strip");
    res.put("frames", cells.size());
    res.put("frames_stepped", totalFrames);
    res.put("frame_indices", frameIndices);
    res.put("cell_w", cellW);
    res.put("cell_h", cellH);
    res.put("columns", cols);
    res.put("rows", rows);
    res.put("width", sheetW);
    res.put("height", sheetH);
    res.put("bounds", unionBounds);
    res.put("cell_bounds", cellBoundsList);
    res.put("scale", scale);
    res.put("unique", unique);
    res.put("committed", commit);
    res.put("bytes", png.length);
    if (outPath != null) {
      if (outPath.getParent() != null) {
        Files.createDirectories(outPath.getParent());
      }
      Files.write(outPath, png);
      res.put("path", outPath.toAbsolutePath().toString());
    } else {
      res.put("png_base64", Base64.getEncoder().encodeToString(png));
    }
    return res;
  }

  private static Rect captureIfAccepted(
      Snes snes,
      boolean spriteOnly,
      List<Integer> oamIndices,
      int padding,
      Rect fixedBounds,
      Rect fallbackOamBounds,
      boolean unique,
      Set<Long> seenHashes,
      List<CapturedCell> cells) {
    Rect crop;
    if (!oamIndices.isEmpty()) {
      Rect box = computeOamBounds(snes.ppu, oamIndices, padding);
      crop = box != null ? box : (fallbackOamBounds != null ? fallbackOamBounds : new Rect(112, 96, 32, 32));
    } else {
      crop = fixedBounds;
    }
    int[] src = spriteOnly ? snes.ppu.renderSpriteLayerArgb() : snes.ppu.argbFrameBuffer;
    int[] patch = new int[crop.w * crop.h];
    long hash = 0xCBF29CE484222325L;
    for (int y = 0; y < crop.h; y++) {
      int srcRow = (crop.y + y) * SCREEN_W + crop.x;
      int dstRow = y * crop.w;
      for (int x = 0; x < crop.w; x++) {
        int px = src[srcRow + x];
        patch[dstRow + x] = px;
        hash ^= px & 0xFFFFFFFFL;
        hash *= 0x100000001B3L;
      }
    }
    if (unique && !seenHashes.add(hash)) {
      return crop;
    }
    String label = !oamIndices.isEmpty()
        ? String.format(Locale.ROOT, "F%d %d,%d", snes.frames, crop.x, crop.y)
        : "F" + snes.frames;
    cells.add(new CapturedCell(snes.frames, crop, patch, label));
    return crop;
  }

  private static Rect computeOamBounds(Ppu ppu, List<Integer> indices, int padding) {
    int x0 = SCREEN_W;
    int y0 = SCREEN_H;
    int x1 = 0;
    int y1 = 0;
    boolean found = false;
    for (int idx : indices) {
      Ppu.SpriteEntry sp = ppu.getSpriteEntry(idx & 0x7F);
      int sz = sp.size();
      int sx0 = Math.max(0, sp.x() - padding);
      int sy0 = Math.max(0, sp.y() - padding);
      int sx1 = Math.min(SCREEN_W, sp.x() + sz + padding);
      int sy1 = Math.min(SCREEN_H, sp.y() + sz + padding);
      if (sx1 > sx0 && sy1 > sy0 && sp.y() < SCREEN_H) {
        x0 = Math.min(x0, sx0);
        y0 = Math.min(y0, sy0);
        x1 = Math.max(x1, sx1);
        y1 = Math.max(y1, sy1);
        found = true;
      }
    }
    return found ? new Rect(x0, y0, x1 - x0, y1 - y0) : null;
  }

  private static List<Integer> parseOamIndices(Map<String, Object> a) {
    List<Integer> out = new ArrayList<>();
    Object single = a.get("oam_index");
    if (single != null) {
      out.add(parseInt(single, 0) & 0x7F);
    }
    Object multi = a.get("oam_indices");
    if (multi instanceof List<?> list) {
      for (Object o : list) {
        out.add(parseInt(o, 0) & 0x7F);
      }
    }
    return out;
  }

  private static Rect parseBounds(Object raw) {
    if (raw == null) {
      return null;
    }
    int x;
    int y;
    int w;
    int h;
    if (raw instanceof Map<?, ?> m) {
      x = parseInt(m.get("x"), 0);
      y = parseInt(m.get("y"), 0);
      w = parseInt(m.containsKey("w") ? m.get("w") : m.get("width"), SCREEN_W);
      h = parseInt(m.containsKey("h") ? m.get("h") : m.get("height"), SCREEN_H);
    } else if (raw instanceof List<?> l && l.size() >= 4) {
      x = parseInt(l.get(0), 0);
      y = parseInt(l.get(1), 0);
      w = parseInt(l.get(2), SCREEN_W);
      h = parseInt(l.get(3), SCREEN_H);
    } else {
      throw new IllegalArgumentException("bounds must be {x, y, w, h} or [x, y, w, h]");
    }
    x = Math.max(0, Math.min(SCREEN_W - 1, x));
    y = Math.max(0, Math.min(SCREEN_H - 1, y));
    w = Math.max(1, Math.min(SCREEN_W - x, w));
    h = Math.max(1, Math.min(SCREEN_H - y, h));
    return new Rect(x, y, w, h);
  }

  private static int parseInt(Object v, int def) {
    if (v == null) {
      return def;
    }
    if (v instanceof Number n) {
      return n.intValue();
    }
    String s = String.valueOf(v).trim();
    return s.isEmpty() ? def : Integer.parseInt(s);
  }

  private static void fillRect(int[] buf, int bw, int bh, int x, int y, int w, int h, int color) {
    int x0 = Math.max(0, x);
    int y0 = Math.max(0, y);
    int x1 = Math.min(bw, x + w);
    int y1 = Math.min(bh, y + h);
    for (int ry = y0; ry < y1; ry++) {
      Arrays.fill(buf, ry * bw + x0, ry * bw + x1, color);
    }
  }

  private static void drawText(
      int[] buf, int bw, int bh, int x, int y, String text, int color, int maxWidth) {
    int cx = x;
    for (int i = 0; i < text.length(); i++) {
      if (cx + 3 - x > maxWidth) {
        break;
      }
      int glyph = glyph3x5(text.charAt(i));
      for (int row = 0; row < 5; row++) {
        int py = y + row;
        if (py < 0 || py >= bh) {
          continue;
        }
        int bits = (glyph >>> ((4 - row) * 3)) & 0x7;
        for (int col = 0; col < 3; col++) {
          if (((bits >>> (2 - col)) & 1) != 0) {
            int px = cx + col;
            if (px >= 0 && px < bw) {
              buf[py * bw + px] = color;
            }
          }
        }
      }
      cx += 4;
    }
  }

  /** Compact 3x5 bitmap glyphs (15 bits, MSB = top-left pixel). */
  private static int glyph3x5(char ch) {
    return switch (Character.toUpperCase(ch)) {
      case '0' -> 0b111_101_101_101_111;
      case '1' -> 0b010_110_010_010_111;
      case '2' -> 0b111_001_111_100_111;
      case '3' -> 0b111_001_111_001_111;
      case '4' -> 0b101_101_111_001_001;
      case '5' -> 0b111_100_111_001_111;
      case '6' -> 0b111_100_111_101_111;
      case '7' -> 0b111_001_001_010_010;
      case '8' -> 0b111_101_111_101_111;
      case '9' -> 0b111_101_111_001_111;
      case 'F' -> 0b111_100_110_100_100;
      case 'X' -> 0b101_101_010_101_101;
      case 'Y' -> 0b101_101_010_010_010;
      case ',' -> 0b000_000_000_010_100;
      case ':' -> 0b000_010_000_010_000;
      case '-' -> 0b000_000_111_000_000;
      case '(' -> 0b010_100_100_100_010;
      case ')' -> 0b010_001_001_001_010;
      case '#' -> 0b101_111_101_111_101;
      default -> 0;
    };
  }
}
