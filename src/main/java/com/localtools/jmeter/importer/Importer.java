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
        GATLING("Gatling simulation");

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
        if (SourceDetector.isScript(file.getName())) {
            return loadScript(file, type);
        }
        JsonObject root = readRoot(file);
        Type actual = detect(root);
        if (type != Type.AUTO && type != actual) {
            throw new IOException("This is a " + actual.shortName() + " file, but File type is set to "
                    + type.shortName() + ". Change File type to Auto-detect or " + actual.shortName() + ".");
        }
        Type t = actual;
        ImportModel m;
        switch (t) {
            case HAR:
                m = HarConverter.convert(root, file.getName());
                break;
            case OPENAPI:
                m = OpenApiConverter.convert(root, file.getName());
                break;
            default:
                m = PostmanConverter.convert(root, file.getName());
                break;
        }
        m.type = t;
        if (environment != null && t == Type.POSTMAN) {
            PostmanConverter.loadEnvironment(environment, m.variables);
        }
        return m;
    }

    /** Script sources (k6 ...): detected by extension and content, parsed statically, never executed. */
    private static ImportModel loadScript(File file, Type type) throws IOException {
        String text = SourceDetector.readText(file);
        Type actual = SourceDetector.detectScript(file.getName(), text);
        if (actual == null) {
            throw new IOException(SourceDetector.unknownMessage(file.getName()));
        }
        if (type != Type.AUTO && type != actual) {
            throw new IOException("This is a " + actual.shortName() + " script, but File type is set to "
                    + type.shortName() + ". Change File type to Auto-detect or " + actual.shortName() + ".");
        }
        ImportModel m;
        try {
            switch (actual) {
                case LOCUST:
                    m = LocustConverter.convert(text, file.getName());
                    break;
                case GATLING:
                    m = GatlingConverter.convert(text, file.getName());
                    break;
                default:
                    m = K6Converter.convert(text, file.getName());
            }
        } catch (RuntimeException | StackOverflowError e) {
            throw new IOException("Cannot convert " + file.getName() + ": " + e, e);
        }
        m.type = actual;
        return m;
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
