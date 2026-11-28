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

import com.greenfossil.thorium.QueryNotProcessable
import com.linecorp.armeria.common.{AggregatedHttpResponse, HttpStatus, MediaType, RequestHeaders, HttpResponse}
import com.linecorp.armeria.server.{ServerErrorHandler, ServiceConfig, ServiceRequestContext}

/**
 * Maps [[QueryNotProcessable]] to `422`, nothing else.
 *
 * The exception is thrown from inside an action, so it reaches the framework as a failed
 * `HttpResponse` and the `ServerErrorHandler` chain is the only place that can turn it into a status.
 * Every other exception is left alone (`null`), so an application handler and Armeria's default
 * render exactly as before; the only behaviour added is "this one exception is a 422, not a 500".
 *
 * `Server` installs this handler **before** any application handler: the chain stops at the first
 * non-null answer, and an application handler that renders every failure as a 500 must not be able to
 * swallow the one signal that is not a server error.
 */
object QueryNotProcessableHandler extends ServerErrorHandler:

  override def onServiceException(ctx: ServiceRequestContext, cause: Throwable): HttpResponse =
    findQueryNotProcessable(cause) match
      case None => null
      case Some(ex) =>
        HttpResponse.of(
          HttpStatus.UNPROCESSABLE_ENTITY,
          MediaType.PLAIN_TEXT_UTF_8,
          Option(ex.reason).getOrElse("The query cannot be processed.")
        )

  override def renderStatus(ctx: ServiceRequestContext,
                            config: ServiceConfig,
                            headers: RequestHeaders,
                            status: HttpStatus,
                            description: String,
                            cause: Throwable): AggregatedHttpResponse = null

  private def findQueryNotProcessable(cause: Throwable): Option[QueryNotProcessable] =
    var current = cause
    var depth = 0
    while current != null && depth < 16 do
      current match
        case ex: QueryNotProcessable => return Some(ex)
        case other => current = other.getCause
      depth += 1
    None

end QueryNotProcessableHandler
