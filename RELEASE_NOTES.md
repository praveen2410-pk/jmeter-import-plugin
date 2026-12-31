# JMeter Script Importer 1.3.0

Delivers **Phase 6** of the roadmap plus direct-run JMX hardening, a single-window responsive UI, resilience fixes, and a **P0 Postman Groovy compatibility fix**.

## What's new in 1.3.0

### New features
* **LoadRunner `.prm` parameter files:** companion `.prm` files (`[General] ParameterFile=` or `<project>.prm`) are loaded next to `.usr` files and inside ZIP archives. `Table` parameters sharing a data file generate a single **CSV Data Set Config**; Windows backslashes are normalized.
* **Correlation extractors (JSON / XPath2 / Regex / headers):**
  * **LoadRunner:** `web_reg_save_param_json`, `web_reg_save_param_xpath`, `Search=Headers`, `LB/IC=`/`RB/IC=`, and `Ordinal=All` / `SelectAll=Yes`.
  * **Gatling (Java, Scala, Kotlin):** `jsonPath`, `xpath`, `regex`, `header`, `headerRegex`, and `bodyString` `saveAs` (`.find(n)` and `.findAll()` supported).
  * **k6:** `res.json('path')`, chained property access, and object destructuring (`const { access_token } = res.json()`).
  * **Locust:** `r.json()['key']` and `r.json().get('key')`.
* **Assertions & feeders:** LoadRunner `web_reg_find` (`contains` / `not_contains`), Gatling `substring()` (`.notExists()`), and Gatling `feed(csv|tsv|ssv|psv(...))` → **CSV Data Set Config**.
* **Postman environments in ZIP archives:** automatically detected and applied to Postman collections in the same folder.

### Direct-run JMX hardening
* Strips unsafe headers (`Host`, `Content-Length`, `Connection`, HTTP/2 `:...` pseudo-headers) across all formats.
* Sets `UTF-8` encoding on requests with a body and infers `Content-Type` (`application/json` / `application/xml`) when missing.
* Deduplicates `CSVDataSet` entries and sets `ThreadGroup.on_sample_error=continue` / `same_user_on_next_iteration=true`.
* Postman `ScriptConverter` translates JS object destructuring (`const { a, b } = expr`) to valid Groovy.
* Shared UTF-8 BOM / UTF-16LE/BE text decoding and null-safe parsing for malformed Postman, HAR, OpenAPI, and truncated scripts.

### Bug & UI fixes
* **P0 fix:** removed `PmExpect.equals(def)` override from `postman_shim.groovy` that failed Groovy 3.0.20 compilation in JMeter 5.6.3 (mapped `.to.equals(` → `.to.equal(`).
* **LoadRunner header regex:** normalized `\r\n` → `\n` on `Search=Headers` so extractors match JMeter headers at runtime.
* **k6 chained extraction:** stopped propagating stale `loginRes.json()` warnings onto extracted variables.
* **Single-window, small-screen UI:** switched `ImportDialog` to a single-instance `JFrame` with native Minimize/Maximize/Close buttons, taskbar-safe sizing (`fitToScreen()`), JMeter window icon, `Escape` to close, proper button enable/disable states, and cleaner labels (removed `/ Collection`, step numbers, and trailing `...`).
* **CI & repo:** GitHub Packages deploy now runs on `refs/tags/v*` only (prevents HTTP `409 Conflict`). Generated `*.jmx` files are ignored in `.gitignore`.

## Installation

Download `jmeter-import-plugin-1.3.0.jar`, copy it to `<JMETER_HOME>/lib/ext/` (remove older versions), and restart JMeter. Open **Tools > Import Script (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)**.

## Verification

* **134 / 134** unit and integration tests passing against Apache JMeter 5.6.3 (**0 skipped**).
* Live headless JMeter runs verified **0.00% errors** for Postman (+ GraphQL), k6, Locust, and LoadRunner (+ `.prm` CSV).
