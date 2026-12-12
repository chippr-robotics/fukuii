package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.generateKeyPair
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.SetCodeTransaction.addressToDelegation
import com.chipprbots.ethereum.domain.SetCodeTransaction.addressToEcdsaDisabledDelegation
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.encode
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-7851 (ETH Bogotá) at the transaction level, through `BlockPreparator.executeTransactions` (block import, the PoW
  * miner and the payload builder's path) and `executePreparedTransactions` (the builder's drop):
  *   - an EIP-7702 authorization signed by an authority whose code is `0xef0101 || x` is skipped (execution-specs
  *     `validate_authorization`), and the authority stays warm;
  *   - a SETSELFDELEGATE in a transaction disables its sender's key for every later transaction of the block: the
  *     indicator is written when the transaction's top-level frame ends, and the EIP-3607 check reads the world;
  *   - a block being built drops such a later transaction instead of including it.
  */
// scalastyle:off magic.number
class Eip7851LedgerSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val preparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  private val bogota: BlockchainConfig =
    amsterdamConfig.copy(forkTimestamps = amsterdamConfig.forkTimestamps.copy(bogotaTimestamp = Some(400L)))
  private val bogotaHeader: BlockHeader = amsterdamHeader(500, 5000).copy(gasLimit = GasAmount(60_000_000))
  private val amsterdamOnlyHeader: BlockHeader = amsterdamHeader(500, 380).copy(gasLimit = GasAmount(60_000_000))

  private val Recipient = Address(0x42)
  private val Wallet = Address(0x0d01) // the code the sender's EIP-7702 delegation runs
  private val NewDelegate = Address(0x0d02)
  private val Stop = Address(0x0d03)

  private val Funds = UInt256(BigInt(10).pow(20))

  private def withCode(w: InMemoryWorldStateProxy, a: Address, code: ByteString, balance: UInt256 = UInt256.Zero) =
    w.saveAccount(a, Account(nonce = UInt256(1), balance = balance, codeHash = CodeHash(kec256(code))))
      .saveCode(a, code)

  /** SETSELFDELEGATE(NewDelegate): PUSH20, 0xa7. */
  private val SetSelfCode: ByteString = ByteString(0x73.toByte) ++ NewDelegate.bytes ++ ByteString(0xa7.toByte)

  private def baseWorld: InMemoryWorldStateProxy =
    val w = withCode(setup.emptyWorld, Wallet, SetSelfCode)
    withCode(w, Stop, ByteString(0x00)).saveAccount(Recipient, Account(nonce = UInt256(0), balance = UInt256(1)))

  private def senderWith(code: ByteString): InMemoryWorldStateProxy =
    baseWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = Funds, codeHash = CodeHash(kec256(code))))
      .saveCode(senderAddress, code)

  private def freshKey(): AsymmetricCipherKeyPair = generateKeyPair(setup.secureRandom)

  private def auth(keys: AsymmetricCipherKeyPair, target: Address, nonce: BigInt): SetCodeAuthorization =
    val chainId = bogota.chainId.value
    val sigHash = kec256(
      encode(
        PrefixedRLPEncodable(0x05, RLPList(toEncodeable(chainId), toEncodeable(target.toArray), toEncodeable(nonce)))
      )
    )
    val sig = ECDSASignature.sign(sigHash, keys)
    val yParity = if sig.v == ECDSASignature.negativePointSign then BigInt(0) else BigInt(1)
    SetCodeAuthorization(chainId, target, nonce, yParity, sig.r, sig.s)

  private def setCodeTx(to: Address, authList: List[SetCodeAuthorization]): SignedTransaction =
    val tx = SetCodeTransaction(
      chainId = bogota.chainId.value,
      nonce = 0,
      maxPriorityFeePerGas = BigInt(0),
      maxFeePerGas = BigInt(1_000_000_000),
      gasLimit = GasAmount(1_000_000),
      receivingAddress = Some(to),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      authorizationList = authList
    )
    SignedTransaction.sign(tx, senderKeyPair, Some(bogota.chainId.value))

  private def toSelf(nonce: BigInt) = dynamicFeeTx(Some(senderAddress), 0, 200_000, nonce = nonce, config = bogota)
  private def toRecipient(nonce: BigInt) = dynamicFeeTx(Some(Recipient), 1, 100_000, nonce = nonce, config = bogota)

  // ── 2. authorizations ──────────────────────────────────────────────────────────────────────────────────────────

  "An authorization signed by an ECDSA-disabled authority" should "be skipped, leaving its code and nonce" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val a = freshKey()
    val authority = Address(a)
    val pre = baseWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = Funds))
      .saveAccount(
        authority,
        Account(nonce = UInt256(0), codeHash = CodeHash(kec256(addressToEcdsaDisabledDelegation(NewDelegate))))
      )
      .saveCode(authority, addressToEcdsaDisabledDelegation(NewDelegate))
    val result = preparator
      .executeTransactions(Seq(setCodeTx(Recipient, List(auth(a, Stop, 0)))), pre, bogotaHeader)(using bogota)
      .fold(e => fail(s"rejected: ${e.reason}"), identity)
    result.worldState.getCode(authority) shouldBe addressToEcdsaDisabledDelegation(NewDelegate)
    result.worldState.getAccount(authority).map(_.nonce) shouldBe Some(UInt256(0))
  }

  it should "not stop an EIP-7702 authority's authorization at Bogotá (control)" taggedAs (UnitTest, ConsensusTest) in {
    val a = freshKey()
    val authority = Address(a)
    val pre = baseWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = Funds))
      .saveAccount(
        authority,
        Account(nonce = UInt256(0), codeHash = CodeHash(kec256(addressToDelegation(NewDelegate))))
      )
      .saveCode(authority, addressToDelegation(NewDelegate))
    val result = preparator
      .executeTransactions(Seq(setCodeTx(Recipient, List(auth(a, Stop, 0)))), pre, bogotaHeader)(using bogota)
      .fold(e => fail(s"rejected: ${e.reason}"), identity)
    result.worldState.getCode(authority) shouldBe addressToDelegation(Stop)
    result.worldState.getAccount(authority).map(_.nonce) shouldBe Some(UInt256(1))
  }

  // ── 3 + 5. the key retired earlier in the block ───────────────────────────────────────────────────────────────

  "A transaction whose SETSELFDELEGATE disables its own sender" should "write 0xef0101 when it ends" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val result = preparator
      .executeTransactions(Seq(toSelf(0)), senderWith(addressToDelegation(Wallet)), bogotaHeader)(using bogota)
      .fold(e => fail(s"rejected: ${e.reason}"), identity)
    result.worldState.getCode(senderAddress) shouldBe addressToEcdsaDisabledDelegation(NewDelegate)
  }

  it should "make the sender's next transaction in the same block invalid, refused before it executes" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val pre = senderWith(addressToDelegation(Wallet))
    preparator.executeTransactions(Seq(toSelf(0), toRecipient(1)), pre, bogotaHeader)(using bogota) match
      case Left(err) =>
        err.reason should startWith("SENDER_NOT_EOA")
        err.stateBeforeError.acumReceipts.size shouldBe 1
        err.stateBeforeError.worldState.getAccount(senderAddress).map(_.nonce) shouldBe Some(UInt256(1))
      case Right(r) => fail(s"executed ${r.receipts.size} transactions")
  }

  it should "not exist before Bogotá: 0xa7 is undefined and the next transaction executes (control)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val pre = senderWith(addressToDelegation(Wallet))
    val result = preparator
      .executeTransactions(Seq(toSelf(0), toRecipient(1)), pre, amsterdamOnlyHeader)(using bogota)
      .fold(e => fail(s"rejected: ${e.reason}"), identity)
    result.receipts.size shouldBe 2
    result.worldState.getCode(senderAddress) shouldBe addressToDelegation(Wallet)
  }

  // ── 7. the builder ────────────────────────────────────────────────────────────────────────────────────────────

  "A block being built" should "drop a transaction whose sender an earlier transaction disabled" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val pre = senderWith(addressToDelegation(Wallet))
    val (first, second) = (toSelf(0), toRecipient(1))
    val (result, included) =
      preparator.executePreparedTransactions(Seq(first, second), pre, bogotaHeader)(using bogota)
    included.map(_.hash) shouldBe Seq(first.hash)
    result.receipts.size shouldBe 1
    result.worldState.getCode(senderAddress) shouldBe addressToEcdsaDisabledDelegation(NewDelegate)
  }
