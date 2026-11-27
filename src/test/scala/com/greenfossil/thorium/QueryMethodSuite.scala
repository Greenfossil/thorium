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
import com.linecorp.armeria.common.{HttpMethod, MediaType}
import com.linecorp.armeria.server.annotation.{Patch, Post, Put}

import java.net.{URI, http}
import java.time.Duration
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
 *   - Recaptcha does not challenge QUERY while it does challenge POST.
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

end QueryMethodSuite
