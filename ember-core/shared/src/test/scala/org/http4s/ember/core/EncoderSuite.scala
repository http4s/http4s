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

package org.http4s
package ember.core

import cats.effect.Concurrent
import cats.effect.IO
import cats.effect.kernel.Temporal
import cats.syntax.all._
import fs2._
import org.http4s.headers.`Content-Length`
import org.http4s.headers.`Transfer-Encoding`
import org.http4s.syntax.literals._

import scala.annotation.nowarn
import scala.concurrent.duration._

class EncoderSuite extends Http4sSuite {
  private object Helpers {
    def stripLines(s: String): String = s.replace("\r\n", "\n")

    // Only for Use with Text Requests
    def encodeRequestRig[F[_]: Concurrent](req: Request[F]): F[String] =
      Encoder
        .reqToBytes(req)
        .through(fs2.text.utf8.decode[F])
        .compile
        .string
        .map(stripLines)

    // Only for Use with Text Requests
    @nowarn("cat=deprecation")
    def encodeResponseRig[F[_]: Temporal](resp: Response[F]): F[String] =
      Encoder
        .respToBytes(resp)
        .through(fs2.text.utf8.decode[F])
        .compile
        .string
        .map(stripLines)

    def encodeResponseRig[F[_]: Temporal](req: Request[F], resp: Response[F]): F[String] =
      Encoder
        .respToBytes(req.some, resp, Defaults.IdleTimeout)
        .through(fs2.text.utf8.decode[F])
        .compile
        .string
        .map(stripLines)
  }

  import Helpers._

  test("reqToBytes should encode a no body GET request correctly") {
    val req = Request[IO](Method.GET, uri"http://www.google.com")
    val expected =
      """GET / HTTP/1.1
      |Host: www.google.com
      |
      |""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes should encode a request with a body correctly") {
    val req = Request[IO](Method.POST, uri"http://www.google.com")
      .withEntity("Hello World!")
    val expected =
      """POST / HTTP/1.1
      |Host: www.google.com
      |Content-Length: 12
      |Content-Type: text/plain; charset=UTF-8
      |
      |Hello World!""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes should encode headers correctly") {
    val req = Request[IO](
      Method.GET,
      uri"http://www.google.com",
      headers = Headers("foo" -> "bar"),
    )
    val expected =
      """GET / HTTP/1.1
        |Host: www.google.com
        |foo: bar
        |
        |""".stripMargin
    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes strips the fragment") {
    val req = Request[IO](
      Method.GET,
      uri"https://www.example.com/path?query#fragment",
    )
    val expected =
      """GET /path?query HTTP/1.1
        |Host: www.example.com
        |
        |""".stripMargin
    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes respects the host header") {
    val req = Request[IO](
      Method.GET,
      uri"https://www.example.com/",
      headers = Headers(headers.Host("example.org", Some(8080))),
    )
    val expected =
      """GET / HTTP/1.1
        |Host: example.org:8080
        |
        |""".stripMargin
    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes should encode a no body POST request correctly") {
    val req = Request[IO](Method.POST)

    val expected =
      """POST / HTTP/1.1
      |Content-Length: 0
      |
      |""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("respToBytes should encode a no body response correctly") {
    val resp = Response[IO](Status.Ok)

    val expected =
      """HTTP/1.1 200 OK
      |Content-Length: 0
      |
      |""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("reqToBytes should encode a no body request correctly with stream") {
    val req = Request[IO](Method.POST, body = Stream.chunk(Chunk.empty))

    val expected =
      """POST / HTTP/1.1
      |Transfer-Encoding: chunked
      |
      |0
      |
      |""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("respToBytes should encode a no body response correctly with stream") {
    val resp = Response[IO](Status.Ok, body = Stream.chunk(Chunk.empty))

    val expected =
      """HTTP/1.1 200 OK
      |Transfer-Encoding: chunked
      |
      |0
      |
      |""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("respToBytes should encode trailer headers") {
    val resp = Response[IO](Status.Ok)
      .withEntity(Stream[IO, String]("Mozilla", "Developer", "Network"))
      .putHeaders("Trailer" -> "Expires")
      .withTrailerHeaders(IO(Headers("Expires" -> "Wed, 21 Oct 2015 07:28:00 GMT")))

    val expected =
      """HTTP/1.1 200 OK
      |Content-Type: text/plain; charset=UTF-8
      |Transfer-Encoding: chunked
      |Trailer: Expires
      |
      |7
      |Mozilla
      |9
      |Developer
      |7
      |Network
      |0
      |Expires: Wed, 21 Oct 2015 07:28:00 GMT
      |
      |""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("reqToBytes should not emit the Content-Length header when Transfer-Encoding is set") {
    val req = Request[IO](Method.POST)
      .withEntity(Stream.chunk[IO, String](Chunk("a")))
      .putHeaders(`Content-Length`(1L))

    val expected =
      """POST / HTTP/1.1
        |Content-Type: text/plain; charset=UTF-8
        |Transfer-Encoding: chunked
        |
        |1
        |a
        |0
        |
        |""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("reqToBytes should not add 'Content-Length: 0' to a chunked request with an empty body") {
    val req = Request[IO](Method.POST)
      .putHeaders(`Transfer-Encoding`.chunked)

    val expected =
      """POST / HTTP/1.1
        |Transfer-Encoding: chunked
        |
        |0
        |
        |""".stripMargin

    encodeRequestRig(req).assertEquals(expected)
  }

  test("respToBytes should not emit the Content-Length header when Transfer-Encoding is set") {
    val resp = Response[IO](Status.Ok)
      .withEntity(Stream.chunk[IO, String](Chunk("a")))
      .putHeaders(`Content-Length`(1L))

    val expected =
      """HTTP/1.1 200 OK
        |Content-Type: text/plain; charset=UTF-8
        |Transfer-Encoding: chunked
        |
        |1
        |a
        |0
        |
        |""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("respToBytes should not add 'Content-Length: 0' to a chunked response with an empty body") {
    val resp = Response[IO](Status.Ok)
      .putHeaders(`Transfer-Encoding`.chunked)

    val expected =
      """HTTP/1.1 200 OK
        |Transfer-Encoding: chunked
        |
        |0
        |
        |""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("encode a response with a body correctly") {
    val resp = Response[IO](Status.NotFound)
      .withEntity("Not Found")

    val expected =
      """HTTP/1.1 404 Not Found
      |Content-Length: 9
      |Content-Type: text/plain; charset=UTF-8
      |
      |Not Found""".stripMargin

    encodeResponseRig(resp).assertEquals(expected)
  }

  test("respToBytes should not generate body for a HEAD request response") {
    val respNoBody = Response[IO](Status.Ok)
    val respStreamedBody = respNoBody.withEntity(Stream.chunk[IO, String](Chunk("42")))
    val respStrictBody = respNoBody.withEntity("42")
    val req = Request[IO](Method.HEAD)

    val expectedForNoBody =
      """HTTP/1.1 200 OK
        |
        |""".stripMargin

    val expectedForStrictBody =
      """HTTP/1.1 200 OK
        |Content-Length: 2
        |Content-Type: text/plain; charset=UTF-8
        |
        |""".stripMargin

    val expectedForStreamedBody =
      """HTTP/1.1 200 OK
        |Content-Type: text/plain; charset=UTF-8
        |
        |""".stripMargin

    encodeResponseRig(req, respNoBody).assertEquals(expectedForNoBody) *>
      encodeResponseRig(req, respStrictBody).assertEquals(expectedForStrictBody) *>
      encodeResponseRig(req, respStreamedBody).assertEquals(expectedForStreamedBody)
  }

  test("respToBytes should not generate body or framing headers for a 1xx response") {
    val respNoBody = Response[IO](Status.Processing)
    val respStreamedBody = respNoBody.withEntity(Stream.chunk[IO, String](Chunk("42")))
    val respStrictBody = respNoBody.withEntity("42")

    val expectedForNoBody =
      """HTTP/1.1 102 Processing
        |
        |""".stripMargin

    val expectedForBody =
      """HTTP/1.1 102 Processing
        |Content-Type: text/plain; charset=UTF-8
        |
        |""".stripMargin

    encodeResponseRig(respNoBody).assertEquals(expectedForNoBody) *>
      encodeResponseRig(respStreamedBody).assertEquals(expectedForBody) *>
      encodeResponseRig(respStrictBody).assertEquals(expectedForBody)
  }

  test("respToBytes should not generate body or framing headers for a 204 response") {
    val respNoBody = Response[IO](Status.NoContent)
    val respStreamedBody = respNoBody.withEntity(Stream.chunk[IO, String](Chunk("42")))
    val respStrictBody = respNoBody.withEntity("42")

    val expectedForNoBody =
      """HTTP/1.1 204 No Content
        |
        |""".stripMargin

    val expectedForBody =
      """HTTP/1.1 204 No Content
        |Content-Type: text/plain; charset=UTF-8
        |
        |""".stripMargin

    encodeResponseRig(respNoBody).assertEquals(expectedForNoBody) *>
      encodeResponseRig(respStreamedBody).assertEquals(expectedForBody) *>
      encodeResponseRig(respStrictBody).assertEquals(expectedForBody)
  }

  test("respToBytes should not generate body for a 205 response") {
    val respNoBody = Response[IO](Status.ResetContent)
    val respStreamedBody = respNoBody.withEntity(Stream.chunk[IO, String](Chunk("42")))
    val respStrictBody = respNoBody.withEntity("42")

    val expectedForNoBody =
      """HTTP/1.1 205 Reset Content
        |Content-Length: 0
        |
        |""".stripMargin

    val expectedForBody =
      """HTTP/1.1 205 Reset Content
        |Content-Type: text/plain; charset=UTF-8
        |Content-Length: 0
        |
        |""".stripMargin

    encodeResponseRig(respNoBody).assertEquals(expectedForNoBody) *>
      encodeResponseRig(respStreamedBody).assertEquals(expectedForBody) *>
      encodeResponseRig(respStrictBody).assertEquals(expectedForBody)
  }

  test("respToBytes should not generate body or framing headers for a 304 response") {
    val respNoBody = Response[IO](Status.NotModified)
    val respStreamedBody = respNoBody.withEntity(Stream.chunk[IO, String](Chunk("42")))
    val respStrictBody = respNoBody.withEntity("42")

    val expectedForNoBody =
      """HTTP/1.1 304 Not Modified
        |
        |""".stripMargin

    val expectedForBody =
      """HTTP/1.1 304 Not Modified
        |Content-Type: text/plain; charset=UTF-8
        |
        |""".stripMargin

    encodeResponseRig(respNoBody).assertEquals(expectedForNoBody) *>
      encodeResponseRig(respStreamedBody).assertEquals(expectedForBody) *>
      encodeResponseRig(respStrictBody).assertEquals(expectedForBody)
  }

  test("respToBytes should drain the unsent message body") {
    IO.ref(false).flatMap { ref =>
      val req = Request[IO](Method.HEAD)
      val resp = Response(Status.Ok).withEntity(
        Stream.chunk[IO, String](Chunk("42")).onFinalizeWeak(ref.set(true))
      )

      encodeResponseRig(req, resp) *> ref.get.assert
    }
  }

  test("respToBytes should send headers first before draining the unsent message body") {
    val resp = Response[IO](Status.NoContent, body = Stream.never[IO])
    val req = Request[IO](Method.GET)

    val expected =
      """HTTP/1.1 204 No Content
        |
        |""".stripMargin

    Encoder
      .respToBytes(req.some, resp, Defaults.IdleTimeout)
      .chunks
      .head
      .compile
      .lastOrError
      .timeout(1.second)
      .map(c => stripLines(new String(c.toArray)))
      .assertEquals(expected)
  }

  test("respToBytes should handle idle timeout expiration when draining the unsent message body") {
    val resp = Response[IO](Status.NoContent, body = Stream.never[IO])
    val req = Request[IO](Method.GET)

    val expected =
      """HTTP/1.1 204 No Content
        |
        |""".stripMargin

    Encoder
      .respToBytes(req.some, resp, 100.millis)
      .chunks
      .compile
      .lastOrError
      .timeout(1.second)
      .map(c => stripLines(new String(c.toArray)))
      .assertEquals(expected)
  }
}
