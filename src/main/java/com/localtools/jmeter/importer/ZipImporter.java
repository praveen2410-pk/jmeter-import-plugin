package com.localtools.jmeter.importer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import com.google.gson.JsonObject;

/**
 * Imports ZIP archives that contain scripts, project files and API definitions (k6, Locust, Gatling, LoadRunner,
 * NeoLoad, HAR, Postman, OpenAPI). Archives are read entirely <em>in memory</em> - nothing is ever extracted to
 * disk, so a hostile entry name cannot write outside any folder. Entry names are still validated (no "..", absolute
 * paths or drive letters), and size, entry-count, nesting and compression-ratio limits protect against zip bombs.
 * Nested archives are inspected recursively up to a fixed depth.
 */
final class ZipImporter {

    static final int MAX_ENTRIES = 5000;
    static final long MAX_ENTRY_BYTES = 20L * 1024 * 1024;
    static final long MAX_TOTAL_BYTES = 100L * 1024 * 1024;
    static final int MAX_DEPTH = 3;
    private static final long RATIO_LIMIT = 200;

    private static final Set<String> SCRIPT_EXT = new HashSet<>(Arrays.asList("js", "mjs", "ts", "py", "java", "scala", "kt",
            "kts", "c"));
    private static final Set<String> NOISE = new HashSet<>(Arrays.asList(".ds_store", "thumbs.db", "desktop.ini"));

    private ZipImporter() {
    }

    // ================================================================================ detection

    /** True for .zip files, and for any file that starts with the ZIP signature (a NeoLoad .nlp can be one). */
    static boolean isArchive(File f) {
        String ext = SourceDetector.extension(f.getName());
        if (ext.equals("zip")) {
            return true;
        }
        if (ext.equals("har") || ext.equals("json") || ext.equals("js") || ext.equals("py") || ext.equals("java")) {
            return false;
        }
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[4];
            return in.read(b) == 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4;
        } catch (IOException e) {
            return false;
        }
    }

    static boolean hasZipSignature(byte[] b) {
        return b.length >= 4 && b[0] == 'P' && b[1] == 'K' && b[2] == 3 && b[3] == 4;
    }

    // ================================================================================ reading

    private static final class Item {
        final String path;
        final byte[] data;
        Item(String path, byte[] data) { this.path = path; this.data = data; }
    }

    private static final class Budget {
        int entries;
        long bytes;
        boolean stopped;
    }

    /** Safe entry name, or null for names that must never be used. */
    static String safeName(String raw) {
        if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0) {
            return null;
        }
        String n = raw.replace('\\', '/');
        if (n.startsWith("/") || n.matches("^[A-Za-z]:.*")) {
            return null;
        }
        for (String seg : n.split("/")) {
            if (seg.equals("..")) {
                return null;
            }
        }
        return n;
    }

    static ImportModel load(File file, Importer.Type type) throws IOException {
        List<String> notes = new ArrayList<>();
        List<Item> items = new ArrayList<>();
        Budget budget = new Budget();
        try (InputStream in = new FileInputStream(file)) {
            readArchive(in, "", 0, items, budget, notes);
        } catch (IOException e) {
            throw new IOException(file.getName() + " could not be read as a ZIP archive: " + e.getMessage(), e);
        }
        return process(file.getName(), items, notes, type);
    }

    private static void readArchive(InputStream raw, String prefix, int depth, List<Item> out, Budget budget, List<String> notes)
            throws IOException {
        try (ZipInputStream zin = new ZipInputStream(raw, StandardCharsets.UTF_8)) {
            ZipEntry e;
            boolean any = false;
            while ((e = zin.getNextEntry()) != null) {
                any = true;
                if (budget.stopped) {
                    return;
                }
                if (++budget.entries > MAX_ENTRIES) {
                    budget.stopped = true;
                    notes.add("The archive has more than " + MAX_ENTRIES + " entries; the rest was not read.");
                    return;
                }
                if (e.isDirectory()) {
                    continue;
                }
                String name = safeName(e.getName());
                if (name == null) {
                    notes.add("Entry '" + printable(e.getName()) + "' has an unsafe path (parent folder, absolute path or drive letter)"
                            + " and was skipped.");
                    continue;
                }
                String base = name.substring(name.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
                if (NOISE.contains(base) || name.startsWith("__MACOSX/") || name.contains("/__MACOSX/")) {
                    continue;
                }
                String path = prefix + name;
                byte[] data = readBounded(zin, e, path, budget, notes);
                if (data == null) {
                    continue;
                }
                String ext = SourceDetector.extension(name);
                if ((ext.equals("zip") || hasZipSignature(data)) && !SCRIPT_EXT.contains(ext) && !ext.equals("json")
                        && !ext.equals("har") && !ext.equals("xml")) {
                    if (depth + 1 > MAX_DEPTH) {
                        notes.add("Nested archive '" + path + "' is more than " + MAX_DEPTH + " levels deep and was not opened.");
                    } else {
                        try {
                            readArchive(new ByteArrayInputStream(data), path + "/", depth + 1, out, budget, notes);
                        } catch (IOException ex) {
                            notes.add("Nested archive '" + path + "' could not be read (" + ex.getMessage() + ").");
                        }
                    }
                    continue;
                }
                out.add(new Item(path, data));
            }
            if (!any && depth == 0) {
                throw new IOException("the archive is empty or is not a valid ZIP file");
            }
        }
    }

    private static byte[] readBounded(ZipInputStream zin, ZipEntry e, String path, Budget budget, List<String> notes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long total = 0;
        int n;
        while ((n = zin.read(buf)) > 0) {
            total += n;
            if (total > MAX_ENTRY_BYTES) {
                notes.add("Entry '" + path + "' is larger than " + (MAX_ENTRY_BYTES / 1024 / 1024) + " MB uncompressed and was skipped.");
                drain(zin);
                return null;
            }
            if (budget.bytes + total > MAX_TOTAL_BYTES) {
                budget.stopped = true;
                notes.add("The archive expands to more than " + (MAX_TOTAL_BYTES / 1024 / 1024) + " MB; reading stopped at '" + path + "'.");
                return null;
            }
            long comp = e.getCompressedSize();
            if (comp > 0 && total > 1024 * 1024 && total / comp > RATIO_LIMIT) {
                notes.add("Entry '" + path + "' has a suspicious compression ratio (over " + RATIO_LIMIT + ":1) and was skipped.");
                drain(zin);
                return null;
            }
            bos.write(buf, 0, n);
        }
        budget.bytes += total;
        return bos.toByteArray();
    }

    private static void drain(ZipInputStream zin) {
        try {
            byte[] buf = new byte[16384];
            long drained = 0;
            while (zin.read(buf) > 0 && drained < MAX_ENTRY_BYTES * 2) {
                drained += buf.length;
            }
        } catch (IOException ignored) {
            // the entry is skipped anyway
        }
    }

    private static String printable(String s) {
        String t = s == null ? "" : s.replaceAll("[\\p{Cntrl}]", "?");
        return t.length() > 80 ? t.substring(0, 77) + "..." : t;
    }

    // ================================================================================ processing

    private static ImportModel process(String archiveName, List<Item> items, List<String> notes, Importer.Type selected)
            throws IOException {
        ImportModel merged = new ImportModel();
        merged.source = archiveName;
        merged.planName = archiveName.replaceAll("(?i)\\.(zip|nlp)$", "") + " (archive import)";
        boolean first = true;
        for (String n : notes) {
            merged.warn(n);
        }
        Map<String, Item> byPath = new LinkedHashMap<>();
        for (Item it : items) {
            byPath.put(it.path, it);
        }
        Set<String> consumed = new HashSet<>();
        List<String> ignored = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int converted = 0;

        // Pre-scan for Postman environment JSON files so they can be applied to Postman collections in the archive
        Map<String, JsonObject> postmanEnvs = new LinkedHashMap<>();
        for (Item it : items) {
            if (!SourceDetector.extension(it.path).equals("json")) {
                continue;
            }
            try {
                JsonObject root = Importer.readRootText(it.path, decode(it.data));
                if (root.has("values") && root.get("values").isJsonArray()
                        && !root.has("item") && !root.has("log") && !root.has("openapi") && !root.has("swagger")) {
                    postmanEnvs.put(it.path, root);
                    consumed.add(it.path);
                }
            } catch (IOException | RuntimeException ignoredEx) {
                // malformed JSON will be handled normally in the main loop
            }
        }
        Set<String> appliedEnvs = new HashSet<>();

        List<Item> ordered = new ArrayList<>(items);
        ordered.sort((a, b) -> {
            boolean ua = SourceDetector.extension(a.path).equals("usr");
            boolean ub = SourceDetector.extension(b.path).equals("usr");
            return ua == ub ? a.path.compareTo(b.path) : ua ? -1 : 1;
        });
        for (Item it : ordered) {
            if (consumed.contains(it.path)) {
                continue;
            }
            String ext = SourceDetector.extension(it.path);
            ImportModel m = null;
            try {
                m = convertEntry(it, ext, byPath, consumed, postmanEnvs, appliedEnvs, selected, ignored, skipped);
            } catch (IOException | RuntimeException ex) {
                skipped.add(it.path + ": " + ex.getMessage());
            }
            if (m == null) {
                continue;
            }
            converted++;
            ImportModel.Node folder = ImportModel.Node.folder(it.path);
            folder.children.addAll(m.root.children);
            merged.root.children.add(folder);
            for (String w : m.warnings) {
                merged.warn(it.path + ": " + w);
            }
            for (Map.Entry<String, String> v : m.variables.entrySet()) {
                merged.variables.putIfAbsent(v.getKey(), v.getValue());
            }
            merged.csvParams.addAll(m.csvParams);
            merged.containedTypes.add(m.type);
            if (first) {
                merged.type = m.type;
                first = false;
            }
        }
        for (String envPath : postmanEnvs.keySet()) {
            if (!appliedEnvs.contains(envPath)) {
                ignored.add(envPath + " (Postman environment, no matching collection in archive)");
            }
        }
        for (String s : skipped) {
            merged.warn("Skipped: " + s);
        }
        if (!ignored.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < Math.min(10, ignored.size()); i++) {
                sb.append(i > 0 ? ", " : "").append(ignored.get(i));
            }
            merged.warn(ignored.size() + " file(s) in the archive are not scripts or API definitions and were ignored (" + sb
                    + (ignored.size() > 10 ? ", ..." : "") + ").");
        }
        if (converted == 0) {
            StringBuilder why = new StringBuilder();
            for (int i = 0; i < Math.min(5, skipped.size()); i++) {
                why.append("\n - ").append(skipped.get(i));
            }
            throw new IOException("No supported script, project file or API definition was found in " + archiveName + " ("
                    + items.size() + " file(s) inspected)." + why
                    + (notes.isEmpty() ? "" : "\n - " + notes.get(0)));
        }
        return merged;
    }

    private static ImportModel convertEntry(Item it, String ext, Map<String, Item> byPath, Set<String> consumed,
            Map<String, JsonObject> postmanEnvs, Set<String> appliedEnvs,
            Importer.Type selected, List<String> ignored, List<String> skipped) throws IOException {
        String text;
        if (ext.equals("har") || ext.equals("json") || ext.equals("yaml") || ext.equals("yml")) {
            text = decode(it.data);
            JsonObject root;
            try {
                root = Importer.readRootText(it.path, text);
            } catch (IOException e) {
                ignored.add(it.path);
                return null;
            }
            Importer.Type actual;
            try {
                actual = Importer.detect(root);
            } catch (IOException e) {
                if (NeoLoadConverter.looksLikeNeoLoad(root)) {
                    return filter(Importer.convertNeoLoad(it.path, text), selected, it.path, skipped);
                }
                ignored.add(it.path);
                return null;
            }
            if (actual == Importer.Type.POSTMAN && root.has("values") && !root.has("item")) {
                ignored.add(it.path + " (Postman environment)");
                return null;
            }
            if (selected != Importer.Type.AUTO && selected != actual) {
                skipped.add(it.path + " is a " + actual.shortName() + " file; File type is set to " + selected.shortName() + ".");
                return null;
            }
            ImportModel m = Importer.convertStructured(it.path, root, actual, Importer.Type.AUTO, null);
            if (actual == Importer.Type.POSTMAN && !postmanEnvs.isEmpty()) {
                String dir = it.path.contains("/") ? it.path.substring(0, it.path.lastIndexOf('/') + 1) : "";
                List<Map.Entry<String, JsonObject>> matching = new ArrayList<>();
                for (Map.Entry<String, JsonObject> ev : postmanEnvs.entrySet()) {
                    String evDir = ev.getKey().contains("/") ? ev.getKey().substring(0, ev.getKey().lastIndexOf('/') + 1) : "";
                    if (evDir.equals(dir)) {
                        matching.add(ev);
                    }
                }
                if (matching.isEmpty() && postmanEnvs.size() == 1) {
                    matching.addAll(postmanEnvs.entrySet());
                }
                for (Map.Entry<String, JsonObject> ev : matching) {
                    PostmanConverter.loadEnvironment(ev.getValue(), m.variables);
                    appliedEnvs.add(ev.getKey());
                    m.warn("Applied Postman environment '" + ev.getKey() + "' from archive.");
                }
            }
            return m;
        }
        boolean script = SCRIPT_EXT.contains(ext) || ext.equals("usr") || ext.equals("nlp") || ext.equals("xml");
        if (!script) {
            ignored.add(it.path);
            return null;
        }
        text = decode(it.data);
        if (isBinary(it.data)) {
            if (ext.equals("nlp")) {
                skipped.add(it.path + " is a binary NeoLoad project that cannot be read - export it as XML or as-code YAML.");
            } else {
                ignored.add(it.path);
            }
            return null;
        }
        Importer.Type actual = SourceDetector.detectScript(it.path, text);
        if (actual == null) {
            if (ext.equals("xml")) {
                ignored.add(it.path);
            } else {
                skipped.add(SourceDetector.unknownMessage(it.path));
            }
            return null;
        }
        if (selected != Importer.Type.AUTO && selected != actual) {
            skipped.add(it.path + " is a " + actual.shortName() + " file; File type is set to " + selected.shortName() + ".");
            return null;
        }
        final String dir = it.path.contains("/") ? it.path.substring(0, it.path.lastIndexOf('/') + 1) : "";
        LoadRunnerConverter.Resolver resolver = new LoadRunnerConverter.Resolver() {
            @Override
            public String read(String name) {
                String safe = safeName(name);
                if (safe == null) {
                    return null;
                }
                String want = (dir + safe).toLowerCase(Locale.ROOT);
                for (Map.Entry<String, Item> e : byPath.entrySet()) {
                    if (e.getKey().toLowerCase(Locale.ROOT).equals(want)) {
                        consumed.add(e.getKey());
                        return decode(e.getValue().data);
                    }
                }
                return null;
            }
        };
        return Importer.convertScript(it.path, text, Importer.Type.AUTO, resolver);
    }

    private static ImportModel filter(ImportModel m, Importer.Type selected, String path, List<String> skipped) {
        if (selected != Importer.Type.AUTO && selected != m.type) {
            skipped.add(path + " is a " + m.type.shortName() + " file; File type is set to " + selected.shortName() + ".");
            return null;
        }
        return m;
    }

    private static String decode(byte[] data) {
        String s = new String(data, StandardCharsets.UTF_8);
        return s.startsWith("\ufeff") ? s.substring(1) : s;
    }

    private static boolean isBinary(byte[] data) {
        int n = Math.min(data.length, 8192);
        for (int i = 0; i < n; i++) {
            if (data[i] == 0) {
                return true;
            }
        }
        return false;
    }
}
