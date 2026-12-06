package com.chipprbots.ethereum.consensus.blocks

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

// scalastyle:off magic.number
/** The miner's gas-limit convergence toward its configured target (`mining.gas-limit-target`), here 60M from 8M, by the
  * ±1/1024 rule, matching core-geth's CalcGasLimit().
  *
  * Formerly OlympiaGasLimitSpec (EIP-7935's 60M under the Olympia bundle). Spec 032 T042 took EIP-7935 off ETC, so the
  * target is the operator's; slice 6 retired Olympia and removed the unread `olympia-gas-target`. The convergence
  * numbers are unchanged: they never depended on the fork block.
  *
  * Cross-client convergence time: 2,055 blocks (~7.4 hours at 13s/block) from 8M to 99% of 60M.
  */
class MinerGasLimitConvergenceSpec
    extends AnyFlatSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val TestBlock: BigInt = BigInt(100)

  implicit val config: BlockchainConfig = blockchainConfig

  private val Target60M = BigInt(60_000_000)
  private val Start8M = BigInt(8_000_000)
  private val GasLimitBoundDivisor = BlockHeaderValidator.GasLimitBoundDivisor

  private class TestableGen(target: BigInt)
      extends BlockGeneratorSkeleton(
        MiningConfig(
          protocol = Protocol.PoW,
          coinbase = Address(42),
          headerExtraData = ByteString.empty,
          blockCacheSize = 1,
          miningEnabled = false,
          gasLimitTarget = target,
          notifyUrls = Seq.empty,
          staleThreshold = 7,
          recommitInterval = 0.seconds
        ),
        new DifficultyCalculator:
          def calculateDifficulty(blockNumber: BigInt, blockTimestamp: Timestamp, parent: BlockHeader)(implicit
              blockchainConfig: BlockchainConfig
          ): Difficulty = Difficulty(BigInt(1))
      ):
    type X = Ommers
    override protected def newBlockBody(transactions: Seq[SignedTransaction], x: Ommers): BlockBody =
      BlockBody(transactions, Nil)
    override protected def prepareHeader(
        blockNumber: BigInt,
        parent: com.chipprbots.ethereum.domain.Block,
        beneficiary: Address,
        blockTimestamp: Timestamp,
        x: Ommers
    )(implicit blockchainConfig: BlockchainConfig): BlockHeader =
      defaultPrepareHeader(blockNumber, parent, beneficiary, blockTimestamp, x)
    def emptyX: Ommers = Nil
    def generateBlock(
        parent: com.chipprbots.ethereum.domain.Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        x: Ommers,
        initialWorldStateBeforeExecution: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy]
    )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =
      throw new UnsupportedOperationException
    def withBlockTimestampProvider(btp: BlockTimestampProvider): TestBlockGenerator =
      throw new UnsupportedOperationException

    def calcGasLimit(parentGas: BigInt, blockNumber: BigInt = BigInt(0))(implicit
        bc: BlockchainConfig
    ): BigInt =
      calculateGasLimit(
        com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
          number = com.chipprbots.ethereum.domain.BlockNumber((blockNumber - 1).max(0)),
          gasLimit = com.chipprbots.ethereum.domain.GasAmount(parentGas)
        ),
        blockNumber,
        com.chipprbots.ethereum.domain.Timestamp(0L)
      )

  "The miner's gas limit" should "converge from 8M to a 60M target" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    val gen = new TestableGen(Target60M)
    var limit = Start8M
    val threshold = Target60M * 99 / 100

    var blocks = 0
    while limit < threshold && blocks < 200_000 do
      limit = gen.calcGasLimit(limit, TestBlock + blocks)
      blocks += 1
    limit should be >= threshold
    // Must match core-geth: 2,055 blocks
    blocks shouldBe 2055
    info(s"convergence from 8M to 99% of 60M: $blocks blocks (~${blocks * 13.0 / 3600} hours)")
  }

  it should "be stable at 60M target" taggedAs (OlympiaTest, ConsensusTest) in {
    val gen = new TestableGen(Target60M)
    gen.calcGasLimit(Target60M, TestBlock) shouldBe Target60M
  }

  it should "respect ±1/1024 per-block bound at 60M" taggedAs (OlympiaTest, ConsensusTest) in {
    val gen = new TestableGen(Target60M)
    val maxDelta = Start8M / GasLimitBoundDivisor - 1

    // First block adjustment from 8M
    val next = gen.calcGasLimit(Start8M, TestBlock)
    val delta = next - Start8M
    delta shouldBe maxDelta
    delta shouldBe BigInt(7811) // 8_000_000 / 1024 - 1
  }

  it should "decrease from above 60M target" taggedAs (OlympiaTest, ConsensusTest) in {
    val gen = new TestableGen(Target60M)
    val aboveTarget = BigInt(80_000_000)

    val next = gen.calcGasLimit(aboveTarget, TestBlock)
    next should be < aboveTarget
    next should be >= Target60M
  }

  it should "apply no 60M floor when the miner's gasLimitTarget is 8M (EIP-7935 off on ETC, spec 032 T042)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    val gen = new TestableGen(Start8M)
    gen.calcGasLimit(Start8M, TestBlock) shouldBe Start8M
  }

  it should "simulate adversarial 70/30 hashrate split near 60M equilibrium" taggedAs (OlympiaTest, ConsensusTest) in {
    val honestGen = new TestableGen(Target60M)
    val adversaryGen = new TestableGen(BigInt(30_000_000))

    var limit = Start8M
    val rng = new scala.util.Random(42)

    // Simulate 10,000 blocks with 70% honest (60M) / 30% adversary (30M)
    for i <- 1 to 10_000 do
      limit =
        if rng.nextInt(100) < 70 then honestGen.calcGasLimit(limit, TestBlock + i)
        else adversaryGen.calcGasLimit(limit, TestBlock + i)

    // With 70% honest, should converge near 60M (within 5%)
    limit should be >= Target60M * 95 / 100
    limit should be <= Target60M * 105 / 100
    info(s"70/30 split equilibrium: $limit (${(limit.toDouble / Target60M.toDouble * 100).round}% of 60M)")
  }
// scalastyle:on magic.number
