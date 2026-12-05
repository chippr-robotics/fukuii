package com.chipprbots.ethereum.consensus.validators.std

import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.TransactionSyntaxError
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Verifies that Type-2 (EIP-1559 dynamic-fee) and Type-4 (EIP-7702 set-code) transactions are rejected on ETC before
  * Olympia activation, mirroring the blob tx gate for Type-3.
  */
class OlympiaTxTypeAdmissionSpec
    extends AnyFlatSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val olympiaBlock: BigInt = BigInt(100)

  implicit val config: BlockchainConfig = blockchainConfig.withUpdatedForkBlocks(
    _.copy(
      olympiaBlockNumber = olympiaBlock,
      homesteadBlockNumber = 0,
      eip155BlockNumber = 0
    )
  )

  private val secureRandom = new SecureRandom()
  private val senderKeys = crypto.generateKeyPair(secureRandom)
  private val senderAccount: Account = Account(nonce = 0, balance = UInt256(BigInt("1000000000000000000000")))

  private def preOlympiaHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(olympiaBlock - 1),
      gasLimit = GasAmount(BigInt(8_000_000)),
      gasUsed = GasAmount.Zero,
      extraFields = HefEmpty
    )

  private def olympiaHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(olympiaBlock),
      gasLimit = GasAmount(BigInt(30_000_000)),
      gasUsed = GasAmount.Zero,
      extraFields = HefPostOlympia(BigInt(1_000_000_000))
    )

  private def signType2(): SignedTransaction =
    val tx = TransactionWithDynamicFee(
      chainId = config.chainId.value,
      nonce = 0,
      maxPriorityFeePerGas = BigInt(1_000_000_000),
      maxFeePerGas = BigInt(2_000_000_000),
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(1)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  private def signType4(): SignedTransaction =
    val auth = SetCodeAuthorization(
      chainId = config.chainId.value,
      address = Address(1),
      nonce = BigInt(0),
      v = BigInt(0),
      r = BigInt(123456),
      s = BigInt(789012)
    )
    val tx = SetCodeTransaction(
      chainId = config.chainId.value,
      nonce = BigInt(0),
      maxPriorityFeePerGas = BigInt(1_000_000_000),
      maxFeePerGas = BigInt(2_000_000_000),
      gasLimit = GasAmount(50000),
      receivingAddress = Some(Address(1)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil,
      authorizationList = List(auth)
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  private def signLegacy(): SignedTransaction =
    val tx = LegacyTransaction(
      nonce = 0,
      gasPrice = GasPrice(1_000_000_000),
      gasLimit = GasAmount(21000),
      receivingAddress = Address(1),
      value = BigInt(0),
      payload = ByteString.empty
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  private def validate(stx: SignedTransaction, header: BlockHeader) =
    StdSignedTransactionValidator.validate(
      stx = stx,
      senderAccount = senderAccount,
      blockHeader = header,
      upfrontGasCost = BigInt(0),
      accumGasUsed = BigInt(0)
    )

  "OlympiaTxTypeAdmission" should "reject Type-2 (TransactionWithDynamicFee) pre-Olympia on ETC" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    val result = validate(signType2(), preOlympiaHeader)
    result shouldBe a[Left[?, ?]]
    result.left.toOption.get shouldBe a[TransactionSyntaxError]
    result.left.toOption.get.asInstanceOf[TransactionSyntaxError].reason should include("TYPE_2_TX_NOT_SUPPORTED")
  }

  it should "reject Type-4 (SetCodeTransaction) pre-Olympia on ETC" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signType4(), preOlympiaHeader)
    result shouldBe a[Left[?, ?]]
    result.left.toOption.get shouldBe a[TransactionSyntaxError]
    result.left.toOption.get.asInstanceOf[TransactionSyntaxError].reason should include("TYPE_4_TX_NOT_SUPPORTED")
  }

  it should "accept Type-2 at Olympia on ETC" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signType2(), olympiaHeader)
    result shouldBe a[Right[?, ?]]
  }

  it should "accept Type-4 at Olympia on ETC" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signType4(), olympiaHeader)
    result shouldBe a[Right[?, ?]]
  }

  it should "not reject legacy tx pre-Olympia" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signLegacy(), preOlympiaHeader)
    result shouldBe a[Right[?, ?]]
  }

  private def signLegacyContractCreate(): SignedTransaction =
    val tx = LegacyTransaction(
      nonce = 0,
      gasPrice = GasPrice(1_000_000_000),
      gasLimit = GasAmount(100000),
      receivingAddress = None,
      value = BigInt(0),
      payload = ByteString(0x60, 0x60)
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  private def signType1(): SignedTransaction =
    val tx = TransactionWithAccessList(
      chainId = config.chainId.value,
      nonce = BigInt(0),
      gasPrice = GasPrice(1_000_000_000),
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(1)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  "OlympiaAllTxTypes" should "accept Type 0 (legacy) pre-Olympia" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacy(), preOlympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 (legacy) post-Olympia (backward compat after EIP-1559)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    validate(signLegacy(), olympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 contract deployment (to=None) pre-Olympia" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacyContractCreate(), preOlympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 contract deployment (to=None) post-Olympia" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacyContractCreate(), olympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 1 (EIP-2930 access list) pre-Olympia" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signType1(), preOlympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 1 (EIP-2930 access list) post-Olympia (backward compat after EIP-1559)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    validate(signType1(), olympiaHeader) shouldBe a[Right[?, ?]]
  }

  // ── ETH: type 2 waits for London (spec 032 FR-008, BlockchainConfig.isFeeMarketActive) ──────────────────────────
  //
  // go-ethereum signs a block's transactions with `types.MakeSigner(config, number, time)`; before London that signer
  // refuses a dynamic-fee transaction (ErrTxTypeNotSupported), so a pre-London block carrying one is invalid, and the
  // pool (`txpool.ValidateTransaction`) refuses it against a pre-London head. Olympia's block is set to genesis here so
  // the tests also show ETH reads London's block, never Olympia's.

  private val ethConfig: BlockchainConfig = config
    .copy(networkType = com.chipprbots.ethereum.utils.NetworkType.ETH)
    .withUpdatedForkBlocks(_.copy(londonBlockNumber = olympiaBlock, olympiaBlockNumber = 0))

  private def validateOnEth(stx: SignedTransaction, header: BlockHeader) =
    StdSignedTransactionValidator.validate(
      stx = stx,
      senderAccount = senderAccount,
      blockHeader = header,
      upfrontGasCost = BigInt(0),
      accumGasUsed = BigInt(0)
    )(using ethConfig)

  "ETH block validation" should "reject Type-2 in a block before London" taggedAs (UnitTest, ConsensusTest) in {
    val result = validateOnEth(signType2(), preOlympiaHeader)
    result.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("") should include(
      "TYPE_2_TX_NOT_SUPPORTED"
    )
    result.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("") should include("London")
  }

  it should "accept Type-2 in the London block" taggedAs (UnitTest, ConsensusTest) in {
    validateOnEth(signType2(), olympiaHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept legacy and Type-1 transactions before London" taggedAs (UnitTest, ConsensusTest) in {
    validateOnEth(signLegacy(), preOlympiaHeader) shouldBe a[Right[?, ?]]
    validateOnEth(signType1(), preOlympiaHeader) shouldBe a[Right[?, ?]]
  }

  "ETH pool admission (TxTypeGate)" should "wait for London for Type-2, on the same predicate" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import com.chipprbots.ethereum.transactions.TxTypeGate
    TxTypeGate.inactiveFork(signType2().tx, preOlympiaHeader)(using ethConfig) shouldBe Some("London")
    TxTypeGate.inactiveFork(signType2().tx, olympiaHeader)(using ethConfig) shouldBe None
    TxTypeGate.activeTypes(preOlympiaHeader)(using ethConfig) should not contain Transaction.Type02
    TxTypeGate.activeTypes(olympiaHeader)(using ethConfig) should contain(Transaction.Type02)
  }

  "ETC block validation" should "answer Type-2 exactly as before the seam: by olympia-block-number" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    // London's field is ignored on ETC.
    val etcWithLondon = config.withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    def onEtc(header: BlockHeader) =
      StdSignedTransactionValidator.validate(signType2(), senderAccount, header, BigInt(0), BigInt(0))(using
        etcWithLondon
      )
    onEtc(preOlympiaHeader) shouldBe a[Left[?, ?]]
    onEtc(olympiaHeader) shouldBe a[Right[?, ?]]
  }
