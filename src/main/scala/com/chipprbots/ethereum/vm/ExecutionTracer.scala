package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address

/** Pluggable execution tracer interface — Fukuii's equivalent of Besu's OperationTracer.
  *
  * Besu reference: evm/src/main/java/org/hyperledger/besu/evm/tracing/OperationTracer.java
  *
  * Mapping to Besu hooks:
  *   - onStep → tracePostExecution (after each opcode; prevState gives pre-execution view)
  *   - onTxStart → traceStartTransaction
  *   - onTxEnd → traceEndTransaction
  *   - onCallEnter → traceContextEnter (entering a sub-call frame)
  *   - onCallExit → traceContextExit (exiting a sub-call frame)
  *
  * Divergence from Besu: Besu separates tracePreExecution/tracePostExecution; Fukuii uses a single post-execution hook
  * with both prevState and nextState available. Semantically equivalent — prevState provides the pre-execution view.
  *
  * Implementations:
  *   - StructLogTracer: opcode-by-opcode trace (go-ethereum structLog format)
  *   - CallTracer: nested call tree (go-ethereum native callTracer)
  *   - PrestateTracer: pre-transaction state snapshot (go-ethereum native prestateTracer)
  *   - VmTracer: Parity/OpenEthereum vmTrace format
  *
  * All methods have default no-op implementations so each tracer only overrides what it needs.
  *
  * '''The stack (spec 021 S3, contracts/word-stack.md §5).''' A frame's stack is mutable and shared by every copy of
  * its `ProgramState`, so what a hook may do with `state.stack` depends on the hook:
  *   - In `onStepStart`, `state.stack` is the live pre-step stack. It is valid during the call only, and read-only.
  *   - In `onStep`, `prevState.stack` is a snapshot of the pre-step stack, taken by `VM.exec` before the opcode ran. A
  *     tracer may keep it.
  *   - In `onStep`, `nextState.stack` is the live stack. It is valid only during the call and must not be retained;
  *     keep a `toSeq` copy instead.
  *   - A tracer never calls a `Stack` mutator (push, pop, drop, dup, swap, the in-place kernels, checkpoint). The
  *     mutators are `private[vm]` and the tracers live in package `vm`, so `scripts/spec021/check_tracer_no_mutator.sh`
  *     enforces it, reading the mutators from Stack.scala's `private[vm] def`s.
  *   - `toSeq` returns an owned copy, and `peek(i)` and `toSeq` return `UInt256`s independent of the stack's storage.
  *     StructLogTracer and VmTracer keep `toSeq` results and PrestateTracer keeps words in a set, which is safe only
  *     because of that.
  *   - Child frames of a CALL or CREATE fire their own hooks inside the parent's step; the parent's `prevState` is a
  *     snapshot, so they cannot disturb it.
  *
  * '''The memory (spec 021 S4, contracts/memory.md §4, RP-5 §3.2).''' A frame's memory is one mutable buffer, shared by
  * every copy of its `ProgramState` and written in place by `exec`. `VM.exec` takes NO memory snapshot for tracers
  * (B9), so:
  *   - Rule 1, `onStepStart`: `state.memory` is the live buffer, which is exactly the pre-step memory. It is read-only
  *     and valid during the call: a tracer renders it (StructLogTracer's memory capture) or `copyOut`s what it keeps
  *     before returning. A read must not expand it: `copyOut` and `view` never change `size` (CallTracer's CREATE2
  *     address).
  *   - Rule 2, `onStep`: `nextState.memory` is the live post-step buffer, read through `copyOut` during the call
  *     (VmTracer's MSTORE and MSTORE8 bytes). `prevState.memory` is the SAME live buffer (`prevState` replaces only the
  *     stack), so it is post-step too, and a tracer must not read it.
  *     `scripts/spec021/check_tracer_no_prestate_memory.sh` enforces it with an allow-list: in `onStep`, `prevState` is
  *     used only as `prevState.<member>` for its stack, gas, env and the other non-memory members, never passed on,
  *     bound, imported or matched.
  *   - Rule 3, `onCallEnter` and `onCallExit`: `input` may be a view of the caller's buffer, valid during the call
  *     only; a tracer that keeps it copies it (CallTracer). `output` is always owned (RETURN and REVERT copy, and the
  *     VM copies a precompile's output).
  */
trait ExecutionTracer:

  /** Called before each opcode executes, with the state it runs on: where go-ethereum's tracers see an opcode
    * (`OnOpcode`), before any frame it opens. A structLog step is ordered from here (B-026). `state.stack` is the live
    * pre-step stack: read it during the call, never mutate or retain it. `state` itself is the frame's live state: the
    * instruction may advance its `pc` and `gas` in place (spec 039 S1), so read both here and do not keep the state.
    */
  def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, state: ProgramState[W, S]): Unit = ()

  /** Called when the byte at the frame's pc is not an opcode in the fork's table, with the state it halts: the frame
    * ends with `InvalidOpCode(code)` and neither `onStepStart` nor `onStep` fires. go-ethereum fills every unassigned
    * slot of a fork's jump table with `opUndefined` (core/vm/jump_table.go), so its interpreter calls `OnOpcode` for
    * the step (cost 0, no error) and then `OnFault` with the `ErrInvalidOpCode` that `opUndefined` returns
    * (core/vm/interpreter.go execTraced): a tracer sees that step (B-615, B-690).
    */
  def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](code: Byte, state: ProgramState[W, S]): Unit = ()

  /** Called after each opcode execution in the VM exec loop. Corresponds to Besu's tracePostExecution. prevState gives
    * the pre-execution view of everything but the memory; its stack is a snapshot the tracer may keep. nextState's
    * stack is live and valid only during the call. Both states' memory is the live post-step buffer: read
    * `nextState.memory` through `copyOut`, never `prevState.memory` (memory rule 2 above).
    *
    * `prevState` is a copy and keeps the pre-step `pc` and `gas`. `nextState` may be the frame's live state, whose `pc`
    * and `gas` the next instruction advances in place (spec 039 S1): read what is needed during the call and never
    * store a state (`LivePcGasRatchetSpec`).
    */
  def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit = ()

  /** Called once for the top-level transaction before execution begins. Corresponds to Besu's traceStartTransaction.
    */
  def onTxStart(from: Address, to: Option[Address], gas: BigInt, value: BigInt, input: ByteString): Unit = ()

  /** Called once when the top-level transaction returns. Corresponds to Besu's traceEndTransaction.
    */
  def onTxEnd(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit = ()

  /** Called when entering an internal CALL/CALLCODE/DELEGATECALL/STATICCALL/CREATE/CREATE2. Only fires for internal
    * sub-calls (callDepth > 0), not the top-level transaction. Corresponds to Besu's traceContextEnter.
    *
    * The arguments are go-ethereum's `captureBegin` ones (core/vm/evm.go Call, CallCode, DelegateCall, StaticCall,
    * create).
    *
    * @param opCode
    *   the opcode that opened the frame: "CALL", "STATICCALL", "DELEGATECALL", "CALLCODE", "CREATE", "CREATE2"
    * @param from
    *   the calling frame's address (a DELEGATECALL's too, not the `msg.sender` it forwards)
    * @param to
    *   called address (for CREATE/CREATE2, the address it creates, worked out whether or not the creation can start)
    * @param gas
    *   gas allocated to the sub-call
    * @param value
    *   ETH value transferred (a DELEGATECALL's is the calling frame's value, which it inherits; a STATICCALL's is 0)
    * @param input
    *   call data or init code. Call data may be a view of the caller's memory, valid during this call only: a tracer
    *   that keeps it takes a copy (memory rule 3 above). The VM makes none for tracers, so a `debug_trace*` of a CALL
    *   loop does not copy each call's input (RP-5 B5).
    */
  def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit = ()

  /** Called when an internal CALL/CREATE returns. Corresponds to Besu's traceContextExit.
    */
  def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit = ()

  /** A log the VM seeded into the call that is starting, before any of its code runs: the EIP-7708 transfer log of a
    * value-carrying CALL, or of a CREATE's endowment. It belongs to that call and precedes every log its code emits, as
    * go-ethereum's `OnLog` for the transfer does. A LOG opcode's log is not told here: it is read from its step.
    */
  def onLog(entry: com.chipprbots.ethereum.domain.TxLogEntry): Unit = ()

  // ── EIP-8141 frame transactions (execution-apis PR-909 @ 5ff22acc, docs-api/docs/frame-transaction-traces.md) ──
  // A frame transaction has no single top-level call: each frame runs as a top-level call of its own. These hooks, all
  // called from `FrameTxExecutor`'s frame loop, observe it and change nothing: they carry what the loop already
  // decided. A tracer that ignores them sees the frames' opcode steps and nested calls only, and `onTxEnd` carries the
  // receipt's `gasUsed` and a failure when the receipt status is 0.

  /** A frame transaction starts: `gasLimit` is the transaction's (intrinsic plus every frame's limits, or the calldata
    * floor plus the state limits), `beneficiary` the block's. By default it is the root of the trace: a call from the
    * sender to ENTRY_POINT with no value and no input.
    */
  def onFrameTxStart(sender: Address, @scala.annotation.unused beneficiary: Address, gasLimit: BigInt): Unit =
    onTxStart(sender, Some(Address(0xaa)), gasLimit, BigInt(0), ByteString.empty)

  /** The frame that approved payment named `payer`; called once the frames have run, before `onTxEnd`. */
  def onFramePayer(payer: Address): Unit = ()

  /** Frame `index` is about to run (or, for a frame an atomic batch skipped, to be reported skipped). `opCode` is
    * `STATICCALL` for a frame run as a static call (VERIFY, and a proof frame's pure context), else `CALL`; `from` is
    * its caller, `to` its resolved target, `gas` its execution limit, `value` its value (0 when static), `input` its
    * data. The calls the frame makes follow as `onCallEnter` / `onCallExit` and its opcode steps as `onStep`, at depth
    * \1.
    */
  def onFrameStart(
      index: Int,
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit = ()

  /** Frame `index` ended. `gasUsed` is its execution gas as its receipt records it (`gas_used.execution`), `error` set
    * exactly when its status is not 1 (a skipped frame's is "frame skipped"), `output` what the EVM returned (empty
    * when it never entered), `enteredEvm` whether it ran code.
    */
  def onFrameEnd(index: Int, gasUsed: BigInt, output: ByteString, error: Option[String], enteredEvm: Boolean): Unit = ()

  /** An atomic batch was rolled back after frame `index` ended with status 1: its receipt keeps the status and the
    * execution gas, and drops the logs and the state gas.
    */
  def onFrameRolledBack(index: Int): Unit = ()

  /** Returns the tracer-specific result as a JSON value for the RPC response. */
  def getResult: org.json4s.JValue
