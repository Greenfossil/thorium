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

import com.linecorp.armeria.common.*
import com.linecorp.armeria.server.{ServerErrorHandler, ServiceConfig, ServiceRequestContext}

import scala.jdk.CollectionConverters.*

/**
 * RFC 9110 §15.5.6: a `405 Method Not Allowed` response **MUST** carry an `Allow` header listing the
 * target resource's currently supported methods.
 *
 * Armeria 1.42 does not render one. `DefaultRoute` notices that the path matched but the method did
 * not and defers a bare `HttpStatusException(METHOD_NOT_ALLOWED)`; by the time `FallbackService`
 * renders it only `:status` survives. That matters as soon as a route is registered for a method the
 * client did not use — e.g. a `QUERY` route, where a client sending `POST` has to be told
 * `Allow: QUERY` instead of guessing.
 *
 * The methods are recovered by asking Armeria's own router: `VirtualHost.findServiceConfig` is run
 * once per known method against the same routing context, so the answer is exactly the set the
 * server would dispatch. The response is then rendered by Armeria's default handler; only the
 * `Allow` header is added, so the status, body and content-type are unchanged. Everything other
 * than a 405 — and a 405 whose set cannot be determined — returns `null`, leaving any
 * application-supplied handler and every other status untouched.
 */
object MethodNotAllowedHandler extends ServerErrorHandler:

  override def onServiceException(ctx: ServiceRequestContext, cause: Throwable): HttpResponse = null

  override def renderStatus(ctx: ServiceRequestContext,
                            config: ServiceConfig,
                            headers: RequestHeaders,
                            status: HttpStatus,
                            description: String,
                            cause: Throwable): AggregatedHttpResponse =
    if ctx == null || status != HttpStatus.METHOD_NOT_ALLOWED then null
    else
      val allowed = allowedMethods(ctx, config)
      if allowed.isEmpty then null
      else
        val rendered =
          ServerErrorHandler.ofDefault().renderStatus(ctx, config, headers, status, description, cause)
        if rendered == null then null
        else
          val withAllow = ResponseHeaders
            .builder(status)
            .contentLength(rendered.content().length.toLong)
            .set(HttpHeaderNames.ALLOW, allowed.mkString(", "))
          if rendered.contentType() != null then withAllow.contentType(rendered.contentType())
          AggregatedHttpResponse.of(withAllow.build(), rendered.content())

  /**
   * The request's methods, asked of the router one method at a time.
   *
   * A `405` only exists because some route matched the **path**; re-asking the virtual host with
   * each method of the request's routing context therefore returns a service for exactly the
   * methods this resource answers, including Armeria's `HEAD`-served-by-`GET` rule.
   */
  private def allowedMethods(ctx: ServiceRequestContext, config: ServiceConfig): Seq[String] =
    try
      val routingCtx = ctx.routingContext()
      val virtualHost = config.virtualHost()
      HttpMethod.knownMethods().asScala
        .filter(method => virtualHost.findServiceConfig(routingCtx.withMethod(method)).isPresent)
        .map(_.name)
        .toSeq
        .sorted
    catch
      case _: Throwable => Nil
