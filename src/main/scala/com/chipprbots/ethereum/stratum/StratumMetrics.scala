package com.chipprbots.ethereum.stratum

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
  *   - `app_stratum_connections_total{outcome}`: connections `accepted`, `refused_limit`, `refused_ban` (S6) and
  *     `refused_tls` (a failed handshake);
  *   - `app_stratum_job_latency_seconds`: from the JobManager being told of a head to its first job's push being
  *     written to a session authorized before the head (SC-003).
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

  /** The distinct solo coinbases served on the current head, and the cap. */
  def soloCoinbases(used: Int, max: Int): Unit =
    soloUsed.set(used.toLong)
    soloMax.set(max.toLong)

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
  def jobLatency(nanos: Long): Unit = jobLatency.record(nanos.max(0L), TimeUnit.NANOSECONDS)

  /** The job latencies recorded, for tests. */
  def jobLatencyCount: Long = jobLatency.count()
