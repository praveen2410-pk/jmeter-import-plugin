package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.List;

import org.junit.Test;

public class ConverterTest {

    private static File res(String name) throws Exception {
        return new File(ConverterTest.class.getResource("/" + name).toURI());
    }

    @Test
    public void postmanCollectionWithEnvironment() throws Exception {
        ImportModel m = Importer.load(res("postman_collection.json"), Importer.Type.AUTO, res("postman_environment.json"));
        List<ImportModel.Node> reqs = m.requests();
        assertEquals(3, reqs.size());
        assertEquals("Demo API", m.planName);
        assertEquals("https://test.example.com", m.variables.get("baseUrl"));   // environment overrides collection
        assertEquals("abc123", m.variables.get("token"));
        assertEquals(200, reqs.get(0).req.expectedStatus);                       // from pm.response.to.have.status(200)
        assertEquals(2, reqs.get(0).req.query.size());
        assertTrue(reqs.get(1).req.body.contains("${__UUID()}"));                // {{$guid}}
        assertTrue(reqs.get(1).req.comment.contains("pre-request"));
        assertTrue(reqs.get(1).req.preScript.contains("pm.variables.set"));       // script kept for JSR223
        assertTrue(reqs.get(0).req.testScript.contains("pm.response.to.have.status(200)"));
        assertEquals("Bearer ${access_token}", reqs.get(2).req.headers.get(0)[1]); // oauth2 placeholder
    }

    @Test
    public void harPagesStaticAndHosts() throws Exception {
        ImportModel m = Importer.load(res("sample.har"), Importer.Type.AUTO, null);
        assertEquals(4, m.requests().size());
        assertTrue(m.root.children.get(0).page);                                  // "Home page" transaction
        assertTrue(m.hosts().contains("analytics.tracker.net"));
        assertTrue(m.requests().get(1).req.isStatic());                           // app.js
        assertEquals(200, m.requests().get(0).req.expectedStatus);
        assertEquals(-1, m.requests().get(3).req.expectedStatus);                 // 302 is not asserted
        assertTrue(m.requests().get(3).req.thinkTimeMs > 5000);
        assertEquals(2, m.requests().get(3).req.form.size());
    }

    @Test
    public void openApiYaml() throws Exception {
        ImportModel m = Importer.load(res("petstore.yaml"), Importer.Type.AUTO, null);
        List<ImportModel.Node> reqs = m.requests();
        assertEquals(3, reqs.size());
        assertEquals("Pet Store 1.0.0", m.planName);
        assertEquals("https://api.petstore.io/v1/pets/${petId}", reqs.get(2).req.url);
        assertTrue(reqs.get(1).req.body.contains("\"name\":\"Rex\""));            // $ref resolved, example used
        assertEquals(201, reqs.get(1).req.expectedStatus);
        assertEquals("Bearer ${token}", reqs.get(0).req.headers.get(0)[1]);
        assertEquals(1, reqs.get(0).req.query.size());                            // only the required query param
    }

    @Test
    public void graphqlDetection() {
        Req r = new Req();
        r.method = "POST";
        r.url = "https://x.io/graphql";
        r.body = "{\"operationName\":\"GetUser\",\"query\":\"query GetUser { user { id } }\",\"variables\":{\"id\":1}}";
        GraphQl.detect(r);
        assertTrue(r.graphql);
        assertEquals("GetUser", r.gqlOperation);
        assertEquals("{\"id\":1}", r.gqlVariables);

        Req plain = new Req();
        plain.method = "POST";
        plain.url = "https://x.io/api";
        plain.body = "{\"name\":\"bob\"}";
        GraphQl.detect(plain);
        assertTrue(!plain.graphql);
    }

    @Test
    public void scriptConversion() {
        String g = ScriptConverter.toGroovy("const a = 1;\npm.test('x', function () { pm.expect(a).to.eql(1); });");
        assertTrue(g.contains("def a = 1"));
        assertTrue(g.contains("{ ->"));
    }

    @Test
    public void fixedFileTypeRejectsOtherFormats() throws Exception {
        try {
            Importer.load(res("postman_collection.json"), Importer.Type.HAR, null);
            org.junit.Assert.fail("a Postman file must not load as HAR");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("Postman"));
        }
        assertEquals(Importer.Type.HAR, Importer.load(res("sample.har"), Importer.Type.HAR, null).type);
    }
}
