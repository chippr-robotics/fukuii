package com.chipprbots.ethereum.jsonrpc

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.testing.Tags.*

/** B-597: the reason of a refusal is said at INFO, once a period for each kind of refusal, so that none hides another.
  */
class StateReadSayOftenSpec extends AnyFlatSpec with Matchers:

  private val prune = new StateUnavailable("the state of block 12 (ab12cd34ef) is not held: the disk holds 99")
  private val moved = new StateUnavailable("the state of block 12 is not held: there is no state anchor")
  private val busy = new StateUnavailable("not available right now. Ask again shortly", askAgain = true)

  "The INFO line of a refusal" should "be said once a period for each kind, and not hide another kind" taggedAs UnitTest in {
    val said = new SayOften(everyMillis = 1000L, maxKinds = 64)
    def now(fault: com.chipprbots.ethereum.db.storage.pathstate.StateFault, at: Long) =
      said.now(SayOften.kindOf(fault), at)
    now(busy, 0L) shouldBe true
    // many that ask again in the same second: said no more
    (1 to 50).foreach(i => now(busy, i.toLong) shouldBe false)
    // a prune and an anchor that moved are two kinds, though both are not-held refusals that do not ask again
    now(prune, 10L) shouldBe true
    now(moved, 11L) shouldBe true
    now(prune, 12L) shouldBe false
    // the same prune of another block is the same kind: its numbers are taken out
    now(new StateUnavailable("the state of block 77 (ffeedd0011) is not held: the disk holds 123"), 13L) shouldBe false
    // a period later each is said again
    now(prune, 1010L) shouldBe true
    now(busy, 1000L) shouldBe true
    now(
      new StaleStateViewException(
        BlockRef(org.apache.pekko.util.ByteString(1), 1, org.apache.pekko.util.ByteString(2)),
        0L,
        2L,
        "moved"
      ),
      5L
    ) shouldBe true
  }

  it should "not grow its table without bound: kinds past the limit share one" taggedAs UnitTest in {
    val said = new SayOften(everyMillis = 1000L, maxKinds = 2)
    said.now("a", 0L) shouldBe true
    said.now("b", 0L) shouldBe true
    said.now("c", 0L) shouldBe true
    said.now("d", 1L) shouldBe false
    said.now("a", 1L) shouldBe false
  }
