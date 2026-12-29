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
import cats.effect.testkit.TestControl
import fs2.io.net.Network
import fs2.io.net.tls.TLSContext
import org.http4s.Request
import org.typelevel.log4cats.noop.NoOpFactory
import scodec.bits.ByteVector

import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt

class H2ClientSuite extends H2Suite {
  private def client(h2: H2Connection[IO], tls: TLSContext[IO]): IO[H2Client[IO]] = {
    val key = H2Client.RequestKey.fromRequest(Request[IO]())
    for {
      connections <- Ref.of[IO, Map[H2Client.RequestKey, (H2Connection[IO], IO[Unit])]](
        Map((key, (h2, IO.unit)))
      )
      logger <- NoOpFactory[IO].fromClass(classOf[H2ClientSuite])
    } yield new H2Client[IO](
      Duration.Inf,
      H2Frame.Settings.ConnectionSettings.default,
      tls,
      connections,
      (_, _) => IO.pure(Outcome.canceled[IO, Throwable, Unit]),
      logger,
    )
  }

  private def respond(h2: H2Connection[IO], id: Int): IO[Unit] =
    h2.mapRef.get.flatMap(
      _(id).receiveHeaders(
        DecodedH2Frame.Headers(id, None, true, true, List((":status", "200")))
      )
    )

  test("client requests are limited by max concurrent streams") {
    Network[IO].tlsContext.systemResource.use { tls =>
      TestControl.executeEmbed {
        for {
          writes <- Ref[IO].of(ByteVector.empty)
          settings = H2Frame.Settings(
            0,
            ack = false,
            List(H2Frame.Settings.SettingsMaxConcurrentStreams(1)),
          )
          h2 <- mkConnection(
            H2Frame.Settings.ConnectionSettings.default,
            H2Frame.toByteVector(settings),
            Duration.Inf,
            writes,
            connectionType = H2Connection.ConnectionType.Client,
            eof = false,
          )
          h2Client <- client(h2, tls)
          _ <- h2.readLoop.background.use { _ =>
            for {
              _ <- h2.settingsAck.get
              firstRequestFiber <- h2Client
                .runHttp2Only(Request[IO](), false, false, Nil)
                .allocated
                .start
              _ <- IO.sleep(100.millis) >> respond(h2, 1)
              firstRequest <- firstRequestFiber.joinWithNever
              secondResponseReady <- Deferred[IO, Unit]
              secondRequest <- h2Client
                .runHttp2Only(Request[IO](), false, false, Nil)
                .allocated
                .flatTap(_ => secondResponseReady.complete(()))
                .start
              _ <- IO.sleep(100.millis)
              before <- secondResponseReady.tryGet
              _ <- firstRequest._2
              _ <- IO.sleep(100.millis) >> respond(h2, 3)
              secondResponse <- secondRequest.joinWithNever
              available <- h2.maxConcurrentStreams.available
              _ <- secondResponse._2
              after <- h2.maxConcurrentStreams.available
            } yield {
              assertEquals(before, None)
              assertEquals(available, 0)
              assertEquals(after, 1)
            }
          }
        } yield ()
      }
    }
  }

  test("canceling a client waiting for a permit does not leak capacity") {
    Network[IO].tlsContext.systemResource.use { tls =>
      TestControl.executeEmbed {
        for {
          writes <- Ref[IO].of(ByteVector.empty)
          h2 <- mkConnection(
            H2Frame.Settings.ConnectionSettings.default,
            ByteVector.empty,
            Duration.Inf,
            writes,
            connectionType = H2Connection.ConnectionType.Client,
            eof = false,
          )
          h2Client <- client(h2, tls)
          _ <- h2.maxConcurrentStreams.change(-1024)
          canceled <- h2Client.runHttp2Only(Request[IO](), false, false, Nil).use_.start
          _ <- IO.sleep(100.millis) >> canceled.cancel
          outcome <- canceled.join
          _ <- h2.maxConcurrentStreams.change(1)
          fiber <- h2Client.runHttp2Only(Request[IO](), false, false, Nil).allocated.start
          _ <- IO.sleep(100.millis) >> respond(h2, 1)
          stream <- fiber.joinWithNever
          _ <- stream._2
          available <- h2.maxConcurrentStreams.available
        } yield {
          assertEquals(outcome, Outcome.canceled[IO, Throwable, Unit])
          assertEquals(available, 1)
        }
      }
    }
  }
}
