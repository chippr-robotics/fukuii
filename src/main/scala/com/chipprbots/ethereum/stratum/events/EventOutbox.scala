package com.chipprbots.ethereum.stratum.events

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceClosedException
import com.chipprbots.ethereum.stratum.StratumMetrics

/** Why the outbox did not do what it was asked. */
enum OutboxError:
  /** The outbox is closed (the node is stopping): nothing is appended or read. */
  case Closed

  /** A read from below the oldest seq retained (`-32050 gap`). */
  case Gap(oldestSeq: Long)

  /** A live reader fell behind its buffer (`-32051 lagging`); it resumes with `pool_events` from `nextSeq`. */
  case Lagging(nextSeq: Long)

  /** The writer's queue holds `max-pending` events not yet committed: the event is not appended (never `block.*`). */
  case Full

  /** The store failed a read. */
  case Storage(message: String)

/** A page of `pool_events`: the events from `fromSeq`, the seq to ask for next, and the oldest seq retained. */
final case class OutboxPage(events: Vector[StoredEvent], nextSeq: Long, oldestSeq: Long)

/** The outbox's settings (`fukuii.mining.stratum.events`, research R-11).
  *
  * @param groupWindow
  *   an event waits at most this long for others to be committed with it
  * @param maxBatch
  *   at most this many events in one commit; a full batch is committed at once
  * @param pruneEvery
  *   how often retention is applied; it is applied at once where the events held pass `retentionCount` × 1.1
  * @param maxPending
  *   events appended and not yet committed past which a share or session event is refused ([[OutboxError.Full]]); a
  *   `block.*` event is never refused; the refused ones are told by an `events.dropped`
  * @param minKept
  *   the most recent events never pruned, up to `retentionCount`: a clock jump cannot empty the log
  */
final case class OutboxSettings(
    retentionCount: Long,
    retentionAge: FiniteDuration,
    groupWindow: FiniteDuration = 50.millis,
    maxBatch: Int = 1000,
    pruneEvery: FiniteDuration = 60.seconds,
    maxPending: Int = 100000,
    retryBackoff: FiniteDuration = 100.millis,
    maxRetryBackoff: FiniteDuration = 5.seconds,
    minKept: Int = 1000
)

/** The clock of the outbox: `millis` stamps an event's `ts` and judges its age; `nanos` times the group commit. */
trait OutboxClock:
  def millis(): Long
  def nanos(): Long

object OutboxClock:
  val System: OutboxClock = new OutboxClock:
    def millis(): Long = java.lang.System.currentTimeMillis()
    def nanos(): Long = java.lang.System.nanoTime()

/** The durable, ordered stream of mining events (spec 031 S7, FR-022; research R-11; vault's design of 2026-12-10).
  *
  * '''Store.''' Its own RocksDB instance at `<datadir>/pool-events` (never the chain DB: pool load must not touch chain
  * storage), with three column families of its own ([[EventOutbox.Events]], [[EventOutbox.Meta]],
  * [[EventOutbox.Found]]):
  *   - `e`: key the 8-byte big-endian seq; value the 8-byte `ts`, then the UTF-8 envelope JSON (the bytes every reader
  *     is served);
  *   - `m`: `next` (the seq the next event gets), `oldest` (the oldest retained), `nodeId`, `chainId`, `v`;
  *   - `f`: the found blocks the [[com.chipprbots.ethereum.stratum.FoundBlockTracker]] follows, key height ‖ hash,
  *     written in the batch of the `block.*` event that changes them, so a restart resumes the tracking.
  *
  * '''One writer.''' Seqs are given only by the writer (its own thread, `stratum-events-writer`), at commit. One batch
  * holds events [next, next + n), `m:next = next + n` and any `f` change, in one `updateSync` (an fsync): a seq is
  * never used twice, even across a power loss. Only after the write returns are `next`, then the committed head read by
  * readers, advanced; then the events are published, in seq order, from the writer. A write that fails advances nothing
  * and publishes nothing; the same events are tried again, with the same seqs, after a backoff, each failure logged at
  * ERROR.
  *
  * '''Group commit.''' A batch is committed when it holds `maxBatch` events, when its first has waited `groupWindow`,
  * or at once when it holds a `block.found` or `block.status`. A crash loses at most `groupWindow` of share and session
  * events, none of them ever served; a durable event's future completes only once it is committed.
  *
  * '''Reads.''' [[read]] pages `[fromSeq, head)` with `scanRangeLimit` (no iterator outlives a call). The oldest seq is
  * checked before and after each page: a prune that moved it past `fromSeq` while the page was read is a gap, never a
  * silent skip.
  *
  * '''Retention.''' Every `pruneEvery`, or at once past `retentionCount` × 1.1 events, the writer moves `m:oldest` up
  * to the later of `head - retentionCount` and the first event younger than `retentionAge` (a forward scan of the `ts`
  * prefixes), with an `updateSync`, and only then deletes `[old oldest, new oldest)` with one `deleteRange`. A crash
  * between the two leaves events below `m:oldest`, which the next open deletes.
  *
  * '''Close.''' [[close]] drains the writer (a last synced commit of what was appended), then closes the store, once.
  * An append after it is [[OutboxError.Closed]]; nothing throws into the caller.
  *
  * It takes no lock of the chain DB, and is written against the `DataSource` contract, so the tests run it over an
  * in-memory store and a failing one.
  */
final class EventOutbox private (
    store: DataSource,
    val nodeId: String,
    val chainId: BigInt,
    settings: OutboxSettings,
    clock: OutboxClock,
    val publisher: PoolEventsPublisher,
    startNext: Long,
    startOldest: Long,
    val foundAtOpen: Vector[(Array[Byte], Array[Byte])]
):
  import EventOutbox.*

  private val log = LoggerFactory.getLogger(classOf[EventOutbox])

  // written by the writer only; read by readers through the volatiles below
  private var next: Long = startNext
  private val committedHead = new AtomicLong(startNext)
  private val oldest = new AtomicLong(startOldest)

  private val inbox = new LinkedBlockingQueue[Item]()
  // events appended, not yet committed, that may be refused at the bound (share and session events)
  private val pendingRefusable = new AtomicInteger(0)
  // the writer's own: appended items in order, not yet committed
  private val pending = mutable.ArrayBuffer.empty[Item]
  private var retryAt: Long = Long.MinValue
  private var backoff: FiniteDuration = settings.retryBackoff
  private var nextPruneAt: Long = clock.nanos() + settings.pruneEvery.toNanos
  // the count-triggered prune waits for this after a prune that failed, so one that keeps failing logs once a pruneEvery
  private var countPruneNotBefore: Long = Long.MinValue
  // where a prune's range delete failed after its m:oldest write: deleted again at the next prune
  private var undeletedFrom: Option[Long] = None

  // share and session events refused at max-pending since the last events.dropped: (count, first ts, last ts)
  private val dropLock = new Object
  private var dropCount: Long = 0L
  private var dropFrom: Long = 0L
  private var dropTo: Long = 0L
  private val droppedTotal = new AtomicLong(0L)

  // appends refused from here: set by close, or by the writer's fatal end
  private val closed = new AtomicBoolean(false)
  private val closing = new AtomicBoolean(false)
  private val drained = new AtomicBoolean(false)
  private val halted = new AtomicBoolean(false)
  @volatile private var failure: Option[String] = None
  @volatile private var thread: Option[Thread] = None

  /** The seq the next event committed gets: every seq below it is committed (`nextSeq`). */
  def nextSeq: Long = committedHead.get()

  /** The oldest seq retained (`oldestSeq`). */
  def oldestSeq: Long = oldest.get()

  def isClosed: Boolean = closed.get()

  /** False once the writer has stopped on a fatal error: nothing more is committed (`pool_status`' `outbox.healthy`).
    */
  def healthy: Boolean = failure.isEmpty

  /** Share and session events refused at `max-pending` since the outbox opened (`pool_status`' `outbox.dropped`). */
  def dropped: Long = droppedTotal.get()

  /** Appends a share or session event, to be group-committed. Never blocks; never throws. One refused at `max-pending`
    * is counted, and told to consumers by the next commit's `events.dropped`.
    *
    * Right means taken, not committed. An append that races the close may be put after the writer's last drain and
    * failed by it before the check here sees it: it returns Right and is lost. That is the close's own loss window, as
    * a crash loses up to `groupWindow`: never served, so no consumer sees a gap.
    */
  def append(body: PoolEventBody): Either[OutboxError, Unit] =
    if body.durable then
      appendDurable(body): Unit
      Right(())
    else if closed.get() then Left(OutboxError.Closed)
    else if pendingRefusable.incrementAndGet() > settings.maxPending then
      pendingRefusable.decrementAndGet()
      droppedOne(clock.millis())
      Left(OutboxError.Full)
    else
      val item = new Item(body, clock.millis(), clock.nanos(), None, Nil, refusable = true)
      inbox.put(item)
      afterPut()
      // a close between the check and the put: the writer's last drain has it, or it is taken back here (B-804)
      if closed.get() && inbox.remove(item) then
        pendingRefusable.decrementAndGet()
        Left(OutboxError.Closed)
      else Right(())

  /** Appends a `block.found` or `block.status` with the `f` changes that go with it, committed at once, on its own
    * fsync; the future completes with its seq once it is committed, or with the reason it never will be. It always
    * completes.
    */
  def appendDurable(body: PoolEventBody, found: Seq[FoundChange] = Nil): Future[Either[OutboxError, Long]] =
    if closed.get() then Future.successful(Left(OutboxError.Closed))
    else
      val done = Promise[Either[OutboxError, Long]]()
      val item = new Item(body, clock.millis(), clock.nanos(), Some(done), found, refusable = false)
      inbox.put(item)
      afterPut()
      // a close between the check and the put: the writer's last drain commits or fails it, or it is taken back here
      // and failed (B-804); either way the future completes
      if closed.get() && inbox.remove(item) then done.trySuccess(Left(OutboxError.Closed))
      done.future

  // a test's seam: runs between an append's put and its re-check of closed (B-804)
  private[events] var afterPut: () => Unit = () => ()

  private def droppedOne(ts: Long): Unit =
    dropLock.synchronized {
      if dropCount == 0L then dropFrom = ts
      dropCount += 1
      dropTo = ts
    }
    droppedTotal.incrementAndGet()
    StratumMetrics.eventDropped()

  // the drops since the last events.dropped, as one, reset
  private def takeDropped(): Option[PoolEventBody.EventsDropped] =
    dropLock.synchronized {
      Option.when(dropCount > 0L) {
        val body = PoolEventBody.EventsDropped(dropCount, dropFrom, dropTo)
        dropCount = 0L
        body
      }
    }

  /** `pool_events`: up to `limit` events from `fromSeq` (inclusive). Seqs are contiguous: a page that does not start at
    * `fromSeq`, skips a seq, or is empty below the head is the store's fault ([[OutboxError.Storage]]), never a silent
    * jump.
    */
  def read(asked: Long, limit: Int): Either[OutboxError, OutboxPage] =
    if closed.get() then Left(OutboxError.Closed)
    else
      val before = oldest.get()
      // seqs start at FirstSeq: below it, and below an oldest nothing was ever pruned from, is "from the beginning".
      // isGap's "never pruned" is oldest == FirstSeq, so this holds only while the first seq is FirstSeq (1): open
      // writes m:next and m:oldest as FirstSeq for a new store, and a store's oldest is never below it
      val fromSeq = if isGap(asked, before) then asked else asked.max(before)
      if isGap(fromSeq, before) then gap(before)
      else
        val head = committedHead.get()
        val want = (head - fromSeq).min(limit.max(1).toLong).max(0L)
        val scanned =
          if fromSeq >= head then Right(Vector.empty)
          else
            guarded(
              store
                .scanRangeLimit(Events, seqKey(fromSeq), seqKey(head), limit.max(1))
                .map((k, v) => decodeStored(k, v))
                .toVector
            )
        scanned.flatMap { events =>
          // a prune may have moved the oldest past fromSeq and deleted what this page would have read: a gap, never a
          // page that starts later than asked
          val after = oldest.get()
          if fromSeq < after then gap(after)
          else if events.size.toLong != want || events.iterator.zipWithIndex.exists((e, i) => e.seq != fromSeq + i)
          then
            Left(
              OutboxError.Storage(
                s"the store's page from seq $fromSeq holds ${events.size} events of $want, " +
                  s"seqs ${events.headOption.map(_.seq).getOrElse("-")} to ${events.lastOption.map(_.seq).getOrElse("-")}"
              )
            )
          else
            val nextSeq = if events.nonEmpty then events.last.seq + 1 else fromSeq.max(head)
            Right(OutboxPage(events, nextSeq, after))
        }

  /** Whether `fromSeq` asks for events that were pruned: below the oldest retained, once something has been pruned.
    * Below the first seq of a log never pruned is no gap: nothing was ever lost there.
    */
  def isGap(fromSeq: Long, oldestSeq: Long = oldest.get()): Boolean = fromSeq < oldestSeq && oldestSeq > FirstSeq

  /** A stream from `fromSeq` (replayed from the store, then live) or, without it, live only: see [[Subscription]]. */
  def subscribe(fromSeq: Option[Long], buffer: Int): Subscription =
    val subscription = new Subscription(this, fromSeq, buffer)
    publisher.add(subscription.listener)
    // read only once the listener is registered: every event published after this read reaches it
    subscription.start(committedHead.get())
    StratumMetrics.eventSubscribers(publisher.count)
    subscription

  private[events] def resubscribe(subscription: Subscription): Unit =
    publisher.add(subscription.listener)
    StratumMetrics.eventSubscribers(publisher.count)

  private[events] def unsubscribe(subscription: Subscription): Unit =
    publisher.remove(subscription.listener)
    StratumMetrics.eventSubscribers(publisher.count)

  private def gap(oldestSeq: Long): Either[OutboxError, Nothing] =
    StratumMetrics.eventGap()
    Left(OutboxError.Gap(oldestSeq))

  private def guarded[A](read: => A): Either[OutboxError, A] =
    try Right(read)
    catch
      case _: RocksDbDataSourceClosedException => Left(OutboxError.Closed)
      case NonFatal(e)                         => Left(OutboxError.Storage(String.valueOf(e.getMessage)))

  // ── the writer ─────────────────────────────────────────────────────────────

  /** Starts the writer's thread. */
  private[events] def startWriter(): Unit =
    val t = new Thread(() => runWriter(), "stratum-events-writer")
    t.setDaemon(true)
    thread = Some(t)
    StratumMetrics.eventsWriterUp(true)
    t.start()

  // the writer's loop; at the close it does the last drain itself, so no other thread touches its state (vault H2)
  private def runWriter(): Unit =
    try
      while !closed.get() && !halted.get() do
        pump()
        val now = clock.nanos()
        val until = pending.headOption match
          case Some(_) if retryAt > now => retryAt
          case Some(first)              => first.atNanos + settings.groupWindow.toNanos
          case None                     => nextPruneAt.min(now + IdleWait.toNanos)
        val item = inbox.poll((until - now).max(0L), TimeUnit.NANOSECONDS)
        if item != null && (item ne Wake) then pending += item
      if !halted.get() then finalDrain()
    catch
      case _: InterruptedException => ()
      case fatal: Throwable        => died(fatal)

  /** The writer stopped on `fatal` (vault M1): appends are refused from here, and every future waiting on a commit, and
    * every stream, is told the outbox is closed. The store stays open for [[close]] to close.
    */
  private def died(fatal: Throwable): Unit =
    // unhealthy before closed: a reader that sees it closed already sees why (failed, not stopping)
    failure = Some(s"${fatal.getClass.getSimpleName}: ${fatal.getMessage}")
    StratumMetrics.eventsWriterUp(false)
    closed.set(true)
    try
      log.error("The stratum event writer stopped: no more events are committed until the node restarts", fatal)
      failAll(pending, OutboxError.Closed)
      pending.clear()
      failInbox()
      publisher.closeAll()
      StratumMetrics.eventSubscribers(0)
    catch case _: Throwable => ()
    fatal match
      case NonFatal(_) => ()
      case _           => throw fatal

  /** One turn of the writer: takes what was appended, commits each batch that is due, and prunes where due. The
    * writer's thread runs it; a test calls it with its own clock instead.
    */
  private[events] def pump(): Unit =
    drainInbox()
    queueDropped()
    var progress = true
    while progress && pending.nonEmpty do
      val now = clock.nanos()
      val take = pending.size.min(settings.maxBatch)
      val due = pending.size >= settings.maxBatch ||
        pending.iterator.take(take).exists(_.body.durable) ||
        now - pending.head.atNanos >= settings.groupWindow.toNanos
      progress = due && now >= retryAt && commit(pending.take(take).toVector)
      if progress then pending.remove(0, take)
    val now = clock.nanos()
    if pending.isEmpty || retryAt <= now then
      val overCount = committedHead.get() - oldest.get() > settings.retentionCount + settings.retentionCount / 10
      if now >= nextPruneAt || (overCount && now >= countPruneNotBefore) then
        nextPruneAt = now + settings.pruneEvery.toNanos
        countPruneNotBefore = if prune() then Long.MinValue else now + settings.pruneEvery.toNanos

  // the drops since the last turn, into the events.dropped not yet committed where there is one (a store that keeps
  // failing would otherwise queue one a turn), else a new one at the end
  private def queueDropped(): Unit =
    takeDropped().foreach { body =>
      pending.indexWhere(_.body.isInstanceOf[PoolEventBody.EventsDropped]) match
        case -1 => pending += new Item(body, clock.millis(), clock.nanos(), None, Nil, refusable = false)
        case at =>
          val held = pending(at)
          val merged = held.body match
            case PoolEventBody.EventsDropped(count, fromTs, toTs) =>
              PoolEventBody.EventsDropped(count + body.count, fromTs.min(body.fromTs), toTs.max(body.toTs))
            case _ => body
          pending.update(at, new Item(merged, held.ts, held.atNanos, None, Nil, refusable = false))
    }

  private def drainInbox(): Unit =
    val taken = new java.util.ArrayList[Item]()
    inbox.drainTo(taken)
    taken.forEach(item => if item ne Wake then pending += item)

  // what is in the inbox, failed: nothing will commit it
  private def failInbox(): Unit =
    val left = new java.util.ArrayList[Item]()
    inbox.drainTo(left)
    left.forEach { item =>
      if item ne Wake then
        item.durable.foreach(_.trySuccess(Left(OutboxError.Closed)))
        if item.refusable then pendingRefusable.decrementAndGet(): Unit
    }

  /** One batch: [next, next + n), m:next and the f changes, in one synced write. Only the write is in the try: once it
    * has returned, the events are committed under these seqs, and nothing after it (the counters, the metrics, the
    * listeners, the futures) can have them written again under others (vault H1).
    */
  private def commit(batch: Vector[Item]): Boolean =
    val first = next
    val stored = batch.zipWithIndex.map { (item, i) =>
      val seq = first + i
      StoredEvent(seq, item.ts, PoolEventCodec.render(PoolEvent(seq, nodeId, chainId, item.ts, item.body)))
    }
    val events = stored.map(e => seqKey(e.seq) -> storedValue(e))
    val foundChanges = batch.flatMap(_.found)
    val updates = Seq(
      DataSourceUpdateOptimized(Events, Nil, events),
      DataSourceUpdateOptimized(Meta, Nil, Seq(MetaNext -> longBytes(first + batch.size)))
    ) ++ Option.when(foundChanges.nonEmpty)(
      DataSourceUpdateOptimized(
        Found,
        foundChanges.collect { case FoundChange.Remove(key) => key },
        foundChanges.collect { case FoundChange.Put(key, value) => key -> value }
      )
    )
    val started = clock.nanos()
    val write =
      try
        store.updateSync(updates)
        Write.Done
      catch
        case _: RocksDbDataSourceClosedException => Write.StoreClosed
        case NonFatal(e)                         =>
          // nothing advanced, nothing published: the same events, with the same seqs, are tried again
          log.error(
            s"The stratum event store refused a commit of ${batch.size} events from seq $first; trying again in $backoff",
            e
          )
          Write.Refused
    write match
      case Write.Done =>
        next = first + batch.size
        committedHead.set(next)
        backoff = settings.retryBackoff
        retryAt = Long.MinValue
        batch.foreach(item => if item.refusable then pendingRefusable.decrementAndGet(): Unit)
        afterCommit("the metrics") {
          StratumMetrics.eventsCommitted(batch.map(_.body.kind), clock.nanos() - started, next, oldest.get())
        }
        stored.foreach(e => afterCommit(s"the publish of seq ${e.seq}")(publisher.publish(e)))
        batch.iterator.zip(stored.iterator).foreach((item, e) => item.durable.foreach(_.trySuccess(Right(e.seq))))
        true
      case Write.StoreClosed =>
        log.error(s"The stratum event store is closed: ${batch.size} events from seq $first not committed")
        failAll(batch, OutboxError.Closed)
        batch.foreach(item => if item.refusable then pendingRefusable.decrementAndGet(): Unit)
        true
      case Write.Refused =>
        afterCommit("the failure's metric")(StratumMetrics.eventCommitFailed())
        retryAt = clock.nanos() + backoff.toNanos
        backoff = (backoff * 2).min(settings.maxRetryBackoff)
        false

  // a step after the write: its failure is logged, never the batch's
  private def afterCommit(what: String)(step: => Unit): Unit =
    try step
    catch case NonFatal(e) => log.error(s"The stratum event writer: $what failed", e)

  private def failAll(batch: Iterable[Item], error: OutboxError): Unit =
    batch.foreach(_.durable.foreach(_.trySuccess(Left(error))))

  /** Retention: m:oldest first (synced), then one deleteRange below it. The last `min(retentionCount, minKept)` events
    * are always kept, so a clock that jumps forward never empties the log (vault L1). False where it failed.
    */
  private def prune(): Boolean =
    val head = committedHead.get()
    val from = oldest.get()
    // the age scan reads the store too: a failure there is logged like the prune's, never the writer's end
    try
      val floor = (head - settings.retentionCount.min(settings.minKept.toLong)).max(from)
      val byCount = (head - settings.retentionCount).max(from)
      val byAge = firstYoungerThan(clock.millis() - settings.retentionAge.toMillis, byCount, head)
      val newOldest = byCount.max(byAge).min(floor).max(from)
      // a delete that failed after its m:oldest write is done again from where it started, with this one
      val deleteFrom = undeletedFrom.getOrElse(from)
      if newOldest > from then
        store.updateSync(Seq(DataSourceUpdateOptimized(Meta, Nil, Seq(MetaOldest -> longBytes(newOldest)))))
        oldest.set(newOldest)
        StratumMetrics.eventsRange(head, newOldest)
      val upTo = oldest.get()
      if upTo > deleteFrom then
        undeletedFrom = Some(deleteFrom)
        store.deleteRange(Events, seqKey(deleteFrom), seqKey(upTo))
        undeletedFrom = None
        log.debug(s"Stratum events below seq $upTo pruned (were from $deleteFrom)")
      true
    catch
      case _: RocksDbDataSourceClosedException => false
      case NonFatal(e) =>
        log.error("The stratum event store could not prune its retention", e)
        false

  // the first seq in [from, head) whose ts is at or after cutoff; head where every one is older. At most PruneScanPages
  // pages a turn: the rest is pruned at the next turn
  private def firstYoungerThan(cutoff: Long, from: Long, head: Long): Long =
    var cursor = from
    var pages = 0
    var found: Option[Long] = None
    while found.isEmpty && cursor < head && pages < PruneScanPages do
      val page = store.scanRangeLimit(Events, seqKey(cursor), seqKey(head), ReadPage).toVector
      pages += 1
      if page.isEmpty then cursor = head
      else
        page.find((_, v) => ByteBuffer.wrap(v, 0, 8).getLong >= cutoff) match
          case Some((k, _)) => found = Some(ByteBuffer.wrap(k).getLong)
          case None         => cursor = ByteBuffer.wrap(page.last._1).getLong + 1
    found.getOrElse(cursor)

  // the last drain, on the writer's thread (or the caller's where there is no writer): every event appended is
  // committed, in batches; then the futures left are failed, the streams ended and the store closed. Once.
  private def finalDrain(): Unit =
    if drained.compareAndSet(false, true) then
      try
        drainInbox()
        queueDropped()
        while pending.nonEmpty do
          val take = pending.size.min(settings.maxBatch)
          if commit(pending.take(take).toVector) then pending.remove(0, take)
          else
            // the last commit failed: what it held is lost, said loudly
            log.error(s"${pending.size} stratum events were not committed at the close")
            failAll(pending, OutboxError.Closed)
            pending.clear()
      catch case NonFatal(e) => log.error("The stratum event writer could not drain at the close", e)
      finally
        // a fatal error in the drain still closes the store, then reaches the writer's end (died)
        try
          failAll(pending, OutboxError.Closed)
          pending.clear()
          failInbox()
          publisher.closeAll()
          StratumMetrics.eventSubscribers(0)
        finally
          try store.close()
          catch case NonFatal(e) => log.error("The stratum event store did not close cleanly", e)

  /** Stops the outbox: appends are refused from here, the writer commits what was appended and closes the store, and
    * this waits for it. Once: a second call does nothing. Never throws. A writer that does not finish in time is logged
    * at ERROR and left to it: the store is not closed under it, and nothing it holds is touched.
    */
  def close(): Unit =
    if closing.compareAndSet(false, true) then
      closed.set(true)
      thread.filter(_.isAlive) match
        case Some(t) =>
          inbox.offer(Wake): Unit
          t.join(closeWait.toMillis)
          if t.isAlive then
            log.error(
              s"The stratum event writer did not finish its last drain in $closeWait: the store is left open and the " +
                "events it holds may not be committed"
            )
            // the streams end: nothing more reaches them from a writer that is stuck
            publisher.closeAll()
        case None =>
          // no writer (a test pumps), or one that died: the drain and the store's close are done here. Never throws:
          // a fatal error in the drain is logged and leaves the outbox failed (finalDrain closed the store anyway).
          // Intended: in a normal shutdown, until the node detaches it, pool_status then says failed, not stopping,
          // because the last events were not committed
          if !halted.get() then
            try finalDrain()
            catch
              case fatal: Throwable =>
                failure = Some(s"${fatal.getClass.getSimpleName}: ${fatal.getMessage}")
                StratumMetrics.eventsWriterUp(false)
                log.error("The stratum event outbox's last drain stopped on a fatal error", fatal)

  // how long close waits for the writer's last drain
  private[events] var closeWait: FiniteDuration = CloseWait

  /** A test's crash: the writer stops where it is, nothing is drained, and the store is left open (as a killed process
    * leaves it).
    */
  private[events] def halt(): Unit =
    halted.set(true)
    closing.set(true)
    closed.set(true)
    thread.foreach { t =>
      t.interrupt()
      t.join(CloseWait.toMillis)
    }

object EventOutbox:

  /** The column families of the outbox's own instance: its ids, not `Namespaces.scala`'s (`m` is BlockFirstSeen there).
    */
  val Events: IndexedSeq[Byte] = IndexedSeq('e'.toByte)
  val Meta: IndexedSeq[Byte] = IndexedSeq('m'.toByte)
  val Found: IndexedSeq[Byte] = IndexedSeq('f'.toByte)
  val Namespaces: Seq[IndexedSeq[Byte]] = Seq(Events, Meta, Found)

  private val MetaNext = "next".getBytes(StandardCharsets.US_ASCII)
  private val MetaOldest = "oldest".getBytes(StandardCharsets.US_ASCII)
  private val MetaNodeId = "nodeId".getBytes(StandardCharsets.US_ASCII)
  private val MetaChainId = "chainId".getBytes(StandardCharsets.US_ASCII)
  private val MetaVersion = "v".getBytes(StandardCharsets.US_ASCII)

  /** The settings of the outbox's own RocksDB instance at `dir` (vault): small, paranoid, no statistics. Never the
    * node's RocksDbConfig, which allocates the chain DB's block cache and write-buffer manager.
    */
  def storeConfig(dir: java.nio.file.Path): RocksDbConfig =
    new RocksDbConfig:
      override val createIfMissing: Boolean = true
      override val paranoidChecks: Boolean = true
      override val path: String = dir.toAbsolutePath.toString
      override val maxThreads: Int = 1
      override val maxOpenFiles: Int = 64
      override val verifyChecksums: Boolean = true
      override val levelCompaction: Boolean = true
      override val blockSize: Long = 16384
      override val blockCacheSize: Long = 8L * 1024 * 1024
      override val dbWriteBufferSize: Long = 4L * 1024 * 1024
      override val maxTotalWalSize: Long = 32L * 1024 * 1024

  /** The store's own layout version (`m:v`), apart from the contract's `v`. */
  val StoreVersion: Long = 1L

  /** The first seq of a new store. */
  val FirstSeq: Long = 1L

  /** The page `pool_events` and the replay read at most. */
  val ReadPage: Int = 500

  private val PruneScanPages: Int = 100
  private val IdleWait: FiniteDuration = 1.second
  private val CloseWait: FiniteDuration = 10.seconds

  /** A change to the found blocks the tracker follows (`f`), committed in the batch of its `block.*` event. */
  enum FoundChange:
    case Put(key: Array[Byte], value: Array[Byte])
    case Remove(key: Array[Byte])

  // identity equality: an appender takes back its own item, never an equal one (B-804)
  final private class Item(
      val body: PoolEventBody,
      val ts: Long,
      val atNanos: Long,
      val durable: Option[Promise[Either[OutboxError, Long]]],
      val found: Seq[FoundChange],
      val refusable: Boolean
  )

  private enum Write:
    case Done, StoreClosed, Refused

  // wakes the writer for the close
  private val Wake: Item = new Item(PoolEventBody.EventsDropped(0L, 0L, 0L), 0L, 0L, None, Nil, refusable = false)

  def seqKey(seq: Long): Array[Byte] = longBytes(seq)

  private def longBytes(n: Long): Array[Byte] = ByteBuffer.allocate(8).putLong(n).array()

  private def readLong(bytes: Array[Byte]): Long = ByteBuffer.wrap(bytes).getLong

  private def storedValue(e: StoredEvent): Array[Byte] =
    val json = e.json.getBytes(StandardCharsets.UTF_8)
    ByteBuffer.allocate(8 + json.length).putLong(e.ts).put(json).array()

  private def decodeStored(key: Array[Byte], value: Array[Byte]): StoredEvent =
    StoredEvent(
      readLong(key),
      ByteBuffer.wrap(value, 0, 8).getLong,
      new String(value, 8, value.length - 8, StandardCharsets.UTF_8)
    )

  /** Opens the outbox over `store` (its own instance, opened with [[Namespaces]]) for the node `nodeId` on `chainId`,
    * and starts its writer where `startWriter` (a test pumps it itself). Left, naming why, where the store is not this
    * node's or this chain's, or is damaged; the caller then closes `store` and refuses the start.
    */
  def open(
      store: DataSource,
      nodeId: String,
      chainId: BigInt,
      settings: OutboxSettings,
      clock: OutboxClock = OutboxClock.System,
      publisher: PoolEventsPublisher = new PoolEventsPublisher,
      startWriter: Boolean = true
  ): Either[String, EventOutbox] =
    def meta(key: Array[Byte]): Option[Array[Byte]] = store.getOptimized(Meta, key)
    def text(key: Array[Byte]): Option[String] = meta(key).map(new String(_, StandardCharsets.UTF_8))
    val anyEvent = store.scanRangeLimit(Events, seqKey(0L), Array.fill[Byte](9)(-1), 1).hasNext
    val opened: Either[String, (Long, Long)] = meta(MetaNext) match
      case None if anyEvent =>
        Left("the stratum event store holds events and no m:next: it is damaged; move it aside to start a new one")
      case None =>
        store.updateSync(
          Seq(
            DataSourceUpdateOptimized(
              Meta,
              Nil,
              Seq(
                MetaVersion -> longBytes(StoreVersion),
                MetaNodeId -> nodeId.getBytes(StandardCharsets.UTF_8),
                MetaChainId -> chainId.toString.getBytes(StandardCharsets.UTF_8),
                MetaNext -> longBytes(FirstSeq),
                MetaOldest -> longBytes(FirstSeq)
              )
            )
          )
        )
        Right((FirstSeq, FirstSeq))
      case Some(nextBytes) =>
        val version = meta(MetaVersion).map(readLong)
        if !version.contains(StoreVersion) then
          Left(s"the stratum event store's layout version is ${version.getOrElse("missing")}, not $StoreVersion")
        else if !text(MetaNodeId).contains(nodeId) then
          Left(
            s"the stratum event store belongs to node ${text(MetaNodeId).getOrElse("(none)")}, not this node " +
              s"($nodeId): a consumer would read two nodes' events under one id. Move <datadir>/pool-events aside to " +
              "start a new store"
          )
        else if !text(MetaChainId).contains(chainId.toString) then
          Left(s"the stratum event store is chain ${text(MetaChainId).getOrElse("(none)")}'s, not chain $chainId's")
        else
          val next = readLong(nextBytes)
          val oldest = meta(MetaOldest).map(readLong).getOrElse(FirstSeq).min(next)
          // a prune cut short between its m:oldest write and its deleteRange: finish it
          store.deleteRange(Events, seqKey(0L), seqKey(oldest))
          Right((next, oldest))
    opened.map { (next, oldest) =>
      val found = store.scanRange(Found, Array.emptyByteArray, Array.fill[Byte](41)(-1)).toVector
      val outbox = new EventOutbox(store, nodeId, chainId, settings, clock, publisher, next, oldest, found)
      StratumMetrics.eventsRange(next, oldest)
      if startWriter then outbox.startWriter()
      outbox
    }

/** A `pool_subscribe("events", { fromSeq? })` stream (spec 031 `contracts/events-v1.md`; vault's replay-to-live
  * switch):
  *   1. the listener is registered with the publisher, into a bounded buffer of its own ([[EventOutbox.subscribe]]);
  *   1. the committed head is read;
  *   1. with `fromSeq`, `[fromSeq, head)` is replayed from the store, a page at a time, as the reader asks;
  *   1. then the buffer is drained, any seq below the last sent skipped, and the stream is live.
  *
  * Every event committed at or after `fromSeq` is delivered once, in seq order: an event published after the
  * registration is in the buffer, and one published before it is below the head and replayed. A buffer that fills (the
  * reader is slower than the events) ends the stream with [[OutboxError.Lagging]] after the events it holds; a prune
  * past the replay's cursor ends it with [[OutboxError.Gap]]. Neither ever skips an event silently.
  */
final class Subscription private[events] (outbox: EventOutbox, fromSeq: Option[Long], bufferSize: Int):

  /** False once the outbox's writer stopped on a fatal error: a stream it ended was failed, not stopped. */
  def outboxHealthy: Boolean = outbox.healthy

  private val buffer = new java.util.ArrayDeque[StoredEvent]()
  private var overflowed = false
  // the buffer overflowed while the reader was still catching up: it reads the store again from where it is, never
  // Lagging (conduit M1)
  private var overflowedCatchingUp = false
  private var ended = false
  // cancelled by its reader: nothing more is delivered, not even what was read ahead
  @volatile private var cancelled = false
  private var waiting: Option[Promise[Unit]] = None
  // the reader's state: the replay's cursor and end, and the seq below which nothing is delivered again
  private var replayFrom: Long = 0L
  private var replayEnd: Long = 0L
  private var replay = Vector.empty[StoredEvent]
  private var sentUpTo: Long = 0L
  // a test's seam: runs between the decision to listen again and the listening
  private[events] var beforeResubscribe: () => Unit = () => ()

  private[events] val listener: PoolEventsPublisher.Listener = new PoolEventsPublisher.Listener:
    def onEvent(event: StoredEvent): Unit = Subscription.this.synchronized {
      if !overflowed && !ended then
        if buffer.size >= bufferSize then
          overflowed = true
          overflowedCatchingUp = replay.nonEmpty || replayFrom < replayEnd
          // a live reader is given what the buffer holds, then lagging; one catching up reads it from the store again
          if overflowedCatchingUp then buffer.clear()
          outbox.unsubscribe(Subscription.this)
        else buffer.addLast(event)
        wake()
    }
    def onClose(): Unit = Subscription.this.synchronized {
      ended = true
      wake()
    }

  private[events] def start(head: Long): Unit = synchronized {
    fromSeq match
      case Some(from) =>
        replayFrom = from
        replayEnd = head
        sentUpTo = from
      case None =>
        replayFrom = head
        replayEnd = head
        sentUpTo = 0L
  }

  /** The next event, an error that ends the stream, or None where none is ready yet. Reads the store while replaying:
    * call it off any actor or stream thread.
    */
  def poll(): Either[OutboxError, Option[StoredEvent]] =
    if cancelled then Left(OutboxError.Closed)
    else polled()

  private def polled(): Either[OutboxError, Option[StoredEvent]] =
    val (replaying, recatch) = synchronized {
      val drainedReplay = replay.isEmpty && replayFrom >= replayEnd
      (replay.isEmpty && replayFrom < replayEnd, overflowed && overflowedCatchingUp && drainedReplay && !ended)
    }
    if recatch then
      // fell behind before it was live: listen again, then read the store from what was sent up to the head
      synchronized {
        overflowed = false
        overflowedCatchingUp = false
      }
      beforeResubscribe()
      outbox.resubscribe(this)
      // cancelled or ended meanwhile: its end's unsubscribe may have run before this one registered, so let go here
      if synchronized(ended || cancelled) then
        outbox.unsubscribe(this)
        poll()
      else
        val head = outbox.nextSeq
        synchronized {
          replayFrom = sentUpTo
          replayEnd = head
        }
        poll()
    else if replaying then
      outbox.read(replayFrom, EventOutbox.ReadPage) match
        case Left(error) =>
          end()
          Left(error)
        case Right(page) =>
          synchronized {
            replay = page.events.filter(e => e.seq < replayEnd)
            replayFrom = if replay.isEmpty then replayEnd else replay.last.seq + 1
          }
          poll()
    else
      synchronized {
        if replay.nonEmpty then
          val e = replay.head
          replay = replay.tail
          sentUpTo = e.seq + 1
          Right(Some(e))
        else
          // live: the buffer, past what the replay sent
          while !buffer.isEmpty && buffer.peekFirst().seq < sentUpTo do buffer.pollFirst(): Unit
          if !buffer.isEmpty then
            val e = buffer.pollFirst()
            sentUpTo = e.seq + 1
            Right(Some(e))
          else if overflowed then Left(OutboxError.Lagging(sentUpTo.max(replayEnd)))
          else if ended || outbox.isClosed then Left(OutboxError.Closed)
          else Right(None)
      }

  /** The next event, once there is one; `blocking` runs the store reads of the replay. */
  def next()(using blocking: ExecutionContext): Future[Either[OutboxError, StoredEvent]] =
    Future(poll())(using blocking).flatMap {
      case Right(Some(e)) => Future.successful(Right(e))
      case Left(error)    => Future.successful(Left(error))
      case Right(None)    => arrival().flatMap(_ => next())(using ExecutionContext.parasitic)
    }(using ExecutionContext.parasitic)

  /** Ends the stream: the listener is let go, and a reader waiting is told. Idempotent. */
  def cancel(): Unit =
    cancelled = true
    end()

  private def end(): Unit =
    synchronized {
      ended = true
      wake()
    }
    outbox.unsubscribe(this)

  // completes once there is something to poll
  private def arrival(): Future[Unit] = synchronized {
    if !buffer.isEmpty || overflowed || ended || outbox.isClosed then Future.unit
    else
      val p = waiting.getOrElse(Promise[Unit]())
      waiting = Some(p)
      p.future
  }

  private def wake(): Unit =
    waiting.foreach(_.trySuccess(()))
    waiting = None
