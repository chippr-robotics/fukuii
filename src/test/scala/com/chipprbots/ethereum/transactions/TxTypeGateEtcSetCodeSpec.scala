package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType

/** B-324, as B-760 leaves it: ECIP-1121 brought EIP-7702 ("Set EOA account code", transaction type 0x04) to ETC at
  * Olympia, a block-number fork; spec 032 T060 retired Olympia and B-760 (user decision 2026-12-08) puts EIP-7702 in
  * ETC Fork 1. On ETC the pool and RPC gate ([[TxTypeGate]]) refuses type 4 before Fork 1, naming it, and admits it
  * from Fork 1 on; it reads no Prague timestamp (ETH's Prague timestamp is not consulted on ETC). The consensus
  * validator's gate is pinned by `EtcTxTypeAdmissionSpec`. Formerly TxTypeGateOlympiaSpec.
  */
class TxTypeGateEtcSetCodeSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  private val ForkAt: BigInt = 30_000_000

  /** ETC Fork 1 at `ForkAt`, and a Prague timestamp, which ETC must not read. */
  private def withForks(cfg: BlockchainConfig): BlockchainConfig =
    withPrague(cfg).copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(ForkAt))))

  private def withPrague(cfg: BlockchainConfig): BlockchainConfig =
    cfg.copy(forkTimestamps = cfg.forkTimestamps.copy(pragueTimestamp = Some(0L)))

  private def head(number: BigInt): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      extraFields = if number >= ForkAt then HefPostOlympia(BigInt(0)) else HefEmpty
    )

  private def setCodeTx(chainId: BigInt): SetCodeTransaction =
    SetCodeTransaction(
      chainId,
      nonce = 0,
      maxPriorityFeePerGas = 1_000_000_000,
      maxFeePerGas = 2_000_000_000,
      gasLimit = GasAmount(100_000),
      receivingAddress = Some(Address(0x42)),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      authorizationList = List(SetCodeAuthorization(chainId, Address(0x44), 0, 0, 1, 1))
    )

  for name <- Seq("etc", "mordor") do
    s"TxTypeGate on $name" should "refuse type 4 before ETC Fork 1, naming it, and admit it from Fork 1 on" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      given cfg: BlockchainConfig = withForks(shipped(name))
      cfg.networkType shouldBe NetworkType.ETC
      val tx = setCodeTx(cfg.chainId.value)
      for n <- Seq(ForkAt - 2, ForkAt - 1) do
        withClue(s"block $n: ") {
          TxTypeGate.inactiveFork(tx, ForkPoint.of(head(n))) shouldBe Some("ETC Fork 1")
          TxTypeGate.activeTypes(ForkPoint.of(head(n))) should not contain Transaction.Type04
        }
      for n <- Seq(ForkAt, ForkAt + 1) do
        withClue(s"block $n: ") {
          TxTypeGate.inactiveFork(tx, ForkPoint.of(head(n))) shouldBe None
          TxTypeGate.activeTypes(ForkPoint.of(head(n))) should contain(Transaction.Type04)
        }
      // The pool reads the pending block (head + 1): a head one block before Fork 1 admits for the fork block.
      TxAdmission.typeRejection(tx, head(ForkAt - 2)) shouldBe
        Some(TxAdmission.Rejection.TypeNotSupported(Transaction.Type04.toInt, "ETC Fork 1"))
      TxAdmission.typeRejection(tx, head(ForkAt - 1)) shouldBe None
      TxAdmission.typeRejection(tx, head(ForkAt)) shouldBe None
    }

    it should "admit type 4 by a Fork 1 timestamp, whatever the number" taggedAs (UnitTest, OlympiaTest) in {
      given cfg: BlockchainConfig =
        shipped(name).copy(etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtTimestamp(1_000L))))
      val tx = setCodeTx(cfg.chainId.value)
      TxTypeGate.inactiveFork(tx, ForkPoint(BigInt(10).pow(9), Timestamp(999L))) shouldBe Some("ETC Fork 1")
      TxTypeGate.inactiveFork(tx, ForkPoint(1, Timestamp(1_000L))) shouldBe None
    }

    it should "refuse type 4 on the shipped config, which schedules no fork, a Prague timestamp notwithstanding" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      given cfg: BlockchainConfig = withPrague(shipped(name))
      TxTypeGate.inactiveFork(setCodeTx(cfg.chainId.value), ForkPoint.of(head(ForkAt))) shouldBe Some("ETC Fork 1")
      TxTypeGate.activeTypes(ForkPoint.of(head(ForkAt))) should not contain Transaction.Type04
    }
