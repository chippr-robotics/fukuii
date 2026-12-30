package com.chipprbots.scalanet.discovery.ethereum

import java.net.InetAddress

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

    /** The address in a record: the IPv4 one if it is complete, else the IPv6 one. The two are never mixed, but an IPv6
      * address without ports of its own uses the general ones, as EIP-778 has it. None if there is no address with a
      * UDP port.
      */
    def fromEnr(enr: EthereumNodeRecord): Option[Node.Address] =
      import EthereumNodeRecord.Keys

      def ip(key: ByteVector, size: Long): Option[InetAddress] =
        enr.content.attrs.get(key).filter(_.size == size).flatMap { bytes =>
          Try(InetAddress.getByAddress(bytes.toArray)).toOption
        }

      def port(key: ByteVector): Option[Int] =
        enr.content.attrs
          .get(key)
          .flatMap(bytes => Try(bytes.toInt(signed = false)).toOption)
          .filter(p => p > 0 && p <= 0xffff)

      val v4 = for
        address <- ip(Keys.ip, 4)
        udp <- port(Keys.udp)
      yield Address(address, udp, port(Keys.tcp))

      def v6 = for
        address <- ip(Keys.ip6, 16)
        udp <- port(Keys.udp6).orElse(port(Keys.udp))
      yield Address(address, udp, port(Keys.tcp6).orElse(port(Keys.tcp)))

      v4.orElse(v6)

    /** Check that an address relayed by the sender is valid:
      *   - Special and unspecified addresses are invalid.
      *   - LAN/loopback addresses are valid if the sender is also LAN/loopback.
      *   - Other addresses are valid.
      */
    def checkRelay(sender: InetAddress, address: InetAddress): Boolean =
      if address.isSpecial || address.isUnspecified then false
      else if address.isLoopbackAddress && !sender.isLoopbackAddress then false
      else if address.isLAN && !sender.isLAN then false
      else true
