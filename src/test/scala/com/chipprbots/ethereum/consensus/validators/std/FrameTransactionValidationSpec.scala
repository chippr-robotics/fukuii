package com.chipprbots.ethereum.consensus.validators.std

import org.apache.pekko.util.ByteString

import scala.io.Source

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.*
import com.chipprbots.ethereum.consensus.validators.SignedTransactionValid
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkTimestamps
import com.chipprbots.ethereum.utils.NetworkType

/** EIP-8141's validity before execution ([[StdSignedTransactionValidator]]'s frame branch), on the EIP's own no-proofs
  * vector: type 0x06 only from Bogotá and only on ETH, the chain id, the sender nonce, the `max_fee` budget at the
  * block's base fee and the two-dimensional block reservation.
  */
class FrameTransactionValidationSpec extends AnyFlatSpec with Matchers:

  private val AmsterdamTs = 5_000L
  private val BogotaTs = 6_000L

  private val ethBogota: BlockchainConfig = Config.blockchains.blockchainConfig.copy(
    networkType = NetworkType.ETH,
    chainId = ChainId(1),
    forkTimestamps = ForkTimestamps(
      shanghaiTimestamp = Some(1_000L),
      cancunTimestamp = Some(2_000L),
      pragueTimestamp = Some(3_000L),
      osakaTimestamp = Some(4_000L),
      amsterdamTimestamp = Some(AmsterdamTs),
      bogotaTimestamp = Some(BogotaTs)
    )
  )

  private val tx: FrameTransaction =
    val src = Source.fromResource("eip8141/hegota-devnet-v1.0.0/tx-hash-vectors.json")
    val raw =
      try
        parse(src.mkString).children.head \ "rawTransaction" match
          case JString(s) => Hex.decode(s.stripPrefix("0x"))
          case other      => fail(s"rawTransaction: $other")
      finally src.close()
    FrameTransaction.decode(rlp.rawDecodeExact(raw.tail))

  private val header: BlockHeader =
    Fixtures.Blocks.Block3125369.header
      .copy(gasLimit = GasAmount(BigInt(30_000_000)), unixTimestamp = Timestamp(BogotaTs))

  private def account(nonce: BigInt) = Account(nonce = UInt256(nonce), balance = UInt256(0))

  private def validate(
      t: FrameTransaction,
      h: BlockHeader = header,
      nonce: BigInt = tx.nonce,
      accumExec: BigInt = 0,
      accumState: BigInt = 0
  )(using cfg: BlockchainConfig) =
    StdSignedTransactionValidator.validate(
      SignedTransaction(t),
      account(nonce),
      h,
      BigInt(0),
      BigInt(0),
      accumExec,
      accumState
    )

  "a frame transaction" should "be valid from Bogota on ETH, with no signature and an empty payer balance" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = ethBogota
    validate(tx) shouldBe Right(SignedTransactionValid)
  }

  it should "be refused before Bogota, on a chain without Bogota and on ETC" taggedAs (UnitTest, ConsensusTest) in {
    def notSupported(r: Either[Any, Any]) = r match
      case Left(TransactionSyntaxError(why)) => why should startWith("TYPE_6_TX_NOT_SUPPORTED")
      case other                             => fail(s"expected TYPE_6_TX_NOT_SUPPORTED, got $other")
    notSupported(validate(tx, header.copy(unixTimestamp = Timestamp(BogotaTs - 1)))(using ethBogota))
    val noBogota = ethBogota.copy(forkTimestamps = ethBogota.forkTimestamps.copy(bogotaTimestamp = None))
    notSupported(validate(tx)(using noBogota))
    notSupported(validate(tx)(using ethBogota.copy(networkType = NetworkType.ETC)))
  }

  it should "be refused for another chain id, another nonce, too small a budget or no block room" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = ethBogota
    validate(tx.copy(chainId = 2)) shouldBe a[Left[?, ?]]
    validate(tx, nonce = tx.nonce + 1) shouldBe Left(TransactionNonceError(UInt256(tx.nonce), UInt256(tx.nonce + 1)))
    // max_fee must cover max_gas * base_fee: raise the base fee one above max_fee / max_gas
    val tooDear = tx.maxFee / FrameTransaction.maxGas(tx) + 1
    validate(tx, header.copy(extraFields = BlockHeader.HeaderExtraFields.HefPostOlympia(tooDear))) shouldBe a[
      Left[?, ?]
    ]
    val reservation = FrameTransaction.executionReservation(tx)
    validate(tx, accumExec = header.gasLimit.value - reservation + 1) shouldBe
      Left(
        TransactionExecutionGasExceedsBlockCapacity(
          reservation,
          header.gasLimit.value - reservation + 1,
          header.gasLimit.value
        )
      )
  }

  it should "be refused when a frame uses mode 4 while EIP-7906 is off" taggedAs (UnitTest, ConsensusTest) in {
    given BlockchainConfig = ethBogota
    val withAssert = tx.copy(frames = tx.frames :+ tx.frames.last.copy(mode = Frame.ModeAssert))
    validate(withAssert) match
      case Left(TransactionSyntaxError(why)) => why should include("unknown mode 4")
      case other                             => fail(s"expected a syntax error, got $other")
  }

  it should "carry at most EIP-7594's six blobs, and report GASPRICE with the block's blob base fee" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = ethBogota
    def blobs(n: Int) =
      (1 to n).toList.map(i =>
        BlobVersionedHash(org.apache.pekko.util.ByteString(Array[Byte](1) ++ Array.fill[Byte](31)(i.toByte)))
      )
    validate(tx.copy(blobVersionedHashes = blobs(6))) shouldBe Right(SignedTransactionValid)
    validate(tx.copy(blobVersionedHashes = blobs(7))) match
      case Left(TransactionSyntaxError(why)) => why should include("too many blobs (7 > 6)")
      case other                             => fail(s"expected a syntax error, got $other")
    // EIP-8141 "Fee budget": the blob fee comes out of max_fee before the tip, so a budget that covers the full tip at
    // blob base fee 0 does not at a blob base fee of 10^6, and GASPRICE (effectiveGasPrice) sees the difference.
    val baseFee = BigInt(7)
    val t = tx.copy(blobVersionedHashes = blobs(1), maxPriorityFeePerGas = 1000)
    val g = FrameTransaction.maxGas(t)
    val budget = t.copy(maxFee = g * baseFee + FrameTransaction.GasPerBlob * 1_000_000 + g * 1000 / 2)
    Transaction.effectiveGasPrice(budget, Some(baseFee)) shouldBe baseFee + 1000
    Transaction.effectiveGasPrice(budget, Some(baseFee), BigInt(1_000_000)) shouldBe
      FrameTransaction.gasPriceAt(budget, baseFee, BigInt(1_000_000))
    Transaction.effectiveGasPrice(budget, Some(baseFee), BigInt(1_000_000)) shouldBe baseFee + 500
  }

  // spec 033 T007 P3 review W2: the payload builder's prune (EngineApiService.buildLeniently) leaves out a later
  // transaction that no longer fits the block by the validator's own rule, which for a frame transaction is its two
  // reservations, not its gas limit (max_gas, both dimensions together).
  "a frame transaction's block capacity" should "be the validator's two reservations, shared with the builder's prune" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given BlockchainConfig = ethBogota
    val limit = header.gasLimit.value // 30M
    def withSenderFrame(exec: BigInt) = tx.copy(
      maxFee = BigInt(10).pow(30),
      frames = tx.frames :+ Frame(Frame.ModeSender, 0, Some(Address(0x42)), exec, 1_000_000, 0, ByteString.empty)
    )
    // execution reservation 6M, state 1M: max_gas is above 7M
    val ft = withSenderFrame(6_000_000 - FrameTransaction.executionReservation(withSenderFrame(0)))
    FrameTransaction.executionReservation(ft) shouldBe BigInt(6_000_000)
    FrameTransaction.totalStateLimit(ft) shouldBe BigInt(1_000_000)
    FrameTransaction.maxGas(ft) should be > BigInt(5_000_000)
    // an earlier state-heavy transaction left 5M of state room and 20M of execution room
    val (accumExec, accumState) = (limit - 20_000_000, limit - 5_000_000)
    // the gas-limit rule refuses it: max_gas does not fit the state room
    StdSignedTransactionValidator.blockGasCapacityError(
      ft.gasLimit.value,
      limit,
      header.unixTimestamp,
      accumExec,
      accumExec,
      accumState
    ) shouldBe defined
    // the frame rule, and so the prune, keeps it, as block validation does
    StdSignedTransactionValidator.blockGasCapacityErrorFor(
      ft,
      limit,
      header.unixTimestamp,
      accumExec,
      accumExec,
      accumState
    ) shouldBe None
    validate(ft, accumExec = accumExec, accumState = accumState) shouldBe Right(SignedTransactionValid)
    // and both refuse it, with the same error, once either dimension is a gas short
    for (exec, state) <- Seq((limit - 6_000_000 + 1, accumState), (accumExec, limit - 1_000_000 + 1)) do
      val refusal = StdSignedTransactionValidator.blockGasCapacityErrorFor(
        ft,
        limit,
        header.unixTimestamp,
        exec,
        exec,
        state
      )
      refusal shouldBe defined
      validate(ft, accumExec = exec, accumState = state) shouldBe Left(refusal.get)
  }
