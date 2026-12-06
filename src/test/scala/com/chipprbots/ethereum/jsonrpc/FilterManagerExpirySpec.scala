package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthFilterService.*
import com.chipprbots.ethereum.jsonrpc.FilterManager.FilterChanges
import com.chipprbots.ethereum.jsonrpc.FilterManager.FilterLogs
import com.chipprbots.ethereum.jsonrpc.FilterManager.LogFilterLogs
import com.chipprbots.ethereum.jsonrpc.FilterManager.LogsReply
import com.chipprbots.ethereum.jsonrpc.FilterManager.LogsUnavailable
import com.chipprbots.ethereum.jsonrpc.FilterManager.NewFilterResponse
import com.chipprbots.ethereum.jsonrpc.FilterManager.NewLogFilterReply
import com.chipprbots.ethereum.jsonrpc.TraceService.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.BloomFilter as LedgerBloomFilter
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.ledger.TxResult
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.FilterConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** Spec 018 T299, PR1, the gap cases (C9 d7; conduit C3 to C7): the range methods check their range up front against
  * the held range and refuse one that reaches the blocks not held yet with -32000 "block body not found", whatever the
  * filter; a block of the range that is missing above that is an error too. Before C9a each of them answered short:
  * `FilterManager` stopped at the first block with no receipts and skipped a block with no body, and `trace_filter`
  * skipped a block it could not read.
  */
class FilterManagerExpirySpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicSystem: ActorSystem = system.toClassic

  private val Gap = JsonRpcError.BlockBodyNotFound

  /** Blocks 0..6, the last the best; each of 1..6 with one transaction and one log of [[logger]]. */
  class Chain(layout: Boolean) extends EphemOnLayout:
    def pathLive: Boolean = layout
    val logger: Address = Address("0x4567")
    val headers: Vector[BlockHeader] =
      val fixture = Fixtures.Blocks.Block3125369
      val body = fixture.body.copy(transactionList = fixture.body.transactionList.take(1))
      val logs = Seq(TxLogEntry(logger, Nil, ByteString("x")))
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
        blockchainWriter.save(
          Block(header, body),
          Seq(receipt),
          ChainWeight.totalDifficultyOnly(n + 1),
          saveAsBestBlock = true
        )
        chain :+ header
      }

    def dropBody(n: Int): Unit = blockchainWriter.removeBlockBody(headers(n).hash).commit()
    def dropReceipts(n: Int): Unit = storagesInstance.storages.receiptStorage.remove(headers(n).hash.value).commit()

    /** A SNAP hand-off at `pivot` with no backfill: the node holds from `pivot + 1` (spec 018 C9 d6). */
    def handedOffAt(pivot: BigInt): Unit =
      val appState = storagesInstance.storages.appStateStorage
      appState.putSnapSyncPivotBlock(pivot).and(appState.snapSyncDone()).commit()
      appState.historyRange.refresh()

    /** The history cutoff at block `n`, as the start-up check records it (spec 018 C9a PR3). */
    def cutAt(n: Int): Unit =
      val appState = storagesInstance.storages.appStateStorage
      appState
        .recordHistoryCutoff(com.chipprbots.ethereum.db.storage.history.HistoryCutoff(n, headers(n).hash.value))
        .commit()
      appState.historyRange.refresh()

  class FilterSetup(layout: Boolean) extends Chain(layout):
    val held = new AtomicReference[HistoryRange](HistoryRange.Full)
    val filterConfig: FilterConfig = new FilterConfig:
      override val filterTimeout: FiniteDuration = 1.minute
      override val filterManagerQueryTimeout: FiniteDuration = 3.seconds
    val txPoolConfig: TxPoolConfig = new TxPoolConfig:
      override val txPoolSize: Int = 30
      override val pendingTxManagerQueryTimeout: FiniteDuration = 3.seconds
      override val transactionTimeout: FiniteDuration = 3.seconds
      override val getTransactionFromPoolTimeout: FiniteDuration = 3.seconds
    val filterManager: ActorRef[FilterManager.Command] = testKit.spawn(
      FilterManager(
        blockchainReader,
        PendingSource.Unavailable,
        mock[KeyStore],
        createTestProbe[PendingTransactionsManager.Command]().ref,
        filterConfig,
        txPoolConfig,
        () => held.get()
      )
    )
    lazy val ethFilterService = new EthFilterService(filterManager, filterConfig, blockchainReader)

    def getLogs(from: BigInt, to: BigInt, address: Option[Seq[Address]] = None): LogsReply =
      val probe = createTestProbe[LogsReply]()
      filterManager ! FilterManager.GetLogs(
        Some(BlockParam.WithNumber(from)),
        Some(BlockParam.WithNumber(to)),
        address,
        Nil,
        probe.ref
      )
      probe.receiveMessage()

    def newFilter(from: BigInt, to: BlockParam): BigInt =
      val probe = createTestProbe[NewLogFilterReply]()
      filterManager ! FilterManager.NewLogFilter(Some(BlockParam.WithNumber(from)), Some(to), None, Nil, probe.ref)
      probe.receiveMessage() match
        case NewFilterResponse(id) => id
        case other                 => fail(s"expected a filter to be created, got $other")

    def filterLogs(id: BigInt): FilterLogs =
      val probe = createTestProbe[FilterLogs]()
      filterManager ! FilterManager.GetFilterLogs(id, probe.ref)
      probe.receiveMessage()

  for pathLive <- EphemOnLayout.Both do
    behavior of "eth_getLogs over a range that reaches the gap"

    it should s"be refused whole, up front, with -32000 block body not found ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      getLogs(1, 6) shouldBe LogsUnavailable(Gap)

    it should s"be refused whatever the filter, also one whose bloom matches no block of the range ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      getLogs(1, 6, address = Some(Seq(Address("0x9999")))) shouldBe LogsUnavailable(Gap)

    it should s"answer a range that starts at L in full ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      getLogs(4, 6) match
        case LogFilterLogs(logs) => logs.map(_.blockNumber) shouldBe Seq(BigInt(4), BigInt(5), BigInt(6))
        case other               => fail(s"expected the logs of 4..6, got $other")

    it should s"answer every log of the chain with none (a node that holds everything: unchanged) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      getLogs(0, 6) match
        case LogFilterLogs(logs) => logs.map(_.blockNumber) shouldBe (1 to 6).map(BigInt(_))
        case other               => fail(s"expected all six logs, got $other")

    behavior of "a hole above L in a log range"

    it should s"refuse the range when a block's receipts are missing, not stop short there ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      dropReceipts(3) // staging answered the logs of 1 and 2 only
      getLogs(1, 6) shouldBe LogsUnavailable(Gap)

    it should s"refuse the range when a block's body is missing, not skip the block ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      dropBody(3) // staging answered the logs of 1, 2, 4, 5 and 6
      getLogs(1, 6) shouldBe LogsUnavailable(Gap)

    behavior of "eth_newFilter and eth_getFilterLogs over the gap"

    it should s"create the filter (not refused at creation, conduit C3), then refuse its logs ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      val id: BigInt = newFilter(1, BlockParam.Latest)
      filterLogs(id) shouldBe LogsUnavailable(Gap)

    it should s"answer a filter whose range names blocks not mined yet up to the head, not as a hole ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      val id: BigInt = newFilter(1, BlockParam.WithNumber(100))
      filterLogs(id) match
        case LogFilterLogs(logs) => logs.size shouldBe 6
        case other               => fail(s"expected six logs, got $other")

    it should s"refuse eth_getFilterChanges over a hole ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      val id: BigInt = newFilter(1, BlockParam.Latest) // its changes are read from the best block at creation, 6
      // the head moves to 8 with block 7's receipts missing
      val fixture = Fixtures.Blocks.Block3125369
      val h7: BlockHeader =
        fixture.header.copy(number = BlockNumber(7), parentHash = headers(6).hash, logsBloom = headers(6).logsBloom)
      val h8: BlockHeader =
        fixture.header.copy(number = BlockNumber(8), parentHash = h7.hash, logsBloom = headers(6).logsBloom)
      val body: BlockBody = fixture.body.copy(transactionList = fixture.body.transactionList.take(1))
      blockchainWriter.save(Block(h7, body), Nil, ChainWeight.totalDifficultyOnly(8), saveAsBestBlock = true)
      storagesInstance.storages.receiptStorage.remove(h7.hash.value).commit()
      blockchainWriter.save(Block(h8, body), Nil, ChainWeight.totalDifficultyOnly(9), saveAsBestBlock = true)
      val probe: TestProbe[FilterChanges] = createTestProbe[FilterChanges]()
      filterManager ! FilterManager.GetFilterChanges(id, probe.ref)
      probe.receiveMessage() shouldBe LogsUnavailable(Gap)

    behavior of "EthFilterService"

    it should s"answer eth_getLogs over the gap with -32000 ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      ethFilterService
        .getLogs(GetLogsRequest(Filter(Some(BlockParam.WithNumber(1)), Some(BlockParam.WithNumber(6)), None, Nil)))
        .unsafeRunSync() shouldBe Left(Gap)

    it should s"answer eth_getFilterLogs over the gap with -32000 ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 0, lowestHeld = 4))
      val id: BigInt = newFilter(1, BlockParam.Latest)
      ethFilterService.getFilterLogs(GetFilterLogsRequest(id)).unsafeRunSync() shouldBe Left(Gap)

    it should s"resolve a blockHash filter by its header, so a block whose body is missing is no empty answer (C4) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      dropBody(3) // staging resolved the hash through the body and answered []
      val req: GetLogsRequest = GetLogsRequest(Filter(None, None, None, Nil, blockHash = Some(headers(3).hash.value)))
      ethFilterService.getLogs(req).unsafeRunSync() shouldBe Left(Gap)

    it should s"answer a blockHash filter of a held block with its logs ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      val req: GetLogsRequest = GetLogsRequest(Filter(None, None, None, Nil, blockHash = Some(headers(3).hash.value)))
      ethFilterService.getLogs(req).unsafeRunSync().map(_.filterLogs.logs.map(_.blockNumber)) shouldBe Right(
        Seq(BigInt(3))
      )

    behavior of "the range methods below the history cutoff (T299, PR3)"

    val Pruned = JsonRpcError.PrunedHistory

    it should s"refuse eth_getLogs from below the cutoff whole with 4444, not clipped, also a range that ends below it ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 3, lowestHeld = 3))
      getLogs(1, 6) shouldBe LogsUnavailable(Pruned)
      getLogs(1, 2) shouldBe LogsUnavailable(Pruned)
      getLogs(3, 6) match
        case LogFilterLogs(logs) => logs.map(_.blockNumber).distinct shouldBe Seq(3, 4, 5, 6).map(BigInt(_))
        case other               => fail(s"not answered: $other")

    it should s"create a filter from below the cutoff (not refused at creation), then refuse its logs with 4444 ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 3, lowestHeld = 3))
      val id: BigInt = newFilter(1, BlockParam.Latest)
      filterLogs(id) shouldBe LogsUnavailable(Pruned)
      ethFilterService.getFilterLogs(GetFilterLogsRequest(id)).unsafeRunSync() shouldBe Left(Pruned)

    it should s"refuse a blockHash filter below the cutoff, by its header, with 4444 ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in (new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 3, lowestHeld = 3))
      val req: GetLogsRequest = GetLogsRequest(Filter(None, None, None, Nil, blockHash = Some(headers(2).hash.value)))
      ethFilterService.getLogs(req).unsafeRunSync() shouldBe Left(Pruned)
    )

    it should s"resolve earliest to the cutoff ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new FilterSetup(pathLive):
      held.set(HistoryRange(cutoff = 3, lowestHeld = 3))
      val probe: TestProbe[LogsReply] = createTestProbe[LogsReply]()
      filterManager ! FilterManager.GetLogs(
        Some(BlockParam.Earliest),
        Some(BlockParam.WithNumber(6)),
        None,
        Nil,
        probe.ref
      )
      probe.receiveMessage() match
        case LogFilterLogs(logs) => logs.map(_.blockNumber).min shouldBe BigInt(3)
        case other               => fail(s"not answered: $other")

    it should s"refuse trace_filter from below the cutoff, resolved by header, with 4444, tracing nothing ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new TraceSetup(pathLive):
      cutAt(3)
      ledger.advanceWorldToTx.expects(*, *, *, *).never()
      traceFilter(BlockParam.WithNumber(1), BlockParam.WithNumber(6)) shouldBe Left(Pruned)

    class TraceSetup(layout: Boolean) extends Chain(layout):
      val ledger: StxLedger = mock[StxLedger]
      lazy val traceService: TraceService =
        new TraceService(blockchain, blockchainReader, mining, ledger, mock[TransactionMappingStorage])

      def ledgerTraces(): Unit =
        ledger.advanceWorldToTx
          .expects(*, *, *, *)
          .anyNumberOfTimes()
          .returning(null.asInstanceOf[InMemoryWorldStateProxy])
        ledger.replayTransaction.expects(*, *, *, *).anyNumberOfTimes().returning(null.asInstanceOf[TxResult])

      def traceFilter(from: BlockParam, to: BlockParam): Either[JsonRpcError, TraceFilterResponse] =
        traceService.traceFilter(TraceFilterRequest(from, to)).unsafeRunSync()

    behavior of "trace_filter"

    it should s"refuse a range that reaches the gap whole and up front, tracing nothing ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new TraceSetup(pathLive):
      handedOffAt(3) // L = 4
      ledger.advanceWorldToTx.expects(*, *, *, *).never()
      traceFilter(BlockParam.WithNumber(1), BlockParam.WithNumber(6)) shouldBe Left(Gap)

    it should s"resolve an end whose body is missing by its header: -32000, not -32602 (C7) ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new TraceSetup(pathLive):
      handedOffAt(3)
      dropBody(2) // in the gap; staging answered -32602 InvalidParams for the body-less end
      traceFilter(BlockParam.WithNumber(2), BlockParam.WithNumber(6)) shouldBe Left(Gap)

    it should s"refuse a range with a missing block above L, not skip it ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new TraceSetup(pathLive):
      ledgerTraces()
      dropBody(3) // staging traced 1, 2, 4, 5 and 6 and answered as if 3 had no transactions
      traceFilter(BlockParam.WithNumber(1), BlockParam.WithNumber(6)) shouldBe Left(Gap)

    it should s"trace a held range in full ${EphemOnLayout.name(pathLive)}" taggedAs (
      UnitTest,
      RPCTest
    ) in new TraceSetup(pathLive):
      ledgerTraces()
      traceFilter(BlockParam.WithNumber(1), BlockParam.WithNumber(6)).isRight shouldBe true
