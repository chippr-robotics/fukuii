package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.validators.SignedTransactionValid
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** EIP-4844 blob transaction rules that go-ethereum applies in `preCheck` (core/state_transition.go), in this order:
  *   - a blob transaction must name a recipient (ErrBlobTxCreate; EEST TYPE_3_TX_CONTRACT_CREATION);
  *   - it must carry at least one versioned hash (ErrMissingBlobHashes; EEST TYPE_3_TX_ZERO_BLOBS);
  *   - from Osaka, at most `params.BlobTxMaxBlobs` = 6 of them (ErrTooManyBlobs; EEST TYPE_3_TX_BLOB_COUNT_EXCEEDED);
  *   - each must be 32 bytes with version byte 0x01 (`kzg4844.IsValidVersionedHash`; EEST
  *     TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH).
  *
  * A block carrying a transaction that breaks one is invalid. The rows run `BlockPreparator.executeTransactions` with
  * the real validator. Where the transaction can be delivered as bytes it is encoded and decoded first, as a block body
  * delivers it; a blob transaction without a recipient no longer decodes, so that row is built directly.
  */
// scalastyle:off magic.number
class BlobTransactionHashRulesSpec extends AnyFlatSpec with Matchers with AmsterdamFixtureVectors:

  private val Recipient: Address = Address(0x42)
  private val Coinbase: Address = Address(0xc0ffee)

  private val preparator =
    new BlockPreparator(new VMImpl, StdSignedTransactionValidator, setup.blockchain, setup.blockchainReader)

  final private case class Chain(label: String, config: BlockchainConfig, header: BlockHeader, osaka: Boolean)

  private val chains: Seq[Chain] = Seq(
    Chain("ETH Cancun (forTimestamp)", preAmsterdamConfig, header(44, 90, preAmsterdam = true), osaka = false),
    Chain("ETH Prague (forTimestamp)", preAmsterdamConfig, header(45, 120, preAmsterdam = true), osaka = false),
    Chain("ETH Osaka (forTimestamp)", preAmsterdamConfig, header(46, 180, preAmsterdam = true), osaka = true),
    Chain("ETH Amsterdam (forTimestamp)", amsterdamConfig, header(47, 360, preAmsterdam = false), osaka = true)
  )

  private def header(number: Long, timestamp: Long, preAmsterdam: Boolean): BlockHeader =
    (if preAmsterdam then preAmsterdamHeader(number, timestamp) else amsterdamHeader(number, timestamp))
      .copy(beneficiary = Coinbase.bytes)

  private def versioned(version: Int, fill: Int): BlobVersionedHash =
    BlobVersionedHash(ByteString(version.toByte +: Array.fill[Byte](31)(fill.toByte)))

  private def unsigned(to: Option[Address], hashes: List[BlobVersionedHash], chainId: BigInt): BlobTransaction =
    BlobTransaction(
      chainId = chainId,
      nonce = 0,
      maxPriorityFeePerGas = 0,
      maxFeePerGas = 1000,
      gasLimit = GasAmount(100_000),
      receivingAddress = to,
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = 1000,
      blobVersionedHashes = hashes
    )

  /** Signed, encoded to its type-3 bytes and decoded back, as a block body delivers it. */
  private def blobTx(config: BlockchainConfig, hashes: List[BlobVersionedHash]): SignedTransaction =
    val chainId = config.chainId.value
    val bytes = SignedTransaction.sign(unsigned(Some(Recipient), hashes, chainId), senderKeyPair, Some(chainId)).toBytes
    val decoded = bytes.toSignedTransaction
    decoded.tx.asInstanceOf[BlobTransaction].blobVersionedHashes shouldBe hashes
    decoded

  private def world: InMemoryWorldStateProxy =
    setup.emptyWorld
      .saveAccount(senderAddress, Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(18))))
      .saveAccount(Recipient, Account(nonce = UInt256(0), balance = UInt256(1)))

  private def rejects(chain: Chain, stx: SignedTransaction, reason: String): Unit =
    val pre = world
    preparator.executeTransactions(Seq(stx), pre, chain.header)(using chain.config) match
      case Left(err) =>
        err.reason should include(reason)
        err.stateBeforeError.acumReceipts shouldBe empty
        err.stateBeforeError.worldState.getAccount(senderAddress) shouldBe pre.getAccount(senderAddress)
      case Right(br) =>
        fail(s"[${chain.label}] expected $reason, but the block executed (gasUsed ${br.gasUsed})")

  private def executes(chain: Chain, stx: SignedTransaction): Unit =
    val br = preparator
      .executeTransactions(Seq(stx), world, chain.header)(using chain.config)
      .fold(err => fail(s"[${chain.label}] rejected: ${err.reason}"), identity)
    br.receipts.size shouldBe 1

  chains.foreach { chain =>
    chain.label should "execute a blob transaction with one version-0x01 hash (control)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      executes(chain, blobTx(chain.config, List(versioned(0x01, 0))))
    }

    it should "reject a blob transaction with no versioned hashes (TYPE_3_TX_ZERO_BLOBS)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      rejects(chain, blobTx(chain.config, Nil), "TYPE_3_TX_ZERO_BLOBS")
    }

    it should "reject a blob transaction with a version-0x00 hash (TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      rejects(chain, blobTx(chain.config, List(versioned(0x00, 0))), "TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH")
    }

    it should "reject a blob transaction whose second hash has version 0x02" taggedAs (UnitTest, ConsensusTest) in {
      rejects(
        chain,
        blobTx(chain.config, List(versioned(0x01, 0), versioned(0x02, 1))),
        "TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH: blob 1 has invalid hash version"
      )
    }

    it should "reject a blob transaction without a recipient (TYPE_3_TX_CONTRACT_CREATION)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val chainId = chain.config.chainId.value
      // Built directly: the type-3 decoder refuses an empty `to`, as go-ethereum's non-pointer `To` does.
      val stx = SignedTransaction.sign(unsigned(None, List(versioned(0x01, 0)), chainId), senderKeyPair, Some(chainId))
      rejects(chain, stx, "TYPE_3_TX_CONTRACT_CREATION")
    }

    it should "execute a blob transaction with six hashes" taggedAs (UnitTest, ConsensusTest) in {
      executes(chain, blobTx(chain.config, List.tabulate(6)(i => versioned(0x01, i))))
    }

    if chain.osaka then
      it should "reject a blob transaction with seven hashes (TYPE_3_TX_BLOB_COUNT_EXCEEDED)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        rejects(chain, blobTx(chain.config, List.tabulate(7)(i => versioned(0x01, i))), "TYPE_3_TX_BLOB_COUNT_EXCEEDED")
      }
    else
      it should "execute a blob transaction with seven hashes (no per-transaction cap before Osaka)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        executes(chain, blobTx(chain.config, List.tabulate(7)(i => versioned(0x01, i))))
      }
  }

  "The per-transaction validator" should "report the rules in go-ethereum's preCheck order" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    given cfg: BlockchainConfig = preAmsterdamConfig
    val chainId = cfg.chainId.value
    val account = Account(nonce = UInt256(0), balance = UInt256(BigInt(10).pow(18)))
    val osakaHeader = header(46, 180, preAmsterdam = true)
    def reason(tx: BlobTransaction): String =
      StdSignedTransactionValidator.validate(
        SignedTransaction.sign(tx, senderKeyPair, Some(chainId)),
        account,
        osakaHeader,
        upfrontGasCost = BigInt(0),
        accumGasUsed = BigInt(0)
      ) match
        case Left(err)                     => err.toString
        case Right(SignedTransactionValid) => "valid"
    // no recipient and no hashes: the create rule first
    reason(unsigned(None, Nil, chainId)) should include("TYPE_3_TX_CONTRACT_CREATION")
    // no hashes and a bad blob fee cap: the missing-hashes rule first
    reason(unsigned(Some(Recipient), Nil, chainId).copy(maxFeePerBlobGas = 0)) should include("TYPE_3_TX_ZERO_BLOBS")
    // seven hashes, one with a bad version: the count rule first
    reason(unsigned(Some(Recipient), versioned(0x00, 0) :: List.tabulate(6)(i => versioned(0x01, i)), chainId)) should
      include("TYPE_3_TX_BLOB_COUNT_EXCEEDED")
    // a bad version and a bad blob fee cap: the version rule first
    reason(unsigned(Some(Recipient), List(versioned(0x00, 0)), chainId).copy(maxFeePerBlobGas = 0)) should
      include("TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH")
  }
