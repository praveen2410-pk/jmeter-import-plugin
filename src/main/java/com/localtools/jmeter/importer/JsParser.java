package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A small, tolerant JavaScript / TypeScript parser. It only builds a syntax tree - imported code is never
 * executed. It understands the subset needed to read load-test scripts (declarations, calls, object / array /
 * template literals, arrow functions, control flow) and skips TypeScript type syntax. A statement that cannot be
 * parsed is reported in {@link Program#errors} and skipped, the rest of the file is still read.
 */
final class JsParser {

    // ====================================================================================== AST

    abstract static class N {
        int line;
        String text = "";
    }

    static final class Str extends N {
        final String v;
        Str(String v) { this.v = v; }
    }

    static final class Num extends N {
        final String raw;
        final double v;
        Num(String raw, double v) { this.raw = raw; this.v = v; }
    }

    static final class Bool extends N {
        final boolean v;
        Bool(boolean v) { this.v = v; }
    }

    static final class Null extends N { }

    static final class Id extends N {
        final String name;
        Id(String name) { this.name = name; }
    }

    /** Template literal; parts are {@link String} chunks and {@link N} expressions. */
    static final class Tpl extends N {
        final List<Object> parts = new ArrayList<>();
    }

    /** obj.prop (idx == null) or obj[idx]. */
    static final class Mem extends N {
        final N obj;
        final String prop;
        final N idx;
        Mem(N obj, String prop, N idx) { this.obj = obj; this.prop = prop; this.idx = idx; }
    }

    static final class Call extends N {
        final N fn;
        final List<N> args;
        final boolean isNew;
        boolean tagged;
        Call(N fn, List<N> args, boolean isNew) { this.fn = fn; this.args = args; this.isNew = isNew; }
    }

    static final class Prop {
        String key;
        N keyExpr;
        N value;
        boolean spread;
    }

    static final class Obj extends N {
        final List<Prop> props = new ArrayList<>();
    }

    static final class Arr extends N {
        final List<N> items = new ArrayList<>();
    }

    static final class Spread extends N {
        final N e;
        Spread(N e) { this.e = e; }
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

    static final class Cond extends N {
        final N c;
        final N a;
        final N b;
        Cond(N c, N a, N b) { this.c = c; this.a = a; this.b = b; }
    }

    static final class Asg extends N {
        final String op;
        final N target;
        final N value;
        Asg(String op, N target, N value) { this.op = op; this.target = target; this.value = value; }
    }

    static final class Fn extends N {
        String name;
        final List<String> params = new ArrayList<>();
        final List<N> defaults = new ArrayList<>();
        List<S> body;          // block body
        N exprBody;            // arrow expression body
    }

    static final class Raw extends N {
        Raw(String src) { this.text = src; }
    }

    abstract static class S {
        int line;
    }

    static final class Dc {
        N target;
        final List<String> names = new ArrayList<>();
        N init;
    }

    static final class Decl extends S {
        String kind;
        final List<Dc> decls = new ArrayList<>();
    }

    static final class ExprS extends S {
        final N e;
        ExprS(N e) { this.e = e; }
    }

    static final class Blk extends S {
        final List<S> body;
        Blk(List<S> body) { this.body = body; }
    }

    static final class If extends S {
        N cond;
        S then;
        S otherwise;
    }

    static final class Loop extends S {
        String kind;           // for, of, in, while, do
        S init;
        N cond;                // while/for condition, or the iterable of for-of / for-in
        N update;
        String var;            // loop variable of for-of / for-in
        S body;
    }

    static final class Ret extends S {
        N e;
    }

    static final class Try extends S {
        List<S> block = new ArrayList<>();
        List<S> handler = new ArrayList<>();
        List<S> fin = new ArrayList<>();
    }

    static final class Sw extends S {
        N disc;
        final List<List<S>> cases = new ArrayList<>();
    }

    static final class Imp extends S {
        String from = "";
        String def;
        String ns;
        final List<String[]> named = new ArrayList<>();      // {imported, local}
    }

    static final class FnDecl extends S {
        String name;
        Fn fn;
    }

    static final class Exp extends S {
        boolean isDefault;
        S inner;               // exported declaration, null for export default <expression>
        N expr;                // export default <expression>
    }

    static final class Skip extends S {
    }

    static final class Program {
        final List<S> body = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
    }

    // ====================================================================================== lexer

    private enum T { NUM, STR, TPL, ID, P, RE, EOF }

    private static final class TplExpr {
        final String src;
        final int line;
        TplExpr(String src, int line) { this.src = src; this.line = line; }
    }

    private static final class Tok {
        final T type;
        final String text;
        final int line;
        final boolean nl;
        final int pos;
        int end;
        List<Object> parts;
        Tok(T type, String text, int line, boolean nl, int pos) {
            this.type = type; this.text = text; this.line = line; this.nl = nl; this.pos = pos;
        }
    }

    private static final String[] PUNCT = {
        ">>>=", "...", "===", "!==", "**=", "<<=", ">>=", ">>>", "&&=", "||=", "??=",
        "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "?.", "++", "--", "+=", "-=", "*=", "/=", "%=", "&=", "|=",
        "^=", "**", "<<", ">>"};

    private static final Set<String> REGEX_AFTER = new HashSet<>(Arrays.asList(
            "return", "typeof", "instanceof", "in", "of", "new", "delete", "void", "throw", "case", "do", "else",
            "yield", "await"));

    private static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ParseError(String m) { super(m, null, false, false); }
    }

    private static boolean idStart(char c) {
        return Character.isLetter(c) || c == '_' || c == '$';
    }

    private static boolean idPart(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static List<Tok> lex(String s) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        int n = s.length();
        int line = 1;
        boolean nl = false;
        if (s.startsWith("#!")) {
            while (i < n && s.charAt(i) != '\n') {
                i++;
            }
        }
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n') {
                line++;
                nl = true;
                i++;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\u00a0' || c == '\ufeff' || c == '\u2028') {
                i++;
                continue;
            }
            char c1 = i + 1 < n ? s.charAt(i + 1) : '\0';
            if (c == '/' && c1 == '/') {
                while (i < n && s.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && c1 == '*') {
                int e = s.indexOf("*/", i + 2);
                int stop = e < 0 ? n : e;
                for (int k = i; k < stop; k++) {
                    if (s.charAt(k) == '\n') {
                        line++;
                        nl = true;
                    }
                }
                i = e < 0 ? n : e + 2;
                continue;
            }
            int start = i;
            Tok t;
            if (idStart(c)) {
                while (i < n && idPart(s.charAt(i))) {
                    i++;
                }
                t = new Tok(T.ID, s.substring(start, i), line, nl, start);
            } else if (Character.isDigit(c) || (c == '.' && Character.isDigit(c1))) {
                i = number(s, i);
                t = new Tok(T.NUM, s.substring(start, i), line, nl, start);
            } else if (c == '"' || c == '\'') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && s.charAt(i) != c && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\') {
                        i = escape(s, i, sb);
                    } else {
                        sb.append(s.charAt(i++));
                    }
                }
                i = Math.min(n, i + 1);
                t = new Tok(T.STR, sb.toString(), line, nl, start);
            } else if (c == '`') {
                t = new Tok(T.TPL, "", line, nl, start);
                t.parts = new ArrayList<>();
                StringBuilder sb = new StringBuilder();
                i++;
                int startLine = line;
                while (i < n && s.charAt(i) != '`') {
                    char ch = s.charAt(i);
                    if (ch == '\\') {
                        i = escape(s, i, sb);
                    } else if (ch == '$' && i + 1 < n && s.charAt(i + 1) == '{') {
                        t.parts.add(sb.toString());
                        sb.setLength(0);
                        int close = matchBrace(s, i + 2);
                        String expr = s.substring(i + 2, close);
                        t.parts.add(new TplExpr(expr, line));
                        line += count(expr, '\n');
                        i = Math.min(n, close + 1);
                    } else {
                        if (ch == '\n') {
                            line++;
                        }
                        sb.append(ch);
                        i++;
                    }
                }
                i = Math.min(n, i + 1);
                t.parts.add(sb.toString());
                if (line != startLine) {
                    nl = nl || false;
                }
            } else if (c == '/' && regexAllowed(out.isEmpty() ? null : out.get(out.size() - 1))) {
                i++;
                boolean cls = false;
                while (i < n && s.charAt(i) != '\n' && (cls || s.charAt(i) != '/')) {
                    char ch = s.charAt(i);
                    if (ch == '\\') {
                        i++;
                    } else if (ch == '[') {
                        cls = true;
                    } else if (ch == ']') {
                        cls = false;
                    }
                    i++;
                }
                i = Math.min(n, i + 1);
                while (i < n && idPart(s.charAt(i))) {
                    i++;
                }
                t = new Tok(T.RE, s.substring(start, i), line, nl, start);
            } else {
                String p = null;
                for (String cand : PUNCT) {
                    if (s.startsWith(cand, i)) {
                        p = cand;
                        break;
                    }
                }
                if (p == null) {
                    p = String.valueOf(c);
                }
                i += p.length();
                t = new Tok(T.P, p, line, nl, start);
            }
            t.end = i;
            out.add(t);
            nl = false;
        }
        Tok eof = new Tok(T.EOF, "", line, true, n);
        eof.end = n;
        out.add(eof);
        return out;
    }

    private static int count(String s, char c) {
        int k = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) {
                k++;
            }
        }
        return k;
    }

    private static boolean regexAllowed(Tok prev) {
        if (prev == null) {
            return true;
        }
        switch (prev.type) {
            case NUM: case STR: case TPL: case RE:
                return false;
            case ID:
                return REGEX_AFTER.contains(prev.text);
            default:
                return !(prev.text.equals(")") || prev.text.equals("]") || prev.text.equals("}"));
        }
    }

    private static int number(String s, int i) {
        int n = s.length();
        if (s.charAt(i) == '0' && i + 1 < n && "xXbBoO".indexOf(s.charAt(i + 1)) >= 0) {
            i += 2;
            while (i < n && (Character.digit(s.charAt(i), 16) >= 0 || s.charAt(i) == '_')) {
                i++;
            }
        } else {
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
        }
        if (i < n && s.charAt(i) == 'n') {
            i++;
        }
        return i;
    }

    /** Reads an escape sequence starting at the backslash at {@code i}; returns the next index. */
    private static int escape(String s, int i, StringBuilder sb) {
        int n = s.length();
        if (i + 1 >= n) {
            return n;
        }
        char c = s.charAt(i + 1);
        i += 2;
        switch (c) {
            case 'n': sb.append('\n'); break;
            case 't': sb.append('\t'); break;
            case 'r': sb.append('\r'); break;
            case 'b': sb.append('\b'); break;
            case 'f': sb.append('\f'); break;
            case 'v': sb.append('\u000b'); break;
            case '0': sb.append('\0'); break;
            case '\r':
                if (i < n && s.charAt(i) == '\n') {
                    i++;
                }
                break;
            case '\n':
                break;
            case 'x':
                if (i + 2 <= n && hex(s, i, i + 2)) {
                    sb.append((char) Integer.parseInt(s.substring(i, i + 2), 16));
                    i += 2;
                } else {
                    sb.append('x');
                }
                break;
            case 'u':
                if (i < n && s.charAt(i) == '{') {
                    int e = s.indexOf('}', i);
                    if (e > i && hex(s, i + 1, e)) {
                        sb.appendCodePoint(Integer.parseInt(s.substring(i + 1, e), 16));
                        i = e + 1;
                        break;
                    }
                } else if (i + 4 <= n && hex(s, i, i + 4)) {
                    sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                    i += 4;
                    break;
                }
                sb.append('u');
                break;
            default:
                sb.append(c);
        }
        return i;
    }

    private static boolean hex(String s, int from, int to) {
        if (from >= to) {
            return false;
        }
        for (int k = from; k < to; k++) {
            if (Character.digit(s.charAt(k), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /** Index of the } that closes a template expression whose body starts at {@code from}. */
    private static int matchBrace(String s, int from) {
        int depth = 1;
        int i = from;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\'' || c == '"') {
                i++;
                while (i < n && s.charAt(i) != c) {
                    i += s.charAt(i) == '\\' ? 2 : 1;
                }
            } else if (c == '`') {
                i = skipTemplate(s, i);
                continue;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
            i++;
        }
        return n;
    }

    private static int skipTemplate(String s, int i) {
        int n = s.length();
        i++;
        while (i < n && s.charAt(i) != '`') {
            if (s.charAt(i) == '\\') {
                i += 2;
            } else if (s.charAt(i) == '$' && i + 1 < n && s.charAt(i + 1) == '{') {
                i = matchBrace(s, i + 2) + 1;
            } else {
                i++;
            }
        }
        return Math.min(n, i + 1);
    }

    // ====================================================================================== parser

    private final String src;
    private final List<Tok> toks;
    private final boolean ts;
    private int p;
    private boolean noIn;
    private List<String> errs = new ArrayList<>();

    private JsParser(String src, boolean ts) {
        this.src = src;
        this.ts = ts;
        this.toks = lex(src);
    }

    /** Parses a whole file. Never throws; problems are collected in {@link Program#errors}. */
    static Program parse(String source, boolean typescript) {
        JsParser ps = new JsParser(source, typescript);
        Program prog = new Program();
        ps.errs = prog.errors;
        while (ps.peek().type != T.EOF) {
            int before = ps.p;
            try {
                S s = ps.statement();
                if (s != null) {
                    prog.body.add(s);
                }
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

    private boolean at(String punct) {
        Tok t = peek();
        return t.type == T.P && t.text.equals(punct);
    }

    private boolean atId(String kw) {
        Tok t = peek();
        return t.type == T.ID && t.text.equals(kw);
    }

    private boolean accept(String punct) {
        if (at(punct)) {
            p++;
            return true;
        }
        return false;
    }

    private void expect(String punct) {
        if (!accept(punct)) {
            throw new ParseError("expected '" + punct + "' but found '" + peek().text + "'");
        }
    }

    private <X extends N> X fin(X n, int startTok) {
        Tok a = toks.get(startTok);
        Tok b = toks.get(Math.max(startTok, p - 1));
        n.line = a.line;
        n.text = src.substring(Math.min(a.pos, src.length()), Math.max(Math.min(a.pos, src.length()), Math.min(b.end, src.length())));
        return n;
    }

    /** Skips to the end of the broken statement so parsing can continue. */
    private void recover(int from) {
        p = Math.max(p, from);
        int depth = 0;
        int guard = 0;
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (t.type == T.P) {
                String x = t.text;
                if (x.equals("(") || x.equals("[") || x.equals("{")) {
                    depth++;
                } else if (x.equals(")") || x.equals("]") || x.equals("}")) {
                    if (depth == 0) {
                        if (guard == 0) {
                            next();       // stray closer: consume it so we make progress
                        }
                        return;
                    }
                    depth--;
                } else if (x.equals(";") && depth == 0) {
                    next();
                    return;
                }
            }
            if (guard > 0 && depth == 0 && t.nl) {
                return;
            }
            next();
            guard++;
        }
    }

    // ---------- statements ----------

    private List<S> blockBody() {
        expect("{");
        List<S> out = new ArrayList<>();
        while (!at("}") && peek().type != T.EOF) {
            int before = p;
            try {
                S s = statement();
                if (s != null) {
                    out.add(s);
                }
            } catch (ParseError e) {
                errs.add("line " + toks.get(Math.min(before, toks.size() - 1)).line + ": " + e.getMessage());
                recover(before);
            }
        }
        expect("}");
        return out;
    }

    private S statement() {
        Tok t = peek();
        int line = t.line;
        S s = statement0(t);
        if (s != null) {
            s.line = line;
        }
        return s;
    }

    private S statement0(Tok t) {
        if (t.type == T.P) {
            if (t.text.equals("{")) {
                return new Blk(blockBody());
            }
            if (t.text.equals(";")) {
                next();
                return null;
            }
        }
        if (t.type == T.ID) {
            Tok n1 = peek(1);
            switch (t.text) {
                case "import":
                    if (!(n1.type == T.P && (n1.text.equals("(") || n1.text.equals(".")))) {
                        return importStmt();
                    }
                    break;
                case "export":
                    return exportStmt();
                case "const": case "var":
                    return decl();
                case "let":
                    if (n1.type == T.ID || (n1.type == T.P && (n1.text.equals("[") || n1.text.equals("{")))) {
                        return decl();
                    }
                    break;
                case "function":
                    return fnDecl();
                case "async":
                    if (n1.type == T.ID && n1.text.equals("function") && !n1.nl) {
                        next();
                        return fnDecl();
                    }
                    break;
                case "class":
                    skipClass();
                    return null;
                case "if":
                    return ifStmt();
                case "for":
                    return forStmt();
                case "while": {
                    next();
                    Loop l = new Loop();
                    l.kind = "while";
                    expect("(");
                    l.cond = expr();
                    expect(")");
                    l.body = bodyStmt();
                    return l;
                }
                case "do": {
                    next();
                    Loop l = new Loop();
                    l.kind = "do";
                    l.body = bodyStmt();
                    if (atId("while")) {
                        next();
                        expect("(");
                        l.cond = expr();
                        expect(")");
                    }
                    accept(";");
                    return l;
                }
                case "try":
                    return tryStmt();
                case "switch":
                    return switchStmt();
                case "return": {
                    next();
                    Ret r = new Ret();
                    if (!at(";") && !at("}") && !peek().nl && peek().type != T.EOF) {
                        r.e = expr();
                    }
                    accept(";");
                    return r;
                }
                case "throw": {
                    next();
                    if (!peek().nl) {
                        expr();
                    }
                    accept(";");
                    return null;
                }
                case "break": case "continue": {
                    next();
                    if (peek().type == T.ID && !peek().nl) {
                        next();
                    }
                    accept(";");
                    return null;
                }
                case "interface": case "enum": case "namespace": case "declare": case "abstract":
                    if (ts && n1.type == T.ID) {
                        skipTypeDeclaration();
                        return null;
                    }
                    break;
                case "type":
                    if (ts && n1.type == T.ID && (peek(2).text.equals("=") || peek(2).text.equals("<"))) {
                        skipTypeDeclaration();
                        return null;
                    }
                    break;
                default:
                    break;
            }
            if (n1.type == T.P && n1.text.equals(":") && !REGEX_AFTER.contains(t.text) && peek(2).type != T.EOF
                    && isLabel(t.text)) {
                next();
                next();
                return statement();
            }
        }
        N e = expr();
        if (!at(";") && !at("}") && peek().type != T.EOF && !peek().nl) {
            throw new ParseError("unexpected '" + peek().text + "'");
        }
        accept(";");
        return new ExprS(e);
    }

    private static boolean isLabel(String id) {
        return !id.equals("default") && !id.equals("case");
    }

    private S bodyStmt() {
        S s = statement();
        return s == null ? new Skip() : s;
    }

    private void skipClass() {
        next();
        int guard = 0;
        while (!at("{") && peek().type != T.EOF && guard++ < 200) {
            next();
        }
        skipBalanced();
    }

    /** Skips a balanced { } / ( ) / [ ] group starting at the current opener. */
    private void skipBalanced() {
        int depth = 0;
        do {
            Tok t = next();
            if (t.type == T.P) {
                String x = t.text;
                if (x.equals("{") || x.equals("(") || x.equals("[")) {
                    depth++;
                } else if (x.equals("}") || x.equals(")") || x.equals("]")) {
                    depth--;
                }
            }
        } while (depth > 0 && peek().type != T.EOF);
    }

    private void skipTypeDeclaration() {
        int depth = 0;
        Tok prev = next();
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (t.type == T.P) {
                String x = t.text;
                if (x.equals("{") || x.equals("(") || x.equals("[")) {
                    depth++;
                } else if (x.equals("}") || x.equals(")") || x.equals("]")) {
                    depth--;
                    if (depth == 0 && x.equals("}") && !operatorContinues(peek(1))) {
                        next();
                        return;
                    }
                } else if (x.equals(";") && depth == 0) {
                    next();
                    return;
                }
            }
            if (depth == 0 && t.nl && !(prev.type == T.P && "=|&,:<".contains(prev.text)) && !operatorContinues(t)
                    && prev != null && !prev.text.equals("declare")) {
                return;
            }
            prev = next();
        }
    }

    private static boolean operatorContinues(Tok t) {
        return t.type == T.P && (t.text.equals("|") || t.text.equals("&") || t.text.equals("=>"));
    }

    private S importStmt() {
        next();
        Imp imp = new Imp();
        if (peek().type == T.STR) {
            imp.from = next().text;
            accept(";");
            return imp;
        }
        if (atId("type") && !peek(1).text.equals("from")) {
            next();
        }
        while (!(atId("from") && peek(1).type == T.STR) && peek().type != T.EOF) {
            if (accept("*")) {
                if (atId("as")) {
                    next();
                }
                imp.ns = next().text;
            } else if (accept("{")) {
                while (!at("}") && peek().type != T.EOF) {
                    if (atId("type") && peek(1).type == T.ID && !peek(1).text.equals("as")) {
                        next();
                    }
                    String imported = next().text;
                    String local = imported;
                    if (atId("as")) {
                        next();
                        local = next().text;
                    }
                    imp.named.add(new String[] {imported, local});
                    accept(",");
                }
                expect("}");
            } else if (peek().type == T.ID) {
                imp.def = next().text;
            } else {
                next();
            }
        }
        if (atId("from")) {
            next();
            imp.from = next().text;
        }
        accept(";");
        return imp;
    }

    private S exportStmt() {
        next();
        Exp ex = new Exp();
        if (atId("default")) {
            next();
            ex.isDefault = true;
            if (atId("function") || (atId("async") && peek(1).text.equals("function"))) {
                if (atId("async")) {
                    next();
                }
                ex.inner = fnDecl();
            } else if (atId("class")) {
                skipClass();
                ex.inner = new Skip();
            } else {
                ex.expr = expr();
                accept(";");
            }
            return ex;
        }
        if (at("{") || at("*")) {
            int guard = 0;
            while (!at(";") && !peek().nl && peek().type != T.EOF && guard++ < 500) {
                if (at("{")) {
                    skipBalanced();
                } else {
                    next();
                }
            }
            accept(";");
            return new Skip();
        }
        if (atId("class") || atId("interface") || atId("enum") || atId("type") || atId("declare")
                || atId("abstract") || atId("namespace")) {
            if (atId("class")) {
                skipClass();
            } else {
                skipTypeDeclaration();
            }
            return new Skip();
        }
        if (atId("async") && peek(1).text.equals("function")) {
            next();
        }
        ex.inner = statement0(peek());
        if (ex.inner != null) {
            ex.inner.line = ex.line;
        }
        return ex;
    }

    private S decl() {
        Decl d = new Decl();
        d.kind = next().text;
        do {
            Dc dc = new Dc();
            if (at("{") || at("[")) {
                dc.target = primary();
                collectNames(dc.target, dc.names);
            } else {
                Tok id = next();
                if (id.type != T.ID) {
                    throw new ParseError("expected a variable name");
                }
                dc.names.add(id.text);
                Id target = new Id(id.text);
                target.text = id.text;
                dc.target = target;
            }
            if (ts && (at("!") || at(":"))) {
                if (accept("!")) {
                    // definite assignment
                }
                if (accept(":")) {
                    skipType(false);
                }
            }
            if (accept("=")) {
                dc.init = assign();
            }
            d.decls.add(dc);
        } while (accept(","));
        accept(";");
        return d;
    }

    private static void collectNames(N n, List<String> out) {
        if (n instanceof Id) {
            out.add(((Id) n).name);
        } else if (n instanceof Obj) {
            for (Prop pr : ((Obj) n).props) {
                if (pr.value != null) {
                    collectNames(pr.value, out);
                }
            }
        } else if (n instanceof Arr) {
            for (N i : ((Arr) n).items) {
                collectNames(i, out);
            }
        } else if (n instanceof Asg) {
            collectNames(((Asg) n).target, out);
        } else if (n instanceof Spread) {
            collectNames(((Spread) n).e, out);
        }
    }

    private S fnDecl() {
        next();                       // function
        accept("*");
        FnDecl d = new FnDecl();
        String name = null;
        if (peek().type == T.ID) {
            name = next().text;
        }
        Fn f = fnRest(name);
        d.name = name;
        d.fn = f;
        return d;
    }

    /** Parses "(params) [: type] { body }". */
    private Fn fnRest(String name) {
        int start = p;
        if (ts && at("<")) {
            skipAngles();
        }
        Fn f = new Fn();
        f.name = name;
        params(f);
        if (ts && at(":")) {
            next();
            skipType(true);
        }
        f.body = blockBody();
        return fin(f, start);
    }

    private void skipAngles() {
        int depth = 0;
        do {
            Tok t = next();
            if (t.type == T.P) {
                if (t.text.equals("<")) {
                    depth++;
                } else if (t.text.equals(">")) {
                    depth--;
                } else if (t.text.equals(">>")) {
                    depth -= 2;
                }
            }
        } while (depth > 0 && peek().type != T.EOF);
    }

    private void params(Fn f) {
        expect("(");
        while (!at(")") && peek().type != T.EOF) {
            accept("...");
            if (ts && peek().type == T.ID && isModifier(peek().text) && peek(1).type == T.ID) {
                next();
            }
            if (at("{") || at("[")) {
                N pat = primary();
                List<String> names = new ArrayList<>();
                collectNames(pat, names);
                f.params.add(names.isEmpty() ? "_" : names.get(0));
                f.defaults.add(null);
            } else {
                Tok id = next();
                f.params.add(id.text);
                if (ts) {
                    accept("?");
                    if (accept(":")) {
                        skipType(false);
                    }
                }
                f.defaults.add(accept("=") ? assign() : null);
                if (f.defaults.size() < f.params.size()) {
                    f.defaults.add(null);
                }
                accept(",");
                continue;
            }
            if (ts) {
                accept("?");
                if (accept(":")) {
                    skipType(false);
                }
            }
            if (accept("=")) {
                assign();
            }
            accept(",");
        }
        expect(")");
    }

    private static boolean isModifier(String s) {
        return s.equals("public") || s.equals("private") || s.equals("protected") || s.equals("readonly");
    }

    /** Skips a TypeScript type annotation. */
    private void skipType(boolean returnType) {
        int depth = 0;
        Tok prev = null;
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (depth == 0 && prev != null && t.nl && !operatorContinues(t)
                    && !(prev.type == T.P && (prev.text.equals("|") || prev.text.equals("&") || prev.text.equals(":")
                            || prev.text.equals("=>") || prev.text.equals(",")))
                    && !(t.type == T.P && (t.text.equals(".") || t.text.equals("[") || t.text.equals("<")))) {
                break;
            }
            if (t.type == T.P) {
                String x = t.text;
                if (depth == 0) {
                    if (x.equals(",") || x.equals(";") || x.equals(")") || x.equals("]") || x.equals("}")
                            || x.equals("=")) {
                        break;
                    }
                    if (returnType && (x.equals("{") || x.equals("=>"))) {
                        break;
                    }
                }
                if (x.equals("(") || x.equals("[") || x.equals("{") || x.equals("<")) {
                    depth++;
                } else if (x.equals(")") || x.equals("]") || x.equals("}") || x.equals(">")) {
                    depth = Math.max(0, depth - 1);
                } else if (x.equals(">>")) {
                    depth = Math.max(0, depth - 2);
                } else if (x.equals(">>>")) {
                    depth = Math.max(0, depth - 3);
                }
            }
            prev = next();
        }
    }

    private S ifStmt() {
        next();
        If s = new If();
        expect("(");
        s.cond = expr();
        expect(")");
        s.then = bodyStmt();
        if (atId("else")) {
            next();
            s.otherwise = bodyStmt();
        }
        return s;
    }

    private S forStmt() {
        next();
        if (atId("await")) {
            next();
        }
        expect("(");
        Loop l = new Loop();
        int save = p;
        boolean declared = atId("const") || atId("let") || atId("var");
        if (declared || peek().type == T.ID) {
            int q = p + (declared ? 1 : 0);
            // for (const x of ...) / for (x in ...)
            int pos = q;
            Tok first = toks.get(Math.min(pos, toks.size() - 1));
            if (first.type == T.ID || (first.type == T.P && (first.text.equals("[") || first.text.equals("{")))) {
                int depth = 0;
                int k = pos;
                while (k < toks.size()) {
                    Tok t = toks.get(k);
                    if (t.type == T.P && (t.text.equals("[") || t.text.equals("{") || t.text.equals("("))) {
                        depth++;
                    } else if (t.type == T.P && (t.text.equals("]") || t.text.equals("}") || t.text.equals(")"))) {
                        depth--;
                    }
                    if (depth == 0 && k > pos - 1 && t.type == T.ID && (t.text.equals("of") || t.text.equals("in"))
                            && k > pos) {
                        l.kind = t.text;
                        break;
                    }
                    if (depth == 0 && t.type == T.P && (t.text.equals(";") || t.text.equals("=") || t.text.equals(","))) {
                        break;
                    }
                    if (depth < 0 || t.type == T.EOF) {
                        break;
                    }
                    k++;
                }
                if (l.kind != null) {
                    if (declared) {
                        next();
                    }
                    List<String> names = new ArrayList<>();
                    if (at("[") || at("{")) {
                        collectNames(primary(), names);
                    } else {
                        names.add(next().text);
                    }
                    l.var = names.isEmpty() ? "_" : names.get(0);
                    next();                       // of / in
                    l.cond = expr();
                    expect(")");
                    l.body = bodyStmt();
                    return l;
                }
            }
        }
        p = save;
        l.kind = "for";
        if (!at(";")) {
            boolean prevNoIn = noIn;
            noIn = true;
            try {
                if (atId("const") || atId("let") || atId("var")) {
                    l.init = decl();
                } else {
                    l.init = new ExprS(expr());
                    accept(";");
                }
            } finally {
                noIn = prevNoIn;
            }
        } else {
            next();
        }
        if (!at(";")) {
            l.cond = expr();
        }
        expect(";");
        if (!at(")")) {
            l.update = expr();
            while (accept(",")) {
                expr();
            }
        }
        expect(")");
        l.body = bodyStmt();
        return l;
    }

    private S tryStmt() {
        next();
        Try t = new Try();
        t.block = blockBody();
        if (atId("catch")) {
            next();
            if (accept("(")) {
                int depth = 1;
                while (depth > 0 && peek().type != T.EOF) {
                    Tok x = next();
                    if (x.type == T.P && x.text.equals("(")) {
                        depth++;
                    } else if (x.type == T.P && x.text.equals(")")) {
                        depth--;
                    }
                }
            }
            t.handler = blockBody();
        }
        if (atId("finally")) {
            next();
            t.fin = blockBody();
        }
        return t;
    }

    private S switchStmt() {
        next();
        Sw s = new Sw();
        expect("(");
        s.disc = expr();
        expect(")");
        expect("{");
        List<S> cur = null;
        while (!at("}") && peek().type != T.EOF) {
            if (atId("case") || atId("default")) {
                boolean isCase = atId("case");
                next();
                if (isCase) {
                    expr();
                }
                expect(":");
                cur = new ArrayList<>();
                s.cases.add(cur);
            } else {
                int before = p;
                try {
                    S st = statement();
                    if (st != null && cur != null) {
                        cur.add(st);
                    }
                } catch (ParseError e) {
                    errs.add("line " + toks.get(Math.min(before, toks.size() - 1)).line + ": " + e.getMessage());
                    recover(before);
                }
            }
        }
        expect("}");
        return s;
    }

    // ---------- expressions ----------

    N expr() {
        return assign();
    }

    private N assign() {
        int start = p;
        Tok t = peek();
        if (t.type == T.ID && t.text.equals("async") && !peek(1).nl) {
            Tok n1 = peek(1);
            if ((n1.type == T.ID && peek(2).type == T.P && peek(2).text.equals("=>"))
                    || (n1.type == T.P && n1.text.equals("(") && arrowAhead(p + 1))) {
                next();
                return assign();
            }
            if (n1.type == T.ID && n1.text.equals("function")) {
                next();
                return assign();
            }
        }
        if (t.type == T.ID && peek(1).type == T.P && peek(1).text.equals("=>") && !isReserved(t.text)) {
            next();
            Fn f = new Fn();
            f.params.add(t.text);
            f.defaults.add(null);
            return arrowBody(f, start);
        }
        if (t.type == T.P && t.text.equals("(") && arrowAhead(p)) {
            Fn f = new Fn();
            if (ts && at("<")) {
                skipAngles();
            }
            params(f);
            if (ts && at(":")) {
                next();
                skipType(true);
            }
            expect("=>");
            return arrowBody(f, start);
        }
        N left = cond();
        Tok o = peek();
        if (o.type == T.P && isAssignOp(o.text) && (left instanceof Id || left instanceof Mem || left instanceof Obj
                || left instanceof Arr)) {
            next();
            N right = assign();
            return fin(new Asg(o.text, left, right), start);
        }
        return left;
    }

    private N arrowBody(Fn f, int start) {
        if (at("{")) {
            f.body = blockBody();
        } else {
            f.exprBody = assign();
        }
        return fin(f, start);
    }

    private static boolean isReserved(String s) {
        return s.equals("function") || s.equals("return") || s.equals("typeof") || s.equals("new");
    }

    private static boolean isAssignOp(String s) {
        switch (s) {
            case "=": case "+=": case "-=": case "*=": case "/=": case "%=": case "**=": case "<<=": case ">>=":
            case ">>>=": case "&=": case "|=": case "^=": case "&&=": case "||=": case "??=":
                return true;
            default:
                return false;
        }
    }

    /** True when the "(" at token index {@code at} starts the parameter list of an arrow function. */
    private boolean arrowAhead(int at) {
        int depth = 0;
        int k = at;
        while (k < toks.size()) {
            Tok t = toks.get(k);
            if (t.type == T.EOF) {
                return false;
            }
            if (t.type == T.P) {
                if (t.text.equals("(")) {
                    depth++;
                } else if (t.text.equals(")")) {
                    depth--;
                    if (depth == 0) {
                        Tok nx = toks.get(Math.min(k + 1, toks.size() - 1));
                        if (nx.type == T.P && nx.text.equals("=>")) {
                            return true;
                        }
                        if (ts && nx.type == T.P && nx.text.equals(":")) {
                            for (int j = k + 2; j < Math.min(toks.size(), k + 60); j++) {
                                Tok y = toks.get(j);
                                if (y.type == T.P && y.text.equals("=>")) {
                                    return true;
                                }
                                if (y.type == T.P && (y.text.equals(";") || y.text.equals("{"))) {
                                    return false;
                                }
                            }
                        }
                        return false;
                    }
                }
            }
            k++;
        }
        return false;
    }

    private N cond() {
        int start = p;
        N c = bin(0);
        if (at("?")) {
            next();
            boolean prevNoIn = noIn;
            noIn = false;
            N a = assign();
            noIn = prevNoIn;
            expect(":");
            N b = assign();
            return fin(new Cond(c, a, b), start);
        }
        return c;
    }

    private int prec(Tok t) {
        if (t.type == T.ID) {
            if (t.text.equals("instanceof") || (t.text.equals("in") && !noIn)) {
                return 8;
            }
            return -1;
        }
        if (t.type != T.P) {
            return -1;
        }
        switch (t.text) {
            case "??": return 1;
            case "||": return 2;
            case "&&": return 3;
            case "|": return 4;
            case "^": return 5;
            case "&": return 6;
            case "==": case "!=": case "===": case "!==": return 7;
            case "<": case ">": case "<=": case ">=": return 8;
            case "<<": case ">>": case ">>>": return 9;
            case "+": case "-": return 10;
            case "*": case "/": case "%": return 11;
            case "**": return 12;
            default: return -1;
        }
    }

    private N bin(int min) {
        int start = p;
        N left = unary();
        while (true) {
            Tok t = peek();
            if (ts && t.type == T.ID && (t.text.equals("as") || t.text.equals("satisfies")) && !t.nl) {
                next();
                skipTypeRef();
                continue;
            }
            int pr = prec(t);
            if (pr < 0 || pr < min) {
                return left;
            }
            next();
            N right = t.text.equals("**") ? bin(pr) : bin(pr + 1);
            left = fin(new Bin(t.text, left, right), start);
        }
    }

    private void skipTypeRef() {
        // "as const", "as Foo<Bar>[]", "as A | B"
        while (true) {
            if (peek().type == T.ID || peek().type == T.STR || peek().type == T.NUM) {
                next();
                while (accept(".")) {
                    next();
                }
            } else if (at("{") || at("(")) {
                skipBalanced();
            } else {
                return;
            }
            if (at("<")) {
                skipAngles();
            }
            while (at("[") && peek(1).text.equals("]")) {
                next();
                next();
            }
            if (at("|") || at("&")) {
                next();
                continue;
            }
            return;
        }
    }

    private N unary() {
        int start = p;
        Tok t = peek();
        if (t.type == T.P) {
            switch (t.text) {
                case "!": case "-": case "+": case "~": case "++": case "--": {
                    next();
                    return fin(new Un(t.text, unary()), start);
                }
                default:
                    break;
            }
        } else if (t.type == T.ID) {
            switch (t.text) {
                case "typeof": case "void": case "delete": case "await": case "yield": {
                    next();
                    if (t.text.equals("yield") && (peek().nl || at(")") || at(";"))) {
                        return fin(new Null(), start);
                    }
                    return fin(new Un(t.text, unary()), start);
                }
                case "new":
                    return postfix(newExpr(), start);
                default:
                    break;
            }
        }
        return postfix(primary(), start);
    }

    private N newExpr() {
        int start = p;
        next();                               // new
        if (at(".")) {
            next();
            next();
            return fin(new Id("new.target"), start);
        }
        N callee = primary();
        while (true) {
            if (at(".")) {
                next();
                String name = next().text;
                callee = fin(new Mem(callee, name, null), start);
            } else if (at("[")) {
                next();
                N idx = expr();
                expect("]");
                callee = fin(new Mem(callee, null, idx), start);
            } else {
                break;
            }
        }
        if (ts && at("<")) {
            skipAngles();
        }
        List<N> args = at("(") ? args() : new ArrayList<N>();
        return fin(new Call(callee, args, true), start);
    }

    private List<N> args() {
        expect("(");
        List<N> out = new ArrayList<>();
        while (!at(")") && peek().type != T.EOF) {
            int s = p;
            if (accept("...")) {
                out.add(fin(new Spread(assign()), s));
            } else {
                out.add(assign());
            }
            if (!at(")")) {
                expect(",");
            }
        }
        expect(")");
        return out;
    }

    private N postfix(N base, int start) {
        N n = base;
        while (true) {
            Tok t = peek();
            if (t.type == T.P) {
                String x = t.text;
                if (x.equals(".") || x.equals("?.")) {
                    next();
                    if (x.equals("?.") && at("(")) {
                        n = fin(new Call(n, args(), false), start);
                    } else if (x.equals("?.") && at("[")) {
                        next();
                        N idx = expr();
                        expect("]");
                        n = fin(new Mem(n, null, idx), start);
                    } else {
                        Tok name = next();
                        if (name.type == T.P && name.text.equals("#")) {
                            name = next();
                        }
                        n = fin(new Mem(n, name.text, null), start);
                    }
                    continue;
                }
                if (x.equals("[") && !t.nl) {
                    next();
                    N idx = expr();
                    expect("]");
                    n = fin(new Mem(n, null, idx), start);
                    continue;
                }
                if (x.equals("(") && !t.nl) {
                    n = fin(new Call(n, args(), false), start);
                    continue;
                }
                if (x.equals("!") && ts && !t.nl && (peek(1).text.equals(".") || peek(1).text.equals("[")
                        || peek(1).text.equals("(") || peek(1).text.equals(")") || peek(1).text.equals(","))) {
                    next();
                    continue;
                }
                if (x.equals("<") && ts && genericCallAhead()) {
                    skipAngles();
                    continue;
                }
                if ((x.equals("++") || x.equals("--")) && !t.nl) {
                    next();
                    n = fin(new Un("post" + x, n), start);
                    continue;
                }
            } else if (t.type == T.TPL && !t.nl) {
                Tok tk = next();
                Tpl tpl = template(tk);
                Call c = new Call(n, new ArrayList<N>(), false);
                c.args.add(tpl);
                c.tagged = true;
                n = fin(c, start);
                continue;
            }
            return n;
        }
    }

    private boolean genericCallAhead() {
        int depth = 0;
        int k = p;
        while (k < toks.size() && k < p + 40) {
            Tok t = toks.get(k);
            if (t.type == T.P) {
                if (t.text.equals("<")) {
                    depth++;
                } else if (t.text.equals(">")) {
                    depth--;
                } else if (t.text.equals(">>")) {
                    depth -= 2;
                } else if (!(t.text.equals(",") || t.text.equals(".") || t.text.equals("[") || t.text.equals("]")
                        || t.text.equals("|") || t.text.equals("&") || t.text.equals("{") || t.text.equals("}")
                        || t.text.equals(":") || t.text.equals(";") || t.text.equals("?"))) {
                    return false;
                }
                if (depth <= 0) {
                    Tok nx = toks.get(Math.min(k + 1, toks.size() - 1));
                    return nx.type == T.P && nx.text.equals("(");
                }
            } else if (t.type == T.EOF) {
                return false;
            }
            k++;
        }
        return false;
    }

    private Tpl template(Tok tk) {
        Tpl tpl = new Tpl();
        tpl.line = tk.line;
        tpl.text = src.substring(tk.pos, Math.min(tk.end, src.length()));
        for (Object part : tk.parts) {
            if (part instanceof TplExpr) {
                TplExpr te = (TplExpr) part;
                try {
                    JsParser sub = new JsParser(te.src, ts);
                    N e = sub.expr();
                    e.line = te.line;
                    tpl.parts.add(e);
                } catch (ParseError | StackOverflowError ex) {
                    Raw r = new Raw(te.src.trim());
                    r.line = te.line;
                    tpl.parts.add(r);
                }
            } else {
                tpl.parts.add(part);
            }
        }
        return tpl;
    }

    private N primary() {
        int start = p;
        Tok t = next();
        switch (t.type) {
            case NUM: {
                double v;
                try {
                    String raw = t.text.replace("_", "");
                    if (raw.endsWith("n")) {
                        raw = raw.substring(0, raw.length() - 1);
                    }
                    if (raw.startsWith("0x") || raw.startsWith("0X")) {
                        v = Long.parseLong(raw.substring(2), 16);
                    } else if (raw.startsWith("0b") || raw.startsWith("0B")) {
                        v = Long.parseLong(raw.substring(2), 2);
                    } else if (raw.startsWith("0o") || raw.startsWith("0O")) {
                        v = Long.parseLong(raw.substring(2), 8);
                    } else {
                        v = Double.parseDouble(raw);
                    }
                } catch (NumberFormatException e) {
                    v = Double.NaN;
                }
                return fin(new Num(t.text.replace("_", ""), v), start);
            }
            case STR:
                return fin(new Str(t.text), start);
            case TPL:
                return template(t);
            case RE:
                return fin(new Raw(t.text), start);
            case ID:
                return identifierPrimary(t, start);
            case P:
                break;
            default:
                throw new ParseError("unexpected end of input");
        }
        switch (t.text) {
            case "(": {
                N e = expr();
                while (accept(",")) {
                    e = expr();
                }
                expect(")");
                return e;
            }
            case "[": {
                Arr a = new Arr();
                while (!at("]") && peek().type != T.EOF) {
                    if (at(",")) {
                        next();
                        a.items.add(new Null());
                        continue;
                    }
                    int s = p;
                    if (accept("...")) {
                        a.items.add(fin(new Spread(assign()), s));
                    } else {
                        a.items.add(assign());
                    }
                    if (!at("]")) {
                        expect(",");
                    }
                }
                expect("]");
                return fin(a, start);
            }
            case "{":
                return object(start);
            default:
                throw new ParseError("unexpected '" + t.text + "'");
        }
    }

    private N identifierPrimary(Tok t, int start) {
        switch (t.text) {
            case "true":
                return fin(new Bool(true), start);
            case "false":
                return fin(new Bool(false), start);
            case "null":
                return fin(new Null(), start);
            case "function": {
                accept("*");
                String name = peek().type == T.ID ? next().text : null;
                return fnRest(name);
            }
            case "class": {
                p--;
                int s = p;
                skipClass();
                return fin(new Raw("class"), s);
            }
            default:
                return fin(new Id(t.text), start);
        }
    }

    private N object(int start) {
        Obj o = new Obj();
        while (!at("}") && peek().type != T.EOF) {
            Prop pr = new Prop();
            if (accept("...")) {
                pr.spread = true;
                pr.value = assign();
            } else {
                Tok k = peek();
                if (k.type == T.ID && (k.text.equals("get") || k.text.equals("set") || k.text.equals("async"))
                        && !(peek(1).type == T.P && (peek(1).text.equals(":") || peek(1).text.equals(",")
                                || peek(1).text.equals("(") || peek(1).text.equals("}")))) {
                    next();
                }
                accept("*");
                Tok key = next();
                if (key.type == T.P && key.text.equals("[")) {
                    pr.keyExpr = assign();
                    expect("]");
                } else if (key.type == T.STR || key.type == T.ID || key.type == T.NUM) {
                    pr.key = key.text;
                } else {
                    throw new ParseError("unexpected '" + key.text + "' in object literal");
                }
                if (at("(")) {
                    pr.value = fnRest(pr.key);
                } else if (accept(":")) {
                    pr.value = assign();
                } else {
                    Id shorthand = new Id(pr.key);
                    shorthand.text = pr.key;
                    shorthand.line = key.line;
                    pr.value = shorthand;
                    if (at("=")) {
                        next();
                        N def = assign();
                        pr.value = new Asg("=", shorthand, def);
                    }
                }
            }
            o.props.add(pr);
            if (!at("}")) {
                expect(",");
            }
        }
        expect("}");
        return fin(o, start);
    }

    // ====================================================================================== utilities

    /** Calls {@code c} for {@code root} and every expression node below it (statements are descended into). */
    static void visit(Object root, Consumer<N> c) {
        if (root == null) {
            return;
        }
        if (root instanceof N) {
            N n = (N) root;
            c.accept(n);
            if (n instanceof Mem) {
                visit(((Mem) n).obj, c);
                visit(((Mem) n).idx, c);
            } else if (n instanceof Call) {
                visit(((Call) n).fn, c);
                for (N a : ((Call) n).args) {
                    visit(a, c);
                }
            } else if (n instanceof Obj) {
                for (Prop pr : ((Obj) n).props) {
                    visit(pr.keyExpr, c);
                    visit(pr.value, c);
                }
            } else if (n instanceof Arr) {
                for (N i : ((Arr) n).items) {
                    visit(i, c);
                }
            } else if (n instanceof Tpl) {
                for (Object part : ((Tpl) n).parts) {
                    if (part instanceof N) {
                        visit(part, c);
                    }
                }
            } else if (n instanceof Spread) {
                visit(((Spread) n).e, c);
            } else if (n instanceof Bin) {
                visit(((Bin) n).l, c);
                visit(((Bin) n).r, c);
            } else if (n instanceof Un) {
                visit(((Un) n).e, c);
            } else if (n instanceof Cond) {
                visit(((Cond) n).c, c);
                visit(((Cond) n).a, c);
                visit(((Cond) n).b, c);
            } else if (n instanceof Asg) {
                visit(((Asg) n).target, c);
                visit(((Asg) n).value, c);
            } else if (n instanceof Fn) {
                Fn f = (Fn) n;
                visit(f.exprBody, c);
                if (f.body != null) {
                    for (S s : f.body) {
                        visit(s, c);
                    }
                }
            }
            return;
        }
        S s = (S) root;
        if (s instanceof ExprS) {
            visit(((ExprS) s).e, c);
        } else if (s instanceof Decl) {
            for (Dc d : ((Decl) s).decls) {
                visit(d.init, c);
            }
        } else if (s instanceof Blk) {
            for (S x : ((Blk) s).body) {
                visit(x, c);
            }
        } else if (s instanceof If) {
            visit(((If) s).cond, c);
            visit(((If) s).then, c);
            visit(((If) s).otherwise, c);
        } else if (s instanceof Loop) {
            visit(((Loop) s).init, c);
            visit(((Loop) s).cond, c);
            visit(((Loop) s).update, c);
            visit(((Loop) s).body, c);
        } else if (s instanceof Ret) {
            visit(((Ret) s).e, c);
        } else if (s instanceof Try) {
            for (S x : ((Try) s).block) {
                visit(x, c);
            }
            for (S x : ((Try) s).handler) {
                visit(x, c);
            }
            for (S x : ((Try) s).fin) {
                visit(x, c);
            }
        } else if (s instanceof Sw) {
            visit(((Sw) s).disc, c);
            for (List<S> cs : ((Sw) s).cases) {
                for (S x : cs) {
                    visit(x, c);
                }
            }
        } else if (s instanceof FnDecl) {
            visit(((FnDecl) s).fn, c);
        } else if (s instanceof Exp) {
            visit(((Exp) s).inner, c);
            visit(((Exp) s).expr, c);
        }
    }
}
