package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import cats.effect.IO

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.jsonrpc.TxArgs
import com.chipprbots.ethereum.jsonrpc.TxDefaults
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation

/** Spec 032 slice 5 (T050): the pool and the RPCs that build a transaction for the chain head read the fork rules at
  * the pending block on ETC, (head.number + 1, head.timestamp), and at the head itself on ETH, as before.
  *
  * Bastion, Olympia Zero and Frames gate nothing in the pool until slice 4, so the timestamp cases ask the schedule's
  * own predicate at the point the pool reads: what any gate moved onto those forks will see.
  */
class PendingBlockForkPointSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  private val ZeroAt: BigInt = 30_000_000
  private val BastionTime: Long = 1_900_000_000L

  private def withSchedule(cfg: BlockchainConfig, schedule: EtcForkSchedule): BlockchainConfig =
    cfg.copy(etcForkSchedule = schedule)

  /** Mordor with Olympia Zero, ETC's fee market, at block `ZeroAt`. */
  private lazy val mordorZero: BlockchainConfig =
    withSchedule(shipped("mordor"), EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(ZeroAt))))

  private def header(number: BigInt, time: Long, baseFee: Option[BigInt] = None): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      unixTimestamp = Timestamp(time),
      extraFields = baseFee.fold(HefEmpty)(HefPostOlympia(_))
    )

  private val dynamicFeeTx: Transaction =
    TransactionWithDynamicFee(63, 0, 0, 0, GasAmount(21000), Some(Address(1)), 0, ByteString.empty, Nil)

  "ForkPoint.admission" should "be the pending block (head.number + 1, head.timestamp) on ETC" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    given BlockchainConfig = shipped("etc")
    ForkPoint.admission(header(100, 1_000)) shouldBe ForkPoint(101, Timestamp(1_000))
  }

  it should "be the head's own point on ETH, unchanged by spec 032" taggedAs (UnitTest, OlympiaTest) in {
    for name <- Seq("eth", "sepolia", "hoodi", "plataberget") do
      given BlockchainConfig = shipped(name)
      ForkPoint.admission(header(100, 1_000)) shouldBe ForkPoint(100, Timestamp(1_000))
  }

  it should "see a timestamp-activated ETC fork once the head has reached its time" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    given cfg: BlockchainConfig =
      withSchedule(shipped("mordor"), EtcForkSchedule(bastion = Some(ForkActivation.AtTimestamp(BastionTime))))
    def bastionAt(head: BlockHeader): Boolean =
      val at = ForkPoint.admission(head)
      cfg.etcForkSchedule.isBastionActive(at.number, at.timestamp)
    // The pending block's timestamp is not known; the head's is a lower bound for it.
    bastionAt(header(500, BastionTime - 1)) shouldBe false
    bastionAt(header(500, BastionTime)) shouldBe true
    bastionAt(header(500, BastionTime + 13)) shouldBe true
  }

  it should "see a block-activated ETC fork from the head one block before it" taggedAs (UnitTest, OlympiaTest) in {
    given cfg: BlockchainConfig =
      withSchedule(shipped("mordor"), EtcForkSchedule(olympiaZero = Some(ForkActivation.AtBlock(500))))
    def zeroAt(head: BlockHeader): Boolean =
      val at = ForkPoint.admission(head)
      cfg.etcForkSchedule.isOlympiaZeroActive(at.number, at.timestamp)
    zeroAt(header(498, 0)) shouldBe false
    zeroAt(header(499, 0)) shouldBe true
  }

  "TxAdmission.typeRejection" should "admit type 2 on ETC once the next block is past the fee market's activation" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    given BlockchainConfig = mordorZero
    TxAdmission.typeRejection(dynamicFeeTx, header(ZeroAt - 2, 0)) shouldBe
      Some(TxAdmission.Rejection.TypeNotSupported(2, "Olympia Zero"))
    TxAdmission.typeRejection(dynamicFeeTx, header(ZeroAt - 1, 0)) shouldBe None
  }

  it should "keep ETH's head rule: type 2 waits until the head is London's block" taggedAs (UnitTest, OlympiaTest) in {
    given cfg: BlockchainConfig = shipped("eth")
    val london = cfg.forkBlockNumbers.londonBlockNumber
    val tx = TransactionWithDynamicFee(1, 0, 0, 0, GasAmount(21000), Some(Address(1)), 0, ByteString.empty, Nil)
    TxAdmission.typeRejection(tx, header(london - 1, 0)) shouldBe
      Some(TxAdmission.Rejection.TypeNotSupported(2, "London"))
    TxAdmission.typeRejection(tx, header(london, 0, Some(BigInt(10)))) shouldBe None
  }

  "ForkPoint.admissionBaseFee" should "be the fork block's base fee on ETC with the head one block before" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    given cfg: BlockchainConfig = mordorZero
    val head = header(ZeroAt - 1, 0)
    // Olympia Zero pins the fork block's base fee at 0: a base fee all the same, where the block before has none
    ForkPoint.admissionBaseFee(head) shouldBe Some(BaseFeeCalculator.calcBaseFee(head, cfg))
    ForkPoint.admissionBaseFee(head) shouldBe Some(BaseFeeCalculator.PinnedZeroBaseFee)
    ForkPoint.admissionBaseFee(header(ZeroAt - 2, 0)) shouldBe None
    ForkPoint.admissionBaseFee(header(ZeroAt + 5, 0, Some(BigInt(7)))) shouldBe Some(BigInt(7))
  }

  it should "be the head's base fee on ETH, and none for a pre-London head" taggedAs (UnitTest, OlympiaTest) in {
    given cfg: BlockchainConfig = shipped("eth")
    val london = cfg.forkBlockNumbers.londonBlockNumber
    ForkPoint.admissionBaseFee(header(london - 1, 0)) shouldBe None
    ForkPoint.admissionBaseFee(header(london, 0, Some(BigInt(10)))) shouldBe Some(BigInt(10))
  }

  // Spec 032 T060: ECIP-1122's minimum tip is not in force on ETC, so the floor at the fork block is the same 1 wei the
  // pool applies before it, measured against the fork block's pinned base fee of 0.
  "TxAdmission.tipRejection" should "apply ETC's 1 wei floor against the fork block's base fee from the head one block before" taggedAs (
    UnitTest,
    OlympiaTest
  ) in {
    given cfg: BlockchainConfig = mordorZero.copy(minTip = BigInt(1_000_000_000))
    val head = header(ZeroAt - 1, 0)
    def legacy(price: BigInt) =
      LegacyTransaction(0, GasPrice(price), GasAmount(21000), Some(Address(1)), 0, ByteString.empty)
    TxAdmission.tipRejection(legacy(1), Some(head)) shouldBe None
    TxAdmission.tipRejection(legacy(0), Some(head)) shouldBe Some(TxAdmission.Rejection.TipBelowMinimum(0, 1))
    // Two blocks before, the next block is still before the fee market: the 1 wei floor on the whole gas price.
    TxAdmission.tipRejection(legacy(1), Some(header(ZeroAt - 2, 0))) shouldBe None
    TxAdmission.tipRejection(legacy(0), Some(header(ZeroAt - 2, 0))) shouldBe
      Some(TxAdmission.Rejection.TipBelowMinimum(0, 1))
  }

  "TxDefaults.setFeeDefaults" should "fill 1559 fees on ETC from the head one block before the fee market" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val cfg = mordorZero
    val head = header(ZeroAt - 1, 0)
    val fork = BaseFeeCalculator.calcBaseFee(head, cfg)
    TxDefaults.setFeeDefaults(TxArgs(), env(head, cfg)) shouldBe
      Right(TxArgs(maxFeePerGas = Some(fork * 2 + 42), maxPriorityFeePerGas = Some(BigInt(42))))
    TxDefaults.setFeeDefaults(TxArgs(), env(header(ZeroAt - 2, 0), cfg)) shouldBe
      Right(TxArgs(gasPrice = Some(GasPrice(42))))
  }

  it should "keep ETH's head rule: a pre-London head gets a legacy gas price" taggedAs (UnitTest, RPCTest) in {
    val cfg = shipped("eth")
    val head = header(cfg.forkBlockNumbers.londonBlockNumber - 1, 0)
    TxDefaults.setFeeDefaults(TxArgs(), env(head, cfg)) shouldBe Right(TxArgs(gasPrice = Some(GasPrice(42))))
  }

  private def env(head: BlockHeader, cfg: BlockchainConfig): TxDefaults.Env =
    TxDefaults.Env(
      head = head,
      config = cfg,
      suggestGasPrice = () => BigInt(42),
      suggestGasTipCap = () => BigInt(42),
      poolNonce = _ => IO.pure(BigInt(0)),
      estimateGas = _ => IO.pure(Right(BigInt(21000)))
    )
