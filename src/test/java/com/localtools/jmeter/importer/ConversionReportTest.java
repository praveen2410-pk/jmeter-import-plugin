package com.localtools.jmeter.importer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class ConversionReportTest {

    private static ImportModel k6(String body) {
        return K6Converter.convert("import http from 'k6/http';\nexport default function () {\n" + body + "\n}\n", "t.js");
    }

    private static List<ImportModel> one(ImportModel m) {
        List<ImportModel> l = new ArrayList<>();
        l.add(m);
        return l;
    }

    @Test
    public void countsToolsHostsMethodsAndEndpoints() {
        ImportModel m = k6("http.get('https://a.io/x');\nhttp.post('https://b.io/y', '{\"k\":1}', { headers: { Authorization: 'Bearer t', 'X-A': '1' } });");
        ConversionReport r = ConversionReport.build(one(m));
        assertEquals(2, r.found);
        assertEquals(2, r.selected);
        assertEquals(2, r.clean);
        assertEquals(0, r.withWarnings);
        assertEquals(2, r.hosts.size());
        assertEquals(Integer.valueOf(1), r.methods.get("POST"));
        assertTrue(r.tools.contains("k6"));
        String text = r.toText();
        assertTrue(text.contains("POST https://b.io/y"));
        assertTrue(text.contains("headers: Authorization, X-A"));
        assertTrue(text.contains("payload: {\"k\":1}"));
        assertFalse(text.contains("Bearer t"));                                    // header values (secrets) are not printed
        assertTrue(text.contains("none - every request was converted without warnings"));
    }

    @Test
    public void warningsAreGroupedByKind() {
        ImportModel m = k6("const res = http.get('https://a.io/login');\nconst id = res.json('id');\nhttp.get(`https://a.io/items/${id}`);\n"
                + "http.post('https://a.io/nobody');\nhttp.get('https://u:p@a.io/q', { auth: 'digest' });\nhttp.get(helper('/x'));");
        ConversionReport r = ConversionReport.build(one(m));
        assertEquals(5, r.found);
        assertFalse(r.warnings.get(ConversionReport.Category.CORRELATION).isEmpty());   // value read from a response
        assertFalse(r.warnings.get(ConversionReport.Category.DYNAMIC).isEmpty());       // value computed by unknown code
        assertEquals(1, r.warnings.get(ConversionReport.Category.MISSING_BODY).size());
        assertFalse(r.warnings.get(ConversionReport.Category.AUTH).isEmpty());
        assertTrue(r.withWarnings >= 3);
        assertEquals(r.found, r.clean + r.withWarnings);
        assertTrue(r.toText().contains("Dynamic URLs and run-time values"));
    }

    @Test
    public void categoriesAreKeywordBasedAndStable() {
        assertEquals(ConversionReport.Category.CORRELATION, ConversionReport.categorize("Correlation `x` was not converted"));
        assertEquals(ConversionReport.Category.AUTH, ConversionReport.categorize("'digest' authentication is not converted"));
        assertEquals(ConversionReport.Category.DYNAMIC, ConversionReport.categorize("`id` is computed at run time"));
        assertEquals(ConversionReport.Category.CUSTOM_CODE, ConversionReport.categorize("Custom code exec(x) was not converted"));
        assertEquals(ConversionReport.Category.UNRECOGNISED, ConversionReport.categorize("Skipped: a.js is not recognised"));
        assertEquals(ConversionReport.Category.MISSING_BODY, ConversionReport.categorize("A POST request without a body"));
    }

    @Test
    public void excludedRequestsAreCountedAsFoundButNotSelected() {
        ImportModel m = k6("http.get('https://a.io/1');\nhttp.get('https://a.io/2');");
        m.requests().get(1).selected = false;
        ConversionReport r = ConversionReport.build(one(m));
        assertEquals(2, r.found);
        assertEquals(1, r.selected);
        assertTrue(r.toText().contains("[excluded]"));
    }

    @Test
    public void importLevelNotesAreCountedAsUnsupportedItems() throws Exception {
        ImportModel m = Importer.load(new File(ConversionReportTest.class.getResource("/gatling/full_featured.java").toURI()),
                Importer.Type.AUTO, null);
        ConversionReport r = ConversionReport.build(one(m));
        assertTrue(r.unsupportedOperations >= 2);                                  // feeder, custom exec, load profile
        assertTrue(r.toText().contains("Unsupported custom code and operations"));
        assertTrue(r.oneLine().contains("with warnings"));
    }

    @Test
    public void archivesReportEveryContainedTool() throws Exception {
        ImportModel a = k6("http.get('https://a.io/1');");
        ImportModel b = LocustConverter.convert("from locust import HttpUser, task\nclass U(HttpUser):\n    host='https://b.io'\n"
                + "    @task\n    def t(self):\n        self.client.get('/x')\n", "l.py");
        List<ImportModel> l = new ArrayList<>();
        l.add(a);
        l.add(b);
        ConversionReport r = ConversionReport.build(l);
        assertEquals(2, r.files.size());
        assertTrue(r.tools.contains("k6") && r.tools.contains("Locust"));
        assertEquals(2, r.found);
    }

    @Test
    public void emptyAndLargeInputsAreHandled() {
        assertEquals(0, ConversionReport.build(new ArrayList<ImportModel>()).found);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            sb.append("http.get('https://a.io/").append(i).append("');\n");
        }
        ConversionReport r = ConversionReport.build(one(k6(sb.toString())));
        assertEquals(400, r.found);
        assertTrue(r.toText().contains("first 300 of 400"));
    }
}
