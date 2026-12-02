package com.localtools.jmeter.importer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jorphan.collections.HashTree;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Converts a Postman Collection v2.0 / v2.1 JSON file into a JMeter test plan. */
public final class PostmanConverter {

    private static final Pattern VAR = Pattern.compile("\\{\\{\\s*([^}]+?)\\s*}}");

    private PostmanConverter() {
    }

    public static HashTree convert(File file) throws IOException {
        try (Reader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
            String name = root.has("info") ? str(root.getAsJsonObject("info"), "name", "Postman Import")
                    : "Postman Import";

            Map<String, String> vars = new LinkedHashMap<>();
            if (root.has("variable") && root.get("variable").isJsonArray()) {
                for (JsonElement e : root.getAsJsonArray("variable")) {
                    JsonObject o = e.getAsJsonObject();
                    String key = str(o, "key", "");
                    if (!key.isEmpty()) {
                        vars.put(key, tr(str(o, "value", "")));
                    }
                }
            }
            JmxBuilder b = new JmxBuilder(name, vars);
            if (root.has("item")) {
                walk(root.getAsJsonArray("item"), obj(root, "auth"), b);
            }
            return b.build();
        }
    }

    private static void walk(JsonArray items, JsonObject inheritedAuth, JmxBuilder b) {
        for (JsonElement el : items) {
            JsonObject item = el.getAsJsonObject();
            JsonObject auth = item.has("auth") ? obj(item, "auth") : inheritedAuth;
            if (item.has("item")) {
                b.pushFolder(tr(str(item, "name", "Folder")));
                walk(item.getAsJsonArray("item"), auth, b);
                b.popFolder();
            } else if (item.has("request")) {
                b.addRequest(request(item, auth));
            }
        }
    }

    private static JmxBuilder.Req request(JsonObject item, JsonObject inheritedAuth) {
        JmxBuilder.Req r = new JmxBuilder.Req();
        r.name = tr(str(item, "name", "request"));
        JsonElement reqEl = item.get("request");

        if (reqEl.isJsonPrimitive()) {                 // "request": "https://..."
            r.url = tr(reqEl.getAsString());
            return r;
        }
        JsonObject req = reqEl.getAsJsonObject();
        r.method = str(req, "method", "GET");

        // URL
        JsonElement u = req.get("url");
        String raw = "";
        if (u != null && u.isJsonPrimitive()) {
            raw = u.getAsString();
        } else if (u != null && u.isJsonObject()) {
            JsonObject uo = u.getAsJsonObject();
            raw = str(uo, "raw", "");
            if (uo.has("query") && uo.get("query").isJsonArray()) {
                for (JsonElement qe : uo.getAsJsonArray("query")) {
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

        // Headers
        if (req.has("header") && req.get("header").isJsonArray()) {
            for (JsonElement he : req.getAsJsonArray("header")) {
                JsonObject h = he.getAsJsonObject();
                if (!disabled(h)) {
                    r.headers.add(new String[] {tr(str(h, "key", "")), tr(str(h, "value", ""))});
                }
            }
        }

        // Auth
        JsonObject auth = req.has("auth") ? obj(req, "auth") : inheritedAuth;
        applyAuth(auth, r);

        // Body
        if (req.has("body") && req.get("body").isJsonObject()) {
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
                    fillForm(body.getAsJsonArray("urlencoded"), r);
                    break;
                case "formdata":
                    r.multipart = true;
                    fillForm(body.getAsJsonArray("formdata"), r);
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
        return r;
    }

    private static void fillForm(JsonArray arr, JmxBuilder.Req r) {
        if (arr == null) {
            return;
        }
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            if (disabled(o)) {
                continue;
            }
            String value = "file".equals(str(o, "type", "")) ? str(o, "src", "") : str(o, "value", "");
            r.form.add(new String[] {tr(str(o, "key", "")), tr(value)});
        }
    }

    private static void applyAuth(JsonObject auth, JmxBuilder.Req r) {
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
                if (!"query".equals(authVal(auth, "apikey", "in"))) {
                    r.headers.add(new String[] {tr(authVal(auth, "apikey", "key")), tr(authVal(auth, "apikey", "value"))});
                }
                break;
            default:
                break;
        }
    }

    private static String authVal(JsonObject auth, String type, String key) {
        if (auth.has(type) && auth.get(type).isJsonArray()) {
            for (JsonElement e : auth.getAsJsonArray(type)) {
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

    @SuppressWarnings("unused")
    private static final Class<?> KEEP = HTTPSamplerBase.class;
}
