package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Neutral HTTP request model filled by all converters (Postman, HAR, OpenAPI, k6 ...). */
public final class Req {

    private static final Pattern URL_RE = Pattern.compile(
            "^(?:([A-Za-z][A-Za-z0-9+.-]*)://)?([^/:?#]*)(?::([^/?#]*))?([^?#]*)(?:\\?([^#]*))?.*$");

    private static final String[] STATIC_EXT = {
        "png", "jpg", "jpeg", "gif", "svg", "ico", "bmp", "webp", "avif", "css", "js", "mjs", "map",
        "woff", "woff2", "ttf", "otf", "eot", "mp4", "webm", "mp3", "wav"};

    public String name = "request";
    public String method = "GET";
    public String url = "";
    public String body;                 // raw body (JSON, XML, text ...)
    public String contentType;          // used when a body exists and no explicit header is set
    public boolean multipart;           // form-data
    public int expectedStatus = -1;     // for Response Assertions (-1 = none)
    public long thinkTimeMs;            // recorded wait before this request (HAR)
    public String comment;              // shown in the sampler's Comments field
    public String preScript;            // Postman pre-request script (JavaScript), may be null
    public String testScript;           // Postman test script (JavaScript), may be null
    public boolean graphql;             // body is a GraphQL operation
    public String gqlQuery = "";
    public String gqlVariables = "";
    public String gqlOperation = "";
    public final List<String[]> headers = new ArrayList<>();
    public final List<String[]> query = new ArrayList<>();
    public final List<String[]> form = new ArrayList<>();
    /** Things that could not be converted exactly (dynamic values, unsupported options ...). Shown in the preview. */
    public final List<String> warnings = new ArrayList<>();
    public int sourceLine;              // line in the imported script, 0 = unknown
    /** Correlation: {variable, regular expression with one group, default value, matchNo, [useField]}. Becomes a Regular Expression Extractor. */
    public final List<String[]> regexExtractors = new ArrayList<>();
    /** Correlation: {variable, JSONPath expression, default value, matchNo}. Becomes a JSON Extractor. */
    public final List<String[]> jsonExtractors = new ArrayList<>();
    /** Correlation: {variable, XPath expression, default value, matchNo}. Becomes an XPath2 Extractor. */
    public final List<String[]> xpathExtractors = new ArrayList<>();
    /** Body text assertions: {text, "contains"|"not_contains"}. Becomes a Response Assertion. */
    public final List<String[]> textAssertions = new ArrayList<>();

    public void warn(String message) {
        if (message != null && !warnings.contains(message)) {
            warnings.add(message);
        }
    }

    /** protocol, host, port, path, rawQuery of {@link #url}; never null entries. */
    public String[] parts() {
        String[] out = {"", "", "", "", ""};
        Matcher m = URL_RE.matcher(url == null ? "" : url);
        if (m.matches()) {
            for (int i = 0; i < 5; i++) {
                out[i] = m.group(i + 1) == null ? "" : m.group(i + 1);
            }
        }
        return out;
    }

    public String host() {
        return parts()[1];
    }

    public boolean isStatic() {
        if (!"GET".equalsIgnoreCase(method)) {
            return false;
        }
        String p = parts()[3].toLowerCase(Locale.ROOT);
        int dot = p.lastIndexOf('.');
        if (dot < 0 || dot < p.lastIndexOf('/')) {
            return false;
        }
        String ext = p.substring(dot + 1);
        for (String s : STATIC_EXT) {
            if (s.equals(ext)) {
                return true;
            }
        }
        return false;
    }

    public static List<String[]> parseQuery(String q) {
        List<String[]> out = new ArrayList<>();
        if (q == null || q.isEmpty()) {
            return out;
        }
        for (String pair : q.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int i = pair.indexOf('=');
            out.add(i < 0 ? new String[] {pair, ""} : new String[] {pair.substring(0, i), pair.substring(i + 1)});
        }
        return out;
    }
}
