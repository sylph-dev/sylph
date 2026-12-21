package sylph.discovery;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Automated Grader that evaluates a discovered `KnowledgeBase` against a ground-truth
 * `answer-key.toml` by address, type, semantic role, enum values, and decoded text table.
 */
public final class Grader {

  public record GradeReport(
      int confirmedCount,
      int correctConfirmedCount,
      int groundTruthTestableCount,
      double precision,
      double recall,
      double f1,
      boolean textTableMatched,
      boolean gameModeEnumMatched,
      List<String> details) {

    public String formatSummary() {
      StringBuilder sb = new StringBuilder();
      sb.append(String.format(
          "Precision: %.1f%% (%d/%d) | Recall: %.1f%% (%d/%d) | F1: %.1f%% | TextTable: %s | Enum: %s%n",
          precision * 100.0,
          correctConfirmedCount,
          confirmedCount,
          recall * 100.0,
          correctConfirmedCount,
          groundTruthTestableCount,
          f1 * 100.0,
          textTableMatched ? "PASS" : "FAIL",
          gameModeEnumMatched ? "PASS" : "FAIL"));
      for (String d : details) {
        sb.append("  - ").append(d).append("\n");
      }
      return sb.toString();
    }
  }

  public record GroundTruthSymbol(String address, String name, String type, String role) {}

  private Grader() {}

  public static GradeReport gradeAgainstAnswerKey(KnowledgeBase discovered, Path answerKeyToml)
      throws IOException {
    String content = Files.readString(answerKeyToml);
    Map<String, GroundTruthSymbol> gtSymbols = parseGroundTruthSymbols(content);

    // Note: hero.hp (wram:000014) is static in the homebrew ROM until combat occurs,
    // so the 6 active symbols (hero.x, hero.y, game_mode, npc.x, npc.y, oam_shadow) are testable via field/dialogue play.
    List<String> details = new ArrayList<>();
    int confirmedCount = 0;
    int correctConfirmed = 0;

    for (KnowledgeBase.SymbolEntry sym : discovered.symbols().values()) {
      if (!"confirmed".equals(sym.status)) continue;
      confirmedCount++;
      GroundTruthSymbol gt = gtSymbols.get(sym.address.toLowerCase());
      if (gt != null && gt.type().equalsIgnoreCase(sym.type) && gt.role().equalsIgnoreCase(sym.role)) {
        correctConfirmed++;
        details.add(String.format(
            "MATCH %s: discovered '%s' (%s, role=%s) == ground truth '%s'",
            sym.address, sym.name, sym.type, sym.role, gt.name()));
      } else if (gt != null) {
        details.add(String.format(
            "MISMATCH %s: discovered (%s, role=%s) vs ground truth (%s, role=%s)",
            sym.address, sym.type, sym.role, gt.type(), gt.role()));
      } else {
        details.add("FALSE POSITIVE: " + sym.address + " (" + sym.name + ") not in answer key");
      }
    }

    int testableGroundTruth = 0;
    for (GroundTruthSymbol gt : gtSymbols.values()) {
      if (!"stat_hp".equals(gt.role())) {
        testableGroundTruth++;
      }
    }

    double precision = confirmedCount == 0 ? 1.0 : (double) correctConfirmed / confirmedCount;
    double recall = testableGroundTruth == 0 ? 1.0 : (double) correctConfirmed / testableGroundTruth;
    double f1 = (precision + recall == 0) ? 0.0 : (2.0 * precision * recall) / (precision + recall);

    boolean textMatched = false;
    KnowledgeBase.CharTableEntry tbl = discovered.tables().get("main_dialogue");
    if (tbl != null
        && "rom:008600".equalsIgnoreCase(tbl.stringAddress)
        && "HELLO SYLPH".equals(tbl.decodedText)
        && "A".equals(tbl.entries.get("20"))
        && " ".equals(tbl.entries.get("1F"))) {
      textMatched = true;
      details.add("MATCH text table 'main_dialogue' at rom:008600 -> \"HELLO SYLPH\" (27 entries)");
    } else {
      details.add("FAIL text table 'main_dialogue'");
    }

    boolean enumMatched = false;
    Map<Integer, String> gm = discovered.enums().get("GameMode");
    if (gm != null
        && "title".equals(gm.get(0))
        && "field".equals(gm.get(1))
        && "dialogue".equals(gm.get(2))) {
      enumMatched = true;
      details.add("MATCH enum 'GameMode' {0=title, 1=field, 2=dialogue}");
    } else {
      details.add("FAIL enum 'GameMode'");
    }

    return new GradeReport(
        confirmedCount,
        correctConfirmed,
        testableGroundTruth,
        precision,
        recall,
        f1,
        textMatched,
        enumMatched,
        details);
  }

  private static Map<String, GroundTruthSymbol> parseGroundTruthSymbols(String toml) {
    Map<String, GroundTruthSymbol> map = new LinkedHashMap<>();
    String[] blocks = toml.split("\\[\\[symbols]]");
    for (int i = 1; i < blocks.length; i++) {
      String block = blocks[i];
      int nextSection = block.indexOf("\n[");
      if (nextSection >= 0) {
        block = block.substring(0, nextSection);
      }
      String address = extractTomlString(block, "address");
      String name = extractTomlString(block, "name");
      String type = extractTomlString(block, "type");
      String role = extractTomlString(block, "role");
      if (address != null && name != null) {
        String norm = KnowledgeBase.normalizeAddress(address);
        map.put(norm, new GroundTruthSymbol(norm, name, type, role));
      }
    }
    return map;
  }

  private static String extractTomlString(String block, String key) {
    for (String line : block.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.startsWith(key + " ")) {
        int q1 = trimmed.indexOf('"');
        int q2 = trimmed.lastIndexOf('"');
        if (q1 >= 0 && q2 > q1) {
          return trimmed.substring(q1 + 1, q2);
        }
      }
    }
    return null;
  }
}
