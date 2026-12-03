package com.localtools.jmeter.importer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Recognises GraphQL operations (JSON body with a "query") so they can use the GraphQL HTTP Request sampler. */
final class GraphQl {

    private static final Pattern START = Pattern.compile("^\\s*(query|mutation|subscription|fragment|\\{|#)");
    private static final Pattern OP_NAME = Pattern.compile("\\b(?:query|mutation|subscription)\\s+([A-Za-z_][A-Za-z0-9_]*)");

    private GraphQl() {
    }

    /** Fills the graphql fields of {@code r} when its body is a single GraphQL operation. */
    static void detect(Req r) {
        if (r.body == null || r.body.trim().isEmpty() || !"POST".equalsIgnoreCase(r.method)) {
            return;
        }
        JsonElement e;
        try {
            e = JsonParser.parseString(r.body.trim());
        } catch (RuntimeException ex) {
            return;                       // not plain JSON (e.g. unquoted ${var}) -> stays a normal request
        }
        if (!e.isJsonObject()) {
            return;                       // batched operations (arrays) stay normal requests
        }
        JsonObject o = e.getAsJsonObject();
        if (!o.has("query") || !o.get("query").isJsonPrimitive()) {
            return;
        }
        String query = o.get("query").getAsString();
        if (!START.matcher(query).find()) {
            return;
        }
        r.graphql = true;
        r.gqlQuery = query;
        String op = o.has("operationName") && o.get("operationName").isJsonPrimitive()
                ? o.get("operationName").getAsString() : "";
        if (op.isEmpty()) {
            Matcher m = OP_NAME.matcher(query);
            if (m.find()) {
                op = m.group(1);
            }
        }
        r.gqlOperation = op;
        if (o.has("operationName") && o.get("operationName").isJsonPrimitive()) {
            // keep the explicit name for the sampler field
            r.gqlOperation = o.get("operationName").getAsString().isEmpty() ? op : o.get("operationName").getAsString();
        }
        JsonElement v = o.get("variables");
        if (v != null && !v.isJsonNull()) {
            r.gqlVariables = v.isJsonPrimitive() ? v.getAsString() : v.toString();
        }
        if (r.contentType == null) {
            r.contentType = "application/json";
        }
    }

    /** Appends the operation name to a request name so several /graphql calls can be told apart. */
    static void label(Req r) {
        if (r.graphql && !r.gqlOperation.isEmpty()) {
            r.name = r.name + " [" + r.gqlOperation + "]";
        }
    }
}
