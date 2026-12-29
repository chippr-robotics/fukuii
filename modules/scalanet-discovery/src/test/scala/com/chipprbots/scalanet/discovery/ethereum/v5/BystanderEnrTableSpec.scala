package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.crypto.Signature
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.{BitVector, ByteVector}

class BystanderEnrTableSpec extends AnyFlatSpec with Matchers:

  private val Wan = InetAddress.getByName("9.9.9.9")
  private val Lan = InetAddress.getByName("192.168.1.9")
  private val Loopback = InetAddress.getByName("127.0.0.1")

  /** The `n`th node at this distance from the local node, whose id is all zeros. */
  private def nodeAt(distance: Int, n: Int): NodeId =
    NodeId(ByteVector.fromValidHex((BigInt(2).pow(distance - 1) + n).toString(16).reverse.padTo(64, '0').reverse))

  private def endpoint(host: String, port: Int = 30303) = new InetSocketAddress(InetAddress.getByName(host), port)

  private def record(attrs: (ByteVector, ByteVector)*): EthereumNodeRecord =
    EthereumNodeRecord(Signature(BitVector.empty), 1L, attrs*)

  private def recordFor(address: InetSocketAddress): EthereumNodeRecord =
    val ip = ByteVector.view(address.getAddress.getAddress)
    val port = ByteVector.fromInt(address.getPort, size = 2)
    if ip.size == 4L then record(Keys.ip -> ip, Keys.udp -> port) else record(Keys.ip6 -> ip, Keys.udp6 -> port)

  private class Fixture(maxRecords: Int = 1024):
    val clock = new AtomicLong(0L)
    val table = new BystanderEnrTable(NodeId(ByteVector.low(32)), maxRecords, maxAge = 1.hour, () => clock.get)
    private var nodes = 0

    /** A new node at this address and distance answers a PING. */
    def join(host: String, distance: Int, port: Int = 30303): Boolean =
      nodes += 1
      val at = endpoint(host, port)
      table.markLive(nodeAt(distance, nodes), recordFor(at), at)

    def served(distance: Int, asker: InetAddress = Wan): Int = table.atDistances(Set(distance), 1024, asker).size

  behavior.of("BystanderEnrTable")

  it should "not give a held record to others" in new Fixture:
    val at = endpoint("5.6.7.8")
    table.hold(nodeAt(256, 1), recordFor(at))
    table.held(nodeAt(256, 1)) shouldBe Some(recordFor(at))
    served(256) shouldBe 0

  it should "take a record only for the address the node is seen at" in new Fixture:
    val at = endpoint("5.6.7.8")
    val at6 = endpoint("2a00:1::1")
    val ip = Keys.ip -> ByteVector(5, 6, 7, 8)
    val ip6 = Keys.ip6 -> ByteVector.view(at6.getAddress.getAddress)
    val udp = Keys.udp -> ByteVector.fromInt(30303, 2)
    def accepts(observed: InetSocketAddress, attrs: (ByteVector, ByteVector)*): Boolean =
      val wanted = table.needsCheck(nodeAt(256, 1), record(attrs*), observed)
      table.markLive(nodeAt(256, 1), record(attrs*), observed) shouldBe wanted
      wanted

    accepts(at) shouldBe false
    accepts(at, ip) shouldBe false
    accepts(at, udp) shouldBe false
    accepts(at, ip, Keys.udp -> ByteVector.fromInt(30304, 2)) shouldBe false
    accepts(at, Keys.ip -> ByteVector(5, 6, 7, 9), udp) shouldBe false
    accepts(at, ip, udp, ip6) shouldBe false // the second address was not checked
    accepts(at6, ip, udp) shouldBe false
    table.liveCount shouldBe 0
    accepts(at, ip, udp) shouldBe true
    accepts(at6, ip6, udp) shouldBe true // the common port, as there is none of its own for IPv6

  it should "refuse special and unspecified addresses" in new Fixture:
    List("0.0.0.0", "224.0.0.1", "255.255.255.255", "192.0.2.1", "::", "ff02::1", "2001:db8::1").foreach { host =>
      withClue(host)(join(host, 256) shouldBe false)
    }

  it should "give local addresses to local askers only" in new Fixture:
    join("192.168.1.1", 256) shouldBe true
    join("127.0.0.1", 256) shouldBe true
    join("5.6.7.8", 256) shouldBe true
    served(256, Wan) shouldBe 1
    served(256, Lan) shouldBe 2
    served(256, Loopback) shouldBe 3

  it should "hold a bounded part for one IPv4 /24, at one distance and in all" in new Fixture:
    (1 to 5).count(n => join(s"5.6.7.$n", 256)) shouldBe 2
    (240 to 255).count(d => join("5.6.7.100", d, port = 30000 + d)) shouldBe 8
    join("5.6.8.1", 256) shouldBe true

  it should "hold a bounded part for one IPv6 /64, and for the /48 around it" in new Fixture:
    (1 to 5).count(n => join(s"2a00:1:1:1::$n", 256)) shouldBe 2
    (2 to 9).count(n => join(s"2a00:1:1:$n::1", 256)) shouldBe 2
    (1 to 40).count(n => join(s"2a00:1:1:${100 + n}::1", 255 - n)) shouldBe 16
    join("2a00:1:2:1::1", 256) shouldBe true

  it should "hold a bounded part for one IPv6 /24, the allocation of a provider" in new Fixture:
    (1 to 300).count(n => join(s"2a00:1:$n::1", 256)) shouldBe 50
    (1 to 300).count(n => join(s"2a00:2:$n::1", 255 - n % 100)) shouldBe 50
    join("2a01:1:1::1", 256) shouldBe true
    (1 to 60).count(n => join(s"5.6.$n.1", 256)) shouldBe 60 // IPv4 has no such block

  it should "not bound the part of the local network" in new Fixture:
    (1 to 50).count(n => join("172.17.0.2", 256, port = 30000 + n)) shouldBe 50

  it should "refuse new records when full, and take them again when old ones expire" in new Fixture(maxRecords = 3):
    (1 to 3).foreach(n => join(s"5.6.$n.1", 256) shouldBe true)
    join("5.6.4.1", 256) shouldBe false
    served(256) shouldBe 3
    clock.addAndGet(1.hour.toNanos)
    served(256) shouldBe 0
    join("5.6.4.1", 256) shouldBe true

  it should "let a node renew its record where its network is full" in new Fixture:
    val at = endpoint("5.6.7.1")
    val node = nodeAt(256, 100)
    table.markLive(node, recordFor(at), at) shouldBe true
    join("5.6.7.2", 256) shouldBe true
    table.needsCheck(node, recordFor(at), at) shouldBe false
    clock.addAndGet(30.minutes.toNanos)
    table.needsCheck(node, recordFor(at), at) shouldBe true
    table.markLive(node, recordFor(at), at) shouldBe true
    clock.addAndGet(30.minutes.toNanos)
    served(256) shouldBe 1
