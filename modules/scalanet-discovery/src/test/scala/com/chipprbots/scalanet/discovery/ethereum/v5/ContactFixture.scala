package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{Inet4Address, InetAddress}

import com.chipprbots.scalanet.discovery.crypto.{PublicKey, Signature}
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node}
import scodec.bits.{BitVector, ByteVector}

/** Nodes with an id of our choice, which no key gives: the parts under test never look at the key. */
object ContactFixture:
  private val NoKey = PublicKey(BitVector.low(512))

  def idOf(value: BigInt): NodeId =
    NodeId(ByteVector.fromValidHex(value.toString(16).reverse.padTo(64, '0').reverse))

  val LocalId: NodeId = idOf(0)

  /** The `n`th node at this log-distance from [[LocalId]]. */
  def idAt(distance: Int, n: Int): NodeId = idOf(BigInt(2).pow(distance - 1) + n)

  def recordAt(ip: InetAddress, port: Int, seq: Long, more: (ByteVector, ByteVector)*): EthereumNodeRecord =
    val (ipKey, udpKey) = ip match
      case _: Inet4Address => (Keys.ip, Keys.udp)
      case _               => (Keys.ip6, Keys.udp6)
    val address = List(ipKey -> ByteVector.view(ip.getAddress), udpKey -> ByteVector.fromInt(port, size = 2))
    EthereumNodeRecord(Signature(BitVector.empty), seq, (address ++ more)*)

  def contact(id: NodeId, host: String, port: Int = 30303, seq: Long = 1L, chain: Option[Int] = None): Contact =
    val ip = InetAddress.getByName(host)
    val entries = chain.map(c => EthKey -> ByteVector.fromInt(c)).toList
    Contact(id, NoKey, Node.Address(ip, port, Some(30303)), Some(recordAt(ip, port, seq, entries*)))

  private val EthKey = Keys.key("eth")

  /** The number given as `chain`, in place of a fork id. */
  def chainOf(contact: Contact): Option[Int] = contact.record.flatMap(_.content.attrs.get(EthKey)).map(_.toInt())
