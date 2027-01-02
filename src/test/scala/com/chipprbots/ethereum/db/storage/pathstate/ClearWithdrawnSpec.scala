package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EscalationTrigger
import com.chipprbots.ethereum.blockchain.sync.EscalationWatch
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.StateRecovery.Outcome
import com.chipprbots.ethereum.testing.Tags.*

/** The last look before a state is cleared (B-1341), over a chain with a state: the head rises by import while the
  * clear is on its way, and no fork choice says so.
  */
class ClearWithdrawnSpec extends AnyFlatSpec with Matchers:

  private val genesisHash = ByteString(Array.fill[Byte](32)(1))
  private val escalation =
    StateEscalation(1763236800000L, EscalationKind.LocalFault, ByteString(Array.fill[Byte](32)(7)), 9000)

  private class Followed(outcome: Outcome):
    val chain = new CanonicalChainOnPositions()
    def imports(): Unit =
      val _ = chain.next(_.saveAccount(Address(chain.headers.size), Account(balance = UInt256(1))))
    imports()
    private var request: Option[EscalationWatch.Request] = None
    private var clock = 0L
    val watch = new EscalationWatch(
      new EscalationTrigger(64, 64 * EscalationWatch.SlotMillis),
      () => clock,
      _ => (),
      (_, _) => (),
      asked => request = Some(asked),
      anchor = () => chain.state.anchor
    )
    (1 to 65).foreach { _ =>
      clock += EscalationWatch.SlotMillis
      watch.ended(outcome, "abcd", watch.currentRun)
    }
    def clear(): Unit = chain.state.clearForResync(
      genesisHash,
      escalation.atMillis,
      Some(escalation),
      withdrawn = () => watch.noLongerStands(request.get)
    )

  "A clear for blocks that are to come" should "not be begun once the import raised the head, with nothing written" taggedAs
    UnitTest in {
      val node = new Followed(Outcome.MissingBody(BlockRef(genesisHash, 900, genesisHash)))
      node.imports()
      val held = node.chain.state.anchor
      val withdrawn = intercept[StateClearWithdrawn](node.clear())
      withdrawn.why should include("the head has moved")
      node.chain.state.anchor shouldBe held
      node.chain.state.stateAvailable(held.get) shouldBe true
      node.chain.appState.getStateEscalationLast() shouldBe None
      node.chain.appState.isStateResetPending() shouldBe false
      // no lock is left held: the import goes on
      node.imports()
      node.chain.state.anchor should not be held
    }

  it should "be made where the head stands" taggedAs UnitTest in {
    val node = new Followed(Outcome.MissingBody(BlockRef(genesisHash, 900, genesisHash)))
    node.clear()
    node.chain.state.anchor shouldBe None
    node.chain.appState.getStateEscalationLast() shouldBe Some(escalation)
  }

  "A clear for a damaged state" should "be made though the import raised the head" taggedAs UnitTest in {
    val node = new Followed(Outcome.LocalFault("a corrupt record"))
    node.imports()
    node.clear()
    node.chain.state.anchor shouldBe None
  }
