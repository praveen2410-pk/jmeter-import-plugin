package com.localtools.jmeter.importer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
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
 * Converts a Gatling simulation written with the Java DSL into an {@link ImportModel}. The file is parsed (never
 * compiled or run) and the protocol, scenarios, chains and requests are read from the DSL call chains. Session
 * values such as {@code #{id}} or {@code session.getString("id")} become JMeter variables.
 */
final class GatlingConverter {

    private static final int MAX_UNROLL = 20;
    private static final int MAX_DEPTH = 12;
    private static final Set<String> METHODS = new HashSet<>(Arrays.asList("get", "post", "put", "patch", "delete", "head",
            "options"));
    private static final Set<String> HEADS = new HashSet<>(Arrays.asList("group", "repeat", "during", "forever", "foreach",
            "asLongAs", "doWhile", "doIf", "doIfEquals", "doIfOrElse", "doIfEqualsOrElse", "doSwitch", "doSwitchOrElse",
            "randomSwitch", "randomSwitchOrElse", "uniformRandomSwitch", "roundRobinSwitch", "tryMax", "exitBlockOnFail",
            "repeatWithIndex", "stopLoadGenerator"));
    private static final Set<String> BODIES = new HashSet<>(Arrays.asList("on", "then", "orElse", "elseDo"));
    private static final Set<String> CHAIN_ROOTS = new HashSet<>(Arrays.asList("exec", "pause", "feed", "group", "repeat",
            "during", "forever", "foreach", "asLongAs", "doWhile", "doIf", "doIfEquals", "doIfOrElse", "randomSwitch",
            "uniformRandomSwitch", "roundRobinSwitch", "tryMax", "exitBlockOnFail", "exitHereIfFailed", "pace",
            "doSwitch", "repeatWithIndex"));
    private static final Set<String> IGNORED = new HashSet<>(Arrays.asList("exitHereIfFailed", "exitHere", "flushCookieJar",
            "flushSessionCookies", "flushHttpCache", "exitHereIfFailed", "stopInjector"));
    private static final Map<String, String> PROTOCOL_HEADERS = new LinkedHashMap<>();

    static {
        PROTOCOL_HEADERS.put("acceptHeader", "Accept");
        PROTOCOL_HEADERS.put("acceptCharsetHeader", "Accept-Charset");
        PROTOCOL_HEADERS.put("acceptEncodingHeader", "Accept-Encoding");
        PROTOCOL_HEADERS.put("acceptLanguageHeader", "Accept-Language");
        PROTOCOL_HEADERS.put("authorizationHeader", "Authorization");
        PROTOCOL_HEADERS.put("connectionHeader", "Connection");
        PROTOCOL_HEADERS.put("contentTypeHeader", "Content-Type");
        PROTOCOL_HEADERS.put("doNotTrackHeader", "DNT");
        PROTOCOL_HEADERS.put("userAgentHeader", "User-Agent");
        PROTOCOL_HEADERS.put("upgradeInsecureRequestsHeader", "Upgrade-Insecure-Requests");
    }

    private GatlingConverter() {
    }

    static ImportModel convert(String source, String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "Gatling Import - " + fileName;
        m.type = Importer.Type.GATLING;
        String lower = fileName.toLowerCase(Locale.ROOT);
        DslParser.Lang lang = lower.endsWith(".scala") ? DslParser.Lang.SCALA
                : lower.endsWith(".kt") || lower.endsWith(".kts") ? DslParser.Lang.KOTLIN : DslParser.Lang.JAVA;
        DslParser.Program prog = DslParser.parse(source, lang);
        for (String err : prog.errors) {
            m.warn("Part of the simulation could not be parsed and was skipped (" + err + ").");
        }
        new Run(m, fileName, prog, lang).run();
        return m;
    }

    private static final class Proto {
        String baseUrl;
        final Map<String, String> headers = new LinkedHashMap<>();
        final List<String> notes = new ArrayList<>();
    }

    private static final class Run {
        final ImportModel model;
        final String file;
        final DslParser.Program prog;
        final DslParser.Lang lang;
        final Map<String, DslParser.Decl> decls = new LinkedHashMap<>();
        final Map<String, Proto> protocols = new LinkedHashMap<>();
        final Map<String, String> scenarioProtocol = new LinkedHashMap<>();
        final Set<String> used = new HashSet<>();
        final List<ImportModel.Node> stack = new ArrayList<>();
        final List<String> contextNotes = new ArrayList<>();
        final Set<String> visiting = new HashSet<>();
        Proto defaultProto;
        long pendingThink;
        final List<String> pendingNotes = new ArrayList<>();
        List<String> curNotes = new ArrayList<>();
        int depth;
        boolean baseWarned;

        Run(ImportModel model, String file, DslParser.Program prog, DslParser.Lang lang) {
            this.model = model;
            this.file = file;
            this.prog = prog;
            this.lang = lang;
            stack.add(model.root);
        }

        ImportModel.Node cur() {
            return stack.get(stack.size() - 1);
        }

        // ------------------------------------------------------------ top level

        void run() {
            for (DslParser.Decl d : prog.decls) {
                decls.putIfAbsent(d.name, d);
            }
            // protocols: any chain that starts with the "http" object (http.baseUrl(...))
            List<DslParser.E> all = new ArrayList<>();
            for (DslParser.Decl d : prog.decls) {
                all.add(d.init);
            }
            all.addAll(prog.exprs);
            for (DslParser.Decl d : prog.decls) {
                if (isProtocolChain(d.init)) {
                    protocols.putIfAbsent(d.name, protocol(d.init));
                }
            }
            for (DslParser.E e : all) {
                DslParser.visit(e, n -> {
                    if (n instanceof DslParser.Call && ((DslParser.Call) n).name.equals("protocols")) {
                        for (DslParser.E a : ((DslParser.Call) n).args) {
                            if (isProtocolChain(a)) {
                                protocols.putIfAbsent("inline#" + protocols.size(), protocol(a));
                            }
                        }
                    }
                });
            }
            if (!protocols.isEmpty()) {
                defaultProto = protocols.values().iterator().next();
                if (protocols.size() > 1) {
                    model.warn("The simulation defines " + protocols.size() + " protocol configurations; each scenario uses the"
                            + " one passed to setUp(...).protocols(...), otherwise the first one.");
                }
            } else {
                defaultProto = new Proto();
            }
            mapScenarioProtocols();

            // scenarios declared as variables
            List<Object[]> scenarios = new ArrayList<>();               // {key, expression}
            for (DslParser.Decl d : prog.decls) {
                if (rootCallName(d.init, "scenario")) {
                    scenarios.add(new Object[] {d.name, d.init});
                }
            }
            // scenarios written inline in setUp(...)
            for (DslParser.E e : prog.exprs) {
                DslParser.visit(e, n -> {
                    if (n instanceof DslParser.Call && ((DslParser.Call) n).name.equals("setUp")) {
                        for (DslParser.E a : ((DslParser.Call) n).args) {
                            DslParser.E root = chainRoot(a);
                            if (root instanceof DslParser.Call && ((DslParser.Call) root).name.equals("scenario")) {
                                scenarios.add(new Object[] {null, a});
                            }
                        }
                    }
                });
            }
            for (Object[] s : scenarios) {
                runScenario((String) s[0], (DslParser.E) s[1]);
            }
            // chains that no scenario uses
            for (DslParser.Decl d : prog.decls) {
                if (!used.contains(d.name) && (isChain(d.init) || isRequest(d.init))) {
                    model.warn("'" + d.name + "' is not used by any scenario; its requests are imported in the folder '" + d.name
                            + " (not used)'.");
                    ImportModel.Node f = ImportModel.Node.folder(d.name + " (not used)");
                    cur().children.add(f);
                    stack.add(f);
                    try {
                        walkChain(d.init, defaultProto, 0);
                    } finally {
                        stack.remove(stack.size() - 1);
                    }
                    if (f.children.isEmpty()) {
                        cur().children.remove(f);
                    }
                }
            }
            if (pendingThink > 0) {
                model.warn("A trailing pause at the end of a scenario was not converted (a JMeter timer only delays the request"
                        + " it belongs to).");
            }
            finish();
        }

        void mapScenarioProtocols() {
            for (DslParser.E e : prog.exprs) {
                DslParser.visit(e, n -> {
                    if (n instanceof DslParser.Call && ((DslParser.Call) n).name.equals("protocols")
                            && rootCallName(n, "setUp") && !((DslParser.Call) n).args.isEmpty()
                            && ((DslParser.Call) n).args.get(0) instanceof DslParser.Name) {
                        String id = ((DslParser.Name) ((DslParser.Call) n).args.get(0)).id;
                        if (protocols.containsKey(id)) {
                            defaultProto = protocols.get(id);
                        }
                    }
                });
            }
            for (DslParser.E e : prog.exprs) {
                DslParser.visit(e, n -> {
                    if (n instanceof DslParser.Call && ((DslParser.Call) n).name.equals("setUp")) {
                        for (DslParser.E a : ((DslParser.Call) n).args) {
                            DslParser.E root = chainRoot(a);
                            String key = root instanceof DslParser.Name ? ((DslParser.Name) root).id
                                    : root instanceof DslParser.Call && ((DslParser.Call) root).name.equals("scenario")
                                    ? "scenario:" + literal(((DslParser.Call) root).args.isEmpty() ? null : ((DslParser.Call) root).args.get(0)) : null;
                            for (DslParser.E el : flatten(a)) {
                                if (el instanceof DslParser.Call && ((DslParser.Call) el).name.equals("protocols")
                                        && !((DslParser.Call) el).args.isEmpty() && key != null) {
                                    DslParser.E arg = ((DslParser.Call) el).args.get(0);
                                    if (arg instanceof DslParser.Name) {
                                        scenarioProtocol.put(key, ((DslParser.Name) arg).id);
                                    }
                                }
                            }
                        }
                        model.warn("The load profile of setUp(...) (injectOpen / injectClosed, assertions, throttling) is not"
                                + " converted - set threads, ramp-up and loops in the import dialog or the Thread Group.");
                    }
                });
            }
        }

        // ------------------------------------------------------------ DSL helpers

        List<DslParser.E> flatten(DslParser.E e) {
            List<DslParser.E> out = new ArrayList<>();
            DslParser.E cur = e;
            while (cur instanceof DslParser.Call && ((DslParser.Call) cur).recv != null) {
                out.add(0, cur);
                cur = ((DslParser.Call) cur).recv;
            }
            out.add(0, cur);
            return out;
        }

        DslParser.E chainRoot(DslParser.E e) {
            return flatten(e).get(0);
        }

        boolean rootCallName(DslParser.E e, String name) {
            DslParser.E r = chainRoot(e);
            return r instanceof DslParser.Call && ((DslParser.Call) r).name.equals(name) && ((DslParser.Call) r).recv == null;
        }

        boolean isProtocolChain(DslParser.E e) {
            DslParser.E r = chainRoot(e);
            return r instanceof DslParser.Name && ((DslParser.Name) r).id.equals("http") && e instanceof DslParser.Call;
        }

        boolean isRequest(DslParser.E e) {
            DslParser.E r = chainRoot(e);
            return r instanceof DslParser.Call && ((DslParser.Call) r).name.equals("http") && ((DslParser.Call) r).recv == null
                    && ((DslParser.Call) r).args.size() == 1;
        }

        boolean isChain(DslParser.E e) {
            DslParser.E r = chainRoot(e);
            return r instanceof DslParser.Call && ((DslParser.Call) r).recv == null && CHAIN_ROOTS.contains(((DslParser.Call) r).name)
                    || (r instanceof DslParser.Call && ((DslParser.Call) r).name.equals("scenario"));
        }

        String literal(DslParser.E e) {
            return e instanceof DslParser.Lit ? ((DslParser.Lit) e).v : null;
        }

        // ------------------------------------------------------------ strings and session values

        /** Static or session-based text of an expression with Gatling EL converted; null when it cannot be read. */
        String str(DslParser.E e, int guard) {
            if (e == null || guard > 8) {
                return null;
            }
            if (e instanceof DslParser.Lit) {
                return el(((DslParser.Lit) e).v);
            }
            if (e instanceof DslParser.Numb) {
                return ((DslParser.Numb) e).raw.replaceAll("[lLfFdD]$", "");
            }
            if (e instanceof DslParser.Tpl) {
                StringBuilder sb = new StringBuilder();
                for (Object part : ((DslParser.Tpl) e).parts) {
                    if (part instanceof String) {
                        sb.append(el((String) part));
                        continue;
                    }
                    DslParser.E pe = (DslParser.E) part;
                    String v = str(pe, guard + 1);
                    if (v == null) {
                        String name = pe instanceof DslParser.Name ? ((DslParser.Name) pe).id : sanitize(pe.text);
                        v = "${" + name + "}";
                        curNotes.add("Template value `" + shorten(pe.text) + "` is not known statically - mapped to " + v + ".");
                    }
                    sb.append(v);
                }
                return sb.toString();
            }
            if (e instanceof DslParser.Bin && ((DslParser.Bin) e).op.equals("+")) {
                String l = str(((DslParser.Bin) e).l, guard + 1);
                String r = str(((DslParser.Bin) e).r, guard + 1);
                return l == null || r == null ? null : l + r;
            }
            if (e instanceof DslParser.Name) {
                DslParser.Decl d = decls.get(((DslParser.Name) e).id);
                if (d != null && !isChain(d.init) && !isRequest(d.init)) {
                    return str(d.init, guard + 1);
                }
                return null;
            }
            if (e instanceof DslParser.Lam) {
                DslParser.Lam l = (DslParser.Lam) e;
                DslParser.E body = l.bodyExpr;
                if (body == null) {
                    Matcher m = Pattern.compile("^\\s*return\\s+(.*?);?\\s*$", Pattern.DOTALL).matcher(l.body);
                    if (m.matches()) {
                        body = DslParser.parseExpression(m.group(1), lang);
                    }
                }
                return body == null ? null : str(body, guard + 1);
            }
            if (e instanceof DslParser.Call) {
                DslParser.Call c = (DslParser.Call) e;
                if (c.recv != null && (c.name.equals("stripMargin") || c.name.equals("trimIndent") || c.name.equals("trimMargin"))) {
                    String base = str(c.recv, guard + 1);
                    return base == null ? null : trimText(base, c.name);
                }
                if (c.recv == null && c.args.size() == 1 && c.args.get(0) instanceof DslParser.Lit && isSessionName(c.name)) {
                    return "${" + ((DslParser.Lit) c.args.get(0)).v + "}";             // Scala: session("id")
                }
                if (c.recv != null && (c.name.equals("[]") || c.name.equals("as") || c.name.equals("asOption")
                        || c.name.equals("apply") && c.recv instanceof DslParser.Call && ((DslParser.Call) c.recv).recv == null
                        && isSessionName(((DslParser.Call) c.recv).name))) {
                    return str(c.recv, guard + 1);                                      // session("id").as[String]
                }
                if (c.recv instanceof DslParser.Name && c.args.size() >= 1 && c.args.get(0) instanceof DslParser.Lit
                        && Arrays.asList("getString", "get", "getInt", "getLong", "getDouble", "getBoolean", "apply")
                        .contains(c.name) && isSessionName(((DslParser.Name) c.recv).id)) {
                    return "${" + ((DslParser.Lit) c.args.get(0)).v + "}";
                }
                if (c.recv instanceof DslParser.Name && !c.parens) {
                    String owner = ((DslParser.Name) c.recv).id;
                    if (owner.equals("HttpHeaderNames")) {
                        return camelToHeader(c.name);
                    }
                    if (owner.equals("HttpHeaderValues")) {
                        return headerValue(c.name);
                    }
                }
                if (c.recv instanceof DslParser.Name && ((DslParser.Name) c.recv).id.equals("String")
                        && c.name.equals("valueOf") && c.args.size() == 1) {
                    return str(c.args.get(0), guard + 1);
                }
                if (c.name.equals("toString") && c.recv != null && c.args.isEmpty()) {
                    return str(c.recv, guard + 1);
                }
            }
            return null;
        }

        /** Scala stripMargin / Kotlin trimIndent / trimMargin. */
        String trimText(String text, String how) {
            String[] lines = text.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            if (how.equals("trimIndent")) {
                int min = Integer.MAX_VALUE;
                for (String l : lines) {
                    if (!l.trim().isEmpty()) {
                        int ind = 0;
                        while (ind < l.length() && Character.isWhitespace(l.charAt(ind))) {
                            ind++;
                        }
                        min = Math.min(min, ind);
                    }
                }
                min = min == Integer.MAX_VALUE ? 0 : min;
                int from = lines.length > 1 && lines[0].trim().isEmpty() ? 1 : 0;
                int to = lines.length > from + 1 && lines[lines.length - 1].trim().isEmpty() ? lines.length - 1 : lines.length;
                for (int i = from; i < to; i++) {
                    sb.append(i > from ? "\n" : "").append(lines[i].length() >= min ? lines[i].substring(min) : lines[i].trim());
                }
                return sb.toString();
            }
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i];
                int k = 0;
                while (k < l.length() && Character.isWhitespace(l.charAt(k))) {
                    k++;
                }
                sb.append(i > 0 ? "\n" : "").append(k < l.length() && l.charAt(k) == '|' ? l.substring(k + 1) : l);
            }
            return sb.toString();
        }

        boolean isSessionName(String id) {
            return id.equals("session") || id.equals("s") || id.equals("sess");
        }

        /** Gatling EL (#{name}) to JMeter variables. */
        String el(String s) {
            if (s == null || !s.contains("#{")) {
                return s;
            }
            Matcher m = Pattern.compile("#\\{([^}]*)\\}").matcher(s);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String expr = m.group(1).trim();
                String rep;
                if (expr.matches("[A-Za-z_][A-Za-z0-9_.]*")) {
                    rep = "${" + expr + "}";
                } else if (expr.equals("randomUuid()") || expr.equals("randomSecureUuid()")) {
                    rep = "${__UUID()}";
                } else if (expr.equals("currentTimeMillis()")) {
                    rep = "${__time()}";
                } else if (expr.matches("randomInt\\(\\s*\\d+\\s*,\\s*\\d+\\s*\\)")) {
                    rep = "${__Random(" + expr.substring(expr.indexOf('(') + 1, expr.length() - 1).replaceAll("\\s+", "") + ")}";
                } else {
                    String base = expr.replaceAll("[^A-Za-z0-9_.].*$", "");
                    rep = base.isEmpty() ? "${expr}" : "${" + base + "}";
                    curNotes.add("Gatling EL expression #{" + expr + "} is not fully supported; it was mapped to " + rep
                            + " - check it.");
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb);
            return sb.toString();
        }

        /** Seconds / milliseconds helpers for pause(...). Returns millis or -1. */
        long millis(DslParser.E e) {
            if (e instanceof DslParser.Numb) {
                Matcher dm = Pattern.compile("^(\\d+(?:\\.\\d+)?)\\.(millis?|milliseconds?|seconds?|minutes?)$")
                        .matcher(((DslParser.Numb) e).raw);
                if (dm.matches()) {                                     // Scala: 500.milliseconds, 2.seconds
                    double v = Double.parseDouble(dm.group(1));
                    String unit = dm.group(2);
                    return unit.startsWith("milli") ? Math.round(v) : unit.startsWith("minute") ? Math.round(v * 60000) : Math.round(v * 1000);
                }
                return Math.round(((DslParser.Numb) e).v * 1000);
            }
            if (e instanceof DslParser.Call) {
                DslParser.Call c = (DslParser.Call) e;
                if (c.recv instanceof DslParser.Name && ((DslParser.Name) c.recv).id.equals("Duration") && c.args.size() == 1
                        && c.args.get(0) instanceof DslParser.Numb) {
                    double v = ((DslParser.Numb) c.args.get(0)).v;
                    switch (c.name) {
                        case "ofSeconds": return Math.round(v * 1000);
                        case "ofMillis": return Math.round(v);
                        case "ofMinutes": return Math.round(v * 60000);
                        case "ofNanos": return Math.round(v / 1000000);
                        default: return -1;
                    }
                }
            }
            return -1;
        }

        List<String[]> pairs(DslParser.E e) {
            List<String[]> out = new ArrayList<>();
            if (e instanceof DslParser.Call && ((DslParser.Call) e).recv == null && Arrays.asList("Map", "mapOf", "hashMapOf",
                    "linkedMapOf", "mutableMapOf", "Seq", "List", "listOf").contains(((DslParser.Call) e).name)) {
                for (DslParser.E a : ((DslParser.Call) e).args) {
                    if (a instanceof DslParser.Bin && (((DslParser.Bin) a).op.equals("->") || ((DslParser.Bin) a).op.equals("to"))) {
                        out.add(new String[] {str(((DslParser.Bin) a).l, 0), str(((DslParser.Bin) a).r, 0)});
                    } else if (a instanceof DslParser.Arr && ((DslParser.Arr) a).items.size() == 2) {
                        out.add(new String[] {str(((DslParser.Arr) a).items.get(0), 0), str(((DslParser.Arr) a).items.get(1), 0)});
                    } else {
                        return null;
                    }
                }
                return out;
            }
            if (e instanceof DslParser.Call) {
                DslParser.Call c = (DslParser.Call) e;
                if (c.recv instanceof DslParser.Name && ((DslParser.Name) c.recv).id.equals("Map") && c.name.equals("of")) {
                    for (int i = 0; i + 1 < c.args.size(); i += 2) {
                        out.add(new String[] {str(c.args.get(i), 0), str(c.args.get(i + 1), 0)});
                    }
                    return out;
                }
                if (c.recv instanceof DslParser.Name && ((DslParser.Name) c.recv).id.equals("Map")
                        && (c.name.equals("ofEntries"))) {
                    for (DslParser.E a : c.args) {
                        if (a instanceof DslParser.Call && ((DslParser.Call) a).name.equals("entry")
                                && ((DslParser.Call) a).args.size() == 2) {
                            out.add(new String[] {str(((DslParser.Call) a).args.get(0), 0), str(((DslParser.Call) a).args.get(1), 0)});
                        }
                    }
                    return out;
                }
                if (c.recv instanceof DslParser.Name && ((DslParser.Name) c.recv).id.equals("Collections")
                        && c.name.equals("singletonMap") && c.args.size() == 2) {
                    out.add(new String[] {str(c.args.get(0), 0), str(c.args.get(1), 0)});
                    return out;
                }
            }
            if (e instanceof DslParser.Name) {
                DslParser.Decl d = decls.get(((DslParser.Name) e).id);
                if (d != null) {
                    return pairs(d.init);
                }
            }
            return null;
        }

        String headerName(DslParser.E e) {
            return str(e, 0);
        }

        String headerValue(String constant) {
            switch (constant) {
                case "ApplicationJson": return "application/json";
                case "ApplicationXml": return "application/xml";
                case "ApplicationXWwwFormUrlencoded": return "application/x-www-form-urlencoded";
                case "ApplicationOctetStream": return "application/octet-stream";
                case "TextPlain": return "text/plain";
                case "TextHtml": return "text/html";
                case "MultipartFormData": return "multipart/form-data";
                default: return null;
            }
        }

        String camelToHeader(String camel) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < camel.length(); i++) {
                char c = camel.charAt(i);
                if (Character.isUpperCase(c) && i > 0) {
                    sb.append('-');
                }
                sb.append(c);
            }
            return sb.toString();
        }

        // ------------------------------------------------------------ protocol

        Proto protocol(DslParser.E chain) {
            Proto p = new Proto();
            for (DslParser.E el : flatten(chain)) {
                if (!(el instanceof DslParser.Call)) {
                    continue;
                }
                DslParser.Call c = (DslParser.Call) el;
                List<DslParser.E> a = c.args;
                String v0 = a.isEmpty() ? null : str(a.get(0), 0);
                switch (c.name) {
                    case "baseUrl":
                        if (v0 != null) {
                            p.baseUrl = v0;
                        } else {
                            p.notes.add("The baseUrl `" + (a.isEmpty() ? "" : a.get(0).text) + "` could not be resolved.");
                        }
                        break;
                    case "baseUrls":
                        if (!a.isEmpty() && str(a.get(0), 0) != null) {
                            p.baseUrl = str(a.get(0), 0);
                            p.notes.add("baseUrls(...) round-robins several hosts in Gatling; only the first one (" + p.baseUrl
                                    + ") was used.");
                        }
                        break;
                    case "header":
                        if (a.size() == 2) {
                            String n = headerName(a.get(0));
                            String v = str(a.get(1), 0);
                            if (n != null && v != null) {
                                p.headers.put(n, v);
                            }
                        }
                        break;
                    case "headers": {
                        List<String[]> ps = a.isEmpty() ? null : pairs(a.get(0));
                        if (ps != null) {
                            for (String[] kv : ps) {
                                if (kv[0] != null && kv[1] != null) {
                                    p.headers.put(kv[0], kv[1]);
                                }
                            }
                        }
                        break;
                    }
                    case "basicAuth":
                        if (a.size() == 2 && str(a.get(0), 0) != null && str(a.get(1), 0) != null) {
                            p.headers.put("Authorization", basic(str(a.get(0), 0), str(a.get(1), 0)));
                        }
                        break;
                    case "doNotTrackHeader":
                        if (v0 != null) {
                            p.headers.put("DNT", v0.equals("true") ? "1" : v0.equals("false") ? "0" : v0);
                        }
                        break;
                    default:
                        if (PROTOCOL_HEADERS.containsKey(c.name) && v0 != null) {
                            p.headers.put(PROTOCOL_HEADERS.get(c.name), v0);
                        }
                }
            }
            return p;
        }

        String basic(String user, String pass) {
            return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        }

        // ------------------------------------------------------------ scenarios and chains

        void runScenario(String declName, DslParser.E chain) {
            List<DslParser.E> els = flatten(chain);
            DslParser.Call root = (DslParser.Call) els.get(0);
            String name = root.args.isEmpty() ? null : str(root.args.get(0), 0);
            if (name == null) {
                name = declName == null ? "Scenario" : declName;
            }
            if (declName != null) {
                used.add(declName);
            }
            String protoKey = declName != null ? scenarioProtocol.get(declName) : scenarioProtocol.get("scenario:" + name);
            Proto proto = protoKey != null && protocols.containsKey(protoKey) ? protocols.get(protoKey) : defaultProto;
            ImportModel.Node f = ImportModel.Node.folder(name);
            cur().children.add(f);
            stack.add(f);
            try {
                walkChain(chain, proto, 0);
            } finally {
                stack.remove(stack.size() - 1);
            }
            if (f.children.isEmpty()) {
                cur().children.remove(f);
            }
        }

        void walkChain(DslParser.E chain, Proto proto, int level) {
            if (level > MAX_DEPTH) {
                model.warn("Chain nesting is too deep to follow (limit " + MAX_DEPTH + ").");
                return;
            }
            List<DslParser.E> els = flatten(chain);
            DslParser.Call head = null;
            for (int i = 0; i < els.size(); i++) {
                DslParser.E el = els.get(i);
                if (el instanceof DslParser.Name) {
                    resolveName(((DslParser.Name) el).id, el, proto, level);
                    continue;
                }
                if (!(el instanceof DslParser.Call)) {
                    model.warn("Unsupported expression `" + shorten(el.text) + "` on line " + el.line + " was not converted.");
                    continue;
                }
                DslParser.Call c = (DslParser.Call) el;
                if (c.recv == null && i == 0 && !CHAIN_ROOTS.contains(c.name) && !c.name.equals("scenario")
                        && !c.name.equals("http")) {
                    resolveName(c.name, el, proto, level);        // e.g. browse() - a method returning a ChainBuilder
                    continue;
                }
                String n = c.name;
                if (n.equals("scenario")) {
                    continue;
                }
                if (BODIES.contains(n) || (n.equals("apply") && head != null)) {
                    body(head, c.args, proto, level);
                    continue;
                }
                if (HEADS.contains(n)) {
                    head = c;
                    List<DslParser.E> inline = inlineBodies(c);
                    if (!inline.isEmpty()) {
                        body(c, inline, proto, level);       // Scala / Kotlin: group("g") { ... }, randomSwitch(...)
                    }
                    continue;
                }
                switch (n) {
                    case "exec":
                        for (DslParser.E a : c.args) {
                            execArg(a, proto, level);
                        }
                        break;
                    case "pause":
                        pause(c);
                        break;
                    case "pace":
                        model.warn("pace(...) on line " + c.line + " was not converted.");
                        break;
                    case "feed":
                        if (!c.args.isEmpty() && convertFeeder(c.args.get(0))) {
                            break;
                        }
                        model.warn("Feeder `" + shorten(c.args.isEmpty() ? "" : c.args.get(0).text) + "` (line " + c.line
                                + ") was not converted: add a CSV Data Set Config whose variable names match the feeder columns"
                                + " - the requests keep their ${...} references.");
                        break;
                    default:
                        if (!IGNORED.contains(n)) {
                            model.warn("Unsupported Gatling element `" + n + "(...)` on line " + c.line + " was not converted.");
                        }
                }
            }
        }

        void resolveName(String name, DslParser.E at, Proto proto, int level) {
            DslParser.Decl d = decls.get(name);
            if (d == null) {
                if (IGNORED.contains(name)) {
                    return;
                }
                if (!name.equals("http") && !name.equals("scn")) {
                    model.warn("`" + name + "` (line " + at.line + ") could not be resolved to a chain or request defined in this file.");
                }
                return;
            }
            used.add(name);
            if (visiting.contains(name)) {
                model.warn("Chain '" + name + "' refers to itself; the recursion was stopped.");
                return;
            }
            visiting.add(name);
            try {
                walkChain(d.init, proto, level + 1);
            } finally {
                visiting.remove(name);
            }
        }

        void execArg(DslParser.E a, Proto proto, int level) {
            if (a instanceof DslParser.Blk) {
                for (DslParser.E item : ((DslParser.Blk) a).items) {
                    execArg(item, proto, level);
                }
                return;
            }
            if (a instanceof DslParser.Lam) {
                model.warn("Custom code `exec(" + shorten(a.text) + ")` on line " + a.line + " was not converted (session logic).");
                return;
            }
            if (isRequest(a)) {
                request(a, proto);
                return;
            }
            walkChain(a, proto, level + 1);
        }

        void pause(DslParser.Call c) {
            List<DslParser.E> a = c.args;
            if (a.isEmpty()) {
                return;
            }
            long lo = millis(a.get(0));
            if (lo < 0) {
                pendingNotes.add("pause(" + shorten(a.get(0).text) + ") on line " + c.line + " has a run-time value and was not"
                        + " converted to a timer.");
                return;
            }
            if (a.size() >= 2) {
                long hi = millis(a.get(1));
                if (hi >= 0) {
                    model.warn("pause(min, max) on line " + c.line + " is imported as a constant timer of " + (lo + hi) / 2
                            + " ms (Gatling pauses a random time in that range).");
                    lo = (lo + hi) / 2;
                }
            }
            pendingThink += lo;
        }

        List<DslParser.E> inlineBodies(DslParser.Call head) {
            List<DslParser.E> out = new ArrayList<>();
            boolean sw = head.name.equals("randomSwitch") || head.name.equals("uniformRandomSwitch")
                    || head.name.equals("roundRobinSwitch") || head.name.equals("randomSwitchOrElse");
            for (DslParser.E a : head.args) {
                if (a instanceof DslParser.Blk || (sw && !(a instanceof DslParser.Lit) && !(a instanceof DslParser.Numb))) {
                    out.add(a);
                }
            }
            return out;
        }

        void body(DslParser.Call head, List<DslParser.E> bodies, Proto proto, int level) {
            String kind = head == null ? "block" : head.name;
            if (kind.equals("group")) {
                String name = str(head.args.isEmpty() ? null : head.args.get(0), 0);
                ImportModel.Node g = ImportModel.Node.page(name == null ? "group" : name);
                cur().children.add(g);
                stack.add(g);
                try {
                    for (DslParser.E b : bodies) {
                        chainArg(b, proto, level);
                    }
                } finally {
                    stack.remove(stack.size() - 1);
                }
                if (g.children.isEmpty()) {
                    cur().children.remove(g);
                }
                return;
            }
            if (kind.equals("repeat") && !head.args.isEmpty() && head.args.get(0) instanceof DslParser.Numb) {
                int n = (int) ((DslParser.Numb) head.args.get(0)).v;
                if (n >= 1 && n <= MAX_UNROLL) {
                    for (int i = 0; i < n; i++) {
                        for (DslParser.E b : bodies) {
                            chainArg(b, proto, level);
                        }
                    }
                    return;
                }
            }
            String note;
            switch (kind) {
                case "repeat": case "during": case "forever": case "foreach": case "asLongAs": case "doWhile":
                case "repeatWithIndex":
                    note = "inside a " + kind + "(...) loop (the loop body is imported once)";
                    break;
                case "doIf": case "doIfEquals": case "doIfOrElse": case "doIfEqualsOrElse": case "doSwitch":
                case "doSwitchOrElse":
                    note = "inside a conditional " + kind + "(...) (all branches are imported)";
                    break;
                case "randomSwitch": case "randomSwitchOrElse": case "uniformRandomSwitch": case "roundRobinSwitch":
                    note = "one of several alternatives of " + kind + "(...) (all alternatives are imported)";
                    break;
                default:
                    note = "inside " + kind + "(...)";
            }
            contextNotes.add(note);
            try {
                for (DslParser.E b : bodies) {
                    chainArg(b, proto, level);
                }
            } finally {
                contextNotes.remove(contextNotes.size() - 1);
            }
        }

        /** An argument of on(...) / then(...): a chain, a Choice.withWeight(..., chain), or a lambda. */
        void chainArg(DslParser.E b, Proto proto, int level) {
            if (b instanceof DslParser.Blk) {
                for (DslParser.E item : ((DslParser.Blk) b).items) {
                    chainArg(item, proto, level);
                }
                return;
            }
            if (b instanceof DslParser.Bin && ((DslParser.Bin) b).op.equals("->")) {
                chainArg(((DslParser.Bin) b).r, proto, level);                // Scala: 60.0 -> exec(...)
                return;
            }
            if (b instanceof DslParser.Numb) {
                return;
            }
            if (b instanceof DslParser.Call && ((DslParser.Call) b).recv instanceof DslParser.Name
                    && ((DslParser.Name) ((DslParser.Call) b).recv).id.equals("Choice")) {
                for (DslParser.E x : ((DslParser.Call) b).args) {
                    if (!(x instanceof DslParser.Numb)) {
                        chainArg(x, proto, level);
                    }
                }
                return;
            }
            if (b instanceof DslParser.Lam) {
                model.warn("Custom code `" + shorten(b.text) + "` on line " + b.line + " was not converted.");
                return;
            }
            if (isRequest(b)) {
                request(b, proto);
                return;
            }
            walkChain(b, proto, level + 1);
        }

        // ------------------------------------------------------------ requests

        void request(DslParser.E chain, Proto proto) {
            List<DslParser.E> els = flatten(chain);
            DslParser.Call first = (DslParser.Call) els.get(0);
            curNotes = new ArrayList<>();
            Req r = new Req();
            r.sourceLine = first.line;
            String name = str(first.args.get(0), 0);
            String method = null;
            String urlText = null;
            DslParser.E urlExpr = null;
            Set<Integer> statusCodes = new HashSet<>();
            Map<String, String> headers = new LinkedHashMap<>();
            boolean sawBody = false;
            for (int i = 1; i < els.size(); i++) {
                if (!(els.get(i) instanceof DslParser.Call)) {
                    continue;
                }
                DslParser.Call c = (DslParser.Call) els.get(i);
                List<DslParser.E> a = c.args;
                DslParser.E a0 = a.isEmpty() ? null : a.get(0);
                String v0 = str(a0, 0);
                switch (c.name) {
                    case "get": case "post": case "put": case "patch": case "delete": case "head": case "options":
                        method = c.name.toUpperCase(Locale.ROOT);
                        urlExpr = a0;
                        urlText = v0;
                        break;
                    case "httpRequest":
                        method = v0 == null ? null : v0.toUpperCase(Locale.ROOT);
                        urlExpr = a.size() > 1 ? a.get(1) : null;
                        urlText = a.size() > 1 ? str(a.get(1), 0) : null;
                        if (method == null) {
                            r.warn("The HTTP method `" + shorten(a0 == null ? "" : a0.text) + "` is not known statically.");
                        }
                        break;
                    case "queryParam": case "multivaluedQueryParam":
                        if (a.size() == 2) {
                            String k = str(a0, 0);
                            String v = str(a.get(1), 0);
                            if (k != null && v != null) {
                                r.query.add(new String[] {Val.encodeKeepingVars(k), Val.encodeKeepingVars(v)});
                            } else if (k != null && a.get(1) instanceof DslParser.Call) {
                                r.warn("Query parameter '" + k + "' = `" + shorten(a.get(1).text) + "` could not be resolved.");
                                r.query.add(new String[] {Val.encodeKeepingVars(k), "${" + k + "}"});
                            } else {
                                r.warn("Query parameter `" + shorten(c.text) + "` could not be resolved and was skipped.");
                            }
                        }
                        break;
                    case "queryParamMap": {
                        List<String[]> ps = a0 == null ? null : pairs(a0);
                        if (ps == null) {
                            r.warn("queryParamMap(" + shorten(a0 == null ? "" : a0.text) + ") could not be resolved.");
                        } else {
                            for (String[] kv : ps) {
                                if (kv[0] != null && kv[1] != null) {
                                    r.query.add(new String[] {Val.encodeKeepingVars(kv[0]), Val.encodeKeepingVars(kv[1])});
                                }
                            }
                        }
                        break;
                    }
                    case "formParam": case "multivaluedFormParam":
                        if (a.size() == 2 && v0 != null && str(a.get(1), 0) != null) {
                            r.form.add(new String[] {v0, str(a.get(1), 0)});
                        } else {
                            r.warn("Form parameter `" + shorten(c.text) + "` could not be resolved and was skipped.");
                        }
                        break;
                    case "formParamMap": {
                        List<String[]> ps = a0 == null ? null : pairs(a0);
                        if (ps == null) {
                            r.warn("formParamMap(" + shorten(a0 == null ? "" : a0.text) + ") could not be resolved.");
                        } else {
                            for (String[] kv : ps) {
                                if (kv[0] != null && kv[1] != null) {
                                    r.form.add(new String[] {kv[0], kv[1]});
                                }
                            }
                        }
                        break;
                    }
                    case "header":
                        if (a.size() == 2) {
                            String n = headerName(a0);
                            String v = str(a.get(1), 0);
                            if (n != null && v != null) {
                                put(headers, n, v);
                            } else {
                                r.warn("Header `" + shorten(c.text) + "` could not be resolved and is missing.");
                            }
                        }
                        break;
                    case "headers": {
                        List<String[]> ps = a0 == null ? null : pairs(a0);
                        if (ps == null) {
                            r.warn("headers(" + shorten(a0 == null ? "" : a0.text) + ") could not be resolved and are missing.");
                        } else {
                            for (String[] kv : ps) {
                                if (kv[0] != null && kv[1] != null) {
                                    put(headers, kv[0], kv[1]);
                                }
                            }
                        }
                        break;
                    }
                    case "basicAuth":
                        if (a.size() == 2 && v0 != null && str(a.get(1), 0) != null) {
                            put(headers, "Authorization", basic(v0, str(a.get(1), 0)));
                        } else {
                            r.warn("basicAuth(...) credentials could not be resolved; no Authorization header was created.");
                        }
                        break;
                    case "digestAuth": case "ntlmAuth":
                        r.warn(c.name + "(...) is not converted; add an Authorization Manager in JMeter.");
                        break;
                    case "body":
                        sawBody = true;
                        body(r, a0, headers);
                        break;
                    case "asJson":
                        put(headers, "Content-Type", "application/json");
                        if (!has(headers, "Accept")) {
                            headers.put("Accept", "application/json");
                        }
                        break;
                    case "asXml":
                        put(headers, "Content-Type", "application/xml");
                        if (!has(headers, "Accept")) {
                            headers.put("Accept", "application/xml");
                        }
                        break;
                    case "asFormUrlEncoded":
                        break;
                    case "asMultipartForm":
                        r.multipart = true;
                        break;
                    case "formUpload":
                        r.multipart = true;
                        r.form.add(new String[] {v0 == null ? "file" : v0, a.size() > 1 && str(a.get(1), 0) != null ? str(a.get(1), 0) : "file"});
                        r.warn("File upload `" + shorten(c.text) + "`: select the file in the sampler's Files Upload tab.");
                        break;
                    case "bodyPart":
                        r.multipart = true;
                        r.warn("Multipart body part `" + shorten(c.text) + "` was not converted; recreate it in the sampler's Parameters"
                                + " / Files Upload tabs.");
                        break;
                    case "check":
                        for (DslParser.E ch : a) {
                            check(r, ch, statusCodes);
                        }
                        break;
                    case "name": case "silent": case "notSilent": case "ignoreProtocolChecks": case "disableFollowRedirect":
                    case "requestTimeout": case "extraInfoExtractor": case "transformResponse": case "resources":
                    case "ignoreSameHostRedirects":
                        if (c.name.equals("disableFollowRedirect") || c.name.equals("resources") || c.name.equals("requestTimeout")) {
                            r.warn("Request option `" + c.name + "(...)` is not converted.");
                        }
                        break;
                    default:
                        r.warn("Request option `" + c.name + "(...)` is not supported and was not converted.");
                }
            }
            if (method == null) {
                method = sawBody || !r.form.isEmpty() ? "POST" : "GET";
                r.warn("No HTTP method was found in the request definition; " + method + " was assumed. Check this request.");
            }
            r.method = method;

            // ---- url: relative paths are joined with the protocol baseUrl
            String url = urlText;
            if (url == null) {
                if (urlExpr instanceof DslParser.Call || urlExpr instanceof DslParser.Lam || urlExpr instanceof DslParser.Name) {
                    url = "${" + sanitize(urlExpr.text) + "}";
                    r.warn("The URL `" + shorten(urlExpr.text) + "` is computed at run time and could not be resolved - mapped to "
                            + url + ".");
                } else {
                    url = "";
                    r.warn("The request URL could not be determined.");
                }
            }
            if (!url.matches("(?i)^[a-z][a-z0-9+.-]*://.*") && !url.startsWith("${")) {
                String base = proto.baseUrl;
                if (base != null) {
                    url = join(base, url);
                } else if (!url.isEmpty()) {
                    r.warn("No baseUrl was found in the protocol configuration; the URL is relative.");
                }
            } else if (url.startsWith("${") && proto.baseUrl != null && !url.contains("/")) {
                // a bare variable: leave as is
            }
            int hash = url.indexOf('#');
            if (hash >= 0) {
                url = url.substring(0, hash);
            }
            int q = url.indexOf('?');
            if (q >= 0) {
                List<String[]> fromUrl = Req.parseQuery(url.substring(q + 1));
                r.query.addAll(0, fromUrl);
                url = url.substring(0, q);
            }
            r.url = url;

            // ---- headers: protocol-level first, request-level wins
            Map<String, String> all = new LinkedHashMap<>();
            for (Map.Entry<String, String> e : proto.headers.entrySet()) {
                put(all, e.getKey(), e.getValue());
            }
            for (Map.Entry<String, String> e : headers.entrySet()) {
                put(all, e.getKey(), e.getValue());
            }
            for (Map.Entry<String, String> e : all.entrySet()) {
                r.headers.add(new String[] {e.getKey(), e.getValue()});
            }
            for (String n : proto.notes) {
                r.warn(n);
            }
            if (statusCodes.size() == 1) {
                r.expectedStatus = statusCodes.iterator().next();
            } else if (statusCodes.size() > 1) {
                r.warn("The status check accepts several codes " + statusCodes + "; no single Response Code assertion was created.");
            }

            r.name = name != null && !name.isEmpty() ? name : r.method + " " + (r.parts()[3].isEmpty() ? r.url : r.parts()[3]);
            if (pendingThink > 0) {
                r.thinkTimeMs = pendingThink;
                pendingThink = 0;
            }
            for (String w : pendingNotes) {
                r.warn(w);
            }
            pendingNotes.clear();
            for (String cn : contextNotes) {
                r.warn("Request is " + cn + ".");
            }
            for (String n : curNotes) {
                r.warn(n);
            }
            GraphQl.detect(r);
            GraphQl.label(r);
            cur().children.add(ImportModel.Node.request(r));
        }

        void body(Req r, DslParser.E a0, Map<String, String> headers) {
            if (a0 == null) {
                return;
            }
            DslParser.Call c = a0 instanceof DslParser.Call ? (DslParser.Call) a0 : null;
            if (c != null && c.recv == null) {
                DslParser.E arg = c.args.isEmpty() ? null : c.args.get(0);
                switch (c.name) {
                    case "StringBody": case "PebbleStringBody": {
                        String s = str(arg, 0);
                        if (s == null) {
                            r.warn("The request body `" + shorten(arg == null ? "" : arg.text) + "` is computed at run time and could not"
                                    + " be resolved.");
                        } else {
                            r.body = s;
                        }
                        if (c.name.equals("PebbleStringBody")) {
                            r.warn("Pebble template syntax in the body is not converted.");
                        }
                        return;
                    }
                    case "RawFileBody": case "ElFileBody": case "PebbleFileBody": {
                        String path = str(arg, 0);
                        if (path == null) {
                            path = "file";
                        }
                        r.body = "${__FileToString(" + path + ",,)}";
                        r.warn("Body from file '" + path + "' is read with __FileToString at run time; make sure the path is valid for"
                                + " JMeter" + (c.name.equals("ElFileBody") ? " and replace the #{...} placeholders in the file by ${...}." : "."));
                        return;
                    }
                    case "ByteArrayBody": case "CompositeByteArrayBody":
                        r.warn("Binary body " + c.name + "(...) was not converted.");
                        return;
                    default:
                        break;
                }
            }
            String s = str(a0, 0);
            if (s != null) {
                r.body = s;
            } else {
                r.warn("The request body `" + shorten(a0.text) + "` could not be resolved.");
            }
        }

        boolean convertFeeder(DslParser.E arg) {
            List<DslParser.E> els = flatten(arg);
            if (els.isEmpty() || !(els.get(0) instanceof DslParser.Call)) {
                return false;
            }
            DslParser.Call root = (DslParser.Call) els.get(0);
            String delim;
            switch (root.name) {
                case "csv": delim = ","; break;
                case "tsv": delim = "\t"; break;
                case "ssv": delim = ";"; break;
                case "psv": delim = "|"; break;
                default: return false;
            }
            if (root.args.isEmpty()) {
                return false;
            }
            String file = str(root.args.get(0), 0);
            if (file == null || file.isEmpty()) {
                return false;
            }
            boolean recycle = true;
            boolean stopThread = false;
            for (int i = 1; i < els.size(); i++) {
                if (els.get(i) instanceof DslParser.Call) {
                    String m = ((DslParser.Call) els.get(i)).name;
                    if (m.equals("queue")) {
                        recycle = false;
                        stopThread = true;
                    } else if (m.equals("circular")) {
                        recycle = true;
                        stopThread = false;
                    } else if (m.equals("random") || m.equals("shuffle")) {
                        model.warn("Feeder `" + file + "` uses ." + m + "(); CSV Data Set Config reads sequentially.");
                    }
                }
            }
            model.csvParams.add(new ImportModel.CsvParam(file, "", delim, true, recycle, stopThread));
            return true;
        }

        void check(Req r, DslParser.E ch, Set<Integer> codes) {
            List<DslParser.E> els = flatten(ch);
            DslParser.E root = els.get(0);
            String rootName = root instanceof DslParser.Call ? ((DslParser.Call) root).name
                    : root instanceof DslParser.Name ? ((DslParser.Name) root).id : "";
            if (rootName.equals("status")) {
                for (DslParser.E el : els) {
                    if (el instanceof DslParser.Call) {
                        DslParser.Call c = (DslParser.Call) el;
                        if ((c.name.equals("is")) && c.args.size() == 1 && c.args.get(0) instanceof DslParser.Numb) {
                            codes.add((int) ((DslParser.Numb) c.args.get(0)).v);
                        } else if (c.name.equals("in") || c.name.equals("not") || c.name.equals("is")) {
                            if (c.name.equals("in")) {
                                for (DslParser.E x : c.args) {
                                    if (x instanceof DslParser.Numb) {
                                        codes.add((int) ((DslParser.Numb) x).v);
                                    }
                                }
                            } else {
                                r.warn("Status check `" + shorten(ch.text) + "` was not converted.");
                            }
                        }
                    }
                }
                return;
            }
            String saved = null;
            String match = "1";
            boolean hasTransform = false;
            for (DslParser.E el : els) {
                if (el instanceof DslParser.Call) {
                    DslParser.Call ec = (DslParser.Call) el;
                    if (ec.name.equals("saveAs") && !ec.args.isEmpty()) {
                        saved = str(ec.args.get(0), 0);
                    } else if (ec.name.equals("find") && ec.args.size() == 1 && ec.args.get(0) instanceof DslParser.Numb) {
                        match = String.valueOf(((int) ((DslParser.Numb) ec.args.get(0)).v) + 1);
                    } else if (ec.name.equals("findAll")) {
                        match = "-1";
                    } else if (ec.name.equals("transform") || ec.name.equals("transformOption")) {
                        hasTransform = true;
                    }
                }
            }
            if (saved != null && !hasTransform && root instanceof DslParser.Call && !((DslParser.Call) root).args.isEmpty()) {
                String expr = str(((DslParser.Call) root).args.get(0), 0);
                if (expr != null && !expr.isEmpty()) {
                    if (rootName.equals("jsonPath")) {
                        r.jsonExtractors.add(new String[] {saved, expr, "NOT_FOUND", match});
                        return;
                    }
                    if (rootName.equals("xpath")) {
                        r.xpathExtractors.add(new String[] {saved, expr, "NOT_FOUND", match});
                        return;
                    }
                    if (rootName.equals("regex")) {
                        String rx = expr.contains("(") ? expr : "(" + expr + ")";
                        r.regexExtractors.add(new String[] {saved, rx, "NOT_FOUND", match});
                        return;
                    }
                    if (rootName.equals("header")) {
                        String rx = Pattern.quote(expr) + ":\\s*([^\\r\\n]+)";
                        r.regexExtractors.add(new String[] {saved, "(?i)" + rx, "NOT_FOUND", match, "headers"});
                        return;
                    }
                    if (rootName.equals("headerRegex") && ((DslParser.Call) root).args.size() >= 2) {
                        String hname = expr;
                        String pat = str(((DslParser.Call) root).args.get(1), 0);
                        if (pat != null && !pat.isEmpty()) {
                            String grp = pat.contains("(") ? pat : "(" + pat + ")";
                            r.regexExtractors.add(new String[] {saved, "(?i)" + Pattern.quote(hname) + ":\\s*" + grp, "NOT_FOUND", match, "headers"});
                            return;
                        }
                    }
                }
            }
            if (saved != null && !hasTransform && rootName.equals("bodyString")) {
                r.regexExtractors.add(new String[] {saved, "(?s)(.*)", "NOT_FOUND", "1"});
                return;
            }
            if (rootName.equals("substring") && root instanceof DslParser.Call && !((DslParser.Call) root).args.isEmpty() && saved == null) {
                String sub = str(((DslParser.Call) root).args.get(0), 0);
                if (sub != null && !sub.isEmpty()) {
                    boolean neg = false;
                    for (DslParser.E el : els) {
                        if (el instanceof DslParser.Call && ((DslParser.Call) el).name.equals("notExists")) {
                            neg = true;
                        }
                    }
                    r.textAssertions.add(new String[] {sub, neg ? "not_contains" : "contains"});
                    return;
                }
            }
            if (saved != null) {
                r.warn("Correlation `" + shorten(ch.text) + "` was not converted: add an extractor that produces ${" + saved + "}.");
            } else {
                r.warn("Check `" + shorten(ch.text) + "` was not converted.");
            }
        }

        // ------------------------------------------------------------ small helpers

        static String shorten(String s) {
            String t = s.replaceAll("\\s+", " ").trim();
            return t.length() > 70 ? t.substring(0, 67) + "..." : t;
        }

        static String sanitize(String origin) {
            String n = origin.replaceAll("[^A-Za-z0-9_.]+", "_").replaceAll("^_+|_+$", "");
            if (n.length() > 40) {
                n = n.substring(0, 40).replaceAll("_+$", "");
            }
            return n.isEmpty() ? "value" : n;
        }

        String join(String base, String path) {
            if (path.isEmpty()) {
                return base;
            }
            if (path.startsWith("?")) {
                return base + path;
            }
            boolean b = base.endsWith("/");
            boolean p = path.startsWith("/");
            return b && p ? base + path.substring(1) : (!b && !p ? base + "/" + path : base + path);
        }

        boolean has(Map<String, String> h, String name) {
            for (String k : h.keySet()) {
                if (k.equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }

        void put(Map<String, String> h, String name, String value) {
            String existing = null;
            for (String k : h.keySet()) {
                if (k.equalsIgnoreCase(name)) {
                    existing = k;
                }
            }
            if (existing != null) {
                h.remove(existing);
            }
            h.put(name, value);
        }

        void finish() {
            for (ImportModel.Node n : model.requests()) {
                Req r = n.req;
                StringBuilder sb = new StringBuilder("Imported from Gatling simulation ").append(file);
                if (r.sourceLine > 0) {
                    sb.append(", line ").append(r.sourceLine);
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
                if (!r.regexExtractors.isEmpty()) {
                    sb.append("\nCorrelation converted to Regular Expression Extractor(s):");
                    for (String[] x : r.regexExtractors) {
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
            if (model.requests().isEmpty()) {
                model.warn("No HTTP requests were found (looked for http(\"name\").get/post/put/patch/delete/head/options(...)"
                        + " inside scenarios and chains).");
            }
        }
    }

}
