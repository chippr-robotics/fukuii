package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.metrics.ExposedMetricNames
import com.chipprbots.ethereum.metrics.Metrics
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** What is exported of blobs (B-1319). Where the pool counts is pinned in `PendingTransactionsManagerSpec`. */
class BlobMetricsSpec extends AnyFlatSpec with Matchers:
  import BlobMetrics.*

  /** Each meter's name and labels, with its value. */
  private def exported(counted: BlobMetrics): Map[String, Double] =
    val registry = new SimpleMeterRegistry()
    counted.register(Metrics("app", registry))
    registry.getMeters.asScala.map { meter =>
      val labels = meter.getId.getTags.asScala.map(t => s"${t.getKey}=${t.getValue}").sorted.mkString(",")
      s"${meter.getId.getName}{$labels}" -> meter.measure().asScala.head.getValue
    }.toMap

  "The blob counters" should "be exported from the start, at zero" taggedAs UnitTest in {
    val all = exported(new BlobMetrics)
    all.values.toSet shouldBe Set(0.0)
    all should have size (2 * 2 + 2 + 4 + 2 + 1 + 2 * Clients.size)
  }

  they should "be exported under their labels" taggedAs UnitTest in {
    val counted = new BlobMetrics
    counted.holds(Held.Pooled, 2, 300)
    counted.holds(Held.Included, 1, 100)
    counted.evicted(50)
    counted.received(Form.Whole, 10)
    counted.received(Form.Sample, 20)
    counted.taken(BlobHolding.Full(ByteString(1)))
    counted.completed()
    counted.peerDropped(Over.Cells, "Geth/v1.16.0")
    counted.peerDropped(Over.Sidecar, "my own name")
    exported(counted).filter(_._2 > 0) shouldBe Map(
      "app.blobpool.transactions{held=pooled}" -> 2.0,
      "app.blobpool.transactions{held=included}" -> 1.0,
      "app.blobpool.bytes{held=pooled}" -> 300.0,
      "app.blobpool.bytes{held=included}" -> 100.0,
      "app.blobpool.evicted{}" -> 1.0,
      "app.blobpool.evicted.bytes{}" -> 50.0,
      "app.blobpool.received.bytes{form=whole}" -> 10.0,
      "app.blobpool.received.bytes{form=sample}" -> 20.0,
      "app.blobpool.taken{holding=full}" -> 1.0,
      "app.blobpool.completed{}" -> 1.0,
      "app.blobpool.peers.dropped{client=geth,over=cells}" -> 1.0,
      "app.blobpool.peers.dropped{client=other,over=sidecar}" -> 1.0
    )
  }

  they should "have the names the metrics reference gives" taggedAs UnitTest in {
    val reference = scala.io.Source.fromFile("docs/operations/metrics-reference.md")
    val documented =
      try "`(app_(?:blobpool|engine_getblobs)_[a-z_]+)` \\|".r.findAllMatchIn(reference.mkString).map(_.group(1)).toSet
      finally reference.close()
    val exposed = ExposedMetricNames
      .collect()
      .names
      .filter(n => n.startsWith("app_blobpool_") || n.startsWith("app_engine_getblobs_"))
    // a histogram's samples have suffixes of their own
    exposed.map(_.replaceFirst("_seconds_(bucket|count|sum|max)$", "_seconds")) shouldBe documented
    documented should have size 10
  }

  "A client" should "be counted under one of a fixed set of names, whatever it calls itself" taggedAs UnitTest in {
    Seq("Nethermind/v2", "besu/v26", "reth/v2", "erigon/3", "ethrex/v9", "Fukuii/v1", "CoreGeth/v1").map(
      clientLabel
    ) shouldBe Seq("nethermind", "besu", "reth", "erigon", "ethrex", "fukuii", "core-geth")
    Seq("", "x" * 10000, "evil\n{}").foreach(clientLabel(_) shouldBe "other")
    (1 to 100).map(i => clientLabel(s"client-$i")).toSet.subsetOf(Clients.toSet) shouldBe true
  }

  it should "be logged as short printable text" taggedAs UnitTest in {
    printable("Geth/v1\n\u001b[31mred\u00e9") shouldBe "Geth/v1[31mred"
    (printable("x" * 10000) should have).length(80)
  }
