# JMeter Script Importer 1.1.1

Import Postman collections, HAR files, Swagger / OpenAPI specs and now **k6, Locust and Gatling (Java)** scripts into Apache JMeter as ready-to-run test plans. Everything runs offline from the **Tools** menu. Scripts are parsed, never executed.

## What's new in 1.1.1

### New source formats

| Tool | Files | What is extracted |
|---|---|---|
| **k6** | `.js`, `.mjs`, `.ts` | `http.get / post / put / patch / del / head / options / request / batch`, URLs (static and built from constants and templates), headers, cookies, basic auth, JSON / string / form / multipart bodies, query parameters, `__ENV` defaults, `group()`, `sleep()`, status `check()`, helper functions, loops over static data |
| **Locust** | `.py` | `HttpUser` / `FastHttpUser` / `TaskSet` classes, `@task` methods, `on_start` / `on_stop`, `self.client.get / post / put / patch / delete / head / options / request`, `params=`, `json=`, `data=`, `headers=`, `auth=`, `cookies=`, `name=`, `host`, `wait_time`, `time.sleep`, session headers, f-strings / `.format()` / `%` |
| **Gatling (Java DSL)** | `.java` | `http.baseUrl(...)` and protocol headers, scenarios, `ChainBuilder`s, `get / post / put / patch / delete / head / options / httpRequest`, query / form parameters, headers, `StringBody` and text blocks, `RawFileBody`, `#{var}` and `session.getString`, `pause`, `group`, `repeat`, status `check` |

Every extracted value is mapped to the matching JMeter field: **protocol, server name, port, path, method, query parameters, headers, body, authentication, cookies, think time**. The full URL is never put into the Path field.

Example - this k6 call:

```javascript
http.post('https://api.example.com/v1/users',
  JSON.stringify({ name: 'John', age: 30 }),
  { headers: { 'Content-Type': 'application/json', 'Authorization': 'Bearer abc123' } });
```

becomes an HTTP Request with protocol `https`, server `api.example.com`, method `POST`, path `/v1/users`, both headers and the body `{"name":"John","age":30}`. The equivalent Locust and Gatling scripts produce the same sampler.

### Smarter import

* **Automatic file detection by extension and content** - a `.js` file must be a k6 script, a `.py` file a Locust file, a `.java` file a Gatling simulation; anything else gets a clear "not recognised" message. Binary files and files over 20 MB are rejected.
* **Conversion warnings - nothing is dropped silently.**
  * A **Warnings** column in the request table; hover a row to read the method, URL, body preview and every warning
  * An **Import notes** pop-up after loading, and a "with warnings" count in the status line
  * Warnings are also saved in each sampler's comment in the `.jmx`
* **Run-time values become JMeter variables** (`${token}`, `${uid}`, `${__Random(1,9)}`, `${__UUID()}`) and are reported on the request that uses them, so you know exactly what to extract or define.
* **Best effort, never a crash** - a statement that cannot be parsed is skipped and reported, the rest of the file is still converted.
* **Safe** - imported code is never executed; only its text is analysed.

### Menu and dialog

* The menu entry is now **Tools > Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling)...**
* The file chooser and **File type** list include the new formats; *Auto-detect* is still the default.
* Timer, page and static-file options also apply to k6, Locust and Gatling files.
* Command line: `--type k6|locust|gatling`.

### Fixes

* Syntax errors inside function bodies of imported scripts are now reported instead of being skipped silently.

## Upgrading

* Replace the old jar in `<JMETER_HOME>/lib/ext/` with `jmeter-import-plugin-1.1.1.jar` and restart JMeter.
* The plugin ID is unchanged (`jmeter-postman-har-import`), so Plugins Manager treats this as an update.
* Existing Postman, HAR and OpenAPI import behaves exactly as in 1.1.0.

## Installation

Copy the JAR to JMeter `lib/ext/` and restart JMeter.
Access via **Tools > Import Script / Collection...**

## Compatibility

* JMeter 5.5+ (built against 5.6.3)
* Java 8+
* No new third-party dependencies

## Known limitations

* **k6:** load options (`vus`, `stages`, `thresholds`) and non-status checks are not converted; `http.batch` runs sequentially; loops over unknown data are imported once.
* **Locust:** task weights are not converted (tasks run in definition order); `between(a, b)` becomes a constant average timer; response data needs a JMeter extractor.
* **Gatling:** **Java DSL only** (Scala and Kotlin are not supported yet); injection profiles, feeders, `saveAs` extractors, other checks and custom `exec(session -> ...)` code are reported but not converted.
* Still not converted anywhere: OAuth2 token fetching, automatic correlation. File uploads are flagged and need the file selected in the sampler.

## Not included yet

Planned for later releases: Gatling Scala and Kotlin, LoadRunner / VuGen, NeoLoad, ZIP archives containing several scripts, an extended conversion report and preview. These formats are not supported in 1.1.1.
