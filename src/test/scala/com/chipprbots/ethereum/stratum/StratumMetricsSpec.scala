package com.chipprbots.ethereum.stratum

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.metrics.ExposedMetricNames
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S2 (FR-067): the job and template rows of `contracts/observability.md` are exported under the names the
  * contract gives them, as `/metrics` renders them, and the counters are counters (`rate()` may be taken of them).
  */
class StratumMetricsSpec extends AnyFlatSpec with Matchers:

  private lazy val exposition = ExposedMetricNames.collect()

  "The stratum metrics of S2" should "be exported under the contract's names" taggedAs UnitTest in {
    (exposition.names should contain).allOf(
      "app_stratum_jobs_total",
      "app_stratum_template_build_seconds_bucket",
      "app_stratum_template_build_seconds_count",
      "app_stratum_template_build_seconds_sum",
      "app_stratum_solo_coinbases"
    )
    (exposition.monotonic should contain).allOf(
      "app_stratum_jobs_total",
      "app_stratum_template_build_seconds_bucket"
    )
    exposition.monotonic should not contain "app_stratum_solo_coinbases"
  }

  it should "carry the contract's labels" taggedAs UnitTest in {
    val lines = exposition.text.linesIterator.filter(_.startsWith("app_stratum_")).toSeq
    lines.exists(_.startsWith("""app_stratum_jobs_total{clean="true"}""")) shouldBe true
    lines.exists(_.startsWith("""app_stratum_jobs_total{clean="false"}""")) shouldBe true
    lines.exists(l =>
      l.startsWith("app_stratum_template_build_seconds_count") && l.contains("""kind="pool"""")
    ) shouldBe true
    lines.exists(l =>
      l.startsWith("app_stratum_template_build_seconds_count") && l.contains("""kind="solo"""")
    ) shouldBe true
    lines.exists(_.startsWith("""app_stratum_solo_coinbases{bound="used"}""")) shouldBe true
    lines.exists(_.startsWith("""app_stratum_solo_coinbases{bound="max"}""")) shouldBe true
  }

  "The stratum metrics of S3" should "be exported under the contract's names, with its labels" taggedAs UnitTest in {
    (exposition.names should contain).allOf(
      "app_stratum_listener_up",
      "app_stratum_sessions",
      "app_stratum_connections_total",
      "app_stratum_job_latency_seconds_bucket",
      "app_stratum_job_latency_seconds_count"
    )
    (exposition.monotonic should contain).allOf(
      "app_stratum_connections_total",
      "app_stratum_job_latency_seconds_bucket"
    )
    exposition.monotonic should not contain "app_stratum_sessions"
    val lines = exposition.text.linesIterator.filter(_.startsWith("app_stratum_")).toSeq
    Seq("accepted", "refused_limit", "refused_ban", "refused_tls", "refused_drain").foreach { outcome =>
      lines.exists(_.startsWith(s"""app_stratum_connections_total{outcome="$outcome"}""")) shouldBe true
    }
    for
      dialect <- Seq("ethproxy", "es1")
      mode <- Seq("solo", "pool")
    do
      lines.exists(l =>
        l.startsWith("app_stratum_sessions{") && l.contains(s"""dialect="$dialect"""") && l.contains(
          s"""mode="$mode""""
        )
      ) shouldBe true
    lines.exists(l => l.startsWith("app_stratum_listener_up{") && l.contains("listener=")) shouldBe true
  }

  "The stratum metrics of S6" should "be exported under the contract's names, with its labels" taggedAs UnitTest in {
    (exposition.names should contain).allOf("app_stratum_bans", "app_stratum_abuse_actions_total")
    exposition.monotonic should contain("app_stratum_abuse_actions_total")
    exposition.monotonic should not contain "app_stratum_bans"
    val lines = exposition.text.linesIterator.filter(_.startsWith("app_stratum_")).toSeq
    Seq("ip", "login").foreach { kind =>
      lines.exists(_.startsWith(s"""app_stratum_bans{kind="$kind"}""")) shouldBe true
    }
    Seq("throttle", "disconnect", "ban").foreach { action =>
      lines.exists(_.startsWith(s"""app_stratum_abuse_actions_total{action="$action"}""")) shouldBe true
    }
  }

  it should "count a malformed share under stratum_shares_total{outcome=\"malformed\"}" taggedAs UnitTest in {
    val before = StratumMetrics.shareCount("malformed", "ethproxy")
    StratumMetrics.share(SubmitOutcome.Malformed, "ethproxy", BigInt(0))
    StratumMetrics.shareCount("malformed", "ethproxy") shouldBe before + 1
    SubmitOutcome.Malformed.accepted shouldBe false
  }

  it should "read the bans gauge through the policy it is given" taggedAs UnitTest in {
    val abuse = new AbusePolicy(AbuseSettings())
    StratumMetrics.bans(abuse.banCount)
    abuse.ban(
      BanKey.Ip(java.net.InetAddress.getByName("192.0.2.1")),
      scala.concurrent.duration.Duration(1, "hour"),
      "t"
    )
    StratumMetrics.bansGauges.map(g => g.getId.getTag("kind") -> g.value()).toMap shouldBe Map(
      "ip" -> 1.0,
      "login" -> 0.0
    )
    StratumMetrics.bans(_ => 0)
  }

  "The stratum metrics of S7" should "be exported under the contract's names, with its labels" taggedAs UnitTest in {
    (exposition.names should contain).allOf(
      "app_stratum_events_next_seq",
      "app_stratum_events_oldest_seq",
      "app_stratum_events_written_total",
      "app_stratum_events_commit_seconds_bucket",
      "app_stratum_events_subscribers",
      "app_stratum_events_gap_total",
      "app_stratum_events_dropped_total",
      "app_stratum_events_commit_failures_total"
    )
    (exposition.monotonic should contain).allOf(
      "app_stratum_events_written_total",
      "app_stratum_events_gap_total",
      "app_stratum_events_dropped_total",
      "app_stratum_events_commit_failures_total"
    )
    exposition.monotonic should not contain "app_stratum_events_next_seq"
    val lines = exposition.text.linesIterator.filter(_.startsWith("app_stratum_events_written_total")).toSeq
    StratumMetrics.EventTypes.foreach { kind =>
      lines.exists(_.startsWith(s"""app_stratum_events_written_total{type="$kind"}""")) shouldBe true
    }
  }

  "The stratum metrics of S8" should "export the found blocks by status and the verify queue's capacity" taggedAs UnitTest in {
    StratumMetrics.verifyQueueCapacity(4096)
    StratumMetrics.foundBlockStatus(() => Map("pending" -> 2, "uncle" -> 1))
    try
      val text = ExposedMetricNames.collect().text
      val lines = text.linesIterator.toSeq
      def value(prefix: String): Option[Double] =
        lines.find(_.startsWith(prefix)).map(_.split(' ').last.toDouble)
      value("app_stratum_verify_queue_capacity ") shouldBe Some(4096.0)
      value("""app_stratum_found_block_status{status="pending"}""") shouldBe Some(2.0)
      value("""app_stratum_found_block_status{status="uncle"}""") shouldBe Some(1.0)
      value("""app_stratum_found_block_status{status="canonical"}""") shouldBe Some(0.0)
      value("""app_stratum_found_block_status{status="orphaned"}""") shouldBe Some(0.0)
      ExposedMetricNames.collect().monotonic should not contain "app_stratum_found_block_status"
    finally
      StratumMetrics.verifyQueueCapacity(0)
      StratumMetrics.foundBlockStatus(() => Map.empty)
  }
