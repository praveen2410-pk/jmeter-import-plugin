package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonParser;

/**
 * Stress tests for malformed structures, unexpected JSON types, Windows BOM/UTF-16 encodings,
 * truncated scripts, and Postman Groovy shim compatibility.
 */
public class ResilienceTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void utf8BomAndUtf16LeFilesLoadCleanly() throws Exception {
        byte[] pmBom = ("\ufeff{\"info\":{\"name\":\"BOM\"},\"item\":[{\"name\":\"ok\",\"request\":\"https://a.io/bom\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        File fBom = tmp.newFile("bom.json");
        Files.write(fBom.toPath(), pmBom);
        assertEquals(1, Importer.load(fBom, Importer.Type.AUTO, null).requests().size());

        String lr = "Action() { web_url(\"u16\", \"URL=https://a.io/u16\", LAST); return 0; }\n";
        byte[] raw16 = lr.getBytes(StandardCharsets.UTF_16LE);
        ByteBuffer buf = ByteBuffer.allocate(raw16.length + 2);
        buf.put((byte) 0xFF).put((byte) 0xFE).put(raw16);
        File f16 = tmp.newFile("action_u16.c");
        Files.write(f16.toPath(), buf.array());
        ImportModel m = Importer.load(f16, Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        assertEquals("https://a.io/u16", m.requests().get(0).req.url);
    }

    @Test
    public void malformedPostmanStructuresNeverCrash() {
        String json = "{\"info\":{\"name\":\"Messy\"},\"variable\":[null,{\"key\":\"v\",\"value\":\"1\"}],"
                + "\"item\":[null,\"str\",{\"name\":\"bad\",\"request\":123},"
                + "{\"name\":\"good\",\"event\":[null,{\"listen\":\"test\",\"script\":{\"exec\":[null,\"pm.test('x',()=>pm.expect(1).to.equals(1));\"]}}],"
                + "\"request\":{\"method\":\"POST\",\"url\":{\"raw\":\"https://a.io/x\",\"query\":[null,{\"key\":\"k\",\"value\":\"v\"}]},"
                + "\"header\":[null,{\"key\":\"X-A\",\"value\":\"1\"}],"
                + "\"body\":{\"mode\":\"urlencoded\",\"urlencoded\":\"not-an-array\"}}}]}";
        ImportModel m = PostmanConverter.convert(JsonParser.parseString(json).getAsJsonObject(), "messy.json");
        assertEquals(2, m.requests().size());
        assertEquals("https://a.io/x", m.requests().get(1).req.url);
        assertFalse(m.requests().get(0).req.warnings.isEmpty());
    }

    @Test
    public void malformedHarStructuresNeverCrash() {
        String json = "{\"log\":{\"pages\":[null,{\"id\":\"p\",\"title\":\"P\"}],\"entries\":[null,\"bad\","
                + "{\"pageref\":\"p\",\"request\":{\"method\":\"GET\",\"url\":\"https://a.io/ok\","
                + "\"headers\":[null,{\"name\":\"X-H\",\"value\":\"v\"}]},"
                + "\"response\":{\"status\":\"not-a-number\"}}]}}";
        ImportModel m = HarConverter.convert(JsonParser.parseString(json).getAsJsonObject(), "messy.har");
        assertEquals(1, m.requests().size());
        assertEquals(-1, m.requests().get(0).req.expectedStatus);
    }

    @Test
    public void malformedOpenApiStructuresNeverCrash() {
        String json = "{\"openapi\":\"3.1.0\",\"info\":{\"title\":\"Messy\"},"
                + "\"servers\":[null,\"oops\"],"
                + "\"security\":[null],"
                + "\"paths\":{\"/a\":{\"get\":{\"parameters\":[null,{\"name\":\"q\",\"in\":\"query\",\"required\":true,\"schema\":{\"type\":[null,\"string\"]}}],"
                + "\"requestBody\":{\"content\":{\"application/json\":{\"examples\":{\"e1\":\"bad\"}}}},"
                + "\"responses\":{\"200\":{\"description\":\"ok\"}}}}}}";
        ImportModel m = OpenApiConverter.convert(JsonParser.parseString(json).getAsJsonObject(), "messy.json");
        assertEquals(1, m.requests().size());
        assertEquals("GET /a", m.requests().get(0).req.name);
    }

    @Test
    public void truncatedScriptsNeverThrowUnhandledExceptions() {
        assertTrue(K6Converter.convert("import http from 'k6/http'; export default function() { http.get('https://a.io/", "t.js") != null);
        assertTrue(LocustConverter.convert("from locust import HttpUser, task\nclass U(HttpUser):\n  def t(self):\n    self.client.get('", "t.py") != null);
        assertTrue(GatlingConverter.convert("import io.gatling.javaapi.http.*; class S { val x = http(\"a\").get(\"/", "S.scala") != null);
        assertTrue(LoadRunnerConverter.convert("Action() { web_url(\"a\", \"URL=http://a.io/", "A.c") != null);
    }

    @Test
    public void postmanShimHasNoObjectEqualsOverrideAndRewritesToEquals() throws Exception {
        String groovy = ScriptConverter.toGroovy("pm.expect(a).to.equals(1);");
        assertTrue(groovy.contains(".to.equal(1)"));
        assertFalse(groovy.contains(".to.equals("));
        try (java.io.InputStream in = ScriptConverter.class.getResourceAsStream("/postman_shim.groovy")) {
            byte[] buf = new byte[16384];
            int n = in.read(buf);
            String shim = new String(buf, 0, n, StandardCharsets.UTF_8);
            assertFalse("PmExpect must not override Object.equals with incompatible return type",
                    shim.contains("PmExpect equals("));
        }
    }

    @Test
    public void binaryAndEmptyArchivesFailGracefully() throws Exception {
        File empty = tmp.newFile("empty.zip");
        Files.write(empty.toPath(), new byte[0]);
        try {
            Importer.load(empty, Importer.Type.AUTO, null);
            assertTrue("expected IOException", false);
        } catch (IOException expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
        ImportModel nullMethod = new ImportModel();
        Req r = new Req();
        r.name = null;
        r.method = null;
        r.url = "https://a.io/null";
        r.form.add(new String[] {null, null});
        nullMethod.root.children.add(ImportModel.Node.request(r));
        assertTrue(PlanWriter.write(Arrays.asList(nullMethod), new ImportOptions(), null) != null);
    }
}
