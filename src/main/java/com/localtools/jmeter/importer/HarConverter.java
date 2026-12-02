package com.localtools.jmeter.importer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import org.apache.jorphan.collections.HashTree;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Converts a browser HAR (HTTP Archive) file into a JMeter test plan. */
public final class HarConverter {

    private static final Set<String> SKIP_HEADERS = new HashSet<>(Arrays.asList(
            "host", "content-length", "connection", "cookie", "accept-encoding",
            "sec-fetch-site", "sec-fetch-mode", "sec-fetch-dest", "sec-ch-ua",
            "sec-ch-ua-mobile", "sec-ch-ua-platform", "upgrade-insecure-requests"));

    private HarConverter() {
    }

    public static HashTree convert(File file) throws IOException {
        try (Reader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
            JsonObject log = root.getAsJsonObject("log");
            JmxBuilder b = new JmxBuilder("HAR Import - " + file.getName(), Collections.emptyMap());

            if (log != null && log.has("entries")) {
                for (JsonElement el : log.getAsJsonArray("entries")) {
                    JsonObject req = el.getAsJsonObject().getAsJsonObject("request");
                    if (req == null) {
                        continue;
                    }
                    JmxBuilder.Req r = new JmxBuilder.Req();
                    r.method = str(req, "method", "GET");
                    r.url = str(req, "url", "");
                    r.name = r.method + " " + pathOf(r.url);

                    if (req.has("headers")) {
                        for (JsonElement he : req.getAsJsonArray("headers")) {
                            JsonObject h = he.getAsJsonObject();
                            String n = str(h, "name", "");
                            if (n.isEmpty() || n.startsWith(":") || SKIP_HEADERS.contains(n.toLowerCase())) {
                                continue;
                            }
                            r.headers.add(new String[] {n, str(h, "value", "")});
                        }
                    }

                    JsonObject post = req.has("postData") && req.get("postData").isJsonObject()
                            ? req.getAsJsonObject("postData") : null;
                    if (post != null) {
                        String mime = str(post, "mimeType", "").toLowerCase();
                        boolean hasParams = post.has("params") && post.getAsJsonArray("params").size() > 0;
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
                    b.addRequest(r);
                }
            }
            return b.build();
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

    private static String str(JsonObject o, String key, String def) {
        return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : def;
    }
}
