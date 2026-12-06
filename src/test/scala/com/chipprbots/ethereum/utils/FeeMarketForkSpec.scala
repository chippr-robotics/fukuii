package com.chipprbots.ethereum.utils

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.BlockchainConfigForEvm
import com.chipprbots.ethereum.vm.EvmConfig

/** Spec 032 slice 2 (FR-008): ETH London has its own key, `london-block-number`, and one seam,
  * `BlockchainConfig.isFeeMarketActive`, answers "is EIP-1559 on" for both chain families. The slice is inert: every
  * shipped chain conf answers exactly what it answered when `olympia-block-number` doubled as London on ETH.
  */
class FeeMarketForkSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot: TypesafeConfig =
    ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()

  private def rawChain(name: String): TypesafeConfig = shippedRoot.getConfig(s"fukuii.blockchains.$name")

  private def shippedChain(name: String): BlockchainConfig = BlockchainConfig.fromRawConfig(rawChain(name))

  private val Unscheduled = BigInt(Long.MaxValue)
  private val Sentinel = BigInt("1000000000000000000")
  private val T0 = Timestamp(0L)

  /** London's block on each shipped ETH-family chain: the value `olympia-block-number` held before this slice (hive's
    * 10^18 is now an absent key, Long.MaxValue: both unscheduled; see the hive tests below).
    */
  private val ShippedLondon: Seq[(String, BigInt)] =
    Seq("eth" -> BigInt(12_965_000), "sepolia" -> 0, "hoodi" -> 0, "plataberget" -> 0, "hive" -> Unscheduled)

  private val EtcFamilyChains: Seq[String] = Seq("etc", "mordor", "gorgoroth")

  "every ETH-family shipped chain conf" should "set London in london-block-number, at the block it had before" taggedAs (
    UnitTest
  ) in {
    ShippedLondon.foreach { case (name, london) =>
      withClue(s"$name: ") {
        val config = shippedChain(name)
        config.networkType shouldBe NetworkType.ETH
        config.forkBlockNumbers.londonBlockNumber shouldBe london
        rawChain(name).hasPath(BlockchainConfig.OlympiaKey) shouldBe false
      }
    }
  }

  it should "answer isFeeMarketActive at London, and not one block before it" taggedAs (UnitTest) in {
    val eth = shippedChain("eth")
    eth.isFeeMarketActive(12_964_999, T0) shouldBe false
    eth.isFeeMarketActive(12_965_000, T0) shouldBe true
    eth.feeMarketActivatesAt(12_964_999, T0, 12_965_000, T0) shouldBe true
    eth.feeMarketActivatesAt(12_965_000, T0, 12_965_001, T0) shouldBe false
    shippedChain("sepolia").isFeeMarketActive(0, T0) shouldBe true
  }

  "every ETC-family shipped chain conf" should "set neither olympia-block-number nor London (spec 032 slice 6)" taggedAs (
    UnitTest
  ) in {
    EtcFamilyChains.foreach { name =>
      withClue(s"$name: ") {
        val config = shippedChain(name)
        config.networkType shouldBe NetworkType.ETC
        rawChain(name).hasPath(BlockchainConfig.OlympiaKey) shouldBe false
        rawChain(name).hasPath(BlockchainConfig.LondonKey) shouldBe false
        config.forkBlockNumbers.londonBlockNumber shouldBe Unscheduled
        // The ETC arm is Olympia Zero's activation, nothing else (spec 032 T060 retired Olympia's arm): unscheduled.
        config.isFeeMarketActive(Sentinel - 1, T0) shouldBe false
        config.isFeeMarketActive(Sentinel, T0) shouldBe false
        config.isFeeMarketActive(BigInt(Long.MaxValue), Timestamp(Long.MaxValue)) shouldBe false
      }
    }
  }

  // ── the deprecated alias ────────────────────────────────────────────────────

  private def ethWith(london: Option[String], olympia: Option[String]): TypesafeConfig =
    val base = rawChain("eth").withoutPath(BlockchainConfig.LondonKey).withoutPath(BlockchainConfig.OlympiaKey)
    val withLondon =
      london.fold(base)(v => base.withValue(BlockchainConfig.LondonKey, ConfigValueFactory.fromAnyRef(v)))
    olympia.fold(withLondon)(v => withLondon.withValue(BlockchainConfig.OlympiaKey, ConfigValueFactory.fromAnyRef(v)))

  /** `c` without Arrow and Gray Glacier: they follow London in go-ethereum's fork order, which refuses them with London
    * unscheduled or above them (B-720).
    */
  private def withoutGlaciers(c: TypesafeConfig): TypesafeConfig =
    c.withoutPath("arrow-glacier-block-number").withoutPath("gray-glacier-block-number")

  "olympia-block-number on an ETH-family chain" should "still be read as London, for one release" taggedAs (UnitTest) in {
    val viaAlias = BlockchainConfig.fromRawConfig(ethWith(london = None, olympia = Some("12965000")))
    viaAlias.forkBlockNumbers.londonBlockNumber shouldBe BigInt(12_965_000)
    viaAlias.forkBlockNumbers shouldBe shippedChain("eth").forkBlockNumbers
  }

  it should "be accepted beside london-block-number when the two agree" taggedAs (UnitTest) in {
    val both = BlockchainConfig.fromRawConfig(ethWith(london = Some("12965000"), olympia = Some("12965000")))
    both.forkBlockNumbers shouldBe shippedChain("eth").forkBlockNumbers
  }

  it should "be refused when it disagrees with london-block-number" taggedAs (UnitTest) in {
    val error = intercept[IllegalArgumentException](
      BlockchainConfig.fromRawConfig(ethWith(london = Some("12965000"), olympia = Some("0")))
    )
    error.getMessage should include(BlockchainConfig.LondonKey)
    error.getMessage should include(BlockchainConfig.OlympiaKey)
  }

  it should "leave London unscheduled when neither key is set" taggedAs (UnitTest) in {
    // Without its timestamp forks: go-ethereum CheckConfigForkOrder refuses Shanghai without London (B-705).
    val preMerge = Seq("shanghai", "cancun", "prague", "osaka", "bpo1", "bpo2")
      .foldLeft(withoutGlaciers(ethWith(None, None)))((c, fork) => c.withoutPath(s"$fork-timestamp"))
    BlockchainConfig.fromRawConfig(preMerge).forkBlockNumbers.londonBlockNumber shouldBe Unscheduled
    intercept[IllegalArgumentException](
      BlockchainConfig.fromRawConfig(withoutGlaciers(ethWith(None, None)))
    ).getMessage should include(
      "london-block-number is not scheduled, but shanghai-timestamp is scheduled"
    )
  }

  // ── hive (forge S1): hive builds clients/fukuii with its own copy of fukuii.sh, which may be the pre-FR-008 one ───

  private def hiveWith(key: String, value: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(
      HiveForkShapes.preLondonAtGenesis(rawChain("hive")).withValue(key, ConfigValueFactory.fromAnyRef(value))
    )

  "the shipped hive conf" should "declare no London, so an old fukuii.sh's olympia-block-number still starts" taggedAs (
    UnitTest
  ) in {
    rawChain("hive").hasPath(BlockchainConfig.LondonKey) shouldBe false
    rawChain("hive").hasPath(BlockchainConfig.OlympiaKey) shouldBe false
    val viaOldScript = hiveWith(BlockchainConfig.OlympiaKey, "0") // pre-FR-008 fukuii.sh, HIVE_FORK_LONDON=0
    viaOldScript.forkBlockNumbers.londonBlockNumber shouldBe BigInt(0)
  }

  it should "take London from london-block-number, as this repository's fukuii.sh sets it" taggedAs (UnitTest) in {
    val viaNewScript = hiveWith(BlockchainConfig.LondonKey, "0")
    viaNewScript.forkBlockNumbers.londonBlockNumber shouldBe BigInt(0)
    viaNewScript.forkBlockNumbers shouldBe hiveWith(BlockchainConfig.OlympiaKey, "0").forkBlockNumbers
  }

  // ── a value that is not a block number is refused (forge N4) ──────────────────

  "an unparsable London block" should "be refused on ETH, under either key" taggedAs (UnitTest) in {
    for
      key <- Seq(BlockchainConfig.LondonKey, BlockchainConfig.OlympiaKey)
      bad <- Seq("", "x", "-1", "12965000x")
    do
      withClue(s"$key = '$bad': ") {
        val error = intercept[IllegalArgumentException](
          BlockchainConfig.fromRawConfig(
            ethWith(None, None).withValue(
              key,
              ConfigValueFactory.fromAnyRef(bad)
            )
          )
        )
        error.getMessage should include(key)
      }
  }

  it should "be refused on ETC as london-block-number, whatever its value" taggedAs (UnitTest) in {
    Seq("", "x", "0").foreach { bad =>
      withClue(s"'$bad': ") {
        intercept[IllegalArgumentException](
          BlockchainConfig.fromRawConfig(
            rawChain("etc").withValue(BlockchainConfig.LondonKey, ConfigValueFactory.fromAnyRef(bad))
          )
        ).getMessage should include(BlockchainConfig.LondonKey)
      }
    }
  }

  "london-block-number on an ETC chain" should "be refused, naming Olympia Zero's keys" taggedAs (UnitTest) in {
    val conf = rawChain("etc").withValue(BlockchainConfig.LondonKey, ConfigValueFactory.fromAnyRef("0"))
    val error = intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf))
    error.getMessage should include(BlockchainConfig.LondonKey)
    error.getMessage should include("olympia-zero-block-number")
  }

  // ── olympia-block-number on ETC: the retired Olympia bundle (spec 032 slice 6) ─────────────────

  private def etcFamilyWithOlympia(name: String, value: String): TypesafeConfig =
    rawChain(name).withValue(BlockchainConfig.OlympiaKey, ConfigValueFactory.fromAnyRef(value))

  "olympia-block-number on an ETC chain" should "be refused at load, naming the keys that replace it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for
      name <- EtcFamilyChains
      value <- Seq("0", "1", "30000000", "999999999999999999", "1000000000000000001", "9223372036854775807", "x", "")
    do
      withClue(s"$name, olympia-block-number = '$value': ") {
        val error =
          intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(etcFamilyWithOlympia(name, value)))
        val message = error.getMessage
        message should include(BlockchainConfig.OlympiaKey)
        Seq("bastion-block-number", "bastion-timestamp", "olympia-zero-block-number", "olympia-zero-timestamp")
          .foreach(key => message should include(key))
      }
  }

  it should "load, ignored, when it is the 10^18 sentinel every shipped ETC conf carried, and change nothing" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    EtcFamilyChains.foreach { name =>
      withClue(s"$name: ") {
        val withSentinel =
          BlockchainConfig.fromRawConfig(etcFamilyWithOlympia(name, BlockchainConfig.OlympiaUnscheduled))
        // DaoForkConfig has no structural equality; everything else is compared whole.
        withSentinel.copy(daoForkConfig = None) shouldBe shippedChain(name).copy(daoForkConfig = None)
        withSentinel.daoForkConfig.map(_.forkBlockNumber) shouldBe shippedChain(name).daoForkConfig.map(
          _.forkBlockNumber
        )
        withSentinel.etcForkSchedule.isEmpty shouldBe true
      }
    }
  }

  /** HOCON as an operator types it: the value unquoted, an integer rather than a string (forge review N5). */
  private def etcWithUnquoted(line: String): TypesafeConfig =
    ConfigFactory.parseString(line).withFallback(rawChain("etc")).resolve()

  it should "load the sentinel written as an unquoted integer, with Olympia Zero unscheduled: no fee market, ever" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val raw = etcWithUnquoted(s"${BlockchainConfig.OlympiaKey} = 1000000000000000000")
    raw.getValue(BlockchainConfig.OlympiaKey).valueType shouldBe com.typesafe.config.ConfigValueType.NUMBER
    val config = BlockchainConfig.fromRawConfig(raw)
    config.etcForkSchedule.olympiaZero shouldBe None
    config.forkBlockNumbers.londonBlockNumber shouldBe Unscheduled
    Seq(Sentinel - 1, Sentinel, BigInt(Long.MaxValue)).foreach(n => config.isFeeMarketActive(n, T0) shouldBe false)
    config.copy(daoForkConfig = None) shouldBe shippedChain("etc").copy(daoForkConfig = None)
  }

  it should "load the sentinel beside a scheduled Olympia Zero, which alone decides the fee market" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val config = BlockchainConfig.fromRawConfig(
      etcWithUnquoted(s"${BlockchainConfig.OlympiaKey} = 1000000000000000000\nolympia-zero-block-number = 25000000")
    )
    config.etcForkSchedule.olympiaZero shouldBe Some(ForkActivation.AtBlock(25_000_000))
    config.isFeeMarketActive(24_999_999, T0) shouldBe false
    config.isFeeMarketActive(25_000_000, T0) shouldBe true
    config.isFeeMarketActive(Sentinel, T0) shouldBe true
  }

  it should "refuse any other unquoted integer, and accept the sentinel padded with spaces" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    Seq("0", "30000000", "1000000000000000001").foreach { value =>
      withClue(s"olympia-block-number = $value: ") {
        intercept[IllegalArgumentException](
          BlockchainConfig.fromRawConfig(etcWithUnquoted(s"${BlockchainConfig.OlympiaKey} = $value"))
        ).getMessage should include("olympia-zero-block-number")
      }
    }
    BlockchainConfig
      .fromRawConfig(etcFamilyWithOlympia("etc", " 1000000000000000000 "))
      .etcForkSchedule
      .isEmpty shouldBe true
  }

  it should "be accepted on ETH whatever it holds that London accepts (the B-702 alias), not refused as on ETC" taggedAs (
    UnitTest
  ) in {
    BlockchainConfig
      .fromRawConfig(withoutGlaciers(ethWith(None, Some("30000000"))))
      .forkBlockNumbers
      .londonBlockNumber shouldBe
      BigInt(30_000_000)
  }

  // ── the seam reads one field per family ─────────────────────────────────────

  private val ethInCode: BlockchainConfig = shippedChain("eth").withUpdatedForkBlocks(_.copy(londonBlockNumber = 10))
  private val etcInCode: BlockchainConfig = shippedChain("etc")
    .withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    .copy(etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(10))))

  "isFeeMarketActive" should "read London on ETH" taggedAs (UnitTest) in {
    ethInCode.isFeeMarketActive(9, T0) shouldBe false
    ethInCode.isFeeMarketActive(10, T0) shouldBe true
  }

  it should "read Olympia Zero on ETC, whatever londonBlockNumber holds" taggedAs (UnitTest) in {
    etcInCode.isFeeMarketActive(9, T0) shouldBe false
    etcInCode.isFeeMarketActive(10, T0) shouldBe true
  }

  it should "read Olympia Zero's timestamp on ETC when it activates by time, and no timestamp on ETH" taggedAs (
    UnitTest
  ) in {
    ethInCode.isFeeMarketActive(9, Timestamp(-1L)) shouldBe false
    val byTime =
      etcInCode.copy(etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtTimestamp(1000L))))
    byTime.isFeeMarketActive(10, Timestamp(999L)) shouldBe false
    byTime.isFeeMarketActive(10, Timestamp(1000L)) shouldBe true
  }

  // ── EvmConfig's slot 17 by chain family (T023) ──────────────────────────────

  "EvmConfig.forBlock" should "take London's builder at London on the shipped ETH conf" taggedAs (UnitTest, VMTest) in {
    val eth = BlockchainConfigForEvm(shippedChain("eth"))
    EvmConfig.forBlock(12_964_999, eth).opCodeList shouldBe EvmConfig.forBlock(12_244_000, eth).opCodeList // Berlin
    EvmConfig.forBlock(12_965_000, eth).opCodeList shouldBe EvmConfig.LondonOpCodes
  }

  it should "take no slot-17 builder on an ETC conf: the ETC ladder ends at Spiral (spec 032 T060)" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val etc = BlockchainConfigForEvm(shippedChain("etc"))
    EvmConfig.forBlock(19_250_000, etc).opCodeList shouldBe EvmConfig.SpiralOpCodes
    EvmConfig.forBlock(30_000_000, etc).opCodeList shouldBe EvmConfig.SpiralOpCodes
  }

  it should "choose by network type, not by where Spiral sits" taggedAs (UnitTest, VMTest) in {
    // The inference this replaced (`spiral > olympia` means ETH) answered the retired Olympia for an ETH config with
    // Spiral at or before London, and London for an ETC config with Spiral after Olympia. No shipped conf is either.
    val ethSpiralFirst = BlockchainConfigForEvm(ethInCode.withUpdatedForkBlocks(_.copy(spiralBlockNumber = 0)))
    EvmConfig.forBlock(10, ethSpiralFirst).opCodeList shouldBe EvmConfig.LondonOpCodes
    // an ETC config with London at genesis: London's builder is never taken on ETC
    val etcWithLondon = BlockchainConfigForEvm(etcInCode) // shipped Spiral (19,250,000)
    EvmConfig.forBlock(10, etcWithLondon).opCodeList should not be EvmConfig.LondonOpCodes
  }
