package sylph.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import sylph.core.Snes;
import sylph.debug.DebugTracer;
import sylph.discovery.KnowledgeBase;

/**
 * Compiled Sylph expression language (conditions, probes, scores, accept filters).
 *
 * <p>Grammar (lowest to highest precedence): {@code c ? a : b}; {@code ||}/{@code or};
 * {@code &&}/{@code and}; {@code !}/{@code not} (logical, applies to a whole comparison, as in the
 * legacy evaluator: {@code !hero.hp == 0} means {@code !(hero.hp == 0)}); comparisons
 * {@code == != < <= > >=} and {@code [not] in {a, b} | [a, b] | lo..hi} (set items may be ranges);
 * bitwise {@code |}, {@code ^}, {@code &}; shifts {@code << >>}; {@code + -}; {@code * / %}
 * (division by zero yields 0); unary {@code - ~ +}.
 *
 * <p>Operands: decimal / {@code 0x1F} / {@code $7E:0070} / {@code wram:0048} numbers, quoted
 * strings, {@code true}/{@code false}, variables ({@code sylph_sim} probe names, {@code matched},
 * {@code aborted}, {@code index}), KB symbol names ({@code hero.x}; enum-typed symbols compare with
 * labels: {@code game_mode == dialogue}), {@code frames} (absolute frame counter),
 * {@code frames_run} (frames since the step/branch started), {@code event}
 * ({@code event == 'fade_in'}) and functions {@code ram8 ram16 ram24 sram8 sram16} (WRAM),
 * {@code bus8 bus16 bus24} (any 24-bit bus address, side-effect free), {@code sym changed min max
 * abs bit lo hi}. A bare KB symbol name inside {@code ramN()}/{@code changed()} means that
 * symbol's address. Unknown bare identifiers are errors unless compared with an enum-typed value.
 *
 * <p>Compiled trees are immutable and cached, so evaluation is allocation-light and thread-safe
 * (used by parallel {@code sylph_sim} workers); per-thread state lives in {@link Ctx}.
 */
public final class ExprEvaluator {

  private ExprEvaluator() {}

  /**
   * Evaluation context. {@code framesRun} is mutable so one context can be reused per frame;
   * {@code vars} holds named values (probe results, {@code matched}, {@code aborted}, ...) that
   * shadow KB symbols. A context is confined to one thread (symbol lookups are memoized here).
   */
  public static final class Ctx {
    final Snes snes;
    final byte[] baselineWram;
    final List<DebugTracer.HardwareEvent> events;
    final KnowledgeBase kb;
    public int framesRun;
    public final Map<String, Long> vars = new java.util.HashMap<>();
    private final Map<String, Object> symMemo = new java.util.HashMap<>();
    private static final Object MISSING = new Object();

    public Ctx(Snes snes, byte[] baselineWram, List<DebugTracer.HardwareEvent> events, KnowledgeBase kb, int framesRun) {
      this.snes = snes;
      this.baselineWram = baselineWram;
      this.events = events;
      this.kb = kb;
      this.framesRun = framesRun;
    }

    /** Memoized KB symbol lookup (KnowledgeBase.findSymbolByName is a linear scan). */
    KnowledgeBase.SymbolEntry sym(String name) {
      if (kb == null || name == null) return null;
      Object o = symMemo.get(name);
      if (o == null) {
        KnowledgeBase.SymbolEntry e = kb.findSymbolByName(name);
        symMemo.put(name, e == null ? MISSING : e);
        return e;
      }
      return o == MISSING ? null : (KnowledgeBase.SymbolEntry) o;
    }

    public Ctx var(String name, long value) {
      vars.put(name, value);
      return this;
    }
  }

  /**
   * A runtime value: a number (optionally tagged with its KB symbol for enum-label comparison), a
   * string literal, an unresolved bare identifier (an enum label such as {@code dialogue}, else an
   * "unknown symbol" error when used as a number), or the special {@code event} marker.
   */
  static final class Val {
    final long n;
    final String s;
    final KnowledgeBase.SymbolEntry sym;
    final boolean event;
    final boolean ident;

    private Val(long n, String s, KnowledgeBase.SymbolEntry sym, boolean event, boolean ident) {
      this.n = n;
      this.s = s;
      this.sym = sym;
      this.event = event;
      this.ident = ident;
    }

    static Val num(long n) {
      return new Val(n, null, null, false, false);
    }

    static Val num(long n, KnowledgeBase.SymbolEntry sym) {
      return new Val(n, null, sym, false, false);
    }

    static Val str(String s) {
      return new Val(0, s, null, false, false);
    }

    static Val ident(String s) {
      return new Val(0, s, null, false, true);
    }

    static final Val EVENT = new Val(0, null, null, true, false);
    static final Val TRUE = num(1);
    static final Val FALSE = num(0);

    boolean isStr() {
      return s != null;
    }

    boolean truthy() {
      if (event) return false;
      if (ident) throw unknownSymbol(s);
      if (s != null) return !s.isEmpty();
      return n != 0;
    }
  }

  static IllegalArgumentException unknownSymbol(String name) {
    return new IllegalArgumentException("unknown symbol '" + name
        + "' (not a KB symbol, probe name or enum label; quote string literals)");
  }

  interface Node {
    Val eval(Ctx c);
  }

  private static final Map<String, Node> CACHE = new ConcurrentHashMap<>();

  /** Compiles (and caches) an expression. @throws IllegalArgumentException on syntax errors. */
  public static Node compile(String expr) {
    if (expr == null || expr.isBlank()) {
      throw new IllegalArgumentException("empty expression");
    }
    Node cached = CACHE.get(expr);
    if (cached != null) return cached;
    Node n = new Parser(expr).parseAll();
    if (CACHE.size() > 4096) CACHE.clear();
    CACHE.put(expr, n);
    return n;
  }

  /** Validates an expression without evaluating it (returns null if OK, else the error message). */
  public static String validate(String expr) {
    try {
      compile(expr);
      return null;
    } catch (IllegalArgumentException e) {
      return e.getMessage();
    }
  }

  public static boolean test(String expr, Ctx c) {
    return compile(expr).eval(c).truthy();
  }

  public static boolean test(Node n, Ctx c) {
    return n.eval(c).truthy();
  }

  /** Numeric value of an expression (strings that are not numbers evaluate to 0). */
  public static long value(String expr, Ctx c) {
    return value(compile(expr), c);
  }

  public static long value(Node n, Ctx c) {
    return num(n, c);
  }

  /**
   * Evaluates an expression for display: a number, or {@code "label (n)"} when the value is an
   * enum-typed KB symbol, or the string for string literals.
   */
  public static Object display(Node n, Ctx c) {
    Val v = n.eval(c);
    if (v.event) return "event";
    if (v.ident) throw unknownSymbol(v.s);
    if (v.isStr()) return v.s;
    if (v.sym != null && v.sym.enumName != null && c.kb != null) {
      Map<Integer, String> en = c.kb.enums().get(v.sym.enumName);
      String label = en == null ? null : en.get((int) v.n);
      if (label != null) return label + " (" + v.n + ")";
    }
    return v.n;
  }

  // -----------------------------------------------------------------------------------------------
  // Memory helpers
  // -----------------------------------------------------------------------------------------------

  static int wramOffset(long addr) {
    return (int) (addr & 0x1FFFF);
  }

  static int peek8(Snes s, int off) {
    return s.ram[off & 0x1FFFF] & 0xFF;
  }

  static int readSymbol(KnowledgeBase.SymbolEntry sym, Snes snes) {
    int off = sym.wramOffset();
    int val = (sym.byteSize() == 2) ? (peek8(snes, off) | (peek8(snes, off + 1) << 8)) : peek8(snes, off);
    if ("i16".equalsIgnoreCase(sym.type)) return (short) val;
    if ("i8".equalsIgnoreCase(sym.type)) return (byte) val;
    return val;
  }

  static long parseNumber(String raw) {
    String t = raw.trim().toLowerCase();
    if (t.startsWith("0x")) return Long.parseUnsignedLong(t.substring(2), 16);
    if (t.startsWith("$")) {
      String h = t.substring(1).replace(":", "");
      return Long.parseUnsignedLong(h, 16);
    }
    if (t.startsWith("wram:")) return Long.parseUnsignedLong(t.substring(5), 16);
    return Long.parseLong(t);
  }

  // -----------------------------------------------------------------------------------------------
  // Comparison semantics (enum labels, events, strings)
  // -----------------------------------------------------------------------------------------------

  static boolean valEquals(Val a, Val b, Ctx c) {
    if (a.event || b.event) {
      Val other = a.event ? b : a;
      if (c.events == null || other.s == null) return false;
      for (DebugTracer.HardwareEvent e : c.events) {
        if (e.type().equalsIgnoreCase(other.s)) return true;
      }
      return false;
    }
    if (a.isStr() && b.isStr()) {
      return a.s.equalsIgnoreCase(b.s);
    }
    if (a.isStr() || b.isStr()) {
      Val num = a.isStr() ? b : a;
      Val str = a.isStr() ? a : b;
      if (num.sym != null && num.sym.enumName != null && c.kb != null) {
        Map<Integer, String> en = c.kb.enums().get(num.sym.enumName);
        if (en != null) {
          for (Map.Entry<Integer, String> e : en.entrySet()) {
            if (e.getValue().equalsIgnoreCase(str.s)) return num.n == e.getKey();
          }
        }
      }
      try {
        return num.n == parseNumber(str.s);
      } catch (NumberFormatException e) {
        if (str.ident) throw unknownSymbol(str.s);
        if (num.sym != null && num.sym.enumName != null) {
          throw new IllegalArgumentException("'" + str.s + "' is not a label of enum " + num.sym.enumName
              + " (symbol " + num.sym.name + ")");
        }
        throw new IllegalArgumentException("cannot compare a number with '" + str.s + "'");
      }
    }
    return a.n == b.n;
  }

  // -----------------------------------------------------------------------------------------------
  // Parser
  // -----------------------------------------------------------------------------------------------

  private enum T { NUM, STR, ID, OP, LP, RP, LB, RB, LBK, RBK, COMMA, QM, COLON, RANGE, EOF }

  private record Tok(T t, String text, int pos) {}

  private static final class Lexer {
    final String s;
    int i;
    final List<Tok> out = new ArrayList<>();

    Lexer(String s) {
      this.s = s;
    }

    List<Tok> lex() {
      while (true) {
        skipWs();
        if (i >= s.length()) {
          out.add(new Tok(T.EOF, "", i));
          return out;
        }
        char ch = s.charAt(i);
        int start = i;
        if (Character.isDigit(ch)) {
          if (ch == '0' && i + 1 < s.length() && (s.charAt(i + 1) == 'x' || s.charAt(i + 1) == 'X')) {
            i += 2;
            while (i < s.length() && isHex(s.charAt(i))) i++;
          } else {
            while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
          }
          out.add(new Tok(T.NUM, s.substring(start, i), start));
        } else if (ch == '$') {
          i++;
          while (i < s.length() && isHex(s.charAt(i))) i++;
          if (i < s.length() && s.charAt(i) == ':') {
            i++;
            while (i < s.length() && isHex(s.charAt(i))) i++;
          }
          out.add(new Tok(T.NUM, s.substring(start, i), start));
        } else if (ch == '\'' || ch == '"') {
          i++;
          while (i < s.length() && s.charAt(i) != ch) i++;
          if (i >= s.length()) throw err("unterminated string", start);
          out.add(new Tok(T.STR, s.substring(start + 1, i), start));
          i++;
        } else if (Character.isLetter(ch) || ch == '_') {
          while (i < s.length() && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_'
              || (s.charAt(i) == '.' && i + 1 < s.length() && s.charAt(i + 1) != '.'))) {
            i++;
          }
          String id = s.substring(start, i);
          if (id.equalsIgnoreCase("wram") && i < s.length() && s.charAt(i) == ':') {
            i++;
            int hs = i;
            while (i < s.length() && isHex(s.charAt(i))) i++;
            out.add(new Tok(T.NUM, "wram:" + s.substring(hs, i), start));
          } else {
            out.add(new Tok(T.ID, id, start));
          }
        } else if (s.startsWith("..", i)) {
          i += 2;
          out.add(new Tok(T.RANGE, "..", start));
        } else {
          String two = i + 1 < s.length() ? s.substring(i, i + 2) : "";
          switch (two) {
            case "||", "&&", "==", "!=", ">=", "<=", "<<", ">>" -> {
              i += 2;
              out.add(new Tok(T.OP, two, start));
              continue;
            }
            default -> { }
          }
          i++;
          switch (ch) {
            case '(' -> out.add(new Tok(T.LP, "(", start));
            case ')' -> out.add(new Tok(T.RP, ")", start));
            case '{' -> out.add(new Tok(T.LB, "{", start));
            case '}' -> out.add(new Tok(T.RB, "}", start));
            case '[' -> out.add(new Tok(T.LBK, "[", start));
            case ']' -> out.add(new Tok(T.RBK, "]", start));
            case ',' -> out.add(new Tok(T.COMMA, ",", start));
            case '?' -> out.add(new Tok(T.QM, "?", start));
            case ':' -> out.add(new Tok(T.COLON, ":", start));
            case '!', '~', '-', '+', '*', '/', '%', '&', '|', '^', '<', '>', '=' -> {
              if (ch == '=') throw err("use '==' for comparison", start);
              out.add(new Tok(T.OP, String.valueOf(ch), start));
            }
            default -> throw err("unexpected character '" + ch + "'", start);
          }
        }
      }
    }

    void skipWs() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
    }

    static boolean isHex(char c) {
      return Character.isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    IllegalArgumentException err(String msg, int pos) {
      return new IllegalArgumentException("expression error at " + pos + ": " + msg + " in '" + s + "'");
    }
  }

  private static final class Parser {
    final String src;
    final List<Tok> toks;
    int p;

    Parser(String src) {
      this.src = src;
      this.toks = new Lexer(src).lex();
    }

    Node parseAll() {
      Node n = ternary();
      if (peek().t != T.EOF) throw err("unexpected '" + peek().text + "'");
      return n;
    }

    Tok peek() {
      return toks.get(p);
    }

    Tok next() {
      return toks.get(p++);
    }

    boolean isOp(String op) {
      Tok t = peek();
      return t.t == T.OP && t.text.equals(op);
    }

    boolean isKw(String kw) {
      Tok t = peek();
      return t.t == T.ID && t.text.equalsIgnoreCase(kw);
    }

    IllegalArgumentException err(String msg) {
      return new IllegalArgumentException(
          "expression error at " + peek().pos + ": " + msg + " in '" + src + "'");
    }

    void expect(T t, String what) {
      if (peek().t != t) throw err("expected " + what);
      p++;
    }

    Node ternary() {
      Node c = or();
      if (peek().t == T.QM) {
        p++;
        Node a = ternary();
        expect(T.COLON, "':'");
        Node b = ternary();
        return ctx -> c.eval(ctx).truthy() ? a.eval(ctx) : b.eval(ctx);
      }
      return c;
    }

    Node or() {
      Node l = and();
      while (isOp("||") || isKw("or")) {
        p++;
        Node a = l;
        Node b = and();
        l = ctx -> (a.eval(ctx).truthy() || b.eval(ctx).truthy()) ? Val.TRUE : Val.FALSE;
      }
      return l;
    }

    Node and() {
      Node l = not();
      while (isOp("&&") || isKw("and")) {
        p++;
        Node a = l;
        Node b = not();
        l = ctx -> (a.eval(ctx).truthy() && b.eval(ctx).truthy()) ? Val.TRUE : Val.FALSE;
      }
      return l;
    }

    Node not() {
      if (isOp("!") || (isKw("not") && !(p + 1 < toks.size() && toks.get(p + 1).t == T.ID
          && toks.get(p + 1).text.equalsIgnoreCase("in")))) {
        p++;
        Node inner = not();
        return ctx -> inner.eval(ctx).truthy() ? Val.FALSE : Val.TRUE;
      }
      return cmp();
    }

    Node cmp() {
      Node l = bitOr();
      Tok t = peek();
      if (t.t == T.OP && (t.text.equals("==") || t.text.equals("!=") || t.text.equals("<")
          || t.text.equals("<=") || t.text.equals(">") || t.text.equals(">="))) {
        p++;
        Node r = bitOr();
        String op = t.text;
        return ctx -> {
          Val a = l.eval(ctx);
          Val b = r.eval(ctx);
          boolean res = switch (op) {
            case "==" -> valEquals(a, b, ctx);
            case "!=" -> !valEquals(a, b, ctx);
            default -> {
              if (a.event || b.event) yield false;
              int cmpv = Long.compare(toNum(a), toNum(b));
              yield switch (op) {
                case "<" -> cmpv < 0;
                case "<=" -> cmpv <= 0;
                case ">" -> cmpv > 0;
                default -> cmpv >= 0;
              };
            }
          };
          return res ? Val.TRUE : Val.FALSE;
        };
      }
      boolean negate = false;
      if (isKw("not") && p + 1 < toks.size() && toks.get(p + 1).t == T.ID
          && toks.get(p + 1).text.equalsIgnoreCase("in")) {
        p += 2;
        negate = true;
      } else if (isKw("in")) {
        p++;
      } else {
        return l;
      }
      Node member = setMembership(l);
      boolean neg = negate;
      return ctx -> member.eval(ctx).truthy() != neg ? Val.TRUE : Val.FALSE;
    }

    Node setMembership(Node l) {
      if (peek().t == T.LB || peek().t == T.LBK) {
        T close = peek().t == T.LB ? T.RB : T.RBK;
        p++;
        List<Node> items = new ArrayList<>();
        if (peek().t != close) {
          items.add(rangeOrValue());
          while (peek().t == T.COMMA) {
            p++;
            items.add(rangeOrValue());
          }
        }
        expect(close, close == T.RB ? "'}'" : "']'");
        return ctx -> {
          Val v = l.eval(ctx);
          for (Node it : items) {
            if (it instanceof RangeNode rn) {
              if (!v.event && rn.contains(toNum(v), ctx)) return Val.TRUE;
            } else if (valEquals(v, it.eval(ctx), ctx)) {
              return Val.TRUE;
            }
          }
          return Val.FALSE;
        };
      }
      Node lo = add();
      if (peek().t != T.RANGE) throw err("expected a set {..}, a list [..] or a range lo..hi after 'in'");
      p++;
      Node hi = add();
      RangeNode rn = new RangeNode(lo, hi);
      return ctx -> {
        Val v = l.eval(ctx);
        return (!v.event && rn.contains(toNum(v), ctx)) ? Val.TRUE : Val.FALSE;
      };
    }

    Node rangeOrValue() {
      Node a = bitOr();
      if (peek().t == T.RANGE) {
        p++;
        Node b = bitOr();
        return new RangeNode(a, b);
      }
      return a;
    }

    Node bitOr() {
      Node l = bitXor();
      while (isOp("|")) {
        p++;
        Node a = l;
        Node b = bitXor();
        l = ctx -> Val.num(num(a, ctx) | num(b, ctx));
      }
      return l;
    }

    Node bitXor() {
      Node l = bitAnd();
      while (isOp("^")) {
        p++;
        Node a = l;
        Node b = bitAnd();
        l = ctx -> Val.num(num(a, ctx) ^ num(b, ctx));
      }
      return l;
    }

    Node bitAnd() {
      Node l = shift();
      while (isOp("&")) {
        p++;
        Node a = l;
        Node b = shift();
        l = ctx -> Val.num(num(a, ctx) & num(b, ctx));
      }
      return l;
    }

    Node shift() {
      Node l = add();
      while (isOp("<<") || isOp(">>")) {
        boolean left = next().text.equals("<<");
        Node a = l;
        Node b = add();
        l = left ? ctx -> Val.num(num(a, ctx) << num(b, ctx)) : ctx -> Val.num(num(a, ctx) >> num(b, ctx));
      }
      return l;
    }

    Node add() {
      Node l = mul();
      while (isOp("+") || isOp("-")) {
        boolean plus = next().text.equals("+");
        Node a = l;
        Node b = mul();
        l = plus ? ctx -> Val.num(num(a, ctx) + num(b, ctx)) : ctx -> Val.num(num(a, ctx) - num(b, ctx));
      }
      return l;
    }

    Node mul() {
      Node l = unary();
      while (isOp("*") || isOp("/") || isOp("%")) {
        String op = next().text;
        Node a = l;
        Node b = unary();
        l = switch (op) {
          case "*" -> ctx -> Val.num(num(a, ctx) * num(b, ctx));
          case "/" -> ctx -> {
            long d = num(b, ctx);
            return Val.num(d == 0 ? 0 : num(a, ctx) / d);
          };
          default -> ctx -> {
            long d = num(b, ctx);
            return Val.num(d == 0 ? 0 : num(a, ctx) % d);
          };
        };
      }
      return l;
    }

    Node unary() {
      if (isOp("-")) {
        p++;
        Node n = unary();
        return ctx -> Val.num(-num(n, ctx));
      }
      if (isOp("+")) {
        p++;
        return unary();
      }
      if (isOp("~")) {
        p++;
        Node n = unary();
        return ctx -> Val.num(~num(n, ctx));
      }
      return primary();
    }

    Node primary() {
      Tok t = next();
      switch (t.t) {
        case NUM -> {
          long v;
          try {
            v = parseNumber(t.text);
          } catch (NumberFormatException e) {
            throw new IllegalArgumentException("expression error at " + t.pos + ": bad number '" + t.text + "'");
          }
          Val val = Val.num(v);
          return ctx -> val;
        }
        case STR -> {
          Val val = Val.str(t.text);
          return ctx -> val;
        }
        case LP -> {
          Node n = ternary();
          expect(T.RP, "')'");
          return n;
        }
        case ID -> {
          String id = t.text;
          if (peek().t == T.LP) {
            p++;
            List<Node> args = new ArrayList<>();
            List<String> rawIdents = new ArrayList<>();
            if (peek().t != T.RP) {
              parseArg(args, rawIdents);
              while (peek().t == T.COMMA) {
                p++;
                parseArg(args, rawIdents);
              }
            }
            expect(T.RP, "')'");
            return function(id, args, rawIdents, t.pos);
          }
          return identifier(id);
        }
        default -> throw new IllegalArgumentException(
            "expression error at " + t.pos + ": unexpected '" + t.text + "' in '" + src + "'");
      }
    }

    /** Parses one call argument; remembers its raw text when it is a single identifier/string token. */
    void parseArg(List<Node> args, List<String> rawIdents) {
      int start = p;
      Tok first = peek();
      args.add(ternary());
      boolean single = p == start + 1 && (first.t == T.ID || first.t == T.STR);
      rawIdents.add(single ? first.text : null);
    }

    Node identifier(String id) {
      String low = id.toLowerCase();
      switch (low) {
        case "true" -> {
          return ctx -> Val.TRUE;
        }
        case "false" -> {
          return ctx -> Val.FALSE;
        }
        case "frames" -> {
          return ctx -> Val.num(ctx.snes.frames);
        }
        case "frames_run" -> {
          return ctx -> Val.num(ctx.framesRun);
        }
        case "event" -> {
          return ctx -> Val.EVENT;
        }
        default -> { }
      }
      return ctx -> {
        Long v = ctx.vars.isEmpty() ? null : ctx.vars.get(id);
        if (v != null) return Val.num(v);
        KnowledgeBase.SymbolEntry sym = ctx.sym(id);
        if (sym != null) return Val.num(readSymbol(sym, ctx.snes), sym);
        return Val.ident(id);
      };
    }

    /** Address argument: bare KB symbol name (or quoted name) means its address; else a number. */
    Node addressArg(Node arg, String rawIdent) {
      return ctx -> {
        if (rawIdent != null) {
          KnowledgeBase.SymbolEntry sym = ctx.sym(rawIdent);
          if (sym != null) return Val.num(sym.wramOffset());
        }
        Val v = arg.eval(ctx);
        if (v.isStr()) {
          try {
            return Val.num(wramOffset(parseNumber(v.s)));
          } catch (NumberFormatException e) {
            throw unknownSymbol(v.s);
          }
        }
        return Val.num(wramOffset(v.n));
      };
    }

    Node function(String name, List<Node> args, List<String> raw, int pos) {
      String f = name.toLowerCase();
      java.util.function.IntFunction<Node> addr = i -> addressArg(args.get(i), raw.get(i));
      switch (f) {
        case "ram8", "ram16", "ram24", "sram8", "sram16" -> {
          need(f, args, 1, pos);
          Node a = addr.apply(0);
          return ctx -> {
            long off = a.eval(ctx).n;
            if (off < 0) return Val.num(0);
            int o = (int) off;
            Snes s = ctx.snes;
            return switch (f) {
              case "ram8" -> Val.num(peek8(s, o));
              case "ram16" -> Val.num(peek8(s, o) | (peek8(s, o + 1) << 8));
              case "ram24" -> Val.num(peek8(s, o) | (peek8(s, o + 1) << 8) | (peek8(s, o + 2) << 16));
              case "sram8" -> Val.num((byte) peek8(s, o));
              default -> Val.num((short) (peek8(s, o) | (peek8(s, o + 1) << 8)));
            };
          };
        }
        case "bus8", "bus16", "bus24" -> {
          need(f, args, 1, pos);
          Node a = args.get(0);
          return ctx -> {
            int adr = (int) (num(a, ctx) & 0xFFFFFF);
            Snes s = ctx.snes;
            return switch (f) {
              case "bus8" -> Val.num(s.peek(adr) & 0xFF);
              case "bus16" -> Val.num((s.peek(adr) & 0xFF) | ((s.peek((adr + 1) & 0xFFFFFF) & 0xFF) << 8));
              default -> Val.num((s.peek(adr) & 0xFF) | ((s.peek((adr + 1) & 0xFFFFFF) & 0xFF) << 8)
                  | ((s.peek((adr + 2) & 0xFFFFFF) & 0xFF) << 16));
            };
          };
        }
        case "changed" -> {
          need(f, args, 1, pos);
          Node a = addr.apply(0);
          return ctx -> {
            long off = a.eval(ctx).n;
            if (ctx.baselineWram == null || off < 0 || off >= ctx.baselineWram.length) return Val.FALSE;
            int o = (int) off;
            return (peek8(ctx.snes, o) != (ctx.baselineWram[o] & 0xFF)) ? Val.TRUE : Val.FALSE;
          };
        }
        case "sym" -> {
          need(f, args, 1, pos);
          String symName = raw.get(0);
          Node a = args.get(0);
          return ctx -> {
            String nm = symName;
            if (nm == null) {
              Val v = a.eval(ctx);
              nm = v.isStr() ? v.s : String.valueOf(v.n);
            }
            KnowledgeBase.SymbolEntry sym = ctx.sym(nm);
            if (sym != null) return Val.num(readSymbol(sym, ctx.snes), sym);
            throw unknownSymbol(nm);
          };
        }
        case "min", "max" -> {
          if (args.isEmpty()) throw new IllegalArgumentException("expression error at " + pos + ": " + f + "() needs arguments");
          boolean isMin = f.equals("min");
          return ctx -> {
            long best = num(args.get(0), ctx);
            for (int i = 1; i < args.size(); i++) {
              long v = num(args.get(i), ctx);
              best = isMin ? Math.min(best, v) : Math.max(best, v);
            }
            return Val.num(best);
          };
        }
        case "abs" -> {
          need(f, args, 1, pos);
          Node a = args.get(0);
          return ctx -> Val.num(Math.abs(num(a, ctx)));
        }
        case "bit" -> {
          need(f, args, 2, pos);
          Node a = args.get(0);
          Node b = args.get(1);
          return ctx -> Val.num((num(a, ctx) >> num(b, ctx)) & 1);
        }
        case "lo" -> {
          need(f, args, 1, pos);
          Node a = args.get(0);
          return ctx -> Val.num(num(a, ctx) & 0xFF);
        }
        case "hi" -> {
          need(f, args, 1, pos);
          Node a = args.get(0);
          return ctx -> Val.num((num(a, ctx) >> 8) & 0xFF);
        }
        default -> throw new IllegalArgumentException(
            "expression error at " + pos + ": unknown function '" + name + "' in '" + src + "'");
      }
    }

    void need(String f, List<Node> args, int n, int pos) {
      if (args.size() != n) {
        throw new IllegalArgumentException(
            "expression error at " + pos + ": " + f + "() takes " + n + " argument(s) in '" + src + "'");
      }
    }
  }

  private static long num(Node n, Ctx c) {
    return toNum(n.eval(c));
  }

  /** Numeric view of a value: numeric strings parse, idents/other strings are errors. */
  static long toNum(Val v) {
    if (v.event) return 0;
    if (v.isStr()) {
      try {
        return parseNumber(v.s);
      } catch (NumberFormatException e) {
        if (v.ident) throw unknownSymbol(v.s);
        throw new IllegalArgumentException("expected a number, got '" + v.s + "'");
      }
    }
    return v.n;
  }

  private static final class RangeNode implements Node {
    final Node lo;
    final Node hi;

    RangeNode(Node lo, Node hi) {
      this.lo = lo;
      this.hi = hi;
    }

    boolean contains(long v, Ctx c) {
      return v >= num(lo, c) && v <= num(hi, c);
    }

    @Override
    public Val eval(Ctx c) {
      return Val.num(num(lo, c));
    }
  }
}
