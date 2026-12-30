package com.localtools.jmeter.importer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Format-neutral result of parsing one source file (Postman, HAR, OpenAPI, k6 ...). */
public final class ImportModel {

    /** A folder (Simple Controller), a page (Transaction Controller) or a request. */
    public static final class Node {
        public final String name;
        public final Req req;                 // null for folders
        public final boolean page;            // HAR page -> Transaction Controller
        public final List<Node> children = new ArrayList<>();
        public boolean selected = true;
        public String preScript;              // folder level Postman scripts
        public String testScript;

        private Node(String name, Req req, boolean page) {
            this.name = name;
            this.req = req;
            this.page = page;
        }

        public static Node folder(String name) {
            return new Node(name, null, false);
        }

        public static Node page(String name) {
            return new Node(name, null, true);
        }

        public static Node request(Req r) {
            return new Node(r.name, r, false);
        }

        public boolean isRequest() {
            return req != null;
        }
    }

    public String planName = "Imported Plan";
    public String source = "";
    public Importer.Type type = Importer.Type.POSTMAN;
    /** For archives: every source type found inside. Empty for single-file imports (then only {@link #type} counts). */
    public final java.util.Set<Importer.Type> containedTypes = new java.util.LinkedHashSet<>();

    public java.util.Set<Importer.Type> types() {
        if (!containedTypes.isEmpty()) {
            return containedTypes;
        }
        return java.util.Collections.singleton(type);
    }
    public String rootPreScript;          // collection level Postman scripts
    public String rootTestScript;
    /** External CSV/DAT parameter file (e.g. from a LoadRunner .prm file). Becomes a CSV Data Set Config. */
    public static final class CsvParam {
        public final String filename;
        public final String variableNames;
        public final String delimiter;
        public final boolean ignoreFirstLine;
        public final boolean recycle;
        public final boolean stopThread;

        public CsvParam(String filename, String variableNames, String delimiter,
                boolean ignoreFirstLine, boolean recycle, boolean stopThread) {
            this.filename = filename;
            this.variableNames = variableNames;
            this.delimiter = delimiter;
            this.ignoreFirstLine = ignoreFirstLine;
            this.recycle = recycle;
            this.stopThread = stopThread;
        }
    }

    public final Map<String, String> variables = new LinkedHashMap<>();
    /** External CSV Data Set Config definitions (from LoadRunner .prm table parameters). */
    public final List<CsvParam> csvParams = new ArrayList<>();
    /** Import-level notes: unsupported constructs, options that were not converted, parse problems ... */
    public final List<String> warnings = new ArrayList<>();
    public final Node root = Node.folder("root");

    public List<Node> requests() {
        List<Node> out = new ArrayList<>();
        collect(root, out);
        return out;
    }

    public void warn(String message) {
        if (message != null && !warnings.contains(message)) {
            warnings.add(message);
        }
    }

    /** Number of requests that carry at least one conversion warning. */
    public int requestsWithWarnings() {
        int n = 0;
        for (Node r : requests()) {
            if (!r.req.warnings.isEmpty()) {
                n++;
            }
        }
        return n;
    }

    public Set<String> hosts() {
        Set<String> hosts = new LinkedHashSet<>();
        for (Node n : requests()) {
            String h = n.req.host();
            if (!h.isEmpty()) {
                hosts.add(h);
            }
        }
        return hosts;
    }

    private static void collect(Node n, List<Node> out) {
        for (Node c : n.children) {
            if (c.isRequest()) {
                out.add(c);
            } else {
                collect(c, out);
            }
        }
    }
}
