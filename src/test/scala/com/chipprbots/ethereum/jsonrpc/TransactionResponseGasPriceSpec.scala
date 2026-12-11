package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** `gasPrice` in a transaction object (#1629 G6), as go-ethereum's `newRPCTransaction` reports it: a mined fee-market
  * tx reports what it paid, min(maxFeePerGas, baseFee + maxPriorityFeePerGas); a pending one has paid nothing and
  * reports its fee cap, maxFeePerGas. A pending typed tx used to report min(maxFee, 0 + tip), i.e. its tip.
  * eth_getTransactionByHash on a pending tx and every txpool_* method go through this.
  */
class TransactionResponseGasPriceSpec extends AnyFlatSpec with Matchers with SecureRandomBuilder:

  private given BlockchainConfig = Config.blockchains.blockchainConfig

  private val keyPair = crypto.generateKeyPair(secureRandom)
  private val maxFee = BigInt(30)
  private val tip = BigInt(2)

  private def signed(tx: Transaction): SignedTransaction = SignedTransaction.sign(tx, keyPair, Some(BigInt(1)))

  private val dynamicFee = signed(
    TransactionWithDynamicFee(1, 0, tip, maxFee, GasAmount(21_000), Some(Address(1)), 0, ByteString.empty, Nil)
  )
  private val setCode = signed(
    SetCodeTransaction(1, 0, tip, maxFee, GasAmount(60_000), Some(Address(1)), 0, ByteString.empty, Nil, Nil)
  )
  private val legacy = signed(
    LegacyTransaction(0, GasPrice(7), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty)
  )

  private def minedAt(baseFee: BigInt): BlockHeader =
    Fixtures.Blocks.ValidBlock.header.copy(extraFields = HefPostOlympia(baseFee))

  "TransactionResponse.gasPrice" should "be maxFeePerGas for a pending fee-market tx" taggedAs (UnitTest, RPCTest) in {
    TransactionResponse(dynamicFee).gasPrice shouldBe maxFee
    TransactionResponse(setCode).gasPrice shouldBe maxFee
  }

  it should "be the effective price for a mined fee-market tx" taggedAs (UnitTest, RPCTest) in {
    TransactionResponse(dynamicFee, Some(minedAt(10)), Some(0)).gasPrice shouldBe 12 // 10 + 2 < 30
    TransactionResponse(dynamicFee, Some(minedAt(29)), Some(0)).gasPrice shouldBe maxFee // 29 + 2 capped at 30
  }

  it should "be gasPrice for a legacy tx, pending or mined" taggedAs (UnitTest, RPCTest) in {
    TransactionResponse(legacy).gasPrice shouldBe 7
    TransactionResponse(legacy, Some(minedAt(5)), Some(0)).gasPrice shouldBe 7
    TransactionResponse(legacy, Some(Fixtures.Blocks.ValidBlock.header), Some(0)).gasPrice shouldBe 7
  }

  it should "read the block's blob base fee for a mined blob-carrying frame transaction, as the receipt does" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val zero32 = ByteString(new Array[Byte](32))
    val header = Fixtures.Blocks.ValidBlock.header
      .copy(extraFields = BlockHeader.HeaderExtraFields.HefPostCancun(10, zero32, 131072, 200_000_000, zero32))
    val blobBaseFee = BlobGasUtils.blobBaseFeeOf(header, summon[BlockchainConfig])
    val hash = BlobVersionedHash(ByteString(Array[Byte](1) ++ Array.fill[Byte](31)(7)))
    val unbudgeted = FrameTransaction(
      chainId = 1,
      nonceKeys = Vector.empty,
      nonce = 0,
      sender = Address(1),
      frames = Vector(Frame(Frame.ModeSender, 0, Some(Address(2)), 50_000, 0, 0, ByteString.empty)),
      maxFee = 0,
      maxPriorityFeePerGas = 1000,
      blobVersionedHashes = List(hash)
    )
    val g = FrameTransaction.maxGas(unbudgeted)
    // EIP-8141 "Fee budget": after the base fee and the blob fee, the budget leaves half the tip.
    val t = unbudgeted.copy(maxFee = g * 10 + FrameTransaction.GasPerBlob * blobBaseFee + g * 500)
    // At a blob base fee of 0 the whole tip would fit: the difference the block's blob base fee makes.
    FrameTransaction.GasPerBlob * blobBaseFee should be >= g * 500
    Transaction.effectiveGasPrice(t, Some(10)) shouldBe 1010

    TransactionResponse(SignedTransaction(t), Some(header), Some(0)).gasPrice shouldBe 510
    GasPriceOracle.effectiveTip(t, Some(10), blobBaseFee) shouldBe 500
    // Pending: no block, so no base fee and no blob base fee; the fee cap, as for every type.
    TransactionResponse(SignedTransaction(t)).gasPrice shouldBe t.gasPrice.value

    // A type-3 blob transaction pays its blob fee per blob gas, outside its gas price: the same block's non-zero blob
    // base fee leaves its effective gas price at min(maxFeePerGas, baseFee + tip) = 10 + 2.
    blobBaseFee should be > BigInt(0)
    val blobTx =
      BlobTransaction(1, 0, tip, maxFee, GasAmount(21_000), Some(Address(1)), 0, ByteString.empty, Nil, 1, List(hash))
    Transaction.effectiveGasPrice(blobTx, Some(10), blobBaseFee) shouldBe 12
    TransactionResponse(signed(blobTx), Some(header), Some(0)).gasPrice shouldBe 12
  }

  /** #1629 G10: the object is built with the serving node's chain config, not the JVM-global one. An EIP-155 legacy
    * transaction's sender is recovered only under the chain id its `v` names, so a second chain instance rendering its
    * own transactions under the global (first chain's) config would report `from: null`.
    */
  "TransactionResponse.from" should "recover an EIP-155 sender under the injected chain config" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val global = Config.blockchains.blockchainConfig
    val otherChainId = global.chainId.value + 1000
    val otherChain: BlockchainConfig = global.copy(chainId = ChainId(otherChainId))
    def signedFor(nonce: Int) = SignedTransaction.sign(
      LegacyTransaction(nonce, GasPrice(7), GasAmount(21_000), Some(Address(1)), 0, ByteString.empty),
      keyPair,
      Some(otherChainId)
    )
    val sender = Address(keyPair)

    // Distinct transactions: SignedTransaction caches a recovered sender by hash, whatever config recovered it.
    TransactionResponse(signedFor(0))(using otherChain).from shouldBe Some(sender.bytes)
    TransactionResponse(signedFor(0))(using otherChain).chainId shouldBe Some(otherChainId)
    // Under the global config (another chain id) the same signature does not give this sender: what the old global
    // given rendered for a second chain's legacy transactions.
    TransactionResponse(signedFor(1))(using global).from should not be Some(sender.bytes)
  }
