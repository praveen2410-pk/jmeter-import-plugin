package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Summary of what an import found and how well it could be converted: detected tools, request counts, hosts,
 * methods, endpoints, headers, payload previews, and every warning grouped by kind (dynamic values, unsupported
 * custom code, correlation, authentication, missing bodies, unrecognised resources). Nothing in it is invented:
 * it is derived from the converted model, so it always matches what the preview table shows.
 */
final class ConversionReport {

    enum Category {
        DYNAMIC("Dynamic URLs and run-time values"),
        CORRELATION("Correlation / values that need an extractor"),
        CUSTOM_CODE("Unsupported custom code and operations"),
        AUTH("Authentication"),
        MISSING_BODY("Missing request body"),
        UNRECOGNISED("Unrecognised or skipped resources"),
        OTHER("Other notes");

        final String title;

        Category(String title) {
            this.title = title;
        }
    }

    static final class Entry {
        final String where;
        final String message;

        Entry(String where, String message) {
            this.where = where;
            this.message = message;
        }
    }

    static final class FileLine {
        String file;
        String tool;
        int found;
        int selected;
        int withWarnings;
    }

    final List<FileLine> files = new ArrayList<>();
    final Set<String> tools = new LinkedHashSet<>();
    final Set<String> hosts = new LinkedHashSet<>();
    final Map<String, Integer> methods = new LinkedHashMap<>();
    final Map<Category, List<Entry>> warnings = new EnumMap<>(Category.class);
    final List<String[]> endpoints = new ArrayList<>();        // {method, url, headers, body preview, warnings}
    int found;
    int selected;
    int clean;
    int withWarnings;
    int unsupportedOperations;
    int importNotes;

    private static final int MAX_ENDPOINTS = 300;
    private static final int PREVIEW = 100;

    /** @param models the loaded files in the order they were added; selection is read from each request's flag */
    static ConversionReport build(List<ImportModel> models) {
        ConversionReport r = new ConversionReport();
        for (Category c : Category.values()) {
            r.warnings.put(c, new ArrayList<Entry>());
        }
        for (ImportModel m : models) {
            if (m == null) {
                continue;
            }
            FileLine fl = new FileLine();
            fl.file = m.source == null ? "(unnamed)" : m.source;
            for (Importer.Type t : m.types()) {
                r.tools.add(t.shortName());
            }
            StringBuilder tool = new StringBuilder();
            for (Importer.Type t : m.types()) {
                tool.append(tool.length() > 0 ? ", " : "").append(t.shortName());
            }
            fl.tool = tool.toString();
            for (ImportModel.Node n : m.requests()) {
                Req q = n.req;
                fl.found++;
                r.found++;
                if (n.selected) {
                    fl.selected++;
                    r.selected++;
                }
                if (q.warnings.isEmpty()) {
                    r.clean++;
                } else {
                    r.withWarnings++;
                    fl.withWarnings++;
                }
                if (!q.host().isEmpty()) {
                    r.hosts.add(q.host());
                }
                r.methods.merge(q.method == null ? "?" : q.method.toUpperCase(Locale.ROOT), 1, Integer::sum);
                String where = q.name == null || q.name.isEmpty() ? q.method + " " + q.url : q.name;
                for (String w : q.warnings) {
                    r.warnings.get(categorize(w)).add(new Entry(where, w));
                }
                if (isBodyMethod(q.method) && (q.body == null || q.body.isEmpty()) && q.form.isEmpty()
                        && !hasBodyWarning(q)) {
                    r.warnings.get(Category.MISSING_BODY).add(new Entry(where, q.method + " request without a body or parameters."));
                }
                if (r.endpoints.size() < MAX_ENDPOINTS) {
                    r.endpoints.add(new String[] {q.method == null ? "?" : q.method, q.url + (q.query.isEmpty() ? "" : "?" + queryText(q)),
                            headerNames(q), preview(q), String.valueOf(q.warnings.size()), n.selected ? "" : "excluded"});
                }
            }
            for (String w : m.warnings) {
                Category c = categorize(w);
                r.warnings.get(c).add(new Entry(fl.file, w));
                r.importNotes++;
                if (c == Category.CUSTOM_CODE || c == Category.UNRECOGNISED || c == Category.CORRELATION || c == Category.AUTH) {
                    r.unsupportedOperations++;
                }
            }
            r.files.add(fl);
        }
        return r;
    }

    private static boolean isBodyMethod(String m) {
        return "POST".equalsIgnoreCase(m) || "PUT".equalsIgnoreCase(m) || "PATCH".equalsIgnoreCase(m);
    }

    private static boolean hasBodyWarning(Req q) {
        for (String w : q.warnings) {
            String l = w.toLowerCase(Locale.ROOT);
            if (l.contains("without a body") || l.contains("body") && (l.contains("not converted") || l.contains("could not be resolved"))) {
                return true;
            }
        }
        return false;
    }

    private static String queryText(Req q) {
        StringBuilder sb = new StringBuilder();
        for (String[] kv : q.query) {
            sb.append(sb.length() > 0 ? "&" : "").append(kv[0]).append('=').append(kv[1]);
        }
        return sb.toString();
    }

    private static String headerNames(Req q) {
        StringBuilder sb = new StringBuilder();
        for (String[] h : q.headers) {
            sb.append(sb.length() > 0 ? ", " : "").append(h[0]);
        }
        return sb.toString();
    }

    private static String preview(Req q) {
        String b = q.body;
        if (b == null || b.isEmpty()) {
            if (q.form.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (String[] kv : q.form) {
                sb.append(sb.length() > 0 ? "&" : "").append(kv[0]).append('=').append(kv[1]);
            }
            b = sb.toString();
        }
        String one = b.replaceAll("\\s+", " ").trim();
        return one.length() > PREVIEW ? one.substring(0, PREVIEW - 3) + "..." : one;
    }

    /** Groups a warning by what it is about. The rules are keyword based and documented here on purpose. */
    static Category categorize(String warning) {
        String w = warning.toLowerCase(Locale.ROOT);
        if (w.contains("correlation") || w.contains("extractor") || w.contains("saveas") || w.contains("web_reg_")) {
            return Category.CORRELATION;
        }
        if (w.contains("authent") || w.contains("authorization manager") || w.contains("credentials") || w.contains("digest")
                || w.contains("ntlm")) {
            return Category.AUTH;
        }
        if (w.contains("without a body") || w.contains("no body")) {
            return Category.MISSING_BODY;
        }
        if (w.contains("run time") || w.contains("run-time") || w.contains("computed") || w.contains("cannot be resolved")
                || w.contains("could not be resolved") || w.contains("not known statically") || w.contains("mapped to ${")
                || w.contains("is relative") || w.contains("no host") || w.contains("no baseurl") || w.contains("has no `host`")) {
            return Category.DYNAMIC;
        }
        if (w.contains("not recognised") || w.contains("unrecognised") || w.contains("could not be parsed")
                || w.contains("skipped") || w.contains("ignored") || w.contains("no http requests") || w.contains("was not found")) {
            return Category.UNRECOGNISED;
        }
        if (w.contains("custom code") || w.contains("unsupported") || w.contains("not supported") || w.contains("not converted")
                || w.contains("session logic") || w.contains("feeder") || w.contains("load profile") || w.contains("custom validation")) {
            return Category.CUSTOM_CODE;
        }
        return Category.OTHER;
    }

    // ================================================================================ text

    /** Plain-text report for the dialog, the clipboard, a file or the console. */
    String toText() {
        StringBuilder sb = new StringBuilder();
        sb.append("CONVERSION REPORT\n=================\n\n");
        sb.append("Detected source tool(s): ").append(tools.isEmpty() ? "none" : String.join(", ", tools)).append('\n');
        sb.append("Source files:            ").append(files.size()).append('\n');
        for (FileLine f : files) {
            sb.append("  - ").append(f.file).append(" [").append(f.tool).append("]: ").append(f.found).append(" request(s)");
            if (f.withWarnings > 0) {
                sb.append(", ").append(f.withWarnings).append(" with warnings");
            }
            sb.append('\n');
        }
        sb.append('\n');
        sb.append("Total HTTP requests found:        ").append(found).append('\n');
        sb.append("Selected for import:              ").append(selected).append('\n');
        sb.append("Extracted without warnings:       ").append(clean).append('\n');
        sb.append("Converted with warnings:          ").append(withWarnings).append('\n');
        sb.append("Unsupported / unconverted items:  ").append(unsupportedOperations).append("  (import-level)\n");
        sb.append("Other import-level notes:         ").append(importNotes - unsupportedOperations).append("\n\n");

        sb.append("Hosts (").append(hosts.size()).append(")\n");
        if (hosts.isEmpty()) {
            sb.append("  (none)\n");
        }
        for (String h : hosts) {
            sb.append("  ").append(h).append('\n');
        }
        sb.append("\nHTTP methods\n");
        for (Map.Entry<String, Integer> e : methods.entrySet()) {
            sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }

        sb.append("\nWarnings by kind\n");
        boolean any = false;
        for (Category c : Category.values()) {
            List<Entry> list = warnings.get(c);
            if (list.isEmpty()) {
                continue;
            }
            any = true;
            sb.append("  ").append(c.title).append(" (").append(list.size()).append(")\n");
            int shown = 0;
            for (Entry e : list) {
                if (shown++ >= 40) {
                    sb.append("      ... and ").append(list.size() - 40).append(" more\n");
                    break;
                }
                sb.append("    - [").append(e.where).append("] ").append(e.message).append('\n');
            }
        }
        if (!any) {
            sb.append("  none - every request was converted without warnings\n");
        }

        sb.append("\nEndpoints");
        if (found > endpoints.size()) {
            sb.append(" (first ").append(endpoints.size()).append(" of ").append(found).append(')');
        }
        sb.append('\n');
        for (String[] e : endpoints) {
            sb.append("  ").append(e[0]).append(' ').append(e[1]);
            if (!"0".equals(e[4])) {
                sb.append("   [").append(e[4]).append(" warning(s)]");
            }
            if (!e[5].isEmpty()) {
                sb.append("   [excluded]");
            }
            sb.append('\n');
            if (!e[2].isEmpty()) {
                sb.append("      headers: ").append(e[2]).append('\n');
            }
            if (!e[3].isEmpty()) {
                sb.append("      payload: ").append(e[3]).append('\n');
            }
        }
        return sb.toString();
    }

    /** One line for status bars and the command line. */
    String oneLine() {
        return found + " request(s) found, " + clean + " without warnings, " + withWarnings + " with warnings"
                + (unsupportedOperations > 0 ? ", " + unsupportedOperations + " unsupported item(s)" : "");
    }
}
