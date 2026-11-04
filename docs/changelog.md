# Changelog

All notable changes to **thorium**. Format follows [Keep a Changelog](https://keepachangelog.com/);
versions track `version :=` in `build.sbt`.

## [0.11.4-RC1] — 2026-11-04

### Added

- **Access-log credential-header masking.** `Server.accessLogWriter` writes the whole request and
  response header map on every request, which put `cookie` (the signed `APP_SESSION` and the
  `APP_CSRF_TOKEN`) as well as any `authorization` / `set-cookie` value into every access-log line, in
  clear text, twice. Header values named in `SensitiveFieldConfig.sensitiveHeaderNames` are now replaced
  with `maskValue`; the header **name** is preserved, so a log still answers "was a cookie sent on this
  request?" while never carrying a replayable credential. Applies to both the `request` and the
  `response` line.
- **`SensitiveFieldConfig.sensitiveHeaderNames`** — default
  `cookie`, `set-cookie`, `authorization`, `proxy-authorization`. Matched case-insensitively and
  **exactly**, deliberately unlike `sensitiveFieldNames` (which matches as a substring): a header name is
  a fixed token, so `cookie` must not mask a `cookie-policy` header, and `authorization` needs no
  wildcard to cover `Authorization`.
- **`FirstResponderDecoratingFunction.maskHeaders(headers, config)`** — the renderer used by the access
  log. It sits beside the body masking on purpose: `Server.accessLogWriter` and `dumpFormDataBody` now
  share one `SensitiveFieldConfig`, so an application describes what is sensitive in one place instead of
  per logging surface.
- **`app.accessLogger.sensitiveHeaders`** (HOCON string list) — narrows or empties the header set per
  application. `[]` logs headers raw and is intended for a throwaway debug environment only; production
  should keep the default.
- **`AccessLogHeaderMaskingSuite`** — pins that credential values never appear, that header names
  survive, that matching is exact rather than substring, and that the configuration escape hatch works.

### Why

The body/field masking added in `a382b27` ("Add masking sensitive data support in FirstResponder") covers
request **body** fields for `POST`/`PUT`/`PATCH` at TRACE. It never applies to HTTP headers, and it does not
run for `GET`, so the access log was an unguarded second surface: a `GET /contactus` wrote the session
cookie to whatever sink was attached. Logs are copied into files, consoles, SIEMs, tickets and backups —
read far more widely than the request stream itself — so a session identifier in a log is a credential
leak rather than an audit record.

### Changed

- Nothing. The access log keeps every field it had (`timestamp`, `requestId`, `clientIP`, `remoteIP`,
  `proxiedDestinationAddresses`, `method`, `path`, `query`, `scheme`, lengths and timings, plus whatever
  `app.accessLogger.requestProperties` / `responseProperties` add); only credential header values are
  masked.
- Body/field masking (`maskBody`, `maskFormData`, `maskJsonData`, multipart) is untouched.

### Fixed

- **CI test-isolation failure: `IllegalArgumentException: restricted header name: "content-length"`**
  in `CSRFGuardModule_FormData_Isolation_Suite` (both tests). `jdk.httpclient.allowRestrictedHeaders` is
  read **exactly once**, in the static initializer of `jdk.internal.net.http.common.Utils`, so it must be
  set before any code touches `HttpClient`. The build tried twice and both attempts were inert —
  `javacOptions += "-D…"` (javac never reads JVM system properties) and `Test / javaOptions += "-D…"`
  (applies only when forking, and this build runs tests in-process) — so three suites set it from their
  **class body** instead, which loses a race: with suites running concurrently in one JVM, any of the
  ~10 `HttpClient`-using suites can initialise `Utils` first, and every later `setProperty` is ignored.
  Replaced with `Test / testOptions += Tests.Setup(...)`, which runs once in the test JVM before suites
  are scheduled; the three duplicated `System.setProperty` lines are removed.
  Verified: **3 consecutive full-suite runs, 308 passed, 0 failed, 0 restricted-header exceptions** —
  with no `-D` on the command line, so the fix carries itself.
  (Surfaced by the sbt 1.13.1 bump: 4 runs green before the bump, 3 failures in 8 runs after it.)
- Note for anyone copying the test pattern: `HttpClient` computes `Content-Length` for a body of known
  length, so main code should never set that header by hand — a production JVM will not have the
  property and will throw.

### Notes

- Bumped to **`0.11.4-RC1`**; not published. A release candidate, not a release.
- **Dependency finding, recorded so it is not "fixed" the wrong way:** `armeria-logback 1.42.0` ships **no
  classes** — it is a 684-byte alias whose only content is `armeria.versions.properties`. The usable
  appender (`com.linecorp.armeria.common.logback.RequestContextExportingAppender`) lives in
  **`armeria-logback12`**, which declares `logback-classic:1.2.13` at compile scope. Excluding
  `armeria-logback12` therefore deletes the integration rather than upgrading the backend — do not do it.
  The backend version is decided by **resolution**: an application that declares `logback-classic 1.6.x`
  evicts 1.2.13 and keeps the appender working.
- Once released, a consuming application can stop silencing
  `com.linecorp.armeria.logging.access` in its `logback.xml` and get its access log back without the
  credential leak.
