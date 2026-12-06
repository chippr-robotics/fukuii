package com.chipprbots.ethereum.ledger

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** L8 — ECIP-1112 Olympia treasury address configuration tests.
  *
  * TreasuryBaseFeeSpec covers behavioral correctness (baseFee * gasUsed credited within ETC's fee market, a 0 base fee
  * under Olympia Zero). This spec covers the config-level address invariants: the treasury address must be set to the
  * canonical deployed contract on all ETC-family chains.
  *
  * Deployed treasury: 0xd6165F3aF4281037bce810621F62B43077Fb0e37 (identical across ETC mainnet, Mordor, and Gorgoroth —
  * cross-chain consistency enforced via fukuii.olympia.treasury-address in blockchains.conf).
  */
// scalastyle:off magic.number
class OlympiaTreasurySpec extends AnyFlatSpec with Matchers:

  private val fullConfig = ConfigFactory.load()
  private val etcConfig = BlockchainConfig.fromRawConfig(fullConfig.getConfig("fukuii.blockchains.etc"))
  private val mordorConfig = BlockchainConfig.fromRawConfig(fullConfig.getConfig("fukuii.blockchains.mordor"))

  // The canonical treasury address deployed on ETC mainnet and Mordor.
  private val CanonicalTreasury: Address = Address("d6165F3aF4281037bce810621F62B43077Fb0e37")

  // ── ETC mainnet ──────────────────────────────────────────────────────────

  "ETC mainnet treasury" should "be set to the canonical Olympia treasury contract" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    etcConfig.treasuryAddress shouldBe CanonicalTreasury
  }

  it should "not be the zero address (fees would be silently burned)" taggedAs (UnitTest, OlympiaTest) in {
    etcConfig.treasuryAddress should not be Address(0)
  }

  // ── Mordor testnet ────────────────────────────────────────────────────────

  "Mordor treasury" should "be set to the canonical Olympia treasury contract" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    mordorConfig.treasuryAddress shouldBe CanonicalTreasury
  }

  it should "not be the zero address" taggedAs (UnitTest, OlympiaTest) in {
    mordorConfig.treasuryAddress should not be Address(0)
  }

  // ── Cross-chain consistency ───────────────────────────────────────────────

  "ETC mainnet and Mordor treasury addresses" should "be identical (same deployed contract)" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    etcConfig.treasuryAddress shouldBe mordorConfig.treasuryAddress
  }

  // ── Schedule sanity (spec 032 slice 6) ─────────────────────────────────────

  // The Olympia bundle is retired, and with it olympia-block-number on ETC. Its successors, Bastion and Olympia Zero
  // (with Frames), are scheduled on neither chain yet, so nothing credits the treasury.
  "ETC mainnet" should "schedule no fork after Spiral" taggedAs (UnitTest, OlympiaTest) in {
    etcConfig.etcForkSchedule.isEmpty shouldBe true
  }

  "Mordor" should "schedule no fork after Spiral" taggedAs (UnitTest, OlympiaTest) in {
    mordorConfig.etcForkSchedule.isEmpty shouldBe true
  }
// scalastyle:on magic.number
