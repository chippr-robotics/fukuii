package com.chipprbots.ethereum.nodebuilder

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EscalationHandler.Outcome
import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
import com.chipprbots.ethereum.db.storage.pathstate.StateConfig
import com.chipprbots.ethereum.testing.Tags.*

/** B-1299: a node that regular sync brings up to its consensus client's head, through the real node cake
  * ([[CatchUpNodeFixture]]).
  */
class CatchUpEscalationSpec extends AnyFlatSpec with Matchers with CatchUpNodeFixture:

  "A node that is no archive" should "keep its state while regular sync brings it up to the consensus client's head" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      (1 to 200).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.handed shouldBe empty
      node.anchored shouldBe true
    }

  it should "give its state up when it stops on the way, 64 refused fork choices after the last block it imported" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      (1 to 100).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      (1 to 63).foreach(_ => node.slot())
      node.handed shouldBe empty
      (1 to 2).foreach(_ => node.slot())
      node.handed.map(_.kind).distinct.toList shouldBe List(EscalationKind.LocalFault)
      // nothing else stands between the verdict and the clear
      val port = node.stateEscalationPort.get
      port.decide(node.handed.head, 1L) match
        case Outcome.Escalate(record, givenUpFor, _) => port.clear(record, givenUpFor) shouldBe true
        case other                                   => fail(s"not acted on: $other")
      node.anchored shouldBe false
    }

  // more blocks than a recovery covers are stored over the gap: a consensus client that waited for a day and more
  it should "keep its state while it imports, however many blocks its consensus client sent" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      node.sent(8200)
      // few slots: each walks down all of it, and one refusal as a head out of reach would have the state given up
      (1 to 5).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.handed shouldBe empty
    }

  it should "keep its state while it has no peers, and give it up when it has them and still stands" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Basic)
      node.peers = false
      (1 to 200).foreach(_ => node.slot())
      node.peers = true
      (1 to 64).foreach(_ => node.slot())
      node.handed shouldBe empty
      node.slot()
      node.handed.map(_.kind).toList shouldBe List(EscalationKind.LocalFault)
    }

  "An archive" should "not wait for its operator while regular sync brings it up to the consensus client's head" taggedAs
    (UnitTest, ConsensusTest) in {
      val node = new Started(StateConfig.Mode.Archive)
      (1 to 200).foreach { i =>
        node.imported(i * 20)
        node.slot()
      }
      node.held shouldBe None
    }

  it should "wait for its operator when it stops on the way" taggedAs (UnitTest, ConsensusTest) in {
    val node = new Started(StateConfig.Mode.Archive)
    (1 to 100).foreach { i =>
      node.imported(i * 20)
      node.slot()
    }
    (1 to 65).foreach(_ => node.slot())
    node.held.get should include("a header of its chain is not stored")
    node.anchored shouldBe true
  }
