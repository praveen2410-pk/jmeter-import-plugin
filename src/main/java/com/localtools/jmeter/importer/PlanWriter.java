package com.localtools.jmeter.importer;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.jmeter.assertions.ResponseAssertion;
import org.apache.jmeter.extractor.RegexExtractor;
import org.apache.jmeter.extractor.XPath2Extractor;
import org.apache.jmeter.extractor.json.jsonpath.JSONPostProcessor;
import org.apache.jmeter.assertions.gui.AssertionGui;
import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.config.CSVDataSet;
import org.apache.jmeter.config.ConfigTestElement;
import org.apache.jmeter.config.gui.ArgumentsPanel;
import org.apache.jmeter.control.GenericController;
import org.apache.jmeter.control.LoopController;
import org.apache.jmeter.control.TransactionController;
import org.apache.jmeter.control.gui.LogicControllerGui;
import org.apache.jmeter.control.gui.LoopControlPanel;
import org.apache.jmeter.control.gui.TestPlanGui;
import org.apache.jmeter.control.gui.TransactionControllerGui;
import org.apache.jmeter.protocol.http.config.gui.HttpDefaultsGui;
import org.apache.jmeter.protocol.http.control.CookieManager;
import org.apache.jmeter.protocol.http.control.Header;
import org.apache.jmeter.protocol.http.control.HeaderManager;
import org.apache.jmeter.protocol.http.control.gui.HttpTestSampleGui;
import org.apache.jmeter.protocol.http.gui.CookiePanel;
import org.apache.jmeter.protocol.http.gui.HTTPArgumentsPanel;
import org.apache.jmeter.protocol.http.gui.HeaderPanel;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerProxy;
import org.apache.jmeter.testbeans.gui.TestBeanGUI;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.testelement.property.TestElementProperty;
import org.apache.jmeter.threads.ThreadGroup;
import org.apache.jmeter.threads.gui.ThreadGroupGui;
import org.apache.jmeter.timers.ConstantTimer;
import org.apache.jmeter.timers.gui.ConstantTimerGui;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.ListedHashTree;

/** Turns one or more {@link ImportModel}s plus {@link ImportOptions} into a JMeter test plan tree. */
public final class PlanWriter {

    private static final Pattern BASE_VALUE = Pattern.compile("^([A-Za-z][A-Za-z0-9+.-]*)://([^/:?#]+)(?::(\\d+))?(/[^?#]*)?$");
    private static final java.util.Set<String> UNSAFE_HEADERS = new java.util.HashSet<>(
            java.util.Arrays.asList("host", "content-length", "connection"));

    private final ImportOptions o;
    private final Map<String, String> variables = new LinkedHashMap<>();
    private final Map<String, String> hostVars = new LinkedHashMap<>();
    private String ovProto = "";
    private String ovHost = "";
    private String ovPort = "";
    private String ovPath = "";
    private String[] defaults;              // proto, host, port of the HTTP Request Defaults

    private PlanWriter(ImportOptions o) {
        this.o = o;
    }

    /**
     * @param csvFile where to write the variables CSV when {@code csvVariables} is on (may be null)
     */
    public static HashTree write(List<ImportModel> models, ImportOptions o, File csvFile) throws IOException {
        return new PlanWriter(o).build(models, csvFile);
    }

    private HashTree build(List<ImportModel> models, File csvFile) throws IOException {
        for (ImportModel m : models) {
            variables.putAll(m.variables);
        }
        if (o.baseUrl != null && !o.baseUrl.trim().isEmpty()) {
            Req tmp = new Req();
            tmp.url = o.baseUrl.trim();
            String[] p = tmp.parts();
            ovProto = p[0];
            ovHost = p[1];
            ovPort = p[2];
            ovPath = p[3].endsWith("/") ? p[3].substring(0, p[3].length() - 1) : p[3];
        }

        // pre-pass: register ${host} variables and pick the HTTP Request Defaults host
        boolean any = false;
        for (ImportModel m : models) {
            for (ImportModel.Node n : m.requests()) {
                if (accept(n)) {
                    String[] e = effective(n.req);
                    if (!any) {
                        defaults = new String[] {e[0], e[1], e[2]};
                        any = true;
                    }
                }
            }
        }
        if (!any) {
            throw new IOException("No requests selected - nothing to import.");
        }

        String planName = models.get(0).planName + (models.size() > 1 ? " (+" + (models.size() - 1) + " more)" : "");
        HashTree root = new ListedHashTree();
        TestPlan plan = new TestPlan(planName);
        plan.setProperty(TestElement.TEST_CLASS, TestPlan.class.getName());
        plan.setProperty(TestElement.GUI_CLASS, TestPlanGui.class.getName());
        Arguments planArgs = new Arguments();
        planArgs.setName("User Defined Variables");
        planArgs.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
        planArgs.setProperty(TestElement.GUI_CLASS, ArgumentsPanel.class.getName());
        plan.setUserDefinedVariables(planArgs);
        plan.setFunctionalMode(false);
        plan.setSerialized(false);
        plan.setTearDownOnShutdown(true);
        HashTree planTree = root.add(plan);

        if (!variables.isEmpty()) {
            if (o.csvVariables && csvFile != null) {
                writeCsv(csvFile);
                planTree.add(csvDataSet(csvFile));
            } else {
                Arguments args = new Arguments();
                args.setName("User Defined Variables");
                args.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
                args.setProperty(TestElement.GUI_CLASS, ArgumentsPanel.class.getName());
                variables.forEach(args::addArgument);
                planTree.add(args);
            }
        }
        if (o.addHttpDefaults) {
            ConfigTestElement d = new ConfigTestElement();
            d.setName("HTTP Request Defaults");
            d.setProperty(TestElement.TEST_CLASS, ConfigTestElement.class.getName());
            d.setProperty(TestElement.GUI_CLASS, HttpDefaultsGui.class.getName());
            // HTTP Request Defaults GUI reads this property when the plan is opened; it must exist
            Arguments defaultArgs = new Arguments();
            defaultArgs.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
            defaultArgs.setProperty(TestElement.GUI_CLASS, HTTPArgumentsPanel.class.getName());
            d.setProperty(new TestElementProperty(HTTPSamplerBase.ARGUMENTS, defaultArgs));
            if (!defaults[0].isEmpty()) {
                d.setProperty(HTTPSamplerBase.PROTOCOL, defaults[0]);
            }
            d.setProperty(HTTPSamplerBase.DOMAIN, defaults[1]);
            if (!defaults[2].isEmpty()) {
                d.setProperty(HTTPSamplerBase.PORT, defaults[2]);
            }
            planTree.add(d);
        }
        if (o.addCookieManager) {
            CookieManager cm = new CookieManager();
            cm.setName("HTTP Cookie Manager");
            cm.setClearEachIteration(true);
            cm.setProperty(TestElement.TEST_CLASS, CookieManager.class.getName());
            cm.setProperty(TestElement.GUI_CLASS, CookiePanel.class.getName());
            planTree.add(cm);
        }
        java.util.Set<String> seenCsv = new java.util.HashSet<>();
        for (ImportModel m : models) {
            for (ImportModel.CsvParam cp : m.csvParams) {
                String key = cp.filename.toLowerCase(java.util.Locale.ROOT) + "\0" + cp.variableNames;
                if (seenCsv.add(key)) {
                    planTree.add(csvParamDataSet(cp));
                }
            }
        }

        LoopController loop = new LoopController();
        if (o.loops < 0) {
            loop.setLoops(-1);
            loop.setContinueForever(true);
        } else {
            loop.setLoops(Math.max(1, o.loops));
        }
        loop.setFirst(true);
        loop.setProperty(TestElement.TEST_CLASS, LoopController.class.getName());
        loop.setProperty(TestElement.GUI_CLASS, LoopControlPanel.class.getName());
        loop.initialize();

        ThreadGroup tg = new ThreadGroup();
        tg.setName("Thread Group");
        tg.setNumThreads(Math.max(1, o.threads));
        tg.setRampUp(Math.max(0, o.rampUp));
        tg.setSamplerController(loop);
        tg.setProperty(TestElement.TEST_CLASS, ThreadGroup.class.getName());
        tg.setProperty(TestElement.GUI_CLASS, ThreadGroupGui.class.getName());
        tg.setProperty("ThreadGroup.on_sample_error", "continue");
        tg.setProperty("ThreadGroup.same_user_on_next_iteration", true);
        HashTree tgTree = planTree.add(tg);

        if (o.scripts && (o.scriptsPre || o.scriptsTest) && anyScript(models)) {
            tgTree.add(scriptElement(PRE_PROCESSOR, "Postman compatibility (pm API)", shimSource()));
        }
        for (ImportModel m : models) {
            HashTree target = tgTree;
            if (models.size() > 1) {
                GenericController f = new GenericController();
                f.setName(m.source.isEmpty() ? m.planName : m.source);
                f.setProperty(TestElement.TEST_CLASS, GenericController.class.getName());
                f.setProperty(TestElement.GUI_CLASS, LogicControllerGui.class.getName());
                target = tgTree.add(f);
            }
            addScripts(target, m.rootPreScript, m.rootTestScript, "Collection");
            emit(m.root, target);
        }
        return root;
    }

    // ---------- filtering ----------

    private boolean accept(ImportModel.Node n) {
        return n.selected && (!o.skipStatic || !n.req.isStatic());
    }

    private boolean hasAccepted(ImportModel.Node n) {
        if (n.isRequest()) {
            return accept(n);
        }
        for (ImportModel.Node c : n.children) {
            if (hasAccepted(c)) {
                return true;
            }
        }
        return false;
    }

    private void emit(ImportModel.Node node, HashTree parent) {
        for (ImportModel.Node c : node.children) {
            if (c.isRequest()) {
                if (accept(c)) {
                    addRequest(c.req, parent);
                }
            } else if (hasAccepted(c)) {
                if (c.page && !o.groupByPage) {
                    emit(c, parent);
                } else if (c.page) {
                    TransactionController t = new TransactionController();
                    t.setName(c.name);
                    t.setProperty(TestElement.TEST_CLASS, TransactionController.class.getName());
                    t.setProperty(TestElement.GUI_CLASS, TransactionControllerGui.class.getName());
                    emit(c, parent.add(t));
                } else {
                    GenericController g = new GenericController();
                    g.setName(c.name);
                    g.setProperty(TestElement.TEST_CLASS, GenericController.class.getName());
                    g.setProperty(TestElement.GUI_CLASS, LogicControllerGui.class.getName());
                    HashTree gt = parent.add(g);
                    addScripts(gt, c.preScript, c.testScript, "Folder '" + c.name + "'");
                    emit(c, gt);
                }
            }
        }
    }

    // ---------- request -> sampler ----------

    /** protocol, host, port, path (with base-url prefix) after base URL override and ${host} mapping. */
    private String[] effective(Req r) {
        String[] p = r.parts();
        String proto = p[0];
        String host = p[1];
        String port = p[2];
        String path = p[3];
        // Postman style {{baseUrl}} holding a full URL: split it into protocol / host / port / path
        if (proto.isEmpty() && host.matches("\\$\\{[^}]+}")) {
            String val = variables.get(host.substring(2, host.length() - 1));
            Matcher bm = val == null ? null : BASE_VALUE.matcher(val.trim());
            if (bm != null && bm.matches()) {
                proto = bm.group(1);
                host = bm.group(2);
                if (port.isEmpty() && bm.group(3) != null) {
                    port = bm.group(3);
                }
                String bp = bm.group(4) == null ? "" : bm.group(4);
                path = (bp.endsWith("/") ? bp.substring(0, bp.length() - 1) : bp) + path;
            }
        }
        if (!ovHost.isEmpty()) {
            proto = ovProto.isEmpty() ? proto : ovProto;
            host = ovHost;
            port = ovPort.isEmpty() ? "" : ovPort;
        }
        path = ovPath + path;
        if (o.hostVariable && !host.isEmpty() && !host.contains("${")) {
            String var = hostVars.get(host);
            if (var == null) {
                var = hostVars.isEmpty() ? "host" : "host_" + (hostVars.size() + 1);
                hostVars.put(host, var);
                variables.put(var, host);
            }
            host = "${" + var + "}";
        }
        return new String[] {proto, host, port, path, p[4]};
    }

    private void addRequest(Req r, HashTree parent) {
        String[] e = effective(r);
        List<String[]> qs = r.query.isEmpty() ? Req.parseQuery(e[4]) : r.query;
        boolean hasBody = (r.body != null && !r.body.isEmpty()) || !r.form.isEmpty();

        HTTPSamplerProxy s = new HTTPSamplerProxy();
        s.setName(r.name == null || r.name.isEmpty() ? (r.method == null ? "Request" : r.method) : r.name);
        s.setProperty(TestElement.TEST_CLASS, HTTPSamplerProxy.class.getName());
        s.setProperty(TestElement.GUI_CLASS, HttpTestSampleGui.class.getName());
        if (o.graphqlSampler && r.graphql) {
            applyGraphQl(s, r);
        }
        boolean useDefaults = o.addHttpDefaults && defaults != null
                && e[0].equals(defaults[0]) && e[1].equals(defaults[1]) && e[2].equals(defaults[2]);
        if (!useDefaults) {
            if (!e[0].isEmpty()) {
                s.setProtocol(e[0]);
            }
            s.setDomain(e[1]);
            if (!e[2].isEmpty()) {
                s.setProperty(HTTPSamplerBase.PORT, e[2]);
            }
        }
        s.setMethod(r.method == null || r.method.isEmpty() ? "GET" : r.method.toUpperCase(java.util.Locale.ROOT));
        s.setFollowRedirects(o.followRedirects);
        s.setUseKeepAlive(true);
        boolean preConverted = o.scripts && o.scriptsPre && r.preScript != null;
        if (r.comment != null && !preConverted) {
            s.setComment(r.comment);
        }

        String path = e[3].isEmpty() ? "/" : e[3];
        if (hasBody) {
            s.setContentEncoding("UTF-8");
            if (!qs.isEmpty()) {
                StringBuilder sb = new StringBuilder(path).append('?');
                for (int i = 0; i < qs.size(); i++) {
                    if (i > 0) {
                        sb.append('&');
                    }
                    sb.append(qs.get(i)[0]).append('=').append(qs.get(i)[1]);
                }
                path = sb.toString();
            }
            if (r.body != null && !r.body.isEmpty()) {
                s.setPostBodyRaw(true);
                s.addNonEncodedArgument("", r.body, "=");
            } else {
                s.setDoMultipart(r.multipart);
                for (String[] kv : r.form) {
                    s.addArgument(kv[0] == null ? "" : kv[0], kv[1] == null ? "" : kv[1]);
                }
            }
        } else {
            for (String[] kv : qs) {
                s.addNonEncodedArgument(kv[0], kv[1], "=");
            }
        }
        s.setPath(path);

        List<String[]> headers = new ArrayList<>();
        boolean hasCt = false;
        for (String[] h : r.headers) {
            String hn = h[0] == null ? "" : h[0].trim();
            if (hn.isEmpty() || hn.startsWith(":") || UNSAFE_HEADERS.contains(hn.toLowerCase(java.util.Locale.ROOT))) {
                continue;
            }
            if ("content-type".equalsIgnoreCase(hn)) {
                hasCt = true;
            }
            headers.add(h);
        }
        if (!hasCt && r.body != null && !r.body.isEmpty()) {
            String ct = r.contentType;
            if (ct == null || ct.isEmpty()) {
                String trimmed = r.body.trim();
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    ct = "application/json";
                } else if (trimmed.startsWith("<?xml") || trimmed.startsWith("<")) {
                    ct = "application/xml";
                }
            }
            if (ct != null && !ct.isEmpty()) {
                headers.add(new String[] {"Content-Type", ct});
            }
        }

        HashTree st = parent.add(s);
        if (!headers.isEmpty()) {
            HeaderManager hm = new HeaderManager();
            hm.setName("HTTP Header Manager");
            hm.setProperty(TestElement.TEST_CLASS, HeaderManager.class.getName());
            hm.setProperty(TestElement.GUI_CLASS, HeaderPanel.class.getName());
            for (String[] h : headers) {
                hm.add(new Header(h[0], h[1]));
            }
            st.add(hm);
        }
        addScripts(st, r.preScript, r.testScript, "Request");
        if (o.addTimers && r.thinkTimeMs > 0) {
            ConstantTimer t = new ConstantTimer();
            t.setName("Recorded wait");
            t.setDelay(String.valueOf(Math.min(r.thinkTimeMs, o.maxThinkTimeMs)));
            t.setProperty(TestElement.TEST_CLASS, ConstantTimer.class.getName());
            t.setProperty(TestElement.GUI_CLASS, ConstantTimerGui.class.getName());
            st.add(t);
        }
        if (o.addAssertions && r.expectedStatus > 0) {
            ResponseAssertion a = new ResponseAssertion();
            a.setName("Response Code " + r.expectedStatus);
            a.setProperty(TestElement.TEST_CLASS, ResponseAssertion.class.getName());
            a.setProperty(TestElement.GUI_CLASS, AssertionGui.class.getName());
            a.setTestFieldResponseCode();
            a.setToEqualsType();
            a.addTestString(String.valueOf(r.expectedStatus));
            st.add(a);
        }
        for (String[] ta : r.textAssertions) {
            ResponseAssertion a = new ResponseAssertion();
            boolean neg = ta.length > 1 && "not_contains".equals(ta[1]);
            a.setName((neg ? "Not contains " : "Contains ") + (ta[0].length() > 30 ? ta[0].substring(0, 27) + "..." : ta[0]));
            a.setProperty(TestElement.TEST_CLASS, ResponseAssertion.class.getName());
            a.setProperty(TestElement.GUI_CLASS, AssertionGui.class.getName());
            a.setTestFieldResponseData();
            a.setToSubstringType();
            if (neg) {
                a.setToNotType();
            }
            a.addTestString(ta[0]);
            st.add(a);
        }
        for (String[] x : r.regexExtractors) {
            RegexExtractor re = new RegexExtractor();
            re.setName("Extract " + x[0]);
            re.setRefName(x[0]);
            re.setRegex(x[1]);
            re.setTemplate("$1$");
            re.setMatchNumber(x.length > 3 && x[3] != null && x[3].matches("-?\\d+") ? Integer.parseInt(x[3]) : 1);
            re.setDefaultValue(x.length > 2 && x[2] != null ? x[2] : "NOT_FOUND");
            if (x.length > 4 && x[4] != null) {
                switch (x[4]) {
                    case "headers": re.setUseField(RegexExtractor.USE_HDRS); break;
                    case "code": re.setUseField(RegexExtractor.USE_CODE); break;
                    case "url": re.setUseField(RegexExtractor.USE_URL); break;
                    default: re.setUseField(RegexExtractor.USE_BODY); break;
                }
            }
            re.setProperty(TestElement.TEST_CLASS, RegexExtractor.class.getName());
            re.setProperty(TestElement.GUI_CLASS, "org.apache.jmeter.extractor.gui.RegexExtractorGui");
            st.add(re);
        }
        for (String[] x : r.jsonExtractors) {
            JSONPostProcessor je = new JSONPostProcessor();
            je.setName("Extract " + x[0] + " (JSON)");
            je.setRefNames(x[0]);
            je.setJsonPathExpressions(x[1]);
            je.setDefaultValues(x.length > 2 && x[2] != null ? x[2] : "NOT_FOUND");
            je.setMatchNumbers(x.length > 3 && x[3] != null && x[3].matches("-?\\d+") ? x[3] : "1");
            je.setProperty(TestElement.TEST_CLASS, JSONPostProcessor.class.getName());
            je.setProperty(TestElement.GUI_CLASS, "org.apache.jmeter.extractor.json.jsonpath.gui.JSONPostProcessorGui");
            st.add(je);
        }
        for (String[] x : r.xpathExtractors) {
            XPath2Extractor xe = new XPath2Extractor();
            xe.setName("Extract " + x[0] + " (XPath)");
            xe.setRefName(x[0]);
            xe.setXPathQuery(x[1]);
            xe.setDefaultValue(x.length > 2 && x[2] != null ? x[2] : "NOT_FOUND");
            xe.setMatchNumber(x.length > 3 && x[3] != null && x[3].matches("-?\\d+") ? Integer.parseInt(x[3]) : 1);
            xe.setProperty(TestElement.TEST_CLASS, XPath2Extractor.class.getName());
            xe.setProperty(TestElement.GUI_CLASS, "org.apache.jmeter.extractor.gui.XPath2ExtractorGui");
            st.add(xe);
        }
    }

    // ---------- GraphQL ----------

    private static final String GRAPHQL_GUI = "org.apache.jmeter.protocol.http.control.gui.GraphQLHTTPSamplerGui";

    /** Switches the sampler to JMeter's GraphQL HTTP Request GUI when this JMeter has it (5.5+). */
    private static void applyGraphQl(HTTPSamplerProxy s, Req r) {
        try {
            Class.forName(GRAPHQL_GUI);
        } catch (ClassNotFoundException | LinkageError e) {
            return;                         // older JMeter: stays a normal HTTP sampler with the JSON body
        }
        s.setProperty(TestElement.GUI_CLASS, GRAPHQL_GUI);
        s.setProperty("GraphQLHTTPSampler.operationName", r.gqlOperation);
        s.setProperty("GraphQLHTTPSampler.query", r.gqlQuery);
        s.setProperty("GraphQLHTTPSampler.variables", r.gqlVariables);
    }

    // ---------- Postman scripts -> JSR223 ----------

    private static final String PRE_PROCESSOR = "org.apache.jmeter.modifiers.JSR223PreProcessor";
    private static final String POST_PROCESSOR = "org.apache.jmeter.extractor.JSR223PostProcessor";

    private static boolean anyScript(List<ImportModel> models) {
        for (ImportModel m : models) {
            if (m.rootPreScript != null || m.rootTestScript != null || anyScript(m.root)) {
                return true;
            }
        }
        return false;
    }

    private static boolean anyScript(ImportModel.Node n) {
        if (n.preScript != null || n.testScript != null
                || (n.req != null && (n.req.preScript != null || n.req.testScript != null))) {
            return true;
        }
        for (ImportModel.Node c : n.children) {
            if (anyScript(c)) {
                return true;
            }
        }
        return false;
    }

    private void addScripts(HashTree target, String pre, String test, String where) {
        if (!o.scripts) {
            return;
        }
        if (o.scriptsPre && pre != null && !pre.trim().isEmpty()) {
            String title = where + " pre-request script";
            target.add(scriptElement(PRE_PROCESSOR, title, ScriptConverter.build(pre, title, false)));
        }
        if (o.scriptsTest && test != null && !test.trim().isEmpty()) {
            String title = where + " test script";
            target.add(scriptElement(POST_PROCESSOR, title, ScriptConverter.build(test, title, true)));
        }
    }

    private static TestElement scriptElement(String className, String name, String script) {
        try {
            TestElement e = (TestElement) Class.forName(className).getDeclaredConstructor().newInstance();
            e.setName(name);
            e.setProperty(TestElement.TEST_CLASS, className);
            e.setProperty(TestElement.GUI_CLASS, TestBeanGUI.class.getName());
            e.setProperty("scriptLanguage", "groovy");
            e.setProperty("parameters", "");
            e.setProperty("filename", "");
            e.setProperty("cacheKey", "true");
            e.setProperty("script", script);
            return e;
        } catch (ReflectiveOperationException | LinkageError ex) {
            throw new IllegalStateException("This JMeter has no JSR223 elements (" + className + "): " + ex, ex);
        }
    }

    private static String shimSource() {
        try (java.io.InputStream in = PlanWriter.class.getResourceAsStream("/postman_shim.groovy")) {
            if (in == null) {
                throw new IllegalStateException("postman_shim.groovy is missing from the plugin jar");
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    // ---------- CSV variables ----------

    private void writeCsv(File f) throws IOException {
        StringBuilder row = new StringBuilder();
        for (String v : variables.values()) {
            if (row.length() > 0) {
                row.append(',');
            }
            row.append('"').append(v.replace("\"", "\"\"").replace("\r", " ").replace("\n", " ")).append('"');
        }
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(row.append('\n').toString());
        }
    }

    private CSVDataSet csvDataSet(File f) {
        CSVDataSet csv = new CSVDataSet();
        csv.setName("CSV Data Set Config (variables)");
        csv.setProperty(TestElement.TEST_CLASS, CSVDataSet.class.getName());
        csv.setProperty(TestElement.GUI_CLASS, TestBeanGUI.class.getName());
        csv.setProperty("filename", f.getName());
        csv.setProperty("fileEncoding", "UTF-8");
        csv.setProperty("variableNames", String.join(",", variables.keySet()));
        csv.setProperty("ignoreFirstLine", false);
        csv.setProperty("delimiter", ",");
        csv.setProperty("quotedData", true);
        csv.setProperty("recycle", true);
        csv.setProperty("stopThread", false);
        csv.setProperty("shareMode", "shareMode.all");
        return csv;
    }

    private CSVDataSet csvParamDataSet(ImportModel.CsvParam cp) {
        CSVDataSet csv = new CSVDataSet();
        csv.setName("CSV Data Set Config (" + cp.filename + ")");
        csv.setProperty(TestElement.TEST_CLASS, CSVDataSet.class.getName());
        csv.setProperty(TestElement.GUI_CLASS, TestBeanGUI.class.getName());
        csv.setProperty("filename", cp.filename);
        csv.setProperty("fileEncoding", "UTF-8");
        csv.setProperty("variableNames", cp.variableNames);
        csv.setProperty("ignoreFirstLine", cp.ignoreFirstLine);
        csv.setProperty("delimiter", cp.delimiter);
        csv.setProperty("quotedData", true);
        csv.setProperty("recycle", cp.recycle);
        csv.setProperty("stopThread", cp.stopThread);
        csv.setProperty("shareMode", "shareMode.all");
        return csv;
    }
}
