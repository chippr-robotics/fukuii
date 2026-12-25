package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalactic.TypeCheckedTripleEquals
import org.scalamock.scalatest.MockFactory
import org.scalatest.OptionValues
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.*
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthTxService.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
import com.chipprbots.ethereum.utils.*

class EthTxServiceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with ScalaFutures
    with OptionValues
    with MockFactory
    with TypeCheckedTripleEquals:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic

  it should "answer eth_getTransactionByBlockHashAndIndex with None when there is no block with the requested hash" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2
    val request: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, txIndexToRequest)
    val response: GetTransactionByBlockHashAndIndexResponse =
      ethTxService.getTransactionByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    response.transactionResponse shouldBe None

  it should "answer eth_getTransactionByBlockHashAndIndex with None when there is no tx taggedAs (UnitTest, RPCTest) in requested index" in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val invalidTxIndex = blockToRequest.body.transactionList.size
    val requestWithInvalidIndex: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, invalidTxIndex)
    val response: GetTransactionByBlockHashAndIndexResponse = ethTxService
      .getTransactionByBlockHashAndIndex(requestWithInvalidIndex)
      .unsafeRunSync()
      .toOption
      .get

    response.transactionResponse shouldBe None

  it should "answer eth_getTransactionByBlockHashAndIndex with the transaction response correctly when the requested index has one" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2
    val request: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, txIndexToRequest)
    val response: GetTransactionByBlockHashAndIndexResponse =
      ethTxService.getTransactionByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    val requestedStx: SignedTransaction = blockToRequest.body.transactionList.apply(txIndexToRequest)
    val expectedTxResponse: TransactionResponse =
      TransactionResponse(requestedStx, Some(blockToRequest.header), Some(txIndexToRequest))
    response.transactionResponse shouldBe Some(expectedTxResponse)

  it should "answer eth_getRawTransactionByBlockHashAndIndex with None when there is no block with the requested hash" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // given
    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2
    val request: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, txIndexToRequest)

    // when
    val response: RawTransactionResponse =
      ethTxService.getRawTransactionByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    // then
    response.transactionResponse shouldBe None

  it should "answer eth_getRawTransactionByBlockHashAndIndex with None when there is no tx taggedAs (UnitTest, RPCTest) in requested index" in new TestSetup:
    // given
    blockchainWriter.storeBlock(blockToRequest).commit()

    val invalidTxIndex = blockToRequest.body.transactionList.size
    val requestWithInvalidIndex: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, invalidTxIndex)

    // when
    val response: RawTransactionResponse = ethTxService
      .getRawTransactionByBlockHashAndIndex(requestWithInvalidIndex)
      .unsafeRunSync()
      .toOption
      .value

    // then
    response.transactionResponse shouldBe None

  it should "answer eth_getRawTransactionByBlockHashAndIndex with the transaction response correctly when the requested index has one" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // given
    blockchainWriter.storeBlock(blockToRequest).commit()
    val txIndexToRequest: Int = blockToRequest.body.transactionList.size / 2
    val request: GetTransactionByBlockHashAndIndexRequest =
      GetTransactionByBlockHashAndIndexRequest(blockToRequest.header.hash.value, txIndexToRequest)

    // when
    val response: RawTransactionResponse =
      ethTxService.getRawTransactionByBlockHashAndIndex(request).unsafeRunSync().toOption.get

    // then
    val expectedTxResponse: Option[SignedTransaction] = blockToRequest.body.transactionList.lift(txIndexToRequest)
    response.transactionResponse shouldBe expectedTxResponse

  it should "handle eth_getRawTransactionByHash if the tx is not on the blockchain and not taggedAs (UnitTest, RPCTest) in the tx pool" in new TestSetup:
    // given
    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)

    // when
    val response: Future[Either[JsonRpcError, RawTransactionResponse]] =
      ethTxService.getRawTransactionByHash(request).unsafeToFuture()

    // then
    replyPTM(PendingTransactionsResponse(Nil))

    response.futureValue shouldEqual Right(RawTransactionResponse(None))

  it should "handle eth_getRawTransactionByHash if the tx is still pending" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // given
    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)

    // when
    val response: Future[Either[JsonRpcError, RawTransactionResponse]] =
      ethTxService.getRawTransactionByHash(request).unsafeToFuture()

    // then
    replyPTM(PendingTransactionsResponse(Seq(PendingTransaction(txToRequestWithSender, System.currentTimeMillis))))

    response.futureValue shouldEqual Right(RawTransactionResponse(Some(txToRequest)))

  it should "handle eth_getRawTransactionByHash if the tx was already executed" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // given

    val blockWithTx: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.storeBlock(blockWithTx).commit()
    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)

    // when
    val response: Future[Either[JsonRpcError, RawTransactionResponse]] =
      ethTxService.getRawTransactionByHash(request).unsafeToFuture()

    // then: answered from the chain, the pool is not asked (go-ethereum's order)
    response.futureValue shouldEqual Right(RawTransactionResponse(Some(txToRequest)))

  it should "return the oracle's 1 gwei start price when there are no transactions" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    // No block to sample (genesis is never sampled) and no base fee: go-ethereum's oracle answers its start price,
    // core-geth's 1 gwei miner gas price (GasPriceOracle.defaultPriceFor on this ETC-family test chain).
    val response: ServiceResponse[GetGasPriceResponse] = ethTxService.getGetGasPrice(GetGasPriceRequest())
    response.unsafeRunSync() shouldEqual Right(GetGasPriceResponse(BigInt(10).pow(9)))

  it should "return the sampled gas price percentile" taggedAs (UnitTest, RPCTest) in new TestSetup:
    private val block: Block =
      Block(Fixtures.Blocks.Block3125369.header.copy(number = BlockNumber(42)), Fixtures.Blocks.Block3125369.body)
    blockchainWriter
      .storeBlock(block)
      .commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)

    val response: ServiceResponse[GetGasPriceResponse] = ethTxService.getGetGasPrice(GetGasPriceRequest())
    response.unsafeRunSync() shouldEqual Right(GetGasPriceResponse(BigInt("20000000000")))

  it should "getTransactionByBlockNumberAndIndexRequest return transaction by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val txIndex: Int = 1
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(BlockParam.Latest, txIndex)
    val response: GetTransactionByBlockNumberAndIndexResponse =
      ethTxService.getTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    val expectedTxResponse: TransactionResponse =
      TransactionResponse(blockToRequest.body.transactionList(txIndex), Some(blockToRequest.header), Some(txIndex))
    response.transactionResponse shouldBe Some(expectedTxResponse)

  it should "getTransactionByBlockNumberAndIndexRequest return empty response if transaction does not exists when getting by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val txIndex: Int = blockToRequest.body.transactionList.length + 42
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequest.header.number.value), txIndex)
    val response: GetTransactionByBlockNumberAndIndexResponse =
      ethTxService.getTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.transactionResponse shouldBe None

  it should "getTransactionByBlockNumberAndIndex return empty response if block does not exists when getting by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val txIndex: Int = 1
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(
        BlockParam.WithNumber(blockToRequest.header.number.value - 42),
        txIndex
      )
    val response: GetTransactionByBlockNumberAndIndexResponse =
      ethTxService.getTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.transactionResponse shouldBe None

  it should "getRawTransactionByBlockNumberAndIndex return transaction by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)

    val txIndex: Int = 1
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(BlockParam.Latest, txIndex)
    val response: RawTransactionResponse =
      ethTxService.getRawTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    val expectedTxResponse: Option[SignedTransaction] = blockToRequest.body.transactionList.lift(txIndex)
    response.transactionResponse shouldBe expectedTxResponse

  it should "getRawTransactionByBlockNumberAndIndex return empty response if transaction does not exists when getting by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val txIndex: Int = blockToRequest.body.transactionList.length + 42
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(BlockParam.WithNumber(blockToRequest.header.number.value), txIndex)
    val response: RawTransactionResponse =
      ethTxService.getRawTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.transactionResponse shouldBe None

  it should "getRawTransactionByBlockNumberAndIndex return empty response if block does not exists when getting by index" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    blockchainWriter.storeBlock(blockToRequest).commit()

    val txIndex: Int = 1
    val request: GetTransactionByBlockNumberAndIndexRequest =
      GetTransactionByBlockNumberAndIndexRequest(
        BlockParam.WithNumber(blockToRequest.header.number.value - 42),
        txIndex
      )
    val response: RawTransactionResponse =
      ethTxService.getRawTransactionByBlockNumberAndIndex(request).unsafeRunSync().toOption.get

    response.transactionResponse shouldBe None

  it should "handle get transaction by hash if the tx is not on the blockchain and not taggedAs (UnitTest, RPCTest) in the tx pool" in new TestSetup:

    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(request).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    response.futureValue shouldEqual Right(GetTransactionByHashResponse(None))

  it should "handle get transaction by hash if the tx is still pending" taggedAs (UnitTest, RPCTest) in new TestSetup:

    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(request).unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Seq(PendingTransaction(txToRequestWithSender, System.currentTimeMillis))))

    response.futureValue shouldEqual Right(GetTransactionByHashResponse(Some(TransactionResponse(txToRequest))))

  it should "handle get transaction by hash if the tx was already executed" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:

    val blockWithTx: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.storeBlock(blockWithTx).commit()

    val request: GetTransactionByHashRequest = GetTransactionByHashRequest(txToRequestHash)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(request).unsafeToFuture()

    // answered from the chain, the pool is not asked (go-ethereum's order)
    response.futureValue shouldEqual Right(
      GetTransactionByHashResponse(Some(TransactionResponse(txToRequest, Some(blockWithTx.header), Some(0))))
    )

  /** The block holding the requested tx, stored and canonical at its number, with its tx lookup written. */
  private def storeCanonicalWithLookup(setup: TestSetup, block: Block): Unit =
    setup.blockchainWriter.storeBlock(block).commit()
    setup.storagesInstance.storages.transactionMappingStorage
      .put(setup.txToRequestHash, TransactionMappingStorage.TransactionLocation(block.header.hash.value, 0))
      .commit()

  /** A sibling at the same height: storing it moves the canonical number-to-hash entry off `block`, leaving the lookup
    * (which names `block`) stale, as after a reorg.
    */
  private def reorgAwayFrom(setup: TestSetup, block: Block): Unit =
    val sibling = Block(block.header.copy(extraData = ByteString("sibling")), BlockBody(Nil, Nil))
    setup.blockchainWriter.storeBlock(sibling).commit()
    setup.blockchainReader.getBlockHeaderByNumber(block.header.number.value).map(_.hash) shouldBe Some(
      sibling.header.hash
    )

  it should "answer eth_getTransactionByHash with the tx while its block is canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    storeCanonicalWithLookup(this, blockToRequest)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(GetTransactionByHashRequest(txToRequestHash)).unsafeToFuture()
    response.futureValue shouldEqual Right(
      GetTransactionByHashResponse(Some(TransactionResponse(txToRequest, Some(blockToRequest.header), Some(0))))
    )

  it should "answer eth_getTransactionByHash with None when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    storeCanonicalWithLookup(this, blockToRequest)
    reorgAwayFrom(this, blockToRequest)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(GetTransactionByHashRequest(txToRequestHash)).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(Nil))
    response.futureValue shouldEqual Right(GetTransactionByHashResponse(None))

  it should "answer eth_getTransactionByHash with the pending tx when the lookup is stale and the tx is back in the pool" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    storeCanonicalWithLookup(this, blockToRequest)
    reorgAwayFrom(this, blockToRequest)
    val response: Future[Either[JsonRpcError, GetTransactionByHashResponse]] =
      ethTxService.getTransactionByHash(GetTransactionByHashRequest(txToRequestHash)).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(Seq(PendingTransaction(txToRequestWithSender, System.currentTimeMillis))))
    response.futureValue shouldEqual Right(GetTransactionByHashResponse(Some(TransactionResponse(txToRequest))))

  it should "answer eth_getRawTransactionByHash with None when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    storeCanonicalWithLookup(this, blockToRequest)
    reorgAwayFrom(this, blockToRequest)
    val response: Future[Either[JsonRpcError, RawTransactionResponse]] =
      ethTxService.getRawTransactionByHash(GetTransactionByHashRequest(txToRequestHash)).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(Nil))
    response.futureValue shouldEqual Right(RawTransactionResponse(None))

  it should "answer eth_getTransactionReceipt with None when the lookup names a block that is no longer canonical" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    storeCanonicalWithLookup(this, blockToRequest)
    blockchainWriter.storeReceipts(blockToRequest.header.hash, Seq(fakeReceipt, fakeReceipt)).commit()
    blockchainWriter.saveBestKnownBlocks(blockToRequest.hash, blockToRequest.number.value)
    // sanity: while canonical the receipt is served, so the None below is the canonical check's doing
    ethTxService
      .getTransactionReceipt(GetTransactionReceiptRequest(txToRequestHash))
      .unsafeRunSync()
      .toOption
      .get
      .txResponse should not be empty
    reorgAwayFrom(this, blockToRequest)
    ethTxService
      .getTransactionReceipt(GetTransactionReceiptRequest(txToRequestHash))
      .unsafeRunSync() shouldEqual Right(GetTransactionReceiptResponse(None))

  /** Frame transactions (distinct nonces, so distinct hashes) and a receipt per case: the status each should read. */
  private def frameStatusCases: Seq[(SignedTransaction, FrameTxReceipt, Int)] =
    val frame = Frame(Frame.ModeSender, 0, None, 50_000, 0, 0, ByteString.empty)
    val cases: Seq[(Seq[Int], Int)] = Seq(
      (Seq(FrameReceipt.Success, FrameReceipt.Success), 1), // all success
      (Seq(FrameReceipt.Success, FrameReceipt.Failure), 0), // one failed frame
      (Seq(FrameReceipt.Success, FrameReceipt.Skipped), 0), // one skipped frame
      (Seq.empty, 1) // no frames: go-ethereum's FrameTxStatus finds no failure
    )
    cases.zipWithIndex.map { case ((statuses, expected), i) =>
      val tx = SignedTransaction(
        FrameTransaction(
          1,
          Vector.empty,
          BigInt(i),
          Address(0xaa),
          Vector.fill(statuses.size)(frame),
          1_000_000,
          3,
          Nil
        )
      )
      val receipt = FrameTxReceipt(
        BigInt(21_000 * (i + 1)),
        Address(0xee),
        statuses.map(FrameReceipt(_, 21_000, 0, Nil)).toVector
      )
      (tx, receipt, expected)
    }

  it should "answer eth_getTransactionReceipt for a frame transaction with status 1 only if every frame succeeded (B-877)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val cases = frameStatusCases
    val block: Block = Block(blockToRequest.header, BlockBody(cases.map(_._1), Nil))
    blockchainWriter.storeBlock(block).commit()
    cases.zipWithIndex.foreach { case ((tx, _, _), i) =>
      storagesInstance.storages.transactionMappingStorage
        .put(tx.hash.value, TransactionMappingStorage.TransactionLocation(block.header.hash.value, i))
        .commit()
    }
    blockchainWriter.storeReceipts(block.header.hash, cases.map(_._2)).commit()
    blockchainWriter.saveBestKnownBlocks(block.hash, block.number.value)
    cases.foreach { case (tx, _, expected) =>
      val resp = ethTxService
        .getTransactionReceipt(GetTransactionReceiptRequest(tx.hash.value))
        .unsafeRunSync()
        .toOption
        .get
        .txResponse
        .get
      withClue(s"nonce ${tx.tx.nonce}")(resp.status shouldBe Some(BigInt(expected)))
    }

  it should "calculate correct contract address for contract creating by transaction" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val body: BlockBody =
      BlockBody(Seq(Fixtures.Blocks.Block3125369.body.transactionList.head, contractCreatingTransaction), Nil)
    val blockWithTx: Block = Block(Fixtures.Blocks.Block3125369.header, body)
    val gasUsedByTx = 4242
    blockchainWriter
      .storeBlock(blockWithTx)
      .and(
        blockchainWriter.storeReceipts(
          Fixtures.Blocks.Block3125369.header.hash,
          Seq(fakeReceipt, fakeReceipt.copy(cumulativeGasUsed = fakeReceipt.cumulativeGasUsed + gasUsedByTx))
        )
      )
      .commit()
    // eth_getTransactionReceipt now requires the block to be on the canonical chain
    // (block.number <= bestBlockNumber). Promote the fixture block to best so the
    // receipt surfaces — mirrors what ChainImporter/BlockImporter do on real imports.
    blockchainWriter.saveBestKnownBlocks(blockWithTx.header.hash, blockWithTx.header.number.value)

    val request: GetTransactionReceiptRequest = GetTransactionReceiptRequest(contractCreatingTransaction.hash.value)
    val response: ServiceResponse[GetTransactionReceiptResponse] = ethTxService.getTransactionReceipt(request)

    response.unsafeRunSync() shouldBe Right(
      GetTransactionReceiptResponse(
        Some(
          TransactionReceiptResponse(
            receipt = fakeReceipt.copy(cumulativeGasUsed = fakeReceipt.cumulativeGasUsed + gasUsedByTx),
            stx = contractCreatingTransaction,
            signedTransactionSender = contractCreatingTransactionSender,
            transactionIndex = 1,
            blockHeader = Fixtures.Blocks.Block3125369.header,
            gasUsedByTransaction = gasUsedByTx,
            baseLogIndex = 1 // fakeReceipt (txIndex=0) has 1 log, so global log index for txIndex=1 starts at 1
          )
        )
      )
    )

  it should "send message to pendingTransactionsManager and return an empty GetPendingTransactionsResponse" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val res: Future[PendingTransactionsResponse] = ethTxService.getTransactionsFromPool.unsafeToFuture()

    replyPTM(PendingTransactionsResponse(Nil))

    res.futureValue shouldBe PendingTransactionsResponse(Nil)

  it should "send message to pendingTransactionsManager and return GetPendingTransactionsResponse with two transactions" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val transactions: List[PendingTransaction] = (0 to 1).map { _ =>
      val fakeTransaction = SignedTransactionWithSender(
        LegacyTransaction(
          nonce = 0,
          gasPrice = GasPrice(123),
          gasLimit = GasAmount(123),
          receivingAddress = Address("0x1234"),
          value = 0,
          payload = ByteString()
        ),
        signature = ECDSASignature(0, 0, 0),
        sender = Address("0x1234")
      )
      PendingTransaction(fakeTransaction, System.currentTimeMillis)
    }.toList

    val res: Future[PendingTransactionsResponse] = ethTxService.getTransactionsFromPool.unsafeToFuture()

    replyPTM(PendingTransactionsResponse(transactions))

    res.futureValue shouldBe PendingTransactionsResponse(transactions)

  it should "send message to pendingTransactionsManager and return an empty GetPendingTransactionsResponse taggedAs (UnitTest, RPCTest) in case of error" in new TestSetup:
    // With Typed ask, error injection is done by not responding (timeout) rather than sending an exception.
    // The handleError in TransactionPicker catches the AskTimeoutException and returns PendingTransactionsResponse(Nil).
    val res: PendingTransactionsResponse = ethTxService.getTransactionsFromPool.unsafeRunSync()

    res shouldBe PendingTransactionsResponse(Nil)

  // eth_pendingTransactions (go-ethereum TransactionAPI.PendingTransactions): only the given accounts' pool
  // transactions, in pool order, each rendered as a pending transaction object.
  "EthTxService.pendingTransactionsFrom" should "keep only the transactions sent from the given accounts" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    private val ownKey = crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    private val otherKey = crypto.keyPairFromPrvKey(BigInt(0xb0b))
    private def pending(key: org.bouncycastle.crypto.AsymmetricCipherKeyPair, nonce: Int): PendingTransaction =
      val stx = SignedTransaction.sign(
        TransactionWithDynamicFee(
          blockchainConfig.chainId.value,
          nonce,
          BigInt(1),
          BigInt(10),
          GasAmount(21_000),
          Some(Address(1)),
          0,
          ByteString.empty,
          Nil
        ),
        key,
        Some(blockchainConfig.chainId.value)
      )
      PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis)
    private val pool = List(pending(ownKey, 0), pending(otherKey, 0), pending(ownKey, 1))

    private val res = ethTxService.pendingTransactionsFrom(Set(Address(ownKey))).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(pool))

    private val txs = res.futureValue.toOption.get.transactions
    txs.map(_.hash) shouldBe Seq(pool(0), pool(2)).map(_.stx.tx.hash.value)
    txs.flatMap(_.from) shouldBe Seq(Address(ownKey).bytes, Address(ownKey).bytes)
    txs.map(_.gasPrice) shouldBe Seq(BigInt(10), BigInt(10)) // fee cap, as a pending tx reports
    txs.flatMap(_.blockHash) shouldBe empty

  // go-ethereum lists pool.Pending() only: per sender, the consecutive nonces from the state nonce. fukuii's pool also
  // holds nonce-gapped transactions; they are left out until the gap closes.
  it should "leave out nonce-gapped (queued) transactions" taggedAs (UnitTest, RPCTest) in new TestSetup:
    private val ownKey = crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    private val gappedKey = crypto.keyPairFromPrvKey(BigInt(0xca401))
    private def pending(key: org.bouncycastle.crypto.AsymmetricCipherKeyPair, nonce: Int): PendingTransaction =
      val stx = SignedTransaction.sign(
        TransactionWithDynamicFee(
          blockchainConfig.chainId.value,
          nonce,
          BigInt(1),
          BigInt(10),
          GasAmount(21_000),
          Some(Address(1)),
          0,
          ByteString.empty,
          Nil
        ),
        key,
        Some(blockchainConfig.chainId.value)
      )
      PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis)
    // Both accounts are fresh (state nonce 0): own has 0, 1 and a gapped 3; the other account only a gapped 2.
    private val pool = List(pending(ownKey, 3), pending(ownKey, 0), pending(gappedKey, 2), pending(ownKey, 1))

    private val res =
      ethTxService.pendingTransactionsFrom(Set(Address(ownKey), Address(gappedKey))).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(pool))

    res.futureValue.toOption.get.transactions.map(_.nonce) shouldBe Seq(BigInt(0), BigInt(1))

  it should "answer nothing for a node without accounts" taggedAs (UnitTest, RPCTest) in new TestSetup:
    private val res = ethTxService.pendingTransactionsFrom(Set.empty).unsafeToFuture()
    replyPTM(PendingTransactionsResponse(Nil))
    res.futureValue shouldBe Right(OwnPendingTransactionsResponse(Nil))

  // The pool nonce (go-ethereum TxPool.PoolNonce / legacypool pendingNonces): eth_getTransactionCount(addr, "pending"),
  // GraphQL's pending account and eth_sendTransaction's nonce filling answer from it.
  /** A head whose state gives every account nonce `stateNonce`. */
  class PoolNonceSetup(stateNonce: BigInt)(implicit system: ActorSystem) extends TestSetup:
    private val head: BlockHeader = Fixtures.Blocks.ValidBlock.header
    private val reader: BlockchainReader =
      new BlockchainReader(null, null, null, null, null, null, null, null):
        override def getBestBlockHeader: Option[BlockHeader] = Some(head)
        override def accountAt(
            @scala.annotation.unused header: BlockHeader,
            @scala.annotation.unused address: Address
        ): Option[Account] = Some(Account(nonce = UInt256(stateNonce)))
    override lazy val ethTxService: EthTxService = new EthTxService(
      blockchain,
      reader,
      mining,
      pendingTransactionsManager.ref.toTyped[PendingTransactionsManager.Command],
      getTransactionFromPoolTimeout,
      storagesInstance.storages.transactionMappingStorage,
      system.toTyped.scheduler
    )
    val sender: AsymmetricCipherKeyPair = crypto.keyPairFromPrvKey(BigInt(0xa11ce))
    val other: AsymmetricCipherKeyPair = crypto.keyPairFromPrvKey(BigInt(0xb0b))
    def pending(key: org.bouncycastle.crypto.AsymmetricCipherKeyPair, nonce: Int): PendingTransaction =
      val stx = SignedTransaction.sign(
        TransactionWithDynamicFee(
          blockchainConfig.chainId.value,
          nonce,
          BigInt(1),
          BigInt(10),
          GasAmount(21_000),
          Some(Address(1)),
          0,
          ByteString.empty,
          Nil
        ),
        key,
        Some(blockchainConfig.chainId.value)
      )
      PendingTransaction(SignedTransactionWithSender(stx, Address(key)), System.currentTimeMillis)
    def poolNonce(pool: Seq[PendingTransaction]): Either[JsonRpcError, BigInt] =
      val res = ethTxService.poolNonceAtHead(Address(sender)).unsafeToFuture()
      replyPTM(PendingTransactionsResponse(pool))
      res.futureValue

  "EthTxService.poolNonceAtHead" should "advance the state nonce over the sender's consecutive pooled txs" taggedAs (
    UnitTest,
    RPCTest
  ) in new PoolNonceSetup(5):
    poolNonce(Seq(pending(sender, 6), pending(other, 7), pending(sender, 5))) shouldBe Right(BigInt(7))

  it should "not count a nonce-gapped (queued) tx, nor one below the state nonce" taggedAs (UnitTest, RPCTest) in
    new PoolNonceSetup(5):
      poolNonce(Seq(pending(sender, 5), pending(sender, 7), pending(sender, 4))) shouldBe Right(BigInt(6))
      poolNonce(Seq(pending(sender, 6))) shouldBe Right(BigInt(5))

  it should "be the state nonce when the sender has nothing pooled" taggedAs (UnitTest, RPCTest) in
    new PoolNonceSetup(5):
      poolNonce(Seq(pending(other, 5))) shouldBe Right(BigInt(5))
      poolNonce(Nil) shouldBe Right(BigInt(5))

  // eth_sendRawTransaction and blob txs. The execution-apis send-blob-tx vector (an EIP-7594 wrapper) is the tx with
  // its sidecar; its first item, re-prefixed with the type byte, is the same tx without one.
  private lazy val blobTxWithSidecar: Array[Byte] =
    val is = getClass.getResourceAsStream("/eip7594-blob-tx-wrapper.rlp")
    try is.readAllBytes()
    finally is.close()

  private def blobTxWithoutSidecar: Array[Byte] =
    rlp.rawDecode(blobTxWithSidecar.tail) match
      case wrapper: rlp.RLPList => Array(0x03.toByte) ++ rlp.encode(wrapper.items.head)
      case other                => fail(s"not a blob tx wrapper: $other")

  it should "reject a blob tx sent without its sidecar, as go-ethereum's pool does" taggedAs (
    UnitTest,
    RPCTest
  ) in new BlobAdmissibleSetup:
    val res: Either[JsonRpcError, SendRawTransactionResponse] =
      ethTxService.sendRawTransaction(SendRawTransactionRequest(ByteString(blobTxWithoutSidecar))).unsafeRunSync()

    res shouldBe Left(JsonRpcError.LogicError("missing sidecar in blob transaction"))
    pendingTransactionsManager.expectNoMessage(200.millis)

  it should "answer eth_sendRawTransaction of 0x with an error, not an exception (B-1155)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val res: Either[JsonRpcError, SendRawTransactionResponse] =
      ethTxService.sendRawTransaction(SendRawTransactionRequest(ByteString.empty)).unsafeRunSync()

    res shouldBe Left(JsonRpcError.InvalidRequest)
    pendingTransactionsManager.expectNoMessage(200.millis)

  it should "hand a blob tx sent with its sidecar to the pool, sidecar included" taggedAs (
    UnitTest,
    RPCTest
  ) in new BlobAdmissibleSetup:
    pendingTransactionsManager.setAutoPilot(com.chipprbots.ethereum.transactions.testing.AcceptLocalSubmissions)
    val res: Either[JsonRpcError, SendRawTransactionResponse] =
      ethTxService.sendRawTransaction(SendRawTransactionRequest(ByteString(blobTxWithSidecar))).unsafeRunSync()

    res.map(r => Hex.toHexString(r.transactionHash.toArray)) shouldBe
      Right("05d85f6a761cac82cfdf06dd168952838ac452b10641aabccdfdad46e03d2f0b")
    pendingTransactionsManager.expectMsgPF() { case submit: SubmitLocalTransaction =>
      submit.blobTxRawBytes.map(_.toArray.toSeq) shouldBe Some(blobTxWithSidecar.toSeq)
    }

  /** A chain on which the send-blob-tx vector is admissible (#1629 S0: eth_sendRawTransaction now applies pool
    * admission). The vector is signed for the rpc-compat genesis chain, 0x0c72dd9d5e883e, needs Cancun active at the
    * head, Osaka for its version-1 (cell proof) sidecar (#1629 S0b), and its sender must be able to pay. The test
    * config is ETC-shaped with no head, under which admission refuses the tx before its sidecar is looked at.
    */
  class BlobAdmissibleSetup(implicit system: ActorSystem) extends TestSetup:
    // admission verifies the vector's KZG cell proofs (#1629 S0b)
    com.chipprbots.ethereum.crypto.KzgTestSetup.ensureLoaded()
    private val vectorChain: BlockchainConfig = blockchainConfig.copy(
      networkType = NetworkType.ETH,
      chainId = ChainId(BigInt("0c72dd9d5e883e", 16)),
      forkTimestamps =
        ForkTimestamps(shanghaiTimestamp = Some(0L), cancunTimestamp = Some(0L), osakaTimestamp = Some(0L))
    )
    private val head: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
      unixTimestamp = Timestamp(1L),
      gasLimit = GasAmount(30_000_000)
    )
    private val readerWithFundedSender: BlockchainReader =
      new BlockchainReader(null, null, null, null, null, null, null, null):
        override def getBestBlockHeader: Option[BlockHeader] = Some(head)
        override def accountAt(
            @scala.annotation.unused header: BlockHeader,
            @scala.annotation.unused address: Address
        ): Option[Account] =
          Some(Account(balance = UInt256(BigInt(10).pow(24))))

    override lazy val ethTxService: EthTxService = new EthTxService(
      blockchain,
      readerWithFundedSender,
      mining,
      pendingTransactionsManager.ref.toTyped[PendingTransactionsManager.Command],
      getTransactionFromPoolTimeout,
      storagesInstance.storages.transactionMappingStorage,
      system.toTyped.scheduler
    )(using vectorChain)

  // NOTE TestSetup uses Ethash consensus; check `consensusConfig`.
  class TestSetup(implicit system: ActorSystem) extends EphemBlockchainTestSetup:
    val appStateStorage: AppStateStorage = mock[AppStateStorage]
    val pendingTransactionsManager: TestProbe = TestProbe()
    val getTransactionFromPoolTimeout: FiniteDuration = 5.seconds

    lazy val ethTxService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTransactionsManager.ref.toTyped[PendingTransactionsManager.Command],
      getTransactionFromPoolTimeout,
      storagesInstance.storages.transactionMappingStorage,
      system.toTyped.scheduler
    )

    /** Reply to a Typed PTM ask (GetPendingTransactionsReq) from the probe's mailbox. */
    def replyPTM(response: PendingTransactionsResponse): Unit =
      pendingTransactionsManager.expectMsgPF() { case req: GetPendingTransactionsReq =>
        req.replyTo ! response
      }

    val blockToRequest: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)

    val v: Byte = 0x1c
    val r: ByteString = ByteString(Hex.decode("b3493e863e48a8d67572910933114a4c0e49dac0cb199e01df1575f35141a881"))
    val s: ByteString = ByteString(Hex.decode("5ba423ae55087e013686f89ad71a449093745f7edb4eb39f30acd30a8964522d"))

    val payload: ByteString = ByteString(
      Hex.decode(
        "60606040526040516101e43803806101e483398101604052808051820191906020018051906020019091908051" +
          "9060200190919050505b805b83835b600060018351016001600050819055503373ffffffffffffffffffffffff" +
          "ffffffffffffffff16600260005060016101008110156100025790900160005b50819055506001610102600050" +
          "60003373ffffffffffffffffffffffffffffffffffffffff168152602001908152602001600020600050819055" +
          "50600090505b82518110156101655782818151811015610002579060200190602002015173ffffffffffffffff" +
          "ffffffffffffffffffffffff166002600050826002016101008110156100025790900160005b50819055508060" +
          "0201610102600050600085848151811015610002579060200190602002015173ffffffffffffffffffffffffff" +
          "ffffffffffffff168152602001908152602001600020600050819055505b80600101905080506100b9565b8160" +
          "00600050819055505b50505080610105600050819055506101866101a3565b610107600050819055505b505b50" +
          "5050602f806101b56000396000f35b600062015180420490506101b2565b905636600080376020600036600073" +
          "6ab9dd83108698b9ca8d03af3c7eb91c0e54c3fc60325a03f41560015760206000f30000000000000000000000" +
          "000000000000000000000000000000000000000060000000000000000000000000000000000000000000000000" +
          "000000000000000200000000000000000000000000000000000000000000000000000000000000000000000000" +
          "0000000000000000000000000000000000000000000000000000020000000000000000000000006c9fbd9a7f06" +
          "d62ce37db2ab1e1b0c288edc797a000000000000000000000000c482d695f42b07e0d6a22925d7e49b46fd9a3f80"
      )
    )

    // //tx 0xb7b8cc9154896b25839ede4cd0c2ad193adf06489fdd9c0a9dfce05620c04ec1
    val contractCreatingTransaction: SignedTransaction = SignedTransaction(
      LegacyTransaction(
        nonce = 2550,
        gasPrice = GasPrice(BigInt("20000000000")),
        gasLimit = GasAmount(3000000),
        receivingAddress = None,
        value = 0,
        payload
      ),
      v,
      r,
      s
    )

    val contractCreatingTransactionSender: Address = SignedTransaction.getSender(contractCreatingTransaction).get

    val fakeReceipt: LegacyReceipt = LegacyReceipt.withHashOutcome(
      postTransactionStateHash = ByteString(Hex.decode("01" * 32)),
      cumulativeGasUsed = 43,
      logsBloomFilter = BloomFilter(ByteString(Hex.decode("00" * 256))),
      logs = Seq(TxLogEntry(Address(42), Seq(ByteString(Hex.decode("01" * 32))), ByteString(Hex.decode("03" * 32))))
    )

    val txToRequest = Fixtures.Blocks.Block3125369.body.transactionList.head
    val txSender: Address = SignedTransaction.getSender(txToRequest).get
    val txToRequestWithSender: SignedTransactionWithSender = SignedTransactionWithSender(txToRequest, txSender)

    val txToRequestHash = txToRequest.hash.value
