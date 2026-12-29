package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{Inet4Address, InetAddress, InetSocketAddress}

import scala.concurrent.duration.*
import scala.util.Random

import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node}
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** The records of nodes that shook hands with us, in two separate sets:
  *
  *   - Held: every record whose signature we checked, to use when the node shakes hands again without sending it. The
  *     oldest makes room for a new one.
  *   - Live: the records we give to others. A record gets here only if it names the very address the node talks to us
  *     from, and the node answered a PING there. A new one never pushes out another: when there is no room, it is
  *     refused. It stays until `maxAge` after the last answer.
  *
  * One network holds a bounded part of the live set, as in go-ethereum. Addresses of the local network are exempt. Safe
  * to use from several threads.
  */
final class BystanderEnrTable(
    localNodeId: NodeId,
    maxRecords: Int = BystanderEnrTable.DefaultMaxRecords,
    maxAge: FiniteDuration = BystanderEnrTable.DefaultMaxAge,
    nanoTime: () => Long = () => System.nanoTime(),
    random: Random = new Random()
):
  import BystanderEnrTable.*

  private val heldRecords = BoundedMap[NodeId, EthereumNodeRecord](maxRecords, touchOnGet = false)
  // Kept in the order of their last answer, so the expired ones are at the front.
  private val liveRecords = BoundedMap[NodeId, Live](maxRecords, touchOnGet = false)

  /** Remember a record, already checked, for the node's next handshake. It is not given to others. */
  def hold(nodeId: NodeId, enr: EthereumNodeRecord): Unit = synchronized(heldRecords.put(nodeId, enr))

  def held(nodeId: NodeId): Option[EthereumNodeRecord] = synchronized(heldRecords.get(nodeId))

  /** Whether a PING to the node is worth it: its record could be given to others if it answers, and its last answer is
    * not recent.
    */
  def needsCheck(nodeId: NodeId, enr: EthereumNodeRecord, observed: InetSocketAddress): Boolean = synchronized {
    dropExpired()
    val recent = liveRecords.get(nodeId).exists { live =>
      live.enr == enr && live.address == observed.getAddress && nanoTime() - live.answeredAt < maxAge.toNanos / 2
    }
    !recent && isRelayable(enr, observed) && hasRoom(nodeId, observed.getAddress)
  }

  /** The node answered a PING at `observed`. Returns whether its record is now given to others. */
  def markLive(nodeId: NodeId, enr: EthereumNodeRecord, observed: InetSocketAddress): Boolean = synchronized {
    dropExpired()
    val accepted = isRelayable(enr, observed) && hasRoom(nodeId, observed.getAddress)
    if accepted then
      liveRecords.put(nodeId, Live(enr, observed.getAddress, NodeId.logDistance(localNodeId, nodeId), nanoTime()))
    accepted
  }

  /** Up to `limit` live records at any of these log-distances from our node id, in random order, without those whose
    * address must not be passed on to `asker`.
    */
  def atDistances(distances: Set[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord] = synchronized {
    dropExpired()
    val sender = withoutScope(asker)
    val matching = liveRecords.values.filter(live => distances.contains(live.distance)).toVector
    random
      .shuffle(matching)
      .iterator
      .filter(live => Node.Address.checkRelay(sender, live.address))
      .take(limit)
      .map(_.enr)
      .toList
  }

  def heldCount: Int = synchronized(heldRecords.size)

  def liveCount: Int = synchronized {
    dropExpired()
    liveRecords.size
  }

  private def dropExpired(): Unit =
    val now = nanoTime()
    liveRecords.removeOldestWhile(live => now - live.answeredAt >= maxAge.toNanos)

  /** Whether there is room for this node in all, and within its networks. Its own present entry does not count. */
  private def hasRoom(nodeId: NodeId, address: InetAddress): Boolean =
    val distance = NodeId.logDistance(localNodeId, nodeId)
    val own = liveRecords.get(nodeId)
    val others = liveRecords.values.filterNot(own.contains).toVector

    def within(limit: NetworkLimit, network: InetAddress => Option[ByteVector]): Boolean =
      network(address).forall { mine =>
        val neighbours = others.filter(live => network(live.address).contains(mine))
        neighbours.size < limit.total && neighbours.count(_.distance == distance) < limit.perDistance
      }

    others.size < maxRecords && (withoutScope(address).isLAN ||
      within(NarrowLimit, a => Some(SourceNetwork.narrow(a))) && within(WideLimit, SourceNetwork.wide) &&
      within(ProviderLimit, providerBlock))

object BystanderEnrTable:
  val DefaultMaxRecords: Int = 1024
  val DefaultMaxAge: FiniteDuration = 1.hour

  final private case class NetworkLimit(total: Int, perDistance: Int)

  /** For an IPv4 /24 or an IPv6 /64: go-ethereum's numbers for a /24. */
  private val NarrowLimit = NetworkLimit(total = 10, perDistance = 2)

  /** For an IPv6 /48. */
  private val WideLimit = NetworkLimit(total = 20, perDistance = 4)

  /** For an IPv6 /24, which holds the whole allocation of a provider (a /32 to a /29 as a rule): about a tenth of the
    * table. go-ethereum allows 10 here, which leaves little for honest nodes at a large provider.
    */
  private val ProviderLimit = NetworkLimit(total = 100, perDistance = 50)

  private def providerBlock(address: InetAddress): Option[ByteVector] =
    val bytes = address.getAddress
    Option.when(bytes.length == 16)(ByteVector(bytes.take(3)))

  final private case class Live(enr: EthereumNodeRecord, address: InetAddress, distance: Int, answeredAt: Long)

  /** Whether the record names the address we see the node at, and no other. An address of the other family is one we
    * did not check, and whoever gets the record may use it.
    */
  private def isRelayable(enr: EthereumNodeRecord, observed: InetSocketAddress): Boolean =
    import EthereumNodeRecord.Keys
    val attrs = enr.content.attrs
    val address = withoutScope(observed.getAddress)
    val (ip, port, otherIp) = address match
      case _: Inet4Address => (attrs.get(Keys.ip), attrs.get(Keys.udp), attrs.get(Keys.ip6))
      case _ => (attrs.get(Keys.ip6), attrs.get(Keys.udp6).orElse(attrs.get(Keys.udp)), attrs.get(Keys.ip))
    ip.contains(ByteVector.view(address.getAddress)) &&
    port.exists(p => p.size <= 2L && p.toInt(signed = false) == observed.getPort) &&
    otherIp.isEmpty &&
    Node.Address.checkRelay(sender = address, address = address)

  /** The address without an IPv6 scope, which the address ranges cannot parse. */
  private def withoutScope(address: InetAddress): InetAddress = InetAddress.getByAddress(address.getAddress)
