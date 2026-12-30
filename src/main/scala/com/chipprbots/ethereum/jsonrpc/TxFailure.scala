package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.FiniteDuration
import scala.util.control.NoStackTrace

import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JValue

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.vm.CodeStoreOutOfGas
import com.chipprbots.ethereum.vm.ExecutionTracer
import com.chipprbots.ethereum.vm.INVALID
import com.chipprbots.ethereum.vm.OpCode
import com.chipprbots.ethereum.vm.OutOfGas
import com.chipprbots.ethereum.vm.PreCompiledContractFail
import com.chipprbots.ethereum.vm.ProgramError
import com.chipprbots.ethereum.vm.ProgramErrorText
import com.chipprbots.ethereum.vm.ProgramState
import com.chipprbots.ethereum.vm.RevertOccurs
import com.chipprbots.ethereum.vm.RevertReason
import com.chipprbots.ethereum.vm.Storage
import com.chipprbots.ethereum.vm.WorldStateProxy

/** What a mined transaction failed of, found by running it again on the state it ran on (B-1279).
  *
  * @param error
  *   the error in the words `debug_traceTransaction` has for it
  * @param reason
  *   the text a revert gave (`Error(string)` or `Panic(uint256)`): a contract's own words, uncleaned, cut to
  *   [[TxFailure.MaxReason]]
  * @param returned
  *   the first [[TxFailure.MaxReturned]] bytes a revert returned
  * @param inner
  *   a call made inside it that failed
  * @param passedOn
  *   whether the transaction reverted with the very data `inner` did, so that `inner` is where the failure began. Where
  *   not, it may have gone on after `inner` and failed of something else
  * @param toPrecompile
  *   whether its recipient is a precompiled contract of the block's fork, which runs no code
  * @param frames
  *   of a frame transaction (EIP-8141), the frames that failed, by index, each with its error
  */
final case class TxFailure(
    kind: TxFailure.Kind,
    error: String,
    reason: Option[String] = None,
    returned: ByteString = ByteString.empty,
    inner: Option[TxFailure.Call] = None,
    passedOn: Boolean = false,
    toPrecompile: Boolean = false,
    frames: Vector[(Int, String)] = Vector.empty
)

object TxFailure:

  enum Kind:
    case OutOfGas, Reverted, Precompile, Collision, Invalid, Frames

  /** A failed call: made by `opCode` to `to` at `depth` (1 for one the transaction's own code made), given `gas`. */
  final case class Call(depth: Int, opCode: String, to: Address, gas: BigInt, error: String, reason: Option[String])

  val MaxReason: Int = 400
  val MaxReturned: Int = 68
  val MaxFrames: Int = 20

  /** The most gas a replay may spend: what the block used before the transaction, all of which is run again, and the
    * transaction's own limit.
    */
  val MaxGas: BigInt = BigInt(100_000_000)

  /** What a caller hears of a lookup that took too long, whoever gave it up. */
  val GaveUp: String = "running it again took too long, so that was given up"

  /** The replay gives up. */
  case object TooLong extends RuntimeException("the replay took too long") with NoStackTrace

  /** The error of a creation whose address already holds a contract (EIP-684). The VM runs the INVALID instruction in
    * place of its init code, so its own error text would name an instruction nobody wrote.
    */
  val Collision: String = "the new contract's address already holds a contract"

  def reasonOf(output: ByteString): Option[String] =
    RevertReason.decode(output).filter(_.nonEmpty).map(_.take(MaxReason))

  /** The failure of `tx`, which ended in `error` and returned `output`, with what `tracer` saw inside it. */
  def of(
      tx: Transaction,
      error: ProgramError,
      output: ByteString,
      tracer: FailureTracer,
      toPrecompile: Boolean
  ): TxFailure =
    val collided = tx.isContractInit && tracer.startedInvalid && !FailureTracer.beginsInvalid(tx.payload)
    val kind = error match
      case _ if collided                 => Kind.Collision
      case OutOfGas | CodeStoreOutOfGas  => Kind.OutOfGas
      case RevertOccurs                  => Kind.Reverted
      case PreCompiledContractFail(_, _) => Kind.Precompile
      case _                             => Kind.Invalid
    val reverted = kind == Kind.Reverted
    TxFailure(
      kind = kind,
      error = if collided then Collision else ProgramErrorText.vmErrorMessage(error),
      reason = if reverted then reasonOf(output) else None,
      returned = if reverted then ByteString.fromArray(output.take(MaxReturned).toArray) else ByteString.empty,
      inner = tracer.lastFailedCall,
      passedOn = reverted && tracer.passedOn(output),
      toPrecompile = toPrecompile
    )

/** The time one lookup has, from when it was asked for: what it waits, every try and the block's earlier transactions
  * included. One replay at a time reads it.
  */
final class ReplayClock(deadline: FiniteDuration, nanoTime: () => Long = () => System.nanoTime()):
  private val until = nanoTime() + deadline.toNanos
  private var steps = 0

  /** Ends the replay with [[TxFailure.TooLong]] once the time is up. */
  def check(): Unit = if nanoTime() - until > 0 then throw TxFailure.TooLong

  /** [[check]] at every so many instructions. */
  def step(): Unit =
    steps += 1
    if steps == ReplayClock.CheckEvery then
      steps = 0
      check()

object ReplayClock:
  val CheckEvery: Int = 1024

/** Watches a block's earlier transactions for the time alone. */
final class ClockTracer(clock: ReplayClock) extends ExecutionTracer:
  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      state: ProgramState[W, S]
  ): Unit = clock.step()

  /** Not a tracer a client can ask for. */
  override def getResult: JValue = JNull

/** Keeps of a transaction's calls only the last that failed, so its memory is bounded by the call depth however much
  * the transaction does; `callTracer` keeps every call's input. It ends the run when `clock` says so.
  */
final class FailureTracer(clock: ReplayClock) extends ExecutionTracer:
  import FailureTracer.*

  final private class Running(val opCode: String, val to: Address, val gas: BigInt, val beginsInvalid: Boolean):
    var failed: Option[Failed] = None
    var startedInvalid: Boolean = false
    def collided: Boolean = opCode.startsWith("CREATE") && startedInvalid && !beginsInvalid

  private var calls: List[Running] = Nil
  private var topFailed: Option[Failed] = None
  private var topStartedInvalid = false
  // no instruction of the frame that runs now has run yet
  private var fresh = true
  private var failedFrames = Vector.empty[(Int, String)]

  def lastFailedCall: Option[TxFailure.Call] = topFailed.map(_.call)

  /** Whether the last failed call returned `output`, and that is not nothing. */
  def passedOn(output: ByteString): Boolean = topFailed.exists(_.passedOnAs(output))

  /** Whether the transaction's first instruction was INVALID. */
  def startedInvalid: Boolean = topStartedInvalid
  def frames: Vector[(Int, String)] = failedFrames

  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      state: ProgramState[W, S]
  ): Unit =
    clock.step()
    if fresh then
      fresh = false
      if opCode == INVALID then calls.headOption.fold { topStartedInvalid = true }(_.startedInvalid = true)

  override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
      code: Byte,
      state: ProgramState[W, S]
  ): Unit = fresh = false

  override def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit =
    fresh = true
    calls = Running(opCode, to, gas, beginsInvalid(input)) :: calls

  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    fresh = false
    calls match
      case call :: callers =>
        calls = callers
        error.foreach { e =>
          // where a call handed on what one inside it reverted with, the innermost is where it began; one that failed
          // of its own is told as itself
          val seen = call.failed.filter(_.passedOnAs(output)).getOrElse {
            val why = if call.collided then TxFailure.Collision else e
            Failed(
              TxFailure.Call(callers.size + 1, call.opCode, call.to, call.gas, why, TxFailure.reasonOf(output)),
              output
            )
          }
          callers.headOption match
            case Some(caller) => caller.failed = Some(seen)
            case None         => topFailed = Some(seen)
        }
      case Nil => ()

  override def onFrameEnd(
      index: Int,
      gasUsed: BigInt,
      output: ByteString,
      error: Option[String],
      enteredEvm: Boolean
  ): Unit =
    error.foreach { e =>
      if failedFrames.sizeIs < TxFailure.MaxFrames then
        val why = TxFailure.reasonOf(output).filter(_ => e == Reverted).fold(e)(r => s"$e: $r")
        failedFrames = failedFrames :+ (index -> why)
    }

  /** Not a tracer a client can ask for. */
  override def getResult: JValue = JNull

object FailureTracer:
  private val Reverted = ProgramErrorText.vmErrorMessage(RevertOccurs)

  /** Whether `code` starts with the INVALID instruction of its own. */
  private[jsonrpc] def beginsInvalid(code: ByteString): Boolean = code.headOption.contains(INVALID.code)

  final private case class Failed(call: TxFailure.Call, output: ByteString):
    def passedOnAs(other: ByteString): Boolean = output.nonEmpty && output == other
