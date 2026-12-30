package com.chipprbots.scalanet.discovery.ethereum

import com.chipprbots.scalanet.discovery.crypto.Signature
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import java.net.InetAddress
import org.scalatest.prop.TableDrivenPropertyChecks
import com.chipprbots.scalanet.peergroup.InetMultiAddress
import java.net.InetSocketAddress
import scodec.bits.{BitVector, ByteVector}

class NodeSpec extends AnyFlatSpec with Matchers with TableDrivenPropertyChecks:

  behavior of "Node.Address.checkRelay"

  val cases = Table(
    ("sender", "relayed", "isValid"),
    ("localhost", "localhost", true),
    ("127.0.0.1", "192.168.1.2", true),
    ("127.0.0.1", "140.82.121.4", true),
    ("140.82.121.4", "192.168.1.2", false),
    ("140.82.121.4", "52.206.42.104", true),
    ("140.82.121.4", "0.0.0.0", false),
    ("140.82.121.4", "255.255.255.255", false),
    ("127.0.0.1", "0.0.0.0", false),
    ("127.0.0.1", "192.175.48.127", false)
  )

  it should "correctly calculate the flag for sender-address pairs" in {
    forAll(cases) { case (sender, relayed, isValid) =>
      withClue(s"$relayed from $sender") {
        val senderIP = InetAddress.getByName(sender)
        val relayedIP = InetAddress.getByName(relayed)

        Node.Address.checkRelay(sender = senderIP, address = relayedIP) shouldBe isValid
      }
    }
  }

  it should "work on the address instance" in {
    forAll(cases) { case (sender, relayed, isValid) =>
      withClue(s"$relayed from $sender") {
        val nodeAddress = Node.Address(InetAddress.getByName(relayed), 30000, 40000)
        val senderMulti = InetMultiAddress(new InetSocketAddress(InetAddress.getByName(sender), 50000))

        nodeAddress.checkRelay(senderMulti) shouldBe isValid
      }
    }
  }

  behavior of "Node.Address.ofAnswer"

  it should "be the address in the record, or where the node answered if there is none it can have" in {
    def entries(host: String, udp: Int, tcp: Option[Int]) =
      val ip = ByteVector(InetAddress.getByName(host).getAddress)
      val (ipKey, udpKey, tcpKey) =
        if ip.size == 4 then (Keys.ip, Keys.udp, Keys.tcp) else (Keys.ip6, Keys.udp6, Keys.tcp6)
      List(ipKey -> ip, udpKey -> ByteVector.fromInt(udp, 2)) ++ tcp.map(tcpKey -> ByteVector.fromInt(_, 2))
    val public4 = entries("5.6.7.8", 1, Some(2))
    val public6 = entries("2a00::1", 3, Some(4))
    val tcp = List(Keys.tcp -> ByteVector.fromInt(9, 2))
    def address(host: String, udp: Int, tcp: Option[Int]) = Node.Address(InetAddress.getByName(host), udp, tcp)

    val answers = Table(
      ("record", "answered from", "is at"),
      (public4, "9.9.9.9", address("5.6.7.8", 1, Some(2))),
      (entries("5.6.7.8", 1, None), "9.9.9.9", address("5.6.7.8", 1, None)),
      (public4 ++ public6, "9.9.9.9", address("5.6.7.8", 1, Some(2))),
      (Nil, "9.9.9.9", address("9.9.9.9", 7, Some(7))),
      (tcp, "9.9.9.9", address("9.9.9.9", 7, Some(9))),
      (entries("5.6.7.8", 1, None).take(1) ++ tcp, "9.9.9.9", address("9.9.9.9", 7, Some(9))),
      (entries("192.168.1.2", 1, Some(2)), "9.9.9.9", address("9.9.9.9", 7, Some(2))),
      (entries("192.168.1.2", 1, Some(2)), "192.168.1.3", address("192.168.1.2", 1, Some(2))),
      (entries("192.168.1.2", 1, Some(2)) ++ public6, "9.9.9.9", address("2a00::1", 3, Some(4)))
    )
    forAll(answers) { (attrs, host, expected) =>
      val record = EthereumNodeRecord(Signature(BitVector.empty), 1L, attrs*)
      Node.Address.ofAnswer(record, new InetSocketAddress(host, 7)) shouldBe expected
    }
    val both = EthereumNodeRecord(Signature(BitVector.empty), 1L, (public4 ++ public6)*)
    Node.Address.ofAnswer(both, new InetSocketAddress("2a00::1", 3)) shouldBe address("2a00::1", 3, Some(4))
  }
