package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.ledger.StateRecovery.Outcome
import com.chipprbots.ethereum.testing.Tags.*

/** What puts off the escalation of a node that is behind its consensus client, and what does not (B-1299). */
class CatchUpProgressSpec extends AnyFlatSpec with Matchers:

  private val Slot = EscalationWatch.SlotMillis

  // the block at a height, of the consensus client's chain and of another
  private def ours(number: Int): BlockRef = block(number, 1)
  private def other(number: Int): BlockRef = block(number, 2)
  private def block(number: Int, chain: Byte): BlockRef =
    BlockRef(ByteString(BigInt(number).toByteArray.reverse.padTo(32, chain)), number, ByteString(new Array[Byte](32)))

  private class Rig:
    var clock = 0L
    // the height of this node's head, and its chain by height
    var head = 0
    var on: Int => BlockRef = ours
    var unreadable = false
    var peers = true
    val escalated: mutable.ArrayBuffer[EscalationKind] = mutable.ArrayBuffer.empty
    val said: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
    val watch = new EscalationWatch(
      new EscalationTrigger(64, 64 * Slot),
      () => clock,
      escalated += _,
      (_, why) => said += why,
      catchUp = Some(
        new CatchUpProgress(
          new CatchUpProgress.Chain:
            def headNumber(): BigInt = if unreadable then throw new IllegalStateException("a read failed") else head
            def hashAt(number: BigInt): Option[ByteString] = Option.when(number <= head)(on(number.toInt).hash)
        )
      ),
      hasPeers = () => peers
    )
    def refused(outcome: Outcome): Unit =
      clock += Slot
      watch.ended(outcome, "abcd", watch.currentRun)

    /** `slots` refusals of a head whose chain is not stored below `edge`; `before` is done ahead of each. */
    def missing(slots: Int, edge: Int => BlockRef)(before: Int => Unit = _ => ()): Unit =
      (1 to slots).foreach { i =>
        before(i)
        refused(Outcome.MissingHeader(ours(edge(i).number.toInt - 1).hash, Some(edge(i))))
      }

  "A node behind its consensus client" should "not be given up on while it imports, however slowly" taggedAs UnitTest in {
    val rig = new Rig
    // a block every 30 slots: the consensus client's head gets further away
    rig.missing(1000, _ => ours(5000))(i => rig.head = i / 30)
    rig.escalated shouldBe empty
  }

  it should "not be given up on while the bodies of the chain are fetched and imported" taggedAs UnitTest in {
    val rig = new Rig
    (1 to 300).foreach { i =>
      rig.head = i * 10
      rig.refused(Outcome.MissingBody(ours(i * 10 + 1)))
    }
    rig.escalated shouldBe empty
  }

  it should "be given up on 64 refusals and 64 slots after the last progress" taggedAs UnitTest in {
    val rig = new Rig
    rig.missing(100, _ => ours(5000))(i => rig.head = i)
    rig.missing(64, _ => ours(5000))()
    rig.escalated shouldBe empty
    rig.missing(1, _ => ours(5000))()
    rig.escalated.toList shouldBe List(EscalationKind.LocalFault)
    withClue("and again, and said again, when it imports for a while and stops once more: ") {
      rig.missing(10, _ => ours(5000))(_ => rig.head += 1)
      rig.escalated should have size 1
      rig.missing(65, _ => ours(5000))()
      rig.escalated should have size 2
      rig.said should have size 2
    }
  }

  it should "be given up on when its head goes back and forth" taggedAs UnitTest in {
    val rig = new Rig
    rig.head = 100
    // the second refusal finds it at 100, higher than at the first: no later one finds it higher
    rig.missing(67, _ => ours(5000))(i => rig.head = 100 - i % 2)
    rig.escalated should not be empty
  }

  it should "be given up on when the consensus client's heads go back and forth" taggedAs UnitTest in {
    val rig = new Rig
    rig.missing(67, i => if i % 2 == 0 then ours(5000) else other(4000))()
    rig.escalated should not be empty
  }

  it should "be given up on when it imports another chain, from where that is known" taggedAs UnitTest in {
    val rig = new Rig
    rig.on = other
    rig.missing(100, _ => ours(100))(i => rig.head = i - 1)
    rig.escalated shouldBe empty
    // it is as high as the edge, on another block; it goes on, a block with each slot
    rig.missing(64, _ => ours(100))(_ => rig.head += 1)
    rig.escalated shouldBe empty
    rig.missing(1, _ => ours(100))(_ => rig.head += 1)
    rig.escalated.toList shouldBe List(EscalationKind.LocalFault)
  }

  it should "be given up on when it imports another chain and the edge moves up ahead of it" taggedAs UnitTest in {
    val rig = new Rig
    rig.on = other
    // a new edge 100 blocks ahead with each slot: it is let off for MaxMissed of those it reaches, and no more
    rig.missing(1000, i => ours(100 + i))(i => rig.head = i - 1)
    rig.escalated should not be empty
  }

  // the edge was left by the consensus client before the head got there
  it should "not be given up on when the edge it was on its way to is orphaned" taggedAs UnitTest in {
    val rig = new Rig
    rig.missing(1, _ => other(100))()
    rig.missing(700, _ => ours(5000))(i => rig.head = i)
    rig.escalated shouldBe empty
  }

  it should "not be given up on for lack of peers, but for a fault of its state all the same" taggedAs UnitTest in {
    val rig = new Rig
    rig.missing(40, _ => ours(5000))()
    rig.peers = false
    rig.missing(200, _ => ours(5000))()
    rig.peers = true
    rig.missing(64, _ => ours(5000))()
    withClue("the count begins afresh when peers are there: ")(rig.escalated shouldBe empty)
    rig.missing(1, _ => ours(5000))()
    rig.escalated.toList shouldBe List(EscalationKind.LocalFault)

    val faulty = new Rig
    faulty.peers = false
    (1 to 65).foreach { i =>
      faulty.refused(Outcome.LocalFault("a corrupt record"))
      if i % 5 == 0 then faulty.refused(Outcome.MissingHeader(ours(1).hash, Some(ours(2))))
    }
    faulty.escalated.toList shouldBe List(EscalationKind.LocalFault, EscalationKind.LocalFault)
  }

  it should "wait as for a missing block where more blocks than a recovery covers lie above it" taggedAs UnitTest in {
    val rig = new Rig
    val far = Outcome.TooLong("more than 8192 blocks", Some(ours(5000)))
    (1 to 200).foreach { i =>
      rig.head = i
      rig.refused(far)
    }
    rig.escalated shouldBe empty
    (1 to 65).foreach(_ => rig.refused(far))
    rig.escalated.toList shouldBe List(EscalationKind.LocalFault)
  }

  it should "go on to the next gap once it has reached the first, on the same chain" taggedAs UnitTest in {
    val rig = new Rig
    rig.missing(50, _ => ours(100))(i => rig.head = i)
    rig.missing(400, _ => ours(5000))(_ => rig.head += 1)
    rig.escalated shouldBe empty
  }

  it should "be given up on for a fault of its state, or a chain that cannot be reached, whatever it imports" taggedAs UnitTest in {
    Seq(Outcome.LocalFault("a corrupt record"), Outcome.NotAdopted("a branch")).foreach { outcome =>
      val rig = new Rig
      (1 to 65).foreach { i =>
        rig.head = i
        rig.refused(outcome)
      }
      withClue(s"$outcome: ")(rig.escalated.distinct.toList shouldBe List(EscalationKind.LocalFault))
    }
    val far = new Rig
    far.missing(10, _ => ours(5000))(i => far.head = i)
    far.refused(Outcome.TooLong("9000 blocks"))
    far.escalated.toList shouldBe List(EscalationKind.Unreachable)
  }

  it should "be counted as before when its chain cannot be read" taggedAs UnitTest in {
    val rig = new Rig
    rig.unreadable = true
    rig.missing(65, _ => ours(5000))()
    rig.escalated should not be empty
  }
