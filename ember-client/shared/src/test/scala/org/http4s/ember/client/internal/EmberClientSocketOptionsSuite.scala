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

package org.http4s.ember.client.internal

import cats.effect._
import cats.syntax.all._
import com.comcast.ip4s._
import fs2.io.net.Network
import fs2.io.net.Socket
import org.http4s._
import org.http4s.ember.core.h2.H2Client
import org.http4s.ember.core.h2.H2Frame
import org.typelevel.log4cats.noop.NoOpFactory

import scala.concurrent.duration.Duration

class EmberClientSocketOptionsSuite extends Http4sSuite with EmberClientSocketOptionsSuitePlatform {

  test("HTTP/1.1 socket creation applies additional socket options") {
    bindToSocket { request =>
      ClientHelpers
        .requestToSocketWithKey[IO](
          request,
          tlsContextOpt = None,
          enableEndpointValidation = false,
          enableServerNameIndication = false,
          additionalSocketOptions = platformAvailableSocketOptions,
        )
        .map(_.socket)
    }
      .use { socket =>
        platformAvailableSocketOptions.traverse_ { option =>
          socket.getOption(option.key).assertEquals(Some(option.value))
        }
      }
  }

  test("HTTP/2 socket creation applies additional socket options") {
    prepareHttp2Client
      .flatMap { client =>
        bindToSocket { request =>
          client
            .createSocket(
              H2Client.RequestKey.fromRequest(request),
              useTLS = false,
              priorKnowledge = true,
              enableEndpointValidation = false,
              enableServerNameIndication = false,
              additionalSocketOptions = platformAvailableSocketOptions,
            )
            .map(_._1)
        }
      }
      .use { socket =>
        platformAvailableSocketOptions.traverse_ { option =>
          socket.getOption(option.key).assertEquals(Some(option.value))
        }
      }
  }

  private def prepareHttp2Client =
    Network[IO].tlsContext.systemResource.map(tls =>
      new H2Client[IO](
        Duration.Inf,
        H2Frame.Settings.ConnectionSettings.default,
        tls,
        Ref.unsafe(Map.empty),
        (_, _) => IO.pure(Outcome.canceled),
        NoOpFactory[IO].getLogger,
      )
    )

  private def bindToSocket(
      connect: Request[IO] => Resource[IO, Socket[IO]]
  ): Resource[IO, Socket[IO]] =
    for {
      listener <- Network[IO].bind(SocketAddress(ip"127.0.0.1", port"0"))
      socket <- connect(Request[IO](uri = Uri.unsafeFromString(s"http://${listener.address}/")))
    } yield socket
}
