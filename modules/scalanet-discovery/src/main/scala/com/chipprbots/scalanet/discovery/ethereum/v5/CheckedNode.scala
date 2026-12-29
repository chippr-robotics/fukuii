package com.chipprbots.scalanet.discovery.ethereum.v5

import com.chipprbots.scalanet.discovery.crypto.{PublicKey, SigAlg}
import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node}
import scodec.Codec

/** A node from an answer to FINDNODE, its record checked. That the node exists and is at that address is only what the
  * record says.
  */
final case class CheckedNode private (
    id: NodeId,
    publicKey: PublicKey,
    address: Node.Address,
    record: EthereumNodeRecord
):
  def contact: Contact = Contact.of(Node(publicKey, address))

object CheckedNode:

  /** Ports up to this one belong to system services: nobody should have us send packets there. As in go-ethereum. */
  val HighestSystemPort: Int = 1024

  /** The records of one answer that we accept so far.
    *
    * @param sender
    *   the node that answers; distances are counted from its id
    * @param distances
    *   what we asked for
    */
  final case class Answer(sender: Contact, distances: Set[Int], nodes: Vector[CheckedNode] = Vector.empty):

    /** Accept the record, or say why not. */
    def add(record: EthereumNodeRecord)(using
        Codec[EthereumNodeRecord],
        Codec[EthereumNodeRecord.Content],
        SigAlg
    ): Either[String, Answer] =
      // The signature costs most, so it comes last.
      for
        address <- Node.Address.fromEnr(record).toRight("no address")
        _ <- Either.cond(address.udpPort > HighestSystemPort, (), s"port ${address.udpPort}")
        _ <- Either.cond(isRelayable(address), (), "an address the sender may not pass on")
        candidate <- HandshakeRecord.passedOn(record)
        distance = NodeId.logDistance(sender.id, candidate.nodeId)
        _ <- Either.cond(distances.contains(distance), (), s"distance $distance, which we did not ask for")
        _ <- Either.cond(!nodes.exists(_.id == candidate.nodeId), (), "the node is in the answer already")
        _ <- Either.cond(hasRoom(distance), (), s"more than $MaxPerDistance nodes at distance $distance")
        checked <- candidate.verified
      yield copy(nodes = nodes :+ CheckedNode(candidate.nodeId, checked.publicKey, address, checked.record))

    private def isRelayable(address: Node.Address): Boolean =
      Node.Address.checkRelay(
        sender = SourceNetwork.withoutScope(sender.address.getAddress),
        address = SourceNetwork.withoutScope(address.ip)
      )

    private def hasRoom(distance: Int): Boolean =
      nodes.count(node => NodeId.logDistance(sender.id, node.id) == distance) < MaxPerDistance

  /** The size of a bucket: no node knows more at one distance. */
  val MaxPerDistance: Int = 16
