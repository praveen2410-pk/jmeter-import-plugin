package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/** Converts Swagger 2.0 and OpenAPI 3.x documents (already parsed to JSON) into an {@link ImportModel}. */
public final class OpenApiConverter {

    private static final String[] METHODS = {"get", "put", "post", "delete", "options", "head", "patch"};
    private static final Pattern PATH_PARAM = Pattern.compile("\\{([^}/]+)}");

    private final JsonObject root;
    private final boolean v3;
    private final ImportModel m = new ImportModel();

    private OpenApiConverter(JsonObject root) {
        this.root = root;
        this.v3 = root.has("openapi");
    }

    public static ImportModel convert(JsonObject root, String fileName) {
        OpenApiConverter c = new OpenApiConverter(root);
        c.m.source = fileName;
        return c.run();
    }

    private ImportModel run() {
        JsonObject info = obj(root, "info");
        String title = str(info, "title", "OpenAPI Import");
        String version = str(info, "version", "");
        m.planName = version.isEmpty() ? title : title + " " + version;

        String base = baseUrl();
        JsonObject paths = obj(root, "paths");
        if (paths == null) {
            return m;
        }
        Map<String, ImportModel.Node> groups = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> pe : paths.entrySet()) {
            if (!pe.getValue().isJsonObject()) {
                continue;
            }
            JsonObject item = resolve(pe.getValue().getAsJsonObject());
            for (String method : METHODS) {
                JsonObject op = obj(item, method);
                if (op == null) {
                    continue;
                }
                Req r = operation(base, pe.getKey(), method, item, op);
                String tag = "default";
                if (op.has("tags") && op.get("tags").isJsonArray() && op.getAsJsonArray("tags").size() > 0) {
                    tag = op.getAsJsonArray("tags").get(0).getAsString();
                }
                ImportModel.Node g = groups.get(tag);
                if (g == null) {
                    g = ImportModel.Node.folder(tag);
                    groups.put(tag, g);
                    m.root.children.add(g);
                }
                g.children.add(ImportModel.Node.request(r));
            }
        }
        return m;
    }

    // ---------- base URL ----------

    private String baseUrl() {
        if (v3) {
            JsonArray servers = root.has("servers") && root.get("servers").isJsonArray() ? root.getAsJsonArray("servers") : null;
            if (servers != null && servers.size() > 0 && servers.get(0).isJsonObject()) {
                JsonObject s = servers.get(0).getAsJsonObject();
                String url = str(s, "url", "");
                JsonObject vars = obj(s, "variables");
                if (vars != null) {
                    for (Map.Entry<String, JsonElement> e : vars.entrySet()) {
                        if (e.getValue().isJsonObject()) {
                            url = url.replace("{" + e.getKey() + "}", str(e.getValue().getAsJsonObject(), "default", ""));
                        }
                    }
                }
                if (url.contains("://")) {
                    return stripSlash(url);
                }
                m.variables.putIfAbsent("host", "localhost");
                return "http://${host}" + stripSlash(url);
            }
            m.variables.putIfAbsent("host", "localhost");
            return "http://${host}";
        }
        String host = str(root, "host", "");
        if (host.isEmpty()) {
            host = "${host}";
            m.variables.putIfAbsent("host", "localhost");
        }
        String scheme = "http";
        if (root.has("schemes") && root.get("schemes").isJsonArray() && root.getAsJsonArray("schemes").size() > 0) {
            scheme = root.getAsJsonArray("schemes").get(0).getAsString();
            for (JsonElement e : root.getAsJsonArray("schemes")) {
                if ("https".equals(e.getAsString())) {
                    scheme = "https";
                }
            }
        }
        return scheme + "://" + host + stripSlash(str(root, "basePath", ""));
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    // ---------- operation ----------

    private Req operation(String base, String pathKey, String method, JsonObject item, JsonObject op) {
        Req r = new Req();
        r.method = method.toUpperCase();
        r.name = r.method + " " + pathKey;
        String summary = str(op, "summary", "");
        if (!summary.isEmpty()) {
            r.comment = summary;
        }
        r.url = base + PATH_PARAM.matcher(pathKey).replaceAll("\\${$1}");

        Map<String, JsonObject> params = new LinkedHashMap<>();
        collectParams(item, params);
        collectParams(op, params);

        for (JsonObject p : params.values()) {
            String in = str(p, "in", "");
            String name = str(p, "name", "");
            JsonObject schema = v3 ? obj(p, "schema") : p;
            String value = sampleString(schema, p);
            switch (in) {
                case "path":
                    m.variables.putIfAbsent(name, value);
                    break;
                case "query":
                    if (bool(p, "required") || hasExample(p, schema)) {
                        r.query.add(new String[] {name, value});
                    }
                    break;
                case "header":
                    if (!name.equalsIgnoreCase("accept") && !name.equalsIgnoreCase("content-type")
                            && !name.equalsIgnoreCase("authorization")
                            && (bool(p, "required") || hasExample(p, schema))) {
                        r.headers.add(new String[] {name, value});
                    }
                    break;
                case "formData":
                    r.form.add(new String[] {name, value});
                    if ("file".equals(str(p, "type", ""))) {
                        r.multipart = true;
                    }
                    break;
                case "body":
                    r.body = sample(obj(p, "schema"), 0).toString();
                    r.contentType = firstConsumes(op);
                    break;
                default:
                    break;
            }
        }
        if (!r.form.isEmpty()) {
            String ct = firstConsumes(op);
            r.multipart = r.multipart || ct.contains("multipart");
        }
        if (v3) {
            requestBody(op, r);
        }

        // expected status = first 2xx response
        JsonObject responses = obj(op, "responses");
        if (responses != null) {
            for (String code : responses.keySet()) {
                if (code.matches("2\\d\\d")) {
                    r.expectedStatus = Integer.parseInt(code);
                    break;
                }
            }
        }
        applySecurity(op, r);
        return r;
    }

    private void collectParams(JsonObject holder, Map<String, JsonObject> into) {
        if (holder == null || !holder.has("parameters") || !holder.get("parameters").isJsonArray()) {
            return;
        }
        for (JsonElement e : holder.getAsJsonArray("parameters")) {
            if (!e.isJsonObject()) {
                continue;
            }
            JsonObject p = resolve(e.getAsJsonObject());
            if (p != null) {
                into.put(str(p, "in", "") + ":" + str(p, "name", ""), p);
            }
        }
    }

    private String firstConsumes(JsonObject op) {
        JsonElement c = op.has("consumes") ? op.get("consumes") : root.get("consumes");
        if (c != null && c.isJsonArray() && c.getAsJsonArray().size() > 0 && c.getAsJsonArray().get(0).isJsonPrimitive()) {
            return c.getAsJsonArray().get(0).getAsString();
        }
        return "application/json";
    }

    private void requestBody(JsonObject op, Req r) {
        JsonObject rb = resolve(obj(op, "requestBody"));
        JsonObject content = obj(rb, "content");
        if (content == null || content.size() == 0) {
            return;
        }
        String mt = content.has("application/json") ? "application/json" : content.keySet().iterator().next();
        JsonObject media = obj(content, mt);
        JsonObject schema = resolve(obj(media, "schema"));
        if (mt.startsWith("application/x-www-form-urlencoded") || mt.startsWith("multipart/form-data")) {
            r.multipart = mt.startsWith("multipart/form-data");
            JsonObject props = obj(schema, "properties");
            if (props != null) {
                for (Map.Entry<String, JsonElement> e : props.entrySet()) {
                    if (e.getValue().isJsonObject()) {
                        r.form.add(new String[] {e.getKey(), asText(sample(e.getValue().getAsJsonObject(), 1))});
                    }
                }
            }
            return;
        }
        JsonElement body = null;
        if (media != null && media.has("example")) {
            body = media.get("example");
        } else if (media != null && media.has("examples") && media.get("examples").isJsonObject()
                && media.getAsJsonObject("examples").size() > 0) {
            JsonElement firstEl = media.getAsJsonObject("examples").entrySet().iterator().next().getValue();
            JsonObject first = firstEl.isJsonObject() ? resolve(firstEl.getAsJsonObject()) : null;
            body = first != null ? first.get("value") : null;
        }
        if (body == null) {
            body = schema != null ? sample(schema, 0) : new JsonPrimitive("");
        }
        r.body = body.isJsonPrimitive() ? body.getAsString() : body.toString();
        r.contentType = mt;
    }

    // ---------- security ----------

    private void applySecurity(JsonObject op, Req r) {
        JsonElement sec = op.has("security") ? op.get("security") : root.get("security");
        if (sec == null || !sec.isJsonArray() || sec.getAsJsonArray().size() == 0
                || !sec.getAsJsonArray().get(0).isJsonObject()) {
            return;
        }
        JsonObject requirement = sec.getAsJsonArray().get(0).getAsJsonObject();
        JsonObject defs = v3 ? obj(obj(root, "components"), "securitySchemes") : obj(root, "securityDefinitions");
        if (defs == null) {
            return;
        }
        for (String name : requirement.keySet()) {
            JsonObject def = resolve(obj(defs, name));
            if (def == null) {
                continue;
            }
            String type = str(def, "type", "");
            String scheme = str(def, "scheme", "").toLowerCase();
            if ("basic".equals(type) || "http".equals(type) && "basic".equals(scheme)) {
                m.variables.putIfAbsent("username", "");
                m.variables.putIfAbsent("password", "");
                r.headers.add(new String[] {"Authorization", "Basic ${__base64Encode(${username}:${password})}"});
            } else if ("http".equals(type)) {
                m.variables.putIfAbsent("token", "");
                r.headers.add(new String[] {"Authorization", "Bearer ${token}"});
            } else if ("apiKey".equals(type)) {
                m.variables.putIfAbsent("api_key", "");
                String keyName = str(def, "name", "api_key");
                if ("query".equals(str(def, "in", "header"))) {
                    r.query.add(new String[] {keyName, "${api_key}"});
                } else {
                    r.headers.add(new String[] {keyName, "${api_key}"});
                }
            } else if ("oauth2".equals(type) || "openIdConnect".equals(type)) {
                m.variables.putIfAbsent("access_token", "");
                r.headers.add(new String[] {"Authorization", "Bearer ${access_token}"});
            }
            return;
        }
    }

    // ---------- sample data ----------

    private boolean hasExample(JsonObject p, JsonObject schema) {
        return p.has("example") || p.has("default") || schema != null && (schema.has("example") || schema.has("default")
                || schema.has("enum"));
    }

    private String sampleString(JsonObject schema, JsonObject param) {
        if (param != null && param.has("example")) {
            return asText(param.get("example"));
        }
        return asText(sample(schema, 0));
    }

    private static String asText(JsonElement e) {
        if (e == null || e.isJsonNull()) {
            return "";
        }
        if (e.isJsonPrimitive()) {
            return e.getAsString();
        }
        if (e.isJsonArray() && e.getAsJsonArray().size() > 0) {
            return asText(e.getAsJsonArray().get(0));
        }
        return e.toString();
    }

    private JsonElement sample(JsonObject schema, int depth) {
        schema = resolve(schema);
        if (schema == null || depth > 6) {
            return new JsonPrimitive("string");
        }
        if (schema.has("example")) {
            return schema.get("example");
        }
        if (schema.has("default")) {
            return schema.get("default");
        }
        if (schema.has("enum") && schema.get("enum").isJsonArray() && schema.getAsJsonArray("enum").size() > 0) {
            return schema.getAsJsonArray("enum").get(0);
        }
        if (schema.has("allOf") && schema.get("allOf").isJsonArray()) {
            JsonObject merged = new JsonObject();
            for (JsonElement part : schema.getAsJsonArray("allOf")) {
                if (!part.isJsonObject()) {
                    continue;
                }
                JsonElement s = sample(part.getAsJsonObject(), depth + 1);
                if (s.isJsonObject()) {
                    for (Map.Entry<String, JsonElement> e : s.getAsJsonObject().entrySet()) {
                        merged.add(e.getKey(), e.getValue());
                    }
                }
            }
            return merged;
        }
        for (String k : new String[] {"oneOf", "anyOf"}) {
            if (schema.has(k) && schema.get(k).isJsonArray() && schema.getAsJsonArray(k).size() > 0
                    && schema.getAsJsonArray(k).get(0).isJsonObject()) {
                return sample(schema.getAsJsonArray(k).get(0).getAsJsonObject(), depth + 1);
            }
        }
        String type = typeOf(schema);
        switch (type) {
            case "object":
                JsonObject out = new JsonObject();
                JsonObject props = obj(schema, "properties");
                if (props != null) {
                    for (Map.Entry<String, JsonElement> e : props.entrySet()) {
                        if (e.getValue().isJsonObject()) {
                            out.add(e.getKey(), sample(e.getValue().getAsJsonObject(), depth + 1));
                        }
                    }
                }
                return out;
            case "array":
                JsonArray arr = new JsonArray();
                arr.add(sample(obj(schema, "items"), depth + 1));
                return arr;
            case "integer":
            case "number":
                return new JsonPrimitive(1);
            case "boolean":
                return new JsonPrimitive(true);
            default:
                String fmt = str(schema, "format", "");
                switch (fmt) {
                    case "date":
                        return new JsonPrimitive("2024-01-01");
                    case "date-time":
                        return new JsonPrimitive("2024-01-01T00:00:00Z");
                    case "uuid":
                        return new JsonPrimitive("123e4567-e89b-12d3-a456-426614174000");
                    case "email":
                        return new JsonPrimitive("user@example.com");
                    default:
                        return new JsonPrimitive("string");
                }
        }
    }

    private static String typeOf(JsonObject schema) {
        JsonElement t = schema.get("type");
        if (t != null && t.isJsonPrimitive()) {
            return t.getAsString();
        }
        if (t != null && t.isJsonArray() && t.getAsJsonArray().size() > 0 && t.getAsJsonArray().get(0).isJsonPrimitive()) {
            return t.getAsJsonArray().get(0).getAsString();
        }
        return schema.has("properties") ? "object" : schema.has("items") ? "array" : "string";
    }

    // ---------- $ref resolution ----------

    private JsonObject resolve(JsonObject o) {
        int guard = 0;
        while (o != null && o.has("$ref") && o.get("$ref").isJsonPrimitive() && guard++ < 10) {
            o = lookup(o.get("$ref").getAsString());
        }
        return o;
    }

    private JsonObject lookup(String ref) {
        if (!ref.startsWith("#/")) {
            return null;
        }
        JsonElement cur = root;
        for (String seg : ref.substring(2).split("/")) {
            String key = seg.replace("~1", "/").replace("~0", "~");
            if (!cur.isJsonObject() || !cur.getAsJsonObject().has(key)) {
                return null;
            }
            cur = cur.getAsJsonObject().get(key);
        }
        return cur.isJsonObject() ? cur.getAsJsonObject() : null;
    }

    private static boolean bool(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
    }

    private static JsonObject obj(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
    }

    private static String str(JsonObject o, String key, String def) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }

    @SuppressWarnings("unused")
    private static List<String> unused() {
        return new ArrayList<>();
    }
}
