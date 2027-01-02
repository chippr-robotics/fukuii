package com.chipprbots.ethereum.nodebuilder

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EscalationHandler.Outcome
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.testing.Tags.*

/** B-1341: a node behind a consensus client that stood still for a while, for a reason that says nothing against its
  * state (a virtual machine that was paused, a laptop asleep, one block that takes very long), keeps its state; and one
  * whose state is damaged, or that gets nowhere, gives it up all the same.
  *
  * What the node does not do yet stands in `pendingUntilFixed`: such a test fails when it begins to pass, and the
  * wrapper is then taken off. The others hold today and are to hold after it. The design:
  * `specs/018-storage-engine-consolidation/b1341-long-pause-impact.md`.
  */
class LongPauseEscalationSpec extends AnyFlatSpec with Matchers with CatchUpNodeFixture:

  private val TwentyMinutes = 100L // slots
  private val ThirtyHours = 9000L // slots: more blocks than state.recovery.max-catch-up (8192)

  private def basic = new Started(StateConfig.Mode.Basic)

  /** `slots` refused fork choices, with no block imported. */
  private def standsStill(node: Started, slots: Int): Unit = (1 to slots).foreach(_ => node.slot())

  /** Regular sync has peers again, and imports. */
  private def imports(node: Started, slots: Int): Unit = (1 to slots).foreach { i =>
    node.imported(i * 20)
    node.slot()
  }

  // ---- a pause ----

  "A node that followed its consensus client" should "keep its state over a pause of 20 minutes" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.followed()
      node.away(TwentyMinutes)
      node.missed(TwentyMinutes.toInt)
      // its peers hung up: it finds others first
      standsStill(node, 40)
      imports(node, 20)
      node.handed shouldBe empty
    }

  it should "keep its state over a pause of 30 hours, longer than max-catch-up covers" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.followed()
      node.away(ThirtyHours)
      node.missed(ThirtyHours.toInt)
      standsStill(node, 40)
      imports(node, 20)
      node.handed shouldBe empty
    }

  "A node with blocks missing" should "begin the count again after a pause of 20 minutes (B-1341)" taggedAs
    (UnitTest, ConsensusTest) in pendingUntilFixed {
      val node = basic
      standsStill(node, 30)
      node.away(TwentyMinutes)
      node.missed(TwentyMinutes.toInt)
      standsStill(node, 40)
      imports(node, 20)
      node.handed shouldBe empty
    }

  it should "begin the count again after a pause of 30 hours (B-1341)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in pendingUntilFixed {
    val node = basic
    standsStill(node, 30)
    node.away(ThirtyHours)
    node.missed(ThirtyHours.toInt)
    standsStill(node, 40)
    imports(node, 20)
    node.handed shouldBe empty
  }

  // a consensus client may name a head several times in a slot: the 64 slots are what keeps those from adding up, and
  // a pause is no part of them
  it should "not take a pause for a part of the 64 slots (B-1341)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in pendingUntilFixed {
    val node = basic
    node.slot()
    node.away(TwentyMinutes)
    (1 to 70).foreach(_ => node.namedAgain(Slot / 4))
    node.handed shouldBe empty
  }

  it should "keep its state over several pauses, each before it got anywhere (B-1341)" taggedAs
    (UnitTest, ConsensusTest) in pendingUntilFixed {
      val node = basic
      (1 to 5).foreach { _ =>
        standsStill(node, 20)
        node.away(TwentyMinutes)
      }
      imports(node, 20)
      node.handed shouldBe empty
    }

  it should "keep its state when it is started again during the pause" taggedAs (UnitTest, ConsensusTest) in {
    val before = basic
    standsStill(before, 40)
    before.handed shouldBe empty
    val after = new Started(StateConfig.Mode.Basic, opened = Some(before.disk))
    after.anchored shouldBe true
    after.missed(TwentyMinutes.toInt)
    standsStill(after, 40)
    imports(after, 20)
    after.handed shouldBe empty
  }

  // ---- one block ----

  "A node that executes one block for 15 minutes" should "keep its state (B-1341)" taggedAs
    (UnitTest, ConsensusTest) in pendingUntilFixed {
      val node = basic
      node.whileABlockExecutes(standsStill(node, 75))
      imports(node, 5)
      node.handed shouldBe empty
    }

  // ---- between the verdict and the clear ----

  "A verdict to give the state up" should "not be acted on once the node follows its consensus client again (B-1341)" taggedAs
    (UnitTest, ConsensusTest) in pendingUntilFixed {
      val node = basic
      standsStill(node, 65)
      node.handed should have size 1
      // the sync controller comes to it later: it was busy, or the process was paused in between
      node.followed()
      node.stateEscalationPort.get.decide(node.handed.head, node.now) should not be a[Outcome.Escalate]
    }

  it should "not be carried out once the node follows again, though it was decided (B-1341)" taggedAs
    (UnitTest, ConsensusTest) in pendingUntilFixed {
      val node = basic
      standsStill(node, 65)
      val port = node.stateEscalationPort.get
      port.decide(node.handed.head, node.now) match
        case Outcome.Escalate(record, givenUpFor, _) =>
          // the clear waits for a recovery and for the locks of the state, behind a block that is being committed
          node.followed()
          port.clear(record, givenUpFor) shouldBe false
          node.anchored shouldBe true
        case other => fail(s"not decided: $other")
    }

  // ---- what is to be given up all the same ----

  "A node whose state is damaged" should "give it up after 64 refusals and 64 slots" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.damaged()
      standsStill(node, 63)
      node.handed shouldBe empty
      standsStill(node, 2)
      node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
      node.stateEscalationPort.get.decide(node.handed.head, node.now) shouldBe a[Outcome.Escalate]
    }

  it should "give it up no later for a pause, or for pauses again and again" taggedAs (UnitTest, ConsensusTest) in {
    val node = basic
    node.damaged()
    standsStill(node, 10)
    node.away(TwentyMinutes)
    standsStill(node, 55)
    node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)

    val often = basic
    often.damaged()
    (1 to 7).foreach { _ =>
      standsStill(often, 10)
      often.away(TwentyMinutes)
    }
    often.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
  }

  it should "give it up though a block is executed meanwhile" taggedAs (UnitTest, ConsensusTest) in {
    val node = basic
    // the block is taken up before the damage is found
    node.whileABlockExecutes {
      node.damaged()
      standsStill(node, 65)
    }
    node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
  }

  "A node that gets nowhere" should "give its state up after a pause, 64 refusals and 64 slots after it" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.followed()
      node.away(TwentyMinutes)
      node.missed(TwentyMinutes.toInt)
      standsStill(node, 65)
      node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
    }

  // the bound of every excuse: four times the 64 refusals, whatever they were excused for
  it should "give its state up in the end, though it is paused again and again" taggedAs (UnitTest, ConsensusTest) in {
    val node = basic
    (1 to 13).foreach { _ =>
      standsStill(node, 20)
      node.away(TwentyMinutes)
    }
    node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
  }

  it should "give its state up in the end, though one block never ends" taggedAs (UnitTest, ConsensusTest) in {
    val node = basic
    node.whileABlockExecutes(standsStill(node, 257))
    node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
  }
