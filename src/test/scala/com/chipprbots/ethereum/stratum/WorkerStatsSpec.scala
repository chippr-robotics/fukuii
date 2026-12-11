package com.chipprbots.ethereum.stratum

import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S6 (T060): worker statistics per (login, worker) on a manual clock: the counts, the hashrate estimate (Σ
  * accepted difficulty over 10 minutes ÷ the window), the drop `stats-retention` after the last session closes, and the
  * bounds on client-chosen worker names. Also the opt-in per-login series and their cap.
  */
class WorkerStatsSpec extends AnyFlatSpec with Matchers:

  private val alice = Address("0x00000000000000000000000000000000000c0ffe")
  private val bob = Address("0x000000000000000000000000000000000000beef")

  private class Fixture(retention: FiniteDuration = 1.hour, maxEntries: Int = 1000, perLogin: Int = 1024):
    // on a minute's start, as the estimate's buckets are
    val clock = new AtomicLong(60_000L * 20_000_000L)
    val stats = new WorkerStats(retention, () => clock.get(), maxEntries, perLogin)
    def advance(d: FiniteDuration): Unit = clock.addAndGet(d.toMillis): Unit

  "A worker" should "be counted per (login, worker), with its sessions and its submits by outcome" taggedAs UnitTest in {
    val f = new Fixture()
    val rig1 = f.stats.opened(alice, "rig1").get
    val rig1b = f.stats.opened(alice, "rig1").get
    val rig2 = f.stats.opened(alice, "rig2").get
    val other = f.stats.opened(bob, "rig1").get
    rig1 shouldBe rig1b
    f.stats.judged(rig1, SubmitOutcome.Share, BigInt(4000))
    f.stats.judged(rig1b, SubmitOutcome.Block, BigInt(4000))
    f.stats.judged(rig1, SubmitOutcome.Stale, BigInt(0))
    f.stats.judged(rig1, SubmitOutcome.Invalid, BigInt(0))
    f.stats.judged(rig1, SubmitOutcome.LowDifficulty, BigInt(0))
    f.stats.judged(rig1, SubmitOutcome.Duplicate, BigInt(0))
    f.stats.judged(rig2, SubmitOutcome.Sibling, BigInt(8000))
    f.stats.judged(other, SubmitOutcome.Busy, BigInt(0))
    val byWorker = f.stats.of(alice).map(w => w.worker -> w).toMap
    byWorker("rig1").sessions shouldBe 2
    (byWorker("rig1").accepted, byWorker("rig1").stale, byWorker("rig1").invalid) shouldBe (2, 1, 3)
    byWorker("rig1").shareDifficulty shouldBe BigInt(4000)
    byWorker("rig1").lastShareAt shouldBe Some(f.clock.get())
    (byWorker("rig2").accepted, byWorker("rig2").shareDifficulty) shouldBe (1, BigInt(8000))
    // a busy answer is no share: not counted, and no last share
    f.stats.of(bob).map(w => (w.accepted, w.invalid, w.lastShareAt)) shouldBe Seq((0L, 0L, None))
  }

  "The hashrate estimate" should "be the accepted difficulty of the last 10 minutes over the window" taggedAs UnitTest in {
    val f = new Fixture()
    val rig = f.stats.opened(alice, "rig").get
    // 60 shares of 1e9, one every 10 s: 6e10 over 600 s = 1e8 H/s
    (0 until 60).foreach { i =>
      if i > 0 then f.advance(10.seconds)
      f.stats.judged(rig, SubmitOutcome.Share, BigInt(1_000_000_000L))
    }
    f.stats.of(alice).head.hashrateEstimate shouldBe BigInt(100_000_000L)
    // rejected work is not credited
    f.stats.judged(rig, SubmitOutcome.Invalid, BigInt(0))
    f.stats.of(alice).head.hashrateEstimate shouldBe BigInt(100_000_000L)
    // the first five minutes' shares leave the window
    f.advance(5.minutes)
    f.stats.of(alice).head.hashrateEstimate shouldBe BigInt(50_000_000L)
    f.advance(10.minutes)
    f.stats.of(alice).head.hashrateEstimate shouldBe BigInt(0)
  }

  "An entry" should "be dropped stats-retention after its last session closes, and kept while one is open" taggedAs UnitTest in {
    val f = new Fixture(retention = 1.hour)
    val a = f.stats.opened(alice, "rig").get
    val b = f.stats.opened(alice, "rig").get
    f.stats.closed(a)
    f.advance(2.hours)
    f.stats.size shouldBe 1 // b is open
    f.stats.closed(b)
    f.advance(1.hour - 1.milli)
    f.stats.of(alice).map(_.sessions) shouldBe Seq(0)
    f.advance(1.milli)
    f.stats.size shouldBe 0
  }

  it should "keep its counts when a session opens again within retention" taggedAs UnitTest in {
    val f = new Fixture()
    val a = f.stats.opened(alice, "rig").get
    f.stats.judged(a, SubmitOutcome.Share, BigInt(10))
    f.stats.closed(a)
    f.advance(30.minutes)
    f.stats.opened(alice, "rig")
    f.advance(2.hours)
    f.stats.of(alice).map(w => (w.sessions, w.accepted)) shouldBe Seq((1, 1L))
  }

  "Worker names" should "be bounded per login: past the bound a login's workers are counted as 'other'" taggedAs UnitTest in {
    val f = new Fixture(perLogin = 2)
    f.stats.opened(alice, "a").map(_._2) shouldBe Some("a")
    f.stats.opened(alice, "b").map(_._2) shouldBe Some("b")
    f.stats.opened(alice, "c").map(_._2) shouldBe Some(WorkerStats.Other)
    f.stats.opened(alice, "d").map(_._2) shouldBe Some(WorkerStats.Other)
    f.stats.of(alice).map(_.worker) shouldBe Seq("a", "b", WorkerStats.Other)
  }

  "The table" should "make room by forgetting a closed entry, and count no new worker when every entry is open" taggedAs UnitTest in {
    val f = new Fixture(maxEntries = 2)
    val a = f.stats.opened(alice, "a").get
    f.stats.opened(alice, "b")
    f.stats.opened(bob, "c") shouldBe None
    f.stats.closed(a)
    f.stats.opened(bob, "c").map(_._1) shouldBe Some(bob)
    f.stats.snapshot.map(_.worker) shouldBe Seq("c", "b")
  }

  it should "forget the first closed entry first, and give a login its worker slots back as its entries go" taggedAs UnitTest in {
    val f = new Fixture(maxEntries = 3, perLogin = 2, retention = 1.hour)
    val a = f.stats.opened(alice, "a").get
    val b = f.stats.opened(alice, "b").get
    val c = f.stats.opened(bob, "c").get
    // closed in the order b, a, c
    f.stats.closed(b)
    f.advance(1.minute)
    f.stats.closed(a)
    f.advance(1.minute)
    f.stats.closed(c)
    // room for one: b, the first closed, goes
    f.stats.opened(bob, "d").map(_._2) shouldBe Some("d")
    f.stats.snapshot.map(_.worker) shouldBe Seq("c", "d", "a") // bob's address sorts first
    // alice holds one entry now: a new worker of hers has its own slot (a is forgotten for it), not `other`
    f.stats.opened(alice, "e").map(_._2) shouldBe Some("e")
    f.stats.of(alice).map(_.worker) shouldBe Seq("e")
    // c expires at its retention, d (open) stays
    f.advance(1.hour)
    f.stats.snapshot.map(_.worker) shouldBe Seq("d", "e")
  }

  "The per-login series" should "be off by default, and label at most max-logins logins, the rest 'other'" taggedAs UnitTest in {
    val loginA = "0x00000000000000000000000000000000000a11ce"
    val loginB = "0x0000000000000000000000000000000000000b0b"
    val loginC = "0x0000000000000000000000000000000000000ccc"
    val off = PerLoginMetrics.Off
    off.judged(loginA, SubmitOutcome.Share, BigInt(1))
    StratumMetrics.loginShareCount(loginA, "accepted") shouldBe 0.0

    val metrics = new PerLoginMetrics(enabled = true, maxLogins = 1)
    val otherBefore = StratumMetrics.loginShareCount(PerLoginMetrics.Other, "accepted")
    // a login with no accepted share takes no slot
    metrics.judged(loginC, SubmitOutcome.Invalid, BigInt(0))
    metrics.judged(loginA, SubmitOutcome.Share, BigInt(5))
    metrics.judged(loginB, SubmitOutcome.Share, BigInt(5))
    metrics.judged(loginA, SubmitOutcome.Stale, BigInt(0))
    StratumMetrics.loginShareCount(loginA, "accepted") shouldBe 1.0
    StratumMetrics.loginShareCount(loginA, "stale") shouldBe 1.0
    StratumMetrics.loginShareCount(loginB, "accepted") shouldBe 0.0
    StratumMetrics.loginShareCount(loginC, "invalid") shouldBe 0.0
    StratumMetrics.loginShareCount(PerLoginMetrics.Other, "accepted") shouldBe otherBefore + 1.0
  }

  "A worker's minutes" should "be the difficulty credited each minute of the window, oldest first (S8)" taggedAs UnitTest in {
    val f = new Fixture()
    val rig = f.stats.opened(alice, "rig").get
    f.stats.judged(rig, SubmitOutcome.Share, BigInt(5))
    f.advance(2.minutes)
    f.stats.judged(rig, SubmitOutcome.Share, BigInt(7))
    f.stats.judged(rig, SubmitOutcome.Share, BigInt(1))
    val minutes = f.stats.minutes(alice, "rig")
    minutes should have size 10
    minutes.takeRight(3) shouldBe Vector(BigInt(5), BigInt(0), BigInt(8))
    minutes.dropRight(3).forall(_ == 0) shouldBe true
    f.stats.minutes(alice, "other") shouldBe empty
    f.stats.minutes(bob, "rig") shouldBe empty
  }
