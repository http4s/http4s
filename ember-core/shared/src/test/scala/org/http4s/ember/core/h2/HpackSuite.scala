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
package ember.core.h2

import cats.data.NonEmptyList
import cats.effect.IO
import org.http4s.ember.core.EmberException
import org.http4s.laws.discipline.arbitrary._
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalacheck.effect.PropF.forAllF
import org.typelevel.ci.CIString
import scodec.bits.BitVector

class HpackSuite extends Http4sSuite {

  private val defaultTableSize = H2Frame.Settings.ConnectionSettings.default.tableSize.size

  implicit val http4sTestingArbitraryForRawHeader: Arbitrary[Header.Raw] =
    Arbitrary {
      for {
        token <- Gen.frequency(
          8 -> genToken,
          1 -> Gen.nonEmptyBuildableOf[String, Char](Gen.asciiChar),
        )
        value <- genFieldValue
      } yield Header.Raw(CIString(token), value)
    }

  test("hpack round-trip") {
    forAllF { (headers: NonEmptyList[Header.Raw]) =>
      for {
        hpack <- Hpack.create[IO](65635, defaultTableSize)
        bv <- hpack.encodeHeaders(headers.map { case Header.Raw(n, v) => (n.toString, v, false) })
        decoded <- hpack.decodeHeaders(bv)
      } yield assertEquals(decoded, headers.toList.map { case Header.Raw(n, v) => (n.toString, v) })
    }
  }

  test("oversized headers are rejected") {
    interceptIO[EmberException.MessageTooLong] {
      for {
        hpack <- Hpack.create[IO](4, defaultTableSize)
        bv <- hpack.encodeHeaders(NonEmptyList.one(("key", "value", false)))
        _ <- hpack.decodeHeaders(bv)
      } yield ()
    }
  }

  test("table size changes emit the smallest and final sizes only in the next header block") {
    val headers = NonEmptyList.one((":method", "GET", false))
    // Calculations below according to RFC: https://www.rfc-editor.org/rfc/rfc7541.html#section-5.1
    val sizeUpdateToZero = BitVector
      .fromValidBin(
        "001" // dynamic table size update
          + "00000" // size: 0
      )
      .bytes
    val sizeUpdateTo4096 = BitVector
      .fromValidBin(
        "001" + // dynamic table size update
          "11111" + // 31
          "1" + // continuation
          "1100001" + // 97 * (128 ^ 0)
          "0" + // final
          "0011111" // 31 * (128 ^ 1)
      )
      .bytes // 4096 = 31 + 97 + (31 * 128).
    val indexedMethodGet = BitVector
      .fromValidBin(
        "1" + // Indexed header
          "0000010" /// static index 2 (:method GET)
      )
      .bytes

    for {
      hpack <- Hpack.create[IO](1024, defaultTableSize)
      _ <- hpack.updateMaxTableSizeSetting(128)
      _ <- hpack.updateMaxTableSizeSetting(0)
      _ <- hpack.updateMaxTableSizeSetting(4096)
      first <- hpack.encodeHeaders(headers)
      decodedFirst <- hpack.decodeHeaders(first)
      second <- hpack.encodeHeaders(headers)
      decodedSecond <- hpack.decodeHeaders(second)
    } yield {
      assertEquals(first, sizeUpdateToZero ++ sizeUpdateTo4096 ++ indexedMethodGet)
      assertEquals(second, indexedMethodGet)
      assertEquals(decodedFirst, List(":method" -> "GET"))
      assertEquals(decodedSecond, decodedFirst)
    }
  }

}
