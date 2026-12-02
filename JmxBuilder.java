package com.localtools.jmeter.importer;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.jmeter.config.Arguments;
import org.apache.jmeter.config.gui.ArgumentsPanel;
import org.apache.jmeter.control.GenericController;
import org.apache.jmeter.control.LoopController;
import org.apache.jmeter.control.gui.LogicControllerGui;
import org.apache.jmeter.control.gui.LoopControlPanel;
import org.apache.jmeter.control.gui.TestPlanGui;
import org.apache.jmeter.protocol.http.control.Header;
import org.apache.jmeter.protocol.http.control.HeaderManager;
import org.apache.jmeter.protocol.http.control.gui.HttpTestSampleGui;
import org.apache.jmeter.protocol.http.gui.HeaderPanel;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerProxy;
import org.apache.jmeter.testelement.TestElement;
import org.apache.jmeter.testelement.TestPlan;
import org.apache.jmeter.threads.ThreadGroup;
import org.apache.jmeter.threads.gui.ThreadGroupGui;
import org.apache.jorphan.collections.HashTree;
import org.apache.jorphan.collections.ListedHashTree;

/** Builds a JMeter test plan tree from neutral request descriptions. */
public final class JmxBuilder {

    /** Neutral request model filled by the Postman / HAR converters. */
    public static final class Req {
        public String name = "request";
        public String method = "GET";
        public String url = "";
        public String body;                 // raw body (JSON, XML, text ...)
        public String contentType;          // used when body present and no explicit header
        public boolean multipart;           // form-data
        public final List<String[]> headers = new ArrayList<>();
        public final List<String[]> query = new ArrayList<>();
        public final List<String[]> form = new ArrayList<>();
    }

    private static final Pattern URL_RE = Pattern.compile(
            "^(?:([A-Za-z][A-Za-z0-9+.-]*)://)?([^/:?#]*)(?::([^/?#]*))?([^?#]*)(?:\\?([^#]*))?.*$");

    private final HashTree root = new ListedHashTree();
    private final Deque<HashTree> stack = new ArrayDeque<>();

    public JmxBuilder(String planName, Map<String, String> variables) {
        TestPlan plan = new TestPlan(planName);
        plan.setProperty(TestElement.TEST_CLASS, TestPlan.class.getName());
        plan.setProperty(TestElement.GUI_CLASS, TestPlanGui.class.getName());
        HashTree planTree = root.add(plan);

        if (variables != null && !variables.isEmpty()) {
            Arguments args = new Arguments();
            args.setName("User Defined Variables");
            args.setProperty(TestElement.TEST_CLASS, Arguments.class.getName());
            args.setProperty(TestElement.GUI_CLASS, ArgumentsPanel.class.getName());
            variables.forEach(args::addArgument);
            planTree.add(args);
        }

        LoopController loop = new LoopController();
        loop.setLoops(1);
        loop.setFirst(true);
        loop.setProperty(TestElement.TEST_CLASS, LoopController.class.getName());
        loop.setProperty(TestElement.GUI_CLASS, LoopControlPanel.class.getName());
        loop.initialize();

        ThreadGroup tg = new ThreadGroup();
        tg.setName("Thread Group");
        tg.setNumThreads(1);
        tg.setRampUp(1);
        tg.setSamplerController(loop);
        tg.setProperty(TestElement.TEST_CLASS, ThreadGroup.class.getName());
        tg.setProperty(TestElement.GUI_CLASS, ThreadGroupGui.class.getName());
        stack.push(planTree.add(tg));
    }

    public void pushFolder(String name) {
        GenericController c = new GenericController();
        c.setName(name);
        c.setProperty(TestElement.TEST_CLASS, GenericController.class.getName());
        c.setProperty(TestElement.GUI_CLASS, LogicControllerGui.class.getName());
        stack.push(stack.peek().add(c));
    }

    public void popFolder() {
        if (stack.size() > 1) {
            stack.pop();
        }
    }

    public void addRequest(Req r) {
        String proto = "", host = "", port = "", path = "", q = "";
        Matcher m = URL_RE.matcher(r.url == null ? "" : r.url);
        if (m.matches()) {
            proto = nz(m.group(1));
            host = nz(m.group(2));
            port = nz(m.group(3));
            path = nz(m.group(4));
            q = nz(m.group(5));
        }
        List<String[]> qs = r.query.isEmpty() ? parseQuery(q) : r.query;
        boolean hasBody = (r.body != null && !r.body.isEmpty()) || !r.form.isEmpty();

        HTTPSamplerProxy s = new HTTPSamplerProxy();
        s.setName(r.name);
        s.setProperty(TestElement.TEST_CLASS, HTTPSamplerProxy.class.getName());
        s.setProperty(TestElement.GUI_CLASS, HttpTestSampleGui.class.getName());
        if (!proto.isEmpty()) {
            s.setProtocol(proto);
        }
        s.setDomain(host);
        if (!port.isEmpty()) {
            s.setProperty(HTTPSamplerBase.PORT, port);
        }
        s.setMethod(r.method.toUpperCase());
        s.setFollowRedirects(true);
        s.setUseKeepAlive(true);

        if (path.isEmpty()) {
            path = "/";
        }
        if (hasBody) {
            // keep query in the path; body goes into the body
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
                    s.addArgument(kv[0], kv[1]);
                }
            }
        } else {
            for (String[] kv : qs) {
                s.addNonEncodedArgument(kv[0], kv[1], "=");
            }
        }
        s.setPath(path);

        List<String[]> headers = new ArrayList<>(r.headers);
        boolean hasCt = false;
        for (String[] h : headers) {
            if ("content-type".equalsIgnoreCase(h[0])) {
                hasCt = true;
            }
        }
        if (!hasCt && r.body != null && !r.body.isEmpty() && r.contentType != null) {
            headers.add(new String[] {"Content-Type", r.contentType});
        }

        HashTree samplerTree = stack.peek().add(s);
        if (!headers.isEmpty()) {
            HeaderManager hm = new HeaderManager();
            hm.setName("HTTP Header Manager");
            hm.setProperty(TestElement.TEST_CLASS, HeaderManager.class.getName());
            hm.setProperty(TestElement.GUI_CLASS, HeaderPanel.class.getName());
            for (String[] h : headers) {
                hm.add(new Header(h[0], h[1]));
            }
            samplerTree.add(hm);
        }
    }

    public HashTree build() {
        return root;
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

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
