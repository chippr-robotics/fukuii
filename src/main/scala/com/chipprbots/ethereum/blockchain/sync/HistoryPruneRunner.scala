package com.chipprbots.ethereum.blockchain.sync

import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.duration.*

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.history.HistoryMaintenance
import com.chipprbots.ethereum.db.storage.history.HistoryMaintenance.Next

/** Runs [[HistoryMaintenance]] for [[SyncController]], which owns it (spec 018 C9 d5, V-B6): started when regular sync
  * runs and no SNAP is under way, stopped on an escalation, a SNAP start and a restart of the sync. Each step is one
  * bounded batch on a blocking thread; the pace between steps is an `IO.sleep`, so a stop takes effect at the next
  * boundary and `HistoryMaintenance.stop` makes the batch under way the last.
  *
  * '''The acknowledgement (V-B6).''' After the prune's intent is written, nothing is deleted until the downloader that
  * may still be storing below the old cutoff has answered a message sent after the write: a body it read the old cutoff
  * for, in a message it was already handling, is stored before it answers, and every message after it reads the new
  * one. With no downloader alive there is nothing to wait for. A downloader that does not answer in `ackTimeout` is
  * asked again through whatever downloader is alive then (a reroute), at most `ackAttempts` times; then the runner
  * stops, says so at WARN, and the prune is tried again at the next start of regular sync. A downloader that ends ends
  * the wait: `acknowledge` returns a future that also completes when it terminates (the owner's death-watch).
  */
final class HistoryPruneRunner(
    maintenance: HistoryMaintenance,
    acknowledge: () => Option[Future[Unit]],
    ackTimeout: FiniteDuration = HistoryPruneRunner.AckTimeout,
    ackAttempts: Int = HistoryPruneRunner.AckAttempts
)(using runtime: IORuntime):

  private val log = LoggerFactory.getLogger(getClass)
  private val stoppedFlag = new AtomicBoolean(false)
  @volatile private var cancel: () => scala.concurrent.Future[Unit] = () => Future.unit

  /** The acknowledgement, with its reroute. Fails with a [[TimeoutException]] after `ackAttempts` silent attempts. */
  def acknowledgement: IO[Unit] =
    def attempt(left: Int): IO[Unit] =
      acknowledge() match
        case None           => IO.unit
        case Some(answered) =>
          // cancelable (a plain IO.fromFuture is not), so that the timeout ends the wait
          IO.fromFutureCancelable(IO.pure(answered -> IO.unit)).timeout(ackTimeout).handleErrorWith {
            case _: TimeoutException if left > 1 =>
              log.warn(
                "[HISTORY-PRUNE] the downloader did not acknowledge the prune's intent in {}; asking again ({} left)",
                ackTimeout,
                left - 1
              )
              attempt(left - 1)
            case e => IO.raiseError(e)
          }
    attempt(ackAttempts)

  private def loop: IO[Unit] =
    IO.blocking(maintenance.runOnce()).flatMap {
      case _ if stoppedFlag.get() => IO.unit
      case Next.Now               => loop
      case Next.After(pause)      => IO.sleep(pause) >> loop
      case Next.Stop(why)         => IO(log.info("[HISTORY-PRUNE] the history maintenance ends: {}", why))
      case Next.AwaitAcknowledgement =>
        acknowledgement.flatMap(_ => IO(maintenance.acknowledged())) >> loop
    }

  /** @param after
    *   the end of the run before this one, if one is ending: its last batch is under way, and no step of this one
    *   begins before it has ended. However it ends
    */
  def start(after: Future[Unit] = Future.unit): Unit =
    val run = (IO.fromFutureCancelable(IO.pure(after -> IO.unit)).attempt.void >> loop).handleErrorWith {
      case _: TimeoutException =>
        IO(
          log.warn(
            "[HISTORY-PRUNE] the downloader never acknowledged the prune's intent ({} attempts of {}): nothing was " +
              "deleted; the prune is tried again at the next start of regular sync",
            ackAttempts,
            ackTimeout
          )
        )
      case e =>
        IO(
          log.error(
            "[HISTORY-PRUNE] the history maintenance failed and stops; the next start of regular sync begins it " +
              "again from what is on disk",
            e
          )
        )
    }
    HistoryPruneRunner.liveRunners.incrementAndGet()
    val stop = run.guarantee(IO(HistoryPruneRunner.liveRunners.decrementAndGet()).void).unsafeRunCancelable()
    cancel = stop

  /** No step starts after this returns; the batch under way is atomic and ends. */
  def stop(): Unit =
    val _ = stopAwaited()

  /** [[stop]], completing once the run has ended, the batch under way with it (spec 023 S5b-1: a pause waits for it).
    */
  def stopAwaited(): Future[Unit] =
    stoppedFlag.set(true)
    maintenance.stop()
    cancel()

/** The downloader the prune's intent is acknowledged by (V-B6): the standalone backfill resumer, while one is alive.
  * The acknowledgement is a message asked of it after the intent is written: its answer says every message it was
  * handling before has finished, so none can store below the old cutoff after a delete; the ones after read the new
  * cutoff. It ends with the downloader (the owner's death-watch calls [[ended]]): a downloader that is gone stores
  * nothing.
  */
final class DownloaderAck:
  private val live =
    new java.util.concurrent.atomic.AtomicReference[Option[(() => Future[Unit], scala.concurrent.Promise[Unit])]](None)

  /** A downloader is alive, and `ask` asks it for the answer. */
  def attach(ask: () => Future[Unit]): Unit = live.set(Some((ask, scala.concurrent.Promise[Unit]())))

  /** The downloader is gone, or its work is done: the wait for its answer ends, and no more is asked. */
  def ended(): Unit = live.getAndSet(None).foreach { case (_, gone) => val _ = gone.trySuccess(()) }

  /** The future of the answer, or None when no downloader is alive. Asks again on every call: a reroute asks whichever
    * is alive then.
    */
  def acknowledge(): Option[Future[Unit]] =
    live.get().map { case (ask, gone) =>
      Future.firstCompletedOf(Seq(ask(), gone.future))(using scala.concurrent.ExecutionContext.parasitic)
    }

object HistoryPruneRunner:
  /** How long the downloader has to answer the acknowledgement, and how many times it is asked (the bound). */
  val AckTimeout: FiniteDuration = 10.seconds
  val AckAttempts: Int = 3

  /** Whether any history maintenance is owed: a prune not done to the recorded cutoff, a compaction pending, a window
    * set or a tail recorded. With none of these (the default, `none`) nothing is started and no row is touched.
    */
  def owed(appState: AppStateStorage): Boolean =
    val prunePending = appState.getHistoryCutoff().exists { cutoff =>
      appState
        .getHistoryPruneCursor()
        .isDefined || appState.getHistoryPrunedTo().getOrElse(BigInt(1)).max(1) < cutoff.number
    }
    prunePending || appState.getHistoryCompactionPending().isDefined || appState.txIndexWindow > 0 ||
    appState.getHistoryTxIndexTail().isDefined

  private val liveRunners = new java.util.concurrent.atomic.AtomicInteger(0)

  /** How many runners run now: for a test that shows a start or a stop. */
  private[ethereum] def running: Int = liveRunners.get()
