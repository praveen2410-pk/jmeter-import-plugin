package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

/**
 * NeoLoad's project format is proprietary. These tests use synthetic fixtures written to follow common NeoLoad
 * naming; they verify the heuristic extraction, not compatibility with every real export.
 */
public class NeoLoadConverterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static File res(String name) throws Exception {
        return new File(NeoLoadConverterTest.class.getResource("/neoload/" + name).toURI());
    }

    private static String header(Req r, String name) {
        for (String[] h : r.headers) {
            if (h[0].equalsIgnoreCase(name)) {
                return h[1];
            }
        }
        return null;
    }

    @Test
    public void xmlProjectUserPathsServersAndRequests() throws Exception {
        ImportModel m = Importer.load(res("repository.xml"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.NEOLOAD, m.type);
        List<ImportModel.Node> r = m.requests();
        assertEquals(3, r.size());
        assertEquals("Checkout", m.root.children.get(0).name);                   // user path -> folder
        assertTrue(m.root.children.get(0).children.get(0).page);                  // transaction -> page
        Req login = r.get(0).req;
        assertEquals("Login page", login.name);                                   // name from the enclosing action
        assertEquals("https://www.shop.io/login", login.url);                      // server uid resolved, default port dropped
        assertEquals("lang", login.query.get(0)[0]);
        assertEquals("text/html", header(login, "Accept"));
        Req submit = r.get(1).req;
        assertEquals("POST", submit.method);
        assertEquals(2000, submit.thinkTimeMs);                                   // <delay duration="2000"/>
        assertEquals("${userName}", submit.form.get(0)[1]);
        assertEquals("Basic c3ZjOnB3", header(submit, "Authorization"));
        Req order = r.get(2).req;
        assertEquals("https://api.shop.io:8443/orders", order.url);                // second host, explicit port
        assertEquals("{\"item\":1}", order.body);
        assertEquals("demo", m.variables.get("userName"));
        assertEquals(2, m.hosts().size());
        boolean unrecognised = false;
        for (String w : m.warnings) {
            unrecognised |= w.contains("not recognised as HTTP requests");
        }
        assertTrue(unrecognised);                                                 // <custom-action> is reported, not hidden
    }

    @Test
    public void asCodeYaml() throws Exception {
        ImportModel m = Importer.load(res("as-code.yaml"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.NEOLOAD, m.type);
        List<ImportModel.Node> r = m.requests();
        assertEquals(2, r.size());
        assertEquals("https://www.shop.io/", r.get(0).req.url);
        Req second = r.get(1).req;
        assertEquals("POST", second.method);
        assertEquals("https://www.shop.io/api/items", second.url);
        assertEquals("page", second.query.get(0)[0]);
        assertEquals("application/json", header(second, "Content-Type"));
        assertEquals("{\"a\": \"${userId}\"}", second.body);
        assertEquals(2000, second.thinkTimeMs);                                   // delay: 2s
        assertEquals("42", m.variables.get("userId"));
    }

    @Test
    public void jsonProject() throws Exception {
        ImportModel m = Importer.load(res("project.json"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.NEOLOAD, m.type);
        assertEquals(2, m.requests().size());
        assertEquals("PUT", m.requests().get(0).req.method);
        assertEquals("application/json", header(m.requests().get(0).req, "Content-Type"));
        assertEquals("https://api.shop.io/orders/7", m.requests().get(1).req.url);
    }

    @Test
    public void textThatIsNotRecognisedIsRejectedWithAMessage() throws Exception {
        File f = tmp.newFile("other.xml");
        Files.write(f.toPath(), "<config><a b=\"c\"/></config>".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(f, Importer.Type.AUTO, null);
            fail("an unrelated XML file must be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("not recognised"));
        }
    }

    @Test
    public void nlpWithoutHttpRequestsGivesAWarningNotAnError() throws Exception {
        File f = tmp.newFile("empty.nlp");
        Files.write(f.toPath(), "<nl-project name=\"x\"><user-paths><user-path name=\"u\"/></user-paths></nl-project>"
                .getBytes(StandardCharsets.UTF_8));
        ImportModel m = Importer.load(f, Importer.Type.AUTO, null);
        assertTrue(m.requests().isEmpty());
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void binaryNlpAndBrokenXmlGiveHelpfulErrors() throws Exception {
        File bin = tmp.newFile("bin.nlp");
        Files.write(bin.toPath(), new byte[] {0, 1, 2, 3, 4, 5});
        try {
            Importer.load(bin, Importer.Type.AUTO, null);
            fail("binary nlp");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("binary NeoLoad project"));
        }
        File broken = tmp.newFile("broken.nlp");
        Files.write(broken.toPath(), "<nl-project><user-path name=\"a\"".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(broken, Importer.Type.AUTO, null);
            fail("broken xml");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("could not be read"));
        }
    }

    @Test
    public void externalEntitiesAreNeverResolved() throws Exception {
        File secret = tmp.newFile("secret.txt");
        Files.write(secret.toPath(), "TOP-SECRET".getBytes(StandardCharsets.UTF_8));
        File f = tmp.newFile("xxe.nlp");
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE nl-project [<!ENTITY x SYSTEM \"" + secret.toURI() + "\">]>"
                + "<nl-project><user-path name=\"u\"><http-request method=\"GET\" path=\"/&x;\"/></user-path></nl-project>";
        Files.write(f.toPath(), xml.getBytes(StandardCharsets.UTF_8));
        try {
            ImportModel m = Importer.load(f, Importer.Type.AUTO, null);
            for (ImportModel.Node n : m.requests()) {
                assertFalse(n.req.url.contains("TOP-SECRET"));
            }
        } catch (IOException expected) {
            assertFalse(String.valueOf(expected.getMessage()).contains("TOP-SECRET"));
        }
    }

    @Test
    public void methodAssumptionsAreFlagged() {
        ImportModel m;
        try {
            m = NeoLoadConverter.convert("<nl-project><user-path name=\"u\"><request path=\"https://h.io/x\"><body>b</body></request>"
                    + "</user-path></nl-project>", "x.xml");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        Req r = m.requests().get(0).req;
        assertEquals("POST", r.method);                                           // a body but no method: never silently GET
        assertFalse(r.warnings.isEmpty());
    }
}
