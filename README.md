# JMeter Script Importer

[![Version](https://img.shields.io/badge/version-1.3.1-blue.svg)](CHANGELOG.md)
[![JMeter](https://img.shields.io/badge/Apache%20JMeter-5.6.3-orange.svg)](https://jmeter.apache.org/)
[![Java](https://img.shields.io/badge/Java-8%2B-red.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

Import **Postman**, **HAR**, **Swagger / OpenAPI**, **k6**, **Locust**, **Gatling**, **LoadRunner**, **NeoLoad**, and **ZIP archives** into Apache JMeter as ready-to-run `.jmx` test plans — completely offline. Scripts are parsed, never executed.

## Supported formats

| Format | Files | Highlights |
|---|---|---|
| **Postman v2.0 / v2.1** | `.json` | Environments (including inside ZIP), auth, GraphQL, scripts → Groovy JSR223 |
| **HAR 1.2** | `.har`, `.json` | Pages, think times, status assertions, static-file filter, header cleanup |
| **Swagger / OpenAPI 2.0 & 3.x** | `.json`, `.yaml`, `.yml` | `$ref` resolution, server variables, sample bodies, security schemes |
| **k6** | `.js`, `.mjs`, `.ts` | `res.json()` & destructuring → JSON Extractors, groups, `sleep`, `check`, `__ENV` |
| **Locust** | `.py` | `HttpUser` / `TaskSet`, `r.json()` → JSON Extractors, `wait_time`, `catch_response` |
| **Gatling** | `.java`, `.scala`, `.kt`, `.kts` | `jsonPath` / `xpath` / `regex` / `header` / `bodyString` extractors, CSV/TSV feeders, `substring` assertions |
| **LoadRunner / VuGen** | `.c`, `.usr` (+ `.prm`) | `.prm` Table → CSV Data Set Config, regex/JSON/XPath/header correlation, `web_reg_find` assertions |
| **NeoLoad** *(best effort)* | `.nlp`, `.xml`, `.json`, `.yaml`, `.yml` | User paths, transactions, delays, servers, HTTP requests |
| **ZIP archives** | `.zip` (and ZIP `.nlp`) | Safe in-memory import of any mix of the above; auto-applies Postman environments |

## Key features

- **One clean window:** single-instance, resizable/maximizable, fits small screens, with preview table, host filter, options, and conversion report.
- **Direct-run ready:** splits protocol/host/port/path properly, strips unsafe headers (`Host`, `Content-Length`, `Connection`, `:...`), sets UTF-8 encoding, and infers JSON/XML `Content-Type`.
- **Correlation & data:** creates Regular Expression, JSON, and XPath2 Extractors, Response Assertions, and CSV Data Set Configs where supported.
- **Conversion report:** view, copy, or save warnings grouped by kind before generating the `.jmx`.
- **Resilient parsing:** handles UTF-8/UTF-16 BOMs and reports malformed entries or unsupported code as clear warnings instead of crashing.

## Installation

### Manual (offline)
1. Download `jmeter-import-plugin-1.3.0.jar` from [Releases](https://github.com/praveen2410-pk/jmeter-import-plugin/releases).
2. Copy it to `<JMETER_HOME>/lib/ext/` (remove older versions).
3. Restart JMeter.

### JMeter Plugins Manager
Add this line to `<JMETER_HOME>/bin/user.properties` and restart JMeter:

```properties
jpgc.repo.address=https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json
```

Then open **Options > Plugins Manager > Available Plugins**, search for **Script Importer**, and install.

## Usage

1. Open **Tools > Import Script (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)**.
2. Click **Add file(s)** (and optionally **Browse** for a Postman environment).
3. Review requests, hosts, **Options**, and the **Conversion report** tab.
4. Pick **Replace current plan**, **Merge into current plan**, or **Save .jmx only**, then click **Import**.

Sample scripts for every format are in [`docs/samples`](docs/samples).

![Tools menu](docs/images/tools-menu.png)

![Import dialog](docs/images/import-dialog.png)

![Import preview](docs/images/import-preview.png)

## Command line (CI)

```bash
java -Djmeter.home=$JMETER_HOME \
     -cp "$JMETER_HOME/lib/*:$JMETER_HOME/lib/ext/*" \
     com.localtools.jmeter.importer.Cli collection.json \
     --env dev.postman_environment.json -o plan.jmx \
     --threads 10 --loops 5 --assertions --cookies --report report.txt
```

Options: `--type postman|har|openapi|k6|locust|gatling|loadrunner|neoload`, `-o` / `--out`, `--env`, `--report <file|->`, `--threads`, `--ramp-up`, `--loops`, `--base-url`, `--exclude-host`, `--timers`, `--cookies`, `--defaults`, `--assertions`, `--skip-static`, `--no-pages`, `--host-var`, `--csv`, `--scripts`, `--no-graphql`.

## Build from source

Requires JDK 8+ and Maven 3.6+:

```bash
mvn clean package
```

Output: `target/jmeter-import-plugin-1.3.0.jar` (134 unit & integration tests; pass `-Djmeter.home=<path>` to run full JMX reload checks).

## Roadmap

| Phase | Summary | Status |
|---|---|---|
| 1–2 | Auto-detection, warnings, k6, Locust, Gatling Java | Released in 1.1.1 |
| 3–5 | Gatling Scala/Kotlin, LoadRunner, NeoLoad, ZIP import, conversion report | Released in 1.2.0 |
| 6 | LoadRunner `.prm` CSV configs, JSON/XPath/header extractors, Postman envs in ZIP, UI & direct-run hardening | Released in 1.3.0 |

See [CHANGELOG.md](CHANGELOG.md) and [RELEASE_NOTES.md](RELEASE_NOTES.md) for full details.

## License

Licensed under the [Apache License 2.0](LICENSE).
