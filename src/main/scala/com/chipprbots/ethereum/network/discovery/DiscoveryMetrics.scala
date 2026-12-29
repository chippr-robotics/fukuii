package com.chipprbots.ethereum.network.discovery

import java.util.concurrent.atomic.AtomicReference

import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Counters
import com.chipprbots.scalanet.discovery.ethereum.v5.DropReason
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.Gauge

import com.chipprbots.ethereum.metrics.MetricsContainer

/** What the discovery protocols report: written by the discovery service, read by the manager's log lines and by
  * [[DiscoveryMetrics]].
  */
final case class DiscoveryStatus(v4: DiscoveryStats, v5: Discv5Counters)

object DiscoveryStatus:
  def apply(): DiscoveryStatus = DiscoveryStatus(new DiscoveryStats, new Discv5Counters)

/** The metrics of node discovery, with the protocol as a label. They read the observed [[DiscoveryStatus]] when
  * scraped.
  */
object DiscoveryMetrics extends MetricsContainer:

  private val observed = new AtomicReference[DiscoveryStatus](DiscoveryStatus())

  /** Report `status` from now on, in place of the one before. */
  def observe(status: DiscoveryStatus): Unit = observed.set(status)

  private def gauge(name: String, help: String)(value: DiscoveryStats.Table => Int): Unit =
    val _ = Gauge
      .builder(s"network.discovery.$name", observed, ref => value(ref.get.v4.table).toDouble)
      .description(help)
      .tag("protocol", "v4")
      .register(metrics.registry)

  private def counter(name: String, help: String, tags: String*)(value: DiscoveryStatus => Long): Unit =
    val _ = FunctionCounter
      .builder(s"network.discovery.$name", observed, ref => value(ref.get).toDouble)
      .description(help)
      .tags(tags*)
      .register(metrics.registry)

  gauge("bootnodes", "Bootstrap and known nodes to enrol with.")(_.bootnodes)
  gauge("bootnodes.answered", "Bootstrap and known nodes that answered.")(_.bootnodesAnswered)
  gauge("nodes", "Nodes with a valid record.")(_.nodes)
  gauge("nodes.live", "Nodes that answered recently.")(_.live)
  gauge("nodes.eth", "Nodes whose record names a compatible chain.")(_.withEth)
  gauge("nodes.discovery.only", "Nodes without a TCP port, which are never dialled.")(_.withoutTcp)

  counter("lookups", "Lookups finished.", "protocol", "v4")(_.v4.lookups)
  counter("found", "Nodes found by lookups that answered.", "protocol", "v4")(_.v4.nodesFound)
  RejectReason.values.foreach { reason =>
    counter("rejected", "Node records not used in full.", "protocol", "v4", "reason", reason.label)(
      _.v4.rejected(reason)
    )
  }

  counter("challenges.sent", "Challenges sent, repeats included.", "protocol", "v5")(_.v5.challengesSent)
  counter("handshakes.finished", "Handshakes that ended in a session.", "protocol", "v5")(_.v5.handshakesFinished)
  DropReason.values.foreach { reason =>
    counter("dropped", "Packets dropped.", "protocol", "v5", "reason", reason.label)(_.v5.dropped(reason))
  }
