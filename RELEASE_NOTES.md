# JMeter Script Importer 1.3.0

Delivers **Phase 6** of the roadmap: LoadRunner `.prm` parameter files, JSON / XPath / Regex correlation extractors across LoadRunner, Gatling and k6, and automatic Postman environment loading inside ZIP archives.

## What's new in 1.3.0

### LoadRunner `.prm` parameter files
* Companion `.prm` files referenced by `[General] ParameterFile=` (or `<project>.prm`) are loaded next to `.usr` files and inside ZIP archives.
* `Table` parameters sharing the same data file are grouped into one **CSV Data Set Config** with delimiter (`Comma`, `Tab`, `Space`), header row (`StartRow`), and out-of-range policy (`AbortVuser`, `ContinueWithLast`, `ContinueCyclic`) mapped.
* Non-`Table` parameter types and `SelectNextRow=Random|Unique` are reported as warnings.

### JSON / XPath / Regex correlation extractors
* **LoadRunner:** `web_reg_save_param_json` -> **JSON Extractor**, `web_reg_save_param_xpath` -> **XPath2 Extractor**, and `Ordinal=All` / `SelectAll=Yes` -> match number `-1`.
* **Gatling (Java, Scala, Kotlin):** `jsonPath(...).saveAs(...)`, `xpath(...).saveAs(...)`, and `regex(...).saveAs(...)` become **JSON**, **XPath2**, and **Regular Expression Extractors** (`.find(n)` and `.findAll()` supported).
* **k6:** `res.json('path')` and chained property access (`const body = res.json(); const id = body.user.id`) automatically attach a **JSON Extractor** to the producing request.

### Postman environments inside ZIP archives
* Postman environment JSON files inside an archive are automatically detected and applied to Postman collections in the same folder (or to collections when a single archive-wide environment is present).

### Direct-run JMX hardening
* **Header & encoding hygiene:** strips unsafe headers (`Host`, `Content-Length`, `Connection`, HTTP/2 `:...` pseudo-headers) across all formats, sets UTF-8 `contentEncoding` on body requests, infers `Content-Type` for JSON/XML payloads when omitted, deduplicates `CSVDataSet` entries, and sets `ThreadGroup.on_sample_error=continue` / `same_user_on_next_iteration=true`.
* **LoadRunner:** `web_reg_find` becomes `ResponseAssertion` (`contains` / `not_contains`); `Search=Headers` extracts from response headers (`USE_HDRS`); `LB/IC`/`RB/IC` adds `(?i)`; `web_concurrent_*` noted as sequential; `.prm` backslashes normalized.
* **Gatling:** `feed(csv/tsv/ssv/psv(...))` becomes `CSVDataSet`; `header` / `headerRegex` / `bodyString` `saveAs` extractors and `substring()` assertions converted.
* **k6 & Locust:** k6 object destructuring (`const { token } = res.json()`) and Locust `resp.json()['key']` / `.get('key')` emit `JSON Extractor` elements.
* **HAR / OpenAPI / Postman / NeoLoad:** HAR `mimeType` -> `Content-Type`, missing `queryString` merged, multipart `fileName` flagged; OpenAPI 3.1 boolean schema guards; Postman JS destructuring -> valid Groovy; thread-safe NeoLoad parser.

### Fixes
* **Import dialog:** enabled GraphQL sampler option for all request-based formats and CSV Data Set Config option for all variable-producing formats; updated assertion and empty-state labels.
* **CI workflow:** publish Maven packages to GitHub Packages on `refs/tags/v*` only to prevent HTTP `409 Conflict` when pushing `main` and a release tag together.

## Installation

Copy `jmeter-import-plugin-1.3.0.jar` to `<JMETER_HOME>/lib/ext/` (removing any older version) and restart JMeter. Access via **Tools > Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)...**

## Compatibility

* JMeter 5.5+ (built against 5.6.3)
* Java 8+
* No new third-party dependencies
