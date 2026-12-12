package com.chipprbots.ethereum.admin

import cats.effect.IO

import scala.concurrent.duration.FiniteDuration

/** A subsystem the fence stops and the unfence starts again, beyond the node's own steps: spec 025's exporter, which
  * persists its export position at the last committed block (025 FR-004). Run at the fence's step 6 and at the unfence,
  * after the sync resumed, in registration order.
  *
  * Both must be idempotent: a fence that failed is retried by running every step again, these included.
  */
trait Fenceable:
  def name: String

  /** The fence's step 6, once nothing imports: nothing this subsystem does may move past the chain it sees now. */
  def onFence: IO[Unit]

  /** The unfence, once the sync has resumed. */
  def onUnfence: IO[Unit]

/** The node's subsystems as the fence and the unfence drive them (spec 023 contracts/admin-api.md, amended by
  * `s5b-fence-impact.md`), built by the node builder and handed to [[LifecycleController]], so that `admin/` names no
  * subsystem. [[LifecycleController.fence]] and [[LifecycleController.unfence]] call them in order, under one lock.
  *
  * Every step is idempotent: a fence retried after a failure runs them all again, and what was done returns at once.
  * Each wait is bounded by the `deadline` it is given; a wait that ends at its bound fails with a
  * `java.util.concurrent.TimeoutException` (the controller's `504 timeout`), any other failure is the step's (`500
  * hook_failed`). A step for a subsystem the node does not run (no Engine API, no state recovery, no mining) does
  * nothing: each is gated on its own condition, never on the chain.
  */
trait FenceSteps:

  /** Why a fence cannot be taken now, for a named `409 busy` before any step runs: work that cannot stop part-way and
    * would outlast the bound. `None` when nothing such is under way.
    */
  def busy: IO[Option[String]]

  /** Step 1, the gates: the fence signal raised (the transaction and chain-writing RPC refusals, the Engine API's
    * method gate, the import sink's sealed-block refusal, the PoW pending source's refusal, the branch hand-off
    * unbound), then the miner and the stratum server stopped.
    */
  def raiseGates: IO[Unit]

  /** Step 2: the Engine API listener closed gracefully, within `deadline`. */
  def closeEngineApi(deadline: FiniteDuration): IO[Unit]

  /** Step 3: the state recovery takes no new request. */
  def refuseRecoveries: IO[Unit]

  /** Step 4: the sync controller paused (`SyncProtocol.Pause`), its `Paused` awaited within `deadline`. */
  def pauseSync(deadline: FiniteDuration): IO[Unit]

  /** Step 4b, after `Paused`: the state recovery drained, within `deadline`. Also the unfence's first step where the
    * recovery refuses requests and a drain may not have ended (a fence that failed at step 4 or 4b, a fenced start):
    * the unfence reopens it only once nothing is listed.
    */
  def drainRecoveries(deadline: FiniteDuration): IO[Unit]

  /** Step 5: the chain insert lock taken exclusively and released, within `deadline`; under it, with `pruning.mode =
    * inmemory`, the state cache persisted, so that a crash while fenced does not restart below what step 6 saves.
    */
  def insertBarrier(deadline: FiniteDuration): IO[Unit]

  /** Step 7: `fleet.fenced` written in one synced write. */
  def writeMarker: IO[Unit]

  /** The unfence's roll-back: `fleet.fenced` written back after the unfence removed it, with the time the fence was
    * taken where it is known (the one [[clearMarker]] removed), else as [[writeMarker]].
    */
  def rewriteMarker: IO[Unit] = writeMarker

  /** The unfence's first step: `fleet.fenced` removed in one synced write. */
  def clearMarker: IO[Unit]

  /** The unfence: a new Engine API listener bound around the same controller (the first bind of a node that started
    * fenced). Nothing where the Engine API is off.
    */
  def bindEngineApi: IO[Unit]

  /** The unfence: the Engine API's payload-build state cleared, then the fence signal lowered. */
  def liftGates: IO[Unit]

  /** The unfence: the state recovery takes requests again, where it refuses them. */
  def reopenRecoveries: IO[Unit]

  /** The unfence: `SyncProtocol.Resume` (a `Start` on a node that started fenced), its `Resumed` awaited within
    * `deadline`.
    */
  def resumeSync(deadline: FiniteDuration): IO[Unit]

  /** The unfence, after the sync resumed: the miner and the stratum server started again if they ran at the fence, and
    * on a node that started fenced the mining and stratum starts the start deferred.
    */
  def restoreProduction: IO[Unit]

object FenceSteps:

  /** The steps of a controller the node did not wire (a test, a tool): every one fails, and says so. */
  val Unwired: FenceSteps = new FenceSteps:
    private def refused[A]: IO[A] =
      IO.raiseError(new IllegalStateException("the fence is not wired on this process"))
    def busy: IO[Option[String]] = IO.pure(Some("the fence is not wired on this process"))
    def raiseGates: IO[Unit] = refused
    def closeEngineApi(deadline: FiniteDuration): IO[Unit] = refused
    def refuseRecoveries: IO[Unit] = refused
    def pauseSync(deadline: FiniteDuration): IO[Unit] = refused
    def drainRecoveries(deadline: FiniteDuration): IO[Unit] = refused
    def insertBarrier(deadline: FiniteDuration): IO[Unit] = refused
    def writeMarker: IO[Unit] = refused
    def clearMarker: IO[Unit] = refused
    def bindEngineApi: IO[Unit] = refused
    def liftGates: IO[Unit] = refused
    def reopenRecoveries: IO[Unit] = refused
    def resumeSync(deadline: FiniteDuration): IO[Unit] = refused
    def restoreProduction: IO[Unit] = refused
