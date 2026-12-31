package com.localtools.jmeter.importer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.util.JMeterUtils;
import org.apache.jorphan.collections.HashTree;

/**
 * Headless converter for CI pipelines. Run with JMeter on the classpath, e.g.
 * <pre>java -Djmeter.home=%JMETER_HOME% -cp "%JMETER_HOME%/lib/*;%JMETER_HOME%/lib/ext/*" \
 *   com.localtools.jmeter.importer.Cli collection.json -o plan.jmx --timers --assertions</pre>
 */
public final class Cli {

    private Cli() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        List<File> inputs = new ArrayList<>();
        File out = null;
        File env = null;
        Importer.Type type = Importer.Type.AUTO;
        ImportOptions o = new ImportOptions();
        Set<String> excluded = new HashSet<>();
        String reportTarget = null;

        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ((a.equals("-o") || a.equals("--out") || a.equals("--env") || a.equals("--type")
                    || a.equals("--threads") || a.equals("--ramp-up") || a.equals("--loops")
                    || a.equals("--base-url") || a.equals("--exclude-host") || a.equals("--report"))
                    && i + 1 >= args.length) {
                System.err.println("Missing value for option: " + a);
                usage();
                System.exit(2);
            }
            switch (a) {
                case "-h": case "--help": usage(); return;
                case "-o": case "--out": out = new File(args[++i]); break;
                case "--env": env = new File(args[++i]); break;
                case "--type":
                    try {
                        type = Importer.Type.valueOf(args[++i].toUpperCase(java.util.Locale.ROOT));
                    } catch (IllegalArgumentException ex) {
                        System.err.println("Unknown --type value. Expected: postman|har|openapi|k6|locust|gatling|loadrunner|neoload");
                        System.exit(2);
                    }
                    break;
                case "--threads": o.threads = Integer.parseInt(args[++i]); break;
                case "--ramp-up": o.rampUp = Integer.parseInt(args[++i]); break;
                case "--loops": o.loops = Integer.parseInt(args[++i]); break;
                case "--base-url": o.baseUrl = args[++i]; break;
                case "--exclude-host": excluded.add(args[++i]); break;
                case "--timers": o.addTimers = true; break;
                case "--cookies": o.addCookieManager = true; break;
                case "--defaults": o.addHttpDefaults = true; break;
                case "--assertions": o.addAssertions = true; break;
                case "--skip-static": o.skipStatic = true; break;
                case "--no-pages": o.groupByPage = false; break;
                case "--host-var": o.hostVariable = true; break;
                case "--csv": o.csvVariables = true; break;
                case "--scripts": o.scripts = true; break;
                case "--no-graphql": o.graphqlSampler = false; break;
                case "--report": reportTarget = args[++i]; break;
                default: inputs.add(new File(a));
            }
        }
        if (inputs.isEmpty()) {
            usage();
            System.exit(2);
        }

        String home = System.getProperty("jmeter.home", System.getenv("JMETER_HOME"));
        if (home == null) {
            System.err.println("Set JMETER_HOME or pass -Djmeter.home=<path to JMeter>.");
            System.exit(2);
        }
        JMeterUtils.setJMeterHome(home);
        JMeterUtils.loadJMeterProperties(new File(home, "bin/jmeter.properties").getPath());
        JMeterUtils.initLocale();
        SaveService.loadProperties();

        List<ImportModel> models = new ArrayList<>();
        for (File f : inputs) {
            ImportModel m = Importer.load(f, type, env);
            for (ImportModel.Node n : m.requests()) {
                if (excluded.contains(n.req.host())) {
                    n.selected = false;
                }
            }
            models.add(m);
        }
        File first = inputs.get(0);
        String base = first.getName().replaceFirst("\\.[^.]+$", "");
        if (out == null) {
            out = new File(first.getAbsoluteFile().getParentFile(), base + ".jmx");
        }
        File csv = new File(out.getAbsoluteFile().getParentFile(), base + "_variables.csv");
        HashTree tree = PlanWriter.write(models, o, csv);
        try (OutputStream os = new FileOutputStream(out)) {
            SaveService.saveTree(tree, os);
        }
        System.out.println("Written " + out.getAbsolutePath());
        ConversionReport report = ConversionReport.build(models);
        System.out.println(report.oneLine());
        if (reportTarget != null) {
            if (reportTarget.equals("-")) {
                System.out.println();
                System.out.println(report.toText());
            } else {
                java.nio.file.Files.write(new File(reportTarget).toPath(), report.toText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                System.out.println("Report written to " + new File(reportTarget).getAbsolutePath());
            }
        }
    }

    private static void usage() {
        System.out.println("Usage: Cli <file>... [-o out.jmx] [--env env.json] [--type postman|har|openapi|k6|locust|gatling|loadrunner|neoload]\n"
                + "  [--threads N] [--ramp-up S] [--loops N] [--base-url URL] [--exclude-host H]\n"
                + "  [--timers] [--cookies] [--defaults] [--assertions] [--skip-static] [--no-pages]\n"
                + "  [--host-var] [--csv] [--scripts] [--no-graphql] [--report <file|->]");
    }
}
