package com.chipprbots.ethereum.metrics

import java.util.concurrent.atomic.AtomicReference

import scala.util.Try

import io.micrometer.core.instrument.*
import io.micrometer.core.instrument.binder.logging.LogbackMetrics
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.prometheus.metrics.exporter.httpserver.HTTPServer as PrometheusHTTPServer
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics
import kamon.Kamon

/** @param serverInterface
  *   the address the plaintext Prometheus server binds: loopback unless configured (spec 030 FR-016)
  * @param plaintextServer
  *   false where the endpoint is served over TLS by [[MetricsTlsServer]] instead
  */
case class Metrics(
    metricsPrefix: String,
    registry: MeterRegistry,
    serverPort: Int = 0,
    serverInterface: String = MetricsConfig.DefaultInterface,
    plaintextServer: Boolean = true
):

  private def mkName: String => String = MetricsUtils.mkNameWithPrefix(metricsPrefix)

  private lazy val server: Option[PrometheusHTTPServer] =
    Option.when(plaintextServer)(
      PrometheusHTTPServer.builder().hostname(serverInterface).port(serverPort).buildAndStart()
    )

  private var logbackMetricsBinder: Option[LogbackMetrics] = None

  def start(): Unit =
    val _ = server // We need this to evaluate the lazy val!
    JvmMetrics.builder().register()
    val lm = new LogbackMetrics()
    lm.bindTo(registry)
    logbackMetricsBinder = Some(lm)
    Kamon.init()

  def close(): Unit =
    logbackMetricsBinder.foreach(_.close())
    registry.close()
    server.foreach(_.close())

  /** Returns a [[io.micrometer.core.instrument.Gauge Gauge]].
    * @param computeValue
    *   A function that computes the current gauge value.
    */
  def gauge(name: String, computeValue: () => Double): Gauge =
    Gauge
      // Note Never use `null` as the value for the second parameter.
      //      If you do, you risk getting no metrics out of the gauge.
      //      So we just use a vanilla `this` but any other non-`null`
      //      value would also do.
      .builder(mkName(name), this, (_: Any) => computeValue()) // Any: Micrometer gauge state — library API
      .register(registry)

  /** Returns a [[io.micrometer.core.instrument.FunctionCounter FunctionCounter]]: a counter whose count is read from
    * `computeValue` when scraped, for a count kept elsewhere that only goes up. Prometheus exports it as a counter
    * (with `_total`), so `rate()` and `increase()` may be taken of it; a gauge holding the same count may not (B-200).
    */
  def functionCounter(name: String, computeValue: () => Double): FunctionCounter =
    FunctionCounter
      .builder(mkName(name), this, (_: Any) => computeValue()) // Any: Micrometer counter state — library API
      .register(registry)

  /** Returns a [[io.micrometer.core.instrument.Counter Counter]].
    */
  def counter(name: String): Counter =
    Counter
      .builder(mkName(name))
      .register(registry)

  /** Returns a [[io.micrometer.core.instrument.Timer Timer]].
    */
  def timer(name: String, tags: String*): Timer =
    Timer
      .builder(mkName(name))
      .tags(tags*)
      .register(registry)

  /** Returns a [[io.micrometer.core.instrument.DistributionSummary DistributionSummary]].
    */
  def distribution(name: String): DistributionSummary =
    DistributionSummary
      .builder(mkName(name))
      .register(registry)

object Metrics:

  final val MetricsPrefix = "app"

  /** The instance `configure` built and started, if any: one per process (spec 023 DC-1). */
  private val configured = new AtomicReference[Metrics](null)

  /** The registry of the default instance before any is configured. It is a composite holding a throwaway
    * `SimpleMeterRegistry` (so reads of what was recorded still work), and `configure` adds the exported registry to
    * it. Micrometer registers the meters a composite already holds on a registry added to it, so a holder that was
    * first touched before `configure` (every `MetricsContainer` object built with the storages or the actors, B-427; as
    * B-400 for the allowlist, B-425 for the state layout) records into the exported registry too, with no change to the
    * holder and no cost on its hot path. What was counted before `configure` is not carried over.
    */
  final private val defaultComposite: CompositeMeterRegistry =
    val composite = new CompositeMeterRegistry()
    composite.add(new SimpleMeterRegistry())
    composite

  // Default/fallback instance for backward compatibility
  final private val defaultMetrics = Metrics(MetricsPrefix, defaultComposite)
  private val defaultRef = new AtomicReference[Metrics](defaultMetrics)

  /** Get the default metrics instance (backward compatible with single-instance mode). */
  def get(): Metrics = defaultRef.get()

  /** Runs `body` with `metrics` as the default, then puts the previous default back. For tests of a holder that must
    * follow `configure`, which would otherwise leave its registry installed for the rest of the JVM.
    */
  private[ethereum] def usingDefault[T](metrics: Metrics)(body: => T): T =
    TestDefaultLock.synchronized {
      val previous = defaultRef.getAndSet(metrics)
      try body
      finally defaultRef.set(previous)
    }

  /** Held by the test helpers that swap the default or add to it ([[usingDefault]], [[withDefaultForTest]],
    * [[withRegistryAddedForTest]]), so that two specs running in parallel in one JVM do not install theirs over each
    * other's.
    */
  final private val TestDefaultLock = new Object

  /** Makes `metrics` the default if none was configured before, and has the meters already made on the default registry
    * follow it (B-427, see [[defaultComposite]]). False when another instance is the default.
    */
  private def becomeDefault(metrics: Metrics): Boolean =
    val became = defaultRef.compareAndSet(defaultMetrics, metrics)
    if became then defaultComposite.add(metrics.registry)
    became

  /** The reverse of [[becomeDefault]], for a test that must not leave its registry installed for the rest of the JVM.
    */
  private[ethereum] def unseatDefault(metrics: Metrics): Unit =
    val _ = defaultComposite.remove(metrics.registry)
    val _ = defaultRef.compareAndSet(metrics, defaultMetrics)

  /** Runs `body` with `metrics` as the default as `configure` makes it (the meters already made on the default registry
    * follow it, B-427), then puts the previous default back, under the lock [[usingDefault]] takes; in place of
    * `configure`, which starts servers and binds ports. Throws when another instance is the default.
    */
  private[ethereum] def withDefaultForTest[T](metrics: Metrics)(body: => T): T =
    TestDefaultLock.synchronized {
      if !becomeDefault(metrics) then throw new IllegalStateException("another Metrics instance is the default")
      try body
      finally unseatDefault(metrics)
    }

  /** Runs `body` with `registry` added to the default registry, as `configure` adds the exported one, without making
    * another instance the default: every meter the holders made or make on the default registry is registered on
    * `registry` too, and no holder first touched meanwhile is left holding an instance that goes away after (B-200).
    * Under the lock [[usingDefault]] takes; throws when an instance was configured as the default.
    */
  private[ethereum] def withRegistryAddedForTest[T](registry: MeterRegistry)(body: => T): T =
    TestDefaultLock.synchronized {
      if !(defaultRef.get() eq defaultMetrics) then
        throw new IllegalStateException("another Metrics instance is the default")
      val _ = defaultComposite.add(registry)
      try body
      finally
        val _ = defaultComposite.remove(registry)
    }

  /** Builds and starts the exported registry and makes it the default, so the meters already made on the default
    * registry follow it (B-427, see [[defaultComposite]]). A second call is a no-op: the process has one exporter.
    */
  def configure(config: MetricsConfig): Try[Unit] =
    Try {
      // Checked before anything is built: closing a Metrics that was never started would bind its server (a lazy val)
      // on the port the configured one already holds.
      if config.enabled && configured.get() == null then
        val metrics = new Metrics(
          MetricsPrefix,
          MeterRegistryBuilder.build(MetricsPrefix),
          config.port,
          config.interface,
          !config.tlsEnabled
        )
        if configured.compareAndSet(null, metrics) then
          metrics.start()
          val _ = becomeDefault(metrics)
        else metrics.registry.close() // lost a race to another caller; its server was never built
    }

  /** Closes what [[configure]] started and puts the pre-configure default back, so the next `configure` starts clean.
    * For integration specs that each configure metrics in one JVM.
    */
  private[ethereum] def closeConfigured(): Unit =
    Option(configured.getAndSet(null)).foreach { metrics =>
      unseatDefault(metrics)
      metrics.close()
    }
