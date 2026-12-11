package com.chipprbots.ethereum.console

import java.net.InetAddress
import java.time.Instant

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.stratum.events.*
import com.chipprbots.ethereum.testing.Tags.*

/** The TUI's reading of the stratum service (spec 031 S8): the lists only while the Mining view wants them, at most
  * once a second, and one worker's minutes only while its detail is open; the orphan alert from the tracker's count,
  * with the count at the first poll its baseline. It reads the pool's own objects, never RPC.
  */
class StratumReaderSpec extends AnyFlatSpec with Matchers:

  private val Login = "0x00000000000000000000000000000000000c0ffe"
  private val miner = Address(Login)

  private def hash(n: Int): ByteString = ByteString(Array.fill[Byte](32)(n.toByte))

  private class Fixture:
    val clock = new TuiFixtures.TestClock(Instant.parse("2026-12-11T00:00:00Z"))
    val stats = new WorkerStats(1.hour, () => clock.millis())
    val abuse = new AbusePolicy(AbuseSettings())
    val pool = new StratumPool(StratumConfig.Defaults.copy(enabled = true), stats, abuse)
    var want: StratumWant = StratumWant.Counters
    val reader = new StratumReader(pool, () => want, clock)
    val rig: (Address, String) = stats.opened(miner, "rig1").get
    stats.judged(rig, SubmitOutcome.Share, BigInt(4_000_000_000L))
    abuse.register(InetAddress.getByName("192.0.2.10"), () => Some(miner), _ => (), "0a" * 16): Unit

    // a tracker on a chain the test writes: a height's canonical hash
    val canonical: mutable.Map[BigInt, ByteString] = mutable.Map.empty
    val outbox: EventOutbox =
      EventOutbox.open(EphemDataSource(), "c0ffee", BigInt(63), OutboxSettings(1_000_000L, 7.days)).toOption.get
    val tracker = new FoundBlockTracker(
      (body, found) => outbox.appendDurable(body, found),
      new FoundBlockTracker.Chain:
        def canonicalHash(height: BigInt): Option[ByteString] = canonical.get(height)
        def ommersOf(h: ByteString) = Nil
      ,
      128
    )
    pool.attach(outbox, tracker)

    def found(height: Int, n: Int): Unit =
      val h = hash(n)
      Await.result(
        tracker.found(
          PoolEventBody
            .BlockFound(h, BigInt(height), h, ByteString(Array.fill[Byte](8)(1)), h, miner, "s1", miner, "rig1"),
          1L
        ),
        10.seconds
      ): Unit

  "The stratum reader" should "read the counters alone while the Mining view is not on screen" taggedAs UnitTest in {
    val f = new Fixture()
    f.found(100, 1)
    val s = f.reader().get
    s.listsRead shouldBe false
    s.workers shouldBe empty
    s.sessionsOpen shouldBe empty
    s.found shouldBe empty
    s.workerMinutes shouldBe None
    s.points should have size 1
    // the Overview's row still has the last block found, read without the tracker's lock
    s.lastFound.map(_.height) shouldBe Some(100L)
  }

  it should "read the workers, the sessions, the bans and the found blocks while the view wants them" taggedAs UnitTest in {
    val f = new Fixture()
    f.found(100, 1)
    f.want = StratumWant.Lists
    val s = f.reader().get
    s.listsRead shouldBe true
    s.workers.map(_.key) shouldBe Vector(s"$Login/rig1")
    s.workerCount shouldBe 1
    s.sessionsOpen.map(_.id) shouldBe Vector("0a" * 16)
    s.sessionsOpen.head.login shouldBe Some(Login)
    s.found.map(_.height) shouldBe Vector(100L)
    // the list view leaves a worker's minutes unread
    s.workerMinutes shouldBe None
  }

  it should "read the lists at most once a second, re-read them after it, and drop them on Counters" taggedAs UnitTest in {
    val f = new Fixture()
    f.want = StratumWant.Lists
    f.reader().get.workerCount shouldBe 1
    f.stats.opened(miner, "rig2")
    f.clock.advanceMillis(500)
    f.reader().get.workerCount shouldBe 1 // the copy of half a second ago
    f.clock.advanceMillis(500)
    f.reader().get.workerCount shouldBe 2 // a second on: read again
    f.want = StratumWant.Counters
    f.reader().get.listsRead shouldBe false
    // back on the view: read at once, not the copy from before
    f.stats.opened(miner, "rig3")
    f.want = StratumWant.Lists
    f.reader().get.workerCount shouldBe 3
  }

  it should "read one worker's minutes while its detail is open, under the same once-a-second gate" taggedAs UnitTest in {
    val f = new Fixture()
    f.want = StratumWant.Lists
    f.reader().get.workerMinutes shouldBe None
    // what is wanted changed: read at once, though under a second has passed
    f.want = StratumWant.Worker(Login, "rig1")
    val s = f.reader().get
    s.workerMinutes.map(_._1) shouldBe Some(s"$Login/rig1")
    s.workerMinutes.map(_._2.last) shouldBe Some(BigInt(4_000_000_000L))
    // half a second on, the same worker: the copy, though another share was credited
    f.stats.judged(f.rig, SubmitOutcome.Share, BigInt(1_000_000_000L))
    f.clock.advanceMillis(500)
    f.reader().get.workerMinutes.map(_._2.last) shouldBe Some(BigInt(4_000_000_000L))
    // a second on: read again
    f.clock.advanceMillis(500)
    f.reader().get.workerMinutes.map(_._2.last) shouldBe Some(BigInt(5_000_000_000L))
    // a login that is no address reads no minutes
    f.want = StratumWant.Worker("not-an-address", "rig1")
    f.reader().get.workerMinutes shouldBe None
  }

  it should "read only the minutes, not the lists, when the detail moves to another worker" taggedAs UnitTest in {
    val f = new Fixture()
    val rig2 = f.stats.opened(miner, "rig2").get
    f.stats.judged(rig2, SubmitOutcome.Share, BigInt(2_000_000_000L))
    f.want = StratumWant.Worker(Login, "rig1")
    f.reader().get.workerCount shouldBe 2
    f.stats.opened(miner, "rig3")
    f.clock.advanceMillis(200)
    f.want = StratumWant.Worker(Login, "rig2")
    val s = f.reader().get
    s.workerMinutes.map(_._1) shouldBe Some(s"$Login/rig2")
    s.workerMinutes.map(_._2.last) shouldBe Some(BigInt(2_000_000_000L))
    s.workerCount shouldBe 2 // the lists' copy of 200 ms ago
    // closing the detail reads the lists at once
    f.want = StratumWant.Lists
    f.reader().get.workerCount shouldBe 3
  }

  it should "read the lists again when the clock stepped back" taggedAs UnitTest in {
    val f = new Fixture()
    f.want = StratumWant.Lists
    f.reader().get.workerCount shouldBe 1
    f.stats.opened(miner, "rig2")
    f.clock.advanceMillis(-2_000)
    f.reader().get.workerCount shouldBe 2
    StratumReader.expired(Instant.EPOCH, Instant.EPOCH.plusMillis(999)) shouldBe false
    StratumReader.expired(Instant.EPOCH, Instant.EPOCH.plusMillis(1_000)) shouldBe true
    StratumReader.expired(Instant.EPOCH, Instant.EPOCH.minusMillis(1)) shouldBe true
  }

  it should "raise an orphan seen while it watched, for ten minutes, and none from before its first poll" taggedAs UnitTest in {
    val f = new Fixture()
    // orphaned before the dashboard's first poll: the baseline
    f.found(100, 1)
    f.canonical(BigInt(100)) = hash(9)
    f.tracker.onHead(BigInt(101))
    f.tracker.orphaned._1 shouldBe 1L
    f.reader().get.orphans shouldBe empty
    // orphaned while it watches
    f.found(200, 2)
    f.canonical(BigInt(200)) = hash(8)
    f.tracker.onHead(BigInt(201))
    val s = f.reader().get
    s.orphans.map(o => (o.height, o.count)) shouldBe Vector((200L, 1))
    // two between polls: one entry, the last block, and how many
    f.found(300, 3)
    f.found(301, 4)
    f.canonical(BigInt(300)) = hash(7)
    f.canonical(BigInt(301)) = hash(6)
    f.tracker.onHead(BigInt(302))
    f.reader().get.orphans.map(o => (o.height, o.count)) shouldBe Vector((200L, 1), (301L, 2))
    f.clock.advance(601)
    f.reader().get.orphans shouldBe empty
  }

  it should "keep a point every five seconds, for ten minutes" taggedAs UnitTest in {
    val f = new Fixture()
    (0 until 200).foreach { _ =>
      f.reader(): Unit
      f.clock.advance(5)
    }
    val s = f.reader().get
    s.covered(StratumSample.Window).getSeconds should be >= 595L
    s.points.size should be <= 123
  }
