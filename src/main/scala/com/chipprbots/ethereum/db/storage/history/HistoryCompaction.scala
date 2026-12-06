package com.chipprbots.ethereum.db.storage.history

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage

/** One slice of the compaction a prune owes (spec 018 C9 d5 (d)): the first key byte `slice` of the `index`-th
  * namespace of [[HistoryCompaction.Namespaces]]. As stored in `history.compaction.pending`: `<index>:<slice>`.
  */
final case class CompactionSlice(index: Int, slice: Int):
  require(
    index >= 0 && index < HistoryCompaction.Namespaces.size && slice >= 0 && slice < HistoryCompaction.SlicesPerNamespace,
    s"no compaction slice $index:$slice"
  )

  def namespace: IndexedSeq[Byte] = HistoryCompaction.Namespaces(index)

  /** Where this slice sits in the whole, from 0: the metric `app.history.compaction.slice`. */
  def position: Int = index * HistoryCompaction.SlicesPerNamespace + slice

  def next: Option[CompactionSlice] =
    if slice + 1 < HistoryCompaction.SlicesPerNamespace then Some(CompactionSlice(index, slice + 1))
    else if index + 1 < HistoryCompaction.Namespaces.size then Some(CompactionSlice(index + 1, 0))
    else None

  def encode: String = s"$index:$slice"

  /** The keys of the slice: `[slice, slice + 1)` by the first key byte, and for the last byte up to a key longer than
    * any (the keys are 32-byte hashes).
    */
  def range: (Array[Byte], Array[Byte]) =
    val from = Array(slice.toByte)
    val to = if slice < 255 then Array((slice + 1).toByte) else Array.fill(HistoryCompaction.KeyBound)(0xff.toByte)
    (from, to)

object CompactionSlice:
  val First: CompactionSlice = CompactionSlice(0, 0)

  def decode(raw: String): CompactionSlice =
    def broken = new IllegalStateException(s"AppState history.compaction.pending is not <namespace>:<slice>: '$raw'")
    raw.split(':').toList match
      case i :: s :: Nil =>
        scala.util
          .Try(CompactionSlice(i.toInt, s.toInt))
          .getOrElse(throw broken)
      case _ => throw broken

/** The compaction a prune owes: its deletes free space only when the files holding them are rewritten (spec 018 C9 d5
  * (d)). The keys are hashes, so `deleteRange` cannot be used, and the compaction rewrites what remains, about 1 TB on
  * Sepolia: it runs in 256 slices per namespace over `b`, `r` and `l`, one slice at a time, with
  * `history.prune.compaction-pause` between slices as its I/O budget, and the slice reached recorded in
  * `history.compaction.pending`. The marker is removed after the last slice, and a start that finds it resumes from the
  * recorded slice. Compaction changes no row, so every slice is idempotent: a kill before the marker advances compacts
  * the slice again.
  */
final class HistoryCompaction(
    appState: AppStateStorage,
    dataSource: DataSource,
    kill: HistoryKillPoints = HistoryKillPoints.None
):
  private val log = LoggerFactory.getLogger(getClass)

  /** The slice the next [[step]] compacts, if a prune owes a compaction. */
  def pending: Option[CompactionSlice] = appState.getHistoryCompactionPending()

  /** Compacts the pending slice and records the next (or removes the marker after the last). The slice compacted, or
    * None when nothing is owed.
    */
  def step(): Option[CompactionSlice] =
    pending.map { slice =>
      kill.at(HistoryKillPoints.Point.BeforeSlice)
      val (from, to) = slice.range
      dataSource.compactRange(slice.namespace, from, to)
      HistoryMetrics.compactionSlice(slice.position)
      kill.at(HistoryKillPoints.Point.AfterSlice)
      slice.next match
        case Some(next) => appState.putHistoryCompactionPending(next).commit()
        case None =>
          appState.removeHistoryCompactionPending().commit()
          log.info("[HISTORY-PRUNE] compaction of the pruned history is complete")
      slice
    }

object HistoryCompaction:

  /** The namespaces a prune deletes from, in the order they are compacted: bodies, receipts, transaction index. */
  val Namespaces: IndexedSeq[IndexedSeq[Byte]] =
    IndexedSeq(
      com.chipprbots.ethereum.db.storage.Namespaces.BodyNamespace,
      com.chipprbots.ethereum.db.storage.Namespaces.ReceiptsNamespace,
      com.chipprbots.ethereum.db.storage.Namespaces.TransactionMappingNamespace
    )

  val SlicesPerNamespace: Int = 256

  /** The length of the key that bounds the last slice: longer than a 32-byte hash. */
  val KeyBound: Int = 33
