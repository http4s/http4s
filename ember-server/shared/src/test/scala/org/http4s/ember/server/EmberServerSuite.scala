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

package org.http4s.ember.server

import cats.effect._
import cats.syntax.all._
import com.comcast.ip4s._
import fs2.Chunk
import fs2.Stream
import fs2.io.net.BindException
import fs2.io.net.ConnectException
import fs2.io.net.Network
import fs2.io.net.Socket
import org.http4s._
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.core.EmberException
import org.http4s.ember.core.Encoder
import org.http4s.ember.core.Parser
import org.http4s.ember.core.h2.Preface
import org.http4s.h2.H2Keys.Http2PriorKnowledge
import org.http4s.headers.Connection
import org.http4s.implicits._
import org.http4s.server.Server
import scodec.bits.ByteVector

import scala.concurrent.duration._

class EmberServerSuite extends Http4sSuite {

  def service: HttpApp[IO] = {
    import org.http4s.dsl.io._

    HttpRoutes
      .of[IO] {
        case GET -> Root =>
          Ok("Hello!")
        case req @ POST -> Root / "echo" =>
          Ok(req.body)
        case POST -> Root / "ignore" =>
          Ok()
        case POST -> Root / "ignore-slowly" =>
          IO.sleep(1.second) >> Ok()
        case GET -> Root / "failed-stream" =>
          Ok(Stream.raiseError[IO](new RuntimeException("BOOM")).covaryOutput[String])
      }
      .orNotFound
  }

  def url(address: SocketAddress[Host], path: String = ""): Uri =
    Uri.unsafeFromString(
      s"http://${Uri.Host.fromIp4sHost(address.host).renderString}:${address.port.value}$path"
    )

  def serverResource(
      f: EmberServerBuilder[IO] => EmberServerBuilder[IO] = identity
  ): Resource[IO, Server] =
    f(
      EmberServerBuilder
        .default[IO]
        .withPort(port"0")
        .withHttpApp(service)
    ).build

  private val client = ResourceFunFixture(EmberClientBuilder.default[IO].build)

  private class SocketClient(socket: Socket[IO]) {
    private val clientChunkSize = 32 * 1024

    def send(data: ByteVector): IO[Unit] =
      socket.write(Chunk.byteVector(data))

    def sendRequest(req: Request[IO]): IO[Unit] =
      socket.writes(Encoder.reqToBytes(req)).compile.drain

    def fetchResponse: IO[Response[IO]] =
      Parser.Response
        .parser[IO](Int.MaxValue)(Array.emptyByteArray, socket.read(clientChunkSize))
        .map(_._1)
  }

  private def socketClient(address: SocketAddress[Host]) =
    Network[IO].connect(address).map(new SocketClient(_))

  private def server(receiveBufferSize: Int = 256 * 1024) = ResourceFunFixture(
    EmberServerBuilder
      .default[IO]
      .withHttpApp(service)
      .withPort(port"0")
      .withReceiveBufferSize(receiveBufferSize)
      .build
  )

  private def fixture(receiveBufferSize: Int = 256 * 1024) =
    (server(receiveBufferSize), client).mapN(FunFixture.map2(_, _))

  fixture().test("server responds to requests") { case (server, client) =>
    client
      .get(url(server.addressIp4s))(_.status.pure[IO])
      .assertEquals(Status.Ok)
  }

  fixture().test("connection closed when response body stream fails") { case (server, client) =>
    val req = Request[IO](uri = url(server.addressIp4s, "/failed-stream"))
    client
      .stream(req)
      .flatMap(_.body)
      .compile
      .drain
      .timeout(1.second)
      .intercept[EmberException.ReachedEndOfStream] >>
      // server should still be alive
      client
        .get(url(server.addressIp4s))(_.status.pure[IO])
        .assertEquals(Status.Ok)
  }

  client.test("server shuts down after exiting resource scope") { client =>
    serverResource().use(server => IO.pure(server.addressIp4s)).flatMap { address =>
      client
        .get(url(address))(_.status.pure[IO])
        .intercept[ConnectException]
    }
  }

  client.test("shutdown timeout of 0 doesn't reset connections") { client =>
    serverResource(_.withShutdownTimeout(0.nanos)).use { server =>
      client.expect[String](url(server.addressIp4s)).assertEquals("Hello!")
    }
  }

  client.test("request gets connection close while server is shutting down") { client =>
    import org.http4s.dsl.io._

    for {
      requestStarted <- IO.deferred[Unit]
      completeRequest <- IO.deferred[Unit]
      blockingApp = HttpRoutes
        .of[IO] { case GET -> Root / "blocks" =>
          requestStarted.complete(()) *> completeRequest.get *> Ok()
        }
        .orNotFound
      allocated <- serverResource(
        _.withHttpApp(blockingApp).withShutdownTimeout(10.seconds)
      ).allocated
      (server, shutdownServer) = allocated
      request <- client
        .get(url(server.addressIp4s, "/blocks"))(_.headers.pure[IO])
        .start
      _ <- requestStarted.get
      shuttingDown <- shutdownServer.start
      _ <- IO.sleep(100.millis)
      _ <- completeRequest.complete(())
      responseHeaders <- request.joinWithNever
      _ <- shuttingDown.joinWithNever
    } yield assert(responseHeaders.get[Connection].exists(_.hasClose))
  }

  server().test("server startup fails if address is already in use") { server =>
    EmberServerBuilder
      .default[IO]
      .withPort(server.addressIp4s.port)
      .build
      .use(_ => IO.unit)
      .intercept[BindException]
  }

  fixture(receiveBufferSize = 256).test("#4731 - read socket is drained after writing") {
    case (server, client) =>
      // We set the receive buffer size to be smaller than the request body,
      // so that draining is necessary for a second request.
      import org.http4s.dsl.io._
      import org.http4s.client.dsl.io._

      val body: Stream[IO, Byte] =
        Stream.emit("hello").repeatN(256).through(fs2.text.utf8.encode)
      val expected = "hello" * 256

      val uri = url(server.addressIp4s, "/echo")
      val request = POST(body, uri)
      for {
        r1 <- client.fetchAs[String](request)
        r2 <- client.fetchAs[String](request)
      } yield assertEquals(expected, r1) && assertEquals(expected, r2)
  }

  client.test("#4935 - client can detect a terminated connection") { client =>
    def runReq(server: Server) = {
      val req =
        Request[IO](Method.POST, uri = url(server.addressIp4s, "/echo")).withEntity("Hello!")
      client.expect[String](req).assertEquals("Hello!")
    }

    serverResource(_.withShutdownTimeout(0.nanos))
      .use(server => runReq(server).as(server.addressIp4s.port))
      .flatMap { port =>
        IO.sleep(1.second) *> // so server shutdown propagates
          serverResource(_.withPort(port).withShutdownTimeout(0.nanos)).use(runReq(_))
      }
  }

  test("#7146 - HTTP/2 request with body") {
    val server = EmberServerBuilder
      .default[IO]
      .withPort(port"0")
      .withHttp2
      .withHttpApp(service)
      .build

    val client = EmberClientBuilder
      .default[IO]
      .withHttp2
      .build

    (server, client).tupled.use { case (server, client) =>
      val req = Request[IO](Method.POST, uri = url(server.addressIp4s, "/echo"))
        .withEntity("hello")
        .withAttribute(Http2PriorKnowledge, ())
      client.expect[String](req).assertEquals("hello")
    }
  }

  test("HTTP/2 request preserves authority") {
    import org.http4s.dsl.io._

    val app = HttpRoutes
      .of[IO] { case req =>
        Ok(s"authority=${req.uri.authority} version=${req.httpVersion}")
      }
      .orNotFound
    val server = EmberServerBuilder
      .default[IO]
      .withPort(port"0")
      .withHttp2
      .withHttpApp(app)
      .build
    val client = EmberClientBuilder.default[IO].withHttp2.build

    (server, client).tupled.use { case (server, client) =>
      val uri = url(server.addressIp4s)
      val req = Request[IO](uri = uri).withAttribute(Http2PriorKnowledge, ())
      client
        .expect[String](req)
        .assertEquals(s"authority=${uri.authority} version=${HttpVersion.`HTTP/2`}")
    }
  }

  private val http2 =
    (
      EmberServerBuilder.default[IO].withPort(port"0").withHttp2.withHttpApp(service).build,
      EmberClientBuilder.default[IO].withHttp2.build,
    ).tupled

  private def upload(server: Server, path: String): Request[IO] =
    Request[IO](Method.POST, uri = url(server.addressIp4s, path))
      .withEntity("a" * (4 * 1024 * 1024))
      .withAttribute(Http2PriorKnowledge, ())

  private def connectionStillWorks(server: Server, client: Client[IO]): IO[Unit] = {
    val body = "b" * (256 * 1024)
    val echo = Request[IO](Method.POST, uri = url(server.addressIp4s, "/echo"))
      .withEntity(body)
      .withAttribute(Http2PriorKnowledge, ())
    val hello = Request[IO](uri = url(server.addressIp4s)).withAttribute(Http2PriorKnowledge, ())
    client.expect[String](echo).timeout(10.seconds).assertEquals(body) >>
      client.expect[String](hello).timeout(10.seconds).assertEquals("Hello!")
  }

  test("HTTP/2 connection keeps working after a response that ignores the request body") {
    http2.use { case (server, client) =>
      client
        .run(upload(server, "/ignore"))
        .use(resp => IO.sleep(250.millis).as(resp.status))
        .assertEquals(Status.Ok) >>
        connectionStillWorks(server, client)
    }
  }

  test("HTTP/2 connection keeps working after a slow response that ignores the request body") {
    http2.use { case (server, client) =>
      client.status(upload(server, "/ignore-slowly")).assertEquals(Status.Ok) >>
        connectionStillWorks(server, client)
    }
  }

  test("HTTP/2 response slower than the idle timeout is not reaped") {
    val slow: HttpApp[IO] =
      HttpApp[IO](_ => IO.sleep(2.seconds).as(Response[IO](Status.Ok).withEntity("slow")))

    val server = EmberServerBuilder
      .default[IO]
      .withPort(port"0")
      .withHttp2
      .withIdleTimeout(500.millis)
      .withRequestHeaderReceiveTimeout(500.millis)
      .withHttpApp(slow)
      .build

    val client = EmberClientBuilder.default[IO].withHttp2.build

    (server, client).tupled.use { case (server, client) =>
      val req = Request[IO](Method.GET, uri = url(server.addressIp4s))
        .withAttribute(Http2PriorKnowledge, ())
      client.expect[String](req).assertEquals("slow")
    }
  }

  test("#7216 - client can replace a terminated connection with max total of 1") {
    EmberClientBuilder.default[IO].withMaxTotal(1).build.use { client =>
      def runReq(server: Server) = {
        val req =
          Request[IO](Method.POST, uri = url(server.addressIp4s, "/echo")).withEntity("Hello!")
        client.expect[String](req).assertEquals("Hello!")
      }

      serverResource(_.withShutdownTimeout(0.nanos))
        .use(server => runReq(server).as(server.addressIp4s.port))
        .flatMap { port =>
          IO.sleep(1.second) *> // so server shutdown propagates
            serverResource(_.withPort(port).withShutdownTimeout(0.nanos)).use(runReq(_))
        }
    }
  }

  server().test("HTTP/1.2 requests get processed as HTTP/1.1") { server =>
    val req =
      Request[IO](Method.POST, uri = url(server.addressIp4s, path = "/echo"))
        .withEntity("Ping")
        .withHttpVersion(HttpVersion(1, 2))

    val clientResource = socketClient(server.addressIp4s)

    clientResource
      .use(client =>
        for {
          _ <- client.sendRequest(req)
          resp <- client.fetchResponse
          _ = assertEquals(resp.httpVersion, HttpVersion.`HTTP/1.1`)
          _ = assertEquals(resp.headers.get[Connection].exists(_.hasClose), false)
          _ <- resp.as[String].assertEquals("Ping")
        } yield ()
      )
  }

  server().test("HTTP/2 prior-knowledge preface gets 505 when H2 isn't enabled") { server =>
    val clientResource = socketClient(server.addressIp4s)

    clientResource
      .use(client =>
        for {
          _ <- client.send(Preface.clientBV)
          resp <- client.fetchResponse
          _ = assertEquals(resp.httpVersion, HttpVersion.`HTTP/1.1`)
          _ = assertEquals(resp.status, Status.HttpVersionNotSupported)
          _ = assert(resp.headers.get[Connection].exists(_.hasClose))
          _ <- resp.body.compile.drain
        } yield ()
      )
  }
}
