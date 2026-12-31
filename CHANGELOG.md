# Changelog

## 1.3.1 - 2026-12-31

### Fixed

- **Test Plan GUI `NullPointerException` (`PlanWriter`):** initialized `TestPlan.setUserDefinedVariables(new Arguments())`, `functional_mode=false`, `serialize_threadgroups=false`, and `tearDown_on_shutdown=true`. Previously clicking the **Test Plan** node in JMeter GUI threw `NullPointerException: Cannot invoke "TestElement.getName()" because "element" is null` inside `TestPlanGui.configure()`.

## 1.3.0 - 2026-12-30

Delivers **Phase 6** of the roadmap: LoadRunner `.prm` parameter files, JSON / XPath / Regex correlation extractors across LoadRunner, Gatling and k6, and Postman environments inside ZIP archives.

### Added

- **LoadRunner `.prm` parameter files:** companion `.prm` files (from `[General] ParameterFile=` or `<project>.prm`) are read next to `.usr` files and inside ZIP archives. `Table` parameters sharing the same data file are grouped into one JMeter `CSV Data Set Config` (delimiter, header row and out-of-range policy mapped). Non-`Table` parameter types (`Date/Time`, `Unique`, `Random`) and `SelectNextRow=Random|Unique` are reported with warnings.
- **JSON / XPath / Regex correlation extractors:**
  - **LoadRunner:** `web_reg_save_param_json` -> `JSON Extractor`, `web_reg_save_param_xpath` -> `XPath2 Extractor`, and `Ordinal=All` / `SelectAll=Yes` -> match number `-1`.
  - **Gatling (Java, Scala, Kotlin):** `check(jsonPath(...).saveAs(...))` -> `JSON Extractor`, `check(xpath(...).saveAs(...))` -> `XPath2 Extractor`, `check(regex(...).saveAs(...))` -> `Regular Expression Extractor`, with `.find(n)` and `.findAll()` mapped to JMeter match numbers.
  - **k6:** `res.json('path')` and chained property access (`const body = res.json(); const id = body.user.id`) attach a `JSON Extractor` to the producing HTTP request sampler.
- **Postman environments in ZIP archives:** `.json` Postman environment files inside an archive are detected and applied to Postman collections in the same folder (or to a collection when a single environment exists in the archive).
- **`PlanWriter`:** writes `JSONPostProcessor`, `XPath2Extractor`, and `CSVDataSet` elements from `Req.jsonExtractors`, `Req.xpathExtractors`, and `ImportModel.csvParams`.

### Fixed

- **P0 — Postman Groovy 3.0.20 compilation error (`postman_shim.groovy`):** removed `PmExpect.equals(def)` override that clashed with `java.lang.Object.equals(Object)` and mapped `.to.equals(` → `.to.equal(` in `ScriptConverter`.
- **UI overhaul (`ImportDialog`, `ImportMenuCreator`):**
  - Switched to a single-instance `JFrame` with native **Minimize / Maximize / Close** buttons and taskbar-safe sizing (`fitToScreen()`) for small/scaled laptops.
  - Clicking the Tools menu entry focuses/restores the existing window instead of opening duplicates.
  - Inherited JMeter's window icon, added `Escape` to close, made `Import` the default button, and synced enable/disable states for all action buttons (`Remove selected`, `Clear all`, `Select all`, `Select none`, `Copy report`, `Save report`, `Import`).
  - Simplified labels: removed `/ Collection`, step numbers (`1.`/`2.`/`3.`), and trailing `...` from tabs, buttons, title, and menu entry.
- **LoadRunner header regex:** normalized `\r\n` → `\n` on `Search=Headers` boundaries so regex extractors match JMeter's `\n`-joined response headers at runtime.
- **k6 chained extraction notes:** dropped stale `loginRes.json()` note when a JSON Extractor is automatically attached via destructuring or chained property access.
- **Encoding & malformed-input resilience:** shared UTF-8 BOM and UTF-16LE/BE decoder across `SourceDetector`, `Importer`, and `ZipImporter`; guarded unguarded JSON casts across `PostmanConverter`, `HarConverter`, and `OpenApiConverter`; required string primitive for Postman shorthand URLs (`"request": 123` now warns); added null-safety in `PlanWriter` and option validation in `Cli`.
- **GitHub Actions `build.yml`:** publish Maven packages to GitHub Packages on `refs/tags/v*` only so `main` pushes and tag pushes do not collide with HTTP `409 Conflict`.
- **Repository cleanup:** ignored generated `*.jmx` files in `.gitignore` and kept only script samples under `docs/samples/`.

### Tests

- 134 unit and integration tests (0 skipped when run with `-Djmeter.home=<JMeter folder>`), including `ComplexConversionTest` (full multi-tool ZIP save/load round-trips against Apache JMeter 5.6.3) and `ResilienceTest` (BOM/UTF-16, malformed JSON, truncated scripts, empty archives, null-safety).
- Verified live headless JMeter 5.6.3 execution (`jmeter.bat -n -t`) against a local HTTP mock server for Postman (+ GraphQL), k6, Locust, and LoadRunner (+ `.prm` CSV): **0.00% errors** and **0 log exceptions**.

## 1.2.0 - 2026-12-21

Completes the universal importer: Gatling Scala and Kotlin, LoadRunner / VuGen, NeoLoad, safe ZIP archive import and a conversion report.
This release delivers **Phase 3** (Gatling Scala / Kotlin, LoadRunner), **Phase 4** (NeoLoad, ZIP archives) and **Phase 5** (conversion summary and warning report).
All formats from 1.1.1 (Postman, HAR, OpenAPI, k6, Locust, Gatling Java) behave exactly as before and their tests still pass.

### Added - new source formats

- **Gatling Scala** (`.scala`) and **Gatling Kotlin** (`.kt`, `.kts`) - the same converter and the same mapping as the Java DSL
  - Scala: `s"..."` interpolation, `"""..."""` raw strings with `.stripMargin`, `=>` lambdas, `Map("a" -> "b")`, tuples, trailing blocks (`group("g") { ... }`, `repeat(3) { ... }`, `.exec { session => ... }`), curried bodies (`doIf("#{x}")(exec(...))`), `randomSwitch(60.0 -> exec(...))`, properties without parentheses (`.asJson`, `status.is(200)`), `session("id").as[String]`, durations such as `500.milliseconds`
  - Kotlin: `$name` / `${expr}` string templates, `"""..."""` with `.trimIndent()` / `.trimMargin()`, `mapOf("a" to "b")`, `{ session -> ... }` lambdas, `private val` / `fun` declarations, `init { setUp(...) }`
  - A global `setUp(...).protocols(p)` now selects the protocol for all scenarios (this was previously only honoured when `protocols` was given per scenario)
- **LoadRunner / VuGen** (`.c`, `.usr`)
  - Action files (`vuser_init.c`, `Action.c`, `vuser_end.c`, custom actions) and `.usr` project files; the `.usr` `[Actions]` section decides which files are read and in which order. Action files are only read from the project's own folder (never from a parent folder)
  - `web_url`, `web_submit_data` (POST / GET, urlencoded and multipart, `File=yes` uploads), `web_custom_request` (`Body`, `BodyFilePath`, `EncType`), `web_rest` (with `HEADERS ... ENDHEADER`), `EXTRARES` embedded resources (imported as GET requests and flagged)
  - `web_add_header` (applies to the next request only), `web_add_auto_header` / `web_revert_auto_header`, `web_add_cookie` (host matched by `DOMAIN`), `web_set_user` (Basic authentication for the matching host:port), `Referer=`
  - `{parameter}` becomes `${parameter}`; `lr_save_string` with a constant becomes a User Defined Variable; parameters that are used but defined elsewhere (the `.prm` file, correlation) are reported
  - `lr_think_time(n)` becomes a Constant Timer on the next request; `lr_start_transaction` / `lr_end_transaction` become Transaction folders; `if` / `for` / `while` / `switch` blocks are imported as written and flagged
  - **Correlation:** `web_reg_save_param`, `web_reg_save_param_ex` (left / right boundaries, ordinal) and `web_reg_save_param_regexp` become a **Regular Expression Extractor** under the next request; `web_reg_save_param_json` / `_xpath` and `web_reg_find` are reported as warnings (not converted)
  - Calls to helper functions defined in the script are followed; `web_link`, `web_image`, `web_submit_form` (no URL in the script) and unknown `web_*` functions are reported, never silently dropped
  - `#define NAME "value"` constants are resolved
- **NeoLoad** (`.nlp` as XML, `.xml`, `.json`, `.yaml`, `.yml`, and ZIPs of those) - **best effort**
  - NeoLoad's native project format is proprietary, so requests are recognised by structure rather than a fixed schema: an element with a URL / path and an HTTP method (or named after one), its headers, query / form parameters, body, content type, cookies and authentication, and its server reference (resolved through server definitions)
  - User paths become folders, transactions / containers become Transaction folders, delays become Constant Timers, constant variables become User Defined Variables
  - Elements that look like actions but are not HTTP requests are counted and named in a warning; a note reminds you that the structure was not verified against a NeoLoad schema
  - XML is parsed with DOCTYPE and external entities disabled; a binary `.nlp` produces a message telling you to export the project as XML or as-code YAML

### Added - ZIP archives

- **Safe ZIP import** for `.zip` files (and `.nlp` files that are ZIP archives): every supported script, project file and API definition inside is converted and placed in its own folder named after its path; one archive can mix k6, Locust, Gatling, LoadRunner, NeoLoad, HAR, Postman and OpenAPI files
- The archive is read **in memory - nothing is extracted to disk**. Protections: entry names with `..`, absolute paths, drive letters or NUL characters are rejected and reported; at most 5,000 entries, 20 MB per entry, 100 MB in total, nested archives up to 3 levels deep, and a compression-ratio check against zip bombs
- LoadRunner `.usr` projects inside an archive use their own action files (which are not imported twice); non-script files (images, text, `package.json`, Postman environments) are ignored and counted; files that look like scripts but are not recognised are listed as skipped; the **File type** setting filters which tools are imported from an archive

### Added - conversion report (Phase 5)

- New **3. Conversion report** tab in the import dialog, updated live as requests are ticked or unticked:
  - detected source tool(s) and source files, total requests found, selected for import, extracted without warnings, converted with warnings, unsupported items
  - hosts, HTTP methods, endpoints with header names and a payload preview (header values are never printed)
  - warnings grouped by kind: dynamic URLs and run-time values, correlation, unsupported custom code and operations, authentication, missing request body, unrecognised or skipped resources
  - **Copy report**, **Save report...** and an option to save `<name>_report.txt` next to the `.jmx`
- Command line: the converter prints a one-line summary and accepts `--report <file>` (or `--report -` for the console)
- A POST / PUT / PATCH without body or parameters is flagged as a missing body

### Changed

- The Tools menu entry now lists all tools: **Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)...**
- The file chooser accepts `.c`, `.usr`, `.scala`, `.kt`, `.kts`, `.nlp`, `.xml`, `.json`, `.har`, `.yaml`, `.yml` and `.zip`; the **File type** list has *LoadRunner script* and *NeoLoad project* entries; timers / pages / skip-static options apply to the new formats as well
- Command line: `--type` accepts `loadrunner` and `neoload`; `--report` added (including in `--help` usage output)
- `Importer` now has one dispatch shared by files and archive entries; the Postman / HAR / OpenAPI path is unchanged
- Project name, description and Plugins Manager descriptor updated; sample inputs, generated sample `.jmx` files and sample reports are in `docs/samples` (including a sample archive)

### Fixed

- Parse recovery in Scala and Kotlin files no longer discards the rest of the file after one broken statement (there is no `;` to resynchronise on), and one unbalanced call in a LoadRunner function no longer loses the whole function
- A global `setUp(...).protocols(p)` in Gatling is applied to every scenario
- `JmxIntegrationTest.generatedPlanLoadsBackIntoJMeter` writes the generated plan to a temporary file before calling `SaveService.loadTree(File)` (compatible with JMeter 5.6.3)
- `ImportDialog` file filters include `.kts` for Gatling/Auto-detect, `.json` for HAR, and `.zip` for Postman/OpenAPI

### Internal

- New classes: `CParser`, `LoadRunnerConverter`, `NeoLoadConverter`, `ZipImporter`, `ConversionReport`; `DslParser` extended for Scala and Kotlin; `Req.regexExtractors` and Regular Expression Extractor support in `PlanWriter` (only filled by the LoadRunner converter, so existing imports are unaffected)
- No new third-party dependencies; Java 8 source level is kept
- 112 unit and integration tests (6 existing Postman / HAR / OpenAPI + 23 k6 + 15 Locust + 13 Gatling Java + 9 Gatling Scala / Kotlin + 14 LoadRunner + 8 NeoLoad + 11 ZIP + 7 report + 6 JMX integration). The integration tests build real JMeter plans from every format; the XML checks need `-Djmeter.home=<JMeter folder>` and are skipped otherwise

### Known limitations

- **NeoLoad:** extraction is heuristic and was tested against synthetic examples written from the common structure of NeoLoad XML / as-code YAML, not against a large set of real exports. A binary `.nlp` cannot be read. Check every imported request and please report projects that are not recognised
- **LoadRunner:** Web (HTTP/HTML) protocol only; `.prm` parameter files are not read (parameters become `${name}` and are reported); `web_reg_save_param_json` / `_xpath` / `web_reg_find` are reported, not converted; `web_link`, `web_image` and `web_submit_form` have no URL and are not converted; C code that computes URLs or bodies (`sprintf`, string functions) is not evaluated; control flow is imported as written
- **Gatling Scala / Kotlin:** same limits as Java (injection profiles, feeders, extractors, custom `exec` code); the Scala and Kotlin grammars are parsed tolerantly, not compiled - unusual syntax may be reported as unparseable
- **Archives:** Postman environment files inside an archive are not applied; archives larger than the limits above are read partially and say so
- **Report:** warning kinds are assigned by keywords in the warning text
- Not verified in this environment: the release JAR has to be built with `mvn clean package` and a generated plan opened and run in JMeter 5.6.x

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
