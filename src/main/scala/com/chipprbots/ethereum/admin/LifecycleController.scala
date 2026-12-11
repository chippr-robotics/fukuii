package com.chipprbots.ethereum.admin

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.tailrec
import scala.concurrent.duration.*

import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.Role

/** A signal of the admin API (spec 023 data-model §2). */
enum LifecycleSignal:
  case Drain, Fence, Unfence, Stop

/** Why a signal was not carried out. */
enum LifecycleError:
  /** `fence` and `unfence` on a role other than `ingest`. */
  case NotSupportedByRole(role: Role, signal: LifecycleSignal)

  /** The signal is not allowed from the current state: `409 invalid_transition`. */
  case InvalidTransition(from: LifecycleState, signal: LifecycleSignal)

  /** A registered hook failed; `name` is the hook's. */
  case HookFailed(name: String, cause: Throwable)

  /** A synchronous signal did not complete inside its bound: `504 timeout`. Returned, never thrown. */
  case Timeout

/** What a subsystem does when the node drains (spec 025's exporter, for one). Run in registration order. */
trait Drainable:
  def name: String
  def onDrain: IO[Unit]

/** The lifecycle state of the process and its signals (spec 023 data-model §2).
  *
  * S5a carries `drain` and `stop`; `fence` and `unfence` are in the transition table ([[LifecycleController.next]]) and
  * the error model, and the S5b slice (B-824) adds the methods that carry them out, with the marker, the sync pause and
  * the Engine API. Nothing here pauses the import: a drain refuses new RPC work and waits for what is in flight.
  *
  * It is the [[RpcGate]] of every JSON-RPC listener: an admitted request is counted until it is answered, and the drain
  * waits for the count to reach zero. The counter and the state are atomics, read by listeners on their own threads.
  *
  * @param pollEvery
  *   how often a drain looks at the count of requests in flight
  */
final class LifecycleController(val role: Role, pollEvery: FiniteDuration = 10.millis) extends RpcGate with Logger:
  import LifecycleController.*

  private val current = new AtomicReference[LifecycleState](LifecycleState.Running)
  private val active = new AtomicInteger(0)
  private val drainables = new AtomicReference[Vector[Drainable]](Vector.empty)
  private val hooksRan = new AtomicBoolean(false)
  private val drainStarted = new AtomicBoolean(false)

  def state: LifecycleState = current.get()

  /** The requests admitted and not yet answered. */
  def inFlight: Int = active.get()

  /** New RPC work is taken in `Running`, and in `Fenced`, where reads are served (the fence refuses transactions, S5b).
    */
  def accepting: Boolean = state match
    case LifecycleState.Running | LifecycleState.Fenced    => true
    case LifecycleState.Draining | LifecycleState.Stopping => false

  // Count first, then look at the state: a drain that has set `Draining` and read zero is sure that no request that saw
  // `Running` is still to be counted, since each of those counted before it looked.
  def enter(): Boolean =
    active.incrementAndGet()
    if accepting then true
    else
      active.decrementAndGet()
      false

  def exit(): Unit = active.decrementAndGet(): Unit

  /** Registers what `drain` runs, after the ones already registered. */
  def registerDrainable(hook: Drainable): Unit =
    drainables.updateAndGet(_ :+ hook): Unit

  @tailrec
  private def transition(signal: LifecycleSignal): Either[LifecycleError, LifecycleState] =
    val from = current.get()
    next(role, from, signal) match
      case left @ Left(_)                               => left
      case Right(to) if current.compareAndSet(from, to) => Right(to)
      case Right(_)                                     => transition(signal)

  /** Moves to `Draining` (idempotent from `Draining`; `Fenced` stays `Fenced`) and says the state it is in. It waits
    * for nothing: [[awaitDrained]] does.
    */
  def beginDrain(): Either[LifecycleError, LifecycleState] = transition(LifecycleSignal.Drain)

  /** Moves to `Stopping`, from any state. Idempotent. */
  def stop(): LifecycleState = transition(LifecycleSignal.Stop).fold(_ => LifecycleState.Stopping, identity)

  /** The drain: [[beginDrain]], then [[awaitDrained]] within `timeout`. */
  def drain(timeout: FiniteDuration): IO[Either[LifecycleError, LifecycleState]] =
    IO(beginDrain()).flatMap {
      case Left(error) => IO.pure(Left(error))
      case Right(to)   => awaitDrained(timeout).map(_.map(_ => to))
    }

  /** The drain without waiting for it, for the admin API: [[beginDrain]], and on the first drain starts
    * [[awaitDrained]] in the background, its outcome logged. A second drain starts nothing.
    */
  def startDrain(timeout: FiniteDuration)(using IORuntime): Either[LifecycleError, LifecycleState] =
    beginDrain().map { to =>
      if drainStarted.compareAndSet(false, true) then
        awaitDrained(timeout).unsafeRunAsync {
          case Right(Right(_)) => log.info("[Lifecycle] drained: no request in flight")
          case Right(Left(error)) =>
            log.warn(s"[Lifecycle] the drain ended with $error; requests still in flight: $inFlight")
          case Left(e) => log.warn("[Lifecycle] the drain failed", e)
        }
      to
    }

  /** Runs the drainable hooks (once, in registration order) and waits for the requests in flight to end, all within
    * `timeout`; the timeout is a `Left(Timeout)`, not an exception. A failing hook is `Left(HookFailed)` and the later
    * hooks do not run; the state stays `Draining`, since refusing new work is safe and the stop follows.
    *
    * Only after a drain began: from `Running` it is an `InvalidTransition`.
    */
  def awaitDrained(timeout: FiniteDuration): IO[Either[LifecycleError, Unit]] =
    IO(state).flatMap {
      case LifecycleState.Running =>
        IO.pure(Left(LifecycleError.InvalidTransition(LifecycleState.Running, LifecycleSignal.Drain)))
      case _ =>
        val work: IO[Either[LifecycleError, Unit]] = runHooks.flatMap {
          case Left(error) => IO.pure(Left(error))
          case Right(_)    => waitIdle.as(Right(()))
        }
        work.timeoutTo(timeout, IO.pure(Left(LifecycleError.Timeout)))
    }

  private def runHooks: IO[Either[LifecycleError, Unit]] =
    IO(hooksRan.compareAndSet(false, true)).flatMap {
      case false => IO.pure(Right(()))
      case true =>
        drainables.get().foldLeft(IO.pure(Right(()): Either[LifecycleError, Unit])) { (previous, hook) =>
          previous.flatMap {
            case Left(error) => IO.pure(Left(error))
            case Right(_) =>
              hook.onDrain.attempt.map(_.left.map(cause => LifecycleError.HookFailed(hook.name, cause)))
          }
        }
    }

  private def waitIdle: IO[Unit] =
    IO(active.get()).flatMap(n => if n <= 0 then IO.unit else IO.sleep(pollEvery) >> waitIdle)

object LifecycleController:

  /** The transition table of data-model §2: the state `signal` leads to from `from`, or why it does not.
    *
    * `Drain` from `Fenced` is allowed and leaves it `Fenced` (readiness was false already, and RPC starts answering
    * 503); `Fence` from `Fenced` and `Unfence` from `Fenced` follow the contract; `Stop` is allowed from every state.
    */
  def next(role: Role, from: LifecycleState, signal: LifecycleSignal): Either[LifecycleError, LifecycleState] =
    import LifecycleState.*
    import LifecycleSignal.*
    def invalid = Left(LifecycleError.InvalidTransition(from, signal))
    signal match
      case Stop => Right(Stopping)
      case Drain =>
        from match
          case Running | Draining => Right(Draining)
          case Fenced             => Right(Fenced)
          case Stopping           => invalid
      case Fence | Unfence if role != Role.Ingest => Left(LifecycleError.NotSupportedByRole(role, signal))
      case Fence =>
        from match
          case Running | Draining | Fenced => Right(Fenced)
          case Stopping                    => invalid
      case Unfence =>
        from match
          case Fenced                        => Right(Running)
          case Running | Draining | Stopping => invalid
