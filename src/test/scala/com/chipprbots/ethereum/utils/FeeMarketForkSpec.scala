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

  /** London's block on each shipped ETH-family chain: the value `olympia-block-number` held before this slice. */
  private val ShippedLondon: Seq[(String, BigInt)] =
    Seq("eth" -> BigInt(12_965_000), "sepolia" -> 0, "hoodi" -> 0, "plataberget" -> 0, "hive" -> Sentinel)

  private val EtcFamilyChains: Seq[String] = Seq("etc", "mordor", "gorgoroth")

  "every ETH-family shipped chain conf" should "set London in london-block-number, at the block it had before" taggedAs (
    UnitTest
  ) in {
    ShippedLondon.foreach { case (name, london) =>
      withClue(s"$name: ") {
        val config = shippedChain(name)
        config.networkType shouldBe NetworkType.ETH
        config.forkBlockNumbers.londonBlockNumber shouldBe london
        config.forkBlockNumbers.olympiaBlockNumber shouldBe Unscheduled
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

  "every ETC-family shipped chain conf" should "keep Olympia in olympia-block-number and have no London" taggedAs (
    UnitTest
  ) in {
    EtcFamilyChains.foreach { name =>
      withClue(s"$name: ") {
        val config = shippedChain(name)
        config.networkType shouldBe NetworkType.ETC
        config.forkBlockNumbers.olympiaBlockNumber shouldBe Sentinel
        config.forkBlockNumbers.londonBlockNumber shouldBe Unscheduled
        // The ETC arm is today's olympia-block-number predicate, nothing else (slice 4 moves it to Olympia Zero).
        config.isFeeMarketActive(Sentinel - 1, T0) shouldBe false
        config.isFeeMarketActive(Sentinel, T0) shouldBe true
      }
    }
  }

  // ── the deprecated alias ────────────────────────────────────────────────────

  private def ethWith(london: Option[String], olympia: Option[String]): TypesafeConfig =
    val base = rawChain("eth").withoutPath(BlockchainConfig.LondonKey).withoutPath(BlockchainConfig.OlympiaKey)
    val withLondon =
      london.fold(base)(v => base.withValue(BlockchainConfig.LondonKey, ConfigValueFactory.fromAnyRef(v)))
    olympia.fold(withLondon)(v => withLondon.withValue(BlockchainConfig.OlympiaKey, ConfigValueFactory.fromAnyRef(v)))

  "olympia-block-number on an ETH-family chain" should "still be read as London, for one release" taggedAs (UnitTest) in {
    val viaAlias = BlockchainConfig.fromRawConfig(ethWith(london = None, olympia = Some("12965000")))
    viaAlias.forkBlockNumbers.londonBlockNumber shouldBe BigInt(12_965_000)
    viaAlias.forkBlockNumbers.olympiaBlockNumber shouldBe Unscheduled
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
    BlockchainConfig.fromRawConfig(ethWith(None, None)).forkBlockNumbers.londonBlockNumber shouldBe Unscheduled
  }

  "london-block-number on an ETC chain" should "be refused: ETC's fee market is Olympia's" taggedAs (UnitTest) in {
    val conf = rawChain("etc").withValue(BlockchainConfig.LondonKey, ConfigValueFactory.fromAnyRef("0"))
    val error = intercept[IllegalArgumentException](BlockchainConfig.fromRawConfig(conf))
    error.getMessage should include(BlockchainConfig.LondonKey)
  }

  // ── the seam reads one field per family ─────────────────────────────────────

  private val ethInCode: BlockchainConfig = shippedChain("eth").withUpdatedForkBlocks(
    _.copy(londonBlockNumber = 10, olympiaBlockNumber = 0)
  )
  private val etcInCode: BlockchainConfig = shippedChain("etc").withUpdatedForkBlocks(
    _.copy(olympiaBlockNumber = 10, londonBlockNumber = 0)
  )

  "isFeeMarketActive" should "read London on ETH, whatever olympiaBlockNumber holds" taggedAs (UnitTest) in {
    ethInCode.isFeeMarketActive(9, T0) shouldBe false
    ethInCode.isFeeMarketActive(10, T0) shouldBe true
  }

  it should "read Olympia on ETC, whatever londonBlockNumber holds" taggedAs (UnitTest) in {
    etcInCode.isFeeMarketActive(9, T0) shouldBe false
    etcInCode.isFeeMarketActive(10, T0) shouldBe true
  }

  it should "not read the timestamp in this slice (block forks on both families)" taggedAs (UnitTest) in {
    ethInCode.isFeeMarketActive(9, Timestamp(-1L)) shouldBe false
    etcInCode.isFeeMarketActive(10, T0) shouldBe true
  }

  // ── EvmConfig's slot 17 by chain family (T023) ──────────────────────────────

  "EvmConfig.forBlock" should "take London's builder at London on the shipped ETH conf" taggedAs (UnitTest, VMTest) in {
    val eth = BlockchainConfigForEvm(shippedChain("eth"))
    EvmConfig.forBlock(12_964_999, eth).opCodeList shouldBe EvmConfig.forBlock(12_244_000, eth).opCodeList // Berlin
    EvmConfig.forBlock(12_965_000, eth).opCodeList shouldBe EvmConfig.LondonOpCodes
  }

  it should "take Olympia's builder at Olympia on an ETC conf" taggedAs (UnitTest, VMTest) in {
    val etc = BlockchainConfigForEvm(shippedChain("etc").withUpdatedForkBlocks(_.copy(olympiaBlockNumber = 30_000_000)))
    EvmConfig.forBlock(29_999_999, etc).opCodeList shouldBe EvmConfig.SpiralOpCodes
    EvmConfig.forBlock(30_000_000, etc).opCodeList shouldBe EvmConfig.EtcOlympiaOpCodes
  }

  it should "choose by network type, not by where Spiral sits" taggedAs (UnitTest, VMTest) in {
    // The inference this replaced (`spiral > olympia` means ETH) answered Olympia for an ETH config with Spiral at or
    // before London, and London for an ETC config with Spiral after Olympia. No shipped conf is either shape.
    val ethSpiralFirst = BlockchainConfigForEvm(ethInCode.withUpdatedForkBlocks(_.copy(spiralBlockNumber = 0)))
    EvmConfig.forBlock(10, ethSpiralFirst).opCodeList shouldBe EvmConfig.LondonOpCodes
    val etcSpiralLate = BlockchainConfigForEvm(etcInCode) // shipped Spiral (19,250,000) after Olympia at 10
    EvmConfig.forBlock(10, etcSpiralLate).opCodeList shouldBe EvmConfig.EtcOlympiaOpCodes
  }
