package sylph.agent;

import java.util.List;
import java.util.Map;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.KnowledgeBase;

/**
 * Evaluates stop/goal condition expressions for {@code sylph_step(until)}, {@code sylph_run_until},
 * {@code sylph_plan}, {@code sylph_sim} and {@code PluginContext.evaluate}.
 *
 * <p>Since 2026-11-16 this delegates to the compiled {@link ExprEvaluator} grammar (arithmetic,
 * bitwise ops, {@code in {..}} sets / {@code lo..hi} ranges, ternary, {@code frames},
 * {@code ram8/16/24}, {@code bus8/16/24}, {@code sym()}, {@code changed()}, {@code event == '..'},
 * enum labels). Unknown symbols and syntax errors now raise {@link IllegalArgumentException}
 * instead of silently evaluating to false. The previous string-splitting evaluator is kept as
 * {@link #legacyEvaluate} and can be re-enabled with {@code -Dsylph.legacyConditions=true}.
 */
public final class ConditionEvaluator {

  private ConditionEvaluator() {}

  private static final boolean LEGACY = Boolean.getBoolean("sylph.legacyConditions");

  public static boolean evaluate(
      String expr,
      Snes snes,
      byte[] baselineWram,
      List<DebugTracer.HardwareEvent> frameEvents,
      KnowledgeBase kb) {
    if (expr == null || expr.isBlank()) {
      return false;
    }
    if (LEGACY) {
      return legacyEvaluate(expr, snes, baselineWram, frameEvents, kb);
    }
    return ExprEvaluator.test(expr, new ExprEvaluator.Ctx(snes, baselineWram, frameEvents, kb, 0));
  }

  /** Numeric value of an expression (e.g. {@code "ram16(0x7E0010) - 3"}). */
  public static long value(String expr, Snes snes, KnowledgeBase kb) {
    return ExprEvaluator.value(expr, new ExprEvaluator.Ctx(snes, null, null, kb, 0));
  }

  /** Pre-2026-11-16 string-splitting evaluator (no arithmetic; unknown symbols evaluate to false). */
  static boolean legacyEvaluate(
      String expr,
      Snes snes,
      byte[] baselineWram,
      List<DebugTracer.HardwareEvent> frameEvents,
      KnowledgeBase kb) {
    if (expr == null || expr.isBlank()) {
      return false;
    }
    String s = expr.trim();

    // Handle OR (||)
    int orIdx = findTopLevelOp(s, "||");
    if (orIdx >= 0) {
      return legacyEvaluate(s.substring(0, orIdx), snes, baselineWram, frameEvents, kb)
          || legacyEvaluate(s.substring(orIdx + 2), snes, baselineWram, frameEvents, kb);
    }

    // Handle AND (&&)
    int andIdx = findTopLevelOp(s, "&&");
    if (andIdx >= 0) {
      return legacyEvaluate(s.substring(0, andIdx), snes, baselineWram, frameEvents, kb)
          && legacyEvaluate(s.substring(andIdx + 2), snes, baselineWram, frameEvents, kb);
    }

    // Strip outer parens
    if (s.startsWith("(") && s.endsWith(")") && matchingCloseParen(s, 0) == s.length() - 1) {
      return legacyEvaluate(s.substring(1, s.length() - 1), snes, baselineWram, frameEvents, kb);
    }

    // Handle NOT (!)
    if (s.startsWith("!")) {
      return !legacyEvaluate(s.substring(1), snes, baselineWram, frameEvents, kb);
    }

    // Handle changed(addr)
    if (s.startsWith("changed(") && s.endsWith(")")) {
      String inner = s.substring(8, s.length() - 1).trim();
      int offset = parseWramOffset(inner, kb);
      if (baselineWram == null || offset < 0 || offset >= baselineWram.length) return false;
      return (snes.ram[offset] & 0xFF) != (baselineWram[offset] & 0xFF);
    }

    // Handle comparison operators: ==, !=, >=, <=, >, <
    for (String op : new String[] {"==", "!=", ">=", "<=", ">", "<"}) {
      int idx = s.indexOf(op);
      if (idx > 0) {
        String lhs = s.substring(0, idx).trim();
        String rhs = s.substring(idx + op.length()).trim();
        return evalComparison(lhs, op, rhs, snes, frameEvents, kb);
      }
    }

    return false;
  }

  private static boolean evalComparison(
      String lhs,
      String op,
      String rhs,
      Snes snes,
      List<DebugTracer.HardwareEvent> frameEvents,
      KnowledgeBase kb) {
    // 1. event == '...'
    if ("event".equalsIgnoreCase(lhs)) {
      String target = stripQuotes(rhs);
      if (frameEvents == null) return false;
      boolean anyMatch = frameEvents.stream().anyMatch(e -> e.type().equalsIgnoreCase(target));
      return "==".equals(op) ? anyMatch : !anyMatch;
    }

    // 2. sym('name') or bare KB symbol comparison (supports enum label or numeric value)
    KnowledgeBase.SymbolEntry lhsSym = null;
    if (lhs.startsWith("sym(") && lhs.endsWith(")")) {
      String symName = stripQuotes(lhs.substring(4, lhs.length() - 1).trim());
      if (kb == null) return false;
      lhsSym = kb.findSymbolByName(symName);
      if (lhsSym == null) return false;
    } else if (kb != null) {
      lhsSym = kb.findSymbolByName(stripQuotes(lhs));
    }
    if (lhsSym != null) {
      int val = readTypedSymbolValue(lhsSym, snes);
      String rhsUnquoted = stripQuotes(rhs);
      if (lhsSym.enumName != null && kb.enums().containsKey(lhsSym.enumName)) {
        Map<Integer, String> enumMap = kb.enums().get(lhsSym.enumName);
        for (Map.Entry<Integer, String> entry : enumMap.entrySet()) {
          if (entry.getValue().equalsIgnoreCase(rhsUnquoted)) {
            return compareInts(val, op, entry.getKey());
          }
        }
      }
      int rhsInt = evalNumeric(rhsUnquoted, snes, kb);
      return compareInts(val, op, rhsInt);
    }

    // 3. Numeric LHS & RHS
    int leftVal = evalNumeric(lhs, snes, kb);
    int rightVal = evalNumeric(rhs, snes, kb);
    return compareInts(leftVal, op, rightVal);
  }

  private static int readTypedSymbolValue(KnowledgeBase.SymbolEntry sym, Snes snes) {
    int offset = sym.wramOffset();
    int busAddr = 0x7E0000 | (offset & 0x1FFFF);
    int val = (sym.byteSize() == 2) ? snes.peek16(busAddr) : snes.peek(busAddr);
    if ("i16".equalsIgnoreCase(sym.type)) return (short) val;
    if ("i8".equalsIgnoreCase(sym.type)) return (byte) val;
    return val;
  }

  private static int evalNumeric(String token, Snes snes, KnowledgeBase kb) {
    String t = token.trim();
    if ("frames".equalsIgnoreCase(t)) {
      return snes.frames;
    }
    if (t.startsWith("sym(") && t.endsWith(")") && kb != null) {
      KnowledgeBase.SymbolEntry sym = kb.findSymbolByName(stripQuotes(t.substring(4, t.length() - 1).trim()));
      if (sym != null) return readTypedSymbolValue(sym, snes);
    }
    if (t.startsWith("ram8(") && t.endsWith(")")) {
      int off = parseWramOffset(t.substring(5, t.length() - 1).trim(), kb);
      return snes.peek(0x7E0000 | (off & 0x1FFFF));
    }
    if (t.startsWith("ram16(") && t.endsWith(")")) {
      int off = parseWramOffset(t.substring(6, t.length() - 1).trim(), kb);
      return snes.peek16(0x7E0000 | (off & 0x1FFFF));
    }
    if (t.startsWith("sram16(") && t.endsWith(")")) {
      int off = parseWramOffset(t.substring(7, t.length() - 1).trim(), kb);
      return (short) snes.peek16(0x7E0000 | (off & 0x1FFFF));
    }
    if (kb != null) {
      KnowledgeBase.SymbolEntry sym = kb.findSymbolByName(stripQuotes(t));
      if (sym != null) return readTypedSymbolValue(sym, snes);
    }
    return parseNumber(t);
  }

  private static int parseWramOffset(String addrToken, KnowledgeBase kb) {
    String clean = stripQuotes(addrToken.trim());
    if (kb != null) {
      KnowledgeBase.SymbolEntry sym = kb.findSymbolByName(clean);
      if (sym != null) return sym.wramOffset();
    }
    int raw = parseNumber(clean);
    if ((raw & 0xFE0000) == 0x7E0000) {
      return raw & 0x1FFFF;
    }
    return raw & 0x1FFFF;
  }

  private static int parseNumber(String s) {
    String clean = s.trim().toLowerCase();
    if (clean.startsWith("0x")) {
      return Integer.parseUnsignedInt(clean.substring(2), 16);
    }
    if (clean.startsWith("$")) {
      return Integer.parseUnsignedInt(clean.substring(1), 16);
    }
    if (clean.startsWith("wram:")) {
      return Integer.parseUnsignedInt(clean.substring(5), 16);
    }
    return Integer.parseInt(clean);
  }

  private static boolean compareInts(int a, String op, int b) {
    return switch (op) {
      case "==" -> a == b;
      case "!=" -> a != b;
      case ">=" -> a >= b;
      case "<=" -> a <= b;
      case ">" -> a > b;
      case "<" -> a < b;
      default -> false;
    };
  }

  private static String stripQuotes(String s) {
    String t = s.trim();
    if ((t.startsWith("'") && t.endsWith("'")) || (t.startsWith("\"") && t.endsWith("\""))) {
      return t.substring(1, t.length() - 1);
    }
    return t;
  }

  private static int findTopLevelOp(String s, String op) {
    int depth = 0;
    boolean inQuote = false;
    char quoteChar = 0;
    for (int i = 0; i <= s.length() - op.length(); i++) {
      char c = s.charAt(i);
      if (inQuote) {
        if (c == quoteChar) inQuote = false;
        continue;
      }
      if (c == '\'' || c == '"') {
        inQuote = true;
        quoteChar = c;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      } else if (depth == 0 && s.startsWith(op, i)) {
        return i;
      }
    }
    return -1;
  }

  private static int matchingCloseParen(String s, int openIdx) {
    int depth = 0;
    for (int i = openIdx; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '(') depth++;
      else if (c == ')') {
        depth--;
        if (depth == 0) return i;
      }
    }
    return -1;
  }
}
