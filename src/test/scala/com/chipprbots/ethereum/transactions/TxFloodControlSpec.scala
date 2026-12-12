package com.chipprbots.ethereum.transactions

import scala.concurrent.duration.*
import scala.util.Random

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.transactions.TxFloodControl.Decision
import com.chipprbots.ethereum.transactions.TxFloodControl.Outcome

/** B-873: the per-peer flood control ([[TxFloodControl]]) and its configuration ([[TxFloodConfig]]), Nethermind's
  * `TxFloodController` as built. Time is a hand-moved clock in milliseconds and the draw is fixed, so nothing here
  * sleeps or reads the wall clock.
  */
class TxFloodControlSpec extends AnyFlatSpec with Matchers:

  private val peerA = PeerId("a")
  private val peerB = PeerId("b")
  private val peerC = PeerId("c")

  private class Clock(var now: Long = 1_000_000L):
    def apply(): Long = now
    def advance(d: FiniteDuration): Unit = now += d.toMillis

  /** A draw that cycles 0, 1, ..., bound - 1: over 99 draws it passes exactly the 11 values 0..10. */
  private def cycling(): Int => Int =
    var next = -1
    bound =>
      next += 1
      next % bound

  private val noDraw: Int => Int = bound => fail(s"drew from [0, $bound) for a peer that is not downgraded")

  private def control(
      config: TxFloodConfig = TxFloodConfig.Default,
      exempt: PeerId => Boolean = _ => false,
      random: Int => Int = cycling()
  ): (TxFloodControl, Clock) =
    val clock = new Clock
    (new TxFloodControl(config, () => clock(), random, exempt), clock)

  /** Every decision other than `None` of `n` reports of `outcome`, with the 1-based number of the report. */
  private def notable(ctl: TxFloodControl, peer: PeerId, outcome: Outcome, n: Int): List[(Int, Decision)] =
    (1 to n).iterator
      .map(i => i -> ctl.report(peer, outcome))
      .filter(_._2 != Decision.None)
      .toList

  "the flood control" should "throttle a peer at the 601st refusal of a 60 s window, once, and disconnect it at the 6001st" taggedAs UnitTest in {
    val (ctl, _) = control()
    ctl.isDowngraded(peerA) shouldBe false
    notable(ctl, peerA, Outcome.Counted, 600) shouldBe Nil // 600 / 60.0 is not above 10
    ctl.isDowngraded(peerA) shouldBe false
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.Throttled // the 601st
    ctl.isDowngraded(peerA) shouldBe true
    // the throttle is returned once; the disconnect is not above its threshold until the 6001st (6000 / 60.0 is not > 100)
    notable(ctl, peerA, Outcome.Counted, 5399) shouldBe Nil // up to the 6000th
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.DisconnectFlood // the 6001st
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.None // once per window
  }

  it should "give the same decisions, at the same report, in one stream of 6100" taggedAs UnitTest in {
    val (ctl, _) = control()
    notable(ctl, peerA, Outcome.Counted, 6100) shouldBe List(
      601 -> Decision.Throttled,
      6001 -> Decision.DisconnectFlood
    )
  }

  it should "divide by the window in seconds, so a shorter window has a lower count threshold" taggedAs UnitTest in {
    val (ctl, _) = control(TxFloodConfig.Default.copy(window = 10.seconds))
    notable(ctl, peerA, Outcome.Counted, 1001) shouldBe List(
      101 -> Decision.Throttled,
      1001 -> Decision.DisconnectFlood
    )
  }

  it should "return the stronger decision for a batch that crosses both thresholds, and the throttle for one that crosses the first" taggedAs UnitTest in {
    val (ctl, _) = control()
    ctl.report(peerA, Outcome.Counted, 600) shouldBe Decision.None
    ctl.report(peerA, Outcome.Counted, 1) shouldBe Decision.Throttled
    val (all, _) = control()
    all.report(peerA, Outcome.Counted, 6001) shouldBe Decision.DisconnectFlood
    all.isDowngraded(peerA) shouldBe true
    val (some, _) = control()
    some.report(peerA, Outcome.Counted, 601) shouldBe Decision.Throttled
    some.report(peerA, Outcome.Counted, 5399) shouldBe Decision.None // 6000 in all
    some.report(peerA, Outcome.Counted) shouldBe Decision.DisconnectFlood // the 6001st
  }

  it should "leave deferrals out of the disconnect count and never disconnect on one" taggedAs UnitTest in {
    val (ctl, _) = control()
    // 7000 deferrals count toward the throttle only
    notable(ctl, peerA, Outcome.Deferred, 7000) shouldBe List(601 -> Decision.Throttled)
    // the disconnect count is the others', from nothing: 6000 of them are not above 100 a second
    notable(ctl, peerA, Outcome.Counted, 6000) shouldBe Nil
    ctl.report(peerA, Outcome.Deferred) shouldBe Decision.None
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.DisconnectFlood
    val (batch, _) = control()
    batch.report(peerA, Outcome.Deferred, 6001) shouldBe Decision.Throttled
  }

  it should "disconnect on the first Invalid of a window only, count it for nothing, and again after the window rolls" taggedAs UnitTest in {
    val (ctl, clock) = control()
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.DisconnectInvalid
    notable(ctl, peerA, Outcome.Invalid, 1000) shouldBe Nil
    ctl.isDowngraded(peerA) shouldBe false // not counted: 1001 of them would be past the throttle
    clock.advance(60.seconds)
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.DisconnectInvalid
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.None
  }

  it should "downgrade on a BadProof at once, count it for nothing, and decide on it once" taggedAs UnitTest in {
    val (ctl, clock) = control()
    ctl.report(peerA, Outcome.BadProof) shouldBe Decision.Throttled
    ctl.isDowngraded(peerA) shouldBe true
    notable(ctl, peerA, Outcome.BadProof, 100) shouldBe Nil
    // were the 101 counted, 6000 more would pass the disconnect threshold
    notable(ctl, peerA, Outcome.Counted, 6000) shouldBe Nil
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.DisconnectFlood
    clock.advance(60.seconds)
    ctl.isDowngraded(peerA) shouldBe false
  }

  it should "count nothing for NotCounted" taggedAs UnitTest in {
    val (ctl, _) = control()
    notable(ctl, peerA, Outcome.NotCounted, 10_000) shouldBe Nil
    notable(ctl, peerA, Outcome.NotCounted, 10_000) shouldBe Nil
    ctl.isDowngraded(peerA) shouldBe false
    ctl.report(peerA, Outcome.Counted, 0) shouldBe Decision.None
    ctl.report(peerA, Outcome.Counted, -5) shouldBe Decision.None
  }

  it should "roll the window exactly at its length, clear its counts and flags, and anchor it at the next call" taggedAs UnitTest in {
    val (ctl, clock) = control()
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.None // the first charge: the window starts here
    clock.advance(59.seconds)
    ctl.report(peerA, Outcome.Counted, 600) shouldBe Decision.Throttled // the 601st of the window
    clock.advance(999.millis) // 59.999 s after first sight
    ctl.isDowngraded(peerA) shouldBe true
    ctl.report(peerA, Outcome.Counted, 5399) shouldBe Decision.None // 6000 in the window
    clock.advance(1.millis) // exactly 60 s
    ctl.isDowngraded(peerA) shouldBe false
    // a fresh window from the next call: nothing carried over
    notable(ctl, peerA, Outcome.Counted, 600) shouldBe Nil
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.Throttled
    ctl.report(peerA, Outcome.Counted, 5399) shouldBe Decision.None
    ctl.report(
      peerA,
      Outcome.Counted
    ) shouldBe Decision.DisconnectFlood // flags cleared too: the disconnect fires again
  }

  it should "start the new window at the call that rolls it, not on a boundary" taggedAs UnitTest in {
    val (ctl, clock) = control()
    ctl.report(peerA, Outcome.Counted) // window 1 starts
    clock.advance(100.seconds)
    notable(ctl, peerA, Outcome.Counted, 600) shouldBe Nil // rolls here: window 2 starts at +100 s
    clock.advance(59.seconds + 999.millis)
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.Throttled // the 601st of window 2
  }

  it should "keep 11 of every 99 messages of a downgraded peer, and every message of one that is not" taggedAs UnitTest in {
    val (ctl, _) = control(random = noDraw)
    (1 to 1000).forall(_ => ctl.allowed(peerA)) shouldBe true // no draw: the peer is not downgraded
    val (down, _) = control()
    down.report(peerA, Outcome.BadProof)
    (1 to 99).count(_ => down.allowed(peerA)) shouldBe 11
    (1 to 99).count(_ => down.allowed(peerA)) shouldBe 11
  }

  it should "keep about 11% of a downgraded peer's messages with a seeded draw" taggedAs UnitTest in {
    val seeded = new Random(42L)
    val (ctl, _) = control(random = bound => seeded.nextInt(bound))
    ctl.report(peerA, Outcome.BadProof)
    val kept = (1 to 99_000).count(_ => ctl.allowed(peerA))
    kept should ((be >= 10_400).and(be <= 11_600)) // 11 / 99 = 11,000 expected; six standard deviations is about 600
  }

  it should "round the keep percentage to the 99 values: 0 keeps none, 100 keeps all" taggedAs UnitTest in {
    val (none, _) = control(TxFloodConfig.Default.copy(throttleKeepPercent = 0))
    none.report(peerA, Outcome.BadProof)
    (1 to 99).count(_ => none.allowed(peerA)) shouldBe 0
    val (all, _) = control(TxFloodConfig.Default.copy(throttleKeepPercent = 100))
    all.report(peerA, Outcome.BadProof)
    (1 to 99).count(_ => all.allowed(peerA)) shouldBe 99
  }

  it should "count nothing for a message it drops" taggedAs UnitTest in {
    val (ctl, _) = control(TxFloodConfig.Default.copy(throttleKeepPercent = 0))
    ctl.report(peerA, Outcome.BadProof)
    (1 to 1000).count(_ => ctl.allowed(peerA)) shouldBe 0
    // a dropped message reported nothing: the count is still 0, so 6000 refusals are not above the disconnect threshold
    notable(ctl, peerA, Outcome.Counted, 6000) shouldBe Nil
  }

  it should "keep one peer's window from another's" taggedAs UnitTest in {
    val (ctl, _) = control()
    ctl.report(peerA, Outcome.Counted, 601) shouldBe Decision.Throttled
    ctl.report(peerB, Outcome.Counted, 600) shouldBe Decision.None
    ctl.isDowngraded(peerA) shouldBe true
    ctl.isDowngraded(peerB) shouldBe false
    ctl.report(peerB, Outcome.Counted) shouldBe Decision.Throttled
  }

  it should "forget a peer that is removed, which starts a fresh window if it returns" taggedAs UnitTest in {
    val (ctl, _) = control()
    ctl.report(peerA, Outcome.Counted, 601)
    ctl.report(peerB, Outcome.Counted, 601)
    ctl.trackedPeers shouldBe 2
    ctl.remove(peerA)
    ctl.trackedPeers shouldBe 1
    ctl.isDowngraded(peerA) shouldBe false
    ctl.isDowngraded(peerB) shouldBe true
    // a late report from the removed peer's mailbox makes no state for it, for a short while (W4)
    ctl.report(peerA, Outcome.Counted, 5000) shouldBe Decision.None
    ctl.trackedPeers shouldBe 1
    ctl.remove(peerC) // not tracked: nothing
    ctl.trackedPeers shouldBe 1
  }

  it should "make state only for a report that charges something, never for a question" taggedAs UnitTest in {
    val (ctl, _) = control()
    ctl.allowed(peerA) shouldBe true
    ctl.wouldDrop(peerA) shouldBe false
    ctl.isDowngraded(peerA) shouldBe false
    ctl.report(peerA, Outcome.NotCounted, 5) shouldBe Decision.None
    ctl.trackedPeers shouldBe 0
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.None
    ctl.trackedPeers shouldBe 1
  }

  it should "count exactly under two threads reporting at once" taggedAs UnitTest in {
    val (ctl, _) = control()
    val threads = (1 to 2).map { _ =>
      new Thread(() => (1 to 3000).foreach(_ => ctl.report(peerA, Outcome.Counted)))
    }
    threads.foreach(_.start())
    threads.foreach(_.join())
    // 6000 refusals in one window: throttled (past 600), not disconnected (6000 / 60 is not above 100)
    ctl.isDowngraded(peerA) shouldBe true
    ctl.report(peerA, Outcome.Counted) shouldBe Decision.DisconnectFlood // the 6001st, whichever thread made the rest
  }

  it should "forget the peer seen first when it tracks more than its bound, and not the one most recently used" taggedAs UnitTest in {
    val (ctl, _) = control(TxFloodConfig.Default.copy(maxTrackedPeers = 2))
    ctl.report(peerA, Outcome.Counted, 601)
    ctl.report(peerB, Outcome.Counted, 601)
    ctl.report(peerA, Outcome.Counted) // a is used again, but it was seen first
    ctl.report(peerC, Outcome.Counted)
    ctl.trackedPeers shouldBe 2
    ctl.isDowngraded(peerA) shouldBe false // evicted
    ctl.isDowngraded(peerB) shouldBe true
    ctl.report(peerA, Outcome.Counted, 600) shouldBe Decision.None // a fresh window
  }

  it should "leave an exempt peer alone, and track nothing for it" taggedAs UnitTest in {
    val (ctl, _) = control(exempt = _ == peerA)
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.None
    ctl.report(peerA, Outcome.BadProof) shouldBe Decision.None
    notable(ctl, peerA, Outcome.Counted, 7000) shouldBe Nil
    ctl.allowed(peerA) shouldBe true
    ctl.trackedPeers shouldBe 0
    ctl.report(peerB, Outcome.Counted, 601) shouldBe Decision.Throttled // another peer is not
    val (off, _) = control(TxFloodConfig.Default.copy(exemptTrusted = false), exempt = _ == peerA)
    off.report(peerA, Outcome.Counted, 601) shouldBe Decision.Throttled
  }

  it should "compute every decision in observe-only mode and drop nothing" taggedAs UnitTest in {
    val (ctl, _) = control(TxFloodConfig.Default.copy(observeOnly = true))
    ctl.enforcing shouldBe false
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.DisconnectInvalid
    notable(ctl, peerA, Outcome.Counted, 6100) shouldBe List(
      601 -> Decision.Throttled,
      6001 -> Decision.DisconnectFlood
    )
    ctl.isDowngraded(peerA) shouldBe true
    (1 to 99).exists(_ => ctl.wouldDrop(peerA)) shouldBe true // it would drop, and does not
    (1 to 1000).forall(_ => ctl.allowed(peerA)) shouldBe true
  }

  it should "track nothing, decide nothing and drop nothing when it is off" taggedAs UnitTest in {
    val (ctl, _) = control(TxFloodConfig.Default.copy(enabled = false), random = noDraw)
    ctl.enforcing shouldBe false
    ctl.report(peerA, Outcome.Invalid) shouldBe Decision.None
    ctl.report(peerA, Outcome.BadProof) shouldBe Decision.None
    notable(ctl, peerA, Outcome.Counted, 7000) shouldBe Nil
    ctl.allowed(peerA) shouldBe true
    ctl.trackedPeers shouldBe 0
    control()._1.enforcing shouldBe true
  }

  "the flood configuration" should "default to Nethermind's numbers, with the fukuii additions on and off as decided" taggedAs UnitTest in {
    TxFloodConfig.Default shouldBe TxFloodConfig(
      enabled = true,
      window = 60.seconds,
      throttlePerSecond = 10,
      disconnectPerSecond = 100,
      throttleKeepPercent = 11,
      maxTrackedPeers = 1024,
      exemptTrusted = true,
      observeOnly = false
    )
    TxFloodConfig(ConfigFactory.empty()) shouldBe TxFloodConfig.Default
    TxFloodConfig(ConfigFactory.parseString("flood-control {}")) shouldBe TxFloodConfig.Default
  }

  it should "read each key, and take the default of a key left out" taggedAs UnitTest in {
    val read = TxFloodConfig(
      ConfigFactory.parseString(
        """flood-control {
          |  enabled = false
          |  window = 30s
          |  throttle-per-second = 5
          |  disconnect-per-second = 50
          |  throttle-keep-percent = 20
          |  max-tracked-peers = 8
          |  exempt-trusted = false
          |  observe-only = true
          |}""".stripMargin
      )
    )
    read shouldBe TxFloodConfig(false, 30.seconds, 5, 50, 20, 8, false, true)
    TxFloodConfig(ConfigFactory.parseString("flood-control { window = 2m }")) shouldBe
      TxFloodConfig.Default.copy(window = 2.minutes)
  }

  it should "refuse a value it cannot work with, naming the key" taggedAs UnitTest in {
    def refused(body: String): String =
      intercept[IllegalArgumentException](
        TxFloodConfig(ConfigFactory.parseString(s"flood-control { $body }"))
      ).getMessage
    refused("window = 500ms") should include("flood-control.window")
    refused("throttle-per-second = 0") should include("flood-control.throttle-per-second")
    refused("disconnect-per-second = 9") should include("flood-control.disconnect-per-second")
    refused("throttle-keep-percent = 101") should include("flood-control.throttle-keep-percent")
    refused("throttle-keep-percent = -1") should include("flood-control.throttle-keep-percent")
    refused("max-tracked-peers = 0") should include("flood-control.max-tracked-peers")
  }

  it should "read the shipped defaults from the base configuration, which are the case class's defaults" taggedAs UnitTest in {
    TxFloodConfig(ConfigFactory.load().getConfig("fukuii.txPool")) shouldBe TxFloodConfig.Default
    com.chipprbots.ethereum.utils.TxPoolConfig(ConfigFactory.load().getConfig("fukuii")).floodControl shouldBe
      TxFloodConfig.Default
  }
