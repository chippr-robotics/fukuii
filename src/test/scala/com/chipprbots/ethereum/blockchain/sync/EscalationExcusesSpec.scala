package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.ledger.StateRecovery.Outcome
import com.chipprbots.ethereum.testing.Tags.*

/** What excuses a refused fork choice, and what ends the excuses (B-1341). Through the node: `LongPauseEscalationSpec`.
  */
class EscalationExcusesSpec extends AnyFlatSpec with Matchers:

  private val Slot = EscalationWatch.SlotMillis
  private def hash(mark: Int): ByteString = ByteString(Array.fill[Byte](32)(mark.toByte))
  private def block(number: Int): BlockRef = BlockRef(hash(number), number, hash(0))

  private class Rig(atMost: Int = 256):
    var clock = 0L
    var anchor: Option[BlockRef] = Some(block(1))
    var atWork: Set[Long] = Set.empty
    val requests: mutable.ArrayBuffer[EscalationWatch.Request] = mutable.ArrayBuffer.empty
    val warned: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
    val told: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
    val watch = new EscalationWatch(
      new EscalationTrigger(64, 64 * Slot),
      () => clock,
      _ => (),
      (_, _) => (),
      requests += _,
      firstExecutions = () => atWork,
      anchor = () => anchor,
      atMost = atMost,
      info = told += _,
      warn = warned += _
    )
    def refused(times: Int, outcome: Outcome = Outcome.MissingBody(block(9))): Unit = (1 to times).foreach { _ =>
      clock += Slot
      watch.ended(outcome, "abcd", watch.currentRun)
    }

  "A refusal for a block that is to come" should "not count while a block is executed, whichever one of several" taggedAs UnitTest in {
    val rig = new Rig
    rig.atWork = Set(1, 2)
    rig.refused(40)
    rig.atWork = Set(2, 3)
    rig.refused(40)
    rig.atWork = Set(3)
    rig.refused(40)
    rig.requests shouldBe empty
    // the first refusal counted; the block ends with nothing gained, and 63 more make the 64
    rig.atWork = Set.empty
    rig.refused(63)
    rig.requests shouldBe empty
    rig.refused(1)
    rig.requests should have size 1
  }

  it should "count when a new block is at work at each" taggedAs UnitTest in {
    val rig = new Rig
    (1 to 65).foreach { i =>
      rig.atWork = Set(i.toLong)
      rig.refused(1)
    }
    rig.requests should have size 1
  }

  it should "begin the count again after a pause, also where a branch was not adopted before it" taggedAs UnitTest in {
    val rig = new Rig
    rig.refused(1, Outcome.NotAdopted("the head moved meanwhile"))
    rig.refused(40)
    rig.clock += 100 * Slot
    rig.refused(63)
    rig.requests shouldBe empty
    rig.told should have size 1
    rig.told.head should include("20 min")
  }

  it should "stand through nine quiet slots: no pause, and two of them count" taggedAs UnitTest in {
    val rig = new Rig
    rig.refused(40)
    rig.clock += 8 * Slot
    rig.refused(23)
    rig.requests shouldBe empty
    rig.refused(1)
    rig.requests should have size 1
  }

  "A fault of the state" should "end every excuse, whoever met it, until the head moves" taggedAs UnitTest in {
    Seq[Rig => Unit](
      _.refused(1, Outcome.LocalFault("a corrupt record")),
      _.watch.refusedForAFault("abcd", "the records are corrupt"),
      _.watch.stateFaultMet("a node is not stored")
    ).foreach { met =>
      val rig = new Rig
      rig.atWork = Set(1)
      met(rig)
      rig.refused(32)
      rig.clock += 100 * Slot
      rig.refused(30)
      rig.requests shouldBe empty
      rig.refused(3)
      rig.requests should not be empty
      rig.requests.head.seen.map(seen => (seen.toCome, seen.lastResort)) shouldBe Some((false, false))

      rig.requests.clear()
      rig.watch.headSet(2)
      rig.refused(32)
      rig.clock += 100 * Slot
      rig.refused(63)
      withClue("the head moved: ")(rig.requests shouldBe empty)
    }
  }

  "The last resort" should "need its refusals and its slots, and be as far off as the setting says" taggedAs UnitTest in {
    val rig = new Rig(atMost = 100)
    rig.atWork = Set(1)
    rig.refused(100)
    rig.requests shouldBe empty
    rig.refused(1)
    rig.requests.map(_.seen.map(_.lastResort)).toList shouldBe List(Some(true))
    rig.requests.head.why should include("101 fork choices")
  }

  // 180000 slots in milliseconds are more than an Int holds: with the refusals reached, only the slots are wanting
  it should "not come early for a setting whose slots do not fit an Int" taggedAs UnitTest in {
    val atMost = 180000
    val rig = new Rig(atMost)
    rig.atWork = Set(1)
    (1 to atMost + 10).foreach { _ =>
      rig.clock += Slot / 4
      rig.watch.ended(Outcome.MissingBody(block(9)), "abcd", rig.watch.currentRun)
    }
    rig.requests shouldBe empty
    rig.refused(3 * atMost / 4)
    rig.requests should not be empty
    rig.requests.head.seen.map(_.lastResort) shouldBe Some(true)
  }

  "A fork choice that shares a recovery" should "be heard, so that a long one that ends with nothing is no pause" taggedAs UnitTest in {
    val rig = new Rig
    (1 to 64).foreach { _ =>
      // the recovery takes 12 slots, and the consensus client names a head in each
      (1 to 12).foreach { _ =>
        rig.clock += Slot
        rig.watch.forkChoiceCame()
      }
      rig.requests shouldBe empty
      rig.watch.ended(Outcome.NotAdopted("a branch"), "abcd", rig.watch.currentRun)
    }
    rig.told shouldBe empty
    rig.requests should have size 1
  }

  it should "not have the time of an excused refusal counted" taggedAs UnitTest in {
    val rig = new Rig
    def slot(): Unit =
      rig.clock += Slot
      rig.watch.forkChoiceCame()
      rig.watch.ended(Outcome.MissingBody(block(9)), "abcd", rig.watch.currentRun)
    rig.atWork = Set(1)
    (1 to 100).foreach(_ => slot())
    rig.atWork = Set.empty
    // four in a slot: 64 refusals are soon there, and the slots of the block at work are no part of the 64
    (1 to 200).foreach { _ =>
      rig.clock += Slot / 4
      rig.watch.ended(Outcome.MissingBody(block(9)), "abcd", rig.watch.currentRun)
    }
    rig.requests shouldBe empty
  }

  "A verdict" should "stand, or not, by what it was given on" taggedAs UnitTest in {
    def verdictOn(outcome: Outcome, times: Int): (Rig, EscalationWatch.Request) =
      val rig = new Rig
      rig.refused(times, outcome)
      (rig, rig.requests.head)

    val (rises, toCome) = verdictOn(Outcome.MissingBody(block(9)), 65)
    rises.watch.noLongerStands(toCome) shouldBe None
    rises.atWork = Set(7)
    rises.watch.noLongerStands(toCome).get should include("is being executed")
    rises.atWork = Set.empty
    // by import, and no fork choice says so
    rises.anchor = Some(block(2))
    rises.watch.noLongerStands(toCome).get should include("the head has moved")

    Seq(Outcome.LocalFault("a corrupt record") -> 65, Outcome.TooLong("9000 blocks") -> 1).foreach { (outcome, times) =>
      val (rig, request) = verdictOn(outcome, times)
      rig.anchor = Some(block(2))
      rig.atWork = Set(7)
      withClue(s"$outcome: ")(rig.watch.noLongerStands(request) shouldBe None)
      rig.watch.headSet(2)
      withClue(s"$outcome: ")(rig.watch.noLongerStands(request).get should include("was followed"))
    }
  }

  it should "always stand where it is about a branch, on proof of work" taggedAs UnitTest in {
    val rig = new Rig
    val first = com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch(5, hash(5))
    rig.watch.branchUnreachable(EscalationWatch.Branch(first, () => Iterator(first)), "[5-90]", "too deep")
    val request = rig.requests.head
    // the lighter head rises, and the run ends with it
    rig.anchor = Some(block(2))
    rig.atWork = Set(7)
    rig.watch.headMovedByWeight() shouldBe true
    rig.watch.noLongerStands(request) shouldBe None
    rig.watch.noLongerStands(request.copy(seen = Some(EscalationWatch.Seen(0, None, true, false)))) shouldBe None
  }

  "The operator" should "be told while the node waits" taggedAs UnitTest in {
    val rig = new Rig
    rig.refused(33)
    rig.warned should have size 2
    rig.warned.last should include("32 refused fork choices")
    val working = new Rig
    working.atWork = Set(1)
    working.refused(51)
    working.warned should have size 2
    working.warned.last should include("50 refused fork choices")
  }

  "A refusal" should "be counted again when the head goes by an escalation that was made" taggedAs UnitTest in {
    val rig = new Rig
    rig.refused(65)
    rig.requests.map(_.kind).toList shouldBe List(EscalationKind.LocalFault)
    rig.watch.stateCleared()
    rig.refused(64)
    rig.requests should have size 1
  }
