package com.localtools.jmeter.importer;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns a Postman script (JavaScript) into a Groovy script for a JSR223 processor.
 * The light rewrite covers the common syntax differences; the pm.* API itself is provided at runtime by
 * the "Postman compatibility" shim (postman_shim.groovy). The original code is kept as a comment.
 */
final class ScriptConverter {

    private static final Pattern TEMPLATE = Pattern.compile("`([^`]*)`");

    private ScriptConverter() {
    }

    static String toGroovy(String js) {
        String s = js.replace("\r\n", "\n");
        s = templates(s);
        s = s.replaceAll("\\b(?:const|let|var)\\s+", "def ");
        s = destructure(s);
        s = s.replaceAll("for\\s*\\(\\s*def\\s+(\\w+)\\s+of\\s+", "for (def $1 : ");
        s = s.replace("JSON.parse(", "new groovy.json.JsonSlurper().parseText(");
        s = s.replace("JSON.stringify(", "groovy.json.JsonOutput.toJson(");
        s = s.replaceAll("\\bconsole\\.(?:log|info|debug)\\(", "log.info(");
        s = s.replaceAll("\\bconsole\\.warn\\(", "log.warn(");
        s = s.replaceAll("\\bconsole\\.error\\(", "log.error(");
        s = s.replaceAll("function\\s*\\(\\s*\\)\\s*\\{", "{ ->");
        s = s.replaceAll("function\\s*\\(\\s*(\\w+(?:\\s*,\\s*\\w+)*)\\s*\\)\\s*\\{", "{ $1 ->");
        s = s.replaceAll("\\(\\s*\\)\\s*=>\\s*\\{", "{ ->");
        s = s.replaceAll("\\(\\s*(\\w+(?:\\s*,\\s*\\w+)*)\\s*\\)\\s*=>\\s*\\{", "{ $1 ->");
        s = s.replaceAll("\\b(\\w+)\\s*=>\\s*\\{", "{ $1 ->");
        s = s.replace("===", "==").replace("!==", "!=");
        s = s.replaceAll("\\bnew Date\\(\\)\\.getTime\\(\\)|\\bDate\\.now\\(\\)", "System.currentTimeMillis()");
        s = s.replaceAll("\\.length\\b(?!\\s*\\()", ".size()");
        s = s.replace(".includes(", ".contains(").replace(".push(", ".add(");
        s = s.replaceAll("\\.to\\.equals\\(", ".to.equal(");
        s = s.replaceAll("\\.true\\b(?!\\s*\\()", ".isTrue()");
        s = s.replaceAll("\\.false\\b(?!\\s*\\()", ".isFalse()");
        s = s.replaceAll("\\.null\\b(?!\\s*\\()", ".isNull()");
        s = s.replaceAll("\\.undefined\\b(?!\\s*\\()", ".isUndefined()");
        return s;
    }

    /** Full script text for a JSR223 element. */
    static String build(String js, String title, boolean testScript) {
        StringBuilder sb = new StringBuilder();
        sb.append("// ").append(title).append(" (generated from a Postman script)\n");
        sb.append("// The original code is kept in the comment at the bottom. Review lines marked by errors in jmeter.log.\n");
        sb.append("def pm = vars.getObject('__pm')\n");
        sb.append("if (pm == null) { throw new IllegalStateException('Postman compatibility element is missing from the Thread Group') }\n");
        sb.append("def postman = pm.legacy\n");
        sb.append("def parseInt = { v, r = 10 -> Integer.parseInt(String.valueOf(v).trim(), r as int) }\n");
        sb.append("def parseFloat = { v -> Double.parseDouble(String.valueOf(v).trim()) }\n");
        if (testScript) {
            sb.append("def tests = pm.legacyTests\n");
            sb.append("def responseBody = pm.response.text()\n");
            sb.append("def responseCode = [code: pm.response.code]\n");
        }
        sb.append('\n').append(toGroovy(js)).append("\n\n");
        sb.append("/* ===== Original Postman script =====\n")
          .append(js.replace("*/", "* /"))
          .append("\n===== */\n");
        return sb.toString();
    }

    private static final Pattern DESTRUCTURE = Pattern.compile("(?m)^([ \\t]*)def\\s*\\{\\s*([A-Za-z0-9_,\\s]+?)\\s*}\\s*=\\s*([^;\\n]+);?");

    private static String destructure(String s) {
        Matcher m = DESTRUCTURE.matcher(s);
        StringBuffer sb = new StringBuffer();
        int idx = 0;
        while (m.find()) {
            String indent = m.group(1);
            String tmp = "_d" + (idx++);
            StringBuilder rep = new StringBuilder();
            rep.append(indent).append("def ").append(tmp).append(" = ").append(m.group(3).trim());
            for (String raw : m.group(2).split(",")) {
                String name = raw.trim();
                if (!name.isEmpty()) {
                    rep.append('\n').append(indent).append("def ").append(name).append(" = ").append(tmp).append("?.").append(name);
                }
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String templates(String s) {
        Matcher m = TEMPLATE.matcher(s);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String g = m.group(1);
            String rep = g.indexOf('\n') >= 0 ? "\"\"\"" + g + "\"\"\"" : "\"" + g.replace("\"", "\\\"") + "\"";
            m.appendReplacement(sb, Matcher.quoteReplacement(rep));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
