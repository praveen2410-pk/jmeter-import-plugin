package com.localtools.jmeter.importer;

import java.util.List;
import java.util.Map;

/**
 * JSON.stringify / json.dumps style serialisation of {@link Val} trees. Dynamic parts stay JMeter variables
 * ({@code ${name}}), so the JSON text is exactly what the original script would have sent once the variables
 * are filled in.
 */
final class JsonOut {

    private JsonOut() {
    }

    /** JavaScript JSON.stringify style: compact output has no spaces. */
    static String toJson(Val v, int indent, int level, List<String> notes, boolean[] dynamic) {
        return toJson(v, indent, level, notes, dynamic, false);
    }

    /**
     * @param python true for Python json.dumps formatting: ", " and ": " separators and \\uXXXX escapes for
     *               non-ASCII characters
     */
    static String toJson(Val v, int indent, int level, List<String> notes, boolean[] dynamic, boolean python) {
        switch (v.k) {
            case STR:
                return quote(v.s, false, python);
            case NUM:
                return v.s.equals("NaN") || v.s.equals("Infinity") ? "null" : v.s;
            case BOOL:
                return String.valueOf(v.b);
            case NULL:
                return "null";
            case DYN:
                dynamic[0] = true;
                addAll(notes, v.notes);
                return v.quoted ? quote(v.s, true, python) : v.s;
            case ARR: {
                if (v.a.isEmpty()) {
                    return "[]";
                }
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < v.a.size(); i++) {
                    if (i > 0) {
                        sb.append(python && indent == 0 ? ", " : ",");
                    }
                    newline(sb, indent, level + 1);
                    String j = toJson(v.a.get(i), indent, level + 1, notes, dynamic, python);
                    sb.append(j == null ? "null" : j);
                }
                newline(sb, indent, level);
                return sb.append(']').toString();
            }
            case OBJ: {
                addAll(notes, v.notes);
                if (v.incomplete) {
                    String w = "Some properties of an object in the JSON body could not be resolved and are missing.";
                    if (!notes.contains(w)) {
                        notes.add(w);
                    }
                }
                StringBuilder sb = new StringBuilder("{");
                boolean first = true;
                for (Map.Entry<String, Val> e : v.o.entrySet()) {
                    String j = toJson(e.getValue(), indent, level + 1, notes, dynamic, python);
                    if (j == null) {
                        continue;
                    }
                    if (!first) {
                        sb.append(python && indent == 0 ? ", " : ",");
                    }
                    first = false;
                    newline(sb, indent, level + 1);
                    sb.append(quote(e.getKey(), false, python)).append(indent > 0 || python ? ": " : ":").append(j);
                }
                if (first) {
                    return "{}";
                }
                newline(sb, indent, level);
                return sb.append('}').toString();
            }
            default:
                return null;
        }
    }

    private static void addAll(List<String> notes, List<String> more) {
        for (String n : more) {
            if (!notes.contains(n)) {
                notes.add(n);
            }
        }
    }

    static void newline(StringBuilder sb, int indent, int level) {
        if (indent > 0) {
            sb.append('\n');
            for (int i = 0; i < indent * level; i++) {
                sb.append(' ');
            }
        }
    }

    static String quote(String s, boolean keepVars) {
        return quote(s, keepVars, false);
    }

    /** JSON string literal; when {@code keepVars} the JMeter ${...} references inside stay untouched. */
    static String quote(String s, boolean keepVars, boolean asciiOnly) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (keepVars && ch == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                int depth = 0;
                int j = i + 1;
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
                sb.append(s, i, Math.min(s.length(), j + 1));
                i = j;
                continue;
            }
            switch (ch) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (ch < 0x20 || (asciiOnly && ch > 0x7f)) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
            }
        }
        return sb.append('"').toString();
    }
}
