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

    private static final Set<String> SCRIPT_EXT = new HashSet<>(Arrays.asList("js", "mjs", "ts"));

    private static final Pattern K6_IMPORT = Pattern.compile(
            "(?:from\\s*|require\\s*\\(\\s*|import\\s+)['\"]k6(?:/[\\w.-]+)*['\"]");
    private static final Pattern K6_HTTP_CALL = Pattern.compile(
            "\\bhttp\\s*\\.\\s*(?:get|post|put|patch|del|head|options|request|batch|asyncRequest)\\s*\\(");
    private static final Pattern K6_HINT = Pattern.compile(
            "export\\s+default\\s+(?:async\\s+)?function|export\\s+(?:const|let|var)\\s+options\\b|\\b__ENV\\b|\\b__VU\\b");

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

    /** Reads a file as UTF-8 text. Rejects oversized and binary files with a clear message. */
    static String readText(File file) throws IOException {
        long size = file.length();
        if (size > MAX_BYTES) {
            throw new IOException(file.getName() + " is larger than " + (MAX_BYTES / 1024 / 1024) + " MB and was not read.");
        }
        byte[] bytes = Files.readAllBytes(file.toPath());
        int check = Math.min(bytes.length, 8192);
        for (int i = 0; i < check; i++) {
            if (bytes[i] == 0) {
                throw new IOException(file.getName() + " looks like a binary file, not a script.");
            }
        }
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("\ufeff") ? s.substring(1) : s;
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
        return null;
    }

    /** User-facing explanation for a script that no converter recognised. */
    static String unknownMessage(String fileName) {
        String ext = extension(fileName);
        if (ext.equals("js") || ext.equals("mjs") || ext.equals("ts")) {
            return fileName + " is not recognised as a supported script: no k6 import (k6/http) and no http.get / http.post"
                    + " call with a k6 entry point was found.";
        }
        return fileName + ": this file type is not supported.";
    }
}
