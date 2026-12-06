# Changelog

## Unreleased

- Phase 1 of the universal importer: content-based file detection, per-request/per-import conversion warnings, k6 converter (.js/.mjs/.ts) with a tolerant JS/TS parser (no code execution), warnings column + import notes in the dialog.

## 1.1.1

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
