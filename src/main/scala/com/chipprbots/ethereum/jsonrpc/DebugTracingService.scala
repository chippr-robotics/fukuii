package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.IO

import org.json4s.JNull
import org.json4s.JValue

import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.db.storage.TransactionMappingStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.FailureOutcome
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.HashOutcome
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.SuccessOutcome
import com.chipprbots.ethereum.ledger.AuthorizationReplay
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxyStorage
import com.chipprbots.ethereum.ledger.InvalidFrameTransaction
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.ledger.TxResult
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.CallTracer
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.PrecompiledContracts
import com.chipprbots.ethereum.vm.PrestateTracer
import com.chipprbots.ethereum.vm.StructLogTracer

/** Service implementing the debug_trace* family of JSON-RPC methods.
  *
  * Besu reference: ethereum/api/src/main/java/org/hyperledger/besu/ethereum/api/jsonrpc/internal/methods/
  *   - DebugTraceTransaction.java — debug_traceTransaction
  *   - DebugTraceBlock.java — debug_traceBlock (by hash)
  *   - DebugTraceBlockByNumber.java — debug_traceBlockByNumber
  *   - DebugTraceCall.java — debug_traceCall
  *
  * core-geth reference: eth/tracers/api.go
  *   - traceTx() — debug_traceTransaction
  *   - traceBlock() — debug_traceBlockByHash / debug_traceBlockByNumber
  *   - TraceCall() — debug_traceCall
  *   - TraceCallMany() — debug_traceCallMany
  *
  * Tracer selection follows core-geth convention: config.tracer absent or "" → StructLogTracer (default, opcode-level
  * structLog) config.tracer = "callTracer" → CallTracer (nested call tree) config.tracer = "prestateTracer" →
  * PrestateTracer (pre-tx state snapshot) any other string → unsupported; return error
  */
object DebugTracingService:

  /** The most blocks one debug_traceChain answers (`toBlock - fromBlock`). go-ethereum streams the range over a
    * subscription and holds no more than a bounded number of blocks in flight; this node answers in one response, with
    * every block's trace in memory, and a structLog or callTracer trace is far larger than the flat Parity trace of
    * trace_filter (which caps at 1000). So the cap is lower: 100 blocks. A longer range is asked for in pieces.
    */
  val MaxTraceChainRange: Long = 100L

  /** Tracer configuration, mirroring go-ethereum's eth/tracers/logger.Config.
    *
    * Field polarity intentionally mirrors go-ethereum exactly — memory/returnData are opt-IN (default off),
    * stack/storage are opt-OUT (default on). See execution-apis src/schemas/opcode-tracer.yaml `TraceConfig` for the
    * normative field names and defaults; every field here defaults to what go-ethereum returns when a caller sends no
    * config object at all (e.g. `debug_traceBlockByNumber(blockParam)` with no second argument).
    *
    * @param tracer
    *   optional named tracer; absent → default StructLogTracer
    * @param disableStorage
    *   suppress storage snapshots per step (StructLogTracer only). Default false (storage ON).
    * @param enableMemory
    *   include memory snapshots per step (StructLogTracer only). Default false (memory OFF) — capturing a full
    *   word-by-word memory snapshot on every opcode of every transaction is expensive, so this must stay opt-in to
    *   match go-ethereum.
    * @param disableStack
    *   suppress stack snapshots per step (unused; StructLogTracer always records stack)
    * @param onlyTopCall
    *   callTracer's `tracerConfig.onlyTopCall`: report the root frame only
    * @param withLog
    *   callTracer's `tracerConfig.withLog`: report the logs each frame emitted
    * @param enableReturnData
    *   include the frame's return data buffer (the output of its latest subcall) at each step where it is not empty
    *   (StructLogTracer only)
    */
  case class TraceConfig(
      tracer: Option[String] = None,
      disableStorage: Boolean = false,
      enableMemory: Boolean = false,
      disableStack: Boolean = false,
      enableReturnData: Boolean = false,
      onlyTopCall: Boolean = false,
      withLog: Boolean = false
  )

  /** What a tracer needs about the transaction it traces, which the execution hooks do not tell it: the address a
    * contract-creating transaction creates, and how many logs the block's earlier transactions emitted (the
    * callTracer's log `index` is the receipt's `logIndex`; for debug_traceCall, where no receipt exists, it starts at
    * zero). The gas a root frame starts with is no longer needed: a frame halted by an undefined opcode now reports its
    * step from the state it halts (`ExecutionTracer.onUndefinedOpcode`, B-690).
    */
  final case class TracedTx(
      rootCreateAddress: Option[Address] = None,
      logIndexBase: BigInt = 0
  )

  object TracedTx:
    def of(stx: SignedTransactionWithSender, logIndexBase: BigInt): TracedTx =
      TracedTx(
        Option.when(stx.tx.tx.receivingAddress.isEmpty)(CallErrors.createAddress(stx.senderAddress, stx.tx.tx.nonce)),
        logIndexBase
      )

  case class TraceTransactionRequest(txHash: ByteString, config: TraceConfig = TraceConfig())
  case class TraceTransactionResponse(result: JValue)

  /** debug_traceCall: go-ethereum's `TraceCallConfig` is the trace config plus `stateOverrides` and `blockOverrides`,
    * which are applied before the call is traced, as eth_call applies them (decoded by [[CallOverridesJson]]).
    */
  case class TraceCallRequest(
      call: TxArgs,
      block: BlockParam,
      config: TraceConfig = TraceConfig(),
      stateOverrides: Option[Map[Address, EthSimulateService.StateOverride]] = None,
      blockOverrides: Option[EthSimulateService.BlockOverrides] = None
  )
  case class TraceCallResponse(result: JValue)

  case class TraceCallManyRequest(calls: Seq[(TxArgs, TraceConfig)], block: BlockParam)
  case class TraceCallManyResponse(results: Seq[JValue])

  case class TraceBlockByHashRequest(blockHash: ByteString, config: TraceConfig = TraceConfig())
  case class TraceBlockByHashResponse(results: Seq[TxTraceResult])

  case class TraceBlockByNumberRequest(block: BlockParam, config: TraceConfig = TraceConfig())
  case class TraceBlockByNumberResponse(results: Seq[TxTraceResult])

  /** One transaction's trace result within a block-level trace (debug_traceBlockByHash / debug_traceBlockByNumber). The
    * execution-apis / hive openrpc-tracer.json schema requires each array entry to carry BOTH `txHash` and `result` —
    * go-ethereum's traceBlock wraps every per-tx trace the same way so callers can correlate a result with the
    * transaction that produced it without re-deriving hashes.
    */
  case class TxTraceResult(txHash: ByteString, result: JValue, error: Option[String] = None)

  /** debug_intermediateRoots params — block hash, optional trace config (ignored for root computation). */
  case class IntermediateRootsRequest(blockHash: ByteString, config: TraceConfig = TraceConfig())
  case class IntermediateRootsResponse(roots: Seq[ByteString])

  /** debug_traceChain params — block range + optional tracer config. Only valid over WebSocket (method returns a
    * subscription ID).
    */
  case class TraceChainRequest(fromBlock: BlockParam, toBlock: BlockParam, config: TraceConfig = TraceConfig())
  case class TraceChainBlockResult(block: BigInt, blockHash: ByteString, traces: Seq[TxTraceResult])

class DebugTracingService(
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

  import DebugTracingService.*

  implicit private val blockchainConfig: BlockchainConfig = chainConfig

  /** Implements debug_traceTransaction.
    *
    * Besu reference: DebugTraceTransaction.java — looks up block, replays prior txs via
    * BlockReplay.beforeTransactionInBlock(), then runs the target tx with DebugOperationTracer.
    *
    * core-geth reference: api.go TraceTransaction() → traceTx().
    *
    * Algorithm:
    *   1. Look up block containing txHash via TransactionMappingStorage 2. Recover senders for all txs in block 3.
    *      Advance world state to txIndex via advanceWorldToTx (replay of prior txs) 4. Run the target tx with the
    *      chosen tracer 5. Return tracer.getResult
    *
    * Both the earlier transactions and the target run as block import ran them, on every fork (B-1271).
    */
  def traceTransaction(req: TraceTransactionRequest): ServiceResponse[TraceTransactionResponse] =
    replaying(req.txHash) { (block, txIndex, targetStx, world) =>
      // the logs of the block's earlier transactions are the receipts' (a block has them stored)
      val logsBefore =
        if !req.config.withLog then BigInt(0)
        else
          blockchainReader
            .getReceiptsByHash(block.header.hash)
            .map(_.take(txIndex).map(r => BigInt(r.logs.size)).sum)
            .getOrElse(BigInt(0))
      val tracer = minedTracer(req.config, targetStx, block.header, world, logsBefore)
      replayOrInvalid(targetStx, block.header, world, tracer).map(_ => TraceTransactionResponse(tracer.getResult))
    }

  /** Runs `run` with a mined transaction of the canonical chain, its block and index, and the state just before it,
    * which `advance` finds. A block `refuse` has an error for is not replayed.
    */
  private def replaying[A](
      txHash: ByteString,
      refuse: (Block, Int) => Option[JsonRpcError] = (_, _) => None,
      advance: (BlockHeader, Seq[SignedTransactionWithSender], Int, BlockHeader) => InMemoryWorldStateProxy =
        stxLedger.advanceWorldToTx(_, _, _, _)
  )(
      run: (Block, Int, SignedTransactionWithSender, InMemoryWorldStateProxy) => Either[JsonRpcError, A]
  ): ServiceResponse[A] =
    StateRead
      .reading {
        for
          found <- CanonicalTxLookup(transactionMappingStorage, blockchainReader, txHash)
            .toRight(JsonRpcError.LogicError("Transaction not found"))
          CanonicalTxLookup.Found(block, txIndex) = found
          _ <- refuse(block, txIndex).toLeft(())
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.LogicError("Parent block not found"))
          stxs = SignedTransactionWithSender.getSignedTransactionsOfBlock(block.header, block.body.transactionList)
          _ <- Either.cond(
            txIndex >= 0 && txIndex < stxs.length,
            (),
            JsonRpcError.InvalidParams(s"Transaction index $txIndex out of range")
          )
          // a transaction whose sender does not recover is left out of `stxs`, which moves those after it
          _ <- Either.cond(
            stxs(txIndex).tx.hash.value == txHash,
            (),
            JsonRpcError.LogicError("the block's transactions could not all be replayed")
          )
          world = advance(block.header, stxs, txIndex, parentHeader)
          result <- run(block, txIndex, stxs(txIndex), world)
        yield result
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** What a mined transaction failed of (B-1279), found by running it and the block's transactions before it again as
    * import ran them, as every trace does (`StxLedger.replayTransaction`).
    *
    * It is refused where it would spend more than [[TxFailure.MaxGas]], given up when `clock` says so, wherever in the
    * block it is by then, and not told where the replay did not end as the receipt says the transaction did.
    */
  def failureOf(txHash: ByteString, clock: ReplayClock): ServiceResponse[TxFailure] =
    replayingBounded(txHash, clock) { (block, txIndex, stx, world) =>
      val tracer = new FailureTracer(clock)
      val result = stxLedger.replayTransaction(stx, block.header, world, Some(tracer))
      val failure =
        if tracer.frames.nonEmpty then Some(TxFailure(TxFailure.Kind.Frames, "a frame failed", frames = tracer.frames))
        else
          result.vmError.map(TxFailure.of(stx.tx.tx, _, result.vmReturnData, tracer, toPrecompile(stx, block.header)))
      if !asRecorded(block, txIndex, result, failed = failure.isDefined) then
        Left(JsonRpcError.LogicError(NotAsRecorded))
      else failure.toRight(JsonRpcError.LogicError("it did not fail"))
    }

  /** What the EIP-7702 authorizations of a mined transaction did (B-1302), found and bounded as [[failureOf]] is. */
  def authorizationsOf(txHash: ByteString, clock: ReplayClock): ServiceResponse[Vector[AuthorizationReplay.Seen]] =
    replayingBounded(txHash, clock) { (block, txIndex, stx, world) =>
      val replay =
        stxLedger.replayAuthorizations(stx, block.header, world, Some(new ClockTracer(clock)), () => clock.check())
      Either.cond(
        asRecorded(block, txIndex, replay.result, failed = replay.result.vmError.isDefined),
        replay.seen,
        JsonRpcError.LogicError(NotAsRecorded)
      )
    }

  private val NotAsRecorded = "run again here it did not end as its receipt says it did"

  /** Whether a replay ended as the receipt says the transaction did. */
  private def asRecorded(block: Block, txIndex: Int, result: TxResult, failed: Boolean): Boolean =
    receiptOf(block, txIndex).exists { (receipt, before) =>
      val status = receipt.postTransactionStateHash match
        case FailureOutcome => failed
        case SuccessOutcome => !failed
        case HashOutcome(_) => true // before EIP-658 a receipt has no status
      status && result.gasUsed == receipt.cumulativeGasUsed - before
    }

  /** [[replaying]] within what one lookup may spend: [[TxFailure.MaxGas]], and the time of `clock`. */
  private def replayingBounded[A](txHash: ByteString, clock: ReplayClock)(
      run: (Block, Int, SignedTransactionWithSender, InMemoryWorldStateProxy) => Either[JsonRpcError, A]
  ): ServiceResponse[A] =
    def refuse(block: Block, txIndex: Int): Option[JsonRpcError] =
      clock.check()
      receiptOf(block, txIndex) match
        case None => Some(JsonRpcError.LogicError("this node does not hold its receipt"))
        case Some((_, before)) =>
          val gas = before + block.body.transactionList(txIndex).tx.gasLimit.value
          Option.when(gas > TxFailure.MaxGas)(
            JsonRpcError.LogicError(
              s"it takes $gas gas to run the block again up to it, more than ${TxFailure.MaxGas}"
            )
          )

    def advance(
        header: BlockHeader,
        stxs: Seq[SignedTransactionWithSender],
        txIndex: Int,
        parent: BlockHeader
    ): InMemoryWorldStateProxy =
      val watch = Some(new ClockTracer(clock))
      stxs.take(txIndex).foldLeft(stxLedger.advanceWorldToTx(header, stxs, 0, parent)) { (world, stx) =>
        clock.check() // a transfer runs no instruction that would
        stxLedger.replayTransaction(stx, header, world, watch).worldState
      }

    replaying(txHash, refuse, advance) { (block, txIndex, stx, world) =>
      clock.check()
      run(block, txIndex, stx, world)
    }.recover {
      case TxFailure.TooLong          => Left(JsonRpcError.LogicError(TxFailure.GaveUp))
      case e: InvalidFrameTransaction => Left(JsonRpcError.LogicError(e.getMessage))
    }

  private def toPrecompile(stx: SignedTransactionWithSender, header: BlockHeader): Boolean =
    val config = EvmConfig.forBlock(header.number.value, header.unixTimestamp, blockchainConfig)
    stx.tx.tx.receivingAddress.exists(PrecompiledContracts.getContracts(config, header).contains)

  /** The receipt of transaction `txIndex` of `block`, and the gas the block had used before it. */
  private def receiptOf(block: Block, txIndex: Int): Option[(Receipt, BigInt)] =
    for
      receipts <- blockchainReader.getReceiptsByHash(block.header.hash)
      receipt <- receipts.lift(txIndex)
    yield (receipt, receipts.lift(txIndex - 1).fold(BigInt(0))(_.cumulativeGasUsed))

  /** Implements debug_traceCall.
    *
    * Besu reference: DebugTraceCall.java — uses BlockReplay to obtain world state at the given block tag, constructs a
    * synthetic SignedTransactionWithSender, then calls processTracing.
    *
    * core-geth reference: api.go TraceCall() → traceTx().
    */
  def traceCall(req: TraceCallRequest): ServiceResponse[TraceCallResponse] =
    StateRead
      .reading {
        for
          resolved <- resolveBlock(req.block).left.map(blockNotFound(req.block))
          // a pending block whose state went stale is "pending state is not available" (B-659)
          response <- StateRead.guardingPending(pendingSource, resolved) {
            for
              prepared <- prepareCall(req.call, resolved, req.stateOverrides, req.blockOverrides)
              (msg, world) = prepared
              tracer = selectTracer(req.config, resolved.pendingState, tracedTx(req.call, msg, world))
              _ <- runTracedCall(msg, world, tracer)
            yield TraceCallResponse(tracer.getResult)
          }
        yield response
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements debug_traceCallMany.
    *
    * core-geth reference: api.go TraceCallMany() — executes a list of (call, traceConfig) pairs sequentially against
    * the same block context, threading world state between calls.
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
            // Execute calls sequentially. World state is not threaded (each call sees
            // the block's state), matching core-geth TraceCallMany behaviour.
            val results: Seq[JValue] = req.calls.map { case (callTx, config) =>
              prepareCall(callTx, resolved, None, None)
                .flatMap { case (msg, world) =>
                  val tracer = selectTracer(config, resolved.pendingState, tracedTx(callTx, msg, world))
                  runTracedCall(msg, world, tracer).map(_ => tracer.getResult)
                }
                .getOrElse(org.json4s.JNull)
            }
            Right(TraceCallManyResponse(results))
          }
        yield response
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements debug_traceBlockByHash.
    *
    * Besu reference: DebugTraceBlock.java — iterates block transactions, for each one calls
    * BlockReplay.beforeTransactionInBlock() then processTracing.
    *
    * core-geth reference: api.go traceBlock() — calls traceTx() per transaction.
    */
  def traceBlockByHash(req: TraceBlockByHashRequest): ServiceResponse[TraceBlockByHashResponse] =
    StateRead
      .reading {
        for
          _ <- cutoffFirstByHash(req.blockHash) // spec 018 C9 d7: 4444 below the history cutoff
          block <- blockchainReader
            .getBlockByHash(BlockHash(req.blockHash))
            .toRight(JsonRpcError.LogicError(s"Block not found for hash ${req.blockHash.toHex}"))
          result <- traceAllTxsInBlock(block, req.config)
        yield TraceBlockByHashResponse(result)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** Implements debug_traceBlockByNumber.
    *
    * Besu reference: DebugTraceBlockByNumber.java — same as DebugTraceBlock but resolves by number.
    *
    * core-geth reference: api.go TraceBlockByNumber() → traceBlock().
    */
  def traceBlockByNumber(req: TraceBlockByNumberRequest): ServiceResponse[TraceBlockByNumberResponse] =
    StateRead
      .reading {
        for
          _ <- cutoffFirst(req.block) // spec 018 C9 d7: 4444 below the history cutoff
          resolved <- resolveBlock(req.block)
          result <- traceAllTxsInBlock(resolved.block, req.config)
        yield TraceBlockByNumberResponse(result)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  // ─── Helpers ──────────────────────────────────────────────────────────────────

  /** Replays all transactions in a block, each once ([[BlockReplay]]), returning one trace result per tx, each tagged
    * with its tx hash.
    */
  private def traceAllTxsInBlock(block: Block, config: TraceConfig): Either[JsonRpcError, Seq[TxTraceResult]] =
    blockchainReader
      .getBlockHeaderByHash(block.header.parentHash)
      .toRight(JsonRpcError.LogicError("Parent block header not found"))
      .map(traceEachTx(block, _, config))

  private def traceEachTx(block: Block, parentHeader: BlockHeader, config: TraceConfig): Seq[TxTraceResult] =
    var logsBefore = BigInt(0)
    BlockReplay(stxLedger, block, parentHeader) { (stx, _, world) =>
      val tracer = minedTracer(config, stx, block.header, world, logsBefore)
      replayOrInvalid(stx, block.header, world, tracer) match
        case Right(txResult) =>
          if config.withLog then logsBefore += txResult.logs.size
          (TxTraceResult(stx.tx.hash.value, tracer.getResult), txResult.worldState)
        // a frame transaction with no receipt has no trace: its entry carries the error and the world stays as it was
        // (execution-apis PR-909)
        case Left(error) => (TxTraceResult(stx.tx.hash.value, JNull, Some(error.message)), world)
    }

  /** The replay of one transaction, with a frame transaction that is invalid on replay (it has no receipt, so no trace)
    * turned into an error (execution-apis PR-909).
    */
  private def replayOrInvalid(
      stx: SignedTransactionWithSender,
      header: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  ): Either[JsonRpcError, TxResult] =
    try Right(stxLedger.replayTransaction(stx, header, world, Some(tracer)))
    catch
      case e: InvalidFrameTransaction =>
        log.error(
          s"Replay diverged from import: frame transaction ${e.txHash} of block ${header.number} (${header.hashAsHexString}) is " +
            s"invalid on replay (${e.reason}); a stored block cannot hold one, so its trace is an error"
        )
        Left(JsonRpcError.LogicError(e.getMessage))

  /** [[selectTracer]] for a mined transaction. The prestateTracer is told of the accounts it touches outside its calls,
    * as go-ethereum's `OnTxStart` looks them up (eth/tracers/native/prestate.go): the block's coinbase, the address a
    * creation makes, the delegation target of the recipient, and the EIP-7702 authorities. An authorization that names
    * another chain is left out, where go-ethereum lists its signer: execution never reads that account. A frame
    * transaction's hooks name what it touches themselves.
    */
  private def minedTracer(
      config: TraceConfig,
      stx: SignedTransactionWithSender,
      header: BlockHeader,
      world: InMemoryWorldStateProxy,
      logsBefore: BigInt
  ): ExecutionTracer =
    val traced = TracedTx.of(stx, logsBefore)
    if !config.tracer.contains("prestateTracer") then selectTracer(config, Some(world), traced)
    else
      val alsoTouched = stx.tx.tx match
        case _: FrameTransaction => Nil
        case tx =>
          val evmConfig = EvmConfig.forBlock(header.number.value, header.unixTimestamp, blockchainConfig)
          val delegate =
            if evmConfig.eip7702Enabled then
              tx.receivingAddress.flatMap(to => evmConfig.delegationTarget(world.getCode(to)))
            else None
          val authorities = tx match
            case sct: SetCodeTransaction => sct.authorizationList.flatMap(stxLedger.recoverAuthority)
            case _                       => Nil
          Address(header.beneficiary) +: (traced.rootCreateAddress.toSeq ++ delegate ++ authorities)
      new PrestateTracer[InMemoryWorldStateProxy, InMemoryWorldStateProxyStorage](world, alsoTouched = alsoTouched)

  /** Selects and constructs a tracer based on config.tracer.
    *
    * core-geth reference: tracers/tracers.go — defaultTracer, "callTracer", "prestateTracer".
    *
    * StructLogTracer is the default (absent or empty tracer name), matching Besu and core-geth. PrestateTracer requires
    * a pre-execution world snapshot; supply via the preWorld param.
    *
    * @param config
    *   trace configuration selecting the tracer type
    * @param preWorld
    *   pre-execution world state (required for prestateTracer, ignored otherwise)
    * @param tx
    *   what the callTracer needs about the transaction (ignored by the other tracers)
    */
  private def selectTracer(
      config: TraceConfig,
      preWorld: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy],
      tx: TracedTx
  ): ExecutionTracer =
    config.tracer.filterNot(_.isEmpty) match
      case None | Some("structLogger") =>
        new StructLogTracer(
          enableMemory = config.enableMemory,
          enableStorage = !config.disableStorage,
          enableReturnData = config.enableReturnData
        )
      case Some("callTracer") =>
        new CallTracer(config.onlyTopCall, config.withLog, tx.logIndexBase, tx.rootCreateAddress)
      case Some("prestateTracer") =>
        // PrestateTracer requires the pre-execution world; fall back to StructLogTracer if unavailable
        preWorld match
          case Some(world) =>
            new PrestateTracer[
              com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy,
              com.chipprbots.ethereum.ledger.InMemoryWorldStateProxyStorage
            ](world)
          case None =>
            new StructLogTracer(
              enableMemory = config.enableMemory,
              enableStorage = !config.disableStorage,
              enableReturnData = config.enableReturnData
            )
      case Some(_) =>
        // Unsupported tracer name — fall back to StructLogTracer
        new StructLogTracer(
          enableMemory = config.enableMemory,
          enableStorage = !config.disableStorage,
          enableReturnData = config.enableReturnData
        )

  /** Implements debug_intermediateRoots.
    *
    * core-geth reference: eth/tracers/api.go IntermediateRoots() — for each tx in block, execute it and call
    * statedb.IntermediateRoot(deleteEmptyObjects) to get the state root after that tx. Returns [] if block is genesis.
    * Returns partial list if a tx errors (non-fatal per geth).
    *
    * Besu: no direct equivalent — this is a geth/ETC-specific debug method.
    *
    * Algorithm:
    *   1. Resolve block by hash (also check bad-block store — not implemented, skip) 2. Get parent block state root 3.
    *      Run each transaction again as block import ran it, on every fork ([[BlockReplay]]) 4. Return the state root
    *      after each
    *
    * The first root has the block's preamble in it (EIP-4788, EIP-2935, the DAO drain), as go-ethereum's
    * `PreExecution`. The last has nothing of what follows the transactions: neither go-ethereum nor core-geth pays the
    * miner's and the ommers' reward, the withdrawals or the request system calls here, so where a block has any of
    * these its last root is not its header's.
    */
  def intermediateRoots(req: IntermediateRootsRequest): ServiceResponse[IntermediateRootsResponse] =
    StateRead
      .reading {
        for
          block <- blockchainReader
            .getBlockByHash(BlockHash(req.blockHash))
            .toRight(JsonRpcError.LogicError(s"Block not found for hash ${req.blockHash.toHex}"))
          _ <- Either.cond(
            block.header.number.value > 0,
            (),
            JsonRpcError.LogicError("Genesis block is not traceable")
          )
          parentHeader <- blockchainReader
            .getBlockHeaderByHash(block.header.parentHash)
            .toRight(JsonRpcError.LogicError("Parent block header not found"))
          roots = BlockReplay(stxLedger, block, parentHeader) { (stx, _, world) =>
            val txResult = stxLedger.replayTransaction(stx, block.header, world, tracer = None)
            // The next transaction runs on the persisted world: a storage that stages its writes takes one line of
            // worlds, never two from the same one.
            val persisted = InMemoryWorldStateProxy.persistState(txResult.worldState)
            (persisted.stateRootHash, persisted)
          }
        yield IntermediateRootsResponse(roots)
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** One block of debug_traceChain, on its parent's state. A read of that state that the disk moved under is run again
    * on a fresh view, the whole block of it ([[StateRead.answering]]), so one stale read does not fail the range; a
    * state that stays unreadable ends the range with the error [[StateRead.unavailable]] says.
    */
  private def traceChainBlock(
      blockNum: Long,
      config: TraceConfig
  ): Either[JsonRpcError, Option[TraceChainBlockResult]] =
    // One scope of reads for each attempt at a block of the range: the state the block is traced on is its parent's,
    // which is behind the head, and is held for this block and no longer. The block is looked up inside it.
    StateRead.answering {
      val found =
        for
          block <- blockchainReader.getBlockByNumber(blockchainReader.getBestBranch, blockNum)
          parentHeader <- blockchainReader.getBlockHeaderByHash(block.header.parentHash)
        yield
          val traces = traceEachTx(block, parentHeader, config)
          TraceChainBlockResult(block.header.number.value, block.header.hash.value, traces)
      Right(found)
    }

  /** Returns traced results for all blocks in [fromBlock+1, toBlock], one entry per block. Used by debug_traceChain
    * (streaming via WebSocket).
    *
    * core-geth reference: eth/tracers/api.go traceChain() — parallel goroutines per block. We use sequential execution
    * here to avoid concurrent world-state access.
    */
  def traceChainBlockRange(
      fromBlock: BlockParam,
      toBlock: BlockParam,
      config: TraceConfig
  ): IO[Either[JsonRpcError, Seq[TraceChainBlockResult]]] =
    StateRead
      .ranging {
        for
          fromResolved <- resolveBlock(fromBlock)
          toResolved <- resolveBlock(toBlock)
          fromNum = fromResolved.block.header.number.toLong
          toNum = toResolved.block.header.number.toLong
          _ <- Either.cond(toNum > fromNum, (), JsonRpcError.InvalidParams("end block must come after start block"))
          _ <- Either.cond(
            toNum - fromNum <= MaxTraceChainRange,
            (),
            JsonRpcError.InvalidParams(s"Requested range exceeds max of $MaxTraceChainRange blocks")
          )
          results <- ((fromNum + 1) to toNum).foldLeft[Either[JsonRpcError, Vector[TraceChainBlockResult]]](
            Right(Vector.empty)
          ) { case (acc, blockNum) =>
            acc.flatMap(done => traceChainBlock(blockNum, config).map(done ++ _))
          }
        yield results
      }
      .recover { case _: MissingNodeException =>
        Left(JsonRpcError.NodeNotFound)
      }

  /** go-ethereum's `blockByNumber` names a number that is no block `block #N not found`, a plain error (-32000); the
    * resolver's `-32602 Block N not found` is what the other debug_trace methods have always answered, so only
    * debug_traceCall maps it (execution-apis `calltracer-invalid-block`).
    */
  private def blockNotFound(param: BlockParam)(e: JsonRpcError): JsonRpcError = param match
    case BlockParam.WithNumber(n) if e.code == JsonRpcError.InvalidParams().code && e.message.startsWith("Block ") =>
      JsonRpcError.LogicError(s"block #$n not found")
    case _ => e

  /** The message a trace call runs (go-ethereum `eth/tracers/api.go` `TraceCall`: the block and state overrides, then
    * `CallDefaults` with the RPC gas cap, `ToMessage`, the base fee lowered to 0 for a zero-price message), built with
    * the world it runs on by the same [[CallTxBuilder.prepareWithOverrides]] as eth_call. `from` defaults to the zero
    * address, as in geth; the call is run without the execution gas cap check (`SkipExecutionGasCapCheck`).
    */
  private def prepareCall(
      callTx: TxArgs,
      resolved: ResolvedBlock,
      stateOverrides: Option[Map[Address, EthSimulateService.StateOverride]],
      blockOverrides: Option[EthSimulateService.BlockOverrides]
  ): Either[JsonRpcError, (CallTxBuilder.CallMessage, InMemoryWorldStateProxy)] =
    for
      _ <- callTx.validateForCall.left.map(_.toJsonRpcError)
      prepared <- CallTxBuilder.prepareWithOverrides(
        stxLedger,
        callTx,
        resolved.block.header,
        resolved.pendingState,
        stateOverrides,
        blockOverrides,
        Address(0),
        CallTxBuilder.callGas(callTx, gasCap),
        skipExecutionGasCap = true
      )
    yield prepared

  /** What the callTracer needs about a traced call: a contract-creating call creates at the sender's nonce (the call's
    * own, else the account's in the world it runs on, as geth's `ToTransaction` and `CallDefaults` take it); its log
    * index starts at zero, as no receipt exists.
    */
  private def tracedTx(callTx: TxArgs, msg: CallTxBuilder.CallMessage, world: InMemoryWorldStateProxy): TracedTx =
    val sender = msg.stx.senderAddress
    TracedTx
      .of(msg.stx, logIndexBase = 0)
      .copy(rootCreateAddress = Option.when(callTx.to.isEmpty) {
        val nonce = callTx.nonce.getOrElse(
          Option(world)
            .flatMap(_.getAccount(sender))
            .map(_.nonce.toBigInt)
            .getOrElse(blockchainConfig.accountStartNonce.toBigInt)
        )
        CallErrors.createAddress(sender, nonce)
      })

  /** Runs the prepared message under `tracer`; a pre-check failure (geth `preCheck` / `buyGas` / intrinsic gas) is
    * -32000.
    */
  private def runTracedCall(
      msg: CallTxBuilder.CallMessage,
      world: InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  ): Either[JsonRpcError, TxResult] =
    stxLedger
      .simulateCall(msg.stx, msg.header, world, msg.options, Some(tracer))
      .left
      .map(e => JsonRpcError.LogicError(e.message))
      .map(_.txResult)
