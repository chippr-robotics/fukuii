package com.chipprbots.ethereum.blockchain.sync.snap.actors

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.collection.mutable.ArrayBuffer
import scala.collection.mutable.LinkedHashSet
import scala.collection.mutable.Queue
import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.snap.*
import com.chipprbots.ethereum.blockchain.sync.snap.actors.bytecode.*
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedRecorder
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedSweep
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedTaskFile
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
import com.chipprbots.ethereum.db.storage.ExcludedAccount
import com.chipprbots.ethereum.db.storage.ExcludedReason
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.SNAP.ByteCodes

/** ByteCodeCoordinator manages bytecode download workers. Contains ALL business logic previously in ByteCodeDownloader:
  * maintains the pending-task queue, distributes tasks to worker actors, verifies bytecode hashes, stores bytecodes to
  * EvmCodeStorage, reports progress to SNAPSyncController, and handles worker failures.
  *
  * Pekko Typed actor (Group S3). The coordinator spawns Typed `ByteCodeWorker` children and holds typed refs; it
  * receives a sealed `Command` ADT (see Messages.scala — `ByteCodeCoordinatorMessage` extends `Command`).
  * SNAPSyncController and BytecodeRecoveryActor, both Typed, spawn it as a child with `ctx.spawn` and send commands
  * through its typed ref.
  *
  * All mutable state lives on the private `Impl` class; the single behavior `Impl.active()` threads no state through
  * its parameters (the coordinator has one operating phase).
  */
private[actors] class ByteCodeCoordinatorImpl(
    val context: ActorContext[ByteCodeCoordinator.Command],
    timers: TimerScheduler[ByteCodeCoordinator.Command],
    val stateIngest: StateIngest,
    val networkPeerManager: org.apache.pekko.actor.typed.ActorRef[NetworkPeerManagerActor.Command],
    val requestTracker: SNAPRequestTracker,
    batchSize: Int,
    val cooldownConfig: ByteCodeCoordinator.ByteCodePeerCooldownConfig,
    val snapSyncController: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
    backpressureHighWatermark: Int,
    backpressureLowWatermark: Int,
    // Spec 014: shared admission gate (counts codeHashes, not batched tasks). None = not wired (tests).
    val intakeBudget: Option[com.chipprbots.ethereum.blockchain.sync.snap.SnapIntakeBudget] = None,
    // spec 022 T033: whether what this coordinator gives up on goes into the durable excluded set. Only the SNAP
    // controller's spawns: the set is read by SNAP healing, and a recovery actor runs after that (review vault F4).
    recordExcluded: Boolean = false,
    // spec 022 round 2 review B: whether a supervisor restart replaced an earlier incarnation of this coordinator. What
    // that one held is gone, so this one reads the code-hash file back before the phase ends.
    restartedIncarnation: Boolean = false
) extends ByteCodeDispatch
    with ByteCodeResponseHandling
    with ByteCodeEnv
    with ByteCodeDispatchState
    with ByteCodeResponseHandlingState
    with ByteCodeQueueApi
    with ByteCodeCompletionApi:

  import ByteCodeCoordinator.*

  val log = context.log

  val excludedRecorder: ExcludedRecorder = new ExcludedRecorder(stateIngest.snapProgress, recordExcluded, log)

  // Per-peer concurrency budget — dynamically adjusted by SNAPSyncController via UpdateMaxInFlightPerPeer.
  // Shadows cooldownConfig.maxInFlightPerPeer so budget updates don't require config mutation.
  var maxInFlightPerPeer: Int = cooldownConfig.maxInFlightPerPeer

  val peerFailureCounts: mutable.Map[PeerId, Int] =
    mutable.Map.empty[com.chipprbots.ethereum.network.PeerId, Int]
  val peerCooldownUntilMillis: mutable.Map[PeerId, Long] =
    mutable.Map.empty[com.chipprbots.ethereum.network.PeerId, Long]

  // Per-hash failure tracking: prevents infinite re-queuing of hashes no peer can serve.
  // After maxFailuresPerHash attempts across all peers, the hash is skipped with a warning.
  val hashFailureCounts: mutable.Map[ByteString, Int] = mutable.Map.empty[ByteString, Int]

  // Track known available peers for redispatch when activeTasks is empty.
  // tryRedispatchPendingTasks() previously derived peers from activeTasks.values, leaving it
  // unable to dispatch when activeTasks was empty (all peers in cooldown). This caused an
  // unnecessary 2-minute stall window after simultaneous peer failures.
  // Deduped by remoteAddress — same pattern as TrieNodeHealingCoordinator.
  val knownAvailablePeers: mutable.Set[Peer] = mutable.Set[Peer]()

  // Consecutive task failure guard: if all peers repeatedly fail with no progress,
  // force-complete bytecode sync rather than hanging indefinitely. Threshold 100 matches
  // april-confluence production tuning. Missing bytecodes are recovered per-block during import.
  var consecutiveTaskFailures: Int = 0
  private val maxConsecutiveTaskFailures: Int = 100

  // Task management
  val pendingTasks: Queue[ByteCodeTask] = mutable.Queue[ByteCodeTask]()

  val activeTasks: mutable.Map[BigInt, ActiveByteCodeRequest] =
    mutable.Map.empty[BigInt, ActiveByteCodeRequest] // requestId -> active request

  // Completion bookkeeping (#1233). Previously `completedTasks: mutable.ArrayBuffer[ByteCodeTask]`
  // retained the full task object — including `task.bytecodes: Seq[ByteString]`, the actual
  // downloaded bytecode blobs — forever, just to read `.size` for progress. At ~3M sepolia
  // codehashes and ~5-10 KB per blob that's ~2-5 GB of retention; on ETH mainnet (~73 M unique
  // hashes per memory) the same pattern would leak 20-40+ GB. Replaced with a plain Long counter;
  // blobs are no longer reachable after the per-hash write commits.
  var completedTaskCount: Long = 0L

  // Back-pressure state. Set true on the high-water transition; cleared on low-water. Workers
  // already in flight always continue to completion; only AccountRangeCoordinator dispatch is
  // gated via the forwarded `ByteCodeQueuePressure` signal.
  private[actors] var backpressureActive: Boolean = false

  // Worker pool
  val workers: ArrayBuffer[WorkerRef] = mutable.ArrayBuffer[WorkerRef]()
  val maxWorkers = 32
  val idleWorkers: LinkedHashSet[WorkerRef] = mutable.LinkedHashSet.empty[WorkerRef]

  // Sentinel: when true, no more AddByteCodeTasks will arrive (all accounts downloaded).
  // Completion is only reported after this is set AND pending+active tasks drain.
  // Geth-aligned: coordinators run from start, tasks arrive inline during account download.
  private var noMoreTasksExpected: Boolean = false
  private var bytecodeMilestonePct: Int = -1
  // B-524: the status line at 100% is logged once; it repeated on every pulse after completion.
  private var loggedComplete: Boolean = false
  private var bytecodeStartMs: Long = 0L

  // Statistics
  var bytecodesDownloaded: Long = 0
  var bytesDownloaded: Long = 0
  // #1164: number of bytecode hashes abandoned via ForceCompleteByteCodes. Surfaced in postStop()
  // diagnostics so operators can correlate force-completes with later BytecodeRecoveryActor activity.
  private var bytecodesAbandoned: Long = 0

  val peerResponseBytesTarget: mutable.Map[PeerId, BigInt] =
    mutable.Map.empty[com.chipprbots.ethereum.network.PeerId, BigInt]

  // preStart equivalent: record start time, schedule the recurring status pulse, log. Called once by the
  // behavior factory. The Typed `startTimerWithFixedDelay` replaces the Classic Cancellable; it auto-cancels
  // when the behavior stops, so the old `statusTimer` var and `postStop().cancel()` are gone.
  def start(): Behavior[Command] =
    bytecodeStartMs = System.currentTimeMillis()
    timers.startTimerWithFixedDelay(ByteCodeStatusPulse, 30.seconds)
    log.info("ByteCodeCoordinator starting")
    // A new (or supervisor-restarted) instance starts with an empty queue: drop the previous instance's counts.
    intakeBudget.foreach(_.attachByteCodeConsumer())
    active()

  // The single operating behavior. Typed workers STOP on failure (no supervisorStrategy here); that stop is
  // caught by `WorkerTerminated` below via `context.watchWith`, which removes the dead worker and re-queues
  // its in-flight task. PostStop logs final stats (formerly `postStop`).
  def active(): Behavior[Command] = Behaviors
    .receiveMessage[Command] { msg =>
      val next = handleCommand(msg)
      // A decision is durable when its message ends. One that had to wait for this write may have held the completion.
      if excludedRecorder.pending && excludedRecorder.flushThrottled() then checkCompletion()
      next
    }
    .receiveSignal {
      case (_, org.apache.pekko.actor.typed.PostStop) =>
        // Formerly `postStop`: the recurring status timer auto-cancels with the behavior.
        excludedRecorder.flush(): Unit // only a decision whose write has been failing is left
        codeFileSweep.cancel()
        log.info(
          s"ByteCodeCoordinator stopped. Downloaded $bytecodesDownloaded bytecodes" +
            (if bytecodesAbandoned > 0 then s", abandoned $bytecodesAbandoned via force-complete" else "")
        )
        Behaviors.same
      case (_, org.apache.pekko.actor.typed.PreRestart) =>
        // spec 022 review hunter C1: a supervisor restart empties the queue, and nothing fetches these hashes again.
        // Best effort (the write may be why this is restarting): the phase's force-complete leaves its flag unset anyway.
        excludedRecorder.stage(undecidedCodeHashes)
        excludedRecorder.flush(): Unit
        codeFileSweep.cancel()
        Behaviors.same
    }

  // spec 022 round 2 review B: the code-hash file's part of ending the phase, once per incarnation, and only after a
  // restart: a healthy run's memory says all of it.
  private val codeFileSweep = new ExcludedSweep
  private var codeFileSwept: Boolean = false
  private var forceCompleteWanted: Boolean = false
  private var codeFilePointerWaitOver: Boolean = false

  private def lostTrack(reason: String): Boolean = HealInvariant.lostTrack(stateIngest.appState, reason, log)

  private def codeFileSweepDue: Boolean = restartedIncarnation && recordExcluded && !codeFileSwept

  /** The code-hash file and the entries it was recorded as holding. The two are written together and a reset blanks
    * only the count, so a path with no count is an earlier cycle's, not this phase's list (review vault W3).
    */
  private def codeFile: Option[(java.nio.file.Path, Long)] =
    try
      val appState = stateIngest.appState
      for
        path <- appState.getSnapSyncCodeHashesPath().filter(_.nonEmpty)
        count <- appState.getSnapSyncCodeHashesCount()
      yield (java.nio.file.Paths.get(path), count)
    catch
      case scala.util.control.NonFatal(e) =>
        log.error("Could not read where the code-hash file is; going on without it", e)
        None

  /** Start reading the code-hash file back into the excluded set (`ExcludedTaskFile`), off this actor: its end sends
    * `CodeFileSwept`, and that brings back whatever was waiting. With no file to read, what this coordinator does not
    * hold in memory has no entry: the run has lost track (spec 022 T050a), so the recovery scan covers it, and false.
    * True, as if a sweep ran, when that could not be written: the phase does not end over it, and the next check or
    * force-complete comes back here.
    */
  private def startCodeFileSweep(): Boolean =
    codeFile match
      case Some((file, expected)) =>
        val code = stateIngest.bytecode
        val record = excludedRecorder.recordNow
        val selfRef = context.self
        val ec = context.system.dispatchers.lookup(org.apache.pekko.actor.typed.DispatcherSelector.blocking())
        val token = codeFileSweep.start(ec, stateIngest.writes)(work =>
          ExcludedTaskFile.recordMissingCode(
            file,
            Some(expected),
            hash => code.get(hash).isDefined,
            record,
            work.cancelled,
            chunkDone = work.chunkDone
          )
        )((t, outcome) => selfRef ! CodeFileSwept(t, outcome))
        timers.startSingleTimer(CodeFileSweepTimedOut(token), ExcludedSweep.NoChunkLimit)
        true
      case None =>
        val recorded = lostTrack(
          "a restarted bytecode coordinator has no code-hash file to read back: what it does not hold in memory has no " +
            "entry in the excluded set"
        )
        codeFileSwept = recorded
        !recorded

  private def onCodeFileSwept(outcome: ExcludedTaskFile.Outcome): Unit =
    val resume = if forceCompleteWanted then ForceCompleteByteCodes else ByteCodeCheckCompletion
    outcome match
      case ExcludedTaskFile.Outcome.Recorded(hashes) =>
        codeFileSwept = true
        log.info(s"Recorded $hashes missing bytecode hash(es) from the code-hash file (${codeFileSweep.lastRun})")
        context.self ! resume
      case ExcludedTaskFile.Outcome.Unreadable(cause) =>
        // spec 022 T050a: what a restart lost has no entry, so the run has lost track. A failed write goes round again.
        log.error("Could not read the code-hash file; going on with what is in memory", cause)
        if lostTrack(s"the code-hash file could not be read: $cause") then
          codeFileSwept = true
          context.self ! resume
        else timers.startSingleTimer(resume, ForceCompleteRetryDelay)
      case ExcludedTaskFile.Outcome.StoreFailed(cause) =>
        log.error("Could not record the code-hash file's missing hashes; trying again shortly", cause)
        timers.startSingleTimer(resume, ForceCompleteRetryDelay)
      case ExcludedTaskFile.Outcome.Cancelled => ()

  /** Whether the phase's clean end waits for the code-hash file: a restarted incarnation, which does not know what the
    * one before it held. The file's pointer is persisted just after the account phase's end reaches this actor, so that
    * is worth a short wait, by the clock (`PointerWaitLimit`): what checks here comes in bursts.
    */
  private def codeFileSweepHoldsCompletion: Boolean =
    if codeFileSweep.running then true
    else if !codeFileSweepDue then false
    else if codeFile.isEmpty && !codeFilePointerWaitOver then
      if !timers.isTimerActive(CodeFilePointerWaitOver) then
        timers.startSingleTimer(CodeFilePointerWaitOver, ExcludedSweep.PointerWaitLimit)
        log.info("Bytecode phase drained after a restart: waiting for the code-hash file's pointer before it ends")
      true
    else startCodeFileSweep()

  /** `received` without the hashes already queued or in flight. One pass over the queue, so only for a small ask, not
    * the account phase's stream: healing asks for what it waits on again every minute (spec 022 review hunter N5).
    */
  private def notQueuedCodeHashes(received: Seq[ByteString]): Seq[ByteString] =
    val owed =
      (pendingTasks.iterator.flatMap(_.codeHashes) ++ activeTasks.valuesIterator.flatMap(_.task.codeHashes)).toSet
    received.filterNot(owed)

  /** The hashes this coordinator still owes, queued or in flight, as the entries a give-up on them makes. */
  private def undecidedCodeHashes: Seq[ExcludedAccount] =
    (pendingTasks.iterator.flatMap(_.codeHashes) ++ activeTasks.valuesIterator.flatMap(_.task.codeHashes))
      .map(ExcludedAccount(_, ExcludedReason.CodeMissing))
      .toSeq

  /** An `AddByteCodeTasks` waiting for its presence answer (B-543). `present` is None until the lookup ends; an add
    * that needs no lookup queues behind one that does, with `Some(empty)`, so batches are applied in arrival order.
    */
  final private class DeferredAdd(
      val id: Long,
      val received: Seq[ByteString],
      val skipQueued: Boolean,
      var present: Option[Set[ByteString]]
  )
  private val deferredAdds = mutable.Queue.empty[DeferredAdd]
  private var nextDeferredAddId: Long = 0L

  private def startPresenceLookup(add: DeferredAdd): Unit =
    val ec = context.system.dispatchers.lookup(org.apache.pekko.actor.typed.DispatcherSelector.blocking())
    val received = add.received
    context.pipeToSelf(scala.concurrent.Future(presentCodeHashes(received))(using ec))(outcome =>
      CodeHashesPresenceChecked(add.id, outcome)
    )

  /** Apply the deferred adds whose answers are in, from the head, so arrival order holds. */
  private def drainReadyAdds(): Unit =
    while deferredAdds.nonEmpty && deferredAdds.head.present.isDefined do
      val add = deferredAdds.dequeue()
      applyAdd(add.received, add.skipQueued, add.present.getOrElse(Set.empty))

  /** Apply every deferred add now, looking up what is still unanswered on this thread: a force-complete must see what
    * arrived before it, as it did when the lookup ran inline. A late answer finds no entry and is ignored.
    */
  private def drainAllAddsInline(): Unit =
    deferredAdds.foreach { add =>
      if add.present.isEmpty then add.present = Some(presentCodeHashes(add.received))
    }
    drainReadyAdds()

  private def applyAdd(received: Seq[ByteString], skipQueued: Boolean, present: Set[ByteString]): Unit =
    val wanted = if skipQueued then notQueuedCodeHashes(received) else received
    val codeHashes = if present.isEmpty then wanted else wanted.filterNot(present)
    val alreadyPresent = wanted.size - codeHashes.size
    if alreadyPresent > 0 then
      // Count them as done so the progress estimate (which includes every replayed hash) can still reach 100%.
      snapSyncController ! SNAPSyncController.ProgressBytecodesDownloaded(alreadyPresent.toLong)
    val filtered = filterAndDedupeCodeHashes(codeHashes)
    if filtered.nonEmpty then
      val newTasks = ByteCodeTask.createBatchedTasks(filtered, batchSize)
      pendingTasks.enqueueAll(newTasks)
      log.debug(
        s"Added ${newTasks.size} bytecode tasks from ${filtered.size} incremental hashes (pending: ${pendingTasks.size})"
      )
      // Account-range download is the only path that grows the queue faster than dispatch can
      // drain it. Mirrors the storage coordinator's pattern (#1233).
      notifyBackpressureIfChanged()
    intakeBudget.foreach(_.byteCodeReceived(received.size, pendingHashCount))

  private def handleCommand(msg: Command): Behavior[Command] =
    msg match
      case StartByteCodeSync(codeHashes) =>
        log.info(s"Starting bytecode sync for ${codeHashes.size} unique codeHashes")

        val filteredHashes = filterAndDedupeCodeHashes(codeHashes)
        val newTasks = ByteCodeTask.createBatchedTasks(filteredHashes, batchSize)
        pendingTasks.enqueueAll(newTasks)
        log.info(s"Queued ${newTasks.size} bytecode tasks from ${filteredHashes.size} unique hashes")
        Behaviors.same

      case AddByteCodeTasks(received, skipPresent, skipQueued) =>
        // B-543: the presence lookup of a replayed batch runs off this thread; the batch is applied, in arrival order,
        // when its answer comes back as `CodeHashesPresenceChecked`. Anything arriving behind it waits its turn.
        val needsLookup = skipPresent && received.nonEmpty
        if !needsLookup && deferredAdds.isEmpty then applyAdd(received, skipQueued, Set.empty)
        else
          val add =
            new DeferredAdd(nextDeferredAddId, received, skipQueued, if needsLookup then None else Some(Set.empty))
          nextDeferredAddId += 1
          deferredAdds.enqueue(add)
          if needsLookup then startPresenceLookup(add)
        Behaviors.same

      case CodeHashesPresenceChecked(id, outcome) =>
        deferredAdds.find(_.id == id).foreach { add =>
          add.present = Some(outcome match
            case scala.util.Success(present) => present
            case scala.util.Failure(e)       =>
              // Safe direction: with nothing known present the batch is fetched again (content-addressed, idempotent).
              log.error(s"Presence lookup of ${add.received.size} replayed codeHashes failed; fetching them all", e)
              Set.empty[ByteString]
          )
        }
        drainReadyAdds()
        // The phase's end waited for these adds (`checkCompletion`).
        if deferredAdds.isEmpty then checkCompletion()
        Behaviors.same

      case NoMoreByteCodeTasks =>
        noMoreTasksExpected = true
        log.info(s"No more bytecode tasks expected. Pending: ${pendingTasks.size}, active: ${activeTasks.size}")
        checkCompletion()
        Behaviors.same

      case ByteCodePivotRefreshed =>
        // BUG-S1: Do NOT clear knownAvailablePeers — bytecodes are content-addressed (hash-keyed),
        // not state-root-dependent, so existing peers can serve them after a pivot refresh.
        // Clearing the set would force a cold-start re-registration delay.
        log.info(
          s"Pivot refreshed — clearing bytecode peer cooldowns (keeping peer set). " +
            s"Pool state: workers=${workers.size}/$maxWorkers, idle=${idleWorkers.size}, " +
            s"pending=${pendingTasks.size}, active=${activeTasks.size}, knownPeers=${knownAvailablePeers.size}"
        )
        peerFailureCounts.clear()
        peerCooldownUntilMillis.clear()
        peerResponseBytesTarget.clear()
        consecutiveTaskFailures = 0
        // Mirror the storage-side fix (sepolia 2026-05-14 deadlock): if back-pressure was
        // engaged for the old root, the new root is the right time to release it. If the
        // queue is still above the high-water mark, the next AddByteCodeTasks will re-engage.
        if backpressureActive then
          backpressureActive = false
          com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeBackpressure(false)
          log.info(
            s"ByteCode queue back-pressure RELEASED on pivot refresh (queue depth=${pendingTasks.size}). " +
              s"Will re-engage if queue crosses high-water=$backpressureHighWatermark again."
          )
          snapSyncController ! SNAPSyncController.ByteCodeBackpressureChanged(paused = false)
        tryRedispatchPendingTasks() // cooldowns cleared — attempt dispatch immediately (mirrors Account/Storage/Healing)
        Behaviors.same

      case ByteCodePeerAvailable(peer) =>
        knownAvailablePeers.filterInPlace(_.remoteAddress != peer.remoteAddress)
        knownAvailablePeers += peer
        if isPeerCoolingDown(peer) then log.debug(s"Ignoring ByteCodePeerAvailable(${peer.id.value}) due to cooldown")
        else dispatchIfPossible(peer)
        Behaviors.same

      case ByteCodePeerUnavailable(peerId) =>
        // Peer disconnected — remove from available set and immediately release its in-flight
        // workers so they can be reassigned to other peers without waiting for 30s timeout.
        // Mirrors AccountRangeCoordinator.PeerUnavailable (go-ethereum revertRequests pattern).
        knownAvailablePeers.filterInPlace(_.id.value != peerId)
        peerCooldownUntilMillis.remove(com.chipprbots.ethereum.network.PeerId(peerId))
        val inFlight = activeTasks.collect {
          case (reqId, active) if active.peer.id.value == peerId => (reqId, active.worker, active.task)
        }.toSeq
        if inFlight.nonEmpty then
          val idleBefore = idleWorkers.size
          inFlight.foreach { case (reqId, worker, task) =>
            activeTasks.remove(reqId)
            pendingTasks.enqueue(task.copy(pending = false))
            worker ! ByteCodeWorkerRelease(reqId)
            markWorkerIdle(worker) // restore to idle pool — matches invariant at every other release site
          }
          log.info(
            s"ByteCodePeerUnavailable $peerId: re-queued ${inFlight.size} tasks. " +
              s"Pool: idle $idleBefore → ${idleWorkers.size}, workers=${workers.size}/$maxWorkers"
          )
        tryRedispatchPendingTasks()
        Behaviors.same

      case UpdateMaxInFlightPerPeer(newLimit) =>
        log.info(s"ByteCode per-peer budget: $maxInFlightPerPeer -> $newLimit")
        maxInFlightPerPeer = newLimit
        if newLimit > 0 then tryRedispatchPendingTasks()
        Behaviors.same

      case ByteCodesResponseMsg(response) =>
        handleByteCodesResponse(response)
        Behaviors.same

      case ByteCodeTaskComplete(requestId, result) =>
        activeTasks.remove(requestId).foreach { active =>
          markWorkerIdle(active.worker)
          // A peer that successfully serves any portion of a task gets its failures cleared.
          result.foreach(_ => clearPeerFailures(active.peer))
        }
        result match
          case Right(count) =>
            bytecodesDownloaded += count
            consecutiveTaskFailures = 0
            log.info(s"Bytecode task completed: $count codes")
            checkCompletion()
            tryRedispatchPendingTasks() // worker now idle — dispatch immediately (mirrors Account/Storage/Healing)
          case Left(error) =>
            log.warn(s"Bytecode task failed: $error")
            checkCompletion()
            tryRedispatchPendingTasks()
        Behaviors.same

      case ByteCodeTaskFailed(requestId, error) =>
        activeTasks.remove(requestId).foreach { active =>
          val worker = active.worker
          val peer = active.peer
          log.warn(s"Re-queuing bytecode task after failure: $error")
          pendingTasks.enqueue(active.task.copy(pending = false))
          recordPeerCooldown(peer, cooldownConfig.baseTimeout, s"request failed: $error")
          adjustResponseBytesTargetOnFailure(peer, s"request failed: $error")
          markWorkerIdle(worker)
          consecutiveTaskFailures += 1
          if consecutiveTaskFailures >= maxConsecutiveTaskFailures then
            log.warn(
              s"Force-completing bytecode coordinator after $consecutiveTaskFailures consecutive " +
                s"task failures — SNAP peers not serving data. " +
                s"Missing bytecodes deferred to import-time recovery."
            )
            noMoreTasksExpected = true
        }
        checkCompletion()
        if !noMoreTasksExpected then tryRedispatchPendingTasks() // re-queued task ready — dispatch now
        Behaviors.same

      case ByteCodeCheckCompletion =>
        checkCompletion()
        // Drain side of the back-pressure watermark — release the AccountRangeCoordinator pause
        // once dispatches + completions have shrunk the queue below the low-water mark.
        notifyBackpressureIfChanged()
        Behaviors.same

      case CodeFileSwept(token, outcome) =>
        if codeFileSweep.finish(token) then onCodeFileSwept(outcome)
        Behaviors.same

      case CodeFileSweepTimedOut(token) =>
        codeFileSweep.chunkFinishedSinceLastLook(token) match
          case Some(true) => timers.startSingleTimer(CodeFileSweepTimedOut(token), ExcludedSweep.NoChunkLimit)
          case Some(false) if codeFileSweep.finish(token) =>
            onCodeFileSwept(
              ExcludedTaskFile.Outcome.Unreadable(
                new java.util.concurrent.TimeoutException(
                  s"the read of the file hung: no chunk finished in ${ExcludedSweep.NoChunkLimit}"
                )
              )
            )
          case _ => ()
        Behaviors.same

      case CodeFilePointerWaitOver =>
        codeFilePointerWaitOver = true
        checkCompletion()
        Behaviors.same

      case ForceCompleteByteCodes =>
        // #1164: When bytecode sync stagnates (e.g., a small set of code hashes no peer can serve),
        // the existing completion check is unreachable because pendingTasks doesn't drain. Mirrors
        // StorageRangeCoordinator.ForceCompleteStorage. Missing bytecodes can be recovered post-SNAP
        // via BytecodeRecoveryActor.
        // spec 022 T033: durable before they are dropped, and by hash: this download does not know the accounts that use
        // them. Healing cannot complete until the code is there. A failed write drops nothing and reports nothing.
        forceCompleteWanted = true
        drainAllAddsInline()
        excludedRecorder.stage(undecidedCodeHashes)
        if codeFileSweep.running then
          log.debug("ForceCompleteByteCodes: reading the code-hash file — ignoring duplicate")
        else if codeFileSweepDue && startCodeFileSweep() then ()
        else if !excludedRecorder.flush() then
          log.error("Could not record the bytecode hashes a force-complete would abandon — trying again shortly")
          timers.startSingleTimer(ForceCompleteByteCodes, ForceCompleteRetryDelay)
        else
          val abandonedPending = pendingTasks.size
          val abandonedActive = activeTasks.size
          val abandonedTotal = abandonedPending + abandonedActive
          log.warn(
            s"Force-completing bytecode sync: $bytecodesDownloaded bytecodes downloaded, " +
              s"abandoning $abandonedTotal remaining tasks ($abandonedPending pending, $abandonedActive active). " +
              "Missing bytecodes are fetched on demand at import, and by BytecodeRecoveryActor at the next start (bytecodeRecoveryDone stays unset)."
          )
          bytecodesAbandoned += abandonedTotal
          pendingTasks.clear()
          // Mark workers idle so they don't keep dispatching; drop active task tracking.
          activeTasks.values.foreach(active => markWorkerIdle(active.worker))
          activeTasks.clear()
          // Set the sentinel so any late `checkCompletion()` calls also pass cleanly.
          noMoreTasksExpected = true
          log.info("Bytecode sync force-completed (promoting to healing/recovery phase)")
          snapSyncController ! SNAPSyncController.ByteCodeSyncComplete
        Behaviors.same

      case WorkerTerminated(worker) =>
        log.warn(
          s"ByteCode worker terminated permanently — removing from pool. " +
            s"Remaining workers: ${workers.size - 1}, idle: ${idleWorkers.size}"
        )
        workers -= worker
        idleWorkers -= worker
        activeTasks.find { case (_, active) => active.worker == worker }.foreach { case (reqId, active) =>
          log.warn(s"Re-queuing bytecode task from terminated worker (${active.task.codeHashes.size} hashes)")
          activeTasks -= reqId
          pendingTasks.enqueue(active.task.copy(pending = false))
        }
        tryRedispatchPendingTasks()
        Behaviors.same

      case ByteCodeGetProgress(replyTo) =>
        val total = completedTaskCount + activeTasks.size.toLong + pendingTasks.size.toLong
        val progress = if total == 0 then 1.0 else completedTaskCount.toDouble / total
        replyTo ! ByteCodeProgress(progress, bytecodesDownloaded, bytesDownloaded)
        Behaviors.same

      case ByteCodeStatusPulse =>
        if codeFileSweepDue then checkCompletion()
        val total = completedTaskCount + activeTasks.size.toLong + pendingTasks.size.toLong
        val elapsedSecs = (System.currentTimeMillis() - bytecodeStartMs) / 1000.0
        val rate = if elapsedSecs > 0 then (bytecodesDownloaded / elapsedSecs).toLong else 0L
        if noMoreTasksExpected then
          val pct = if total > 0 then ((completedTaskCount.toDouble / total) * 100).toInt else 0
          if !(pct >= 100 && loggedComplete) then
            log.info(
              s"[SNAP-PROGRESS] BYTECODE-COORD $pct% — completed=$completedTaskCount total=$total " +
                s"pending=${pendingTasks.size} active=${activeTasks.size} " +
                s"workers=${workers.size} rate=$rate bytecodes/s"
            )
          loggedComplete = pct >= 100
          val (newM, crossed) =
            com.chipprbots.ethereum.blockchain.sync.ProgressMilestones
              .crossed(completedTaskCount, total, bytecodeMilestonePct)
          bytecodeMilestonePct = newM
          crossed.foreach { m =>
            log.info(
              s"[SNAP-PROGRESS] BYTECODE-COORD MILESTONE $m% — $completedTaskCount / $total bytecodes | $rate bytecodes/s"
            )
          }
        else
          log.info(
            s"[SNAP-PROGRESS] BYTECODE-COORD accumulating — pending=${pendingTasks.size} active=${activeTasks.size} " +
              s"completed=$completedTaskCount workers=${workers.size}"
          )
        Behaviors.same

      // Defensive: `Command` is non-sealed (cross-file constraint), so the compiler cannot prove
      // exhaustiveness. No production sender emits an un-handled Command; treat any as unhandled.
      case other =>
        log.debug(s"ByteCodeCoordinator received unhandled command: $other")
        Behaviors.unhandled

  /** Pending work in codeHashes (each queued task batches up to `batchSize`). The queue is bounded by the intake gate,
    * so this walk stays a few thousand tasks long.
    */
  def pendingHashCount: Long = pendingTasks.iterator.map(_.codeHashes.size.toLong).sum

  /** Emit a ByteCodeBackpressureChanged transition when the pending-task queue depth crosses a watermark. Forwarded by
    * SNAPSyncController to AccountRangeCoordinator as `ByteCodeQueuePressure` so account workers stop producing new
    * bytecode tasks during back-pressure. Mirrors `StorageRangeCoordinator.notifyBackpressureIfChanged` (#1233).
    */
  private def notifyBackpressureIfChanged(): Unit =
    val pending = pendingTasks.size
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeQueueDepth(pending.toLong)
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeInFlightRequests(activeTasks.size)
    intakeBudget.foreach { budget =>
      budget.byteCodeQueueDepth(pendingHashCount)
      budget.publishMetrics()
    }
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeActivePeers(knownAvailablePeers.size)
    if !backpressureActive && pending >= backpressureHighWatermark then
      backpressureActive = true
      com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeBackpressure(true)
      log.info(
        s"ByteCode queue back-pressure ENGAGED at $pending pending tasks (high-water=$backpressureHighWatermark). " +
          s"Signalling AccountRangeCoordinator to pause dispatch."
      )
      snapSyncController ! SNAPSyncController.ByteCodeBackpressureChanged(paused = true)
    else if backpressureActive && pending <= backpressureLowWatermark then
      backpressureActive = false
      com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics.setByteCodeBackpressure(false)
      log.info(
        s"ByteCode queue back-pressure RELEASED at $pending pending tasks (low-water=$backpressureLowWatermark). " +
          s"Signalling AccountRangeCoordinator to resume dispatch."
      )
      snapSyncController ! SNAPSyncController.ByteCodeBackpressureChanged(paused = false)

  def checkCompletion(): Unit =
    // A decision still to be written holds the completion: the phase's end may be the last trace of what it gave up on.
    if noMoreTasksExpected && deferredAdds.isEmpty && pendingTasks.isEmpty && activeTasks.isEmpty &&
      excludedRecorder.flushThrottled() &&
      !codeFileSweepHoldsCompletion
    then
      log.info("Bytecode sync complete!")
      snapSyncController ! SNAPSyncController.ByteCodeSyncComplete

object ByteCodeCoordinator:

  /** How soon a force-complete tries again after its record could not be written. */
  private[actors] val ForceCompleteRetryDelay: FiniteDuration = 5.seconds

  /** The read of the code-hash file has ended (`ExcludedTaskFile`). */
  final private[actors] case class CodeFileSwept(token: Long, outcome: ExcludedTaskFile.Outcome) extends Command

  /** The read of the code-hash file's watchdog looks: with no chunk finished since the last look it is treated as
    * unreadable, and told to stop.
    */
  final private[actors] case class CodeFileSweepTimedOut(token: Long) extends Command

  /** The presence lookup of one replayed `AddByteCodeTasks` has ended (B-543): the hashes the store already holds. */
  final private[actors] case class CodeHashesPresenceChecked(
      id: Long,
      outcome: scala.util.Try[Set[ByteString]]
  ) extends Command

  /** A restarted coordinator has waited `ExcludedSweep.PointerWaitLimit` for the code-hash file's pointer. */
  private[actors] case object CodeFilePointerWaitOver extends Command

  /** Command protocol for the Typed coordinator (Group S3). All subtypes live in this companion so the trait is sealed
    * — Scala 3 file-scope sealing enables exhaustive match checking at every call site.
    */
  sealed trait Command

  // ── Coordinator Commands (SSC-sent and external) ───────────────────────────

  case class StartByteCodeSync(codeHashes: Seq[ByteString]) extends Command

  /** Incrementally add bytecode download tasks (geth-aligned: inline dispatch from account responses). Coordinator
    * deduplicates and batches these into ByteCodeTasks.
    */
  case class AddByteCodeTasks(codeHashes: Seq[ByteString], skipPresent: Boolean = false, skipQueued: Boolean = false)
      extends Command

  /** Signal that no more bytecode tasks will arrive (all accounts downloaded). Coordinator may now report completion
    * when pending + active tasks drain.
    */
  case object NoMoreByteCodeTasks extends Command

  /** Sent by SNAPSyncController when a fresher pivot has been selected. Bytecodes are content-addressed (hash-keyed) so
    * pivot changes don't invalidate them, but the coordinator should clear stale peer tracking.
    */
  case object ByteCodePivotRefreshed extends Command

  case class ByteCodePeerAvailable(peer: Peer) extends Command
  case class ByteCodePeerUnavailable(peerId: String) extends Command
  case class ByteCodeTaskComplete(requestId: BigInt, result: Either[String, Int]) extends Command
  case class ByteCodeTaskFailed(requestId: BigInt, reason: String) extends Command
  case class ByteCodeGetProgress(replyTo: org.apache.pekko.actor.typed.ActorRef[ByteCodeProgress]) extends Command
  case object ByteCodeCheckCompletion extends Command

  /** Sent by SNAPSyncController when bytecode sync has stagnated and must be force-completed (#1164). Missing bytecodes
    * are recovered post-SNAP via BytecodeRecoveryActor.
    */
  case object ForceCompleteByteCodes extends Command

  /** Dynamically adjust per-peer concurrency budget. Sent by SNAPSyncController at phase transitions (Geth-aligned:
    * total 5 requests per peer across all coordinators).
    */
  case class UpdateMaxInFlightPerPeer(newLimit: Int) extends Command

  // ── Internal commands ──────────────────────────────────────────────────────

  // Self-scheduled status pulse (formerly a `case object` self-send on a Classic scheduler).
  private[actors] case object ByteCodeStatusPulse extends Command

  // Delivered by `context.watchWith` when a Typed ByteCodeWorker child stops (replaces the Classic `Terminated`).
  final private[actors] case class WorkerTerminated(
      worker: org.apache.pekko.actor.typed.ActorRef[ByteCodeWorker.Command]
  ) extends Command

  // ── Worker message protocol ────────────────────────────────────────────────

  sealed trait WorkerMessage
  case class FetchByteCodes(task: ByteCodeTask, peer: Peer) extends WorkerMessage
  case class ByteCodeWorkerFetchTask(task: ByteCodeTask, peer: Peer, requestId: BigInt, maxResponseSize: BigInt)
      extends WorkerMessage
  // Sent to BOTH the worker (its own response handling) and the coordinator (SSC forwards it via the Classic `!`),
  // so it is a member of both message sets.
  case class ByteCodesResponseMsg(response: ByteCodes) extends WorkerMessage with Command
  case class ByteCodeRequestTimeout(requestId: BigInt) extends WorkerMessage

  /** Sent by ByteCodeCoordinator to ByteCodeWorker after processing the response. Worker cancels its timeout and
    * transitions from working to idle state without waiting for the 30s timeout.
    */
  case class ByteCodeWorkerRelease(requestId: BigInt) extends WorkerMessage

  // Typed leaf worker (Group W1).
  private[actors] type WorkerRef = org.apache.pekko.actor.typed.ActorRef[ByteCodeWorker.Command]

  final private[actors] case class ActiveByteCodeRequest(
      task: ByteCodeTask,
      worker: WorkerRef,
      peer: Peer,
      requestedBytes: BigInt,
      startedAtMillis: Long
  )

  final private[actors] case class ValidatedByteCodes(
      matchedHashes: Set[ByteString],
      codesByHashInOrder: Vector[(ByteString, ByteString)]
  )

  // ── Reply / progress types ─────────────────────────────────────────────────

  case class ByteCodeProgress(progress: Double, bytecodesDownloaded: Long, bytesDownloaded: Long)

  final case class ByteCodePeerCooldownConfig(
      baseEmpty: FiniteDuration,
      baseTimeout: FiniteDuration,
      baseInvalid: FiniteDuration,
      maxInFlightPerPeer: Int,
      max: FiniteDuration,
      exponentCap: Int
  )

  object ByteCodePeerCooldownConfig:
    val default: ByteCodePeerCooldownConfig = ByteCodePeerCooldownConfig(
      baseEmpty = 2.seconds,
      baseTimeout = 10.seconds,
      baseInvalid = 15.seconds,
      // Increase per-peer concurrency (Besu caps peer-wide outstanding at 5; this keeps us competitive).
      maxInFlightPerPeer = 5,
      max = 30.seconds, // aligns with AccountRange (30s) and Healing (30s) — self-heals in 30s not 2min
      exponentCap = 10
    )

  def apply(
      stateIngest: StateIngest,
      networkPeerManager: org.apache.pekko.actor.typed.ActorRef[NetworkPeerManagerActor.Command],
      requestTracker: SNAPRequestTracker,
      batchSize: Int,
      snapSyncController: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      cooldownConfig: ByteCodePeerCooldownConfig = ByteCodePeerCooldownConfig.default,
      backpressureHighWatermark: Int = 50000,
      backpressureLowWatermark: Int = 25000,
      intakeBudget: Option[com.chipprbots.ethereum.blockchain.sync.snap.SnapIntakeBudget] = None,
      recordExcluded: Boolean = false
  ): Behavior[Command] =
    // A supervisor restart runs this setup again, over this same closure.
    val incarnations = new java.util.concurrent.atomic.AtomicInteger(0)
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        new ByteCodeCoordinatorImpl(
          context,
          timers,
          stateIngest,
          networkPeerManager,
          requestTracker,
          batchSize,
          cooldownConfig,
          snapSyncController,
          backpressureHighWatermark = backpressureHighWatermark,
          backpressureLowWatermark = backpressureLowWatermark,
          intakeBudget = intakeBudget,
          recordExcluded = recordExcluded,
          restartedIncarnation = incarnations.getAndIncrement() > 0
        ).start()
      }
    }
