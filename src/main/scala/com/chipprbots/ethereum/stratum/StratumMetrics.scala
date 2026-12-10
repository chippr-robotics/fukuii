package com.chipprbots.ethereum.stratum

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
