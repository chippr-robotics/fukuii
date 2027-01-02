package com.chipprbots.ethereum.consensus

import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.Consensus.BranchExecutionFailure
import com.chipprbots.ethereum.consensus.Consensus.ConsensusResult
import com.chipprbots.ethereum.consensus.Consensus.ConsensusStateFault
import com.chipprbots.ethereum.db.storage.pathstate.*
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** That an import of a proof-of-stake chain tells of a damaged state (B-1341): the fork choices see a block that is
  * missing.
  */
class StakeStateFaultSpec extends AnyFlatSpec with Matchers:

  private given IORuntime = IORuntime.global
  private given BlockchainConfig = Config.blockchains.blockchainConfig

  private def block(difficulty: Int): Block =
    Block(Fixtures.Blocks.ValidBlock.header.copy(difficulty = Difficulty(difficulty)), BlockBody.empty)

  /** What was told when an import of one block ended with `result`. */
  private def told(result: ConsensusResult, difficulty: Int = 0, tells: String => Unit = _ => ()): List[String] =
    val heard = mutable.ArrayBuffer.empty[String]
    val consensus = new Consensus:
      override def evaluateBranch(
          block: NonEmptyList[Block]
      )(implicit blockExecutionScheduler: IORuntime, blockchainConfig: BlockchainConfig): IO[ConsensusResult] =
        IO.pure(result)
    val adapter = new ConsensusAdapter(
      consensus,
      null,
      new BlockQueue(null, 1000, 1000),
      new BlockValidation(null, null, null),
      IORuntime.global,
      stateFaultUnderAStakeBlock = Some { why =>
        heard += why
        tells(why)
      }
    )
    adapter.evaluateBranch(NonEmptyList.one(block(difficulty))).unsafeRunSync(): Unit
    heard.toList

  private def fault(of: StateFault): ConsensusResult = ConsensusStateFault(of, Nil, Nil)
  private val hash = ByteString(Array.fill[Byte](32)(3))
  private val damaged: Seq[StateFault] = Seq(
    new HeldStateIncomplete(new MissingNodeException(hash)),
    new ReexecutionDiverged("block 5"),
    new LayerInconsistent(BlockRef(hash, 5, hash), "a node"),
    new ReorgTooDeep(ReorgRefusal.Corrupt, "a record"),
    new RefusedForThisHead(new ReexecutionDiverged("block 5")),
    new StateUnavailable("the root", cause = Some(UnavailableCause.RootDamaged))
  )
  private val passing: Seq[StateFault] = Seq(
    new StaleStateViewException(BlockRef(hash, 5, hash), 1, 3, "it moved"),
    new StateUnavailable("no layer"),
    new StateBusy("another", "an adoption"),
    new HandedToRecovery("65 blocks"),
    new ReorgTooDeep(ReorgRefusal.Deep, "600 blocks"),
    new RefusedForThisHead(new ReorgTooDeep(ReorgRefusal.Finalized, "a block"))
  )

  "An import on proof of stake" should "tell of a state that is damaged, and of no fault that passes" taggedAs UnitTest in {
    damaged.foreach(of => withClue(s"$of: ")(told(fault(of)) should have size 1))
    passing.foreach(of => withClue(s"$of: ")(told(fault(of)) shouldBe empty))
  }

  it should "tell of a trie that fails a block" taggedAs UnitTest in {
    val failed = BranchExecutionFailure(Nil, hash, "MPTError(a node cannot be decoded)")
    told(failed) should have size 1
    withClue("a block's own error: ")(told(BranchExecutionFailure(Nil, hash, "a bad root")) shouldBe empty)
  }

  it should "stand whatever goes wrong in the telling" taggedAs UnitTest in {
    told(fault(damaged.head), tells = _ => throw new IllegalStateException("the watch")) should have size 1
  }

  "An import on proof of work" should "tell nothing here: its branches have a feed of their own" taggedAs UnitTest in {
    damaged.foreach(of => told(fault(of), difficulty = 100) shouldBe empty)
  }
