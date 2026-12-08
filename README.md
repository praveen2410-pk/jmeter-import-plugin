# JMeter Script Importer (Postman, HAR, OpenAPI, k6, Locust, Gatling)

[![Version](https://img.shields.io/badge/version-1.0.0-blue.svg)](CHANGELOG.md)
[![JMeter](https://img.shields.io/badge/Apache%20JMeter-5.6.3-orange.svg)](https://jmeter.apache.org/)
[![Java](https://img.shields.io/badge/Java-17%2B-red.svg)](https://adoptium.net/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

> Import **Postman collections**, **HAR files**, **Swagger / OpenAPI specs** and **k6, Locust and Gatling (Java) scripts** into Apache JMeter as ready-to-run test plans (`.jmx`) from the **Tools** menu. Fully offline: no website, no internet, no remote desktop. Imported scripts are **parsed, never executed**.

| | |
|---|---|
| **Plugin ID** | `jmeter-postman-har-import` (unchanged since 1.0, so Plugins Manager updates keep working) |
| **Latest version** | 1.1.1 |
| **Requires** | JMeter 5.5+ (built against 5.6.3), Java 8+ |
| **License** | Apache 2.0 |

## Supported formats

| Format | Files | Since | Notes |
|---|---|---|---|
| Postman Collection v2.0 / v2.1 | `.json` | 1.0.0 | optional environment file, scripts as JSR223 |
| HAR 1.2 | `.har`, `.json` | 1.0.0 | timers, pages, static-file filter |
| Swagger 2.0 / OpenAPI 3.x | `.json`, `.yaml`, `.yml` | 1.1.0 | `$ref` resolution, sample bodies |
| **k6** | `.js`, `.mjs`, `.ts` | **1.1.1** | static analysis of the script |
| **Locust** | `.py` | **1.1.1** | `HttpUser` / `TaskSet` classes |
| **Gatling, Java DSL** | `.java` | **1.1.1** | Scala and Kotlin are not supported yet |

The file type is detected from the extension **and** the content. Files that are not recognised are rejected with a specific message.

## Features

| Area | What you get |
|---|---|
| **One dialog** | Pick one or many files, preview every request in a table, tick or untick requests before generating |
| **Auto-detection** | Extension + content decide the converter; the **File type** list can force one format |
| **Conversion warnings** | A Warnings column, a hover tooltip with every warning, an Import notes pop-up and the warnings in each sampler's comment. Nothing is dropped silently |
| **Host filter** | Untick hosts (analytics, CDNs, third parties) to drop all their requests at once |
| **Field mapping** | Protocol, server name, port, path, method, query parameters, headers, body, authentication, cookies and think time go into the matching JMeter fields - the full URL is never put into the Path field |
| **Thread Group** | Threads, ramp-up and loop count set in the dialog |
| **Base URL override** | Point every request at another environment, e.g. `https://staging.acme.io:8443/api` |
| **Timers and pages** | HAR waiting time, k6 `sleep`, Locust `wait_time` / `time.sleep` and Gatling `pause` as Constant Timers; HAR pages and k6 groups / Gatling groups as Transaction Controllers |
| **Assertions** | Response Code assertions from HAR status, Postman `status` tests, OpenAPI 2xx responses, k6 `check`, Locust `catch_response` and Gatling `check(status().is(N))` |
| **Variables** | `{{var}}`, `__ENV.X`, `#{var}` and run-time values become `${var}`; optional `${host}` variables; optional CSV Data Set Config instead of User Defined Variables |
| **Postman extras** | Environment file import, Bearer / Basic / API key (header or query) / OAuth2, folder auth inheritance, dynamic variables, scripts as JSR223 |
| **OpenAPI extras** | `$ref` resolution, sample request bodies, path / query / header / form parameters, servers and variables, tags as folders, security schemes |
| **Other** | HTTP Request Defaults, HTTP Cookie Manager, replace / merge into the open plan, command-line converter for CI |

### Tools menu

- **Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling)...** (auto-detects the file type)

One entry, one dialog. The **File type** list defaults to *Auto-detect*; pick one format to accept only that format. (Before 1.1.1 the entry was called *Import Postman / HAR / OpenAPI...*.)

## k6 scripts (since 1.1.1)

Import `.js`, `.mjs` and `.ts` k6 scripts (File type: *Auto-detect* or *k6 script*).
Scripts are **parsed, never executed**. Constants, template literals, `JSON.stringify`, helper functions,
`__ENV.X || 'default'`, `group()`, `sleep()` and `check(res, {... r.status === 200})` are followed statically.

| k6 | JMeter |
|---|---|
| `http.get/post/put/patch/del/head/options/request/batch` | HTTP Request sampler with the same method (host, port, path, protocol split into separate fields) |
| `params.headers`, `params.cookies`, `auth: 'basic'` / `user:pass@` URLs | Header Manager entries (`Authorization: Basic ...`) |
| string / `JSON.stringify(...)` body | raw body; object body -> form parameters; `http.file` -> multipart (file must be selected manually) |
| `group(name, fn)` | Transaction folder |
| `sleep(n)` | Constant Timer on the **next** request (a trailing `sleep` is reported, not converted) |
| `check(res, { r.status === N })` | Response Code assertion |
| `__ENV.NAME` | JMeter variable `${NAME}` in User Defined Variables |
| `setup()` result passed to `default function (data)` | followed, `data.token` etc. resolve |
| `Math.floor(Math.random() * N)`, `uuidv4()`, `encodeURIComponent(x)` | `${__Random(0,N-1)}`, `${__UUID()}`, `${__urlencode(x)}` |
| `res.json(..)`, data files | kept as `${variable}` and reported as a warning on the request |

Example:

```javascript
http.post('[https://api.example.com/v1/users](https://api.example.com/v1/users)',
  JSON.stringify({ name: 'John', age: 30 }),
  { headers: { 'Content-Type': 'application/json', 'Authorization': 'Bearer abc123' } });
```

becomes protocol `https`, server `api.example.com`, method `POST`, path `/v1/users`, both headers and the body `{"name":"John","age":30}`.

**Limitations** (reported as warnings in the dialog and in each sampler's comment): k6 load options (`vus`, `stages`, `thresholds`) are not converted; checks other than the status code are not converted;
`http.batch` runs sequentially; loops over unknown data are imported once; an `if` with an unknown condition imports both branches;
digest / NTLM auth, `redirects` and `timeout` options are not converted; TypeScript is supported by skipping type syntax (no type checking).
Samples: [`docs/samples/k6`](docs/samples/k6).

## Locust files (since 1.1.1)

Import `.py` Locust files (File type: *Auto-detect* or *Locust script*). The file is parsed, never run.
`HttpUser` / `FastHttpUser` / `TaskSet` / `SequentialTaskSet` classes, `@task` methods, `tasks = [...]`, `on_start` and `on_stop` are followed.

| Locust | JMeter |
|---|---|
| `self.client.get/post/put/patch/delete/head/options/request` | HTTP Request sampler (same method); relative paths joined with `host` |
| `params=`, URL query | query parameters (URL-encoded like `requests`, never duplicated) |
| `json=` / `data=` (dict or string) / `headers=` / `auth=(u, p)` / `cookies=` | JSON body (Python `json.dumps` formatting), form parameters, raw body, headers, `Authorization: Basic`, `Cookie` header |
| `self.client.headers.update(...)`, `client.auth` | applied to every later request of the user |
| `name=` | sampler name |
| `wait_time = between(a, b)` / `constant(n)` | Constant Timer before each task (average of a and b) |
| `time.sleep(n)` | Constant Timer on the next request |
| `with client.get(..., catch_response=True)` + `status_code != N -> failure()` | Response Code assertion |
| f-strings, `.format()`, `%`, `random.randint`, `uuid.uuid4()`, `os.getenv` | resolved when static, otherwise `${variables}` / JMeter functions |

**Limitations** (reported as warnings): task weights and random task selection are not converted (tasks run in definition order); `between(a, b)` becomes a constant average;
response data (`resp.json()[...]`) stays a `${variable}` you must extract; loops over unknown data are imported once; custom validation, `files=` content and `allow_redirects=False` are not converted;
a missing `host` becomes the variable `${host}`.
Samples: [`docs/samples/locust`](docs/samples/locust).

## Gatling simulations - Java DSL (since 1.1.1)

Import `.java` Gatling simulations (File type: *Auto-detect* or *Gatling simulation*). The file is parsed, never compiled or run.
**Scala (`.scala`) and Kotlin (`.kt`) are not supported yet.**

| Gatling | JMeter |
|---|---|
| `http.baseUrl(...)`, protocol header shortcuts (`acceptHeader`, `userAgentHeader` ...), `basicAuth` | host / protocol / port / path split, headers added to every request |
| `scenario(...)`, named `ChainBuilder`s, `exec(...)` | one folder per scenario; chains inlined where they are used |
| `get/post/put/patch/delete/head/options/httpRequest` | HTTP Request sampler with the same method |
| `queryParam(Map)`, `formParam(Map)`, `header(s)`, `asJson()` / `asXml()` | query / form parameters (encoded), headers |
| `StringBody` / text blocks, `RawFileBody` | raw body; file bodies via `${__FileToString(...)}` |
| `#{var}`, `session.getString("var")` | `${var}` |
| `pause(n)`, `pause(min, max)`, `Duration.ofX` | Constant Timer on the next request (ranges use the average) |
| `group(...).on(...)`, `repeat(n).on(...)` (n <= 20 unrolled) | Transaction folder, repeated requests |
| `check(status().is(N))` | Response Code assertion |

**Limitations** (reported as warnings): `setUp(...)` load profiles, feeders (add a CSV Data Set Config), `saveAs` extractors, other checks, custom `exec(session -> ...)` code,
`resources(...)`, `disableFollowRedirect` and conditional / loop constructs other than `repeat` (imported once, flagged) are not converted exactly.
Samples: [`docs/samples/gatling`](docs/samples/gatling).

## Installation

### Option 1: Manual (works offline)

1. Download `jmeter-import-plugin-<version>.jar` from the [Releases](../../releases) page.
2. Copy it to `<JMETER_HOME>/lib/ext/` (not `bin/`). Remove older versions of the jar.
3. Restart JMeter. The import entry appears under **Tools**.

### Option 2: JMeter Plugins Manager (custom repository)

Add this line to `<JMETER_HOME>/bin/user.properties`, then restart JMeter:

```properties
jpgc.repo.address=[https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json](https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json)
```

Open **Options > Plugins Manager > Available Plugins**, search for *Script Importer* and install.

> Once the plugin is accepted into the official catalogue on jmeter-plugins.org, no extra property is needed.

## Usage

1. **Tools > Import Script / Collection...**
2. **Add file(s)...** and, for Postman, optionally a **Postman environment** file. The requests appear in the table. Use **Remove selected** (or the Delete key) to drop one file, **Clear all** to drop everything.
3. Read the **Import notes** pop-up and the **Warnings** column (hover a row for details). Untick requests or hosts you do not want.
4. On the **Options** tab set threads, base URL and the extras you need. Only the options that apply to the loaded file types are shown.
5. Choose **Replace current plan**, **Merge into current plan** or **Save .jmx only**, then **Import**.

The `.jmx` is saved next to the first source file. With **CSV variables** on, `<name>_variables.csv` is saved beside it too.

Sample inputs and generated plans are in [`docs/samples`](docs/samples).

![Import Options](docs/samples/sc2.png)

![Import Dialog](docs/samples/sc1.png)

![Generated JMX Plan](docs/samples/sc3.png)

### What gets converted

| Source | Result in JMX |
|---|---|
| Collection / API / HAR / script name | Test Plan name |
| Variables, environments, path parameters, `__ENV`, run-time values | User Defined Variables (or CSV Data Set Config) and `${...}` references |
| Folders / tags / classes / scenarios | Simple Controllers (nested) |
| HAR pages, k6 / Gatling groups | Transaction Controllers |
| Requests | HTTP Request samplers (method, protocol, host, port, path, query) |
| Headers | HTTP Header Manager per sampler |
| Body: raw / urlencoded / form-data / GraphQL / JSON schema / JSON from scripts | Body Data / parameters / multipart |
| Auth | `Authorization` or API key header / query parameter |
| Recorded waiting time, `sleep`, `wait_time`, `pause` | Constant Timer on the sampler |
| Recorded, documented or checked status | Response Assertion (Response Code, equals) |
| Anything that could not be converted exactly | A warning (table, tooltip, import notes, sampler comment) |

Postman dynamic variables mapped: `$guid`, `$randomUUID`, `$timestamp`, `$randomInt`.
A `{{baseUrl}}` that holds a full URL (`https://host:port/path`) is split into protocol, host, port and path using the variable's value (environment values win over collection values).

**Postman scripts:** with *Include Postman scripts* ticked, collection, folder and request pre-request scripts become JSR223 PreProcessors and test scripts become JSR223 PostProcessors (Groovy). A "Postman compatibility (pm API)" element in the Thread Group provides the common `pm.*` calls (`pm.variables / environment / collectionVariables / globals`, `pm.response.json() / code / text()`, `pm.test`, `pm.expect(...)`). The original JavaScript is kept as a comment at the bottom of every script. Unsupported calls (`pm.sendRequest`, `pm.setNextRequest`, request mutation) are logged when the test runs.

**GraphQL:** a POST with a JSON body containing a GraphQL `query` (from HAR, Postman or a script) uses JMeter's *GraphQL HTTP Request* sampler (JMeter 5.5+) and is named with the operation, e.g. `POST /graphql [GetUser]`.

**Not converted (yet):** cookies stored in HAR files, OAuth2 token fetching, file uploads (flagged, the file must be selected in the sampler), automatic correlation (extractors).
For OpenAPI, optional query parameters are only added when they have an example or default value, and request bodies are generated sample data you should review.

### Conversion warnings

Script formats are analysed statically, so some values only exist at run time. These are never discarded:

- A value that is computed at run time (a token read from a response, a random number, a test-data row, a session value) is kept as a JMeter variable such as `${token}`, and the request that uses it gets a warning that says where the value comes from and what to create (an extractor, a CSV Data Set Config or a User Defined Variable).
- Unsupported options and custom code are listed with their source line.
- A statement that cannot be parsed is skipped and reported; the rest of the file is converted.

## Command line (CI, no GUI, no RDP)

```bash
java -Djmeter.home=$JMETER_HOME \
     -cp "$JMETER_HOME/lib/*:$JMETER_HOME/lib/ext/*" \
     com.localtools.jmeter.importer.Cli collection.json \
     --env dev.postman_environment.json -o plan.jmx \
     --threads 10 --loops 5 --assertions --defaults --cookies
```

Options: `--type postman|har|openapi|k6|locust|gatling`, `--base-url`, `--exclude-host`, `--timers`, `--skip-static`, `--no-pages`, `--host-var`, `--csv`, `--ramp-up`, `--scripts`, `--no-graphql`. Multiple input files are merged into one plan. On Windows use `;` as the classpath separator.

## Build from source

Requires JDK 8+ and Maven 3.6+.

```bash
git clone [https://github.com/praveen2410-pk/jmeter-import-plugin.git](https://github.com/praveen2410-pk/jmeter-import-plugin.git)
cd jmeter-import-plugin
mvn clean package
```

Output: `target/jmeter-import-plugin-1.1.1.jar` (Gson and SnakeYAML are shaded and relocated, so they never clash with JMeter libraries). The 57 unit tests run as part of the build.

To target another JMeter version: `mvn clean package -Djmeter.version=5.6.3`

Offline build machine? Run `mvn dependency:go-offline` once on a connected machine and copy the `~/.m2` folder across.

## Project layout

```
.
├── pom.xml
├── src/main/java/com/localtools/jmeter/importer/
│   ├── ImportMenuCreator.java   # Tools menu entry
│   ├── ImportCommand.java       # menu action -> dialog
│   ├── ImportDialog.java        # source, preview, warnings, options, output
│   ├── Importer.java            # file reading + format dispatch
│   ├── SourceDetector.java      # extension + content detection of scripts
│   ├── PostmanConverter.java    # Postman collection / environment -> model
│   ├── HarConverter.java        # HAR -> model
│   ├── OpenApiConverter.java    # Swagger / OpenAPI -> model
│   ├── K6Converter.java         # k6 script -> model
│   ├── JsParser.java            # tolerant JavaScript / TypeScript parser (k6)
│   ├── LocustConverter.java     # Locust file -> model
│   ├── PyParser.java            # tolerant Python parser (Locust)
│   ├── GatlingConverter.java    # Gatling Java simulation -> model
│   ├── DslParser.java           # Java-syntax DSL call-chain parser (Gatling)
│   ├── Val.java, Env.java, JsonOut.java   # shared static evaluation helpers
│   ├── ImportModel.java, Req.java, ImportOptions.java   # common model
│   ├── PlanWriter.java          # model + options -> JMeter test plan (single JMX writer)
│   ├── ScriptConverter.java     # Postman JS -> Groovy for JSR223
│   ├── GraphQl.java             # GraphQL request detection
│   └── Cli.java                 # headless converter
├── src/test/                    # 57 unit tests + sample resources
├── docs/samples/                # example inputs and generated plans (Postman, HAR, OpenAPI, k6, Locust, Gatling)
├── plugin-repo/jmeter-import-plugin.json   # Plugins Manager descriptor
├── .github/workflows/build.yml  # CI build, tests, release jar
├── CHANGELOG.md, RELEASE_NOTES.md
└── LICENSE
```

All converters fill the same neutral model (`ImportModel` / `Req`); there is a single JMX writer (`PlanWriter`).

## Roadmap

Not part of 1.1.1 and **not supported yet**: Gatling Scala and Kotlin, LoadRunner / VuGen, NeoLoad, ZIP archives with several scripts, and an extended conversion report. They are planned for later releases.

| Phase | Planned support | Status |
|---|---|---|
| **Phase 1** | Universal format auto-detection and **k6** (`.js`, `.mjs`, `.ts`) | Released in 1.1.1 |
| **Phase 2** | **Locust** (`.py`) and **Gatling** (Java) | Released in 1.1.1 |
| **Phase 3** | **Gatling** (Scala / Kotlin) and **LoadRunner / VuGen** (`.c`, `.usr`) | Planned |
| **Phase 4** | **NeoLoad** (`.nlp` / XML / JSON projects) and safe **ZIP** archive import | Planned |
| **Phase 5** | Conversion summary & warning report in the preview dialog (for dynamic URLs and unsupported custom code) | Planned |

## Releasing a new version

1. Update `<version>` in `pom.xml`, add the version to `plugin-repo/jmeter-import-plugin.json`, and update `CHANGELOG.md` and `RELEASE_NOTES.md`.
2. Commit, then tag: `git tag v1.1.1 && git push origin v1.1.1` (use the new version number for later releases).
3. GitHub Actions builds and tests the jar and attaches it to the GitHub Release with `RELEASE_NOTES.md` as the description.

## Acknowledgements

Parts of this plugin (import dialog, Postman script conversion, GraphQL detection) were developed with assistance from [Claude](https://claude.ai) by Anthropic.

## License

Licensed under the [Apache License 2.0](LICENSE).
