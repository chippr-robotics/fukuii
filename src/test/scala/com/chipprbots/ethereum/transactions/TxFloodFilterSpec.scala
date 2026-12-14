package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.ByteString

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions
import com.chipprbots.ethereum.network.p2p.messages.WireProtocol.Disconnect
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** B-873 on the Transactions (0x02) path: the flood gate before recovery, and the reports of what the stateless filter
  * and the recovery refuse.
  */
class TxFloodFilterSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.load())
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with SecureRandomBuilder:

  private def valid(): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(1), GasAmount(21000), Some(Address(42)), 10, ByteString.empty),
      crypto.generateKeyPair(secureRandom),
      Some(0x3d)
    )

  /** Malformed on every fork: a chain id the node is not on. */
  private def wrongChain(): SignedTransaction =
    SignedTransaction(
      TransactionWithDynamicFee(
        0x7777,
        0,
        1,
        1,
        GasAmount(21000),
        Some(Address(1)),
        0,
        ByteString.empty,
        Nil
      ),
      ECDSASignature(BigInt(1), BigInt(1), BigInt(27))
    )

  private class Fixture(config: TxFloodConfig = TxFloodConfig.Default, exempt: PeerId => Boolean = _ => false):
    val ptm: TestProbe[PendingTransactionsManager.Command] = createTestProbe[PendingTransactionsManager.Command]()
    val bus: TestProbe[PeerEventBusActor.Command] = createTestProbe[PeerEventBusActor.Command]()
    val metrics = new TxPoolMetrics
    val disconnects: ListBuffer[(PeerId, Int)] = ListBuffer.empty[(PeerId, Int)]
    val now = new java.util.concurrent.atomic.AtomicLong(0L)
    val control = new TxFloodControl(config, () => now.get, _ => 0, exempt)
    val flood = new TxFloodEnforcer(control, metrics, (p, r) => disconnects.synchronized(disconnects += ((p, r))))
    val plain: ListBuffer[PeerId] = ListBuffer.empty[PeerId]
    val filter: ActorRef[SignedTransactionsFilterActor.Command] = spawn(
      SignedTransactionsFilterActor(
        ptm.ref,
        bus.ref,
        () => Timestamp.Zero,
        p => plain.synchronized(plain += p),
        () => true,
        flood = flood
      )
    )
    def send(peer: String, txs: SignedTransaction*): Unit =
      filter ! SignedTransactionsFilterActor.PeerSignedTransactions(SignedTransactions(txs), PeerId(peer))
    def disconnected: List[(PeerId, Int)] = disconnects.synchronized(disconnects.toList)

  "SignedTransactionsFilterActor with flood control" should "disconnect a peer once for a malformed transaction and recover nothing of that message" taggedAs (
    UnitTest
  ) in {
    val f = new Fixture()
    f.send("p1", wrongChain(), valid())
    f.ptm.expectNoMessage(500.millis)
    eventually(f.disconnected shouldBe List((PeerId("p1"), Disconnect.Reasons.UselessPeer)))
    f.metrics.snapshot.floodDisconnected shouldBe Map("invalid" -> 1L)
    // a second malformed message in the same window: the flag is set, no second disconnect
    f.send("p1", wrongChain())
    f.ptm.expectNoMessage(300.millis)
    f.disconnected should have size 1
  }

  it should "drop a downgraded peer's message before recovery" taggedAs (UnitTest) in {
    val f =
      new Fixture(TxFloodConfig.Default.copy(throttlePerSecond = 1, disconnectPerSecond = 100, throttleKeepPercent = 0))
    // 61 counted refusals in a 60 s window: above 1 per second
    f.flood.report(PeerId("p1"), TxFloodControl.Outcome.Counted, 61)
    f.control.isDowngraded(PeerId("p1")) shouldBe true
    f.send("p1", valid())
    f.ptm.expectNoMessage(500.millis)
    f.metrics.snapshot.floodThrottled shouldBe Map("transactions" -> 1L)
    // another peer is unaffected
    f.send("p2", valid())
    f.ptm.expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds).peerId shouldBe PeerId("p2")
  }

  it should "act on nothing in observe-only mode, and still count" taggedAs (UnitTest) in {
    val f = new Fixture(TxFloodConfig.Default.copy(observeOnly = true))
    val good = valid()
    f.send("p1", wrongChain(), good)
    val forwarded = f.ptm.expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds)
    forwarded.signedTransactions.map(_.tx) shouldBe Set(good)
    f.disconnected shouldBe empty
    f.metrics.snapshot.floodDisconnected shouldBe Map("invalid" -> 1L)
  }

  it should "leave an exempt peer alone" taggedAs (UnitTest) in {
    val f = new Fixture(exempt = _ == PeerId("trusted"))
    val good = valid()
    f.send("trusted", wrongChain(), good)
    f.ptm.expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds)
    f.disconnected shouldBe empty
  }

  it should "forget a peer's flag when the pool tells the control it disconnected, so a returning peer starts fresh" taggedAs (
    UnitTest
  ) in {
    val f = new Fixture()
    f.send("p1", wrongChain())
    eventually(f.disconnected should have size 1)
    f.control.remove(PeerId("p1"))
    // a report still in the mailbox as the peer left makes no state for it
    f.send("p1", wrongChain())
    f.ptm.expectNoMessage(300.millis)
    f.disconnected should have size 1
    f.now.set(11_000L) // past the tombstone: the returning peer starts fresh
    f.send("p1", wrongChain())
    eventually(f.disconnected should have size 2)
  }

  it should "do nothing at all when flood control is off" taggedAs (UnitTest) in {
    val f = new Fixture(TxFloodConfig.Default.copy(enabled = false))
    val good = valid()
    f.send("p1", wrongChain(), good)
    f.ptm.expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds)
    f.disconnected shouldBe empty
    f.control.trackedPeers shouldBe 0
    f.metrics.snapshot.floodCounted shouldBe 0L
    f.metrics.snapshot.floodDisconnected shouldBe empty
  }

  it should "disconnect once for a message that is both malformed and counted, and skip recovering the rest" taggedAs (
    UnitTest
  ) in {
    val f = new Fixture(TxFloodConfig.Default.copy(throttlePerSecond = 1, disconnectPerSecond = 1))
    // two stateless drops that are counted (a 1-gas tx), one malformed, one good
    val cheap = SignedTransaction(
      LegacyTransaction(0, GasPrice(1), GasAmount(1), Some(Address(1)), 0, ByteString.empty),
      ECDSASignature(BigInt(1), BigInt(1), BigInt(27))
    )
    f.send("p1", wrongChain(), cheap, valid())
    f.ptm.expectNoMessage(500.millis)
    eventually(f.disconnected should have size 1)
    f.metrics.snapshot.floodDisconnected shouldBe Map("invalid" -> 1L)
  }

  it should "count a large batch's recovery failures once, a duplicate within a chunk included" taggedAs (UnitTest) in {
    val f = new Fixture()
    val good = valid()
    // 256 transactions, 255 distinct and one of them twice: the set of a chunk holds 255, so one counts as refused
    val batch = good +: (good +: Seq.fill(254)(valid()))
    batch should have size 256
    f.send("p1", batch*)
    f.ptm.expectMessageType[PendingTransactionsManager.AnnounceTransactions](5.seconds)
    f.ptm.expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds)
    eventually(f.metrics.snapshot.floodCounted shouldBe 1L)
  }
