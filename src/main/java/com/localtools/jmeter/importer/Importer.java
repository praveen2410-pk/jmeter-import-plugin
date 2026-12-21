package com.localtools.jmeter.importer;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Reads a file, detects its format and converts it into an {@link ImportModel}. */
public final class Importer {

    public enum Type {
        AUTO("Auto-detect"),
        POSTMAN("Postman collection"),
        HAR("HAR file"),
        OPENAPI("Swagger / OpenAPI"),
        K6("k6 script"),
        LOCUST("Locust script"),
        GATLING("Gatling simulation"),
        LOADRUNNER("LoadRunner script"),
        NEOLOAD("NeoLoad project");

        private final String label;

        Type(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        /** Short name used in messages and lists. */
        public String shortName() {
            switch (this) {
                case POSTMAN: return "Postman";
                case OPENAPI: return "OpenAPI";
                case HAR: return "HAR";
                case K6: return "k6";
                case LOCUST: return "Locust";
                case GATLING: return "Gatling";
                case LOADRUNNER: return "LoadRunner";
                case NEOLOAD: return "NeoLoad";
                default: return "Auto";
            }
        }

        @Override
        public String toString() {
            return label;
        }
    }

    private Importer() {
    }

    public static ImportModel load(File file, Type type, File environment) throws IOException {
        String name = file.getName();
        if (ZipImporter.isArchive(file)) {
            return ZipImporter.load(file, type);
        }
        if (SourceDetector.isScript(name)) {
            String text;
            try {
                text = SourceDetector.readText(file);
            } catch (IOException e) {
                if (SourceDetector.extension(name).equals("nlp")) {
                    throw new IOException(name + " is a binary NeoLoad project and cannot be read. Export the project from NeoLoad"
                            + " (a zip of XML resources, or as-code YAML) and import that instead.", e);
                }
                throw e;
            }
            return convertScript(name, text, type, siblingResolver(file));
        }
        JsonObject root = readRoot(file);
        Type actual;
        try {
            actual = detect(root);
        } catch (IOException e) {
            if (NeoLoadConverter.looksLikeNeoLoad(root) && (type == Type.AUTO || type == Type.NEOLOAD)) {
                return convertNeoLoad(name, SourceDetector.readText(file));
            }
            throw e;
        }
        return convertStructured(name, root, actual, type, environment);
    }

    /** Postman / HAR / OpenAPI documents that are already parsed. */
    static ImportModel convertStructured(String name, JsonObject root, Type actual, Type selected, File environment) throws IOException {
        if (selected != Type.AUTO && selected != actual) {
            throw new IOException("This is a " + actual.shortName() + " file, but File type is set to "
                    + selected.shortName() + ". Change File type to Auto-detect or " + actual.shortName() + ".");
        }
        ImportModel m;
        switch (actual) {
            case HAR:
                m = HarConverter.convert(root, name);
                break;
            case OPENAPI:
                m = OpenApiConverter.convert(root, name);
                break;
            default:
                m = PostmanConverter.convert(root, name);
                break;
        }
        m.type = actual;
        if (environment != null && actual == Type.POSTMAN) {
            PostmanConverter.loadEnvironment(environment, m.variables);
        }
        return m;
    }

    static ImportModel convertNeoLoad(String name, String text) throws IOException {
        ImportModel m;
        try {
            m = NeoLoadConverter.convert(text, name);
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("Cannot convert " + name + ": " + e, e);
        }
        m.type = Type.NEOLOAD;
        return m;
    }

    /** Script sources and project files: detected by extension and content, parsed statically, never executed. */
    static ImportModel convertScript(String name, String text, Type type, LoadRunnerConverter.Resolver resolver) throws IOException {
        Type actual = SourceDetector.detectScript(name, text);
        if (actual == null) {
            throw new IOException(SourceDetector.unknownMessage(name));
        }
        if (type != Type.AUTO && type != actual) {
            throw new IOException("This is a " + actual.shortName() + " script, but File type is set to "
                    + type.shortName() + ". Change File type to Auto-detect or " + actual.shortName() + ".");
        }
        if (actual == Type.NEOLOAD) {
            return convertNeoLoad(name, text);
        }
        ImportModel m;
        try {
            switch (actual) {
                case LOCUST:
                    m = LocustConverter.convert(text, name);
                    break;
                case GATLING:
                    m = GatlingConverter.convert(text, name);
                    break;
                case LOADRUNNER:
                    m = name.toLowerCase(Locale.ROOT).endsWith(".usr")
                            ? LoadRunnerConverter.convertProject(text, name, resolver)
                            : LoadRunnerConverter.convert(text, name);
                    break;
                default:
                    m = K6Converter.convert(text, name);
            }
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("Cannot convert " + name + ": " + e, e);
        }
        m.type = actual;
        return m;
    }

    /** Parses an in-memory JSON / YAML / HAR document (used for archive entries). */
    static JsonObject readRootText(String name, String text) throws IOException {
        String n = name.toLowerCase(Locale.ROOT);
        try {
            JsonElement e;
            if (n.endsWith(".yaml") || n.endsWith(".yml")) {
                Object y = new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
                e = new Gson().toJsonTree(y);
            } else {
                e = JsonParser.parseString(text);
            }
            if (e == null || !e.isJsonObject()) {
                throw new IOException("The file does not contain a JSON/YAML object.");
            }
            return e.getAsJsonObject();
        } catch (RuntimeException ex) {
            throw new IOException("Cannot parse " + name + ": " + ex.getMessage(), ex);
        }
    }

    /** Reads files that sit next to a project file (LoadRunner action files); never leaves that folder. */
    private static LoadRunnerConverter.Resolver siblingResolver(File projectFile) {
        final File dir = projectFile.getAbsoluteFile().getParentFile();
        return new LoadRunnerConverter.Resolver() {
            @Override
            public String read(String name) {
                try {
                    if (name == null || name.contains("..") || name.contains("/") || name.contains("\\") || name.contains(":")) {
                        return null;
                    }
                    File f = new File(dir, name);
                    if (!f.isFile()) {
                        File[] all = dir.listFiles();
                        f = null;
                        if (all != null) {
                            for (File c : all) {
                                if (c.isFile() && c.getName().equalsIgnoreCase(name)) {
                                    f = c;
                                    break;
                                }
                            }
                        }
                        if (f == null) {
                            return null;
                        }
                    }
                    if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath() + File.separator)) {
                        return null;
                    }
                    return SourceDetector.readText(f);
                } catch (IOException e) {
                    return null;
                }
            }
        };
    }

    public static Type detect(JsonObject root) throws IOException {
        if (root.has("log") && root.get("log").isJsonObject()) {
            return Type.HAR;
        }
        if (root.has("openapi") || root.has("swagger")) {
            return Type.OPENAPI;
        }
        if (root.has("item") || root.has("info")) {
            return Type.POSTMAN;
        }
        throw new IOException("Unrecognised file: expected a Postman collection, a HAR file, a Swagger/OpenAPI document or a supported script.");
    }

    static JsonObject readRoot(File file) throws IOException {
        String n = file.getName().toLowerCase(Locale.ROOT);
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            JsonElement e;
            if (n.endsWith(".yaml") || n.endsWith(".yml")) {
                Object y = new Yaml(new SafeConstructor(new LoaderOptions())).load(r);
                e = new Gson().toJsonTree(y);
            } else {
                e = JsonParser.parseReader(r);
            }
            if (e == null || !e.isJsonObject()) {
                throw new IOException("The file does not contain a JSON/YAML object.");
            }
            return e.getAsJsonObject();
        } catch (RuntimeException ex) {
            throw new IOException("Cannot parse " + file.getName() + ": " + ex.getMessage(), ex);
        }
    }
}
