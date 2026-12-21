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

import cats.data._
import cats.effect._
import cats.syntax.all._
import org.http4s.ember.core.EmberException
import scodec.bits._

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/** A simple interface for HPACK encoding and decoding. The implementation is
  * not thread-safe, so it should be used in a single-threaded context.
  */
private[h2] trait Hpack[F[_]] {
  def encodeHeaders(headers: NonEmptyList[(String, String, Boolean)]): F[ByteVector]
  def decodeHeaders(bv: ByteVector): F[List[(String, String)]]
  def discardHeaders(bv: ByteVector): F[Unit]

  /** According to the RFC[1] if we get the `SETTINGS_HEADER_TABLE_SIZE` we need to Acknowledge it
    * and then send the new updated settings in the _next_ headers block[2]
    *
    * [1] - https://www.rfc-editor.org/rfc/rfc7541.html#section-4.2
    * [2]
    * """
    * This dynamic table size update MUST occur at the beginning of the first header block
    *   following the change to the dynamic table size.  In HTTP/2, this follows a settings acknowledgment
    * """
    */
  def updateMaxTableSizeSetting(newMaxSize: Int): F[Unit]
}

private[h2] object Hpack extends HpackPlatform {

  def create[F[_]: Async](maxHeaderListSize: Int, initialTableSize: Int): F[Hpack[F]] =
    for {
      encoder <- Sync[F].delay(new Encoder(initialTableSize))
      decoder <- Sync[F].delay(new Decoder(maxHeaderListSize, initialTableSize))
      pendingSizesRef <- Ref.of[F, Option[PendingTableSizes]](None)
    } yield new Impl(encoder, decoder, maxHeaderListSize.toLong, initialTableSize, pendingSizesRef)

  private class Impl[F[_]: Async](
      tEncoder: Encoder,
      tDecoder: Decoder,
      maxHeaderListSize: Long,
      initialTableSize: Int,
      pendingSizesRef: Ref[F, Option[PendingTableSizes]],
  ) extends Hpack[F] {

    def updateMaxTableSizeSetting(newMaxSize: Int): F[Unit] =
      pendingSizesRef.update { pendingSizes =>
        Some(
          pendingSizes.fold(PendingTableSizes(newMaxSize, initialTableSize))(_.update(newMaxSize))
        )
      }

    def encodeHeaders(headers: NonEmptyList[(String, String, Boolean)]): F[ByteVector] =
      for {
        pendingSizes <- pendingSizesRef.getAndSet(None)
        encodedHeaders <- Hpack.encodeHeaders[F](tEncoder, headers.toList, pendingSizes)
      } yield encodedHeaders

    def decodeHeaders(bv: ByteVector): F[List[(String, String)]] =
      Hpack.decodeHeaders[F](tDecoder, bv, maxHeaderListSize)
    def discardHeaders(bv: ByteVector): F[Unit] =
      Hpack.discardHeaders[F](tDecoder, bv, maxHeaderListSize)

  }

  def decodeHeaders[F[_]: Sync](
      tDecoder: Decoder,
      bv: ByteVector,
      maxHeaderListSize: Long,
  ): F[List[(String, String)]] = Sync[F].delay {
    val buffer = List.newBuilder[(String, String)]
    decode(tDecoder, bv, maxHeaderListSize) { (name, value) =>
      buffer.+=(
        new String(name, StandardCharsets.ISO_8859_1) -> new String(
          value,
          StandardCharsets.ISO_8859_1,
        )
      )
      ()
    }
    buffer.result()
  }

  private def discardHeaders[F[_]: Sync](
      tDecoder: Decoder,
      bv: ByteVector,
      maxHeaderListSize: Long,
  ): F[Unit] = Sync[F].delay(decode(tDecoder, bv, maxHeaderListSize)((_, _) => ()))

  private def decode(
      tDecoder: Decoder,
      bv: ByteVector,
      maxHeaderListSize: Long,
  )(onHeader: (Array[Byte], Array[Byte]) => Unit): Unit = {
    var decodedSize = 0L
    val is = bv.toInputStream
    val listener = new HeaderListener {
      def addHeader(name: Array[Byte], value: Array[Byte], sensitive: Boolean): Unit = {
        // The HPACK decoder implementation does not track the 32 byte overhead, nor does it count
        // indexed references. So we need to do the accounting ourselves.
        decodedSize += name.length + value.length + 32 // + 32 per overhead in HTTP/2 spec
        if (decodedSize > maxHeaderListSize) {
          throw EmberException.MessageTooLong(maxHeaderListSize.toInt)
        }
        onHeader(name, value)
      }
    }

    tDecoder.decode(is, listener)
    val truncated = tDecoder.endHeaderBlock()

    if (truncated) {
      throw EmberException.MessageTooLong(maxHeaderListSize.toInt)
    }
  }

  private def encodeHeaders[F[_]: Sync](
      tEncoder: Encoder,
      headers: List[(String, String, Boolean)],
      pendingSizes: Option[PendingTableSizes],
  ): F[ByteVector] = Sync[F].delay {
    val os = new ByteVectorOutputStream(1024)
    pendingSizes.foreach { sizes =>
      tEncoder.setMaxHeaderTableSize(os, sizes.smallest)
      tEncoder.setMaxHeaderTableSize(os, sizes.latest)
    }
    headers.foreach { h =>
      tEncoder.encodeHeader(
        os,
        h._1.getBytes(StandardCharsets.ISO_8859_1),
        h._2.getBytes(StandardCharsets.ISO_8859_1),
        h._3,
      )
    }
    os.toByteVector()
  }

  private final class ByteVectorOutputStream(size: Int) extends ByteArrayOutputStream(size) {
    def toByteVector(): ByteVector = ByteVector.view(buf, 0, count)
  }

  private final class PendingTableSizes private (
      val smallest: Int,
      val latest: Int,
      initialTableSize: Int,
  ) {
    def update(newSize: Int): PendingTableSizes = {
      val cappedSize = math.min(newSize, initialTableSize)
      new PendingTableSizes(math.min(smallest, cappedSize), cappedSize, initialTableSize)
    }
  }

  private object PendingTableSizes {
    def apply(newSize: Int, initialTableSize: Int): PendingTableSizes = {
      val cappedSize = math.min(newSize, initialTableSize)
      new PendingTableSizes(cappedSize, cappedSize, initialTableSize)
    }
  }

}
