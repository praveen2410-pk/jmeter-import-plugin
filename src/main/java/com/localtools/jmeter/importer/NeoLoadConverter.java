package com.localtools.jmeter.importer;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

/**
 * Best-effort importer for NeoLoad projects (exported XML / JSON resources and "as code" YAML).
 * <p>
 * NeoLoad's native project format is proprietary and undocumented. Instead of relying on a fixed schema, the XML,
 * JSON or YAML is turned into a generic tree and HTTP requests are recognised by their content: an element that has
 * a URL / path and an HTTP method (or is named after one), together with its headers, parameters, body,
 * authentication and server reference. User paths, transactions, delays and constant variables are mapped to
 * folders, timers and variables. Everything that was guessed or could not be understood is reported as a warning.
 */
final class NeoLoadConverter {

    private static final Set<String> METHODS = new HashSet<>(Arrays.asList("get", "post", "put", "patch", "delete", "head",
            "options"));
    private static final Pattern NEO_XML = Pattern.compile("(?is)<\\s*(?:user-?path|http-?action|neoload|nl-project|"
            + "virtual-?user)\\b|\\bnl-project\\b|neotys");
    private static final Pattern NEO_TEXT = Pattern.compile("(?is)\\buser[_-]?paths\\b|\\bhttp[_-]?action\\b|neoload");
    private static final int MAX_NODES = 400000;
    private static final int MAX_DEPTH = 80;

    private NeoLoadConverter() {
    }

    // ================================================================================ detection

    static boolean looksLikeNeoLoad(String text) {
        String head = text.length() > 400000 ? text.substring(0, 400000) : text;
        return NEO_XML.matcher(head).find() || NEO_TEXT.matcher(head).find();
    }

    static boolean looksLikeNeoLoad(JsonObject root) {
        for (String k : root.keySet()) {
            String n = norm(k);
            if (n.equals("userpaths") || n.equals("userpath") || n.equals("neoload") || n.equals("virtualusers")) {
                return true;
            }
        }
        return false;
    }

    // ================================================================================ tree

    private static final class Nd {
        String name = "";
        final Map<String, String> attrs = new LinkedHashMap<>();
        final List<Nd> kids = new ArrayList<>();
        String text = "";

        String key() {
            return norm(name);
        }

        String attr(String... names) {
            for (String n : names) {
                String v = attrs.get(n);
                if (v != null && !v.isEmpty()) {
                    return v;
                }
            }
            return null;
        }

        /** Attribute first, then a child element / key with that name (its text or value attribute). */
        String field(String... names) {
            String a = attr(names);
            if (a != null) {
                return a;
            }
            for (Nd k : kids) {
                for (String n : names) {
                    if (k.key().equals(n)) {
                        String t = k.text.isEmpty() ? k.attr("value", "text", "content") : k.text;
                        if (t != null && !t.isEmpty()) {
                            return t;
                        }
                    }
                }
            }
            return null;
        }

        Nd kid(String... names) {
            for (Nd k : kids) {
                for (String n : names) {
                    if (k.key().equals(n)) {
                        return k;
                    }
                }
            }
            return null;
        }
    }

    static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "").replace(" ", "").replace(":", "");
    }

    private static Nd fromXml(Element e, int depth, int[] count) {
        if (++count[0] > MAX_NODES || depth > MAX_DEPTH) {
            throw new IllegalStateException("The project is too large or too deeply nested.");
        }
        Nd n = new Nd();
        String local = e.getLocalName() != null ? e.getLocalName() : e.getTagName();
        n.name = local;
        NamedNodeMap at = e.getAttributes();
        for (int i = 0; i < at.getLength(); i++) {
            n.attrs.put(norm(at.item(i).getNodeName()), at.item(i).getNodeValue());
        }
        StringBuilder text = new StringBuilder();
        NodeList children = e.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node c = children.item(i);
            if (c.getNodeType() == Node.ELEMENT_NODE) {
                n.kids.add(fromXml((Element) c, depth + 1, count));
            } else if (c.getNodeType() == Node.TEXT_NODE || c.getNodeType() == Node.CDATA_SECTION_NODE) {
                text.append(c.getNodeValue());
            }
        }
        String t = text.toString();
        n.text = n.kids.isEmpty() ? t.trim() : "";
        if (n.kids.isEmpty() && !t.trim().isEmpty() && t.contains("\n") && !t.trim().equals(t)) {
            n.text = t.trim();
        }
        return n;
    }

    private static Nd fromObject(String name, Object value, int depth, int[] count) {
        if (++count[0] > MAX_NODES || depth > MAX_DEPTH) {
            throw new IllegalStateException("The project is too large or too deeply nested.");
        }
        Nd n = new Nd();
        n.name = name;
        if (value instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                String k = String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean) {
                    n.attrs.put(norm(k), v == null ? "" : String.valueOf(v));
                } else if (v instanceof List) {
                    Nd container = new Nd();
                    container.name = k;
                    for (Object item : (List<?>) v) {
                        addListItem(container, k, item, depth, count);
                    }
                    n.kids.add(container);
                } else {
                    n.kids.add(fromObject(k, v, depth + 1, count));
                }
            }
        } else if (value != null) {
            n.text = String.valueOf(value);
        }
        return n;
    }

    private static void addListItem(Nd parent, String key, Object item, int depth, int[] count) {
        if (item instanceof Map && ((Map<?, ?>) item).size() == 1) {
            Map.Entry<?, ?> only = ((Map<?, ?>) item).entrySet().iterator().next();
            Object v = only.getValue();
            if (v instanceof Map || v instanceof List) {
                parent.kids.add(fromObject(String.valueOf(only.getKey()), v, depth + 1, count));       // "- request: {...}"
                return;
            }
            Nd kid = new Nd();                                                                    // "- Content-Type: x"
            kid.name = String.valueOf(only.getKey());
            kid.text = v == null ? "" : String.valueOf(v);
            parent.kids.add(kid);
            return;
        }
        parent.kids.add(fromObject(key, item, depth + 1, count));
    }

    private static Object plain(JsonElement e) {
        if (e == null || e.isJsonNull()) {
            return null;
        }
        if (e.isJsonPrimitive()) {
            JsonPrimitive p = e.getAsJsonPrimitive();
            return p.isBoolean() ? (Object) p.getAsBoolean() : p.isNumber() ? (Object) p.getAsString() : p.getAsString();
        }
        if (e.isJsonArray()) {
            List<Object> l = new ArrayList<>();
            for (JsonElement i : (JsonArray) e) {
                l.add(plain(i));
            }
            return l;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> en : ((JsonObject) e).entrySet()) {
            m.put(en.getKey(), plain(en.getValue()));
        }
        return m;
    }

    private static Nd parseTree(String text, String fileName) throws IOException {
        String lower = fileName.toLowerCase(Locale.ROOT);
        String trimmed = text.trim();
        int[] count = {0};
        try {
            if (trimmed.startsWith("<")) {
                DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
                f.setXIncludeAware(false);
                f.setExpandEntityReferences(false);
                f.setNamespaceAware(false);
                DocumentBuilder b = f.newDocumentBuilder();
                return fromXml(b.parse(new InputSource(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)))).getDocumentElement(), 0, count);
            }
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                JsonElement e = JsonParser.parseString(trimmed);
                return fromObject("root", e instanceof JsonArray ? wrap(e) : plain(e), 0, count);
            }
            if (lower.endsWith(".yaml") || lower.endsWith(".yml") || trimmed.contains(":")) {
                Object y = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
                return fromObject("root", y, 0, count);
            }
        } catch (IllegalStateException e) {
            throw new IOException(fileName + ": " + e.getMessage(), e);
        } catch (Exception | StackOverflowError e) {
            throw new IOException(fileName + " could not be read as a NeoLoad XML / JSON / YAML resource ("
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage().split("\n")[0])
                    + "). A binary .nlp project cannot be read - export it from NeoLoad as XML or as-code YAML.", e);
        }
        throw new IOException(fileName + " is not a readable NeoLoad XML / JSON / YAML resource.");
    }

    private static Object wrap(JsonElement e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", plain(e));
        return m;
    }

    // ================================================================================ conversion

    static ImportModel convert(String text, String fileName) throws IOException {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "NeoLoad Import - " + fileName;
        m.type = Importer.Type.NEOLOAD;
        Nd root = parseTree(text, fileName);
        new Run(m, fileName).run(root);
        return m;
    }

    private static final class Run {
        final ImportModel model;
        final String file;
        final Map<String, String[]> servers = new LinkedHashMap<>();      // id/name -> {scheme, host, port}
        final List<ImportModel.Node> stack = new ArrayList<>();
        final List<String> unrecognised = new ArrayList<>();
        final Set<Nd> done = new HashSet<>();
        final Map<Nd, Nd> parents = new java.util.IdentityHashMap<>();
        long pendingThink;

        Run(ImportModel model, String file) {
            this.model = model;
            this.file = file;
            stack.add(model.root);
        }

        ImportModel.Node cur() {
            return stack.get(stack.size() - 1);
        }

        void index(Nd n, int depth) {
            if (depth > MAX_DEPTH) {
                return;
            }
            for (Nd k : n.kids) {
                parents.put(k, n);
                index(k, depth + 1);
            }
        }

        /** Attribute of the node or of one of its ancestors (a request inside an action inherits the action's server). */
        String inherited(Nd n, String... names) {
            Nd cur = n;
            for (int i = 0; i < 4 && cur != null; i++) {
                String v = cur.attr(names);
                if (v != null) {
                    return v;
                }
                cur = parents.get(cur);
            }
            return null;
        }

        void run(Nd root) {
            index(root, 0);
            collectServers(root, 0);
            collectVariables(root, 0);
            emit(root, 0, false);
            if (pendingThink > 0) {
                model.warn("A trailing delay at the end of a user path was not converted (a JMeter timer only delays the request it"
                        + " belongs to).");
            }
            if (!unrecognised.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < Math.min(8, unrecognised.size()); i++) {
                    sb.append(i > 0 ? ", " : "").append(unrecognised.get(i));
                }
                model.warn(unrecognised.size() + " project element(s) that look like actions were not recognised as HTTP requests and were"
                        + " not converted (" + sb + (unrecognised.size() > 8 ? ", ..." : "") + ").");
            }
            if (model.requests().isEmpty()) {
                model.warn("No HTTP requests were found: the file has no element with a URL / path and an HTTP method.");
            } else {
                model.warn("NeoLoad project files are proprietary: requests were found by matching common names (url / path, method, headers,"
                        + " parameters, server) and have not been verified against a NeoLoad schema - review every request.");
            }
            for (ImportModel.Node n : model.requests()) {
                Req r = n.req;
                StringBuilder sb = new StringBuilder("Imported from NeoLoad project ").append(file);
                if (!r.warnings.isEmpty()) {
                    sb.append("\nWARNINGS:");
                    for (String w : r.warnings) {
                        sb.append("\n- ").append(w);
                    }
                }
                r.comment = sb.toString();
            }
        }

        // ---------------------------------------------------------------- servers and variables

        void collectServers(Nd n, int depth) {
            if (depth > MAX_DEPTH) {
                return;
            }
            String k = n.key();
            if (k.equals("server") || k.equals("httpserver") || k.equals("servers")) {
                String host = n.field("host", "hostname", "servername", "address");
                if (host != null && !isRequest(n)) {
                    String scheme = orDefault(n.field("scheme", "protocol", "proto"), "https").toLowerCase(Locale.ROOT);
                    String port = orDefault(n.field("port"), "");
                    String[] def = new String[] {scheme.replace("://", ""), host, port};
                    for (String id : new String[] {n.attr("uid"), n.attr("id"), n.attr("name"), host}) {
                        if (id != null && !id.isEmpty()) {
                            servers.putIfAbsent(id, def);
                        }
                    }
                }
            }
            for (Nd kid : n.kids) {
                collectServers(kid, depth + 1);
            }
        }

        void collectVariables(Nd n, int depth) {
            if (depth > MAX_DEPTH) {
                return;
            }
            String k = n.key();
            if (k.equals("variable") || k.equals("constantvariable") || k.equals("constant") || k.equals("variablevalue")) {
                String name = n.attr("name");
                String value = n.field("value", "defaultvalue", "constantvalue");
                if (name != null && value != null && !isRequest(n)) {
                    model.variables.putIfAbsent(name, value);
                }
            }
            for (Nd kid : n.kids) {
                collectVariables(kid, depth + 1);
            }
        }

        // ---------------------------------------------------------------- structure

        static boolean isContainerName(String k) {
            return k.equals("userpath") || k.equals("userpaths") || k.equals("virtualuser") || k.equals("transaction") || k.equals("container")
                    || k.equals("page") || k.equals("group") || k.equals("folder") || k.equals("sequence") || k.equals("loop") || k.equals("ifthenelse")
                    || k.equals("while") || k.equals("userpathcontainer");
        }

        void emit(Nd n, int depth, boolean inRequest) {
            if (depth > MAX_DEPTH || done.contains(n)) {
                return;
            }
            String k = n.key();
            if (isDelay(n)) {
                delay(n);
                return;
            }
            if (isRequest(n)) {
                request(n);
                done.add(n);
                return;
            }
            String title = n.attr("name", "title", "label");
            boolean userPath = k.equals("userpath") || k.equals("userpaths") || k.equals("virtualuser");
            if (title != null && isContainerName(k)) {
                ImportModel.Node f = userPath ? ImportModel.Node.folder(title) : ImportModel.Node.page(title);
                cur().children.add(f);
                stack.add(f);
                try {
                    for (Nd kid : n.kids) {
                        emit(kid, depth + 1, false);
                    }
                } finally {
                    stack.remove(stack.size() - 1);
                }
                if (f.children.isEmpty()) {
                    cur().children.remove(f);
                }
                return;
            }
            if (title != null && (k.contains("action") || k.equals("step")) && n.kids.isEmpty() && !isServerLike(k)
                    && !k.equals("actions")) {
                unrecognised.add(n.name + " '" + title + "'");
            }
            for (Nd kid : n.kids) {
                emit(kid, depth + 1, inRequest);
            }
        }

        static boolean isServerLike(String k) {
            return k.contains("server") || k.contains("variable");
        }

        boolean isDelay(Nd n) {
            String k = n.key();
            return k.equals("delay") || k.equals("thinktime") || k.equals("pause") || k.equals("think") || k.equals("delayaction");
        }

        void delay(Nd n) {
            String v = n.field("duration", "value", "time", "delay", "milliseconds");
            if (v == null && !n.text.isEmpty()) {
                v = n.text;
            }
            if (v == null) {
                return;
            }
            java.util.regex.Matcher m = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s*(ms|milliseconds?|s|sec|secs|seconds?|m|min|minutes?)?\\s*$").matcher(v);
            if (!m.matches()) {
                model.warn("Delay `" + v + "` is not a duration and was not converted to a timer.");
                return;
            }
            double d = Double.parseDouble(m.group(1));
            String unit = m.group(2) != null ? m.group(2).toLowerCase(Locale.ROOT) : orDefault(n.field("unit"), "ms").toLowerCase(Locale.ROOT);
            if (unit.startsWith("ms") || unit.startsWith("milli")) {
                pendingThink += Math.round(d);
            } else if (unit.startsWith("m")) {
                pendingThink += Math.round(d * 60000);
            } else {
                pendingThink += Math.round(d * 1000);
            }
        }

        // ---------------------------------------------------------------- requests

        static String urlOf(Nd n) {
            return n.field("url", "uri", "requesturl", "requesturi", "fullurl", "path", "file", "location", "address");
        }

        static String methodOf(Nd n) {
            String m = n.field("method", "httpmethod", "verb", "requestmethod");
            if (m != null) {
                return m.toUpperCase(Locale.ROOT);
            }
            return METHODS.contains(n.key()) ? n.key().toUpperCase(Locale.ROOT) : null;
        }

        boolean isRequest(Nd n) {
            String k = n.key();
            if (k.equals("server") || k.equals("httpserver") || k.equals("header") || k.equals("httpheader")
                    || k.equals("parameter") || k.equals("param") || k.equals("cookie")) {
                return false;
            }
            String url = urlOf(n);
            if (url == null) {
                return false;
            }
            if (methodOf(n) != null) {
                return true;
            }
            return k.contains("request") || k.contains("httpaction") || k.equals("http");
        }

        void request(Nd n) {
            Req r = new Req();
            String url = urlOf(n);
            String method = methodOf(n);
            Nd bodyNode = n.kid("body", "content", "postcontent", "requestbody", "payload");
            String body = n.attr("body", "postcontent", "requestbody", "payload", "rawbody", "data");
            if (body == null && bodyNode != null) {
                body = bodyNode.text.isEmpty() ? bodyNode.attr("value", "text", "content") : bodyNode.text;
            }
            if (method == null) {
                method = body != null ? "POST" : "GET";
                r.warn("No HTTP method was found; " + method + " was assumed. Check this request.");
            }
            r.method = method;
            r.sourceLine = 0;
            // ---- url
            String full = url;
            if (!url.matches("(?i)^[a-z][a-z0-9+.-]*://.*") && !url.startsWith("${")) {
                String[] srv = serverOf(n);
                String scheme = srv != null ? srv[0] : lower(n.field("scheme", "protocol", "proto"));
                String host = srv != null ? srv[1] : n.field("host", "hostname", "servername");
                String port = srv != null ? srv[2] : n.field("port");
                if (host != null && !host.isEmpty()) {
                    full = (scheme == null || scheme.isEmpty() ? "https" : scheme.replace("://", "")) + "://" + host
                            + (port == null || port.isEmpty() || port.equals("0") || (port.equals("443") && (scheme == null || scheme.isEmpty()
                                    || scheme.replace("://", "").equalsIgnoreCase("https")))
                                    || (port.equals("80") && scheme != null && scheme.replace("://", "").equalsIgnoreCase("http")) ? "" : ":" + port)
                            + (url.startsWith("/") || url.startsWith("?") ? "" : "/") + url;
                } else {
                    r.warn("No server / host was found for this request; the URL is relative - set the server in the sampler or HTTP Request Defaults.");
                }
            }
            int hash = full.indexOf('#');
            if (hash >= 0) {
                full = full.substring(0, hash);
            }
            int q = full.indexOf('?');
            if (q >= 0) {
                r.query.addAll(Req.parseQuery(full.substring(q + 1)));
                full = full.substring(0, q);
            }
            r.url = full;
            // ---- headers
            Map<String, String> headers = new LinkedHashMap<>();
            for (Nd kid : n.kids) {
                String kk = kid.key();
                if (kk.equals("header") || kk.equals("httpheader") || kk.equals("requestheader")) {
                    putHeader(headers, kid);
                } else if (kk.equals("headers") || kk.equals("httpheaders") || kk.equals("requestheaders")) {
                    for (Nd h : kid.kids) {
                        putHeader(headers, h);
                    }
                    for (Map.Entry<String, String> a : kid.attrs.entrySet()) {
                        headers.put(a.getKey(), a.getValue());
                    }
                }
            }
            String ct = n.field("contenttype", "mimetype");
            if (ct != null && !has(headers, "Content-Type")) {
                headers.put("Content-Type", ct);
            }
            // ---- parameters
            for (Nd kid : n.kids) {
                String kk = kid.key();
                if (kk.equals("parameter") || kk.equals("param") || kk.equals("queryparameter") || kk.equals("queryparam")
                        || kk.equals("getparameter") || kk.equals("postparameter") || kk.equals("formparameter")
                        || kk.equals("bodyparameter")) {
                    param(r, kid, kk);
                } else if (kk.equals("parameters") || kk.equals("queryparameters") || kk.equals("params")
                        || kk.equals("postparameters") || kk.equals("formparameters") || kk.equals("bodyparameters")) {
                    for (Nd p : kid.kids) {
                        param(r, p, kk);
                    }
                }
                if (kk.equals("cookie")) {
                    String cn = kid.attr("name");
                    String cv = kid.field("value");
                    if (cn != null && cv != null) {
                        String old = headers.get("Cookie");
                        headers.put("Cookie", (old == null ? "" : old + "; ") + cn + "=" + cv);
                    }
                }
            }
            if (body != null && !body.isEmpty()) {
                r.body = body;
            }
            // ---- authentication
            Nd auth = n.kid("authentication", "auth", "authorization");
            if (auth != null) {
                authenticate(r, auth, headers);
            }
            for (Map.Entry<String, String> e : headers.entrySet()) {
                r.headers.add(new String[] {e.getKey(), e.getValue()});
            }
            if ((method.equals("POST") || method.equals("PUT") || method.equals("PATCH")) && r.body == null && r.form.isEmpty()) {
                r.warn("A " + method + " request without a body: no body or parameters were found in the project element.");
            }
            String name = n.attr("name", "title", "label");
            Nd par = parents.get(n);
            if (name == null && par != null && !isContainerName(par.key())) {
                name = par.attr("name", "title", "label");
            }
            String path = r.parts()[3];
            r.name = name != null ? name : method + " " + (path.isEmpty() ? r.url : path);
            if (pendingThink > 0) {
                r.thinkTimeMs = pendingThink;
                pendingThink = 0;
            }
            GraphQl.detect(r);
            GraphQl.label(r);
            cur().children.add(ImportModel.Node.request(r));
        }

        String[] serverOf(Nd n) {
            String ref = inherited(n, "server", "serveruid", "serverref", "serverid", "serverrefid", "serverreference", "host");
            if (ref == null) {
                Nd kid = n.kid("server", "serverref", "serverreference");
                if (kid != null) {
                    ref = kid.attr("uid", "id", "name", "ref");
                    if (ref == null && !kid.text.isEmpty()) {
                        ref = kid.text;
                    }
                }
            }
            return ref == null ? null : servers.get(ref);
        }

        void putHeader(Map<String, String> headers, Nd h) {
            String name = h.attr("name", "key", "headername");
            String value = h.attr("value", "headervalue");
            if (name == null && h.attrs.isEmpty() && !h.text.isEmpty()) {
                name = h.name;                                    // as-code style: "- Content-Type: application/json"
                value = h.text;
            }
            if (value == null && !h.text.isEmpty()) {
                value = h.text;
            }
            if (name != null && value != null) {
                removeHeader(headers, name);
                headers.put(name, value);
            }
        }

        void param(Req r, Nd p, String kind) {
            String name = p.attr("name", "key", "parametername");
            String value = p.attr("value", "parametervalue");
            if (value == null) {
                value = p.text;
            }
            if (name == null && p.attrs.isEmpty() && !p.text.isEmpty()) {
                name = p.name;
            }
            if (name == null) {
                r.warn("A parameter without a name was skipped.");
                return;
            }
            String type = lower(p.attr("type", "kind", "location"));
            boolean form = kind.contains("post") || kind.contains("form") || kind.contains("body")
                    || (type != null && (type.contains("post") || type.contains("form") || type.contains("body")));
            if (form && !r.method.equals("GET")) {
                r.form.add(new String[] {name, value == null ? "" : value});
            } else {
                r.query.add(new String[] {Val.encodeKeepingVars(name), Val.encodeKeepingVars(value == null ? "" : value)});
            }
        }

        void authenticate(Req r, Nd auth, Map<String, String> headers) {
            String type = lower(orDefault(auth.field("type", "mode", "scheme", "method"), ""));
            String user = auth.field("username", "user", "login");
            String pass = auth.field("password", "pass", "secret");
            String token = auth.field("token", "bearertoken", "accesstoken");
            if (type.contains("basic") && user != null) {
                if (user.contains("${") || (pass != null && pass.contains("${"))) {
                    r.warn("Basic authentication uses variables; no Authorization header was created - add an Authorization Manager.");
                } else {
                    headers.put("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                            (user + ":" + (pass == null ? "" : pass)).getBytes(StandardCharsets.UTF_8)));
                }
            } else if ((type.contains("bearer") || type.contains("token") || type.isEmpty()) && token != null) {
                headers.put("Authorization", "Bearer " + token);
            } else {
                r.warn("Authentication of type '" + (type.isEmpty() ? "unknown" : type) + "' is not converted; add an Authorization Manager or header.");
            }
        }

        static String orDefault(String s, String d) {
            return s == null || s.isEmpty() ? d : s;
        }

        static String lower(String s) {
            return s == null ? null : s.toLowerCase(Locale.ROOT);
        }

        static boolean has(Map<String, String> h, String name) {
            for (String k : h.keySet()) {
                if (k.equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }

        static void removeHeader(Map<String, String> h, String name) {
            for (String k : new ArrayList<>(h.keySet())) {
                if (k.equalsIgnoreCase(name)) {
                    h.remove(k);
                }
            }
        }
    }
}
