package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.utils.Hex

/** Native callTracer matching go-ethereum's eth/tracers/native/call.go and the execution-apis `CallFrame` schema
  * (src/schemas/call-tracer.yaml):
  * {{{
  * {
  *   "type": "CALL",
  *   "from": "0x...",
  *   "to": "0x...",
  *   "gas": "0x1e848",
  *   "gasUsed": "0xb2ee",
  *   "value": "0x0",
  *   "input": "0x...",
  *   "output": "0x...",
  *   "error": "execution reverted",
  *   "revertReason": "ERC20: ...",
  *   "calls": [ ... ],
  *   "logs": [ { "address", "topics", "data", "position", "index" } ]
  * }
  * }}}
  *
  * Absent fields are omitted, never null or empty: `output` when the frame returned nothing (and on a failure other
  * than a revert), `to` on a CREATE that failed (no contract was created), `value` on STATICCALL, `calls` and `logs`
  * when there are none. `input` is always there.
  *
  * What the execution hooks give and what the schema asks:
  *   - `onCallEnter` carries go-ethereum's `captureBegin` arguments: the opcode that opened the frame, a CREATE's
  *     address, a DELEGATECALL's `from` (the calling frame's address) and value (the calling frame's) (B-615); the root
  *     CREATE's address is the caller's (`rootCreateAddress`), as `onTxStart` is told none;
  *   - a SELFDESTRUCT is a frame of its own (gas and gasUsed 0, `to` the beneficiary, `value` the balance), made when
  *     the opcode completes;
  *   - a log (`withLog`) is read from the LOG opcode's completed step, at the position the frame's subcalls give; the
  *     logs of a failed frame and of its descendants never took effect and are dropped, and `index` counts the logs
  *     that did, from `logIndexBase` (the logs of the block's earlier transactions, as the receipt's `logIndex` does).
  *
  * Besu reference: FlatTraceGenerator produces OpenEthereum flat trace format (different schema). This tracer matches
  * go-ethereum's callTracer nested call tree format, which is the standard for debug_traceTransaction with {tracer:
  * "callTracer"}.
  *
  * @param onlyTopCall
  *   when true, only the root frame is reported (no subcall frames, no `calls`); logs of subcalls are still counted in
  *   the numbering
  * @param withLog
  *   collect the logs each frame emitted
  * @param logIndexBase
  *   the number of logs the block's earlier transactions emitted
  * @param rootCreateAddress
  *   the address a root CREATE creates, when the transaction creates a contract
  */
class CallTracer(
    onlyTopCall: Boolean = false,
    withLog: Boolean = false,
    logIndexBase: BigInt = 0,
    rootCreateAddress: Option[Address] = None
) extends ExecutionTracer:

  final private class CallFrame(
      val opCode: String,
      val parent: Option[CallFrame],
      val from: Address,
      var to: Option[Address],
      val gas: BigInt,
      val value: Option[BigInt],
      val input: ByteString,
      // the address the frame executes as: what a DELEGATECALL / CALLCODE child, a SELFDESTRUCT and a log name
      val context: Address,
      // the value of the frame's context, which a DELEGATECALL child reports as its own: a STATICCALL frame's is 0
      val contextValue: BigInt
  ):
    var gasUsed: BigInt = 0
    // an atomic batch rolled this frame back after it succeeded: its logs never took effect (PR-909)
    var rolledBack: Boolean = false
    var output: ByteString = ByteString.empty
    var error: Option[String] = None
    var revertReason: Option[String] = None
    val calls: mutable.ArrayBuffer[CallFrame] = mutable.ArrayBuffer.empty
    val logs: mutable.ArrayBuffer[CallLog] = mutable.ArrayBuffer.empty

    def failed: Boolean = error.isDefined
    def reverted: Boolean = error.exists(_.contains("execution reverted"))

    /** No frame from this one up to the root failed: what a log needs to have taken effect. */
    // A frame transaction's root fails when any frame did, but the logs of the frames that succeeded stay in their
    // receipts (PR-909: the logs of `calls[i]` are `frameReceipts[i].logs`), so the root does not count for them.
    def tookEffect: Boolean =
      !failed && !rolledBack && parent.forall(p => (frameTx && p.parent.isEmpty) || p.tookEffect)

  final private case class CallLog(entry: TxLogEntry, position: Int, seq: Int, frame: CallFrame)

  private val callStack = mutable.Stack[CallFrame]()
  private var rootFrame: Option[CallFrame] = None
  // every log of the transaction in emission order, collected or not: the numbering counts them all
  private val allLogs = mutable.ArrayBuffer[CallLog]()

  override def onTxStart(from: Address, to: Option[Address], gas: BigInt, value: BigInt, input: ByteString): Unit =
    val created = if to.isEmpty then rootCreateAddress else None
    val frame = CallFrame(
      opCode = if to.isDefined then "CALL" else "CREATE",
      parent = None,
      from = from,
      to = to.orElse(created),
      gas = gas,
      value = Some(value),
      input = input,
      context = to.orElse(created).getOrElse(Address(0)),
      contextValue = value
    )
    callStack.push(frame)
    rootFrame = Some(frame)

  override def onTxEnd(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if callStack.nonEmpty then
      val frame = callStack.pop()
      close(frame, gasUsed, output, error)

  // ── EIP-8141 frame transactions (execution-apis PR-909): the root is a synthetic CALL from the sender to ENTRY_POINT,
  // and frame `i` is `calls(i)`, its own calls nested under it. A frame sits at stack depth 2 (root, frame).
  private var frameTx = false
  private val frameEntries = mutable.ArrayBuffer[CallFrame]()

  override def onFrameTxStart(sender: Address, beneficiary: Address, gasLimit: BigInt): Unit =
    frameTx = true
    super.onFrameTxStart(sender, beneficiary, gasLimit)

  override def onFrameStart(
      index: Int,
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    val static = opCode == "STATICCALL"
    val frame = CallFrame(
      opCode = opCode,
      parent = callStack.headOption,
      from = from,
      to = Some(to),
      gas = gas,
      value = if static then None else Some(value),
      input = ByteString.fromArrayUnsafe(input.toArray),
      context = to,
      contextValue = if static then BigInt(0) else value
    )
    callStack.push(frame)
    frameEntries += frame

  override def onFrameEnd(
      index: Int,
      gasUsed: BigInt,
      output: ByteString,
      error: Option[String],
      enteredEvm: Boolean
  ): Unit =
    if callStack.size > 1 then
      val frame = callStack.pop()
      close(frame, gasUsed, output, error)
      callStack.top.calls += frame // the frame entries stay under `onlyTopCall`: only the calls below them go

  override def onFrameRolledBack(index: Int): Unit =
    if index >= 0 && index < frameEntries.size then frameEntries(index).rolledBack = true

  override def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    val parent = callStack.headOption
    // a DELEGATECALL runs with its caller's value, which the hook gives (0 under a STATICCALL); a STATICCALL has none
    val contextValue = if opCode == "STATICCALL" then BigInt(0) else value
    // a DELEGATECALL or CALLCODE runs as its caller (the hook's `from`); a CALL, STATICCALL or CREATE as `to`
    val context = opCode match
      case "DELEGATECALL" | "CALLCODE" => from
      case _                           => to
    val frame = CallFrame(
      opCode = opCode,
      parent = parent,
      from = from,
      to = Some(to),
      gas = gas,
      value = if opCode == "STATICCALL" then None else Some(value),
      // `input` may be a view of the caller's memory, valid only during this call (ExecutionTracer rule 3): the frame
      // is rendered at getResult, so it keeps an owned copy (spec 021 S4, RP-5 B5). The VM copies nothing for tracers.
      input = ByteString.fromArrayUnsafe(input.toArray),
      context = context,
      contextValue = contextValue
    )
    callStack.push(frame)

  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if callStack.size > 1 then // size <= 1: don't pop the root frame
      val frame = callStack.pop()
      close(frame, gasUsed, output, error)
      if !onlyTopCall then callStack.top.calls += frame

  private def close(frame: CallFrame, gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    frame.gasUsed = gasUsed
    frame.error = error
    // the data a frame returns is the result of a success or a revert; another failure returns nothing
    if error.isEmpty || frame.reverted then frame.output = output
    if frame.reverted then frame.revertReason = RevertReason.decode(output).filter(_.nonEmpty)

  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit =
    if nextState.error.isEmpty && callStack.nonEmpty then
      opCode match
        case SELFDESTRUCT if prevState.stack.size >= 1 && !onlyTopCall =>
          val frame = callStack.top
          val ownAddress = prevState.env.ownerAddr
          val beneficiary = prevState.stack.addressAt(0)
          val selfdestruct = CallFrame(
            opCode = "SELFDESTRUCT",
            parent = Some(frame),
            from = frame.context,
            to = Some(beneficiary),
            gas = 0,
            value = Some(prevState.world.getBalance(ownAddress).toBigInt),
            input = ByteString.empty,
            context = frame.context,
            contextValue = frame.contextValue
          )
          frame.calls += selfdestruct
        case _: LogOp if nextState.logs.size > prevState.logs.size => record(nextState.logs.last)
        case _                                                     => ()
      // a SELFDESTRUCT that moves value emits the EIP-7708 transfer log from its own step
      if opCode == SELFDESTRUCT && nextState.logs.size > prevState.logs.size then
        nextState.logs.drop(prevState.logs.size).foreach(record)

  // The log belongs to the call that is running: told by the VM as a call starts (the EIP-7708 transfer log of a value
  // transfer, which precedes the call's own logs) or read from a LOG step.
  override def onLog(entry: TxLogEntry): Unit = if callStack.nonEmpty then record(entry)

  private def record(entry: TxLogEntry): Unit =
    val frame = callStack.top
    val log = CallLog(entry, if onlyTopCall then 0 else frame.calls.size, allLogs.size, frame)
    allLogs += log
    if withLog && (!onlyTopCall || callStack.size == 1 || (frameTx && callStack.size == 2)) then frame.logs += log

  override def getResult: JValue = rootFrame match
    case Some(frame) => encodeFrame(frame, logIndices)
    case None        => JNull

  /** The index of each log that took effect (by its emission number): the logs of the block's earlier transactions,
    * then these in order. A log of a failed frame, or under one, has none.
    */
  private def logIndices: Map[Int, BigInt] =
    allLogs.filter(_.frame.tookEffect).zipWithIndex.map { case (log, rank) => log.seq -> (logIndexBase + rank) }.toMap

  private def encodeFrame(frame: CallFrame, indices: Map[Int, BigInt]): JValue =
    val fields = mutable.ListBuffer[JField]()
    fields += JField("type", JString(frame.opCode))
    fields += JField("from", encodeAddress(frame.from))
    // a CREATE that failed created nothing
    frame.to.filterNot(_ => frame.failed && isCreate(frame)).foreach(to => fields += JField("to", encodeAddress(to)))
    frame.value.foreach(v => fields += JField("value", encodeHex(v)))
    fields += JField("gas", encodeHex(frame.gas))
    fields += JField("gasUsed", encodeHex(frame.gasUsed))
    fields += JField("input", encodeHexBytes(frame.input))
    if frame.output.nonEmpty then fields += JField("output", encodeHexBytes(frame.output))
    frame.error.foreach(e => fields += JField("error", JString(e)))
    frame.revertReason.foreach(r => fields += JField("revertReason", JString(r)))
    if frame.calls.nonEmpty then fields += JField("calls", JArray(frame.calls.toList.map(encodeFrame(_, indices))))
    val logs = frame.logs.toList.flatMap(log => indices.get(log.seq).map(encodeLog(log, _)))
    if logs.nonEmpty then fields += JField("logs", JArray(logs))
    JObject(fields.toList)

  private def isCreate(frame: CallFrame): Boolean = frame.opCode == "CREATE" || frame.opCode == "CREATE2"

  private def encodeLog(log: CallLog, index: BigInt): JValue =
    JObject(
      "address" -> encodeAddress(log.entry.loggerAddress),
      "topics" -> JArray(log.entry.logTopics.toList.map(encodeHexBytes)),
      "data" -> encodeHexBytes(log.entry.data),
      "position" -> encodeHex(BigInt(log.position)),
      "index" -> encodeHex(index)
    )

  private def encodeAddress(addr: Address): JString =
    JString("0x" + Hex.toHexString(addr.bytes.toArray))

  private def encodeHex(value: BigInt): JString =
    JString("0x" + value.toString(16))

  private def encodeHexBytes(bs: ByteString): JString =
    if bs.isEmpty then JString("0x")
    else JString("0x" + Hex.toHexString(bs.toArray))
