package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.*

/** The record that both protocols give to others, and what goes into it. */
class LocalRecordSpec extends AnyFlatSpec with Matchers:

  private given sigalg: SigAlg = new Secp256k1SigAlg
  private given Codec[Content] = RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  private val (publicKey, privateKey) = sigalg.newKeyPair
  private val EthKey = Keys.key("eth")
  private val TcpPort = 30303

  private def ip(host: String): InetAddress = InetAddress.getByName(host)
  private def at(host: String, port: Int = 30303): InetSocketAddress = new InetSocketAddress(ip(host), port)
  private def entry(value: Int) = Some(EthKey -> ByteVector.fromInt(value))

  private val NoAddress = LocalEndpoints()
  private val Public = LocalEndpoints(v4 = Some(at("81.2.69.1")))

  private class Fixture(start: Long = 1000L):
    val clock = new AtomicLong(start)
    val record = new LocalRecord(privateKey, TcpPort, entry(1), NoAddress, () => clock.get)
    def seq: Long = record.seq
    def attrs: Map[ByteVector, ByteVector] = record.current.content.attrs.toMap

  behavior.of("LocalRecord")

  it should "name no address while none is known, only the TCP port" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.attrs.keySet shouldBe Set(Keys.id, Keys.secp256k1, Keys.tcp, EthKey)
    f.record.pingAddress shouldBe ENode.Address(ip("0.0.0.0"), 0, Some(TcpPort))
    EthereumNodeRecord.validateSignature(f.record.current, publicKey).require shouldBe true
  }

  it should "name an address of each kind, with the port others see" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.record.update(
      entry(1),
      LocalEndpoints(Some(at("81.2.69.1", 40001)), Some(at("2a01:db8::1", 40002)))
    ) shouldBe true
    f.attrs(Keys.ip) shouldBe ByteVector(81, 2, 69, 1)
    f.attrs(Keys.udp).toInt(signed = false) shouldBe 40001
    f.attrs(Keys.ip6).size shouldBe 16
    f.attrs(Keys.udp6).toInt(signed = false) shouldBe 40002
    f.attrs(Keys.tcp).toInt(signed = false) shouldBe TcpPort
    f.record.pingAddress.udpPort shouldBe 40001
    f.record.pingAddress.tcpPort shouldBe Some(TcpPort)
  }

  it should "get a higher number with every change, and none without one" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture(start = 1000L)
    f.seq shouldBe 1000L
    f.record.update(entry(1), NoAddress) shouldBe false
    f.seq shouldBe 1000L
    // In the same millisecond, and after the clock was set back.
    f.record.update(entry(2), NoAddress) shouldBe true
    f.seq shouldBe 1001L
    f.clock.set(500L)
    f.record.update(entry(2), Public) shouldBe true
    f.seq shouldBe 1002L
    f.clock.set(5000L)
    f.record.update(entry(2), NoAddress) shouldBe true
    f.seq shouldBe 5000L
    f.attrs should not contain key(Keys.ip)
    EthereumNodeRecord.validateSignature(f.record.current, publicKey).require shouldBe true
  }

  it should "have a higher number after a restart than before it" taggedAs (UnitTest, NetworkTest) in {
    val before = new Fixture(start = 1000L)
    (2 to 20).foreach { n =>
      before.clock.addAndGet(15000L)
      before.record.update(entry(n), NoAddress) shouldBe true
    }
    new Fixture(start = before.clock.get + 1).seq should be > before.seq
  }

  // ---- Which address ------------------------------------------------------

  behavior.of("LocalEndpoints.choose")

  private def choose(
      configured: Option[String] = None,
      ofServer: List[String] = Nil,
      voted: LocalEndpoints = NoAddress,
      onLan: List[String] = Nil
  ): List[InetSocketAddress] =
    LocalEndpoints.choose(configured.map(ip), ofServer.map(ip), 30303, voted, onLan.map(ip)).toList

  private val voted = LocalEndpoints(Some(at("81.9.9.9", 41000)), Some(at("2a01:db8::9", 42000)))

  it should "take what is configured, and nothing else" taggedAs (UnitTest, NetworkTest) in {
    choose(Some("81.2.69.1"), List("82.1.1.1"), voted) shouldBe List(at("81.2.69.1"))
    // Also a local one: the operator knows the network.
    choose(Some("172.17.0.3"), List("82.1.1.1"), voted) shouldBe List(at("172.17.0.3"))
    choose(Some("2a01:db8::1"), List("82.1.1.1"), voted) shouldBe List(at("2a01:db8::1"))
  }

  it should "never name the unspecified address" taggedAs (UnitTest, NetworkTest) in {
    choose(Some("0.0.0.0")) shouldBe empty
    choose(Some("0.0.0.0"), voted = voted) shouldBe voted.toList
    choose(ofServer = List("0.0.0.0", "::", "127.0.0.1", "::1")) shouldBe empty
  }

  it should "take a public address of the server before what others say, for each kind on its own" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    choose(ofServer = List("81.2.69.1", "::"), voted = voted) shouldBe List(at("81.2.69.1"), at("2a01:db8::9", 42000))
  }

  it should "take a private address of the server only if no public one is known" taggedAs (UnitTest, NetworkTest) in {
    choose(ofServer = List("192.168.1.5", "::")) shouldBe List(at("192.168.1.5"))
    choose(ofServer = List("192.168.1.5"), voted = voted) shouldBe voted.toList
    choose(ofServer = List("192.168.1.5"), voted = voted.copy(v4 = None)) shouldBe voted.v6.toList
    choose(ofServer = List("::"), onLan = List("172.18.0.3")) shouldBe List(at("172.18.0.3"))
    choose(ofServer = List("192.168.1.5"), onLan = List("172.18.0.3")) shouldBe List(at("192.168.1.5"))
    choose(onLan = List("172.18.0.3"), voted = voted) shouldBe voted.toList
    choose(ofServer = List("81.2.69.1"), onLan = List("172.18.0.3")) shouldBe List(at("81.2.69.1"))
  }

  it should "lead to these ports in the record, as docs/runbooks/peering.md says" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val us = "81.2.69.1"
    val inside = List("::", "::")
    val mapped = LocalEndpoints(v4 = Some(at(us, 41000)))
    // Whom the server knows, what others see, and the address and UDP port in the record. The TCP port is always ours.
    val cases = List(
      ("no NAT", List("::", us), NoAddress, Some((us, 30303))),
      ("1:1 NAT or a forwarded port, which others see", inside, LocalEndpoints(v4 = Some(at(us))), Some((us, 30303))),
      ("UPnP", List(us, "::"), NoAddress, Some((us, 30303))),
      ("mapped to another port", inside, mapped, Some((us, 41000))),
      ("mapped to another port, address detected", List(us, "::"), mapped, Some((us, 41000))),
      ("another address detected", List("81.3.3.3", "::"), mapped, Some(("81.3.3.3", 30303))),
      ("symmetric NAT", inside, NoAddress, None),
      ("symmetric NAT, address detected", List(us, "::"), NoAddress, Some((us, 30303)))
    )
    cases.foreach { case (title, ofServer, seen, expected) =>
      withClue(s"$title: ") {
        val f = new Fixture
        f.record.update(entry(1), LocalEndpoints.choose(None, ofServer.map(ip), 30303, seen, Nil))
        def port(key: ByteVector) = f.attrs.get(key).map(_.toInt(signed = false))
        f.attrs.get(Keys.ip) shouldBe expected.map(e => ByteVector(ip(e._1).getAddress))
        port(Keys.udp) shouldBe expected.map(_._2)
        port(Keys.tcp) shouldBe Some(TcpPort)
      }
    }
  }

  it should "leave out a configured name that has no address, and take the next one" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val unknown = "[no-address" // no lookup for this one
    LocalEndpoints.resolve(List(unknown, "81.2.69.1", "81.3.3.3")) shouldBe Some(ip("81.2.69.1"))
    LocalEndpoints.resolve(List(unknown)) shouldBe None
    LocalEndpoints.resolve(Nil) shouldBe None
  }

  // ---- Keeping it current -------------------------------------------------

  behavior.of("The refresh of the record")

  private class Refreshed(chain: String):
    val head = new AtomicLong(0L)
    val headTime = new AtomicLong(0L)
    val isUnreadable = new AtomicBoolean(false)
    val announced = new AtomicInteger(0)
    var endpoints: LocalEndpoints = NoAddress
    private val genesis = ByteString(Array.fill[Byte](32)(7))
    private val tag = new ForkIdTag(
      () => genesis,
      () => 0L,
      blockchains.blockchains(chain),
      () => if isUnreadable.get then throw new IllegalStateException("closed") else BigInt(head.get),
      () => headTime.get
    )
    val record = new LocalRecord(privateKey, TcpPort, tag.toAttr, endpoints, () => 1000L)
    val refresh: IO[Boolean] = DiscoveryServiceBuilder.refresher(
      record,
      Some(tag),
      IO(endpoints),
      IO(announced.incrementAndGet()).void
    )
    def refreshed(): Boolean = refresh.unsafeRunSync()
    def eth: ByteVector = record.current.content.attrs(EthKey)

  it should "follow the head over a fork at a block, and back" taggedAs (UnitTest, NetworkTest) in {
    val f = new Refreshed("etc")
    val before = f.eth
    f.refreshed() shouldBe false
    f.head.set(1L) // the same fork
    f.refreshed() shouldBe false
    f.head.set(20_000_000L)
    f.refreshed() shouldBe true
    f.eth should not be before
    f.record.seq shouldBe 1001L
    f.head.set(1L)
    f.refreshed() shouldBe true
    f.eth shouldBe before
    f.record.seq shouldBe 1002L
    f.announced.get shouldBe 2
  }

  it should "follow the head over a fork at a time" taggedAs (UnitTest, NetworkTest) in {
    val f = new Refreshed("sepolia")
    f.head.set(10_000_000L)
    f.headTime.set(1760427359L) // a second before Osaka
    f.refreshed() shouldBe true
    val before = f.eth
    f.headTime.set(1760427360L)
    f.refreshed() shouldBe true
    f.eth should not be before
    f.record.seq shouldBe 1002L
  }

  it should "follow the address, and tell others only of a change" taggedAs (UnitTest, NetworkTest) in {
    val f = new Refreshed("etc")
    f.endpoints = Public
    f.refreshed() shouldBe true
    f.refreshed() shouldBe false
    f.record.pingAddress.ip shouldBe ip("81.2.69.1")
    f.announced.get shouldBe 1
  }

  it should "keep the fork id if the head cannot be read, and follow the address all the same" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Refreshed("etc")
    val before = f.eth
    f.isUnreadable.set(true)
    f.refreshed() shouldBe false
    f.endpoints = Public
    f.refreshed() shouldBe true
    f.eth shouldBe before
    f.isUnreadable.set(false)
    f.head.set(20_000_000L)
    f.refreshed() shouldBe true
    f.eth should not be before
  }

  it should "go on after one that failed, and end with the node" taggedAs (UnitTest, NetworkTest) in {
    val runs = new AtomicInteger(0)
    val refresh = IO(runs.incrementAndGet()).flatMap(n => IO.raiseWhen(n == 1)(new IllegalStateException).as(false))
    val program = DiscoveryServiceBuilder.keepCurrent(refresh, 15.seconds).surround(IO.sleep(46.seconds)) >>
      IO.sleep(1.hour)
    TestControl.executeEmbed(program).unsafeRunSync()
    runs.get shouldBe 3
  }
