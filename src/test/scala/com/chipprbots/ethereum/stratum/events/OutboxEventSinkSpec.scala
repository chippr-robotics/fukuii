package com.chipprbots.ethereum.stratum.events

import java.net.InetAddress
import java.net.InetSocketAddress

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.StratumFixtures.*
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S7: the sink the connections tell their events to. `remoteAddr` only where opted in (FR-027), an IPv6
  * address in brackets; an accepted share carries its job and the job's network difficulty; a found block is a
  * `block.found` committed at once with the tracker's record, then judged canonical at depth 1.
  */
class OutboxEventSinkSpec extends AnyFlatSpec with Matchers:

  private val miner = Address("0x00000000000000000000000000000000000c0ffe")
  private val login = Login(miner, "rig1")

  private class Fixture(includeRemoteAddr: Boolean = false, shares: Boolean = true):
    val store: EphemDataSource = EphemDataSource()
    val outbox: EventOutbox =
      EventOutbox
        .open(store, "c0ffee", BigInt(63), OutboxSettings(1_000_000L, 7.days), startWriter = false)
        .toOption
        .get
    val canonical: scala.collection.mutable.Map[BigInt, ByteString] =
      scala.collection.mutable.Map.empty[BigInt, ByteString]
    val tracker = new FoundBlockTracker(
      (b, f) => outbox.appendDurable(b, f),
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt): Option[ByteString] = canonical.get(height)
        def ommersOf(hash: ByteString): Seq[ByteString] = Nil
      ,
      128
    )
    val sink = new OutboxEventSink(outbox, tracker, includeRemoteAddr, shares)
    def bodies: Vector[PoolEventBody] =
      outbox.close()
      val reopened =
        EventOutbox.open(store, "c0ffee", BigInt(63), OutboxSettings(1_000_000L, 7.days), startWriter = false)
      reopened.toOption.get.read(1L, 1000).toOption.get.events.map(e => PoolEventCodec.decode(e.json).toOption.get.body)

  private val v4 = new InetSocketAddress(InetAddress.getByName("192.0.2.7"), 40001)
  private val v6 = new InetSocketAddress(InetAddress.getByName("2001:db8::7"), 40002)

  "session.opened" should "carry no address unless opted in, and an IPv6 address in brackets" taggedAs UnitTest in {
    val off = new Fixture()
    off.sink.opened("a", Dialect.EthProxy, login, v4)
    off.bodies shouldBe Vector(PoolEventBody.SessionOpened("a", "ethproxy", miner, "rig1", SessionMode.Solo, None))
    val on = new Fixture(includeRemoteAddr = true)
    on.sink.opened("a", Dialect.EthProxy, login, v4)
    on.sink.opened("b", Dialect.EthProxy, login, v6)
    on.bodies.collect { case o: PoolEventBody.SessionOpened => o.remoteAddr } shouldBe
      Vector(Some("192.0.2.7:40001"), Some("[2001:db8:0:0:0:0:0:7]:40002"))
  }

  "A judged submit" should "be share.accepted with its job and network difficulty, or share.rejected with its reason" taggedAs UnitTest in {
    val f = new Fixture()
    val j = job(miner)
    f.sink.judged("a", login, SubmitOutcome.Share, Some(j), BigInt(4000))
    f.sink.judged("a", login, SubmitOutcome.Block, Some(j), BigInt(4000))
    f.sink.judged("a", login, SubmitOutcome.Stale, None, BigInt(0))
    f.sink.closed("a", CloseReason.Client)
    val network = j.template.block.header.difficulty.value
    f.bodies shouldBe Vector(
      PoolEventBody.ShareAccepted("a", miner, "rig1", j.id.hex, j.height, BigInt(4000), network, false),
      PoolEventBody.ShareAccepted("a", miner, "rig1", j.id.hex, j.height, BigInt(4000), network, true),
      PoolEventBody.ShareRejected("a", miner, "rig1", None, None, RejectReason.Stale),
      PoolEventBody.SessionClosed("a", CloseReason.Client)
    )
  }

  "A found block" should "be block.found, committed at once, then judged canonical at depth 1" taggedAs UnitTest in {
    val f = new Fixture()
    val j = job(miner)
    f.sink.found("a", login, j, SealedHeader)
    f.outbox.pump()
    f.outbox.nextSeq shouldBe 2L
    f.tracker.following shouldBe 1
    f.canonical(SealedHeader.number.value) = SealedHeader.hash.value
    f.tracker.onHead(SealedHeader.number.value + 1)
    val bodies = f.bodies
    bodies.head shouldBe PoolEventBody.BlockFound(
      SealedHeader.hash.value,
      SealedHeader.number.value,
      j.sealHash,
      SealedHeader.nonce,
      SealedHeader.mixHash.value,
      Address(SealedHeader.beneficiary),
      "a",
      miner,
      "rig1"
    )
    bodies(1) shouldBe
      PoolEventBody.BlockStatus(SealedHeader.hash.value, SealedHeader.number.value, BlockState.Canonical, 1L, None)
  }

  "With share events off (B-845)" should "write no share or session event, and still write and follow a found block" taggedAs UnitTest in {
    val f = new Fixture(shares = false)
    val j = job(miner)
    f.sink.opened("a", Dialect.EthProxy, login, v4)
    f.sink.judged("a", login, SubmitOutcome.Share, Some(j), BigInt(4000))
    f.sink.judged("a", login, SubmitOutcome.Stale, None, BigInt(0))
    f.sink.found("a", login, j, SealedHeader)
    f.sink.closed("a", CloseReason.Client)
    f.outbox.pump()
    f.tracker.following shouldBe 1
    f.bodies.map(_.getClass.getSimpleName) shouldBe Vector("BlockFound")
  }
