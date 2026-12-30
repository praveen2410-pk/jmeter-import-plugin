package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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

public class K6ConverterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String HEAD = "import http from 'k6/http';\nimport { check, group, sleep } from 'k6';\n";

    private static ImportModel conv(String body) {
        return K6Converter.convert(HEAD + body, "t.js");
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
        return new File(K6ConverterTest.class.getResource("/k6/" + name).toURI());
    }

    @Test
    public void specExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.js"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.K6, m.type);
        Req r = first(m);
        String[] p = r.parts();
        assertEquals("https", p[0]);
        assertEquals("api.example.com", p[1]);
        assertEquals("/v1/users", p[3]);
        assertEquals("POST", r.method);
        assertEquals("application/json", header(r, "Content-Type"));
        assertEquals("Bearer abc123", header(r, "Authorization"));
        assertEquals("{\"name\":\"John\",\"age\":30}", r.body);
        assertTrue(r.warnings.isEmpty());
    }

    @Test
    public void simpleGetWithQuery() {
        Req r = first(conv("export default function () { http.get('https://a.example.com/items?page=2&sort=name%20x'); }"));
        assertEquals("GET", r.method);
        assertEquals("https://a.example.com/items", r.url);
        assertEquals(2, r.query.size());
        assertEquals("sort", r.query.get(1)[0]);
        assertEquals("name%20x", r.query.get(1)[1]);
    }

    @Test
    public void putPatchDeleteKeepTheirMethods() {
        ImportModel m = conv("export default function () {\n"
                + " http.put('https://h.io/a', '{\"x\":1}');\n http.patch('https://h.io/b', 'p');\n"
                + " http.del('https://h.io/c', null, { headers: { Authorization: 'Bearer t' } });\n"
                + " http.head('https://h.io/d');\n http.options('https://h.io/e');\n"
                + " http.request('PATCH', 'https://h.io/f', 'q');\n}");
        List<ImportModel.Node> r = m.requests();
        assertEquals(6, r.size());
        assertEquals("PUT", r.get(0).req.method);
        assertEquals("PATCH", r.get(1).req.method);
        assertEquals("DELETE", r.get(2).req.method);
        assertEquals("Bearer t", header(r.get(2).req, "Authorization"));
        assertEquals("HEAD", r.get(3).req.method);
        assertEquals("OPTIONS", r.get(4).req.method);
        assertEquals("PATCH", r.get(5).req.method);
        assertEquals("q", r.get(5).req.body);
    }

    @Test
    public void multipleHostsStaySeparate() {
        ImportModel m = conv("export default function () { http.get('https://one.io/a'); http.get('http://two.io:8080/b'); }");
        assertEquals(2, m.hosts().size());
        assertEquals("8080", m.requests().get(1).req.parts()[2]);
        assertEquals("http", m.requests().get(1).req.parts()[0]);
    }

    @Test
    public void constantsTemplatesAndVariables() {
        ImportModel m = conv("const BASE = 'https://api.io';\nconst id = 42;\n"
                + "export default function () { http.get(`${BASE}/users/${id}/profile`); }");
        assertEquals("https://api.io/users/42/profile", first(m).url);
        assertTrue(first(m).warnings.isEmpty());
    }

    @Test
    public void envVariableWithDefaultBecomesUserVariable() {
        ImportModel m = conv("const B = __ENV.BASE_URL || 'https://test.k6.io';\n"
                + "export default function () { http.get(`${B}/pi`); }");
        assertEquals("${BASE_URL}/pi", first(m).url);
        assertEquals("https://test.k6.io", m.variables.get("BASE_URL"));
    }

    @Test
    public void dynamicUrlIsKeptAsJMeterVariableAndWarns() {
        ImportModel m = conv("export default function () { const res = http.get('https://a.io/x');\n"
                + " const id = res.json('id');\n http.get(`https://a.io/items/${id}`); }");
        Req second = m.requests().get(1).req;
        assertEquals("https://a.io/items/${id}", second.url);
        assertFalse(second.warnings.isEmpty());
        assertTrue(second.comment.contains("WARNINGS"));
    }

    @Test
    public void helperFunctionsAreFollowed() {
        ImportModel m = conv("function call(path, body) { return http.post('https://a.io' + path, JSON.stringify(body)); }\n"
                + "export default function () { call('/one', {a: 1}); call('/two', {b: [1, 2]}); }");
        assertEquals(2, m.requests().size());
        assertEquals("https://a.io/two", m.requests().get(1).req.url);
        assertEquals("{\"b\":[1,2]}", m.requests().get(1).req.body);
    }

    @Test
    public void formDataObjectBecomesFormParameters() {
        Req r = first(conv("export default function () { http.post('https://a.io/login', { user: 'bob', pw: 'x y' }); }"));
        assertEquals(2, r.form.size());
        assertEquals("x y", r.form.get(1)[1]);
        assertNull(r.body);
        assertFalse(r.multipart);
    }

    @Test
    public void multipartFileUploadIsFlagged() {
        Req r = first(conv("const f = open('./a.png', 'b');\nexport default function () {"
                + " http.post('https://a.io/up', { file: http.file(f, 'a.png', 'image/png'), t: 'x' }); }"));
        assertTrue(r.multipart);
        assertFalse(r.warnings.isEmpty());
    }

    @Test
    public void multilineAndPrettyJsonBody() {
        Req r = first(conv("export default function () {\n http.post('https://a.io/p',\n"
                + "  JSON.stringify({ a: 'x', n: [1], o: {} }, null, 2),\n  { headers: { 'Content-Type': 'application/json' } });\n}"));
        assertEquals("{\n  \"a\": \"x\",\n  \"n\": [\n    1\n  ],\n  \"o\": {}\n}", r.body);
        Req t = first(conv("export default function () { http.post('https://a.io/t', `line1\nline2`); }"));
        assertEquals("line1\nline2", t.body);
    }

    @Test
    public void basicAuthInUrlBecomesHeaderAndUrlIsClean() {
        Req r = first(conv("export default function () { http.get('https://user:pass@secure.io/p'); }"));
        assertEquals("https://secure.io/p", r.url);
        assertEquals("Basic dXNlcjpwYXNz", header(r, "Authorization"));
    }

    @Test
    public void groupsSleepChecksAndTags() {
        ImportModel m = conv("export default function () {\n group('login', () => {\n"
                + "  const r = http.get('https://a.io/l', { tags: { name: 'Login page' } });\n"
                + "  check(r, { ok: (x) => x.status === 201 });\n  sleep(1.5);\n });\n http.get('https://a.io/n'); }");
        assertTrue(m.root.children.get(0).page);
        assertEquals("login", m.root.children.get(0).name);
        Req login = m.requests().get(0).req;
        assertEquals("Login page", login.name);
        assertEquals(201, login.expectedStatus);
        assertEquals(1500, m.requests().get(1).req.thinkTimeMs);
    }

    @Test
    public void unknownIfConditionImportsBothBranchesWithWarning() {
        ImportModel m = conv("export default function () { if (__VU % 2 === 0) { http.get('https://a.io/even'); }"
                + " else { http.get('https://a.io/odd'); } }");
        assertEquals(2, m.requests().size());
        assertFalse(m.requests().get(0).req.warnings.isEmpty());
    }

    @Test
    public void staticLoopIsUnrolledUnknownLoopWarns() {
        ImportModel a = conv("export default function () { for (const p of ['a','b','c']) { http.get('https://x.io/' + p); } }");
        assertEquals(3, a.requests().size());
        assertEquals("https://x.io/c", a.requests().get(2).req.url);
        ImportModel b = conv("export default function () { for (let i = 0; i < 1000; i++) { http.get('https://x.io/' + i); } }");
        assertEquals(1, b.requests().size());
        assertFalse(b.requests().get(0).req.warnings.isEmpty());
    }

    @Test
    public void unsupportedCustomFunctionsDoNotDropTheRequest() {
        ImportModel m = conv("import { thing } from './lib.js';\nexport default function () {\n"
                + " http.get(thing('/x'));\n http.get('https://a.io/ok');\n}");
        assertEquals(2, m.requests().size());
        assertFalse(m.requests().get(0).req.warnings.isEmpty());
        assertEquals("https://a.io/ok", m.requests().get(1).req.url);
    }

    @Test
    public void batchCreatesOneRequestPerEntry() {
        ImportModel m = conv("export default function () { http.batch([['GET', 'https://a.io/1'], "
                + "{ method: 'POST', url: 'https://a.io/2', body: 'z' }, 'https://a.io/3']); }");
        assertEquals(3, m.requests().size());
        assertEquals("POST", m.requests().get(1).req.method);
        assertEquals("GET", m.requests().get(2).req.method);
    }

    @Test
    public void malformedScriptKeepsRequestsThatCanBeRead() {
        ImportModel m = conv("export default function () {\n http.get('https://a.io/ok');\n var = = = ;\n"
                + " http.get('https://a.io/also-ok');\n}\n}}}\n");
        assertTrue(m.requests().size() >= 1);
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void typeScriptSyntaxIsAccepted() {
        String ts = "import http, { Response } from 'k6/http';\ninterface User { id: number; name: string }\n"
                + "const base: string = 'https://ts.io';\nfunction mk(n: string): User { return { id: 1, name: n }; }\n"
                + "export default function (): void {\n const u = mk('x') as User;\n"
                + " const res: Response = http.post(`${base}/u`, JSON.stringify(u), { headers: { 'Content-Type': 'application/json' } });\n}\n";
        ImportModel m = K6Converter.convert(ts, "t.ts");
        assertEquals(1, m.requests().size());
        assertEquals("{\"id\":1,\"name\":\"x\"}", m.requests().get(0).req.body);
    }

    @Test
    public void emptyScriptReportsNoRequests() {
        ImportModel m = conv("export default function () { }");
        assertTrue(m.requests().isEmpty());
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void detectionUsesContentNotJustExtension() throws Exception {
        File notK6 = tmp.newFile("other.js");
        Files.write(notK6.toPath(), "console.log('hello');".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(notK6, Importer.Type.AUTO, null);
            fail("a plain JavaScript file must not be accepted");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("not recognised"));
        }
        File bin = tmp.newFile("bin.js");
        Files.write(bin.toPath(), new byte[] {0, 1, 2, 3});
        try {
            Importer.load(bin, Importer.Type.AUTO, null);
            fail("binary content must be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("binary"));
        }
        assertNotNull(Importer.load(res("full_featured.js"), Importer.Type.K6, null));
    }

    @Test
    public void fixedFileTypeRejectsK6WhenHarSelected() throws Exception {
        try {
            Importer.load(res("spec_example.js"), Importer.Type.HAR, null);
            fail("k6 script must not load as HAR");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("k6"));
        }
    }

    @Test
    public void featureRichSampleConverts() throws Exception {
        ImportModel m = Importer.load(res("full_featured.js"), Importer.Type.AUTO, null);
        assertEquals(12, m.requests().size());
        assertEquals("https://test.k6.io", m.variables.get("BASE_URL"));
        Req put = m.requests().get(3).req;
        assertEquals("PUT", put.method);
        assertEquals("Bearer ${token}", header(put, "Authorization"));
        assertTrue(put.url.contains("${__Random(0,99)}"));
    }

    @Test
    public void resJsonExtractsJsonPostProcessor() {
        ImportModel m = conv("import http from 'k6/http';\n"
                + "export default function () {\n"
                + "  const login = http.post('https://a.io/login', JSON.stringify({ u: 'a' }));\n"
                + "  const token = login.json('access_token');\n"
                + "  const body = login.json();\n"
                + "  const userId = body.user.id;\n"
                + "  http.get(`https://a.io/users/${userId}`, { headers: { Authorization: `Bearer ${token}` } });\n"
                + "}");
        Req login = m.requests().get(0).req;
        assertEquals(2, login.jsonExtractors.size());
        assertEquals("token", login.jsonExtractors.get(0)[0]);
        assertEquals("$.access_token", login.jsonExtractors.get(0)[1]);
        assertEquals("userId", login.jsonExtractors.get(1)[0]);
        assertEquals("$.user.id", login.jsonExtractors.get(1)[1]);
    }
}
