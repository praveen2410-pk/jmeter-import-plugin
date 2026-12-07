# Changelog

## 1.1.1 - 2026-12-06

Adds k6, Locust and Gatling (Java DSL) script import on top of the existing Postman, HAR and OpenAPI import.
This release combines the two delivery phases of the "universal importer" upgrade:
**Phase 1** (file detection, conversion warnings, k6) and **Phase 2** (Locust, Gatling Java).
Existing Postman, HAR and OpenAPI behaviour is unchanged and all of its tests still pass.

### Added - new source formats

- **k6** (`.js`, `.mjs`, `.ts`)
  - `http.get`, `post`, `put`, `patch`, `del`, `head`, `options`, `request`, `asyncRequest` and `http.batch` (array and object forms)
  - Host, protocol, port, path and query string are mapped to separate JMeter fields; the full URL is never put into the Path field
  - Headers, cookies, `auth: 'basic'` and `user:pass@host` URLs (as an `Authorization: Basic` header)
  - String bodies, `JSON.stringify(...)` (compact and pretty-printed), form objects, `http.file` (multipart)
  - Constants, template literals, string concatenation, helper functions, `for...of` over static arrays and counted `for` loops (unrolled up to 20 iterations)
  - `__ENV.NAME || 'default'` becomes the JMeter variable `${NAME}` in User Defined Variables with the default value
  - `group()` becomes a Transaction folder, `sleep()` becomes a Constant Timer on the next request, `check(res, { r.status === N })` becomes a Response Code assertion
  - `setup()` return values flow into `default function (data)`; `setup` / `teardown` / extra exported functions get their own folders
  - Random and run-time values: `Math.floor(Math.random() * N)` becomes `${__Random(0,N-1)}`, `uuidv4()` becomes `${__UUID()}`, `encodeURIComponent` becomes `${__urlencode(...)}`
  - TypeScript type syntax (interfaces, annotations, `as`, generics, non-null `!`) is skipped
- **Locust** (`.py`)
  - `HttpUser`, `FastHttpUser`, `TaskSet`, `SequentialTaskSet`; `@task` / `@task(n)` methods, `tasks = [...]` and `tasks = {...}`, `on_start`, `on_stop`, inheritance within the file
  - `self.client.get/post/put/patch/delete/head/options/request`
  - `params=` (URL-encoded the way the `requests` library does, never duplicated with the URL query), `headers=`, `json=`, `data=` (dict becomes form parameters, string becomes a raw body), `auth=(user, password)`, `cookies=`, `name=`, `files=` (multipart, flagged)
  - Persistent session state: `self.client.headers.update(...)`, `self.client.headers[...] = ...`, `self.client.auth = ...`
  - `host = "..."` joins relative paths; a missing host becomes the variable `${host}`
  - `wait_time = between(a, b)` / `constant(n)` becomes a Constant Timer before each task; `time.sleep(n)` becomes a timer on the next request
  - `with self.client.get(..., catch_response=True) as response:` with `status_code != N` + `failure()` becomes a Response Code assertion
  - f-strings (including format specs), `str.format`, `%` formatting, `json.dumps` (Python spacing `{"a": 1, "b": 2}` and `indent=`), `random.randint`, `random.choice` (`${__chooseRandom(...)}`), `uuid.uuid4()`, `time.time()`, `os.getenv` defaults, `urllib.parse.quote` / `urlencode`
  - `for` loops over static lists and `range(n)` (unrolled up to 20), `if` / `else`, helper functions and methods, nested `TaskSet` classes
- **Gatling, Java DSL** (`.java`)
  - Protocol: `http.baseUrl(...)`, `baseUrls(...)` (first host used, flagged), `acceptHeader`, `acceptEncodingHeader`, `acceptLanguageHeader`, `contentTypeHeader`, `userAgentHeader`, `authorizationHeader`, `doNotTrackHeader`, `header(s)`, `basicAuth` - applied to every request, request-level headers win
  - Scenarios (declared or written inline inside `setUp(...)`), named `ChainBuilder` fields and methods, `exec(...)`, request builders stored in fields
  - `get`, `post`, `put`, `patch`, `delete`, `head`, `options`, `httpRequest("METHOD", url)`
  - `queryParam`, `queryParamMap`, `multivaluedQueryParam`, `formParam`, `formParamMap`, `header`, `headers(Map.of(...))`, `HttpHeaderNames` / `HttpHeaderValues` constants, `asJson()`, `asXml()`, `basicAuth`
  - Bodies: `StringBody` (including Java text blocks, with indentation stripped and escapes processed), `RawFileBody` / `ElFileBody` (read with `${__FileToString(...)}`)
  - Gatling EL `#{var}` and `session.getString("var")` become `${var}`; `#{randomUuid()}`, `#{currentTimeMillis()}`, `#{randomInt(a,b)}` become JMeter functions
  - `pause(n)`, `pause(min, max)` (constant average, flagged), `pause(Duration.ofX(n))`; `group(...).on(...)`; `repeat(n).on(...)` (unrolled up to 20); `check(status().is(N))`
  - Multiple protocols mapped to scenarios through `setUp(...).protocols(...)`

### Added - detection, safety and reporting

- **Content-based file detection** (`SourceDetector`): the extension *and* the content decide the converter (for example a `.js` file must import `k6/http` or contain k6 `http.*` calls with a k6 entry point; a `.py` file must import `locust` or call `self.client.*`; a `.java` file must import `io.gatling`). Unrecognised files get a specific error message instead of a generic one.
- Source files are only read as text: files over 20 MB and binary files are rejected, nothing in an imported script is ever executed.
- **Conversion warnings** on every request (`Req.warnings`) and on every import (`ImportModel.warnings`). Nothing that was found is dropped silently: dynamic URLs, run-time values, unsupported options, unsupported custom code and unparseable statements are all reported.
  - New **Warnings** column in the request table, with a tooltip showing the method, URL, body preview and every warning
  - **Import notes** pop-up after loading files, and a "with warnings" count in the status line
  - Warnings are also written into each sampler's comment in the generated `.jmx`
- Values that only exist at run time (response data, random values, test data files, session values) are kept as JMeter variables such as `${token}` and reported on the request that uses them.
- Statements that cannot be parsed are skipped and reported, the rest of the file is still converted.

### Changed

- The Tools menu entry is now **Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling)...** and the dialog title is **Import Script / Collection into JMeter**. The plugin ID (`jmeter-postman-har-import`) is unchanged so Plugins Manager updates keep working.
- The file chooser lists `.js`, `.mjs`, `.ts`, `.py` and `.java` in addition to the previous extensions; the **File type** list has *k6 script*, *Locust script* and *Gatling simulation* entries.
- HAR options for timers, pages (Transaction Controllers) and skipping static files are also shown for k6, Locust and Gatling files.
- Command line: `--type` accepts `k6`, `locust` and `gatling`.
- Project name and description updated; sample inputs and generated sample `.jmx` files for each new tool are in `docs/samples/k6`, `docs/samples/locust` and `docs/samples/gatling`.

### Fixed

- Syntax errors inside function bodies of imported scripts were skipped without a warning; they are now reported (JavaScript / TypeScript and Python).

### Internal

- New classes: `SourceDetector`, `JsParser`, `K6Converter`, `PyParser`, `LocustConverter`, `DslParser`, `GatlingConverter`, and shared `Val`, `Env`, `JsonOut`.
- The existing `Req`, `ImportModel`, `ImportOptions` and `PlanWriter` are reused - there is no separate JMX generation per tool.
- No new third-party dependencies; Java 8 source level is kept.
- 57 unit tests: 6 existing (Postman / HAR / OpenAPI) + 23 k6 + 15 Locust + 13 Gatling, covering GET, POST JSON, PUT, PATCH, DELETE, multiple headers, authentication, query parameters, dynamic URLs, form data, multiline bodies, multiple hosts, multiple requests, malformed source and unsupported custom functions.

### Known limitations

- **k6:** load options (`vus`, `stages`, `thresholds`) are not converted; checks other than the status code are not converted; `http.batch` runs sequentially in JMeter; loops over unknown data are imported once; an `if` with an unknown condition imports both branches; digest / NTLM auth, `redirects` and `timeout` are not converted.
- **Locust:** task weights and random task selection are not converted (tasks run in definition order); `between(a, b)` becomes a constant average; response data must be extracted with a JMeter extractor; custom `catch_response` validation, `files=` content and `allow_redirects=False` are not converted.
- **Gatling:** only the **Java DSL** is supported in this release (no Scala `.scala`, no Kotlin `.kt`); `setUp` injection profiles, feeders (add a CSV Data Set Config), `saveAs` extractors, other checks, `exec(session -> ...)` custom code and `resources(...)` are reported, not converted.
- ZIP archives containing several scripts, LoadRunner and NeoLoad are **not** supported yet.
- Not verified here: the generated plans were checked as valid XML and field by field, but the release JAR has to be built with `mvn clean package` and a generated plan opened and run in JMeter 5.6.x on your machine.

## 1.1.0

- Tools menu has one entry: **Import Postman / HAR / OpenAPI...** (the separate Postman and HAR entries are gone; the file type is auto-detected)
- Options tab is built from the files actually loaded: HAR, Postman and OpenAPI specific options only appear when a file of that type is loaded; mixed files show every relevant group
- File type filter is enforced: the chooser lists only matching extensions and a file of another format (e.g. a Postman JSON while HAR is selected) is rejected with a clear message
- Loaded files can be removed one by one (Remove selected / Delete key); adding the same file twice is refused
- Postman collection, folder and request pre-request / test scripts become JSR223 (Groovy) Pre / Post Processors (optional checkbox), with a small `pm` API compatibility element and the original code kept as a comment
- GraphQL requests (HAR and Postman) use the GraphQL HTTP Request sampler and are named with their operation
- Fix: `NoSuchElementException: Property HTTPsampler.Arguments is unset` when opening a plan generated with *HTTP Request Defaults*
- Command line: `--scripts`, `--no-graphql`
- New unified import dialog with request preview table, per-request selection and host filter
- Multi-file import (merged into one plan)
- Swagger 2.0 and OpenAPI 3.x import (JSON and YAML) with `$ref` resolution, sample bodies, servers, tags and security schemes
- HAR: recorded waiting time as Constant Timers, pages as Transaction Controllers, skip static files, Response Code assertions
- Postman: environment file import, OAuth2 and API key (query) auth, status assertions from tests, pre-request script hint, full-URL `{{baseUrl}}` split into protocol / host / port
- Options: thread group settings, base URL override, HTTP Request Defaults, HTTP Cookie Manager, `${host}` variables, CSV Data Set Config for variables
- Command-line converter (`Cli`) for CI pipelines
- Unit tests and sample files

## 1.0.0

- Postman Collection v2.0 / v2.1 and HAR import from the Tools menu
