package com.chipprbots.ethereum.nodebuilder

import scala.util.Try

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EscalationHandler.Outcome
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
import com.chipprbots.ethereum.db.storage.pathstate.StateClearWithdrawn
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.db.storage.pathstate.StateEscalation
import com.chipprbots.ethereum.ledger.BlocksAtWork
import com.chipprbots.ethereum.testing.Tags.*

/** B-1341: a node behind a consensus client that stood still for a while, for a reason that says nothing against its
  * state (a virtual machine that was paused, a laptop asleep, one block that takes very long), keeps its state; and one
  * whose state is damaged, or that gets nowhere, gives it up all the same.
  *
  * The design: `specs/018-storage-engine-consolidation/b1341-long-pause-impact.md`. What excuses a refusal, one by one:
  * `EscalationExcusesSpec`.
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

  "A node with blocks missing" should "begin the count again after a pause of 20 minutes" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 30)
      node.away(TwentyMinutes)
      node.missed(TwentyMinutes.toInt)
      standsStill(node, 40)
      imports(node, 20)
      node.handed shouldBe empty
    }

  it should "begin the count again after a pause of 30 hours" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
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
  it should "not take a pause for a part of the 64 slots" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val node = basic
    node.slot()
    node.away(TwentyMinutes)
    (1 to 70).foreach(_ => node.namedAgain(Slot / 4))
    node.handed shouldBe empty
  }

  it should "keep its state over several pauses, each before it got anywhere" taggedAs
    (UnitTest, ConsensusTest) in {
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

  it should "be away only when no fork choice comes, whatever becomes of those that do" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 40)
      (1 to 12).foreach(_ => node.namesAnUnknownHead())
      standsStill(node, 24)
      node.handed should have size 1
    }

  // ---- one block ----

  "A node that executes one block for 15 minutes" should "keep its state" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.whileABlockExecutes(standsStill(node, 75))
      imports(node, 5)
      node.handed shouldBe empty
    }

  // ---- between the verdict and the clear ----

  "A verdict to give the state up" should "not be acted on once the node follows its consensus client again" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 65)
      node.handed should have size 1
      // the sync controller comes to it later: it was busy, or the process was paused in between
      node.followed()
      node.stateEscalationPort.get.decide(node.handed.head, node.now) should not be a[Outcome.Escalate]
    }

  it should "not be carried out once the node follows again, though it was decided" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 65)
      val port = node.stateEscalationPort.get
      port.decide(node.handed.head, node.now) match
        case Outcome.Escalate(record, givenUpFor, _) =>
          // the clear waits for a recovery and for the locks of the state, behind a block that is being committed
          node.followed()
          a[StateClearWithdrawn] should be thrownBy port.clear(record, givenUpFor)
          node.anchored shouldBe true
        case other => fail(s"not decided: $other")
    }

  it should "not be carried out when the node follows again while the clear waits for the state's lock" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 65)
      @volatile var ended: Option[Try[Boolean]] = None
      val clears = new Thread(() => ended = Some(Try(node.clearAsDecided())))
      clears.setDaemon(true)
      node.pathState.lock.locked("a test's commit") {
        clears.start()
        val until = System.nanoTime() + 60_000_000_000L
        while node.pathState.lock.waiting == 0 && System.nanoTime() < until do Thread.onSpinWait()
        node.pathState.lock.waiting shouldBe 1
        node.watch.headSet(1)
      }
      clears.join(60000)
      ended.get.failed.get shouldBe a[StateClearWithdrawn]
      node.anchored shouldBe true
      // neither the lock nor the verdicts after it are held: a state that is then found damaged goes at the usual time
      node.pathState.lock.waiting shouldBe 0
      node.damaged()
      standsStill(node, 65)
      node.clearAsDecided() shouldBe true
      node.anchored shouldBe false
    }

  it should "wait for a block that is executed for the first time, and be asked for again at once after it" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 65)
      node.stateEscalationPort.get.decide(node.handed.last, node.now) shouldBe a[Outcome.Escalate]
      node.whileABlockExecutes {
        node.stateEscalationPort.get.decide(node.handed.last, node.now) shouldBe Outcome.Repeated
        node.anchored shouldBe true
      }
      node.slot()
      node.clearAsDecided() shouldBe true
      node.anchored shouldBe false
    }

  it should "be held to what it was given for, when another was decided before its clear began" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      val port = node.stateEscalationPort.get
      def decided(): (StateEscalation, Option[GivenUpBranch]) =
        port.decide(node.handed.last, node.now) match
          case Outcome.Escalate(record, givenUpFor, _) => (record, givenUpFor)
          case other                                   => fail(s"not decided: $other")
      node.watch.refusedUnreachable("abcd", "below the records")
      val outOfReach = decided()
      standsStill(node, 65)
      val toCome = decided()
      node.whileABlockExecutes {
        a[StateClearWithdrawn] should be thrownBy port.clear(toCome._1, toCome._2)
        node.anchored shouldBe true
        port.clear(outOfReach._1, outOfReach._2) shouldBe true
        node.anchored shouldBe false
      }
    }

  "An archive that its operator permitted a clear" should "wait no longer, and keep its state, when it follows again before the clear" taggedAs
    (UnitTest, ConsensusTest) in {
      val asks = new Started(StateConfig.Mode.Archive)
      standsStill(asks, 65)
      asks.held.get should include("a header of its chain is not stored")
      val waitsAt = asks.storagesInstance.storages.appStateStorage.getArchiveHold().get.branch.hash

      val node = new Started(StateConfig.Mode.Archive, allowed = Some(waitsAt))
      standsStill(node, 65)
      node.held should not be empty
      // above every head that it refused
      a[StateClearWithdrawn] should be thrownBy node.clearAsDecided(node.watch.headSet(100000))
      node.anchored shouldBe true
      node.held shouldBe None
      node.storagesInstance.storages.appStateStorage.getArchiveHold() shouldBe None
    }

  "A verdict on a damaged state" should "be carried out, though a block is executed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val node = basic
    node.whileABlockExecutes {
      node.damaged()
      standsStill(node, 65)
      node.clearAsDecided() shouldBe true
    }
    node.anchored shouldBe false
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

  it should "give it up after 64 slots in which it was asked, where only regular sync met the fault" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.whileABlockExecutes {
        standsStill(node, 100)
        node.handed shouldBe empty
        // from here on neither the block nor the pauses excuse anything
        node.importMetAFault()
        (1 to 5).foreach { _ =>
          standsStill(node, 13)
          node.away(TwentyMinutes)
        }
        node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
      }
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

  it should "give its state up in the end, though one block never ends, and not before" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.whileABlockExecutes {
        standsStill(node, 256)
        withClue("256 refusals, and 255 slots since the first: ")(node.handed shouldBe empty)
        node.slot()
        node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
        withClue("the block does not hold the last resort up: ")(node.clearAsDecided() shouldBe true)
      }
    }

  it should "count slots and not calls, when its consensus client names a head four times in each" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      node.slot()
      (1 to 255).foreach(_ => node.namedAgain(Slot / 4))
      withClue("63 slots and three quarters: ")(node.handed shouldBe empty)
      node.namedAgain(Slot / 4)
      node.handed should have size 1

      val atWork = basic
      atWork.slot()
      atWork.whileABlockExecutes {
        // the first finds the block at work, and is counted; from the second on it was there before
        (1 to 1023).foreach(_ => atWork.namedAgain(Slot / 4))
        withClue("255 slots and three quarters: ")(atWork.handed shouldBe empty)
        atWork.namedAgain(Slot / 4)
        atWork.handed should have size 1
      }
    }

  // ---- the clocks ----

  "The watch's clocks" should "tell a machine that slept, whose own clock stood still" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = basic
      standsStill(node, 40)
      node.wallClockMoves(TwentyMinutes)
      standsStill(node, 40)
      imports(node, 20)
      node.handed shouldBe empty
    }

  it should "not give a state up earlier, nor a damaged one later, when the wall clock is set" taggedAs
    (UnitTest, ConsensusTest) in {
      for
        moved <- Seq(TwentyMinutes, -TwentyMinutes)
        // found by the fork choices, and by regular sync alone
        damage <- Seq[Started => Unit](_.damaged(), _.importMetAFault())
      do
        val node = basic
        damage(node)
        standsStill(node, 30)
        node.wallClockMoves(moved)
        standsStill(node, 33)
        node.handed shouldBe empty
        standsStill(node, 2)
        node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
      val back = basic
      standsStill(back, 30)
      back.wallClockMoves(-TwentyMinutes)
      standsStill(back, 35)
      withClue("a clock that is set back is no pause: ")(back.handed should have size 1)
    }

  // ---- proof of work ----

  "A node on proof of work" should "keep nothing of the blocks it executes" taggedAs (UnitTest, ConsensusTest) in {
    basic.blocksAtWork shouldBe a[BlocksAtWork.Kept]
    new Started(StateConfig.Mode.Basic, network = "mordor").blocksAtWork shouldBe BlocksAtWork.NotAsked
  }
