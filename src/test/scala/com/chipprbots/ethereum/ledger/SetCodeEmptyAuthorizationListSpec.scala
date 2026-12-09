package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.crypto.keyPairFromPrvKey
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.domain.SetCodeTransaction.addressToDelegation
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.encode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkActivation
import com.chipprbots.ethereum.utils.NetworkType

/** EIP-7702: a set-code transaction whose authorization list is empty is invalid ("The transaction is also considered
  * invalid when the length of authorization_list is zero"). go-ethereum rejects it in `preCheck`
  * (core/state_transition.go `CheckSetCodeTx`, ErrEmptyAuthList), so a block that carries one is invalid; the
  * execution-spec tests name it TYPE_4_EMPTY_AUTHORIZATION_LIST.
  *
  * The transaction is built from bytes (encode, then decode as a block body does), so the rows exercise an input a peer
  * or a consensus client can actually deliver, and run through `BlockPreparator.executeTransactions` with the real
  * validator on ETH Prague, Osaka and Amsterdam. A control row with one valid authorization keeps the empty list the
  * only variable.
  */
// scalastyle:off magic.number
class SetCodeEmptyAuthorizationListSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val Recipient: Address = Address(0x42)
  private val Coinbase: Address = Address(0xc0ffee)
  private val DelegationTarget: Address = Address(0xde1e)

  private val authorityKeyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(Hex.decode("8a1f9a8f95be41cd7ccb6168179afb4504aefe388d1e14474d32c45c72ce7b7a"))
  private val authority: Address = Address(authorityKeyPair)

  private val preparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  final private case class Chain(label: String, config: BlockchainConfig, header: BlockHeader)

  private val chains: Seq[Chain] = Seq(
    Chain(
      "ETH Prague (forTimestamp)",
      preAmsterdamConfig,
      preAmsterdamHeader(45, 120).copy(beneficiary = Coinbase.bytes)
    ),
    Chain(
      "ETH Osaka (forTimestamp)",
      preAmsterdamConfig,
      preAmsterdamHeader(46, 180).copy(beneficiary = Coinbase.bytes)
    ),
    Chain("ETH Amsterdam (forTimestamp)", amsterdamConfig, amsterdamHeader(47, 360).copy(beneficiary = Coinbase.bytes))
  )

  private def validAuthorization(chainId: BigInt): SetCodeAuthorization =
    val sigHash = kec256(
      encode(
        PrefixedRLPEncodable(
          0x05,
          RLPList(toEncodeable(chainId), toEncodeable(DelegationTarget.toArray), toEncodeable(BigInt(0)))
        )
      )
    )
    val sig = ECDSASignature.sign(sigHash, authorityKeyPair)
    val yParity = if sig.v == ECDSASignature.negativePointSign then BigInt(0) else BigInt(1)
    SetCodeAuthorization(chainId, DelegationTarget, BigInt(0), yParity, sig.r, sig.s)

  /** Signed, encoded to its type-4 bytes and decoded back, as a block body delivers it. */
  private def setCodeTx(config: BlockchainConfig, auths: List[SetCodeAuthorization]): SignedTransaction =
    val chainId = config.chainId.value
    val tx = SetCodeTransaction(
      chainId = chainId,
      nonce = 0,
      maxPriorityFeePerGas = 0,
      maxFeePerGas = 1000,
      gasLimit = GasAmount(BigInt(2).pow(20)),
      receivingAddress = Some(Recipient),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      authorizationList = auths
    )
    val bytes = SignedTransaction.sign(tx, senderKeyPair, Some(chainId)).toBytes
    val decoded = bytes.toSignedTransaction
    decoded.tx.asInstanceOf[SetCodeTransaction].authorizationList shouldBe auths
    decoded

  private def world: InMemoryWorldStateProxy =
    setup.emptyWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(18))))
      .saveAccount(Recipient, Account(nonce = UInt256(0), balance = UInt256(1)))

  chains.foreach { chain =>
    chain.label should "execute a set-code transaction with one valid authorization (control)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val stx = setCodeTx(chain.config, List(validAuthorization(chain.config.chainId.value)))
      val br = preparator
        .executeTransactions(Seq(stx), world, chain.header)(using chain.config)
        .fold(err => fail(s"[${chain.label}] rejected: ${err.reason}"), identity)
      br.receipts.size shouldBe 1
      br.worldState.getCode(authority) shouldBe addressToDelegation(DelegationTarget)
    }

    it should "reject, as invalid, a set-code transaction whose authorization list is empty" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val stx = setCodeTx(chain.config, Nil)
      val pre = world
      preparator.executeTransactions(Seq(stx), pre, chain.header)(using chain.config) match
        case Left(err) =>
          err.reason should include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
          err.stateBeforeError.acumReceipts shouldBe empty
          err.stateBeforeError.worldState.getAccount(senderAddress) shouldBe pre.getAccount(senderAddress)
        case Right(br) =>
          fail(
            s"[${chain.label}] expected TYPE_4_EMPTY_AUTHORIZATION_LIST, but the block executed (gasUsed ${br.gasUsed})"
          )
    }
  }

  // ETC (B-760): EIP-7702 is in ETC Fork 1, activated by block number here (`forBlock`), never by ETH's Prague
  // timestamp. From Fork 1 a type-4 transaction executes as on ETH (the designator is written, intrinsic gas 21,000 +
  // 25,000 per authorization) and an empty authorization list is TYPE_4_EMPTY_AUTHORIZATION_LIST; one block before, the
  // type itself is invalid.
  private val EtcFork1At: BigInt = 40

  private val etcFork1Config: BlockchainConfig =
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
      extraFields =
        if number >= EtcFork1At then HefPostOlympia(BigInt(0))
        else com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
    )

  "ETC Fork 1 (forBlock)" should "execute a set-code transaction from its block: designator written, 46,000 gas" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    etcFork1Config.networkType shouldBe NetworkType.ETC
    etcFork1Config.forkTimestamps.pragueTimestamp shouldBe None
    val stx = setCodeTx(etcFork1Config, List(validAuthorization(etcFork1Config.chainId.value)))
    for n <- Seq(EtcFork1At, EtcFork1At + 1) do
      val br = preparator
        .executeTransactions(Seq(stx), world, etcHeader(n))(using etcFork1Config)
        .fold(err => fail(s"[ETC block $n] rejected: ${err.reason}"), identity)
      withClue(s"block $n: ") {
        br.receipts.size shouldBe 1
        br.worldState.getCode(authority) shouldBe addressToDelegation(DelegationTarget)
        br.worldState.getAccount(authority).map(_.nonce) shouldBe Some(UInt256(1))
        // 21,000 + PER_EMPTY_ACCOUNT_COST 25,000 for one authorization; a new authority earns no refund
        br.gasUsed shouldBe BigInt(46_000)
      }
  }

  it should "refuse the type one block before Fork 1, whatever the authorization list" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    for auths <- Seq(List(validAuthorization(etcFork1Config.chainId.value)), Nil) do
      val pre = world
      preparator.executeTransactions(Seq(setCodeTx(etcFork1Config, auths)), pre, etcHeader(EtcFork1At - 1))(using
        etcFork1Config
      ) match
        case Left(err) =>
          err.reason should include("TYPE_4_TX_NOT_SUPPORTED")
          (err.reason should not).include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
          err.stateBeforeError.worldState.getCode(authority) shouldBe ByteString.empty
        case Right(br) =>
          fail(s"expected TYPE_4_TX_NOT_SUPPORTED before ETC Fork 1, but executed (gasUsed ${br.gasUsed})")
  }

  it should "reject an empty authorization list from its block (TYPE_4_EMPTY_AUTHORIZATION_LIST)" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    val pre = world
    preparator.executeTransactions(Seq(setCodeTx(etcFork1Config, Nil)), pre, etcHeader(EtcFork1At))(using
      etcFork1Config
    ) match
      case Left(err) =>
        err.reason should include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
        err.stateBeforeError.acumReceipts shouldBe empty
      case Right(br) =>
        fail(s"expected TYPE_4_EMPTY_AUTHORIZATION_LIST, but the block executed (gasUsed ${br.gasUsed})")
  }
