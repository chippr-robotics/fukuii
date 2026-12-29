package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import com.chipprbots.scalanet.discovery.crypto.PrivateKey
import com.chipprbots.scalanet.discovery.crypto.SigAlg
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Content
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.v4
import org.bouncycastle.util.encoders.Hex as BCHex
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scodec.Codec
import scodec.bits.ByteVector

import com.chipprbots.ethereum.network.discovery.codecs.RLPCodecs
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.*

/** B-701: the local ENR `eth` entry follows the head. Deterministic: the refresh is driven by calling
  * `refreshForkIdEntry` directly with a mutable head, no timers.
  */
class ForkIdEnrRefreshSpec extends AnyWordSpec with Matchers:

  private val etcConf = blockchains.blockchains("etc")
  private val etcGenesis =
    ByteString(BCHex.decode("d4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3"))

  private given sigalg: SigAlg = new Secp256k1SigAlg()
  private given enrCodec: Codec[Content] = RLPCodecs.codecFromRLPCodec(using RLPCodecs.enrContentRLPCodec)

  private val (pub, privateKey: PrivateKey) = sigalg.newKeyPair
  private val ethKey = EthereumNodeRecord.Keys.key("eth")

  private val head = new AtomicReference[BigInt](BigInt(1000))
  private val tag = new ForkIdTag(() => etcGenesis, () => 0L, etcConf, () => head.get, () => 0L)

  /** Records what the v4 service was asked to set; changes only when the value differs, like the real one. */
  private class StubV4 extends v4.DiscoveryService:
    var current: Option[ByteVector] = None
    var changes = 0
    override def updateLocalAttrs(attrs: (ByteVector, ByteVector)*): IO[Boolean] = IO {
      val v = attrs.find(_._1 == ethKey).map(_._2)
      if v == current then false
      else
        current = v
        changes += 1
        true
    }
    override def getNode(nodeId: ENode.Id): IO[Option[ENode]] = IO.pure(None)
    override def getNodes: IO[Set[ENode]] = IO.pure(Set.empty)
    override def getRecord(nodeId: ENode.Id): IO[Option[EthereumNodeRecord]] = IO.none
    override def addNode(node: ENode) = IO.unit
    override def removeNode(nodeId: ENode.Id) = IO.unit
    override def updateExternalAddress(ip: InetAddress) = IO.unit
    override def getLocalNode: IO[ENode] = IO.raiseError(new UnsupportedOperationException)
    override def getClosestNodes(target: ENode.Id): IO[Seq[ENode]] = IO.pure(Nil)
    override def getRandomNodes: IO[Set[ENode]] = IO.pure(Set.empty)

  private def initialV5(): AtomicReference[EthereumNodeRecord] =
    val node = ENode(pub, ENode.Address(InetAddress.getLoopbackAddress, 30303, 30303))
    new AtomicReference(EthereumNodeRecord.fromNode(node, privateKey, seq = 1, tag.toAttr.toSeq*).require)

  "refreshForkIdEntry" must {

    "push a new eth entry and bump the v5 seq when the fork id changes" taggedAs (UnitTest, NetworkTest) in {
      head.set(BigInt(1000))
      val v4s = new StubV4
      val v5 = initialV5()
      val before = tag.toAttr.get._2
      v5.get.content.attrs(ethKey) shouldBe before
      // Seed the stub as the v4 service starts: with the entry already advertised.
      v4s.current = Some(before)

      head.set(BigInt(20000000)) // past the ETC block forks
      val after = tag.toAttr.get._2
      after should not be before

      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      v4s.current shouldBe Some(after)
      v5.get.content.seq shouldBe 2L
      v5.get.content.attrs(ethKey) shouldBe after
      EthereumNodeRecord.validateSignature(v5.get, pub).require shouldBe true
    }

    "not bump any sequence while the fork id is unchanged" taggedAs (UnitTest, NetworkTest) in {
      head.set(BigInt(20000000))
      val v4s = new StubV4
      val v5 = initialV5()
      v4s.current = tag.toAttr.map(_._2)
      val enr0 = v5.get

      head.set(BigInt(20000001)) // head advances, same fork id
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe false
      v4s.changes shouldBe 0
      v5.get shouldBe enr0
    }

    "bump the seq on each fork-id change, from a wall-clock seed (B-708)" taggedAs (UnitTest, NetworkTest) in {
      head.set(BigInt(1000))
      val node = ENode(pub, ENode.Address(InetAddress.getLoopbackAddress, 30303, 30303))
      val seed = System.currentTimeMillis()
      val v5 = new AtomicReference(
        EthereumNodeRecord.fromNode(node, privateKey, seq = seed, tag.toAttr.toSeq*).require
      )
      val v4s = new StubV4
      v4s.current = tag.toAttr.map(_._2)

      head.set(BigInt(15000000)) // past some ETC block forks
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      val seq1 = v5.get.content.seq
      head.set(BigInt(20000000)) // past more
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      val seq2 = v5.get.content.seq
      seq1 shouldBe seed + 1
      seq2 shouldBe seed + 2
    }

    "follow a reorg back across a fork: the entry returns, the seq still only rises (B-710)" taggedAs (
      UnitTest,
      NetworkTest
    ) in {
      head.set(BigInt(1000))
      val v4s = new StubV4
      val v5 = initialV5()
      val before = tag.toAttr.get._2
      v4s.current = Some(before)
      val seq0 = v5.get.content.seq

      head.set(BigInt(20000000)) // import past the forks
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      val after = v4s.current.get
      after should not be before
      v5.get.content.seq shouldBe seq0 + 1

      head.set(BigInt(1000)) // reorg to a branch that never crossed them
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      v4s.current shouldBe Some(before)
      v5.get.content.attrs(ethKey) shouldBe before
      v5.get.content.seq shouldBe seq0 + 2
      EthereumNodeRecord.validateSignature(v5.get, pub).require shouldBe true

      // and back over the forks again: a new record each time, never a repeat of an older seq
      head.set(BigInt(20000000))
      DiscoveryServiceBuilder.refreshForkIdEntry(tag, Some(v4s), v5, privateKey).unsafeRunSync() shouldBe true
      v4s.current shouldBe Some(after)
      v5.get.content.seq shouldBe seq0 + 3
    }

    "keep the v5 ENR's other attributes" taggedAs (UnitTest, NetworkTest) in {
      head.set(BigInt(1000))
      val v5 = initialV5()
      val keysBefore = v5.get.content.attrs.keySet
      head.set(BigInt(20000000))
      DiscoveryServiceBuilder.updateV5Enr(v5, privateKey, tag.toAttr.get) shouldBe true
      v5.get.content.attrs.keySet shouldBe keysBefore
      v5.get.content.seq shouldBe 2L
      EthereumNodeRecord.validateSignature(v5.get, pub).require shouldBe true
    }

    "survive a failing tick, warn once, and recover on the next" taggedAs (UnitTest, NetworkTest) in {
      head.set(BigInt(20000000))
      val v5 = initialV5()
      val failing = new java.util.concurrent.atomic.AtomicBoolean(false)
      var calls = 0
      val flaky = new StubV4:
        override def updateLocalAttrs(attrs: (ByteVector, ByteVector)*): IO[Boolean] =
          calls += 1
          if calls <= 2 then IO.raiseError(new RuntimeException("boom")) else super.updateLocalAttrs(attrs*)
      def tick = DiscoveryServiceBuilder.safeRefresh(tag, Some(flaky), v5, privateKey, failing).unsafeRunSync()

      tick shouldBe false
      failing.get shouldBe true // first failure: WARN, state recorded
      tick shouldBe false // repeat failure: DEBUG
      failing.get shouldBe true
      tick shouldBe true // recovered
      failing.get shouldBe false
      flaky.current shouldBe tag.toAttr.map(_._2)
    }
  }
