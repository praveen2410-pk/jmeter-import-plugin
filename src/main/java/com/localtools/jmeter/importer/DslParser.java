package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Tolerant parser for the builder-style DSL code found in Gatling simulations (Java syntax). It extracts variable
 * declarations and expression statements as call chains; classes, methods and imports are skipped. Nothing is
 * executed.
 */
final class DslParser {

    abstract static class E {
        int line;
        String text = "";
    }

    static final class Lit extends E {
        final String v;
        Lit(String v) { this.v = v; }
    }

    static final class Numb extends E {
        final String raw;
        final double v;
        Numb(String raw, double v) { this.raw = raw; this.v = v; }
    }

    static final class Name extends E {
        final String id;
        Name(String id) { this.id = id; }
    }

    /** Method call; {@code recv == null} for a bare call such as exec(...) or http("x"). */
    static final class Call extends E {
        final E recv;
        final String name;
        final List<E> args;
        final boolean parens;
        Call(E recv, String name, List<E> args, boolean parens) {
            this.recv = recv; this.name = name; this.args = args; this.parens = parens;
        }
    }

    static final class Bin extends E {
        final String op;
        final E l;
        final E r;
        Bin(String op, E l, E r) { this.op = op; this.l = l; this.r = r; }
    }

    static final class Lam extends E {
        final List<String> params = new ArrayList<>();
        String body = "";
        E bodyExpr;
    }

    static final class Arr extends E {
        final List<E> items = new ArrayList<>();
    }

    static final class Other extends E { }

    static final class Decl {
        String name;
        E init;
        int line;
    }

    static final class Program {
        final List<Decl> decls = new ArrayList<>();
        final List<E> exprs = new ArrayList<>();
        final List<String> errors = new ArrayList<>();
    }

    // ------------------------------------------------------------------ lexer

    private enum T { ID, STR, NUM, P, EOF }

    private static final class Tok {
        final T type;
        final String text;
        final int line;
        final int pos;
        int end;
        Tok(T type, String text, int line, int pos) { this.type = type; this.text = text; this.line = line; this.pos = pos; }
    }

    private static final String[] PUNCT = {">>>=", "<<=", ">>=", "->", "::", "==", "!=", "<=", ">=", "&&", "||", "++", "--",
        "+=", "-=", "*=", "/=", "%="};

    private static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ParseError(String m) { super(m, null, false, false); }
    }

    private static List<Tok> lex(String s) {
        List<Tok> out = new ArrayList<>();
        int i = 0;
        int n = s.length();
        int line = 1;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n') {
                line++;
                i++;
                continue;
            }
            if (Character.isWhitespace(c) || c == '\ufeff') {
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '/') {
                while (i < n && s.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < n && s.charAt(i + 1) == '*') {
                int e = s.indexOf("*/", i + 2);
                int stop = e < 0 ? n : e;
                for (int k = i; k < stop; k++) {
                    if (s.charAt(k) == '\n') {
                        line++;
                    }
                }
                i = e < 0 ? n : e + 2;
                continue;
            }
            int start = i;
            Tok t;
            if (Character.isJavaIdentifierStart(c)) {
                while (i < n && Character.isJavaIdentifierPart(s.charAt(i))) {
                    i++;
                }
                t = new Tok(T.ID, s.substring(start, i), line, start);
            } else if (Character.isDigit(c) || (c == '.' && i + 1 < n && Character.isDigit(s.charAt(i + 1)))) {
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_' || s.charAt(i) == '.')) {
                    i++;
                }
                t = new Tok(T.NUM, s.substring(start, i), line, start);
            } else if (s.startsWith("\"\"\"", i)) {
                int close = s.indexOf("\"\"\"", i + 3);
                while (close > 0 && s.charAt(close - 1) == '\\') {
                    close = s.indexOf("\"\"\"", close + 1);
                }
                if (close < 0) {
                    close = n;
                }
                String raw = s.substring(i + 3, close);
                t = new Tok(T.STR, textBlock(raw), line, start);
                for (int k = 0; k < raw.length(); k++) {
                    if (raw.charAt(k) == '\n') {
                        line++;
                    }
                }
                i = Math.min(n, close + 3);
            } else if (c == '"' || c == '\'') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && s.charAt(i) != c && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\' && i + 1 < n) {
                        i = escape(s, i, sb);
                    } else {
                        sb.append(s.charAt(i++));
                    }
                }
                i = Math.min(n, i + 1);
                t = new Tok(T.STR, sb.toString(), line, start);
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
                t = new Tok(T.P, p, line, start);
            }
            t.end = i;
            out.add(t);
        }
        Tok eof = new Tok(T.EOF, "", line, n);
        eof.end = n;
        out.add(eof);
        return out;
    }

    private static int escape(String s, int i, StringBuilder sb) {
        char d = s.charAt(i + 1);
        i += 2;
        switch (d) {
            case 'n': sb.append('\n'); break;
            case 't': sb.append('\t'); break;
            case 'r': sb.append('\r'); break;
            case 'b': sb.append('\b'); break;
            case 'f': sb.append('\f'); break;
            case 's': sb.append(' '); break;
            case '0': sb.append('\0'); break;
            case 'u': {
                while (i < s.length() && s.charAt(i) == 'u') {
                    i++;
                }
                if (i + 4 <= s.length()) {
                    try {
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    } catch (NumberFormatException e) {
                        // fall through
                    }
                }
                sb.append('u');
                break;
            }
            default:
                sb.append(d);
        }
        return i;
    }

    /** Java text block: strips the incidental indentation and processes escapes. */
    static String textBlock(String raw) {
        int nl = raw.indexOf('\n');
        String body = nl >= 0 ? raw.substring(nl + 1) : raw;
        String[] lines = body.split("\n", -1);
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            boolean last = i == lines.length - 1;
            if (l.trim().isEmpty() && !last) {
                continue;
            }
            int ind = 0;
            while (ind < l.length() && (l.charAt(ind) == ' ' || l.charAt(ind) == '\t')) {
                ind++;
            }
            min = Math.min(min, ind);
        }
        if (min == Integer.MAX_VALUE) {
            min = 0;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i];
            String stripped = l.length() >= min ? l.substring(min) : l.trim();
            if (i < lines.length - 1) {
                stripped = stripped.replaceAll("[ \\t]+$", "");
            }
            sb.append(stripped);
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        StringBuilder out = new StringBuilder();
        String t = sb.toString();
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) == '\\' && i + 1 < t.length()) {
                if (t.charAt(i + 1) == '\n') {
                    i++;
                    continue;
                }
                i = escape(t, i, out) - 1;
            } else {
                out.append(t.charAt(i));
            }
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ parser

    private final String src;
    private final List<Tok> toks;
    private int p;

    private DslParser(String src) {
        this.src = src;
        this.toks = lex(src);
    }

    static Program parse(String source) {
        DslParser ps = new DslParser(source);
        Program prog = new Program();
        ps.scan(prog);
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
        return peek().type == T.P && peek().text.equals(punct);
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

    private <X extends E> X fin(X e, int startTok) {
        Tok a = toks.get(startTok);
        Tok b = toks.get(Math.max(startTok, p - 1));
        e.line = a.line;
        int from = Math.min(a.pos, src.length());
        e.text = src.substring(from, Math.max(from, Math.min(b.end, src.length())));
        return e;
    }

    private static boolean typeToken(Tok t) {
        if (t.type == T.ID) {
            return true;
        }
        return t.type == T.P && (t.text.equals("<") || t.text.equals(">") || t.text.equals(",") || t.text.equals(".")
                || t.text.equals("[") || t.text.equals("]") || t.text.equals("?") || t.text.equals("@"));
    }

    /** Walks the file looking for declarations (Type name = expr;), return statements and top-level calls. */
    private void scan(Program prog) {
        String lastMethod = null;
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (t.type == T.P && (t.text.equals(";") || t.text.equals("{") || t.text.equals("}"))) {
                next();
                continue;
            }
            int start = p;
            try {
                if (t.type == T.ID && t.text.equals("return")) {
                    next();
                    if (lastMethod != null && !at(";")) {
                        Decl d = new Decl();
                        d.name = lastMethod;
                        d.line = t.line;
                        d.init = expr();
                        prog.decls.add(d);
                    }
                    continue;
                }
                if (t.type == T.ID && (t.text.equals("import") || t.text.equals("package"))) {
                    while (peek().type != T.EOF && !at(";")) {
                        next();
                    }
                    continue;
                }
                // Type name = expr;
                int j = p;
                int guard = 0;
                while (typeToken(toks.get(j)) && guard++ < 24) {
                    j++;
                }
                Tok stop = toks.get(j);
                if (stop.type == T.P && stop.text.equals("=") && j > p && toks.get(j - 1).type == T.ID) {
                    Decl d = new Decl();
                    d.name = toks.get(j - 1).text;
                    d.line = toks.get(j - 1).line;
                    p = j + 1;
                    d.init = expr();
                    prog.decls.add(d);
                    continue;
                }
                // [modifiers] Type name ( ... ) {   -> method declaration
                if (stop.type == T.P && stop.text.equals("(") && j - p >= 2 && toks.get(j - 1).type == T.ID
                        && typeToken(toks.get(j - 2)) && !isKeyword(toks.get(j - 1).text)) {
                    int close = matching(j);
                    if (close > 0 && toks.get(close + 1).type == T.P && toks.get(close + 1).text.equals("{")) {
                        lastMethod = toks.get(j - 1).text;
                        p = close + 2;
                        continue;
                    }
                }
                if (t.type == T.ID && peek(1).type == T.P && (peek(1).text.equals("(") || peek(1).text.equals("."))
                        && !isKeyword(t.text)) {
                    E e = expr();
                    prog.exprs.add(e);
                    continue;
                }
            } catch (ParseError | StackOverflowError e) {
                prog.errors.add("line " + toks.get(Math.min(start, toks.size() - 1)).line + ": "
                        + (e instanceof ParseError ? e.getMessage() : "nesting too deep"));
                p = Math.max(p, start);
                int depth = 0;
                while (peek().type != T.EOF) {
                    Tok x = next();
                    if (x.type == T.P) {
                        if (x.text.equals("(") || x.text.equals("{") || x.text.equals("[")) {
                            depth++;
                        } else if (x.text.equals(")") || x.text.equals("}") || x.text.equals("]")) {
                            depth--;
                        } else if (x.text.equals(";") && depth <= 0) {
                            break;
                        }
                    }
                }
                continue;
            }
            if (p == start) {
                next();
            }
        }
    }

    private static boolean isKeyword(String s) {
        return s.equals("if") || s.equals("for") || s.equals("while") || s.equals("switch") || s.equals("catch")
                || s.equals("new") || s.equals("return") || s.equals("super") || s.equals("this") || s.equals("else")
                || s.equals("try") || s.equals("throw");
    }

    private int matching(int open) {
        int depth = 0;
        for (int k = open; k < toks.size(); k++) {
            Tok t = toks.get(k);
            if (t.type == T.P && t.text.equals("(")) {
                depth++;
            } else if (t.type == T.P && t.text.equals(")")) {
                depth--;
                if (depth == 0) {
                    return k;
                }
            } else if (t.type == T.EOF) {
                return -1;
            }
        }
        return -1;
    }

    // ---------- expressions

    E expr() {
        int start = p;
        E c = binary(1);
        if (at("?")) {
            next();
            E a = expr();
            expect(":");
            E b = expr();
            return fin(new Other(), start);
        }
        return c;
    }

    private static int prec(Tok t) {
        if (t.type != T.P) {
            return -1;
        }
        switch (t.text) {
            case "||": return 1;
            case "&&": return 2;
            case "==": case "!=": return 3;
            case "<": case ">": case "<=": case ">=": return 4;
            case "+": case "-": return 5;
            case "*": case "/": case "%": return 6;
            default: return -1;
        }
    }

    private E binary(int min) {
        int start = p;
        E left = unary();
        while (true) {
            Tok t = peek();
            int pr = prec(t);
            if (pr < min || pr < 0) {
                return left;
            }
            next();
            E right = binary(pr + 1);
            left = fin(new Bin(t.text, left, right), start);
        }
    }

    private E unary() {
        int start = p;
        if (at("!") || at("-") || at("+")) {
            next();
            unary();
            return fin(new Other(), start);
        }
        return postfix();
    }

    private E postfix() {
        int start = p;
        E n = primary();
        while (true) {
            if (at(".")) {
                next();
                if (at("<")) {
                    skipAngles();
                }
                Tok name = next();
                if (name.type != T.ID) {
                    throw new ParseError("unexpected '" + name.text + "' after '.'");
                }
                if (at("(")) {
                    n = fin(new Call(n, name.text, args(), true), start);
                } else {
                    n = fin(new Call(n, name.text, new ArrayList<E>(), false), start);
                }
            } else if (at("::")) {
                next();
                next();
                n = fin(new Other(), start);
            } else if (at("[")) {
                next();
                E idx = expr();
                expect("]");
                List<E> a = new ArrayList<>();
                a.add(idx);
                n = fin(new Call(n, "[]", a, true), start);
            } else {
                return n;
            }
        }
    }

    private void skipAngles() {
        int depth = 0;
        do {
            Tok t = next();
            if (t.type == T.P && t.text.equals("<")) {
                depth++;
            } else if (t.type == T.P && t.text.equals(">")) {
                depth--;
            }
        } while (depth > 0 && peek().type != T.EOF);
    }

    private List<E> args() {
        expect("(");
        List<E> out = new ArrayList<>();
        while (!at(")") && peek().type != T.EOF) {
            out.add(expr());
            if (!at(")")) {
                expect(",");
            }
        }
        expect(")");
        return out;
    }

    private E primary() {
        int start = p;
        Tok t = next();
        switch (t.type) {
            case STR:
                return fin(new Lit(t.text), start);
            case NUM: {
                double v;
                try {
                    v = Double.parseDouble(t.text.replace("_", "").replaceAll("[lLfFdD]$", ""));
                } catch (NumberFormatException e) {
                    v = Double.NaN;
                }
                return fin(new Numb(t.text, v), start);
            }
            case ID:
                break;
            case P:
                return punctuation(t, start);
            default:
                throw new ParseError("unexpected end of input");
        }
        if (t.text.equals("new")) {
            return newExpr(start);
        }
        if (at("->")) {
            p--;
            return lambda(start);
        }
        if (at("(")) {
            return fin(new Call(null, t.text, args(), true), start);
        }
        return fin(new Name(t.text), start);
    }

    private E punctuation(Tok t, int start) {
        if (t.text.equals("(")) {
            int close = matching(p - 1);
            if (close > 0 && toks.get(close + 1).type == T.P && toks.get(close + 1).text.equals("->")) {
                p--;
                return lambda(start);
            }
            // cast: (Type) expr
            if (close > 0 && close - p <= 6 && peek().type == T.ID && toks.get(close + 1).type != T.P) {
                boolean simple = true;
                for (int k = p; k < close; k++) {
                    if (!typeToken(toks.get(k))) {
                        simple = false;
                    }
                }
                if (simple) {
                    p = close + 1;
                    return unary();
                }
            }
            E e = expr();
            expect(")");
            return e;
        }
        if (t.text.equals("{")) {
            Arr a = new Arr();
            while (!at("}") && peek().type != T.EOF) {
                a.items.add(expr());
                if (!at("}")) {
                    expect(",");
                }
            }
            expect("}");
            return fin(a, start);
        }
        throw new ParseError("unexpected '" + t.text + "'");
    }

    private E newExpr(int start) {
        StringBuilder type = new StringBuilder();
        while (peek().type == T.ID) {
            type.append(next().text);
            if (at(".")) {
                next();
                type.append('.');
            } else {
                break;
            }
        }
        if (at("<")) {
            skipAngles();
        }
        if (at("[")) {
            while (at("[")) {
                next();
                if (!at("]")) {
                    expr();
                }
                expect("]");
            }
            if (at("{")) {
                return fin(((Arr) primary()), start);
            }
            return fin(new Other(), start);
        }
        List<E> a = at("(") ? args() : new ArrayList<E>();
        if (at("{")) {
            skipBraces();
            return fin(new Other(), start);
        }
        return fin(new Call(null, type.toString().replaceAll(".*\\.", ""), a, true), start);
    }

    private void skipBraces() {
        int depth = 0;
        do {
            Tok t = next();
            if (t.type == T.P && t.text.equals("{")) {
                depth++;
            } else if (t.type == T.P && t.text.equals("}")) {
                depth--;
            }
        } while (depth > 0 && peek().type != T.EOF);
    }

    private E lambda(int start) {
        Lam l = new Lam();
        if (accept("(")) {
            while (!at(")") && peek().type != T.EOF) {
                Tok last = null;
                while (!at(",") && !at(")") && peek().type != T.EOF) {
                    last = next();
                }
                if (last != null) {
                    l.params.add(last.text);
                }
                accept(",");
            }
            expect(")");
        } else {
            l.params.add(next().text);
        }
        expect("->");
        int bodyStart = p;
        if (at("{")) {
            int from = peek().pos + 1;
            skipBraces();
            int to = toks.get(p - 1).pos;
            l.body = src.substring(Math.min(from, to), to);
        } else {
            l.bodyExpr = expr();
            l.body = l.bodyExpr.text;
        }
        return fin(l, start);
    }

    // ------------------------------------------------------------------ utilities

    /** Calls {@code c} for every expression below {@code e}, including {@code e}. */
    static void visit(E e, Consumer<E> c) {
        if (e == null) {
            return;
        }
        c.accept(e);
        if (e instanceof Call) {
            visit(((Call) e).recv, c);
            for (E a : ((Call) e).args) {
                visit(a, c);
            }
        } else if (e instanceof Bin) {
            visit(((Bin) e).l, c);
            visit(((Bin) e).r, c);
        } else if (e instanceof Lam) {
            visit(((Lam) e).bodyExpr, c);
        } else if (e instanceof Arr) {
            for (E i : ((Arr) e).items) {
                visit(i, c);
            }
        }
    }

    /** Parses a standalone expression (used for lambda bodies written as {@code { return x; }}). */
    static E parseExpression(String text) {
        try {
            DslParser ps = new DslParser(text);
            return ps.expr();
        } catch (ParseError | StackOverflowError e) {
            return null;
        }
    }
}
