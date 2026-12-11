package com.chipprbots.ethereum.stratum

import java.util.concurrent.atomic.AtomicReference

import com.chipprbots.ethereum.stratum.events.EventOutbox
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.protocol.Dialect

/** The running stratum service as the `pool` namespace reads it (spec 031 S7, `contracts/pool-rpc.md`): made with the
  * node where stratum is enabled, its event outbox and found-block tracker attached once they open and detached as they
  * close. Every read is a snapshot; nothing here blocks a session.
  */
final class StratumPool(val config: StratumConfig, val stats: WorkerStats, val abuse: AbusePolicy):
  val shareRate = new ShareRate()
  private val latest = new AtomicReference[Option[Job]](None)
  @volatile private var events: Option[(EventOutbox, FoundBlockTracker)] = None
  @volatile private var serving: Boolean = false

  /** The JobManager issued `job`: the current job of `pool_status`. */
  def jobIssued(job: Job): Unit = latest.set(Some(job))

  def currentJob: Option[Job] = latest.get()

  /** The listeners are bound (true) or stopped (false). */
  def served(on: Boolean): Unit = serving = on

  def isServing: Boolean = serving

  def attach(outbox: EventOutbox, tracker: FoundBlockTracker): Unit = events = Some(outbox -> tracker)

  def detach(): Unit =
    eventsDetached = true
    events = None

  // the outbox was attached and let go: the node is stopping, not yet starting
  @volatile private var eventsDetached = false

  /** Where the outbox is absent, why: [[EventsState.Disabled]] by config, [[EventsState.Starting]] before the node
    * opened it, [[EventsState.Stopping]] once it let it go; [[EventsState.Open]] while attached.
    */
  def eventsState: StratumPool.EventsState =
    if events.isDefined then StratumPool.EventsState.Open
    else if !config.events.enabled then StratumPool.EventsState.Disabled
    else if eventsDetached then StratumPool.EventsState.Stopping
    else StratumPool.EventsState.Starting

  def outbox: Option[EventOutbox] = events.map(_._1)

  def tracker: Option[FoundBlockTracker] = events.map(_._2)

  /** The sessions logged in, over every dialect. */
  def sessions: Long = Dialect.values.iterator.map(d => StratumMetrics.sessions(d.label, "solo")).sum

/** The accepted shares of the last minute, in one-second buckets (`pool_status`' `sharesPerMin`). Thread-safe.
  *
  * @param now
  *   the clock, epoch milliseconds
  */
final class ShareRate(now: () => Long = () => System.currentTimeMillis()):
  private val seconds = new Array[Long](60)
  private val counts = new Array[Long](60)

  def accepted(): Unit = synchronized {
    val second = now() / 1000L
    val i = (second % 60).toInt
    if seconds(i) != second then
      seconds(i) = second
      counts(i) = 0L
    counts(i) += 1
  }

  def perMinute: Long = synchronized {
    val second = now() / 1000L
    (0 until 60).iterator.filter(i => second - seconds(i) < 60).map(counts(_)).sum
  }

/** An [[EventSink]] that also counts the accepted shares into `rate`, whatever `inner` does with them. */
final class CountingEventSink(inner: EventSink, rate: ShareRate) extends EventSink:
  def opened(
      sessionId: String,
      dialect: Dialect,
      login: protocol.EthProxyCodec.Login,
      remote: java.net.InetSocketAddress
  ): Unit = inner.opened(sessionId, dialect, login, remote)

  def closed(sessionId: String, reason: events.CloseReason): Unit = inner.closed(sessionId, reason)

  def judged(
      sessionId: String,
      login: protocol.EthProxyCodec.Login,
      outcome: SubmitOutcome,
      job: Option[Job],
      difficulty: BigInt
  ): Unit =
    if outcome.accepted then rate.accepted()
    inner.judged(sessionId, login, outcome, job, difficulty)

  def found(
      sessionId: String,
      login: protocol.EthProxyCodec.Login,
      job: Job,
      header: com.chipprbots.ethereum.domain.BlockHeader
  ): Unit = inner.found(sessionId, login, job, header)

object StratumPool:

  /** The event outbox's state, as `pool_status` and the `-32052` reasons tell it. */
  enum EventsState:
    case Disabled, Starting, Open, Stopping
