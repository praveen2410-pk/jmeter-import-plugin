package com.localtools.jmeter.importer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Converts a Postman Collection v2.0 / v2.1 (and environment files) into an {@link ImportModel}. */
public final class PostmanConverter {

    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*}}");
    private static final Pattern STATUS = Pattern.compile(
            "status\\(\\s*(\\d{3})\\s*\\)|code\\s*\\)?\\s*\\.to\\.(?:eql|equal|eq)\\(\\s*(\\d{3})\\s*\\)|code\\s*===?\\s*(\\d{3})");

    private PostmanConverter() {
    }

    public static ImportModel convert(JsonObject root, String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = root.has("info") ? str(obj(root, "info"), "name", "Postman Import") : "Postman Import";

        if (root.has("variable") && root.get("variable").isJsonArray()) {
            for (JsonElement e : root.getAsJsonArray("variable")) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject o = e.getAsJsonObject();
                String key = str(o, "key", "");
                if (!key.isEmpty()) {
                    m.variables.put(key, tr(str(o, "value", "")));
                }
            }
        }
        String[] rootScripts = scripts(root);
        m.rootPreScript = rootScripts[0];
        m.rootTestScript = rootScripts[1];
        if (root.has("item") && root.get("item").isJsonArray()) {
            walk(root.getAsJsonArray("item"), obj(root, "auth"), m.root, m);
        }
        return m;
    }

    /** Reads a Postman environment / globals file ({"values":[{"key","value","enabled"}]}). */
    public static void loadEnvironment(File file, Map<String, String> into) throws IOException {
        String text = SourceDetector.readText(file);
        JsonElement el = JsonParser.parseString(text);
        if (el == null || !el.isJsonObject()) {
            throw new IOException("Not a Postman environment file (expected a JSON object).");
        }
        loadEnvironment(el.getAsJsonObject(), into);
    }

    /** Reads enabled variables from an already parsed Postman environment / globals JSON object. */
    public static void loadEnvironment(JsonObject root, Map<String, String> into) throws IOException {
        if (root == null || !root.has("values") || !root.get("values").isJsonArray()) {
            throw new IOException("Not a Postman environment file (no \"values\" array).");
        }
        for (JsonElement e : root.getAsJsonArray("values")) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            boolean enabled = !o.has("enabled") || !o.get("enabled").isJsonPrimitive()
                    || o.get("enabled").getAsBoolean();
            String key = str(o, "key", "");
            if (enabled && !key.isEmpty()) {
                into.put(key, tr(str(o, "value", "")));
            }
        }
    }

    private static void walk(JsonArray items, JsonObject inheritedAuth, ImportModel.Node parent, ImportModel m) {
        for (JsonElement el : items) {
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject item = el.getAsJsonObject();
            JsonObject auth = item.has("auth") ? obj(item, "auth") : inheritedAuth;
            if (item.has("item") && item.get("item").isJsonArray()) {
                ImportModel.Node folder = ImportModel.Node.folder(tr(str(item, "name", "Folder")));
                String[] fs = scripts(item);
                folder.preScript = fs[0];
                folder.testScript = fs[1];
                parent.children.add(folder);
                walk(item.getAsJsonArray("item"), auth, folder, m);
            } else if (item.has("request")) {
                parent.children.add(ImportModel.Node.request(request(item, auth, m)));
            }
        }
    }

    private static Req request(JsonObject item, JsonObject inheritedAuth, ImportModel m) {
        Req r = new Req();
        r.name = tr(str(item, "name", "request"));
        JsonElement reqEl = item.get("request");
        if (reqEl.isJsonPrimitive() && reqEl.getAsJsonPrimitive().isString()) {
            r.url = tr(reqEl.getAsString());
            return r;
        }
        if (!reqEl.isJsonObject()) {
            r.warn("Malformed Postman request entry (expected an object or URL string).");
            return r;
        }
        JsonObject req = reqEl.getAsJsonObject();
        r.method = str(req, "method", "GET");

        JsonElement u = req.get("url");
        String raw = "";
        if (u != null && u.isJsonPrimitive()) {
            raw = u.getAsString();
        } else if (u != null && u.isJsonObject()) {
            JsonObject uo = u.getAsJsonObject();
            raw = str(uo, "raw", "");
            if (uo.has("query") && uo.get("query").isJsonArray()) {
                for (JsonElement qe : uo.getAsJsonArray("query")) {
                    if (!qe.isJsonObject()) {
                        continue;
                    }
                    JsonObject q = qe.getAsJsonObject();
                    if (!disabled(q)) {
                        r.query.add(new String[] {tr(str(q, "key", "")), tr(str(q, "value", ""))});
                    }
                }
                int i = raw.indexOf('?');
                if (i >= 0) {
                    raw = raw.substring(0, i);
                }
            }
        }
        r.url = tr(raw);

        if (req.has("header") && req.get("header").isJsonArray()) {
            for (JsonElement he : req.getAsJsonArray("header")) {
                if (!he.isJsonObject()) {
                    continue;
                }
                JsonObject h = he.getAsJsonObject();
                if (!disabled(h)) {
                    r.headers.add(new String[] {tr(str(h, "key", "")), tr(str(h, "value", ""))});
                }
            }
        }

        applyAuth(req.has("auth") ? obj(req, "auth") : inheritedAuth, r, m);
        applyBody(req, r);
        GraphQl.detect(r);
        GraphQl.label(r);
        applyEvents(item, r);
        return r;
    }

    private static void applyBody(JsonObject req, Req r) {
        if (!req.has("body") || !req.get("body").isJsonObject()) {
            return;
        }
        JsonObject body = req.getAsJsonObject("body");
        String mode = str(body, "mode", "");
        switch (mode) {
            case "raw":
                r.body = tr(str(body, "raw", ""));
                String lang = "";
                JsonObject opt = obj(body, "options");
                if (opt != null && obj(opt, "raw") != null) {
                    lang = str(obj(opt, "raw"), "language", "");
                }
                r.contentType = "json".equals(lang) ? "application/json"
                        : "xml".equals(lang) ? "application/xml"
                        : "html".equals(lang) ? "text/html" : "text/plain";
                break;
            case "urlencoded":
                fillForm(body.has("urlencoded") && body.get("urlencoded").isJsonArray() ? body.getAsJsonArray("urlencoded") : null, r);
                break;
            case "formdata":
                r.multipart = true;
                fillForm(body.has("formdata") && body.get("formdata").isJsonArray() ? body.getAsJsonArray("formdata") : null, r);
                break;
            case "graphql":
                JsonObject g = obj(body, "graphql");
                if (g != null) {
                    JsonObject payload = new JsonObject();
                    payload.addProperty("query", str(g, "query", ""));
                    String vars = str(g, "variables", "");
                    if (!vars.isEmpty()) {
                        try {
                            payload.add("variables", JsonParser.parseString(vars));
                        } catch (RuntimeException ignore) {
                            payload.addProperty("variables", vars);
                        }
                    }
                    r.body = tr(payload.toString());
                    r.contentType = "application/json";
                }
                break;
            default:
                break;
        }
    }

    /** Postman tests -> expected status; pre-request scripts -> a hint in the sampler comment. */
    private static void applyEvents(JsonObject item, Req r) {
        if (!item.has("event") || !item.get("event").isJsonArray()) {
            return;
        }
        for (JsonElement ee : item.getAsJsonArray("event")) {
            if (!ee.isJsonObject()) {
                continue;
            }
            JsonObject ev = ee.getAsJsonObject();
            String listen = str(ev, "listen", "");
            JsonObject script = obj(ev, "script");
            if (script == null) {
                continue;
            }
            String code = scriptText(script);
            if (code.trim().isEmpty()) {
                continue;
            }
            if ("test".equals(listen)) {
                r.testScript = r.testScript == null ? code : r.testScript + "\n" + code;
                Matcher mt = STATUS.matcher(code);
                if (mt.find()) {
                    for (int g = 1; g <= 3; g++) {
                        if (mt.group(g) != null) {
                            r.expectedStatus = Integer.parseInt(mt.group(g));
                            break;
                        }
                    }
                }
            } else if ("prerequest".equals(listen)) {
                r.preScript = r.preScript == null ? code : r.preScript + "\n" + code;
                r.comment = "Postman pre-request script was not converted. Review it and add a JSR223 PreProcessor if needed.";
            }
        }
    }

    /** {pre-request, test} script text of an item / collection ("event" array); null when there is none. */
    private static String[] scripts(JsonObject holder) {
        String[] out = new String[2];
        if (holder == null || !holder.has("event") || !holder.get("event").isJsonArray()) {
            return out;
        }
        for (JsonElement ee : holder.getAsJsonArray("event")) {
            if (!ee.isJsonObject()) {
                continue;
            }
            JsonObject ev = ee.getAsJsonObject();
            JsonObject script = obj(ev, "script");
            String code = script == null ? "" : scriptText(script);
            if (code.trim().isEmpty()) {
                continue;
            }
            int idx = "test".equals(str(ev, "listen", "")) ? 1 : "prerequest".equals(str(ev, "listen", "")) ? 0 : -1;
            if (idx >= 0) {
                out[idx] = out[idx] == null ? code : out[idx] + "\n" + code;
            }
        }
        return out;
    }

    private static String scriptText(JsonObject script) {
        JsonElement ex = script.get("exec");
        if (ex == null) {
            return "";
        }
        if (ex.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement l : ex.getAsJsonArray()) {
                if (l.isJsonPrimitive()) {
                    sb.append(l.getAsString()).append('\n');
                }
            }
            return sb.toString();
        }
        return ex.isJsonPrimitive() ? ex.getAsString() : "";
    }

    private static void fillForm(JsonArray arr, Req r) {
        if (arr == null) {
            return;
        }
        for (JsonElement e : arr) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject o = e.getAsJsonObject();
            if (disabled(o)) {
                continue;
            }
            String value = "file".equals(str(o, "type", "")) ? str(o, "src", "") : str(o, "value", "");
            r.form.add(new String[] {tr(str(o, "key", "")), tr(value)});
        }
    }

    private static void applyAuth(JsonObject auth, Req r, ImportModel m) {
        if (auth == null) {
            return;
        }
        String type = str(auth, "type", "");
        switch (type) {
            case "bearer":
                r.headers.add(new String[] {"Authorization", "Bearer " + tr(authVal(auth, "bearer", "token"))});
                break;
            case "basic":
                String creds = tr(authVal(auth, "basic", "username")) + ":" + tr(authVal(auth, "basic", "password"));
                r.headers.add(new String[] {"Authorization", "Basic ${__base64Encode(" + creds + ")}"});
                break;
            case "apikey":
                String name = tr(authVal(auth, "apikey", "key"));
                String value = tr(authVal(auth, "apikey", "value"));
                if ("query".equals(authVal(auth, "apikey", "in"))) {
                    r.query.add(new String[] {name, value});
                } else {
                    r.headers.add(new String[] {name, value});
                }
                break;
            case "oauth2":
                String token = tr(authVal(auth, "oauth2", "accessToken"));
                if (token.isEmpty()) {
                    token = "${access_token}";
                    m.variables.putIfAbsent("access_token", "");
                }
                String prefix = authVal(auth, "oauth2", "headerPrefix");
                if (prefix.isEmpty()) {
                    prefix = "Bearer";
                }
                if ("queryParams".equals(authVal(auth, "oauth2", "addTokenTo"))) {
                    r.query.add(new String[] {"access_token", token});
                } else {
                    r.headers.add(new String[] {"Authorization", prefix.trim() + " " + token});
                }
                break;
            default:
                break;
        }
    }

    private static String authVal(JsonObject auth, String type, String key) {
        if (auth.has(type) && auth.get(type).isJsonArray()) {
            for (JsonElement e : auth.getAsJsonArray(type)) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject o = e.getAsJsonObject();
                if (key.equals(str(o, "key", ""))) {
                    return str(o, "value", "");
                }
            }
        }
        return "";
    }

    /** {{var}} -> ${var}, plus a few Postman dynamic variables mapped to JMeter functions. */
    static String tr(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        Matcher m = VAR.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String v = m.group(1);
            String rep;
            switch (v) {
                case "$guid":
                case "$randomUUID":
                    rep = "${__UUID()}";
                    break;
                case "$timestamp":
                    rep = "${__time(/1000,)}";
                    break;
                case "$randomInt":
                    rep = "${__Random(0,1000)}";
                    break;
                default:
                    rep = "${" + v + "}";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean disabled(JsonObject o) {
        return o.has("disabled") && o.get("disabled").isJsonPrimitive() && o.get("disabled").getAsBoolean();
    }

    private static JsonObject obj(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
    }

    private static String str(JsonObject o, String key, String def) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }
}
