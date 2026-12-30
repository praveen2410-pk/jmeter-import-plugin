package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ZipImporterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String K6 = "import http from 'k6/http';\nexport default function () { http.get('https://a.io/k6'); }\n";
    private static final String LOCUST = "from locust import HttpUser, task\nclass U(HttpUser):\n    host = 'https://b.io'\n"
            + "    @task\n    def t(self):\n        self.client.get('/locust')\n";
    private static final String SPEC_LR = "Action()\n{\n\tweb_url(\"u\", \"URL=http://c.io/lr\", LAST);\n\treturn 0;\n}\n";

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(bos)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private File write(String name, byte[] data) throws IOException {
        File f = tmp.newFile(name);
        try (FileOutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
        return f;
    }

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void mixedArchiveIsConvertedPerFileIntoFolders() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("load/k6/test.js", b(K6));
        e.put("load/locust/locustfile.py", b(LOCUST));
        e.put("load/lr/Action.c", b(SPEC_LR));
        e.put("README.md", b("# docs"));
        e.put("logo.png", new byte[] {1, 2, 3});
        e.put("package.json", b("{\"name\":\"x\",\"version\":\"1\"}"));
        ImportModel m = Importer.load(write("mixed.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(3, m.requests().size());
        assertEquals(3, m.root.children.size());
        assertEquals("load/k6/test.js", m.root.children.get(0).name);
        assertTrue(m.containedTypes.contains(Importer.Type.K6));
        assertTrue(m.containedTypes.contains(Importer.Type.LOCUST));
        assertTrue(m.containedTypes.contains(Importer.Type.LOADRUNNER));
        boolean ignored = false;
        for (String w : m.warnings) {
            ignored |= w.contains("not scripts or API definitions");
        }
        assertTrue(ignored);
    }

    @Test
    public void pathTraversalAndAbsoluteNamesAreRejectedAndNothingIsWritten() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("../evil.js", b(K6));
        e.put("/abs/evil.js", b(K6));
        e.put("C:/evil.js", b(K6));
        e.put("a/../../evil2.js", b(K6));
        e.put("good.js", b(K6));
        File zip = write("trav.zip", zip(e));
        ImportModel m = Importer.load(zip, Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        assertEquals("good.js", m.root.children.get(0).name);
        int unsafe = 0;
        for (String w : m.warnings) {
            if (w.contains("unsafe path")) {
                unsafe++;
            }
        }
        assertEquals(4, unsafe);
        assertFalse(new File(zip.getParentFile().getParentFile(), "evil.js").exists());
    }

    @Test
    public void backslashNamesAreNormalisedBeforeTheCheck() {
        assertEquals("a/b.js", ZipImporter.safeName("a\\b.js"));
        assertEquals(null, ZipImporter.safeName("..\\evil.js"));
        assertEquals(null, ZipImporter.safeName("a\\..\\..\\evil.js"));
        assertEquals(null, ZipImporter.safeName("D:\\x.js"));
        assertEquals(null, ZipImporter.safeName("bad\0name.js"));
    }

    @Test
    public void oversizedEntryIsSkippedAsAZipBomb() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("bomb.js", new byte[(int) ZipImporter.MAX_ENTRY_BYTES + 1024]);          // compresses to a few KB
        e.put("ok.js", b(K6));
        ImportModel m = Importer.load(write("bomb.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        boolean noted = false;
        for (String w : m.warnings) {
            noted |= w.contains("bomb.js") && w.contains("larger than");
        }
        assertTrue(noted);
    }

    @Test
    public void nestedArchivesAreOpenedUpToTheDepthLimit() throws Exception {
        Map<String, byte[]> level3 = new LinkedHashMap<>();
        level3.put("deep.js", b(K6));
        Map<String, byte[]> level2 = new LinkedHashMap<>();
        level2.put("three.zip", zip(level3));
        Map<String, byte[]> level1 = new LinkedHashMap<>();
        level1.put("two.zip", zip(level2));
        level1.put("top.js", b(K6));
        ImportModel m = Importer.load(write("nested.zip", zip(level1)), Importer.Type.AUTO, null);
        assertEquals(2, m.requests().size());
        assertTrue(m.root.children.get(0).name.contains("three.zip/deep.js") || m.root.children.get(1).name.contains("three.zip/deep.js"));

        Map<String, byte[]> l5 = new LinkedHashMap<>();
        l5.put("deep.js", b(K6));
        byte[] inner = zip(l5);
        for (int i = 0; i < 4; i++) {
            Map<String, byte[]> wrap = new LinkedHashMap<>();
            wrap.put("n" + i + ".zip", inner);
            inner = zip(wrap);
        }
        Map<String, byte[]> top = new LinkedHashMap<>();
        top.put("ok.js", b(K6));
        top.put("chain.zip", inner);
        ImportModel m2 = Importer.load(write("deepchain.zip", zip(top)), Importer.Type.AUTO, null);
        assertEquals(1, m2.requests().size());
        boolean noted = false;
        for (String w : m2.warnings) {
            noted |= w.contains("levels deep");
        }
        assertTrue(noted);
    }

    @Test
    public void tooManyEntriesStopsReading() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("first.js", b(K6));
        for (int i = 0; i < ZipImporter.MAX_ENTRIES + 10; i++) {
            e.put("f" + i + ".txt", b("x"));
        }
        ImportModel m = Importer.load(write("many.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        boolean noted = false;
        for (String w : m.warnings) {
            noted |= w.contains("more than " + ZipImporter.MAX_ENTRIES + " entries");
        }
        assertTrue(noted);
    }

    @Test
    public void malformedAndEmptyArchivesGiveMeaningfulErrors() throws Exception {
        try {
            Importer.load(write("fake.zip", b("this is not a zip file at all")), Importer.Type.AUTO, null);
            fail("not a zip");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("ZIP"));
        }
        try {
            Importer.load(write("docs.zip", zip(java.util.Collections.singletonMap("a.txt", b("hello")))), Importer.Type.AUTO, null);
            fail("no supported content");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("No supported script"));
        }
        byte[] good = zip(java.util.Collections.singletonMap("t.js", b(K6)));
        byte[] truncated = java.util.Arrays.copyOf(good, good.length / 2);
        try {
            ImportModel m = Importer.load(write("trunc.zip", truncated), Importer.Type.AUTO, null);
            assertTrue(m.requests().size() <= 1);
        } catch (IOException expected) {
            assertTrue(expected.getMessage().length() > 0);
        }
    }

    @Test
    public void fileTypeFilterSkipsOtherToolsWithANote() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("a.js", b(K6));
        e.put("b.py", b(LOCUST));
        ImportModel m = Importer.load(write("filter.zip", zip(e)), Importer.Type.K6, null);
        assertEquals(1, m.requests().size());
        boolean noted = false;
        for (String w : m.warnings) {
            noted |= w.contains("b.py") && w.contains("File type is set to k6");
        }
        assertTrue(noted);
    }

    @Test
    public void loadRunnerProjectInsideArchiveUsesItsOwnActionFiles() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("proj/Shop.usr", b("[General]\nType=Multi\n[Actions]\nvuser_init=vuser_init.c\nAction=Action.c\nvuser_end=vuser_end.c\n"));
        e.put("proj/vuser_init.c", b("vuser_init()\n{\n\tweb_url(\"i\", \"URL=http://c.io/init\", LAST);\n\treturn 0;\n}\n"));
        e.put("proj/Action.c", b(SPEC_LR));
        e.put("proj/vuser_end.c", b("vuser_end()\n{\n\treturn 0;\n}\n"));
        ImportModel m = Importer.load(write("lr.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(2, m.requests().size());                                     // action files are not imported twice
        assertEquals("http://c.io/init", m.requests().get(0).req.url);
        assertEquals(1, m.root.children.size());
    }

    @Test
    public void harPostmanAndNeoLoadResourcesInsideArchives() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("rec.har", b("{\"log\":{\"version\":\"1.2\",\"entries\":[{\"startedDateTime\":\"2024-01-01T00:00:00Z\",\"time\":1,"
                + "\"request\":{\"method\":\"GET\",\"url\":\"https://h.io/har\",\"headers\":[],\"queryString\":[]},"
                + "\"response\":{\"status\":200,\"headers\":[],\"content\":{}}}]}}"));
        e.put("nl/repository.xml", b("<nl-project><servers><http-server uid=\"s\" host=\"n.io\" scheme=\"https\"/></servers><user-paths>"
                + "<user-path name=\"u\"><http-request server=\"s\" method=\"GET\" path=\"/nl\"/></user-path></user-paths></nl-project>"));
        e.put("env.postman_environment.json", b("{\"name\":\"e\",\"values\":[{\"key\":\"a\",\"value\":\"b\"}]}"));
        ImportModel m = Importer.load(write("res.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(2, m.requests().size());
        assertTrue(m.containedTypes.contains(Importer.Type.HAR));
        assertTrue(m.containedTypes.contains(Importer.Type.NEOLOAD));
    }

    @Test
    public void postmanEnvironmentInsideArchiveIsAppliedToCollection() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("api/col.json", b("{\"info\":{\"name\":\"c\"},\"variable\":[{\"key\":\"baseUrl\",\"value\":\"http://old.io\"}],"
                + "\"item\":[{\"name\":\"r\",\"request\":{\"method\":\"GET\",\"url\":\"{{baseUrl}}/items\"}}]}"));
        e.put("api/prod.postman_environment.json", b("{\"name\":\"prod\",\"values\":[{\"key\":\"baseUrl\",\"value\":\"https://prod.io\",\"enabled\":true},"
                + "{\"key\":\"disabled\",\"value\":\"no\",\"enabled\":false}]}"));
        ImportModel m = Importer.load(write("pm.zip", zip(e)), Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        assertEquals("https://prod.io", m.variables.get("baseUrl"));
        assertFalse(m.variables.containsKey("disabled"));
    }

    @Test
    public void nlpThatIsAZipIsOpenedLikeAnArchive() throws Exception {
        Map<String, byte[]> e = new LinkedHashMap<>();
        e.put("config/repository.xml", b("<nl-project><servers><http-server uid=\"s\" host=\"n.io\" scheme=\"https\"/></servers><user-paths>"
                + "<user-path name=\"u\"><http-request server=\"s\" method=\"GET\" path=\"/nl\"/></user-path></user-paths></nl-project>"));
        ImportModel m = Importer.load(write("project.nlp", zip(e)), Importer.Type.AUTO, null);
        assertEquals(1, m.requests().size());
        assertEquals("https://n.io/nl", m.requests().get(0).req.url);
    }
}
