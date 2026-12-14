package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.IO

import org.json4s.JValue
import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.jvalue2monadic

import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.CallTracer
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.VmTracer

/** Service implementing the trace_* family of JSON-RPC methods (Parity/OpenEthereum format).
  *
  * Besu reference: ethereum/api/src/main/java/org/hyperledger/besu/ethereum/api/jsonrpc/internal/methods/
  *   - TraceTransaction.java — trace_transaction
  *   - TraceBlock.java — trace_block
  *   - TraceReplayBlockTransactions.java — trace_replayBlockTransactions
  *   - TraceReplayTransaction.java — trace_replayTransaction
  *   - TraceCall.java — trace_call
  *   - TraceCallMany.java — trace_callMany
  *
  * core-geth reference: internal/ethapi/api.go + eth/tracers/api.go
  *   - TraceCall() → traceTx() with Parity-format result builder
  *
  * Response format: Parity/OpenEthereum flat trace format.
  *   - trace_transaction / trace_block return Seq of flat trace objects.
  *   - trace_replayTransaction / trace_replayBlockTransactions return trace + vmTrace bundle.
  *   - trace_call / trace_callMany return the same replay bundle for a synthetic tx.
  *
  * Note: This implementation uses CallTracer (nested call tree) and VmTracer (vm trace) as the underlying tracers. The
  * flat Parity trace array is produced by flattenCallTree(), which walks the CallTracer result and emits one entry per
  * call with a traceAddress array.
  */
object TraceService:

  /** Trace replay options — control which trace types are included in the response. Matches OpenEthereum
    * traceReplayTransaction parameter.
    */
  case class TraceOptions(
      trace: Boolean = true,
      vmTrace: Boolean = false,
      stateDiff: Boolean = false
  )

  case class TraceTransactionRequest(txHash: ByteString)
  case class TraceTransactionResponse(traces: Seq[JValue])

  case class TraceBlockRequest(block: BlockParam)
  case class TraceBlockResponse(traces: Seq[JValue])

  case class TraceReplayTransactionRequest(txHash: ByteString, options: TraceOptions)
  case class TraceReplayTransactionResponse(result: JValue)

  case class TraceReplayBlockTransactionsRequest(block: BlockParam, options: TraceOptions)
  case class TraceReplayBlockTransactionsResponse(results: Seq[JValue])

  case class TraceCallRequest(call: TxArgs, options: TraceOptions, block: BlockParam)
  case class TraceCallResponse(result: JValue)

  case class TraceCallManyRequest(calls: Seq[(TxArgs, TraceOptions)], block: BlockParam)
  case class TraceCallManyResponse(results: Seq[JValue])

  /** trace_filter params — matches Besu FilterParameter + Parity/OpenEthereum filter spec.
    *
    * Besu reference: FilterParameter.java + TraceFilter.java
    *   - fromBlock / toBlock: block range (inclusive on both ends)
    *   - fromAddress / toAddress: address filters; empty list = no filter (AND semantics)
    *   - after: skip first N matching traces (offset for pagination)
    *   - count: return at most N matching traces (limit for pagination)
    *   - maxRange: guarded by MaxTraceFilterRange constant
    */
  case class TraceFilterRequest(
      fromBlock: BlockParam,
      toBlock: BlockParam,
      fromAddress: Seq[Address] = Nil,
      toAddress: Seq[Address] = Nil,
      after: Option[Int] = None,
      count: Option[Int] = None
  )
  case class TraceFilterResponse(traces: Seq[JValue])

  val MaxTraceFilterRange: Long = 1000L

  /** Flattens a nested CallTracer result (JObject) into a flat Parity trace array.
    *
    * Besu reference: FlatTraceGenerator.java — walks call tree, assigns traceAddress arrays.
    *
    * Each frame becomes one trace entry:
    * {{{
    * {
    *   "type": "call" | "create",
    *   "action": { "callType": "call", "from": "0x...", "to": "0x...", "gas": "0x...",
    *               "value": "0x...", "input": "0x..." },
    *   "result": { "gasUsed": "0x...", "output": "0x..." },
    *   "subtraces": N,
    *   "traceAddress": [0, 1, ...],
    *   "transactionHash": "0x...",
    *   "transactionPosition": N,
    *   "blockHash": "0x...",
    *   "blockNumber": N
    * }
    * }}}
    */
  private[ethereum] def flattenCallTree(
      root: JValue,
      txHash: ByteString,
      txIndex: Int,
      blockHash: ByteString,
      blockNumber: BigInt,
      frameTx: Boolean
  ): Seq[JValue] =
    val buf = scala.collection.mutable.ArrayBuffer[JValue]()

    // A frame transaction's root (trace address []) and frame entries (trace address [i]) follow execution-apis PR-909;
    // the calls below the frames are rendered as for any transaction.
    def walk(node: JValue, addr: List[Int]): Unit = node match
      case obj: JObject =>
        val calls = (obj \ "calls") match
          case JArray(cs) => cs
          case _          => Nil
        val traceType = (obj \ "type") match
          case JString(s) if s.toUpperCase.startsWith("CREATE") => "create"
          case _                                                => "call"
        val frameLevel = frameTx && addr.size <= 1
        // a static frame's `value` is 0x0, as for any staticcall; the callTracer leaves it out
        val actionValue: JValue = (obj \ "value") match
          case JNothing if frameLevel => JString("0x0")
          case other                  => other
        val action: JValue =
          if traceType == "create" then
            ("from" -> (obj \ "from")) ~
              ("gas" -> (obj \ "gas")) ~
              ("value" -> (obj \ "value")) ~
              ("init" -> (obj \ "input"))
          else
            ("callType" -> ((obj \ "type") match
              case JString(s) => s.toLowerCase; case _ => "call"
            )) ~
              ("from" -> (obj \ "from")) ~
              ("to" -> (obj \ "to")) ~
              ("gas" -> (obj \ "gas")) ~
              ("value" -> actionValue) ~
              ("input" -> (obj \ "input"))
        val errorText: Option[String] = (obj \ "error") match
          case JString(e) => Some(e)
          case _          => None
        val output: JValue = (obj \ "output") match
          case JString(o) => JString(o)
          case _          => JString("0x")
        val resultField: JValue =
          if frameLevel then
            errorText match
              // the root keeps its result when it fails; a reverted frame keeps its result and its revert data
              case _ if addr.isEmpty          => ("gasUsed" -> (obj \ "gasUsed")) ~ ("output" -> JString("0x"))
              case Some("execution reverted") => ("gasUsed" -> (obj \ "gasUsed")) ~ ("output" -> output)
              case Some(_)                    => JNull
              case None                       => ("gasUsed" -> (obj \ "gasUsed")) ~ ("output" -> output)
          else
            (obj \ "error") match
              case JString(_) | JNull => JNull
              case _ =>
                if traceType == "create" then
                  ("gasUsed" -> (obj \ "gasUsed")) ~ ("address" -> (obj \ "to")) ~ ("code" -> (obj \ "output"))
                else ("gasUsed" -> (obj \ "gasUsed")) ~ ("output" -> (obj \ "output"))
        val errorField: JObject =
          if !frameLevel then JObject()
          else
            errorText match
              case Some("execution reverted") => JObject("error" -> JString("Reverted"))
              case Some(e)                    => JObject("error" -> JString(e))
              case None                       => JObject()
        val txHashField: JValue = if txHash.nonEmpty then JString(s"0x${txHash.toHex}") else JNull
        val traceAddrField: JValue = JArray(addr.map(i => JInt(i)))
        val entry: JObject =
          ("type" -> traceType) ~
            ("action" -> action) ~
            ("result" -> resultField) ~
            ("subtraces" -> calls.length) ~
            ("traceAddress" -> traceAddrField) ~
            ("transactionHash" -> txHashField) ~
            ("transactionPosition" -> txIndex) ~
            ("blockHash" -> s"0x${blockHash.toHex}") ~
            ("blockNumber" -> blockNumber)
        buf += JObject(entry.obj ++ errorField.obj)
        calls.zipWithIndex.foreach { case (child, i) => walk(child, addr :+ i) }
      case _ => // not an object, skip
    walk(root, Nil)
    buf.toSeq

class TraceService(
    val blockchain: Blockchain,
    val blockchainReader: BlockchainReader,
    val mining: Mining,
    stxLedger: StxLedger,
    transactionMappingStorage: TransactionMappingStorage,
    // go-ethereum --rpc.gascap, as for eth_call (TraceCall runs CallDefaults with the backend's RPCGasCap)
    gasCap: BigInt = CallTxBuilder.DefaultGasCap,
    // the rules of the chain the blocks are replayed under: the node's, unless a caller serves another chain
    chainConfig: BlockchainConfig = Config.blockchains.blockchainConfig,
    private val _forkChoiceManagerOpt: Option[ForkChoiceManager] = None,
    // where "pending" comes from (B-624): NodeBuilder passes the node's one source
    val pendingSource: PendingSource = PendingSource.Unavailable
) extends ResolveBlock
    with Logger:

  // "safe" and "finalized" are the consensus client's, as in EthBlocksService (B-489)
  final override def forkChoiceManagerOpt: Option[ForkChoiceManager] = _forkChoiceManagerOpt

  import TraceService.*

  implicit private val blockchainConfig: BlockchainConfig = chainConfig

  /** Implements trace_transaction.
    *
    * Besu reference: TraceTransaction.java — uses FlatTraceGenerator to produce flat trace array.
    *
    * core-geth reference: api.go TraceTransaction() with Parity output formatter.
    *
    * Returns a flat array of call traces (one per call frame), each with: action, result, subtraces, traceAddress,
    * transactionHash, transactionPosition, blockHash, blockNumber
    */
  def traceTransaction(req: TraceTransactionRequest): ServiceResponse[TraceTransactionResponse] =
    StateRead
      .reading {
        for
          found <- CanonicalTxLookup(transactionMappingStorage, blockchainReader, req.txHash)
            .toRight(JsonRpcError.InvalidParams("Transaction not found"))
          CanonicalTxLookup.Found(block, txIndex) = found
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.InvalidParams("Parent block not found"))
          stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
          _ <- Either.cond(
            txIndex >= 0 && txIndex < stxs.length,
            (),
            JsonRpcError.InvalidParams(s"Transaction index $txIndex out of range")
          )
          targetStx = stxs(txIndex)
          world = stxLedger.advanceWorldToTx(block.header, stxs, txIndex, parentHeader)
          tracer = new CallTracer(onlyTopCall = false)
          _ <- replayOrInvalid(targetStx, block.header, world, tracer)
          flat = flattenCallTree(
            tracer.getResult,
            req.txHash,
            txIndex,
            block.header.hash.value,
            block.header.number.value,
            isFrameTx(targetStx)
          )
        yield TraceTransactionResponse(flat)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements trace_block.
    *
    * Besu reference: TraceBlock.java — returns flat traces for all txs in the block.
    *
    * core-geth reference: TraceBlock() iterates block txs and produces flat trace per tx.
    */
  def traceBlock(req: TraceBlockRequest): ServiceResponse[TraceBlockResponse] =
    StateRead
      .reading {
        for
          _ <- cutoffFirst(req.block) // spec 018 C9 d7: 4444 below the history cutoff
          resolved <- resolveBlock(req.block)
          block = resolved.block
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.InvalidParams("Parent block not found"))
          traces = traceAllTxsFlat(block, parentHeader)
        yield TraceBlockResponse(traces)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements trace_replayTransaction.
    *
    * Besu reference: TraceReplayTransaction.java — runs the tx with CallTracer + optionally VmTracer, returns { trace:
    * [...], vmTrace: {...}, stateDiff: null }.
    *
    * core-geth reference: api.go TraceTransaction() with {tracer: "prestateTracer"} for stateDiff, native callTracer
    * for trace.
    */
  def replayTransaction(req: TraceReplayTransactionRequest): ServiceResponse[TraceReplayTransactionResponse] =
    StateRead
      .reading {
        for
          found <- CanonicalTxLookup(transactionMappingStorage, blockchainReader, req.txHash)
            .toRight(JsonRpcError.InvalidParams("Transaction not found"))
          CanonicalTxLookup.Found(block, txIndex) = found
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.InvalidParams("Parent block not found"))
          stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
          _ <- Either.cond(
            txIndex >= 0 && txIndex < stxs.length,
            (),
            JsonRpcError.InvalidParams(s"Transaction index $txIndex out of range")
          )
          targetStx = stxs(txIndex)
          world = stxLedger.advanceWorldToTx(block.header, stxs, txIndex, parentHeader)
          result <- buildReplayResult(block, req.txHash, txIndex, req.options, isFrameTx(targetStx))(tracer =>
            stxLedger.replayTransaction(targetStx, block.header, world, Some(tracer))
          )
        yield TraceReplayTransactionResponse(result)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements trace_replayBlockTransactions.
    *
    * Besu reference: TraceReplayBlockTransactions.java — same as replay but for every tx in a block.
    *
    * core-geth reference: TraceBlock() with replay options.
    */
  def replayBlockTransactions(
      req: TraceReplayBlockTransactionsRequest
  ): ServiceResponse[TraceReplayBlockTransactionsResponse] =
    StateRead
      .reading {
        for
          resolved <- resolveBlock(req.block)
          block = resolved.block
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.InvalidParams("Parent block not found"))
          stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
          results = stxs.zipWithIndex.map { case (stx, txIndex) =>
            val world = stxLedger.advanceWorldToTx(block.header, stxs, txIndex, parentHeader)
            buildReplayResult(block, stx.tx.hash.value, txIndex, req.options, isFrameTx(stx))(tracer =>
              stxLedger.replayTransaction(stx, block.header, world, Some(tracer))
            ).fold(invalidEntry(stx.tx.hash.value, txIndex, _), identity)
          }
        yield TraceReplayBlockTransactionsResponse(results)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements trace_call.
    *
    * Besu reference: TraceCall.java — builds a synthetic tx and runs replay.
    *
    * core-geth reference: api.go TraceCall() — same pattern as TraceTransaction but with a synthetic tx constructed
    * from the call parameters.
    */
  def traceCall(req: TraceCallRequest): ServiceResponse[TraceCallResponse] =
    StateRead
      .reading {
        for
          resolved <- resolveBlock(req.block)
          // a pending block whose state went stale is "pending state is not available" (B-659)
          result <- StateRead.guardingPending(pendingSource, resolved)(traceCallResult(req.call, resolved, req.options))
        yield TraceCallResponse(result)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements trace_callMany.
    *
    * core-geth reference: api.go TraceCallMany() — executes a list of (call, options) pairs.
    *
    * Besu does not implement this method; core-geth alignment only.
    */
  def traceCallMany(req: TraceCallManyRequest): ServiceResponse[TraceCallManyResponse] =
    StateRead
      .reading {
        for
          resolved <- resolveBlock(req.block)
          // a pending block whose state went stale is "pending state is not available" (B-659)
          response <- StateRead.guardingPending(pendingSource, resolved) {
            val results: Seq[JValue] = req.calls.map { case (callTx, options) =>
              traceCallResult(callTx, resolved, options)
                .getOrElse(JNull)
            }
            Right(TraceCallManyResponse(results))
          }
        yield response
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  // ─── Helpers ──────────────────────────────────────────────────────────────────

  /** Traces all txs in a block and returns flat trace objects for all of them concatenated. */
  private def traceAllTxsFlat(block: Block, parentHeader: BlockHeader): Seq[JValue] =
    val stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
    stxs.zipWithIndex.flatMap { case (stx, txIndex) =>
      val world = stxLedger.advanceWorldToTx(block.header, stxs, txIndex, parentHeader)
      val tracer = new CallTracer(onlyTopCall = false)
      replayOrInvalid(stx, block.header, world, tracer) match
        case Right(_) =>
          flattenCallTree(
            tracer.getResult,
            stx.tx.hash.value,
            txIndex,
            block.header.hash.value,
            block.header.number.value,
            isFrameTx(stx)
          )
        // a frame transaction that no longer runs has no trace: its entry is the error (execution-apis PR-909)
        case Left(error) => Seq(invalidEntry(stx.tx.hash.value, txIndex, error))
    }

  private def isFrameTx(stx: SignedTransactionWithSender): Boolean =
    stx.tx.tx.isInstanceOf[com.chipprbots.ethereum.domain.FrameTransaction]

  /** The replay, with a frame transaction that is invalid on replay (no receipt, so nothing to trace) turned into an
    * error.
    */
  private def replayOrInvalid(
      stx: SignedTransactionWithSender,
      header: BlockHeader,
      world: com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  ): Either[JsonRpcError, Unit] =
    try
      stxLedger.replayTransaction(stx, header, world, Some(tracer))
      Right(())
    catch
      case e: com.chipprbots.ethereum.ledger.InvalidFrameTransaction =>
        log.error(
          s"Replay diverged from import: frame transaction ${e.txHash} of block ${header.number} (${header.hashAsHexString}) is " +
            s"invalid on replay (${e.reason}); a stored block cannot hold one, so its trace is an error"
        )
        Left(JsonRpcError.LogicError(e.getMessage))

  private def invalidEntry(txHash: ByteString, txIndex: Int, error: JsonRpcError): JValue =
    ("error" -> error.message) ~ ("transactionHash" -> s"0x${txHash.toHex}") ~ ("transactionPosition" -> txIndex)

  /** Builds a replay result bundle: { trace, vmTrace, stateDiff } based on options.
    *
    * `execute` runs the transaction once per tracer, on the same pre-state each time: a stored block's transaction
    * through `StxLedger.replayTransaction`, a synthetic call (trace_call, trace_callMany) through
    * `StxLedger.simulateTransactionWithTracer`.
    */
  private def buildReplayResult(
      block: Block,
      txHash: ByteString,
      txIndex: Int,
      options: TraceOptions,
      frameTx: Boolean
  )(execute: ExecutionTracer => Any): Either[JsonRpcError, JValue] =
    try Right(buildReplayResultUnchecked(block, txHash, txIndex, options, frameTx)(execute))
    catch
      case e: com.chipprbots.ethereum.ledger.InvalidFrameTransaction =>
        log.error(
          s"Replay diverged from import: frame transaction ${e.txHash} of block ${block.header.number} (${block.header.hashAsHexString}) is " +
            s"invalid on replay (${e.reason}); a stored block cannot hold one, so its trace is an error"
        )
        Left(JsonRpcError.LogicError(e.getMessage))

  private def buildReplayResultUnchecked(
      block: Block,
      txHash: ByteString,
      txIndex: Int,
      options: TraceOptions,
      frameTx: Boolean
  )(execute: ExecutionTracer => Any): JValue =
    // Always run CallTracer for the trace field (even if options.trace=false, needed for vmTrace sub selection)
    val callTracer = new CallTracer(onlyTopCall = false)
    execute(callTracer)

    val traceField: JValue =
      if options.trace then
        JArray(
          flattenCallTree(
            callTracer.getResult,
            txHash,
            txIndex,
            block.header.hash.value,
            block.header.number.value,
            frameTx
          ).toList
        )
      else JNull

    val vmTraceField: JValue = if options.vmTrace then
      val vmTracer = new VmTracer()
      execute(vmTracer)
      vmTracer.getResult
    else JNull

    // stateDiff not yet implemented (deferred to P1-G)
    val txHashField: JValue = if txHash.nonEmpty then JString(s"0x${txHash.toHex}") else JNull
    ("trace" -> traceField) ~
      ("vmTrace" -> vmTraceField) ~
      ("stateDiff" -> (JNull: JValue)) ~
      ("transactionHash" -> txHashField)

  /** Implements trace_filter.
    *
    * Besu reference: TraceFilter.java — iterates block range, produces flat Parity traces per block, applies
    * fromAddress/toAddress filters, respects after/count pagination, guards maxRange.
    *
    * core-geth reference: api_parity.go Filter() → TraceChain() (streaming); we use Besu's synchronous collection
    * approach to keep HTTP semantics simple.
    *
    * Algorithm:
    *   1. Resolve fromBlock / toBlock to block numbers, by their headers 2. Validate range: fromBlock <= toBlock, range
    *      <= MaxTraceFilterRange 3. Check the range up front against the held history 4. For each block in range: get
    *      flat traces via traceAllTxsFlat, apply address filters 5. Apply pagination (after = offset, count = limit)
    *
    * The ends are resolved by header (spec 018 C9 d7, conduit C7): an end whose body is not held is named, and the
    * range check answers for it, where resolving through the body made it -32602. A range that reaches the blocks not
    * held yet is refused whole, and a block of the range that is missing refuses it too: the answer is never cut short.
    * The range ends at the best block ("pending" names the block above it, which has nothing to trace: as an end of the
    * range it is the head, and needs no pending block, B-624).
    */
  def traceFilter(req: TraceFilterRequest): ServiceResponse[TraceFilterResponse] =
    IO {
      for
        fromResolved <- resolveHeader(req.fromBlock)
        toResolved <- resolveHeader(if req.toBlock == BlockParam.Pending then BlockParam.Latest else req.toBlock)
        fromNum = fromResolved.header.number.toLong
        toNum = toResolved.header.number.toLong
        _ <- Either.cond(fromNum <= toNum, (), JsonRpcError.InvalidParams("fromBlock must be <= toBlock"))
        _ <- Either.cond(
          toNum - fromNum <= MaxTraceFilterRange,
          (),
          JsonRpcError.InvalidParams(s"Requested range exceeds max of $MaxTraceFilterRange blocks")
        )
        lastNum = BigInt(toNum).min(blockchainReader.getBestBlockNumber).toLong
        _ <- HistoryGate.checkRange(blockchainReader.historyRange.current, fromNum, lastNum)
        allTraces <- (fromNum to lastNum).foldLeft[Either[JsonRpcError, Vector[JValue]]](Right(Vector.empty)) {
          case (acc, blockNum) => acc.flatMap(done => traceFilterBlock(blockNum, req).map(done ++ _))
        }
        paginatedTraces =
          val afterN = req.after.getOrElse(0)
          val countN = req.count.getOrElse(allTraces.length)
          allTraces.slice(afterN, afterN + countN)
      yield TraceFilterResponse(paginatedTraces)
    }.recover { case _: MissingNodeException =>
      Left(JsonRpcError.NodeNotFound)
    }

  /** One block of trace_filter's range: its flat traces after the address filters. A read of the parent's state that
    * the disk moved under is run again on a fresh view, the whole block of it ([[StateRead.attempting]]), so one stale
    * read does not fail the range; a state that stays unreadable ends the range with the error
    * [[StateRead.unavailable]] says. A block of the range, or its parent's header, that is not held ends it with -32000
    * "block body not found" (spec 018 C9 d7): it is never skipped.
    */
  private def traceFilterBlock(blockNum: Long, req: TraceFilterRequest): Either[JsonRpcError, Seq[JValue]] =
    if blockNum == 0 then Right(Nil) // skip genesis — no parent state
    else
      val branch = blockchainReader.getBestBranch
      blockchainReader
        .getBlockByNumber(branch, blockNum)
        .flatMap { block =>
          blockchainReader.getBlockHeaderByHash(block.header.parentHash).map { parentHeader =>
            StateRead
              .attempting(traceAllTxsFlat(block, parentHeader))
              .map(flat => applyAddressFilter(flat, req.fromAddress, req.toAddress))
          }
        }
        .getOrElse(Left(JsonRpcError.BlockBodyNotFound))

  /** Applies fromAddress/toAddress filters to a flat trace sequence.
    *
    * Besu reference: TraceFlatTransactionStep.java — both filters are AND semantics; an empty list means "no filter"
    * (all traces pass).
    */
  private def applyAddressFilter(
      traces: Seq[JValue],
      fromAddrs: Seq[Address],
      toAddrs: Seq[Address]
  ): Seq[JValue] =
    if fromAddrs.isEmpty && toAddrs.isEmpty then traces
    else
      traces.filter { trace =>
        val action = trace \ "action"
        val fromHex = (action \ "from") match
          case JString(s) => s.toLowerCase; case _ => ""
        val toHex = (action \ "to") match
          case JString(s) => s.toLowerCase; case _ => ""
        val fromOk = fromAddrs.isEmpty || fromAddrs.exists(a => fromHex == "0x" + a.toString.toLowerCase)
        val toOk = toAddrs.isEmpty || toAddrs.exists(a => toHex == "0x" + a.toString.toLowerCase)
        fromOk && toOk
      }

  /** trace_call's result for one call: every tracer `buildReplayResult` asks for runs the message on the same state. A
    * pre-check failure (deterministic, so the first run reports it) is -32000.
    */
  private def traceCallResult(
      callTx: TxArgs,
      resolved: ResolvedBlock,
      options: TraceOptions
  ): Either[JsonRpcError, JValue] =
    buildCallMessage(callTx, resolved.block).flatMap { msg =>
      var failure: Option[JsonRpcError] = None
      val json = buildReplayResultUnchecked(resolved.block, ByteString.empty, 0, options, frameTx = false)(tracer =>
        if failure.isEmpty then
          stxLedger
            .simulateCall(msg.stx, msg.header, callWorld(resolved, msg), msg.options, Some(tracer))
            .left
            .foreach(e => failure = Some(JsonRpcError.LogicError(e.message)))
      )
      failure.toLeft(json)
    }

  /** The world a call runs on: one of its own over the pending block's state (the pending world is the node's, shared
    * by its readers, and a call persists what it makes into the storage it runs on, B-662), or the state of the
    * resolved block, taken by that block's own header. The message's header, which the call runs under, is not the
    * header of any block.
    */
  private def callWorld(resolved: ResolvedBlock, msg: CallTxBuilder.CallMessage): InMemoryWorldStateProxy =
    resolved.pendingState
      .map(PendingScratch.over)
      .getOrElse(stxLedger.callWorld(stateOf = resolved.block.header, executing = msg.header))

  /** The message a trace call runs (go-ethereum `eth/tracers/api.go` `TraceCall`: `CallDefaults` with the RPC gas cap,
    * `ToMessage`, the base fee lowered to 0 for a zero-price message), built by the same [[CallTxBuilder]] as eth_call.
    * `from` defaults to the zero address, as in geth.
    */
  private def buildCallMessage(callTx: TxArgs, block: Block): Either[JsonRpcError, CallTxBuilder.CallMessage] =
    for
      _ <- callTx.validateForCall.left.map(_.toJsonRpcError)
      msg <- CallTxBuilder.build(
        callTx,
        block.header,
        None,
        Address(0),
        CallTxBuilder.callGas(callTx, gasCap),
        Map.empty,
        // geth TraceCall sets SkipExecutionGasCapCheck
        skipExecutionGasCap = true
      )
    yield msg
