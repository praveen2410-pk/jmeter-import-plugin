package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Statically evaluated value shared by the script converters (nothing here is ever executed). */
final class Val {
    enum K { STR, NUM, BOOL, NULL, UNDEF, OBJ, ARR, FN, RESP, DYN, FILE }

    final K k;
    String s = "";
    double n;
    boolean b;
    Map<String, Val> o;
    List<Val> a;
    JsParser.Fn fn;
    Object ref;            // language specific function / class definition (Python)
    Env closure;
    Req resp;
    String jsonPath;       // set on DYN values derived from resp.json(...) so k6 can emit a JSON Extractor
    boolean quoted;        // DYN that is known to be a string (used when it lands inside JSON)
    boolean autoName;      // DYN named after its source expression, renamed when bound to a variable
    boolean incomplete;    // object built from something that could not be resolved
    String envName;        // DYN that stands for an environment variable
    String origin = "";
    final List<String> notes = new ArrayList<>();

    Val(K k) {
        this.k = k;
    }

    static Val str(String s) {
        Val v = new Val(K.STR);
        v.s = s;
        return v;
    }

    static Val num(String raw, double d) {
        Val v = new Val(K.NUM);
        v.s = raw;
        v.n = d;
        return v;
    }

    static Val num(double d) {
        return num(fmt(d), d);
    }

    static Val bool(boolean b) {
        Val v = new Val(K.BOOL);
        v.b = b;
        return v;
    }

    static Val nul() {
        return new Val(K.NULL);
    }

    static Val undef() {
        return new Val(K.UNDEF);
    }

    static Val obj() {
        Val v = new Val(K.OBJ);
        v.o = new LinkedHashMap<>();
        return v;
    }

    static Val arr() {
        Val v = new Val(K.ARR);
        v.a = new ArrayList<>();
        return v;
    }

    static Val dyn(String expr, boolean quoted) {
        Val v = new Val(K.DYN);
        v.s = expr;
        v.quoted = quoted;
        return v;
    }

    static String fmt(double d) {
        if (d == Math.rint(d) && Math.abs(d) < 1e15) {
            return String.valueOf((long) d);
        }
        return String.valueOf(d);
    }

    boolean isDyn() {
        return k == K.DYN;
    }

    boolean isStr() {
        return k == K.STR;
    }

    /** URL-encodes static text but leaves JMeter ${...} references untouched. */
    static String encodeKeepingVars(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            int v = s.indexOf("${", i);
            if (v < 0) {
                out.append(K6Converter.encodeUriComponent(s.substring(i)));
                break;
            }
            out.append(K6Converter.encodeUriComponent(s.substring(i, v)));
            int depth = 0;
            int j = v + 1;
            for (; j < s.length(); j++) {
                if (s.charAt(j) == '{') {
                    depth++;
                } else if (s.charAt(j) == '}') {
                    depth--;
                    if (depth == 0) {
                        break;
                    }
                }
            }
            out.append(s, v, Math.min(s.length(), j + 1));
            i = j + 1;
        }
        return out.toString();
    }
}
