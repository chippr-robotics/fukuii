package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

import cats.effect.IO

import scala.concurrent.duration.FiniteDuration

import com.chipprbots.ethereum.admin.FenceSteps
import com.chipprbots.ethereum.consensus.engine.EngineApiListener
import com.chipprbots.ethereum.consensus.pow.MiningQuiesce
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.ledger.StateRecovery
import com.chipprbots.ethereum.utils.FenceSignal
import com.chipprbots.ethereum.utils.FencedWorkGate
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.UnpausableWork

/** The node's [[FenceSteps]] (spec 023 S5b-4, B-824): the mechanisms of S5b-1 to S5b-3, called in the order the
  * lifecycle gives. Each part is gated on its own condition, never on the chain: the Engine API where it is on
  * (`engineApi`), the state recovery where it is built (the unified layout), the miner and stratum where they are
  * enabled (`miningQuiesce` holds them).
  *
  * @param engineApi
  *   the Engine API's listener, where the Engine API is on
  * @param clearEnginePayloads
  *   the Engine API's payload-build state forgotten, before the fence is lowered
  * @param pause
  *   `SyncProtocol.Pause` asked, its `Paused` awaited within the bound (a timeout is a `TimeoutException`)
  * @param resume
  *   `SyncProtocol.Resume` asked, its `Resumed` awaited within the bound
  * @param exclusively
  *   the chain insert lock taken exclusively within the bound, and the in-memory state cache persisted under it; `None`
  *   when the lock could not be had in time
  * @param appState
  *   where `fleet.fenced` is written
  * @param testImports
  *   test mode's block imports, drained at step 5 before the lock is taken (B-876)
  */
final class NodeFenceSteps(
    fenceSignal: FenceSignal,
    miningQuiesce: MiningQuiesce,
    engineApi: Option[EngineApiListener],
    clearEnginePayloads: () => Int,
    stateRecovery: Option[StateRecovery],
    pause: FiniteDuration => IO[Unit],
    resume: FiniteDuration => IO[Unit],
    exclusively: FiniteDuration => Option[Unit],
    appState: AppStateStorage,
    clock: () => Long = () => System.currentTimeMillis(),
    testImports: FencedWorkGate = FencedWorkGate.never,
    unpausable: UnpausableWork = new UnpausableWork
) extends FenceSteps
    with Logger:

  // the starts a fenced start left for the first unfence (mining, stratum), each kept until it has run
  private val deferred = new AtomicReference[Vector[(String, () => Unit)]](Vector.empty)

  /** A start a fenced start does not run (`StartMining`, `StartStratumJobs`): run by the first unfence, after the sync
    * has resumed and the fence is lowered, and by each unfence after it until it succeeds.
    */
  def defer(name: String, start: () => Unit): Unit =
    deferred.updateAndGet(_ :+ (name -> start)): Unit

  /** The starts still deferred, by name. */
  def deferredStarts: Seq[String] = deferred.get().map(_._1)

  // Spec 023 names three waits that the fence answers with a 409 rather than a 504 after its bound: a checkpoint
  // import, the combined recovery scan, and the Path publish on hand-off (B-860). None is detectable from the state
  // the node keeps (the checkpoint import's AppState key also stands after an import a kill interrupted), so each
  // marks itself in `unpausable` while it runs: the import and the scan in the sync controller, the publish in the
  // SNAP controller. A wait that starts after this check is waited for at the pause.
  def busy: IO[Option[String]] =
    IO(unpausable.running match
      case Nil => None
      case names =>
        Some(
          s"${names.mkString(", ")} is running and cannot be paused part-way: retry the fence once it has ended"
        )
    )

  def raiseGates: IO[Unit] =
    IO {
      if fenceSignal.raise() then
        log.warn("[FENCE] Fence raised: transactions, chain-writing RPC, Engine methods and sealed blocks are refused")
    } >> miningQuiesce.quiesce().void

  // A payload rebuild that `engine_getPayload` left running may still write content-addressed state nodes after the
  // close (beacon N4): it moves no head and writes no block, so the fence does not wait for it.
  def closeEngineApi(deadline: FiniteDuration): IO[Unit] =
    engineApi.fold(IO.unit)(_.close(deadline))

  def refuseRecoveries: IO[Unit] = IO(stateRecovery.foreach(_.refuseNew()))

  def pauseSync(deadline: FiniteDuration): IO[Unit] = pause(deadline)

  // the fence's 4b, and the unfence's first step: only where it refuses requests (a drain needs refuseNew first); a
  // recovery that never refused has nothing the fence queued
  def drainRecoveries(deadline: FiniteDuration): IO[Unit] =
    stateRecovery.filter(_.isRefusingNew).fold(IO.unit)(_.drain(deadline))

  // Not interruptible, and not cancelable (S5b-4 review, beacon N3, forge N5): the bound's own timeout must not
  // interrupt a RocksDB write of the in-memory state cache part-way, so a 504 at this step can come later than the bound,
  // by the length of that write. The lock's wait is bounded by `deadline` itself.
  //
  // With `pruning.mode = inmemory`, each fence persists the cache's nodes, those the pruning would still have dropped
  // within `pruning.history` included; once on disk they are not pruned again (vault W1): a small, known cost per
  // fence, not changed here.
  //
  // Test mode's imports are drained first (B-876): one spans several blocks, each taking the lock on its own, and
  // settles the head outside it, so the lock alone could be had between two of its blocks. Both waits share `deadline`.
  def insertBarrier(deadline: FiniteDuration): IO[Unit] =
    IO.monotonic.flatMap { began =>
      testImports.drain(deadline) >> IO.monotonic.flatMap { now =>
        val left = deadline - (now - began)
        if left <= scala.concurrent.duration.Duration.Zero then
          IO.raiseError(new TimeoutException(s"a test-mode block import used the whole $deadline"))
        else barrier(left)
      }
    }

  private def barrier(deadline: FiniteDuration): IO[Unit] =
    IO.blocking(exclusively(deadline)).uncancelable.flatMap {
      case Some(_) => IO.unit
      case None =>
        IO.raiseError(
          new TimeoutException(s"the chain insert lock was not free within $deadline: a block import still runs")
        )
    }

  // the time of the fence an unfence removed, for its roll-back to write back (vault nit)
  private val removedAt = new AtomicReference[Option[Long]](None)

  def writeMarker: IO[Unit] = IO.blocking(appState.setFenced(clock()))

  override def rewriteMarker: IO[Unit] =
    IO.blocking(appState.setFenced(removedAt.get().getOrElse(clock())))

  def clearMarker: IO[Unit] =
    IO.blocking {
      appState.fencedAt().foreach(at => removedAt.set(Some(at)))
      appState.clearFenced()
    }

  def bindEngineApi: IO[Unit] = engineApi.fold(IO.unit)(_.rebind())

  def liftGates: IO[Unit] =
    IO {
      val forgotten = clearEnginePayloads()
      if fenceSignal.lower() then
        log.warn(s"[FENCE] Fence lowered ($forgotten payload build(s) forgotten): the gates are open again")
    }

  // only where it refuses requests, as the drain (S5b-4 review, beacon W1): `reopen` throws while a recovery is listed,
  // and a recovery that never refused (a fence that failed before step 3) may still have one
  def reopenRecoveries: IO[Unit] = IO(stateRecovery.filter(_.isRefusingNew).foreach(_.reopen()))

  def resumeSync(deadline: FiniteDuration): IO[Unit] = resume(deadline)

  def restoreProduction: IO[Unit] =
    miningQuiesce.restore().void >> IO.blocking(runDeferred())

  // each taken off the list once it has run (S5b-4 review, forge W2): one that fails stays first, with the ones after
  // it, for the unfence's retry; each start goes on from the part it did not do (StdNode's stratum start spawns its
  // JobManager once and binds again on it)
  @scala.annotation.tailrec
  private def runDeferred(): Unit =
    deferred.get().headOption match
      case None => ()
      case Some((name, start)) =>
        log.warn(s"[FENCE] Starting $name, which the fenced start deferred")
        start()
        deferred.updateAndGet(_.drop(1)): Unit
        runDeferred()
