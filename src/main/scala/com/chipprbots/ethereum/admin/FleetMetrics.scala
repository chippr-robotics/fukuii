package com.chipprbots.ethereum.admin

import java.util.concurrent.atomic.AtomicReference

import io.micrometer.core.instrument.Gauge

import com.chipprbots.ethereum.metrics.MetricsContainer
import com.chipprbots.ethereum.metrics.MetricsUtils

/** The health body's figures as Prometheus gauges, tagged `role` and `chain` (spec 023 data-model §3; exported with the
  * `app_` prefix as `app_fleet_head_number`, `app_fleet_finalized_number`, `app_fleet_source_lag` (-1 when unknown),
  * `app_fleet_ready`, `app_fleet_fenced` and `app_fleet_lifecycle_state`).
  *
  * The gauges read the latest snapshot, which `GET /health` and the admin server's own tick replace ([[update]]). The
  * node touches this object once, at start, off any IO fiber (`StdNode.startAdminServer`; protocol TL3), and then calls
  * [[register]].
  */
object FleetMetrics extends MetricsContainer:

  private val latest = new AtomicReference[Option[HealthSnapshot]](None)

  /** The snapshot the gauges read from now on. Cheap and total: one atomic write. */
  def update(snapshot: HealthSnapshot): Unit = latest.set(Some(snapshot))

  /** The snapshot the gauges currently read. */
  def current: Option[HealthSnapshot] = latest.get()

  /** Registers the six gauges for this process's role and chain. Registering again is harmless: the registry returns
    * the meters it has.
    */
  def register(role: String, chain: String): Unit =
    def gauge(name: String, value: HealthSnapshot => Double, unknown: Double): Unit =
      val _ = Gauge
        .builder(
          MetricsUtils.mkNameWithPrefix(metrics.metricsPrefix)(name),
          this,
          (_: FleetMetrics.type) => latest.get().fold(unknown)(value) // meter state: Micrometer's API takes an object
        )
        .tags("role", role, "chain", chain)
        .strongReference(true)
        .register(metrics.registry)
    gauge("fleet.head.number", _.head.fold(-1d)(_.number.toDouble), -1d)
    gauge("fleet.finalized.number", _.finalized.fold(-1d)(_.number.toDouble), -1d)
    gauge("fleet.source.lag", _.sourceLag.fold(-1d)(_.toDouble), -1d)
    gauge("fleet.ready", s => if s.ready then 1d else 0d, 0d)
    gauge("fleet.fenced", s => if s.fenced then 1d else 0d, 0d)
    gauge("fleet.lifecycle.state", _.lifecycle.code.toDouble, 0d)
