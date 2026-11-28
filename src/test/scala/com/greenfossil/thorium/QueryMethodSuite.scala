/*
 * Copyright 2022 Greenfossil Pte Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.greenfossil.thorium

import com.greenfossil.thorium.{*, given}
import com.greenfossil.thorium.decorators.RecaptchaGuardModule
import com.linecorp.armeria.common.{HttpMethod, HttpRequest, HttpResponse, MediaType}
import com.linecorp.armeria.server.annotation.{Patch, Post, Put}
import com.linecorp.armeria.server.{DecoratingHttpServiceFunction, HttpService, ServiceRequestContext}

import java.net.{URI, http}
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.compiletime.uninitialized

/**
 * `QUERY` and `POST` are different contracts that happen to share a body *decoder*.
 *
 * This suite pins the split, not the sharing:
 *
 *   - a QUERY route is registered for QUERY and POST to it is a 405 with `Allow: QUERY`;
 *   - a QUERY body binds through the form parser, and the same fields in the URI bind via GET —
 *     the two responses are byte-identical, which is the fallback-equality contract;
 *   - PUT and PATCH bind a form body too (the converter used to accept POST only, so those methods
 *     fell through even though the binder read their bodies);
 *   - CSRF does **not** challenge QUERY (its set stays POST/PUT/DELETE/PATCH) while POST without a
 *     token is rejected — a "symmetry" change to the CSRF list fails this suite;
 *   - Recaptcha does not challenge QUERY while it does challenge POST;
 *   - the QUERY content-type contract is enforced by the framework for a plain `Action` route (400
 *     when absent, 415 when the route does not accept it) *before* the handler runs, and the guard
 *     is outer to the rest of the decorator chain — a probe decorator never sees a rejected request;
 *   - `Accept-Query` advertises the route's own `.consumes(...)` (form-data when it declares none),
 *     on a successful response and on the 405 a POST to a QUERY-only route receives;
 *   - a well-formed QUERY that cannot be answered is a 422 (`QueryNotProcessable`), never 500 or 400;
 *   - a QUERY body dumped at TRACE is masked by the same `SensitiveFieldConfig` as a POST body.
 */
object QueryMethodAnnotatedService:

  // Annotated services are the only path through `FormUrlEncodedRequestConverterFunction`.
  // `@Post`/`@Put`/`@Patch` all decode the same form body now; before, only `@Post` did.
  private def describe(method: String, form: FormUrlEndcoded): String =
    s"$method|name=${form.getFirst("name").getOrElse("<none>")}|age=${form.getFirst("age").getOrElse("<none>")}"

  @Post("/annotated/form")
  def postForm(form: FormUrlEndcoded)(implicit req: Request): String =
    describe(req.method.name, form)

  @Put("/annotated/form")
  def putForm(form: FormUrlEndcoded)(implicit req: Request): String =
    describe(req.method.name, form)

  @Patch("/annotated/form")
  def patchForm(form: FormUrlEndcoded)(implicit req: Request): String =
    describe(req.method.name, form)

end QueryMethodAnnotatedService

class QueryMethodSuite extends munit.FunSuite:

  private val port = 8091
  private val formMediaType = MediaType.FORM_DATA.toString

  /** Counts handler invocations, so a rejection can be proven to happen *before* the handler. */
  private val plainQueryCalls = new java.util.concurrent.atomic.AtomicInteger(0)
  private val consumedQueryCalls = new java.util.concurrent.atomic.AtomicInteger(0)

  @volatile private var server: Server = uninitialized

  override def beforeAll(): Unit =
    server = Server(port)
      // A QUERY-only route: POST to it must be a 405 whose Allow lists QUERY.
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/route/query").consumes(MediaType.FORM_DATA).build:
          Action { implicit req =>
            import com.greenfossil.data.mapping.Mapping.*
            tuple("name" -> text, "age" -> text).bindFromRequest().fold(
              errors => BadRequest(s"binding failed: $errors"),
              (name, age) => s"name=$name;age=$age".withHeaders("X-Observed-Method" -> req.method.name)
            )
          }
      // The GET fallback: the same fields in the URI must produce the same response.
      .addRoute: route =>
        route.get("/route/query-get").build:
          Action { implicit req =>
            import com.greenfossil.data.mapping.Mapping.*
            tuple("name" -> text, "age" -> text).bindFromRequest().fold(
              errors => BadRequest(s"binding failed: $errors"),
              (name, age) => s"name=$name;age=$age".withHeaders("X-Observed-Method" -> req.method.name)
            )
          }
      // A PLAIN Action route (no annotated service, no .consumes): the framework must enforce the
      // QUERY content-type contract here too, not only on the converter path.
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/query/plain").build:
          Action { _ =>
            plainQueryCalls.incrementAndGet()
            "plain-query-ok"
          }
      // The same, with an explicit consumes set that does not accept JSON.
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/query/form-only").consumes(MediaType.FORM_DATA).build:
          Action { _ =>
            consumedQueryCalls.incrementAndGet()
            "form-only-ok"
          }
      // A QUERY route that accepts JSON, to prove the accepted set comes from THIS route's consumes().
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/query/json").consumes(MediaType.JSON).build:
          Action { implicit req => s"json-query-ok:${req.asText}" }
      // Well-formed QUERY, semantically impossible: an unknown table is not a 400 and not a 500.
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/query/unprocessable").consumes(MediaType.FORM_DATA).build:
          Action { _ => throw QueryNotProcessable("unknown table: orders") }
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/query/boom").consumes(MediaType.FORM_DATA).build:
          Action { _ => throw new RuntimeException("boom") }
      // Body-dump paths (masking): the same field names arrive over QUERY and over POST.
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/dump/query").consumes(MediaType.FORM_DATA).build:
          Action { _ => "dump-query-ok" }
      .addRoute: route =>
        route.post("/dump/post").consumes(MediaType.FORM_DATA).build:
          Action { _ => "dump-post-ok" }
      .addServices(QueryMethodAnnotatedService)
      .start()

  override def afterAll(): Unit =
    if server != null then server.stop()

  /**
   * Runs a case and prints its own verdict line. MUnit reports failures only, and the brief for this
   * suite is that a green run *names* every case — a summary count cannot be attributed to a case.
   */
  private def testCase(name: String)(body: => Any)(using munit.Location): Unit =
    test(name) {
      body
      println(s"CASE PASS: $name")
    }

  private def send(target: Server,
                   method: String,
                   pathAndQuery: String,
                   body: String = null,
                   contentType: String = null): http.HttpResponse[String] =
    val builder = http.HttpRequest
      .newBuilder(URI.create(s"http://localhost:${target.port}$pathAndQuery"))
      .timeout(Duration.ofSeconds(30))
      .method(
        method,
        if body == null then http.HttpRequest.BodyPublishers.noBody()
        else http.HttpRequest.BodyPublishers.ofString(body)
      )
    if contentType != null then builder.header("Content-Type", contentType)
    http.HttpClient
      .newBuilder()
      .connectTimeout(Duration.ofSeconds(10))
      .build()
      .send(builder.build(), http.HttpResponse.BodyHandlers.ofString())

  private def observedMethod(resp: http.HttpResponse[String]): Option[String] =
    val values = resp.headers().allValues("x-observed-method")
    Option(values).filterNot(_.isEmpty).map(_.get(0))

  // ---------------------------------------------------------------------------
  // 1. QUERY / 2. GET fallback
  // ---------------------------------------------------------------------------

  testCase("QUERY: a form body binds the fields and the handler sees HttpMethod.QUERY") {
    val resp = send(server, "QUERY", "/route/query", "name=homer&age=41", formMediaType)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertEquals(observedMethod(resp), Some("QUERY"))
    assertNoDiff(resp.body(), "name=homer;age=41")
  }

  testCase("GET: the same fields in the URI produce the identical response (fallback equality)") {
    val queryResp = send(server, "QUERY", "/route/query", "name=homer&age=41", formMediaType)
    val getResp = send(server, "GET", "/route/query-get?name=homer&age=41")

    assertEquals(getResp.statusCode(), 200, s"body:${getResp.body()}")
    assertEquals(observedMethod(getResp), Some("GET"))
    assertNoDiff(getResp.body(), queryResp.body())
  }

  testCase("QUERY: URI parameters do not overwrite submitted body fields") {
    // Before the carriesFormBody split, QUERY fell into the `case _` branch and merged URI
    // parameters *after* the body, so `name=uri` would have won over `name=body`.
    val resp = send(server, "QUERY", "/route/query?name=uri&age=99", "name=body&age=1", formMediaType)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertNoDiff(resp.body(), "name=body;age=1")
  }

  // ---------------------------------------------------------------------------
  // 3. The converter hole: PUT and PATCH
  // ---------------------------------------------------------------------------

  testCase("PUT: a form body binds through the request converter") {
    val resp = send(server, "PUT", "/annotated/form", "name=homer&age=41", formMediaType)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertNoDiff(resp.body(), "PUT|name=homer|age=41")
  }

  testCase("PATCH: a form body binds through the request converter") {
    val resp = send(server, "PATCH", "/annotated/form", "name=homer&age=41", formMediaType)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertNoDiff(resp.body(), "PATCH|name=homer|age=41")
  }

  // ---------------------------------------------------------------------------
  // 4. Content-Type: 400 when absent, 415 when the route rejects it
  // ---------------------------------------------------------------------------

  testCase("no Content-Type: a form body is not decoded and the converter answers 400") {
    val resp = send(server, "POST", "/annotated/form", "name=homer&age=41")

    assertEquals(resp.statusCode(), 400, s"body:${resp.body()}")
  }

  testCase("a Content-Type the route's .consumes(...) rejects is a 415") {
    val resp = send(server, "QUERY", "/route/query", """{"name":"homer"}""", MediaType.JSON.toString)

    assertEquals(resp.statusCode(), 415, s"body:${resp.body()}")
  }

  // ---------------------------------------------------------------------------
  // 5. The route boundary: a QUERY route is registered for QUERY
  // ---------------------------------------------------------------------------

  testCase("POST to a QUERY-only route is a 405 whose Allow header lists QUERY") {
    val resp = send(server, "POST", "/route/query", "name=homer&age=41", formMediaType)

    assertEquals(resp.statusCode(), 405, s"body:${resp.body()}")
    val allow = resp.headers().firstValue("allow").orElse("")
    assertNoDiff(allow, "QUERY")
  }

  // ---------------------------------------------------------------------------
  // 6. CSRF — the exemption is pinned, the list is not symmetric
  // ---------------------------------------------------------------------------

  private def csrfServer(): Server =
    Server(0)
      .addCSRFGuard()
      .addRoute: route =>
        route.post("/csrf/post").build:
          Action { _ => "post-ok" }
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/csrf/query").build:
          Action { _ => "query-ok" }
      .start()

  testCase("CSRF: POST without a token is rejected") {
    val target = csrfServer()
    try
      val resp = send(target, "POST", "/csrf/post", "name=homer", formMediaType)
      assertEquals(resp.statusCode(), 401, s"body:${resp.body()}")
    finally target.stop()
  }

  testCase("CSRF: QUERY without a token is accepted (the exemption is pinned)") {
    val target = csrfServer()
    try
      val resp = send(target, "QUERY", "/csrf/query", "name=homer", formMediaType)
      assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
      assertNoDiff(resp.body(), "query-ok")
    finally target.stop()
  }

  // ---------------------------------------------------------------------------
  // 7. Recaptcha — safe methods are not challenged
  // ---------------------------------------------------------------------------

  private def recaptchaServer(): Server =
    Server(0)
      .addThreatGuardModule(RecaptchaGuardModule())
      .addRoute: route =>
        route.post("/captcha/post").build:
          Action { _ => "post-ok" }
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/captcha/query").build:
          Action { _ => "query-ok" }
      .start()

  testCase("Recaptcha: POST without a token is challenged") {
    val target = recaptchaServer()
    try
      // An empty form body means "no token" — a local failure, no call to Google.
      val resp = send(target, "POST", "/captcha/post", "", formMediaType)
      assertEquals(resp.statusCode(), 401, s"body:${resp.body()}")
    finally target.stop()
  }

  testCase("Recaptcha: QUERY does not need a token (safe method, bypassed like GET)") {
    val target = recaptchaServer()
    try
      val resp = send(target, "QUERY", "/captcha/query", "name=homer", formMediaType)
      assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
      assertNoDiff(resp.body(), "query-ok")
    finally target.stop()
  }

  // ---------------------------------------------------------------------------
  // 8. Content-Type is a framework rule for QUERY, on a plain Action too
  // ---------------------------------------------------------------------------

  private def header(resp: http.HttpResponse[String], name: String): Option[String] =
    Option(resp.headers().firstValue(name).orElse(null))

  testCase("QUERY: no Content-Type on a plain Action route is a 400 before the handler runs") {
    plainQueryCalls.set(0)
    val resp = send(server, "QUERY", "/query/plain", "name=homer&age=41")

    assertEquals(resp.statusCode(), 400, s"body:${resp.body()}")
    // The handler is the only thing that increments this; a 400 means the framework answered first.
    assertEquals(plainQueryCalls.get(), 0, "the plain Action ran even though the QUERY had no Content-Type")
    assertEquals(header(resp, "accept-query"), Some("application/x-www-form-urlencoded"))
  }

  testCase("QUERY: a Content-Type a plain Action route does not accept is a 415 before the handler runs") {
    plainQueryCalls.set(0)
    // A route with no .consumes(...) accepts the form default only; Armeria has no reason to reject
    // this at routing, so the 415 can only come from the framework's QUERY guard.
    val resp = send(server, "QUERY", "/query/plain", """{"name":"homer"}""", MediaType.JSON.toString)

    assertEquals(resp.statusCode(), 415, s"body:${resp.body()}")
    assertEquals(plainQueryCalls.get(), 0, "the plain Action ran even though the QUERY media type was rejected")
    assertEquals(header(resp, "accept-query"), Some("application/x-www-form-urlencoded"))
  }

  testCase("QUERY: Armeria rejects a type the route's .consumes(...) refuses, before any service") {
    consumedQueryCalls.set(0)
    val resp = send(server, "QUERY", "/query/form-only", """{"name":"homer"}""", MediaType.JSON.toString)

    assertEquals(resp.statusCode(), 415, s"body:${resp.body()}")
    assertEquals(consumedQueryCalls.get(), 0, "the service ran even though the route does not consume JSON")
    // Armeria decides this one at routing; the matched route is no longer visible to the request
    // context (it is the fallback), so an accurate Accept-Query cannot be produced — and a guessed
    // one would be worse than none. This case pins the limitation rather than hiding it.
    assertEquals(header(resp, "accept-query"), None)
  }

  testCase("QUERY: an unknown path is a 404, not a 400 (the guard speaks only for a matched QUERY route)") {
    val resp = send(server, "QUERY", "/no/such/route", "name=homer")

    assertEquals(resp.statusCode(), 404, s"body:${resp.body()}")
    assertEquals(header(resp, "accept-query"), None)
  }

  testCase("QUERY: accepted media types come from THIS route's consumes (JSON route accepts JSON)") {
    val resp = send(server, "QUERY", "/query/json", """{"name":"homer"}""", MediaType.JSON.toString)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertNoDiff(resp.body(), """json-query-ok:{"name":"homer"}""")
    assertEquals(header(resp, "accept-query"), Some("application/json"))
  }

  // ---------------------------------------------------------------------------
  // 9. Decorator order: the guard is outer to the rest of the chain
  // ---------------------------------------------------------------------------

  /**
   * A server with a probe decorator inserted BEFORE the framework's own (Server adds its decorators
   * after `serverBuilderSetup`). Armeria executes route decorators in reverse insertion order, so the
   * probe is inner: a request the QUERY guard rejects never reaches it. If the order were the other
   * way round, the probe would record the rejected path.
   */
  private def orderingServer(seen: ConcurrentLinkedQueue[String]): Server =
    Server(0)
      .serverBuilderSetup: sb =>
        sb.routeDecorator().pathPrefix("/").build(new DecoratingHttpServiceFunction:
          override def serve(delegate: HttpService, ctx: ServiceRequestContext, req: HttpRequest): HttpResponse =
            seen.add(req.path())
            delegate.serve(ctx, req)
        )
      .addRoute: route =>
        route.methods(HttpMethod.QUERY).path("/probe/query").build:
          Action { _ => "probe-ok" }
      .start()

  testCase("decorator order: the QUERY guard rejects before any inner decorator or handler runs") {
    val seen = new ConcurrentLinkedQueue[String]()
    val target = orderingServer(seen)
    try
      val rejected = send(target, "QUERY", "/probe/query", "name=homer")
      assertEquals(rejected.statusCode(), 400, s"body:${rejected.body()}")
      assertEquals(seen.size(), 0, s"an inner decorator ran before the QUERY guard: ${seen.toArray.mkString(",")}")

      val accepted = send(target, "QUERY", "/probe/query", "name=homer", formMediaType)
      assertEquals(accepted.statusCode(), 200, s"body:${accepted.body()}")
      assertEquals(seen.size(), 1, s"the probe should see exactly the accepted request: ${seen.toArray.mkString(",")}")
      assert(seen.contains("/probe/query"))
    finally target.stop()
  }

  // ---------------------------------------------------------------------------
  // 10. Accept-Query on a successful response and on the 405
  // ---------------------------------------------------------------------------

  testCase("Accept-Query: a QUERY route without .consumes advertises the form default") {
    val resp = send(server, "QUERY", "/query/plain", "name=homer", formMediaType)

    assertEquals(resp.statusCode(), 200, s"body:${resp.body()}")
    assertEquals(header(resp, "accept-query"), Some("application/x-www-form-urlencoded"))
  }

  testCase("Accept-Query: POST to a QUERY-only route is a 405 with Allow: QUERY and Accept-Query") {
    val resp = send(server, "POST", "/route/query", "name=homer&age=41", formMediaType)

    assertEquals(resp.statusCode(), 405, s"body:${resp.body()}")
    assertEquals(header(resp, "allow"), Some("QUERY"))
    assertEquals(header(resp, "accept-query"), Some("application/x-www-form-urlencoded"))
  }

  // ---------------------------------------------------------------------------
  // 11. A first-class 422
  // ---------------------------------------------------------------------------

  testCase("422: a well-formed QUERY naming an unknown table is Unprocessable, not 500 and not 400") {
    val resp = send(server, "QUERY", "/query/unprocessable", "table=orders", formMediaType)

    assertEquals(resp.statusCode(), 422, s"body:${resp.body()}")
    assertNoDiff(resp.body(), "unknown table: orders")
  }

  testCase("422: an ordinary exception is still a 500 (the mapping is not 'any exception -> 422')") {
    val resp = send(server, "QUERY", "/query/boom", "name=homer", formMediaType)

    assertEquals(resp.statusCode(), 500, s"body:${resp.body()}")
  }

  // ---------------------------------------------------------------------------
  // 12. A QUERY body is masked when it is dumped
  // ---------------------------------------------------------------------------

  private def dumpEvents(marker: String): List[ch.qos.logback.classic.spi.ILoggingEvent] =
    import scala.jdk.CollectionConverters.*
    QueryMethodSuite.dumpAppender.list.asScala.toList
      .filter(_.getMessage.contains(marker))
      .filter(_.getMessage.contains("Dump body"))

  /** Waits for the asynchronous dump to arrive; the dump is scheduled on the blocking executor. */
  private def awaitDump(marker: String, timeoutMs: Long = 5000): Option[ch.qos.logback.classic.spi.ILoggingEvent] =
    val deadline = System.currentTimeMillis() + timeoutMs
    var found = dumpEvents(marker).headOption
    while found.isEmpty && System.currentTimeMillis() < deadline do
      Thread.sleep(25)
      found = dumpEvents(marker).headOption
    found

  testCase("masking: a QUERY body dumped at TRACE has sensitive fields masked like a POST body") {
    val formLogger = org.slf4j.LoggerFactory
      .getLogger("com.greenfossil.thorium.first-responder")
      .asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = QueryMethodSuite.dumpAppender
    val previousLevel = formLogger.getLevel
    appender.start()
    formLogger.addAppender(appender)
    formLogger.setLevel(ch.qos.logback.classic.Level.TRACE)
    try
      val queryMarker = "query-marker-7f3a"
      val postMarker = "post-marker-7f3a"
      val secret = "QUERY-SECRET-2b9c"

      val queryResp = send(server, "QUERY", "/dump/query",
        s"probe=$queryMarker&password=$secret", formMediaType)
      val postResp = send(server, "POST", "/dump/post",
        s"probe=$postMarker&password=$secret", formMediaType)
      assertEquals(queryResp.statusCode(), 200, s"body:${queryResp.body()}")
      assertEquals(postResp.statusCode(), 200, s"body:${postResp.body()}")

      val queryEvent = awaitDump(queryMarker).getOrElse(
        fail("no QUERY body dump was emitted at TRACE — QUERY is not on the dump path"))
      val postEvent = awaitDump(postMarker).getOrElse(fail("no POST body dump was emitted at TRACE"))

      assert(queryEvent.getMessage.contains("password=***REDACTED***"), queryEvent.getMessage)
      assert(postEvent.getMessage.contains("password=***REDACTED***"), postEvent.getMessage)
      assert(!queryEvent.getMessage.contains(secret), s"the QUERY secret reached the log: ${queryEvent.getMessage}")
      assert(!postEvent.getMessage.contains(secret), s"the POST secret reached the log: ${postEvent.getMessage}")
    finally
      formLogger.setLevel(if previousLevel == null then ch.qos.logback.classic.Level.OFF else previousLevel)
      formLogger.detachAppender(appender)
  }

end QueryMethodSuite

object QueryMethodSuite:
  /** One appender shared by the masking case; logback appenders are thread-safe. */
  val dumpAppender: ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent] =
    new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()

