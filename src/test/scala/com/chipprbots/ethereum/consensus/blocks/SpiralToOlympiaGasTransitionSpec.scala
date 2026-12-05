package com.chipprbots.ethereum.consensus.blocks

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.Protocol
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderGasLimitError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.DifficultyAgnosticValidator
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Simulates the Spiral → Olympia gas limit transition for operators running the legacy 8M gasLimitTarget setting (e.g.
  * gas-limit-target = 8000000 in mining.conf).
  *
  * Two critical properties verified:
  *   1. Since spec 032 T042 EIP-7935 is off on ETC: calculateGasLimit() no longer switches to the fork schedule's
  *      olympiaGasTarget at Olympia, so the operator's gasLimitTarget holds. 2. Every miner-generated gas limit
  *      passes the header validator (DifficultyAgnosticValidator: PoW and difficulty isolated) at each step — miner and
  *      validator are always consistent across the fork boundary.
  *
  * The validateGasLimit ETH London 2× bug would have caused Fukuii to reject every block it produced at Olympia
  * activation: miner → 8,007,811 (1/1024), old validator expected ~16,000,000 (ETH London 2× rule). This spec is the
  * regression guard for that fix.
  */
// scalastyle:off magic.number
class SpiralToOlympiaGasTransitionSpec
    extends AnyWordSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val olympiaBlock: BigInt = BigInt(100)

  // olympiaGasTarget = Some(60M) is set to show it is NOT read since spec 032 T042: gasLimitAdjustmentStartAt
  // falls back to miningConfig.gasLimitTarget (None) at and after Olympia.
  //
  // olympiaGasLimitElasticity is pinned to None ON PURPOSE rather than inherited from the
  // parse default: this suite asserts the ETC regime, where there is NO one-shot 2x gas-limit
  // scaling at the Olympia activation block. If the default ever flipped, these expectations
  // would silently start describing the ETH regime instead of failing.
  implicit val config: BlockchainConfig = blockchainConfig.withUpdatedForkBlocks(
    _.copy(
      olympiaBlockNumber = olympiaBlock,
      olympiaGasTarget = Some(BigInt(60_000_000)),
      olympiaGasLimitElasticity = None
    )
  )

  private val SpiralGasLimit: BigInt = BigInt(8_000_000)
  private val OlympiaGasTarget: BigInt = BigInt(60_000_000)
  private val InitialBaseFee: BigInt = BaseFeeCalculator.InitialBaseFee
  private val baseExtraData: ByteString = ByteString("test".getBytes)

  // 1/1024 step sizes from the activation parent onward:
  //   delta = parentGas / 1024 - 1
  private val StepOneGasLimit: BigInt = SpiralGasLimit + SpiralGasLimit / 1024 - 1 // 8,007,811

  private val legacyMiner = new TestableGen(SpiralGasLimit)

  private def validate(header: BlockHeader, parent: BlockHeader) =
    DifficultyAgnosticValidator.validate(header, parent)

  private def spiralHeader(number: BigInt, gasLimit: BigInt, timestamp: Long): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      gasLimit = GasAmount(gasLimit),
      gasUsed = GasAmount.Zero,
      unixTimestamp = Timestamp(timestamp),
      difficulty = Difficulty.Zero,
      extraData = baseExtraData,
      extraFields = HefEmpty
    )

  private def olympiaHeader(
      number: BigInt,
      gasLimit: BigInt,
      baseFee: BigInt,
      parentHash: ByteString,
      timestamp: Long
  ): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      parentHash = BlockHash(parentHash),
      number = BlockNumber(number),
      gasLimit = GasAmount(gasLimit),
      gasUsed = GasAmount.Zero,
      unixTimestamp = Timestamp(timestamp),
      difficulty = Difficulty.Zero,
      extraData = baseExtraData,
      extraFields = HefPostOlympia(baseFee)
    )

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

    def calcGasLimit(parentGas: BigInt, blockNumber: BigInt)(implicit bc: BlockchainConfig): BigInt =
      calculateGasLimit(parentGas, blockNumber)

  "Spiral-to-Olympia gas transition (EIP-7935)" when {

    "operator has gasLimitTarget = 8M (legacy Spiral node config)" should {

      "keep gas flat at 8M for all pre-Olympia Spiral blocks" taggedAs (UnitTest, OlympiaTest, ConsensusTest) in {
        for blockNum <- Seq(BigInt(0), olympiaBlock - 10, olympiaBlock - 2, olympiaBlock - 1) do
          withClue(s"block $blockNum: ") {
            legacyMiner.calcGasLimit(SpiralGasLimit, blockNum) shouldBe SpiralGasLimit
          }
      }

      "stay at 8M at the Olympia activation block: EIP-7935's schedule is off on ETC (spec 032 T042)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        // Before T042 the fork schedule's olympiaGasTarget (60M) overrode the operator from Olympia on and this block
        // stepped up to StepOneGasLimit. EIP-7935 is assigned to no ETC fork, so the operator's target holds.
        legacyMiner.calcGasLimit(SpiralGasLimit, olympiaBlock) shouldBe SpiralGasLimit
        legacyMiner.calcGasLimit(SpiralGasLimit, olympiaBlock + 1000) shouldBe SpiralGasLimit
      }

      "converge to 60M in 2,055 blocks once the operator sets gasLimitTarget = 60M" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val explicitMiner = new TestableGen(OlympiaGasTarget)
        val threshold = OlympiaGasTarget * 99 / 100
        var gas = SpiralGasLimit
        var blocks = 0
        while gas < threshold && blocks < 10_000 do
          gas = explicitMiner.calcGasLimit(gas, olympiaBlock + blocks)
          blocks += 1
        gas should be >= threshold
        blocks shouldBe 2055
        explicitMiner.calcGasLimit(SpiralGasLimit, olympiaBlock) shouldBe StepOneGasLimit
      }

      "follow the operator's target, not olympia-gas-target, after Olympia" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        config.forkBlockNumbers.gasLimitAdjustmentStartAt(olympiaBlock) shouldBe None
        val legacy = (0 until 200).scanLeft(SpiralGasLimit)((g, i) => legacyMiner.calcGasLimit(g, olympiaBlock + i))
        legacy.distinct shouldBe Seq(SpiralGasLimit)
      }
    }

    "end-to-end miner/validator consistency at the fork boundary" should {

      "accept a Spiral block with 8M gas limit (pre-Olympia baseline)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(olympiaBlock - 2, SpiralGasLimit, timestamp = 1000L)
        val child = spiralHeader(olympiaBlock - 1, SpiralGasLimit, timestamp = 2000L).copy(
          parentHash = parent.hash
        )
        validate(child, parent) shouldBe Right(BlockHeaderValid)
      }

      "accept the first Olympia block with 1/1024-stepped gas limit from legacy miner" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(olympiaBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val generatedGas = legacyMiner.calcGasLimit(SpiralGasLimit, olympiaBlock)
        val child = olympiaHeader(
          number = olympiaBlock,
          gasLimit = generatedGas,
          baseFee = InitialBaseFee,
          parentHash = parent.hash.value,
          timestamp = 2000L
        )
        validate(child, parent) shouldBe Right(BlockHeaderValid)
      }

      "accept the second Olympia block with continued 1/1024 step and derived baseFee" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val spiralParent = spiralHeader(olympiaBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val firstOlympia = olympiaHeader(
          number = olympiaBlock,
          gasLimit = StepOneGasLimit,
          baseFee = InitialBaseFee,
          parentHash = spiralParent.hash.value,
          timestamp = 2000L
        )
        val secondGas = legacyMiner.calcGasLimit(StepOneGasLimit, olympiaBlock + 1)
        val expectedBaseFee = BaseFeeCalculator.calcBaseFee(firstOlympia, config)
        val secondOlympia = olympiaHeader(
          number = olympiaBlock + 1,
          gasLimit = secondGas,
          baseFee = expectedBaseFee,
          parentHash = firstOlympia.hash.value,
          timestamp = 3000L
        )
        validate(secondOlympia, firstOlympia) shouldBe Right(BlockHeaderValid)
      }

      "reject a 2× gas jump at Olympia activation (ETH London semantics must not apply to ETC)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(olympiaBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val doubledGas = olympiaHeader(
          number = olympiaBlock,
          gasLimit = SpiralGasLimit * 2,
          baseFee = InitialBaseFee,
          parentHash = parent.hash.value,
          timestamp = 2000L
        )
        validate(doubledGas, parent) shouldBe Left(HeaderGasLimitError)
      }
    }

    "fork gas schedule override/fallback behavior" should {

      "gasLimitAdjustmentStartAt overrides operator gasLimitTarget — 60M config ignored pre-Olympia when schedule set" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val configWithSpiralSchedule = blockchainConfig.withUpdatedForkBlocks(
          _.copy(
            spiralBlockNumber = BigInt(0),
            olympiaBlockNumber = olympiaBlock,
            olympiaGasTarget = Some(BigInt(60_000_000)),
            spiralGasTarget = Some(BigInt(8_000_000))
          )
        )
        val minerWith60MConfig = new TestableGen(BigInt(60_000_000))
        val preOlympiaBlock = olympiaBlock - 1
        val result = minerWith60MConfig.calcGasLimit(SpiralGasLimit, preOlympiaBlock)(using configWithSpiralSchedule)
        result shouldBe SpiralGasLimit
      }

      "falls back to miningConfig.gasLimitTarget when gasLimitAdjustmentStartAt returns None" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val configNoSchedule = blockchainConfig.withUpdatedForkBlocks(
          _.copy(
            olympiaBlockNumber = olympiaBlock,
            olympiaGasTarget = None,
            spiralGasTarget = None
          )
        )
        val minerWith60MConfig = new TestableGen(BigInt(60_000_000))
        val preOlympiaBlock = olympiaBlock - 1
        val result = minerWith60MConfig.calcGasLimit(SpiralGasLimit, preOlympiaBlock)(using configNoSchedule)
        result should be > SpiralGasLimit
      }
    }
  }
// scalastyle:on magic.number
