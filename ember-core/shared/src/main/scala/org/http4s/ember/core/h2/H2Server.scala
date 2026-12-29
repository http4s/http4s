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

package org.http4s.ember.core.h2

import cats._
import cats.effect._
import cats.effect.std.Semaphore
import cats.effect.syntax.all._
import cats.syntax.all._
import fs2._
import fs2.concurrent.SignallingRef
import fs2.io.net._
import org.http4s._
import org.http4s.ember.core.EmberException
import org.http4s.ember.core.Util
import org.typelevel.log4cats.Logger
import org.typelevel.vault.Vault
import scodec.bits._

import java.util.concurrent.CancellationException
import scala.concurrent.TimeoutException
import scala.concurrent.duration._

import H2Frame.Settings.ConnectionSettings.{default => defaultSettings}

private[ember] object H2Server {

  /*
  2 Mechanism into H2

  TlsContext => Yes => ALPN =>  h2       => HTTP2
                                http/1.1 => HTTP1
                                Nothing  => Http1
                No  =>                      Http1

  This is the tricky one, must read the initial bytes
  if they are the prelude then upgrade, but only on when
  the connection is first established

  Client Prelude Bytes                   => Http2 // Http2-prior-kno
  checkConnectionPreface
  Note: implementations that support HTTP/2 over TLS MUST use protocol
    negotiation in TLS.
    So if TLS is used then this method is not allowed.
   */

  // Call on a new connection for http2-prior-knowledge
  // If left 1.1 if right 2
  def checkConnectionPreface[F[_]: Temporal](
      socket: Socket[F],
      timeout: Duration,
  ): F[Either[ByteVector, Unit]] =
    Util
      .timeoutMaybe(socket.readN(Preface.clientBV.size.toInt), timeout)
      .adaptError { case _: TimeoutException => EmberException.ReadTimeout(timeout) }
      .flatMap { s =>
        val received = s.toByteVector
        if (received == Preface.clientBV)
          Applicative[F].pure(Either.unit)
        else
          Applicative[F].pure(Either.left(received))
      }

  // For Anything that is guaranteed to only be h2 this method will fail
  // unless the connection preface is there. For example after ALPN negotiation
  // on an SSL connection.
  def requireConnectionPreface[F[_]: Temporal](socket: Socket[F], timeout: Duration): F[Unit] =
    checkConnectionPreface(socket, timeout).flatMap {
      case Left(_) => new IllegalArgumentException("Invalid Connection Preface").raiseError
      case Right(unit) => unit.pure[F]
    }

  @deprecated("Preserved for binary compatibility", "0.23.40")
  def fromSocket[F[_]](
      socket: Socket[F],
      httpApp: HttpApp[F],
      receiveHeadersTimeout: Duration,
      idleTimeout: Duration,
      localSettings: H2Frame.Settings.ConnectionSettings,
      logger: Logger[F],
  )(implicit F: Async[F]): Resource[F, Unit] =
    fromSocket(
      socket,
      httpApp,
      receiveHeadersTimeout,
      idleTimeout,
      localSettings,
      logger,
      Vault.empty,
    )

  // This is the full h2 management of a socket
  // AFTER the connection preface.
  // allowing delegation
  //
  // `connectionAttributes` are added to every request served on this
  // connection (e.g. ConnectionInfo, SecureSession). HTTP/2 forbids TLS
  // renegotiation, so they are computed once per connection.
  def fromSocket[F[_]](
      socket: Socket[F],
      httpApp: HttpApp[F],
      receiveHeadersTimeout: Duration,
      idleTimeout: Duration,
      localSettings: H2Frame.Settings.ConnectionSettings,
      logger: Logger[F],
      connectionAttributes: Vault,
  )(implicit F: Async[F]): Resource[F, Unit] = {
    val initialRemoteSettings = defaultSettings

    // Stream-level attributes (StreamIdentifier, TrailerHeaders, ...) win on conflict
    def withConnectionAttributes(req: Request[F]): Request[F] =
      req.withAttributes(connectionAttributes ++ req.attributes)

    def holdWhileOpen(stateRef: Ref[F, H2Connection.State[F]]): F[Unit] =
      F.sleep(1.seconds) >> stateRef.get.map(_.closed).ifM(F.unit, holdWhileOpen(stateRef))

    def initH2Connection: F[H2Connection[F]] = for {
      ref <- Concurrent[F].ref(Map[Int, H2Stream[F]]())
      stateRef <- H2Connection.initState[F](
        initialRemoteSettings,
        localSettings.initialWindowSize,
      )
      pendingReadCredit <- SignallingRef[F, Int](0)
      writeWindow <- H2Connection.PermitPool.init[F](
        initialRemoteSettings.initialWindowSize.windowSize.toInt
      )
      maxConcurrentStreams <- H2Connection.PermitPool.init[F](
        initialRemoteSettings.maxConcurrentStreams.value.toInt
      )
      queue <- cats.effect.std.Queue.bounded[F, EncodableH2Frame](128)
      hpack <- Hpack.create[F](
        localSettings.maxHeaderListSize.fold(Int.MaxValue)(_.listSize),
        defaultSettings.tableSize.size,
      )
      settingsAck <- Deferred[F, Either[Throwable, H2Frame.Settings.ConnectionSettings]]
      streamCreationLock <- Semaphore[F](1)
      // data <- Resource.eval(cats.effect.std.Queue.unbounded[F, Frame.Data])
      created <- cats.effect.std.Queue.unbounded[F, Int]
      closed <- cats.effect.std.Queue.unbounded[F, Int]
    } yield new H2Connection(
      socket.peerAddress,
      H2Connection.ConnectionType.Server,
      receiveHeadersTimeout,
      idleTimeout,
      localSettings,
      ref,
      stateRef,
      pendingReadCredit,
      writeWindow,
      maxConcurrentStreams,
      queue,
      created,
      closed,
      hpack,
      streamCreationLock.permit,
      settingsAck,
      ByteVector.empty,
      socket,
      logger,
    )

    def clearClosedStreams(h2: H2Connection[F]): F[Unit] =
      Stream
        .fromQueueUnterminated(h2.closedStreams)
        .map(i =>
          Stream.eval(
            // Streams are cleaned up slowly to prevent rapid reset attacks
            (Temporal[F].sleep(1.seconds) >> h2.mapRef.update(m => m - i))
              .timeout(15.seconds)
              .attempt
              .void
          )
        )
        .parJoinUnbounded
        .compile
        .drain

    def processCreatedStream(
        h2: H2Connection[F],
        streamIx: Int,
        maxStreams: Semaphore[F],
    ): F[Unit] =
      h2.mapRef.get.map(_.get(streamIx)).map(_.get).flatMap { stream =>
        val permit =
          if (streamIx % 2 != 0) maxStreams.tryPermit else Resource.pure[F, Boolean](true)

        permit.use {
          case true =>
            val respond = for {
              req <- stream.getRequest
                .map(r => withConnectionAttributes(r.covary[F].withBodyStream(stream.readBody)))
              resp <- httpApp(req)
              _ <- stream.sendHeaders(PseudoHeaders.responseToHeaders(resp), endStream = false)
              _ <- stream.sendMessageBody(resp) // Initial Resp Body
              _ <- stream.sendTrailerHeaders(resp)
              _ <- stream.finish(H2Error.NoError)
            } yield ()

            respond.onError { case _ =>
              stream.finish(H2Error.InternalError) >> h2.mapRef.update(_ - streamIx)
            }

          case false => stream.finish(H2Error.RefusedStream)
        }
      }

    def processCreatedStreams(h2: H2Connection[F], maxStreams: Semaphore[F]): F[Unit] =
      Stream
        .fromQueueUnterminated(h2.createdStreams)
        .parEvalMapUnbounded(i =>
          processCreatedStream(h2, i, maxStreams)
            .handleErrorWith {
              case e: CancellationException =>
                logger.debug(e)("Stream canceled before processing")
              case e: TimeoutException =>
                logger.debug(e)("Connection timed out")
              case e =>
                logger.error(e)(s"Error while processing stream")
            }
        )
        .compile
        .drain
        .onError { case e => logger.error(e)(s"Server Connection Processing Halted") }

    val settingsFrame = H2Frame.Settings.ConnectionSettings.toSettings(localSettings)

    for {
      h2 <- Resource.eval(initH2Connection)
      _ <- h2.writeLoop.compile.drain.background
      _ <- Resource.eval(h2.offerFrame(settingsFrame))
      _ <- h2.readLoop.background
      maxStreams <- Resource.eval(
        Semaphore[F](localSettings.maxConcurrentStreams.maxConcurrency.toLong)
      )
      _ <- clearClosedStreams(h2).background
      _ <- processCreatedStreams(h2, maxStreams).background
      _ <- Resource.eval(holdWhileOpen(h2.state))
    } yield ()
  }
}
