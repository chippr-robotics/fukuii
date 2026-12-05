package com.chipprbots.ethereum.consensus.mess

import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import org.scalatest.ParallelTestExecution
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** L8 — MESSConfig.reactivationBlock parsing.
  *
  * BlockchainConfig.fromRawConfig reads reactivationBlock from `mess.ecbp1100-reactivate-block-number` only. Until spec
  * 032 slice 4 it fell back to `olympia-block-number`; the user's answer to Q3 is that no fork reactivates MESS, so a
  * chain gets a second window only by setting the key. ETC and Mordor set it to 10^18 (never), as before.
  */
// scalastyle:off magic.number
class MESSConfigParsingSpec extends AnyFlatSpec with Matchers with ParallelTestExecution:

  private val fullConfig = ConfigFactory.load()
  private val etcRaw = fullConfig.getConfig("fukuii.blockchains.etc")
  private val mordorRaw = fullConfig.getConfig("fukuii.blockchains.mordor")

  private val OlympiaSentinel: BigInt = BigInt("1000000000000000000")

  // ── the shipped key ─────────────────────────────────────────────────────

  "MESSConfig.reactivationBlock for ETC mainnet" should
    "be the shipped ecbp1100-reactivate-block-number, 10^18 (never)" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      val config = BlockchainConfig.fromRawConfig(etcRaw)
      config.messConfig.reactivationBlock shouldBe Some(OlympiaSentinel)
    }

  "MESSConfig.reactivationBlock for Mordor" should
    "be the shipped ecbp1100-reactivate-block-number, 10^18 (never)" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      val config = BlockchainConfig.fromRawConfig(mordorRaw)
      config.messConfig.reactivationBlock shouldBe Some(OlympiaSentinel)
    }

  // ── explicit key takes priority ─────────────────────────────────────────

  "MESSConfig.reactivationBlock" should
    "use ecbp1100-reactivate-block-number when both explicit key and olympia-block-number are present" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      val rawWithExplicit = etcRaw
        .withValue("mess.ecbp1100-reactivate-block-number", ConfigValueFactory.fromAnyRef("99999"))
      val config = BlockchainConfig.fromRawConfig(rawWithExplicit)
      config.messConfig.reactivationBlock shouldBe Some(BigInt(99999))
    }

  // ── no fallback to a fork's block (spec 032 Q3) ──────────────────────────
  // Until slice 4 the key fell back to olympia-block-number; slice 6 retired that key on ETC (refused at load unless
  // 10^18), so the case is now the fork that replaced Olympia's fee market: Olympia Zero does not reopen MESS either.

  it should "be None when ecbp1100-reactivate-block-number is absent, whatever fork is scheduled" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    val rawOlympiaOnly = etcRaw
      .withValue("olympia-zero-block-number", ConfigValueFactory.fromAnyRef("20000000"))
      .withoutPath("mess.ecbp1100-reactivate-block-number")
    val config = BlockchainConfig.fromRawConfig(rawOlympiaOnly)
    config.messConfig.reactivationBlock shouldBe None
  }

  // ── None when neither key is present ────────────────────────────────────

  it should "be None when both ecbp1100-reactivate-block-number and olympia-block-number are absent" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    val rawNoOlympia = etcRaw
      .withoutPath("olympia-block-number")
      .withoutPath("mess.ecbp1100-reactivate-block-number")
    val config = BlockchainConfig.fromRawConfig(rawNoOlympia)
    config.messConfig.reactivationBlock shouldBe None
  }
