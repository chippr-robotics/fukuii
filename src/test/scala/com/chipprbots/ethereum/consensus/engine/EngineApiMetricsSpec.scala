package com.chipprbots.ethereum.consensus.engine

import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Meter
import org.json4s.JsonAST.*
import org.scalatest.OptionValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*

/** What `EngineApiMetrics` records for the TUI's consensus-layer panel (spec 027 slice 5, E1 and E3) while it keeps
  * every series it already had (beacon, slice 5 pre-flight): the time and the status of the last call of each method,
  * the ACCEPTED payloads apart from the INVALID ones, and the JWT authentication failures.
  *
  * `EngineApiMetrics` is one object for the whole JVM, and the engine specs that run before or after this one record
  * into it. So every assertion here is a difference between two readings, or a value this spec has just written.
  */
class EngineApiMetricsSpec extends AnyFlatSpec with Matchers with OptionValues:

  private val metrics = EngineApiMetrics

  // The counts are counters since B-200 (so `rate()` may be taken of them); the payload block and timestamp are gauges.
  private def read(meter: Meter): Long = meter match
    case c: FunctionCounter => c.count().toLong
    case g: Gauge           => g.value().toLong
    case other              => fail(s"unexpected meter $other")

  /** The ten meters the object registered before slice 5, in their declaration order. */
  private val existing: Seq[Meter] = Seq(
    metrics.newPayloadTotal,
    metrics.newPayloadValid,
    metrics.newPayloadSyncing,
    metrics.newPayloadInvalid,
    metrics.forkchoiceUpdatedTotal,
    metrics.forkchoiceValid,
    metrics.forkchoiceSyncing,
    metrics.importPathInvalidReports,
    metrics.latestPayloadBlock,
    metrics.latestPayloadTimestamp
  )

  /** The meters slice 5 adds. */
  private val added: Seq[Meter] = Seq(metrics.newPayloadAccepted, metrics.authFailures)

  private def names(gauges: Seq[Meter]): Seq[String] = gauges.map(_.getId.getName)

  /** How much `body` moved each of `gauges`. */
  private def deltas(gauges: Meter*)(body: => Unit): Seq[Long] =
    val before = gauges.map(read)
    body
    gauges.map(read).zip(before).map((after, was) => after - was)

  // ---- B-1319: how long the blobs take -------------------------------------------------------------------------------

  "recordGetBlobsTime" should "time the answers that are lists, by version and outcome, and nothing else" taggedAs UnitTest in {
    def times: Map[(String, String), Long] =
      (for
        version <- 1 to 4
        outcome <- Seq("complete", "partial", "missing")
      yield
        val timer = metrics.metrics.registry
          .find("engine.getblobs.duration")
          .tag("version", version.toString)
          .tag("outcome", outcome)
          .timer()
        (version.toString, outcome) -> Option(timer).fold(0L)(_.count())
      ).toMap
    def answer(result: Option[JValue]) = JsonRpcResponse("2.0", result, None, JInt(1))
    def list(entries: JValue*) = answer(Some(JArray(entries.toList)))
    val blob = JObject("blob" -> JString("0x01"), "proofs" -> JArray(List(JString("0x02"))))
    val someCells = JObject("blob_cells" -> JArray(List(JString("0x01"), JNull)), "proofs" -> JArray(Nil))
    val before = times
    def time(method: String, answer: JsonRpcResponse): Unit = metrics.recordGetBlobsTime(method, answer, 5_000_000L)
    time("engine_getBlobsV3", list(blob, blob))
    time("engine_getBlobsV3", list(blob, JNull))
    time("engine_getBlobsV1", list(JNull, JNull))
    time("engine_getBlobsV4", list(blob, someCells))
    time("engine_getBlobsV4", list(someCells))

    time("engine_getBlobsV3", list())
    time("engine_getBlobsV3", answer(Some(JNull)))
    time("engine_getBlobsV2", answer(None))
    time("engine_getBlobsV9", list(blob))
    time("engine_newPayloadV4", list(blob))
    val timed =
      Seq("3" -> "complete", "3" -> "partial", "1" -> "missing", "4" -> "partial", "4" -> "missing")
    times shouldBe timed.foldLeft(before)((all, key) => all.updated(key, all(key) + 1))
  }

  // ---- E1: the last call of each method -----------------------------------------------------------------------------

  "recordNewPayload" should "stamp the last newPayload with the clock it is given and the status as the caller said it" taggedAs (
    UnitTest
  ) in {
    metrics.recordNewPayload("ACCEPTED", 7_412_009L, 1_791_294_816L, nowMs = 5_000L)
    metrics.lastNewPayload shouldBe Some(EngineCall(5_000L, "ACCEPTED"))
  }

  "recordForkchoiceUpdated" should "stamp the last forkchoiceUpdated with the clock it is given and its status" taggedAs (
    UnitTest
  ) in {
    metrics.recordForkchoiceUpdated("SYNCING", nowMs = 6_000L)
    metrics.lastForkchoiceUpdated shouldBe Some(EngineCall(6_000L, "SYNCING"))
  }

  "The last call" should "be kept apart for each method, and apart from the payload's own timestamp" taggedAs (
    UnitTest
  ) in {
    metrics.recordNewPayload("VALID", 100L, 1_700_000_000L, nowMs = 1_000L)
    metrics.recordForkchoiceUpdated("INVALID", nowMs = 2_000L)
    metrics.lastNewPayload shouldBe Some(EngineCall(1_000L, "VALID"))
    metrics.lastForkchoiceUpdated shouldBe Some(EngineCall(2_000L, "INVALID"))
    // The payload's timestamp is a block field, not the call time: it keeps its own gauge.
    read(metrics.latestPayloadTimestamp) shouldBe 1_700_000_000L
    read(metrics.latestPayloadBlock) shouldBe 100L
  }

  it should "be the latest call, whatever the one before it said" taggedAs (UnitTest) in {
    metrics.recordNewPayload("INVALID", 1L, 1L, nowMs = 10L)
    metrics.recordNewPayload("VALID", 2L, 2L, nowMs = 20L)
    metrics.lastNewPayload shouldBe Some(EngineCall(20L, "VALID"))
  }

  it should "come from the system clock when the call is made without one" taggedAs (UnitTest) in {
    val before = System.currentTimeMillis()
    metrics.recordNewPayload("VALID", 3L, 3L)
    metrics.recordForkchoiceUpdated("VALID")
    val after = System.currentTimeMillis()
    metrics.lastNewPayload.map(_.atMs).value should ((be >= before).and(be <= after))
    metrics.lastForkchoiceUpdated.map(_.atMs).value should ((be >= before).and(be <= after))
  }

  it should "take any status without throwing, as the existing counters take any string" taggedAs (UnitTest) in {
    noException should be thrownBy metrics.recordNewPayload(null, 4L, 4L, nowMs = 30L)
    noException should be thrownBy metrics.recordForkchoiceUpdated(null, nowMs = 31L)
    metrics.recordNewPayload("SOMETHING_NEW", 5L, 5L, nowMs = 32L)
    metrics.lastNewPayload shouldBe Some(EngineCall(32L, "SOMETHING_NEW"))
  }

  // ---- the existing series keep their names and their values -----------------------------------------------------

  "The existing meters" should "keep their ten names" taggedAs (UnitTest) in {
    names(existing) shouldBe Seq(
      "app.engine_newpayload_total",
      "app.engine_newpayload_valid",
      "app.engine_newpayload_syncing",
      "app.engine_newpayload_invalid",
      "app.engine_forkchoice_total",
      "app.engine_forkchoice_valid",
      "app.engine_forkchoice_syncing",
      "app.engine_import_path_invalid_reports",
      "app.engine_latest_payload_block",
      "app.engine_latest_payload_timestamp"
    )
  }

  it should "be counters where they count, and gauges only for the payload's block and timestamp (B-200)" taggedAs (
    UnitTest
  ) in {
    val (gauges, counters) = (existing ++ added).partition(_.isInstanceOf[Gauge])
    names(gauges) shouldBe Seq("app.engine_latest_payload_block", "app.engine_latest_payload_timestamp")
    all(counters) shouldBe a[FunctionCounter]
  }

  // B-193: ACCEPTED, and any status the match did not name, was counted as INVALID.
  it should "count a newPayload under its own status: ACCEPTED is not INVALID, and an unknown status is neither" taggedAs (
    UnitTest
  ) in {
    val gauges =
      Seq(metrics.newPayloadTotal, metrics.newPayloadValid, metrics.newPayloadSyncing, metrics.newPayloadInvalid)
    deltas(gauges*)(metrics.recordNewPayload("VALID", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 1L, 0L, 0L)
    deltas(gauges*)(metrics.recordNewPayload("SYNCING", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 0L, 1L, 0L)
    deltas(gauges*)(metrics.recordNewPayload("INVALID", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 0L, 0L, 1L)
    // ACCEPTED moves the total and its own count, which is not one of these four.
    deltas(gauges*)(metrics.recordNewPayload("ACCEPTED", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 0L, 0L, 0L)
    // A status that is none of the four moves the total alone; so does none at all.
    deltas(gauges*)(metrics.recordNewPayload("SOMETHING_NEW", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 0L, 0L, 0L)
    deltas(gauges*)(metrics.recordNewPayload(null, 1L, 1L, nowMs = 1L)) shouldBe Seq(1L, 0L, 0L, 0L)
    deltas(metrics.newPayloadAccepted)(metrics.recordNewPayload("SOMETHING_NEW", 1L, 1L, nowMs = 1L)) shouldBe Seq(0L)
  }

  it should "count a forkchoiceUpdated by its status as they always did" taggedAs (UnitTest) in {
    val gauges = Seq(metrics.forkchoiceUpdatedTotal, metrics.forkchoiceValid, metrics.forkchoiceSyncing)
    deltas(gauges*)(metrics.recordForkchoiceUpdated("VALID", nowMs = 1L)) shouldBe Seq(1L, 1L, 0L)
    deltas(gauges*)(metrics.recordForkchoiceUpdated("SYNCING", nowMs = 1L)) shouldBe Seq(1L, 0L, 1L)
    deltas(gauges*)(metrics.recordForkchoiceUpdated("INVALID", nowMs = 1L)) shouldBe Seq(1L, 0L, 0L)
  }

  it should "move the payload block and timestamp gauges with each newPayload" taggedAs (UnitTest) in {
    metrics.recordNewPayload("VALID", 7_412_011L, 1_791_295_000L, nowMs = 1L)
    (read(metrics.latestPayloadBlock), read(metrics.latestPayloadTimestamp)) shouldBe ((7_412_011L, 1_791_295_000L))
  }

  // ---- the new series --------------------------------------------------------------------------------------------

  "The new meters" should "have names no existing gauge has, and none a Prometheus exporter would rename" taggedAs (
    UnitTest
  ) in {
    names(added) shouldBe Seq("app.engine_newpayload_accepted", "app.engine_auth_failures")
    // The in-memory registry of a unit test cannot say a name clashes in the Prometheus exporter: this can, for the
    // names of this object.
    (names(added).toSet.intersect(names(existing).toSet)) shouldBe empty
    names(existing ++ added).distinct should have size (existing.size + added.size).toLong
    val reserved = Seq("_total", "_count", "_sum", "_bucket", "_created", "_info")
    for name <- names(added); suffix <- reserved do (name should not).endWith(suffix)
  }

  it should "carry no tag: one series each, so request content can never make a new one" taggedAs (UnitTest) in {
    for gauge <- added do
      val found = metrics.metrics.registry.find(gauge.getId.getName).meters()
      found should have size 1
      found.iterator().next().getId.getTags.isEmpty shouldBe true
  }

  "The accepted count" should "go up by one for each ACCEPTED newPayload, and for no other status" taggedAs (
    UnitTest
  ) in {
    deltas(metrics.newPayloadAccepted)(metrics.recordNewPayload("ACCEPTED", 1L, 1L, nowMs = 1L)) shouldBe Seq(1L)
    deltas(metrics.newPayloadAccepted) {
      metrics.recordNewPayload("VALID", 1L, 1L, nowMs = 1L)
      metrics.recordNewPayload("SYNCING", 1L, 1L, nowMs = 1L)
      metrics.recordNewPayload("INVALID", 1L, 1L, nowMs = 1L)
    } shouldBe Seq(0L)
  }

  // ---- E3: the authentication failures ---------------------------------------------------------------------------

  "recordAuthFailure" should "count one failure per call, without a tag" taggedAs (UnitTest) in {
    deltas(metrics.authFailures) {
      metrics.recordAuthFailure()
      metrics.recordAuthFailure()
      metrics.recordAuthFailure()
    } shouldBe Seq(3L)
  }
