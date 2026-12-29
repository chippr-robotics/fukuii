package com.chipprbots.ethereum.forkbanner

import java.time.Duration
import java.time.Instant

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.ForkActivation

import ForkBannerFixtures.*

/** The crossing condition (spec 036 FR-001, FR-002, FR-004, FR-005; US1, US2; edge cases). */
class ForkCrossingDetectorSpec extends AnyFlatSpec with Matchers:

  private val T0 = 1_800_000_000L
  private val window = Duration.ofMinutes(5)
  private def byTime(name: String, at: Long) = ScheduledFork(name, ForkActivation.AtTimestamp(at))
  private def byBlock(name: String, at: Int) = ScheduledFork(name, ForkActivation.AtBlock(BigInt(at)))

  /** 40 blocks 12 s apart from T0; the wall clock reads each block's own time plus `lag` seconds. */
  private val blocks = chain(40, i => T0 + 12L * i)
  private val parents = parentsIn(blocks)
  private def clockAt(i: Int, lag: Long = 2) = Instant.ofEpochSecond(blocks(i).unixTimestamp.toLong + lag)

  /** Feeds blocks `from` to `to` as canonical heads, each at its own time plus `lag`, and collects what was found. */
  private def follow(d: ForkCrossingDetector, from: Int, to: Int, lag: Long = 2): Seq[Detection] =
    (from to to).flatMap(i => d.onCanonical(blocks(i), parents, clockAt(i, lag)))

  "The detector" should "find a timestamp fork at the first block at or after its activation, live (US1.1)" taggedAs (
    UnitTest
  ) in {
    val d = new ForkCrossingDetector(Seq(byTime("Amsterdam", T0 + 12 * 20 - 5)), window)
    d.startFrom(blocks(10))
    follow(d, 11, 39) shouldBe Seq(Detection.Live(Seq(byTime("Amsterdam", T0 + 12 * 20 - 5)), blocks(20), blocks(19)))
  }

  it should "find a block-number fork at its activation block (US1.2), and a timestamp one on ETC alike (US1.3)" taggedAs (
    UnitTest
  ) in {
    val wasp = byBlock("Wasp", 15)
    val stinger = byTime("Stinger", T0 + 12 * 25)
    val d = new ForkCrossingDetector(Seq(wasp, stinger), window)
    d.startFrom(blocks(5))
    follow(d, 6, 39) shouldBe Seq(
      Detection.Live(Seq(wasp), blocks(15), blocks(14)),
      Detection.Live(Seq(stinger), blocks(25), blocks(24))
    )
  }

  it should "report a fork once in a process, whatever follows (US1.4, US2.4)" taggedAs UnitTest in {
    val d = new ForkCrossingDetector(Seq(byBlock("Wasp", 15)), window)
    d.startFrom(blocks(5))
    follow(d, 6, 20).size shouldBe 1
    // a reorganisation back below the boundary and forward across it again
    follow(d, 10, 25) shouldBe Nil
    d.pending shouldBe Nil
  }

  it should "give forks sharing an activation one detection (US1.6)" taggedAs UnitTest in {
    val osaka = byTime("Osaka", T0 + 12 * 30)
    val bpo1 = byTime("BPO1", T0 + 12 * 30)
    val d = new ForkCrossingDetector(Seq(osaka, bpo1), window)
    d.startFrom(blocks(0))
    follow(d, 1, 39) shouldBe Seq(Detection.Live(Seq(osaka, bpo1), blocks(30), blocks(29)))
  }

  it should "never report a fork active at the head it starts from (US2.3), or one at genesis" taggedAs UnitTest in {
    val d =
      new ForkCrossingDetector(Seq(byBlock("Homestead", 3), byBlock("Frontier", 0), byTime("Shanghai", 0)), window)
    d.startFrom(blocks(10))
    d.pending shouldBe Nil
    follow(d, 11, 39) shouldBe Nil
  }

  it should "write an ordinary line, never a banner, for a crossing far behind the clock (US2.1)" taggedAs UnitTest in {
    val wasp = byBlock("Wasp", 15)
    val d = new ForkCrossingDetector(Seq(wasp), window)
    d.startFrom(blocks(0))
    // a sync: every block imported a day after it was made
    follow(d, 1, 39, lag = 86400) shouldBe Seq(Detection.CaughtUp(Seq(wasp), blocks(15), Some(blocks(15))))
  }

  it should "write an ordinary line when the node reaches the head just after the fork, past the window (US2.2)" taggedAs (
    UnitTest
  ) in {
    val wasp = byBlock("Wasp", 15)
    val d = new ForkCrossingDetector(Seq(wasp), window)
    d.startFrom(blocks(10))
    // the node was down: it imports 11..39 at once, 400 s after block 39, so block 15 is 688 s old
    val now = clockAt(39, lag = 400)
    (11 to 39).flatMap(i => d.onCanonical(blocks(i), parents, now)) shouldBe
      Seq(Detection.CaughtUp(Seq(wasp), blocks(15), Some(blocks(15))))
  }

  it should "find the crossing block it was not shown, as an Engine API fork choice or a reorganisation adopts it" taggedAs (
    UnitTest
  ) in {
    val amsterdam = byTime("Amsterdam", T0 + 12 * 20)
    val d = new ForkCrossingDetector(Seq(amsterdam), window)
    d.startFrom(blocks(18))
    // the head jumps from 18 to 23: only 23 is published
    d.onCanonical(blocks(23), parents, clockAt(23)) shouldBe Seq(Detection.Live(Seq(amsterdam), blocks(20), blocks(19)))
  }

  it should "not look further back than its walk, and then call the crossing caught up" taggedAs UnitTest in {
    val wasp = byBlock("Wasp", 5)
    val d = new ForkCrossingDetector(Seq(wasp), window, maxWalk = 3)
    d.startFrom(blocks(0))
    d.onCanonical(blocks(30), parents, clockAt(30)) shouldBe Seq(Detection.CaughtUp(Seq(wasp), blocks(30), None))
  }

  it should "suppress, never invent, a banner when the clock is skewed (edge case: clock skew)" taggedAs UnitTest in {
    val wasp = byBlock("Wasp", 15)
    val d = new ForkCrossingDetector(Seq(wasp), window)
    d.startFrom(blocks(0))
    // the local clock is an hour behind the chain
    follow(d, 1, 39, lag = -3600) shouldBe Seq(Detection.CaughtUp(Seq(wasp), blocks(15), Some(blocks(15))))
    // and a block that crosses nothing never yields anything, live or not
    val none = new ForkCrossingDetector(Seq(byBlock("Later", 1000)), window)
    none.startFrom(blocks(0))
    follow(none, 1, 39) shouldBe Nil
  }

  it should "cost one comparison per pending fork on a block that crosses nothing (SC-006)" taggedAs UnitTest in {
    var reads = 0
    val counting: com.chipprbots.ethereum.domain.BlockHeader => Option[com.chipprbots.ethereum.domain.BlockHeader] =
      h =>
        reads += 1
        parents(h)
    val d = new ForkCrossingDetector(Seq(byBlock("Wasp", 30)), window)
    d.startFrom(blocks(0))
    (1 to 29).foreach(i => d.onCanonical(blocks(i), counting, clockAt(i)))
    reads shouldBe 0
  }

  "ScheduledFork.of" should "leave out placeholders and unscheduled forks on the shipped chains" taggedAs UnitTest in {
    for name <- Seq("etc", "mordor", "eth", "sepolia") do
      val forks = ScheduledFork.of(chainConfig(name))
      forks
        .map(_.activation)
        .collect { case ForkActivation.AtBlock(n) => n }
        .foreach(
          _ should be < ScheduledFork.NotScheduledFrom
        )
    ScheduledFork.of(chainConfig("etc")).map(_.name) should not contain "London"
    (ScheduledFork.of(chainConfig("sepolia")).map(_.name) should contain).allOf("Prague", "Osaka")
  }
