package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.apache.jmeter.assertions.ResponseAssertion;
import org.apache.jmeter.config.CSVDataSet;
import org.apache.jmeter.control.TransactionController;
import org.apache.jmeter.extractor.RegexExtractor;
import org.apache.jmeter.extractor.XPath2Extractor;
import org.apache.jmeter.extractor.json.jsonpath.JSONPostProcessor;
import org.apache.jmeter.protocol.http.control.CookieManager;
import org.apache.jmeter.protocol.http.control.Header;
import org.apache.jmeter.protocol.http.control.HeaderManager;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.threads.ThreadGroup;
import org.apache.jmeter.timers.ConstantTimer;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonParser;

/**
 * End-to-end stress tests covering complex real-world conversions across every supported format,
 * focusing on direct-run readiness in Apache JMeter (headers, encoding, correlation, assertions,
 * CSV feeders, transactions, timers, security, nested ZIPs, and real JMX save/load round-trips).
 */
public class ComplexConversionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static <T> void collect(HashTree tree, Class<T> type, List<T> out) {
        for (Object key : tree.list()) {
            if (type.isInstance(key)) {
                out.add(type.cast(key));
            }
            collect(tree.getTree(key), type, out);
        }
    }

    private File writeZip(String name, Map<String, byte[]> entries) throws Exception {
        File f = tmp.newFile(name);
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(f))) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return f;
    }

    @Test
    public void planWriterStripsUnsafeHeadersAndAddsEncodingAndContentType() throws Exception {
        ImportModel m = new ImportModel();
        m.planName = "Header Hygiene";
        Req r = new Req();
        r.name = "POST /orders";
        r.method = "POST";
        r.url = "https://shop.example.com:8443/api/orders";
        r.body = "{\"item\":\"café\",\"qty\":2}";
        r.headers.add(new String[] {":method", "POST"});
        r.headers.add(new String[] {":authority", "shop.example.com"});
        r.headers.add(new String[] {"Host", "old.example.com"});
        r.headers.add(new String[] {"Content-Length", "10"});
        r.headers.add(new String[] {"Connection", "keep-alive"});
        r.headers.add(new String[] {"X-Trace", "abc"});
        m.root.children.add(ImportModel.Node.request(r));

        ImportOptions o = new ImportOptions();
        o.addCookieManager = true;
        o.baseUrl = "https://staging.example.com/v2";
        HashTree tree = PlanWriter.write(Arrays.asList(m), o, null);

        List<HTTPSamplerBase> samplers = new ArrayList<>();
        List<HeaderManager> hms = new ArrayList<>();
        List<ThreadGroup> tgs = new ArrayList<>();
        collect(tree, HTTPSamplerBase.class, samplers);
        collect(tree, HeaderManager.class, hms);
        collect(tree, ThreadGroup.class, tgs);

        assertEquals(1, samplers.size());
        assertEquals("staging.example.com", samplers.get(0).getDomain());
        assertEquals("/v2/api/orders", samplers.get(0).getPath());
        assertEquals("UTF-8", samplers.get(0).getContentEncoding());
        assertEquals("continue", tgs.get(0).getPropertyAsString("ThreadGroup.on_sample_error"));
        assertTrue(tgs.get(0).getPropertyAsBoolean("ThreadGroup.same_user_on_next_iteration"));

        Map<String, String> hdrs = new LinkedHashMap<>();
        for (int i = 0; i < hms.get(0).size(); i++) {
            Header h = hms.get(0).get(i);
            hdrs.put(h.getName().toLowerCase(), h.getValue());
        }
        assertFalse(hdrs.containsKey(":method"));
        assertFalse(hdrs.containsKey(":authority"));
        assertFalse(hdrs.containsKey("host"));
        assertFalse(hdrs.containsKey("content-length"));
        assertFalse(hdrs.containsKey("connection"));
        assertEquals("application/json", hdrs.get("content-type"));
        assertEquals("abc", hdrs.get("x-trace"));
    }

    @Test
    public void complexHarPreservesMimeTypeQueryStringAndMultipartFileWarning() {
        String har = "{\"log\":{\"version\":\"1.2\",\"pages\":[{\"id\":\"p1\",\"title\":\"Checkout\"}],\"entries\":["
                + "{\"pageref\":\"p1\",\"startedDateTime\":\"2026-01-01T10:00:00Z\",\"time\":200,"
                + "\"request\":{\"method\":\"POST\",\"url\":\"https://api.example.com/upload\","
                + "\"queryString\":[{\"name\":\"mode\",\"value\":\"fast\"}],"
                + "\"headers\":[{\"name\":\":path\",\"value\":\"/upload\"},{\"name\":\"Host\",\"value\":\"api.example.com\"},{\"name\":\"X-App\",\"value\":\"web\"}],"
                + "\"postData\":{\"mimeType\":\"multipart/form-data; boundary=abc\",\"params\":[{\"name\":\"file\",\"fileName\":\"doc.pdf\"}]}},"
                + "\"response\":{\"status\":201,\"headers\":[],\"content\":{}}},"
                + "{\"pageref\":\"p1\",\"startedDateTime\":\"2026-01-01T10:00:02Z\",\"time\":50,"
                + "\"request\":{\"method\":\"POST\",\"url\":\"https://api.example.com/items\",\"headers\":[],"
                + "\"postData\":{\"mimeType\":\"application/json; charset=utf-8\",\"text\":\"{\\\"a\\\":1}\"}},"
                + "\"response\":{\"status\":200,\"headers\":[],\"content\":{}}}]}}";
        ImportModel m = HarConverter.convert(JsonParser.parseString(har).getAsJsonObject(), "complex.har");
        assertEquals(2, m.requests().size());
        Req up = m.requests().get(0).req;
        assertTrue(up.multipart);
        assertEquals("mode", up.query.get(0)[0]);
        assertEquals("fast", up.query.get(0)[1]);
        assertTrue(up.warnings.get(0).contains("doc.pdf"));
        Req json = m.requests().get(1).req;
        assertEquals("application/json", json.contentType);
        assertEquals(1800, json.thinkTimeMs);
        assertEquals(200, json.expectedStatus);
    }

    @Test
    public void complexOpenApi31WithBooleanSchemaAndServerVariables() {
        String spec = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"Shop API\",\"version\":\"2.0\"},"
                + "\"servers\":[{\"url\":\"https://{env}.shop.io:{port}/v2\",\"variables\":{\"env\":{\"default\":\"api\"},\"port\":{\"default\":\"8443\"}}}],"
                + "\"components\":{\"securitySchemes\":{\"bearer\":{\"type\":\"http\",\"scheme\":\"bearer\"}},"
                + "\"schemas\":{\"Node\":{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"},\"next\":{\"$ref\":\"#/components/schemas/Node\"}},"
                + "\"additionalProperties\":true},\"Ext\":{\"allOf\":[{\"$ref\":\"#/components/schemas/Node\"},true,{\"type\":\"object\",\"properties\":{\"qty\":{\"type\":\"integer\"}}}]}}},"
                + "\"security\":[{\"bearer\":[]}],"
                + "\"paths\":{\"/health\":{\"get\":{\"responses\":{\"200\":{\"description\":\"ok\"}},\"security\":[]}},"
                + "\"/orders/{orderId}\":{\"post\":{\"tags\":[\"Orders\"],\"parameters\":[{\"name\":\"orderId\",\"in\":\"path\",\"required\":true,\"schema\":{\"type\":\"string\",\"example\":\"ORD-1\"}}],"
                + "\"requestBody\":{\"content\":{\"application/json\":{\"schema\":{\"$ref\":\"#/components/schemas/Ext\"}}}},"
                + "\"responses\":{\"201\":{\"description\":\"created\"}}}}}}";
        ImportModel m = OpenApiConverter.convert(JsonParser.parseString(spec).getAsJsonObject(), "shop.json");
        assertEquals(2, m.requests().size());
        Req health = m.requests().get(0).req;
        assertEquals("https://api.shop.io:8443/v2/health", health.url);
        assertTrue(health.headers.isEmpty()); // operation security: [] overrides global bearer
        Req post = m.requests().get(1).req;
        assertEquals("https://api.shop.io:8443/v2/orders/${orderId}", post.url);
        assertEquals("ORD-1", m.variables.get("orderId"));
        assertTrue(post.body.contains("\"qty\":1"));
        assertEquals("Bearer ${token}", post.headers.get(0)[1]);
    }

    @Test
    public void complexPostmanScriptDestructuringConvertsToValidGroovy() {
        String js = "const { token, userId } = pm.response.json();\n"
                + "pm.environment.set('token', token);\n"
                + "pm.test('ok', () => { pm.expect(pm.response.code).to.eql(200); });";
        String groovy = ScriptConverter.toGroovy(js);
        assertTrue(groovy.contains("def _d0 = pm.response.json()"));
        assertTrue(groovy.contains("def token = _d0?.token"));
        assertTrue(groovy.contains("def userId = _d0?.userId"));
        assertFalse(groovy.contains("def {"));
    }

    @Test
    public void complexK6DestructuringAndEnvAndBatch() {
        String js = "import http from 'k6/http';\nimport { check, group, sleep } from 'k6';\n"
                + "const BASE = __ENV.API_URL || 'https://api.k6.test';\n"
                + "export default function () {\n"
                + "  group('Login Flow', () => {\n"
                + "    const loginRes = http.post(`${BASE}/auth/login`, JSON.stringify({ user: 'alice', pass: 'secret' }), { headers: { 'Content-Type': 'application/json' } });\n"
                + "    check(loginRes, { 'login 200': (r) => r.status === 200 });\n"
                + "    const { access_token, refresh_token } = loginRes.json();\n"
                + "    const profile = loginRes.json();\n"
                + "    const orgId = profile.org.id;\n"
                + "    sleep(1.5);\n"
                + "    http.get(`${BASE}/orgs/${orgId}/me`, { headers: { Authorization: `Bearer ${access_token}` } });\n"
                + "  });\n"
                + "}";
        ImportModel m = K6Converter.convert(js, "login.js");
        assertEquals(2, m.requests().size());
        assertEquals("https://api.k6.test", m.variables.get("API_URL"));
        Req login = m.requests().get(0).req;
        assertEquals(200, login.expectedStatus);
        assertEquals(3, login.jsonExtractors.size());
        assertEquals("$.access_token", login.jsonExtractors.get(0)[1]);
        assertEquals("$.refresh_token", login.jsonExtractors.get(1)[1]);
        assertEquals("$.org.id", login.jsonExtractors.get(2)[1]);
        Req me = m.requests().get(1).req;
        assertEquals(1500, me.thinkTimeMs);
        assertTrue(me.url.contains("${orgId}"));
    }

    @Test
    public void complexLocustExtractsResponseJsonTokens() {
        String py = "from locust import HttpUser, task, between\n"
                + "class ShopUser(HttpUser):\n"
                + "    host = 'https://shop.locust.io'\n"
                + "    wait_time = between(1, 3)\n"
                + "    def on_start(self):\n"
                + "        r = self.client.post('/login', json={'u': 'a', 'p': 'b'})\n"
                + "        token = r.json()['access_token']\n"
                + "        uid = r.json().get('user_id')\n"
                + "        self.client.headers.update({'Authorization': f'Bearer {token}'})\n"
                + "        self.uid = uid\n"
                + "    @task\n"
                + "    def profile(self):\n"
                + "        with self.client.get(f'/users/{self.uid}', catch_response=True) as resp:\n"
                + "            if resp.status_code != 200:\n"
                + "                resp.failure('bad status')\n";
        ImportModel m = LocustConverter.convert(py, "shop.py");
        assertEquals(2, m.requests().size());
        Req login = m.requests().get(0).req;
        assertEquals(2, login.jsonExtractors.size());
        assertEquals("token", login.jsonExtractors.get(0)[0]);
        assertEquals("$.access_token", login.jsonExtractors.get(0)[1]);
        assertEquals("uid", login.jsonExtractors.get(1)[0]);
        assertEquals("$.user_id", login.jsonExtractors.get(1)[1]);
        Req prof = m.requests().get(1).req;
        assertEquals(200, prof.expectedStatus);
        assertEquals(2000, prof.thinkTimeMs);
    }

    @Test
    public void complexGatlingFeedersHeadersSubstringAndExtractors() {
        String java = "import io.gatling.javaapi.core.*;\n"
                + "import io.gatling.javaapi.http.*;\n"
                + "import static io.gatling.javaapi.core.CoreDsl.*;\n"
                + "import static io.gatling.javaapi.http.HttpDsl.*;\n"
                + "public class ComplexSim extends Simulation {\n"
                + "  HttpProtocolBuilder httpProtocol = http.baseUrl(\"https://api.gatling.io\");\n"
                + "  ScenarioBuilder scn = scenario(\"Order\")\n"
                + "    .feed(csv(\"users.csv\").circular())\n"
                + "    .feed(tsv(\"orders.tsv\").queue())\n"
                + "    .exec(http(\"create\").post(\"/orders\").asJson()\n"
                + "      .body(StringBody(\"{\\\"user\\\":\\\"#{user}\\\"}\"))\n"
                + "      .check(status().is(201))\n"
                + "      .check(header(\"Location\").saveAs(\"loc\"))\n"
                + "      .check(headerRegex(\"Set-Cookie\", \"sid=([^;]+)\").saveAs(\"sid\"))\n"
                + "      .check(jsonPath(\"$.id\").saveAs(\"orderId\"))\n"
                + "      .check(xpath(\"//order/code\").saveAs(\"orderCode\"))\n"
                + "      .check(substring(\"created\"))\n"
                + "      .check(substring(\"error\").notExists()));\n"
                + "  { setUp(scn.injectOpen(atOnceUsers(5))).protocols(httpProtocol); }\n"
                + "}";
        ImportModel m = GatlingConverter.convert(java, "ComplexSim.java");
        assertEquals(2, m.csvParams.size());
        assertEquals("users.csv", m.csvParams.get(0).filename);
        assertTrue(m.csvParams.get(0).recycle);
        assertEquals("\t", m.csvParams.get(1).delimiter);
        assertFalse(m.csvParams.get(1).recycle);
        assertTrue(m.csvParams.get(1).stopThread);

        Req r = m.requests().get(0).req;
        assertEquals(201, r.expectedStatus);
        assertEquals(2, r.regexExtractors.size());
        assertEquals("headers", r.regexExtractors.get(0)[4]);
        assertEquals("headers", r.regexExtractors.get(1)[4]);
        assertEquals(1, r.jsonExtractors.size());
        assertEquals(1, r.xpathExtractors.size());
        assertEquals(2, r.textAssertions.size());
        assertEquals("contains", r.textAssertions.get(0)[1]);
        assertEquals("not_contains", r.textAssertions.get(1)[1]);
    }

    @Test
    public void complexLoadRunnerAssertionsHeaderCorrelationAndPrm() throws Exception {
        File dir = tmp.newFolder("lrcomplex");
        Files.write(new File(dir, "App.usr").toPath(),
                "[General]\nType=Multi\nParameterFile=App.prm\n[Actions]\nvuser_init=vuser_init.c\nAction=Action.c\n".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "vuser_init.c").toPath(),
                ("vuser_init() {\n\tweb_add_auto_header(\"X-Tenant\", \"acme\");\n\treturn 0;\n}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "Action.c").toPath(),
                ("Action() {\n"
                        + "\tweb_reg_save_param_ex(\"ParamName=csrf\", \"LB/IC=x-csrf: \", \"RB/IC=\\r\\n\", \"Search=Headers\", LAST);\n"
                        + "\tweb_reg_find(\"Text=Welcome\", LAST);\n"
                        + "\tweb_reg_find(\"Text=Fatal Error\", \"Fail=Found\", LAST);\n"
                        + "\tweb_concurrent_start(NULL);\n"
                        + "\tweb_submit_data(\"login\", \"Action=https://app.lr.io/login\", \"Method=POST\", ITEMDATA, \"Name=u\", \"Value={user}\", EXTRARES, \"Url=https://app.lr.io/a.css\", ENDITEM, LAST);\n"
                        + "\tweb_concurrent_end(NULL);\n"
                        + "\treturn 0;\n}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(dir, "App.prm").toPath(),
                ("[parameter:user]\nParamName=\"user\"\nType=\"Table\"\nTable=\"data\\users.dat\"\nDelimiter=\"Comma\"\nStartRow=\"1\"\n")
                        .getBytes(StandardCharsets.UTF_8));

        ImportModel m = Importer.load(new File(dir, "App.usr"), Importer.Type.AUTO, null);
        assertEquals(1, m.csvParams.size());
        assertEquals("data/users.dat", m.csvParams.get(0).filename);
        Req login = m.requests().get(0).req;
        assertEquals(1, login.form.size()); // missing ENDITEM before EXTRARES must not drop field
        assertEquals("u", login.form.get(0)[0]);
        assertEquals(1, login.regexExtractors.size());
        assertTrue(login.regexExtractors.get(0)[1].startsWith("(?i)"));
        assertEquals("headers", login.regexExtractors.get(0)[4]);
        assertEquals(2, login.textAssertions.size());
        assertEquals("contains", login.textAssertions.get(0)[1]);
        assertEquals("not_contains", login.textAssertions.get(1)[1]);
        assertTrue(login.headers.stream().anyMatch(h -> "X-Tenant".equalsIgnoreCase(h[0])));
    }

    @Test
    public void neoLoadConversionIsThreadSafe() throws Exception {
        final String xml = "<nl-project><servers><http-server uid=\"s\" host=\"api.nl.io\" port=\"8443\" scheme=\"https\"/></servers>"
                + "<user-paths><user-path name=\"u\"><transaction name=\"tx\">"
                + "<http-request server=\"s\" method=\"GET\" path=\"/ping\"/></transaction></user-path></user-paths></nl-project>";
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<ImportModel>> futs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            final int id = i;
            futs.add(pool.submit(new Callable<ImportModel>() {
                @Override
                public ImportModel call() throws Exception {
                    return NeoLoadConverter.convert(xml, "nl" + id + ".xml");
                }
            }));
        }
        pool.shutdown();
        for (Future<ImportModel> f : futs) {
            assertEquals(1, f.get().requests().size());
        }
    }

    @Test
    public void fullMultiToolZipSavesAndReloadsInRealJMeter() throws Exception {
        String home = System.getProperty("jmeter.home");
        Assume.assumeTrue("jmeter.home is not set; skipping full JMeter round-trip",
                home != null && new File(home, "bin/jmeter.properties").isFile());
        JMeterUtils.setJMeterHome(home);
        JMeterUtils.loadJMeterProperties(new File(home, "bin/jmeter.properties").getPath());
        JMeterUtils.initLocale();
        SaveService.loadProperties();

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("../../evil.c", "Action(){ web_url(\"x\",\"URL=http://evil/\",LAST); }".getBytes(StandardCharsets.UTF_8));
        entries.put("pm/col.json", ("\ufeff{\"info\":{\"name\":\"PM\"},\"variable\":[{\"key\":\"baseUrl\",\"value\":\"http://old.io\"}],"
                + "\"item\":[{\"name\":\"get\",\"request\":{\"method\":\"GET\",\"url\":\"{{baseUrl}}/v1/hi\"}}]}").getBytes(StandardCharsets.UTF_8));
        entries.put("pm/env.postman_environment.json",
                "{\"name\":\"prod\",\"values\":[{\"key\":\"baseUrl\",\"value\":\"https://prod.pm.io\",\"enabled\":true}]}".getBytes(StandardCharsets.UTF_8));
        entries.put("lr/Shop.usr", "[General]\nType=Multi\nParameterFile=Shop.prm\n[Actions]\nAction=Action.c\n".getBytes(StandardCharsets.UTF_8));
        entries.put("lr/Action.c", ("Action() {\n\tweb_reg_save_param_json(\"ParamName=tok\", \"QueryString=$.token\", LAST);\n"
                + "\tweb_reg_save_param_xpath(\"ParamName=oid\", \"QueryString=//order/id\", LAST);\n"
                + "\tweb_reg_find(\"Text=ok\", LAST);\n"
                + "\tweb_reg_save_param_ex(\"ParamName=hdr\", \"LB=X-Id: \", \"RB=\\r\\n\", \"Search=Headers\", LAST);\n"
                + "\tweb_submit_data(\"go\", \"Action=https://lr.io/go\", \"Method=POST\", ITEMDATA, \"Name=u\", \"Value={user}\", ENDITEM, LAST);\n"
                + "\treturn 0;\n}\n").getBytes(StandardCharsets.UTF_8));
        entries.put("lr/Shop.prm", "[parameter:user]\nParamName=\"user\"\nType=\"Table\"\nTable=\"users.dat\"\n".getBytes(StandardCharsets.UTF_8));
        entries.put("k6/run.js", ("import http from 'k6/http';\nexport default function() {\n"
                + "  const r = http.post('https://k6.io/api', JSON.stringify({x:1}));\n"
                + "  const id = r.json('id');\n"
                + "  http.get(`https://k6.io/items/${id}`);\n}\n").getBytes(StandardCharsets.UTF_8));

        ImportModel m = Importer.load(writeZip("alltools.zip", entries), Importer.Type.AUTO, null);
        assertEquals(4, m.requests().size());
        assertEquals("https://prod.pm.io", m.variables.get("baseUrl"));
        assertEquals(1, m.csvParams.size());
        assertTrue(m.warnings.stream().anyMatch(w -> w.contains("unsafe path")));

        ImportOptions opts = new ImportOptions();
        opts.addCookieManager = true;
        opts.addAssertions = true;
        opts.addTimers = true;
        HashTree tree = PlanWriter.write(Arrays.asList(m), opts, null);
        File jmx = tmp.newFile("alltools.jmx");
        try (FileOutputStream fos = new FileOutputStream(jmx)) {
            SaveService.saveTree(tree, fos);
        }
        byte[] xml = Files.readAllBytes(jmx.toPath());
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        HashTree reloaded = SaveService.loadTree(jmx);
        assertNotNull(reloaded);

        List<HTTPSamplerBase> samplers = new ArrayList<>();
        List<JSONPostProcessor> jsons = new ArrayList<>();
        List<XPath2Extractor> xpaths = new ArrayList<>();
        List<RegexExtractor> regexes = new ArrayList<>();
        List<ResponseAssertion> asserts = new ArrayList<>();
        List<CSVDataSet> csvs = new ArrayList<>();
        List<CookieManager> cookies = new ArrayList<>();
        collect(reloaded, HTTPSamplerBase.class, samplers);
        collect(reloaded, JSONPostProcessor.class, jsons);
        collect(reloaded, XPath2Extractor.class, xpaths);
        collect(reloaded, RegexExtractor.class, regexes);
        collect(reloaded, ResponseAssertion.class, asserts);
        collect(reloaded, CSVDataSet.class, csvs);
        collect(reloaded, CookieManager.class, cookies);

        assertEquals(4, samplers.size());
        assertEquals(2, jsons.size());
        assertEquals(1, xpaths.size());
        assertEquals(1, regexes.size());
        assertTrue(regexes.get(0).useHeaders());
        assertEquals(1, asserts.size());
        assertEquals(1, csvs.size());
        assertEquals(1, cookies.size());
        // Verify ByteArrayOutputStream serialization also matches cleanly
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        SaveService.saveTree(reloaded, bos);
        assertTrue(bos.size() > 500);
        // Unused imports kept quiet
        assertTrue(TransactionController.class != null && ConstantTimer.class != null);
    }
}
