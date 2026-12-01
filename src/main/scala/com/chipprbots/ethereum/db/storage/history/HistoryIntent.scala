package com.chipprbots.ethereum.db.storage.history

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.storage.AppStateStorage

/** The intent write of a history cutoff (spec 018 C9 decision 5 (a); vault's V-B6): one synced write of the cutoff and
  * the body and receipt cursors raised under it (decision 4). From it on, every reader treats the cutoff as in force.
  *
  * '''Who writes it.''' The backfill's stores read the floor in the same actor message as they store (V-B6), so the
  * write is made by the chain downloader that is alive, in its own message: no store of it lands below the new floor
  * after it. `SyncController` routes it there (SNAP's downloader, through `SNAPSyncController`, or its own backfill
  * resumer); with none alive it writes it itself. Each answers with [[Recorded]].
  *
  * '''Used''' by a re-SNAP's raise of `pivot`'s cutoff ([[PivotCutoff.AtHandOff.Raise]]), before its hand-off; the
  * prune of C9a PR5 writes its intent the same way.
  *
  * '''Never lower''': a recorded cutoff above the one asked for stays, and the answer says so.
  */
object HistoryIntent:

  private val log = LoggerFactory.getLogger(getClass)

  /** The answer to an intent: written by `by` (a log name), or `refusal` says why it was not. */
  final case class Recorded(cutoff: HistoryCutoff, by: String, refusal: Option[String])

  def write(appState: AppStateStorage, cutoff: HistoryCutoff, by: String): Recorded =
    appState.getHistoryCutoff() match
      case Some(r) if r.number > cutoff.number =>
        val why =
          s"the recorded history cutoff ${r.describe} is above ${cutoff.describe}: a cutoff is never lowered"
        log.warn("[HISTORY] intent not written by {}: {}", by, why)
        Recorded(cutoff, by, Some(why))
      case Some(r) if r == cutoff => Recorded(cutoff, by, None)
      case _ =>
        appState.recordHistoryCutoff(cutoff).commitSync()
        appState.historyRange.refresh()
        log.info(
          "[HISTORY] history cutoff recorded by {}: {} (bodies and receipts below it are not kept)",
          by,
          cutoff.describe
        )
        Recorded(cutoff, by, None)
