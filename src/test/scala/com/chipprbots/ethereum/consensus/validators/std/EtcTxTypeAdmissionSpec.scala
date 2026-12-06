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
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Verifies that Type-2 (EIP-1559 dynamic-fee) transactions are rejected on ETC before Olympia Zero, and Type-4
  * (EIP-7702 set-code) transactions at every ETC block until Frames (spec 032 Q2, T086), mirroring the blob tx gate for
  * Type-3. Formerly OlympiaTxTypeAdmissionSpec, keyed on the retired `olympia-block-number` (spec 032 T060).
  */
class EtcTxTypeAdmissionSpec
    extends AnyFlatSpec
    with Matchers
    with BlockchainConfigBuilder
    with com.chipprbots.ethereum.TestInstanceConfigProvider:

  private val forkBlock: BigInt = BigInt(100)

  implicit val config: BlockchainConfig = blockchainConfig
    .withUpdatedForkBlocks(
      _.copy(
        homesteadBlockNumber = 0,
        eip155BlockNumber = 0,
        // Type 1 is valid from Magneto (B-718); the Olympia Zero tests below need it active before the fork block.
        magnetoBlockNumber = 0
      )
    )
    .copy(etcForkSchedule =
      EtcForkSchedule(
        bastion = Some(ForkActivation.AtBlock(forkBlock)),
        olympiaZero = Some(ForkActivation.AtBlock(forkBlock))
      )
    )

  private val secureRandom = new SecureRandom()
  private val senderKeys = crypto.generateKeyPair(secureRandom)
  private val senderAccount: Account = Account(nonce = 0, balance = UInt256(BigInt("1000000000000000000000")))

  private def preForkHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(forkBlock - 1),
      gasLimit = GasAmount(BigInt(8_000_000)),
      gasUsed = GasAmount.Zero,
      extraFields = HefEmpty
    )

  private def forkHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(forkBlock),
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

  "OlympiaTxTypeAdmission" should "reject Type-2 (TransactionWithDynamicFee) before Olympia Zero on ETC" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    val result = validate(signType2(), preForkHeader)
    result shouldBe a[Left[?, ?]]
    result.left.toOption.get shouldBe a[TransactionSyntaxError]
    result.left.toOption.get.asInstanceOf[TransactionSyntaxError].reason should include("TYPE_2_TX_NOT_SUPPORTED")
  }

  it should "reject Type-4 (SetCodeTransaction) before Olympia Zero on ETC" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signType4(), preForkHeader)
    result shouldBe a[Left[?, ?]]
    result.left.toOption.get shouldBe a[TransactionSyntaxError]
    result.left.toOption.get.asInstanceOf[TransactionSyntaxError].reason should include("TYPE_4_TX_NOT_SUPPORTED")
  }

  it should "accept Type-2 at Olympia Zero on ETC" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signType2(), forkHeader)
    result shouldBe a[Right[?, ?]]
  }

  it should "reject Type-4 under Bastion and Olympia Zero on ETC: EIP-7702 waits for Frames" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    val result = validate(signType4(), forkHeader)
    result.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("") should include(
      "TYPE_4_TX_NOT_SUPPORTED"
    )
  }

  it should "not reject legacy tx before Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in {
    val result = validate(signLegacy(), preForkHeader)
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

  "OlympiaAllTxTypes" should "accept Type 0 (legacy) before Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacy(), preForkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 (legacy) under Olympia Zero (backward compat after EIP-1559)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    validate(signLegacy(), forkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 contract deployment (to=None) before Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacyContractCreate(), preForkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 0 contract deployment (to=None) under Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signLegacyContractCreate(), forkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 1 (EIP-2930 access list) before Olympia Zero" taggedAs (OlympiaTest, ConsensusTest) in {
    validate(signType1(), preForkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept Type 1 (EIP-2930 access list) under Olympia Zero (backward compat after EIP-1559)" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    validate(signType1(), forkHeader) shouldBe a[Right[?, ?]]
  }

  // ── ETH: type 2 waits for London (spec 032 FR-008, BlockchainConfig.isFeeMarketActive) ──────────────────────────
  //
  // go-ethereum signs a block's transactions with `types.MakeSigner(config, number, time)`; before London that signer
  // refuses a dynamic-fee transaction (ErrTxTypeNotSupported), so a pre-London block carrying one is invalid, and the
  // pool (`txpool.ValidateTransaction`) refuses it against a pre-London head. Olympia Zero is set to genesis here so the
  // tests also show ETH reads London's block, never the ETC schedule.

  private val ethConfig: BlockchainConfig = config
    .copy(
      networkType = com.chipprbots.ethereum.utils.NetworkType.ETH,
      etcForkSchedule = EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(0)))
    )
    .withUpdatedForkBlocks(_.copy(londonBlockNumber = forkBlock, berlinBlockNumber = 0))

  private def validateOnEth(stx: SignedTransaction, header: BlockHeader) =
    StdSignedTransactionValidator.validate(
      stx = stx,
      senderAccount = senderAccount,
      blockHeader = header,
      upfrontGasCost = BigInt(0),
      accumGasUsed = BigInt(0)
    )(using ethConfig)

  "ETH block validation" should "reject Type-2 in a block before London" taggedAs (UnitTest, ConsensusTest) in {
    val result = validateOnEth(signType2(), preForkHeader)
    result.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("") should include(
      "TYPE_2_TX_NOT_SUPPORTED"
    )
    result.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("") should include("London")
  }

  it should "accept Type-2 in the London block" taggedAs (UnitTest, ConsensusTest) in {
    validateOnEth(signType2(), forkHeader) shouldBe a[Right[?, ?]]
  }

  it should "accept legacy and Type-1 transactions before London (after Berlin)" taggedAs (UnitTest, ConsensusTest) in {
    validateOnEth(signLegacy(), preForkHeader) shouldBe a[Right[?, ?]]
    validateOnEth(signType1(), preForkHeader) shouldBe a[Right[?, ?]]
  }

  // ── ETH: every typed format waits for its own fork (B-704) ──────────────────────────────────────────────────────
  //
  // go-ethereum's `types.MakeSigner(config, number, time)` builds the signer for the block's own coordinates: type 1
  // from Berlin (block), type 2 from London (block), type 3 from Cancun (timestamp), type 4 from Prague (timestamp).
  // Each test puts the block one block, or one second, before the fork and then at it.

  private val berlinBlock: BigInt = BigInt(50)
  private val cancunTs: Long = 1_700_000_000L
  private val pragueTs: Long = 1_750_000_000L

  private val ethForks: BlockchainConfig = ethConfig
    .copy(forkTimestamps =
      ethConfig.forkTimestamps.copy(cancunTimestamp = Some(cancunTs), pragueTimestamp = Some(pragueTs))
    )
    .withUpdatedForkBlocks(_.copy(berlinBlockNumber = berlinBlock))

  private def ethHeader(number: BigInt, ts: Long): BlockHeader =
    forkHeader.copy(number = BlockNumber(number), unixTimestamp = Timestamp(ts))

  private def onEthForks(stx: SignedTransaction, header: BlockHeader) =
    StdSignedTransactionValidator.validate(stx, senderAccount, header, BigInt(0), BigInt(0))(using ethForks)

  private def reason(r: Either[?, ?]): String =
    r.left.toOption.collect { case e: TransactionSyntaxError => e.reason }.getOrElse("")

  private def signType3(): SignedTransaction =
    val tx = BlobTransaction(
      chainId = config.chainId.value,
      nonce = 0,
      maxPriorityFeePerGas = BigInt(1_000_000_000),
      maxFeePerGas = BigInt(2_000_000_000),
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(1)),
      value = BigInt(0),
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = BigInt(1_000_000_000),
      blobVersionedHashes =
        List(BlobVersionedHash(ByteString(StxLedger.BlobCommitmentVersionKzg +: Array.fill[Byte](31)(0))))
    )
    SignedTransaction.sign(tx, senderKeys, Some(config.chainId.value))

  "ETH block validation (B-704)" should "reject Type-1 one block before Berlin and accept it at Berlin" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val before = onEthForks(signType1(), ethHeader(berlinBlock - 1, cancunTs - 1))
    reason(before) should include("TYPE_1_TX_NOT_SUPPORTED")
    reason(before) should include("Berlin")
    onEthForks(signType1(), ethHeader(berlinBlock, cancunTs - 1)) shouldBe a[Right[?, ?]]
  }

  it should "reject Type-3 one second before Cancun and pass the type gate at Cancun" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    reason(onEthForks(signType3(), ethHeader(forkBlock, cancunTs - 1))) should include("TYPE_3_TX_NOT_SUPPORTED")
    val at = onEthForks(signType3(), ethHeader(forkBlock, cancunTs))
    (reason(at) should not).include("TYPE_3_TX_NOT_SUPPORTED")
    at shouldBe a[Right[?, ?]]
  }

  it should "reject Type-4 one second before Prague and accept it at Prague" taggedAs (UnitTest, ConsensusTest) in {
    val before = onEthForks(signType4(), ethHeader(forkBlock, pragueTs - 1))
    reason(before) should include("TYPE_4_TX_NOT_SUPPORTED")
    reason(before) should include("Prague")
    onEthForks(signType4(), ethHeader(forkBlock, pragueTs)) shouldBe a[Right[?, ?]]
  }

  it should "read Prague's timestamp for Type-4, never a block number" taggedAs (UnitTest, ConsensusTest) in {
    // the block is far past London's, so a block-keyed gate would accept it.
    reason(onEthForks(signType4(), ethHeader(forkBlock + 1000, pragueTs - 1))) should include(
      "TYPE_4_TX_NOT_SUPPORTED"
    )
  }

  "ETC block validation (B-704)" should "not gate Type-1 on Berlin nor Type-4 on Prague" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    // ETC keeps its own arm: Type-1 waits for Magneto (B-718, here block 0), Type-4 waits for Frames, whatever Prague's
    // timestamp. An ETC config with Berlin unscheduled and a Prague timestamp set answers exactly as without them.
    val etc = config
      .copy(forkTimestamps = config.forkTimestamps.copy(pragueTimestamp = Some(pragueTs)))
      .withUpdatedForkBlocks(_.copy(berlinBlockNumber = Long.MaxValue))
    def onEtc(stx: SignedTransaction, header: BlockHeader) =
      StdSignedTransactionValidator.validate(stx, senderAccount, header, BigInt(0), BigInt(0))(using etc)
    onEtc(signType1(), ethHeader(berlinBlock - 1, pragueTs - 1)) shouldBe a[Right[?, ?]]
    reason(onEtc(signType4(), ethHeader(forkBlock, pragueTs - 1))) should include("TYPE_4_TX_NOT_SUPPORTED")
    reason(onEtc(signType4(), ethHeader(forkBlock, pragueTs))) should include("TYPE_4_TX_NOT_SUPPORTED")
    reason(onEtc(signType4(), ethHeader(forkBlock - 1, pragueTs))) should include("TYPE_4_TX_NOT_SUPPORTED")
  }

  "ETH pool admission (TxTypeGate, B-704)" should "wait for Berlin, Cancun and Prague on the same predicates" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import com.chipprbots.ethereum.transactions.TxTypeGate
    given BlockchainConfig = ethForks
    TxTypeGate.inactiveFork(signType1().tx, ForkPoint.of(ethHeader(berlinBlock - 1, 0L))) shouldBe Some("Berlin")
    TxTypeGate.inactiveFork(signType1().tx, ForkPoint.of(ethHeader(berlinBlock, 0L))) shouldBe None
    TxTypeGate.inactiveFork(signType3().tx, ForkPoint.of(ethHeader(forkBlock, cancunTs - 1))) shouldBe Some("Cancun")
    TxTypeGate.inactiveFork(signType3().tx, ForkPoint.of(ethHeader(forkBlock, cancunTs))) shouldBe None
    TxTypeGate.inactiveFork(signType4().tx, ForkPoint.of(ethHeader(forkBlock, pragueTs - 1))) shouldBe Some("Prague")
    TxTypeGate.inactiveFork(signType4().tx, ForkPoint.of(ethHeader(forkBlock, pragueTs))) shouldBe None
  }

  "ETH pool admission (TxTypeGate)" should "wait for London for Type-2, on the same predicate" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    import com.chipprbots.ethereum.transactions.TxTypeGate
    TxTypeGate.inactiveFork(signType2().tx, ForkPoint.of(preForkHeader))(using ethConfig) shouldBe Some("London")
    TxTypeGate.inactiveFork(signType2().tx, ForkPoint.of(forkHeader))(using ethConfig) shouldBe None
    TxTypeGate.activeTypes(ForkPoint.of(preForkHeader))(using ethConfig) should not contain Transaction.Type02
    TxTypeGate.activeTypes(ForkPoint.of(forkHeader))(using ethConfig) should contain(Transaction.Type02)
  }

  "ETC block validation" should "answer Type-2 by Olympia Zero's activation, never London's block" taggedAs (
    OlympiaTest,
    ConsensusTest
  ) in {
    // London's field is ignored on ETC.
    val etcWithLondon = config.withUpdatedForkBlocks(_.copy(londonBlockNumber = 0))
    def onEtc(header: BlockHeader) =
      StdSignedTransactionValidator.validate(signType2(), senderAccount, header, BigInt(0), BigInt(0))(using
        etcWithLondon
      )
    onEtc(preForkHeader) shouldBe a[Left[?, ?]]
    onEtc(forkHeader) shouldBe a[Right[?, ?]]
  }

  // ── ETC: Type 1 waits for Magneto (B-718) ──────────────────────────────────────────────────────────────────────
  //
  // core-geth v1.12.23 signs a block's transactions with `types.MakeSigner(config, header.Number, header.Time)`
  // (core/state_processor.go:80). Before EIP2930FBlock (Magneto) that is the EIP155Signer, whose Sender returns
  // ErrTxTypeNotSupported for any typed transaction (core/types/transaction_signing.go:422-425): the block is invalid.

  private val magnetoBlock: BigInt = BigInt(40)

  private val etcMagneto: BlockchainConfig =
    config.withUpdatedForkBlocks(_.copy(magnetoBlockNumber = magnetoBlock, berlinBlockNumber = Long.MaxValue))

  private def onEtcMagneto(stx: SignedTransaction, header: BlockHeader) =
    StdSignedTransactionValidator.validate(stx, senderAccount, header, BigInt(0), BigInt(0))(using etcMagneto)

  "ETC block validation (B-718)" should "reject Type-1 one block before Magneto and accept it at Magneto" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val before = onEtcMagneto(signType1(), preForkHeader.copy(number = BlockNumber(magnetoBlock - 1)))
    reason(before) should include("TYPE_1_TX_NOT_SUPPORTED")
    reason(before) should include("Magneto")
    onEtcMagneto(signType1(), preForkHeader.copy(number = BlockNumber(magnetoBlock))) shouldBe a[Right[?, ?]]
    onEtcMagneto(signLegacy(), preForkHeader.copy(number = BlockNumber(magnetoBlock - 1))) shouldBe a[Right[?, ?]]
  }

  it should "read the block's own number, never its timestamp" taggedAs (UnitTest, ConsensusTest) in {
    // A late timestamp does not activate a block-number fork.
    val late = preForkHeader.copy(number = BlockNumber(magnetoBlock - 1), unixTimestamp = Timestamp(4_000_000_000L))
    reason(onEtcMagneto(signType1(), late)) should include("TYPE_1_TX_NOT_SUPPORTED")
  }

  it should "agree with the pool's gate (TxTypeGate) at both sides of Magneto" taggedAs (UnitTest, ConsensusTest) in {
    import com.chipprbots.ethereum.transactions.TxTypeGate
    given BlockchainConfig = etcMagneto
    for n <- Seq(magnetoBlock - 1, magnetoBlock) do
      val header = preForkHeader.copy(number = BlockNumber(n))
      val poolRefuses = TxTypeGate.inactiveFork(signType1().tx, ForkPoint.of(header)).isDefined
      onEtcMagneto(signType1(), header).isLeft shouldBe poolRefuses
  }

  it should "accept Type-1 where only Berlin is scheduled on an ETC test conf, as EvmConfig and the pool do" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val berlinOnly =
      config.withUpdatedForkBlocks(_.copy(magnetoBlockNumber = Long.MaxValue, berlinBlockNumber = magnetoBlock))
    def onEtc(n: BigInt) =
      StdSignedTransactionValidator.validate(
        signType1(),
        senderAccount,
        preForkHeader.copy(number = BlockNumber(n)),
        BigInt(0),
        BigInt(0)
      )(using berlinOnly)
    reason(onEtc(magnetoBlock - 1)) should include("TYPE_1_TX_NOT_SUPPORTED")
    onEtc(magnetoBlock) shouldBe a[Right[?, ?]]
  }

  it should "take Magneto from the shipped ETC and Mordor confs (core-geth EIP2930FBlock)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val root = com.typesafe.config.ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
    def shipped(name: String) = BlockchainConfig.fromRawConfig(root.getConfig(s"fukuii.blockchains.$name"))
    // params/config_classic.go:93 and params/config_mordor.go:75 at core-geth v1.12.23.
    for (name, magneto) <- Seq("etc" -> BigInt(13_189_133), "mordor" -> BigInt(3_985_893)) do
      val cfg = shipped(name)
      cfg.forkBlockNumbers.magnetoBlockNumber.min(cfg.forkBlockNumbers.berlinBlockNumber) shouldBe magneto
      val stx = SignedTransaction.sign(
        TransactionWithAccessList(
          chainId = cfg.chainId.value,
          nonce = BigInt(0),
          gasPrice = GasPrice(1_000_000_000),
          gasLimit = GasAmount(21000),
          receivingAddress = Some(Address(1)),
          value = BigInt(0),
          payload = ByteString.empty,
          accessList = Nil
        ),
        senderKeys,
        Some(cfg.chainId.value)
      )
      def at(n: BigInt) =
        StdSignedTransactionValidator.validate(
          stx,
          senderAccount,
          preForkHeader.copy(number = BlockNumber(n)),
          BigInt(0),
          BigInt(0)
        )(using cfg)
      reason(at(magneto - 1)) should include("TYPE_1_TX_NOT_SUPPORTED")
      at(magneto) shouldBe a[Right[?, ?]]
  }
