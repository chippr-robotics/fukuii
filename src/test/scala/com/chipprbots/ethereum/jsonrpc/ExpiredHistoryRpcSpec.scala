package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import io.circe.Json
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.*
import com.chipprbots.ethereum.jsonrpc.EthTxService.*
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLContext
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLSchema
import com.chipprbots.ethereum.jsonrpc.graphql.GraphQLService
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.BloomFilter as LedgerBloomFilter
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType

/** Spec 018 T298 (C9a PR3, decision 7; Cd-C1, Cd-C2, Cd-C8, Cd-C9, Cd-C10, Cd-B3): the `HistoryGate` over the rows of
  * decision 7's table, below the history cutoff, at it, above it and in the gap.
  *
  * Cutoff first: a block below the cutoff answers 4444 "pruned history unavailable" whether its rows still exist or not
  * (here they all do: the prune is PR5's). Headers are answered at every height. Lookups by transaction hash answer
  * null below the cutoff. Single-block methods keep null in the gap. `earliest` is the cutoff. `eth_capabilities`
  * reports `max(cutoff, L)`. GraphQL answers with `extensions.errorCode`. Consensus readers still read every row. With
  * none, every answer is today's. On an ETC-config and an ETH-config node.
  */
class ExpiredHistoryRpcSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit private val ec: scala.concurrent.ExecutionContext = classicActorSystem.dispatcher

  private val Pruned = JsonRpcError.PrunedHistory

  class Setup(networkType: NetworkType = NetworkType.ETC, blocks: Int = 6, layout: Boolean = false)
      extends EphemOnLayout:
    def pathLive: Boolean = layout
    implicit override def blockchainConfig: BlockchainConfig = initBlockchainConfig.copy(networkType = networkType)
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig
    override lazy val stxLedger: StxLedger = mock[StxLedger]

    private val pendingTxProbe = TestProbe()
    private val syncProbe = TestProbe()
    private val filterManager = testKit.spawn(Behaviors.ignore[FilterManager.Command])

    lazy val blocksService = new EthBlocksService(blockchain, blockchainReader, mining, blockQueue)
    lazy val txService = new EthTxService(
      blockchain,
      blockchainReader,
      mining,
      pendingTxProbe.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
      1.second,
      storagesInstance.storages.transactionMappingStorage,
      system.scheduler
    )

    lazy val graphQL: GraphQLService = new GraphQLService(
      GraphQLContext(
        blockchain,
        blockchainReader,
        mining,
        storagesInstance.storages.evmCodeStorage,
        blockchainConfig,
        blocksService,
        txService,
        new EthInfoService(
          blockchain,
          blockchainReader,
          blockchainConfig,
          mining,
          stxLedger,
          mock[KeyStore],
          syncProbe.ref.toTyped[com.chipprbots.ethereum.blockchain.sync.SyncController.Command],
          Capability.ETH66,
          org.apache.pekko.util.Timeout(2.seconds),
          system.scheduler
        ),
        new EthUserService(blockchain, blockchainReader, mining, storagesInstance.storages.evmCodeStorage, this),
        new EthFilterService(
          filterManager,
          new com.chipprbots.ethereum.utils.FilterConfig:
            override val filterTimeout: FiniteDuration = 10.seconds
            override val filterManagerQueryTimeout: FiniteDuration = 2.seconds
          ,
          blockchainReader
        )
      ),
      maxQueryDepth = GraphQLSchema.MaxQueryDepth,
      executionTimeout = 10.seconds
    )

    /** One transaction per block, its own, so each is found by hash in its block. */
    def txOf(n: Int): SignedTransaction =
      SignedTransaction.sign(BlockHelpers.defaultTx.copy(payload = ByteString(s"tx-$n")), BlockHelpers.keyPair, None)

    /** Blocks 0..`blocks`, the last the best; each of 1..`blocks` with one transaction, one receipt and one log. */
    val headers: Vector[BlockHeader] =
      val fixture = Fixtures.Blocks.Block3125369
      val logs = Seq(TxLogEntry(Address("0x4567"), Nil, ByteString("x")))
      val bloom = BloomFilter(LedgerBloomFilter.create(logs))
      val receipt = LegacyReceipt.withHashOutcome(ByteString(), 0, bloom, logs)
      val genesis =
        fixture.header.copy(number = BlockNumber(0), parentHash = BlockHash.Zero, logsBloom = BloomFilter.Empty)
      blockchainWriter.save(Block(genesis, BlockBody.empty), Nil, ChainWeight.totalDifficultyOnly(1), true)
      (1 to blocks).foldLeft(Vector(genesis)) { (chain, n) =>
        val header = fixture.header.copy(number = BlockNumber(n), parentHash = chain.last.hash, logsBloom = bloom)
        val body = BlockBody(Seq(txOf(n)), Nil)
        blockchainWriter.save(Block(header, body), Seq(receipt), ChainWeight.totalDifficultyOnly(n + 1), true)
        chain :+ header
      }

    def hashOf(n: Int): ByteString = headers(n).hash.value
    val appState = storagesInstance.storages.appStateStorage

    /** The cutoff at block `n`, as the start-up check records it. */
    def cutAt(n: Int): Unit =
      appState.recordHistoryCutoff(HistoryCutoff(n, hashOf(n))).commit()
      appState.historyRange.refresh()

    def handedOffAt(pivot: BigInt): Unit =
      appState.putSnapSyncPivotBlock(pivot).and(appState.snapSyncDone()).commit()
      appState.historyRange.refresh()

    def range: HistoryRange = appState.historyRange.current

    def run[A](io: IO[Either[JsonRpcError, A]]): Either[JsonRpcError, A] = io.unsafeRunSync()

    def byNumber(n: Int): BlockParam = BlockParam.WithNumber(n)

    def blockAt(p: BlockParam): Either[JsonRpcError, Option[BigInt]] =
      run(blocksService.getBlockByNumber(BlockByNumberRequest(p, fullTxs = false)))
        .map(_.blockResponse.map(_.number))

    /** Every block-content method of the table, for block `n`, by number and by hash: each answer's Left or nothing. */
    def blockAnswers(n: Int): Map[String, Option[JsonRpcError]] =
      val p = byNumber(n)
      val h = hashOf(n)
      Map(
        "eth_getBlockByNumber" -> run(blocksService.getBlockByNumber(BlockByNumberRequest(p, false))),
        "eth_getBlockByHash" -> run(blocksService.getByBlockHash(BlockByBlockHashRequest(h, false))),
        "eth_getBlockReceipts" -> run(blocksService.getBlockReceipts(GetBlockReceiptsRequest(p))),
        "eth_getBlockTransactionCountByNumber" -> run(
          blocksService.getBlockTransactionCountByNumber(GetBlockTransactionCountByNumberRequest(p))
        ),
        "eth_getBlockTransactionCountByHash" -> run(
          blocksService.getBlockTransactionCountByHash(TxCountByBlockHashRequest(h))
        ),
        "eth_getUncleByBlockNumberAndIndex" -> run(
          blocksService.getUncleByBlockNumberAndIndex(UncleByBlockNumberAndIndexRequest(p, 0))
        ),
        "eth_getUncleByBlockHashAndIndex" -> run(
          blocksService.getUncleByBlockHashAndIndex(UncleByBlockHashAndIndexRequest(h, 0))
        ),
        "eth_getUncleCountByBlockNumber" -> run(
          blocksService.getUncleCountByBlockNumber(GetUncleCountByBlockNumberRequest(p))
        ),
        "eth_getUncleCountByBlockHash" -> run(
          blocksService.getUncleCountByBlockHash(GetUncleCountByBlockHashRequest(h))
        ),
        "debug_getRawBlock" -> run(blocksService.getRawBlock(GetRawBlockRequest(p))),
        "debug_getRawBlock by hash" -> run(blocksService.getRawBlock(GetRawBlockRequest(BlockParam.WithHash(h)))),
        "debug_getRawReceipts" -> run(blocksService.getRawReceipts(GetRawReceiptsRequest(p))),
        "eth_getTransactionByBlockNumberAndIndex" -> run(
          txService.getTransactionByBlockNumberAndIndex(GetTransactionByBlockNumberAndIndexRequest(p, 0))
        ),
        "eth_getTransactionByBlockHashAndIndex" -> run(
          txService.getTransactionByBlockHashAndIndex(GetTransactionByBlockHashAndIndexRequest(h, 0))
        ),
        "eth_getRawTransactionByBlockNumberAndIndex" -> run(
          txService.getRawTransactionByBlockNumberAndIndex(GetTransactionByBlockNumberAndIndexRequest(p, 0))
        ),
        "eth_getRawTransactionByBlockHashAndIndex" -> run(
          txService.getRawTransactionByBlockHashAndIndex(GetTransactionByBlockHashAndIndexRequest(h, 0))
        )
      ).view.mapValues(_.left.toOption).toMap

    def headerAnswers(n: Int): Seq[Boolean] =
      Seq(
        run(blocksService.getHeaderByNumber(HeaderByNumberRequest(byNumber(n)))).toOption.flatMap(_.headerResponse),
        run(blocksService.getHeaderByHash(HeaderByHashRequest(hashOf(n)))).toOption.flatMap(_.headerResponse),
        run(blocksService.getRawHeader(GetRawHeaderRequest(byNumber(n)))).toOption.flatMap(_.rawHeader),
        run(blocksService.getRawHeader(GetRawHeaderRequest(BlockParam.WithHash(hashOf(n))))).toOption
          .flatMap(_.rawHeader)
      ).map(_.isDefined)

    def txByHash(n: Int): Option[ByteString] =
      run(txService.getTransactionByHash(GetTransactionByHashRequest(txOf(n).hash.value))).toOption
        .flatMap(_.txResponse)
        .flatMap(_.blockHash)

    def receiptByHash(n: Int): Boolean =
      run(txService.getTransactionReceipt(GetTransactionReceiptRequest(txOf(n).hash.value))).toOption
        .flatMap(_.txResponse)
        .isDefined

    def oldestBlocks: Seq[BigInt] =
      val c = run(blocksService.capabilities(CapabilitiesRequest())).getOrElse(fail("no capabilities"))
      Seq(c.blocks, c.receipts, c.logs, c.tx).map(_.oldestBlock)

    /** The body, with the HTTP status geth gives it: 400 when the result carries errors, 200 otherwise. */
    def query(q: String): Json =
      val (status, body) = graphQL.execute(q, None, None).unsafeRunSync()
      val hasErrors = body.hcursor.downField("errors").as[List[Json]].toOption.exists(_.nonEmpty)
      status shouldBe (if hasErrors then 400 else 200)
      body

    def firstError(body: Json): (String, Option[Int], Option[String]) =
      val e = body.hcursor.downField("errors").downArray
      (
        e.downField("message").as[String].getOrElse(fail(s"no error in ${body.noSpaces}")),
        e.downField("extensions").downField("errorCode").as[Int].toOption,
        e.downField("extensions").downField("classification").as[String].toOption
      )

  // ── JSON-RPC ──────────────────────────────────────────────────────────────────────────────────────────────────────

  for pathLive <- EphemOnLayout.Both do
    "The RPC layer with a history cutoff" should s"answer 4444 for every block-content method below it, cutoff first ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      Seq(NetworkType.ETC, NetworkType.ETH).foreach { network =>
        withClue(s"$network: ") {
          val s = new Setup(network, layout = pathLive)
          s.cutAt(3)
          // block 2's rows all exist (nothing is pruned before PR5): it is 4444 all the same
          s.blockchainReader.getBlockByNumber(s.blockchainReader.getBestBranch, 2) should not be empty
          all(s.blockAnswers(2).values) shouldBe Some(Pruned)
          all(s.blockAnswers(1).values) shouldBe Some(Pruned)
          // at the cutoff and above it: answered
          all(s.blockAnswers(3).values) shouldBe None
          all(s.blockAnswers(6).values) shouldBe None
          s.blockAt(s.byNumber(2)) shouldBe Left(Pruned)
          s.blockAt(s.byNumber(3)) shouldBe Right(Some(BigInt(3)))
        }
      }
    }

    it should s"answer every block-content method as today with none ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      Seq(NetworkType.ETC, NetworkType.ETH).foreach { network =>
        val s = new Setup(network, layout = pathLive)
        all(s.blockAnswers(1).values) shouldBe None
        s.blockAt(s.byNumber(1)) shouldBe Right(Some(BigInt(1)))
        s.blockAt(BlockParam.Earliest) shouldBe Right(Some(BigInt(0)))
        s.oldestBlocks shouldBe Seq.fill(4)(BigInt(0))
      }
    }

    it should s"answer the header at every height, by number and by hash, debug_getRawHeader included ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      (0 to 6).foreach(n => withClue(s"block $n: ")(headerAnswers(n) shouldBe Seq(true, true, true, true)))

    it should s"answer null for a transaction by hash below the cutoff, its rows still stored, and the transaction above it ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      txByHash(2) shouldBe Some(hashOf(2))
      receiptByHash(2) shouldBe true
      cutAt(3)
      storagesInstance.storages.transactionMappingStorage.get(txOf(2).hash.value) should not be empty
      txByHash(2) shouldBe None
      receiptByHash(2) shouldBe false
      txByHash(3) shouldBe Some(hashOf(3))
      receiptByHash(5) shouldBe true

    it should s"resolve earliest to the cutoff ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      blockAt(BlockParam.Earliest) shouldBe Right(Some(BigInt(3)))
      run(blocksService.getHeaderByNumber(HeaderByNumberRequest(BlockParam.Earliest))).toOption
        .flatMap(_.headerResponse)
        .map(_.number) shouldBe Some(BigInt(3))

    it should s"keep null in the gap above the cutoff for single-block methods ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      handedOffAt(4) // L = 5: blocks 3 and 4 are the gap
      range shouldBe HistoryRange(3, 5)
      blockchainWriter.removeBlockBody(headers(4).hash).commit()
      blockAt(byNumber(4)) shouldBe Right(None)
      run(blocksService.getByBlockHash(BlockByBlockHashRequest(hashOf(4), false))) shouldBe Right(
        BlockByBlockHashResponse(None)
      )

    it should s"refuse eth_feeHistory with reward percentiles from below the cutoff, and answer it from headers without ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      run(blocksService.feeHistory(FeeHistoryRequest(6, byNumber(6), Some(Seq(50.0))))) shouldBe Left(Pruned)
      run(blocksService.feeHistory(FeeHistoryRequest(6, byNumber(6), None))).map(_.oldestBlock) shouldBe Right(
        BigInt(1)
      )
      run(blocksService.feeHistory(FeeHistoryRequest(4, byNumber(6), Some(Seq(50.0))))).map(_.oldestBlock) shouldBe
        Right(BigInt(3))

    it should s"report max(cutoff, L) as the oldest block of blocks, receipts, logs and transactions ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      oldestBlocks shouldBe Seq.fill(4)(BigInt(3))
      handedOffAt(4)
      oldestBlocks shouldBe Seq.fill(4)(BigInt(5))

    it should s"leave the consensus readers every row below a fresh cutoff (the gate is not in BlockchainReader) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, 1).map(_.number) shouldBe Some(BigInt(1))
      blockchainReader.getReceiptsByHash(headers(1).hash) should not be empty
      blockchainReader.getBlockBodyByHash(headers(2).hash) should not be empty

    "HistoryGate.checkRange" should s"refuse a range from below the cutoff whole with 4444, even one that ends below it ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      val r = HistoryRange(cutoff = 100, lowestHeld = 100)
      HistoryGate.checkRange(r, 10, 20) shouldBe Left(Pruned)
      HistoryGate.checkRange(r, 99, 500) shouldBe Left(Pruned)
      HistoryGate.checkRange(r, 100, 500) shouldBe Right(())
      HistoryGate.checkRange(HistoryRange(100, 150), 120, 200) shouldBe Left(JsonRpcError.BlockBodyNotFound)
      HistoryGate.checkRange(r, 20, 10) shouldBe Right(()) // an empty range reaches nothing
      HistoryGate.checkRange(HistoryRange.Full, 0, 500) shouldBe Right(())
    }

    "JsonRpcError.PrunedHistory" should s"be go-ethereum's PrunedHistoryError ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      Pruned.code shouldBe 4444
      Pruned.message shouldBe "pruned history unavailable"
    }

    // ── GraphQL ───────────────────────────────────────────────────────────────────────────────────────────────────────

    "GraphQL with a history cutoff" should s"answer block, by number and by hash, below it with errorCode 4444 in extensions ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      firstError(query("{ block(number: 2) { number } }")) shouldBe (
        "Exception while fetching data (/block) : pruned history unavailable",
        Some(4444),
        Some("DataFetchingException")
      )
      val hex: String = "0x" + com.chipprbots.ethereum.utils.Hex.toHexString(hashOf(2).toArray)
      firstError(query(s"""{ block(hash: "$hex") { number } }"""))._2 shouldBe Some(4444)
      val held: Json = query("{ block(number: 3) { number } }")
      held.hcursor.downField("errors").focus shouldBe None
      held.hcursor.downField("data").downField("block").downField("number").focus.exists(!_.isNull) shouldBe true

    it should s"refuse blocks(from, to) and logs from below it, whole, with 4444 ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      firstError(query("{ blocks(from: 1, to: 5) { number } }"))._2 shouldBe Some(4444)
      firstError(query("{ logs(filter: {fromBlock: 1, toBlock: 6}) { index } }")) shouldBe (
        "Exception while fetching data (/logs) : pruned history unavailable",
        Some(4444),
        Some("DataFetchingException")
      )
      query("{ logs(filter: {fromBlock: 3, toBlock: 6}) { index } }").hcursor
        .downField("data")
        .downField("logs")
        .as[List[Json]]
        .map(_.size) shouldBe Right(4)

    it should s"answer a transaction below it as null, as eth_getTransactionByHash ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      cutAt(3)
      val hex: String = "0x" + com.chipprbots.ethereum.utils.Hex.toHexString(txOf(2).hash.value.toArray)
      val body: Json = query(s"""{ transaction(hash: "$hex") { hash } }""")
      body.hcursor.downField("data").downField("transaction").focus shouldBe Some(Json.Null)

    "GraphQL errors" should s"carry their extensions: classification, errorCode and errorMessage ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(layout = pathLive):
      // hive 18 (wrongParams): both number and hash. go-ethereum leaves out extensions; Besu-style clients carry these.
      val (message, code, classification) =
        firstError(query(s"""{ block(number: 1, hash: "0x${"ab" * 32}") { number } }"""))
      message shouldBe "Exception while fetching data (/block) : Invalid params"
      code shouldBe Some(-32602)
      classification shouldBe Some("DataFetchingException")
      // a resolver error with no code still says what it is
      firstError(query("{ block(number: 99) { number } }"))._3 shouldBe Some("DataFetchingException")

    "GraphQL logs" should s"refuse a range longer than 1,024 blocks, never cut it short ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in (new Setup(blocks = 1030, layout = pathLive):
      val (message, code, _) = firstError(query("{ logs(filter: {fromBlock: 0, toBlock: 1030}) { index } }"))
      message shouldBe "Exception while fetching data (/logs) : exceed maximum block range 1024"
      code shouldBe Some(-32602)
      // 1,024 blocks are answered in full
      query("{ logs(filter: {fromBlock: 7, toBlock: 1030}) { index } }").hcursor
        .downField("data")
        .downField("logs")
        .as[List[Json]]
        .map(_.size) shouldBe Right(1024)
    )
