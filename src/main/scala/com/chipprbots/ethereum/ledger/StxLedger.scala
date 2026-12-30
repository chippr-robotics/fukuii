package com.chipprbots.ethereum.ledger

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.MptStorageDecorator
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.SetCodeAuthorization
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.nodebuilder.BlockchainConfigBuilder
import com.chipprbots.ethereum.transactions.ForkPoint
import com.chipprbots.ethereum.transactions.TxTypeGate
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.CodeStoreOutOfGas
import com.chipprbots.ethereum.vm.EvmConfig
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.OutOfGas
import com.chipprbots.ethereum.vm.ProgramError
import com.chipprbots.ethereum.vm.ProgramErrorText
import com.chipprbots.ethereum.vm.RevertOccurs

class StxLedger(
    blockchainReader: BlockchainReader,
    evmCodeStorage: EvmCodeStorage,
    blockPreparator: BlockPreparator,
    configBuilder: BlockchainConfigBuilder
) extends Logger:
  import configBuilder.*

  /** Runs `stx` on the bare VM: the upfront charge at `gasPrice`, the intrinsic cost, and the top-level frame, with no
    * transaction-level settlement after it. What eth_call, eth_createAccessList, GraphQL `call`, the eth_estimateGas
    * pre-check, debug_traceCall and trace_call/_callMany run. At an Amsterdam block that frame already carries
    * EIP-2780's recipient-creation and delegation-access charges and EIP-8037's state-gas reservoir (`ProgramContext`),
    * and EIP-7708's transfer logs (`VM`). What it does not do, and block execution
    * (`BlockPreparator.executeTransaction`) does:
    *   - apply and charge an EIP-7702 authorization list (the calls built from RPC arguments carry none);
    *   - charge the calldata floor (EIP-7623 from Prague, EIP-7976 / EIP-7981 at Amsterdam): `gasUsed` is the gas
    *     execution took, never raised to the floor, and a gas limit below the floor is run rather than refused;
    *   - refund the sender, pay the coinbase, delete self-destructed (EIP-8246 at Amsterdam) and empty touched
    *     accounts.
    *
    * Mined transactions are replayed by [[replayTransaction]] instead, which at Amsterdam does all of that.
    */
  def simulateTransaction(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy
  ): TxResult = simulateTransactionWithTracer(stx, blockHeader, world, tracer = None)

  /** Re-executes a transaction that a stored block carries, for the trace and debug RPCs (debug_traceTransaction,
    * debug_traceBlockBy*, debug_intermediateRoots, debug_traceChain, trace_transaction, trace_block, trace_replay*), on
    * `world`, the state just before it in that block ([[advanceWorldToTx]]).
    *
    * In an Amsterdam block it runs as block import ran it, through `BlockPreparator.executeTransaction`, with the
    * tracer on the top-level frame. So the replay applies and charges the EIP-7702 authorization list with EIP-2780's
    * execution and EIP-8037's state gas (and keeps delegations through an in-frame failure), charges the calldata floor
    * (EIP-7976 / EIP-7981), settles EIP-8037 / EIP-7778's accounting, refunds the sender, pays the coinbase, and
    * applies EIP-8246's balance-keeping SELFDESTRUCT and EIP-161's deletions. The world it hands on is the block's own,
    * and the gas the tracer is told at the end is the receipt's, as go-ethereum's tracers report `receipt.GasUsed`.
    *
    * A block before Amsterdam, and every ETC block, replays exactly as every replay did before WI-14: the bare VM of
    * [[simulateTransaction]] / [[simulateTransactionWithTracer]], so that output does not move. That path does none of
    * the settlement above (see [[simulateTransaction]]), which docs/specifications/GLAMSTERDAM.md sets out.
    */
  def replayTransaction(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: Option[ExecutionTracer]
  ): TxResult =
    if !blockchainConfig.isAmsterdamTimestamp(blockHeader.unixTimestamp) then
      tracer match
        case Some(t) => simulateTransactionWithTracer(stx, blockHeader, world, t)
        case None    => simulateTransaction(stx, blockHeader, world)
    else
      val tx = stx.tx.tx
      val sender = stx.senderAddress
      // What block execution does before each transaction (BlockPreparator.executeTransactions): the sender exists.
      val worldWithSender =
        world.saveAccount(sender, world.getAccount(sender).getOrElse(Account.empty(blockchainConfig.accountStartNonce)))
      // A frame transaction has no top-level call: its frame loop starts and ends the trace itself (PR-909).
      val framed = tx.isInstanceOf[FrameTransaction]
      if !framed then tracer.foreach(_.onTxStart(sender, tx.receivingAddress, tx.gasLimit.value, tx.value, tx.payload))
      val result = blockPreparator.executeTransaction(stx.tx, sender, blockHeader, worldWithSender, tracer = tracer)
      if !framed then
        tracer.foreach(
          _.onTxEnd(result.gasUsed, result.vmReturnData, result.vmError.map(ProgramErrorText.vmErrorMessage))
        )
      result

  /** Re-executes a transaction that a stored block carries as block import executed it, on every fork of both chain
    * families, where [[replayTransaction]] does so from Amsterdam only: the authorization list, the refund of unused
    * gas, the fee to the coinbase, the calldata floor and the deletions are all done. So the world it hands on is the
    * one the block's next transaction ran on, and its gas and error are the receipt's (B-1279).
    *
    * @param world
    *   the state just before it: [[advanceWorldToTx]] to index 0, then this for each earlier transaction
    * @throws InvalidFrameTransaction
    *   where a frame transaction is invalid here, which no imported block's is
    */
  def replayAsImported(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: Option[ExecutionTracer]
  ): TxResult =
    val sender = stx.senderAddress
    // as BlockPreparator.executeTransactions: the sender exists, but a frame transaction is handed the world as it is
    val start = stx.tx.tx match
      case _: FrameTransaction => world
      case _ =>
        world.saveAccount(
          sender,
          world.getAccount(sender).getOrElse(Account.empty(blockchainConfig.accountStartNonce))
        )
    blockPreparator.executeTransaction(stx.tx, sender, blockHeader, start, tracer = tracer)

  /** Like `simulateTransaction` but threads an optional EVM tracer into the run. Used by `debug_traceTransaction` /
    * `debug_traceCall` to capture per-opcode structLog entries. The sim still honors world / blockHeader so the trace
    * reflects post-block state (historical replay requires archive mode).
    */
  def simulateTransactionWithTracer(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: Option[ExecutionTracer]
  ): TxResult =
    val result = runSimulated(stx, blockHeader, world, tracer)
    val totalGasToRefund =
      blockPreparator.calcTotalGasToRefund(stx.tx, result, blockHeader.number.value, blockHeader.unixTimestamp)

    TxResult(
      result.world,
      stx.tx.tx.gasLimit.value - totalGasToRefund,
      result.logs,
      result.returnData,
      result.error
    )

  /** Runs `stx` against `world`, which the caller hands in, and hands back the raw [[PR]].
    *
    * [[simulateTransactionWithTracer]] narrows this to a [[TxResult]]; [[binarySearchGasEstimation]] needs the
    * un-narrowed result because it reads `codeDepositShortfall`, which deliberately does not exist on `TxResult` —
    * keeping it off the type that block execution and the receipt path consume is what makes it impossible for the flag
    * to influence consensus.
    */
  private def runSimulated(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: Option[ExecutionTracer]
  ): PR =
    val tx = stx.tx

    // The world is the caller's, always (spec 018, B-211): a world taken here by `blockHeader` would be right only when
    // that is a block's own header, and a message call's is not ([[callWorld]]).
    val senderAddress = stx.senderAddress
    val world2 =
      if world.getAccount(senderAddress).isEmpty then
        world.saveAccount(senderAddress, Account.empty(blockchainConfig.accountStartNonce))
      else world

    val worldForTx = blockPreparator.updateSenderAccountBeforeExecution(tx, senderAddress, world2)
    blockPreparator.runVM(tx, senderAddress, blockHeader, worldForTx, tracer = tracer)

  /** Like [[simulateTransaction]] but attaches a tracer and fires the tx-level lifecycle hooks.
    *
    * Besu reference: DebugTraceTransaction.java — creates DebugOperationTracer, passes via processTracing core-geth
    * reference: eth/tracers/api.go traceTx() — wraps evm.Config.Tracer, calls CaptureStart/CaptureEnd
    *
    * Caller is responsible for selecting the tracer and extracting [[tracer.getResult]] afterwards.
    */
  def simulateTransactionWithTracer(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  ): TxResult = stx.tx.tx match
    // EIP-8141: a frame transaction (only ever one replayed from a block; no RPC builds one) runs the block's frame loop,
    // so the world the replay hands on is the one import produced. The tracer sees every frame (execution-apis PR-909):
    // the frame loop tells it the transaction's start and end itself, with the receipt's figures.
    case _: FrameTransaction =>
      blockPreparator.executeTransaction(stx.tx, stx.senderAddress, blockHeader, world, tracer = Some(tracer))
    case _ => simulateSingleCallWithTracer(stx, blockHeader, world, tracer)

  private def simulateSingleCallWithTracer(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      tracer: ExecutionTracer
  ): TxResult =
    val tx = stx.tx

    val senderAddress = stx.senderAddress
    val world2 =
      if world.getAccount(senderAddress).isEmpty then
        world.saveAccount(senderAddress, Account.empty(blockchainConfig.accountStartNonce))
      else world

    val worldForTx = blockPreparator.updateSenderAccountBeforeExecution(tx, senderAddress, world2)
    tracer.onTxStart(senderAddress, tx.tx.receivingAddress, tx.tx.gasLimit.value, tx.tx.value, tx.tx.payload)
    val result = blockPreparator.runVMWithTracer(tx, senderAddress, blockHeader, worldForTx, tracer)
    val totalGasToRefund =
      blockPreparator.calcTotalGasToRefund(tx, result, blockHeader.number.value, blockHeader.unixTimestamp)
    val gasUsed = tx.tx.gasLimit.value - totalGasToRefund
    tracer.onTxEnd(
      gasUsed,
      result.returnData,
      ProgramErrorText.frameErrorMessage(result.error, result.codeDepositShortfall)
    )

    TxResult(result.world, gasUsed, result.logs, result.returnData, result.error)

  /** Advances a world state through prior transactions in a block to reach the state just before transaction at
    * [[txIndex]]. Used by [[DebugTracingService]] and [[TraceService]] for historical trace replay.
    *
    * Besu reference: BlockReplay.beforeTransactionInBlock() — replays all transactions up to target index core-geth
    * reference: eth/tracers/api.go computeTxEnv() — builds state via ApplyMessage for each prior tx
    *
    * @param blockHeader
    *   block header containing the transactions
    * @param txs
    *   all transactions in the block with recovered sender addresses Every block, on every fork and both chains, starts
    *   from the parent's state with the block's preamble applied, by the code block import runs
    *   ([[BlockExecution.applyBlockPreamble]]): the DAO fork block's drain, then EIP-4788 and EIP-2935 (direct storage
    *   writes before Amsterdam for the canonical contracts, system calls otherwise and from Amsterdam; ETC ran EIP-2935
    *   the same way under the retired Olympia bundle until T042, and nothing where the contract has no code, B-528).
    *   Before B-180 only an Amsterdam replay ran it, so a traced transaction of a Cancun, Prague or Osaka block, of
    *   ETH's DAO fork block or of an ETC Olympia-bundle block saw the parent's beacon-root and history slots (and
    *   balances), not the block's. ETC declares no DAO refund contract, so on ETC the drain moves nothing.
    *
    * @param txIndex
    *   index of the target transaction (0-based); 0 gives the parent's state with the block's preamble applied
    * @param parentHeader
    *   the parent block: the replay starts from its state, taken as a scratch state of that block (not of
    *   `blockHeader`, whose state is the one the replay arrives at)
    * @return
    *   world state at the point just before txs(txIndex) executes
    */
  def advanceWorldToTx(
      blockHeader: BlockHeader,
      txs: Seq[SignedTransactionWithSender],
      txIndex: Int,
      parentHeader: BlockHeader
  ): InMemoryWorldStateProxy =
    val preambleBlock = Block(blockHeader, BlockBody.empty) // the preamble reads the header alone
    if !blockchainConfig.isAmsterdamTimestamp(blockHeader.unixTimestamp) then
      val world0 = InMemoryWorldStateProxy(
        evmCodeStorage = evmCodeStorage,
        mptStorage = new StxLedger.ReplayMptStorage(blockchainReader.scratchStateAt(parentHeader)),
        // BLOCKHASH walks the block's own ancestry, as block import does (BlockExecution.buildInitialWorld), not the
        // canonical index, which names another chain above the fork point of a traced side-chain block.
        getBlockHashByNumber = AncestorBlockHashes.forBlock(blockHeader, blockchainReader),
        accountStartNonce = blockchainConfig.accountStartNonce,
        stateRootHash = parentHeader.stateRoot.value,
        noEmptyAccounts =
          EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig).noEmptyAccounts,
        ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
      )
      val afterPreamble =
        BlockExecution.applyBlockPreamble(preambleBlock, blockHeader.number.value, world0, accessList = None)
      (0 until txIndex).foldLeft(afterPreamble) { (world, i) =>
        simulateTransaction(txs(i), blockHeader, world).worldState
      }
    else
      // Amsterdam: the state block execution had before `txs(txIndex)`. The parent's state, then the block's preamble
      // (the EIP-4788 / EIP-2935 system calls from Amsterdam, as BlockExecution runs them), then each earlier transaction
      // replayed as block import executed it. BLOCKHASH walks the block's own ancestry, as in block execution
      // (BlockExecution.buildInitialWorld), which matters when the block being traced is not canonical.
      val world0 = InMemoryWorldStateProxy(
        evmCodeStorage = evmCodeStorage,
        mptStorage = new StxLedger.ReplayMptStorage(blockchainReader.scratchStateAt(parentHeader)),
        getBlockHashByNumber = AncestorBlockHashes.forBlock(blockHeader, blockchainReader),
        accountStartNonce = blockchainConfig.accountStartNonce,
        stateRootHash = parentHeader.stateRoot.value,
        noEmptyAccounts =
          EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig).noEmptyAccounts,
        ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
      )
      val afterPreamble =
        BlockExecution.applyBlockPreamble(preambleBlock, blockHeader.number.value, world0, accessList = None)
      (0 until txIndex).foldLeft(afterPreamble) { (world, i) =>
        try replayTransaction(txs(i), blockHeader, world, tracer = None).worldState
        catch
          // A stored block cannot hold an invalid frame transaction (import rejects it), so this replay has diverged
          // from import. The transaction has no receipt and changed nothing: the world carries on, so the transactions
          // after it still trace (execution-apis PR-909), and the divergence is said here.
          case e: InvalidFrameTransaction =>
            log.error(
              s"Replay diverged from import: frame transaction ${e.txHash} of block ${blockHeader.number} " +
                s"(${blockHeader.hashAsHexString}) is invalid on replay (${e.reason}); the world is carried forward unchanged"
            )
            world
      }

  // ─── Message calls (eth_call, eth_estimateGas, eth_createAccessList, debug_traceCall, trace_call, GraphQL) ───────

  /** A fresh world on `blockHeader`'s state: what [[simulateCall]] runs on when handed none. The RPC layer asks for one
    * only when it must change it first (state overrides) or read it (eth_createAccessList's creation address).
    */
  def worldAt(blockHeader: BlockHeader): InMemoryWorldStateProxy = callWorld(blockHeader, blockHeader)

  /** A fresh world on the state of `stateOf`'s block, for an execution that runs as `executing`.
    *
    * They are two headers. A message call does not run under its block's header: the base fee is zeroed for a call that
    * names no gas price, and block overrides replace what they name. The state is still the block's, and it is asked
    * for by the block's own header (spec 018 Track C): the header a call runs under has another hash, which names no
    * block, and a view of the state is a view of a block.
    */
  def callWorld(stateOf: BlockHeader, executing: BlockHeader): InMemoryWorldStateProxy =
    InMemoryWorldStateProxy(
      evmCodeStorage = evmCodeStorage,
      mptStorage = blockchainReader.scratchStateAt(stateOf),
      getBlockHashByNumber = (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      accountStartNonce = blockchainConfig.accountStartNonce,
      stateRootHash = stateOf.stateRoot.value,
      noEmptyAccounts =
        EvmConfig.forBlock(executing.number.value, executing.unixTimestamp, blockchainConfig).noEmptyAccounts,
      ethCompatibleStorage = blockchainConfig.ethCompatibleStorage
    )

  /** Executes an RPC message call: go-ethereum's `core.ApplyMessage` as `internal/ethapi` `doCall` and
    * `eth/tracers/api.go` `TraceCall` drive it (`SkipNonceChecks`, `SkipTransactionChecks`, `vm.Config{NoBaseFee:
    * true}`), on the bare frame [[simulateTransaction]] runs.
    *
    * First geth's `preCheck` / `buyGas` / intrinsic-gas checks ([[callPreCheck]]); a failure is returned as geth's
    * message, nothing executes. Then, unlike [[simulateTransaction]]:
    *   - the upfront charge is `gasLimit * effectiveGasPrice + blob gas * blob base fee` (geth `buyGas`), not `gasLimit
    *     * maxFeePerGas`;
    *   - an EIP-7702 authorization list is applied, and charged, before the frame, as block execution applies it (geth
    *     `execute` -> `applyAuthorization`), with the recovered authorities warm and the pre-Amsterdam existing-
    *     authority refund;
    *   - `movePrecompileToAddress` relocations and the blob base fee override reach the frame.
    *
    * For a legacy or EIP-2930 message with no authorization list, every one of those is the identity, so the result is
    * byte-for-byte what [[simulateTransaction]] / [[simulateTransactionWithTracer]] return. The frame is the bare VM
    * frame described on [[simulateTransaction]]: no calldata floor, no coinbase payment, no deletions.
    *
    * With a tracer, `onTxStart` / `onTxEnd` fire around the frame, and the tracer rides on a VM of its own, as for
    * [[simulateTransactionWithTracer]].
    *
    * The frame's [[TxResult]] comes with, beside it, whether a pre-Homestead creation could not pay its code deposit
    * ([[StxLedger.CallOutcome]]).
    *
    * @param blockHeader
    *   the header the call runs under: the block's, with the call's adjustments (no base fee, block overrides)
    * @param world1
    *   the world it runs on, which the caller takes from the block's OWN header ([[callWorld]]): `blockHeader` cannot
    *   say whose state that is
    */
  def simulateCall(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world1: InMemoryWorldStateProxy,
      options: StxLedger.CallOptions,
      tracer: Option[ExecutionTracer]
  ): Either[StxLedger.CallPreCheckError, StxLedger.CallOutcome] =
    callPreCheck(stx, blockHeader, world1, options).map { _ =>
      val (result, authRefund) = runCallFrame(stx, blockHeader, world1, options, tracer)
      val gasUsed = callGasUsed(stx, blockHeader, result, authRefund)
      tracer.foreach(
        _.onTxEnd(
          gasUsed,
          result.returnData,
          ProgramErrorText.frameErrorMessage(result.error, result.codeDepositShortfall)
        )
      )
      StxLedger.CallOutcome(
        TxResult(result.world, gasUsed, result.logs, result.returnData, result.error),
        codeDepositShortfall = result.codeDepositShortfall
      )
    }

  /** eth_simulateFrameTransaction ([[FrameTxSimulation]]); `world` hands out a fresh scratch world at each call. */
  def simulateFrameTransaction(
      tx: FrameTransaction,
      blockHeader: BlockHeader,
      world: () => InMemoryWorldStateProxy,
      gasCap: BigInt
  ): FrameTxSimulation.Verdict =
    FrameTxSimulation.simulate(blockPreparator, tx, blockHeader, world, gasCap)

  /** eth_estimateGas on the message-call path (go-ethereum `eth/gasestimator.Estimate`).
    *
    *   1. When the message pays for gas (`feeCap > 0`) the ceiling is lowered to what the sender can afford: `(balance
    *      \- value - blob gas * maxFeePerBlobGas) / feeCap`; a value the balance does not exceed is "insufficient funds
    *      for transfer".
    *   1. The message runs once at the ceiling. A pre-check failure is returned (an intrinsic-gas or floor shortfall as
    *      geth's "gas required exceeds allowance"); a revert is returned with its data.
    *   1. Otherwise the binary search of [[binarySearchGasEstimation]], from [[estimationLowerBound]], on this path.
    *
    * `stx` carries the ceiling as its gas limit.
    */
  def estimateCallGas(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world1: InMemoryWorldStateProxy,
      options: StxLedger.CallOptions
  ): Either[StxLedger.CallEstimateFailure, BigInt] =
    import StxLedger.CallEstimateFailure.*
    for
      hi <- affordableCeiling(stx, world1)
      stxHi = withGas(stx, hi)
      _ <- callPreCheck(stxHi, blockHeader, world1, options).left.map { e =>
        // go-ethereum v1.17.9 eth/gasestimator: `run` wraps every core.ApplyMessage refusal as
        // "failed with %d gas: %w" (call.GasLimit, here the ceiling), and `execute` turns only ErrIntrinsicGas (and
        // ErrGasLimitTooHigh) into a failure that Estimate answers "gas required exceeds allowance (%d)". The EIP-7623
        // floor (ErrFloorDataGas) is not special-cased there, so it is wrapped too (B-026, from B-172).
        if e.gasShortfall then PreCheck(s"gas required exceeds allowance ($hi)")
        else PreCheck(s"failed with $hi gas: ${e.message}")
      }
      atHiRun = runCallFrame(stxHi, blockHeader, world1, options, tracer = None)
      atHi = atHiRun._1
      // gasestimator.Estimate (gasestimator.go:139-143): a failure at the ceiling that is not out-of-gas is the answer
      // (a revert with its data); out of gas at the ceiling is "gas required exceeds allowance". A pre-Homestead
      // creation short of its code deposit is such a failure: go-ethereum's (and core-geth's) `create` returns
      // ErrCodeStoreOutOfGas as the message's error while it keeps the gas and the state.
      _ <- atHi.error match
        case Some(RevertOccurs)                => Left(Reverted(atHi.returnData))
        case Some(OutOfGas)                    => Left(PreCheck(s"gas required exceeds allowance ($hi)"))
        case Some(other)                       => Left(Failed(other))
        case None if atHi.codeDepositShortfall => Left(Failed(CodeStoreOutOfGas))
        case None                              => Right(())
    yield
      val lowLimit = estimationLowerBound(stxHi, blockHeader)
      if hi < lowLimit then hi
      else
        def fails(gasLimit: BigInt): Boolean =
          val result = runCallFrame(withGas(stx, gasLimit), blockHeader, world1, options, tracer = None)._1
          // See binarySearchGasEstimation: a pre-Homestead CREATE short of its code deposit is no answer.
          result.codeDepositShortfall || result.error.isDefined
        // gasestimator.Estimate: the failing floor is `UsedGas - 1` of the run at the ceiling (post-refund, floor
        // included), never below the intrinsic/floor bound's own `bound - 1`; the first guess is
        // `(MaxUsedGas + CallStipend) * 64 / 63`, MaxUsedGas being the pre-refund peak.
        val used = callGasUsed(stxHi, blockHeader, atHi, atHiRun._2)
        val peak = peakGasUsed(stxHi, blockHeader, atHi)
        val lo = (lowLimit - 1).max(used - 1)
        StxLedger.estimateSearch(lo, hi, (peak + StxLedger.CallStipend) * 64 / 63)(fails)

  /** go-ethereum `ExecutionResult.MaxUsedGas` of a message call: the gas the frame consumed before refunds (the gas
    * limit less what is left, less an unspent EIP-8037 state-gas reservoir), raised to the calldata floor where that is
    * a validity rule. Report-only, like [[TxResult.maxUsedGas]]; nothing in execution reads it.
    */
  private def peakGasUsed(stx: SignedTransactionWithSender, blockHeader: BlockHeader, result: PR): BigInt =
    val beforeRefund = stx.tx.tx.gasLimit.value - result.gasRemaining - result.stateGasReservoir
    callFloorGas(stx, blockHeader).fold(beforeRefund)(beforeRefund.max(_))

  /** The authority an EIP-7702 authorization recovers to, under the same checks block execution applies before
    * recovering it (chain id, nonce bound, canonical signature values); `None` when it would be skipped.
    * eth_createAccessList excludes these addresses, as go-ethereum's `AccessList` does.
    */
  def recoverAuthority(auth: SetCodeAuthorization): Option[Address] = blockPreparator.recoverAuthority(auth)

  private def withGas(stx: SignedTransactionWithSender, gas: BigInt): SignedTransactionWithSender =
    stx.copy(tx = stx.tx.copy(tx = Transaction.withGasLimit(GasAmount(gas))(stx.tx.tx)))

  /** geth gasestimator: recap the ceiling with the sender's balance when the message pays for gas. */
  private def affordableCeiling(
      stx: SignedTransactionWithSender,
      world: InMemoryWorldStateProxy
  ): Either[StxLedger.CallEstimateFailure, BigInt] =
    val tx = stx.tx.tx
    val hi = tx.gasLimit.value
    val feeCap = tx.gasPrice.value // the fee cap of a dynamic-fee type, the price of a legacy one
    if feeCap == 0 then Right(hi)
    else
      val balance = world.getBalance(stx.senderAddress).toBigInt
      if tx.value >= balance then Left(StxLedger.CallEstimateFailure.PreCheck("insufficient funds for transfer"))
      else
        val blobUsage = tx match
          case bt: BlobTransaction => BigInt(bt.blobVersionedHashes.size) * StxLedger.GasPerBlob * bt.maxFeePerBlobGas
          case _                   => BigInt(0)
        val available = balance - tx.value
        if blobUsage >= available && blobUsage > 0 then
          Left(StxLedger.CallEstimateFailure.PreCheck("insufficient funds for gas * price + value"))
        else Right(hi.min((available - blobUsage) / feeCap))

  /** The frame of a message call; also returns the pre-Amsterdam EIP-7702 existing-authority refund. */
  private def runCallFrame(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      options: StxLedger.CallOptions,
      tracer: Option[ExecutionTracer]
  ): (PR, BigInt) =
    val tx = stx.tx
    val sender = stx.senderAddress
    val world2 =
      if world.getAccount(sender).isEmpty then
        world.saveAccount(sender, Account.empty(blockchainConfig.accountStartNonce))
      else world
    val overrides = SimulationOverrides(
      precompileRelocations = options.precompileRelocations,
      traceTransfers = false,
      blobBaseFeeOverride = options.blobBaseFeeOverride,
      skipExecutionGasCap = options.skipExecutionGasCap
    )
    val worldForTx = blockPreparator.updateSenderAccountBeforeExecution(tx, sender, world2, blockHeader, overrides)
    tracer.foreach(_.onTxStart(sender, tx.tx.receivingAddress, tx.tx.gasLimit.value, tx.tx.value, tx.tx.payload))
    blockPreparator.runCallFrame(tx, sender, blockHeader, worldForTx, overrides, tracer)

  private def callGasUsed(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      result: PR,
      authRefund: BigInt
  ): BigInt =
    val withRefund = BlockPreparator.addAuthorizationRefund(result, authRefund)
    stx.tx.tx.gasLimit.value -
      blockPreparator.totalGasToRefundWithAuthorizations(
        stx.tx,
        withRefund,
        authRefund,
        blockHeader.number.value,
        blockHeader.unixTimestamp
      )

  /** go-ethereum `StateTransition.preCheck` (London fee checks, blob checks, set-code checks), `buyGas`'s balance check
    * and `execute`'s intrinsic-gas, EIP-7623 floor and top-frame transfer checks, with nonce and EOA checks skipped as
    * a call skips them. Messages are geth's (core/error.go), addresses EIP-55 encoded as geth prints them.
    */
  private[ledger] def callPreCheck(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy,
      options: StxLedger.CallOptions
  ): Either[StxLedger.CallPreCheckError, Unit] =
    import StxLedger.CallPreCheckError as E
    val tx = stx.tx.tx
    val sender = stx.senderAddress
    def address = StxLedger.checksum(sender)
    val (feeCap, tipCap) = tx match
      case t: TransactionWithDynamicFee => (t.maxFeePerGas, t.maxPriorityFeePerGas)
      case t: BlobTransaction           => (t.maxFeePerGas, t.maxPriorityFeePerGas)
      case t: SetCodeTransaction        => (t.maxFeePerGas, t.maxPriorityFeePerGas)
      case t                            => (t.gasPrice.value, t.gasPrice.value)
    val (blobGas, blobFeeCap) = tx match
      case bt: BlobTransaction => (BigInt(bt.blobVersionedHashes.size) * StxLedger.GasPerBlob, bt.maxFeePerBlobGas)
      case _                   => (BigInt(0), BigInt(0))
    // the blob base fee the frame's upfront charge uses (BlockPreparator.updateSenderAccountBeforeExecution)
    def blobBaseFee: BigInt = options.blobBaseFeeOverride.getOrElse(
      blockHeader.excessBlobGas
        .map(BlobGasUtils.getBlobGasPrice(_, blockHeader.unixTimestamp, blockchainConfig))
        .getOrElse(BigInt(1))
    )
    for
      // London: skipped when both caps are 0 under NoBaseFee
      _ <- blockHeader.baseFee match
        case Some(baseFee) if feeCap != 0 || tipCap != 0 =>
          if tipCap > feeCap then
            Left(
              E(
                s"max priority fee per gas higher than max fee per gas: address $address, " +
                  s"maxPriorityFeePerGas: $tipCap, maxFeePerGas: $feeCap"
              )
            )
          else if feeCap < baseFee then
            Left(
              E(s"max fee per gas less than block base fee: address $address, maxFeePerGas: $feeCap, baseFee: $baseFee")
            )
          else Right(())
        case _ => Right(())
      // a type this block does not admit (state_transition.go preCheck: ErrTxTypeNotSupported), after London and before
      // the blob and set-code checks, as geth orders them. The message is the access list / blob / set-code message
      // carried by the synthetic transaction, whose type CallTxBuilder chose from the fields the caller gave.
      _ <-
        val active = TxTypeGate.activeTypes(ForkPoint.of(blockHeader))
        val unsupported: Option[String] = tx match
          case _: TransactionWithAccessList if !active.contains(Transaction.Type01) => Some("access list tx")
          case _: BlobTransaction if !active.contains(Transaction.Type03)           => Some("blob tx")
          case _: SetCodeTransaction if !active.contains(Transaction.Type04)        => Some("setcode tx")
          case _                                                                    => None
        unsupported.fold[Either[StxLedger.CallPreCheckError, Unit]](Right(()))(name =>
          Left(E(s"${StxLedger.TypeNotSupportedPrefix}: $name (sender $address)"))
        )
      _ <- tx match
        case bt: BlobTransaction =>
          val badVersion = bt.blobVersionedHashes.zipWithIndex.collectFirst {
            case (h, i) if h.value.length != 32 || h.value(0) != StxLedger.BlobCommitmentVersionKzg => i
          }
          if bt.blobVersionedHashes.isEmpty then Left(E("blob transaction missing blob hashes"))
          // Osaka (EIP-7594): at most BlobTxMaxBlobs per transaction; geth core ErrTooManyBlobs
          else if blockchainConfig.isOsakaTimestamp(blockHeader.unixTimestamp) &&
            bt.blobVersionedHashes.size > StxLedger.BlobTxMaxBlobs
          then Left(E("blob transaction has too many blobs"))
          else if badVersion.isDefined then Left(E(s"blob ${badVersion.get} has invalid hash version"))
          else if blobFeeCap != 0 && blobFeeCap < blobBaseFee then
            Left(
              E(
                s"max fee per blob gas less than block blob gas fee: address $address " +
                  s"blobGasFeeCap: $blobFeeCap, blobBaseFee: $blobBaseFee"
              )
            )
          else Right(())
        case sct: SetCodeTransaction if sct.authorizationList.isEmpty =>
          Left(E(s"EIP-7702 transaction with empty auth list (sender $address)"))
        case _ => Right(())
      // EIP-3860 (geth preCheck `vm.CheckMaxInitCodeSize`), the same rule and limit the pool and validator apply
      _ <-
        val evmConfig = EvmConfig.forBlock(blockHeader.number.value, blockHeader.unixTimestamp, blockchainConfig)
        evmConfig.maxInitCodeSize match
          case Some(max) if tx.isContractInit && evmConfig.eip3860Enabled && tx.payload.size > max =>
            Left(E(s"max initcode size exceeded: code size ${tx.payload.size}, limit $max"))
          case _ => Right(())
      _ <-
        val want = tx.gasLimit.value * feeCap + tx.value + blobGas * blobFeeCap
        if want == 0 then Right(())
        else
          val have = world.getBalance(sender).toBigInt
          if have < want then
            Left(E(s"insufficient funds for gas * price + value: address $address have $have want $want"))
          else Right(())
      _ <-
        val (intrinsic, floor) = intrinsicAndFloor(stx, blockHeader)
        val gas = tx.gasLimit.value
        if gas < intrinsic then Left(E(s"intrinsic gas too low: have $gas, want $intrinsic", gasShortfall = true))
        else
          floor match
            case Some(f) if gas < f =>
              Left(E(StxLedger.floorDataGasError(gas, f)))
            case _ => Right(())
      // execute's top-frame transfer check (state_transition.go:765-773): after buyGas has taken the upfront charge,
      // gas * effective price + blob gas * blob base fee, the sender must still cover the value. buyGas reserved at
      // least that much whenever the blob base fee is within the blob fee cap, which CallTxBuilder ensures as geth's
      // applyMessage does, so this is go-ethereum's safety net: the frame's InvalidCall is never what a call reports.
      _ <-
        if tx.value == 0 then Right(())
        else
          // the blob base fee is derived only for a message with blob gas (B-173): a `def`, and on a header with an
          // absurd excessBlobGas its exponential is not free
          val blobCharge = if blobGas == 0 then BigInt(0) else blobGas * blobBaseFee
          val upfront = tx.gasLimit.value * Transaction.effectiveGasPrice(tx, blockHeader.baseFee) + blobCharge
          if world.getBalance(sender).toBigInt - upfront < tx.value then
            Left(E(s"insufficient funds for transfer: address $address"))
          else Right(())
    yield ()

  /** The calldata floor of `stx` where it is a validity rule (EIP-7623 from Prague or Stinger, EIP-7976 at Amsterdam),
    * else `None`. go-ethereum's `ExecutionResult.UsedGas` is never below it, which eth_createAccessList reports.
    */
  def callFloorGas(stx: SignedTransactionWithSender, blockHeader: BlockHeader): Option[BigInt] =
    intrinsicAndFloor(stx, blockHeader)._2

  /** [[StxLedger.intrinsicAndFloor]] of `stx`. */
  private def intrinsicAndFloor(stx: SignedTransactionWithSender, blockHeader: BlockHeader): (BigInt, Option[BigInt]) =
    StxLedger.intrinsicAndFloor(stx.tx.tx, stx.senderAddress, blockHeader)

  def binarySearchGasEstimation(
      stx: SignedTransactionWithSender,
      blockHeader: BlockHeader,
      world: InMemoryWorldStateProxy
  ): BigInt =
    val lowLimit = estimationLowerBound(stx, blockHeader)
    val tx = stx.tx
    val highLimit = tx.tx.gasLimit

    if highLimit.value < lowLimit then highLimit.value
    else
      StxLedger.binaryChop(lowLimit, highLimit.value) { gasLimit =>
        val result = runSimulated(
          stx.copy(tx = tx.copy(tx = Transaction.withGasLimit(GasAmount(gasLimit))(tx.tx))),
          blockHeader,
          world,
          tracer = None
        )
        // A pre-Homestead CREATE that ran its init code but could not afford the 200/byte code deposit is a
        // SUCCESS as far as consensus is concerned (Frontier keeps the gas and the state, and go-ethereum's
        // `opCreate` discards the error) — but it deployed NO code, so it is not an acceptable answer for
        // `eth_estimateGas`. Treating it as success here made the binary search converge on the minimum gas to
        // merely RUN the init code, omitting `len(runtimeCode) * G_codedeposit` from the estimate (measured:
        // hive graphql `04_eth_estimateGas_contractDeploy` returned 0xa959, expected 0x1b551 — short by exactly
        // 343 * 200). `codeDepositShortfall` is read only by the RPC (here, `estimateCallGas` and `simulateCall`);
        // it is not a `ProgramError` and no consensus path sees it.
        if result.codeDepositShortfall then Some(StxLedger.CodeDepositShortfall)
        else result.error.map(StxLedger.VmFailure.apply)
      }

  /** Where [[binarySearchGasEstimation]] starts: the smallest gas limit it ever tries.
    *
    * Where a calldata floor is a validity rule, that is the least VALID gas limit, `max(intrinsic, floor)`, computed as
    * `StdSignedTransactionValidator.validateGasLimitEnoughForIntrinsicGas` computes it: the same timestamp-aware
    * config, the same functions and the same activation predicate, so the estimate and the rule cannot disagree.
    *   - Amsterdam: EIP-7976's floor, 64 gas per calldata byte plus EIP-7981's access-list data cost, on EIP-2780's
    *     base.
    *   - Otherwise wherever [[BlockPreparator.eip7623Active]] holds (ETH Prague and Osaka; no ETC fork): EIP-7623's
    *     `21,000 + 10 * tokens`.
    *
    * The floor is charged after execution, not by the VM. The VM succeeds as soon as the intrinsic cost is covered, so
    * a search starting at 21,000 settled on the intrinsic cost and returned a gas limit every node rejects: 37,000 for
    * a zero-value call carrying 1,000 non-zero bytes on Prague (floor 61,000), 31,000 at Amsterdam (floor 79,000). At
    * Amsterdam 21,000 was also too high a start: EIP-2780 makes a self-transfer valid at 12,000.
    *
    * Everywhere else (ETH before Prague, every ETC block) the start is `G_transaction`, 21,000, exactly as before: gas
    * below the rest of the intrinsic cost fails in the VM, so the search climbs past it.
    *
    * A transaction whose bound exceeds the gas cap is answered with the cap, as one that fails at every limit always
    * was. At Amsterdam a bound above TX_MAX_GAS_LIMIT (2^24) cannot be valid at any gas limit; the search answers the
    * bound all the same.
    */
  private[ledger] def estimationLowerBound(stx: SignedTransactionWithSender, blockHeader: BlockHeader): BigInt =
    val number = blockHeader.number.value
    val timestamp = blockHeader.unixTimestamp
    val floorIsValidityRule =
      blockchainConfig.isAmsterdamTimestamp(timestamp) || BlockPreparator.eip7623Active(number, timestamp)
    if !floorIsValidityRule then EvmConfig.forBlock(number, timestamp, blockchainConfig).feeSchedule.G_transaction
    else
      val tx = stx.tx.tx
      val sender = stx.senderAddress
      val config = EvmConfig.forBlock(number, timestamp, blockchainConfig)
      val accessList = Transaction.accessList(tx)
      val authorizations = tx match
        case sct: SetCodeTransaction => sct.authorizationList.size
        case _                       => 0
      val intrinsic = config.calcTransactionIntrinsicGas(
        tx.payload,
        tx.isContractInit,
        accessList,
        authorizations,
        tx.receivingAddress,
        UInt256(tx.value),
        sender
      )
      val floor =
        if config.eip7976Enabled then
          config.calcAmsterdamCalldataFloorGas(tx.payload, accessList, tx.receivingAddress, UInt256(tx.value), sender)
        else
          BlockPreparator.calcFloorDataGas(
            tx.payload,
            config.transactionBaseCost(tx.receivingAddress, UInt256(tx.value), sender)
          )
      intrinsic.max(floor)

object StxLedger:

  /** The intrinsic gas of `tx` sent by `sender` in `blockHeader`'s block and, where a calldata floor is a validity rule
    * (EIP-7623 from Prague, EIP-7976 at Amsterdam; no ETC fork), the floor; the same functions `estimationLowerBound`
    * and the validator use. eth_simulateV1's pre-check reads it too, so that it refuses what the message-call pre-check
    * refuses (B-161).
    */
  def intrinsicAndFloor(tx: Transaction, sender: Address, blockHeader: BlockHeader)(implicit
      blockchainConfig: BlockchainConfig
  ): (BigInt, Option[BigInt]) =
    val number = blockHeader.number.value
    val timestamp = blockHeader.unixTimestamp
    val config = EvmConfig.forBlock(number, timestamp, blockchainConfig)
    val accessList = Transaction.accessList(tx)
    val authorizations = tx match
      case sct: SetCodeTransaction => sct.authorizationList.size
      case _                       => 0
    val intrinsic = config.calcTransactionIntrinsicGas(
      tx.payload,
      tx.isContractInit,
      accessList,
      authorizations,
      tx.receivingAddress,
      UInt256(tx.value),
      sender
    )
    val floor =
      if config.eip7976Enabled then
        Some(
          config.calcAmsterdamCalldataFloorGas(tx.payload, accessList, tx.receivingAddress, UInt256(tx.value), sender)
        )
      else if BlockPreparator.eip7623Active(number, timestamp) then
        Some(
          BlockPreparator.calcFloorDataGas(
            tx.payload,
            config.transactionBaseCost(tx.receivingAddress, UInt256(tx.value), sender)
          )
        )
      else None
    (intrinsic, floor)

  /** go-ethereum `core.ErrFloorDataGas` as `execute` words it: `insufficient gas for floor data gas cost: have %d, want
    * %d` (core/state_transition.go).
    */
  def floorDataGasError(gas: BigInt, floor: BigInt): String =
    s"insufficient gas for floor data gas cost: have $gas, want $floor"

  /** What an RPC message call carries besides its transaction and header (see [[StxLedger.simulateCall]]).
    *
    * @param precompileRelocations
    *   eth_call / eth_estimateGas `movePrecompileToAddress` state overrides
    * @param blobBaseFeeOverride
    *   the blob base fee the upfront charge uses: 0 when the call's maxFeePerBlobGas is 0 or absent (geth lowers the
    *   blob base fee to 0 then), or a `blobBaseFee` block override
    * @param skipExecutionGasCap
    *   go-ethereum `Message.SkipExecutionGasCapCheck()`: at Amsterdam the whole gas left after the intrinsic cost is
    *   execution gas, not only up to TX_MAX_GAS_LIMIT (EIP-8037). geth sets it for eth_call (internal/ethapi/api.go
    *   `applyMessage`) and debug_traceCall (eth/tracers/api.go `TraceCall`), not for eth_estimateGas (gasestimator) or
    *   eth_createAccessList (api.go `AccessList`). No effect before Amsterdam.
    */
  final case class CallOptions(
      precompileRelocations: Map[Address, Address],
      blobBaseFeeOverride: Option[BigInt],
      skipExecutionGasCap: Boolean
  )

  object CallOptions:
    val Empty: CallOptions = CallOptions(Map.empty, None, skipExecutionGasCap = false)

  /** What [[StxLedger.simulateCall]] ran: the frame's [[TxResult]] and, beside it, whether the message was a
    * pre-Homestead creation that ran its init code but could not pay its code deposit.
    *
    * That creation is a consensus SUCCESS: Frontier keeps the gas and the state and stores no code, and its `error`
    * stays `None` (`VM.saveNewContract`). So the flag must never ride on `TxResult`, which block execution and the
    * receipts consume. Only the RPC reads it: go-ethereum's and core-geth's `create` return `ErrCodeStoreOutOfGas` as
    * the message's error there, which eth_call answers as -32000 "contract creation code storage out of gas" with no
    * data, eth_createAccessList puts in its `error`, and GraphQL's `call` reports as status 0.
    */
  final case class CallOutcome(txResult: TxResult, codeDepositShortfall: Boolean)

  /** A message call refused before execution, with go-ethereum's message. `gasShortfall` marks the intrinsic-gas check,
    * the one go-ethereum's estimator treats as "raise the gas limit" (gasestimator.go `execute`:
    * `core.ErrIntrinsicGas`) and so reports as "gas required exceeds allowance"; a calldata-floor shortfall keeps its
    * own message there, as in geth.
    */
  final case class CallPreCheckError(message: String, gasShortfall: Boolean = false)

  /** Why eth_estimateGas has no answer. */
  enum CallEstimateFailure:
    /** Refused before execution, or unaffordable; geth's message. -32000. */
    case PreCheck(message: String)

    /** Reverted at the highest gas tried; the revert data. Error code 3. */
    case Reverted(data: ByteString)

    /** Failed at the highest gas tried for a reason other than gas (geth returns `result.Err`). -32000. */
    case Failed(error: ProgramError)

  /** geth `core.ErrTxTypeNotSupported`. */
  val TypeNotSupportedPrefix: String = "transaction type not supported"

  /** EIP-7594 (Osaka) per-transaction blob limit, go-ethereum `params.BlobTxMaxBlobs`. */
  val BlobTxMaxBlobs: Int = 6

  /** EIP-4844 GAS_PER_BLOB. */
  val GasPerBlob: BigInt = BigInt(131072)

  /** EIP-4844 VERSIONED_HASH_VERSION_KZG. */
  val BlobCommitmentVersionKzg: Byte = 0x01

  /** EIP-55 mixed-case hex, as go-ethereum's `Address.Hex()` prints addresses in its error messages. */
  private[ledger] def checksum(address: Address): String =
    val hex = address.bytes.toArray.map(b => f"${b & 0xff}%02x").mkString
    val hash = kec256(hex.getBytes("US-ASCII")).map(b => f"${b & 0xff}%02x").mkString
    "0x" + hex
      .zip(hash)
      .map { case (c, h) => if c.isLetter && Character.digit(h, 16) >= 8 then c.toUpper else c }
      .mkString

  /** The node store an Amsterdam replay runs on (`advanceWorldToTx`): the read-only store, whose reads fall through to
    * the node database and whose writes stay in memory, except that it drops the nodes an update would remove.
    *
    * An Amsterdam replay persists every world it produces, the preamble's and each transaction's, as block execution
    * does, and each persist names the nodes it replaces for removal. In the read-only store's buffer a removal deletes
    * the node for good, and a node the replay itself wrote exists nowhere else. The world a transaction was replayed ON
    * would then lose its own root, and every reader that comes back to it would fail with a missing node:
    * `prestateTracer`, which reads the pre-state after the run, and trace_replay*'s second tracer (vmTrace), which runs
    * the transaction again on the same pre-state. Keeping every node keeps every world of the replay readable. The
    * buffer is dropped with the request, and nothing is written to the database either way.
    */
  final private[ledger] class ReplayMptStorage(protected val underlying: MptStorage) extends MptStorageDecorator:
    override protected def decorate(scoped: MptStorage): MptStorage = new ReplayMptStorage(scoped)
    override protected def update(newRoot: Option[MptNode], removals: MptStorageDecorator.Removals): Option[MptNode] =
      super.update(newRoot, removals.none)

  /** Why [[StxLedger.binarySearchGasEstimation]] rejected a candidate gas limit.
    *
    * Deliberately NOT a [[ProgramError]]: [[CodeDepositShortfall]] is not an execution failure — Frontier treats a
    * CREATE that cannot pay its code deposit as a success — it is only an unacceptable answer for `eth_estimateGas`.
    * Modelling it as a `ProgramError` is what let it leak onto the consensus path.
    */
  sealed private[ledger] trait EstimationFailure

  /** The VM halted. Anything a real execution would also treat as a failure. */
  private[ledger] case class VmFailure(error: ProgramError) extends EstimationFailure

  /** Pre-Homestead CREATE succeeded but deployed no code because it could not afford `200 * len(code)`. */
  private[ledger] case object CodeDepositShortfall extends EstimationFailure

  /** Function finds minimal value in some interval for which provided function do not return error If searched value is
    * not in provided interval, function returns maximum value of searched interval
    * @param min
    *   minimum of searched interval
    * @param max
    *   maximum of searched interval
    * @param f
    *   function which return error in case to little value provided
    * @return
    *   minimal value for which provided function do not return error
    */
  /** EVM call stipend (params.CallStipend), added by go-ethereum's optimistic estimation guess. */
  private[ledger] val CallStipend: BigInt = 2300

  /** go-ethereum `gasestimator.Estimate`'s search after the run at the ceiling: `lo` is a limit known to fail (or the
    * floor below the first possible one), `hi` one known to succeed. The optimistic `guess` is run first when below
    * `hi` (failure raises `lo`, success lowers `hi`); then it bisects, with the midpoint capped at `2 * lo` so a small
    * answer under a huge ceiling is reached in few runs. geth's `ErrorRatio` early break is not implemented: fukuii
    * returns the exact minimum.
    */
  @tailrec
  private[ledger] def estimateSearch(lo: BigInt, hi: BigInt, guess: BigInt)(fails: BigInt => Boolean): BigInt =
    if guess < hi && guess > lo then
      if fails(guess) then estimateSearch(guess, hi, hi)(fails) else estimateSearch(lo, guess, hi)(fails)
    else if lo + 1 >= hi then hi
    else
      val mid = (lo + (hi - lo) / 2).min(lo * 2).max(lo + 1)
      if fails(mid) then estimateSearch(mid, hi, hi)(fails) else estimateSearch(lo, mid, hi)(fails)

  @tailrec
  private[ledger] def binaryChop[Err](min: BigInt, max: BigInt)(f: BigInt => Option[Err]): BigInt =
    assert(min <= max)

    if min == max then max
    else
      val mid = min + (max - min) / 2
      val possibleError = f(mid)
      if possibleError.isEmpty then binaryChop(min, mid)(f)
      else binaryChop(mid + 1, max)(f)
