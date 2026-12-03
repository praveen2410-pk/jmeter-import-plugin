# JMeter Postman, HAR & OpenAPI Importer

> Import **Postman collections**, **HAR files** and **Swagger / OpenAPI specs** into Apache JMeter as ready-to-run test plans (`.jmx`) from the **Tools** menu. Fully offline: no website, no internet, no remote desktop.

| | |
|---|---|
| **Plugin ID** | `jmeter-postman-har-import` |
| **Latest version** | 1.1.0 |
| **Requires** | JMeter 5.5+ (built against 5.6.3), Java 8+ |
| **License** | Apache 2.0 |

## Features

| Area | What you get |
|---|---|
| **Formats** | Postman Collection v2.0 / v2.1, HAR 1.2, Swagger 2.0, OpenAPI 3.x (JSON and YAML), auto-detected |
| **One dialog** | Pick one or many files, preview every request in a table, tick or untick requests before generating |
| **Host filter** | Untick hosts (analytics, CDNs, third parties) to drop all their requests at once |
| **Thread Group** | Threads, ramp-up and loop count set in the dialog |
| **Base URL override** | Point every request at another environment, e.g. `https://staging.acme.io:8443/api` |
| **HAR extras** | Recorded waiting time as Constant Timers, pages as Transaction Controllers, skip static files, cookies |
| **Assertions** | Response Code assertions from the recorded HAR status, Postman `status` tests and documented OpenAPI 2xx responses |
| **Postman extras** | Environment file import, Bearer / Basic / API key (header or query) / OAuth2, folder auth inheritance, dynamic variables, pre-request script hint in the sampler comment |
| **OpenAPI extras** | `$ref` resolution, sample request bodies from schemas and examples, path / query / header / form parameters, servers and variables, tags as folders, security schemes |
| **Variables** | `{{var}}` becomes `${var}`; optional `${host}` variables; optional CSV Data Set Config instead of User Defined Variables |
| **Other** | HTTP Request Defaults, HTTP Cookie Manager, replace / merge into the open plan, command-line converter for CI |

### Tools menu

- **Import Postman / HAR / OpenAPI...** (auto-detects the file type)

One entry, one dialog. The **File type** list defaults to *Auto-detect*; pick HAR, Postman or OpenAPI to accept only that format.

## Installation

### Option 1: Manual (works offline)

1. Download `jmeter-import-plugin-<version>.jar` from the [Releases](../../releases) page.
2. Copy it to `<JMETER_HOME>/lib/ext/` (not `bin/`).
3. Restart JMeter. The import entries appear under **Tools**.

### Option 2: JMeter Plugins Manager (custom repository)

Add this line to `<JMETER_HOME>/bin/user.properties`, then restart JMeter:

```properties
jpgc.repo.address=[https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json](https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json)
```

Open **Options > Plugins Manager > Available Plugins**, search for *Postman, HAR & OpenAPI Importer* and install.

> Once the plugin is accepted into the official catalogue on jmeter-plugins.org, no extra property is needed.

## Usage

1. **Tools > Import Postman / HAR / OpenAPI...**
2. **Add file(s)...** and, for Postman, optionally a **Postman environment** file. The requests appear in the table. Use **Remove selected** (or the Delete key) to drop one file, **Clear all** to drop everything.
3. Untick requests or hosts you do not want.
4. On the **Options** tab set threads, base URL and the extras you need. Only the options that apply to the loaded file types are shown (HAR, Postman, OpenAPI or a mix).
5. Choose **Replace current plan**, **Merge into current plan** or **Save .jmx only**, then **Import**.

The `.jmx` is saved next to the first source file. With **CSV variables** on, `<name>_variables.csv` is saved beside it too.

Sample inputs are in [`docs/samples`](docs/samples).

<img width="1677" height="646" alt="image" src="https://github.com/user-attachments/assets/80a932eb-ce97-46ef-8c3c-db36b2c337ed" />

<img width="1673" height="974" alt="image" src="https://github.com/user-attachments/assets/170b4ff1-d76b-4eda-b2cf-8bd708ff6193" />

<img width="1676" height="883" alt="image" src="https://github.com/user-attachments/assets/945f3d47-0fef-4627-bb8b-6a1b1a13b215" />


### What gets converted

| Source | Result in JMX |
|---|---|
| Collection / API / HAR name | Test Plan name |
| Variables, environments, path parameters | User Defined Variables (or CSV Data Set Config) |
| Folders / tags | Simple Controllers (nested) |
| HAR pages | Transaction Controllers |
| Requests | HTTP Request samplers (method, protocol, host, port, path, query) |
| Headers | HTTP Header Manager per sampler |
| Body: raw / urlencoded / form-data / GraphQL / JSON schema | Body Data / parameters / multipart |
| Auth | `Authorization` or API key header / query parameter |
| Recorded waiting time | Constant Timer per sampler |
| Recorded or documented status | Response Assertion (Response Code, equals) |

Postman dynamic variables mapped: `$guid`, `$randomUUID`, `$timestamp`, `$randomInt`.
A `{{baseUrl}}` that holds a full URL (`https://host:port/path`) is split into protocol, host, port and path using the variable's value (environment values win over collection values).

**Postman scripts:** with *Include Postman scripts* ticked, collection, folder and request pre-request scripts become JSR223 PreProcessors and test scripts become JSR223 PostProcessors (Groovy). A "Postman compatibility (pm API)" element in the Thread Group provides the common `pm.*` calls (`pm.variables / environment / collectionVariables / globals`, `pm.response.json() / code / text()`, `pm.test`, `pm.expect(...)`). The original JavaScript is kept as a comment at the bottom of every script. Unsupported calls (`pm.sendRequest`, `pm.setNextRequest`, request mutation) are logged when the test runs.

**GraphQL:** a POST with a JSON body containing a GraphQL `query` (from HAR or Postman) uses JMeter's *GraphQL HTTP Request* sampler (JMeter 5.5+) and is named with the operation, e.g. `POST /graphql [GetUser]`.

## Command line (CI, no GUI, no RDP)

```bash
java -Djmeter.home=$JMETER_HOME \
     -cp "$JMETER_HOME/lib/*:$JMETER_HOME/lib/ext/*" \
     com.localtools.jmeter.importer.Cli collection.json \
     --env dev.postman_environment.json -o plan.jmx \
     --threads 10 --loops 5 --assertions --defaults --cookies
```

Options: `--type postman|har|openapi`, `--base-url`, `--exclude-host`, `--timers`, `--skip-static`, `--no-pages`, `--host-var`, `--csv`, `--ramp-up`, `--scripts`, `--no-graphql`. Multiple input files are merged into one plan. On Windows use `;` as the classpath separator.

## Build from source

Requires JDK 8+ and Maven 3.6+.

```bash
git clone [https://github.com/praveen2410-pk/jmeter-import-plugin.git](https://github.com/praveen2410-pk/jmeter-import-plugin.git)
cd jmeter-import-plugin
mvn clean package
```

Output: `target/jmeter-import-plugin-1.1.0.jar` (Gson and SnakeYAML are shaded and relocated, so they never clash with JMeter libraries). Unit tests run as part of the build.

To target another JMeter version: `mvn clean package -Djmeter.version=5.6.3`

Offline build machine? Run `mvn dependency:go-offline` once on a connected machine and copy the `~/.m2` folder across.

## Project layout

```
.
├── pom.xml
├── src/main/java/com/localtools/jmeter/importer/
│   ├── ImportMenuCreator.java   # Tools menu entry
│   ├── ImportCommand.java       # menu action -> dialog
│   ├── ImportDialog.java        # source, preview, options, output
│   ├── Importer.java            # file reading + format detection (JSON / YAML)
│   ├── PostmanConverter.java    # Postman collection / environment -> model
│   ├── HarConverter.java        # HAR -> model
│   ├── OpenApiConverter.java    # Swagger / OpenAPI -> model
│   ├── ImportModel.java, Req.java, ImportOptions.java
│   ├── PlanWriter.java          # model + options -> JMeter test plan
│   ├── ScriptConverter.java     # Postman JS -> Groovy for JSR223
│   ├── GraphQl.java             # GraphQL request detection
│   └── Cli.java                 # headless converter
├── src/test/                    # unit tests + sample files
├── docs/samples/                # example Postman, HAR and OpenAPI inputs
├── plugin-repo/jmeter-import-plugin.json   # Plugins Manager descriptor
├── .github/workflows/build.yml  # CI build, tests, release jar
├── CHANGELOG.md, RELEASE_NOTES.md
└── LICENSE
```

## Roadmap

Upcoming releases will expand this plugin into a **Universal Performance Script Importer**, extracting HTTP requests, hosts, headers, payloads, parameters, variables, and think times into valid `.jmx` plans via offline static parsing (no code execution).

| Phase | Planned support |
|---|---|
| **Phase 1** | Universal format auto-detection and **k6** (`.js`, `.mjs`, `.ts`) |
| **Phase 2** | **Locust** (`.py`) and **Gatling** (Java) |
| **Phase 3** | **Gatling** (Scala / Kotlin) and **LoadRunner / VuGen** (`.c`, `.usr`) |
| **Phase 4** | **NeoLoad** (`.nlp` / XML / JSON projects) and safe **ZIP** archive import |
| **Phase 5** | Conversion summary & warning report in the preview dialog (for dynamic URLs and unsupported custom code) |

## Acknowledgements

Parts of this plugin (import dialog, Postman script conversion, GraphQL detection) were developed with assistance from [Claude](https://claude.ai) by Anthropic.

## License

Licensed under the [Apache License 2.0](LICENSE).
