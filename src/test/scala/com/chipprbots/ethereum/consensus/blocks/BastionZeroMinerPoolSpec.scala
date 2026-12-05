package com.chipprbots.ethereum.consensus.blocks

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.BastionOlympiaZeroMatrixSpec.*
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.DifficultyAgnosticValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.TxAdmission
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The PoW miner and the pool under Olympia Zero (spec 032 slice 4 review W1 and N6).
  *
  * W1: ECIP-1122's 1 gwei minimum tip was the retired Olympia's, by block; Olympia Zero's fee market leaves zero-price
  * inclusion to miner policy (ECIPs PR #592), so neither the pool nor the miner applies it at a Zero block. Since spec
  * 032 T060 no ETC block applies it: `min-tip` is unread on ETC until a fee-policy fork schedules it, and the pool
  * keeps core-geth's 1 wei pricelimit. ETH applies `min-tip` from London.
  *
  * N6: the miner's header template at the Zero fork block is the 16-field shape with base fee 0, and import's header
  * validator accepts it. Sealing (Ethash) is not exercised: it needs a DAG, and it covers the header's seal hash, not
  * its fields; `DifficultyAgnosticValidator` isolates the PoW check exactly as block import's other specs do.
  */
class BastionZeroMinerPoolSpec extends AnyFlatSpec with Matchers:

  private val zeroByBlock: BlockchainConfig = ByBlock.configure(Scenario("Zero only", None, Some(0)))
  private val forkBlock: BigInt = ByBlock.point(0)._1

  /** An ETH-family config with London at the fork block and the shipped ETC `min-tip` (1 gwei): the contrast. */
  private val londonAtFork: BlockchainConfig =
    Etc
      .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
      .withUpdatedForkBlocks(_.copy(londonBlockNumber = forkBlock))

  private class Gen
      extends BlockGeneratorSkeleton(
        MiningConfig(
          protocol = Protocol.PoW,
          coinbase = Address(42),
          headerExtraData = ByteString.empty,
          blockCacheSize = 1,
          miningEnabled = false,
          gasLimitTarget = BigInt(8_000_000),
          notifyUrls = Seq.empty,
          staleThreshold = 7,
          recommitInterval = 0.seconds
        ),
        new DifficultyCalculator:
          def calculateDifficulty(blockNumber: BigInt, blockTimestamp: Timestamp, parent: BlockHeader)(implicit
              blockchainConfig: BlockchainConfig
          ): Difficulty = Difficulty.Zero // as DifficultyAgnosticValidator expects: PoW and difficulty isolated
      ):
    type X = Ommers
    override protected def newBlockBody(transactions: Seq[SignedTransaction], x: Ommers): BlockBody =
      BlockBody(transactions, Nil)
    override protected def prepareHeader(
        blockNumber: BigInt,
        parent: Block,
        beneficiary: Address,
        blockTimestamp: Timestamp,
        x: Ommers
    )(implicit blockchainConfig: BlockchainConfig): BlockHeader =
      defaultPrepareHeader(blockNumber, parent, beneficiary, blockTimestamp, x)
    def emptyX: Ommers = Nil
    def generateBlock(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        x: Ommers,
        initialWorldStateBeforeExecution: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy]
    )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
      throw new UnsupportedOperationException
    def withBlockTimestampProvider(btp: BlockTimestampProvider): TestBlockGenerator =
      throw new UnsupportedOperationException

    def template(parent: Block, number: BigInt, ts: Timestamp)(implicit bc: BlockchainConfig): BlockHeader =
      prepareHeader(number, parent, Address(42), ts, Nil)

    def eligible(txs: Seq[SignedTransaction], baseFee: BigInt, number: BigInt, ts: Timestamp)(implicit
        bc: BlockchainConfig
    ): Seq[SignedTransaction] =
      prepareTransactions(txs, GasAmount(8_000_000), baseFee, number, ts)

  private val gen = new Gen

  "The PoW miner's header template at the Olympia Zero fork block" should "be HefPostOlympia(0), and valid on import" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = zeroByBlock
    val parentHeader = headerAt(forkBlock - 1, Timestamp(T0 - 1), HefEmpty)
    val parent = Block(parentHeader, BlockBody(Nil, Nil))
    val before = gen.template(
      Block(headerAt(forkBlock - 2, Timestamp(T0 - 2), HefEmpty), BlockBody(Nil, Nil)),
      forkBlock - 1,
      Timestamp(T0 - 1)
    )
    before.extraFields shouldBe HefEmpty
    val fork = gen.template(parent, forkBlock, Timestamp(T0))
    fork.extraFields shouldBe HefPostOlympia(0)
    fork.baseFee shouldBe Some(BigInt(0))
    DifficultyAgnosticValidator.validate(fork, parentHeader) shouldBe Right(BlockHeaderValid)
    // and the block after it, built on the fork block, stays at 0 whatever the fork block's gas use
    val next = gen.template(
      Block(fork.copy(gasUsed = GasAmount(8_000_000)), BlockBody(Nil, Nil)),
      forkBlock + 1,
      Timestamp(T0 + 1)
    )
    next.extraFields shouldBe HefPostOlympia(0)
  }

  "The miner's transaction filter" should "not apply ECIP-1122's minimum tip under Olympia Zero, and apply min-tip on ETH from London" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val cheap = legacy(gasPrice = 1) // a 1 wei tip, under the shipped 1 gwei min-tip
    zeroByBlock.minTip shouldBe Gwei // configured, and unread on ETC
    BlockGeneratorSkeleton.minTipApplies(forkBlock, Timestamp(T0))(using zeroByBlock) shouldBe false
    gen.eligible(Seq(cheap), baseFee = 0, forkBlock, Timestamp(T0))(using zeroByBlock) shouldBe Seq(cheap)
    // ETH London at the same block, the same min-tip: the floor applies
    BlockGeneratorSkeleton.minTipApplies(forkBlock, Timestamp(T0))(using londonAtFork) shouldBe true
    gen.eligible(Seq(cheap), baseFee = 0, forkBlock, Timestamp(T0))(using londonAtFork) shouldBe empty
    // and nothing before London
    BlockGeneratorSkeleton.minTipApplies(forkBlock - 1, Timestamp(T0 - 1))(using londonAtFork) shouldBe false
  }

  "The pool's tip rule" should "keep the 1 wei floor under Olympia Zero, whatever min-tip says (spec 032 T060)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val zeroHead = headerAt(forkBlock, Timestamp(T0), HefPostOlympia(0))
    TxAdmission.tipRejection(legacy(gasPrice = 1).tx, Some(zeroHead))(using zeroByBlock) shouldBe None
    TxAdmission.tipRejection(dynamicFee(maxFee = 1, tip = 1).tx, Some(zeroHead))(using zeroByBlock) shouldBe None
    TxAdmission.tipRejection(legacy(gasPrice = 0).tx, Some(zeroHead))(using zeroByBlock) shouldBe
      Some(TxAdmission.Rejection.TipBelowMinimum(0, 1))
  }
