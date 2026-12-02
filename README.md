# JMeter Import Plugin: Postman Collection + HAR to JMX

Adds two entries to the JMeter **Tools** menu (next to "Import from cURL"):

- **Import Postman Collection (JSON)...**
- **Import HAR file...**

Everything runs locally. No internet, website or RDP is needed at runtime.

## Build (needs JDK 8+ and Maven, once, on any machine with internet)

```bash
//merge cmnd
mvn clean package
```

Output: `target/jmeter-import-plugin-1.0.0.jar` (Gson is bundled and relocated inside it).

Offline build machine? Run `mvn dependency:go-offline` once on a connected machine
and copy the `~/.m2` folder across.

## Install

Copy the jar to **`<JMETER_HOME>/lib/ext/`** (not `bin/`), then restart JMeter.
Tools menu now shows the two new items.

## What gets converted

| Source | Result in JMX |
|---|---|
| Collection name | Test Plan name |
| Collection variables | User Defined Variables (`{{var}}` becomes `${var}`) |
| Folders | Simple Controllers (nested) |
| Requests | HTTP Request samplers (method, host, port, path, query) |
| Headers | HTTP Header Manager per sampler |
| Body raw / urlencoded / form-data / graphql | Body Data / parameters / multipart |
| Auth bearer / basic / apikey (header) | Authorization header |
| HAR entries | One HTTP sampler per entry, noisy browser headers skipped |

Postman dynamic vars mapped: `$guid`, `$randomUUID`, `$timestamp`, `$randomInt`.

Not converted: Postman pre-request/test scripts, cookies, OAuth2 flows, file uploads.

## Publish to the JMeter Plugins Manager

1. Host the jar at a public, stable URL (GitHub Releases works).
2. Create a descriptor and submit it per https://jmeter-plugins.org (contribution guide,
   pull request to the plugins repository). Example entry:

```json
[{
  "id": "local-import-postman-har",
  "name": "Import Postman Collection and HAR to JMX",
  "description": "Tools menu actions to convert Postman collections and HAR files to JMX offline.",
  "screenshotUrl": "",
  "helpUrl": "https://github.com/YOU/jmeter-import-plugin",
  "vendor": "YOUR NAME",
  "markerClass": "com.localtools.jmeter.importer.ImportCommand",
  "versions": {
    "1.0.0": {
      "changes": "Initial release",
      "downloadUrl": "https://github.com/YOU/jmeter-import-plugin/releases/download/v1.0.0/jmeter-import-plugin-1.0.0.jar",
      "libs": {},
      "depends": []
    }
  }
}]
```

For private/company use, host that JSON yourself and point JMeter at it with
`jpgc.repo.address=https://your-host/repo.json` in `user.properties`.
