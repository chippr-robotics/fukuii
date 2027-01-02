package com.chipprbots.ethereum.network.discovery

import scala.jdk.CollectionConverters.*

import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v5.DropReason
import io.micrometer.core.instrument.Meter
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class DiscoveryMetricsSpec extends AnyFlatSpec with Matchers:

  private def meters(name: String): List[Meter] =
    DiscoveryMetrics.metrics.registry.getMeters.asScala.toList
      .filter(_.getId.getName.endsWith(s"network.discovery.$name"))

  private def measured(name: String, reason: Option[String] = None, protocol: String = "v4"): Double =
    meters(name)
      .filter(_.getId.getTag("protocol") == protocol)
      .find(meter => reason.forall(_ == meter.getId.getTag("reason")))
      .getOrElse(fail(s"no meter $name $reason"))
      .measure()
      .iterator()
      .next()
      .getValue

  "DiscoveryMetrics" should "report the observed status, with a series for each reason" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val status = DiscoveryStatus()
    DiscoveryMetrics.observe(status)

    status.v4.publish(DiscoveryStats.Table(5, 4, 30, 20, 10, 3))
    status.v4.publishOldestBond(Some(System.currentTimeMillis - 43210500L))
    status.v4.recordLookup()
    status.v4.recordFound(7)
    status.v4.recordRejection(RejectReason.NoTcp)

    measured("bootnodes") shouldBe 5.0
    measured("bootnodes.answered") shouldBe 4.0
    measured("nodes") shouldBe 30.0
    measured("nodes.live") shouldBe 20.0
    measured("nodes.eth") shouldBe 10.0
    measured("nodes.discovery.only") shouldBe 3.0
    measured("oldest.bond.seconds") should ((be >= 43210.0).and(be < 43270.0))
    measured("lookups") shouldBe 1.0
    measured("found") shouldBe 7.0
    measured("rejected", Some("no-tcp")) shouldBe 1.0
    measured("rejected", Some("fork-id")) shouldBe 0.0

    // discv5 has series of its own.
    status.v5Nodes.publish(DiscoveryStats.Table(6, 1, 2, 2, 1, 0))
    status.v5Nodes.recordRejection(RejectReason.NoEth)
    measured("bootnodes", protocol = "v5") shouldBe 6.0
    measured("lookups", protocol = "v5") shouldBe 0.0
    status.v5Nodes.publish(DiscoveryStats.Table.Empty.copy(remembered = Map("offers" -> 9)))
    meters("remembered").map(_.getId.getTag("store")) should contain allElementsOf DiscoveryStats.RememberedByV4
    meters("remembered")
      .filter(_.getId.getTag("store") == "offers")
      .map(_.measure().iterator().next().getValue) shouldBe List(9.0)
    measured("rejected", Some("no-eth"), protocol = "v5") shouldBe 1.0
    measured("rejected", Some("no-eth")) shouldBe 0.0
    meters("dropped") should have size DropReason.values.length.toLong
  }
