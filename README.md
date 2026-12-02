# JMeter Postman & HAR Importer
 
> Import **Postman Collections (JSON)** and **HAR files** straight into Apache JMeter as ready-to-run test plans (`.jmx`), from the **Tools** menu. Fully offline: no website, no internet, no remote desktop.
 
| | |
|---|---|
| **Plugin ID** | `jmeter-postman-har-import` |
| **Latest version** | 1.0.0 |
| **Requires** | JMeter 5.5+ (built against 5.6.3), Java 8+ |
| **License** | Apache 2.0 |
 
## Features
 
- **Tools → Import Postman Collection (JSON)**: Postman Collection v2.0 / v2.1
- **Tools → Import HAR file**: HAR exported from Chrome, Firefox, Edge, Fiddler and similar tools
- Converts to a `.jmx` saved next to the source file, then lets you **replace** the open plan, **merge** into it, or just save
- 100% local conversion, no network calls
### What gets converted
 
| Source | Result in JMX |
|---|---|
| Collection name | Test Plan name |
| Collection variables | User Defined Variables (`{{var}}` becomes `${var}`) |
| Folders | Simple Controllers (nested) |
| Requests | HTTP Request samplers (method, host, port, path, query) |
| Headers | HTTP Header Manager per sampler |
| Body: raw / urlencoded / form-data / GraphQL | Body Data / parameters / multipart |
| Auth: bearer / basic / API key (header) | `Authorization` or custom header |
| HAR entries | One HTTP sampler per entry, noisy browser headers removed |
 
Postman dynamic variables mapped: `$guid`, `$randomUUID`, `$timestamp`, `$randomInt`.
 
**Not converted (yet):** Postman pre-request/test scripts, cookies, OAuth2 flows, file uploads.
 
## Installation
 
### Option 1: Manual (works offline)
 
1. Download `jmeter-import-plugin-<version>.jar` from the [Releases](../../releases) page.
2. Copy it to `<JMETER_HOME>/lib/ext/` (not `bin/`).
3. Restart JMeter. The two import entries appear under **Tools**.
### Option 2: JMeter Plugins Manager (custom repository)
 
Add this line to `<JMETER_HOME>/bin/user.properties`, then restart JMeter:
 
```properties
jpgc.repo.address=https://raw.githubusercontent.com/praveen2410-pk/jmeter-import-plugin/main/plugin-repo/jmeter-import-plugin.json
```
 
Open **Options → Plugins Manager → Available Plugins**, search for *Postman & HAR Importer* and install.
 
> Once the plugin is accepted into the official catalogue on jmeter-plugins.org, no extra property is needed.
 
## Usage
 
1. Open JMeter.
2. **Tools → Import Postman Collection (JSON)** or **Tools → Import HAR file**.
3. Select the file. A `.jmx` with the same name is written beside it.
4. Choose **Replace current plan**, **Merge into current plan** or **Only save .jmx**.
## Build from source
 
Requires JDK 8+ and Maven 3.6+.
 
```bash
git clone https://github.com/praveen2410-pk/jmeter-import-plugin.git
cd jmeter-import-plugin
mvn clean package
```
 
Output: `target/jmeter-import-plugin-1.0.0.jar` (Gson is shaded and relocated, so it never clashes with JMeter libraries).
 
To target another JMeter version: `mvn clean package -Djmeter.version=5.6.3`
 
Offline build machine? Run `mvn dependency:go-offline` once on a connected machine and copy the `~/.m2` folder across.
 
## Project layout
 
```
.
├── pom.xml
├── src/main/java/com/localtools/jmeter/importer/
│   ├── ImportMenuCreator.java   # adds the Tools menu entries
│   ├── ImportCommand.java       # file chooser, conversion, load into GUI
│   ├── PostmanConverter.java    # Postman collection -> test plan
│   ├── HarConverter.java        # HAR -> test plan
│   └── JmxBuilder.java          # shared JMeter test plan builder
├── plugin-repo/
│   └── jmeter-import-plugin.json  # Plugins Manager descriptor
├── .github/workflows/build.yml  # CI build + release jar
├── LICENSE
└── README.md
```
 
## Releasing a new version
 
1. Update `<version>` in `pom.xml` and the version entry in `plugin-repo/jmeter-import-plugin.json`.
2. Commit, then tag: `git tag v1.0.1 && git push origin v1.0.1`.
3. GitHub Actions builds the jar and attaches it to the GitHub Release automatically.
## Publishing to the official JMeter Plugins catalogue
 
The catalogue (jmeter-plugins.org) is generated from JSON descriptors in the
[jmeter-plugins](https://github.com/undera/jmeter-plugins) repository.
 
1. Make sure a public GitHub Release holds the jar (stable `downloadUrl`).
2. Fork the jmeter-plugins repository and add your descriptor from `plugin-repo/jmeter-import-plugin.json` under `site/dat/repo/`.
3. Open a pull request and follow the maintainers' feedback.
4. Optionally add a screenshot (`screenshotUrl`) so the plugin shows an image in the catalogue like other plugins.
See https://jmeter-plugins.org/wiki/ for the current contribution rules.
 
## License
 
Licensed under the [Apache License 2.0](LICENSE).
 
