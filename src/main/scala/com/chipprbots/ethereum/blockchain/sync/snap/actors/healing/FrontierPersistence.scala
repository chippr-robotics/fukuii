package com.chipprbots.ethereum.blockchain.sync.snap.actors.healing

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable
import scala.concurrent.blocking

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.actors.TrieNodeHealingCoordinator.ActiveRequest
import com.chipprbots.ethereum.blockchain.sync.snap.actors.TrieNodeHealingCoordinator.HealingEntry
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealTaskQueue

/** The coordinator state `FrontierPersistence` reads and writes (spec 016 C-H1, research.md R14b). The core's behaviour
  * arms and the code C-H2…C-H5 will move touch every one of them too, or rule (d) keeps them in the core
  * (`pendingBackpressure`, the `AtomicInteger` the frontier walk's thread reads), so the Impl keeps them as fields.
  */
private[actors] trait FrontierPersistenceState:
  def pendingTasks: HealTaskQueue[HealingEntry]
  def activeRequests: mutable.Map[BigInt, ActiveRequest]
  def pendingBackpressure: AtomicInteger
  def crossRootHealCount: Long
  def healAttempts: HealAttemptMap

/** What the frontier-rebuild walk (C-H2) calls in `FrontierPersistence`: the backpressure wait before each emitted
  * batch. A separate trait, so the C-H1 interfaces stay as recorded.
  */
private[actors] trait FrontierDrainApi:
  def awaitFrontierDrain(cancelled: () => Boolean): Unit

/** What the heal dispatch (C-H4) calls in `FrontierPersistence`: the backlog gauges it refreshes after each throttle
  * update. A separate trait, so the C-H1 interfaces stay as recorded.
  */
private[actors] trait FrontierGaugesApi:
  def emitHealingFrontierGauges(): Unit

/** TrieNodeHealingCoordinator's backlog gauges and the frontier walk's backpressure wait (spec 016 C-H1,
  * coordinator-characterization.md §3.4). The healed-node flush that was here went with the hash scheme (spec 018 C8a):
  * a commit is one atomic `PathNodeStorage` batch (`HealResponseProcessing.commitHeld`).
  *
  * The name is what is left of the persisted frontier this module used to mirror to CF `g`, retired by spec 022 D6: a
  * restart re-discovers from the current root, since a held node is never on disk. A fix may not rename a module file.
  */
private[actors] trait FrontierPersistence extends FrontierDrainApi with FrontierGaugesApi:
  this: FrontierPersistenceState & TrieNodeHealingEnv =>

  /** Publish the live healing backlog/in-flight gauges for the Grafana healing-analytics section. */
  def emitHealingFrontierGauges(): Unit =
    pendingBackpressure.set(pendingTasks.size)
    SNAPSyncMetrics.setHealingFrontierPending(pendingTasks.size.toLong)
    SNAPSyncMetrics.setHealingActiveRequests(activeRequests.size.toLong)
    // spec 004 T019/FR-010: refresh the decoupling observability gauges on every pulse (cheap O(1) reads).
    if decoupledHealServeRoot then
      SNAPSyncMetrics.setHealingCrossRootHeals(crossRootHealCount)
      // A running count kept by the map, not a recount of it on every pulse (#1675).
      SNAPSyncMetrics.setHealingUnservableTasks(healAttempts.unservableCount.toLong)

  /** Frontier-emission backpressure, called from the BFS walk thread (healingWriterEc) before each FrontierRebuilt
    * batch. The walk reads the locally-stored trie fast (thousands of nodes/s) while healing drains over the network on
    * a handful of SNAP peers (tens-to-hundreds/s). With no gate, a verification walk that re-discovers a large frontier
    * floods pendingTasks/the actor mailbox until the heap is exhausted (observed live 2026-06-13: OOM at L7 under peer
    * scarcity). This pauses the walk when the backlog reaches the high-water mark and resumes once it drains below the
    * low-water mark. Reads only the AtomicInteger mirror + immutable vals — touches no actor state. Blocking is safe
    * here: healingWriterEc is the blocking healing dispatcher. A hard timeout guarantees the walk can never deadlock if
    * the drain stalls (fail loud, then resume). `cancelled` ends the wait at once: the gauge is the launching
    * incarnation's, and once that incarnation has ended nothing refreshes it, so a walk of a replaced incarnation would
    * otherwise sit out the timeout on a frozen number (spec 022 T038a).
    */
  def awaitFrontierDrain(cancelled: () => Boolean): Unit =
    if pendingBackpressure.get() >= frontierHighWater then
      val startWait = System.currentTimeMillis()
      log.info(
        s"[HEAL-BFS] Backpressure: healing backlog ${pendingBackpressure.get()} >= high-water " +
          s"$frontierHighWater — pausing frontier emission until it drains below $frontierLowWater"
      )
      while pendingBackpressure.get() > frontierLowWater && !cancelled() &&
        System.currentTimeMillis() - startWait < frontierBackpressureMaxWaitMs
      do
        // blocking{} lets a ForkJoin-backed EC (e.g. the test injected EC) compensate with a spare
        // thread while parked here. On the production healing-writer-dispatcher (fixed thread pool)
        // this is a no-op, but documents that the sleep is intentionally blocking — consistent with
        // the Await.result(blocking{...}) pattern already used in rebuildFrontierBFS.
        blocking(Thread.sleep(200))
      val waitedMs = System.currentTimeMillis() - startWait
      if cancelled() then log.info(s"[HEAL-BFS] Backpressure wait ended after ${waitedMs}ms: the walk was cancelled")
      else if pendingBackpressure.get() > frontierLowWater then
        log.warn(
          s"[HEAL-BFS] Backpressure wait hit the " +
            s"${frontierBackpressureMaxWaitMs / 1000}s safety timeout " +
            s"(backlog still ${pendingBackpressure.get()}) — resuming emission to avoid deadlock"
        )
      else log.info(s"[HEAL-BFS] Backpressure released after ${waitedMs}ms — resuming frontier emission")
