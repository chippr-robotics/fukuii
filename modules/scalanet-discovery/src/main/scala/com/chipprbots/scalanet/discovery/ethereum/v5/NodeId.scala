package com.chipprbots.scalanet.discovery.ethereum.v5

import com.chipprbots.scalanet.discovery.hash.Keccak256
import scodec.bits.ByteVector

/** A discv5 node id: the 32-byte keccak256 of the node's 64-byte public key.
  *
  * Its own type because discv4 names a node by the 64-byte key itself, and both used to be plain byte vectors here: a
  * packet masked with the key instead of the id cannot be read by anyone.
  */
opaque type NodeId = ByteVector

object NodeId:
  val Size: Int = 32

  def apply(bytes: ByteVector): NodeId =
    require(bytes.size == Size.toLong, s"a node id is $Size bytes, got ${bytes.size}")
    bytes

  /** The id of the node with this uncompressed public key (64 bytes, no `0x04` prefix). */
  def fromPublicKey(publicKey: ByteVector): NodeId =
    require(publicKey.size == 64L, s"publicKey must be 64 bytes uncompressed, got ${publicKey.size}")
    Keccak256(publicKey.bits).value.bytes

  /** Log-distance between two ids: 0 if they are equal, else the position (1 to 256) of the highest bit in which they
    * differ.
    */
  def logDistance(a: NodeId, b: NodeId): Int =
    val xor = a.xor(b)
    xor.toSeq.indexWhere(_ != 0) match
      case -1 => 0
      case i  => (Size - i) * 8 - (Integer.numberOfLeadingZeros(xor(i.toLong) & 0xff) - 24)

  extension (id: NodeId) def bytes: ByteVector = id
