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
