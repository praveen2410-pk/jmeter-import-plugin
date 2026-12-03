package com.localtools.jmeter.importer;

import java.net.URI;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** Converts a browser HAR (HTTP Archive) into an {@link ImportModel}. */
public final class HarConverter {

    private static final Set<String> SKIP_HEADERS = new HashSet<>(Arrays.asList(
            "host", "content-length", "connection", "cookie", "accept-encoding",
            "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-fetch-user", "sec-ch-ua",
            "sec-ch-ua-mobile", "sec-ch-ua-platform", "upgrade-insecure-requests"));

    private HarConverter() {
    }

    public static ImportModel convert(JsonObject root, String fileName) {
        ImportModel m = new ImportModel();
        m.source = fileName;
        m.planName = "HAR Import - " + fileName;
        JsonObject log = obj(root, "log");
        if (log == null || !log.has("entries")) {
            return m;
        }

        Map<String, String> pageTitles = new LinkedHashMap<>();
        if (log.has("pages") && log.get("pages").isJsonArray()) {
            for (JsonElement pe : log.getAsJsonArray("pages")) {
                JsonObject p = pe.getAsJsonObject();
                pageTitles.put(str(p, "id", ""), str(p, "title", str(p, "id", "Page")));
            }
        }
        Map<String, ImportModel.Node> pageNodes = new LinkedHashMap<>();

        long prevEnd = -1;
        for (JsonElement el : log.getAsJsonArray("entries")) {
            JsonObject entry = el.getAsJsonObject();
            JsonObject req = obj(entry, "request");
            if (req == null) {
                continue;
            }
            Req r = new Req();
            r.method = str(req, "method", "GET");
            r.url = str(req, "url", "");
            r.name = r.method + " " + pathOf(r.url);

            if (req.has("headers") && req.get("headers").isJsonArray()) {
                for (JsonElement he : req.getAsJsonArray("headers")) {
                    JsonObject h = he.getAsJsonObject();
                    String n = str(h, "name", "");
                    if (n.isEmpty() || n.startsWith(":") || SKIP_HEADERS.contains(n.toLowerCase())) {
                        continue;
                    }
                    r.headers.add(new String[] {n, str(h, "value", "")});
                }
            }

            JsonObject post = obj(req, "postData");
            if (post != null) {
                String mime = str(post, "mimeType", "").toLowerCase();
                boolean hasParams = post.has("params") && post.get("params").isJsonArray()
                        && post.getAsJsonArray("params").size() > 0;
                if (hasParams && (mime.startsWith("application/x-www-form-urlencoded")
                        || mime.startsWith("multipart/form-data"))) {
                    r.multipart = mime.startsWith("multipart/form-data");
                    for (JsonElement pe : post.getAsJsonArray("params")) {
                        JsonObject p = pe.getAsJsonObject();
                        r.form.add(new String[] {str(p, "name", ""), str(p, "value", "")});
                    }
                } else {
                    r.body = str(post, "text", "");
                }
            }

            GraphQl.detect(r);
            GraphQl.label(r);

            JsonObject resp = obj(entry, "response");
            if (resp != null && resp.has("status") && resp.get("status").isJsonPrimitive()) {
                int st = resp.get("status").getAsInt();
                if (st >= 200 && st < 300 || st >= 400 && st < 500) {
                    r.expectedStatus = st;
                }
            }

            long start = epoch(str(entry, "startedDateTime", ""));
            if (start > 0 && prevEnd > 0) {
                r.thinkTimeMs = Math.max(0, start - prevEnd);
            }
            if (start > 0) {
                double dur = entry.has("time") && entry.get("time").isJsonPrimitive() ? entry.get("time").getAsDouble() : 0;
                prevEnd = start + (long) Math.max(0, dur);
            }

            String pageRef = str(entry, "pageref", "");
            if (!pageRef.isEmpty() && pageTitles.containsKey(pageRef)) {
                ImportModel.Node page = pageNodes.get(pageRef);
                if (page == null) {
                    page = ImportModel.Node.page(pageTitles.get(pageRef));
                    pageNodes.put(pageRef, page);
                    m.root.children.add(page);
                }
                page.children.add(ImportModel.Node.request(r));
            } else {
                m.root.children.add(ImportModel.Node.request(r));
            }
        }
        return m;
    }

    private static long epoch(String iso) {
        try {
            return iso.isEmpty() ? -1 : OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static String pathOf(String url) {
        try {
            String p = URI.create(url).getPath();
            return p == null || p.isEmpty() ? "/" : p;
        } catch (RuntimeException e) {
            return url;
        }
    }

    private static JsonObject obj(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
    }

    private static String str(JsonObject o, String key, String def) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }
}
