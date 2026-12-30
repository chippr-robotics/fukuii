package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.concurrent.duration.*
import scala.util.Random

import com.chipprbots.scalanet.discovery.ethereum.{EthereumNodeRecord, Node, RejectReason}
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import scodec.bits.ByteVector

/** The nodes we know, by their distance from us, as in go-ethereum's table: 17 buckets of 16 nodes, each with up to 10
  * replacements that wait for a place.
  *
  * A node that has a place keeps it until it fails its checks; new nodes never push it out, with one exception. It is
  * given to others only after it answered a PING at its present address. One network holds a bounded part of the table,
  * replacements included. Addresses of the local network are exempt.
  *
  * The exception, which go-ethereum does not have: up to half of a bucket is reserved for nodes of our own chain
  * ([[addOurs]]), and they come first in an answer. All chains share the discv5 network. In a table full of strangers,
  * the few nodes of a small chain would not find each other for a long time (measured with `DiscoverySimulation`). One
  * network gets one of these places in a bucket, and a node that has answered for long gives way only to one that has
  * done so too. If all these places are taken, one of them goes round: every [[NodeTable.TurnInterval]] another node of
  * our chain that has answered for long can have it.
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

  /** Add a node, or update the one we have, if `source` can vouch for its address.
    *
    * The caller has checked the signature of the record. It also keeps nodes that contact us out of the table until
    * enrolment is done.
    */
  def add(contact: Contact, source: Source, now: Long, random: Random): (NodeTable, Added) =
    val index = bucketIndex(contact.id)
    val bucket = buckets(index)
    if contact.id == localNodeId then (this, Added.Unchanged)
    else if !isUsable(contact) || !source.vouchesFor(contact) then (this, Added.Refused(RejectReason.Address))
    else
      bucket.find(contact.id) match
        case Some(known) if !supersedes(contact, known.contact, source) => (this, Added.Unchanged)
        case Some(known) if contact.address.ip != known.contact.address.ip && !hasRoom(index, contact) =>
          (this, Added.Refused(RejectReason.Limit))
        case Some(known) =>
          (withBucket(index, bucket.replace(known.updated(contact)), now, random), Added.Updated)
        case None =>
          val place = placeFor(index, contact)
          val slot = Slot(contact, isCaller = source.isInstanceOf[Source.Inbound])
          val changed = place match
            case Added.Entry       => bucket.copy(entries = bucket.entries :+ slot)
            case Added.Replacement => bucket.withReplacement(slot)
            case _                 => bucket
          (withBucket(index, changed, now, random), place)

  /** [[add]] for a node of our own chain that has answered a request at this address. If its bucket is full, it takes
    * the place of a stranger, until half of the places are taken like that.
    *
    * @param proven
    *   it has answered for long, so it may also take the place of a node with [[LongAnswering]] checks or more, and the
    *   reserved place that goes round
    */
  def addOurs(
      contact: Contact,
      source: Source,
      now: Long,
      random: Random,
      proven: Boolean = false
  ): (NodeTable, Added) =
    val (table, added) = add(contact, source, now, random)
    val index = bucketIndex(contact.id)
    val bucket = table.buckets(index)
    // The table may have it at another address, where it did not answer.
    bucket.find(contact.id).filter(_.contact.hasSameEndpoint(contact)) match
      case None => (table, added)
      case Some(slot) =>
        val marked = bucket.replace(slot.copy(ours = true))
        val stranger =
          marked.entries
            .filter(s => !s.ours && (proven || s.checks < LongAnswering))
            .minByOption(s => (s.live, s.checks))
        val hasPlace = marked.entries.exists(_.contact.id == contact.id)
        stranger match
          case Some(out) if !hasPlace && table.reserveHasRoom(index, contact) =>
            (table.withBucket(index, marked.swapped(contact.id, out), now, random), Added.Entry)
          case _ if !hasPlace && proven =>
            table.turnFor(index, contact, now).fold((table.withBucket(index, marked, now, random), added)) { out =>
              val turned = marked.swapped(contact.id, out).copy(turnedAt = Some(now))
              (table.withBucket(index, turned, now, random), Added.Entry)
            }
          case _ => (table.withBucket(index, marked, now, random), added)

  /** These nodes are not of our chain any more, as after a fork. They keep their places. */
  def withoutOurs(ids: Set[NodeId]): NodeTable =
    copy(buckets = buckets.map(b => b.map(slot => if ids(slot.contact.id) then slot.copy(ours = false) else slot)))

  /** Nodes to PING now, at most one of each kind. The caller reports each to [[checked]] or [[notChecked]].
    */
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
    bucket.entryAt(contact) match
      case None => table
      case Some(slot) =>
        val checks = if answered then slot.checks + 1 else slot.checks / FailureDivisor
        val changed =
          if checks == 0 then bucket.withoutEntry(slot, random)
          else bucket.replace(slot.copy(checks = checks, live = slot.live || answered, settled = answered))
        table.withBucket(index, changed, now, random)

  /** A node from [[takeDue]] was not asked after all, which says nothing about it. */
  def notChecked(contact: Contact, now: Long, random: Random): NodeTable =
    copy(checking = checking - contact.id).scheduled(now, random)

  /** Whether a node gave a useful answer to FINDNODE. One that failed [[MaxFindNodeFailures]] times in a row loses its
    * place, even if it answers PINGs, unless its bucket is so empty that we cannot spare it, as in a small network.
    */
  def findNodeAnswered(contact: Contact, useful: Boolean, now: Long, random: Random): NodeTable =
    val index = bucketIndex(contact.id)
    val bucket = buckets(index)
    bucket.entryAt(contact) match
      case None => this
      case Some(slot) =>
        val failures = if useful then 0 else slot.findNodeFailures + 1
        val changed =
          if failures >= MaxFindNodeFailures && bucket.entries.size >= MinEntriesToSpareOne then
            bucket.withoutEntry(slot, random)
          else bucket.replace(slot.copy(findNodeFailures = failures))
        withBucket(index, changed, now, random)

  /** The `count` nodes closest to `target`, checked or not: where a lookup starts. */
  def closest(target: NodeId, count: Int): List[Contact] =
    entries.map(_.contact).sorted(using Contact.byDistanceTo(target)).take(count).toList

  /** Up to `limit` records of live nodes at these log-distances from us, for an answer to `asker`: all of the first
    * distance come before any of the second, as in go-ethereum. Leaves out nodes whose address must not be passed on to
    * the asker. Distance 0, our own record, is up to the caller.
    */
  def recordsFor(distances: Seq[Int], limit: Int, asker: InetAddress, random: Random): List[EthereumNodeRecord] =
    distances.distinct.iterator
      .filter(d => d > 0 && d <= 256)
      .flatMap { distance =>
        val slots = buckets(indexOfDistance(distance)).entries.filter { slot =>
          slot.live && NodeId.logDistance(localNodeId, slot.contact.id) == distance
        }
        servingOrder(slots, random).flatMap(slot => relayableRecord(slot.contact, asker))
      }
      .take(limit)
      .toList

  def contains(id: NodeId): Boolean = buckets(bucketIndex(id)).entries.exists(_.contact.id == id)

  /** This node contacted us, over another protocol, before we asked it anything. */
  def markCaller(id: NodeId): NodeTable =
    val index = bucketIndex(id)
    copy(buckets =
      buckets.updated(index, buckets(index).map(s => if s.contact.id == id then s.copy(isCaller = true) else s))
    )

  /** Whether this node contacted us before we asked it anything. */
  def isCaller(id: NodeId): Boolean = buckets(bucketIndex(id)).find(id).exists(_.isCaller)

  /** Nodes that have a place, replacements not counted. */
  def size: Int = buckets.map(_.entries.size).sum

  def sizeWithReplacements: Int = buckets.map(_.all.size).sum

  /** The nodes with a place that [[addOurs]] marked. */
  def ours: Vector[Contact] = entries.filter(_.ours).map(_.contact)

  /** The nodes with a place that have answered a PING at their present address. */
  def live: Vector[Contact] = entries.filter(_.live).map(_.contact)

  def liveCount: Int = entries.count(_.live)

  /** Whether this node has a place and has answered a PING at this address. */
  def isLive(contact: Contact): Boolean = buckets(bucketIndex(contact.id)).entryAt(contact).exists(_.live)

  private[v5] def entries: Vector[Slot] = buckets.flatMap(_.entries)

  private def bucketIndex(id: NodeId): Int = indexOfDistance(NodeId.logDistance(localNodeId, id))

  /** Where a new node goes. */
  private def placeFor(index: Int, contact: Contact): Added =
    if !hasRoom(index, contact) then Added.Refused(RejectReason.Limit)
    else if buckets(index).entries.size < BucketSize then Added.Entry
    else Added.Replacement

  /** The order of the nodes at one distance in an answer: those of our own chain first, else random, so that nobody
    * knows beforehand which we give.
    */
  private def servingOrder(slots: Vector[Slot], random: Random): Vector[Slot] =
    val (ours, strangers) = random.shuffle(slots).partition(_.ours)
    ours ++ strangers

  /** Whether its network has room for this node, in its bucket and in all. Its present place does not count. */
  private def hasRoom(index: Int, contact: Contact): Boolean =
    val mine = networkOf(contact)
    def neighbours(bucket: Bucket): Int =
      bucket.all.count(slot => slot.contact.id != contact.id && networkOf(slot.contact) == mine)

    SourceNetwork.withoutScope(contact.address.ip).isLAN ||
    neighbours(buckets(index)) < MaxPerNetworkInBucket && buckets.map(neighbours).sum < MaxPerNetwork

  /** The node of our own chain whose place in this bucket another one can have now: the one of the same network, or
    * else the last that came. So the others keep their places.
    */
  private def turnFor(index: Int, contact: Contact, now: Long): Option[Slot] =
    val bucket = buckets(index)
    val ours = bucket.entries.filter(_.ours)
    ours
      .find(slot => networkOf(slot.contact) == networkOf(contact))
      .orElse(ours.lastOption)
      .filter(out =>
        !bucket.turnedAt.exists(now - _ < TurnInterval.toNanos) && reserveHasRoom(index, contact, Some(out))
      )

  /** Whether one more node of our own chain may have a reserved place in this bucket, without the node that leaves. */
  private def reserveHasRoom(index: Int, contact: Contact, leaving: Option[Slot] = None): Boolean =
    val mine = networkOf(contact)
    def ours(slots: Vector[Slot]) = slots.filter(slot => slot.ours && !leaving.contains(slot))
    val inBucket = ours(buckets(index).entries)
    def neighbours(slots: Vector[Slot]): Int = slots.count(slot => networkOf(slot.contact) == mine)

    inBucket.size < MaxReservedInBucket &&
    (SourceNetwork.withoutScope(contact.address.ip).isLAN ||
      neighbours(inBucket) < MaxReservedPerNetworkInBucket &&
      neighbours(ours(entries)) < MaxReservedPerNetwork)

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

  /** The places of a bucket that nodes of our own chain can take from strangers. */
  val MaxReservedInBucket: Int = BucketSize / 2

  /** How many nodes of our own chain one network has in a bucket, and in the table, when there is no reserved place for
    * another one of them.
    */
  val MaxReservedPerNetworkInBucket: Int = 1
  val MaxReservedPerNetwork: Int = 3

  /** Successful checks after which a node gives way only to one that has answered for long too. A full table checks
    * each node about three times an hour.
    */
  val LongAnswering: Int = 3

  /** How long the reserved place that goes round is kept at least. */
  val TurnInterval: FiniteDuration = 10.minutes

  /** The longest time between two checks of nodes that are new, have moved or failed their last check. */
  val UnsettledInterval: FiniteDuration = 3.seconds

  /** The longest time between two checks of the other nodes. */
  val SettledInterval: FiniteDuration = 9.seconds

  /** How many nodes of one network a bucket takes, replacements included. A network is a /24, of IPv4 and of IPv6
    * alike, as in go-ethereum. For IPv6 that is a provider's whole allocation, or several.
    */
  val MaxPerNetworkInBucket: Int = 2

  /** How many nodes of one network the table takes, replacements included. */
  val MaxPerNetwork: Int = 10

  /** Failed FINDNODE requests in a row after which a node loses its place. */
  val MaxFindNodeFailures: Int = 5

  private val MinEntriesToSpareOne = BucketSize / 4
  private val FailureDivisor = 3

  def empty(localNodeId: NodeId): NodeTable =
    NodeTable(localNodeId, Vector.fill(BucketCount)(Bucket(Vector.empty, Vector.empty)), Set.empty, None, None)

  /** How we came to know a node, with what is needed to tell whether to believe the address it is said to have. Nodes
    * of the local network are exempt from the limits, so nobody else may add any.
    */
  enum Source:
    /** From our own settings, from the nodes known from the last run, or from discv4, which has applied the relay rule.
      */
    case Configured

    /** From a public list, as in DNS. It has no local addresses. */
    case Published

    /** From the NODES answer of the node at `sender`, also if the record is its own. */
    case Relayed(sender: InetAddress)

    /** From the node itself, in a handshake that came from `observed`. If its record names an address, it must be that
      * one ([[Node.Address.ofAnswer]]). Its record then counts even if its sequence number went back.
      */
    case Inbound(observed: InetSocketAddress)

    private[NodeTable] def vouchesFor(contact: Contact): Boolean = this match
      case Configured      => true
      case Published       => !SourceNetwork.withoutScope(contact.address.ip).isLAN
      case Relayed(sender) => contact.isAtItsRecordsAddress && contact.mayComeFrom(sender)
      case Inbound(observed) =>
        contact.isAt(observed.getAddress, observed.getPort) &&
        contact.record.exists(r => Node.Address.ofAnswer(r, observed).ip == observed.getAddress)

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
    * @param findNodeFailures
    *   FINDNODE requests in a row without a useful answer
    * @param ours
    *   it is of our own chain, and has answered at this address
    * @param isCaller
    *   it contacted us before we asked it anything
    */
  final private[v5] case class Slot(
      contact: Contact,
      checks: Int = 0,
      live: Boolean = false,
      settled: Boolean = false,
      findNodeFailures: Int = 0,
      ours: Boolean = false,
      isCaller: Boolean = false
  ):
    def updated(newer: Contact): Slot =
      if newer.hasSameEndpoint(contact) then copy(contact = newer)
      else copy(contact = newer, live = false, settled = false, findNodeFailures = 0, ours = false)

  /** Replacements are in the order of their arrival.
    *
    * @param turnedAt
    *   when the reserved place that goes round last did
    */
  final private[v5] case class Bucket(
      entries: Vector[Slot],
      replacements: Vector[Slot],
      turnedAt: Option[Long] = None
  ):
    def all: Vector[Slot] = entries ++ replacements

    def find(id: NodeId): Option[Slot] = all.find(_.contact.id == id)

    /** The entry of this node, if it is still at the address in `contact`. */
    def entryAt(contact: Contact): Option[Slot] =
      entries.find(s => s.contact.id == contact.id && s.contact.hasSameEndpoint(contact))

    def map(change: Slot => Slot): Bucket =
      copy(entries = entries.map(change), replacements = replacements.map(change))

    def replace(slot: Slot): Bucket = map(s => if s.contact.id == slot.contact.id then slot else s)

    /** With this replacement in the place of that entry, which becomes a replacement and is new again if it comes back.
      */
    def swapped(replacement: NodeId, entry: Slot): Bucket =
      val (in, waiting) = replacements.partition(_.contact.id == replacement)
      copy(entries.filterNot(_.contact.id == entry.contact.id) ++ in, waiting)
        .withReplacement(Slot(entry.contact, isCaller = entry.isCaller))

    /** The oldest replacement makes room for a new one. */
    def withReplacement(slot: Slot): Bucket =
      copy(replacements = (replacements :+ slot).takeRight(MaxReplacements))

    /** Without this entry; a replacement takes its place. */
    def withoutEntry(slot: Slot, random: Random): Bucket =
      val next = pick(replacements, random)
      copy(
        entries.filterNot(_.contact.id == slot.contact.id) ++ next,
        replacements.filterNot(next.contains)
      )

  /** The lowest bucket has all distances up to 240, where hardly any node is. */
  private def indexOfDistance(distance: Int): Int = math.max(0, distance - (256 - BucketCount + 1))

  private def supersedes(contact: Contact, known: Contact, source: Source): Boolean = source match
    case Source.Inbound(_) => contact != known
    case _                 => contact.isNewerThan(known)

  private def isUsable(contact: Contact): Boolean =
    contact.address.udpPort > 0 && contact.mayComeFrom(contact.address.ip)

  private def networkOf(contact: Contact): ByteVector = SourceNetwork.slash24(contact.address.ip)

  /** The record, if it names the address we check the node at, and none that `asker` may not hear of.
    *
    * We vouch for one thing: the node answers at the address we check. If the record names an IPv4 and an IPv6 address,
    * the other one is what the node says of itself, under its signature. We cannot leave it out, as that would break
    * the signature. go-ethereum (v1.17.12) likewise checks one of the two and passes on the record as it is, but looks
    * only at that one to decide whether the asker may hear of it.
    */
  private def relayableRecord(contact: Contact, asker: InetAddress): Option[EthereumNodeRecord] =
    import EthereumNodeRecord.Keys
    contact.record.filter { record =>
      val addresses = Node.Address.allFromEnr(record)
      contact.isAtItsRecordsAddress && addresses.forall(Contact.mayPassOn(asker, _)) &&
      // One without a port is not among them.
      List(Keys.ip, Keys.ip6).count(record.content.attrs.contains) == addresses.size
    }

  private def pick[A](from: Vector[A], random: Random): Option[A] =
    Option.when(from.nonEmpty)(from(random.nextInt(from.size)))
