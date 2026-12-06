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
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Simulates the Spiral → Olympia Zero gas limit transition for operators running the legacy 8M gasLimitTarget setting
  * (e.g. gas-limit-target = 8000000 in mining.conf). Formerly SpiralToOlympiaGasTransitionSpec, keyed on the retired
  * Olympia (spec 032 T060); Olympia Zero is ETC's fee market now, with its base fee pinned at 0.
  *
  * Two critical properties verified:
  *   1. Since spec 032 T042 EIP-7935 is off on ETC: calculateGasLimit() switches to no fork-schedule target at the fee
  *      market, so the operator's gasLimitTarget holds. 2. Every miner-generated gas limit passes the header validator
  *      (DifficultyAgnosticValidator: PoW and difficulty isolated) at each step — miner and validator are always
  *      consistent across the fork boundary.
  *
  * The validateGasLimit ETH London 2× bug would have caused Fukuii to reject every block it produced at the fee
  * market's activation: miner → 8,007,811 (1/1024), old validator expected ~16,000,000 (ETH London 2× rule). This spec
  * is the regression guard for that fix.
  */
// scalastyle:off magic.number
class SpiralToOlympiaZeroGasTransitionSpec
    extends AnyWordSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val zeroBlock: BigInt = BigInt(100)

  // olympiaGasLimitElasticity is set to Some(2) ON PURPOSE: Olympia Zero's multiplier is 1 whatever the key says
  // (spec 032 Q4), so this suite would fail if the London one-shot 2x scaling ever reached the ETC fee market.
  implicit val config: BlockchainConfig = blockchainConfig
    .withUpdatedForkBlocks(_.copy(olympiaGasLimitElasticity = Some(2)))
    .copy(etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(zeroBlock))))

  private val SpiralGasLimit: BigInt = BigInt(8_000_000)
  private val OperatorGasTarget60M: BigInt = BigInt(60_000_000)
  private val ZeroBaseFee: BigInt = BaseFeeCalculator.PinnedZeroBaseFee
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

  private def zeroHeader(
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
      calculateGasLimit(
        com.chipprbots.ethereum.Fixtures.Blocks.ValidBlock.header.copy(
          number = com.chipprbots.ethereum.domain.BlockNumber((blockNumber - 1).max(0)),
          gasLimit = com.chipprbots.ethereum.domain.GasAmount(parentGas)
        ),
        blockNumber,
        com.chipprbots.ethereum.domain.Timestamp(0L)
      )

  "Spiral-to-Olympia Zero gas transition (EIP-7935)" when {

    "operator has gasLimitTarget = 8M (legacy Spiral node config)" should {

      "keep gas flat at 8M for all pre-Olympia Zero Zero Spiral blocks" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        for blockNum <- Seq(BigInt(0), zeroBlock - 10, zeroBlock - 2, zeroBlock - 1) do
          withClue(s"block $blockNum: ") {
            legacyMiner.calcGasLimit(SpiralGasLimit, blockNum) shouldBe SpiralGasLimit
          }
      }

      "stay at 8M at the Olympia Zero activation block: EIP-7935's schedule is off on ETC (spec 032 T042)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        // Before T042 the fork schedule's olympiaGasTarget (60M) overrode the operator from Olympia on and this block
        // stepped up to StepOneGasLimit. EIP-7935 is assigned to no ETC fork, so the operator's target holds.
        legacyMiner.calcGasLimit(SpiralGasLimit, zeroBlock) shouldBe SpiralGasLimit
        legacyMiner.calcGasLimit(SpiralGasLimit, zeroBlock + 1000) shouldBe SpiralGasLimit
      }

      "converge to 60M in 2,055 blocks once the operator sets gasLimitTarget = 60M" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val explicitMiner = new TestableGen(OperatorGasTarget60M)
        val threshold = OperatorGasTarget60M * 99 / 100
        var gas = SpiralGasLimit
        var blocks = 0
        while gas < threshold && blocks < 10_000 do
          gas = explicitMiner.calcGasLimit(gas, zeroBlock + blocks)
          blocks += 1
        gas should be >= threshold
        blocks shouldBe 2055
        explicitMiner.calcGasLimit(SpiralGasLimit, zeroBlock) shouldBe StepOneGasLimit
      }

      "follow the operator's target, not a fork-schedule target, after Olympia Zero" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        config.forkBlockNumbers.gasLimitAdjustmentStartAt(zeroBlock) shouldBe None
        val legacy = (0 until 200).scanLeft(SpiralGasLimit)((g, i) => legacyMiner.calcGasLimit(g, zeroBlock + i))
        legacy.distinct shouldBe Seq(SpiralGasLimit)
      }
    }

    "end-to-end miner/validator consistency at the fork boundary" should {

      "accept a Spiral block with 8M gas limit (pre-Olympia Zero baseline)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(zeroBlock - 2, SpiralGasLimit, timestamp = 1000L)
        val child = spiralHeader(zeroBlock - 1, SpiralGasLimit, timestamp = 2000L).copy(
          parentHash = parent.hash
        )
        validate(child, parent) shouldBe Right(BlockHeaderValid)
      }

      "accept the first Olympia Zero block with 1/1024-stepped gas limit from legacy miner" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(zeroBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val generatedGas = legacyMiner.calcGasLimit(SpiralGasLimit, zeroBlock)
        val child = zeroHeader(
          number = zeroBlock,
          gasLimit = generatedGas,
          baseFee = ZeroBaseFee,
          parentHash = parent.hash.value,
          timestamp = 2000L
        )
        validate(child, parent) shouldBe Right(BlockHeaderValid)
      }

      "accept the second Olympia Zero block with continued 1/1024 step and the pinned baseFee" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val spiralParent = spiralHeader(zeroBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val firstZero = zeroHeader(
          number = zeroBlock,
          gasLimit = StepOneGasLimit,
          baseFee = ZeroBaseFee,
          parentHash = spiralParent.hash.value,
          timestamp = 2000L
        )
        val secondGas = legacyMiner.calcGasLimit(StepOneGasLimit, zeroBlock + 1)
        val expectedBaseFee = BaseFeeCalculator.calcBaseFee(firstZero, config)
        expectedBaseFee shouldBe ZeroBaseFee
        val secondZero = zeroHeader(
          number = zeroBlock + 1,
          gasLimit = secondGas,
          baseFee = expectedBaseFee,
          parentHash = firstZero.hash.value,
          timestamp = 3000L
        )
        validate(secondZero, firstZero) shouldBe Right(BlockHeaderValid)
      }

      "reject a 2× gas jump at Olympia Zero activation (ETH London semantics must not apply to ETC)" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val parent = spiralHeader(zeroBlock - 1, SpiralGasLimit, timestamp = 1000L)
        val doubledGas = zeroHeader(
          number = zeroBlock,
          gasLimit = SpiralGasLimit * 2,
          baseFee = ZeroBaseFee,
          parentHash = parent.hash.value,
          timestamp = 2000L
        )
        validate(doubledGas, parent) shouldBe Left(HeaderGasLimitError)
      }
    }

    "fork gas schedule override/fallback behavior" should {

      "gasLimitAdjustmentStartAt overrides operator gasLimitTarget — 60M config ignored before Olympia Zero when schedule set" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val configWithSpiralSchedule = config.withUpdatedForkBlocks(
          _.copy(
            spiralBlockNumber = BigInt(0),
            spiralGasTarget = Some(BigInt(8_000_000))
          )
        )
        val minerWith60MConfig = new TestableGen(BigInt(60_000_000))
        val preZeroBlock = zeroBlock - 1
        val result = minerWith60MConfig.calcGasLimit(SpiralGasLimit, preZeroBlock)(using configWithSpiralSchedule)
        result shouldBe SpiralGasLimit
      }

      "falls back to miningConfig.gasLimitTarget when gasLimitAdjustmentStartAt returns None" taggedAs (
        UnitTest,
        OlympiaTest,
        ConsensusTest
      ) in {
        val configNoSchedule = config.withUpdatedForkBlocks(_.copy(spiralGasTarget = None))
        val minerWith60MConfig = new TestableGen(BigInt(60_000_000))
        val preZeroBlock = zeroBlock - 1
        val result = minerWith60MConfig.calcGasLimit(SpiralGasLimit, preZeroBlock)(using configNoSchedule)
        result should be > SpiralGasLimit
      }
    }
  }
// scalastyle:on magic.number
