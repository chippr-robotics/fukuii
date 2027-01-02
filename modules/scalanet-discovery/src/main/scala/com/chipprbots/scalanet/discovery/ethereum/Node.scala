package com.chipprbots.scalanet.discovery.ethereum

import java.net.InetAddress
import java.net.InetSocketAddress

import scala.util.Try

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.hash.Hash
import com.chipprbots.scalanet.discovery.hash.Keccak256
import com.chipprbots.scalanet.peergroup.Addressable
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

case class Node(id: Node.Id, address: Node.Address):
  protected[discovery] lazy val kademliaId: Hash = Node.kademliaId(id)

object Node:

  /** 64 bit uncompressed Secp256k1 public key. */
  type Id = PublicKey

  /** The ID of the node is the 64 bit public key, but for the XOR distance we use its hash. */
  protected[discovery] def kademliaId(id: PublicKey): Hash =
    Keccak256(id.value)

  /** Where a node is reached.
    *
    * @param tcpPort
    *   the port to dial, or none for a node that only takes part in discovery: a bootstrap node, for example. Such a
    *   node is good for lookups and is never offered for dialling.
    */
  case class Address(
      ip: InetAddress,
      udpPort: Int,
      tcpPort: Option[Int]
  ):
    /** The TCP port as discv4 packets carry it: 0 for none. */
    def wireTcpPort: Int = tcpPort.getOrElse(0)

    protected[discovery] def checkRelay[A: Addressable](sender: A): Boolean =
      Address.checkRelay(sender = Addressable[A].getAddress(sender).getAddress, address = ip)
  object Address:
    /** From a TCP port as discv4 packets and `enode://` URIs carry it: 0 for none. */
    def apply(ip: InetAddress, udpPort: Int, tcpPort: Int): Address =
      Address(ip, udpPort, Option.when(tcpPort != 0)(tcpPort))

    /** The address in a record: the IPv4 one if it is complete, else the IPv6 one. None if there is no address with a
      * UDP port.
      */
    def fromEnr(enr: EthereumNodeRecord): Option[Node.Address] = allFromEnr(enr).headOption

    /** Where the node is that answered from `seen` with its record: at the address in the record, and if there are two,
      * at `seen` if that is one of them. If the record names none that a node at `seen` may name ([[checkRelay]]), the
      * node is where it answered. Its TCP port is then the one of the record, or else the same as the UDP port.
      */
    def ofAnswer(enr: EthereumNodeRecord, seen: InetSocketAddress): Node.Address =
      val named = allFromEnr(enr).filter(a => checkRelay(sender = seen.getAddress, address = a.ip))
      named
        .find(a => a.ip == seen.getAddress && a.udpPort == seen.getPort)
        .orElse(named.headOption)
        .getOrElse(
          Address(seen.getAddress, seen.getPort, port(enr, EthereumNodeRecord.Keys.tcp).orElse(Some(seen.getPort)))
        )

    private def port(enr: EthereumNodeRecord, key: ByteVector): Option[Int] =
      enr.content.attrs
        .get(key)
        .flatMap(bytes => Try(bytes.toInt(signed = false)).toOption)
        .filter(p => p > 0 && p <= 0xffff)

    /** The IPv4 and the IPv6 address of a record, each if it is there with a UDP port. The two are never mixed, but an
      * IPv6 address without ports of its own uses the general ones, as EIP-778 has it.
      */
    def allFromEnr(enr: EthereumNodeRecord): List[Node.Address] =
      import EthereumNodeRecord.Keys

      def ip(key: ByteVector, size: Long): Option[InetAddress] =
        enr.content.attrs.get(key).filter(_.size == size).flatMap { bytes =>
          Try(InetAddress.getByAddress(bytes.toArray)).toOption
        }

      val v4 = for
        address <- ip(Keys.ip, 4)
        udp <- port(enr, Keys.udp)
      yield Address(address, udp, port(enr, Keys.tcp))

      val v6 = for
        address <- ip(Keys.ip6, 16)
        udp <- port(enr, Keys.udp6).orElse(port(enr, Keys.udp))
      yield Address(address, udp, port(enr, Keys.tcp6).orElse(port(enr, Keys.tcp)))

      v4.toList ++ v6

    /** Check that an address relayed by the sender is valid:
      *   - Special and unspecified addresses are invalid.
      *   - LAN/loopback addresses are valid if the sender is also LAN/loopback.
      *   - Other addresses are valid.
      */
    def checkRelay(sender: InetAddress, address: InetAddress): Boolean =
      mayRelay(withoutScope(sender), withoutScope(address))

    // The address ranges cannot parse an IPv6 scope.
    private def withoutScope(address: InetAddress): InetAddress = InetAddress.getByAddress(address.getAddress)

    private def mayRelay(sender: InetAddress, address: InetAddress): Boolean =
      if address.isSpecial || address.isUnspecified then false
      else if address.isLoopbackAddress && !sender.isLoopbackAddress then false
      else if address.isLAN && !sender.isLAN then false
      else true
