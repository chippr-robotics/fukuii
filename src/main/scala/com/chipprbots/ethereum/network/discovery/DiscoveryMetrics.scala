package com.chipprbots.ethereum.network.discovery

import java.util.concurrent.atomic.AtomicReference

import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v5.Discv5Counters
import com.chipprbots.scalanet.discovery.ethereum.v5.DropReason
import io.micrometer.core.instrument.FunctionCounter
import io.micrometer.core.instrument.Gauge

import com.chipprbots.ethereum.metrics.MetricsContainer
import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol

/** What the discovery protocols report: written by the discovery service, read by the manager's log lines and by
  * [[DiscoveryMetrics]].
  *
  * @param v5
  *   the packets of discv5, also when it only answers
  * @param v5Nodes
  *   the nodes that discv5 finds, or, while it is off, those that contact us over it
  */
final case class DiscoveryStatus(v4: DiscoveryStats, v5: Discv5Counters, v5Nodes: DiscoveryStats):

  /** What a protocol that looks for nodes is called, and what it reports. */
  def of(protocol: Protocol): (String, DiscoveryStats) = protocol match
    case Protocol.Discv4 => "v4" -> v4
    case Protocol.Discv5 => "v5" -> v5Nodes

  /** The protocols that look for nodes, with their names. */
  def searching(config: DiscoveryConfig): List[(String, DiscoveryStats)] =
    List(Protocol.Discv4).filter(_ => config.discv4Enabled).map(of) ++
      List(Protocol.Discv5).filter(_ => config.discv5Enabled).map(of)

object DiscoveryStatus:
  def apply(): DiscoveryStatus = DiscoveryStatus(new DiscoveryStats, new Discv5Counters, new DiscoveryStats)

/** The metrics of node discovery, with the protocol as a label. They read the observed [[DiscoveryStatus]] when
  * scraped.
  */
object DiscoveryMetrics extends MetricsContainer:

  private val observed = new AtomicReference[DiscoveryStatus](DiscoveryStatus())

  /** Report `status` from now on, in place of the one before. */
  def observe(status: DiscoveryStatus): Unit = observed.set(status)

  private val protocols: List[(String, DiscoveryStatus => DiscoveryStats)] = List("v4" -> (_.v4), "v5" -> (_.v5Nodes))

  private def gauge(name: String, help: String)(value: DiscoveryStats.Table => Int): Unit =
    protocols.foreach { case (protocol, stats) =>
      Gauge
        .builder(s"network.discovery.$name", observed, ref => value(stats(ref.get).table).toDouble)
        .description(help)
        .tag("protocol", protocol)
        .register(metrics.registry)
    }

  /** How much the services remember. */
  private def remembered(protocol: String, names: List[String])(stats: DiscoveryStatus => DiscoveryStats): Unit =
    names.foreach { name =>
      Gauge
        .builder(
          "network.discovery.remembered",
          observed,
          ref => stats(ref.get).table.remembered.getOrElse(name, 0).toDouble
        )
        .description("Entries that discovery remembers.")
        .tags("protocol", protocol, "store", name)
        .register(metrics.registry)
    }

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

  Gauge
    .builder("network.discovery.oldest.bond.seconds", observed, _.get.v4.oldestBondSeconds().toDouble)
    .description("How long ago the bonded discv4 node answered that answered longest ago, bootstrap nodes left out.")
    .tag("protocol", "v4")
    .register(metrics.registry)

  remembered("v4", DiscoveryStats.RememberedByV4)(_.v4)
  remembered("v5", DiscoveryStats.RememberedByV5)(_.v5Nodes)

  protocols.foreach { case (protocol, stats) =>
    counter("lookups", "Lookups finished.", "protocol", protocol)(stats(_).lookups)
    counter("found", "Nodes found by lookups: in discv4, those that answered.", "protocol", protocol)(
      stats(_).nodesFound
    )
    RejectReason.values.foreach { reason =>
      counter(
        "rejected",
        "Node records not used in full, and nodes not bonded with.",
        "protocol",
        protocol,
        "reason",
        reason.label
      )(
        stats(_).rejected(reason)
      )
    }
  }

  counter("challenges.sent", "Challenges sent, repeats included.", "protocol", "v5")(_.v5.challengesSent)
  counter("handshakes.finished", "Handshakes that ended in a session.", "protocol", "v5")(_.v5.handshakesFinished)
  DropReason.values.foreach { reason =>
    counter("dropped", "Packets dropped.", "protocol", "v5", "reason", reason.label)(_.v5.dropped(reason))
  }
