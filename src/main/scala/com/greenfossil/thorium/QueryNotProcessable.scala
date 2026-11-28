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

/**
 * "The media type is understood and the content matches it, but the query cannot be processed."
 *
 * A QUERY whose `Content-Type` was accepted and whose body parsed is still allowed to describe
 * something the application cannot answer — an unknown table, an unknown field, an unsupported
 * operator. That is neither a `400` (the request is syntactically fine) nor a `500` (the server is
 * healthy; the query names something that does not exist). RFC 9110 §15.5.21 calls it
 * `422 Unprocessable Content`.
 *
 * Throw this from anywhere in the request path when unwinding is simpler than threading a result
 * back out; [[QueryNotProcessableHandler]] maps it to `422` in the framework's error path. A handler
 * that already controls its own return value can instead return [[UnprocessableEntity]] — both end
 * at the same status.
 *
 * {{{
 *   Action { req =>
 *     val table = req.asFormUrlEncoded.getFirst("table").getOrElse("")
 *     if !knownTables.contains(table) then throw QueryNotProcessable(s"unknown table: $table")
 *     ...
 *   }
 * }}}
 */
final class QueryNotProcessable private (val reason: String, cause: Throwable)
  extends RuntimeException(reason, cause):

  override def toString: String = s"QueryNotProcessable($reason)"

object QueryNotProcessable:

  def apply(reason: String): QueryNotProcessable = new QueryNotProcessable(reason, null)

  def apply(reason: String, cause: Throwable): QueryNotProcessable =
    new QueryNotProcessable(reason, cause)

end QueryNotProcessable
