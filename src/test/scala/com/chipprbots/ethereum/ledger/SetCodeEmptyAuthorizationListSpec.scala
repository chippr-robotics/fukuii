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
import com.chipprbots.ethereum.utils.ForkTimestamps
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

  // ETC: the rule above is gated to ETH's Prague timestamp. ETC has no set-code transactions until Frames (spec 032 Q2,
  // T086), so a type-4 transaction, empty authorization list or not, is refused there as an unsupported type, never as
  // TYPE_4_EMPTY_AUTHORIZATION_LIST; this row pins that the ETC path does not reach the Prague rule.
  private val etcZeroConfig: BlockchainConfig =
    amsterdamConfig.copy(
      networkType = NetworkType.ETC,
      forkTimestamps = ForkTimestamps(),
      etcForkSchedule = EtcForkSchedule(
        bastion = Some(ForkActivation.AtBlock(0)),
        olympiaZero = Some(ForkActivation.AtBlock(0))
      )
    )

  private val etcZeroHeader: BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(
      number = BlockNumber(46),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount.Zero,
      extraFields = HefPostOlympia(BigInt(0))
    )

  "ETC Bastion and Olympia Zero (forBlock)" should "refuse the type before the Prague-gated rule can see an empty authorization list" taggedAs (
    UnitTest,
    ConsensusTest,
    OlympiaTest
  ) in {
    val stx = setCodeTx(etcZeroConfig, Nil)
    val result = StdSignedTransactionValidator.validate(
      stx,
      Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(18))),
      etcZeroHeader,
      upfrontGasCost = BigInt(0),
      accumGasUsed = BigInt(0)
    )(using etcZeroConfig)
    val reason = result.left.toOption.map(_.toString).getOrElse("")
    reason should include("TYPE_4_TX_NOT_SUPPORTED")
    (reason should not).include("TYPE_4_EMPTY_AUTHORIZATION_LIST")
  }
