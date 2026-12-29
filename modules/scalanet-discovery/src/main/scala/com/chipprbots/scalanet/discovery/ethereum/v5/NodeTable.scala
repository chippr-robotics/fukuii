package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{Inet4Address, InetAddress}

import scala.concurrent.duration.*
import scala.util.Random

import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node, RejectReason}
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** The nodes we know, by their distance from us, as in go-ethereum's table: 17 buckets of 16 nodes, each with up to 10
  * replacements that wait for a place.
  *
  * A node that has a place keeps it until it fails its checks; new nodes never push it out. It is given to others only
  * after it answered a PING at its present address. One network holds a bounded part of the table, replacements
  * included. Addresses of the local network are exempt.
  *
  * Pure: every change gives a new table. Times are in nanoseconds of any steady clock, always the same one.
  *
  * @param checking
  *   nodes given out by [[takeDue]] whose result is still to come
  * @param unsettledDueAt
  *   when to check the next node that is new, has moved or failed its last check; none if there is no such node
  * @param settledDueAt
  *   when to check the next one of the others
  */
final case class NodeTable private (
    localNodeId: NodeId,
    buckets: Vector[NodeTable.Bucket],
    checking: Set[NodeId],
    unsettledDueAt: Option[Long],
    settledDueAt: Option[Long]
):
  import NodeTable.*

  /** Add a node, or update the one we have.
    *
    * The caller has checked the record. It also keeps nodes that contact us out of the table until enrolment is done,
    * or they could fill it before we find any others.
    */
  def add(contact: Contact, source: Source, now: Long, random: Random): (NodeTable, Added) =
    val index = bucketIndex(contact.id)
    val bucket = buckets(index)
    if contact.id == localNodeId then (this, Added.Unchanged)
    else if !isUsable(contact.address) then (this, Added.Refused(RejectReason.Address))
    else
      bucket.find(contact.id) match
        case Some(known) if !supersedes(contact, known.contact, source) => (this, Added.Unchanged)
        case Some(known) if contact.address.ip != known.contact.address.ip && !hasRoom(index, contact) =>
          (this, Added.Refused(RejectReason.Limit))
        case Some(known) =>
          (withBucket(index, bucket.replace(known.updated(contact)), now, random), Added.Updated)
        case None =>
          val place = placeFor(index, contact)
          val changed = place match
            case Added.Entry       => bucket.copy(entries = bucket.entries :+ Slot(contact))
            case Added.Replacement => bucket.withReplacement(Slot(contact))
            case _                 => bucket
          (withBucket(index, changed, now, random), place)

  /** Nodes to PING now, at most one of each kind. The caller reports each to [[checked]]. */
  def takeDue(now: Long, random: Random): (NodeTable, List[Contact]) =
    def due(at: Option[Long], settled: Boolean): Option[Contact] =
      if at.exists(_ - now <= 0) then
        pick(entries.filter(s => s.settled == settled && !checking(s.contact.id)), random).map(_.contact)
      else None

    val contacts = due(unsettledDueAt, settled = false).toList ++ due(settledDueAt, settled = true)
    val table = copy(
      checking = checking ++ contacts.map(_.id),
      unsettledDueAt = unsettledDueAt.filter(_ - now > 0),
      settledDueAt = settledDueAt.filter(_ - now > 0)
    )
    (table.scheduled(now, random), contacts)

  /** When [[takeDue]] next has something to do. None while the table is empty. */
  def nextDueAt: Option[Long] =
    (unsettledDueAt.toList ++ settledDueAt).reduceOption((a, b) => if a - b <= 0 then a else b)

  /** Whether a node from [[takeDue]] answered the PING. A node that does not loses two thirds of its successful checks,
    * and its place when none are left. A result for an address the node has left says nothing about it.
    *
    * If the PONG names a newer record, the caller fetches it and calls [[add]].
    */
  def checked(contact: Contact, answered: Boolean, now: Long, random: Random): NodeTable =
    val index = bucketIndex(contact.id)
    val bucket = buckets(index)
    val table = copy(checking = checking - contact.id)
    bucket.entries.find(s => s.contact.id == contact.id && s.contact.hasSameEndpoint(contact)) match
      case None => table
      case Some(slot) =>
        val checks = if answered then slot.checks + 1 else slot.checks / FailureDivisor
        val changed =
          if checks == 0 then bucket.withoutEntry(slot, random)
          else bucket.replace(slot.copy(checks = checks, live = slot.live || answered, settled = answered))
        table.withBucket(index, changed, now, random)

  /** The `count` nodes closest to `target`, checked or not: where a lookup starts. */
  def closest(target: NodeId, count: Int): List[Contact] =
    entries.map(_.contact).sorted(using Contact.byDistanceTo(target)).take(count).toList

  /** Up to `limit` records of live nodes at any of these log-distances from us, for an answer to `asker`. Leaves out
    * those whose address must not be passed on to it. Distance 0, our own record, is up to the caller.
    */
  def recordsFor(distances: Set[Int], limit: Int, asker: InetAddress, random: Random): List[EthereumNodeRecord] =
    val sender = withoutScope(asker)
    val matching =
      distances.filter(d => d > 0 && d <= 256).map(indexOfDistance).toVector.flatMap(buckets(_).entries).filter {
        slot =>
          slot.live && distances.contains(NodeId.logDistance(localNodeId, slot.contact.id)) &&
          Node.Address.checkRelay(sender, withoutScope(slot.contact.address.ip))
      }
    servingOrder(matching, random).iterator.flatMap(slot => relayableRecord(slot.contact)).take(limit).toList

  def contains(id: NodeId): Boolean = buckets(bucketIndex(id)).entries.exists(_.contact.id == id)

  /** Nodes that have a place, replacements not counted. */
  def size: Int = buckets.map(_.entries.size).sum

  def liveCount: Int = entries.count(_.live)

  private[v5] def entries: Vector[Slot] = buckets.flatMap(_.entries)

  private def bucketIndex(id: NodeId): Int = indexOfDistance(NodeId.logDistance(localNodeId, id))

  /** Where a new node goes. The one place that decides it: should a part of each bucket be reserved for nodes of our
    * own chain (spec 041, Q2), that rule goes here, and their place in an answer into [[servingOrder]].
    */
  private def placeFor(index: Int, contact: Contact): Added =
    if !hasRoom(index, contact) then Added.Refused(RejectReason.Limit)
    else if buckets(index).entries.size < BucketSize then Added.Entry
    else Added.Replacement

  /** Random, so that nobody can predict or choose which nodes we give out. */
  private def servingOrder(slots: Vector[Slot], random: Random): Vector[Slot] = random.shuffle(slots)

  /** Whether the networks of this node have room for it, in its bucket and in all. Its present place does not count. */
  private def hasRoom(index: Int, contact: Contact): Boolean =
    val address = withoutScope(contact.address.ip)

    def within(limit: NetworkLimit): Boolean =
      limit.network(address).forall { mine =>
        def neighbours(bucket: Bucket): Int = bucket.all.count { slot =>
          slot.contact.id != contact.id && limit.network(slot.contact.address.ip).contains(mine)
        }
        neighbours(buckets(index)) < limit.perBucket && buckets.map(neighbours).sum < limit.total
      }

    address.isLAN || NetworkLimits.forall(within)

  private def withBucket(index: Int, bucket: Bucket, now: Long, random: Random): NodeTable =
    copy(buckets = buckets.updated(index, bucket)).scheduled(now, random)

  /** With a time for the next check of each kind, exactly when there are nodes of that kind. */
  private def scheduled(now: Long, random: Random): NodeTable =
    def next(at: Option[Long], settled: Boolean, interval: FiniteDuration): Option[Long] =
      Option.when(entries.exists(_.settled == settled))(at.getOrElse(now + random.between(0L, interval.toNanos)))

    copy(
      unsettledDueAt = next(unsettledDueAt, settled = false, UnsettledInterval),
      settledDueAt = next(settledDueAt, settled = true, SettledInterval)
    )

object NodeTable:
  val BucketCount: Int = 17
  val BucketSize: Int = 16
  val MaxReplacements: Int = 10

  /** The longest time between two checks of nodes that are new, have moved or failed their last check. */
  val UnsettledInterval: FiniteDuration = 3.seconds

  /** The longest time between two checks of the other nodes. */
  val SettledInterval: FiniteDuration = 9.seconds

  private val FailureDivisor = 3

  def empty(localNodeId: NodeId): NodeTable =
    NodeTable(localNodeId, Vector.fill(BucketCount)(Bucket(Vector.empty, Vector.empty)), Set.empty, None, None)

  /** How we came to know a node. */
  enum Source:
    /** From someone else, or from our settings. */
    case Found

    /** From the node itself, in a handshake. Its record then counts even if its sequence number went back. */
    case Inbound

  /** What became of a node given to the table. */
  enum Added:
    /** It has a place. */
    case Entry

    /** It waits for a place. */
    case Replacement

    /** We knew it and took over its newer record. */
    case Updated

    /** We knew all this, or it is ourselves. */
    case Unchanged

    case Refused(reason: RejectReason)

  /** @param checks
    *   successful checks, cut to a third by a failed one
    * @param live
    *   it answered a PING at this address
    * @param settled
    *   it answered the last PING at this address, so the next can wait
    */
  final private[v5] case class Slot(
      contact: Contact,
      checks: Int = 0,
      live: Boolean = false,
      settled: Boolean = false
  ):
    def updated(newer: Contact): Slot =
      if newer.hasSameEndpoint(contact) then copy(contact = newer)
      else copy(contact = newer, live = false, settled = false)

  /** Replacements are in the order of their arrival. */
  final private[v5] case class Bucket(entries: Vector[Slot], replacements: Vector[Slot]):
    def all: Vector[Slot] = entries ++ replacements

    def find(id: NodeId): Option[Slot] = all.find(_.contact.id == id)

    def replace(slot: Slot): Bucket =
      def in(slots: Vector[Slot]) = slots.map(s => if s.contact.id == slot.contact.id then slot else s)
      Bucket(in(entries), in(replacements))

    /** The oldest replacement makes room for a new one. */
    def withReplacement(slot: Slot): Bucket =
      copy(replacements = (replacements :+ slot).takeRight(MaxReplacements))

    /** Without this entry; a replacement takes its place. */
    def withoutEntry(slot: Slot, random: Random): Bucket =
      val next = pick(replacements, random)
      Bucket(
        entries.filterNot(_.contact.id == slot.contact.id) ++ next,
        replacements.filterNot(next.contains)
      )

  /** How many nodes of one network the table takes, replacements included. */
  final private[v5] case class NetworkLimit(perBucket: Int, total: Int, network: InetAddress => Option[ByteVector])

  /** The limits of [[BystanderEnrTable]], which has the reasons for the numbers. */
  private[v5] val NetworkLimits: List[NetworkLimit] = List(
    // An IPv4 /24 or an IPv6 /64.
    NetworkLimit(perBucket = 2, total = 10, a => Some(SourceNetwork.narrow(a))),
    // An IPv6 /48.
    NetworkLimit(perBucket = 4, total = 20, SourceNetwork.wide),
    // An IPv6 /24, the allocation of a provider.
    NetworkLimit(
      perBucket = 50,
      total = 100,
      a => Option.when(a.getAddress.length == 16)(ByteVector(a.getAddress.take(3)))
    )
  )

  /** The lowest bucket has all distances up to 240, where hardly any node is. */
  private def indexOfDistance(distance: Int): Int = math.max(0, distance - (256 - BucketCount + 1))

  private def supersedes(contact: Contact, known: Contact, source: Source): Boolean = source match
    case Source.Found   => contact.isNewerThan(known)
    case Source.Inbound => contact.record.isDefined && contact != known

  private def isUsable(address: Node.Address): Boolean =
    val ip = withoutScope(address.ip)
    address.udpPort > 0 && Node.Address.checkRelay(sender = ip, address = ip)

  /** The record, if it names the address we check the node at, and no other. An address of the other family is one we
    * did not check, and whoever gets the record may use it.
    */
  private def relayableRecord(contact: Contact): Option[EthereumNodeRecord] =
    import EthereumNodeRecord.Keys
    contact.record.filter { record =>
      val attrs = record.content.attrs
      val otherIp = withoutScope(contact.address.ip) match
        case _: Inet4Address => Keys.ip6
        case _               => Keys.ip
      !attrs.contains(otherIp) &&
      Node.Address.fromEnr(record).exists(a => a.ip == contact.address.ip && a.udpPort == contact.address.udpPort)
    }

  private def pick[A](from: Vector[A], random: Random): Option[A] =
    Option.when(from.nonEmpty)(from(random.nextInt(from.size)))

  /** The address without an IPv6 scope, which the address ranges cannot parse. */
  private def withoutScope(address: InetAddress): InetAddress = InetAddress.getByAddress(address.getAddress)
