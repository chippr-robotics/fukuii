package com.chipprbots.ethereum.consensus.eip1559

import org.apache.pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-1559 fee arithmetic, independent of any fork's activation.
  *
  * Covers:
  *   - effectiveGasPrice for Type 0, Type 2, and Type 4 transactions
  *   - Miner priority fee (tip) math: effectiveGasPrice - baseFee
  *   - the chain conf's `base-fee-floor` knob in BaseFeeCalculator (ECIP-1111's 1 gwei floor)
  *
  * Spec 032 slice 6 retired the Olympia bundle, whose fork block this spec set. Nothing here read it: the arithmetic is
  * called directly on headers that carry a base fee. No shipped chain reaches the floor any more (ETH sets 0; Olympia
  * Zero pins ETC's base fee to 0 and never calls the computation); it stays for the ECIP-1111 fee-policy fork.
  */
// scalastyle:off magic.number
class OlympiaFeeMarketSpec
    extends AnyWordSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val parentBlock: BigInt = BigInt(100)

  implicit val config: BlockchainConfig = blockchainConfig
    .copy(baseFeeFloor = BaseFeeCalculator.InitialBaseFee, minTip = BaseFeeCalculator.InitialBaseFee)

  private val InitialBaseFee: BigInt = BaseFeeCalculator.InitialBaseFee

  private def feeMarketParent(gasLimit: BigInt, gasUsed: BigInt, baseFee: BigInt): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(parentBlock),
      gasLimit = GasAmount(gasLimit),
      gasUsed = GasAmount(gasUsed),
      extraFields = HefPostOlympia(baseFee)
    )

  "Olympia EIP-1559 fee market" when {

    "effectiveGasPrice" should {

      "Type 0 (legacy): return gasPrice regardless of baseFee" taggedAs (UnitTest, OlympiaTest) in {
        val legacyTx = LegacyTransaction(
          nonce = 0,
          gasPrice = GasPrice(5_000_000_000L),
          gasLimit = GasAmount(21000),
          receivingAddress = Address(1),
          value = BigInt(0),
          payload = ByteString.empty
        )
        Transaction.effectiveGasPrice(legacyTx, Some(BigInt(2_000_000_000L))) shouldBe legacyTx.gasPrice.value
      }

      "Type 2 (dynamic fee): return min(maxFee, baseFee + maxPriority) — uncapped case" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val tx = TransactionWithDynamicFee(
          chainId = config.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(1_000_000_000L),
          maxFeePerGas = BigInt(10_000_000_000L),
          gasLimit = GasAmount(BigInt(21000)),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val baseFee = BigInt(2_000_000_000L)
        Transaction.effectiveGasPrice(tx, Some(baseFee)) shouldBe BigInt(3_000_000_000L)
      }

      "Type 2 (dynamic fee): cap at maxFeePerGas when baseFee + maxPriority > maxFee" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val tx = TransactionWithDynamicFee(
          chainId = config.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(3_000_000_000L),
          maxFeePerGas = BigInt(10_000_000_000L),
          gasLimit = GasAmount(BigInt(21000)),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val baseFee = BigInt(8_000_000_000L)
        Transaction.effectiveGasPrice(tx, Some(baseFee)) shouldBe BigInt(10_000_000_000L)
      }

      "Type 4 (SetCode): follow same min(maxFee, baseFee + maxPriority) formula as Type 2" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val auth = SetCodeAuthorization(
          chainId = config.chainId.value,
          address = Address(1),
          nonce = BigInt(0),
          v = BigInt(0),
          r = BigInt(1),
          s = BigInt(2)
        )
        val tx = SetCodeTransaction(
          chainId = config.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(1_000_000_000L),
          maxFeePerGas = BigInt(5_000_000_000L),
          gasLimit = GasAmount(BigInt(50000)),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil,
          authorizationList = List(auth)
        )
        val baseFee = BigInt(2_000_000_000L)
        Transaction.effectiveGasPrice(tx, Some(baseFee)) shouldBe BigInt(3_000_000_000L)
      }
    }

    "miner priority fee (tip)" should {

      "Type 0 post-Olympia: miner tip = gasPrice - baseFee (positive when gasPrice > baseFee)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val gasPrice = BigInt(5_000_000_000L)
        val baseFee = BigInt(2_000_000_000L)
        val legacyTx = LegacyTransaction(
          nonce = 0,
          gasPrice = GasPrice(gasPrice),
          gasLimit = GasAmount(21000),
          receivingAddress = Address(1),
          value = BigInt(0),
          payload = ByteString.empty
        )
        val effective = Transaction.effectiveGasPrice(legacyTx, Some(baseFee))
        val minerTip = effective - baseFee
        minerTip shouldBe BigInt(3_000_000_000L)
      }

      "Type 2: miner tip = min(maxPriority, maxFee - baseFee)" taggedAs (UnitTest, OlympiaTest) in {
        val baseFee = BigInt(2_000_000_000L)
        val maxPriority = BigInt(1_000_000_000L)
        val maxFee = BigInt(10_000_000_000L)
        val tx = TransactionWithDynamicFee(
          chainId = config.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = maxPriority,
          maxFeePerGas = maxFee,
          gasLimit = GasAmount(BigInt(21000)),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val effective = Transaction.effectiveGasPrice(tx, Some(baseFee))
        val minerTip = effective - baseFee
        minerTip shouldBe maxPriority
      }

      "Type 2: miner tip is 0 when maxFeePerGas == baseFee (entire effective price goes to treasury)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val baseFee = BigInt(5_000_000_000L)
        val tx = TransactionWithDynamicFee(
          chainId = config.chainId.value,
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(0),
          maxFeePerGas = baseFee,
          gasLimit = GasAmount(BigInt(21000)),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val effective = Transaction.effectiveGasPrice(tx, Some(baseFee))
        val minerTip = effective - baseFee
        effective shouldBe baseFee
        minerTip shouldBe BigInt(0)
      }
    }

    "a base-fee-floor of 1 gwei (ECIP-1111's value)" should {

      "floor the computed base fee at InitialBaseFee (1 gwei)" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val tinyBaseFee = BigInt(1)
        val emptyParent = feeMarketParent(gasLimit = BigInt(30_000_000), gasUsed = 0, baseFee = tinyBaseFee)
        val next = BaseFeeCalculator.calcBaseFee(emptyParent, config)
        next should be >= InitialBaseFee
        next shouldBe InitialBaseFee
      }

      "baseFee never falls below InitialBaseFee over sustained empty blocks" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        var fee = InitialBaseFee
        for _ <- 1 to 100 do
          val emptyParent = feeMarketParent(gasLimit = BigInt(30_000_000), gasUsed = 0, baseFee = fee)
          fee = BaseFeeCalculator.calcBaseFee(emptyParent, config)
          fee should be >= InitialBaseFee
      }
    }

    "ECIP-1122 effective miner tip (MIN_MINER_TIP = 1 gwei)" should {

      "compute zero effectiveTip for Type 2 tx with maxFee = baseFee and tip = 0" taggedAs (UnitTest, OlympiaTest) in {
        val baseFee = InitialBaseFee
        val tx2ZeroTip = TransactionWithDynamicFee(
          chainId = BigInt(61),
          nonce = BigInt(0),
          maxPriorityFeePerGas = BigInt(0),
          maxFeePerGas = baseFee,
          gasLimit = GasAmount(BigInt(21_000)),
          receivingAddress = None,
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val effectiveTip = Transaction.effectiveGasPrice(tx2ZeroTip, Some(baseFee)) - baseFee
        effectiveTip shouldBe BigInt(0)
        effectiveTip should be < InitialBaseFee
      }

      "compute 1 gwei effectiveTip for Type 2 tx with maxFee = 2 gwei and tip = 1 gwei" taggedAs (
        UnitTest,
        OlympiaTest
      ) in {
        val baseFee = InitialBaseFee
        val tx2ValidTip = TransactionWithDynamicFee(
          chainId = BigInt(61),
          nonce = BigInt(0),
          maxPriorityFeePerGas = InitialBaseFee,
          maxFeePerGas = InitialBaseFee * 2,
          gasLimit = GasAmount(BigInt(21_000)),
          receivingAddress = None,
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        )
        val effectiveTip = Transaction.effectiveGasPrice(tx2ValidTip, Some(baseFee)) - baseFee
        effectiveTip shouldBe InitialBaseFee
        effectiveTip should be >= InitialBaseFee
      }

      "compute zero effectiveTip for legacy tx with gasPrice = baseFee" taggedAs (UnitTest, OlympiaTest) in {
        val baseFee = InitialBaseFee
        val legacyTx = LegacyTransaction(
          nonce = BigInt(0),
          gasPrice = GasPrice(baseFee),
          gasLimit = GasAmount(BigInt(21_000)),
          receivingAddress = None,
          value = BigInt(0),
          payload = ByteString.empty
        )
        val effectiveTip = Transaction.effectiveGasPrice(legacyTx, Some(baseFee)) - baseFee
        effectiveTip shouldBe BigInt(0)
        effectiveTip should be < InitialBaseFee
      }
    }
  }
// scalastyle:on magic.number
