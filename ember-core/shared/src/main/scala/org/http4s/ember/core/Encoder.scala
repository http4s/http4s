/*
 * Copyright 2019 http4s.org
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

package org.http4s.ember.core

import cats.Applicative
import cats.ApplicativeThrow
import cats.effect.Temporal
import fs2._
import org.http4s._
import org.http4s.headers.Host
import org.http4s.headers.`Content-Length`
import org.http4s.headers.`Transfer-Encoding`
import org.http4s.internal.CharPredicate
import org.http4s.internal.appendSanitized

import java.nio.charset.StandardCharsets
import scala.concurrent.duration.Duration
import scala.concurrent.duration.FiniteDuration

private[ember] object Encoder {

  private[this] final val SPACE = " "
  private[this] final val CRLF = "\r\n"
  private[this] final val chunkedTransferEncodingHeaderRaw = "Transfer-Encoding: chunked"
  private[this] final val zeroContentLengthRaw = "Content-Length: 0"

  @deprecated("Use overload with request and idle timeout", "0.23.40")
  def respToBytes[F[_]: Applicative](
      resp: Response[F],
      writeBufferSize: Int = 32 * 1024,
  ): Stream[F, Byte] =
    responseToBytes(None, resp, (r: Response[F]) => r.body.drain, writeBufferSize)

  @deprecated("Use overload with idle timeout", "0.23.40")
  def respToBytes[F[_]: Applicative](
      request: Option[Request[F]],
      resp: Response[F],
  ): Stream[F, Byte] = responseToBytes(request, resp, (r: Response[F]) => r.body.drain)

  def respToBytes[F[_]: Temporal](
      request: Option[Request[F]],
      resp: Response[F],
      idleTimeout: Duration,
  ): Stream[F, Byte] = {
    val drainRespBody = (r: Response[F]) =>
      idleTimeout match {
        case fd: FiniteDuration => r.body.drain.interruptAfter(fd)
        case _ => r.body.drain
      }
    responseToBytes(request, resp, drainRespBody)
  }

  private def responseToBytes[F[_]: Applicative](
      request: Option[Request[F]],
      resp: Response[F],
      drainRespBody: Response[F] => Stream[F, Byte],
      writeBufferSize: Int = 32 * 1024,
  ): Stream[F, Byte] = {
    var chunked = resp.isChunked

    // RFC 9110 §8.6: a server MUST NOT send a Content-Length header field
    // in any 1xx and 204 response, or in any 2xx response to a CONNECT request.
    // A server MAY send it in a 304 response (to a conditional GET request), but
    // that might result in clients waiting for content that will never come.
    val skipContentLengthHeader =
      resp.status.responseClass == Status.Informational ||
        resp.status == Status.NoContent ||
        resp.status == Status.NotModified ||
        (request.exists(
          _.method == Method.CONNECT
        ) && resp.status.responseClass == Status.Successful)

    // RFC 9112 §6.3 and RFC 9110 §15.3.6: a response to HEAD request, or a 1xx, 204,
    // 205, 304 response, and a 2xx response to CONNECT cannot contain a message body.
    val noContent =
      skipContentLengthHeader ||
        request.exists(_.method == Method.HEAD) ||
        resp.status == Status.ResetContent

    val initSection = {
      val stringBuilder = new StringBuilder()

      // Response Prelude: HTTP-Version SP STATUS CRLF
      stringBuilder
        .append(resp.httpVersion.renderString)
        .append(SPACE)
        .append(resp.status.renderString)
        .append(CRLF)

      val (appliedCLHeader, appliedTEHeader) = {
        val noContentLength = skipContentLengthHeader || resp.status == Status.ResetContent

        appendHeaders(
          stringBuilder,
          resp.headers,
          skipContentLength = noContentLength,
          skipTransferEncoding = noContent,
        )
      }

      def shouldBeEmptyFramed =
        !skipContentLengthHeader &&
          (isEmptyBody || resp.status == Status.ResetContent) &&
          !request.exists(_.method == Method.HEAD)

      def isEmptyBody = resp.body eq EmptyBody

      if (!appliedCLHeader && !appliedTEHeader && shouldBeEmptyFramed) {
        stringBuilder.append(zeroContentLengthRaw).append(CRLF)
        ()
      } else if (!appliedCLHeader && !chunked && !noContent) {
        stringBuilder.append(chunkedTransferEncodingHeaderRaw).append(CRLF)
        chunked = true
      }

      // Final CRLF terminates headers and signals body to follow.
      stringBuilder.append(CRLF)
      stringBuilder.toString.getBytes(StandardCharsets.ISO_8859_1)
    }

    val initStream = Stream.chunk(Chunk.array(initSection))

    if (noContent)
      initStream ++ drainRespBody(resp)
    else if (chunked)
      initStream ++ resp.body.through(
        ChunkedEncoding.encode[F](resp.trailerHeaders)
      )
    else
      (initStream ++ resp.body)
        .chunkMin(writeBufferSize)
        .unchunks
  }

  private[this] val NoPayloadMethods: Set[Method] =
    Set(Method.GET, Method.DELETE, Method.CONNECT, Method.TRACE)

  def reqToBytes[F[_]: ApplicativeThrow](
      req: Request[F],
      writeBufferSize: Int = 32 * 1024,
  ): Stream[F, Byte] = {
    val uriOriginFormString = req.uri.toOriginForm.renderString

    if (uriOriginFormString.exists(ForbiddenUriCharacters)) {
      Stream.raiseError(new IllegalArgumentException(s"Invalid URI: ${uriOriginFormString}"))
    } else {
      var chunked = req.isChunked
      val initSection = {
        val stringBuilder = new StringBuilder()

        // Request-Line   = Method SP Request-URI SP HTTP-Version CRLF
        stringBuilder
          .append(req.method.renderString)
          .append(SPACE)
          .append(uriOriginFormString)
          .append(SPACE)
          .append(req.httpVersion.renderString)
          .append(CRLF)

        // Host From Uri Becomes Header if not already present in headers
        if (!req.headers.contains[Host])
          req.uri.authority.foreach { auth =>
            stringBuilder
              .append("Host: ")
              .append(auth.renderString)
              .append(CRLF)
          }

        val (appliedCLHeader, appliedTEHeader) =
          appendHeaders(
            stringBuilder,
            req.headers,
            skipContentLength = false,
            skipTransferEncoding = false,
          )

        def isEmptyBody = req.body eq EmptyBody
        def isNoPayloadMethod = NoPayloadMethods.contains(req.method)

        if (!appliedCLHeader && !appliedTEHeader && isEmptyBody && !isNoPayloadMethod) {
          stringBuilder.append(zeroContentLengthRaw).append(CRLF)
          ()
        } else if (!chunked && !appliedCLHeader && (appliedTEHeader || !isNoPayloadMethod)) {
          stringBuilder.append(chunkedTransferEncodingHeaderRaw).append(CRLF)
          chunked = true
        }

        // Final CRLF terminates headers and signals body to follow.
        stringBuilder.append(CRLF)
        stringBuilder.toString.getBytes(StandardCharsets.ISO_8859_1)
      }

      val initStream = Stream.chunk(Chunk.array(initSection))

      if (chunked)
        initStream ++ req.body.through(
          ChunkedEncoding.encode[F](req.trailerHeaders)
        )
      else
        (initStream ++ req.body)
          .chunkMin(writeBufferSize)
          .unchunks
    }
  }

  private[this] val ForbiddenUriCharacters = CharPredicate(0x0.toChar, '\r', '\n')

  // Applies each header followed by a CRLF. Returns a tuple `(Boolean, Boolean)`
  // indicating whether `Content-Length` or `Transfer-Encoding` were set respectively.
  private[this] def appendHeaders(
      sb: StringBuilder,
      headers: Headers,
      skipContentLength: Boolean,
      skipTransferEncoding: Boolean,
  ): (Boolean, Boolean) = {
    val hasTE = headers.contains[`Transfer-Encoding`]
    var appliedCL = false
    var appliedTE = false

    headers.foreach { h =>
      h.name match {
        // RFC 9112 §6.2: a sender MUST NOT send a Content-Length header field
        // in any message that contains a Transfer-Encoding header field.
        case `Content-Length`.name if hasTE || skipContentLength =>
          ()

        case `Transfer-Encoding`.name if skipTransferEncoding =>
          ()

        case hn if h.isNameValid =>
          if (hn == `Content-Length`.name) {
            appliedCL = true
          } else if (hn == `Transfer-Encoding`.name)
            appliedTE = true

          sb.append(hn).append(": ")
          appendSanitized(sb, h.value)
          sb.append(CRLF)

        case _ => ()
      }
    }

    appliedCL -> appliedTE
  }
}
