package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small, tolerant parser for the C code of LoadRunner / VuGen scripts. It extracts function definitions and, for
 * every function, the calls in execution order (inside if / for / while / switch blocks too). Declarations,
 * assignments and expressions are skipped, except that web_* and lr_* calls inside them are still picked up.
 * Nothing is compiled or executed.
 */
final class CParser {

    /** A function call statement; args are String (literal), Id, Num, Call or Raw. */
    static final class Call {
        String name;
        final List<Object> args = new ArrayList<>();
        int line;
        String text = "";
    }

    static final class Id {
        final String name;
        Id(String name) { this.name = name; }
    }

    static final class Num {
        final String raw;
        Num(String raw) { this.raw = raw; }
    }

    static final class Raw {
        final String text;
        Raw(String text) { this.text = text; }
    }

    /** if / else / for / while / do / switch block. */
    static final class Ctl {
        String kind;
        String cond = "";
        int line;
        final List<Object> body = new ArrayList<>();      // Call or Ctl
    }

    static final class Func {
        String name;
        int line;
        final List<Object> body = new ArrayList<>();
    }

    static final class Program {
        final List<Func> funcs = new ArrayList<>();
        final Map<String, String> defines = new LinkedHashMap<>();
        final List<String> errors = new ArrayList<>();
    }

    // ------------------------------------------------------------------ lexer

    private enum T { ID, STR, NUM, CHAR, P, EOF }

    private static final class Tok {
        final T type;
        final String text;
        final int line;
        final int pos;
        int end;
        Tok(T type, String text, int line, int pos) { this.type = type; this.text = text; this.line = line; this.pos = pos; }
    }

    private static final class ParseError extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ParseError(String m) { super(m, null, false, false); }
    }

    private final String src;
    private final List<Tok> toks = new ArrayList<>();
    private final Program prog = new Program();
    private int p;

    private CParser(String src) {
        this.src = src;
        lex();
    }

    static Program parse(String source) {
        CParser ps = new CParser(source);
        ps.parseTop();
        return ps.prog;
    }

    private void lex() {
        String s = src;
        int i = 0;
        int n = s.length();
        int line = 1;
        boolean lineStart = true;
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\n') {
                line++;
                i++;
                lineStart = true;
                continue;
            }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\f' || c == '\ufeff') {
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
            if (c == '#' && lineStart) {
                int st = i;
                StringBuilder directive = new StringBuilder();
                while (i < n && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\' && i + 1 < n && s.charAt(i + 1) == '\n') {
                        i += 2;
                        line++;
                        continue;
                    }
                    directive.append(s.charAt(i));
                    i++;
                }
                define(directive.toString());
                continue;
            }
            lineStart = false;
            int start = i;
            Tok t;
            if (Character.isLetter(c) || c == '_') {
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) {
                    i++;
                }
                String id = s.substring(start, i);
                if (id.equals("L") && i < n && s.charAt(i) == '"') {
                    continue;                                   // wide string prefix: the string token follows
                }
                t = new Tok(T.ID, id, line, start);
            } else if (Character.isDigit(c)) {
                while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '.')) {
                    i++;
                }
                t = new Tok(T.NUM, s.substring(start, i), line, start);
            } else if (c == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && s.charAt(i) != '"' && s.charAt(i) != '\n') {
                    if (s.charAt(i) == '\\' && i + 1 < n) {
                        i = escape(s, i, sb);
                    } else {
                        sb.append(s.charAt(i++));
                    }
                }
                i = Math.min(n, i + 1);
                t = new Tok(T.STR, sb.toString(), line, start);
            } else if (c == '\'') {
                i++;
                while (i < n && s.charAt(i) != '\'' && s.charAt(i) != '\n') {
                    i += s.charAt(i) == '\\' ? 2 : 1;
                }
                i = Math.min(n, i + 1);
                t = new Tok(T.CHAR, s.substring(start, i), line, start);
            } else {
                String two = i + 1 < n ? s.substring(i, i + 2) : "";
                String op = two.equals("->") || two.equals("==") || two.equals("!=") || two.equals("<=") || two.equals(">=")
                        || two.equals("&&") || two.equals("||") || two.equals("++") || two.equals("--") || two.equals("+=")
                        || two.equals("-=") ? two : String.valueOf(c);
                i += op.length();
                t = new Tok(T.P, op, line, start);
            }
            t.end = i;
            toks.add(t);
        }
        Tok eof = new Tok(T.EOF, "", line, n);
        eof.end = n;
        toks.add(eof);
    }

    private void define(String directive) {
        String d = directive.trim();
        if (!d.startsWith("#")) {
            return;
        }
        d = d.substring(1).trim();
        if (d.startsWith("define")) {
            String rest = d.substring(6).trim();
            int sp = 0;
            while (sp < rest.length() && (Character.isLetterOrDigit(rest.charAt(sp)) || rest.charAt(sp) == '_')) {
                sp++;
            }
            if (sp > 0 && sp < rest.length() && rest.charAt(sp) != '(') {
                String name = rest.substring(0, sp);
                String value = rest.substring(sp).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    StringBuilder sb = new StringBuilder();
                    String inner = value.substring(1, value.length() - 1);
                    for (int k = 0; k < inner.length(); k++) {
                        if (inner.charAt(k) == '\\' && k + 1 < inner.length()) {
                            k = escape(inner, k, sb) - 1;
                        } else {
                            sb.append(inner.charAt(k));
                        }
                    }
                    prog.defines.put(name, sb.toString());
                }
            }
        }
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
            case 'a': sb.append('\u0007'); break;
            case 'v': sb.append('\u000b'); break;
            case '\n': break;
            case 'x': {
                int e = i;
                while (e < s.length() && e < i + 2 && Character.digit(s.charAt(e), 16) >= 0) {
                    e++;
                }
                if (e > i) {
                    sb.append((char) Integer.parseInt(s.substring(i, e), 16));
                    i = e;
                } else {
                    sb.append('x');
                }
                break;
            }
            default:
                if (d >= '0' && d <= '7') {
                    int e = i;
                    while (e < s.length() && e < i + 2 && s.charAt(e) >= '0' && s.charAt(e) <= '7') {
                        e++;
                    }
                    sb.append((char) Integer.parseInt(s.substring(i - 1, e), 8));
                    i = e;
                } else {
                    sb.append(d);
                }
        }
        return i;
    }

    // ------------------------------------------------------------------ parser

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

    private boolean atId(String id) {
        return peek().type == T.ID && peek().text.equals(id);
    }

    private int matching(int open) {
        String o = toks.get(open).text;
        String c = o.equals("(") ? ")" : o.equals("{") ? "}" : "]";
        int depth = 0;
        for (int k = open; k < toks.size(); k++) {
            Tok t = toks.get(k);
            if (t.type == T.P && t.text.equals(o)) {
                depth++;
            } else if (t.type == T.P && t.text.equals(c)) {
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

    private void parseTop() {
        while (peek().type != T.EOF) {
            int start = p;
            try {
                top();
            } catch (ParseError | StackOverflowError e) {
                prog.errors.add("line " + toks.get(Math.min(start, toks.size() - 1)).line + ": "
                        + (e instanceof ParseError ? e.getMessage() : "nesting too deep"));
                p = Math.max(p, start + 1);
            }
        }
    }

    private void top() {
        Tok t = peek();
        if (t.type == T.ID && peek(1).type == T.P && peek(1).text.equals("(") && !isKeyword(t.text)) {
            int close = matching(p + 1);
            if (close > 0 && toks.get(close + 1).type == T.P && toks.get(close + 1).text.equals("{")) {
                Func f = new Func();
                f.name = t.text;
                f.line = t.line;
                p = close + 1;
                block(f.body);
                prog.funcs.add(f);
                return;
            }
            p = close > 0 ? close + 1 : p + 1;
            return;
        }
        if (t.type == T.P && t.text.equals("{")) {
            int close = matching(p);
            p = close > 0 ? close + 1 : p + 1;
            return;
        }
        next();
    }

    private static boolean isKeyword(String s) {
        switch (s) {
            case "if": case "for": case "while": case "switch": case "return": case "sizeof": case "do": case "else":
                return true;
            default:
                return false;
        }
    }

    /** Parses "{ ... }" and appends the calls / control blocks to {@code out}. */
    private void block(List<Object> out) {
        if (!at("{")) {
            throw new ParseError("expected '{'");
        }
        next();
        while (!at("}") && peek().type != T.EOF) {
            int startTok = p;
            try {
                statement(out);
            } catch (ParseError e) {
                int line = toks.get(Math.min(startTok, toks.size() - 1)).line;
                prog.errors.add("line " + line + ": " + e.getMessage());
                p = startTok + 1;
                // resume at the next line that starts a statement or closes the block
                while (peek().type != T.EOF && !(peek().line > line && (peek().type == T.ID || at("}")))) {
                    next();
                }
            }
        }
        if (at("}")) {
            next();
        }
    }

    private void statement(List<Object> out) {
        Tok t = peek();
        if (t.type == T.P && t.text.equals("{")) {
            block(out);
            return;
        }
        if (t.type == T.P && t.text.equals(";")) {
            next();
            return;
        }
        if (t.type == T.ID) {
            switch (t.text) {
                case "if": case "for": case "while": case "switch": {
                    Ctl c = new Ctl();
                    c.kind = t.text;
                    c.line = t.line;
                    next();
                    if (at("(")) {
                        int close = matching(p);
                        c.cond = close > 0 ? src.substring(toks.get(p + 1).pos, Math.max(toks.get(p + 1).pos, toks.get(close).pos)).trim() : "";
                        p = close > 0 ? close + 1 : p + 1;
                    }
                    body(c.body);
                    out.add(c);
                    while (atId("else")) {
                        Ctl e = new Ctl();
                        e.kind = "else";
                        e.line = peek().line;
                        next();
                        if (atId("if")) {
                            List<Object> nested = new ArrayList<>();
                            statement(nested);
                            e.body.addAll(nested);
                        } else {
                            body(e.body);
                        }
                        out.add(e);
                    }
                    return;
                }
                case "do": {
                    Ctl c = new Ctl();
                    c.kind = "do";
                    c.line = t.line;
                    next();
                    body(c.body);
                    out.add(c);
                    if (atId("while")) {
                        next();
                        if (at("(")) {
                            int close = matching(p);
                            p = close > 0 ? close + 1 : p + 1;
                        }
                    }
                    return;
                }
                case "case": case "default": {
                    while (!at(":") && peek().type != T.EOF && !at("{") && !at("}")) {
                        next();
                    }
                    if (at(":")) {
                        next();
                    }
                    return;
                }
                case "return": case "break": case "continue": case "goto": {
                    skipToSemicolon(null);
                    return;
                }
                default:
                    break;
            }
            if (peek(1).type == T.P && peek(1).text.equals("(") && !isKeyword(t.text) && callLooksLikeStatement()) {
                Call c = call();
                out.add(c);
                if (at(";")) {
                    next();
                } else {
                    skipToSemicolon(out);
                }
                return;
            }
        }
        skipToSemicolon(out);
    }

    /** A name( ... ) that is followed by ';' is a call statement; otherwise it is part of an expression. */
    private boolean callLooksLikeStatement() {
        int close = matching(p + 1);
        return close > 0 && toks.get(close + 1).type == T.P && toks.get(close + 1).text.equals(";");
    }

    private void body(List<Object> out) {
        if (at("{")) {
            block(out);
        } else {
            statement(out);
        }
    }

    /** Skips a declaration / assignment / expression; web_* and lr_* calls inside it are still collected. */
    private void skipToSemicolon(List<Object> out) {
        int depth = 0;
        while (peek().type != T.EOF) {
            Tok t = peek();
            if (t.type == T.P) {
                if (t.text.equals(";") && depth == 0) {
                    next();
                    return;
                }
                if (t.text.equals("(") || t.text.equals("[") || t.text.equals("{")) {
                    depth++;
                } else if (t.text.equals(")") || t.text.equals("]")) {
                    depth--;
                } else if (t.text.equals("}")) {
                    if (depth == 0) {
                        return;
                    }
                    depth--;
                }
            }
            if (out != null && t.type == T.ID && (t.text.startsWith("web_") || t.text.startsWith("lr_"))
                    && peek(1).type == T.P && peek(1).text.equals("(")) {
                out.add(call());
                continue;
            }
            next();
        }
    }

    private Call call() {
        Tok nameTok = next();
        Call c = new Call();
        c.name = nameTok.text;
        c.line = nameTok.line;
        int open = p;
        int close = matching(open);
        if (close < 0) {
            throw new ParseError("unbalanced parentheses in " + c.name + "(...)");
        }
        p = open + 1;
        while (p < close) {
            c.args.add(argument(close));
            if (p < close && at(",")) {
                next();
            }
        }
        p = close + 1;
        c.text = src.substring(nameTok.pos, Math.min(src.length(), toks.get(close).end));
        return c;
    }

    private Object argument(int close) {
        int startTok = p;
        int depth = 0;
        int k = p;
        while (k < close) {
            Tok t = toks.get(k);
            if (t.type == T.P) {
                if (t.text.equals("(") || t.text.equals("[") || t.text.equals("{")) {
                    depth++;
                } else if (t.text.equals(")") || t.text.equals("]") || t.text.equals("}")) {
                    depth--;
                } else if (t.text.equals(",") && depth == 0) {
                    break;
                }
            }
            k++;
        }
        int endTok = k;
        if (endTok <= startTok) {
            p = endTok;
            return new Raw("");
        }
        Tok first = toks.get(startTok);
        Object result;
        if (first.type == T.STR) {
            StringBuilder sb = new StringBuilder();
            int q = startTok;
            while (q < endTok && toks.get(q).type == T.STR) {
                sb.append(toks.get(q).text);
                q++;
            }
            result = q == endTok ? sb.toString() : new Raw(textOf(startTok, endTok));
        } else if (first.type == T.ID && endTok - startTok == 1) {
            result = new Id(first.text);
        } else if (first.type == T.NUM && endTok - startTok == 1) {
            result = new Num(first.text);
        } else if (first.type == T.ID && toks.get(startTok + 1).type == T.P && toks.get(startTok + 1).text.equals("(")
                && matching(startTok + 1) == endTok - 1) {
            int save = p;
            p = startTok;
            result = call();
            p = save;
        } else {
            result = new Raw(textOf(startTok, endTok));
        }
        p = endTok;
        return result;
    }

    private String textOf(int fromTok, int toTok) {
        int from = toks.get(fromTok).pos;
        int to = toks.get(Math.max(fromTok, toTok - 1)).end;
        return src.substring(Math.min(from, src.length()), Math.max(Math.min(from, src.length()), Math.min(to, src.length())));
    }
}
