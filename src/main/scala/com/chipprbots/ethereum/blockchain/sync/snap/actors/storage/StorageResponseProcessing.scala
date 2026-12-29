package com.chipprbots.ethereum.blockchain.sync.snap.actors.storage

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

import com.chipprbots.ethereum.blockchain.sync.snap.MerkleProofVerifier
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTrie
import com.chipprbots.ethereum.blockchain.sync.snap.StorageRootRefresh
import com.chipprbots.ethereum.blockchain.sync.snap.StorageRootRefresh.Decision
import com.chipprbots.ethereum.blockchain.sync.snap.StorageTask
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator.*
import com.chipprbots.ethereum.db.storage.ExcludedAccount
import com.chipprbots.ethereum.db.storage.ExcludedReason
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.p2p.messages.SNAP.AccountRange
import com.chipprbots.ethereum.network.p2p.messages.SNAP.StorageRanges
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex

/** The coordinator state `StorageResponseProcessing` reads and writes (spec 016 C-S4, research.md R14b). The core's
  * behaviour arms (pivot refresh, force-complete, peer loss, the processing result, progress), `onPostStop`, the peer
  * dispatch (C-S1) or the ordered apply (C-S2) touch every one of them too, or rule (d) keeps them in the core (the
  * immutable `processingPool` and `processingEc`), so the Impl keeps them as fields. The `var`s are the ones the module
  * writes.
  */
private[actors] trait StorageResponseProcessingState:
  def stateRoot: ByteString
  def tasks: mutable.Queue[StorageTask]
  def pendingTaskKeys: mutable.Set[(ByteString, ByteString)]
  def activeTasks: mutable.Map[BigInt, (Peer, Seq[StorageTask], BigInt)]
  def accountSubtaskCounters: mutable.Map[ByteString, (Int, Int)]
  var completedAccountCount: Long
  def statelessPeers: mutable.Set[String]
  var consecutiveUnproductiveRefreshes: Int
  var lastDispatchOrResponseMs: Long
  def emptyResponsesByTask: mutable.HashMap[StorageTaskKey, Int]
  def staleRootFailuresByAccount: mutable.Map[ByteString, Vector[StaleRootFailure]]
  def abandonedAccounts: mutable.Set[ByteString]
  var staleRootFailureEvents: Long
  def pendingAccountTries: mutable.Map[ByteString, SnapTrie]
  def pendingResponses: mutable.Queue[PendingResponse]
  var pendingResponseBytes: Long
  var runningProcessingJobs: Int
  var processingGeneration: Long
  var trieWriteNanos: Long
  def processingPool: Option[java.util.concurrent.ThreadPoolExecutor]
  def processingEc: ExecutionContext
  def storageTrieCursor: mutable.Map[ByteString, ByteString]
  def rootRefresh: StorageRootRefresh

/** Storage-range response processing (spec 016 C-S4, coordinator-characterization.md §3.3): accepting a reply
  * (`handleResponse`: the tracker's validation and completion, then the queue), #1533's off-actor pipeline (the
  * arrival-ordered `pendingResponses` queue, the verification jobs on `processingEc`, the head-only drain that applies
  * them on the actor, the `[STORAGE-PERF]` line, the generation bump that drops a superseded result, the pool
  * shutdown), and applying one response: the empty and proof-of-absence branches with their per-task empty strikes, the
  * served branch (proof verification, inline or the worker's result, the stale-local-root give-up to healing, the
  * per-peer feedback, the hand-off to the ordering gate), the subtask split and the per-account subtask count. The
  * coordinator core keeps the behaviour arms that call it (the reply, the processing result, peer loss, pivot refresh,
  * force-complete) and the stop and restart signals.
  */
private[actors] trait StorageResponseProcessing:
  this: StorageResponseProcessingState & StorageRangeEnv & StorageResponsePeerApi & StoragePeerFeedbackApi &
    StorageChunkApplyApi & StorageTrieFlushApi & StorageCompletedTaskApi =>

  // Number of parallel subtasks to create per large-storage contract.
  // Matches go-ethereum storageConcurrency = 16 (sync.go:108).
  private lazy val storageConcurrency: Int = 16

  private lazy val maxEmptyResponsesPerTask: Int = 5

  private lazy val maxStaleRootFailuresPerAccount: Int = 3
  private def isStaleLocalRootSignature(error: String): Boolean =
    error == "complete-range hash mismatch" || error == "root node missing from proof"

  /** Give up on an account's storage after repeated stale-local-root verification failures (see
    * `staleRootFailuresByAccount`'s doc). Reuses EXACTLY the hand-off `handleEmptyResponse` already uses to defer an
    * unrecoverable-by-retry task to healing: mark the task done, discard any partial trie/ordering-gate state
    * (already-flushed content-addressed nodes stay on disk; healing reconciles), and do NOT re-queue. Deliberately
    * mirrors that method rather than inventing a second hand-off convention.
    */
  private def giveUpOnAccountForHealing(
      task: StorageTask,
      failureCount: Int,
      distinctPeers: Int,
      distinctRoots: Int
  ): Unit =
    val accountHash = task.accountHash
    val droppedSiblings = abandonAccounts(Seq(task), ExcludedReason.StorageAbandoned)
    SNAPSyncMetrics.incrementAccountGiveUp("stale-root")
    log.warn(
      s"Giving up on storage for account ${accountHash.toHex} after $failureCount consecutive " +
        s"stale-local-root verification failures across $distinctPeers peer(s)/$distinctRoots root(s) " +
        s"(storageRoot=${task.storageRoot.toHex}; dropped $droppedSiblings queued sibling task(s)) " +
        "— deferring to healing"
    )

  /** Leave the accounts of `failed` to healing, whole, and return how many of their queued ranges were dropped.
    *
    * The excluded entries are staged first: they are durable when this message ends, and a clean end of the phase wipes
    * the only other trace (spec 022 T033, R-5a). At most one pass over the queue however many accounts there are, and
    * none when none of them was split: an account that was not has one range, which is the one in `failed`.
    */
  private def abandonAccounts(failed: Seq[StorageTask], reason: ExcludedReason): Int =
    excludedRecorder.stage(
      failed.map(task => ExcludedAccount(task.accountHash, reason, claimedStorageRoot = task.storageRoot))
    )
    val accounts = failed.iterator.map(_.accountHash).toSet
    // Give up the WHOLE account, not just the task that tripped the cap: a large account may be split into
    // parallel subtasks sharing one stale `storageRoot`; if only this subtask were dropped, each sibling would need K
    // more failures of its own (the failure history is keyed by account and was just cleared). Drop every queued
    // sibling and tombstone the account so in-flight siblings (already dispatched, answering later) and
    // timeout/peer-loss re-queues are ignored instead of rebuilding a partial trie that could never commit correctly.
    val split = accounts.filter(accountSubtaskCounters.contains)
    val (queuedSiblings, keep) =
      if split.isEmpty then (mutable.Queue.empty[StorageTask], tasks)
      else tasks.partition(t => split.contains(t.accountHash))
    if queuedSiblings.nonEmpty then
      tasks.clear()
      tasks.enqueueAll(keep)
      queuedSiblings.foreach(t => pendingTaskKeys -= ((t.accountHash, t.next)))
    failed.foreach(task => recordCompletedTask(task.copy(done = true, pending = false)))
    accounts.foreach { accountHash =>
      staleRootFailuresByAccount.remove(accountHash)
      rootRefresh.forget(accountHash).foreach(id => requestTracker.cancelRequest(id))
      abandonedAccounts += accountHash
      accountSubtaskCounters.remove(accountHash)
      resetAccountTrie(accountHash)
    }
    com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncMetrics
      .setStoragePendingTries(pendingAccountTries.size.toLong)
    queuedSiblings.size

  /** Take the account of `task` out of the download until its record is known at the current state root: `task` and the
    * ranges still queued are parked, and the dispatch asks for the account. Ranges in flight join when they fail.
    */
  private def parkForRootRefresh(task: StorageTask, why: String): Unit =
    val accountHash = task.accountHash
    rootRefresh.park(task)
    if accountSubtaskCounters.contains(accountHash) then
      val (siblings, keep) = tasks.partition(_.accountHash == accountHash)
      if siblings.nonEmpty then
        tasks.clear()
        tasks.enqueueAll(keep)
        siblings.foreach { sibling =>
          pendingTaskKeys -= ((sibling.accountHash, sibling.next))
          rootRefresh.park(sibling)
        }
    log.info(
      s"[STORAGE-ROOT] Asking for account ${accountHash.toHex} at state root ${stateRoot.take(4).toHex} ($why): " +
        s"storageRoot=${task.storageRoot.take(4).toHex}, ${rootRefresh.rangesOf(accountHash).size} range(s) wait for it"
    )

  /** An `AccountRange` reply. The account coordinator's come here too: only the ones asked for here are looked at. */
  def handleAccountRecord(response: AccountRange): Unit =
    rootRefresh.asked(response.requestId).foreach { asked =>
      // Cancelled, not completed: one account says nothing of the peer's rate for account ranges, which that feeds.
      requestTracker.cancelRequest(response.requestId)
      if response.proof.isEmpty then
        // The peer does not hold this state root. An absent account comes with a proof.
        markPeerStateless(asked.peer)
        accountRecordUnanswered(asked, "a reply with no proof")
      else
        MerkleProofVerifier(asked.stateRoot).lookupAccount(asked.accountHash, response.proof) match
          case Left(error) => accountRecordUnanswered(asked, error)
          case Right(found) =>
            statelessPeers.remove(asked.peer.id.value)
            recordPeerSuccess(asked.peer.id.value)
            lastDispatchOrResponseMs = System.currentTimeMillis()
            applyAccountRecord(asked.accountHash, found)
            self ! StorageCheckCompletion
            dispatchIfPossible(asked.peer)
    }

  /** A request for an account's record timed out, or its reply proved nothing. Another peer is asked; after
    * `StorageRootRefresh.MaxUnanswered` of them the ranges go back to the queue as they were, where the stall detection
    * and the pivot requests of the download look after them.
    */
  def accountRecordUnanswered(asked: StorageRootRefresh.Asked, why: String): Unit =
    recordPeerCooldown(asked.peer, s"account record: $why")
    if rootRefresh.unanswered(asked.requestId) then
      val accountHash = asked.accountHash
      staleRootFailuresByAccount.remove(accountHash)
      rootRefresh.rootOf(accountHash).foreach { root =>
        val ranges = rootRefresh.settle(accountHash, root, confirmedAt = None)
        tasks.enqueueAll(ranges)
        SNAPSyncMetrics.incrementRootRefresh("unanswered")
        log.info(
          s"[STORAGE-ROOT] No peer gave account ${accountHash.toHex} at state root ${asked.stateRoot.take(4).toHex} " +
            s"(last: $why): ${ranges.size} range(s) back in the queue with the root they had"
        )
      }
    self ! StorageCheckCompletion

  /** After a range was applied: an account with no place in its order is complete. */
  private def forgetRootIfComplete(accountHash: ByteString): Unit =
    if !storageTrieCursor.contains(accountHash) then
      rootRefresh.forget(accountHash).foreach(id => requestTracker.cancelRequest(id))

  /** Where the account's download stands: its lowest open range, or nothing yet. */
  private def lowestOpen(accountHash: ByteString): ByteString =
    storageTrieCursor.getOrElse(accountHash, ByteString.empty)

  /** What the proof showed for a parked account at the current state root. */
  private def applyAccountRecord(accountHash: ByteString, found: Option[Account]): Unit =
    staleRootFailuresByAccount.remove(accountHash)
    found match
      case Some(account) if account.storageRoot != Account.EmptyStorageRootHash =>
        val before = rootRefresh.rootOf(accountHash)
        val root = account.storageRoot.value
        val moved = !before.contains(root)
        if moved then
          // Recorded first, and durable before anything of the new root is written: the account leaf on disk names the
          // old root, whose trie will never be complete. Healing looks at the account again at the final root, and its
          // code with it (`ExcludedAccountSeeding.resolve`), so a code hash that changed as well is fetched there.
          excludedRecorder.stage(
            Seq(
              ExcludedAccount(
                accountHash,
                ExcludedReason.StorageRootMismatch,
                claimedStorageRoot = root,
                claimedCodeHash = account.codeHash.value
              )
            )
          )
          restartAccountTrie(accountHash, root)
          // Requests in flight get the root when they are answered (`StorageRootRefresh.current`).
          if accountSubtaskCounters.contains(accountHash) then
            tasks.mapInPlace(t => if t.accountHash == accountHash then t.copy(storageRoot = root) else t): Unit
        val ranges = rootRefresh.settle(accountHash, root, confirmedAt = Some(stateRoot))
        tasks.enqueueAll(ranges)
        SNAPSyncMetrics.incrementRootRefresh(if moved then "changed" else "unchanged")
        log.info(
          s"[STORAGE-ROOT] Account ${accountHash.toHex} at state root ${stateRoot.take(4).toHex}: storage root " +
            (if moved then s"moved ${before.fold("?")(_.take(4).toHex)} -> ${root.take(4).toHex}"
             else s"is still ${root.take(4).toHex}, so the replies were at fault") +
            s"; ${ranges.size} range(s) go on from ${lowestOpen(accountHash).take(4).toHex}"
        )
      case goneOrEmpty =>
        // Nothing left to download. Healing takes the old leaf away, or finds the account complete.
        val outcome = if goneOrEmpty.isEmpty then "gone" else "emptied"
        val dropped = rootRefresh.rangesOf(accountHash)
        abandonAccounts(dropped.take(1), ExcludedReason.StorageAbandoned): Unit
        SNAPSyncMetrics.incrementRootRefresh(outcome)
        SNAPSyncMetrics.incrementAccountGiveUp(outcome)
        log.info(
          s"[STORAGE-ROOT] Account ${accountHash.toHex} at state root ${stateRoot.take(4).toHex}: " +
            (if goneOrEmpty.isEmpty then "no such account any more" else "no storage any more") +
            s"; ${dropped.size} range(s) dropped"
        )

  private var nextResponseSeq: Long = 0L

  private var inlineVerifyNanos: Long = 0L

  /** A reply completed its request: queue it for processing and apply whatever is ready. */
  private def enqueueResponse(
      peer: Peer,
      batchTasks: Seq[StorageTask],
      requestedBytes: BigInt,
      response: StorageRanges
  ): Unit =
    val job = new PendingResponse(
      seq = nextResponseSeq,
      generation = processingGeneration,
      peer = peer,
      tasks = batchTasks.map(rootRefresh.current),
      requestedBytes = requestedBytes,
      response = response,
      bytes = responsePayloadBytes(response),
      receivedAtNs = System.nanoTime()
    )
    nextResponseSeq += 1
    // Inline mode, or nothing to verify (empty / proof-of-absence): ready now, processServedTasks verifies inline.
    job.ready = !processing.offActor || !response.slots.exists(_.nonEmpty)
    pendingResponses.enqueue(job)
    pendingResponseBytes += job.bytes
    submitProcessingJobs()
    drainProcessedResponses()

  /** Start jobs for queued responses, oldest first, up to `processing.maxInFlightJobs` running at once. */
  def submitProcessingJobs(): Unit =
    val it = pendingResponses.iterator
    while runningProcessingJobs < processing.maxInFlightJobs && it.hasNext do
      val job = it.next()
      if !job.ready && !job.submitted then
        job.submitted = true
        runningProcessingJobs += 1
        val seq = job.seq
        val generation = job.generation
        val jobTasks = job.tasks
        val jobResponse = job.response
        // Accounts already given up on are skipped at apply time anyway; don't spend a worker on them.
        val skip = jobTasks.iterator.map(_.accountHash).filter(abandonedAccounts.contains).toSet
        val prebuild = !deferredMerkleization
        val selfRef = self
        Future(verifyServedSlots(jobTasks, jobResponse, skip, prebuild))(using processingEc)
          .onComplete(outcome => selfRef ! StorageResponseProcessed(seq, generation, outcome))(using
            ExecutionContext.parasitic
          )

  /** Apply ready responses from the head of the queue, in arrival order. */
  def drainProcessedResponses(): Unit =
    while pendingResponses.headOption.exists(_.ready) do
      val job = pendingResponses.dequeue()
      pendingResponseBytes = (pendingResponseBytes - job.bytes).max(0L)
      val startNs = System.nanoTime()
      trieWriteNanos = 0L
      inlineVerifyNanos = 0L
      // A root that moved while the response waited: what a worker made of it was against the old one.
      val jobTasks = job.tasks.map(rootRefresh.current)
      val moved = jobTasks.indices.filter(i => jobTasks(i).storageRoot != job.tasks(i).storageRoot).toSet
      processStorageRanges(
        job.peer,
        jobTasks,
        job.requestedBytes,
        job.response,
        if moved.isEmpty then job.verified else job.verified.map(_.without(moved)),
        dispatchToPeer = !job.peerGone
      )
      flushTrieNodeWrites()
      logStoragePerf(job, startNs, System.nanoTime() - startNs)

  private def logStoragePerf(job: PendingResponse, startNs: Long, actorNanos: Long): Unit =
    val served = job.response.slots.count(_.nonEmpty)
    if served > 0 then
      def ms(nanos: Long): Long = nanos / 1000000L
      val slotCount = job.response.slots.iterator.map(_.size).sum
      val verify = job.verified match
        case Some(v) => s"${ms(v.workerNanos)}ms(worker)"
        case None    => s"${ms(inlineVerifyNanos)}ms(actor)"
      log.info(
        s"[STORAGE-PERF] accounts=${job.tasks.size} served=$served slots=$slotCount bytes=${job.bytes} " +
          s"verify=$verify actor=${ms(actorNanos)}ms trieWrite=${ms(trieWriteNanos)}ms " +
          s"wait=${ms(startNs - job.receivedAtNs)}ms queued=${pendingResponses.size} jobs=$runningProcessingJobs"
      )

  /** Drop every response not yet applied and start a new generation (late results are then ignored). Returns them. */
  def abandonPendingResponses(): Seq[PendingResponse] =
    val dropped = pendingResponses.toList
    pendingResponses.clear()
    pendingResponseBytes = 0L
    processingGeneration += 1
    dropped

  /** Tests: whether the owned worker pool has been shut down (None when there is none). */
  private[actors] def processingPoolShutDown: Option[Boolean] = processingPool.map(_.isShutdown)

  def shutdownProcessingPool(): Unit =
    processingPool.foreach(_.shutdown()) // running jobs finish (they hold no resources); nothing new is accepted

  def handleResponse(response0: StorageRanges): Unit =
    // Index the response once (O(n)): the ascending-order checks below and in MerkleProofVerifier index by position
    // (#1533). Decoded RLP lists are Vectors now; the decoder's old Queue made every `slots(i)` O(i) (#1672/#1675).
    val response = indexedResponse(response0)
    requestTracker.validateStorageRanges(response) match
      case Left(error) =>
        log.warn(s"Invalid StorageRanges response: $error")

      case Right(validResponse) =>
        val slotCount = validResponse.slots.map(_.size).sum
        requestTracker.completeRequest(response.requestId, slotCount.max(1)) match
          case None =>
            log.warn(s"Received response for unknown request ID ${response.requestId}")

          case Some(_) =>
            activeTasks.remove(response.requestId) match
              case None =>
                log.warn(s"No active tasks for request ID ${response.requestId}")

              case Some((peer, batchTasks, requestedBytes)) =>
                // Answered: the request is complete (no timeout can blame the peer from here on). Processing happens
                // when the response reaches the head of the queue — now, unless earlier responses are still verifying.
                enqueueResponse(peer, batchTasks, requestedBytes, validResponse)

  private def processStorageRanges(
      peer: Peer,
      tasks: Seq[StorageTask],
      requestedBytes: BigInt,
      response: StorageRanges,
      verified: Option[VerifiedStorageResponse],
      dispatchToPeer: Boolean
  ): Unit =
    // Count only responses that actually contain slot data as "served".
    // Proof-only responses (0 slot-sets, non-empty proofs) are NOT counted as served because:
    //  1. After a pivot refresh, peers may return proof-of-absence for stale task roots
    //  2. The proof root may not match the task's storageRoot (undetected by lenient verification)
    //  3. Treating proof-only as served prevents stateless detection, causing indefinite stalls
    // Legitimate empty-storage accounts will be completed via the empty-response skip mechanism
    // after maxEmptyResponsesPerTask attempts.
    val servedCount: Int = response.slots.count(_.nonEmpty)

    log.info(
      s"Processing storage ranges for ${tasks.size} accounts from peer ${peer.id.value}, " +
        s"received ${response.slots.size} slot sets (served=$servedCount, proofs=${response.proof.size})"
    )

    // Proof-of-absence: server returned 0 slots WITH proof nodes. Per the snap/1 protocol this
    // proves no slots exist in [startingHash, limitHash] at the root it was asked about, but nothing
    // here checks the proof, so it counts for liveness only: the range is finished with. What it does
    // to the account is decided at commit: with no trie a non-empty root is not verified, gets no done
    // marker and an excluded entry, and healing fetches it (spec 022 T050a, H1).
    // IMPORTANT: do NOT mark the peer stateless — it served a well-formed response.
    // Only fall through to stateless marking when proofs == 0 (peer gave us nothing at all).
    def handleProofOfAbsence(): Unit =
      // Route through the same ordered-completion/cursor bookkeeping as any other served chunk
      // (applyOrderedStorageChunk / applyReadyStorageChunk): a proof-of-absence response is taken as a
      // complete answer for THIS chunk's [next, last] — like a served chunk whose slots
      // reach task.last, just with zero slots — so it must advance storageTrieCursor and count
      // towards accountSubtaskCounters the same way. Continuation and subtask chunks are always
      // dispatched solo (requestNextRanges/isInitialRange), so this is reached for genuinely
      // mid-range, multi-chunk accounts, not just fresh/whole-account requests: without this, a
      // legitimately-empty sub-range of a sparse account permanently blocks that account's
      // completion — and any higher-range siblings already buffered behind it — until the whole
      // storage phase stalls out to the force-complete fallback.
      val task = tasks.head
      // A given-up account's late answer must not count it as completed.
      if abandonedAccounts.contains(task.accountHash) then recordCompletedTask(task.copy(done = true, pending = false))
      else
        rootRefresh.advanced(task, task.last)
        applyOrderedStorageChunk(peer, task, Seq.empty, response.proof)
        forgetRootIfComplete(task.accountHash)
      log.warn(
        s"Storage proof-of-absence taken, proof unchecked: account=${task.accountString} " +
          s"storageRoot=${task.storageRoot.take(4).toHex} range=${task.rangeString} " +
          s"proofNodes=${response.proof.size} peer=${peer.id.value}."
      )
      // Peer is healthy — clear any penalty state it accumulated.
      statelessPeers.remove(peer.id.value)
      recordPeerAnswered(peer.id.value)
      lastDispatchOrResponseMs = System.currentTimeMillis()
      consecutiveUnproductiveRefreshes = 0
      self ! StorageCheckCompletion
      if dispatchToPeer then dispatchIfPossible(peer)

    // Empty response with no usable proof-of-absence: re-queue/skip tasks and mark peer stateless.
    def handleEmptyResponse(): Unit =
      // Per-peer batch reduction: only reduce for the specific peer that failed
      if tasks.size > 1 && batchSizeFor(peer) > 1 then
        log.info(
          s"Received empty StorageRanges for a batched request from peer ${peer.id.value} (accounts=${tasks.size}); " +
            s"falling back to single-account requests for this peer"
        )
        reduceBatchSize(peer)

      adjustResponseBytesOnFailure(peer, "empty response")

      // Track empties per task to avoid re-queueing forever.
      // If the same task yields empty responses repeatedly, skip it with a loud warning.
      val skipped = mutable.ArrayBuffer.empty[StorageTask]
      var parkedOne = false
      tasks.filterNot(t => abandonedAccounts.contains(t.accountHash)).foreach { task =>
        val key = StorageTaskKey(task.accountHash, task.next, task.last)
        val attempts = emptyResponsesByTask.getOrElse(key, 0) + 1
        emptyResponsesByTask.update(key, attempts)
        val accountAttempts =
          if accountSubtaskCounters.contains(task.accountHash) then rootRefresh.emptyReply(task.accountHash)
          else attempts
        val decision = rootRefresh.decide(task.accountHash, stateRoot)

        if rootRefresh.isParked(task.accountHash) then
          emptyResponsesByTask.remove(key)
          rootRefresh.park(task)
        // A peer answers for an account it does not find as it does for a state root it does not hold: with nothing.
        else if accountAttempts >= maxEmptyResponsesPerTask && decision == Decision.Ask then
          emptyResponsesByTask.remove(key)
          parkForRootRefresh(task, s"$accountAttempts empty replies")
          parkedOne = true
        // With the root proven at this very state root the account is there, so an empty reply says the peer no longer
        // holds the state: it is on its way to stateless, and the range waits for the next pivot (B-1255). An account
        // no peer serves at any pivot still ends here, once its refreshes brought it no further.
        else if attempts >= maxEmptyResponsesPerTask && decision == Decision.Exhausted then
          skipped += task
          log.warn(
            s"Skipping storage task after $attempts empty StorageRanges replies: " +
              s"account=${task.accountHash.toHex} storageRoot=${task.storageRoot.toHex} range=${task.rangeString}"
          )
        else
          this.tasks.enqueue(task.copy(pending = false))
          log.debug(
            s"Empty StorageRanges for task (attempt $attempts/$maxEmptyResponsesPerTask); re-queueing: " +
              s"account=${task.accountHash.take(4).toHex} range=${task.rangeString}"
          )
      }

      // The whole account goes to healing, like a give-up. When only this range went, its siblings built a new trie
      // that could never commit, because the subtask count stayed one short, and only a force-complete ended it.
      if skipped.nonEmpty then
        val droppedSiblings = abandonAccounts(skipped.toSeq, ExcludedReason.StorageSkipped)
        skipped.foreach(_ => SNAPSyncMetrics.incrementAccountGiveUp("skipped"))
        log.info(
          s"[STORAGE-ORDER] Left ${skipped.size} skipped account(s) to healing whole " +
            s"(dropped $droppedSiblings queued sibling task(s))"
        )

      // Always mark this peer as stateless for the current root on empty response.
      // Even if some tasks were skipped, the peer still couldn't serve any data.
      // This ensures stateless detection triggers pivot refresh when ALL peers fail,
      // rather than silently draining tasks as "empty" one by one.
      markPeerStateless(peer)

      if skipped.nonEmpty || parkedOne then self ! StorageCheckCompletion

    if servedCount == 0 then
      if response.proof.nonEmpty && tasks.size == 1 then handleProofOfAbsence()
      else handleEmptyResponse()
    else processServedTasks(peer, tasks, requestedBytes, response, servedCount, verified, dispatchToPeer)

  /** Handle the non-empty (served) branch of a StorageRanges response: clear stateless marking, verify proofs, and
    * stream slots into per-account tries.
    */
  private[actors] def processServedTasks(
      peer: Peer,
      tasks: Seq[StorageTask],
      requestedBytes: BigInt,
      response: StorageRanges,
      servedCount: Int,
      verified: Option[VerifiedStorageResponse] = None,
      dispatchToPeer: Boolean = true
  ): Unit =
    // Non-empty response with actual slot data — clear stateless marking and reset backoff.
    statelessPeers.remove(peer.id.value)
    recordPeerSuccess(peer.id.value)
    consecutiveUnproductiveRefreshes = 0
    lastDispatchOrResponseMs = System.currentTimeMillis()

    // Adaptive batch scaling: track successes for this peer, scale up after consecutive packed responses
    maybeIncreaseBatchSize(peer, servedCount, tasks.size)

    // Clear empty-response counters for tasks that are now being served.
    tasks.foreach { task =>
      emptyResponsesByTask.remove(StorageTaskKey(task.accountHash, task.next, task.last))
      rootRefresh.served(task.accountHash)
    }

    val servedTasks = tasks.take(servedCount)
    val unservedTasks = tasks.drop(servedCount)

    if unservedTasks.nonEmpty then
      log.debug(s"Re-queueing ${unservedTasks.size} unserved storage tasks")
      unservedTasks.filterNot(t => abandonedAccounts.contains(t.accountHash)).foreach { task =>
        this.tasks.enqueue(task.copy(pending = false))
      }

    // Track total received bytes across all served tasks for adaptive byte budgeting
    var totalReceivedBytes: Long = 0

    // Given-up accounts (see giveUpOnAccountForHealing): a late/in-flight sibling response is ignored, not verified,
    // applied or re-queued. Index alignment with `response.slots` is preserved by filtering AFTER zipWithIndex.
    servedTasks.zipWithIndex
      .filter { case (t, _) =>
        val abandoned = abandonedAccounts.contains(t.accountHash)
        if abandoned then recordCompletedTask(t.copy(done = true, pending = false))
        !abandoned
      }
      .foreach { case (task, idx) =>
        val accountSlots = servedSlotsAt(response, idx)

        // Best-practice: apply proof nodes only to the last served slot-set.
        val proofForThisTask = proofAt(response, idx, servedCount)

        // Verified off-actor when the response went through a worker (#1533); otherwise (inline mode, or an account the
        // worker skipped) here, with the same function.
        val verification = verified.flatMap(_.verifications.lift(idx).flatten).getOrElse {
          val startNs = System.nanoTime()
          val result = verifyStorageChunk(task, accountSlots, proofForThisTask)
          inlineVerifyNanos += System.nanoTime() - startNs
          result
        }
        verification match
          case Left(error) if isStaleLocalRootSignature(error) && rootRefresh.isParked(task.accountHash) =>
            // A sibling already failed the same way: this range waits for the account's record with it.
            staleRootFailureEvents += 1
            rootRefresh.park(task)

          case Left(error) if isStaleLocalRootSignature(error) =>
            // Not evidence of peer fault (see staleRootFailuresByAccount's doc) — no peer penalty.
            val failures = staleRootFailuresByAccount.getOrElse(task.accountHash, Vector.empty) :+
              StaleRootFailure(peer.id.value, stateRoot)
            staleRootFailuresByAccount(task.accountHash) = failures
            staleRootFailureEvents += 1
            val distinctPeers = failures.map(_.peerId).distinct.size
            val distinctRoots = failures.map(_.root).distinct.size
            log.warn(
              s"Storage proof verification failed for account ${task.accountString}: $error " +
                s"(stale-local-root attempt ${failures.size}/$maxStaleRootFailuresPerAccount, " +
                s"peers=$distinctPeers, roots=$distinctRoots)"
            )
            // The account's record is asked for before anything is given up. Only a root proven at this very state
            // root, or refreshed again and again without the download moving, leaves the account to healing.
            val decision =
              if failures.size < maxStaleRootFailuresPerAccount then Decision.Full
              else rootRefresh.decide(task.accountHash, stateRoot)
            if decision == Decision.Ask then
              parkForRootRefresh(task, s"${failures.size} replies did not match its root")
            else if decision == Decision.Exhausted ||
              (decision == Decision.Confirmed && (distinctPeers >= 2 || distinctRoots >= 2))
            then
              giveUpOnAccountForHealing(task, failures.size, distinctPeers, distinctRoots)
              self ! StorageCheckCompletion
            else this.tasks.enqueue(task.copy(pending = false))

          case Left(error) =>
            log.warn(s"Storage proof verification failed for account ${task.accountString}: $error")
            recordPeerCooldown(peer, s"verification failed: $error")
            adjustResponseBytesOnFailure(peer, s"verification failed: $error")
            this.tasks.enqueue(task.copy(pending = false))

          case Right(_) =>
            // A successful verification clears any stale-local-root failure history for this
            // account (requirement: "an account that fails once and then succeeds is not dropped") —
            // whatever caused the earlier mismatch no longer applies.
            staleRootFailuresByAccount.remove(task.accountHash)
            val slotBytes = accountSlots.map { case (hash, value) => hash.size + value.size }.sum
            totalReceivedBytes += slotBytes
            rootRefresh.advanced(task, accountSlots.lastOption.fold(task.last)(_._1))
            // Cross-chunk range ordering (storageConcurrency parallel subtasks racing on response
            // arrival) is enforced by the gate, not here — see applyOrderedStorageChunk.
            applyOrderedStorageChunk(
              peer,
              task,
              accountSlots,
              proofForThisTask,
              verified.flatMap(_.prebuilt.get(idx))
            )
            forgetRootIfComplete(task.accountHash)
      }

    // Adjust per-peer byte budget based on total received bytes
    if totalReceivedBytes > 0 then adjustResponseBytesOnSuccess(peer, requestedBytes, BigInt(totalReceivedBytes))

    // Check completion after processing all served tasks
    self ! StorageCheckCompletion

    // Immediately pipeline more work to this peer — don't wait for StoragePeerAvailable
    if dispatchToPeer then dispatchIfPossible(peer)

  /** Split a large-storage account's remaining slot range into parallel subtasks.
    *
    * Called on first continuation detection — when a SNAP response has a proof but doesn't cover `task.last`,
    * indicating the contract has more slots than fit in one 512 KB packet. Creates N parallel StorageTask objects
    * covering consecutive disjoint ranges. Mirrors go-ethereum's subtask creation in `assignStorageTasks()`
    * (sync.go:2118-2197) and `newHashRange()` (sync.go:2144-2193).
    *
    * @param task
    *   The original task that triggered the continuation (covers [task.next, task.last])
    * @param lastSlotReceived
    *   The last slot hash in the partial response (split starts at `incrementHash32(lastSlotReceived)`)
    * @return
    *   Sequence of StorageTask objects covering [lastSlotReceived+1, task.last] in equal segments
    */
  def createStorageSubTasks(task: StorageTask, lastSlotReceived: ByteString): Seq[StorageTask] =
    val chunks = storageConcurrency
    StorageTask.createSubTasks(
      accountHash = task.accountHash,
      storageRoot = task.storageRoot,
      from = StorageTask.incrementHash32(lastSlotReceived),
      to = task.last,
      numChunks = chunks
    )

  /** Record completion of one subtask and increment completedAccountCount when all done.
    *
    * Mirrors go-ethereum's `cleanStorageTasks()` (sync.go:982-1015) pend-decrement logic.
    *
    * @param accountHash
    *   Hash of the account whose subtask just completed
    * @return
    *   `true` iff this was the account's LAST outstanding subtask (or the account was never tracked as subtasked at
    *   all) — i.e. the account as a whole is now fully downloaded. Callers use this to gate `commitAccountTrie`:
    *   committing on a single chunk's own completion (instead of the account's) would remove/finalise the shared trie
    *   while sibling chunks covering higher sub-ranges are still in flight, corrupting the on-disk path-keyed nodes for
    *   this account.
    */
  def recordSubtaskCompletion(accountHash: ByteString): Boolean =
    accountSubtaskCounters.get(accountHash) match
      case None =>
        completedAccountCount += 1
        true
      case Some((total, done)) =>
        val newDone = done + 1
        if newDone >= total then
          completedAccountCount += 1
          accountSubtaskCounters.remove(accountHash)
          log.debug(
            s"All $total storage subtasks complete for account ${accountHash.take(4).toHex} — " +
              s"advancing completedAccountCount to $completedAccountCount"
          )
          true
        else
          accountSubtaskCounters(accountHash) = (total, newDone)
          log.debug(
            s"Storage subtask $newDone/$total done for account ${accountHash.take(4).toHex}"
          )
          false
