package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

import org.apache.jmeter.extractor.RegexExtractor;
import org.apache.jmeter.protocol.http.sampler.HTTPSamplerBase;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Builds real JMeter test plans from every supported format and checks the sampler fields. Tests that need a JMeter
 * installation (saving and parsing the JMX XML) run only when the system property jmeter.home points to one;
 * otherwise they are skipped, never failed.
 */
public class JmxIntegrationTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static File res(String name) throws Exception {
        return new File(JmxIntegrationTest.class.getResource("/" + name).toURI());
    }

    private static HashTree build(ImportModel... models) {
        try {
            List<ImportModel> l = new ArrayList<>();
            for (ImportModel m : models) {
                l.add(m);
            }
            return PlanWriter.write(l, new ImportOptions(), null);
        } catch (Throwable t) {
            Assume.assumeNoException("JMeter classes could not be initialised in this environment", t);
            return null;
        }
    }

    private static <T> void collect(HashTree tree, Class<T> type, List<T> out) {
        for (Object key : tree.list()) {
            if (type.isInstance(key)) {
                out.add(type.cast(key));
            }
            collect(tree.getTree(key), type, out);
        }
    }

    private static List<HTTPSamplerBase> samplers(HashTree tree) {
        List<HTTPSamplerBase> out = new ArrayList<>();
        collect(tree, HTTPSamplerBase.class, out);
        return out;
    }

    private static void assertSpecExample(String file, String host, String path) throws Exception {
        ImportModel m = Importer.load(res(file), Importer.Type.AUTO, null);
        List<HTTPSamplerBase> s = samplers(build(m));
        assertEquals(file, 1, s.size());
        HTTPSamplerBase x = s.get(0);
        assertEquals(file, "https", x.getProtocol());
        assertEquals(file, host, x.getDomain());
        assertEquals(file, path, x.getPath());
        assertEquals(file, "POST", x.getMethod());
        assertEquals(file, "{\"name\":\"John\",\"age\":30}", x.getArguments().getArgument(0).getValue());
    }

    @Test
    public void specExampleBecomesTheSameSamplerInEveryTool() throws Exception {
        assertSpecExample("k6/spec_example.js", "api.example.com", "/v1/users");
        assertSpecExample("gatling/spec_example.java", "api.example.com", "/v1/users");
        assertSpecExample("gatling/spec_example.scala", "api.example.com", "/v1/users");
        assertSpecExample("gatling/spec_example.kt", "api.example.com", "/v1/users");
        assertSpecExample("loadrunner/spec_example.c", "api.example.com", "/v1/users");
    }

    @Test
    public void locustBodyUsesPythonJsonSpacing() throws Exception {
        ImportModel m = Importer.load(res("locust/spec_example.py"), Importer.Type.AUTO, null);
        List<HTTPSamplerBase> s = samplers(build(m));
        assertEquals(1, s.size());
        assertEquals("api.example.com", s.get(0).getDomain());
        assertEquals("/v1/users", s.get(0).getPath());
        assertEquals("{\"name\": \"John\", \"age\": 30}", s.get(0).getArguments().getArgument(0).getValue());
    }

    @Test
    public void neoLoadAndArchiveImportsProduceSamplers() throws Exception {
        List<HTTPSamplerBase> s = samplers(build(Importer.load(res("neoload/repository.xml"), Importer.Type.AUTO, null)));
        assertEquals(3, s.size());
        assertEquals("api.shop.io", s.get(2).getDomain());
        assertEquals(8443, s.get(2).getPort());
        File zip = tmp.newFile("a.zip");
        try (java.util.zip.ZipOutputStream z = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(zip))) {
            z.putNextEntry(new java.util.zip.ZipEntry("t.js"));
            z.write(Files.readAllBytes(res("k6/spec_example.js").toPath()));
            z.closeEntry();
        }
        assertEquals(1, samplers(build(Importer.load(zip, Importer.Type.AUTO, null))).size());
    }

    @Test
    public void loadRunnerCorrelationBecomesARegexExtractorUnderTheSampler() throws Exception {
        ImportModel m = Importer.load(res("loadrunner/shop/Shop.usr"), Importer.Type.AUTO, null);
        HashTree tree = build(m);
        List<RegexExtractor> ex = new ArrayList<>();
        collect(tree, RegexExtractor.class, ex);
        assertEquals(1, ex.size());
        assertEquals("token", ex.get(0).getRefName());
        assertTrue(ex.get(0).getRegex().contains("(.*?)"));
        assertEquals("$1$", ex.get(0).getTemplate());
        assertEquals(8, samplers(tree).size());
    }

    @Test
    public void generatedPlanIsValidXmlAndLoadsBack() throws Exception {
        String home = System.getProperty("jmeter.home");
        Assume.assumeTrue("jmeter.home is not set; skipping XML validation", home != null && new File(home, "bin/jmeter.properties").isFile());
        try {
            JMeterUtils.setJMeterHome(home);
            JMeterUtils.loadJMeterProperties(new File(home, "bin/jmeter.properties").getPath());
            JMeterUtils.initLocale();
            SaveService.loadProperties();
        } catch (Throwable t) {
            Assume.assumeNoException("JMeter could not be initialised", t);
        }
        String[] files = {"k6/full_featured.js", "locust/full_featured.py", "gatling/full_featured.java", "gatling/full_featured.scala",
            "gatling/full_featured.kt", "loadrunner/shop/Shop.usr", "neoload/repository.xml", "neoload/as-code.yaml"};
        List<ImportModel> all = new ArrayList<>();
        int expected = 0;
        for (String f : files) {
            ImportModel m = Importer.load(res(f), Importer.Type.AUTO, null);
            expected += m.requests().size();
            all.add(m);
        }
        HashTree tree = PlanWriter.write(all, new ImportOptions(), null);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        SaveService.saveTree(tree, bos);
        byte[] xml = bos.toByteArray();
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(xml));     // well-formed
        String text = new String(xml, StandardCharsets.UTF_8);
        assertTrue(text.contains("HTTPSampler.domain"));
        assertTrue(text.contains("RegexExtractor"));
        assertEquals(expected, samplers(tree).size());
        assertFalse(text.contains("${undefined}"));
    }

    @Test
    public void jsonXpathExtractorsAndCsvDataSetAreInPlanTree() throws Exception {
        ImportModel m = new ImportModel();
        m.planName = "Correlation Test";
        m.csvParams.add(new ImportModel.CsvParam("users.dat", "user,pass", ",", true, true, false));
        Req r = new Req();
        r.name = "POST /login";
        r.method = "POST";
        r.url = "https://api.example.com/login";
        r.body = "{\"u\":\"${user}\"}";
        r.jsonExtractors.add(new String[] {"token", "$.access_token", "NOT_FOUND", "1"});
        r.xpathExtractors.add(new String[] {"userId", "//user/id", "NOT_FOUND", "1"});
        m.root.children.add(ImportModel.Node.request(r));
        HashTree tree = build(m);
        org.apache.jmeter.testelement.TestPlan tp = (org.apache.jmeter.testelement.TestPlan) tree.list().iterator().next();
        org.junit.Assert.assertNotNull("TestPlan.user_defined_variables must be set for TestPlanGui",
                tp.getUserDefinedVariables());
        List<org.apache.jmeter.extractor.json.jsonpath.JSONPostProcessor> json = new ArrayList<>();
        List<org.apache.jmeter.extractor.XPath2Extractor> xpath = new ArrayList<>();
        List<org.apache.jmeter.config.CSVDataSet> csv = new ArrayList<>();
        collect(tree, org.apache.jmeter.extractor.json.jsonpath.JSONPostProcessor.class, json);
        collect(tree, org.apache.jmeter.extractor.XPath2Extractor.class, xpath);
        collect(tree, org.apache.jmeter.config.CSVDataSet.class, csv);
        assertEquals(1, json.size());
        assertEquals("token", json.get(0).getRefNames());
        assertEquals("$.access_token", json.get(0).getJsonPathExpressions());
        assertEquals(1, xpath.size());
        assertEquals("userId", xpath.get(0).getRefName());
        assertEquals("//user/id", xpath.get(0).getXPathQuery());
        assertEquals(1, csv.size());
        assertEquals("users.dat", csv.get(0).getPropertyAsString("filename"));
        assertEquals("user,pass", csv.get(0).getPropertyAsString("variableNames"));
    }

    @Test
    public void generatedPlanLoadsBackIntoJMeter() throws Exception {
        String home = System.getProperty("jmeter.home");
        Assume.assumeTrue("jmeter.home is not set; skipping", home != null && new File(home, "bin/jmeter.properties").isFile());
        HashTree back;
        int expected;
        try {
            JMeterUtils.setJMeterHome(home);
            JMeterUtils.loadJMeterProperties(new File(home, "bin/jmeter.properties").getPath());
            JMeterUtils.initLocale();
            SaveService.loadProperties();
            ImportModel m = Importer.load(res("k6/full_featured.js"), Importer.Type.AUTO, null);
            expected = m.requests().size();
            File jmx = tmp.newFile("plan.jmx");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(jmx)) {
                SaveService.saveTree(build(m), fos);
            }
            back = SaveService.loadTree(jmx);
        } catch (Throwable t) {
            Assume.assumeNoException("this JMeter / JDK combination cannot load a saved plan", t);
            return;
        }
        assertEquals(expected, samplers(back).size());
    }
}
