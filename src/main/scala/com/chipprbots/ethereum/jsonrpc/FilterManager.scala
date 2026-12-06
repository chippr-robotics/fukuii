package com.chipprbots.ethereum.jsonrpc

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
import com.chipprbots.ethereum.ledger.BloomFilter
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
  case class GetFilterLogs(id: BigInt, replyTo: ActorRef[FilterLogs]) extends Command
  case class GetFilterChanges(id: BigInt, replyTo: ActorRef[FilterChanges]) extends Command
  case class GetLogs(
      fromBlock: Option[BlockParam],
      toBlock: Option[BlockParam],
      address: Option[Seq[Address]],
      topics: Seq[Seq[ByteString]],
      replyTo: ActorRef[LogsReply]
  ) extends Command
  private case class FilterTimeout(id: BigInt) extends Command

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
  ): Behavior[Command] = Behaviors.setup { ctx =>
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

    def generateId(): BigInt = BigInt(Random.nextLong()).abs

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
      filterTimeouts.get(id).foreach(_.cancel())
      filterTimeouts -= id
      replyTo ! UninstallFilterResponse

    def topicsMatch(logTopics: Seq[ByteString], filterTopics: Seq[Seq[ByteString]]): Boolean =
      logTopics.size >= filterTopics.size &&
        filterTopics.zip(logTopics).forall { case (filter, log) => filter.isEmpty || filter.contains(log) }

    def getLogsFromBlock(filter: LogFilter, block: Block, receipts: Seq[Receipt]): Seq[TxLog] =
      val bytesToCheckInBloomFilter = filter.address.map(_.map(_.bytes)).getOrElse(Nil) ++ filter.topics.flatten
      var blockLogIndex = 0
      receipts.zipWithIndex.foldLeft(Nil: Seq[TxLog]) { case (logsSoFar, (receipt, txIndex)) =>
        val txLogs =
          if bytesToCheckInBloomFilter.isEmpty || BloomFilter.containsAnyOf(
              receipt.logsBloomFilter.value,
              bytesToCheckInBloomFilter
            )
          then
            receipt.logs.zipWithIndex
              .map { case (log, localIdx) => (log, blockLogIndex + localIdx) }
              .filter { case (log, _) =>
                filter.address.forall(addrs => addrs.contains(log.loggerAddress)) &&
                topicsMatch(log.logTopics, filter.topics)
              }
              .map { case (log, logIndex) =>
                val tx = block.body.transactionList(txIndex)
                TxLog(
                  logIndex = logIndex,
                  transactionIndex = txIndex,
                  transactionHash = tx.hash.value,
                  blockHash = block.header.hash.value,
                  blockNumber = block.header.number.value,
                  address = log.loggerAddress,
                  data = log.data,
                  topics = log.logTopics,
                  // uint64 bit pattern -> unsigned BigInt; see BlockResponse.scala for the sign-extension bug this avoids.
                  blockTimestamp = Some(block.header.unixTimestamp.toUnsignedBigInt)
                )
              }
          else Nil
        blockLogIndex += receipt.logs.size
        logsSoFar ++ txLogs
      }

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

    /** The logs of the blocks of `filter`'s range, or why they cannot be answered whole (spec 018 C9 d7, conduit C5 and
      * C6). The range is checked up front against the held range: one that reaches the blocks not held yet is refused
      * whole, whatever the filter, before any block is read. Above that, a block whose header, receipts or body is
      * missing is a hole and refuses the range too: an answer is never cut short or skips a block. The range ends at
      * the best block: above it the chain has no block yet, which is no hole (a filter may name a block not mined). A
      * `pending` end of the range is the best block here; the pending block's own logs are [[pendingLogsOf]].
      */
    def minedLogs(filter: LogFilter, startingBlockNumber: Option[BigInt]): Either[JsonRpcError, Seq[TxLog]] =
      val bytesToCheckInBloomFilter = filter.address.map(_.map(_.bytes)).getOrElse(Nil) ++ filter.topics.flatten

      def notHeld(number: BigInt, what: String): Left[JsonRpcError, Nothing] =
        ctx.log.debug("Log range refused: block {} has no {} stored", number, what)
        Left(JsonRpcError.BlockBodyNotFound)

      @tailrec
      def recur(
          currentBlockNumber: BigInt,
          toBlockNumber: BigInt,
          logsSoFar: Seq[TxLog]
      ): Either[JsonRpcError, Seq[TxLog]] =
        if currentBlockNumber > toBlockNumber then Right(logsSoFar)
        else
          blockchainReader.getBlockHeaderByNumber(currentBlockNumber) match
            case Some(header)
                if bytesToCheckInBloomFilter.isEmpty || BloomFilter.containsAnyOf(
                  header.logsBloom.value,
                  bytesToCheckInBloomFilter
                ) =>
              blockchainReader.getReceiptsByHash(header.hash) match
                case Some(receipts) =>
                  blockchainReader.getBlockBodyByHash(header.hash) match
                    case Some(body) =>
                      recur(
                        currentBlockNumber + 1,
                        toBlockNumber,
                        logsSoFar ++ getLogsFromBlock(filter, Block(header, body), receipts)
                      )
                    case None => notHeld(currentBlockNumber, "body")
                case None => notHeld(currentBlockNumber, "receipts")
            case Some(_) => recur(currentBlockNumber + 1, toBlockNumber, logsSoFar)
            case None    => notHeld(currentBlockNumber, "header")

      val bestBlockNumber = blockchainReader.getBestBlockNumber
      val fromBlockNumber =
        startingBlockNumber.getOrElse(
          resolveBlockNumber(filter.fromBlock.getOrElse(BlockParam.Latest), bestBlockNumber)
        )
      val toBlockNumber =
        resolveBlockNumber(filter.toBlock.getOrElse(BlockParam.Latest), bestBlockNumber).min(bestBlockNumber)
      HistoryGate
        .checkRange(historyRange(), fromBlockNumber, toBlockNumber)
        .flatMap(_ => recur(fromBlockNumber, toBlockNumber, Nil))

    /** The matching logs of the pending block, as ResolveBlock has it (B-624): the one built on the head now. The
      * source keeps it only while the head and its generation are those it was built on, which is what a block a miner
      * threw away for a move of the head, or built on a head that has moved since, was not (spec 018 B-293, forge).
      * With none, no logs of it. Core-geth's `Filter.pendingLogs`.
      */
    def pendingLogsOf(filter: LogFilter): Seq[TxLog] =
      pendingSource.peek().map(p => getLogsFromBlock(filter, p.block, p.receipts)).getOrElse(Nil)

    def spanOf(filter: LogFilter): Either[JsonRpcError, LogSpan] =
      logSpan(filter.fromBlock, filter.toBlock, pendingSource.servesWork)

    /** The logs of `filter`'s range, or why they cannot be answered (B-653, core-geth `Filter.Logs`): the blocks', the
      * pending block's, or both, by [[logSpan]].
      */
    def getLogs(filter: LogFilter, startingBlockNumber: Option[BigInt] = None): Either[JsonRpcError, Seq[TxLog]] =
      spanOf(filter).flatMap {
        case LogSpan.Mined       => minedLogs(filter, startingBlockNumber)
        case LogSpan.PendingOnly => Right(pendingLogsOf(filter))
        case LogSpan.MinedAndPending =>
          minedLogs(filter, startingBlockNumber).map(_ ++ pendingLogsOf(filter))
      }

    /** What `eth_getFilterChanges` answers a log filter with: the logs of the blocks since `lastCheckBlock`, and the
      * pending block's logs that the filter has not been handed (core-geth sends each pending log once, as its
      * transaction is added).
      */
    def logChanges(id: BigInt, filter: LogFilter, lastCheckBlock: BigInt): Either[JsonRpcError, Seq[TxLog]] =
      spanOf(filter).flatMap { span =>
        val mined: Either[JsonRpcError, Seq[TxLog]] =
          if span == LogSpan.PendingOnly then Right(Nil) else minedLogs(filter, Some(lastCheckBlock + 1))
        mined.map { blockLogs =>
          if span == LogSpan.Mined then blockLogs
          else
            val current: Seq[TxLog] = pendingLogsOf(filter)
            val keys: Seq[PendingLogKey] = current.map(pendingLogKey)
            val handed: Set[PendingLogKey] = handedPendingLogs.getOrElse(id, Set.empty)
            handedPendingLogs += (id -> keys.toSet[PendingLogKey])
            blockLogs ++ current.zip(keys).collect { case (log, key) if !handed.contains(key) => log }
        }
      }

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

    def doGetFilterLogs(id: BigInt, replyTo: ActorRef[FilterLogs]): Unit =
      val filterOpt = filters.get(id)
      filterOpt.foreach { _ =>
        lastCheckBlocks += (id -> blockchainReader.getBestBlockNumber)
        lastCheckTimestamps += (id -> System.currentTimeMillis())
      }
      resetTimeout(id)

      filterOpt match
        case Some(logFilter: LogFilter) =>
          replyTo ! getLogs(logFilter).fold(LogsUnavailable(_), LogFilterLogs(_))

        case Some(_: BlockFilter) =>
          replyTo ! BlockFilterLogs(Nil)

        case Some(_: PendingTransactionFilter) =>
          getPendingTransactions()
            .map(ptxs => PendingTransactionFilterLogs(ptxs.map(_.stx.tx.hash.value)))
            .unsafeToFuture()
            .foreach(replyTo ! _)

        case None =>
          replyTo ! LogFilterLogs(Nil)

    def doGetFilterChanges(id: BigInt, replyTo: ActorRef[FilterChanges]): Unit =
      val bestBlockNumber = blockchainReader.getBestBlockNumber
      val lastCheckBlock = lastCheckBlocks.getOrElse(id, bestBlockNumber)
      val lastCheckTimestamp = lastCheckTimestamps.getOrElse(id, System.currentTimeMillis())

      val filterOpt = filters.get(id)
      filterOpt.foreach { _ =>
        lastCheckBlocks += (id -> bestBlockNumber)
        lastCheckTimestamps += (id -> System.currentTimeMillis())
      }
      resetTimeout(id)

      filterOpt match
        case Some(logFilter: LogFilter) =>
          replyTo ! logChanges(id, logFilter, lastCheckBlock).fold(LogsUnavailable(_), LogFilterChanges(_))

        case Some(_: BlockFilter) =>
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

      case GetFilterLogs(id, replyTo) =>
        doGetFilterLogs(id, replyTo)
        Behaviors.same

      case GetFilterChanges(id, replyTo) =>
        doGetFilterChanges(id, replyTo)
        Behaviors.same

      case GetLogs(fromBlock, toBlock, address, topics, replyTo) =>
        val filter = LogFilter(0, fromBlock, toBlock, address, topics)
        replyTo ! getLogs(filter, None).fold(LogsUnavailable(_), LogFilterLogs(_))
        Behaviors.same

      case FilterTimeout(id) =>
        doUninstallFilter(id, ctx.system.deadLetters)
        Behaviors.same
    }
  }
