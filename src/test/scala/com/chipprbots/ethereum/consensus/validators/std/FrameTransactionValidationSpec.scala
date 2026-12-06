package com.chipprbots.ethereum.consensus.validators.std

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
    val src = Source.fromResource("eip8141/eips-75fa26cc/tx-hash-vectors.json")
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
