package com.chipprbots.ethereum.vm

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import org.apache.pekko.util.ByteString

import scala.annotation.unused
import scala.collection.mutable

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.JNothing
import org.json4s.JsonAST.JValue

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.StorageKey
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.vm.MockWorldState.*

/** The canonical text of an execution, and its SHA-256: what [[StepDigestGoldenSpec]] records (spec 039 FR-001).
  *
  * The text depends on values only, never on how a field is typed: spec 039 S2 turns gas from `BigInt` into `Long`, and
  * a digest that moved with it would prove nothing. So every number goes through [[num]], which has an overload for
  * each type a number is held in and writes decimal digits; bytes are hex; sets and maps are sorted by their text; an
  * error is a name written here plus its fields. Nothing here calls `toString` on a state, an error or a collection,
  * and nothing walks a case class.
  */
private[vm] object StepDigest:

  // ── Values ───────────────────────────────────────────────────────────────────────────────────────────────────────

  def num(n: BigInt): String = n.bigInteger.toString(10)
  def num(n: Long): String = java.lang.Long.toString(n)
  def num(n: Int): String = java.lang.Integer.toString(n)
  def num(n: UInt256): String = num(n.toBigInt)

  /** A cost, with everything past 2^63 - 1 written as 2^63 - 1. A state that ran out of gas holds the cost it could not
    * pay, which is up to about 260 bits while costs are `BigInt` and saturates when they are `Long`: the same outcome,
    * and no reader sees the difference (`StructLogTracer` gives a step that halts a cost of 0).
    */
  private def cost(n: BigInt): String = num(n.min(BigInt(Long.MaxValue)))
  @unused private def cost(n: Long): String = num(n)

  def hex(bytes: ByteString): String = Hex.toHexString(bytes.toArray)

  private def flag(b: Boolean): String = if b then "1" else "0"
  private def byte(code: Byte): String = num(code & 0xff)
  private def list(items: Iterable[String]): String = items.mkString("[", ",", "]")
  private def sorted(items: Iterable[String]): String = list(items.toSeq.sorted)
  private def addr(a: Address): String = hex(a.bytes)
  private def slot(at: (Address, StorageKey)): String = s"${addr(at._1)}:${num(at._2.value)}"

  /** Exhaustive over the sealed trait, so a new error does not compile until it has a name here. */
  def error(e: Option[ProgramError]): String = e match
    case None                                       => "-"
    case Some(InvalidOpCode(code))                  => s"InvalidOpCode(${byte(code)})"
    case Some(OpCodeNotAvailableInStaticContext(c)) => s"OpCodeNotAvailableInStaticContext(${byte(c)})"
    case Some(OutOfGas)                             => "OutOfGas"
    case Some(InvalidJump(dest))                    => s"InvalidJump(${num(dest)})"
    case Some(StackUnderflow(len, required))        => s"StackUnderflow(${num(len)},${num(required)})"
    case Some(StackOverflow(len, limit))            => s"StackOverflow(${num(len)},${num(limit)})"
    case Some(InvalidCall)                          => "InvalidCall"
    case Some(PreCompiledContractFail(_, input))    => s"PreCompiledContractFail(${hex(input)})"
    case Some(RevertOccurs)                         => "RevertOccurs"
    case Some(ReturnDataOverflow)                   => "ReturnDataOverflow"
    case Some(InvalidCode)                          => "InvalidCode"
    case Some(InitCodeSizeLimit)                    => "InitCodeSizeLimit"
    case Some(MaxCodeSizeExceeded)                  => "MaxCodeSizeExceeded"
    case Some(CodeStoreOutOfGas)                    => "CodeStoreOutOfGas"
    case Some(FrameHalt(reason))                    => s"FrameHalt($reason)"
    case Some(SelfDelegateHalt(reason))             => s"SelfDelegateHalt($reason)"

  private def log(entry: TxLogEntry): String =
    s"${addr(entry.loggerAddress)}:${list(entry.logTopics.map(hex))}:${hex(entry.data)}"

  // ── The steps ────────────────────────────────────────────────────────────────────────────────────────────────────

  final class StepLimitReached extends RuntimeException("more steps than the tracer's limit")

  /** Digests every step of every frame, in the order the VM tells them (a call's steps before the CALL's own). It reads
    * what it needs inside the hook and keeps no state. An undefined opcode is a step that leaves the gas alone. A run
    * of more than `limit` steps throws.
    */
  final class Tracer(limit: Int) extends ExecutionTracer:
    private val sha = MessageDigest.getInstance("SHA-256")
    private var count = 0

    /** The opcodes that completed a step without an error. */
    val completed: mutable.Set[OpCode] = mutable.Set.empty

    def steps: Int = count
    def digest: String = Hex.toHexString(sha.digest())

    private def step(
        kind: String,
        code: Byte,
        before: ProgramState[?, ?],
        gasAfter: String,
        errorAfter: String
    ): Unit =
      if count == limit then throw new StepLimitReached
      count += 1
      val line = s"$kind pc=${num(before.pc)} op=${byte(code)} gas=${num(before.gas)}>$gasAfter " +
        s"depth=${num(before.env.callDepth)} stack=${num(before.stack.size)} error=$errorAfter\n"
      sha.update(line.getBytes(StandardCharsets.UTF_8))

    override def onStep[W <: WorldStateProxy[W, S], S <: Storage[S]](
        opCode: OpCode,
        prevState: ProgramState[W, S],
        nextState: ProgramState[W, S]
    ): Unit =
      if nextState.error.isEmpty then completed += opCode
      step("step", opCode.code, prevState, num(nextState.gas), error(nextState.error))

    override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
        code: Byte,
        state: ProgramState[W, S]
    ): Unit =
      step("undefined", code, state, num(state.gas), error(Some(InvalidOpCode(code))))

    override def getResult: JValue = JNothing

  // ── The final state ──────────────────────────────────────────────────────────────────────────────────────────────

  private def world(w: MockWorldState): String =
    val everyone = w.accounts.keySet ++ w.codeRepo.keySet ++ w.storages.keySet
    val accounts = everyone.map { a =>
      val account = w.getAccount(a) match
        case Some(acc) => s"nonce=${num(acc.nonce)} balance=${num(acc.balance)}"
        case None      => "absent"
      val slots = sorted(w.getStorage(a).data.map { case (k, v) => s"${num(k)}=${num(v)}" })
      s"${addr(a)} $account code=${hex(w.getCode(a))} storage=$slots"
    }
    s"${sorted(accounts)} touched=${sorted(w.touchedAccounts.map(addr))}"

  private def reads(recorder: Option[BlockAccessRecorder]): String = recorder match
    case None => "-"
    case Some(r) =>
      val slots = r.slots.map { case (a, words) => s"${addr(a)}:${sorted(words.map(num(_)))}" }
      s"${sorted(r.addresses.map(addr))} ${sorted(slots)}"

  private def internal(tx: InternalTransaction): String =
    s"${byte(tx.opcode.code)}:${addr(tx.from)}:${tx.to.fold("-")(addr)}:${num(tx.gasLimit)}:${num(tx.value)}:${hex(tx.data)}"

  private def journal(j: FrameJournal): String =
    val owners = j.sstoreOwners.map { case ((a, key), frame) => s"${addr(a)}:${num(key)}=${num(frame)}" }
    val refills = j.crossFrameRefills.map { case (frame, amount) => s"${num(frame)}=${num(amount)}" }
    s"payer=${j.payer.fold("-")(addr)} senderApproved=${flag(j.senderApproved)} owners=${sorted(owners)} " +
      s"refills=${sorted(refills)}"

  /** The fields only some executions use, as lines written when there is something in them: EIP-8141's journal,
    * EIP-7851's pending indicators and the traced internal transactions. A line that is absent says the field is empty.
    */
  private def rare(s: PS): Seq[(String, String)] = Seq(
    Option.when(s.internalTxs.nonEmpty)("internalTxList" -> list(s.internalTxs.map(internal))),
    Option.when(s.pendingDelegations.nonEmpty)(
      "pendingDelegations" -> sorted(s.pendingDelegations.map { case (a, to) => s"${addr(a)}=${addr(to)}" })
    ),
    Option.when(s.frameJournal != FrameJournal.Empty)("frameJournal" -> journal(s.frameJournal))
  ).flatten

  /** The final state of a run as text, one field to a line. Beyond the fields FR-001 lists it has the stack's words,
    * the memory, and the four gas counters of the state's `ProgramResult`: without the first two, what GAS, PC or PUSHn
    * put on the stack would be in no digest. The block accesses are sorted: the recorder holds sets, and the order of
    * the block access list is made from them later, outside the interpreter.
    */
  def finalText(s: PS, recorder: Option[BlockAccessRecorder]): String =
    val result = s.toResult
    val fields = Seq(
      "gas" -> num(s.gas),
      "pc" -> num(s.pc),
      "halted" -> flag(s.halted),
      "error" -> error(s.error),
      "returnData" -> hex(s.returnData),
      "gasRefund" -> num(s.gasRefund),
      "logs" -> list(s.logs.map(log)),
      "addressesToDelete" -> sorted(s.addressesToDelete.map(addr)),
      "accessedAddresses" -> sorted(s.accessedAddresses.map(addr)),
      "accessedStorageKeys" -> sorted(s.accessedStorageKeys.map(slot)),
      "createdAddresses" -> sorted(s.createdAddresses.map(addr)),
      "transientStorage" -> sorted(s.transientStorage.map { case (at, v) => s"${slot(at)}=${num(v)}" }),
      "internalTxs" -> num(s.internalTxs.size),
      "stateGasReservoir" -> num(s.stateGasReservoir),
      "evmStateGasUsed" -> num(s.evmStateGasUsed),
      "stateGasFromGasLeft" -> num(s.stateGasFromGasLeft),
      "stateGasBaseline" -> num(s.stateGasBaseline),
      "stateGasCommitted" -> num(s.stateGasCommitted),
      "opcodeGasCost" -> cost(s.opcodeGasCost),
      "stack" -> list(s.stack.toSeq.map(num(_))),
      "memory" -> s"${num(s.memory.size)}:${hex(s.memory.copyOut(0, s.memory.size))}",
      "result.gasRemaining" -> num(result.gasRemaining),
      "result.stateGasReservoir" -> num(result.stateGasReservoir),
      "result.evmStateGasUsed" -> num(result.evmStateGasUsed),
      "result.stateGasFromGasLeft" -> num(result.stateGasFromGasLeft),
      "world" -> world(s.world),
      "blockAccesses" -> reads(recorder)
    )
    (fields ++ rare(s)).map { case (field, value) => s"$field=$value\n" }.mkString

  def sha256(text: String): String =
    Hex.toHexString(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))
