package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.TransactionSenderNotEoaError
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.SetCodeTransaction.addressToDelegation
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType

/** EIP-3607 (B-762): a transaction whose sender has deployed code is invalid, on every chain and from genesis.
  * go-ethereum and core-geth check it in `preCheck` with no fork condition (`ErrSenderNoEOA`), and execution-specs in
  * every fork (`InvalidSenderError("not EOA")`); the execution-spec tests name it SENDER_NOT_EOA.
  *
  * From EIP-7702's activation on the chain (ETH Prague, ETC Fork 1) a sender whose code is exactly a delegation
  * designator, `0xef0100 || address`, is exempt. Nothing else is: not the same bytes before the activation, not an
  * EIP-7851 `0xef0101` indicator, not a designator with a byte appended.
  *
  * Every row runs through `BlockPreparator.executeTransactions` with the real validator, the path block import, the PoW
  * miner and the payload builder share.
  */
// scalastyle:off magic.number
class SenderNotEoaSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val Recipient: Address = Address(0x42)
  private val Coinbase: Address = Address(0xc0ffee)
  private val DelegationTarget: Address = Address(0xde1e)

  private val preparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private val PlainCode: ByteString = ByteString(Hex.decode("00")) // STOP
  private val Designator: ByteString = addressToDelegation(DelegationTarget)
  private val EcdsaDisabled: ByteString = ByteString(Hex.decode("ef0101")) ++ DelegationTarget.bytes
  private val DesignatorPlusByte: ByteString = Designator ++ ByteString(0)
  private val DesignatorPrefixOnly: ByteString = ByteString(Hex.decode("ef0100"))

  private val senderFunds: UInt256 = UInt256(BigInt(10).pow(18))

  private def base: InMemoryWorldStateProxy =
    setup.emptyWorld.saveAccount(Recipient, Account(nonce = UInt256(0), balance = UInt256(1)))

  /** The sender as a chain loaded from disk has it: the code hash is in the account. */
  private def worldWith(code: ByteString): InMemoryWorldStateProxy =
    val codeHash = if code.isEmpty then Account.EmptyCodeHash else CodeHash(kec256(code))
    val w = base.saveAccount(senderAddress, Account(nonce = UInt256(0), balance = senderFunds, codeHash = codeHash))
    if code.isEmpty then w else w.saveCode(senderAddress, code)

  /** The sender as an earlier transaction of the same block leaves it: the code is set, the account's hash is not. */
  private def worldWithCodeSetInBlock(code: ByteString): InMemoryWorldStateProxy =
    base.saveAccount(senderAddress, Account(nonce = UInt256(0), balance = senderFunds)).saveCode(senderAddress, code)

  private def refused(
      stx: SignedTransaction,
      pre: InMemoryWorldStateProxy,
      header: BlockHeader,
      config: BlockchainConfig,
      codeLength: Int
  ): Unit =
    preparator.executeTransactions(Seq(stx), pre, header)(using config) match
      case Left(err) =>
        err.reason shouldBe TransactionSenderNotEoaError(senderAddress, codeLength).toString
        err.reason should startWith("SENDER_NOT_EOA: sender not an eoa")
        err.stateBeforeError.acumReceipts shouldBe empty
        err.stateBeforeError.worldState.getAccount(senderAddress) shouldBe pre.getAccount(senderAddress)
      case Right(br) => fail(s"executed: ${br.receipts.size} receipt(s), gas used ${br.gasUsed}")

  private def executed(
      stx: SignedTransaction,
      pre: InMemoryWorldStateProxy,
      header: BlockHeader,
      config: BlockchainConfig
  ): Unit =
    val br = preparator
      .executeTransactions(Seq(stx), pre, header)(using config)
      .fold(err => fail(s"rejected: ${err.reason}"), identity)
    br.receipts.size shouldBe 1
    br.worldState.getAccount(senderAddress).map(_.nonce) shouldBe Some(UInt256(1))

  // ── ETH ──────────────────────────────────────────────────────────────────────────────────────────────────────────

  final private case class Chain(label: String, config: BlockchainConfig, header: BlockHeader, eip7702: Boolean)

  // preAmsterdamConfig: Shanghai 0 / Cancun 60 / Prague 120 / Osaka 180.
  private val ethChains: Seq[Chain] = Seq(
    Chain("ETH Cancun", preAmsterdamConfig, preAmsterdamHeader(44, 60).copy(beneficiary = Coinbase.bytes), false),
    Chain("ETH Prague", preAmsterdamConfig, preAmsterdamHeader(45, 120).copy(beneficiary = Coinbase.bytes), true),
    Chain("ETH Osaka", preAmsterdamConfig, preAmsterdamHeader(46, 180).copy(beneficiary = Coinbase.bytes), true),
    Chain("ETH Amsterdam", amsterdamConfig, amsterdamHeader(47, 360).copy(beneficiary = Coinbase.bytes), true)
  )

  private def ethTx(config: BlockchainConfig): SignedTransaction =
    dynamicFeeTx(Some(Recipient), value = 1, gasLimit = 100_000, config = config)

  ethChains.foreach { chain =>
    import chain.*

    s"$label: a transaction from an account with no code" should "execute (control)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      executed(ethTx(config), worldWith(ByteString.empty), header, config)
    }

    s"$label: a transaction from an account with code" should "be invalid" taggedAs (UnitTest, ConsensusTest) in {
      refused(ethTx(config), worldWith(PlainCode), header, config, PlainCode.length)
    }

    it should "be invalid when the code was set earlier in the same block" taggedAs (UnitTest, ConsensusTest) in {
      refused(ethTx(config), worldWithCodeSetInBlock(PlainCode), header, config, PlainCode.length)
    }

    it should "be invalid for an EIP-7851 0xef0101 indicator, which is not a delegation designator" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      refused(ethTx(config), worldWith(EcdsaDisabled), header, config, 23)
      refused(ethTx(config), worldWithCodeSetInBlock(EcdsaDisabled), header, config, 23)
    }

    it should "be invalid for a designator of the wrong length" taggedAs (UnitTest, ConsensusTest) in {
      refused(ethTx(config), worldWith(DesignatorPlusByte), header, config, 24)
      refused(ethTx(config), worldWith(DesignatorPrefixOnly), header, config, 3)
    }

    if eip7702 then
      s"$label: a transaction from an account delegated by EIP-7702" should "execute" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        executed(ethTx(config), worldWith(Designator), header, config)
        executed(ethTx(config), worldWithCodeSetInBlock(Designator), header, config)
      }
    else
      s"$label: a sender whose code is the designator bytes, before EIP-7702" should "be invalid" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        refused(ethTx(config), worldWith(Designator), header, config, 23)
      }
  }

  // ── ETC: no fork condition either; the exemption follows ETC Fork 1 (EIP-7702) ───────────────────────────────────────

  private val EtcFork1At: BigInt = 40

  private val etcConfig: BlockchainConfig =
    com.chipprbots.ethereum.utils.Config.blockchains
      .blockchains("etc")
      .withUpdatedForkBlocks(
        _.copy(
          homesteadBlockNumber = 0,
          eip150BlockNumber = 0,
          eip155BlockNumber = 0,
          eip160BlockNumber = 0,
          difficultyBombPauseBlockNumber = 0,
          difficultyBombContinueBlockNumber = 0,
          difficultyBombRemovalBlockNumber = 0,
          atlantisBlockNumber = 0,
          aghartaBlockNumber = 0,
          phoenixBlockNumber = 0,
          magnetoBlockNumber = 0,
          mystiqueBlockNumber = 0,
          spiralBlockNumber = 0
        )
      )
      .copy(
        daoForkConfig = None,
        etcForkSchedule = EtcForkSchedule(fork1 = Some(ForkActivation.AtBlock(EtcFork1At)))
      )

  private def etcHeader(number: BigInt): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(number),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount.Zero,
      beneficiary = Coinbase.bytes,
      extraFields = if number >= EtcFork1At then HefPostOlympia(BigInt(0)) else HefEmpty
    )

  private def etcTx: SignedTransaction =
    legacyTx(Some(Recipient), value = 1, gasLimit = 100_000, config = etcConfig)

  "ETC before Fork 1" should "refuse a sender with code, the designator bytes included" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    etcConfig.networkType shouldBe NetworkType.ETC
    val header = etcHeader(EtcFork1At - 1)
    executed(etcTx, worldWith(ByteString.empty), header, etcConfig)
    refused(etcTx, worldWith(PlainCode), header, etcConfig, PlainCode.length)
    refused(etcTx, worldWith(Designator), header, etcConfig, 23)
    refused(etcTx, worldWith(EcdsaDisabled), header, etcConfig, 23)
  }

  "ETC from Fork 1" should "refuse a sender with code and admit one delegated by EIP-7702" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    for n <- Seq(EtcFork1At, EtcFork1At + 1) do
      val header = etcHeader(n)
      executed(etcTx, worldWith(ByteString.empty), header, etcConfig)
      executed(etcTx, worldWith(Designator), header, etcConfig)
      refused(etcTx, worldWith(PlainCode), header, etcConfig, PlainCode.length)
      refused(etcTx, worldWith(EcdsaDisabled), header, etcConfig, 23)
      refused(etcTx, worldWith(DesignatorPlusByte), header, etcConfig, 24)
  }

  // ── What the rule does not touch ─────────────────────────────────────────────────────────────────────────────────────

  "An account with no code" should "be admitted without reading code" taggedAs (UnitTest, ConsensusTest) in {
    val chain = ethChains.last
    val world = worldWith(ByteString.empty)
    preparator.validateSenderIsEoa(ethTx(chain.config), senderAddress, world, chain.header)(using
      chain.config
    ) shouldBe Right(())
    // An account the state does not hold: a first transaction's sender.
    preparator.validateSenderIsEoa(ethTx(chain.config), Address(0x5e4d), world, chain.header)(using
      chain.config
    ) shouldBe Right(())
  }
