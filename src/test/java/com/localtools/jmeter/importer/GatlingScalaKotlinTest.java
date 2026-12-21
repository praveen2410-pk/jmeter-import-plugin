package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;

import org.junit.Test;

public class GatlingScalaKotlinTest {

    private static File res(String name) throws Exception {
        return new File(GatlingScalaKotlinTest.class.getResource("/gatling/" + name).toURI());
    }

    private static String header(Req r, String name) {
        for (String[] h : r.headers) {
            if (h[0].equalsIgnoreCase(name)) {
                return h[1];
            }
        }
        return null;
    }

    private static final String SCALA_HEAD = "import io.gatling.core.Predef._\nimport io.gatling.http.Predef._\n"
            + "import scala.concurrent.duration._\nclass S extends Simulation {\n  val p = http.baseUrl(\"https://api.example.com\")\n";

    private static ImportModel scala(String body) {
        return GatlingConverter.convert(SCALA_HEAD + body + "\n}\n", "S.scala");
    }

    private static final String KT_HEAD = "import io.gatling.javaapi.core.CoreDsl.*\nimport io.gatling.javaapi.http.HttpDsl.*\n"
            + "class S : Simulation() {\n  private val p = http.baseUrl(\"https://api.example.com\")\n";

    private static ImportModel kotlin(String body) {
        return GatlingConverter.convert(KT_HEAD + body + "\n}\n", "S.kt");
    }

    @Test
    public void scalaSpecExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.scala"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.GATLING, m.type);
        Req r = m.requests().get(0).req;
        assertEquals("https", r.parts()[0]);
        assertEquals("api.example.com", r.parts()[1]);
        assertEquals("/v1/users", r.parts()[3]);
        assertEquals("POST", r.method);
        assertEquals("Bearer abc123", header(r, "Authorization"));
        assertEquals("{\"name\":\"John\",\"age\":30}", r.body);
    }

    @Test
    public void kotlinSpecExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.kt"), Importer.Type.AUTO, null);
        Req r = m.requests().get(0).req;
        assertEquals("https://api.example.com/v1/users", r.url);
        assertEquals("POST", r.method);
        assertEquals("application/json", header(r, "Content-Type"));
        assertEquals("{\"name\":\"John\",\"age\":30}", r.body);
    }

    @Test
    public void scalaFeatureRichSample() throws Exception {
        ImportModel m = Importer.load(res("full_featured.scala"), Importer.Type.GATLING, null);
        List<ImportModel.Node> r = m.requests();
        assertEquals(10, r.size());
        assertEquals("https://api.shop.io/orders", r.get(3).req.url);            // s"$apiBase/orders"
        assertEquals("/orders/${orderId}", r.get(4).req.parts()[3]);
        assertEquals("application/json", header(r.get(4).req, "Content-Type"));  // .asJson without parentheses
        assertEquals(500, r.get(4).req.thinkTimeMs);                             // 500.milliseconds
        assertTrue(r.get(3).req.body.contains("\"user\": \"${username}\""));     // stripMargin + #{username}
        assertEquals("X-Trace", r.get(3).req.headers.get(r.get(3).req.headers.size() - 1)[0]);
        assertEquals(200, r.get(1).req.expectedStatus);                          // status.is(200) without parentheses
        assertFalse(m.warnings.isEmpty());                                       // exec { session => ... }, setUp load profile
        assertEquals("https://www.shop.io/admin", r.get(9).req.url);             // doIf("#{admin}") { ... }
        assertFalse(r.get(9).req.warnings.isEmpty());
    }

    @Test
    public void scalaBlocksCurriedBodiesAndTuples() {
        ImportModel m = scala("  val s = scenario(\"s\")\n"
                + "    .repeat(3) { exec(http(\"r\").get(\"/r\")) }\n"
                + "    .group(\"g\") { exec(http(\"a\").get(\"/a\")).pause(1).exec(http(\"b\").get(\"/b\")) }\n"
                + "    .doIf(\"#{x}\")(exec(http(\"c\").get(\"/c\")))\n"
                + "    .exec(http(\"h\").get(\"/h\").headers(Map(\"A\" -> \"1\", \"B\" -> \"2\")))\n"
                + "  setUp(s.inject(atOnceUsers(1))).protocols(p)");
        List<ImportModel.Node> r = m.requests();
        assertEquals(7, r.size());                                    // repeat(3) is unrolled
        assertEquals("https://api.example.com/c", r.get(5).req.url);
        Req h = r.get(6).req;
        assertEquals("1", header(h, "A"));
        assertEquals("2", header(h, "B"));
        assertEquals(1000, r.get(4).req.thinkTimeMs);
    }

    @Test
    public void scalaStringInterpolationAndSessionExpressions() {
        ImportModel m = scala("  val base = \"/v2\"\n"
                + "  val s = scenario(\"s\").exec(http(\"x\").get(s\"$base/users/${1 + 1}\"))\n"
                + "    .exec(http(\"y\").get(session => \"/u/\" + session(\"uid\").as[String]))\n"
                + "  setUp(s.inject(atOnceUsers(1))).protocols(p)");
        assertEquals("https://api.example.com/u/${uid}", m.requests().get(1).req.url);
        assertTrue(m.requests().get(0).req.url.startsWith("https://api.example.com/v2/users/"));
    }

    @Test
    public void kotlinFeatureRichSample() throws Exception {
        ImportModel m = Importer.load(res("full_featured.kt"), Importer.Type.GATLING, null);
        List<ImportModel.Node> r = m.requests();
        assertEquals(4, r.size());
        assertEquals("https://api.shop.io/orders", r.get(2).req.url);            // "$apiBase/orders" template
        assertEquals("{\n  \"user\": \"${username}\"\n}", r.get(2).req.body);    // trimIndent + #{username}
        assertEquals("application/json", header(r.get(2).req, "Content-Type"));  // mapOf("..." to "...")
        assertEquals(250, r.get(3).req.thinkTimeMs);
        assertEquals("qa", header(r.get(0).req, "X-Env"));
        assertEquals(200, r.get(1).req.expectedStatus);
    }

    @Test
    public void kotlinLambdaIsReportedAsCustomCode() {
        ImportModel m = kotlin("  private val s = scenario(\"s\").exec { session -> session.set(\"x\", 1) }\n"
                + "    .exec(http(\"a\").get(\"/a\"))\n  init { setUp(s.injectOpen(atOnceUsers(1))).protocols(p) }");
        assertEquals(1, m.requests().size());
        boolean custom = false;
        for (String w : m.warnings) {
            custom |= w.contains("Custom code");
        }
        assertTrue(custom);
    }

    @Test
    public void malformedScalaDoesNotCrash() {
        ImportModel m = scala("  val bad = scenario(\"b\").exec(http(\"x\").get(\"/x\" ((( \n"
                + "  val ok = scenario(\"o\").exec(http(\"y\").get(\"/y\"))\n  setUp(ok.inject(atOnceUsers(1))).protocols(p)");
        assertTrue(m.requests().size() >= 1);
    }

    @Test
    public void scalaAndKotlinAreDetectedByContent() throws Exception {
        assertEquals(Importer.Type.GATLING, SourceDetector.detectScript("A.scala", "import io.gatling.core.Predef._"));
        assertEquals(Importer.Type.GATLING, SourceDetector.detectScript("A.kt", "import io.gatling.javaapi.core.*"));
        assertNull(SourceDetector.detectScript("A.kt", "fun main() { println(1) }"));
    }
}
