Postman, HAR and OpenAPI importer for JMeter. Everything runs offline from the **Tools** menu.

## What's new in 1.2.0

* One menu entry, auto-detect file type; options shown only for the loaded file types
* File type filter is enforced; remove a single loaded file
* Postman pre-request and test scripts as JSR223 Pre / Post Processors (optional)
* GraphQL requests use the GraphQL HTTP Request sampler
* Fixed the "HTTPsampler.Arguments is unset" error with HTTP Request Defaults

## What's new in 1.1.0

* One import dialog: add one or many files, preview every request, tick or untick requests and whole hosts
* Swagger 2.0 and OpenAPI 3.x import (JSON and YAML): sample bodies, path/query/header parameters, servers, tags as folders, security schemes
* HAR: recorded waiting time as timers, pages as Transaction Controllers, skip static files, Response Code assertions
* Postman: environment file import, Bearer / Basic / API Key / OAuth2, status assertions from tests, folder auth inheritance
* Options: threads / ramp-up / loops, base URL override, HTTP Request Defaults, Cookie Manager, `${host}` variables, CSV Data Set Config for variables
* Command-line converter for CI pipelines (no GUI needed)

## Features

* Postman Collection v2.0 and v2.1 (raw, urlencoded, form-data and GraphQL bodies)
* HAR files from Chrome, Firefox, Edge, Fiddler and similar tools
* Nested folders with collection-level auth inheritance
* Generates a complete JMeter test plan (.jmx) with HTTP samplers and Header Managers
* Replace the open plan, merge into it, or only save the .jmx

## Installation

Copy the JAR to JMeter `lib/ext/` and restart JMeter.
Access via **Tools > Import Postman / HAR / OpenAPI...**

## Compatibility

* JMeter 5.5+ (built against 5.6.3)
* Java 8+

## Not included yet

Postman scripts, OAuth2 token fetching, file uploads and automatic correlation are not converted in this release.
