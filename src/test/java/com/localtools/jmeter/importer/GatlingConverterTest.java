package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GatlingConverterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String HEAD = "import static io.gatling.javaapi.core.CoreDsl.*;\nimport static io.gatling.javaapi.http.HttpDsl.*;\n"
            + "import io.gatling.javaapi.core.*;\nimport io.gatling.javaapi.http.*;\nimport java.time.Duration;\nimport java.util.Map;\n"
            + "public class S extends Simulation {\n";

    private static ImportModel conv(String members) {
        return GatlingConverter.convert(HEAD + members + "\n}\n", "S.java");
    }

    private static ImportModel withBase(String scenarioBody) {
        return conv("HttpProtocolBuilder p = http.baseUrl(\"https://api.example.com\");\n"
                + "ScenarioBuilder scn = scenario(\"s\")" + scenarioBody + ";\n{ setUp(scn.injectOpen(atOnceUsers(1))).protocols(p); }");
    }

    private static Req first(ImportModel m) {
        assertFalse("no requests found", m.requests().isEmpty());
        return m.requests().get(0).req;
    }

    private static String header(Req r, String name) {
        for (String[] h : r.headers) {
            if (h[0].equalsIgnoreCase(name)) {
                return h[1];
            }
        }
        return null;
    }

    private static File res(String name) throws Exception {
        return new File(GatlingConverterTest.class.getResource("/gatling/" + name).toURI());
    }

    @Test
    public void specExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.java"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.GATLING, m.type);
        Req r = first(m);
        String[] p = r.parts();
        assertEquals("https", p[0]);
        assertEquals("api.example.com", p[1]);
        assertEquals("/v1/users", p[3]);
        assertEquals("POST", r.method);
        assertEquals("application/json", header(r, "Content-Type"));
        assertEquals("Bearer abc123", header(r, "Authorization"));
        assertEquals("{\"name\":\"John\",\"age\":30}", r.body);
    }

    @Test
    public void simpleGetAndQueryParams() {
        Req r = first(withBase(".exec(http(\"g\").get(\"/items?x=1\").queryParam(\"q\", \"a b\").queryParam(\"n\", \"#{n}\"))"));
        assertEquals("https://api.example.com/items", r.url);
        assertEquals(3, r.query.size());
        assertEquals("a%20b", r.query.get(1)[1]);
        assertEquals("${n}", r.query.get(2)[1]);
    }

    @Test
    public void allMethodsKeepTheirVerb() {
        ImportModel m = withBase(".exec(http(\"a\").put(\"/a\").body(StringBody(\"x\")))"
                + ".exec(http(\"b\").patch(\"/b\"))"
                + ".exec(http(\"c\").delete(\"/c\").header(\"Authorization\", \"Bearer t\"))"
                + ".exec(http(\"d\").head(\"/d\")).exec(http(\"e\").options(\"/e\"))"
                + ".exec(http(\"f\").httpRequest(\"PATCH\", \"/f\"))");
        List<ImportModel.Node> r = m.requests();
        assertEquals(6, r.size());
        assertEquals("PUT", r.get(0).req.method);
        assertEquals("x", r.get(0).req.body);
        assertEquals("PATCH", r.get(1).req.method);
        assertEquals("DELETE", r.get(2).req.method);
        assertEquals("Bearer t", header(r.get(2).req, "Authorization"));
        assertEquals("HEAD", r.get(3).req.method);
        assertEquals("OPTIONS", r.get(4).req.method);
        assertEquals("PATCH", r.get(5).req.method);
    }

    @Test
    public void protocolHeadersAndBasicAuthAreApplied() {
        ImportModel m = conv("HttpProtocolBuilder p = http.baseUrl(\"https://h.io\").acceptHeader(\"application/json\")"
                + ".userAgentHeader(\"gatling\").basicAuth(\"u\", \"p\");\n"
                + "ScenarioBuilder scn = scenario(\"s\").exec(http(\"g\").get(\"/x\").header(\"Accept\", \"text/plain\"));");
        Req r = first(m);
        assertEquals("text/plain", header(r, "Accept"));             // request level wins
        assertEquals("gatling", header(r, "User-Agent"));
        assertEquals("Basic dTpw", header(r, "Authorization"));
    }

    @Test
    public void formParamsAndMultilineTextBlockBody() {
        ImportModel m = withBase(".exec(http(\"f\").post(\"/login\").formParam(\"user\", \"bob\").formParam(\"pw\", \"x y\"))"
                + ".exec(http(\"j\").post(\"/j\").asJson().body(StringBody(\"\"\"\n    {\n      \"id\": #{id}\n    }\n    \"\"\")))");
        Req f = m.requests().get(0).req;
        assertEquals(2, f.form.size());
        assertNull(f.body);
        Req j = m.requests().get(1).req;
        assertEquals("{\n  \"id\": ${id}\n}\n", j.body);
        assertEquals("application/json", header(j, "Content-Type"));
    }

    @Test
    public void sessionExpressionsBecomeVariables() {
        Req r = first(withBase(".exec(http(\"d\").get(session -> \"/users/\" + session.getString(\"uid\")))"));
        assertEquals("https://api.example.com/users/${uid}", r.url);
    }

    @Test
    public void multipleHostsAndNamedChains() {
        ImportModel m = conv("HttpProtocolBuilder p = http.baseUrl(\"https://one.io\");\n"
                + "ChainBuilder c = exec(http(\"a\").get(\"/a\")).exec(http(\"b\").get(\"http://two.io:8080/b\"));\n"
                + "ScenarioBuilder scn = scenario(\"s\").exec(c).exec(c);\n{ setUp(scn.injectOpen(atOnceUsers(1))).protocols(p); }");
        assertEquals(4, m.requests().size());
        assertEquals(2, m.hosts().size());
        assertEquals("8080", m.requests().get(1).req.parts()[2]);
    }

    @Test
    public void pauseGroupRepeatAndStatusCheck() {
        ImportModel m = withBase(".exec(http(\"a\").get(\"/a\").check(status().is(201)))"
                + ".pause(1, 3).group(\"g\").on(exec(http(\"b\").get(\"/b\")).pause(Duration.ofMillis(250)))"
                + ".repeat(2).on(exec(http(\"c\").get(\"/c\")))");
        assertEquals(201, m.requests().get(0).req.expectedStatus);
        assertTrue(m.root.children.get(0).children.get(1).page);
        assertEquals(2000, m.requests().get(1).req.thinkTimeMs);
        assertEquals(250, m.requests().get(2).req.thinkTimeMs);
        assertEquals(4, m.requests().size());
    }

    @Test
    public void jsonXpathAndRegexChecksBecomeExtractors() {
        ImportModel m = withBase(".exec(http(\"a\").get(\"/a\")"
                + ".check(jsonPath(\"$.id\").find(1).saveAs(\"id\"))"
                + ".check(xpath(\"//user/name\").saveAs(\"name\"))"
                + ".check(regex(\"tok=([^&]+)\").findAll().saveAs(\"tok\")))");
        Req r = m.requests().get(0).req;
        assertEquals(1, r.jsonExtractors.size());
        assertEquals("id", r.jsonExtractors.get(0)[0]);
        assertEquals("$.id", r.jsonExtractors.get(0)[1]);
        assertEquals("2", r.jsonExtractors.get(0)[3]);
        assertEquals(1, r.xpathExtractors.size());
        assertEquals("name", r.xpathExtractors.get(0)[0]);
        assertEquals("//user/name", r.xpathExtractors.get(0)[1]);
        assertEquals(1, r.regexExtractors.size());
        assertEquals("tok", r.regexExtractors.get(0)[0]);
        assertEquals("-1", r.regexExtractors.get(0)[3]);
    }

    @Test
    public void unsupportedCustomCodeIsReportedNotSilentlyDropped() {
        ImportModel m = withBase(".exec(session -> session.set(\"x\", 1)).exec(http(\"a\").get(\"/a\").check(css(\"a.link\").saveAs(\"href\")))");
        assertEquals(1, m.requests().size());
        assertFalse(m.warnings.isEmpty());
        assertFalse(m.requests().get(0).req.warnings.isEmpty());
    }

    @Test
    public void inlineScenarioInSetUp() {
        ImportModel m = conv("HttpProtocolBuilder p = http.baseUrl(\"https://a.io\");\n"
                + "{ setUp(scenario(\"inline\").exec(http(\"x\").get(\"/x\")).injectOpen(atOnceUsers(1))).protocols(p); }");
        assertEquals("https://a.io/x", first(m).url);
    }

    @Test
    public void malformedSourceDoesNotCrash() {
        ImportModel m = conv("HttpProtocolBuilder p = http.baseUrl(\"https://a.io\");\n"
                + "ScenarioBuilder broken = scenario(\"b\").exec(http(\"x\").get(\"/x\");;; ((\n"
                + "ScenarioBuilder ok = scenario(\"o\").exec(http(\"y\").get(\"/y\"));");
        assertTrue(m.requests().size() >= 1);
    }

    @Test
    public void featureRichSample() throws Exception {
        ImportModel m = Importer.load(res("full_featured.java"), Importer.Type.GATLING, null);
        assertEquals(10, m.requests().size());
        assertEquals("https://api.shop.io/orders", m.requests().get(3).req.url);
    }

    @Test
    public void detectionRejectsOtherJava() throws Exception {
        File other = tmp.newFile("Other.java");
        Files.write(other.toPath(), "public class A { }".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(other, Importer.Type.AUTO, null);
            fail("plain java must be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("not recognised"));
        }
    }
}
