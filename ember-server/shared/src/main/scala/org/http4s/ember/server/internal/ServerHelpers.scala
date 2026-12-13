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

package org.http4s.ember.server.internal

import cats._
import cats.effect._
import cats.effect.kernel.Resource
import cats.syntax.all._
import com.comcast.ip4s._
import fs2.Chunk
import fs2.Pure
import fs2.Stream
import fs2.io.net._
import fs2.io.net.tls._
import org.http4s._
import org.http4s.ember.core.ChunkedEncoding
import org.http4s.ember.core.Drain
import org.http4s.ember.core.EmberException
import org.http4s.ember.core.Encoder
import org.http4s.ember.core.Parser
import org.http4s.ember.core.Read
import org.http4s.ember.core.Util._
import org.http4s.headers.Connection
import org.http4s.headers.Date
import org.http4s.headers.`Content-Length`
import org.http4s.server.ServerRequestKeys
import org.http4s.websocket.WebSocketContext
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.SelfAwareLogger
import org.typelevel.vault.Key
import org.typelevel.vault.Vault
import scodec.bits.ByteVector

import java.util.concurrent.TimeoutException
import scala.concurrent.duration._

private[server] object ServerHelpers extends ServerHelpersPlatform {

  private val serverFailure =
    Response(
      Status.InternalServerError,
      headers = Headers(`Content-Length`.zero),
    )

  private val badRequest =
    Response(
      Status.BadRequest,
      headers = Headers(`Content-Length`.zero),
    )

  private val httpVersionNotSupported =
    Response[Pure](Status.HttpVersionNotSupported)
      .withEntity("Supported HTTP versions are HTTP/1.0 and HTTP/1.1.")

  private val httpVersionNotSupportedNoBody =
    httpVersionNotSupported.withEntity(Entity.Empty)

  def server[F[_]](
      host: Option[Host],
      port: Port,
      additionalSocketOptions: List[SocketOption],
      httpApp: HttpApp[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      ready: Deferred[F, Either[Throwable, SocketAddress[IpAddress]]],
      shutdown: Shutdown[F],
      // Defaults
      connectionErrorHandler: PartialFunction[Throwable, F[Unit]],
      errorHandler: Throwable => F[Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      maxConnections: Int,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      idleTimeout: Duration,
      logger: Logger[F],
      webSocketKey: Key[WebSocketContext[F]],
      http2: Option[Http2Support[F]],
      requestLineParseErrorHandler: Throwable => F[Response[F]],
      maxHeaderSizeErrorHandler: EmberException.MessageTooLong => F[Response[F]],
      maxWebSocketFrameSize: Int,
  )(implicit F: Async[F], F2: Network[F]): Stream[F, Nothing] = {
    val server: Stream[F, Socket[F]] =
      Stream
        .resource(
          Network[F].bind(
            SocketAddress(host.getOrElse(Ipv4Address.Wildcard), port),
            additionalSocketOptions,
          )
        )
        .attempt
        .evalTap(e => ready.complete(e.map(_.address.asIpUnsafe)))
        .rethrow
        .flatMap(_.accept)
    serverInternal(
      server,
      httpApp: HttpApp[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      shutdown: Shutdown[F],
      // Defaults
      connectionErrorHandler: PartialFunction[Throwable, F[Unit]],
      errorHandler: Throwable => F[Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      maxConnections: Int,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      idleTimeout: Duration,
      logger: Logger[F],
      requestVaultFor = mkRequestVault[F](_),
      webSocketKey,
      http2 = http2,
      requestLineParseErrorHandler,
      maxHeaderSizeErrorHandler,
      new WebSocketHelpers(maxWebSocketFrameSize),
    )
  }

  def unixSocketServer[F[_]: Network: Async](
      unixSocketAddress: UnixSocketAddress,
      deleteIfExists: Boolean,
      deleteOnClose: Boolean,
      additionalSocketOptions: List[SocketOption],
      httpApp: HttpApp[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      ready: Deferred[F, Either[Throwable, SocketAddress[IpAddress]]],
      shutdown: Shutdown[F],
      // Defaults
      connectionErrorHandler: PartialFunction[Throwable, F[Unit]],
      errorHandler: Throwable => F[Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      maxConnections: Int,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      idleTimeout: Duration,
      logger: Logger[F],
      webSocketKey: Key[WebSocketContext[F]],
      http2: Option[Http2Support[F]],
      requestLineParseErrorHandler: Throwable => F[Response[F]],
      maxHeaderSizeErrorHandler: EmberException.MessageTooLong => F[Response[F]],
      maxWebSocketFrameSize: Int,
  ): Stream[F, Nothing] = {
    val server =
      Stream
        .resource(
          Network[F].bind(
            unixSocketAddress,
            List(
              SocketOption.unixSocketDeleteIfExists(deleteIfExists),
              SocketOption.unixSocketDeleteOnClose(deleteOnClose),
            ) ++ additionalSocketOptions,
          )
        )
        .attempt
        .evalTap(e =>
          ready.complete(
            e.as(SocketAddress(Ipv4Address.Wildcard, port"0"))
          )
        )
        .rethrow
        .flatMap(_.accept)

    serverInternal(
      server,
      httpApp: HttpApp[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      shutdown: Shutdown[F],
      // Defaults
      connectionErrorHandler: PartialFunction[Throwable, F[Unit]],
      errorHandler: Throwable => F[Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      maxConnections: Int,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      idleTimeout: Duration,
      logger: Logger[F],
      // Unix sockets have no IP addresses for ConnectionInfo. This also leaves out
      // SecureSession, even with TLS.
      requestVaultFor = (_: Socket[F]) => Vault.empty.pure[F],
      webSocketKey,
      http2 = http2,
      requestLineParseErrorHandler,
      maxHeaderSizeErrorHandler,
      new WebSocketHelpers(maxWebSocketFrameSize),
    )
  }

  /** @param connectionErrorHandler called when an error occurs while attempting to read a connection. For example on JVM
    *                               `javax.net.ssl.SSLException` maybe be thrown if the client doesn't speak SSL. By
    *                               default this just logs the error.
    */
  def serverInternal[F[_]: Async](
      server: Stream[F, Socket[F]],
      httpApp: HttpApp[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      shutdown: Shutdown[F],
      // Defaults
      connectionErrorHandler: PartialFunction[Throwable, F[Unit]],
      errorHandler: Throwable => F[Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      maxConnections: Int,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      idleTimeout: Duration,
      logger: Logger[F],
      requestVaultFor: Socket[F] => F[Vault],
      webSocketKey: Key[WebSocketContext[F]],
      http2: Option[Http2Support[F]],
      requestLineParseErrorHandler: Throwable => F[Response[F]],
      maxHeaderSizeErrorHandler: EmberException.MessageTooLong => F[Response[F]],
      webSocketHelpers: WebSocketHelpers,
  ): Stream[F, Nothing] = {
    // Built once per connection and shared across streams; see H2Server.fromSocket
    def runH2Connection(h2: Http2Support[F], socket: Socket[F]): Stream[F, Nothing] =
      Stream
        .eval(requestVaultFor(socket))
        .flatMap { connectionAttributes =>
          Stream.resource(
            h2.fromSocket(
              socket,
              httpApp,
              requestHeaderReceiveTimeout,
              idleTimeout,
              maxHeaderSize,
              logger,
              connectionAttributes,
            )
          )
        }
        .drain

    val streams: Stream[F, Stream[F, Nothing]] = server
      .interruptWhen(shutdown.signal.attempt)
      .map { connect =>
        val handler: Stream[F, Nothing] = shutdown.trackConnection >>
          Stream
            .resource(upgradeSocket(connect, tlsInfoOpt, logger, http2))
            .handleErrorWith(err =>
              Stream.exec(logger.warn(err)("Failed to upgrade socket to TLS"))
            )
            .flatMap { case (socket, alpn) =>
              (alpn, http2) match {
                case (Some("h2"), Some(h2)) =>
                  Stream.exec(h2.requireConnectionPreface(socket, idleTimeout)) ++
                    runH2Connection(h2, socket)
                case (Some(_), _) =>
                  // SSL Connection, not h2, will be http/1.1 but thats not how types align
                  // Prior Knowledge is only allowed over clear where application
                  // protocol has not been agreed via handshake
                  runConnection(
                    socket,
                    logger,
                    idleTimeout,
                    receiveBufferSize,
                    maxHeaderSize,
                    requestHeaderReceiveTimeout,
                    httpApp,
                    errorHandler,
                    onWriteFailure,
                    requestVaultFor,
                    webSocketKey,
                    ByteVector.empty,
                    requestLineParseErrorHandler,
                    maxHeaderSizeErrorHandler,
                    webSocketHelpers,
                    shutdown,
                  ).drain
                case (None, Some(h2)) => // Cleartext Protocol
                  // Http2 Prior Knowledge Check, if prelude is first bytes received tread as http2
                  // Otherwise this is now http1
                  Stream.eval(h2.checkConnectionPreface(socket, idleTimeout)).flatMap {
                    case Left(bv) =>
                      runConnection(
                        socket,
                        logger,
                        idleTimeout,
                        receiveBufferSize,
                        maxHeaderSize,
                        requestHeaderReceiveTimeout,
                        httpApp,
                        errorHandler,
                        onWriteFailure,
                        requestVaultFor,
                        webSocketKey,
                        bv, // Pass read bytes we thought might be the prelude
                        requestLineParseErrorHandler,
                        maxHeaderSizeErrorHandler,
                        webSocketHelpers,
                        shutdown,
                      ).drain
                    case Right(_) =>
                      runH2Connection(h2, socket)
                  }
                // Since its not enabled, run connection normally.
                case (None, None) =>
                  runConnection(
                    socket,
                    logger,
                    idleTimeout,
                    receiveBufferSize,
                    maxHeaderSize,
                    requestHeaderReceiveTimeout,
                    httpApp,
                    errorHandler,
                    onWriteFailure,
                    requestVaultFor,
                    webSocketKey,
                    ByteVector.empty,
                    requestLineParseErrorHandler,
                    maxHeaderSizeErrorHandler,
                    webSocketHelpers,
                    shutdown,
                  ).drain
              }
            }

        def fullConnectionErrorHandler(t: Throwable): F[Unit] =
          connectionErrorHandler.applyOrElse(
            t,
            {
              case e: EmberException.ReadTimeout =>
                logger.debug(e)("Closing connection idle past the idle timeout")
              case t: Throwable => logger.error(t)("Request handler failed with exception")
            }: Throwable => F[Unit],
          )
        handler.handleErrorWith { t =>
          Stream.eval(fullConnectionErrorHandler(t)).drain
        }
      }

    streams.parJoin(
      maxConnections
    ) // TODO: replace with forking after we fix serverResource upstream
    // StreamForking.forking(streams, maxConnections)
  }

  // private[internal] def reachedEndError[F[_]: Sync](
  //     socket: Socket[F],
  //     idleTimeout: Duration,
  //     receiveBufferSize: Int): Stream[F, Byte] =
  //   Stream.repeatEval(socket.read(receiveBufferSize, durationToFinite(idleTimeout))).flatMap {
  //     case None =>
  //       Stream.raiseError(new EOFException("Unexpected EOF - socket.read returned None") with NoStackTrace)
  //     case Some(value) => Stream.chunk(value)
  //   }

  private[internal] def upgradeSocket[F[_]](
      socketInit: Socket[F],
      tlsInfoOpt: Option[(TLSContext[F], TLSParameters)],
      logger: Logger[F],
      http2: Option[Http2Support[F]],
  )(implicit F: MonadError[F, Throwable]): Resource[F, (Socket[F], Option[String])] =
    tlsInfoOpt.fold((socketInit, Option.empty[String]).pure[Resource[F, *]]) {
      case (context, params) =>
        // TODO for JS perhaps TLSParameters => TLSParameters is a platform specific way
        // As this is the only JVM specific code
        val newParams = http2.fold(params)(_.transform(params))

        Resource
          .eval {
            logger match {
              case l: SelfAwareLogger[F] =>
                l.isTraceEnabled.ifF(TLSLogger.Enabled(s => logger.trace(s)), TLSLogger.Disabled)
              case _ => TLSLogger.Enabled(s => logger.trace(s)).pure[F]
            }
          }
          .flatMap { tlsLogger =>
            context
              .serverBuilder(socketInit)
              .withParameters(newParams)
              .withLogger(tlsLogger)
              .build
              .evalMap(tlsSocket =>
                tlsSocket.write(fs2.Chunk.empty) >>
                  tlsSocket.applicationProtocol
                    .map(protocol => (tlsSocket: Socket[F], protocol.some))
                    .recover { case _: NoSuchElementException =>
                      (tlsSocket, Option.empty)
                    }
              )
          }
    }

  private[internal] def runApp[F[_]](
      head: Array[Byte],
      read: Read[F],
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      httpApp: HttpApp[F],
      errorHandler: Throwable => F[Response[F]],
      socket: Socket[F],
      requestVaultFor: Socket[F] => F[Vault],
  )(implicit F: Temporal[F], D: Defer[F]): F[(Request[F], Response[F], Drain[F])] = {

    val parse = Parser.Request.parser(maxHeaderSize)(head, read)
    val parseWithHeaderTimeout = timeoutToMaybe(
      parse,
      requestHeaderReceiveTimeout,
      D.defer(
        F.raiseError[(Request[F], F[Option[Array[Byte]]])](
          EmberException.RequestHeadersTimeout(requestHeaderReceiveTimeout)
        )
      ),
    )

    for {
      tmp <- parseWithHeaderTimeout
      (req, drain) = tmp
      resp <- req.httpVersion match {
        case HttpVersion(1, _) =>
          requestVaultFor(socket).flatMap(vault =>
            httpApp
              .run(req.withAttributes(vault))
              .recover { case Parser.HeaderP.ParseHeadersError(_) =>
                badRequest.covary[F]
              }
              .handleErrorWith(errorHandler)
              .handleError(_ => serverFailure.covary[F])
          )

        case _ =>
          val resp =
            if (req.method == Method.HEAD)
              httpVersionNotSupportedNoBody
            else
              httpVersionNotSupported

          F.pure(resp.covary[F])
      }
    } yield (req, resp, drain)
  }

  // Encoder
  //      .respToBytes[F](request, resp)
  //      .through(_.chunks.foreach(c => timeoutMaybe(socket.write(c), idleTimeout)))
  //      .compile
  //      .drain
  //      .onError { case err =>
  //        onWriteFailure(request, resp, err)

  private[internal] def send[F[_]: Temporal](socket: Socket[F])(
      request: Option[Request[F]],
      resp: Response[F],
      idleTimeout: Duration,
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
  ): F[Unit] = {
    val sendResponse =
      resp.entity match {
        case Entity.Strict(bytes) =>
          val (initSection, chunked) = Encoder.initSection(request, resp)
          if (chunked) {
            resp.trailerHeaders.flatMap { trailers =>
              val encodedChunk = ChunkedEncoding.encodeChunk(Chunk.byteVector(bytes), trailers)
              timeoutMaybe(socket.write(Chunk.array(initSection) ++ encodedChunk), idleTimeout)
            }
          } else {
            timeoutMaybe(
              socket.write(Chunk.array(initSection) ++ Chunk.byteVector(bytes)),
              idleTimeout,
            )
          }
        case Entity.Empty =>
          val (initSection, _) = Encoder.initSection(request, resp)
          timeoutMaybe(socket.write(Chunk.array(initSection)), idleTimeout)
        case Entity.Streamed(_, _) =>
          Encoder
            .respToBytes[F](resp)
            .through(_.chunks.foreach(c => timeoutMaybe(socket.write(c), idleTimeout)))
            .compile
            .drain
      }
    sendResponse.onError { case err =>
      onWriteFailure(request, resp, err)
    }
  }

  private[internal] def postProcessResponse[F[_]: Concurrent: Clock](
      req: Request[F],
      resp: Response[F],
      shutdown: Shutdown[F],
  ): F[Response[F]] =
    for {
      isShuttingDown <- shutdown.isShuttingDown
      connection <- prepareConnection(req, isShuttingDown = isShuttingDown)
      date <- HttpDate.current[F].map(Date(_))
      // since it's the http/1 branch, we pin the http version to 1.0 or 1.1,
      // as it might get accidentally overridden by the requests' http version
      // while handling that request
      httpVersion = resp.httpVersion match {
        case HttpVersion.`HTTP/1.0` => HttpVersion.`HTTP/1.0`
        case _ => HttpVersion.`HTTP/1.1`
      }
    } yield resp
      .withHeaders(Headers(date, connection) ++ resp.headers)
      .withHttpVersion(httpVersion)

  private[internal] def prepareConnection[F[_]](req: Request[F], isShuttingDown: Boolean)(implicit
      F: MonadThrow[F]
  ): F[Connection] =
    F.catchNonFatal(connectionFor(req.httpVersion, req.headers, shuttingDown = isShuttingDown))
      .recover { case EmberException.UnsupportedHttpVersion(_) =>
        Connection.close
      }

  private[internal] def runConnection[F[_]: Async](
      socket: Socket[F],
      logger: Logger[F],
      idleTimeout: Duration,
      receiveBufferSize: Int,
      maxHeaderSize: Int,
      requestHeaderReceiveTimeout: Duration,
      httpApp: HttpApp[F],
      errorHandler: Throwable => F[org.http4s.Response[F]],
      onWriteFailure: (Option[Request[F]], Response[F], Throwable) => F[Unit],
      requestVaultFor: Socket[F] => F[Vault],
      webSocketKey: Key[WebSocketContext[F]],
      initialBuffer: ByteVector,
      requestLineParseErrorHandler: Throwable => F[Response[F]],
      maxHeaderSizeErrorHandler: EmberException.MessageTooLong => F[Response[F]],
      webSocketHelpers: WebSocketHelpers,
      shutdown: Shutdown[F],
  ): Stream[F, Nothing] = {
    type State = (Array[Byte], Boolean)
    val read: Read[F] = timeoutMaybe(socket.read(receiveBufferSize), idleTimeout)
      .adaptError {
        // TODO MERGE: Replace with TimeoutException on series/0.23+.
        case _: TimeoutException => EmberException.ReadTimeout(idleTimeout)
      }

    Stream
      .unfoldEval[F, State, Response[F]](initialBuffer.toArray -> false) { case (buffer, reuse) =>
        val initRead: F[Array[Byte]] = if (buffer.nonEmpty) {
          // next request has already been (partially) received
          buffer.pure[F]
        } else if (reuse) {
          // the connection is keep-alive, but we don't have any bytes.
          // we want to be on the idle timeout until the next request is received.
          read
            .flatMap {
              case Some(chunk) => chunk.toArray.pure[F]
              case None => Concurrent[F].raiseError(EmberException.EmptyStream())
            }
        } else {
          // first request begins immediately
          Array.emptyByteArray.pure[F]
        }

        val result = initRead.flatMap { initBuffer =>
          runApp(
            initBuffer,
            read,
            maxHeaderSize,
            requestHeaderReceiveTimeout,
            httpApp,
            errorHandler,
            socket,
            requestVaultFor,
          )
        }

        result.attempt.flatMap {
          case Right((req, resp, drain)) =>
            // TODO: Should we pay this cost for every HTTP request?
            // Intercept the response for various upgrade paths
            resp.attributes.lookup(webSocketKey) match {
              case Some(ctx) =>
                drain.flatMap {
                  case Some(buffer) =>
                    webSocketHelpers
                      .upgrade(
                        socket,
                        req,
                        ctx,
                        buffer,
                        receiveBufferSize,
                        idleTimeout,
                        onWriteFailure,
                        errorHandler,
                        logger,
                      )
                      .as(None)
                  case None =>
                    Applicative[F].pure(None)
                }
              case None =>
                for {
                  nextResp <- postProcessResponse(req, resp, shutdown)
                  _ <- send(socket)(Some(req), nextResp, idleTimeout, onWriteFailure)
                  nextBuffer <- drain
                } yield nextBuffer.map(buffer => (nextResp, (buffer, true)))
            }
          case Left(err) =>
            err match {
              case EmberException.EmptyStream() | EmberException.RequestHeadersTimeout(_) |
                  EmberException.ReadTimeout(_) =>
                Applicative[F].pure(None)
              case err =>
                (err match {
                  case err: Parser.HeaderP.ParseHeadersError => requestLineParseErrorHandler(err)
                  case err: Parser.Request.ReqPrelude.ParsePreludeError =>
                    requestLineParseErrorHandler(err)
                  case err: EmberException.MessageTooLong =>
                    maxHeaderSizeErrorHandler(err)
                  case err =>
                    errorHandler(err)
                }).handleError(_ => serverFailure.covary[F])
                  .flatMap(send(socket)(None, _, idleTimeout, onWriteFailure))
                  .as(None)
            }
        }
      }
      .takeWhile(_.headers.get[Connection].exists(_.hasKeepAlive))
      .drain
      .mask
  }

  private def mkRequestVault[F[_]: Applicative](socket: Socket[F]): F[Vault] =
    mkSecureSession(socket).map(mkConnectionInfo(socket) ++ _)

  private def mkConnectionInfo[F[_]](socket: Socket[F]) =
    Vault.empty.insert(
      Request.Keys.ConnectionInfo,
      Request.Connection(
        local = socket.address.asIpUnsafe, // mkConnectionInfo is only used with TCP sockets
        remote = socket.peerAddress.asIpUnsafe,
        secure = socket.isInstanceOf[TLSSocket[F]],
      ),
    )

  private def mkSecureSession[F[_]: Applicative](socket: Socket[F]) =
    socket match {
      case socket: TLSSocket[F] =>
        readSecureSession(socket).map(Vault.empty.insert(ServerRequestKeys.SecureSession, _))
      case _ =>
        Vault.empty.pure[F]
    }
}
