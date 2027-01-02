package com.chipprbots.scalanet.discovery.ethereum.v5

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Try

import com.chipprbots.scalanet.discovery.crypto.{PublicKey, SigAlg}
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import scodec.Codec
import scodec.bits.ByteVector

/** A node's record together with its public key, checked: the record is signed by that key, and the key gives the node
  * id it was presented for.
  */
final case class HandshakeRecord private (record: EthereumNodeRecord, publicKey: PublicKey)

object HandshakeRecord:

  /** The largest record the specification allows, in bytes as encoded. */
  val MaxSize: Int = 300

  private val IdentityScheme = ByteVector("v4".getBytes(UTF_8))

  /** A record whose key gives the node id it was presented for, but whose signature is not checked yet. */
  final class Candidate private[HandshakeRecord] (record: EthereumNodeRecord, val publicKey: PublicKey):

    /** The node the record says it is of. */
    val nodeId: NodeId = NodeId.fromPublicKey(publicKey.value.bytes)

    /** Check the signature of the record, which costs an elliptic-curve operation. */
    def verified(implicit
        contentCodec: Codec[EthereumNodeRecord.Content],
        sigalg: SigAlg
    ): Either[String, HandshakeRecord] =
      val signed = Try(EthereumNodeRecord.validateSignature(record, publicKey)).toOption
        .flatMap(_.toOption)
        .contains(true)
      Either.cond(signed, new HandshakeRecord(record, publicKey), "invalid record signature")

  /** The record to use for a handshake with `nodeId`: the one that came with it if that is newer than the one we hold,
    * else the one we hold. `Left` says why there is none to rely on.
    */
  def candidate(presented: Option[ByteVector], held: Option[EthereumNodeRecord], nodeId: NodeId)(implicit
      enrCodec: Codec[EthereumNodeRecord]
  ): Either[String, Candidate] =
    val chosen = presented match
      case None => held.toRight("no record in the handshake and none held")
      case Some(bytes) =>
        decode(bytes).map(record => held.filter(h => !isNewer(record, h)).getOrElse(record))
    for
      record <- chosen
      candidate <- identify(record)
      _ <- Either.cond(candidate.nodeId == nodeId, (), "the record is of another node")
    yield candidate

  /** A record somebody else passed on, of whichever node its key says. */
  def passedOn(record: EthereumNodeRecord)(using enrCodec: Codec[EthereumNodeRecord]): Either[String, Candidate] =
    for
      encoded <- Try(enrCodec.encode(record)).toOption.flatMap(_.toOption).toRight("the record cannot be encoded")
      _ <- checkSize(encoded.bytes)
      candidate <- identify(record)
    yield candidate

  private def identify(record: EthereumNodeRecord): Either[String, Candidate] =
    import EthereumNodeRecord.Keys
    val attrs = record.content.attrs
    for
      _ <- Either.cond(attrs.get(Keys.id).contains(IdentityScheme), (), "unknown identity scheme")
      compressed <- attrs.get(Keys.secp256k1).toRight("no public key")
      uncompressed <- Session.decompressPublicKey(compressed).toOption.toRight("invalid public key")
    yield new Candidate(record, PublicKey(uncompressed.bits))

  private def decode(bytes: ByteVector)(implicit
      enrCodec: Codec[EthereumNodeRecord]
  ): Either[String, EthereumNodeRecord] =
    checkSize(bytes).flatMap { _ =>
      Try(enrCodec.decodeValue(bytes.bits)).toOption.flatMap(_.toOption).toRight("the record does not parse")
    }

  private def checkSize(encoded: ByteVector): Either[String, Unit] =
    Either.cond(encoded.size <= MaxSize, (), s"record of ${encoded.size} bytes, more than $MaxSize")

  private def isNewer(a: EthereumNodeRecord, b: EthereumNodeRecord): Boolean =
    java.lang.Long.compareUnsigned(a.content.seq, b.content.seq) > 0
