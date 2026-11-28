# Changelog

All notable changes to **thorium**. Format follows [Keep a Changelog](https://keepachangelog.com/);
versions track `version :=` in `build.sbt`.

## [0.11.4-RC1] — 2026-11-04

### 2026-11-28 — QUERY: the content type is enforced, advertised, and a bad query is a 422

A `QUERY` carries a body, so the media type of that body is part of the request. Three things were
missing after the 2026-11-27 split: the framework enforced the type only on the annotated-service
converter path (a plain `Action` route accepted anything, or nothing), no response told a client what
a QUERY route accepts, and "well-formed but impossible" had no status between `400` and `500`.
A fourth was a logging hole: the body dump did not run for `QUERY`, so a QUERY body was not masked.

#### Added

- **`QuerySemantics` + `QuerySemanticsDecoratingFunction`** (`decorators/QuerySemantics.scala`) — one
  route decorator, installed for every route, that states the QUERY contract once:
  - a QUERY with **no** `Content-Type` is `400`;
  - a QUERY whose type is not accepted is `415`;
  - the accepted set is the matched route's own `.consumes(...)`, or
    `application/x-www-form-urlencoded` when it declares none;
  - every response from a route that accepts QUERY carries `Accept-Query` with that set, set on the
    request context so Armeria merges it into the final response (including error responses);
  - it does nothing for `POST`/`PUT`/`PATCH` or for a request to the fallback route, so a QUERY to an
    unknown path is still a `404`, never a `400`.
  Because it is a route decorator it covers a plain `Action` route and an annotated service alike —
  the converter path is no longer the only guard.
- **`QueryNotProcessable`** (`QueryNotProcessable.scala`) and **`QueryNotProcessableHandler`** — a
  handler that parses a well-formed query but cannot execute it (unknown table or field, unsupported
  operator) throws `QueryNotProcessable("unknown table: orders")` and the framework answers
  `422 Unprocessable Content` with the reason. The handler is installed **first** in the error-handler
  chain (the chain stops at the first non-null answer), so an application handler that renders every
  failure as a 500 cannot swallow it. Every other exception still renders through the application
  handler and Armeria's default; a plain `RuntimeException` is still a `500`. A handler that controls
  its own return value can keep using the existing `UnprocessableEntity(...)` result — both end at 422.
- **`Accept-Query` on a `405`** — `MethodNotAllowedHandler` now also reports the QUERY route's accepted
  media types, so `POST` to a QUERY-only route answers `Allow: QUERY` **and**
  `Accept-Query: application/x-www-form-urlencoded`. `Allow` is unchanged and still exact.
- **`QUERY` on the trace body-dump path** — `FirstResponderDecoratingFunction.dumpFormDataBody` dumps
  and masks a QUERY body with the same `SensitiveFieldConfig` as a POST body. The list is about *where
  a body arrives* only: CSRF and Recaptcha still treat QUERY as safe and read-only.

#### Measured, not assumed

- **`ctx.config().route()` inside a route decorator** gives the **matched** route when a service
  matched (methods `[QUERY]`, consumes `[application/x-www-form-urlencoded]` as declared), and the
  **fallback** catch-all (`isFallback() == true`, every method listed) when nothing matched — a
  rejected media type, a wrong method or an unknown path. `QuerySemantics.isQueryRoute` therefore
  requires `!route.isFallback()`; otherwise a QUERY to an unknown path would have been a 400 and every
  404 would have advertised `accept-query`.
- **Route decorators execute in reverse order of insertion.** A probe decorator installed before the
  framework's own never sees a QUERY rejected by the guard (`QueryMethodSuite`, "decorator order: the
  QUERY guard rejects before any inner decorator or handler runs"): the 400 wins, the handler counter
  stays 0.

#### What Armeria already did

A route that declares `.consumes(...)` and receives a different media type never routes to that
service: Armeria answers `415` through `FallbackService` before any service (and before this
decorator, which then sees the fallback config). That rule is unchanged and was not re-implemented.
What was added is for the cases Armeria cannot decide — a route with no `.consumes(...)` (the form
default applies) and a missing `Content-Type` — plus `Accept-Query`, which Armeria does not emit.
Consequence, stated rather than faked: a `415` raised at routing for a `.consumes(...)` mismatch
carries no `Accept-Query`, because the matched route is no longer visible to the request context; the
value would have to be guessed.

#### Tests

`QueryMethodSuite` grows from 12 to 23 cases (dedicated port 8091): the 400 and 415 on a **plain
`Action`** route with the handler counter pinned at 0; the 415 Armeria owns for `.consumes(...)`; a
JSON-accepting QUERY route proving the accepted set is read from *that* route; the 404-not-400 guard;
the decorator-order probe; exact `Accept-Query` on a 200, on its own 400/415 and on the 405 with
`Allow: QUERY`; `422` for a syntactically fine but impossible QUERY with a `500` control; and a
TRACE-level dump proving a QUERY body's `password` is `***REDACTED***` and the secret never reaches
the log, the same way a POST body is masked. Each new case was run against a build with its change
removed and failed there. Full `sbt test`: **331 passed, 0 failed, 7 ignored** (the suite goes from 12
to 23 cases; the rest of the suite is unchanged).

#### Not changed, on purpose

- **The CSRF set** stays `POST, PUT, DELETE, PATCH`; QUERY is a non-modifying method and stays out.
- **Recaptcha** still bypasses GET and QUERY as read-only.
- **POST, PUT and PATCH behaviour**, in the converter, the binder, the guards and the routes.
- **The version.** `0.11.4-RC1` is the cut this work belongs to; nothing is published, tagged or pushed.

### 2026-11-27 — QUERY: one body decoder, two contracts

#### Added

- **`carriesFormBody(m: HttpMethod)`** (`private[thorium]`, in `FormUrlEncoded.scala`) — one named
  predicate, `POST | PUT | PATCH | QUERY`, that answers **only** "does this method carry an
  `application/x-www-form-urlencoded` payload in its body?". It says nothing about safety,
  idempotency, caching or CSRF; sharing the body *decoder* is not sharing the *contract*. It is now
  the single source of truth for the two places that used to answer the question separately.
- **`MethodNotAllowedHandler`** — adds the `Allow` header RFC 9110 §15.5.6 requires to a `405`.
  Armeria 1.42 defers a bare `HttpStatusException(METHOD_NOT_ALLOWED)` from `FallbackService` and the
  matched route methods are gone by then, so the header is rebuilt by asking Armeria's own router
  (`VirtualHost.findServiceConfig` once per known method against the same routing context). It
  renders through Armeria's default handler — status, body and content-type are unchanged — and
  returns `null` for every other status, so nothing else is affected.
- **`QueryMethodSuite`** (12 cases, dedicated port 8091) — QUERY binds a form body and the handler
  sees `HttpMethod.QUERY`; the same fields in the URI via GET give a byte-identical response; PUT and
  PATCH bind the same body; missing `Content-Type` is a 400 and a rejected one a 415; `POST` to a
  QUERY-only route is a 405 with `Allow: QUERY`; CSRF rejects POST without a token and accepts QUERY
  without one; Recaptcha challenges POST and bypasses QUERY.

#### Fixed

- **`FormUrlEncodedRequestConverterFunction` accepted `POST` only.** A `PUT`/`PATCH` annotated
  service taking a `FormUrlEndcoded` parameter fell through the converter and answered `400` even
  though `Extensions.bindFromRequest` was perfectly capable of reading its body. Every method that
  carries a form body now converts.
- **`bindFromRequest` merged URI parameters for every method it did not name.** The list was
  `POST | PUT | PATCH`; anything else — including `QUERY` — merged `request.queryParamsList` *after*
  the body, so `?name=uri` silently overwrote a submitted `name=body`. The rule is now expressed by
  the predicate: GET (and any other bodyless method) keeps the URI fallback; a body-carrying method
  binds the body only.
- **`RecaptchaGuardModule` challenged `QUERY`.** It is now exempt for the same reason `GET` is — it is
  a safe, read-only method — not because it looks like `POST`. The check is written as safety, and is
  deliberately not expressed as `carriesFormBody`.

#### Why

`QUERY`, standardised for exactly this purpose, carries a request body and is **safe and idempotent**.
The temptation is to treat it as a `POST` that happens to be called something else: add it to the
CSRF set for "symmetry", challenge it in Recaptcha, and register it against the `POST` route. Each of
those borrows a contract that does not belong to it. A safe method must not be forced to present an
anti-forgery token or a captcha, and a route registered for `QUERY` must not answer `POST` (or be
reachable by one). What the two methods genuinely share is the parser that turns
`a=1&b=2` into fields — nothing more.

#### Not changed, on purpose

- **The CSRF set.** `CSRFGuardModule.verificationRequiredMethods` is still
  `POST, PUT, DELETE, PATCH`; `QUERY` is absent, and `QueryMethodSuite` pins the exemption so a later
  "symmetry" edit fails the build.
- **`POST` behaviour**, in the converter, the binder and both guard modules.

#### Notes

- **`0.11.4-RC1` is cut on 2026-11-27** — the first cut containing this change, together with the
  access-log masking above. The artefact is staged locally (`sbt publish`, `publishTo` is the
  `localStaging` file repository); Maven Central publication is the tag-triggered CI job
  (`sbt clean publishSigned sonaUpload`). Signing needs the CI-held key, so until that job runs the
  version is not resolvable from any repository.
- No documentation or identifier makes `QUERY` a synonym for `POST`. The wording used is: *QUERY's
  payload is decoded with the same form parser; its contract is safe and read-only.*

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
