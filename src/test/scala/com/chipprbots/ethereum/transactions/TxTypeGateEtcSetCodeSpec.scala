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

/** B-324, as spec 032 T060 leaves it: ECIP-1121 brought EIP-7702 ("Set EOA account code", transaction type 0x04) to ETC
  * at Olympia, a block-number fork. Spec 032 (Q2) moves EIP-7702 to Frames (T086) and T060 retired Olympia, so on ETC
  * the pool and RPC gate ([[TxTypeGate]]) refuses type 4 at every block, under Bastion and Olympia Zero too, naming
  * Frames, and reads no timestamp (ETH's Prague timestamp is not consulted on ETC). The consensus validator's gate is
  * pinned by `EtcTxTypeAdmissionSpec`. Formerly TxTypeGateOlympiaSpec.
  */
class TxTypeGateEtcSetCodeSpec extends AnyFlatSpec with Matchers:

  private lazy val shippedRoot = ConfigFactory.parseResources("conf/base/blockchains.conf").atPath("fukuii").resolve()
  private def shipped(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shippedRoot.getConfig(s"fukuii.blockchains.$name"))

  private val ForkAt: BigInt = 30_000_000

  /** Bastion and Olympia Zero at `ForkAt`, and a Prague timestamp, which ETC must not read. */
  private def withForks(cfg: BlockchainConfig): BlockchainConfig =
    cfg.copy(
      etcForkSchedule = EtcForkSchedule(
        bastion = Some(ForkActivation.AtBlock(ForkAt)),
        olympiaZero = Some(ForkActivation.AtBlock(ForkAt))
      ),
      forkTimestamps = cfg.forkTimestamps.copy(pragueTimestamp = Some(0L))
    )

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
    s"TxTypeGate on $name" should "refuse type 4 before and under Bastion and Olympia Zero, naming Frames" taggedAs (
      UnitTest,
      OlympiaTest
    ) in {
      given cfg: BlockchainConfig = withForks(shipped(name))
      cfg.networkType shouldBe NetworkType.ETC
      val tx = setCodeTx(cfg.chainId.value)
      for n <- Seq(ForkAt - 2, ForkAt - 1, ForkAt, ForkAt + 1) do
        withClue(s"head $n: ") {
          TxTypeGate.inactiveFork(tx, ForkPoint.of(head(n))) shouldBe Some("Frames")
          TxTypeGate.activeTypes(ForkPoint.of(head(n))) should not contain Transaction.Type04
          TxAdmission.typeRejection(tx, head(n)) shouldBe
            Some(TxAdmission.Rejection.TypeNotSupported(Transaction.Type04.toInt, "Frames"))
        }
    }

    it should "refuse type 4 on the shipped config, which schedules none of them" taggedAs (UnitTest, OlympiaTest) in {
      given cfg: BlockchainConfig = shipped(name)
      TxTypeGate.inactiveFork(setCodeTx(cfg.chainId.value), ForkPoint.of(head(ForkAt))) shouldBe Some("Frames")
    }
