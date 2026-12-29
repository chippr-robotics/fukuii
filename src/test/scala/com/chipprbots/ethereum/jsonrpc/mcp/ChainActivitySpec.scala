package com.chipprbots.ethereum.jsonrpc.mcp

import java.time.Duration
import java.time.Instant

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.ephemery.ManualClock
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.testing.Tags.*

/** The record of reorganisations and of the head's advance (B-1279). */
class ChainActivitySpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers:

  private def block(n: Int, branch: String): Block =
    Block(
      Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(n), extraData = ByteString(branch)),
      BlockBody.empty
    )

  "ChainActivity" should {
    "record what a reorganisation took off the chain, and nothing for a block that extends it" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      val activity = new ChainActivity
      activity.imported(NewBlockImported(block(10, "a")), toldAtMost = 3)
      activity.snapshot.reorgs shouldBe empty
      val old = Seq(block(11, "a"), block(12, "a"))
      activity.imported(NewBlockImported(block(11, "b"), removed = old), toldAtMost = 3)
      val seen = activity.snapshot.reorgs.head
      (seen.depth, seen.atLeast, seen.firstRemoved, seen.oldNumber, seen.newNumber, seen.wentBack) shouldBe
        (2, false, 11, 12, 11, false)
      seen.oldHash shouldBe McpNodeReads.hex(old.last.header.hash.value)
      // import tells of no more than `toldAtMost`: the depth is then the least it was
      activity.imported(
        NewBlockImported(block(9, "a"), removed = old :+ block(13, "a"), madeCanonical = false),
        toldAtMost = 3
      )
      val s = activity.snapshot
      (s.reorgs.head.atLeast, s.reorgs.head.wentBack, s.reorgCount, s.deepest) shouldBe (true, true, 2, 3)
    }

    "keep a bounded number of them, and count all" taggedAs (UnitTest, RPCTest) in {
      val activity = new ChainActivity
      (1 to 200).foreach(n => activity.imported(NewBlockImported(block(n, "b"), removed = Seq(block(n, "a"))), 1000))
      activity.snapshot.reorgs.size shouldBe ChainActivity.MaxReorgs
      activity.snapshot.reorgs.head.newNumber shouldBe 200
      activity.snapshot.reorgCount shouldBe 200
    }

    "measure the head's advance over each window it has seen" taggedAs (UnitTest, RPCTest) in {
      val start = Instant.parse("2026-12-29T00:00:00Z")
      val clock = new ManualClock(start)
      val activity = new ChainActivity(clock)
      activity.sampled(100)
      activity.snapshot.blocksPerMinute(1.minute) shouldBe None
      // 30 blocks in each of ten minutes, then a minute without one
      (1 to 60).foreach { n =>
        clock.advance(Duration.ofSeconds(10))
        activity.sampled(100 + n * 5)
      }
      (1 to 6).foreach { _ =>
        clock.advance(Duration.ofSeconds(10))
        activity.sampled(400)
      }
      activity.snapshot.blocksPerMinute(1.minute) shouldBe Some((0.0, Duration.ofMinutes(1)))
      activity.snapshot.blocksPerMinute(1.hour).map(_._1.round) shouldBe Some(27)
      (1 to 1000).foreach(_ => activity.sampled(400))
      activity.snapshot.heads.size shouldBe ChainActivity.MaxHeads
    }

    "be written by its observer, which outlives a read that fails" taggedAs (UnitTest, RPCTest) in {
      val activity = new ChainActivity
      val reads = new java.util.concurrent.atomic.AtomicInteger
      def best(): BigInt = if reads.incrementAndGet() == 1 then throw new IllegalStateException("closed") else 7
      val observer = testKit.spawn(ChainActivityObserver(activity, () => best(), 1000))
      observer ! ChainActivityObserver.Sample
      observer ! ChainActivityObserver.Sample
      observer ! NewBlockImported(block(2, "b"), removed = Seq(block(2, "a")))
      eventually {
        activity.snapshot.reorgCount shouldBe 1
        activity.snapshot.heads.map(_.number).distinct shouldBe Vector(BigInt(7))
      }
    }
  }
