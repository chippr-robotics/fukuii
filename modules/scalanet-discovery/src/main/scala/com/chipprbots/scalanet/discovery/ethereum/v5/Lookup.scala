package com.chipprbots.scalanet.discovery.ethereum.v5

import com.chipprbots.scalanet.discovery.ethereum.{AddressLimits, AddressTally}

/** A search for the nodes closest to `target`, as go-ethereum does it: ask the closest nodes known that were not asked
  * yet, [[Lookup.Parallelism]] at a time, until all of the [[Lookup.ResultSize]] closest have been asked.
  *
  * Pure: the caller sends what [[next]] gives and reports each outcome with [[answered]] or [[failed]]. However peers
  * answer, a lookup makes at most [[Lookup.MaxQueries]] queries, only a few of them to one address or network
  * ([[Lookup.QueryLimits]]), and takes a bounded number of nodes from each answer.
  *
  * @param seeds
  *   nodes to ask first, however far from the target they are
  *
  * @param closest
  *   the closest nodes found, closest first, within [[Lookup.ResultLimits]]
  * @param seen
  *   all nodes found, which do not count as new again, and ourselves
  * @param asked
  *   nodes asked, whether or not they have answered
  * @param inFlight
  *   the query to each node that has not answered yet
  * @param queried
  *   where the queries went
  */
final case class Lookup private (
    target: NodeId,
    seeds: Vector[Contact],
    closest: Vector[Contact],
    seen: Set[NodeId],
    asked: Set[NodeId],
    inFlight: Map[NodeId, Lookup.Query],
    queried: AddressTally
):
  import Lookup.*

  /** The queries to send now. */
  def next: (Lookup, List[Query]) =
    val room = math.min(Parallelism - inFlight.size, MaxQueries - asked.size)
    val (counted, chosen) =
      (seeds ++ closest).distinctBy(_.id).filterNot(c => asked(c.id)).foldLeft((queried, Vector.empty[Contact])) {
        case ((tally, queue), c) =>
          val ip = c.address.ip
          if queue.size < room && tally.hasRoom(ip) then (tally.add(ip), queue :+ c) else (tally, queue)
      }
    val queries = chosen.map(c => Query(c, distances(target, c.id))).toList
    val started = copy(
      asked = asked ++ queries.map(_.contact.id),
      inFlight = inFlight ++ queries.map(q => q.contact.id -> q),
      queried = counted
    )
    (started, queries)

  /** The node answered with these nodes, whose records the caller has checked. Also returns those of them that are new
    * to this lookup. Left out are nodes at a distance we did not ask for, and local addresses from a node that is not
    * local itself. An answer nobody waits for changes nothing.
    */
  def answered(from: NodeId, nodes: Seq[Contact]): (Lookup, List[Contact]) =
    inFlight.get(from).fold((this, Nil)) { query =>
      val found = nodes
        .filter { c =>
          !seen(c.id) && query.distances.contains(NodeId.logDistance(from, c.id)) &&
          c.mayComeFrom(query.contact.address.ip)
        }
        .distinctBy(_.id)
        .sorted(using Contact.byDistanceTo(target))
        .take(ResultSize)
        .toList
      val lookup = copy(
        closest = closestOf(target, closest ++ found),
        seen = seen ++ found.map(_.id),
        inFlight = inFlight - from
      )
      (lookup, found)
    }

  /** The node did not answer. */
  def failed(node: NodeId): Lookup = copy(inFlight = inFlight - node)

  /** Whether there is nothing to wait for and nothing left to ask. */
  def isDone: Boolean = inFlight.isEmpty && next._2.isEmpty

object Lookup:
  /** Queries in flight at most. */
  val Parallelism: Int = 3

  /** How many of the closest nodes to look for, and to take from one answer. */
  val ResultSize: Int = 16

  /** How many of them may be at one address and in one network, so that one network cannot take the place of all
    * others.
    */
  val ResultLimits: AddressLimits = AddressLimits(perAddress = 1, perNetwork = 2)

  /** Distances asked for in one query. */
  val DistancesPerQuery: Int = 3

  /** Queries in one lookup at most. go-ethereum has no such limit; without it, someone who makes up ever closer nodes
    * keeps a lookup busy for as long as they like.
    */
  val MaxQueries: Int = 64

  /** Queries in one lookup to one address and to one network at most. Whoever answers can name any address, so it must
    * not get many queries because of that.
    */
  val QueryLimits: AddressLimits = AddressLimits(perAddress = 2, perNetwork = 8)

  /** Seeds in one lookup at most. */
  val MaxSeeds: Int = 4

  /** Ask `contact` for its nodes at these distances from itself. */
  final case class Query(contact: Contact, distances: List[Int])

  /** @param start
    *   nodes to start from. The closest [[ResultSize]] are used.
    * @param seeds
    *   nodes to ask in any case, the first [[MaxSeeds]] of them: nodes of our own chain, which are few among many and
    *   hardly ever the closest (spec 041, D5). Give different ones each time if there are more.
    */
  def apply(localNodeId: NodeId, target: NodeId, start: Seq[Contact], seeds: Seq[Contact]): Lookup =
    def others(contacts: Seq[Contact]) = contacts.filterNot(_.id == localNodeId).distinctBy(_.id).toVector
    val asked = others(seeds).take(MaxSeeds)
    val nodes = closestOf(target, others(asked ++ start))
    Lookup(
      target,
      asked,
      nodes,
      (asked ++ nodes).map(_.id).toSet + localNodeId,
      Set.empty,
      Map.empty,
      QueryLimits.empty
    )

  /** The distances from `node` at which the nodes near `target` are, the best first: for a log-distance of 255 between
    * the two, 255, 256 and 254.
    */
  def distances(target: NodeId, node: NodeId): List[Int] =
    val distance = NodeId.logDistance(target, node)
    val neighbours = Iterator.from(1).flatMap(i => List(distance + i, distance - i)).filter(d => d > 0 && d <= 256)
    distance :: neighbours.take(DistancesPerQuery - 1).toList

  private def closestOf(target: NodeId, nodes: Vector[Contact]): Vector[Contact] =
    nodes
      .sorted(using Contact.byDistanceTo(target))
      .foldLeft((ResultLimits.empty, Vector.empty[Contact])) { case ((tally, chosen), c) =>
        val ip = c.address.ip
        if chosen.size < ResultSize && tally.hasRoom(ip) then (tally.add(ip), chosen :+ c) else (tally, chosen)
      }
      ._2
