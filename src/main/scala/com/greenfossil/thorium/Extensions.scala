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

import com.greenfossil.commons.json.{JsObject, Json}
import com.greenfossil.data.mapping.Mapping
import com.linecorp.armeria.common.multipart.MultipartFile
import com.linecorp.armeria.common.{Cookie, MediaType}
import org.overviewproject.mime_types.MimeTypeDetector

import java.io.InputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.util.Try


extension (inline action: EssentialAction)
  inline def absoluteUrl(authority: String, secure: Boolean) =
    EndpointMcr(action).absoluteUrl(authority, secure)

  inline def absoluteUrl(using request: Request): String =
    EndpointMcr(action).absoluteUrl(using request)

  inline def endpoint: Endpoint = EndpointMcr(action)
end extension

extension[A](field: Mapping[A])
  def bindFromRequest()(using request: Request): Mapping[A] =
    request match
      case req if Option(req.contentType).exists(_.isJson) =>
        field.bind(request.asJson)

      case req =>
        //Every method that carries a form body binds from that body only: URI parameters may not
        //overwrite a submitted field. GET (and any other bodyless method) keeps the URI fallback.
        val queryParams: List[(String, String)] =
          if carriesFormBody(request.method) then Nil else request.queryParamsList
        field.bind(req.asFormUrlEncoded ++ queryParams.groupMap(_._1)(_._2))
end extension

val mimeTypeDetector = new MimeTypeDetector()

extension(mpFile: MultipartFile)
  def sizeInGB: Long = if mpFile == null then Long.MaxValue else mpFile.file().length() / 1024 / 1024 / 1024
  def sizeInMB: Long = if mpFile == null then Long.MaxValue else mpFile.file().length() / 1024 / 1024
  def sizeInKB: Long = if mpFile == null then Long.MaxValue else mpFile.file().length() / 1024
  def sizeInBytes: Long = if mpFile == null then Long.MaxValue else mpFile.file().length()

  def realContentType: MediaType = MediaType.parse(mimeTypeDetector.detectMimeType(mpFile.path()))

  def inputStream: InputStream = mpFile.path().toUri.toURL.openStream()
end extension

extension(cs: java.net.CookieStore)

  /**
   * Add an Armeria cookie to java.net.CookieStore
   * This is meant for client testing only. Do not suse for production.
   * @param host
   * @param cookie
   */
  def add(host: String, cookie: com.linecorp.armeria.common.Cookie)  =
    val uri = URI.create(host)
    val httpCookie = java.net.HttpCookie(cookie.name(), cookie.value())
    httpCookie.setSecure(cookie.isSecure)
    httpCookie.setPath(cookie.path())
    httpCookie.setHttpOnly(cookie.isHttpOnly)
    httpCookie.setMaxAge(httpCookie.getMaxAge)
    if cookie.isHostOnly then httpCookie.setHttpOnly(true)
    if cookie.domain() != null && !cookie.domain().isBlank then httpCookie.setDomain(cookie.domain())

    cs.add(uri, httpCookie)
end extension

extension (l: Long)
  def humanize: String =
    if l < 1024 then s"$l B"
    else
      val z = (63 - java.lang.Long.numberOfLeadingZeros(l)) / 10
      f"${(l * 1.0) / (1L << (z * 10))}%.1f ${" KMGTPE".charAt(z)}%sB"
end extension

extension (d: java.time.Duration)
  def humanize: String =
    val seconds = d.getSeconds
    val nanos = d.getNano
    if seconds == 0 && nanos == 0 then return "0s"
    val sb = new StringBuilder
    val days = seconds / 86400
    val hours = (seconds % 86400) / 3600
    val mins = (seconds % 3600) / 60
    val secs = seconds % 60
    val ms = nanos / 1_000_000
    if days > 0 then sb.append(s"${days}d ")
    if hours > 0 then sb.append(s"${hours}h ")
    if mins > 0 then sb.append(s"${mins}m ")
    if secs > 0 || ms > 0 then
      if secs > 0 then sb.append(secs)
      if ms > 0 then
        if secs > 0 then sb.append(".") else sb.append("0.")
        sb.append(f"$ms%03d")
      sb.append("s")
    sb.toString.trim
end extension

extension (cookie: Cookie)
  def toJson: JsObject =
    Try {
      val decoded = Base64.getUrlDecoder.decode(cookie.value())
      val s = String(decoded, StandardCharsets.UTF_8)
      Json.parse(s).as[JsObject]
    }.getOrElse(JsObject.empty)
end extension
