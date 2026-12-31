package com.localtools.jmeter.importer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts LoadRunner / VuGen Web (HTTP/HTML) scripts into an {@link ImportModel}. Action files (.c) are parsed
 * with {@link CParser}; a project file (.usr) names the action files that belong to it. The C code is never compiled
 * or run. Correlation with known left / right boundaries becomes a Regular Expression Extractor; parameters
 * ({name}) become JMeter variables.
 */
final class LoadRunnerConverter {

    /** Reads a sibling file of a project (action file, ...); returns null when it does not exist. */
    interface Resolver {
        String read(String name);
    }

    private static final Pattern PARAM = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_.\\-]*)\\}");
    private static final Set<String> IGNORED = new HashSet<>(Arrays.asList("lr_output_message", "lr_log_message",
            "lr_error_message", "lr_message", "lr_vuser_status_message", "lr_set_debug_message", "lr_continue_on_error",
            "lr_abort", "lr_exit", "lr_user_data_point", "lr_save_datetime", "lr_param_sprintf", "lr_eval_string",
            "lr_save_int", "lr_end_transaction_instance", "web_set_max_html_param_len", "web_set_sockets_option",
            "web_set_timeout", "web_set_certificate", "web_set_certificate_ex", "web_set_proxy", "web_cleanup_auto_headers",
            "web_save_timestamp_param", "web_cache_cleanup", "web_cleanup_cookies", "web_disable_keep_alive",
            "web_enable_keep_alive", "web_set_connections_limit", "web_set_rts_key", "web_save_header",
            "web_stream_close", "web_stream_wait", "web_url_ex", "lr_rendezvous", "lr_wasted_time", "lr_start_timer",
            "lr_end_timer", "lr_get_attrib_string", "lr_whoami", "lr_get_host_name", "lr_force_think_time"));

    private LoadRunnerConverter() {
    }

    /** A single action file (.c / .h). */
    static ImportModel convert(String source, String fileName) {
        ImportModel m = base(fileName);
        Run run = new Run(m, fileName, null);
        run.addUnit(fileName, source, null);
        run.run();
        return m;
    }

    /** A .usr project file with its action files read through {@code resolver}. */
    static ImportModel convertProject(String usrText, String fileName, Resolver resolver) {
        ImportModel m = base(fileName);
        Run run = new Run(m, fileName, resolver);
        Map<String, Map<String, String>> ini = parseIni(usrText);
        Map<String, String> actions = ini.get("actions");
        List<String[]> files = new ArrayList<>();          // {actionName, file}
        if (actions == null || actions.isEmpty()) {
            m.warn("The .usr file has no [Actions] section; the default files vuser_init.c, Action.c and vuser_end.c were tried.");
            files.add(new String[] {"vuser_init", "vuser_init.c"});
            files.add(new String[] {"Action", "Action.c"});
            files.add(new String[] {"vuser_end", "vuser_end.c"});
        } else {
            String init = null;
            String end = null;
            List<String[]> middle = new ArrayList<>();
            for (Map.Entry<String, String> e : actions.entrySet()) {
                if (e.getKey().equalsIgnoreCase("vuser_init")) {
                    init = e.getValue();
                } else if (e.getKey().equalsIgnoreCase("vuser_end")) {
                    end = e.getValue();
                } else {
                    middle.add(new String[] {e.getKey(), e.getValue()});
                }
            }
            if (init != null) {
                files.add(new String[] {"vuser_init", init});
            }
            files.addAll(middle);
            if (end != null) {
                files.add(new String[] {"vuser_end", end});
            }
        }
        int loaded = 0;
        for (String[] f : files) {
            String text = resolver == null ? null : resolver.read(f[1]);
            if (text == null) {
                m.warn("Action file '" + f[1] + "' listed in the .usr file was not found next to it and was skipped.");
                continue;
            }
            run.addUnit(f[1], text, f[0]);
            loaded++;
        }
        // Load companion .prm parameter file when present
        Map<String, String> general = ini.get("general");
        String prmName = null;
        if (general != null) {
            for (Map.Entry<String, String> e : general.entrySet()) {
                if (e.getKey().equalsIgnoreCase("ParameterFile")) {
                    prmName = unquote(e.getValue());
                    break;
                }
            }
        }
        if (prmName == null || prmName.isEmpty()) {
            prmName = fileName.replaceAll("(?i)\\.usr$", "") + ".prm";
            int slash = Math.max(prmName.lastIndexOf('/'), prmName.lastIndexOf('\\'));
            if (slash >= 0) {
                prmName = prmName.substring(slash + 1);
            }
        }
        String prmText = resolver == null ? null : resolver.read(prmName);
        if (prmText != null) {
            run.loadPrm(prmName, prmText);
        }
        if (loaded == 0) {
            m.warn("None of the action files of this LoadRunner project could be read.");
        }
        run.run();
        return m;
    }

    private static String unquote(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static ImportModel base(String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "LoadRunner Import - " + fileName;
        m.type = Importer.Type.LOADRUNNER;
        return m;
    }

    /** Minimal INI reader: [section] and key=value, section / key names lower-cased for sections only. */
    static Map<String, Map<String, String>> parseIni(String text) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        Map<String, String> cur = null;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("[") && line.endsWith("]")) {
                cur = new LinkedHashMap<>();
                out.put(line.substring(1, line.length() - 1).trim().toLowerCase(Locale.ROOT), cur);
            } else if (cur != null) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    cur.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
                }
            }
        }
        return out;
    }

    // ================================================================================ run

    private static final class Unit {
        String file;
        String action;                          // action name from the .usr file, may be null
        CParser.Program prog;
    }

    private static final class Cookie {
        String name;
        String value;
        String domain;
    }

    private static final class Run {
        final ImportModel model;
        final String file;
        final Resolver resolver;
        final List<Unit> units = new ArrayList<>();
        final Map<String, CParser.Func> funcs = new LinkedHashMap<>();
        final Map<String, String> defines = new HashMap<>();
        final List<ImportModel.Node> stack = new ArrayList<>();
        final List<String> txNames = new ArrayList<>();
        final List<String> contextNotes = new ArrayList<>();
        final Set<String> called = new HashSet<>();
        final Set<String> usedParams = new LinkedHashSet<>();
        final Set<String> definedParams = new HashSet<>();
        final Map<String, String> autoHeaders = new LinkedHashMap<>();
        final List<String[]> oneShotHeaders = new ArrayList<>();
        final List<Cookie> cookies = new ArrayList<>();
        final List<String[]> users = new ArrayList<>();          // {hostport, user, pass}
        final List<String[]> pendingExtractors = new ArrayList<>();
        final List<String[]> pendingJsonExtractors = new ArrayList<>();
        final List<String[]> pendingXpathExtractors = new ArrayList<>();
        final List<String[]> pendingTextAssertions = new ArrayList<>();
        final List<String> pendingWarnings = new ArrayList<>();
        long pendingThink;
        int depth;
        String curFile = "";

        Run(ImportModel model, String file, Resolver resolver) {
            this.model = model;
            this.file = file;
            this.resolver = resolver;
            stack.add(model.root);
        }

        ImportModel.Node cur() {
            return stack.get(stack.size() - 1);
        }

        void loadPrm(String prmName, String prmText) {
            Map<String, Map<String, String>> ini = parseIni(prmText);
            // Group table parameters by file so multiple columns become one CSV Data Set Config
            Map<String, List<String>> tableVars = new LinkedHashMap<>();
            Map<String, String> tableDelim = new HashMap<>();
            Map<String, String> tableDisplayName = new HashMap<>();
            Map<String, Boolean> tableIgnoreHeader = new HashMap<>();
            Map<String, Boolean> tableRecycle = new HashMap<>();
            Map<String, Boolean> tableStop = new HashMap<>();
            for (Map.Entry<String, Map<String, String>> sec : ini.entrySet()) {
                String key = sec.getKey();
                if (!key.startsWith("parameter:")) {
                    continue;
                }
                Map<String, String> props = sec.getValue();
                String paramName = prop(props, "ParamName");
                if (paramName.isEmpty()) {
                    paramName = key.substring("parameter:".length()).trim();
                }
                if (paramName.isEmpty()) {
                    continue;
                }
                String type = prop(props, "Type");
                if (type.isEmpty() || type.equalsIgnoreCase("Table")) {
                    String table = prop(props, "Table").replace('\\', '/');
                    if (table.isEmpty()) {
                        model.warn(prmName + ": parameter ${" + paramName + "} has no Table file; add a CSV Data Set Config.");
                        continue;
                    }
                    String tKey = table.toLowerCase(Locale.ROOT);
                    tableDisplayName.putIfAbsent(tKey, table);
                    tableVars.computeIfAbsent(tKey, k -> new ArrayList<String>()).add(paramName);
                    definedParams.add(paramName);

                    String delimRaw = prop(props, "Delimiter");
                    String delim = ",";
                    if (delimRaw.equalsIgnoreCase("Tab") || delimRaw.equals("\\t")) {
                        delim = "\t";
                    } else if (delimRaw.equalsIgnoreCase("Space")) {
                        delim = " ";
                    } else if (!delimRaw.isEmpty() && !delimRaw.equalsIgnoreCase("Comma")) {
                        delim = delimRaw;
                    }
                    tableDelim.putIfAbsent(tKey, delim);

                    String col = prop(props, "ColumnName");
                    String startRow = prop(props, "StartRow");
                    boolean hasHeader = !col.isEmpty() || startRow.matches("\\d+") && Integer.parseInt(startRow) >= 1;
                    tableIgnoreHeader.putIfAbsent(tKey, hasHeader);

                    String outOfRange = prop(props, "OutOfRangePolicy");
                    boolean recycle = true;
                    boolean stop = false;
                    if (outOfRange.equalsIgnoreCase("AbortVuser")) {
                        recycle = false;
                        stop = true;
                    } else if (outOfRange.equalsIgnoreCase("ContinueWithLast")) {
                        recycle = false;
                    }
                    tableRecycle.putIfAbsent(tKey, recycle);
                    tableStop.putIfAbsent(tKey, stop);

                    String selectNext = prop(props, "SelectNextRow");
                    if (selectNext.equalsIgnoreCase("Random") || selectNext.equalsIgnoreCase("Unique")) {
                        model.warn(prmName + ": parameter ${" + paramName + "} uses SelectNextRow=" + selectNext
                                + "; CSV Data Set Config reads sequentially (adjust sharing mode / randomize as needed).");
                    }
                } else {
                    model.warn(prmName + ": parameter ${" + paramName + "} has type '" + type
                            + "' which is not converted to CSV Data Set Config - configure it manually.");
                }
            }
            for (Map.Entry<String, List<String>> e : tableVars.entrySet()) {
                String tKey = e.getKey();
                model.csvParams.add(new ImportModel.CsvParam(
                        tableDisplayName.get(tKey),
                        String.join(",", e.getValue()),
                        tableDelim.get(tKey),
                        Boolean.TRUE.equals(tableIgnoreHeader.get(tKey)),
                        !Boolean.FALSE.equals(tableRecycle.get(tKey)),
                        Boolean.TRUE.equals(tableStop.get(tKey))));
            }
        }

        private static String prop(Map<String, String> props, String name) {
            for (Map.Entry<String, String> e : props.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return unquote(e.getValue());
                }
            }
            return "";
        }

        void addUnit(String fileName, String text, String action) {
            Unit u = new Unit();
            u.file = fileName;
            u.action = action;
            u.prog = CParser.parse(text);
            for (String e : u.prog.errors) {
                model.warn(fileName + ": part of the file could not be parsed and was skipped (" + e + ").");
            }
            defines.putAll(u.prog.defines);
            for (CParser.Func f : u.prog.funcs) {
                funcs.putIfAbsent(f.name, f);
            }
            units.add(u);
        }

        void run() {
            // which functions are called by other functions
            Set<String> calledByOthers = new HashSet<>();
            for (CParser.Func f : funcs.values()) {
                collectCalled(f.body, calledByOthers);
            }
            List<CParser.Func> entries = new ArrayList<>();
            CParser.Func init = null;
            CParser.Func end = null;
            for (Unit u : units) {
                for (CParser.Func f : u.prog.funcs) {
                    String n = f.name;
                    if (n.equals("vuser_init")) {
                        init = f;
                    } else if (n.equals("vuser_end")) {
                        end = f;
                    } else if (n.equals("Action") || n.matches("Action\\d+") || (u.action != null && n.equalsIgnoreCase(u.action))) {
                        entries.add(f);
                    }
                }
            }
            // functions never called by anyone but containing web calls are entry points as well (custom actions)
            for (CParser.Func f : funcs.values()) {
                if (!entries.contains(f) && f != init && f != end && !calledByOthers.contains(f.name) && hasWeb(f.body, 0)) {
                    entries.add(f);
                }
            }
            if (init != null) {
                runEntry(init);
            }
            for (CParser.Func f : entries) {
                runEntry(f);
            }
            if (end != null) {
                runEntry(end);
            }
            if (pendingThink > 0) {
                model.warn("A trailing lr_think_time at the end of the script was not converted (a JMeter timer only delays the"
                        + " request it belongs to).");
            }
            for (String w : pendingWarnings) {
                model.warn(w);
            }
            finish();
        }

        void collectCalled(List<Object> body, Set<String> out) {
            for (Object o : body) {
                if (o instanceof CParser.Call) {
                    CParser.Call c = (CParser.Call) o;
                    if (funcs.containsKey(c.name)) {
                        out.add(c.name);
                    }
                } else if (o instanceof CParser.Ctl) {
                    collectCalled(((CParser.Ctl) o).body, out);
                }
            }
        }

        boolean hasWeb(List<Object> body, int level) {
            if (level > 8) {
                return false;
            }
            for (Object o : body) {
                if (o instanceof CParser.Call) {
                    CParser.Call c = (CParser.Call) o;
                    if (c.name.startsWith("web_url") || c.name.equals("web_submit_data") || c.name.equals("web_custom_request")
                            || c.name.equals("web_rest")) {
                        return true;
                    }
                    CParser.Func f = funcs.get(c.name);
                    if (f != null && hasWeb(f.body, level + 1)) {
                        return true;
                    }
                } else if (o instanceof CParser.Ctl && hasWeb(((CParser.Ctl) o).body, level)) {
                    return true;
                }
            }
            return false;
        }

        void runEntry(CParser.Func f) {
            called.add(f.name);
            ImportModel.Node folder = ImportModel.Node.folder(f.name);
            stack.add(folder);
            int base = stack.size();
            try {
                exec(f.body);
            } finally {
                while (stack.size() > base) {
                    stack.remove(stack.size() - 1);
                    txNames.remove(txNames.size() - 1);
                }
                stack.remove(stack.size() - 1);
            }
            if (!folder.children.isEmpty()) {
                cur().children.add(folder);
            }
        }

        void exec(List<Object> items) {
            for (Object o : items) {
                if (o instanceof CParser.Ctl) {
                    CParser.Ctl c = (CParser.Ctl) o;
                    String note;
                    switch (c.kind) {
                        case "if": note = "inside `if (" + shorten(c.cond) + ")` (imported as written, the condition is not evaluated)"; break;
                        case "else": note = "inside an `else` branch (imported as written)"; break;
                        case "switch": note = "inside a `switch (" + shorten(c.cond) + ")` (all cases are imported)"; break;
                        default: note = "inside a `" + c.kind + "` loop (the loop body is imported once)";
                    }
                    contextNotes.add(note);
                    try {
                        exec(c.body);
                    } finally {
                        contextNotes.remove(contextNotes.size() - 1);
                    }
                } else if (o instanceof CParser.Call) {
                    call((CParser.Call) o);
                }
            }
        }

        // ---------------------------------------------------------------- helpers

        static String shorten(String s) {
            String t = s.replaceAll("\\s+", " ").trim();
            return t.length() > 70 ? t.substring(0, 67) + "..." : t;
        }

        /** Parameters {name} become JMeter variables ${name}. */
        String params(String s) {
            Matcher m = PARAM.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                usedParams.add(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement("${" + m.group(1) + "}"));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        /** Text of an argument, or null when it cannot be read (a note is added to {@code why}). */
        String text(Object arg, List<String> why) {
            if (arg instanceof String) {
                return params((String) arg);
            }
            if (arg instanceof CParser.Id) {
                String id = ((CParser.Id) arg).name;
                if (defines.containsKey(id)) {
                    return params(defines.get(id));
                }
                why.add("The value of the C variable `" + id + "` is only known at run time - mapped to ${" + id + "}.");
                return "${" + id + "}";
            }
            if (arg instanceof CParser.Num) {
                return ((CParser.Num) arg).raw;
            }
            if (arg instanceof CParser.Call) {
                CParser.Call c = (CParser.Call) arg;
                if (c.name.equals("lr_eval_string") && c.args.size() == 1 && c.args.get(0) instanceof String) {
                    return params((String) c.args.get(0));
                }
                why.add("The value `" + shorten(c.text) + "` is computed by C code and could not be resolved.");
                String n = c.name.replaceAll("[^A-Za-z0-9_]", "_");
                return "${" + n + "}";
            }
            if (arg instanceof CParser.Raw) {
                String raw = ((CParser.Raw) arg).text;
                why.add("The expression `" + shorten(raw) + "` is computed by C code and could not be resolved.");
                return null;
            }
            return null;
        }

        /** Splits "Key=Value" arguments of a web_* call into ordered options (keys lower-cased, flags after '/' kept). */
        List<String[]> options(CParser.Call c, int from, List<String> why) {
            List<String[]> out = new ArrayList<>();
            for (int i = from; i < c.args.size(); i++) {
                Object a = c.args.get(i);
                if (a instanceof CParser.Id) {
                    out.add(new String[] {"#" + ((CParser.Id) a).name, ""});
                    continue;
                }
                String t = a instanceof String ? (String) a : null;
                if (t == null) {
                    String v = text(a, why);
                    if (v != null && v.contains("=")) {
                        t = v;
                    } else {
                        continue;
                    }
                    int eq = t.indexOf('=');
                    out.add(new String[] {t.substring(0, eq).trim().toLowerCase(Locale.ROOT), t.substring(eq + 1)});
                    continue;
                }
                int eq = t.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                out.add(new String[] {t.substring(0, eq).trim().toLowerCase(Locale.ROOT), params(t.substring(eq + 1))});
            }
            return out;
        }

        static String opt(List<String[]> opts, String key) {
            for (String[] o : opts) {
                if (o[0].equals(key)) {
                    return o[1];
                }
            }
            return null;
        }

        // ---------------------------------------------------------------- calls

        void call(CParser.Call c) {
            String n = c.name;
            List<String> why = new ArrayList<>();
            switch (n) {
                case "web_url":
                    webUrl(c);
                    return;
                case "web_submit_data":
                    submitData(c);
                    return;
                case "web_custom_request":
                    customRequest(c);
                    return;
                case "web_rest":
                    rest(c);
                    return;
                case "web_link": case "web_image": case "web_submit_form": case "web_text_link":
                    model.warn(n + "(" + shorten(c.args.isEmpty() || !(c.args.get(0) instanceof String) ? "" : "\"" + c.args.get(0) + "\"")
                            + ") on line " + c.line + " follows a link or form found in the previous response and has no URL - it was not"
                            + " converted. Re-record it as web_url / web_submit_data or add the request manually.");
                    return;
                case "web_add_header": {
                    if (c.args.size() >= 2) {
                        String name = text(c.args.get(0), why);
                        String value = text(c.args.get(1), why);
                        if (name != null && value != null) {
                            oneShotHeaders.add(new String[] {name, value});
                        }
                    }
                    pendingWarnings.addAll(why);
                    return;
                }
                case "web_add_auto_header": {
                    if (c.args.size() >= 2) {
                        String name = text(c.args.get(0), why);
                        String value = text(c.args.get(1), why);
                        if (name != null && value != null) {
                            autoHeaders.put(name, value);
                        }
                    }
                    pendingWarnings.addAll(why);
                    return;
                }
                case "web_revert_auto_header": case "web_remove_auto_header": {
                    if (!c.args.isEmpty()) {
                        String name = text(c.args.get(0), why);
                        autoHeaders.remove(name);
                    }
                    return;
                }
                case "web_add_cookie": {
                    if (!c.args.isEmpty()) {
                        String v = text(c.args.get(0), why);
                        if (v != null) {
                            addCookie(v);
                        }
                    }
                    return;
                }
                case "web_set_user": {
                    if (c.args.size() >= 3) {
                        String u = text(c.args.get(0), why);
                        String p = text(c.args.get(1), why);
                        String h = text(c.args.get(2), why);
                        if (u != null && p != null && h != null) {
                            users.add(new String[] {h.toLowerCase(Locale.ROOT), u, p});
                        }
                    }
                    return;
                }
                case "web_reg_save_param": case "web_reg_save_param_ex": case "web_reg_save_param_regexp":
                case "web_reg_save_param_json": case "web_reg_save_param_xpath":
                    saveParam(c);
                    return;
                case "web_reg_find": {
                    List<String> w = new ArrayList<>();
                    List<String[]> o = options(c, 0, w);
                    String txt = opt(o, "text");
                    if (txt == null) {
                        for (String[] kv : o) {
                            if (kv[0].startsWith("text/")) {
                                txt = kv[1];
                                break;
                            }
                        }
                    }
                    if (txt != null && !txt.isEmpty()) {
                        String fail = opt(o, "fail");
                        String mode = "found".equalsIgnoreCase(fail) ? "not_contains" : "contains";
                        pendingTextAssertions.add(new String[] {txt, mode});
                    } else {
                        pendingWarnings.add("Text check web_reg_find(...) on line " + c.line + " has no Text= and was not converted.");
                    }
                    return;
                }
                case "web_concurrent_start": case "web_concurrent_end": {
                    pendingWarnings.add(n + "() on line " + c.line + ": JMeter executes the enclosed requests sequentially.");
                    return;
                }
                case "lr_think_time": {
                    if (!c.args.isEmpty() && c.args.get(0) instanceof CParser.Num) {
                        try {
                            pendingThink += Math.round(Double.parseDouble(((CParser.Num) c.args.get(0)).raw) * 1000);
                        } catch (NumberFormatException e) {
                            pendingWarnings.add("lr_think_time(" + ((CParser.Num) c.args.get(0)).raw + ") was not converted.");
                        }
                    } else {
                        pendingWarnings.add("lr_think_time(" + shorten(c.args.isEmpty() ? "" : String.valueOf(argText(c.args.get(0))))
                                + ") on line " + c.line + " has a run-time value and was not converted to a timer.");
                    }
                    return;
                }
                case "lr_start_transaction": case "lr_start_sub_transaction": {
                    String name = c.args.isEmpty() ? null : text(c.args.get(0), why);
                    ImportModel.Node t = ImportModel.Node.page(name == null ? "transaction" : name);
                    cur().children.add(t);
                    stack.add(t);
                    txNames.add(name == null ? "" : name);
                    return;
                }
                case "lr_end_transaction": case "lr_end_sub_transaction": {
                    String name = c.args.isEmpty() ? null : text(c.args.get(0), why);
                    for (int i = txNames.size() - 1; i >= 0; i--) {
                        if (txNames.get(i).equals(name)) {
                            while (txNames.size() > i) {
                                ImportModel.Node done = stack.remove(stack.size() - 1);
                                txNames.remove(txNames.size() - 1);
                                if (done.children.isEmpty()) {
                                    cur().children.remove(done);
                                }
                            }
                            break;
                        }
                    }
                    return;
                }
                case "lr_save_string": {
                    if (c.args.size() >= 2 && c.args.get(1) instanceof String) {
                        String param = (String) c.args.get(1);
                        definedParams.add(param);
                        if (c.args.get(0) instanceof String) {
                            model.variables.putIfAbsent(param, (String) c.args.get(0));
                        }
                    }
                    return;
                }
                default:
                    break;
            }
            CParser.Func f = funcs.get(n);
            if (f != null && !IGNORED.contains(n)) {
                if (depth >= 8) {
                    model.warn("Function nesting is too deep to follow (limit 8) at " + n + "().");
                    return;
                }
                depth++;
                called.add(n);
                int base = stack.size();
                try {
                    exec(f.body);
                } finally {
                    depth--;
                    while (stack.size() > base) {
                        stack.remove(stack.size() - 1);
                        txNames.remove(txNames.size() - 1);
                    }
                }
                return;
            }
            if (n.startsWith("web_") && !IGNORED.contains(n)) {
                model.warn("Unsupported LoadRunner function " + n + "(...) on line " + c.line + " was not converted.");
            }
        }

        String argText(Object a) {
            if (a instanceof CParser.Id) {
                return ((CParser.Id) a).name;
            }
            if (a instanceof CParser.Raw) {
                return ((CParser.Raw) a).text;
            }
            if (a instanceof CParser.Call) {
                return ((CParser.Call) a).text;
            }
            return String.valueOf(a);
        }

        void addCookie(String spec) {
            Cookie ck = new Cookie();
            for (String part : spec.split(";")) {
                String p = part.trim();
                int eq = p.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = p.substring(0, eq).trim();
                String v = p.substring(eq + 1).trim();
                if (k.equalsIgnoreCase("DOMAIN")) {
                    ck.domain = v.toLowerCase(Locale.ROOT);
                } else if (k.equalsIgnoreCase("PATH") || k.equalsIgnoreCase("EXPIRES") || k.equalsIgnoreCase("SECURE")
                        || k.equalsIgnoreCase("HTTPONLY")) {
                    // attributes that do not change the Cookie header
                } else if (ck.name == null) {
                    ck.name = k;
                    ck.value = v;
                }
            }
            if (ck.name != null) {
                cookies.add(ck);
            }
        }

        // ---------------------------------------------------------------- correlation

        void saveParam(CParser.Call c) {
            List<String> why = new ArrayList<>();
            String name;
            int from;
            if (c.name.equals("web_reg_save_param") && !c.args.isEmpty() && c.args.get(0) instanceof String
                    && !((String) c.args.get(0)).contains("=")) {
                name = (String) c.args.get(0);
                from = 1;
            } else {
                name = null;
                from = 0;
            }
            List<String[]> o = options(c, from, why);
            if (name == null) {
                name = opt(o, "paramname");
            }
            if (name == null) {
                pendingWarnings.add(c.name + "(...) on line " + c.line + " has no parameter name and was not converted.");
                return;
            }
            definedParams.add(name);
            String ordinal = opt(o, "ordinal") != null ? opt(o, "ordinal") : opt(o, "ord");
            String selectAll = opt(o, "selectall");
            String match = "1";
            if ("yes".equalsIgnoreCase(selectAll) || "true".equalsIgnoreCase(selectAll)) {
                match = "-1";
            } else if (ordinal != null) {
                if (ordinal.matches("\\d+")) {
                    match = ordinal;
                } else if (ordinal.equalsIgnoreCase("all")) {
                    match = "-1";
                }
            }
            if (c.name.equals("web_reg_save_param_json") || c.name.equals("web_reg_save_param_xpath")) {
                String qs = opt(o, "querystring");
                if (qs == null) {
                    qs = opt(o, "query");
                }
                if (qs == null || qs.trim().isEmpty()) {
                    pendingWarnings.add("Correlation " + c.name + " for ${" + name + "} (line " + c.line
                            + ") has no QueryString and was not converted.");
                    return;
                }
                if (c.name.endsWith("json")) {
                    pendingJsonExtractors.add(new String[] {name, qs.trim(), "NOT_FOUND", match});
                } else {
                    pendingXpathExtractors.add(new String[] {name, qs.trim(), "NOT_FOUND", match});
                }
                return;
            }
            String search = opt(o, "search");
            String useField = null;
            if (search != null) {
                String sl = search.toLowerCase(Locale.ROOT);
                if (sl.startsWith("header")) {
                    useField = "headers";
                }
            }
            String regex;
            String re = opt(o, "regexp");
            if (re != null) {
                regex = re.contains("(") ? re : "(" + re + ")";
            } else {
                String lb = null;
                String rb = null;
                boolean ic = false;
                for (String[] kv : o) {
                    if (kv[0].equals("lb") || kv[0].startsWith("lb/")) {
                        lb = kv[1];
                        ic |= kv[0].toLowerCase(Locale.ROOT).contains("/ic");
                    } else if (kv[0].equals("rb") || kv[0].startsWith("rb/")) {
                        rb = kv[1];
                        ic |= kv[0].toLowerCase(Locale.ROOT).contains("/ic");
                    }
                }
                if (lb == null && rb == null) {
                    pendingWarnings.add("Correlation ${" + name + "} (line " + c.line + ") has no boundaries and was not converted.");
                    return;
                }
                if ("headers".equals(useField)) {
                    if (lb != null) {
                        lb = lb.replace("\r\n", "\n");
                    }
                    if (rb != null) {
                        rb = rb.replace("\r\n", "\n");
                    }
                }
                regex = (ic ? "(?i)" : "") + quote(lb == null ? "" : unparam(lb)) + "(.*?)" + quote(rb == null ? "" : unparam(rb));
                if (rb == null) {
                    regex = (ic ? "(?i)" : "") + quote(unparam(lb)) + "(.*)";
                }
            }
            pendingExtractors.add(useField == null
                    ? new String[] {name, regex, "NOT_FOUND", match}
                    : new String[] {name, regex, "NOT_FOUND", match, useField});
        }

        /** Boundaries may contain {param} references: keep them as JMeter variables (they are resolved before the regex runs). */
        String unparam(String s) {
            return s;
        }

        /** Escapes text for a Perl5 regular expression, keeping JMeter ${var} references intact. */
        static String quote(String s) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                if (ch == '$' && i + 1 < s.length() && s.charAt(i + 1) == '{') {
                    int close = s.indexOf('}', i);
                    if (close > 0) {
                        sb.append(s, i, close + 1);
                        i = close;
                        continue;
                    }
                }
                if (ch == '\n') {
                    sb.append("\\n");
                } else if (ch == '\r') {
                    sb.append("\\r");
                } else if (ch == '\t') {
                    sb.append("\\t");
                } else if (Character.isLetterOrDigit(ch) || ch == '_' || ch == ' ' || ch > 127) {
                    sb.append(ch);
                } else {
                    sb.append('\\').append(ch);
                }
            }
            return sb.toString();
        }

        // ---------------------------------------------------------------- requests

        void webUrl(CParser.Call c) {
            List<String> why = new ArrayList<>();
            String step = c.args.isEmpty() ? "web_url" : orDefault(text(c.args.get(0), why), "web_url");
            List<String[]> o = options(c, 1, why);
            String url = opt(o, "url");
            if (url == null) {
                model.warn("web_url(\"" + step + "\") on line " + c.line + " has no URL= and was not converted.");
                return;
            }
            Req r = newRequest(step, "GET", url, c.line, opt(o, "referer"), why);
            finish(r);
            extraResources(c, step, o);
        }

        void extraResources(CParser.Call c, String step, List<String[]> o) {
            boolean in = false;
            int n = 0;
            for (String[] kv : o) {
                if (kv[0].equals("#EXTRARES")) {
                    in = true;
                } else if (kv[0].equals("#LAST")) {
                    in = false;
                } else if (in && kv[0].equals("url")) {
                    n++;
                    Req r = newRequest(step + " [resource " + n + "]", "GET", kv[1], c.line, null, new ArrayList<String>());
                    r.warn("Embedded resource of web_url(\"" + step + "\") (EXTRARES) - the original script fetches these in parallel.");
                    finish(r);
                }
            }
        }

        void customRequest(CParser.Call c) {
            List<String> why = new ArrayList<>();
            String step = c.args.isEmpty() ? "web_custom_request" : orDefault(text(c.args.get(0), why), "web_custom_request");
            List<String[]> o = options(c, 1, why);
            String url = opt(o, "url");
            if (url == null) {
                model.warn("web_custom_request(\"" + step + "\") on line " + c.line + " has no URL= and was not converted.");
                return;
            }
            String method = opt(o, "method");
            String body = opt(o, "body");
            String bodyBinary = opt(o, "bodybinary");
            String bodyFile = opt(o, "bodyfilepath");
            if (method == null || method.isEmpty()) {
                method = body != null || bodyBinary != null || bodyFile != null ? "POST" : "GET";
                if (!method.equals("GET")) {
                    why.add("web_custom_request has a body but no Method=; POST was assumed. Check this request.");
                }
            }
            Req r = newRequest(step, method.toUpperCase(Locale.ROOT), url, c.line, opt(o, "referer"), why);
            if (body != null) {
                r.body = body;
            } else if (bodyBinary != null) {
                r.body = bodyBinary;
                r.warn("BodyBinary= was imported as text; check binary content.");
            } else if (bodyFile != null) {
                r.body = "${__FileToString(" + bodyFile + ",,)}";
                r.warn("Body from file '" + bodyFile + "' is read with __FileToString at run time; make sure the path is valid for JMeter.");
            }
            String enc = opt(o, "enctype");
            if (enc != null && !enc.isEmpty() && !hasHeader(r, "Content-Type")) {
                r.headers.add(new String[] {"Content-Type", enc});
            }
            finish(r);
            extraResources(c, step, o);
        }

        void rest(CParser.Call c) {
            List<String> why = new ArrayList<>();
            String step = c.args.isEmpty() ? "web_rest" : orDefault(text(c.args.get(0), why), "web_rest");
            List<String[]> o = options(c, 1, why);
            String url = opt(o, "url");
            if (url == null) {
                model.warn("web_rest(\"" + step + "\") on line " + c.line + " has no URL= and was not converted.");
                return;
            }
            String method = orDefault(opt(o, "method"), "GET").toUpperCase(Locale.ROOT);
            Req r = newRequest(step, method, url, c.line, opt(o, "referer"), why);
            String body = opt(o, "body");
            if (body != null) {
                r.body = body;
            }
            boolean inHeaders = false;
            String hn = null;
            for (String[] kv : o) {
                if (kv[0].equals("#HEADERS")) {
                    inHeaders = true;
                } else if (kv[0].equals("#ENDHEADER")) {
                    inHeaders = false;
                } else if (inHeaders && kv[0].equals("name")) {
                    hn = kv[1];
                } else if (inHeaders && kv[0].equals("value") && hn != null) {
                    r.headers.add(new String[] {hn, kv[1]});
                    hn = null;
                }
            }
            finish(r);
        }

        void submitData(CParser.Call c) {
            List<String> why = new ArrayList<>();
            String step = c.args.isEmpty() ? "web_submit_data" : orDefault(text(c.args.get(0), why), "web_submit_data");
            List<String[]> o = options(c, 1, why);
            String url = opt(o, "action");
            if (url == null) {
                model.warn("web_submit_data(\"" + step + "\") on line " + c.line + " has no Action= and was not converted.");
                return;
            }
            String method = orDefault(opt(o, "method"), "POST").toUpperCase(Locale.ROOT);
            Req r = newRequest(step, method, url, c.line, opt(o, "referer"), why);
            String enc = opt(o, "enctype");
            if (enc != null && enc.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
                r.multipart = true;
            }
            boolean items = false;
            String name = null;
            String value = null;
            boolean file = false;
            boolean extra = false;
            for (String[] kv : o) {
                switch (kv[0]) {
                    case "#ITEMDATA":
                        items = true;
                        break;
                    case "#EXTRARES":
                        if (items && name != null) {
                            addField(r, name, value == null ? "" : value, file);
                            name = null;
                            value = null;
                            file = false;
                        }
                        items = false;
                        extra = true;
                        break;
                    case "#ENDITEM":
                        if (items && name != null) {
                            addField(r, name, value == null ? "" : value, file);
                        }
                        name = null;
                        value = null;
                        file = false;
                        break;
                    default:
                        if (items && kv[0].equals("name")) {
                            name = kv[1];
                        } else if (items && kv[0].equals("value")) {
                            value = kv[1];
                        } else if (items && kv[0].equals("file") && kv[1].equalsIgnoreCase("yes")) {
                            file = true;
                        } else if (items && kv[0].equals("type") && kv[1].equalsIgnoreCase("file")) {
                            file = true;
                        }
                }
            }
            if (name != null && items) {
                addField(r, name, value == null ? "" : value, file);
            }
            finish(r);
            if (extra) {
                extraResources(c, step, o);
            }
        }

        void addField(Req r, String name, String value, boolean file) {
            if (file) {
                r.multipart = true;
                r.warn("File upload field '" + name + "' (" + value + "): select the file in the sampler's Files Upload tab.");
            }
            if (r.method.equals("GET")) {
                r.query.add(new String[] {Val.encodeKeepingVars(name), Val.encodeKeepingVars(value)});
            } else {
                r.form.add(new String[] {name, value});
            }
        }

        static String orDefault(String s, String d) {
            return s == null || s.isEmpty() ? d : s;
        }

        boolean hasHeader(Req r, String name) {
            for (String[] h : r.headers) {
                if (h[0].equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }

        /** Builds the request shell: URL split, headers, cookies, auth. Context (timers, notes) is added by finish(). */
        Req newRequest(String step, String method, String url, int line, String referer, List<String> why) {
            Req r = new Req();
            r.name = step;
            r.method = method;
            r.sourceLine = line;
            String u = url;
            int hash = u.indexOf('#');
            if (hash >= 0) {
                u = u.substring(0, hash);
            }
            int q = u.indexOf('?');
            if (q >= 0) {
                r.query.addAll(Req.parseQuery(u.substring(q + 1)));
                u = u.substring(0, q);
            }
            r.url = u;
            if (!u.matches("(?i)^[a-z][a-z0-9+.-]*://.*") && !u.startsWith("${")) {
                r.warn("The URL `" + u + "` is relative and no host is known; set the server in the sampler or HTTP Request Defaults.");
            }
            Map<String, String> headers = new LinkedHashMap<>(autoHeaders);
            for (String[] h : oneShotHeaders) {
                removeHeader(headers, h[0]);
                headers.put(h[0], h[1]);
            }
            oneShotHeaders.clear();
            if (referer != null && !referer.isEmpty() && !has(headers, "Referer")) {
                headers.put("Referer", referer);
            }
            String host = r.parts()[1].toLowerCase(Locale.ROOT);
            String hostPort = host + (r.parts()[2].isEmpty() ? "" : ":" + r.parts()[2]);
            StringBuilder ck = new StringBuilder();
            for (Cookie k : cookies) {
                if (k.domain == null || host.equals(stripDot(k.domain)) || host.endsWith("." + stripDot(k.domain))) {
                    ck.append(ck.length() > 0 ? "; " : "").append(k.name).append('=').append(k.value);
                }
            }
            if (ck.length() > 0 && !has(headers, "Cookie")) {
                headers.put("Cookie", ck.toString());
            }
            for (String[] user : users) {
                if ((user[0].equals(hostPort) || user[0].equals(host) || user[0].startsWith(host + ":")) && !has(headers, "Authorization")) {
                    if (user[1].contains("${") || user[2].contains("${")) {
                        r.warn("web_set_user credentials are parameters; no Authorization header was created - add an Authorization Manager.");
                    } else {
                        headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                                (user[1] + ":" + user[2]).getBytes(StandardCharsets.UTF_8)));
                    }
                }
            }
            for (Map.Entry<String, String> e : headers.entrySet()) {
                r.headers.add(new String[] {e.getKey(), e.getValue()});
            }
            for (String w : why) {
                r.warn(w);
            }
            return r;
        }

        String stripDot(String d) {
            return d.startsWith(".") ? d.substring(1) : d;
        }

        boolean has(Map<String, String> h, String name) {
            for (String k : h.keySet()) {
                if (k.equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }

        static void removeHeader(Map<String, String> map, String name) {
            for (String k : new ArrayList<>(map.keySet())) {
                if (k.equalsIgnoreCase(name)) {
                    map.remove(k);
                }
            }
        }

        void finish(Req r) {
            if (pendingThink > 0) {
                r.thinkTimeMs = pendingThink;
                pendingThink = 0;
            }
            for (String w : pendingWarnings) {
                r.warn(w);
            }
            pendingWarnings.clear();
            for (String[] x : pendingExtractors) {
                r.regexExtractors.add(x);
            }
            pendingExtractors.clear();
            for (String[] x : pendingJsonExtractors) {
                r.jsonExtractors.add(x);
            }
            pendingJsonExtractors.clear();
            for (String[] x : pendingXpathExtractors) {
                r.xpathExtractors.add(x);
            }
            pendingXpathExtractors.clear();
            for (String[] ta : pendingTextAssertions) {
                r.textAssertions.add(ta);
            }
            pendingTextAssertions.clear();
            for (String cn : contextNotes) {
                r.warn("Request is " + cn + ".");
            }
            GraphQl.detect(r);
            GraphQl.label(r);
            cur().children.add(ImportModel.Node.request(r));
        }

        // ---------------------------------------------------------------- finishing

        void finish() {
            for (ImportModel.Node n : model.requests()) {
                Req r = n.req;
                StringBuilder sb = new StringBuilder("Imported from LoadRunner script ").append(file);
                if (r.sourceLine > 0) {
                    sb.append(", line ").append(r.sourceLine);
                }
                if (!r.regexExtractors.isEmpty()) {
                    sb.append("\nCorrelation converted to Regular Expression Extractor(s):");
                    for (String[] x : r.regexExtractors) {
                        sb.append(" ${").append(x[0]).append('}');
                    }
                }
                if (!r.jsonExtractors.isEmpty()) {
                    sb.append("\nCorrelation converted to JSON Extractor(s):");
                    for (String[] x : r.jsonExtractors) {
                        sb.append(" ${").append(x[0]).append('}');
                    }
                }
                if (!r.xpathExtractors.isEmpty()) {
                    sb.append("\nCorrelation converted to XPath2 Extractor(s):");
                    for (String[] x : r.xpathExtractors) {
                        sb.append(" ${").append(x[0]).append('}');
                    }
                }
                if (!r.warnings.isEmpty()) {
                    sb.append("\nWARNINGS:");
                    for (String w : r.warnings) {
                        sb.append("\n- ").append(w);
                    }
                }
                r.comment = sb.toString();
            }
            Set<String> missing = new LinkedHashSet<>(usedParams);
            missing.removeAll(definedParams);
            missing.removeAll(model.variables.keySet());
            if (!missing.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String m : missing) {
                    sb.append(sb.length() > 0 ? ", " : "").append("${").append(m).append('}');
                }
                model.warn("Parameters used in the script but not defined in it: " + sb + ". They come from the LoadRunner parameter list"
                        + " (.prm) or from correlation - define them with a CSV Data Set Config or User Defined Variables.");
            }
            if (model.requests().isEmpty()) {
                model.warn("No HTTP requests were found (looked for web_url, web_submit_data, web_custom_request and web_rest).");
            }
        }
    }
}
