package com.chipprbots.ethereum.stratum

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters.*

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer

import com.chipprbots.ethereum.metrics.MetricsContainer

/** The stratum service's metrics (spec 031 `contracts/observability.md`, FR-067). Each slice adds the rows of the
  * capability it ships; S2 (B-771) adds the job and template rows:
  *   - `app_stratum_jobs_total{clean}`: jobs issued;
  *   - `app_stratum_template_build_seconds{kind}`: one build of a (head, coinbase) template, `pool` or `solo` (R-03);
  *   - `app_stratum_solo_coinbases{bound}`: distinct solo coinbases on the current head (`used`) and the cap (`max`).
  *
  * S3 (B-772) adds the server's rows:
  *   - `app_stratum_listener_up{listener}`: 1 while a listener is bound (`interface:port`);
  *   - `app_stratum_sessions{dialect,mode}`: authorized sessions;
  *   - `app_stratum_connections_total{outcome}`: connections `accepted`, `refused_limit`, `refused_ban` (S6),
  *     `refused_drain` (S8) and `refused_tls` (a failed handshake);
  *   - `app_stratum_job_latency_seconds`: from the JobManager being told of a head to its first job's push being
  *     written to a session authorized before the head (SC-003).
  *
  * S4 (B-773) adds share verification:
  *   - `app_stratum_shares_total{outcome,dialect}`: judged submits, `accepted` (blocks and siblings included), `stale`,
  *     `duplicate`, `low_difficulty`, `invalid` and `busy`;
  *   - `app_stratum_share_difficulty_total`: the difficulty credited to accepted shares (each at its job's), whose
  *     `rate()` is the hash rate;
  *   - `app_stratum_verify_seconds{mode}`: one hashimoto, `light` or `full_dag`;
  *   - `app_stratum_verify_queue`: checks waiting for a verification thread;
  *   - `app_stratum_blocks_found_total{result}`: verified blocks, `submitted` to import or `sibling` (one per parent).
  *
  * S6 (B-775) adds the abuse policy and the opt-in per-login series:
  *   - `app_stratum_shares_total{outcome="malformed"}`: an `eth_submitWork` whose params cannot be read;
  *   - `app_stratum_bans{kind}`: bans in force, `ip` or `login`;
  *   - `app_stratum_abuse_actions_total{action}`: `throttle`, `disconnect` and `ban`;
  *   - with `metrics.per-login = true` only: `app_stratum_login_share_difficulty_total{login}` and
  *     `app_stratum_login_shares_total{login,outcome}`, for at most `metrics.max-logins` logins, the rest folded into
  *     `login="other"` ([[PerLoginMetrics]]).
  *
  * S8 (B-777) adds two the dashboards plot:
  *   - `app_stratum_found_block_status{status}`: found blocks the tracker still follows, by status;
  *   - `app_stratum_verify_queue_capacity`: the verification queue's configured size.
  *
  * S8c (B-777, FR-068) adds the managed miners', one series each of `managed-miners`:
  *   - `app_stratum_managed_miner_up{miner}`: 1 while the miner answers its API;
  *   - `app_stratum_managed_miner_hashrate{miner}`: its five-minute hash rate as it reports it, in H/s.
  *
  * B-836 and B-830 add two counters: `app_stratum_verification_timeouts_total` (a submit answered busy because its
  * verification passed `verification.deadline`) and `app_stratum_quiet_resends_total` (a job sent again to a quiet
  * session). B-855 adds `app_stratum_quiet_fresh_jobs_total` (a freshly built job sent to a session still quiet after
  * the re-send).
  *
  * The meters are made on first touch of the object, so a node that never starts the JobManager exposes none of them.
  * The object is touched in `StdNode` before the JobManager starts (TL3), and every record is an atomic write.
  */
object StratumMetrics extends MetricsContainer:

  private def name(suffix: String): String = s"${metrics.metricsPrefix}.stratum.$suffix"

  private def jobs(clean: Boolean): Counter =
    Counter
      .builder(name("jobs"))
      .description("Stratum jobs issued (spec 031)")
      .tag("clean", clean.toString)
      .register(metrics.registry)

  private val cleanJobs: Counter = jobs(clean = true)
  private val recommitJobs: Counter = jobs(clean = false)

  private def buildTimer(kind: String): Timer =
    Timer
      .builder(name("template.build"))
      .description("One build of a stratum block template for a (head, coinbase) (spec 031 R-03)")
      .tag("kind", kind)
      .publishPercentileHistogram()
      .register(metrics.registry)

  private val poolBuild: Timer = buildTimer("pool")
  private val soloBuild: Timer = buildTimer("solo")

  private val soloUsed = new AtomicLong(0L)
  private val soloMax = new AtomicLong(0L)

  private def coinbaseGauge(bound: String, value: AtomicLong): Gauge =
    Gauge
      .builder(name("solo.coinbases"), value, (v: AtomicLong) => v.get().toDouble)
      .description("Distinct solo coinbases served on the current head, and the cap (spec 031 R-03)")
      .tag("bound", bound)
      .register(metrics.registry)

  val soloUsedGauge: Gauge = coinbaseGauge("used", soloUsed)
  val soloMaxGauge: Gauge = coinbaseGauge("max", soloMax)

  /** A job was issued. */
  def jobIssued(clean: Boolean): Unit = if clean then cleanJobs.increment() else recommitJobs.increment()

  /** A template build took `nanos`; `pool` for the pool coinbase's template, else a solo coinbase's. */
  def templateBuilt(pool: Boolean, nanos: Long): Unit =
    (if pool then poolBuild else soloBuild).record(nanos.max(0L), TimeUnit.NANOSECONDS)
    (if pool then Recent.poolBuild else Recent.soloBuild).record(nanos)

  /** The distinct solo coinbases served on the current head, and the cap. */
  def soloCoinbases(used: Int, max: Int): Unit =
    soloUsed.set(used.toLong)
    soloMax.set(max.toLong)

  /** The solo coinbases served on the current head, and the cap (`pool_status`' `soloCoinbases`). */
  def soloCoinbasesNow: (Long, Long) = (soloUsed.get(), soloMax.get())

  // ── S3: the server ──────────────────────────────────────────────────────────

  private val listeners = new ConcurrentHashMap[String, AtomicLong]()

  /** Listener `label` (`interface:port`) is bound (`up`) or not. */
  def listenerUp(label: String, up: Boolean): Unit =
    listeners
      .computeIfAbsent(
        label,
        _ =>
          val holder = new AtomicLong(0L)
          Gauge
            .builder(name("listener.up"), holder, (h: AtomicLong) => h.get().toDouble)
            .description("1 while the stratum listener is bound (spec 031)")
            .tag("listener", label)
            .strongReference(true)
            .register(metrics.registry)
          holder
      )
      .set(if up then 1L else 0L)

  // ── S8c: the managed miners (FR-068) ────────────────────────────────────────

  private val managedMiners = new ConcurrentHashMap[String, (AtomicLong, AtomicReference[Double])]()

  /** Managed miner `miner` (the operator's name for it, from `managed-miners`) answered its last poll (`up`), and its
    * five-minute hash rate in hashes a second (0 while it does not answer). The label set is the configured list.
    */
  def managedMiner(miner: String, up: Boolean, hashrate: Double): Unit =
    val (upHolder, rateHolder) = managedMiners.computeIfAbsent(
      miner,
      _ =>
        val upNow = new AtomicLong(0L)
        val rateNow = new AtomicReference[Double](0.0)
        Gauge
          .builder(name("managed.miner.up"), upNow, (h: AtomicLong) => h.get().toDouble)
          .description("1 while the managed miner answers its API (spec 031 FR-068)")
          .tag("miner", miner)
          .strongReference(true)
          .register(metrics.registry)
        Gauge
          .builder(name("managed.miner.hashrate"), rateNow, (h: AtomicReference[Double]) => h.get())
          .description("The managed miner's five-minute hash rate as it reports it, in H/s (spec 031 FR-068)")
          .tag("miner", miner)
          .strongReference(true)
          .register(metrics.registry)
        (upNow, rateNow)
    )
    upHolder.set(if up then 1L else 0L)
    rateHolder.set(hashrate.max(0.0))

  private val sessionCounts: Map[(String, String), AtomicLong] =
    (for
      dialect <- Seq("ethproxy", "es1")
      mode <- Seq("solo", "pool")
    yield (dialect, mode) -> new AtomicLong(0L)).toMap

  sessionCounts.foreach { case ((dialect, mode), holder) =>
    Gauge
      .builder(name("sessions"), holder, (h: AtomicLong) => h.get().toDouble)
      .description("Authorized stratum sessions (spec 031)")
      .tags("dialect", dialect, "mode", mode)
      .strongReference(true)
      .register(metrics.registry)
  }

  /** An authorized session of `dialect` (`ethproxy`, `es1`) and `mode` (`solo`, `pool`) begins or ends. */
  def sessionAuthorized(dialect: String, mode: String, delta: Int): Unit =
    sessionCounts.get((dialect, mode)).foreach(_.addAndGet(delta.toLong))

  /** The authorized sessions now, for tests. */
  def sessions(dialect: String, mode: String): Long = sessionCounts.get((dialect, mode)).fold(0L)(_.get())

  /** The outcomes of `app_stratum_connections_total`. */
  enum ConnectionOutcome(val label: String):
    case Accepted extends ConnectionOutcome("accepted")
    case RefusedLimit extends ConnectionOutcome("refused_limit")
    case RefusedBan extends ConnectionOutcome("refused_ban")
    case RefusedTls extends ConnectionOutcome("refused_tls")

    /** Refused while the operator holds the service drained (`admin_stratumDrain`, S8). */
    case RefusedDrain extends ConnectionOutcome("refused_drain")

  private val connections: Map[ConnectionOutcome, Counter] =
    ConnectionOutcome.values.toSeq
      .map(outcome =>
        outcome -> Counter
          .builder(name("connections"))
          .description("Stratum connections, by outcome (spec 031)")
          .tag("outcome", outcome.label)
          .register(metrics.registry)
      )
      .toMap

  def connection(outcome: ConnectionOutcome): Unit = connections(outcome).increment()

  /** The connections counted with `outcome`, for tests. */
  def connectionCount(outcome: ConnectionOutcome): Double = connections(outcome).count()

  private val jobLatency: Timer =
    Timer
      .builder(name("job.latency"))
      .description("Head import to the stratum push written to a session (spec 031 SC-003)")
      .publishPercentileHistogram()
      .register(metrics.registry)

  /** A head's first job was written to a session `nanos` after the JobManager was told of the head. */
  def jobLatency(nanos: Long): Unit =
    jobLatency.record(nanos.max(0L), TimeUnit.NANOSECONDS)
    Recent.jobLatency.record(nanos)

  /** The job latencies recorded, for tests. */
  def jobLatencyCount: Long = jobLatency.count()

  // ── S4: share verification ──────────────────────────────────────────────────

  private val shareCounters = new ConcurrentHashMap[(String, String), Counter]()

  private def shareCounter(outcome: String, dialect: String): Counter =
    shareCounters.computeIfAbsent(
      (outcome, dialect),
      _ =>
        Counter
          .builder(name("shares"))
          .description("Judged stratum submits, by outcome and dialect (spec 031)")
          .tags("outcome", outcome, "dialect", dialect)
          .register(metrics.registry)
    )

  private val shareDifficulty: Counter =
    Counter
      .builder(name("share.difficulty"))
      .description("Difficulty credited to accepted stratum shares; its rate is the hash rate (spec 031 R-08)")
      .register(metrics.registry)

  private def blocksFound(result: String): Counter =
    Counter
      .builder(name("blocks.found"))
      .description(
        "Verified stratum blocks: submitted to import, or a sibling on a parent already submitted (spec 031)"
      )
      .tag("result", result)
      .register(metrics.registry)

  private val blocksSubmitted: Counter = blocksFound("submitted")
  private val blocksSibling: Counter = blocksFound("sibling")

  private def verifyTimer(mode: String): Timer =
    Timer
      .builder(name("verify"))
      .description("One stratum share hashimoto (spec 031 R-04)")
      .tag("mode", mode)
      .publishPercentileHistogram()
      .register(metrics.registry)

  private val verifyTimers: Map[String, Timer] = Seq("light", "full_dag").map(m => m -> verifyTimer(m)).toMap

  private val verifyQueueDepth = new AtomicReference[() => Int](() => 0)

  val verifyQueueGauge: Gauge =
    Gauge
      .builder(name("verify.queue"), verifyQueueDepth, (d: AtomicReference[() => Int]) => d.get()().toDouble)
      .description("Stratum checks waiting for a verification thread (spec 031 R-04)")
      .register(metrics.registry)

  private val verifyQueueSize = new AtomicLong(0L)

  /** `stratum_verify_queue_capacity`: the configured `verification-queue`, so a dashboard plots depth against it. */
  val verifyQueueCapacityGauge: Gauge =
    Gauge
      .builder(name("verify.queue.capacity"), verifyQueueSize, (n: AtomicLong) => n.get().toDouble)
      .description("Stratum checks the verification queue holds: its configured size (spec 031 R-04)")
      .register(metrics.registry)

  /** The verification queue holds `size` checks; 0 when stratum stops. */
  def verifyQueueCapacity(size: Int): Unit = verifyQueueSize.set(size.toLong)

  def verifyQueueCapacityNow: Long = verifyQueueSize.get()

  /** The found blocks still followed, by status: read from the tracker when the gauges are scraped. */
  private val foundStatuses = new AtomicReference[() => Map[String, Int]](() => Map.empty)

  /** `stratum_found_block_status{status}`: the found blocks the tracker still follows (not yet settled at
    * `status-final-depth`), by status, `pending`, `canonical`, `uncle` or `orphaned`.
    */
  val foundBlockStatusGauges: Map[String, Gauge] =
    Seq("pending", "canonical", "uncle", "orphaned").map { status =>
      status -> Gauge
        .builder(
          name("found.block.status"),
          foundStatuses,
          (r: AtomicReference[() => Map[String, Int]]) => r.get()().getOrElse(status, 0).toDouble
        )
        .description("Found blocks the stratum service still follows, by status (spec 031 S7)")
        .tag("status", status)
        .register(metrics.registry)
    }.toMap

  /** The found blocks followed, by status, read at each scrape; `() => Map.empty` when the tracker closes. */
  def foundBlockStatus(read: () => Map[String, Int]): Unit = foundStatuses.set(read)

  /** A submit from a session of `dialect` was judged `outcome`; an accepted one is credited `credited`. */
  def share(outcome: SubmitOutcome, dialect: String, credited: BigInt): Unit =
    shareCounter(outcome.label, dialect).increment()
    if outcome.accepted then shareDifficulty.increment(credited.toDouble)
    outcome match
      case SubmitOutcome.Block   => blocksSubmitted.increment()
      case SubmitOutcome.Sibling => blocksSibling.increment()
      case _                     => ()

  /** One hashimoto in `mode` (`light`, `full_dag`) took `nanos`. */
  def verified(mode: String, nanos: Long): Unit =
    verifyTimers.get(mode).foreach(_.record(nanos.max(0L), TimeUnit.NANOSECONDS))
    Recent.verify.record(nanos)

  /** The verification queue's depth, read when the gauge is scraped. */
  def verifyQueue(depth: () => Int): Unit = verifyQueueDepth.set(depth)

  /** The submits counted with `outcome` from `dialect`, for tests. */
  def shareCount(outcome: String, dialect: String): Double = shareCounter(outcome, dialect).count()

  /** The blocks found with `result` (`submitted`, `sibling`), for tests. */
  def blocksFoundCount(result: String): Double =
    if result == "sibling" then blocksSibling.count() else blocksSubmitted.count()

  // ── S6: abuse ───────────────────────────────────────────────────────────────

  private val banCounts = new AtomicReference[String => Int](_ => 0)

  val bansGauges: Seq[Gauge] = Seq("ip", "login").map { kind =>
    Gauge
      .builder(name("bans"), banCounts, (c: AtomicReference[String => Int]) => c.get()(kind).toDouble)
      .description("Stratum bans in force, by kind (spec 031 R-15)")
      .tag("kind", kind)
      .register(metrics.registry)
  }

  /** The bans in force by kind (`ip`, `login`), read when the gauge is scraped. */
  def bans(count: String => Int): Unit = banCounts.set(count)

  private val abuseActions: Map[AbuseAction, Counter] =
    AbuseAction.values.toSeq
      .map(action =>
        action -> Counter
          .builder(name("abuse.actions"))
          .description("Stratum abuse policy actions, by action (spec 031 R-15)")
          .tag("action", action.label)
          .register(metrics.registry)
      )
      .toMap

  /** The abuse policy took `action`. */
  def abuseAction(action: AbuseAction): Unit = abuseActions(action).increment()

  /** The actions counted, for tests. */
  def abuseActionCount(action: AbuseAction): Double = abuseActions(action).count()

  // ── S6: per-login series (opt-in) ───────────────────────────────────────────

  private val loginDifficulty = new ConcurrentHashMap[String, Counter]()
  private val loginShares = new ConcurrentHashMap[(String, String), Counter]()

  /** Credits `difficulty` to `login` (`other` past the cap) under `outcome`: [[PerLoginMetrics]] picks the label. */
  private[stratum] def loginShare(login: String, outcome: SubmitOutcome, difficulty: BigInt): Unit =
    loginShares
      .computeIfAbsent(
        (login, outcome.label),
        _ =>
          Counter
            .builder(name("login.shares"))
            .description("Judged stratum submits per login, opt-in (spec 031 metrics.per-login)")
            .tags("login", login, "outcome", outcome.label)
            .register(metrics.registry)
      )
      .increment()
    if outcome.accepted then
      loginDifficulty
        .computeIfAbsent(
          login,
          _ =>
            Counter
              .builder(name("login.share.difficulty"))
              .description("Difficulty credited to accepted stratum shares per login, opt-in (spec 031)")
              .tag("login", login)
              .register(metrics.registry)
        )
        .increment(difficulty.toDouble)

  /** The submits counted for `login` under `outcome`, for tests. */
  def loginShareCount(login: String, outcome: String): Double =
    Option(loginShares.get((login, outcome))).fold(0.0)(_.count())

  // ── S7: the event outbox ────────────────────────────────────────────────────

  private val eventsNext = new AtomicLong(0L)
  private val eventsOldest = new AtomicLong(0L)
  private val eventSubscriberCount = new AtomicLong(0L)

  val eventsNextGauge: Gauge =
    Gauge
      .builder(name("events.next.seq"), eventsNext, (v: AtomicLong) => v.get().toDouble)
      .description("The seq the next stratum event gets: the outbox's head (spec 031 R-11)")
      .register(metrics.registry)

  val eventsOldestGauge: Gauge =
    Gauge
      .builder(name("events.oldest.seq"), eventsOldest, (v: AtomicLong) => v.get().toDouble)
      .description("The oldest stratum event seq retained: the outbox's tail (spec 031 R-11)")
      .register(metrics.registry)

  // -1: no writer has started (events off, or not yet open), reported as NaN so that `== 0` raises nothing
  private val eventsWriterState = new AtomicLong(-1L)

  val eventsWriterUpGauge: Gauge =
    Gauge
      .builder(
        name("events.writer.up"),
        eventsWriterState,
        (v: AtomicLong) => if v.get() < 0L then Double.NaN else v.get().toDouble
      )
      .description(
        "1 while the stratum event writer runs, 0 once it died or the outbox failed: shares are credited but the " +
          "consumer's feed has stopped (spec 031 B-837)"
      )
      .register(metrics.registry)

  val eventSubscribersGauge: Gauge =
    Gauge
      .builder(name("events.subscribers"), eventSubscriberCount, (v: AtomicLong) => v.get().toDouble)
      .description("Live pool_subscribe event streams (spec 031 R-12)")
      .register(metrics.registry)

  /** The event types of `contracts/events-v1.md`, each with its counter from the start. */
  val EventTypes: Seq[String] =
    Seq("session.opened", "session.closed", "share.accepted", "share.rejected", "block.found", "block.status")

  private val eventsWritten: Map[String, Counter] =
    EventTypes
      .map(kind =>
        kind -> Counter
          .builder(name("events.written"))
          .description("Stratum events committed to the outbox, by type (spec 031 R-11)")
          .tag("type", kind)
          .register(metrics.registry)
      )
      .toMap

  private val eventsCommit: Timer =
    Timer
      .builder(name("events.commit"))
      .description("One group commit of the stratum event outbox, an fsync included (spec 031 R-11)")
      .publishPercentileHistogram()
      .register(metrics.registry)

  private val verificationTimeouts: Counter =
    Counter
      .builder(name("verification.timeouts"))
      .description(
        "Stratum submits answered busy because their verification passed verification.deadline (spec 031, B-836)"
      )
      .register(metrics.registry)

  private val quietResends: Counter =
    Counter
      .builder(name("quiet.resends"))
      .description("Stratum jobs sent again to a session that shared and went quiet (spec 031, B-818, B-830)")
      .register(metrics.registry)

  /** A submit's verification passed its deadline and the session was answered busy. */
  def verificationTimedOut(): Unit = verificationTimeouts.increment()

  /** The submits answered busy for a passed verification deadline, for the tests. */
  def verificationTimeoutCount: Double = verificationTimeouts.count()

  /** The jobs sent again to quiet sessions, for the tests. */
  def quietResendCount: Double = quietResends.count()

  /** A quiet session was sent its latest job again. */
  def quietResent(): Unit = quietResends.increment()

  private val quietFreshJobs: Counter =
    Counter
      .builder(name("quiet.fresh.jobs"))
      .description("Freshly built jobs sent to a session still quiet after its job was sent again (spec 031, B-855)")
      .register(metrics.registry)

  /** The freshly built jobs sent to quiet sessions, for the tests. */
  def quietFreshJobCount: Double = quietFreshJobs.count()

  /** A session still quiet after its job was sent again was sent a freshly built job. */
  def quietFreshJobSent(): Unit = quietFreshJobs.increment()

  private val eventGaps: Counter =
    Counter
      .builder(name("events.gap"))
      .description("Stratum event reads refused with -32050 gap: below the oldest seq retained (spec 031)")
      .register(metrics.registry)

  private val eventsDropped: Counter =
    Counter
      .builder(name("events.dropped"))
      .description("Stratum share and session events not appended: the outbox's writer queue was full (spec 031)")
      .register(metrics.registry)

  private val eventCommitFailures: Counter =
    Counter
      .builder(name("events.commit.failures"))
      .description("Stratum event commits the store refused; the same events are tried again (spec 031 R-11)")
      .register(metrics.registry)

  /** A commit of events of `kinds` took `nanos`; the outbox now holds [oldest, next). */
  def eventsCommitted(kinds: Iterable[String], nanos: Long, next: Long, oldest: Long): Unit =
    kinds.foreach(kind => eventsWritten.get(kind).foreach(_.increment()))
    eventsCommit.record(nanos.max(0L), TimeUnit.NANOSECONDS)
    Recent.eventsCommit.record(nanos)
    eventsRange(next, oldest)

  /** The outbox holds [oldest, next). */
  def eventsRange(next: Long, oldest: Long): Unit =
    eventsNext.set(next)
    eventsOldest.set(oldest)

  /** The event writer started (`up`) or stopped for good (not `up`: it died, or the outbox failed). A stop is final: a
    * writer is not restarted before the node is, so 0 stays 0 (the alert holds until the restart).
    */
  def eventsWriterUp(up: Boolean): Unit =
    if up then eventsWriterState.compareAndSet(-1L, 1L): Unit
    else eventsWriterState.set(0L)

  /** 1 while the writer runs, 0 once it stopped on a failure, -1 where none has started; for tests. */
  def eventsWriterUpNow: Long = eventsWriterState.get()

  def eventSubscribers(count: Int): Unit = eventSubscriberCount.set(count.toLong)

  def eventGap(): Unit = eventGaps.increment()

  def eventDropped(): Unit = eventsDropped.increment()

  def eventCommitFailed(): Unit = eventCommitFailures.increment()

  /** The events of `kind` committed, for tests. */
  def eventsWrittenCount(kind: String): Double = eventsWritten.get(kind).fold(0.0)(_.count())

  // ── S8: what the TUI reads in process ───────────────────────────────────────

  /** The latencies kept in process for the TUI's Mining view (spec 031 S8), beside the exported timers: the TUI takes
    * percentiles over its own window from the difference of two snapshots, and reads no registry (the composite has no
    * child to read in tests). Recording takes no lock.
    */
  object Recent:
    val jobLatency = new com.chipprbots.ethereum.metrics.LatencyHistogram
    val poolBuild = new com.chipprbots.ethereum.metrics.LatencyHistogram
    val soloBuild = new com.chipprbots.ethereum.metrics.LatencyHistogram
    val verify = new com.chipprbots.ethereum.metrics.LatencyHistogram
    val eventsCommit = new com.chipprbots.ethereum.metrics.LatencyHistogram

  private val laggingDisconnects = new java.util.concurrent.atomic.LongAdder

  /** A `pool_subscribe` stream was ended with `-32051 lagging` (S8: the TUI's event alert; kept in process, not
    * exported).
    */
  def eventLagging(): Unit = laggingDisconnects.increment()

  /** The streams ended `lagging` since the node started. */
  def eventsLaggingTotal: Long = laggingDisconnects.sum()

  /** The judged submits since the node started, by outcome, over both dialects. */
  def shareTotals: Map[String, Long] =
    shareCounters.asScala.toSeq.groupMapReduce(_._1._1)(_._2.count().toLong)(_ + _)

  /** The difficulty credited to accepted shares since the node started. */
  def shareDifficultyTotal: Double = shareDifficulty.count()

  /** Each listener (`interface:port`) the server tried, and whether it is bound now. */
  def listenersUp: Map[String, Boolean] = listeners.asScala.toMap.map((k, v) => k -> (v.get() == 1L))

  /** The checks waiting for a verification thread now. */
  def verifyQueueNow: Int = verifyQueueDepth.get()()

  def eventsGapTotal: Long = eventGaps.count().toLong
  def eventsDroppedTotal: Long = eventsDropped.count().toLong
  def eventSubscribersNow: Long = eventSubscriberCount.get()

/** The opt-in per-login series (`metrics.per-login`, `contracts/observability.md`): the first `maxLogins` logins with
  * an accepted share get a label of their own, kept for the life of the node; every other login is `other`. A slot is
  * given only at a first accepted share, so logins that never send a share (anyone may type any address) cannot take
  * the slots of the logins that mine.
  */
final class PerLoginMetrics(enabled: Boolean, maxLogins: Int):
  private val labelled = ConcurrentHashMap.newKeySet[String]()

  /** A submit from `login` judged `outcome` on a job sent at `difficulty`. */
  def judged(login: String, outcome: SubmitOutcome, difficulty: BigInt): Unit =
    if enabled then
      val label =
        if labelled.contains(login) then login
        else if outcome.accepted && labelled.size < maxLogins && labelled.add(login) then
          // a race past the cap by a few is harmless; the cap is a cardinality guard
          login
        else PerLoginMetrics.Other
      StratumMetrics.loginShare(label, outcome, difficulty)

object PerLoginMetrics:
  val Other: String = "other"
  val Off: PerLoginMetrics = new PerLoginMetrics(false, 0)
