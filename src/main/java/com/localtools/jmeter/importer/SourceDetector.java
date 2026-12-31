package com.localtools.jmeter.importer;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides which converter a text/script file belongs to, from its extension <em>and</em> its content.
 * Files are only read as text - nothing in them is ever executed.
 */
final class SourceDetector {

    /** Largest source file that is read (protects against huge or hostile files). */
    static final long MAX_BYTES = 20L * 1024 * 1024;

    private static final Set<String> SCRIPT_EXT = new HashSet<>(Arrays.asList("js", "mjs", "ts", "py", "java", "scala", "kt", "kts", "c", "usr", "nlp", "xml"));

    private static final Pattern K6_IMPORT = Pattern.compile(
            "(?:from\\s*|require\\s*\\(\\s*|import\\s+)['\"]k6(?:/[\\w.-]+)*['\"]");
    private static final Pattern K6_HTTP_CALL = Pattern.compile(
            "\\bhttp\\s*\\.\\s*(?:get|post|put|patch|del|head|options|request|batch|asyncRequest)\\s*\\(");
    private static final Pattern K6_HINT = Pattern.compile(
            "export\\s+default\\s+(?:async\\s+)?function|export\\s+(?:const|let|var)\\s+options\\b|\\b__ENV\\b|\\b__VU\\b");

    private static final Pattern LOCUST_IMPORT = Pattern.compile(
            "(?m)^\\s*(?:from\\s+locust(?:\\.\\w+)*\\s+import|import\\s+locust)\\b");
    private static final Pattern LOCUST_CLIENT = Pattern.compile("\\bself\\.client\\.(?:get|post|put|patch|delete|head|options|request)\\s*\\(");
    private static final Pattern GATLING_IMPORT = Pattern.compile("import\\s+(?:static\\s+)?io\\.gatling\\.");
    private static final Pattern GATLING_CALL = Pattern.compile("\\bhttp\\s*\\(\\s*\"[^\"]*\"\\s*\\)\\s*\\.\\s*(?:get|post|put|patch|delete|head|options|httpRequest)\\s*\\(");

    private static final Pattern LR_CALL = Pattern.compile(
            "\\bweb_(?:url|submit_data|custom_request|link|image|submit_form|rest|text_link)\\s*\\(");
    private static final Pattern LR_HINT = Pattern.compile("\\blr_(?:start_transaction|think_time|eval_string)\\s*\\(|\\bAction\\s*\\(");
    private static final Pattern USR_HINT = Pattern.compile("(?im)^\\s*\\[(?:General|Actions)\\]");

    private SourceDetector() {
    }

    static String extension(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        return dot < 0 ? "" : n.substring(dot + 1);
    }

    /** True for extensions that hold script / source code (as opposed to HAR / Postman / OpenAPI documents). */
    static boolean isScript(String fileName) {
        return SCRIPT_EXT.contains(extension(fileName));
    }

    /** Decodes UTF-8 (with or without BOM) or UTF-16 (with BOM); returns null if bytes look binary. */
    static String decodeText(byte[] bytes) {
        if (bytes.length >= 2) {
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
            }
            if ((bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
            }
        }
        int check = Math.min(bytes.length, 8192);
        for (int i = 0; i < check; i++) {
            if (bytes[i] == 0) {
                return null;
            }
        }
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("\ufeff") ? s.substring(1) : s;
    }

    /** Reads a file as UTF-8 / UTF-16 text. Rejects oversized and binary files with a clear message. */
    static String readText(File file) throws IOException {
        long size = file.length();
        if (size > MAX_BYTES) {
            throw new IOException(file.getName() + " is larger than " + (MAX_BYTES / 1024 / 1024) + " MB and was not read.");
        }
        String s = decodeText(Files.readAllBytes(file.toPath()));
        if (s == null) {
            throw new IOException(file.getName() + " looks like a binary file, not a script.");
        }
        return s;
    }

    /** The converter type for a script, or {@code null} when the content is not recognised. */
    static Importer.Type detectScript(String fileName, String text) {
        String ext = extension(fileName);
        if (ext.equals("js") || ext.equals("mjs") || ext.equals("ts")) {
            if (K6_IMPORT.matcher(text).find()) {
                return Importer.Type.K6;
            }
            if (K6_HTTP_CALL.matcher(text).find() && K6_HINT.matcher(text).find()) {
                return Importer.Type.K6;
            }
        }
        if (ext.equals("nlp") || (ext.equals("xml") && NeoLoadConverter.looksLikeNeoLoad(text))) {
            return Importer.Type.NEOLOAD;
        }
        if (ext.equals("c") && (LR_CALL.matcher(text).find() || (LR_HINT.matcher(text).find() && text.contains("lr_")))) {
            return Importer.Type.LOADRUNNER;
        }
        if (ext.equals("usr") && USR_HINT.matcher(text).find()) {
            return Importer.Type.LOADRUNNER;
        }
        if (ext.equals("py")) {
            if (LOCUST_IMPORT.matcher(text).find() || LOCUST_CLIENT.matcher(text).find()) {
                return Importer.Type.LOCUST;
            }
        }
        if (ext.equals("java") || ext.equals("scala") || ext.equals("kt") || ext.equals("kts")) {
            if (GATLING_IMPORT.matcher(text).find() || GATLING_CALL.matcher(text).find()) {
                return Importer.Type.GATLING;
            }
        }
        return null;
    }

    /** User-facing explanation for a script that no converter recognised. */
    static String unknownMessage(String fileName) {
        String ext = extension(fileName);
        if (ext.equals("js") || ext.equals("mjs") || ext.equals("ts")) {
            return fileName + " is not recognised as a supported script: no k6 import (k6/http) and no http.get / http.post"
                    + " call with a k6 entry point was found.";
        }
        if (ext.equals("xml")) {
            return fileName + " is not recognised as a NeoLoad project resource: no user path, HTTP action or NeoLoad element found.";
        }
        if (ext.equals("c")) {
            return fileName + " is not recognised as a LoadRunner script: no web_url / web_submit_data / web_custom_request call found.";
        }
        if (ext.equals("usr")) {
            return fileName + " is not recognised as a LoadRunner project file (.usr): no [General] or [Actions] section found.";
        }
        if (ext.equals("py")) {
            return fileName + " is not recognised as a Locust file: no 'from locust import ...' and no self.client.get / post call found.";
        }
        if (ext.equals("java") || ext.equals("scala") || ext.equals("kt") || ext.equals("kts")) {
            return fileName + " is not recognised as a Gatling simulation: no io.gatling import and no http(\"name\").get(...) request found.";
        }
        return fileName + ": this file type is not supported.";
    }
}
