package com.chipprbots.ethereum.consensus.pow.difficulty

import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.utils.BlockchainConfig

object EthashDifficultyCalculator extends DifficultyCalculator:
  import DifficultyCalculator.*
  private val ExpDifficultyPeriod: Int = 100_000
  private val ByzantiumRelaxDifficulty: BigInt = 3_000_000
  private val ConstantinopleRelaxDifficulty: BigInt = 5_000_000
  private val MuirGlacierRelaxDifficulty: BigInt = 9_000_000
  private val LondonRelaxDifficulty: BigInt = 9_700_000
  private val ArrowGlacierRelaxDifficulty: BigInt = 10_700_000
  private val GrayGlacierRelaxDifficulty: BigInt = 11_400_000

  def calculateDifficulty(blockNumber: BigInt, blockTimestamp: Timestamp, parentHeader: BlockHeader)(implicit
      blockchainConfig: BlockchainConfig
  ): Difficulty =
    import blockchainConfig.forkBlockNumbers.*

    lazy val timestampDiff: Long = blockTimestamp - parentHeader.unixTimestamp

    val parentDiff: BigInt = parentHeader.difficulty.value
    val x: BigInt = parentDiff / DifficultyBoundDivision
    val c: BigInt =
      if blockNumber < homesteadBlockNumber then if blockTimestamp < parentHeader.unixTimestamp + 13 then 1 else -1
      else if blockNumber >= byzantiumBlockNumber || blockNumber >= atlantisBlockNumber then
        val parentUncleFactor = if parentHeader.ommersHash.value == BlockHeader.EmptyOmmers then 1 else 2
        math.max(parentUncleFactor - (timestampDiff / 9), FrontierTimestampDiffLimit)
      else math.max(1 - (timestampDiff / 10), FrontierTimestampDiffLimit)

    val extraDifficulty: BigInt =
      if blockNumber < difficultyBombRemovalBlockNumber then
        // calculate a fake block number for the ice-age delay; the latest active fork decides (go-ethereum ethash
        // CalcDifficulty), and each delay is the total, not an addition to the one before it
        val fakeBlockNumber: BigInt =
          // https://eips.ethereum.org/EIPS/eip-5133
          if blockNumber >= grayGlacierBlockNumber then (blockNumber - GrayGlacierRelaxDifficulty).max(0)
          // https://eips.ethereum.org/EIPS/eip-4345
          else if blockNumber >= arrowGlacierBlockNumber then (blockNumber - ArrowGlacierRelaxDifficulty).max(0)
          // https://eips.ethereum.org/EIPS/eip-3554
          else if blockNumber >= londonBlockNumber then (blockNumber - LondonRelaxDifficulty).max(0)
          // https://eips.ethereum.org/EIPS/eip-2384
          else if blockNumber >= muirGlacierBlockNumber then (blockNumber - MuirGlacierRelaxDifficulty).max(0)
          // https://github.com/ethereum/EIPs/blob/master/EIPS/eip-1234.md
          else if blockNumber >= constantinopleBlockNumber then (blockNumber - ConstantinopleRelaxDifficulty).max(0)
          // https://github.com/ethereum/EIPs/blob/master/EIPS/eip-649.md
          else if blockNumber >= byzantiumBlockNumber then (blockNumber - ByzantiumRelaxDifficulty).max(0)
          else blockNumber

        val difficultyBombExponent = calculateBombExponent(fakeBlockNumber)
        if difficultyBombExponent >= 0 then BigInt(2).pow(difficultyBombExponent)
        else 0
      else 0

    val difficultyWithoutBomb = MinimumDifficulty.max(Difficulty(parentDiff + x * c))
    Difficulty(difficultyWithoutBomb.value + extraDifficulty)

  private def calculateBombExponent(blockNumber: BigInt)(implicit
      blockchainConfig: BlockchainConfig
  ): Int =
    import blockchainConfig.forkBlockNumbers.*
    if blockNumber < difficultyBombPauseBlockNumber then (blockNumber / ExpDifficultyPeriod - 2).toInt
    else if blockNumber < difficultyBombContinueBlockNumber then
      ((difficultyBombPauseBlockNumber / ExpDifficultyPeriod) - 2).toInt
    else
      val delay = (difficultyBombContinueBlockNumber - difficultyBombPauseBlockNumber) / ExpDifficultyPeriod
      ((blockNumber / ExpDifficultyPeriod) - delay - 2).toInt
