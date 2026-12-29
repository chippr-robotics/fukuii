package com.chipprbots.ethereum.blockchain.sync.snap.actors.storage

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext

import com.chipprbots.ethereum.blockchain.sync.snap.StorageTask
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator.DoneMarkersFailed
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator.DoneMarkersWritten
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage

/** The coordinator state `StorageDoneMarkers` reads and writes (spec 016 C-S3, research.md R14b). The core's behaviour
  * arms (markers written, markers failed, the periodic marker flush), `onPostStop`, `isComplete` or the progress reply
  * touch them too, or rule (d) keeps them in the core (`pendingDoneMarkers`, and the immutable `storageDoneStorage` and
  * `writerEc`), so the Impl keeps them as fields. The three `var`s are the ones the module writes;
  * `doneMarkersDisabled` is set only by the core's failure arm.
  */
private[actors] trait StorageDoneMarkersState:
  var completedTaskCount: Long
  var inFlightMarkerBatches: Int
  def storageDoneStorage: Option[SnapStorageDoneStorage]
  def pendingDoneMarkers: mutable.ArrayBuffer[(ByteString, ByteString)]
  def doneMarkersDisabled: Boolean
  var markerBatchSeq: Long
  def writerEc: ExecutionContext

/** What the response processing (C-S4) calls in `StorageDoneMarkers`: the completed-task count, for a task it skips or
  * gives up on. A separate trait, so the C-S3 interfaces stay as recorded.
  */
private[actors] trait StorageCompletedTaskApi:
  def recordCompletedTask(task: StorageTask): Unit

/** Storage-range completion markers (spec 016 C-S3, coordinator-characterization.md §3.3): the per-account markers
  * (`stageDoneMarker`, `forgetDoneMarkers`; spec 010 R2a, the crash-consistency rule documented at `storageDoneStorage`
  * in the core), their off-actor batch commit on the storage-writer dispatcher (`flushDoneMarkers`) and the
  * completed-task count. The coordinator core keeps the behaviour arms that call it (markers written and failed, the
  * periodic marker flush, completion and pivot refresh) and `onPostStop`'s final synchronous flush.
  */
private[actors] trait StorageDoneMarkers extends StorageCompletedTaskApi:
  this: StorageDoneMarkersState & StorageRangeEnv & StorageTrieFlushApi =>

  // The accounts whose marker rides in a batch that has been submitted and not reported as committed, by its number. A
  // batch that failed stays, which only makes `forgetDoneMarkers` more careful.
  private lazy val markersInFlight: mutable.Map[Long, Seq[ByteString]] = mutable.Map.empty

  def recordMarkersWritten(seq: Long): Unit =
    markersInFlight.remove(seq): Unit

  /** Stage the completion marker of an account whose data was just fully handed to storage. */
  def stageDoneMarker(accountHash: ByteString, storageRoot: ByteString): Unit =
    if storageDoneStorage.isDefined && !doneMarkersDisabled then pendingDoneMarkers += ((accountHash, storageRoot))

  /** The account's stored trie is about to be dropped and downloaded again: take back its markers, the staged ones and
    * the durable ones, whatever their root. A resume skips an account by its marker alone, so one that outlived the
    * rows would leave a hole nobody looks for. Durable when it returns. True when a batch still on its way may write
    * one after this: the caller then needs another record of the account.
    */
  def forgetDoneMarkers(accountHash: ByteString): Boolean =
    pendingDoneMarkers.filterInPlace { case (account, _) => account != accountHash }
    storageDoneStorage.foreach(_.forget(accountHash))
    markersInFlight.valuesIterator.exists(_.contains(accountHash))

  /** Write the staged markers in one batch on the storage-writer dispatcher, which reports to the actor with
    * `DoneMarkersWritten` (or `DoneMarkersFailed`). The trie nodes the markers vouch for are written first, on this
    * thread, whether or not a marker is staged: a throw there submits nothing.
    */
  def flushDoneMarkers(): Unit =
    flushTrieNodeWrites()
    val markers = pendingDoneMarkers.toList // immutable snapshot
    storageDoneStorage.filter(_ => markers.nonEmpty).foreach { store =>
      pendingDoneMarkers.clear()
      inFlightMarkerBatches += 1
      markerBatchSeq += 1
      val seq = markerBatchSeq
      markersInFlight(seq) = markers.map(_._1)

      val selfRef = self
      val ec = writerEc
      import scala.concurrent.blocking
      // Spec 023 S5b-1: counted, so that a pause waits for the batch (stopping the coordinator does not stop it)
      stateIngest.writes
        .run(blocking(store.markDone(markers).commit()))(using ec)
        .onComplete {
          case scala.util.Success(_) => selfRef ! DoneMarkersWritten(markers.size, seq)
          case scala.util.Failure(e) => selfRef ! DoneMarkersFailed(markers.size, e.getMessage)
        }(using ec)
    }

  /** Aggregate-counter sink for completed StorageTask objects. Previously this appended into an unbounded
    * `mutable.ArrayBuffer[StorageTask]` (one of the leak vectors behind the May 13 sepolia OOM at ~22M completed
    * tasks). All downstream consumers — progress %, SyncStatistics.tasksCompleted, the completion check — only ever
    * read the count, never the task data itself.
    */
  def recordCompletedTask(task: StorageTask): Unit =
    val _ = task // explicitly unused; kept in the signature to make call-site intent unambiguous
    completedTaskCount += 1L
