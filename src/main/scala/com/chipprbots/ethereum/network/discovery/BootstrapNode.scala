package com.chipprbots.ethereum.network.discovery

import scala.util.Try

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import org.bouncycastle.util.encoders.Hex
import scodec.bits.BitVector
import scodec.bits.ByteVector

import com.chipprbots.ethereum.crypto

/** A node to start discovery from.
  *
  * @param node
  *   its key and address. The TCP port is optional: a bootstrap node may take part in discovery only, and is then never
  *   dialled.
  * @param record
  *   its signed record, if it was given as one (`enr:`) and not as `enode://`
  */
final case class BootstrapNode(node: ENode, record: Option[EthereumNodeRecord])

object BootstrapNode:

  /** `Left` says why discovery cannot start from this node. */
  def fromNode(node: Node): Either[String, BootstrapNode] =
    val uncompressed = 0x04.toByte +: node.id.toArray[Byte]
    for
      _ <- Either.cond(node.udpPort > 0 && node.udpPort <= 0xffff, (), s"no UDP port to reach it at: ${node.udpPort}")
      _ <- Try(crypto.curve.getCurve.decodePoint(uncompressed)).toOption
        .toRight(s"${Hex.toHexString(node.id.toArray[Byte])} is not a public key")
    yield BootstrapNode(
      ENode(PublicKey(BitVector(node.id.toArray[Byte])), ENode.Address(node.addr, node.udpPort, node.tcpPort)),
      record = None
    )

  /** The node of a record whose signature is checked. */
  private[discovery] def fromCheckedRecord(record: EthereumNodeRecord): Either[String, BootstrapNode] =
    for
      compressed <- record.content.attrs.get(EthereumNodeRecord.Keys.secp256k1).toRight("no public key")
      point <- Try(crypto.curve.getCurve.decodePoint(compressed.toArray)).toOption.toRight("invalid public key")
      address <- ENode.Address.fromEnr(record).toRight("no IP address with a UDP port")
    yield
      val key = ByteVector.view(point.getEncoded(false)).drop(1)
      BootstrapNode(ENode(PublicKey(key.bits), address), Some(record))
