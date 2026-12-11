package com.chipprbots.ethereum.db.storage.history

import scala.concurrent.duration.*

import com.typesafe.config.Config
import org.slf4j.LoggerFactory

/** `fukuii.history.transactions` and `fukuii.history.prune.compaction-pause` (spec 018 C9 d10 and d5 (d)); each key
  * missing is its default.
  *
  * @param transactions
  *   how many recent blocks keep their transactions in the index; 0 (the default) is every held block
  * @param compactionPause
  *   the wait between two compaction slices, the compaction's I/O budget
  */
final case class HistorySettings(transactions: BigInt, compactionPause: FiniteDuration)

object HistorySettings:
  val Default: HistorySettings = HistorySettings(BigInt(0), 2.seconds)

  def fromConfig(config: Config): HistorySettings =
    val transactions =
      if config.hasPath("history.transactions") then BigInt(config.getString("history.transactions"))
      else Default.transactions
    require(transactions >= 0, s"fukuii.history.transactions is not negative: $transactions")
    val pause =
      if config.hasPath("history.prune.compaction-pause") then
        config.getDuration("history.prune.compaction-pause").toMillis.millis
      else Default.compactionPause
    HistorySettings(transactions, pause)

/** The background work of history expiry, one bounded step at a time (spec 018 C9 d5 and d10): the prune, the
  * un-indexer and the compaction. It does no waiting: [[runOnce]] does one step and says what the runner does next, so
  * that the pace (a pause between batches, between compaction slices, and the poll when nothing is due) is the runner's
  * and a test needs no clock.
  *
  * Order: the intent, then the wait for its acknowledgement, then batches until the cursor is at the cutoff, then the
  * end write; the un-indexer's batches in between whenever the prune has none due; the compaction once the prune is
  * over (its marker is set with the intent, and it runs only with no prune under way).
  */
final class HistoryMaintenance(
    pruner: HistoryPruner,
    compaction: HistoryCompaction,
    window: TxIndexWindow,
    appState: com.chipprbots.ethereum.db.storage.AppStateStorage,
    settings: HistorySettings,
    pace: HistoryMaintenance.Pace = HistoryMaintenance.Pace()
):
  import HistoryMaintenance.*

  private val log = LoggerFactory.getLogger(getClass)

  // the prune's state in this process: begun is per start (a resume is acknowledged again), idle and refused end it
  private var began = false
  private var noPrune = false
  private var refused: Option[String] = None
  @volatile private var stopped = false

  /** The downloader acknowledged the intent: the prune may delete. */
  def acknowledged(): Unit = pruner.acknowledged()

  def stop(): Unit =
    stopped = true
    pruner.stop()

  def runOnce(): Next =
    if stopped then Next.Stop("stopped")
    else
      refused match
        case Some(why) => Next.Stop(why)
        case None      => work()

  private def work(): Next =
    val prune: Option[Next] = if noPrune then None else prunerStep()
    prune.getOrElse {
      window.step() match
        case TxIndexWindow.Step.Idle => idleOrCompact()
        case _                       => Next.After(pace.batchPause)
    }

  /** The prune's next move, or None when it has nothing due this time (the head is not deep enough, or it is over). */
  private def prunerStep(): Option[Next] =
    if !began then
      pruner.begin() match
        case HistoryPruner.Begin.Idle(why) =>
          log.info("[HISTORY-PRUNE] nothing to prune: {}", why)
          noPrune = true
          None
        case HistoryPruner.Begin.Refused(why) =>
          log.error("[HISTORY-PRUNE] {}; the history prune does not run", why)
          refused = Some(why)
          Some(Next.Stop(why))
        case HistoryPruner.Begin.Begun(_, _, _) =>
          began = true
          Some(Next.AwaitAcknowledgement)
    else
      pruner.step() match
        case HistoryPruner.Step.NotAcknowledged => Some(Next.AwaitAcknowledgement)
        case HistoryPruner.Step.Stopped         => Some(Next.Stop("stopped"))
        case HistoryPruner.Step.Pruned(blocks, bytes, rows, cursor) =>
          log.debug("[HISTORY-PRUNE] batch: {} blocks, {} bytes, {} index rows; cursor {}", blocks, bytes, rows, cursor)
          Some(Next.After(pace.batchPause))
        case HistoryPruner.Step.Reached =>
          pruner.finish()
          Some(Next.Now)
        case HistoryPruner.Step.Idle =>
          // no cursor: the prune is over (its end write was made), or none is owed
          noPrune = true
          None
        case HistoryPruner.Step.Waiting(cursor, ceiling) =>
          log.debug("[HISTORY-PRUNE] waiting for the head: cursor {}, deletes below {} only", cursor, ceiling)
          None

  private def idleOrCompact(): Next =
    // the compaction runs with no prune under way: the cursor is gone (the end write) or was never set
    if appState.getHistoryPruneCursor().isEmpty then
      compaction.step() match
        case Some(_) => Next.After(settings.compactionPause)
        case None    => Next.After(pace.poll)
    else Next.After(pace.poll)

object HistoryMaintenance:

  /** The pace the runner keeps: a pause between prune and un-indexer batches (the lock is let go between them), and how
    * often it looks again when nothing is due.
    */
  final case class Pace(batchPause: FiniteDuration = 20.millis, poll: FiniteDuration = 1.minute)

  enum Next:
    /** Step again at once. */
    case Now

    /** Step again after this long. */
    case After(pause: FiniteDuration)

    /** The intent is written: the owner has the downloader acknowledge it, then calls
      * [[HistoryMaintenance.acknowledged]] and steps again.
      */
    case AwaitAcknowledgement

    /** The work ends: stopped, or refused. */
    case Stop(why: String)
