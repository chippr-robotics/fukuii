package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.*
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValid
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** #1438: EIP-7623's validity rule, `tx.gas >= 21,000 + 10 * tokens`, wherever EIP-7623 is active before Amsterdam —
  * ETH Prague and Osaka, and on ETC from ETC Fork 2 (B-760). On ETC it is off under ETC Fork 1 alone; the retired
  * Olympia applied it.
  *
  * execution-specs prague/osaka `validate_transaction`: `max(intrinsic.regular, intrinsic.calldata_floor) > tx.gas`
  * raises; go-ethereum `ErrFloorDataGas` from `IsPrague`, in the state transition and the txpool. fukuii charged the
  * floor but never checked it: a transaction below its floor executed, was charged more than its gas limit, and the
  * negative refund wrapped in UInt256.
  *
  * The floor and its activation are BlockPreparator's own (`calcFloorDataGas`, `eip7623Active`), so what the validator
  * admits is exactly what the preparator can charge without going over the limit.
  */
// scalastyle:off magic.number
class Eip7623FloorValiditySpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val recipient: Address = Address(Hex.decode("83c7e323d189f18725ac510004fdc2941f8c4a78"))
  private val senderAccount: Account = Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(30)))

  private def nonZeros(n: Int): ByteString = ByteString(Array.fill[Byte](n)(0x01))

  private def validate(
      stx: SignedTransaction,
      header: BlockHeader,
      config: BlockchainConfig
  ): Either[SignedTransactionError, SignedTransactionValid] =
    val upfront = stx.tx.gasLimit.value * BigInt(1_000_000_000)
    StdSignedTransactionValidator.validate(stx, senderAccount, header, upfront, 0)(using config)

  /** 1,000 non-zero bytes to an EOA: intrinsic 21,000 + 16,000 = 37,000; EIP-7623 floor 21,000 + 4,000 x 10 = 61,000.
    */
  private def heavyCall(gasLimit: BigInt, config: BlockchainConfig): SignedTransaction =
    dynamicFeeTx(Some(recipient), value = 0, gasLimit = gasLimit, payload = nonZeros(1000), config = config)

  // preAmsterdamConfig: Shanghai 0 / Cancun 60 / Prague 120 / Osaka 180, londonBlockNumber 0 (hive's London mapping).
  private val atCancun = preAmsterdamHeader(46, 60)
  private val atPrague = preAmsterdamHeader(46, 120)
  private val atOsaka = preAmsterdamHeader(46, 180)

  // ── ETH: the block validator ─────────────────────────────────────────────────────────────────────────────────────

  Seq("Prague" -> atPrague, "Osaka" -> atOsaka).foreach { case (fork, header) =>
    s"ETH $fork: a transaction below its EIP-7623 floor" should "be invalid, reported as the floor error" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val result = validate(heavyCall(60999, preAmsterdamConfig), header, preAmsterdamConfig)
      result shouldBe Left(TransactionNotEnoughGasForFloorError(60999, 61000))
      result.left.toOption.get.toString should startWith("INTRINSIC_GAS_BELOW_FLOOR_GAS_COST")
    }

    it should "be valid with exactly the floor" taggedAs (UnitTest, ConsensusTest) in {
      validate(heavyCall(61000, preAmsterdamConfig), header, preAmsterdamConfig) shouldBe Right(SignedTransactionValid)
    }

    it should "report the intrinsic error first when it is below both" taggedAs (UnitTest, ConsensusTest) in {
      validate(heavyCall(36999, preAmsterdamConfig), header, preAmsterdamConfig) shouldBe
        Left(TransactionNotEnoughGasForIntrinsicError(36999, 37000))
    }

    it should "anchor a creation's floor at 21,000, without the 32,000 creation cost" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      // 2,000 non-zero bytes of initcode: intrinsic 21,000 + 32,000 + 32,000 + 2 x 63 words = 85,126; floor 21,000 +
      // 8,000 x 10 = 101,000 (133,000 if the creation cost were folded in).
      def create(gasLimit: BigInt) =
        dynamicFeeTx(None, value = 0, gasLimit = gasLimit, payload = nonZeros(2000), config = preAmsterdamConfig)
      validate(create(100999), header, preAmsterdamConfig) shouldBe
        Left(TransactionNotEnoughGasForFloorError(100999, 101000))
      validate(create(101000), header, preAmsterdamConfig) shouldBe Right(SignedTransactionValid)
    }
  }

  "ETH Cancun (before EIP-7623)" should "accept the transaction at its intrinsic cost, below the floor, as before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    validate(heavyCall(37000, preAmsterdamConfig), atCancun, preAmsterdamConfig) shouldBe Right(SignedTransactionValid)
  }

  // ── ETC: Fork 1, then Fork 2 ─────────────────────────────────────────────────────────────────────────────────────────

  private val OlympiaBlock = BigInt(1000)
  private val Fork2Block = BigInt(1100)

  private val etcConfig: BlockchainConfig =
    setup.blockchainConfig
      .copy(
        networkType = NetworkType.ETC,
        forkTimestamps = ForkTimestamps(),
        etcForkSchedule = EtcForkSchedule(
          fork1 = Some(ForkActivation.AtBlock(OlympiaBlock))
        )
      )
      .withUpdatedForkBlocks(
        _.copy(
          frontierBlockNumber = 0,
          homesteadBlockNumber = 0,
          eip150BlockNumber = 0,
          eip155BlockNumber = 0,
          eip160BlockNumber = 0,
          eip161BlockNumber = 0,
          byzantiumBlockNumber = 0,
          constantinopleBlockNumber = 0,
          petersburgBlockNumber = 0,
          istanbulBlockNumber = 0,
          atlantisBlockNumber = 0,
          aghartaBlockNumber = 0,
          phoenixBlockNumber = 0,
          magnetoBlockNumber = 0,
          berlinBlockNumber = 0,
          mystiqueBlockNumber = 0,
          spiralBlockNumber = 900
        )
      )

  private def etcHeader(number: BigInt): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount.Zero,
      extraFields = if number >= OlympiaBlock then HefPostOlympia(BigInt(0)) else HefEmpty
    )

  private def etcHeavyCall(gasLimit: BigInt): SignedTransaction =
    legacyTx(Some(recipient), value = 0, gasLimit = gasLimit, payload = nonZeros(1000), config = etcConfig)

  /** ETC Fork 1 at `OlympiaBlock` and ETC Fork 2, which carries EIP-7623, at `Fork2Block`. */
  private val etcFork2Config: BlockchainConfig = etcConfig.copy(etcForkSchedule =
    EtcForkSchedule(Some(ForkActivation.AtBlock(OlympiaBlock)), Some(ForkActivation.AtBlock(Fork2Block)))
  )

  "ETC from ETC Fork 2: a legacy transaction below its EIP-7623 floor" should "be invalid, reported as the floor error" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    // 1,000 non-zero bytes: intrinsic 21,000 + 16,000 = 37,000; floor 21,000 + 4,000 x 10 = 61,000
    for n <- Seq(Fork2Block, Fork2Block + 1) do
      validate(etcHeavyCall(60999), etcHeader(n), etcFork2Config) shouldBe
        Left(TransactionNotEnoughGasForFloorError(60999, 61000))
      validate(etcHeavyCall(61000), etcHeader(n), etcFork2Config) shouldBe Right(SignedTransactionValid)
    BlockPreparator.eip7623Active(Fork2Block, Timestamp(0L))(using etcFork2Config) shouldBe true
  }

  it should "be charged at execution from Fork 2: 61,000 gas at Fork 2, 37,000 one block before" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    // The charge is what moves receipts and the state root: the same 1,000-byte call to a plain account, executed as
    // a block, pays the floor (21,000 + 4,000 x 10) from Fork 2 and its intrinsic cost (21,000 + 1,000 x 16) before.
    val world = setup.emptyWorld.saveAccount(senderAddress, senderAccount)
    val tx = etcHeavyCall(100_000)
    executeBlock(Seq(tx), etcHeader(Fork2Block), world, etcFork2Config).gasUsed shouldBe BigInt(61_000)
    executeBlock(Seq(tx), etcHeader(Fork2Block - 1), world, etcFork2Config).gasUsed shouldBe BigInt(37_000)
  }

  it should "be valid one block before Fork 2, under Fork 1 alone" taggedAs (UnitTest, ConsensusTest, OlympiaTest) in {
    validate(etcHeavyCall(37000), etcHeader(Fork2Block - 1), etcFork2Config) shouldBe Right(SignedTransactionValid)
    BlockPreparator.eip7623Active(Fork2Block - 1, Timestamp(Long.MaxValue))(using etcFork2Config) shouldBe false
  }

  "ETC under ETC Fork 1 alone: a legacy transaction below its EIP-7623 floor" should "be valid: the floor is Fork 2's" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    validate(etcHeavyCall(37000), etcHeader(OlympiaBlock), etcConfig) shouldBe Right(SignedTransactionValid)
    validate(etcHeavyCall(60999), etcHeader(OlympiaBlock), etcConfig) shouldBe Right(SignedTransactionValid)
  }

  "ETC before ETC Fork 1 (Spiral)" should "accept the transaction at its intrinsic cost, below the floor, as before" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    validate(etcHeavyCall(37000), etcHeader(OlympiaBlock - 1), etcConfig) shouldBe Right(SignedTransactionValid)
  }

  // ── The txpool's stateless pre-filter ────────────────────────────────────────────────────────────────────────────

  private val osakaAtGenesis: BlockchainConfig = preAmsterdamConfig.copy(forkTimestamps =
    ForkTimestamps(
      shanghaiTimestamp = Some(0L),
      cancunTimestamp = Some(0L),
      pragueTimestamp = Some(0L),
      osakaTimestamp = Some(0L)
    )
  )
  private val cancunAtGenesis: BlockchainConfig =
    preAmsterdamConfig.copy(forkTimestamps = ForkTimestamps(shanghaiTimestamp = Some(0L), cancunTimestamp = Some(0L)))

  /** The chain head the pool filters under (WI-14: the fork active at the head). Past every fork at genesis. */
  private val Head: Timestamp = Timestamp(1_000L)

  "The txpool pre-filter on an ETH chain past Prague" should "drop a transaction below its floor and keep one at it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(60999, osakaAtGenesis)), Head)(using
      osakaAtGenesis
    ) shouldBe empty
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(61000, osakaAtGenesis)), Head)(using
      osakaAtGenesis
    ) should have size 1
  }

  it should "keep applying the intrinsic rule alone on an ETH chain that has no Prague" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(37000, cancunAtGenesis)), Head)(using
      cancunAtGenesis
    ) should have size 1
  }

  it should "leave ETC admission unchanged: the ETC stateless filter applies no floor and reads no head" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    // The ETC filter never reads the head: this one fails the test if it is read.
    SignedTransactionWithSender.getStatelessValidTransactions(
      Seq(etcHeavyCall(37000)),
      fail("the ETC stateless filter read the chain head")
    )(using etcConfig) should have size 1
  }

  it should "apply the floor where Amsterdam is scheduled, while the head is before Amsterdam" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // amsterdamConfig: Osaka at 180, Amsterdam at 360; a head at 300 is Osaka. Before WI-14 (#1430) the filter used
    // the latest configured fork as its "now" and could not tell which floor applied here, so it applied none and kept
    // this 37,000-gas transaction. It now takes the fork from the head, and Osaka's rule is EIP-7623's.
    val osakaHead = Timestamp(300L)
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(37000, amsterdamConfig)), osakaHead)(using
      amsterdamConfig
    ) shouldBe empty
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(60999, amsterdamConfig)), osakaHead)(using
      amsterdamConfig
    ) shouldBe empty
    SignedTransactionWithSender.getStatelessValidTransactions(Seq(heavyCall(61000, amsterdamConfig)), osakaHead)(using
      amsterdamConfig
    ) should have size 1
  }

  // ── Execution: the block is rejected, and the refund can no longer wrap ──────────────────────────────────────────

  /** The test setup's own preparator validates nothing (MockValidatorsAlwaysSucceed); this one uses the real rule. */
  private lazy val validatingPreparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  "A Prague block holding a transaction below its floor" should "be rejected, the transaction reported as the floor error" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val result =
      validatingPreparator.executeTransactions(Seq(heavyCall(60999, preAmsterdamConfig)), block45World, atPrague)(using
        preAmsterdamConfig
      )
    result.left.map(_.reason).left.toOption.getOrElse("") should startWith("INTRINSIC_GAS_BELOW_FLOOR_GAS_COST")
  }

  it should "execute when the transaction carries exactly its floor" taggedAs (UnitTest, ConsensusTest) in {
    val result =
      validatingPreparator.executeTransactions(Seq(heavyCall(61000, preAmsterdamConfig)), block45World, atPrague)(using
        preAmsterdamConfig
      )
    result.map(_.receipts.map(_.cumulativeGasUsed)) shouldBe Right(Seq(BigInt(61000)))
  }

  "Executing a transaction below its floor without validating it" should "fail loudly instead of wrapping the refund" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // Only a path that skips the validator can get here. Before, it returned gasUsed 61,000 for a 60,999 gas limit and
    // refunded the sender -1 x gasPrice, wrapped modulo 2^256.
    val thrown = intercept[IllegalStateException] {
      execute(heavyCall(60999, preAmsterdamConfig), atPrague, block45World, preAmsterdamConfig)
    }
    thrown.getMessage should include("calldata floor 61000")
  }

  it should "charge exactly the floor, and no more than the gas limit, at the floor" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    execute(heavyCall(61000, preAmsterdamConfig), atPrague, block45World, preAmsterdamConfig).gasUsed shouldBe
      BigInt(61000)
  }
