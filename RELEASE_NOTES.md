# JMeter Script Importer 1.2.0

Import Postman collections, HAR files, Swagger / OpenAPI specs and scripts or projects from **k6, Locust, Gatling, LoadRunner and NeoLoad** into Apache JMeter as ready-to-run test plans - single files or whole ZIP archives. Everything runs offline from the **Tools** menu. Scripts are parsed, never executed.

1.2.0 completes the universal importer (phases 3 to 5 of the plan): **Gatling Scala and Kotlin, LoadRunner / VuGen, NeoLoad, safe ZIP import and a conversion report.**

## What's new in 1.2.0

### New source formats

| Tool | Files | What is extracted |
|---|---|---|
| **Gatling Scala / Kotlin** | `.scala`, `.kt`, `.kts` | The same mapping as Gatling Java: `http.baseUrl`, protocol headers, scenarios, chains, `get / post / put / patch / delete / head / options`, parameters, headers, bodies (`s"..."`, `"""..."""`, `.stripMargin`, `.trimIndent()`, string templates), `#{var}`, `pause`, `group`, `repeat`, status `check`, `Map("a" -> "b")` / `mapOf("a" to "b")`, trailing blocks and lambdas |
| **LoadRunner / VuGen** | `.c`, `.usr` | `web_url`, `web_submit_data`, `web_custom_request`, `web_rest`, `web_add_header`, `web_add_auto_header`, `web_add_cookie`, `web_set_user`, `{parameters}`, `lr_think_time`, transactions, EXTRARES resources, helper functions, and **correlation: `web_reg_save_param*` becomes a Regular Expression Extractor** |
| **NeoLoad** (best effort) | `.nlp`, `.xml`, `.json`, `.yaml`, `.yml` | User paths, transactions, delays, constant variables, servers and HTTP requests (method, URL / path, host, port, headers, parameters, body, content type, cookies, authentication) found by their structure |
| **ZIP archives** | `.zip` (and `.nlp` files that are ZIPs) | Every supported file inside, in any mix of tools, each in its own folder - nested archives included |

LoadRunner correlation example - this:

```c
web_reg_save_param("token", "LB=\"access_token\":\"", "RB=\"", "Ord=1", LAST);
web_submit_data("login", "Action=https://www.shop.io/api/login", "Method=POST", ITEMDATA,
    "Name=user", "Value={username}", ENDITEM, LAST);
```

becomes a POST sampler to `https://www.shop.io/api/login` with the form field `user=${username}` and a **Regular Expression Extractor** that stores the access token in `${token}`.

### Safe ZIP import

* Archives are read **in memory; nothing is extracted to disk**.
* Entry names containing `..`, absolute paths, drive letters or NUL characters are rejected and reported.
* Limits protect against zip bombs: 5,000 entries, 20 MB per entry, 100 MB in total, 3 levels of nested archives, and a compression-ratio check.
* A LoadRunner `.usr` project inside an archive uses its own action files; images, text files, `package.json` and other non-scripts are ignored and counted; files that look like scripts but are not recognised are listed as skipped.
* The **File type** setting limits which tool is imported from an archive.

### Conversion report

A new **Conversion report** tab (and `--report` on the command line) summarises the import before you generate anything:

* detected source tool(s) and files, total requests found, selected, extracted without warnings, converted with warnings, unsupported items
* hosts, HTTP methods, endpoints with header names and payload previews (header values such as tokens are never printed)
* warnings grouped by kind: **dynamic URLs and run-time values, correlation, unsupported custom code and operations, authentication, missing request body, unrecognised or skipped resources**
* **Copy report**, **Save report...**, and an option to save `<name>_report.txt` next to the `.jmx`; it updates live as you tick or untick requests

### Other changes

* The menu entry is now **Tools > Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)...**
* The file chooser accepts `.c`, `.usr`, `.scala`, `.kt`, `.kts`, `.nlp`, `.xml` and `.zip`; the **File type** list has *LoadRunner script* and *NeoLoad project*.
* Command line: `--type loadrunner|neoload`, `--report <file|->`, and a one-line summary after every conversion.

### Fixes

* Gatling: a global `setUp(...).protocols(p)` is applied to every scenario.
* Scala / Kotlin and LoadRunner files recover from a syntax error without losing the rest of the file.
* `JmxIntegrationTest` uses `SaveService.loadTree(File)` compatible with JMeter 5.6.3.

## Upgrading

* Replace the old jar in `<JMETER_HOME>/lib/ext/` with `jmeter-import-plugin-1.2.0.jar` and restart JMeter.
* The plugin ID is unchanged (`jmeter-postman-har-import`), so Plugins Manager treats this as an update.
* Existing Postman, HAR, OpenAPI, k6, Locust and Gatling Java import behaves as in 1.1.1.

## Installation

Copy the JAR to JMeter `lib/ext/` and restart JMeter.
Access via **Tools > Import Script / Collection...**

## Compatibility

* JMeter 5.5+ (built against 5.6.3)
* Java 8+
* No new third-party dependencies

## Known limitations

* **NeoLoad support is best effort.** NeoLoad's project format is proprietary; requests are recognised by their structure and were tested against synthetic examples, not a large set of real exports. A binary `.nlp` cannot be read - export the project as XML or as-code YAML. Review every imported request, and please report projects that are not recognised.
* **LoadRunner:** Web (HTTP/HTML) protocol only; parameter files (`.prm`) are not read; `web_reg_save_param_json` / `_xpath` and `web_reg_find` are reported but not converted; `web_link`, `web_image` and `web_submit_form` have no URL and are not converted; URLs built with C string functions are not evaluated.
* **Gatling:** injection profiles, feeders, `saveAs` extractors, other checks and custom `exec` code are reported but not converted (Java, Scala and Kotlin alike).
* **k6 / Locust:** as in 1.1.1 - load options, task weights and non-status checks are not converted.
* Postman environment files inside an archive are not applied.
* Still not converted anywhere: OAuth2 token fetching, automatic correlation beyond LoadRunner boundaries. File uploads are flagged and need the file selected in the sampler.
* Warnings are grouped in the report by keywords in their text.
