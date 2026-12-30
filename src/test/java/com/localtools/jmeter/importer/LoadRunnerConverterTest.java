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

public class LoadRunnerConverterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static ImportModel conv(String actionBody) {
        return LoadRunnerConverter.convert("Action()\n{\n" + actionBody + "\n\treturn 0;\n}\n", "Action.c");
    }

    private static File res(String name) throws Exception {
        return new File(LoadRunnerConverterTest.class.getResource("/loadrunner/" + name).toURI());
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
    public void specExampleMapsEveryField() throws Exception {
        ImportModel m = Importer.load(res("spec_example.c"), Importer.Type.AUTO, null);
        assertEquals(Importer.Type.LOADRUNNER, m.type);
        Req r = m.requests().get(0).req;
        assertEquals("https", r.parts()[0]);
        assertEquals("api.example.com", r.parts()[1]);
        assertEquals("/v1/users", r.parts()[3]);
        assertEquals("POST", r.method);
        assertEquals("Bearer abc123", header(r, "Authorization"));          // web_add_header
        assertEquals("application/json", header(r, "Content-Type"));        // EncType
        assertEquals("{\"name\":\"John\",\"age\":30}", r.body);
        assertTrue(r.warnings.isEmpty());
    }

    @Test
    public void webUrlWithQueryAndParameters() {
        Req r = conv("\tweb_url(\"home\", \"URL=http://{host}:8080/p?a=1&b={b}#frag\", \"Referer=http://x/\", \"Mode=HTML\", LAST);")
                .requests().get(0).req;
        assertEquals("GET", r.method);
        assertEquals("http://${host}:8080/p", r.url);
        assertEquals(2, r.query.size());
        assertEquals("${b}", r.query.get(1)[1]);
        assertEquals("http://x/", header(r, "Referer"));
    }

    @Test
    public void oneShotHeaderOnlyAppliesToTheNextRequestAutoHeaderPersists() {
        ImportModel m = conv("\tweb_add_auto_header(\"X-Auto\", \"1\");\n\tweb_add_header(\"X-Once\", \"2\");\n"
                + "\tweb_url(\"a\", \"URL=http://h.io/a\", LAST);\n\tweb_url(\"b\", \"URL=http://h.io/b\", LAST);\n"
                + "\tweb_revert_auto_header(\"X-Auto\");\n\tweb_url(\"c\", \"URL=http://h.io/c\", LAST);");
        List<ImportModel.Node> r = m.requests();
        assertEquals("2", header(r.get(0).req, "X-Once"));
        assertNull(header(r.get(1).req, "X-Once"));
        assertEquals("1", header(r.get(1).req, "X-Auto"));
        assertNull(header(r.get(2).req, "X-Auto"));
    }

    @Test
    public void submitDataFormMultipartAndGet() {
        ImportModel m = conv("\tweb_submit_data(\"f\", \"Action=http://h.io/login\", \"Method=POST\", ITEMDATA,\n"
                + "\t\t\"Name=user\", \"Value=bob\", ENDITEM, \"Name=pw\", \"Value=x y\", ENDITEM, LAST);\n"
                + "\tweb_submit_data(\"u\", \"Action=http://h.io/up\", \"EncType=multipart/form-data\", ITEMDATA,\n"
                + "\t\t\"Name=file\", \"Value=a.png\", \"File=yes\", ENDITEM, LAST);\n"
                + "\tweb_submit_data(\"s\", \"Action=http://h.io/search\", \"Method=GET\", ITEMDATA,\n"
                + "\t\t\"Name=q\", \"Value=a b\", ENDITEM, LAST);");
        List<ImportModel.Node> r = m.requests();
        assertEquals("POST", r.get(0).req.method);
        assertEquals(2, r.get(0).req.form.size());
        assertEquals("x y", r.get(0).req.form.get(1)[1]);
        assertTrue(r.get(1).req.multipart);
        assertFalse(r.get(1).req.warnings.isEmpty());
        assertEquals("GET", r.get(2).req.method);
        assertEquals("a%20b", r.get(2).req.query.get(0)[1]);
        assertTrue(r.get(2).req.form.isEmpty());
    }

    @Test
    public void customRequestMethodsAndBodyDefaults() {
        ImportModel m = conv("\tweb_custom_request(\"p\", \"URL=http://h.io/p\", \"Method=PATCH\", \"Body=x\", LAST);\n"
                + "\tweb_custom_request(\"d\", \"URL=http://h.io/d\", \"Method=DELETE\", LAST);\n"
                + "\tweb_custom_request(\"n\", \"URL=http://h.io/n\", \"Body=z\", LAST);\n"
                + "\tweb_custom_request(\"g\", \"URL=http://h.io/g\", LAST);");
        List<ImportModel.Node> r = m.requests();
        assertEquals("PATCH", r.get(0).req.method);
        assertEquals("DELETE", r.get(1).req.method);
        assertEquals("POST", r.get(2).req.method);                      // body but no Method: never turned into GET
        assertFalse(r.get(2).req.warnings.isEmpty());
        assertEquals("GET", r.get(3).req.method);
    }

    @Test
    public void cookiesBasicAuthAndThinkTime() {
        ImportModel m = conv("\tweb_add_cookie(\"sid=abc; DOMAIN=h.io\");\n\tweb_set_user(\"u\", \"p\", \"h.io:80\");\n"
                + "\tlr_think_time(3);\n\tweb_url(\"a\", \"URL=http://h.io/a\", LAST);\n\tweb_url(\"o\", \"URL=http://other.io/a\", LAST);");
        Req a = m.requests().get(0).req;
        assertEquals("sid=abc", header(a, "Cookie"));
        assertEquals("Basic dTpw", header(a, "Authorization"));
        assertEquals(3000, a.thinkTimeMs);
        assertNull(header(m.requests().get(1).req, "Cookie"));            // different host
        assertNull(header(m.requests().get(1).req, "Authorization"));
    }

    @Test
    public void correlationBecomesExtractors() {
        ImportModel m = conv("\tweb_reg_save_param(\"tok\", \"LB=token=\", \"RB=&\", \"Ord=2\", LAST);\n"
                + "\tweb_reg_save_param_regexp(\"ParamName=id\", \"RegExp=id\\\":(\\\\d+)\", LAST);\n"
                + "\tweb_reg_save_param_json(\"ParamName=j\", \"QueryString=$.a\", \"SelectAll=No\", \"Ordinal=1\", LAST);\n"
                + "\tweb_reg_save_param_xpath(\"ParamName=x\", \"QueryString=//user/id\", \"Ordinal=All\", LAST);\n"
                + "\tweb_url(\"a\", \"URL=http://h.io/a\", LAST);");
        Req r = m.requests().get(0).req;
        assertEquals(2, r.regexExtractors.size());
        assertEquals("tok", r.regexExtractors.get(0)[0]);
        assertEquals("token\\=(.*?)\\&", r.regexExtractors.get(0)[1]);
        assertEquals("2", r.regexExtractors.get(0)[3]);
        assertEquals("id", r.regexExtractors.get(1)[0]);
        assertEquals(1, r.jsonExtractors.size());
        assertEquals("j", r.jsonExtractors.get(0)[0]);
        assertEquals("$.a", r.jsonExtractors.get(0)[1]);
        assertEquals("1", r.jsonExtractors.get(0)[3]);
        assertEquals(1, r.xpathExtractors.size());
        assertEquals("x", r.xpathExtractors.get(0)[0]);
        assertEquals("//user/id", r.xpathExtractors.get(0)[1]);
        assertEquals("-1", r.xpathExtractors.get(0)[3]);
    }

    @Test
    public void prmParameterFileGeneratesCsvDataSetConfig() throws Exception {
        File dir = tmp.newFolder("lrproj");
        File usr = new File(dir, "Demo.usr");
        File act = new File(dir, "Action.c");
        File prm = new File(dir, "Demo.prm");
        Files.write(usr.toPath(), ("[General]\nType=Multi\nParameterFile=Demo.prm\n[Actions]\nAction=Action.c\n")
                .getBytes(StandardCharsets.UTF_8));
        Files.write(act.toPath(), ("Action()\n{\n\tweb_submit_data(\"login\", \"Action=https://a.io/login\", \"Method=POST\", ITEMDATA, "
                + "\"Name=u\", \"Value={user}\", ENDITEM, \"Name=p\", \"Value={pass}\", ENDITEM, \"Name=d\", \"Value={today}\", ENDITEM, LAST);\n"
                + "\treturn 0;\n}\n").getBytes(StandardCharsets.UTF_8));
        Files.write(prm.toPath(), ("[parameter:user]\nParamName=\"user\"\nType=\"Table\"\nTable=\"users.dat\"\n"
                + "ColumnName=\"user\"\nDelimiter=\"Tab\"\nStartRow=\"1\"\nOutOfRangePolicy=\"AbortVuser\"\n"
                + "[parameter:pass]\nParamName=\"pass\"\nType=\"Table\"\nTable=\"users.dat\"\nColumnName=\"pass\"\n"
                + "[parameter:today]\nParamName=\"today\"\nType=\"Date/Time\"\n").getBytes(StandardCharsets.UTF_8));
        ImportModel m = Importer.load(usr, Importer.Type.AUTO, null);
        assertEquals(1, m.csvParams.size());
        ImportModel.CsvParam cp = m.csvParams.get(0);
        assertEquals("users.dat", cp.filename);
        assertEquals("user,pass", cp.variableNames);
        assertEquals("\t", cp.delimiter);
        assertTrue(cp.ignoreFirstLine);
        assertFalse(cp.recycle);
        assertTrue(cp.stopThread);
        boolean dateWarn = false;
        boolean undefUser = false;
        for (String w : m.warnings) {
            dateWarn |= w.contains("${today}") && w.contains("Date/Time");
            undefUser |= w.contains("not defined in it") && w.contains("${user}");
        }
        assertTrue(dateWarn);
        assertFalse(undefUser);
    }

    @Test
    public void transactionsBecomePagesAndControlFlowIsFlagged() {
        ImportModel m = conv("\tlr_start_transaction(\"t1\");\n\tweb_url(\"a\", \"URL=http://h.io/a\", LAST);\n\tlr_end_transaction(\"t1\", LR_AUTO);\n"
                + "\tif (x > 1) {\n\t\tweb_url(\"b\", \"URL=http://h.io/b\", LAST);\n\t}\n\tfor (i = 0; i < 3; i++) { web_url(\"c\", \"URL=http://h.io/c\", LAST); }");
        assertTrue(m.root.children.get(0).children.get(0).page);
        assertEquals("t1", m.root.children.get(0).children.get(0).name);
        assertEquals(3, m.requests().size());
        assertFalse(m.requests().get(1).req.warnings.isEmpty());
        assertFalse(m.requests().get(2).req.warnings.isEmpty());
    }

    @Test
    public void unsupportedFunctionsAreReported() {
        ImportModel m = conv("\tweb_link(\"Next\", \"Text=Next\", LAST);\n\tweb_custom_function(\"x\");\n\tweb_url(\"a\", \"URL=http://h.io/a\", LAST);");
        assertEquals(1, m.requests().size());
        int notes = 0;
        for (String w : m.warnings) {
            if (w.contains("web_link") || w.contains("web_custom_function")) {
                notes++;
            }
        }
        assertEquals(2, notes);
    }

    @Test
    public void helperFunctionsAreInlinedAndMalformedCodeDoesNotCrash() {
        ImportModel m = LoadRunnerConverter.convert("login()\n{\n\tweb_url(\"l\", \"URL=http://h.io/login\", LAST);\n\treturn 0;\n}\n"
                + "Action()\n{\n\tlogin();\n\tint rc = web_url(\"b\", \"URL=http://h.io/b\", LAST);\n\tweb_url(\"broken\", \"URL=http://h.io/x\"\n}\n", "Action.c");
        assertTrue(m.requests().size() >= 2);
        assertEquals("http://h.io/login", m.requests().get(0).req.url);
    }

    @Test
    public void usrProjectReadsItsActionFilesInOrder() throws Exception {
        ImportModel m = Importer.load(res("shop/Shop.usr"), Importer.Type.AUTO, null);
        List<ImportModel.Node> r = m.requests();
        assertEquals(8, r.size());
        assertEquals("login", r.get(0).req.name);
        assertEquals(1, r.get(0).req.regexExtractors.size());
        assertEquals("Basic c3ZjOnB3", header(r.get(0).req, "Authorization"));
        assertEquals("lang=en", header(r.get(0).req, "Cookie"));
        assertEquals("application/json", header(r.get(0).req, "Accept"));            // auto header
        assertEquals("logout", r.get(7).req.name);
        assertEquals(3000, r.get(1).req.thinkTimeMs);
        assertEquals("abc", header(r.get(3).req, "X-Trace"));                         // one-shot header on the next request only
        assertNull(header(r.get(4).req, "X-Trace"));
        assertEquals("https://www.shop.io/api/profile/${userId}", r.get(3).req.url);
        assertEquals("v", r.get(3).req.query.get(0)[0]);
        boolean params = false;
        for (String w : m.warnings) {
            params |= w.contains("${username}");
        }
        assertTrue(params);                                                           // parameters from the .prm are reported
    }

    @Test
    public void missingActionFilesAreReportedNotFatal() throws Exception {
        File usr = tmp.newFile("A.usr");
        Files.write(usr.toPath(), "[General]\nType=Multi\n[Actions]\nAction=Action.c\n".getBytes(StandardCharsets.UTF_8));
        ImportModel m = Importer.load(usr, Importer.Type.AUTO, null);
        assertTrue(m.requests().isEmpty());
        assertFalse(m.warnings.isEmpty());
    }

    @Test
    public void usrCannotReadOutsideItsFolder() throws Exception {
        File secret = tmp.newFile("secret.c");
        Files.write(secret.toPath(), "Action(){ web_url(\"s\",\"URL=http://secret/\",LAST); }".getBytes(StandardCharsets.UTF_8));
        File dir = tmp.newFolder("proj");
        File usr = new File(dir, "A.usr");
        Files.write(usr.toPath(), "[General]\nType=Multi\n[Actions]\nAction=../secret.c\n".getBytes(StandardCharsets.UTF_8));
        ImportModel m = Importer.load(usr, Importer.Type.AUTO, null);
        assertTrue(m.requests().isEmpty());
    }

    @Test
    public void detectionRejectsPlainC() throws Exception {
        File f = tmp.newFile("main.c");
        Files.write(f.toPath(), "int main() { return 0; }".getBytes(StandardCharsets.UTF_8));
        try {
            Importer.load(f, Importer.Type.AUTO, null);
            fail("plain C must be rejected");
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("not recognised"));
        }
    }
}
