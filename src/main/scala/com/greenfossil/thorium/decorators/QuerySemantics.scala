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

package com.greenfossil.thorium.decorators

import com.linecorp.armeria.common.{HttpMethod, HttpRequest, HttpResponse, HttpStatus, MediaType}
import com.linecorp.armeria.server.{DecoratingHttpServiceFunction, HttpService, Route, ServiceRequestContext}

import scala.jdk.CollectionConverters.*

/**
 * The QUERY route contract, in one place.
 *
 * A QUERY carries a body, so the media type of that body is part of the request, not a hint:
 *
 *   - a QUERY route **must** receive a `Content-Type` — a body with no declared type is a `400`;
 *   - the type **must** be one the route accepts — anything else is a `415`;
 *   - every response from a QUERY route advertises what it accepts in `Accept-Query`.
 *
 * The accepted set is the route's own `.consumes(...)`. A route that declares none accepts
 * `application/x-www-form-urlencoded` — the type the framework's form decoder understands — and that
 * default is what `Accept-Query` reports, so the advertisement and the enforcement can never disagree.
 */
object QuerySemantics:

  /** RFC draft `Accept-Query` — the media types a QUERY route accepts. */
  val AcceptQueryHeader: String = "accept-query"

  /** The media type a QUERY route accepts when it declares no `.consumes(...)`. */
  val DefaultQueryMediaType: MediaType = MediaType.FORM_DATA

  /**
   * Is this a route a client may send a QUERY to?
   *
   * A **fallback** route is not: when nothing matched — wrong method, rejected media type, unknown
   * path — Armeria serves `FallbackService`, whose catch-all route lists *every* method, QUERY
   * included. Treating that as a QUERY route would advertise `Accept-Query` on every 404 and turn a
   * `QUERY` with no `Content-Type` to an unknown path into a 400 instead of a 404. Measured: for such
   * a request `ctx.config().route()` is the catch-all pattern with `isFallback() == true`.
   */
  def isQueryRoute(route: Route): Boolean =
    route != null && !route.isFallback() && route.methods().contains(HttpMethod.QUERY)

  /**
   * The media types a route accepts for a QUERY body: its declared `.consumes(...)`, or the form
   * default when it declares none. Never empty, so `Accept-Query` always has something to say.
   */
  def acceptedMediaTypes(route: Route): Seq[MediaType] =
    val declared = if route == null then Nil else route.consumes().asScala.toSeq
    // Sorted: `.consumes()` is a Set, and an advertisement that changes order between responses
    // is a flaky header for no reason.
    if declared.isEmpty then Seq(DefaultQueryMediaType) else declared.sortBy(_.toString)

  def acceptQueryValue(accepted: Seq[MediaType]): String = accepted.map(_.toString).mkString(", ")

  def acceptQueryValue(route: Route): String = acceptQueryValue(acceptedMediaTypes(route))

end QuerySemantics

/**
 * Makes the QUERY contract hold for **every** route, whether it was built with `Action` or declared
 * as an annotated service — both are services behind a route, so both pass through this decorator.
 *
 * Armeria already answers `415` when a route declares `.consumes(...)` and the request's media type
 * does not match: the route does not match, and `DefaultRoute` refuses it before any service is
 * invoked. This decorator covers the rest of the contract:
 *
 *   - it adds `Accept-Query` to every response of a route that accepts QUERY, on whatever method was
 *     actually used (`GET` on a `GET`/`QUERY` route still advertises the QUERY contract);
 *   - for a QUERY request it rejects a missing `Content-Type` with `400`, and a type the route does
 *     not accept with `415` — including the case Armeria cannot decide, a route with no
 *     `.consumes(...)`, where the accepted set is the form default;
 *   - it does nothing for `POST`, `PUT`, `PATCH` or any other method, whose behaviour is unchanged.
 *
 * One case is outside this decorator's reach, by measurement: when a route declares `.consumes(...)`
 * and the request's media type does not match, Armeria does not route to that service at all — the
 * decorator is invoked with the fallback's catch-all config (`isFallback() == true`), so the route's
 * own `.consumes(...)` is no longer visible. The status is already `415` (Armeria's rule, unchanged);
 * only an accurate `Accept-Query` for that response is impossible without re-implementing routing,
 * and a guessed value would be worse than none. Every response the framework can attribute — a
 * successful one, its own 400/415, and the 405 — does carry it.
 *
 * The header is set on the request context (`setAdditionalResponseHeader`), not on the returned
 * response object: Armeria merges it into the final response, so it is present on responses the
 * service returns as well as on ones rendered by the error path.
 */
class QuerySemanticsDecoratingFunction extends DecoratingHttpServiceFunction:

  import QuerySemantics.*

  override def serve(delegate: HttpService, ctx: ServiceRequestContext, req: HttpRequest): HttpResponse =
    val route = ctx.config().route()
    if !isQueryRoute(route) then
      delegate.serve(ctx, req)
    else
      val accepted = acceptedMediaTypes(route)
      ctx.setAdditionalResponseHeader(AcceptQueryHeader, acceptQueryValue(accepted))
      if !HttpMethod.QUERY.equals(req.method()) then
        // The route accepts QUERY but this request used another method (e.g. a GET/QUERY route):
        // advertise, do not enforce.
        delegate.serve(ctx, req)
      else
        val mediaType = req.contentType()
        if mediaType == null then
          reject(
            HttpStatus.BAD_REQUEST,
            s"QUERY requires a Content-Type. Accepted: ${acceptQueryValue(accepted)}")
        else if !accepted.exists(_.is(mediaType)) then
          reject(
            HttpStatus.UNSUPPORTED_MEDIA_TYPE,
            s"Unsupported Content-Type for QUERY: $mediaType. Accepted: ${acceptQueryValue(accepted)}")
        else
          delegate.serve(ctx, req)

  private def reject(status: HttpStatus, message: String): HttpResponse =
    HttpResponse.builder()
      .status(status)
      .content(MediaType.PLAIN_TEXT_UTF_8, message)
      .build()

end QuerySemanticsDecoratingFunction
