package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.FiniteDuration
import scala.util.control.NoStackTrace

import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JValue

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.vm.CodeStoreOutOfGas
import com.chipprbots.ethereum.vm.ExecutionTracer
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
  *   the last call made inside it that failed: often, but not always, why the transaction did
  * @param ranCode
  *   whether any instruction ran; a precompiled contract has none
  * @param frames
  *   of a frame transaction (EIP-8141), the frames that failed, by index, each with its error
  */
final case class TxFailure(
    kind: TxFailure.Kind,
    error: String,
    reason: Option[String] = None,
    returned: ByteString = ByteString.empty,
    inner: Option[TxFailure.Call] = None,
    ranCode: Boolean = true,
    frames: Vector[(Int, String)] = Vector.empty
)

object TxFailure:

  enum Kind:
    case OutOfGas, Reverted, Precompile, Invalid, Frames

  /** A failed call: made by `opCode` to `to` at `depth` (1 for one the transaction's own code made), given `gas`. */
  final case class Call(depth: Int, opCode: String, to: Address, gas: BigInt, error: String, reason: Option[String])

  val MaxReason: Int = 400
  val MaxReturned: Int = 68
  val MaxFrames: Int = 20

  /** The most gas a replay may spend: what the block used before the transaction, all of which is run again, and the
    * transaction's own limit.
    */
  val MaxGas: BigInt = BigInt(100_000_000)

  /** The tracer gives up. */
  case object TooLong extends RuntimeException("the replay took too long") with NoStackTrace

  def reasonOf(output: ByteString): Option[String] =
    RevertReason.decode(output).filter(_.nonEmpty).map(_.take(MaxReason))

  /** The failure of a call that ended in `error` and returned `output`, with what `tracer` saw inside it. */
  def of(error: ProgramError, output: ByteString, tracer: FailureTracer): TxFailure =
    val kind = error match
      case OutOfGas | CodeStoreOutOfGas  => Kind.OutOfGas
      case RevertOccurs                  => Kind.Reverted
      case PreCompiledContractFail(_, _) => Kind.Precompile
      case _                             => Kind.Invalid
    val reverted = kind == Kind.Reverted
    TxFailure(
      kind = kind,
      error = ProgramErrorText.vmErrorMessage(error),
      reason = if reverted then reasonOf(output) else None,
      returned = if reverted then ByteString.fromArray(output.take(MaxReturned).toArray) else ByteString.empty,
      inner = tracer.lastFailedCall,
      ranCode = tracer.ranCode
    )

/** Keeps of a transaction's calls only the last that failed, so its memory is bounded by the call depth however much
  * the transaction does; `callTracer` keeps every call's input. It ends the run with [[TxFailure.TooLong]] once
  * `deadline` has passed.
  */
final class FailureTracer(deadline: FiniteDuration, nanoTime: () => Long = () => System.nanoTime())
    extends ExecutionTracer:
  import FailureTracer.*

  final private class Running(val opCode: String, val to: Address, val gas: BigInt):
    var failed: Option[TxFailure.Call] = None

  private val until = nanoTime() + deadline.toNanos
  private var steps = 0L
  private var calls: List[Running] = Nil
  private var topFailed: Option[TxFailure.Call] = None
  private var failedFrames = Vector.empty[(Int, String)]

  def lastFailedCall: Option[TxFailure.Call] = topFailed
  def ranCode: Boolean = steps > 0
  def frames: Vector[(Int, String)] = failedFrames

  override def onStepStart[W <: WorldStateProxy[W, S], S <: Storage[S]](
      opCode: OpCode,
      state: ProgramState[W, S]
  ): Unit =
    if steps % CheckEvery == 0 && nanoTime() - until > 0 then throw TxFailure.TooLong
    steps += 1

  override def onUndefinedOpcode[W <: WorldStateProxy[W, S], S <: Storage[S]](
      code: Byte,
      state: ProgramState[W, S]
  ): Unit = steps += 1

  override def onCallEnter(
      opCode: String,
      from: Address,
      to: Address,
      gas: BigInt,
      value: BigInt,
      input: ByteString
  ): Unit = calls = Running(opCode, to, gas) :: calls

  override def onCallExit(gasUsed: BigInt, output: ByteString, error: Option[String]): Unit =
    calls match
      case call :: callers =>
        calls = callers
        error.foreach { e =>
          // where a call failed because one inside it did, the innermost is what there is to know
          val seen = call.failed.getOrElse(
            TxFailure.Call(callers.size + 1, call.opCode, call.to, call.gas, e, TxFailure.reasonOf(output))
          )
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
  private val CheckEvery = 1024
  private val Reverted = ProgramErrorText.vmErrorMessage(RevertOccurs)
