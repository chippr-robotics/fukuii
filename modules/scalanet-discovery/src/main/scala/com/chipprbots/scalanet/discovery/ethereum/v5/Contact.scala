package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetSocketAddress

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.Node

/** All it takes to send a node a request: its public key (64 bytes), which a handshake needs, and its UDP address. A
  * bootstrap node known as an `enode://` URI, so without a record, has both.
  */
final case class Contact(publicKey: PublicKey, address: InetSocketAddress):
  require(!address.isUnresolved, s"the address of a contact must be resolved: $address")

  val id: NodeId = NodeId.fromPublicKey(publicKey.value.bytes)

  def sessionId: Session.SessionId = Session.SessionId(id, address)

object Contact:
  def of(node: Node): Contact = Contact(node.id, new InetSocketAddress(node.address.ip, node.address.udpPort))
