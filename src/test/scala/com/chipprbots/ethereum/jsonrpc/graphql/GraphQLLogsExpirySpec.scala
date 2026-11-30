package com.chipprbots.ethereum.jsonrpc.graphql

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import io.circe.Json
import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthFilterService
import com.chipprbots.ethereum.jsonrpc.EthInfoService
import com.chipprbots.ethereum.jsonrpc.EthTxService
import com.chipprbots.ethereum.jsonrpc.EthUserService
import com.chipprbots.ethereum.jsonrpc.FilterManager
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.BloomFilter as LedgerBloomFilter
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T299, PR1, GraphQL `logs` (C9 d7, conduit C5 and C10): a range that reaches the blocks not held yet is
  * refused up front with -32000's message, and a block of the range whose body or receipts are missing is an error, not
  * skipped or read as no logs. Before C9a the root `logs` skipped a block it could not read and `Block.logs` answered
  * `[]` for a block with no stored receipts.
  */
class GraphQLLogsExpirySpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic
  implicit private val ec: scala.concurrent.ExecutionContext = classicActorSystem.dispatcher

  class Setup(layout: Boolean) extends EphemOnLayout:
    def pathLive: Boolean = layout
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mining: TestMining = buildTestMining().withBlockGenerator(blockGenerator)
    override lazy val miningConfig = MiningConfigs.miningConfig
    override lazy val stxLedger: StxLedger = mock[StxLedger]

    private val pendingTxProbe = TestProbe()
    private val syncProbe = TestProbe()
    private val filterManager = testKit.spawn(Behaviors.ignore[FilterManager.Command])

    lazy val ctx: GraphQLContext = GraphQLContext(
      blockchain,
      blockchainReader,
      mining,
      storagesInstance.storages.evmCodeStorage,
      blockchainConfig,
      new EthBlocksService(blockchain, blockchainReader, mining, blockQueue),
      new EthTxService(
        blockchain,
        blockchainReader,
        mining,
        pendingTxProbe.ref.toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
        1.second,
        storagesInstance.storages.transactionMappingStorage,
        system.scheduler
      ),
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
    )
    lazy val service =
      new GraphQLService(ctx, maxQueryDepth = GraphQLSchema.MaxQueryDepth, executionTimeout = 10.seconds)

    /** Blocks 0..6, the last the best; each of 1..6 with one transaction and one log. */
    val headers: Vector[BlockHeader] =
      val fixture = Fixtures.Blocks.Block3125369
      val body = fixture.body.copy(transactionList = fixture.body.transactionList.take(1))
      val logs = Seq(TxLogEntry(Address("0x4567"), Nil, ByteString("x")))
      val bloom = BloomFilter(LedgerBloomFilter.create(logs))
      val receipt = LegacyReceipt.withHashOutcome(ByteString(), 0, bloom, logs)
      val genesis =
        fixture.header.copy(number = BlockNumber(0), parentHash = BlockHash.Zero, logsBloom = BloomFilter.Empty)
      blockchainWriter.save(
        Block(genesis, body.copy(transactionList = Nil)),
        Nil,
        ChainWeight.totalDifficultyOnly(1),
        saveAsBestBlock = true
      )
      (1 to 6).foldLeft(Vector(genesis)) { (chain, n) =>
        val header = fixture.header.copy(number = BlockNumber(n), parentHash = chain.last.hash, logsBloom = bloom)
        blockchainWriter.save(Block(header, body), Seq(receipt), ChainWeight.totalDifficultyOnly(n + 1), true)
        chain :+ header
      }

    def handedOffAt(pivot: BigInt): Unit =
      val appState = storagesInstance.storages.appStateStorage
      appState.putSnapSyncPivotBlock(pivot).and(appState.snapSyncDone()).commit()
      appState.historyRange.refresh()

    /** The body, with the HTTP status geth gives it: 400 when the result carries errors, 200 otherwise. */
    def query(q: String): Json =
      val (status, body) = service.execute(q, None, None).unsafeRunSync()
      val hasErrors = body.hcursor.downField("errors").as[List[Json]].toOption.exists(_.nonEmpty)
      status shouldBe (if hasErrors then 400 else 200)
      body

    def errorMessages(body: Json): List[String] =
      body.hcursor
        .downField("errors")
        .as[List[Json]]
        .toOption
        .getOrElse(Nil)
        .flatMap(_.hcursor.downField("message").as[String].toOption)

    /** The query is answered with one error, -32000's "block body not found", and no data; the code is the error's
      * `extensions.errorCode`, which `GraphQLService` renders since spec 018 C9a PR3 (Cd-C10).
      */
    def refusedWithBodyNotFound(q: String): Unit =
      val body = query(q)
      withClue(body.noSpaces) {
        errorMessages(body) shouldBe List("Exception while fetching data (/" + fieldOf(q) + ") : block body not found")
        val extensions = body.hcursor.downField("errors").downArray.downField("extensions")
        extensions.downField("errorCode").as[Int] shouldBe Right(-32000)
        extensions.downField("errorMessage").as[String] shouldBe Right("block body not found")
        extensions.downField("classification").as[String] shouldBe Right("DataFetchingException")
      }

    private def fieldOf(q: String): String = if q.contains("block(") then "block/logs" else "logs"

    def logCount(body: Json, path: String*): Int =
      path
        .foldLeft(body.hcursor.downField("data"))((c, f) => c.downField(f))
        .as[List[Json]]
        .toOption
        .map(_.size)
        .getOrElse(-1)

  for pathLive <- EphemOnLayout.Both do
    behavior of "GraphQL logs"

    it should s"refuse a range that reaches the gap, up front, with block body not found ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      handedOffAt(3) // L = 4
      refusedWithBodyNotFound("{ logs(filter: {fromBlock: 1, toBlock: 6}) { index } }")

    it should s"answer a range from L in full ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      handedOffAt(3)
      logCount(query("{ logs(filter: {fromBlock: 4, toBlock: 6}) { index } }"), "logs") shouldBe 3

    it should s"answer every log of a node that holds everything (none: unchanged) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      logCount(query("{ logs(filter: {fromBlock: 0, toBlock: 6}) { index } }"), "logs") shouldBe 6

    it should s"refuse a range with a block above L whose body is missing, not skip the block ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      blockchainWriter.removeBlockBody(headers(3).hash).commit() // staging answered 5 logs
      refusedWithBodyNotFound("{ logs(filter: {fromBlock: 1, toBlock: 6}) { index } }")

    it should s"refuse a range with a block above L whose receipts are missing, not read it as no logs ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      storagesInstance.storages.receiptStorage.remove(headers(3).hash.value).commit() // staging answered 5 logs
      refusedWithBodyNotFound("{ logs(filter: {fromBlock: 1, toBlock: 6}) { index } }")

    behavior of "GraphQL Block.logs"

    it should s"be an error for a block with transactions and no stored receipts, not [] ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new Setup(pathLive):
      storagesInstance.storages.receiptStorage.remove(headers(3).hash.value).commit()
      refusedWithBodyNotFound("{ block(number: 3) { logs(filter: {}) { index } } }")

    it should s"answer a held block's logs ${EphemOnLayout.name(pathLive)}" taggedAs (UnitTest, RPCTest) in new Setup(
      pathLive
    ):
      logCount(query("{ block(number: 3) { logs(filter: {}) { index } } }"), "block", "logs") shouldBe 1
