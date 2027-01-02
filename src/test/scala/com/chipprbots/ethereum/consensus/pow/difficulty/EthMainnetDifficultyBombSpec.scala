package com.chipprbots.ethereum.consensus.pow.difficulty

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config.blockchains

/** Ethereum mainnet's difficulty at and around each bomb delay, on the shipped `eth-chain.conf` (B-1315).
  *
  * The expected values are mainnet's own headers, not this client's output: number, timestamp, difficulty and ommers of
  * each block and its parent, from the AWS public blockchain dataset (`s3://aws-public-blockchain/v1.0/eth/blocks`).
  * That dataset stores the difficulty as a double, exact only below 2^53, so the full value of each later block was
  * recomputed from genesis with go-ethereum's rules. The recomputed chain agrees with the dataset at all 15,537,394
  * proof-of-work blocks and sums to the terminal block's total difficulty, 58,750,003,716,598,352,816,469.
  */
class EthMainnetDifficultyBombSpec extends AnyFlatSpec with Matchers:

  implicit private val eth: BlockchainConfig = blockchains.blockchains("eth")

  private case class MainnetBlock(
      number: Int,
      parentTime: Long,
      parentDifficulty: String,
      parentHasOmmers: Boolean,
      time: Long,
      difficulty: String
  )

  // Around each activation, and on both sides of a 100,000-block step of the bomb under each new delay (13,700,000,
  // 15,000,000 and 15,100,000): a delay one block off moves the step.
  private val mainnet: Seq[MainnetBlock] = Seq(
    MainnetBlock(4_369_999, 1508131301L, "2993613347578811", false, 1508131303L, "2997274096101735"),
    MainnetBlock(4_370_000, 1508131303L, "2997274096101735", false, 1508131331L, "2994347070619309"),
    MainnetBlock(4_370_001, 1508131331L, "2994347070619309", false, 1508131362L, "2991422903560207"),
    MainnetBlock(7_279_999, 1551383460L, "2961785543514205", false, 1551383501L, "2958546502099724"),
    MainnetBlock(7_280_000, 1551383501L, "2958546502099724", false, 1551383524L, "2957101900364072"),
    MainnetBlock(7_280_001, 1551383524L, "2957101900364072", false, 1551383544L, "2955658004000361"),
    MainnetBlock(9_199_999, 1577953765L, "2465257961147622", false, 1577953806L, "2462196499244987"),
    MainnetBlock(9_200_000, 1577953806L, "2462196499244987", false, 1577953849L, "2458589766091800"),
    MainnetBlock(9_200_001, 1577953849L, "2458589766091800", false, 1577953868L, "2457389282807577"),
    MainnetBlock(12_964_999, 1628166802L, "7742356048949784", false, 1628166812L, "7742493487903256"),
    MainnetBlock(12_965_000, 1628166812L, "7742493487903256", false, 1628166822L, "7742494561645080"),
    MainnetBlock(12_965_001, 1628166822L, "7742494561645080", false, 1628166835L, "7742495635386904"),
    MainnetBlock(13_699_999, 1638070188L, "10598680651870463", false, 1638070191L, "10603993227860981"),
    MainnetBlock(13_700_000, 1638070191L, "10603993227860981", false, 1638070201L, "10604268105767925"),
    MainnetBlock(13_772_999, 1639079700L, "11869544073827424", false, 1639079715L, "11869818951734368"),
    MainnetBlock(13_773_000, 1639079715L, "11869818951734368", false, 1639079723L, "11875615030204850"),
    MainnetBlock(13_773_001, 1639079723L, "11875615030204850", false, 1639079742L, "11869816658488839"),
    MainnetBlock(14_999_999, 1655778488L, "13822110025296947", false, 1655778490L, "13829958614085512"),
    MainnetBlock(15_000_000, 1655778490L, "13829958614085512", false, 1655778500L, "13832157637341064"),
    MainnetBlock(15_049_999, 1656586412L, "14301309434301090", false, 1656586434L, "14296525396309425"),
    MainnetBlock(15_050_000, 1656586434L, "14296525396309425", true, 1656586444L, "14303523301469775"),
    MainnetBlock(15_050_001, 1656586444L, "14303523301469775", false, 1656586446L, "14310524623576004"),
    MainnetBlock(15_099_999, 1657257439L, "11774941303719872", false, 1657257445L, "11780707966647512"),
    MainnetBlock(15_100_000, 1657257445L, "11780707966647512", false, 1657257464L, "11774990027574041"),
    MainnetBlock(15_537_393, 1663224156L, "11049842297455506", false, 1663224162L, "11055787484078698")
  )

  private def computed(v: MainnetBlock)(implicit config: BlockchainConfig): Difficulty =
    val parent = Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(v.number - 1),
      unixTimestamp = Timestamp(v.parentTime),
      difficulty = Difficulty(BigInt(v.parentDifficulty)),
      ommersHash = BlockHash(if v.parentHasOmmers then ByteString(new Array[Byte](32)) else BlockHeader.EmptyOmmers)
    )
    DifficultyCalculator.calculateDifficulty(v.number, Timestamp(v.time), parent)

  "The difficulty calculator" should "reproduce Ethereum mainnet's headers around every bomb delay" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    mainnet.foreach { v =>
      withClue(s"block ${v.number}: ")(computed(v) shouldBe Difficulty(BigInt(v.difficulty)))
    }
  }

  it should "need each of the London, Arrow Glacier and Gray Glacier delays" taggedAs (UnitTest, ConsensusTest) in {
    val unscheduled = BigInt(Long.MaxValue)
    val forks = eth.forkBlockNumbers
    Seq(
      12_965_000 -> forks.copy(londonBlockNumber = unscheduled),
      13_773_000 -> forks.copy(arrowGlacierBlockNumber = unscheduled),
      15_050_000 -> forks.copy(grayGlacierBlockNumber = unscheduled)
    ).foreach { case (activation, without) =>
      val v = mainnet.find(_.number == activation).get
      withClue(s"block $activation without its delay: ") {
        computed(v)(using eth.copy(forkBlockNumbers = without)) should not be Difficulty(BigInt(v.difficulty))
      }
    }
  }

  it should "compute the bomb's doubling on both sides of a step under each new delay" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // The bomb steps where `number - delay` is a multiple of 100,000: the block before the step has half its bomb.
    def bomb(number: Int): BigInt =
      val v = mainnet.find(_.number == number).get
      val parent = BigInt(v.parentDifficulty)
      val ommers = if v.parentHasOmmers then 2 else 1
      computed(v).value - (parent + parent / 2048 * (ommers - (v.time - v.parentTime) / 9).max(-99))
    Seq(13_700_000, 15_000_000, 15_100_000).foreach { step =>
      withClue(s"step at $step: ")(bomb(step) shouldBe bomb(step - 1) * 2)
    }
  }
