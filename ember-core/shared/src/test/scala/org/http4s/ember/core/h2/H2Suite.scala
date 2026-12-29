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

import cats.effect._
import cats.effect.std.Queue
import cats.effect.std.Semaphore
import com.comcast.ip4s._
import fs2.Chunk
import fs2.Pipe
import fs2.Stream
import fs2.concurrent.SignallingRef
import fs2.io.net.Socket
import fs2.io.net.SocketOption
import org.http4s.Http4sSuite
import org.typelevel.log4cats.noop.NoOpFactory
import scodec.bits.ByteVector

import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt

trait H2Suite extends Http4sSuite {

  protected val defaultTableSize: Int = H2Frame.Settings.ConnectionSettings.default.tableSize.size

  private val fixtureAddr = SocketAddress(ip"127.0.0.1", port"0")

  private def fixtureSocket(
      bytes: ByteVector,
      recorded: Ref[IO, ByteVector],
      eof: Boolean,
  ): IO[Socket[IO]] =
    Ref[IO].of(bytes).map { ref =>
      new Socket[IO] {
        def read(maxBytes: Int): IO[Option[Chunk[Byte]]] =
          ref.modify { bv =>
            if (bv.isEmpty) (bv, if (eof) IO.none else IO.never)
            else {
              val (h, t) = bv.splitAt(maxBytes.toLong)
              (t, IO.some(Chunk.byteVector(h)))
            }
          }.flatten
        // Implement only as necessary...
        def endOfInput: IO[Unit] = ???
        def endOfOutput: IO[Unit] = ???
        def isOpen: IO[Boolean] = ???
        def localAddress: IO[SocketAddress[IpAddress]] = ???
        def peerAddress: GenSocketAddress = ???
        def readN(numBytes: Int): IO[Chunk[Byte]] = ???
        def reads: Stream[IO, Byte] = ???
        def remoteAddress: IO[SocketAddress[IpAddress]] = ???
        def write(bytes: Chunk[Byte]): IO[Unit] =
          recorded.update(_ ++ bytes.toByteVector)
        def writes: Pipe[IO, Byte, Nothing] = ???
        def address: GenSocketAddress = ???
        def getOption[A](key: SocketOption.Key[A]): IO[Option[A]] = ???
        def setOption[A](key: SocketOption.Key[A], value: A): IO[Unit] = ???
        def supportedOptions: IO[Set[SocketOption.Key[_]]] = ???
      }
    }

  protected def mkConnection(
      localSettings: H2Frame.Settings.ConnectionSettings,
      input: ByteVector,
      initialConnectionWindowSize: Int,
  ): IO[H2Connection[IO]] =
    Ref[IO]
      .of(ByteVector.empty)
      .flatMap(
        mkConnection(
          localSettings,
          input,
          Duration.Inf,
          _,
          initialConnectionWindowSize = initialConnectionWindowSize,
        )
      )

  protected def mkConnection(
      localSettings: H2Frame.Settings.ConnectionSettings,
      input: ByteVector,
      writes: Ref[IO, ByteVector],
  ): IO[H2Connection[IO]] =
    mkConnection(localSettings, input, Duration.Inf, writes)

  protected def mkConnection(
      localSettings: H2Frame.Settings.ConnectionSettings,
      input: ByteVector,
      idleTimeout: Duration,
      writes: Ref[IO, ByteVector],
      remoteSettings: H2Frame.Settings.ConnectionSettings =
        H2Frame.Settings.ConnectionSettings.default,
      connectionType: H2Connection.ConnectionType = H2Connection.ConnectionType.Server,
      initialConnectionWindowSize: Int =
        H2Frame.Settings.ConnectionSettings.default.initialWindowSize.windowSize,
      eof: Boolean = true,
  ): IO[H2Connection[IO]] =
    for {
      socket <- fixtureSocket(input, writes, eof)
      mapRef <- Ref[IO].of(Map.empty[Int, H2Stream[IO]])
      stateRef <- H2Connection.initState[IO](
        remoteSettings,
        localSettings.initialWindowSize,
      )
      pendingReadCredit <- SignallingRef[IO, Int](0)
      writeWindow <- H2Connection.PermitPool.init[IO](initialConnectionWindowSize)
      maxConcurrentStreams <- H2Connection.PermitPool.init[IO](
        H2Frame.Settings.ConnectionSettings.default.maxConcurrentStreams.value.toInt
      )
      outgoing <- Queue.unbounded[IO, EncodableH2Frame]
      created <- Queue.unbounded[IO, Int]
      closed <- Queue.unbounded[IO, Int]
      hpack <- Hpack.create[IO](
        localSettings.maxHeaderListSize.fold(Int.MaxValue)(_.listSize),
        defaultTableSize,
      )
      lock <- Semaphore[IO](1)
      ack <- Deferred[IO, Either[Throwable, H2Frame.Settings.ConnectionSettings]]
      logger <- NoOpFactory[IO].fromClass(classOf[H2Suite])
    } yield new H2Connection[IO](
      fixtureAddr,
      connectionType,
      Duration.Inf,
      idleTimeout,
      localSettings,
      mapRef,
      stateRef,
      pendingReadCredit,
      writeWindow,
      maxConcurrentStreams,
      outgoing,
      created,
      closed,
      hpack,
      lock.permit,
      ack,
      ByteVector.empty,
      socket,
      logger,
    )

  protected def drainOutgoing(
      h2: H2Connection[IO],
      writes: Ref[IO, ByteVector],
  ): IO[Vector[H2Frame]] = {
    val marker = H2Frame.Ping(0, ack = false, ByteVector.fill(8)(0xff))
    val frames = writes.get.map(decodeFrames)
    h2.offerFrame(marker) >>
      h2.writeLoop
        .interruptWhen(
          Stream.awakeEvery[IO](10.millis).evalMap(_ => frames.map(_.contains(marker)))
        )
        .compile
        .drain >> frames.map(_.filterNot(_ == marker))
  }

  protected def decodeFrames(bv: ByteVector): Vector[H2Frame] = {
    @annotation.tailrec
    def go(rest: ByteVector, acc: Vector[H2Frame]): Vector[H2Frame] =
      H2Frame.RawFrame.fromByteVector(rest) match {
        case Some((raw, tail)) =>
          H2Frame.fromRaw(raw) match {
            case Right(frame) => go(tail, acc :+ frame)
            case Left(_) => acc
          }
        case None => acc
      }
    go(bv, Vector.empty)
  }

  protected def goAways(frames: Vector[H2Frame]): Vector[Int] =
    frames.collect { case g: H2Frame.GoAway => g.errorCode.toInt }

  protected def resets(id: Int, frames: Vector[H2Frame]): Vector[Int] =
    frames.collect { case H2Frame.RstStream(`id`, code) => code.toInt }

  protected def windowUpdates(id: Int, frames: Vector[H2Frame]): Vector[Int] =
    frames.collect { case H2Frame.WindowUpdate(`id`, increment) => increment }

  protected def increaseWindowSize(h2: H2Connection[IO], size: Int): IO[Unit] =
    h2.writeWindow.change(size).void
}
