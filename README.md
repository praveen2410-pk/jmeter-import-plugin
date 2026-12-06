# JMeter Script Importer (Postman, HAR, OpenAPI, k6)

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

## k6 scripts (new)

Import `.js`, `.mjs` and `.ts` k6 scripts through the same dialog (File type: *Auto-detect* or *k6 script*).
Scripts are **parsed, never executed**. Constants, template literals, `JSON.stringify`, helper functions,
`__ENV.X || 'default'`, `group()`, `sleep()` and `check(res, {... r.status === 200})` are followed statically.

| k6 | JMeter |
|---|---|
| `http.get/post/put/patch/del/head/options/request/batch` | HTTP Request sampler with the same method (host, port, path, protocol split into separate fields) |
| `params.headers`, `params.cookies`, `auth: 'basic'` / `user:pass@` URLs | Header Manager entries (`Authorization: Basic ...`) |
| string / `JSON.stringify(...)` body | raw body; object body -> form parameters; `http.file` -> multipart (file must be selected manually) |
| `group(name, fn)` | Transaction/page folder |
| `sleep(n)` | Constant Timer on the **next** request (a trailing `sleep` is reported, not converted) |
| `check(res, { r.status === N })` | Response Code assertion |
| `__ENV.NAME` | JMeter variable `${NAME}` in User Defined Variables |
| `res.json(..)`, random values, data files | kept as `${variable}` and reported as a warning on the request |

Limitations (reported as warnings in the import dialog and in each sampler's comment, nothing is dropped silently):
k6 load options (`vus`, `stages`, `thresholds`) are not converted; body/header checks other than status are not converted;
`http.batch` runs sequentially; loops over unknown data are imported once; if/else with an unknown condition imports both branches;
digest/NTLM auth, `redirects` and `timeout` options are not converted; TypeScript is supported by skipping type syntax (no type checking).
Samples: `samples/k6/`.

## Installation

### Option 1: Manual (works offline)

1. Download `jmeter-import-plugin-<version>.jar` from the [Releases](../../releases) page.
2. Copy it to `<JMETER_HOME>/lib/ext/` (not `bin/`).
3. Restart JMeter. The import entries appear under **Tools**.

### Option 2: JMeter Plugins Manager (custom repository)

Add this line to `<JMETER_HOME>/bin/user.properties`, then restart JMeter:

```properties
jpgc.repo.address=https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json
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

**Not converted (yet):** cookies stored in HAR files, OAuth2 token fetching, file uploads, automatic correlation.
For OpenAPI, optional query parameters are only added when they have an example or default value, and request bodies are generated sample data you should review.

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
git clone https://github.com/praveen2410-pk/jmeter-import-plugin.git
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

## Releasing a new version

1. Update `<version>` in `pom.xml`, add the version to `plugin-repo/jmeter-import-plugin.json`, and update `CHANGELOG.md` and `RELEASE_NOTES.md`.
2. Commit, then tag: `git tag v1.2.0 && git push origin v1.2.0`.
3. GitHub Actions builds and tests the jar and attaches it to the GitHub Release with `RELEASE_NOTES.md` as the description.

The version in the descriptor must match the jar's real version, otherwise Plugins Manager shows an empty details page.

## Publishing to the official JMeter Plugins catalogue

The catalogue (jmeter-plugins.org) is generated from JSON descriptors in the [jmeter-plugins](https://github.com/undera/jmeter-plugins) repository.

1. Make sure a public GitHub Release holds the jar (stable `downloadUrl`).
2. Fork the jmeter-plugins repository and add your descriptor from `plugin-repo/jmeter-import-plugin.json` under `site/dat/repo/`.
3. Open a pull request and follow the maintainers' feedback.
4. Add a screenshot URL (`screenshotUrl`) so the plugin shows an image like other plugins.

See https://jmeter-plugins.org/wiki/ for the current contribution rules.

## License

Licensed under the [Apache License 2.0](LICENSE).
