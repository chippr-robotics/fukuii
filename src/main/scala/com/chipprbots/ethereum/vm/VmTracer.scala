package com.chipprbots.ethereum.vm

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.utils.Hex

/** Parity-format vmTrace tracer for trace_replayBlockTransactions / trace_replayTransaction.
  *
  * Besu reference: ethereum/api/.../results/tracing/vm/VmTraceGenerator.java
  *
  * Produces the vmTrace field matching OpenEthereum / Besu format:
  * {{{
  * {
  *   "code": "0x...",
  *   "ops": [
  *     {
  *       "cost": 3,
  *       "ex": {
  *         "mem": {"data": "0x...", "off": 32},
  *         "push": ["0x1"],
  *         "store": {"key": "0x0", "val": "0x1"},
  *         "used": 21000
  *       },
  *       "pc": 0,
  *       "sub": null
  *     }
  *   ]
  * }
  * }}}
  *
  * Frame stack mirrors the call depth. onCallEnter pushes a new frame; onCallExit encodes it and attaches it as the
  * `sub` field on the triggering CALL/CREATE op in the parent frame.
  *
  * Divergence from Besu: VmTraceGenerator post-processes TraceFrames; this tracer streams during execution.
  * Semantically equivalent for standard use cases.
  */
class VmTracer extends ExecutionTracer:

  private case class VmFrame(
      var code: ByteString = ByteString.empty,
      ops: mutable.ArrayBuffer[VmOp] = mutable.ArrayBuffer.empty
  )

  private case class VmOp(
      pc: Int,
      cost: BigInt,
      exUsed: BigInt,
      exPush: Seq[UInt256], // immutable words, owned by the op
      exMem: Option[(BigInt, ByteString)], // (offset, data written)
      exStore: Option[(BigInt, BigInt)], // (key, value written)
      var sub: Option[JValue] = None,
      // a frame transaction's synthetic operation names the frame's call (PR-909); an opcode's op carries no name
      op: Option[String] = None
  )

  private val frameStack = mutable.Stack[VmFrame]()
  private var rootFrame: Option[VmFrame] = None

  override def onTxStart(from: Address, to: Option[Address], gas: BigInt, value: BigInt, input: ByteString): Unit =
    val frame = VmFrame()
    frameStack.push(frame)
    rootFrame = Some(frame)

  override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      prevState: ProgramState[W, S],
      nextState: ProgramState[W, S]
  ): Unit =
    if frameStack.nonEmpty then
      val frame = frameStack.top

      if frame.code.isEmpty then frame.code = prevState.env.program.code

      // In BigInt: the frame's gas is 64-bit (spec 039 S2), and a frame may start below zero.
      val cost = BigInt(prevState.gas) - BigInt(nextState.gas)
      val exUsed = BigInt(nextState.gas)

      val exPush: Seq[UInt256] =
        // the top alpha words, or as many as there are (an error step's stack can be shorter), each an owned word
        if opCode.alpha > 0 then List.tabulate(math.min(opCode.alpha, nextState.stack.size))(nextState.stack.peek)
        else Seq.empty

      // The bytes the instruction wrote, from the live post-step buffer (ExecutionTracer memory rule 2) as an owned
      // `copyOut`, since the frame is kept to getResult (spec 021 S4, RP-5 B3). The offset is the word's `toInt` and the
      // end an Int sum, as before: after a halted MSTORE at 2^31 - 32 .. 2^31 - 1 or 2^256 - 1 the end overflows and
      // nothing is read, and at 2^31 the bytes at 0 are (TracerMemoryGoldenSpec pins every one).
      val exMem: Option[(BigInt, ByteString)] = opCode match
        case MSTORE if prevState.stack.size >= 2 =>
          val offset = prevState.stack.peek(0)
          val data = nextState.memory.copyOut(offset.toInt, UInt256.Size)
          Some((offset.toBigInt, data))
        case MSTORE8 if prevState.stack.size >= 2 =>
          val offset = prevState.stack.peek(0)
          val data = nextState.memory.copyOut(offset.toInt, 1)
          Some((offset.toBigInt, data))
        case _ =>
          None

      val exStore: Option[(BigInt, BigInt)] = opCode match
        case SSTORE if prevState.stack.size >= 2 =>
          val key = prevState.stack.peek(0).toBigInt
          val v = prevState.stack.peek(1).toBigInt
          Some((key, v))
        case _ =>
          None

      frame.ops += VmOp(
        pc = prevState.pc,
        cost = cost,
        exUsed = exUsed,
        exPush = exPush,
        exMem = exMem,
        exStore = exStore
      )

  // ── EIP-8141 frame transactions (execution-apis PR-909): the root has code `0x` and one synthetic operation per frame
  // that entered the EVM, in frame order: `pc` the frame index, `cost` the frame's execution limit, `ex.used` the
  // limit minus the gas the frame used, `sub` the frame's own trace; `op` is CALL or STATICCALL.
  private var frameOpCode = "CALL"
  private var frameLimit = BigInt(0)

  override def onFrameStart(
      index: Int,
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    frameOpCode = opCode
    frameLimit = gas
    frameStack.push(VmFrame())

  override def onFrameEnd(
      index: Int,
      gasUsed: BigInt,
      output: ByteString,
      error: Option[String],
      enteredEvm: Boolean
  ): Unit =
    if frameStack.size > 1 then
      val frame = frameStack.pop()
      if enteredEvm then
        frameStack.top.ops += VmOp(
          pc = index,
          cost = frameLimit,
          exUsed = frameLimit - gasUsed,
          exPush = Seq.empty,
          exMem = None,
          exStore = None,
          sub = Some(encodeFrame(frame)),
          op = Some(frameOpCode)
        )

  override def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    val frame = VmFrame()
    frameStack.push(frame)

  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    if frameStack.size > 1 then
      val frame = frameStack.pop()
      val encoded = encodeFrame(frame)
      if frameStack.nonEmpty && frameStack.top.ops.nonEmpty then frameStack.top.ops.last.sub = Some(encoded)

  override def getResult: JValue = rootFrame match
    case Some(frame) => encodeFrame(frame)
    case None        => JNull

  private def encodeFrame(frame: VmFrame): JValue =
    ("code" -> encodeHexBytes(frame.code)) ~
      ("ops" -> JArray(frame.ops.toList.map(encodeOp)))

  private def encodeOp(op: VmOp): JValue =
    val ex: JValue =
      ("mem" -> op.exMem
        .map { case (off, data) =>
          ("data" -> encodeHexBytes(data)) ~ ("off" -> JInt(off.bigInteger))
        }
        .getOrElse(JNull: JValue)) ~
        // A hex quantity per pushed word, as `"0x" + toBigInt.toString(16)` was (spec 021 S2, the trace goldens).
        ("push" -> JArray(op.exPush.map(v => JString(v.toHexQuantity)).toList)) ~
        ("store" -> op.exStore
          .map { case (k, v) =>
            ("key" -> JString("0x" + k.toString(16))) ~ ("val" -> JString("0x" + v.toString(16)))
          }
          .getOrElse(JNull: JValue)) ~
        ("used" -> JInt(op.exUsed.bigInteger))

    val fields: JObject = ("cost" -> JInt(op.cost.bigInteger)) ~
      ("ex" -> ex) ~
      ("pc" -> JInt(op.pc)) ~
      ("sub" -> op.sub.getOrElse(JNull: JValue))
    op.op.fold(fields)(name => JObject(fields.obj :+ JField("op", JString(name))))

  private def encodeHexBytes(bs: ByteString): JString =
    if bs.isEmpty then JString("0x")
    else JString("0x" + Hex.toHexString(bs.toArray))
