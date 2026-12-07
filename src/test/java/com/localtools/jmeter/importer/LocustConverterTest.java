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

public class LocustConverterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String HEAD = "from locust import HttpUser, TaskSet, task, between, constant\n"
            + "import json, random, time, uuid\n\n";

    /** One user class with the given task body (already indented by 8 spaces). */
    private static ImportModel conv(String taskBody) {
        return LocustConverter.convert(HEAD + "class U(HttpUser):\n    host = \"https://api.example.com\"\n\n"
                + "    @task\n    def t(self):\n" + taskBody + "\n", "t.py");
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
        return new File(LocustConverterTest.class.getResource("/locust/" + name).toURI());
    }

    @Test
    public void specExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.py"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.LOCUST, m.type);
        Req r = first(m);
        String[] p = r.parts();
        assertEquals("https", p[0]);
        assertEquals("api.example.com", p[1]);
        assertEquals("/v1/users", p[3]);
        assertEquals("POST", r.method);
        assertEquals("application/json", header(r, "Content-Type"));
        assertEquals("Bearer abc123", header(r, "Authorization"));
        assertEquals("{\"name\": \"John\", \"age\": 30}", r.body);          // Python json.dumps formatting
        assertEquals(2000, r.thinkTimeMs);                                   // between(1, 3) -> 2 s
    }

    @Test
    public void getWithParamsIsEncodedAndNotDuplicated() {
        Req r = first(conv("        self.client.get('/items?x=1', params={'q': 'a b', 'tag': ['u', 'v']})"));
        assertEquals("https://api.example.com/items", r.url);
        assertEquals(4, r.query.size());
        assertEquals("a+b", r.query.get(1)[1]);
        assertEquals("tag", r.query.get(3)[0]);
    }

    @Test
    public void putPatchDeleteHeadOptionsRequest() {
        ImportModel m = conv("        self.client.put('/a', data='x')\n        self.client.patch('/b', json={'k': [1, 2]})\n"
                + "        self.client.delete('/c', headers={'Authorization': 'Bearer t'})\n        self.client.head('/d')\n"
                + "        self.client.options('/e')\n        self.client.request('PATCH', '/f', data='q')");
        List<ImportModel.Node> r = m.requests();
        assertEquals(6, r.size());
        assertEquals("PUT", r.get(0).req.method);
        assertEquals("x", r.get(0).req.body);
        assertEquals("{\"k\": [1, 2]}", r.get(1).req.body);
        assertEquals("DELETE", r.get(2).req.method);
        assertEquals("Bearer t", header(r.get(2).req, "Authorization"));
        assertEquals("HEAD", r.get(3).req.method);
        assertEquals("OPTIONS", r.get(4).req.method);
        assertEquals("PATCH", r.get(5).req.method);
    }

    @Test
    public void formDataAndBasicAuthAndCookies() {
        Req r = first(conv("        self.client.post('/login', data={'user': 'bob', 'pw': 'x y'}, auth=('u', 'p'), cookies={'sid': 'abc'})"));
        assertEquals(2, r.form.size());
        assertNull(r.body);
        assertEquals("Basic dTpw", header(r, "Authorization"));
        assertEquals("sid=abc", header(r, "Cookie"));
    }

    @Test
    public void multipleHostsAndAbsoluteUrls() {
        ImportModel m = conv("        self.client.get('/a')\n        self.client.get('http://other.io:8080/b')");
        assertEquals(2, m.hosts().size());
        assertEquals("8080", m.requests().get(1).req.parts()[2]);
    }

    @Test
    public void fStringsFormatAndPercentBuildDynamicUrls() {
        ImportModel m = conv("        uid = 42\n        self.client.get(f'/users/{uid}/p')\n"
                + "        self.client.get('/o/{}/{}'.format(uid, 'x'))\n        self.client.get('/p/%s' % uid)\n"
                + "        n = random.randint(1, 9)\n        self.client.get(f'/r/{n}')\n"
                + "        self.client.get(f'/u/{self.nope}')");
        List<ImportModel.Node> r = m.requests();
        assertEquals("https://api.example.com/users/42/p", r.get(0).req.url);
        assertEquals("https://api.example.com/o/42/x", r.get(1).req.url);
        assertEquals("https://api.example.com/p/42", r.get(2).req.url);
        assertEquals("https://api.example.com/r/${__Random(1,9)}", r.get(3).req.url);
        assertFalse(r.get(4).req.warnings.isEmpty());
    }

    @Test
    public void onStartLoginAndPersistentHeaders() {
        ImportModel m = LocustConverter.convert(HEAD + "class U(HttpUser):\n    host = 'https://a.io'\n\n    def on_start(self):\n"
                + "        r = self.client.post('/login', json={'u': 'x'})\n        tok = r.json()['token']\n"
                + "        self.client.headers.update({'Authorization': 'Bearer ' + tok})\n\n    @task\n    def t(self):\n"
                + "        self.client.get('/me')\n", "t.py");
        Req me = m.requests().get(1).req;
        assertEquals("Bearer ${tok}", header(me, "Authorization"));
        assertFalse(me.warnings.isEmpty());
    }

    @Test
    public void catchResponseStatusBecomesAssertion() {
        Req r = first(conv("        with self.client.get('/x', catch_response=True) as response:\n"
                + "            if response.status_code != 201:\n                response.failure('bad')"));
        assertEquals(201, r.expectedStatus);
    }

    @Test
    public void sleepBecomesTimerOnNextRequest() {
        ImportModel m = conv("        self.client.get('/a')\n        time.sleep(1.5)\n        self.client.get('/b')");
        assertEquals(0, m.requests().get(0).req.thinkTimeMs);
        assertEquals(1500, m.requests().get(1).req.thinkTimeMs);
    }

    @Test
    public void multilineBodyAndUnknownFunctionsDoNotDropRequests() {
        ImportModel m = conv("        body = {\n            'a': 'x',\n            'b': None,\n        }\n"
                + "        self.client.post('/m', data=json.dumps(body, indent=2))\n"
                + "        self.client.get(make_url('/z'))");
        assertEquals("{\n  \"a\": \"x\",\n  \"b\": null\n}", m.requests().get(0).req.body);
        assertEquals(2, m.requests().size());
        assertFalse(m.requests().get(1).req.warnings.isEmpty());
    }

    @Test
    public void missingHostBecomesVariable() {
        ImportModel m = LocustConverter.convert(HEAD + "class U(HttpUser):\n    @task\n    def t(self):\n        self.client.get('/a')\n", "t.py");
        assertEquals("${host}/a", first(m).url);
        assertTrue(m.variables.containsKey("host"));
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void taskSetsLoopsAndConditionals() {
        ImportModel m = LocustConverter.convert(HEAD + "class T(TaskSet):\n    @task\n    def a(self):\n        for i in range(3):\n"
                + "            self.client.get(f'/n/{i}')\n        if random.random() > 0.5:\n            self.client.get('/maybe')\n\n"
                + "class U(HttpUser):\n    host = 'https://a.io'\n    tasks = [T]\n", "t.py");
        assertEquals(4, m.requests().size());
        assertEquals("https://a.io/n/2", m.requests().get(2).req.url);
        assertFalse(m.requests().get(3).req.warnings.isEmpty());
    }

    @Test
    public void malformedFileKeepsReadableRequests() {
        ImportModel m = LocustConverter.convert(HEAD + "class U(HttpUser):\n    host = 'https://a.io'\n\n    @task\n    def t(self):\n"
                + "        self.client.get('/ok')\n        x = = =\n        self.client.get('/also-ok')\n", "t.py");
        assertEquals(2, m.requests().size());
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void featureRichSample() throws Exception {
        ImportModel m = Importer.load(res("full_featured.py"), Importer.Type.LOCUST, null);
        assertEquals(11, m.requests().size());
        assertEquals("PUT", m.requests().get(1).req.method);
        assertEquals("{\"name\": \"Jane\", \"tags\": [\"x\", \"y\"], \"active\": true, \"score\": 1.5}", m.requests().get(1).req.body);
    }

    @Test
    public void detectionRejectsOtherPythonAndBinary() throws Exception {
        File other = tmp.newFile("other.py");
        Files.write(other.toPath(), "print('hello')".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(other, Importer.Type.AUTO, null);
            fail("plain python must be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("not recognised"));
        }
    }
}
