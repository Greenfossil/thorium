/*
 * Copyright 2026 Greenfossil Pte Ltd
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

import com.greenfossil.thorium.decorators.FirstResponderDecoratingFunction
import com.greenfossil.thorium.decorators.FirstResponderDecoratingFunction.SensitiveFieldConfig
import com.linecorp.armeria.common.HttpHeaders
import com.linecorp.armeria.common.HttpHeaderNames.{AUTHORIZATION, COOKIE, SET_COOKIE, USER_AGENT}
import munit.FunSuite

/**
 * The access log writes the whole request/response header map, so the credential headers must be
 * masked there. These tests pin the two properties that matter:
 *
 *  1. a credential VALUE never appears in the rendered headers, while the header NAME still does —
 *     so a log still answers "was a cookie sent?" without carrying a replayable session id;
 *  2. the policy is [[SensitiveFieldConfig]]'s, shared with the body masking, and an application can
 *     narrow (or empty) the header set through `app.accessLogger.sensitiveHeaders`.
 */
class AccessLogHeaderMaskingSuite extends FunSuite {

  private def render(headers: HttpHeaders, config: SensitiveFieldConfig = SensitiveFieldConfig()): String =
    FirstResponderDecoratingFunction.maskHeaders(headers, config)

  test("cookie and authorization values are masked; their names and other headers survive") {
    val headers = HttpHeaders.of(
      COOKIE, "APP_SESSION=+DYT6yOH21TA; APP_CSRF_TOKEN=pOkgJFER",
      AUTHORIZATION, "Bearer eyJhbGciOi",
      USER_AGENT, "Mozilla/5.0 (Macintosh)"
    )
    val out = render(headers)

    // never the credential material
    assert(!out.contains("+DYT6yOH21TA"), s"session cookie value leaked: $out")
    assert(!out.contains("pOkgJFER"), s"csrf token leaked: $out")
    assert(!out.contains("eyJhbGciOi"), s"bearer token leaked: $out")

    // presence is preserved, so the log is still usable as evidence
    assert(out.contains("cookie=" + SensitiveFieldConfig().maskValue), out)
    assert(out.contains("authorization=" + SensitiveFieldConfig().maskValue), out)
    assert(out.contains("Mozilla/5.0"), out)
  }

  test("set-cookie is masked on the response side too") {
    val out = render(HttpHeaders.of(SET_COOKIE, "APP_SESSION=abc123; Path=/; HttpOnly"))
    assert(!out.contains("abc123"), s"set-cookie value leaked: $out")
    assert(out.contains("set-cookie=" + SensitiveFieldConfig().maskValue), out)
  }

  test("header matching is exact, not a substring: a lookalike header is not masked") {
    val out = render(HttpHeaders.of("cookie-policy", "strict", COOKIE, "s=secret"))
    assert(out.contains("cookie-policy=strict"), s"exactness broken: $out")
    assert(!out.contains("s=secret"), s"cookie value leaked: $out")
  }

  test("an application can narrow (or empty) the header set — the config escape hatch") {
    val onlyAuth = SensitiveFieldConfig().copy(sensitiveHeaderNames = Set("authorization"))
    val narrowed = render(HttpHeaders.of(COOKIE, "s=1", AUTHORIZATION, "Bearer x"), onlyAuth)
    assert(narrowed.contains("cookie=s=1"), narrowed)                       // no longer masked
    assert(narrowed.contains("authorization=" + onlyAuth.maskValue), narrowed)

    val none = onlyAuth.copy(sensitiveHeaderNames = Set.empty)
    val raw = render(HttpHeaders.of(COOKIE, "s=1"), none)
    assert(raw.contains("cookie=s=1"), s"an empty set must mean no masking: $raw")
  }
}
