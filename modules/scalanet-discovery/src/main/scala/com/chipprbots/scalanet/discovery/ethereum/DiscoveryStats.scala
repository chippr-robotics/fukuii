package com.chipprbots.scalanet.discovery.ethereum

import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder

/** Why a node's record was not used, or not in full, or why we did not bond with a node. `label` names the reason in
  * logs and metrics.
  */
enum RejectReason(val label: String):
  /** The record has no TCP port. The node is kept for lookups and never offered for dialling. */
  case NoTcp extends RejectReason("no-tcp")

  /** The record says nothing about its chain, and that is required. */
  case NoEth extends RejectReason("no-eth")

  /** The record is of a node on another chain or fork. */
  case ForkId extends RejectReason("fork-id")

  /** The record is not signed by the node's key. */
  case Signature extends RejectReason("signature")

  /** The record has no usable address, or one that the peer it came from cannot vouch for. */
  case Address extends RejectReason("address")

  /** There are too many nodes of its network in the routing table. A discv4 node can still be remembered. */
  case Limit extends RejectReason("limit")

  /** There are too many records already, sent from the same address or network or in all. discv4 only, as below. */
  case RecordLimit extends RejectReason("record-limit")

  /** There are too many bonds already, with peers of the same address or network or in all. */
  case BondLimit extends RejectReason("bond-limit")

  /** There are too many peers already that we are bonding with at the moment. */
  case BondingLimit extends RejectReason("bonding-limit")

  /** There are too many peers already that contacted us first, of the same address or network or in all. */
  case CallerLimit extends RejectReason("caller-limit")

/** What one discovery protocol did and knows, for logs and metrics. Safe to use from several threads.
  *
  * The counts only go up. The [[DiscoveryStats.Table]] is a snapshot that the service replaces after enrolment and
  * after every lookup.
  */
final class DiscoveryStats:
  import DiscoveryStats.Table

  private val current = new AtomicReference[Table](Table.Empty)
  private val oldestBond = new AtomicReference[Option[Long]](None)
  private val lookupCount = new LongAdder
  private val foundCount = new LongAdder
  private val rejections = RejectReason.values.map(_ => new LongAdder)

  def publish(table: Table): Unit = current.set(table)
  def recordLookup(): Unit = lookupCount.increment()
  def recordFound(nodes: Int): Unit = foundCount.add(nodes.toLong)
  def recordRejection(reason: RejectReason): Unit = rejections(reason.ordinal).increment()

  def table: Table = current.get

  /** discv4: when the node answered that answered longest ago, of those that we are bonded with and that we did not
    * enrol with. In milliseconds of the system clock. Published at a fixed interval.
    */
  def publishOldestBond(timestamp: Option[Long]): Unit = oldestBond.set(timestamp)

  /** How long ago that was; 0 if there is none. Goes on growing if nothing is published any more. */
  def oldestBondSeconds(now: Long = System.currentTimeMillis): Long =
    oldestBond.get.fold(0L)(timestamp => (now - timestamp) / 1000)

  /** Lookups finished. */
  def lookups: Long = lookupCount.sum()

  /** Nodes that lookups turned up and that answered us. A node can count again in a later lookup. */
  def nodesFound: Long = foundCount.sum()

  def rejected(reason: RejectReason): Long = rejections(reason.ordinal).sum()

object DiscoveryStats:

  /** @param bootnodes
    *   nodes to enrol with: the configured bootstrap nodes and the known nodes of the last run
    * @param bootnodesAnswered
    *   those of them that have answered a PING
    * @param nodes
    *   nodes with a valid record, the local one not counted
    * @param live
    *   those of them that answered a PING recently enough to count as bonded
    * @param withEth
    *   those of them whose record names a chain, which the fork filter has accepted
    * @param withoutTcp
    *   those of them that cannot be dialled, as their record has no TCP port
    * @param remembered
    *   how much the service remembers, for each of [[RememberedByV4]] or [[RememberedByV5]]
    */
  final case class Table(
      bootnodes: Int,
      bootnodesAnswered: Int,
      nodes: Int,
      live: Int,
      withEth: Int,
      withoutTcp: Int,
      remembered: Map[String, Int] = Map.empty
  )

  /** What discv4 remembers: the nodes of which it has a record, when each node answered our PING, the PINGs and record
    * requests under way, where nodes answered if their record says otherwise, and which nodes contacted us first.
    */
  val RememberedByV4: List[String] = List("nodes", "bonds", "bonding", "record-requests", "elsewhere", "callers")

  /** What discv5 remembers: the nodes of the table with the replacements, those of our own chain and those that wait to
    * be one, the nodes to ask and those asked, those to return with the next lookup, those we connected to, and those
    * that contacted us first.
    */
  val RememberedByV5: List[String] =
    List("table", "ours", "waiting", "offers", "offered", "unreported", "connected", "callers")

  object Table:
    val Empty: Table = Table(0, 0, 0, 0, 0, 0)
