package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A small, tolerant Python parser (indentation aware). It builds a syntax tree only - imported code is never
 * executed. Statements that cannot be parsed are reported and skipped; the rest of the file is still read.
 */
final class PyParser {

    // ====================================================================================== AST

    abstract static class N {
        int line;
        String text = "";
    }

    static final class Str extends N {
        final String v;
        Str(String v) { this.v = v; }
    }

    /** f-string: parts are String chunks and {@link FPart} placeholders. */
    static final class FStr extends N {
        final List<Object> parts = new ArrayList<>();
    }

    static final class FPart {
        N expr;
        String conv;
        String spec;
    }

    static final class Num extends N {
        final String raw;
        final double v;
        final boolean isInt;
        Num(String raw, double v, boolean isInt) { this.raw = raw; this.v = v; this.isInt = isInt; }
    }

    static final class Const extends N {      // True, False, None
        final String name;
        Const(String name) { this.name = name; }
    }

    static final class Name extends N {
        final String id;
        Name(String id) { this.id = id; }
    }

    static final class Attr extends N {
        final N obj;
        final String name;
        Attr(N obj, String name) { this.obj = obj; this.name = name; }
    }

    static final class Sub extends N {
        final N obj;
        final N idx;
        Sub(N obj, N idx) { this.obj = obj; this.idx = idx; }
    }

    static final class Call extends N {
        final N fn;
        final List<N> args = new ArrayList<>();
        final LinkedHashMap<String, N> kwargs = new LinkedHashMap<>();
        final List<N> starKw = new ArrayList<>();      // **expr
        boolean hasStar;                                // *expr among the positionals
        Call(N fn) { this.fn = fn; }
    }

    static final class Dict extends N {
        final List<N> keys = new ArrayList<>();         // null key = ** spread
        final List<N> values = new ArrayList<>();
    }

    static final class Seq extends N {                  // list, tuple, set
        final String kind;
        final List<N> items = new ArrayList<>();
        Seq(String kind) { this.kind = kind; }
    }

    static final class Star extends N {
        final N e;
        Star(N e) { this.e = e; }
    }

    static final class Bin extends N {
        final String op;
        final N l;
        final N r;
        Bin(String op, N l, N r) { this.op = op; this.l = l; this.r = r; }
    }

    static final class Un extends N {
        final String op;
        final N e;
        Un(String op, N e) { this.op = op; this.e = e; }
    }

    static final class IfExp extends N {
        final N c;
        final N a;
        final N b;
        IfExp(N c, N a, N b) { this.c = c; this.a = a; this.b = b; }
    }

    static final class Lambda extends N {
        final List<String> params = new ArrayList<>();
        N body;
    }

    static final class Raw extends N {
        Raw(String t) { this.text = t; }
    }

    abstract static class S {
        int line;
    }

    static final class Assign extends S {
        final List<N> targets = new ArrayList<>();
        N value;
        String op = "=";
    }

    static final class ExprS extends S {
        final N e;
        ExprS(N e) { this.e = e; }
    }

    static final class If extends S {
        N cond;
        List<S> then = new ArrayList<>();
        List<S> otherwise = new ArrayList<>();
    }

    static final class For extends S {
        N target;
        N iter;
        List<S> body = new ArrayList<>();
        List<S> orelse = new ArrayList<>();
    }

    static final class While extends S {
        N cond;
        List<S> body = new ArrayList<>();
    }

    static final class With extends S {
        final List<N> items = new ArrayList<>();
        final List<N> names = new ArrayList<>();       // null entries when there is no "as"
        List<S> body = new ArrayList<>();
    }

    static final class Try extends S {
        List<S> body = new ArrayList<>();
        final List<List<S>> handlers = new ArrayList<>();
        List<S> orelse = new ArrayList<>();
        List<S> fin = new ArrayList<>();
    }

    static final class FuncDef extends S {
        String name;
        final List<String> params = new ArrayList<>();
        final List<N> defaults = new ArrayList<>();
        final List<N> decorators = new ArrayList<>();
        List<S> body = new ArrayList<>();
    }

    static final class ClassDef extends S {
        String name;
        final List<N> bases = new ArrayList<>();
        final List<N> decorators = new ArrayList<>();
        List<S> body = new ArrayList<>();
    }

    static final class Return extends S {
        N e;
    }

    static final class Imp extends S {
        String module = "";
        final List<String[]> names = new ArrayList<>();      // {imported, local}; "*" for star
        boolean from;
    }

    static final class Other extends S { }

    static final class Program {
        final List<S> body = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
    }

    // ====================================================================================== lexer

    private enum T { NAME, NUM, STR, OP, NEWLINE, INDENT, DEDENT, EOF }

    private static final class FExpr {
        final String src;
        final String conv;
        final String spec;
        final int line;
        FExpr(String src, String conv, String spec, int line) { this.src = src; this.conv = conv; this.spec = spec; this.line = line; }
    }

    private static final class Tok {
        final T type;
        final String text;
        final int line;
        final int pos;
        int end;
        boolean fstring;
        List<Object> parts;
        Tok(T type, String text, int line, int pos) { this.type = type; this.text = text; this.line = line; this.pos = pos; }
    }

    private static final String[] OPS = {"**=", "//=", ">>=", "<<=", "...", "->", ":=", "**", "//", "==", "!=", "<=", ">=",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", "<<", ">>", "@="};

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList("and", "or", "not", "in", "is", "if", "else",
            "elif", "for", "while", "def", "class", "return", "lambda", "with", "as", "try", "except", "finally", "import",
            "from", "pass", "break", "continue", "raise", "global", "nonlocal", "assert", "del", "yield", "await", "async"));

    private static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ParseError(String m) { super(m, null, false, false); }
    }

    private static List<Tok> lex(String s, List<String> errors) {
        List<Tok> out = new ArrayList<>();
        List<Integer> indents = new ArrayList<>();
        indents.add(0);
        int i = 0;
        int n = s.length();
        int line = 1;
        int depth = 0;
        boolean lineStart = true;
        while (i < n) {
            if (lineStart && depth == 0) {
                int col = 0;
                int j = i;
                while (j < n && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) {
                    col += s.charAt(j) == '\t' ? 8 - (col % 8) : 1;
                    j++;
                }
                if (j >= n) {
                    i = j;
                    break;
                }
                char c = s.charAt(j);
                if (c == '\n' || c == '\r' || c == '#') {
                    while (j < n && s.charAt(j) != '\n') {
                        j++;
                    }
                    i = j + 1;
                    line++;
                    continue;
                }
                i = j;
                if (col > indents.get(indents.size() - 1)) {
                    indents.add(col);
                    out.add(tok(T.INDENT, "", line, i));
                } else {
                    while (col < indents.get(indents.size() - 1)) {
                        indents.remove(indents.size() - 1);
                        out.add(tok(T.DEDENT, "", line, i));
                    }
                }
                lineStart = false;
            }
            char c = s.charAt(i);
            if (c == '\n') {
                line++;
                i++;
                if (depth == 0) {
                    if (!out.isEmpty() && out.get(out.size() - 1).type != T.NEWLINE && out.get(out.size() - 1).type != T.INDENT
                            && out.get(out.size() - 1).type != T.DEDENT) {
                        out.add(tok(T.NEWLINE, "", line - 1, i));
                    }
                    lineStart = true;
                }
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\f') {
                i++;
                continue;
            }
            if (c == '#') {
                while (i < n && s.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '\\' && i + 1 < n && (s.charAt(i + 1) == '\n' || s.charAt(i + 1) == '\r')) {
                i += s.charAt(i + 1) == '\r' && i + 2 < n && s.charAt(i + 2) == '\n' ? 3 : 2;
                line++;
                continue;
            }
            int start = i;
            // string with optional prefix
            int q = i;
            while (q < n && q - i < 3 && "rRbBuUfF".indexOf(s.charAt(q)) >= 0) {
                q++;
            }
            if (q < n && (s.charAt(q) == '"' || s.charAt(q) == '\'') && (q == i || q - i <= 2)) {
                String prefix = s.substring(i, q).toLowerCase();
                char quote = s.charAt(q);
                boolean triple = s.startsWith(String.valueOf(quote) + quote + quote, q);
                int bodyStart = q + (triple ? 3 : 1);
                int k = bodyStart;
                StringBuilder raw = new StringBuilder();
                while (k < n) {
                    char ch = s.charAt(k);
                    if (ch == '\\' && k + 1 < n) {
                        raw.append(ch).append(s.charAt(k + 1));
                        k += 2;
                        continue;
                    }
                    if (triple ? s.startsWith(String.valueOf(quote) + quote + quote, k) : ch == quote) {
                        break;
                    }
                    if (!triple && ch == '\n') {
                        break;
                    }
                    raw.append(ch);
                    k++;
                }
                Tok t = tok(T.STR, "", line, start);
                boolean isRaw = prefix.contains("r");
                if (prefix.contains("f")) {
                    t.fstring = true;
                    t.parts = fparts(raw.toString(), isRaw, line);
                } else {
                    t.parts = new ArrayList<>();
                    t.parts.add(unescape(raw.toString(), isRaw));
                }
                for (int x = 0; x < raw.length(); x++) {
                    if (raw.charAt(x) == '\n') {
                        line++;
                    }
                }
                k += triple ? 3 : 1;
                i = Math.min(n, k);
                t.end = i;
                out.add(t);
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                    i++;
                }
                Tok t = tok(T.NAME, s.substring(start, i), line, start);
                t.end = i;
                out.add(t);
                continue;
            }
            if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                i = number(s, i);
                Tok t = tok(T.NUM, s.substring(start, i), line, start);
                t.end = i;
                out.add(t);
                continue;
            }
            String op = null;
            for (String cand : OPS) {
                if (s.startsWith(cand, i)) {
                    op = cand;
                    break;
                }
            }
            if (op == null) {
                op = String.valueOf(c);
            }
            i += op.length();
            if (op.equals("(") || op.equals("[") || op.equals("{")) {
                depth++;
            } else if (op.equals(")") || op.equals("]") || op.equals("}")) {
                depth = Math.max(0, depth - 1);
            }
            Tok t = tok(T.OP, op, line, start);
            t.end = i;
            out.add(t);
        }
        if (!out.isEmpty() && out.get(out.size() - 1).type != T.NEWLINE) {
            out.add(tok(T.NEWLINE, "", line, n));
        }
        while (indents.size() > 1) {
            indents.remove(indents.size() - 1);
            out.add(tok(T.DEDENT, "", line, n));
        }
        out.add(tok(T.EOF, "", line, n));
        return out;
    }

    private static Tok tok(T type, String text, int line, int pos) {
        Tok t = new Tok(type, text, line, pos);
        t.end = pos;
        return t;
    }

    private static int number(String s, int i) {
        int n = s.length();
        if (s.charAt(i) == '0' && i + 1 < n && "xXbBoO".indexOf(s.charAt(i + 1)) >= 0) {
            i += 2;
            while (i < n && (Character.digit(s.charAt(i), 16) >= 0 || s.charAt(i) == '_')) {
                i++;
            }
            return i;
        }
        while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '_')) {
            i++;
        }
        if (i < n && s.charAt(i) == '.') {
            i++;
            while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                i++;
            }
        }
        if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
            int j = i + 1;
            if (j < n && (s.charAt(j) == '+' || s.charAt(j) == '-')) {
                j++;
            }
            if (j < n && Character.isDigit(s.charAt(j))) {
                i = j;
                while (i < n && Character.isDigit(s.charAt(i))) {
                    i++;
                }
            }
        }
        if (i < n && (s.charAt(i) == 'j' || s.charAt(i) == 'J')) {
            i++;
        }
        return i;
    }

    private static String unescape(String raw, boolean isRaw) {
        if (isRaw || raw.indexOf('\\') < 0) {
            return raw;
        }
        StringBuilder sb = new StringBuilder();
        int n = raw.length();
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= n) {
                sb.append(c);
                continue;
            }
            char d = raw.charAt(++i);
            switch (d) {
                case 'n': sb.append('\n'); break;
                case 't': sb.append('\t'); break;
                case 'r': sb.append('\r'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'v': sb.append('\u000b'); break;
                case 'a': sb.append('\u0007'); break;
                case '0': sb.append('\0'); break;
                case '\\': sb.append('\\'); break;
                case '\'': sb.append('\''); break;
                case '"': sb.append('"'); break;
                case '\n': break;
                case 'x':
                    if (i + 2 < n + 0 && i + 2 <= n - 1 + 1 && isHex(raw, i + 1, i + 3)) {
                        sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 3), 16));
                        i += 2;
                    } else {
                        sb.append("\\x");
                    }
                    break;
                case 'u':
                    if (isHex(raw, i + 1, i + 5)) {
                        sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                        i += 4;
                    } else {
                        sb.append("\\u");
                    }
                    break;
                default:
                    sb.append('\\').append(d);
            }
        }
        return sb.toString();
    }

    private static boolean isHex(String s, int from, int to) {
        if (to > s.length()) {
            return false;
        }
        for (int k = from; k < to; k++) {
            if (Character.digit(s.charAt(k), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    private static List<Object> fparts(String raw, boolean isRaw, int line) {
        List<Object> parts = new ArrayList<>();
        StringBuilder lit = new StringBuilder();
        int n = raw.length();
        int i = 0;
        while (i < n) {
            char c = raw.charAt(i);
            if (c == '{' && i + 1 < n && raw.charAt(i + 1) == '{') {
                lit.append('{');
                i += 2;
            } else if (c == '}' && i + 1 < n && raw.charAt(i + 1) == '}') {
                lit.append('}');
                i += 2;
            } else if (c == '{') {
                int depth = 1;
                int j = i + 1;
                char inQuote = 0;
                while (j < n && depth > 0) {
                    char d = raw.charAt(j);
                    if (inQuote != 0) {
                        if (d == inQuote) {
                            inQuote = 0;
                        }
                    } else if (d == '\'' || d == '"') {
                        inQuote = d;
                    } else if (d == '{' || d == '[' || d == '(') {
                        depth++;
                    } else if (d == '}' || d == ']' || d == ')') {
                        depth--;
                    }
                    j++;
                }
                String inner = raw.substring(i + 1, Math.max(i + 1, j - 1));
                parts.add(unescape(lit.toString(), isRaw));
                lit.setLength(0);
                String expr = inner;
                String conv = null;
                String spec = null;
                int colon = topLevel(inner, ':');
                if (colon >= 0) {
                    spec = inner.substring(colon + 1);
                    expr = inner.substring(0, colon);
                }
                int bang = expr.lastIndexOf('!');
                if (bang > 0 && bang == expr.length() - 2 && expr.charAt(bang + 1) != '=') {
                    conv = expr.substring(bang + 1);
                    expr = expr.substring(0, bang);
                }
                if (expr.endsWith("=") && !expr.endsWith("==")) {
                    expr = expr.substring(0, expr.length() - 1);
                }
                parts.add(new FExpr(expr, conv, spec, line));
                i = j;
            } else {
                lit.append(c);
                i++;
            }
        }
        parts.add(unescape(lit.toString(), isRaw));
        return parts;
    }

    private static int topLevel(String s, char target) {
        int depth = 0;
        char q = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (q != 0) {
                if (c == q) {
                    q = 0;
                }
            } else if (c == '\'' || c == '"') {
                q = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            } else if (c == target && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    // ====================================================================================== parser

    private final String src;
    private final List<Tok> toks;
    private int p;
    private List<String> errs = new ArrayList<>();

    private PyParser(String src, List<String> errors) {
        this.src = src;
        this.toks = lex(src, errors);
    }

    static Program parse(String source) {
        Program prog = new Program();
        PyParser ps = new PyParser(source.replace("\r\n", "\n").replace('\r', '\n'), prog.errors);
        ps.errs = prog.errors;
        while (ps.peek().type != T.EOF) {
            int before = ps.p;
            try {
                ps.statement(prog.body);
            } catch (ParseError | StackOverflowError e) {
                int line = ps.toks.get(Math.min(before, ps.toks.size() - 1)).line;
                prog.errors.add("line " + line + ": " + (e instanceof ParseError ? e.getMessage() : "nesting too deep"));
                ps.recover(before);
            }
        }
        return prog;
    }

    private Tok peek() {
        return toks.get(p);
    }

    private Tok peek(int k) {
        return toks.get(Math.min(p + k, toks.size() - 1));
    }

    private Tok next() {
        Tok t = toks.get(p);
        if (t.type != T.EOF) {
            p++;
        }
        return t;
    }

    private boolean atOp(String o) {
        return peek().type == T.OP && peek().text.equals(o);
    }

    private boolean atKw(String k) {
        return peek().type == T.NAME && peek().text.equals(k);
    }

    private boolean acceptOp(String o) {
        if (atOp(o)) {
            p++;
            return true;
        }
        return false;
    }

    private boolean acceptKw(String k) {
        if (atKw(k)) {
            p++;
            return true;
        }
        return false;
    }

    private void expectOp(String o) {
        if (!acceptOp(o)) {
            throw new ParseError("expected '" + o + "' but found '" + describe(peek()) + "'");
        }
    }

    private static String describe(Tok t) {
        return t.type == T.NEWLINE ? "end of line" : t.type == T.EOF ? "end of file" : t.text;
    }

    private <X extends N> X fin(X n, int startTok) {
        Tok a = toks.get(startTok);
        Tok b = toks.get(Math.max(startTok, p - 1));
        n.line = a.line;
        int from = Math.min(a.pos, src.length());
        int to = Math.max(from, Math.min(b.end, src.length()));
        n.text = src.substring(from, to);
        return n;
    }

    private void recover(int from) {
        p = Math.max(p, from);
        int depthBlock = 0;
        while (peek().type != T.EOF) {
            Tok t = next();
            if (t.type == T.NEWLINE) {
                if (peek().type == T.INDENT) {
                    // skip the whole indented block that belongs to the broken header
                    int d = 0;
                    do {
                        Tok x = next();
                        if (x.type == T.INDENT) {
                            d++;
                        } else if (x.type == T.DEDENT) {
                            d--;
                        }
                    } while (d > 0 && peek().type != T.EOF);
                }
                return;
            }
            if (t.type == T.DEDENT) {
                p--;
                return;
            }
            depthBlock++;
        }
    }

    // ---------- statements ----------

    private List<S> block() {
        List<S> out = new ArrayList<>();
        if (peek().type == T.NEWLINE) {
            next();
            if (peek().type != T.INDENT) {
                throw new ParseError("expected an indented block");
            }
            next();
            while (peek().type != T.DEDENT && peek().type != T.EOF) {
                int before = p;
                try {
                    statement(out);
                } catch (ParseError e) {
                    errs.add("line " + toks.get(Math.min(before, toks.size() - 1)).line + ": " + e.getMessage());
                    recover(before);
                }
            }
            if (peek().type == T.DEDENT) {
                next();
            }
        } else {
            simpleStatements(out);
        }
        return out;
    }

    private void statement(List<S> out) {
        Tok t = peek();
        if (t.type == T.NEWLINE || t.type == T.INDENT || t.type == T.DEDENT) {
            next();
            return;
        }
        int line = t.line;
        S s = null;
        if (t.type == T.NAME) {
            switch (t.text) {
                case "if": s = ifStmt(); break;
                case "while": s = whileStmt(); break;
                case "for": s = forStmt(); break;
                case "try": s = tryStmt(); break;
                case "with": s = withStmt(); break;
                case "def": s = defStmt(new ArrayList<N>()); break;
                case "class": s = classStmt(new ArrayList<N>()); break;
                case "async":
                    if (peek(1).type == T.NAME && Arrays.asList("def", "for", "with").contains(peek(1).text)) {
                        next();
                        statement(out);
                        return;
                    }
                    break;
                default:
                    break;
            }
        } else if (t.type == T.OP && t.text.equals("@")) {
            List<N> decos = new ArrayList<>();
            while (atOp("@")) {
                next();
                decos.add(expr());
                if (peek().type == T.NEWLINE) {
                    next();
                }
            }
            if (atKw("async")) {
                next();
            }
            if (atKw("def")) {
                s = defStmt(decos);
            } else if (atKw("class")) {
                s = classStmt(decos);
            } else {
                throw new ParseError("decorator without a function or class");
            }
        }
        if (s != null) {
            s.line = line;
            out.add(s);
            return;
        }
        simpleStatements(out);
    }

    private void simpleStatements(List<S> out) {
        while (true) {
            int line = peek().line;
            S s = simple();
            if (s != null) {
                s.line = line;
                out.add(s);
            }
            if (acceptOp(";")) {
                if (peek().type == T.NEWLINE) {
                    break;
                }
                continue;
            }
            break;
        }
        if (peek().type == T.NEWLINE) {
            next();
        } else if (peek().type != T.EOF && peek().type != T.DEDENT) {
            throw new ParseError("unexpected '" + describe(peek()) + "'");
        }
    }

    private S simple() {
        Tok t = peek();
        if (t.type == T.NAME) {
            switch (t.text) {
                case "pass": case "break": case "continue":
                    next();
                    return null;
                case "return": {
                    next();
                    Return r = new Return();
                    if (peek().type != T.NEWLINE && !atOp(";")) {
                        r.e = exprList();
                    }
                    return r;
                }
                case "raise": case "assert": case "del": case "global": case "nonlocal": {
                    next();
                    while (peek().type != T.NEWLINE && !atOp(";") && peek().type != T.EOF) {
                        next();
                    }
                    return null;
                }
                case "import":
                    return importStmt();
                case "from":
                    return fromStmt();
                default:
                    break;
            }
        }
        N first = exprList();
        if (atOp(":") ) {                         // annotated assignment: x: int = 1
            next();
            expr();
            if (acceptOp("=")) {
                Assign a = new Assign();
                a.targets.add(first);
                a.value = exprList();
                return a;
            }
            return null;
        }
        if (peek().type == T.OP && isAugOp(peek().text)) {
            Assign a = new Assign();
            a.op = next().text;
            a.targets.add(first);
            a.value = exprList();
            return a;
        }
        if (atOp("=")) {
            Assign a = new Assign();
            a.targets.add(first);
            N value = null;
            while (acceptOp("=")) {
                value = exprList();
                if (atOp("=")) {
                    a.targets.add(value);
                }
            }
            a.value = value;
            return a;
        }
        return new ExprS(first);
    }

    private static boolean isAugOp(String s) {
        switch (s) {
            case "+=": case "-=": case "*=": case "/=": case "%=": case "//=": case "**=": case "&=": case "|=": case "^=":
            case ">>=": case "<<=": case "@=":
                return true;
            default:
                return false;
        }
    }

    private S importStmt() {
        next();
        Imp imp = new Imp();
        do {
            String mod = dotted();
            String local = mod;
            if (acceptKw("as")) {
                local = next().text;
            } else if (mod.contains(".")) {
                local = mod.substring(0, mod.indexOf('.'));
            }
            imp.names.add(new String[] {mod, local});
        } while (acceptOp(","));
        return imp;
    }

    private S fromStmt() {
        next();
        Imp imp = new Imp();
        imp.from = true;
        StringBuilder mod = new StringBuilder();
        while (atOp(".") || atOp("...")) {
            mod.append(next().text);
        }
        if (!atKw("import")) {
            mod.append(dotted());
        }
        imp.module = mod.toString();
        if (!acceptKw("import")) {
            throw new ParseError("expected 'import'");
        }
        boolean paren = acceptOp("(");
        if (acceptOp("*")) {
            imp.names.add(new String[] {"*", "*"});
        } else {
            while (peek().type == T.NAME) {
                String name = next().text;
                String local = name;
                if (acceptKw("as")) {
                    local = next().text;
                }
                imp.names.add(new String[] {name, local});
                if (!acceptOp(",")) {
                    break;
                }
            }
        }
        if (paren) {
            acceptOp(")");
        }
        return imp;
    }

    private String dotted() {
        StringBuilder sb = new StringBuilder(next().text);
        while (atOp(".")) {
            next();
            sb.append('.').append(next().text);
        }
        return sb.toString();
    }

    private S ifStmt() {
        next();
        If s = new If();
        s.cond = namedExpr();
        expectOp(":");
        s.then = block();
        if (atKw("elif")) {
            If nested = (If) ifStmtFromElif();
            s.otherwise.add(nested);
        } else if (atKw("else")) {
            next();
            expectOp(":");
            s.otherwise = block();
        }
        return s;
    }

    private S ifStmtFromElif() {
        int line = peek().line;
        S s = ifStmt();
        s.line = line;
        return s;
    }

    private S whileStmt() {
        next();
        While w = new While();
        w.cond = namedExpr();
        expectOp(":");
        w.body = block();
        if (atKw("else")) {
            next();
            expectOp(":");
            block();
        }
        return w;
    }

    private S forStmt() {
        next();
        For f = new For();
        f.target = targetList();
        if (!acceptKw("in")) {
            throw new ParseError("expected 'in'");
        }
        f.iter = exprList();
        expectOp(":");
        f.body = block();
        if (atKw("else")) {
            next();
            expectOp(":");
            f.orelse = block();
        }
        return f;
    }

    private N targetList() {
        int start = p;
        List<N> items = new ArrayList<>();
        do {
            items.add(bitOr());
        } while (acceptOp(",") && !atKw("in"));
        if (items.size() == 1) {
            return items.get(0);
        }
        Seq s = new Seq("tuple");
        s.items.addAll(items);
        return fin(s, start);
    }

    private S tryStmt() {
        next();
        expectOp(":");
        Try t = new Try();
        t.body = block();
        while (atKw("except")) {
            next();
            acceptOp("*");
            if (!atOp(":")) {
                expr();
                if (acceptKw("as")) {
                    next();
                }
            }
            expectOp(":");
            t.handlers.add(block());
        }
        if (atKw("else")) {
            next();
            expectOp(":");
            t.orelse = block();
        }
        if (atKw("finally")) {
            next();
            expectOp(":");
            t.fin = block();
        }
        return t;
    }

    private S withStmt() {
        next();
        With w = new With();
        boolean paren = atOp("(") && withParen();
        if (paren) {
            next();
        }
        do {
            if (paren && atOp(")")) {
                break;
            }
            w.items.add(expr());
            if (acceptKw("as")) {
                w.names.add(bitOr());
            } else {
                w.names.add(null);
            }
        } while (acceptOp(","));
        if (paren) {
            expectOp(")");
        }
        expectOp(":");
        w.body = block();
        return w;
    }

    /** True when "with (" opens a parenthesised list of context managers rather than one parenthesised expression. */
    private boolean withParen() {
        int depth = 0;
        for (int k = p; k < toks.size(); k++) {
            Tok t = toks.get(k);
            if (t.type == T.OP && (t.text.equals("(") || t.text.equals("[") || t.text.equals("{"))) {
                depth++;
            } else if (t.type == T.OP && (t.text.equals(")") || t.text.equals("]") || t.text.equals("}"))) {
                depth--;
                if (depth == 0) {
                    Tok nx = toks.get(Math.min(k + 1, toks.size() - 1));
                    return nx.type == T.OP && nx.text.equals(":");
                }
            } else if (depth == 1 && t.type == T.NAME && t.text.equals("as")) {
                return true;
            }
            if (t.type == T.NEWLINE || t.type == T.EOF) {
                return false;
            }
        }
        return false;
    }

    private S defStmt(List<N> decorators) {
        next();
        FuncDef f = new FuncDef();
        f.decorators.addAll(decorators);
        f.name = next().text;
        expectOp("(");
        while (!atOp(")") && peek().type != T.EOF) {
            if (acceptOp("**") || acceptOp("*")) {
                if (peek().type == T.NAME) {
                    next();
                }
            } else if (acceptOp("/")) {
                // positional-only marker
            } else {
                f.params.add(next().text);
                if (acceptOp(":")) {
                    expr();
                }
                f.defaults.add(acceptOp("=") ? expr() : null);
                while (f.defaults.size() < f.params.size()) {
                    f.defaults.add(null);
                }
            }
            if (!atOp(")")) {
                expectOp(",");
            }
        }
        expectOp(")");
        if (acceptOp("->")) {
            expr();
        }
        expectOp(":");
        f.body = block();
        return f;
    }

    private S classStmt(List<N> decorators) {
        next();
        ClassDef c = new ClassDef();
        c.decorators.addAll(decorators);
        c.name = next().text;
        if (acceptOp("(")) {
            while (!atOp(")") && peek().type != T.EOF) {
                int s = p;
                N e = expr();
                if (atOp("=")) {
                    next();
                    expr();
                } else {
                    c.bases.add(e);
                }
                if (!atOp(")")) {
                    expectOp(",");
                }
            }
            expectOp(")");
        }
        expectOp(":");
        c.body = block();
        return c;
    }

    // ---------- expressions ----------

    private N exprList() {
        int start = p;
        N first = starOrExpr();
        if (!atOp(",")) {
            return first;
        }
        Seq tuple = new Seq("tuple");
        tuple.items.add(first);
        while (acceptOp(",")) {
            if (peek().type == T.NEWLINE || atOp("=") || atOp(")") || atOp(";") || atOp(":")) {
                break;
            }
            tuple.items.add(starOrExpr());
        }
        return fin(tuple, start);
    }

    private N starOrExpr() {
        int start = p;
        if (acceptOp("*")) {
            return fin(new Star(bitOr()), start);
        }
        return namedExpr();
    }

    private N namedExpr() {
        int start = p;
        N e = expr();
        if (atOp(":=") && e instanceof Name) {
            next();
            N v = expr();
            Bin b = new Bin(":=", e, v);
            return fin(b, start);
        }
        return e;
    }

    N expr() {
        int start = p;
        if (atKw("lambda")) {
            return lambda();
        }
        N e = orExpr();
        if (atKw("if")) {
            next();
            N c = orExpr();
            if (!acceptKw("else")) {
                throw new ParseError("expected 'else' in conditional expression");
            }
            N b = expr();
            return fin(new IfExp(c, e, b), start);
        }
        return e;
    }

    private N lambda() {
        int start = p;
        next();
        Lambda l = new Lambda();
        while (!atOp(":") && peek().type != T.EOF) {
            if (acceptOp("*") || acceptOp("**")) {
                // star params
            }
            if (peek().type == T.NAME) {
                l.params.add(next().text);
            }
            if (acceptOp("=")) {
                expr();
            }
            if (!atOp(":")) {
                expectOp(",");
            }
        }
        expectOp(":");
        l.body = expr();
        return fin(l, start);
    }

    private N orExpr() {
        int start = p;
        N l = andExpr();
        while (atKw("or")) {
            next();
            l = fin(new Bin("or", l, andExpr()), start);
        }
        return l;
    }

    private N andExpr() {
        int start = p;
        N l = notExpr();
        while (atKw("and")) {
            next();
            l = fin(new Bin("and", l, notExpr()), start);
        }
        return l;
    }

    private N notExpr() {
        int start = p;
        if (atKw("not")) {
            next();
            return fin(new Un("not", notExpr()), start);
        }
        return comparison();
    }

    private N comparison() {
        int start = p;
        N l = bitOr();
        while (true) {
            String op = null;
            Tok t = peek();
            if (t.type == T.OP && (t.text.equals("==") || t.text.equals("!=") || t.text.equals("<") || t.text.equals(">")
                    || t.text.equals("<=") || t.text.equals(">="))) {
                op = next().text;
            } else if (atKw("in")) {
                next();
                op = "in";
            } else if (atKw("not") && peek(1).type == T.NAME && peek(1).text.equals("in")) {
                next();
                next();
                op = "not in";
            } else if (atKw("is")) {
                next();
                op = acceptKw("not") ? "is not" : "is";
            }
            if (op == null) {
                return l;
            }
            l = fin(new Bin(op, l, bitOr()), start);
        }
    }

    private N bitOr() {
        int start = p;
        N l = bitXor();
        while (atOp("|")) {
            next();
            l = fin(new Bin("|", l, bitXor()), start);
        }
        return l;
    }

    private N bitXor() {
        int start = p;
        N l = bitAnd();
        while (atOp("^")) {
            next();
            l = fin(new Bin("^", l, bitAnd()), start);
        }
        return l;
    }

    private N bitAnd() {
        int start = p;
        N l = shift();
        while (atOp("&")) {
            next();
            l = fin(new Bin("&", l, shift()), start);
        }
        return l;
    }

    private N shift() {
        int start = p;
        N l = arith();
        while (atOp("<<") || atOp(">>")) {
            String op = next().text;
            l = fin(new Bin(op, l, arith()), start);
        }
        return l;
    }

    private N arith() {
        int start = p;
        N l = term();
        while (atOp("+") || atOp("-")) {
            String op = next().text;
            l = fin(new Bin(op, l, term()), start);
        }
        return l;
    }

    private N term() {
        int start = p;
        N l = factor();
        while (atOp("*") || atOp("/") || atOp("//") || atOp("%") || atOp("@")) {
            String op = next().text;
            l = fin(new Bin(op, l, factor()), start);
        }
        return l;
    }

    private N factor() {
        int start = p;
        if (atOp("-") || atOp("+") || atOp("~")) {
            String op = next().text;
            return fin(new Un(op, factor()), start);
        }
        return power();
    }

    private N power() {
        int start = p;
        N base = atKw("await") ? awaitExpr() : postfix(atom(), start);
        if (atOp("**")) {
            next();
            return fin(new Bin("**", base, factor()), start);
        }
        return base;
    }

    private N awaitExpr() {
        next();
        int start = p;
        return postfix(atom(), start);
    }

    private N postfix(N base, int start) {
        N n = base;
        while (true) {
            if (atOp(".")) {
                next();
                n = fin(new Attr(n, next().text), start);
            } else if (atOp("(")) {
                n = callArgs(n, start);
            } else if (atOp("[")) {
                next();
                N idx = subscript();
                expectOp("]");
                n = fin(new Sub(n, idx), start);
            } else {
                return n;
            }
        }
    }

    private N subscript() {
        int start = p;
        List<N> items = new ArrayList<>();
        do {
            if (atOp("]")) {
                break;
            }
            N a = null;
            if (!atOp(":")) {
                a = starOrExpr();
            }
            if (atOp(":")) {
                while (acceptOp(":")) {
                    if (!atOp(":") && !atOp("]") && !atOp(",")) {
                        expr();
                    }
                }
                a = fin(new Raw("slice"), start);
            }
            items.add(a);
        } while (acceptOp(","));
        if (items.size() == 1) {
            return items.get(0);
        }
        Seq t = new Seq("tuple");
        t.items.addAll(items);
        return fin(t, start);
    }

    private N callArgs(N fn, int start) {
        expectOp("(");
        Call c = new Call(fn);
        while (!atOp(")") && peek().type != T.EOF) {
            if (acceptOp("**")) {
                c.starKw.add(expr());
            } else if (acceptOp("*")) {
                c.hasStar = true;
                c.args.add(new Star(expr()));
            } else if (peek().type == T.NAME && peek(1).type == T.OP && peek(1).text.equals("=")
                    && !(peek(2).type == T.OP && peek(2).text.equals("="))) {
                String name = next().text;
                next();
                c.kwargs.put(name, expr());
            } else {
                int s = p;
                N a = namedExpr();
                if (atKw("for") || (atKw("async") && peek(1).text.equals("for"))) {
                    skipComprehension(")");
                    a = fin(new Raw("generator"), s);
                }
                c.args.add(a);
            }
            if (!atOp(")")) {
                expectOp(",");
            }
        }
        expectOp(")");
        return fin(c, start);
    }

    private void skipComprehension(String closer) {
        int depth = 0;
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (t.type == T.OP && (t.text.equals("(") || t.text.equals("[") || t.text.equals("{"))) {
                depth++;
            } else if (t.type == T.OP && (t.text.equals(")") || t.text.equals("]") || t.text.equals("}"))) {
                if (depth == 0) {
                    return;
                }
                depth--;
            }
            next();
        }
    }

    private N atom() {
        int start = p;
        Tok t = peek();
        switch (t.type) {
            case NUM: {
                next();
                String raw = t.text.replace("_", "");
                boolean isInt = raw.matches("[0-9]+|0[xXbBoO][0-9a-fA-F]+");
                double v;
                try {
                    if (raw.startsWith("0x") || raw.startsWith("0X")) {
                        v = Long.parseLong(raw.substring(2), 16);
                    } else if (raw.startsWith("0b") || raw.startsWith("0B")) {
                        v = Long.parseLong(raw.substring(2), 2);
                    } else if (raw.startsWith("0o") || raw.startsWith("0O")) {
                        v = Long.parseLong(raw.substring(2), 8);
                    } else {
                        v = Double.parseDouble(raw.endsWith("j") ? "NaN" : raw);
                    }
                } catch (NumberFormatException e) {
                    v = Double.NaN;
                }
                return fin(new Num(raw, v, isInt), start);
            }
            case STR:
                return strings();
            case NAME:
                next();
                switch (t.text) {
                    case "True": case "False": case "None":
                        return fin(new Const(t.text), start);
                    default:
                        if (KEYWORDS.contains(t.text) && !t.text.equals("print")) {
                            throw new ParseError("unexpected keyword '" + t.text + "'");
                        }
                        return fin(new Name(t.text), start);
                }
            case OP:
                break;
            default:
                throw new ParseError("unexpected " + describe(t));
        }
        switch (t.text) {
            case "(": {
                next();
                if (acceptOp(")")) {
                    return fin(new Seq("tuple"), start);
                }
                N first = starOrExpr();
                if (atKw("for") || atKw("async")) {
                    skipComprehension(")");
                    expectOp(")");
                    return fin(new Raw("generator"), start);
                }
                if (atOp(",")) {
                    Seq tuple = new Seq("tuple");
                    tuple.items.add(first);
                    while (acceptOp(",")) {
                        if (atOp(")")) {
                            break;
                        }
                        tuple.items.add(starOrExpr());
                    }
                    expectOp(")");
                    return fin(tuple, start);
                }
                expectOp(")");
                return first;
            }
            case "[": {
                next();
                Seq list = new Seq("list");
                while (!atOp("]") && peek().type != T.EOF) {
                    N it = starOrExpr();
                    if (atKw("for") || atKw("async")) {
                        skipComprehension("]");
                        expectOp("]");
                        return fin(new Raw("comprehension"), start);
                    }
                    list.items.add(it);
                    if (!atOp("]")) {
                        expectOp(",");
                    }
                }
                expectOp("]");
                return fin(list, start);
            }
            case "{":
                return braces(start);
            case "...":
                next();
                return fin(new Const("None"), start);
            default:
                throw new ParseError("unexpected '" + t.text + "'");
        }
    }

    private N braces(int start) {
        next();
        if (acceptOp("}")) {
            return fin(new Dict(), start);
        }
        Dict d = null;
        Seq set = null;
        while (!atOp("}") && peek().type != T.EOF) {
            if (acceptOp("**")) {
                if (d == null) {
                    d = new Dict();
                }
                d.keys.add(null);
                d.values.add(bitOr());
            } else {
                N k = starOrExpr();
                if (acceptOp(":")) {
                    if (d == null) {
                        d = new Dict();
                    }
                    N v = expr();
                    if (atKw("for") || atKw("async")) {
                        skipComprehension("}");
                        expectOp("}");
                        return fin(new Raw("comprehension"), start);
                    }
                    d.keys.add(k);
                    d.values.add(v);
                } else {
                    if (atKw("for") || atKw("async")) {
                        skipComprehension("}");
                        expectOp("}");
                        return fin(new Raw("comprehension"), start);
                    }
                    if (set == null) {
                        set = new Seq("set");
                    }
                    set.items.add(k);
                }
            }
            if (!atOp("}")) {
                expectOp(",");
            }
        }
        expectOp("}");
        return d != null ? fin(d, start) : fin(set == null ? new Dict() : set, start);
    }

    private N strings() {
        int start = p;
        List<Object> parts = new ArrayList<>();
        boolean anyF = false;
        while (peek().type == T.STR) {
            Tok t = next();
            anyF |= t.fstring;
            for (Object o : t.parts) {
                if (o instanceof FExpr) {
                    FExpr fe = (FExpr) o;
                    FPart fp = new FPart();
                    fp.conv = fe.conv;
                    fp.spec = fe.spec;
                    try {
                        PyParser sub = new PyParser(fe.src.trim().isEmpty() ? "None" : fe.src.trim(), new ArrayList<String>());
                        fp.expr = sub.exprList();
                        fp.expr.line = fe.line;
                    } catch (ParseError | StackOverflowError e) {
                        fp.expr = new Raw(fe.src.trim());
                    }
                    parts.add(fp);
                } else {
                    parts.add(o);
                }
            }
        }
        if (!anyF) {
            StringBuilder sb = new StringBuilder();
            for (Object o : parts) {
                sb.append((String) o);
            }
            return fin(new Str(sb.toString()), start);
        }
        FStr f = new FStr();
        f.parts.addAll(parts);
        return fin(f, start);
    }

    // ====================================================================================== utilities

    /** Calls {@code c} for the node and every expression below it; statements are descended into. */
    static void visit(Object root, Consumer<N> c) {
        if (root == null) {
            return;
        }
        if (root instanceof List) {
            for (Object o : (List<?>) root) {
                visit(o, c);
            }
            return;
        }
        if (root instanceof N) {
            N n = (N) root;
            c.accept(n);
            if (n instanceof Attr) {
                visit(((Attr) n).obj, c);
            } else if (n instanceof Sub) {
                visit(((Sub) n).obj, c);
                visit(((Sub) n).idx, c);
            } else if (n instanceof Call) {
                Call call = (Call) n;
                visit(call.fn, c);
                visit(call.args, c);
                for (N v : call.kwargs.values()) {
                    visit(v, c);
                }
                visit(call.starKw, c);
            } else if (n instanceof Dict) {
                visit(((Dict) n).keys, c);
                visit(((Dict) n).values, c);
            } else if (n instanceof Seq) {
                visit(((Seq) n).items, c);
            } else if (n instanceof Star) {
                visit(((Star) n).e, c);
            } else if (n instanceof Bin) {
                visit(((Bin) n).l, c);
                visit(((Bin) n).r, c);
            } else if (n instanceof Un) {
                visit(((Un) n).e, c);
            } else if (n instanceof IfExp) {
                visit(((IfExp) n).c, c);
                visit(((IfExp) n).a, c);
                visit(((IfExp) n).b, c);
            } else if (n instanceof Lambda) {
                visit(((Lambda) n).body, c);
            } else if (n instanceof FStr) {
                for (Object o : ((FStr) n).parts) {
                    if (o instanceof FPart) {
                        visit(((FPart) o).expr, c);
                    }
                }
            }
            return;
        }
        S s = (S) root;
        if (s instanceof Assign) {
            visit(((Assign) s).targets, c);
            visit(((Assign) s).value, c);
        } else if (s instanceof ExprS) {
            visit(((ExprS) s).e, c);
        } else if (s instanceof If) {
            visit(((If) s).cond, c);
            visit(((If) s).then, c);
            visit(((If) s).otherwise, c);
        } else if (s instanceof For) {
            visit(((For) s).iter, c);
            visit(((For) s).body, c);
            visit(((For) s).orelse, c);
        } else if (s instanceof While) {
            visit(((While) s).cond, c);
            visit(((While) s).body, c);
        } else if (s instanceof With) {
            visit(((With) s).items, c);
            visit(((With) s).body, c);
        } else if (s instanceof Try) {
            visit(((Try) s).body, c);
            for (List<S> h : ((Try) s).handlers) {
                visit(h, c);
            }
            visit(((Try) s).orelse, c);
            visit(((Try) s).fin, c);
        } else if (s instanceof FuncDef) {
            visit(((FuncDef) s).body, c);
        } else if (s instanceof ClassDef) {
            visit(((ClassDef) s).body, c);
        } else if (s instanceof Return) {
            visit(((Return) s).e, c);
        }
    }

    static Map<String, N> emptyMap() {
        return new LinkedHashMap<>();
    }
}
