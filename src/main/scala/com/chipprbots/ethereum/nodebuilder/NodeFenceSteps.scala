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
import com.chipprbots.ethereum.utils.Logger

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
    clock: () => Long = () => System.currentTimeMillis()
) extends FenceSteps
    with Logger:

  // the starts a fenced start left for the first unfence (mining, stratum), each run once
  private val deferred = new AtomicReference[Vector[(String, () => Unit)]](Vector.empty)

  /** A start a fenced start does not run (`StartMining`, `StartStratumJobs`): run once, by the first unfence, after the
    * sync has resumed and the fence is lowered.
    */
  def defer(name: String, start: () => Unit): Unit =
    deferred.updateAndGet(_ :+ (name -> start)): Unit

  /** The starts still deferred, by name. */
  def deferredStarts: Seq[String] = deferred.get().map(_._1)

  // Spec 023 named three waits that the fence should answer with a 409 rather than a 504 after its bound: a checkpoint
  // import, the combined recovery scan, and the Path publish on hand-off. None of them is detectable from the state
  // the node keeps today: the checkpoint import's AppState key also stands after an import a kill interrupted (it is
  // not cleared until a later sync takes the datadir), the scan is counted only inside the sync controller's actor,
  // and the publish only inside the SNAP controller's. Each needs a flag of its own, raised and lowered by the work
  // (B-824 follow-up); until then a fence asked during one is answered 504 at its bound, and retried.
  def busy: IO[Option[String]] = IO.pure(None)

  def raiseGates: IO[Unit] =
    IO {
      if fenceSignal.raise() then
        log.warn("[FENCE] Fence raised: transactions, chain-writing RPC, Engine methods and sealed blocks are refused")
    } >> miningQuiesce.quiesce().void

  def closeEngineApi(deadline: FiniteDuration): IO[Unit] =
    engineApi.fold(IO.unit)(_.close(deadline))

  def refuseRecoveries: IO[Unit] = IO(stateRecovery.foreach(_.refuseNew()))

  def pauseSync(deadline: FiniteDuration): IO[Unit] = pause(deadline)

  // the fence's 4b, and the unfence's first step: only where it refuses requests (a drain needs refuseNew first); a
  // recovery that never refused has nothing the fence queued
  def drainRecoveries(deadline: FiniteDuration): IO[Unit] =
    stateRecovery.filter(_.isRefusingNew).fold(IO.unit)(_.drain(deadline))

  def insertBarrier(deadline: FiniteDuration): IO[Unit] =
    IO.interruptible(exclusively(deadline)).flatMap {
      case Some(_) => IO.unit
      case None =>
        IO.raiseError(
          new TimeoutException(s"the chain insert lock was not free within $deadline: a block import still runs")
        )
    }

  def writeMarker: IO[Unit] = IO.blocking(appState.setFenced(clock()))

  def clearMarker: IO[Unit] = IO.blocking(appState.clearFenced())

  def bindEngineApi: IO[Unit] = engineApi.fold(IO.unit)(_.rebind())

  def liftGates: IO[Unit] =
    IO {
      val forgotten = clearEnginePayloads()
      if fenceSignal.lower() then
        log.warn(s"[FENCE] Fence lowered ($forgotten payload build(s) forgotten): the gates are open again")
    }

  def reopenRecoveries: IO[Unit] = IO(stateRecovery.foreach(_.reopen()))

  def resumeSync(deadline: FiniteDuration): IO[Unit] = resume(deadline)

  def restoreProduction: IO[Unit] =
    miningQuiesce.restore().void >> IO.blocking(runDeferred())

  // each taken off the list before it runs: one that fails is not run again by a retry (it may have half started), and
  // the ones after it are left for the retry
  @scala.annotation.tailrec
  private def runDeferred(): Unit =
    deferred.getAndUpdate(_.drop(1)).headOption match
      case None => ()
      case Some((name, start)) =>
        log.warn(s"[FENCE] Starting $name, which the fenced start deferred")
        start()
        runDeferred()
