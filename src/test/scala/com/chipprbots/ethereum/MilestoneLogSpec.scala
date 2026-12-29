package com.chipprbots.ethereum

import scala.jdk.CollectionConverters.*

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueType
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.console.ChainFacts
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

// scalastyle:off magic.number
class MilestoneLogSpec extends AnyFlatSpec with Matchers:

  "MilestoneLog.formatMilestones" should "show '[]' when all blocks are Long.MaxValue" taggedAs UnitTest in {
    val empty = ForkBlockNumbers.Empty.copy(frontierBlockNumber = Long.MaxValue)
    MilestoneLog.formatMilestones(empty) shouldBe "[]"
  }

  it should "include Frontier when set to 0" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty
    val result = MilestoneLog.formatMilestones(forks)
    result should include("Frontier:0")
  }

  it should "omit forks set to Long.MaxValue" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty // only Frontier=0, rest=Long.MaxValue
    val result = MilestoneLog.formatMilestones(forks)
    (result should not).include("Homestead")
    (result should not).include("London")
  }

  it should "include London when activated" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty.copy(londonBlockNumber = BigInt(12_965_000))
    val result = MilestoneLog.formatMilestones(forks)
    result should include("London:12965000")
  }

  it should "not list the retired Olympia bundle (spec 032 slice 6)" taggedAs UnitTest in {
    (MilestoneLog.formatMilestones(ForkBlockNumbers.Empty.copy(londonBlockNumber = 0)) should not).include("Olympia")
  }

  it should "wrap output in brackets (Besu format)" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty
    val result = MilestoneLog.formatMilestones(forks)
    result should startWith("[")
    result should endWith("]")
  }

  it should "list milestones in order" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty.copy(
      homesteadBlockNumber = BigInt(1_150_000),
      berlinBlockNumber = BigInt(12_244_000),
      spiralBlockNumber = BigInt(19_250_000)
    )
    val result = MilestoneLog.formatMilestones(forks)
    val homesteadIdx = result.indexOf("Homestead")
    val berlinIdx = result.indexOf("Berlin")
    val spiralIdx = result.indexOf("Spiral")

    homesteadIdx should be >= 0
    homesteadIdx should be < berlinIdx
    berlinIdx should be < spiralIdx
  }

  it should "produce correct milestone output for ETC mainnet" taggedAs UnitTest in {
    // Block numbers sourced from core-geth params/config_classic.go
    // ETH-only forks (EIP-106, EIP-161, Byzantium, Constantinople, Istanbul, Petersburg,
    // Muir Glacier, Berlin) use Long.MaxValue — never activated on ETC mainnet
    val forks = ForkBlockNumbers(
      frontierBlockNumber = 0,
      homesteadBlockNumber = 1_150_000,
      eip106BlockNumber = Long.MaxValue,
      eip150BlockNumber = 2_500_000,
      eip155BlockNumber = 3_000_000,
      eip160BlockNumber = 3_000_000,
      eip161BlockNumber = Long.MaxValue,
      difficultyBombPauseBlockNumber = 3_000_000, // ECIP-1010
      difficultyBombContinueBlockNumber = 5_000_000, // ECIP-1010 pause length 2,000,000
      difficultyBombRemovalBlockNumber = 5_900_000, // DisposalBlock
      byzantiumBlockNumber = Long.MaxValue,
      constantinopleBlockNumber = Long.MaxValue,
      istanbulBlockNumber = Long.MaxValue,
      atlantisBlockNumber = 8_772_000,
      aghartaBlockNumber = 9_573_000,
      phoenixBlockNumber = 10_500_839,
      petersburgBlockNumber = Long.MaxValue,
      ecip1099BlockNumber = 11_700_000,
      muirGlacierBlockNumber = Long.MaxValue,
      magnetoBlockNumber = 13_189_133,
      berlinBlockNumber = Long.MaxValue,
      mystiqueBlockNumber = 14_525_000,
      spiralBlockNumber = 19_250_000
    )
    val result = MilestoneLog.formatMilestones(forks)
    result should include("Frontier:0")
    result should include("Homestead:1150000")
    result should include("EIP-150:2500000")
    result should include("EIP-155:3000000")
    result should include("DiffBomb-Pause:3000000")
    result should include("DiffBomb-Continue:5000000")
    result should include("DiffBomb-Removal:5900000")
    result should include("Atlantis:8772000")
    result should include("Agharta:9573000")
    result should include("Phoenix:10500839")
    result should include("ECIP-1099:11700000")
    result should include("Magneto:13189133")
    result should include("Mystique:14525000")
    result should include("Spiral:19250000")
    (result should not).include("Olympia")
    (result should not).include("Byzantium")
    (result should not).include("Constantinople")
    (result should not).include("Muir Glacier")
    (result should not).include("Berlin")
  }

  it should "produce correct milestone output for Mordor testnet" taggedAs UnitTest in {
    // Block numbers sourced from core-geth params/config_mordor.go
    // All genesis forks (Frontier through Atlantis) activated at block 0
    // ETH-only forks use Long.MaxValue — never activated on Mordor
    val forks = ForkBlockNumbers(
      frontierBlockNumber = 0,
      homesteadBlockNumber = 0,
      eip106BlockNumber = Long.MaxValue,
      eip150BlockNumber = 0,
      eip155BlockNumber = 0,
      eip160BlockNumber = 0,
      eip161BlockNumber = Long.MaxValue,
      difficultyBombPauseBlockNumber = 0,
      difficultyBombContinueBlockNumber = 0,
      difficultyBombRemovalBlockNumber = 0,
      byzantiumBlockNumber = Long.MaxValue,
      constantinopleBlockNumber = Long.MaxValue,
      istanbulBlockNumber = Long.MaxValue,
      atlantisBlockNumber = 0,
      aghartaBlockNumber = 301_243,
      phoenixBlockNumber = 999_983,
      petersburgBlockNumber = Long.MaxValue,
      ecip1099BlockNumber = 2_520_000,
      muirGlacierBlockNumber = Long.MaxValue,
      magnetoBlockNumber = 3_985_893,
      berlinBlockNumber = Long.MaxValue,
      mystiqueBlockNumber = 5_520_000,
      spiralBlockNumber = 9_957_000
    )
    val result = MilestoneLog.formatMilestones(forks)
    result should include("Frontier:0")
    result should include("Homestead:0")
    result should include("EIP-150:0")
    result should include("Atlantis:0")
    result should include("Agharta:301243")
    result should include("Phoenix:999983")
    result should include("ECIP-1099:2520000")
    result should include("Magneto:3985893")
    result should include("Mystique:5520000")
    result should include("Spiral:9957000")
    (result should not).include("Olympia")
    (result should not).include("Byzantium")
    (result should not).include("Berlin")
    (result should not).include("Muir Glacier")
  }

  it should "include all 24 named milestones in the ETC mainnet-equivalent config" taggedAs UnitTest in {
    val forks = ForkBlockNumbers(
      frontierBlockNumber = 0,
      homesteadBlockNumber = 1_150_000,
      eip106BlockNumber = 2_463_000,
      eip150BlockNumber = 2_500_000,
      eip155BlockNumber = 3_000_000,
      eip160BlockNumber = 3_000_000,
      eip161BlockNumber = 3_000_000,
      difficultyBombPauseBlockNumber = 3_000_000,
      difficultyBombContinueBlockNumber = 5_900_000,
      difficultyBombRemovalBlockNumber = 5_900_000,
      byzantiumBlockNumber = 8_772_000,
      constantinopleBlockNumber = 9_573_000,
      istanbulBlockNumber = 10_500_839,
      atlantisBlockNumber = 8_772_000,
      aghartaBlockNumber = 9_573_000,
      phoenixBlockNumber = 10_500_839,
      petersburgBlockNumber = 9_573_000,
      ecip1099BlockNumber = 11_700_000,
      muirGlacierBlockNumber = Long.MaxValue,
      magnetoBlockNumber = 13_189_133,
      berlinBlockNumber = 13_189_133,
      mystiqueBlockNumber = 14_525_000,
      spiralBlockNumber = 19_250_000
    )
    val result = MilestoneLog.formatMilestones(forks)
    result should include("Frontier:0")
    result should include("Homestead:1150000")
    result should include("Spiral:19250000")
    (result should not).include("Olympia") // not activated
    (result should not).include("Muir Glacier") // not activated
  }

  // Spec 027 T063: the TUI's Chain view reads the names (ChainFacts); the visibility widens, the list does not change.
  "MilestoneLog.blockLadder" should "be readable from com.chipprbots.ethereum, in order, with every name" taggedAs UnitTest in {
    val forks = ForkBlockNumbers.Empty.copy(homesteadBlockNumber = BigInt(1_150_000), spiralBlockNumber = BigInt(7))
    val named = MilestoneLog.blockLadder(forks)
    named.map(_._1) shouldBe Seq(
      "Frontier",
      "Homestead",
      "EIP-106",
      "EIP-150",
      "EIP-155",
      "EIP-160",
      "EIP-161",
      "DiffBomb-Pause",
      "DiffBomb-Continue",
      "DiffBomb-Removal",
      "Byzantium",
      "Constantinople",
      "Istanbul",
      "Atlantis",
      "Agharta",
      "Phoenix",
      "Petersburg",
      "ECIP-1099",
      "Muir Glacier",
      "Magneto",
      "Berlin",
      "London",
      "Mystique",
      "Spiral"
    )
    named.toMap.apply("Homestead") shouldBe BigInt(1_150_000)
    named.toMap.apply("Spiral") shouldBe BigInt(7)
    named.toMap.get("Olympia") shouldBe None // retired, spec 032 slice 6
    // formatMilestones is the same list, filtered.
    MilestoneLog.formatMilestones(forks) shouldBe "[Frontier:0, Homestead:1150000, Spiral:7]"
  }

  // B-716: one list of names for the startup log and the TUI's Chain view, the forks after Spiral and the ETH timestamp
  // forks included.
  "MilestoneLog.namedMilestones" should "name ETC's forks after Spiral, by block, by timestamp or unscheduled" taggedAs UnitTest in {
    val schedule = EtcForkSchedule(
      wasp = Some(ForkActivation.AtBlock(10)),
      stinger = None
    )
    val forks = ForkBlockNumbers.Empty.copy(spiralBlockNumber = BigInt(5))
    val named = MilestoneLog.namedMilestones(forks, schedule, ForkTimestamps(), NetworkType.ETC)
    named.takeRight(2) shouldBe Seq(
      NamedMilestone("Wasp", Some(ForkActivation.AtBlock(10)), MilestoneGroup.EtcAfterSpiral),
      NamedMilestone("Stinger", None, MilestoneGroup.EtcAfterSpiral)
    )
    val byTime = EtcForkSchedule(wasp = Some(ForkActivation.AtTimestamp(1_900_000_000L)))
    MilestoneLog.namedMilestones(forks, byTime, ForkTimestamps(), NetworkType.ETC).takeRight(2).head shouldBe
      NamedMilestone("Wasp", Some(ForkActivation.AtTimestamp(1_900_000_000L)), MilestoneGroup.EtcAfterSpiral)
    named.dropRight(2).map(_.name) shouldBe MilestoneLog.blockLadder(forks).map(_._1)
    // ETH's timestamp forks are not ETC's: an ETC chain lists none of them.
    MilestoneLog
      .namedMilestones(forks, schedule, ForkTimestamps(shanghaiTimestamp = Some(1L)), NetworkType.ETC)
      .map(_.name) should not contain "Shanghai"
  }

  it should "name the draft Elysium only on a chain that schedules it" taggedAs UnitTest in {
    val schedule = EtcForkSchedule(elysium = Some(ForkActivation.AtBlock(300)))
    def after(s: EtcForkSchedule) =
      MilestoneLog
        .namedMilestones(ForkBlockNumbers.Empty, s, ForkTimestamps(), NetworkType.ETC)
        .filter(_.group == MilestoneGroup.EtcAfterSpiral)
    after(schedule).last shouldBe
      NamedMilestone("Elysium", Some(ForkActivation.AtBlock(300)), MilestoneGroup.EtcAfterSpiral)
    after(EtcForkSchedule.Empty).map(_.name) shouldBe Seq("Wasp", "Stinger")
  }

  it should "log ETC's forks after Spiral with how each activates, and leave an unscheduled one out" taggedAs UnitTest in {
    val config = BlockchainConfig
      .fromRawConfig(shipped.getConfig("fukuii.blockchains.etc"))
      .copy(etcForkSchedule =
        EtcForkSchedule(
          wasp = Some(ForkActivation.AtBlock(25_000_000)),
          stinger = None
        )
      )
    val line = MilestoneLog.formatMilestones(config)
    line should endWith("Spiral:19250000, Wasp:25000000]")
    (line should not).include("Stinger")
    val byTime = config.copy(etcForkSchedule =
      EtcForkSchedule(
        wasp = Some(ForkActivation.AtTimestamp(-1L)), // uint64 max: printed unsigned
        stinger = Some(ForkActivation.AtTimestamp(-1L))
      )
    )
    MilestoneLog.formatMilestones(byTime) should endWith(
      "Spiral:19250000, Wasp:time=18446744073709551615, Stinger:time=18446744073709551615]"
    )
  }

  it should "name ETH's timestamp forks, Bogota and BPO3..BPO5 as optional, and log the scheduled ones" taggedAs UnitTest in {
    val sepolia = BlockchainConfig.fromRawConfig(shipped.getConfig("fukuii.blockchains.sepolia"))
    val named = MilestoneLog.namedMilestones(sepolia)
    named.filter(_.group == MilestoneGroup.EthTimestamp).map(_.name) shouldBe
      Seq("Shanghai", "Cancun", "Prague", "Osaka", "Amsterdam", "BPO1", "BPO2")
    named.filter(_.group == MilestoneGroup.EthOptional).map(_.name) shouldBe Seq("Bogota", "BPO3", "BPO4", "BPO5")
    named.map(_.name) should not contain "Wasp"
    val line = MilestoneLog.formatMilestones(sepolia)
    line should include(s"Shanghai:time=${sepolia.forkTimestamps.shanghaiTimestamp.get}")
    line should include(s"London:${sepolia.forkBlockNumbers.londonBlockNumber}")
    val bogota = sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(2_000_000_000L)))
    MilestoneLog.formatMilestones(bogota) should include("Bogota:time=2000000000")
  }

  it should "keep every entry of the old block-only log line, for every shipped chain" taggedAs UnitTest in {
    shippedChainNames.foreach { name =>
      val config = BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))
      def entries(line: String) = line.stripPrefix("[").stripSuffix("]").split(", ").filter(_.nonEmpty).toSeq
      val before = entries(MilestoneLog.formatMilestones(config.forkBlockNumbers))
      val now = entries(MilestoneLog.formatMilestones(config))
      withClue(s"$name: ") {
        // The old line, the block ladder alone, is where it was; what is new follows it.
        now.take(before.size) shouldBe before
        now.drop(before.size).foreach(_ should include(":"))
      }
    }
  }

  it should "be the only source of the names the TUI's Chain view lists, for every shipped chain" taggedAs UnitTest in {
    shippedChainNames.foreach { name =>
      val config = BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))
      val facts = ChainFacts.from(config)
      val listed = facts.forks.map(_.name) ++ facts.notScheduled ++ facts.byTimestamp.map(_.name)
      withClue(s"$name: ") {
        MilestoneLog.namedMilestones(config).map(_.name) should contain allElementsOf listed
      }
    }
  }

  private lazy val shipped = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private def shippedChainNames: Seq[String] =
    shipped
      .getConfig("fukuii.blockchains")
      .root()
      .entrySet()
      .asScala
      .collect { case e if e.getValue.valueType == ConfigValueType.OBJECT => e.getKey }
      .toSeq
      .sorted
// scalastyle:on magic.number
