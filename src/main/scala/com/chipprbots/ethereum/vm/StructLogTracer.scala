package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.Hex

/** A single step in EVM execution, matching go-ethereum's structLog format. */
case class StructLog(
    pc: Int,
    op: String,
    gas: BigInt,
    gasCost: BigInt,
    depth: Int,
    stack: Seq[UInt256], // bottom-first; immutable words, owned by the step, never a view of the live stack
    memory: Option[Seq[String]],
    storage: Option[Map[String, String]],
    error: Option[String],
    returnData: Option[ByteString] = None
)

/** Collects opcode-by-opcode execution trace in go-ethereum structLog format.
  *
  * Besu reference: evm/src/main/java/org/hyperledger/besu/evm/tracing/StreamingOperationTracer.java
  *
  * Besu streams structLog to a PrintStream; Fukuii collects to a buffer for in-memory access. Output format is
  * equivalent: per-opcode pc, op, gas, gasCost, depth, stack, memory, storage.
  *
  * @param enableMemory
  *   include memory snapshot per step (expensive)
  * @param enableStorage
  *   include storage diff per step (expensive)
  * @param limit
  *   maximum number of steps to capture (0 = unlimited)
  * @param enableReturnData
  *   include the frame's return data buffer (the output of its latest subcall) at each step where it is not empty
  */
class StructLogTracer(
    enableMemory: Boolean = false,
    enableStorage: Boolean = false,
    limit: Int = 0,
    enableReturnData: Boolean = false
) extends ExecutionTracer:
  private val steps = scala.collection.mutable.ArrayBuffer[StructLog]()
  private var _gas: BigInt = 0
  private var _failed: Boolean = false
  private var _returnValue: ByteString = ByteString.empty

  // A step is placed when its opcode starts (onStepStart) and completed when it ends (onStep), so a CALL or CREATE is
  // listed before the steps of the frame it opens, as go-ethereum lists it (B-026). Each open step: its index in
  // `steps` (-1 past the limit) and the gas the frames it opened handed back.
  private val open = scala.collection.mutable.Stack[(Int, Array[BigInt])]()
  // The gas each open sub-frame started with (onCallEnter), to learn what it hands back at onCallExit.
  private val frameStartGas = scala.collection.mutable.Stack[BigInt]()

  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      state: ProgramState[W, S]
  ): Unit =
    // A frame with no code runs nothing: go-ethereum's interpreter returns before its loop, so it logs no step. (The
    // implicit STOP at the end of code a frame does run is a step.)
    if state.program.length == 0 || full then open.push((-1, Array(BigInt(0))))
    else
      open.push((steps.size, Array(BigInt(0))))
      steps += stepAt(state, opName(opCode, state), error = None)

  /** The step an undefined opcode halts: go-ethereum's `OnOpcode` for its `opUndefined` slot (pc, the gas before it,
    * cost 0, the stack, memory and return data), then `OnFault`, which sets the error (`ErrInvalidOpCode`, "invalid
    * opcode: " + `OpCode.String()`, the name the byte has in any fork) and leaves the costs 0
    * (eth/tracers/logger/logger.go `updateCachedFault`). `op` is the name at the block's fork (execution-apis StructLog
    * `op`, #1067; B-939): a byte this fork does not define is "opcode 0x<byte> not defined", even one a later fork
    * defines (PUSH0 before Shanghai, BLOBHASH on ETC), and 0xfe is "INVALID". Not an SLOAD or SSTORE, so no storage.
    * Which bytes reach here is the fork's table's choice (`exec`'s undefined arm), not the error text's (B-690).
    */
  override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
      code: Byte,
      state: ProgramState[W, S]
  ): Unit =
    if !full then
      val byte = code & 0xff
      steps += stepAt(
        state,
        if byte == 0xfe then "INVALID" else f"opcode 0x$byte%x not defined",
        Some(ProgramErrorText.vmErrorMessage(InvalidOpCode(code)))
      )

  private def full: Boolean = limit > 0 && steps.size >= limit

  /** A step as its opcode starts: what it costs and what storage it shows are known when it completes (`onStep`). */
  private def stepAt[W <: WorldStateProxy[W, S], S <: Storage[S]](
      state: ProgramState[W, S],
      op: String,
      error: Option[String]
  ): StructLog =
    StructLog(
      pc = state.pc,
      op = op,
      gas = state.gas,
      gasCost = 0,
      depth = state.env.callDepth + 1, // go-ethereum uses 1-based depth
      // go-ethereum's structLog stack is bottom-first (oldest push first); Stack.toSeq is top-first, so the
      // bottom-first copy is taken. It is an owned copy of the live stack (spec 021 S3: the stack is mutable and
      // shared). The words are rendered at getResult with toHexQuantity, without a BigInt (spec 021 S2).
      stack = state.stack.toSeqBottomFirst,
      memory = memorySnapshot(state),
      storage = None,
      error = error,
      returnData = Option.when(enableReturnData && state.returnData.nonEmpty)(state.returnData)
    )

  /** The name the step carries: the mnemonic of the EIP that defines the opcode at the block's fork (execution-apis
    * StructLog `op`), where fukuii's differs. 0x44 is PREVRANDAO from Paris (EIP-4399) and DIFFICULTY before it, by the
    * same test DIFFICULTY's `exec` uses to choose its value, so ETC, which never leaves PoW, keeps DIFFICULTY
    * (execution-apis #1067; B-939).
    */
  private def opName[W <: WorldStateProxy[W, S], S <: Storage[S]](opCode: OpCode, state: ProgramState[W, S]): String =
    opCode match
      case SHA3                                        => "KECCAK256"
      case DIFFICULTY if state.env.blockHeader.isPoS   => "PREVRANDAO"
      case SELFDESTRUCT if state.config.eip4758Enabled => "SENDALL"
      case _                                           => opCode.toString

  override def onCallEnter(
      opCode: String,
      from: com.chipprbots.ethereum.domain.Address,
      to: com.chipprbots.ethereum.domain.Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit = frameStartGas.push(gas)

  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if frameStartGas.nonEmpty then
      val handedBack = frameStartGas.pop() - gasUsed
      if open.nonEmpty then open.top._2(0) += handedBack

  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit =
    if open.nonEmpty then
      val (index, handedBack) = open.pop()
      if index >= 0 then
        // The step whose opcode halts its frame exceptionally carries the error, costs nothing and records no storage
        // (execution-apis opcode-tracer.yaml StructLog). A REVERT completes: it has its cost and no error.
        val halted = nextState.error.filterNot(_ == RevertOccurs)
        steps(index) = steps(index).copy(
          // The pre-step state goes on by its members only (its stack, its gas, its owner): its memory is the live,
          // post-step buffer (ExecutionTracer memory rule 2; check_tracer_no_prestate_memory.sh).
          gasCost = if halted.isDefined then BigInt(0) else gasCost(opCode, prevState.gas, nextState, handedBack(0)),
          storage =
            if halted.isDefined then None
            else storageSnapshot(opCode, prevState.stack, prevState.env.ownerAddr, nextState),
          error = halted.map(ProgramErrorText.vmErrorMessage)
        )

  /** The op's cost as go-ethereum's interpreter passes it to the tracer: its constant and dynamic gas, charged before
    * it runs (B-026).
    *   - Out of gas when charged: the cost `execute` computed, which it keeps on the halted state (`opcodeGasCost`);
    *     the gas left, which the state shows, is not the cost.
    *   - CREATE and CREATE2: the cost `execute` computed (`opcodeGasCost`). The gas handed to the new frame is taken
    *     inside the op, as go-ethereum's opCreate takes it, and is not part of the cost.
    *   - The CALL family: the gas spent plus what the callee handed back, which is the cost including the gas forwarded
    *     (go-ethereum's dynamic gas for a call includes it), the stipend excluded.
    *   - Anything else: the gas spent.
    */
  private def gasCost[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevGas: BigInt,
      next: ProgramState[W, S],
      handedBack: BigInt
  ): BigInt =
    // Every place an instruction halts out of gas keeps its computed cost on the halted state (OpCode, CreateOp,
    // CallOp), so the value is this op's, never one a CREATE earlier in the frame left behind.
    if next.error.contains(OutOfGas) then next.opcodeGasCost
    else
      opCode match
        case _: CreateOp if next.error.isEmpty => next.opcodeGasCost
        case _: CallOp                         => prevGas - next.gas + handedBack
        case _                                 => prevGas - next.gas

  private def memorySnapshot[W <: WorldStateProxy[W, S], S <: Storage[S]](
      state: ProgramState[W, S]
  ): Option[Seq[String]] =
    if enableMemory then
      val mem = state.memory
      // geth's `memory` is omitted while the memory is empty
      if mem.size > 0 then
        val words = (0 until mem.size by 32).map { offset =>
          // The live pre-step buffer (ExecutionTracer memory rule 1), read as an in-step view: rendered to hex here and
          // never kept, and it never expands the buffer (spec 021 S4). Zeros past the stored part, as before.
          val word = mem.view(offset, 32)
          // Schema (execution-apis src/schemas/opcode-tracer.yaml, StructLog.memory.items): each
          // chunk is a 0x-prefixed bytes32 (^0x[0-9a-f]{64}$). The un-prefixed hex below was
          // previously emitted bare and failed that pattern — see StructLogTracerSpec.
          "0x" + word.toArray.map("%02x".format(_)).mkString
        }
        Some(words.toSeq)
      else None
    else None

  // What each contract's SLOAD and SSTORE steps have touched so far in the transaction (slot to value, as written or
  // read), which every such step shows whole: go-ethereum's `l.storage[contractAddr]`, copied into the step.
  private val touched = scala.collection.mutable.Map[com.chipprbots.ethereum.domain.Address, Map[String, String]]()

  private def storageSnapshot[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevStack: Stack,
      contract: com.chipprbots.ethereum.domain.Address,
      nextState: ProgramState[W, S]
  ): Option[Map[String, String]] =
    if enableStorage then
      // go-ethereum's JSON writes each slot and value as `common.Hash.Hex()`, 0x and 64 hex digits
      // (eth/tracers/logger/logger.go toLegacyJSON: `storage[i.Hex()] = storageValue.Hex()`). The bare `%x` is the
      // streaming text writer's (`writeSnapshot`), which no debug_trace* method returns (B-617).
      def word(v: BigInt): String = "0x" + v.toString(16).reverse.padTo(64, '0').reverse
      val entry: Option[(String, String)] = opCode match
        case SLOAD if prevStack.size >= 1 =>
          Some(word(prevStack.peek(0).toBigInt) -> word(nextState.stack.peek(0).toBigInt))
        case SSTORE if prevStack.size >= 2 =>
          Some(word(prevStack.peek(0).toBigInt) -> word(prevStack.peek(1).toBigInt))
        case _ => None
      entry.map { kv =>
        val snapshot = touched.getOrElse(contract, Map.empty[String, String]) + kv
        touched(contract) = snapshot
        snapshot
      }
    else None

  /** Populates the tx-level result fields. Fired once after the top-level transaction returns: for a mined transaction
    * by BlockPreparator.executeTransaction, for a call by StxLedger.simulateCall, after all onStep calls and with the
    * values go-ethereum's ExecutionResult carries: post-refund gas used, the return/revert data, and the error (if
    * any).
    */
  override def onTxEnd(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    _gas = gasUsed
    // go-ethereum's `Return()` is nothing after any failure but a revert, whose data it reports as the return value
    _returnValue = if error.forall(_.contains("execution reverted")) then output else ByteString.empty
    _failed = error.isDefined

  def getSteps: Seq[StructLog] = steps.toSeq
  def gas: BigInt = _gas
  def failed: Boolean = _failed
  def returnValue: ByteString = _returnValue

  /** Builds the go-ethereum structLog response: {gas, failed, returnValue, structLogs}.
    *
    * core-geth reference: eth/tracers/logger/logger.go StructLogger — ExecutionResult()/StructLogs().
    */
  override def getResult: JValue =
    ("gas" -> JInt(_gas)) ~
      ("failed" -> JBool(_failed)) ~
      ("returnValue" -> encodeHexBytes(_returnValue)) ~
      ("structLogs" -> JArray(steps.toList.map(encodeStep)))

  private def encodeStep(log: StructLog): JValue =
    var obj: JObject = ("pc" -> JInt(log.pc)) ~
      ("op" -> JString(log.op)) ~
      ("gas" -> JInt(log.gas)) ~
      ("gasCost" -> JInt(log.gasCost)) ~
      ("depth" -> JInt(log.depth)) ~
      ("stack" -> JArray(log.stack.map(encodeHex).toList))

    log.memory.foreach(mem => obj = obj ~ ("memory" -> JArray(mem.map(JString(_)).toList)))
    log.storage.foreach(st =>
      obj = obj ~ ("storage" -> JObject(st.toList.map { case (k, v) => JField(k, JString(v)) }))
    )
    log.error.foreach(e => obj = obj ~ ("error" -> JString(e)))
    log.returnData.foreach(rd => obj = obj ~ ("returnData" -> encodeHexBytes(rd)))

    obj

  /** A stack word as go-ethereum's `hexutil.U256` (`Hex()`): `"0x"` and the minimal lowercase digits, `"0x0"` for zero,
    * as `"0x" + toBigInt.toString(16)` was (spec 021 S2, the trace goldens).
    */
  private def encodeHex(value: UInt256): JString =
    JString(value.toHexQuantity)

  private def encodeHexBytes(bs: ByteString): JString =
    if bs.isEmpty then JString("0x")
    else JString("0x" + Hex.toHexString(bs.toArray))
