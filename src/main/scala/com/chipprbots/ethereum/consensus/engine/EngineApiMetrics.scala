package com.chipprbots.ethereum.consensus.engine

import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Timer
import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JValue

import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.metrics.MetricsContainer

/** The last call of one Engine API method that [[EngineApiMetrics]] recorded: when (wall clock, epoch milliseconds) and
  * the status the caller gave it, as it gave it (`VALID`, `SYNCING`, `INVALID`, `ACCEPTED`). Top level, so that
  * building one never starts `EngineApiMetrics`.
  */
final case class EngineCall(atMs: Long, status: String)

/** Prometheus metrics for Engine API interactions. Exposed via /metrics endpoint for Grafana dashboards.
  *
  * Spec 027 slice 5 added what the `--tui` consensus-layer panel reads (E1, E3), beside the series that were here: the
  * time and status of the last call of each method, the ACCEPTED count, and the authentication failures. Every record
  * method runs inside `engine_newPayload` and `engine_forkchoiceUpdated`, after their side effects and before their
  * reply is built, so each does a few atomic writes and nothing else: no lock, no log, no registry call, no allocation
  * but the one small [[EngineCall]], and nothing that can throw.
  */
object EngineApiMetrics extends MetricsContainer:

  private val _newPayloadCount = new AtomicLong(0)
  private val _newPayloadValidCount = new AtomicLong(0)
  private val _newPayloadSyncingCount = new AtomicLong(0)
  private val _newPayloadInvalidCount = new AtomicLong(0)
  private val _forkchoiceUpdatedCount = new AtomicLong(0)
  private val _forkchoiceValidCount = new AtomicLong(0)
  private val _forkchoiceSyncingCount = new AtomicLong(0)
  private val _importPathInvalidReports = new AtomicLong(0)
  private val _latestPayloadBlockNumber = new AtomicLong(0)
  private val _latestPayloadTimestamp = new AtomicLong(0)

  // Slice 5: plain atomics, declared before the gauges that read them. A reference holds the call and its status
  // together, so a reader never sees the time of one call with the status of another; null until the first call.
  private val _lastNewPayload = new AtomicReference[EngineCall](null)
  private val _lastForkchoiceUpdated = new AtomicReference[EngineCall](null)
  private val _newPayloadAcceptedCount = new AtomicLong(0)
  private val _authFailureCount = new AtomicLong(0)

  // Note: Metrics.mkName adds "app_" prefix, so "engine_foo" becomes "app_engine_foo" in Prometheus.
  // The counts that only go up are counters (B-200), exported with `_total`: `app_engine_newpayload_valid_total`, and
  // `app_engine_newpayload_total` for "engine_newpayload_total", whose own `_total` Prometheus does not double. As
  // gauges they were exported without it (`app_engine_newpayload`, prometheus-metrics keeps the suffix for counters),
  // and `rate()` of a gauge reads a reset into every restart.
  val newPayloadTotal: FunctionCounter =
    metrics.functionCounter("engine_newpayload_total", () => _newPayloadCount.get().toDouble)
  val newPayloadValid: FunctionCounter =
    metrics.functionCounter("engine_newpayload_valid", () => _newPayloadValidCount.get().toDouble)
  val newPayloadSyncing: FunctionCounter =
    metrics.functionCounter("engine_newpayload_syncing", () => _newPayloadSyncingCount.get().toDouble)
  val newPayloadInvalid: FunctionCounter =
    metrics.functionCounter("engine_newpayload_invalid", () => _newPayloadInvalidCount.get().toDouble)

  val forkchoiceUpdatedTotal: FunctionCounter =
    metrics.functionCounter("engine_forkchoice_total", () => _forkchoiceUpdatedCount.get().toDouble)
  val forkchoiceValid: FunctionCounter =
    metrics.functionCounter("engine_forkchoice_valid", () => _forkchoiceValidCount.get().toDouble)
  val forkchoiceSyncing: FunctionCounter =
    metrics.functionCounter("engine_forkchoice_syncing", () => _forkchoiceSyncingCount.get().toDouble)

  /** Consensus-invalid verdicts pushed in from the p2p import path via `InvalidChainReporter`.
    *
    * Worth its own series because the diagnosis this channel came out of was exactly a zero here: across 48 hive engine
    * tests the node returned INVALID 0 times in 4,940 status replies while rejecting the chain internally.
    * `engine_newpayload_invalid` could not distinguish "nothing invalid arrived" from "invalidity had nowhere to go".
    * Flat at 0 on a syncing ETH node that is refusing blocks means the channel is unbound or misclassifying.
    */
  val importPathInvalidReports: FunctionCounter =
    metrics.functionCounter("engine_import_path_invalid_reports", () => _importPathInvalidReports.get().toDouble)

  val latestPayloadBlock: Gauge =
    metrics.gauge("engine_latest_payload_block", () => _latestPayloadBlockNumber.get().toDouble)
  val latestPayloadTimestamp: Gauge =
    metrics.gauge("engine_latest_payload_timestamp", () => _latestPayloadTimestamp.get().toDouble)

  /** `engine_newPayload` calls whose answer was ACCEPTED (stored, not executed). Until B-193
    * `engine_newpayload_invalid` counted these too; it now counts INVALID answers alone.
    */
  val newPayloadAccepted: FunctionCounter =
    metrics.functionCounter("engine_newpayload_accepted", () => _newPayloadAcceptedCount.get().toDouble)

  /** Engine API requests answered 401 by the JWT check: one number, with no tag. A tag from the request (the reason
    * carries the token's own `iat`) would make a series for each unauthenticated request.
    */
  val authFailures: FunctionCounter =
    metrics.functionCounter("engine_auth_failures", () => _authFailureCount.get().toDouble)

  /** The last `engine_newPayload` that was recorded, if any. A payload the node already held is answered VALID without
    * a record (`EngineApiService.newPayload`), so it does not move this.
    */
  def lastNewPayload: Option[EngineCall] = Option(_lastNewPayload.get())

  /** The last `engine_forkchoiceUpdated` that was recorded, if any. */
  def lastForkchoiceUpdated: Option[EngineCall] = Option(_lastForkchoiceUpdated.get())

  def recordNewPayload(status: String, blockNumber: Long, timestamp: Long): Unit =
    recordNewPayload(status, blockNumber, timestamp, System.currentTimeMillis())

  /** The same, with the call's time given: what a test uses to stop the clock. */
  private[engine] def recordNewPayload(status: String, blockNumber: Long, timestamp: Long, nowMs: Long): Unit =
    _newPayloadCount.incrementAndGet()
    _latestPayloadBlockNumber.set(blockNumber)
    _latestPayloadTimestamp.set(timestamp)
    // Each status under its own count (B-193: ACCEPTED was counted as INVALID, as was anything unknown). A status
    // that is none of the four moves the total alone.
    status match
      case "VALID"    => _newPayloadValidCount.incrementAndGet()
      case "SYNCING"  => _newPayloadSyncingCount.incrementAndGet()
      case "ACCEPTED" => _newPayloadAcceptedCount.incrementAndGet()
      case "INVALID"  => _newPayloadInvalidCount.incrementAndGet()
      case _          => ()
    _lastNewPayload.set(EngineCall(nowMs, status))

  /** One distinct hole in the state that `newPayload` could not execute over, as `engine_state_hole_total{kind}`: see
    * [[EngineStateHoles]].
    */
  def recordStateHole(kind: String): Unit =
    Counter.builder("engine.state.hole").tag("kind", kind).register(metrics.registry).increment()

  /** A forkchoiceUpdated payload build that failed and was replaced by the empty block (B-902). */
  val PayloadFallbackEmptyKept: String = "empty_kept"

  /** A forkchoiceUpdated payload build that failed, and whose empty block failed too: no payload id was handed out. */
  val PayloadFallbackFailed: String = "failed"

  /** One forkchoiceUpdated build that failed, as `engine_payload_build_fallback_total{outcome}`:
    * [[PayloadFallbackEmptyKept]] or [[PayloadFallbackFailed]] (B-902).
    */
  def recordPayloadBuildFallback(outcome: String): Unit =
    Counter.builder("engine.payload.build.fallback").tag("outcome", outcome).register(metrics.registry).increment()

  /** One `engine_getBlobs` call answered from the pool, as `engine_getblobs_total{version,outcome}` (B-1281):
    * `complete` when every blob asked for was held, `partial` when some were, `missing` when none was. A version-2 call
    * is answered `null` unless it is complete. `syncing` counts the calls answered `null` because the node is syncing.
    */
  def recordGetBlobs(version: Int, wanted: Int, found: Int): Unit =
    countGetBlobs(version, getBlobsOutcome(wanted, found))

  private def getBlobsOutcome(wanted: Int, found: Int): String =
    if found == wanted then "complete" else if found > 0 then "partial" else "missing"

  def recordGetBlobsWhileSyncing(version: Int): Unit = countGetBlobs(version, "syncing")

  /** Whether an entry of an `engine_getBlobs` answer is a blob, with every cell that was asked for (version 4). */
  private def isFound(entry: JValue): Boolean = entry match
    case JObject(fields) =>
      fields.forall {
        case (_, JArray(values)) => !values.contains(JNull)
        case _                   => true
      }
    case _ => false

  /** How long an `engine_getBlobs` answer that is a list took, as `engine_getblobs_duration{version,outcome}` (B-1319),
    * the outcome as [[recordGetBlobs]] has it, since an answer without blobs is quick: from the request's body being
    * read to the answer's being rendered, which for a full block is megabytes of text. Not the time to send it. An
    * error, a `null` and the answer to an empty request are not timed.
    */
  def recordGetBlobsTime(method: String, answer: JsonRpcResponse, nanos: Long): Unit =
    for
      version <- GetBlobsVersions.get(method)
      case JArray(entries) <- answer.result
      if entries.nonEmpty
    do
      Timer
        .builder("engine.getblobs.duration")
        .description("From an engine_getBlobs request being read to its answer, a list, being rendered")
        .tag("version", version)
        .tag("outcome", getBlobsOutcome(entries.size, entries.count(isFound)))
        .serviceLevelObjectives(GetBlobsBuckets*)
        .register(metrics.registry)
        .record(nanos, TimeUnit.NANOSECONDS)

  private val GetBlobsVersions: Map[String, String] = (1 to 4).map(v => s"engine_getBlobsV$v" -> v.toString).toMap

  // the Engine API gives the consensus client's call one second
  private val GetBlobsBuckets: Seq[Duration] = Seq(10, 50, 100, 250, 500, 1000, 2000).map(Duration.ofMillis(_))

  private def countGetBlobs(version: Int, outcome: String): Unit =
    Counter
      .builder("engine.getblobs")
      .tag("version", version.toString)
      .tag("outcome", outcome)
      .register(metrics.registry)
      .increment()

  /** One block reported consensus-invalid by the p2p import path (not by an engine_newPayload call). */
  def recordImportPathInvalidReport(): Unit =
    _importPathInvalidReports.incrementAndGet()
    ()

  /** One request the JWT check answered 401: see [[authFailures]]. */
  def recordAuthFailure(): Unit =
    _authFailureCount.incrementAndGet()
    ()

  def recordForkchoiceUpdated(status: String): Unit =
    recordForkchoiceUpdated(status, System.currentTimeMillis())

  /** The same, with the call's time given: what a test uses to stop the clock. */
  private[engine] def recordForkchoiceUpdated(status: String, nowMs: Long): Unit =
    _forkchoiceUpdatedCount.incrementAndGet()
    status match
      case "VALID"   => _forkchoiceValidCount.incrementAndGet()
      case "SYNCING" => _forkchoiceSyncingCount.incrementAndGet()
      case _         => ()
    _lastForkchoiceUpdated.set(EngineCall(nowMs, status))
