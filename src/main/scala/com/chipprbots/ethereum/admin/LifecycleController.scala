package com.chipprbots.ethereum.admin

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO
import cats.effect.SyncIO
import cats.effect.std.Mutex
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*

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

  /** The fence is asked while work runs that cannot stop part-way and would outlast its bound: `409 busy`, with the
    * reason; nothing was changed (spec 023 S5b-4, `s5b-fence-impact.md` "Reviews of S5b-1").
    */
  case Busy(reason: String)

/** What a subsystem does when the node drains (spec 025's exporter, for one). Run in registration order. */
trait Drainable:
  def name: String
  def onDrain: IO[Unit]

/** The lifecycle state of the process and its signals (spec 023 data-model §2, contracts/admin-api.md).
  *
  * `drain` and `stop` (S5a) refuse new RPC work and wait for what is in flight. `fence` and `unfence` (S5b-4, B-824)
  * drive the node's subsystems through [[FenceSteps]], which the node builder gives it, and the [[Fenceable]] hooks
  * registered here; both are for `ingest` only, serialised by one lock, and synchronous.
  *
  * The fence fails closed (the user's decision of 2026-12-11): its first step puts the state at `Fenced`, and a step
  * that fails or reaches its bound leaves it there, with the marker not written; nothing is rolled back. A fence
  * retried runs every step again (each is idempotent). The unfence keeps the steps it has done, so a retry goes on from
  * the one that failed; a failed bind of the Engine API writes the marker back and starts over.
  *
  * It is the [[RpcGate]] of every JSON-RPC listener: an admitted request is counted until it is answered, and the drain
  * waits for the count to reach zero. The counter and the state are atomics, read by listeners on their own threads.
  *
  * @param pollEvery
  *   how often a drain looks at the count of requests in flight
  * @param steps
  *   the node's fence steps, read at the first fence or unfence (the node builder makes them after this controller)
  */
final class LifecycleController(
    val role: Role,
    pollEvery: FiniteDuration = 10.millis,
    steps: () => FenceSteps = () => FenceSteps.Unwired
) extends RpcGate
    with Logger:
  import LifecycleController.*

  private val current = new AtomicReference[LifecycleState](LifecycleState.Running)
  private val active = new AtomicInteger(0)
  private val drainables = new AtomicReference[Vector[Drainable]](Vector.empty)
  private val fenceables = new AtomicReference[Vector[Fenceable]](Vector.empty)
  private val hooksRan = new AtomicBoolean(false)
  private val drainStarted = new AtomicBoolean(false)
  // a drain was asked (from Running, Draining or Fenced): a fenced node that drains refuses new work too
  private val drainAsked = new AtomicBoolean(false)
  // one fence or unfence at a time
  private val fenceLock: Mutex[IO] = Mutex.in[SyncIO, IO].unsafeRunSync()
  // the unfence steps done since the last fence: an unfence retried goes on from the first not done
  private val unfenceDone = new AtomicInteger(0)

  def state: LifecycleState = current.get()

  /** The requests admitted and not yet answered. */
  def inFlight: Int = active.get()

  /** New RPC work is taken in `Running`, and in `Fenced`, where reads are served (the fence refuses transactions and
    * chain writes through the fence signal), until a drain is asked: a fenced node that drains answers 503 as one that
    * runs does (contracts/admin-api.md, drain "From `Fenced`"), so a SIGTERM's drain waits for the reads in flight and
    * not for the ones that keep arriving (the S5a carry-over).
    */
  def accepting: Boolean = state match
    case LifecycleState.Running                            => true
    case LifecycleState.Fenced                             => !drainAsked.get()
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

  /** Moves to `Draining` (idempotent from `Draining`; `Fenced` stays `Fenced`, and refuses new work from here) and says
    * the state it is in. It waits for nothing: [[awaitDrained]] does.
    */
  def beginDrain(): Either[LifecycleError, LifecycleState] =
    val moved = transition(LifecycleSignal.Drain)
    if moved.isRight then drainAsked.set(true)
    moved

  /** Registers a subsystem the fence stops (step 6) and the unfence starts again, after the ones already registered. */
  def registerFenceable(hook: Fenceable): Unit =
    fenceables.updateAndGet(_ :+ hook): Unit

  /** A start with `fleet.fenced` present (spec 023 T065): the state is `Fenced` before anything starts, so the admin
    * listener's first answer says so; the node's start raised the fence signal and left the sync, the Engine API
    * listener and the mining for the first unfence. Only from `Running` (the state a process starts in); on a role
    * other than `ingest` it does nothing.
    */
  def startFenced(): LifecycleState =
    if role == Role.Ingest then current.compareAndSet(LifecycleState.Running, LifecycleState.Fenced): Unit
    state

  /** `POST /lifecycle/fence` (contracts/admin-api.md): from `Running` or `Draining`, and again from `Fenced`, on
    * `ingest` only; the answer comes once every step has, or at the first that fails or reaches the bound.
    *
    *   1. state `Fenced`, then the gates ([[FenceSteps.raiseGates]]);
    *   1. the Engine API listener closed;
    *   1. the state recovery refuses new requests;
    *   1. the sync controller paused, then (4b) the state recovery drained;
    *   1. the chain insert lock taken and released (and an in-memory state cache persisted under it);
    *   1. the [[Fenceable]] hooks, in registration order;
    *   1. `fleet.fenced` written, synced;
    *   1. health reports `fenced` (the state set at step 1).
    *
    * A failure leaves the state `Fenced` and the marker unwritten: `HookFailed` (500) naming the step, or `Timeout`
    * (504). Every wait is bounded by what is left of `timeout`. Work that cannot stop part-way is `Busy` (409) before
    * step 1, with nothing changed.
    */
  def fence(timeout: FiniteDuration): IO[Either[LifecycleError, LifecycleState]] =
    signal(LifecycleSignal.Fence, timeout) { deadline =>
      IO(next(role, state, LifecycleSignal.Fence)).flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(_) =>
          val ops = steps()
          ops.busy.flatMap {
            case Some(reason) =>
              IO(log.warn(s"[FENCE] Fence refused, nothing changed: $reason")).as(Left(LifecycleError.Busy(reason)))
            case None =>
              IO(transition(LifecycleSignal.Fence)).flatMap {
                case Left(error) => IO.pure(Left(error))
                case Right(_) =>
                  IO {
                    unfenceDone.set(0)
                    log.warn("[FENCE] Fencing: state Fenced, gates going up")
                  } >> runFence(ops, deadline)
              }
          }
      }
    }

  private def runFence(ops: FenceSteps, deadline: Deadline): IO[Either[LifecycleError, LifecycleState]] =
    val began = System.nanoTime()
    val hooks = fenceables.get().map(h => once(s"6 hook ${h.name}")(h.onFence))
    val all: Vector[Step] = Vector(
      once("1 gates")(ops.raiseGates),
      bounded("2 Engine API close")(ops.closeEngineApi),
      once("3 state recovery refuses new requests")(ops.refuseRecoveries),
      bounded("4 sync pause")(ops.pauseSync),
      bounded("4b state recovery drain")(ops.drainRecoveries),
      bounded("5 chain insert barrier")(ops.insertBarrier)
    ) ++ hooks :+ once("7 fleet.fenced marker")(ops.writeMarker)
    runAll(LifecycleSignal.Fence, all, deadline).map {
      case Left(error) => Left(error)
      case Right(_) =>
        state match
          case LifecycleState.Fenced =>
            log.warn(
              s"[FENCE] Fenced in ${(System.nanoTime() - began) / 1000000} ms: no import, no export, Engine API " +
                "closed; fleet.fenced written"
            )
            Right(LifecycleState.Fenced)
          // a stop came while it fenced: the stop wins, and the fence says so
          case other => Left(LifecycleError.InvalidTransition(other, LifecycleSignal.Fence))
    }

  /** `POST /lifecycle/unfence` (contracts/admin-api.md): from `Fenced`, on `ingest` only, and not once a drain was
    * asked (that node is on its way to a stop: `InvalidTransition` from `Draining`).
    *
    *   1. the state recovery drained, where it refuses requests (so that reopening it cannot fail later);
    *   1. `fleet.fenced` removed, synced;
    *   1. a new Engine API listener bound;
    *   1. the payload-build state cleared, then the fence signal lowered;
    *   1. the state recovery reopened;
    *   1. the sync resumed (started, on a node that started fenced);
    *   1. the miner and stratum started again where they ran (or where a fenced start deferred them);
    *   1. the [[Fenceable]] hooks' `onUnfence`;
    *   1. state `Running`, last.
    *
    * A failure or a timeout at the first step changes nothing, and a retry starts there. From the marker's removal on,
    * a failure or a timeout (the bound's own included) rolls the node back to fully fenced ([[rollBack]]): the state
    * stays `Fenced`, so what the unfence opened is closed again and the marker written back, and the next unfence
    * starts over (S5b-4 review: vault W2, W3, forge N1).
    */
  def unfence(timeout: FiniteDuration): IO[Either[LifecycleError, LifecycleState]] =
    signal(LifecycleSignal.Unfence, timeout, after = rollBackIfOpened) { deadline =>
      IO(next(role, state, LifecycleSignal.Unfence)).flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(_) if drainAsked.get() =>
          IO.pure(Left(LifecycleError.InvalidTransition(LifecycleState.Draining, LifecycleSignal.Unfence)))
        case Right(_) => runUnfence(steps(), deadline)
      }
    }

  private def runUnfence(ops: FenceSteps, deadline: Deadline): IO[Either[LifecycleError, LifecycleState]] =
    val hooks = fenceables.get().map(h => once(s"hook ${h.name}")(h.onUnfence))
    val all: Vector[Step] = Vector(
      bounded("state recovery drain")(ops.drainRecoveries),
      once("fleet.fenced removal")(ops.clearMarker),
      once("Engine API bind")(ops.bindEngineApi),
      once("gates lifted")(ops.liftGates),
      once("state recovery reopened")(ops.reopenRecoveries),
      bounded("sync resume")(ops.resumeSync),
      once("mining restored")(ops.restoreProduction)
    ) ++ hooks
    val tracked = all.zipWithIndex.map { case ((name, run), i) =>
      name -> ((left: FiniteDuration) => run(left) >> IO(unfenceDone.set(i + 1)))
    }
    IO(unfenceDone.set(0)) >> runAll(LifecycleSignal.Unfence, tracked, deadline).flatMap {
      case Right(_) =>
        IO {
          if current.compareAndSet(LifecycleState.Fenced, LifecycleState.Running) then
            unfenceDone.set(0)
            log.warn("[FENCE] Unfenced: the node imports again")
            Right(LifecycleState.Running)
          else Left(LifecycleError.InvalidTransition(state, LifecycleSignal.Unfence))
        }
      case Left(error) => IO.pure(Left(error))
    }

  // the unfence's failure, or its timeout: rolled back where it got past its first step. Run by `signal` outside the
  // bound, so that the bound cannot cut a roll-back part-way
  private def rollBackIfOpened(
      outcome: Either[LifecycleError, LifecycleState]
  ): IO[Either[LifecycleError, LifecycleState]] =
    outcome match
      case Left(_) => IO(unfenceDone.getAndSet(0)).flatMap(reached => rollBack(steps(), reached)).as(outcome)
      case right   => IO.pure(right)

  /** The unfence undone, from the step it stopped at (`reached`: the steps done, so the one at that index may have run
    * part-way, and is undone too): a node whose state says `Fenced` must be fenced in fact, not one that takes writes
    * with the marker gone. In the fence's order, each part only where the unfence reached the step that opened it, each
    * bounded by what is left of [[RollbackBound]]:
    *
    *   1. the gates up again and the miner and stratum stopped (the gates were reached);
    *   1. the Engine API listener closed (the bind was reached);
    *   1. the state recovery refusing requests (its reopening was reached);
    *   1. the sync paused (the resume was reached), then the state recovery drained;
    *   1. the hooks whose `onUnfence` ran, their `onFence`, in reverse order;
    *   1. `fleet.fenced` written back (it was removed), with the time of the fence, whatever failed before it.
    *
    * A part that fails does not stop the others; each is named in an ERROR, with what it leaves open.
    */
  private def rollBack(ops: FenceSteps, reached: Int): IO[Unit] =
    if reached <= 0 then IO.unit
    else
      val deadline = Deadline.now + RollbackBound
      val hooks = fenceables
        .get()
        .zipWithIndex
        .collect {
          case (h, j) if UnfenceHooksFrom + j <= reached => once(s"the hook ${h.name} fenced again")(h.onFence)
        }
        .reverse
      val parts: Vector[Step] =
        Vector(
          Option.when(reached >= UnfenceLift)(once("the gates up and the miner stopped")(ops.raiseGates)),
          Option.when(reached >= UnfenceBind)(bounded("the Engine API listener closed")(ops.closeEngineApi)),
          Option.when(reached >= UnfenceReopen)(once("the state recovery refusing requests")(ops.refuseRecoveries)),
          Option.when(reached >= UnfenceResume)(bounded("the sync paused")(ops.pauseSync)),
          Option.when(reached >= UnfenceReopen)(bounded("the state recovery drained")(ops.drainRecoveries))
        ).flatten ++ hooks
      val marker: Step = once("fleet.fenced written back")(ops.rewriteMarker)
      IO(log.warn(s"[FENCE] Unfence failed at step ${reached + 1}: rolling back to fenced")) >>
        (parts :+ marker)
          .traverse { case (name, run) =>
            val left = deadline.timeLeft
            val attempt: IO[Unit] =
              if name == marker._1 then run(Duration.Zero)
              else if left <= Duration.Zero then
                IO.raiseError(new java.util.concurrent.TimeoutException("no time left"))
              // a part that ignores its bound is cut a margin past it: the marker after it is still written
              else IO.defer(run(left)).timeout(left + StepMargin)
            attempt.attempt.map(_.left.toOption.map(name -> _))
          }
          .flatMap { failures =>
            IO {
              failures.flatten match
                case Vector() =>
                  log.warn("[FENCE] Rolled back: the node is fenced again, fleet.fenced written back")
                case left =>
                  left.foreach { case (name, e) =>
                    log.error(s"[FENCE] Roll-back of the unfence: $name failed; it is left open", e)
                  }
                  if left.exists(_._1 == marker._1) then
                    log.error(
                      "[FENCE] fleet.fenced could not be written back: a restart now comes up unfenced. Fence again"
                    )
                  log.error(
                    s"[FENCE] The node reports fenced, but the roll-back left open: ${left.map(_._1).mkString("; ")}. " +
                      "Fence again (it re-runs every step), or stop the node"
                  )
            }
          }

  /** One fence or unfence: on `ingest` only, under the lock, bounded by `timeout` (the steps' own bounds come first; a
    * small margin past it, this bound catches a step that ignored its own). `after` runs on the outcome, the bound's
    * included, still under the lock but outside the bound (the unfence's roll-back, bounded by its own).
    */
  private def signal(
      signal: LifecycleSignal,
      timeout: FiniteDuration,
      after: Either[LifecycleError, LifecycleState] => IO[Either[LifecycleError, LifecycleState]] = IO.pure(_)
  )(
      body: Deadline => IO[Either[LifecycleError, LifecycleState]]
  ): IO[Either[LifecycleError, LifecycleState]] =
    if role != Role.Ingest then IO.pure(Left(LifecycleError.NotSupportedByRole(role, signal)))
    else
      IO.defer {
        val deadline = Deadline.now + timeout
        fenceLock.lock.surround(
          body(deadline)
            .timeoutTo(
              timeout + StepMargin,
              IO {
                log.warn(
                  s"[FENCE] ${signal.toString.toLowerCase} did not complete within $timeout; the state is $state"
                )
                Left(LifecycleError.Timeout)
              }
            )
            .flatMap(after)
        )
      }

  /** The steps in order, each given what is left of the bound; the first failure ends it, mapped and logged. */
  private def runAll(
      signal: LifecycleSignal,
      all: Vector[Step],
      deadline: Deadline
  ): IO[Either[LifecycleError, Unit]] =
    all.foldLeft(IO.pure(Right(()): Either[LifecycleError, Unit])) { case (previous, (name, run)) =>
      previous.flatMap {
        case Left(error) => IO.pure(Left(error))
        case Right(_) =>
          val left = deadline.timeLeft
          if left <= Duration.Zero then
            IO(log.warn(s"[FENCE] ${signal.toString.toLowerCase} reached its bound before step '$name'"))
              .as(Left(LifecycleError.Timeout))
          else
            IO.defer(run(left)).attempt.map {
              case Right(_) => Right(())
              case Left(e: java.util.concurrent.TimeoutException) =>
                log.warn(
                  s"[FENCE] ${signal.toString.toLowerCase} step '$name' reached its bound: ${e.getMessage}; the state " +
                    s"is $state, retry the ${signal.toString.toLowerCase}"
                )
                Left(LifecycleError.Timeout)
              case Left(e) =>
                log.error(
                  s"[FENCE] ${signal.toString.toLowerCase} step '$name' failed; the state is $state, retry the " +
                    s"${signal.toString.toLowerCase}",
                  e
                )
                Left(LifecycleError.HookFailed(name, e))
            }
      }
    }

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

  /** A fence or unfence step: its name, for the log and a `500`, and what it does given what is left of the bound. */
  private type Step = (String, FiniteDuration => IO[Unit])

  // a step that waits for something, given what is left of the bound
  private def bounded(name: String)(run: FiniteDuration => IO[Unit]): Step = name -> run

  // a step that waits for nothing
  private def once(name: String)(run: => IO[Unit]): Step = name -> (_ => run)

  /** What a fence or unfence is given past its bound before its own timeout answers: each step's wait is bounded by
    * what is left, so this catches only a step that ignored its bound.
    */
  val StepMargin: FiniteDuration = 2.seconds

  /** How long the unfence's roll-back is given, past the unfence's own bound, for the parts that wait (the Engine API
    * close, the sync pause, the state recovery drain); the marker is written back whatever is left.
    */
  val RollbackBound: FiniteDuration = 10.seconds

  // the unfence's steps, by index, that the roll-back undoes
  private val UnfenceBind = 2
  private val UnfenceLift = 3
  private val UnfenceReopen = 4
  private val UnfenceResume = 5
  private val UnfenceHooksFrom = 7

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
