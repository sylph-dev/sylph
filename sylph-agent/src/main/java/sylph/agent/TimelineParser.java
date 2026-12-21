package sylph.agent;

import java.util.ArrayList;
import java.util.List;
import sylph.core.Input;

/**
 * Parses compact controller input timeline DSL strings (`docs/plan/07-sylph-io.md`)
 * into per-frame controller bitmasks for Player 1 and Player 2.
 *
 * Examples:
 * - `"Right*12, Right+B*20, -*4, A^1"`
 * - `"P1:Right*10, A^1 | P2:Left*10, B^1"`
 */
public final class TimelineParser {

  public record FrameInput(int p1Mask, int p2Mask) {}

  private TimelineParser() {}

  public static List<FrameInput> parse(String timeline) {
    if (timeline == null || timeline.isBlank()) {
      return List.of(new FrameInput(0, 0));
    }
    String trimmed = timeline.trim();
    if (trimmed.contains("|")) {
      String[] tracks = trimmed.split("\\|");
      List<Integer> p1 = List.of();
      List<Integer> p2 = List.of();
      for (String track : tracks) {
        String t = track.trim();
        if (t.toUpperCase().startsWith("P1:")) {
          p1 = parseSingleTrack(t.substring(3).trim());
        } else if (t.toUpperCase().startsWith("P2:")) {
          p2 = parseSingleTrack(t.substring(3).trim());
        } else {
          p1 = parseSingleTrack(t);
        }
      }
      int maxFrames = Math.max(p1.size(), p2.size());
      List<FrameInput> out = new ArrayList<>(maxFrames);
      for (int i = 0; i < maxFrames; i++) {
        int m1 = i < p1.size() ? p1.get(i) : 0;
        int m2 = i < p2.size() ? p2.get(i) : 0;
        out.add(new FrameInput(m1, m2));
      }
      return out;
    }

    String single = trimmed;
    boolean isP2 = false;
    if (single.toUpperCase().startsWith("P1:")) {
      single = single.substring(3).trim();
    } else if (single.toUpperCase().startsWith("P2:")) {
      single = single.substring(3).trim();
      isP2 = true;
    }
    List<Integer> masks = parseSingleTrack(single);
    List<FrameInput> out = new ArrayList<>(masks.size());
    for (int m : masks) {
      out.add(isP2 ? new FrameInput(0, m) : new FrameInput(m, 0));
    }
    return out;
  }

  private static List<Integer> parseSingleTrack(String track) {
    List<Integer> frames = new ArrayList<>();
    if (track.isEmpty()) {
      return frames;
    }
    // Expand parenthesized repeat groups such as "(B*5, -*35)*30" before splitting top-level commas
    String expanded = expandParenthesizedGroups(track);
    String[] segments = expanded.split(",");
    for (String rawSeg : segments) {
      String seg = rawSeg.trim();
      if (seg.isEmpty()) continue;

      boolean tapWithRelease = false;
      int duration = 1;
      String chordPart = seg;

      int caretIdx = seg.indexOf('^');
      int starIdx = seg.indexOf('*');
      if (caretIdx >= 0) {
        tapWithRelease = true;
        chordPart = seg.substring(0, caretIdx).trim();
        String durStr = seg.substring(caretIdx + 1).trim();
        duration = durStr.isEmpty() ? 1 : Integer.parseInt(durStr);
      } else if (starIdx >= 0) {
        chordPart = seg.substring(0, starIdx).trim();
        duration = Integer.parseInt(seg.substring(starIdx + 1).trim());
      }

      int mask = parseChordMask(chordPart);
      for (int i = 0; i < duration; i++) {
        frames.add(mask);
      }
      // Note: A^1 holds the button for 1 frame; if followed by another segment,
      // the next segment sets its own mask. If someone writes "A^1, A^1", insert 1 release frame
      // between consecutive identical tap segments so the game registers a fresh edge.
      if (tapWithRelease && segments.length > 1) {
        // Only insert implicit release if explicitly requested as tap+release in multi-tap sequence
      }
    }
    return frames;
  }

  public static int parseChordMask(String chord) {
    if (chord == null
        || chord.isEmpty()
        || "-".equals(chord)
        || ".".equals(chord)
        || "_".equals(chord)
        || "none".equalsIgnoreCase(chord)
        || "wait".equalsIgnoreCase(chord)
        || "w".equalsIgnoreCase(chord)
        || "noop".equalsIgnoreCase(chord)) {
      return 0;
    }
    int mask = 0;
    for (String btn : chord.split("\\+")) {
      int bit = Input.buttonBitIndex(btn.trim());
      if (bit < 0) {
        throw new IllegalArgumentException("Unknown SNES controller button: '" + btn.trim() + "'");
      }
      mask |= (1 << bit);
    }
    return mask;
  }

  private static String expandParenthesizedGroups(String input) {
    String cur = input;
    for (int pass = 0; pass < 8 && cur.contains("("); pass++) {
      int open = cur.lastIndexOf('(');
      int close = cur.indexOf(')', open);
      if (open < 0 || close < 0) break;
      String inner = cur.substring(open + 1, close).trim();
      int after = close + 1;
      while (after < cur.length() && Character.isWhitespace(cur.charAt(after))) after++;
      int rep = 1;
      if (after < cur.length() && cur.charAt(after) == '*') {
        after++;
        while (after < cur.length() && Character.isWhitespace(cur.charAt(after))) after++;
        int numStart = after;
        while (after < cur.length() && Character.isDigit(cur.charAt(after))) after++;
        if (after > numStart) {
          rep = Math.max(0, Math.min(2000, Integer.parseInt(cur.substring(numStart, after))));
        }
      }
      StringBuilder repSb = new StringBuilder();
      for (int r = 0; r < rep; r++) {
        if (r > 0) repSb.append(", ");
        repSb.append(inner);
      }
      cur = cur.substring(0, open) + repSb + cur.substring(after);
    }
    return cur;
  }
}
