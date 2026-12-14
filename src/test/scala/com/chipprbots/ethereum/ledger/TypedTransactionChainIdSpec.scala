package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.TransactionInvalidChainIdError
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** B-849: a typed transaction carries its chain id in the payload, and a block that holds one for another chain is
  * invalid. The signature covers the carried id, so such a transaction recovers its sender and, without the rule, runs.
  * go-ethereum and core-geth refuse it when they recover the sender (`ErrInvalidChainId` in every typed signer), with
  * no fork condition; the execution-spec tests name it INVALID_CHAINID (`london/eip1559_fee_market_change`
  * `test_invalid_chain_id`).
  *
  * Each transaction here is correctly signed for the other chain by a funded sender, and runs through
  * `BlockPreparator.executeTransactions` with the real validator. The same transaction with the chain's own id is the
  * control.
  */
// scalastyle:off magic.number
class TypedTransactionChainIdSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val Recipient: Address = Address(0x42)
  private val Coinbase: Address = Address(0xc0ffee)

  private val preparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private def world: InMemoryWorldStateProxy =
    setup.emptyWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(18))))
      .saveAccount(Recipient, Account(nonce = UInt256(0), balance = UInt256(1)))

  private def signed(tx: Transaction, chainId: BigInt): SignedTransaction =
    SignedTransaction.sign(tx, senderKeyPair, Some(chainId))

  private def accessListTx(chainId: BigInt): SignedTransaction =
    signed(
      TransactionWithAccessList(
        chainId = chainId,
        nonce = 0,
        gasPrice = GasPrice(1_000_000_000),
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Recipient),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil
      ),
      chainId
    )

  private def dynamicFeeTx(chainId: BigInt): SignedTransaction =
    signed(
      TransactionWithDynamicFee(
        chainId = chainId,
        nonce = 0,
        maxPriorityFeePerGas = 0,
        maxFeePerGas = BigInt(1_000_000_000),
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Recipient),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil
      ),
      chainId
    )

  private def blobTx(chainId: BigInt): SignedTransaction =
    signed(
      BlobTransaction(
        chainId = chainId,
        nonce = 0,
        maxPriorityFeePerGas = 0,
        maxFeePerGas = BigInt(1_000_000_000),
        gasLimit = GasAmount(100_000),
        receivingAddress = Some(Recipient),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = BigInt(1_000_000_000),
        blobVersionedHashes = List(BlobVersionedHash(ByteString(0x01.toByte +: new Array[Byte](31))))
      ),
      chainId
    )

  private def setCodeTx(chainId: BigInt): SignedTransaction =
    signed(
      SetCodeTransaction(
        chainId = chainId,
        nonce = 0,
        maxPriorityFeePerGas = 0,
        maxFeePerGas = BigInt(1_000_000_000),
        gasLimit = GasAmount(BigInt(2).pow(20)),
        receivingAddress = Some(Recipient),
        value = 1,
        payload = ByteString.empty,
        accessList = Nil,
        // Never valid as an authorization (r = s = 0), which only skips it; the list is not empty.
        authorizationList =
          List(SetCodeAuthorization(chainId, Address(0xde1e), BigInt(0), BigInt(0), BigInt(1), BigInt(1)))
      ),
      chainId
    )

  private def refused(stx: SignedTransaction, header: BlockHeader, config: BlockchainConfig, have: BigInt): Unit =
    val pre = world
    preparator.executeTransactions(Seq(stx), pre, header)(using config) match
      case Left(err) =>
        err.reason shouldBe TransactionInvalidChainIdError(have, config.chainId.value).toString
        err.reason should startWith("INVALID_CHAINID: invalid chain id for signer")
        err.stateBeforeError.acumReceipts shouldBe empty
        err.stateBeforeError.worldState.getAccount(senderAddress) shouldBe pre.getAccount(senderAddress)
      case Right(br) => fail(s"executed: ${br.receipts.size} receipt(s), gas used ${br.gasUsed}")

  private def executed(stx: SignedTransaction, header: BlockHeader, config: BlockchainConfig): Unit =
    preparator
      .executeTransactions(Seq(stx), world, header)(using config)
      .fold(err => fail(s"rejected: ${err.reason}"), _.receipts.size shouldBe 1)

  // ── ETH Amsterdam: every typed transaction is active ─────────────────────────────────────────────────────────────────

  private val ethHeader: BlockHeader = amsterdamHeader(47, 360).copy(beneficiary = Coinbase.bytes)
  private val ethId: BigInt = amsterdamConfig.chainId.value

  private val typed: Seq[(String, BigInt => SignedTransaction)] = Seq(
    "type 1 (EIP-2930)" -> accessListTx,
    "type 2 (EIP-1559)" -> dynamicFeeTx,
    "type 3 (EIP-4844)" -> blobTx,
    "type 4 (EIP-7702)" -> setCodeTx
  )

  typed.foreach { case (label, build) =>
    s"ETH: a $label transaction signed for another chain" should "be invalid" taggedAs (UnitTest, ConsensusTest) in {
      for foreign <- Seq(ethId + 1, BigInt(0), BigInt(61)) if foreign != ethId do
        refused(build(foreign), ethHeader, amsterdamConfig, foreign)
    }

    it should "execute when it carries the chain's own id (control)" taggedAs (UnitTest, ConsensusTest) in {
      executed(build(ethId), ethHeader, amsterdamConfig)
    }
  }

  // ── ETC: type 1 from Magneto ─────────────────────────────────────────────────────────────────────────────────────────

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
      .copy(daoForkConfig = None)

  private val etcHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(40),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount.Zero,
      beneficiary = Coinbase.bytes,
      extraFields = HefEmpty
    )

  "ETC: a type 1 (EIP-2930) transaction signed for another chain" should "be invalid" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    etcConfig.networkType shouldBe NetworkType.ETC
    val etcId = etcConfig.chainId.value
    for foreign <- Seq(BigInt(1), BigInt(63), etcId + 1) do
      refused(accessListTx(foreign), etcHeader, etcConfig, foreign)
    executed(accessListTx(etcId), etcHeader, etcConfig)
  }
