package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetSocketAddress

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node}

/** A node we can talk to: its key, the address to reach it at, and its record if we have it. A bootstrap node written
  * as `enode://` has none until we ask it.
  *
  * @param id
  *   the node id of `publicKey`; the factories in the companion derive it
  */
final case class Contact private[v5] (
    id: NodeId,
    publicKey: PublicKey,
    address: Node.Address,
    record: Option[EthereumNodeRecord]
):
  val udpAddress: InetSocketAddress = new InetSocketAddress(address.ip, address.udpPort)

  def sessionId: Session.SessionId = Session.SessionId(id, udpAddress)

  /** Whether this has a record with a higher sequence number than `other`, or one where `other` has none. */
  def isNewerThan(other: Contact): Boolean = (record, other.record) match
    case (Some(mine), Some(theirs)) => java.lang.Long.compareUnsigned(mine.content.seq, theirs.content.seq) > 0
    case (mine, _)                  => mine.isDefined

  private[v5] def hasSameEndpoint(other: Contact): Boolean =
    address.ip == other.address.ip && address.udpPort == other.address.udpPort

object Contact:

  /** `node` with its record, if we have one that is checked. */
  def apply(node: Node, record: Option[EthereumNodeRecord]): Contact =
    Contact(NodeId.fromPublicKey(node.id.value.bytes), node.id, node.address, record)

  /** A node of which we know only where to reach it; what a request takes. */
  def apply(publicKey: PublicKey, udpAddress: InetSocketAddress): Contact =
    require(!udpAddress.isUnresolved, s"the address of a contact must be resolved: $udpAddress")
    apply(Node(publicKey, Node.Address(udpAddress.getAddress, udpAddress.getPort, None)), None)

  /** The node of a checked record, at the address in it. None if there is no address with a UDP port. */
  def fromRecord(checked: HandshakeRecord): Option[Contact] =
    Node.Address.fromEnr(checked.record).map(address => apply(Node(checked.publicKey, address), Some(checked.record)))

  /** The closest to `target` first. */
  def byDistanceTo(target: NodeId): Ordering[Contact] =
    (a, b) =>
      java.util.Arrays.compareUnsigned(
        a.id.bytes.xor(target.bytes).toArray,
        b.id.bytes.xor(target.bytes).toArray
      )
