package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicBoolean

import org.apache.pekko.actor.Cancellable
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.util.Random

import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransaction
import com.chipprbots.ethereum.utils.FilterConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

object FilterManager:

  // ── Commands ────────────────────────────────────────────────────────────────

  sealed trait Command
  case class NewLogFilter(
      fromBlock: Option[BlockParam],
      toBlock: Option[BlockParam],
      address: Option[Seq[Address]],
      topics: Seq[Seq[ByteString]],
      replyTo: ActorRef[NewLogFilterReply]
  ) extends Command
  case class NewBlockFilter(replyTo: ActorRef[NewFilterResponse]) extends Command
  case class NewPendingTransactionFilter(replyTo: ActorRef[NewFilterResponse]) extends Command
  case class UninstallFilter(id: BigInt, replyTo: ActorRef[UninstallFilterResponse.type]) extends Command

  /** `gone` on the three commands that read blocks is set by an asker that stops waiting, and ends its scan. */
  case class GetFilterLogs(id: BigInt, replyTo: ActorRef[FilterLogs], gone: AtomicBoolean = new AtomicBoolean())
      extends Command
  case class GetFilterChanges(id: BigInt, replyTo: ActorRef[FilterChanges], gone: AtomicBoolean = new AtomicBoolean())
      extends Command
  case class GetLogs(
      fromBlock: Option[BlockParam],
      toBlock: Option[BlockParam],
      address: Option[Seq[Address]],
      topics: Seq[Seq[ByteString]],
      replyTo: ActorRef[LogsReply],
      gone: AtomicBoolean = new AtomicBoolean()
  ) extends Command
  private case class FilterTimeout(id: BigInt) extends Command
  // what a scan beside the actor found, to be dealt with on the actor's own thread
  private case class Scanned(deliver: () => Unit) extends Command

  // ── Filter model ────────────────────────────────────────────────────────────

  sealed trait Filter:
    def id: BigInt
  case class LogFilter(
      override val id: BigInt,
      fromBlock: Option[BlockParam],
      toBlock: Option[BlockParam],
      address: Option[Seq[Address]],
      topics: Seq[Seq[ByteString]]
  ) extends Filter
  case class BlockFilter(override val id: BigInt) extends Filter
  case class PendingTransactionFilter(override val id: BigInt) extends Filter

  // ── Responses ───────────────────────────────────────────────────────────────

  /** What `NewLogFilter` is answered with: the filter's id, or why the filter cannot be installed. */
  sealed trait NewLogFilterReply
  case class NewFilterResponse(id: BigInt) extends NewLogFilterReply

  /** A log filter whose range is refused when it is created, as go-ethereum's `SubscribeLogs` refuses it to
    * `eth_newFilter` (B-653): a range that names `pending` where this node serves no pending logs, or `pending` as the
    * start of a range that does not end there.
    */
  case class NewLogFilterRefused(error: JsonRpcError) extends NewLogFilterReply
  case object UninstallFilterResponse

  case class TxLog(
      logIndex: BigInt,
      transactionIndex: BigInt,
      transactionHash: ByteString,
      blockHash: ByteString,
      blockNumber: BigInt,
      address: Address,
      data: ByteString,
      topics: Seq[ByteString],
      blockTimestamp: Option[BigInt] = None
  )

  /** What `GetFilterChanges` is answered with: the changes ([[FilterChangesFound]]), or [[LogsUnavailable]]. */
  sealed trait FilterChanges
  sealed trait FilterChangesFound extends FilterChanges
  case class LogFilterChanges(logs: Seq[TxLog]) extends FilterChangesFound
  case class BlockFilterChanges(blockHashes: Seq[ByteString]) extends FilterChangesFound
  case class PendingTransactionFilterChanges(txHashes: Seq[ByteString]) extends FilterChangesFound

  /** What `GetFilterLogs` is answered with: the logs ([[FilterLogsFound]]), or [[LogsUnavailable]]. */
  sealed trait FilterLogs
  sealed trait FilterLogsFound extends FilterLogs
  case class LogFilterLogs(logs: Seq[TxLog]) extends FilterLogsFound with LogsReply
  case class BlockFilterLogs(blockHashes: Seq[ByteString]) extends FilterLogsFound
  case class PendingTransactionFilterLogs(txHashes: Seq[ByteString]) extends FilterLogsFound

  /** What `GetLogs` is answered with: the logs, or why they cannot be answered whole. */
  sealed trait LogsReply

  /** The logs of a log filter's range cannot be answered whole: a block of it is not held (spec 018 C9 d7), or the
    * range names `pending` where it may not (B-653, [[logSpan]]). Answered instead of a short list, to `eth_getLogs`,
    * `eth_getFilterLogs` and `eth_getFilterChanges` alike.
    */
  case class LogsUnavailable(error: JsonRpcError) extends FilterLogs with FilterChanges with LogsReply

  // ── Pending in a log range (B-653) ──────────────────────────────────────────

  /** A node that serves no pending logs is asked for them: go-ethereum >= 1.14 (`errPendingLogsUnsupported`, in
    * `eth_getLogs`, `eth_newFilter` and the logs subscription alike). Its code is -32602 from v1.17
    * (`invalidParamsErr`) and -32000 before.
    */
  val PendingLogsUnsupported: JsonRpcError = JsonRpcError.InvalidParams("pending logs are not supported")

  /** A range that starts at `pending` and does not end there, on a PoW (ETC) node: core-geth's `errInvalidBlockRange`
    * (`Filter.Logs`, `SubscribeLogs`), with its words and its code, a plain error, -32000 (the user's decision: ETC
    * answers as core-geth does; ETH, which has no pending logs, answers [[PendingLogsUnsupported]] as go-ethereum).
    */
  val InvalidBlockRange: JsonRpcError = JsonRpcError.LogicError("invalid block range params")

  /** What of the chain a log filter's range reaches (core-geth `Filter.Logs`). */
  private[jsonrpc] enum LogSpan:
    /** Blocks only: no end of the range is `pending`. */
    case Mined

    /** `from` .. `pending`: the blocks up to the head, and the logs of the pending block after them. */
    case MinedAndPending

    /** `pending` .. `pending`: the logs of the pending block, and no block's. */
    case PendingOnly

  /** What `fromBlock` .. `toBlock` reaches, or why it is refused. Decided by what the node's pending block source is,
    * and not by the chain:
    *   - a source that serves work (the proof-of-work miner's, core-geth's `miner.PendingBlockAndReceipts`) serves
    *     pending logs: `pending`..`pending` is the pending block's logs alone, `from`..`pending` is the blocks to the
    *     head and then those, and `pending` as the start of any other range is [[InvalidBlockRange]];
    *   - any other (the Engine API's, go-ethereum >= 1.14) serves none: `pending` at either end is
    *     [[PendingLogsUnsupported]].
    *
    * `pendingLogsServed` is read only when the range names `pending`.
    */
  private[jsonrpc] def logSpan(
      fromBlock: Option[BlockParam],
      toBlock: Option[BlockParam],
      pendingLogsServed: => Boolean
  ): Either[JsonRpcError, LogSpan] =
    val fromPending = fromBlock.contains(BlockParam.Pending)
    val toPending = toBlock.contains(BlockParam.Pending)
    if !fromPending && !toPending then Right(LogSpan.Mined)
    else if !pendingLogsServed then Left(PendingLogsUnsupported)
    else if !fromPending then Right(LogSpan.MinedAndPending)
    else if toPending then Right(LogSpan.PendingOnly)
    else Left(InvalidBlockRange)

  /** A pending log as a filter has been handed it: by what it says and the transaction it is of, and not where the
    * pending block put it, which moves when the block is built again.
    */
  private type PendingLogKey = (ByteString, Address, Seq[ByteString], ByteString)

  private def pendingLogKey(log: TxLog): PendingLogKey = (log.transactionHash, log.address, log.topics, log.data)

  /** What a log request reads: blocks `from` .. `to` (none when `from > to`), then `pending`. */
  final private case class LogRange(from: BigInt, to: BigInt, pending: Seq[TxLog])

  // ── Behavior ────────────────────────────────────────────────────────────────

  def apply(
      blockchainReader: BlockchainReader,
      // the pending block's logs, as it stands (`peek`: the actor never waits for a build); B-624. Whether pending logs
      // are served at all is the source's to say (`servesWork`: core-geth's miner serves them, go-ethereum >= 1.14 does
      // not); B-653
      pendingSource: PendingSource,
      keyStore: KeyStore,
      pendingTransactionsManager: ActorRef[PendingTransactionsManager.Command],
      filterConfig: FilterConfig,
      txPoolConfig: TxPoolConfig,
      // the node's held range of history, read per request (spec 018 C9 d7)
      historyRange: () => HistoryRange
  ): Behavior[Command] =
    // made here and not in `setup`, which runs again when the actor restarts: the scans the old actor started still run
    val scans = new LogScans(
      blockchainReader,
      filterConfig.maxConcurrentLogScans,
      new LogMemory(filterConfig.logScanMemory)
    )
    behavior(blockchainReader, pendingSource, keyStore, pendingTransactionsManager, filterConfig, txPoolConfig)(
      historyRange,
      scans
    )

  private def behavior(
      blockchainReader: BlockchainReader,
      pendingSource: PendingSource,
      keyStore: KeyStore,
      pendingTransactionsManager: ActorRef[PendingTransactionsManager.Command],
      filterConfig: FilterConfig,
      txPoolConfig: TxPoolConfig
  )(historyRange: () => HistoryRange, scans: LogScans): Behavior[Command] = Behaviors.setup { ctx =>
    given ec: ExecutionContext = ctx.executionContext
    given ioRuntime: IORuntime = IORuntime.global
    given timeout: Timeout = Timeout(txPoolConfig.pendingTxManagerQueryTimeout)
    given scheduler: org.apache.pekko.actor.typed.Scheduler = ctx.system.scheduler

    val maxBlockHashesChanges = 256

    var filters: Map[BigInt, Filter] = Map.empty
    var lastCheckBlocks: Map[BigInt, BigInt] = Map.empty
    var lastCheckTimestamps: Map[BigInt, Long] = Map.empty
    var filterTimeouts: Map[BigInt, Cancellable] = Map.empty
    // the pending logs each log filter has been handed by `eth_getFilterChanges` (B-653): core-geth sends a pending log
    // once, when its transaction is added, and a poll that finds the same pending block must not hand them out again
    var handedPendingLogs: Map[BigInt, Set[PendingLogKey]] = Map.empty
    // the log filters whose `eth_getFilterChanges` is being searched for, each with that poll's `gone`: one at a time
    var polling: Map[BigInt, AtomicBoolean] = Map.empty

    def generateId(): BigInt = BigInt(Random.nextLong()).abs

    // `from` is where the bookmark stood when the request that ends now was taken. Another request answered since may
    // have moved it, and it does not go back then: those blocks were handed out already
    def moveBookmark(id: BigInt, from: BigInt, to: BigInt): Unit =
      val current = lastCheckBlocks.getOrElse(id, from)
      lastCheckBlocks += (id -> (if current == from then to else current.max(to)))

    def resetTimeout(id: BigInt): Unit =
      filterTimeouts.get(id).foreach(_.cancel())
      filterTimeouts += (id -> ctx.scheduleOnce(filterConfig.filterTimeout, ctx.self, FilterTimeout(id)))

    def addFilterAndSendResponse(filter: Filter, replyTo: ActorRef[NewFilterResponse]): Unit =
      filters += (filter.id -> filter)
      lastCheckBlocks += (filter.id -> blockchainReader.getBestBlockNumber)
      lastCheckTimestamps += (filter.id -> System.currentTimeMillis())
      resetTimeout(filter.id)
      replyTo ! NewFilterResponse(filter.id)

    def doUninstallFilter(id: BigInt, replyTo: ActorRef[UninstallFilterResponse.type]): Unit =
      filters -= id
      lastCheckBlocks -= id
      lastCheckTimestamps -= id
      handedPendingLogs -= id
      polling -= id
      filterTimeouts.get(id).foreach(_.cancel())
      filterTimeouts -= id
      replyTo ! UninstallFilterResponse

    def resolveBlockNumber(blockParam: BlockParam, bestBlockNumber: BigInt): BigInt =
      blockParam match
        case BlockParam.WithNumber(blockNumber) => blockNumber
        case BlockParam.WithHash(hash, _) =>
          blockchainReader.getBlockHeaderByHash(BlockHash(hash)).map(_.number.value).getOrElse(bestBlockNumber)
        case BlockParam.Earliest  => historyRange().cutoff // spec 018 C9 d7 (Cd-C9): the first block kept
        case BlockParam.Latest    => bestBlockNumber
        case BlockParam.Safe      => bestBlockNumber
        case BlockParam.Finalized => bestBlockNumber
        case BlockParam.Pending   => bestBlockNumber

    /** The blocks of `filter`'s range, fixed when it is asked for, or why it cannot be answered whole (spec 018 C9 d7,
      * conduit C5 and C6). The range is checked up front against the held range: one that reaches the blocks not held
      * yet is refused whole, whatever the filter, before any block is read. The range ends at the best block: above it
      * the chain has no block yet, which is no hole (a filter may name a block not mined). A `pending` end of the range
      * is the best block here; the pending block's own logs are [[pendingLogsOf]].
      */
    def minedRange(
        filter: LogFilter,
        startingBlockNumber: Option[BigInt],
        bestBlockNumber: BigInt
    ): Either[JsonRpcError, LogRange] =
      val from =
        startingBlockNumber.getOrElse(
          resolveBlockNumber(filter.fromBlock.getOrElse(BlockParam.Latest), bestBlockNumber)
        )
      val to =
        resolveBlockNumber(filter.toBlock.getOrElse(BlockParam.Latest), bestBlockNumber).min(bestBlockNumber)
      HistoryGate.checkRange(historyRange(), from, to).map(_ => LogRange(from, to, Nil))

    /** The matching logs of the pending block, as ResolveBlock has it (B-624): the one built on the head now. The
      * source keeps it only while the head and its generation are those it was built on, which is what a block a miner
      * threw away for a move of the head, or built on a head that has moved since, was not (spec 018 B-293, forge).
      * With none, no logs of it. Core-geth's `Filter.pendingLogs`.
      */
    def pendingLogsOf(filter: LogFilter): Seq[TxLog] =
      pendingSource.peek().fold(Nil: Seq[TxLog]) { p =>
        val found = Vector.newBuilder[TxLog]
        LogScans.appendLogs(filter, p.block, p.receipts, found)
        found.result()
      }

    def spanOf(filter: LogFilter): Either[JsonRpcError, LogSpan] =
      logSpan(filter.fromBlock, filter.toBlock, pendingSource.servesWork)

    val noBlocks = LogRange(1, 0, Nil)

    /** What `eth_getLogs` and `eth_getFilterLogs` read, or why they cannot be answered (B-653, core-geth
      * `Filter.Logs`): the blocks', the pending block's, or both, by [[logSpan]]. `max-block-range` limits the blocks,
      * as go-ethereum's `--rpc.rangelimit` does (`end - begin > limit`, eth/filters/filter.go).
      */
    def queryRange(filter: LogFilter): Either[JsonRpcError, LogRange] =
      def limited: Either[JsonRpcError, LogRange] =
        minedRange(filter, None, blockchainReader.getBestBlockNumber).flatMap { range =>
          val limit = filterConfig.maxBlockRange
          if limit > 0 && range.to - range.from > limit then Left(JsonRpcError.BlockRangeTooLong(limit))
          else Right(range)
        }
      spanOf(filter).flatMap {
        case LogSpan.Mined           => limited
        case LogSpan.PendingOnly     => Right(noBlocks.copy(pending = pendingLogsOf(filter)))
        case LogSpan.MinedAndPending => limited.map(_.copy(pending = pendingLogsOf(filter)))
      }

    /** Hands `done` the logs of `range`, on the actor's thread: at once where it has no block to read, else when
      * [[LogScans]] has read them.
      */
    def search(filter: LogFilter, range: LogRange, maxLogs: Int, gone: AtomicBoolean)(
        done: Either[JsonRpcError, Seq[TxLog]] => Unit
    ): Unit =
      if range.from > range.to then
        val logs = range.pending
        done(if maxLogs > 0 && logs.size > maxLogs then Left(JsonRpcError.TooManyLogs(maxLogs)) else Right(logs))
      else
        val self = ctx.self
        val timeUp = IO.sleep(LogScans.deadlineWithin(filterConfig.filterManagerQueryTimeout))
        scans
          .run(filter, range.from, range.to, range.pending, maxLogs, gone, timeUp)
          .flatMap(result => IO(self ! Scanned(() => done(result))))
          .unsafeRunAndForget()

    /** What `eth_getFilterChanges` answers a log filter with: the logs of the blocks since its bookmark, and the
      * pending block's logs that the filter has not been handed (core-geth sends each pending log once, as its
      * transaction is added). No limit of `filter.max-*` applies.
      *
      * The bookmark and the handed pending logs move only when the answer is handed to a caller who still waits: a poll
      * that fails, times out or is cancelled leaves them, and the next poll reads the same logs. Only below the history
      * cutoff does a failed poll move on, as those blocks never come back. One poll of a filter is searched for at a
      * time: another that arrives meanwhile is answered with no changes, so that no log is handed out twice. A poll
      * whose caller is gone holds no such place.
      */
    def logChanges(
        id: BigInt,
        filter: LogFilter,
        gone: AtomicBoolean,
        replyTo: ActorRef[FilterChanges]
    ): Unit =
      val bestBlockNumber = blockchainReader.getBestBlockNumber
      val bookmark = lastCheckBlocks.getOrElse(id, bestBlockNumber)
      var keys: Option[Set[PendingLogKey]] = None
      val range = spanOf(filter).flatMap { span =>
        val mined =
          if span == LogSpan.PendingOnly then Right(noBlocks)
          else minedRange(filter, Some(bookmark + 1), bestBlockNumber)
        mined.map { blocks =>
          if span == LogSpan.Mined then blocks
          else
            val current: Seq[TxLog] = pendingLogsOf(filter)
            val currentKeys: Seq[PendingLogKey] = current.map(pendingLogKey)
            val handed: Set[PendingLogKey] = handedPendingLogs.getOrElse(id, Set.empty)
            keys = Some(currentKeys.toSet[PendingLogKey])
            blocks.copy(pending = current.zip(currentKeys).collect {
              case (log, key) if !handed.contains(key) => log
            })
        }
      }

      def finish(result: Either[JsonRpcError, Seq[TxLog]]): Unit =
        // not the place of a later poll that took this abandoned one's
        if polling.get(id).exists(_ eq gone) then polling -= id
        val handedOver = result match
          case Right(_)    => !gone.get
          case Left(error) => error == JsonRpcError.PrunedHistory
        if handedOver && filters.contains(id) then
          moveBookmark(id, bookmark, bestBlockNumber)
          keys.foreach(handed => handedPendingLogs += (id -> handed))
        replyTo ! result.fold(LogsUnavailable(_), LogFilterChanges(_))

      range match
        case Left(error) => finish(Left(error))
        case Right(r) =>
          polling += (id -> gone)
          search(filter, r, 0, gone)(finish)

    def getBlockHashesAfter(blockNumber: BigInt): Seq[ByteString] =
      val bestBlock = blockchainReader.getBestBlockNumber

      @tailrec
      def recur(currentBlockNumber: BigInt, hashesSoFar: Seq[ByteString]): Seq[ByteString] =
        if currentBlockNumber > bestBlock then hashesSoFar
        else
          blockchainReader.getBlockHeaderByNumber(currentBlockNumber) match
            case Some(header) => recur(currentBlockNumber + 1, hashesSoFar :+ header.hash.value)
            case None         => hashesSoFar

      recur(blockNumber + 1, Nil)

    def getPendingTransactions(): IO[Seq[PendingTransaction]] =
      pendingTransactionsManager
        .askForTyped[PendingTransactionsManager.PendingTransactionsResponse](
          PendingTransactionsManager.GetPendingTransactionsReq(_)
        )
        .flatMap { response =>
          keyStore.listAccounts match
            case Right(accounts) =>
              IO.pure(response.pendingTransactions.filter(pt => accounts.contains(pt.stx.senderAddress)))
            case Left(_) => IO.raiseError(new RuntimeException("Cannot get account list"))
        }

    def doGetLogs[R >: LogFilterLogs | LogsUnavailable](
        filter: LogFilter,
        gone: AtomicBoolean,
        replyTo: ActorRef[R]
    )(onLogs: () => Unit): Unit =
      queryRange(filter) match
        case Left(error) => replyTo ! LogsUnavailable(error)
        case Right(range) =>
          search(filter, range, filterConfig.maxLogs, gone) {
            case Left(error) => replyTo ! LogsUnavailable(error)
            case Right(logs) =>
              if !gone.get then onLogs()
              replyTo ! LogFilterLogs(logs)
          }

    def doGetFilterLogs(id: BigInt, replyTo: ActorRef[FilterLogs], gone: AtomicBoolean): Unit =
      val filterOpt = filters.get(id)
      // the bookmark of a log filter moves once its logs are handed over; the others have none to lose here
      val best = filterOpt.map(_ => blockchainReader.getBestBlockNumber)
      val bookmark = best.map(number => lastCheckBlocks.getOrElse(id, number))
      def handedOver(): Unit =
        best.zip(bookmark).foreach((to, from) => if filters.contains(id) then moveBookmark(id, from, to))
      filterOpt.foreach(_ => lastCheckTimestamps += (id -> System.currentTimeMillis()))
      resetTimeout(id)

      filterOpt match
        case Some(logFilter: LogFilter) =>
          doGetLogs(logFilter, gone, replyTo)(() => handedOver())

        case Some(_: BlockFilter) =>
          handedOver()
          replyTo ! BlockFilterLogs(Nil)

        case Some(_: PendingTransactionFilter) =>
          getPendingTransactions()
            .map(ptxs => PendingTransactionFilterLogs(ptxs.map(_.stx.tx.hash.value)))
            .unsafeToFuture()
            .foreach(replyTo ! _)

        case None =>
          replyTo ! LogFilterLogs(Nil)

    def doGetFilterChanges(id: BigInt, replyTo: ActorRef[FilterChanges], gone: AtomicBoolean): Unit =
      val lastCheckTimestamp = lastCheckTimestamps.getOrElse(id, System.currentTimeMillis())
      val filterOpt = filters.get(id)
      filterOpt.foreach(_ => lastCheckTimestamps += (id -> System.currentTimeMillis()))
      resetTimeout(id)

      filterOpt match
        case Some(logFilter: LogFilter) =>
          if polling.get(id).exists(!_.get) then replyTo ! LogFilterChanges(Nil)
          else logChanges(id, logFilter, gone, replyTo)

        case Some(_: BlockFilter) =>
          val bestBlockNumber = blockchainReader.getBestBlockNumber
          val lastCheckBlock = lastCheckBlocks.getOrElse(id, bestBlockNumber)
          lastCheckBlocks += (id -> bestBlockNumber)
          replyTo ! BlockFilterChanges(getBlockHashesAfter(lastCheckBlock).takeRight(maxBlockHashesChanges))

        case Some(_: PendingTransactionFilter) =>
          getPendingTransactions()
            .map { pendingTransactions =>
              val filtered = pendingTransactions.filter(_.addTimestamp > lastCheckTimestamp)
              PendingTransactionFilterChanges(filtered.map(_.stx.tx.hash.value))
            }
            .unsafeToFuture()
            .foreach(replyTo ! _)

        case None =>
          replyTo ! LogFilterChanges(Nil)

    Behaviors.receiveMessage {
      case NewLogFilter(fromBlock, toBlock, address, topics, replyTo) =>
        // refused when it is created, as go-ethereum's `SubscribeLogs` refuses it to `eth_newFilter` (B-653)
        logSpan(fromBlock, toBlock, pendingSource.servesWork) match
          case Left(error) =>
            ctx.log.debug("Log filter refused: {}", error.message)
            replyTo ! NewLogFilterRefused(error)
          case Right(_) =>
            addFilterAndSendResponse(LogFilter(generateId(), fromBlock, toBlock, address, topics), replyTo)
        Behaviors.same

      case NewBlockFilter(replyTo) =>
        addFilterAndSendResponse(BlockFilter(generateId()), replyTo)
        Behaviors.same

      case NewPendingTransactionFilter(replyTo) =>
        addFilterAndSendResponse(PendingTransactionFilter(generateId()), replyTo)
        Behaviors.same

      case UninstallFilter(id, replyTo) =>
        doUninstallFilter(id, replyTo)
        Behaviors.same

      case GetFilterLogs(id, replyTo, gone) =>
        doGetFilterLogs(id, replyTo, gone)
        Behaviors.same

      case GetFilterChanges(id, replyTo, gone) =>
        doGetFilterChanges(id, replyTo, gone)
        Behaviors.same

      case GetLogs(fromBlock, toBlock, address, topics, replyTo, gone) =>
        doGetLogs(LogFilter(0, fromBlock, toBlock, address, topics), gone, replyTo)(() => ())
        Behaviors.same

      case Scanned(deliver) =>
        deliver()
        Behaviors.same

      case FilterTimeout(id) =>
        doUninstallFilter(id, ctx.system.deadLetters)
        Behaviors.same
    }
  }
