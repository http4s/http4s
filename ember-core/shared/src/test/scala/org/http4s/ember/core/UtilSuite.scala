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

import munit._
import org.http4s._
import org.typelevel.ci._

class UtilSuite extends FunSuite {

  private val http10 = HttpVersion.`HTTP/1.0`
  private val http11 = HttpVersion.`HTTP/1.1`
  private val http12 = HttpVersion(major = 1, minor = 2)
  private val http2 = HttpVersion.`HTTP/2`

  private val close = Header.Raw(ci"connection", "close")
  private val keepAlive = Header.Raw(ci"connection", "keep-alive")

  test("isKeepAlive: http/1.0, connection=close") {
    assertEquals(Util.isKeepAlive(http10, Headers(close)), false)
  }

  test("isKeepAlive: http/1.0, connection=keep-alive") {
    assertEquals(Util.isKeepAlive(http10, Headers(keepAlive)), true)
  }

  test("isKeepAlive: http/1.0, default") {
    assertEquals(Util.isKeepAlive(http10, Headers.empty), false)
  }

  test("isKeepAlive: http/1.1, connection=close") {
    assertEquals(Util.isKeepAlive(http11, Headers(close)), false)
  }

  test("isKeepAlive: http/1.1, connection=keep-alive") {
    assertEquals(Util.isKeepAlive(http11, Headers(keepAlive)), true)
  }

  test("isKeepAlive: http/1.1, default") {
    assertEquals(Util.isKeepAlive(http11, Headers.empty), true)
  }

  test("isKeepAlive: http/1.2, connection=close") {
    assertEquals(Util.isKeepAlive(http12, Headers(close)), false)
  }

  test("isKeepAlive: http/1.2, connection=keep-alive") {
    assertEquals(Util.isKeepAlive(http12, Headers(keepAlive)), true)
  }

  test("isKeepAlive: http/1.2, default") {
    assertEquals(Util.isKeepAlive(http12, Headers.empty), true)
  }

  test("isKeepAlive: http/2") {
    intercept[EmberException.UnsupportedHttpVersion](Util.isKeepAlive(http2, Headers(close)))
  }

  test("connectionFor: shutting down, http/1.1, connection=keep-alive") {
    val connection = Util.connectionFor(http11, Headers(keepAlive), shuttingDown = true)
    assertEquals(connection.hasClose, true)
    assertEquals(connection.hasKeepAlive, false)
  }

  test("connectionFor: not shutting down, http/1.1, default") {
    val connection = Util.connectionFor(http11, Headers.empty, shuttingDown = false)
    assertEquals(connection.hasKeepAlive, true)
    assertEquals(connection.hasClose, false)
  }

  test("connectionFor: not shutting down, http/1.1, connection=close") {
    val connection = Util.connectionFor(http11, Headers(close), shuttingDown = false)
    assertEquals(connection.hasClose, true)
    assertEquals(connection.hasKeepAlive, false)
  }
}
