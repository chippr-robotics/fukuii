package com.chipprbots.scalanet.discovery.ethereum.v5

/** A search for the nodes closest to `target`, as go-ethereum does it: ask the closest nodes known that were not asked
  * yet, [[Lookup.Parallelism]] at a time, until all of the [[Lookup.ResultSize]] closest have been asked.
  *
  * Pure: the caller sends what [[next]] gives and reports each outcome with [[answered]] or [[failed]]. However peers
  * answer, a lookup makes at most [[Lookup.MaxQueries]] queries and takes a bounded number of nodes from each answer.
  *
  * @param closest
  *   the closest nodes found, closest first
  * @param seen
  *   all nodes found, which do not count as new again, and ourselves
  * @param asked
  *   nodes asked, whether or not they have answered
  * @param inFlight
  *   the distances asked of each node that has not answered yet
  */
final case class Lookup private (
    target: NodeId,
    closest: Vector[Contact],
    seen: Set[NodeId],
    asked: Set[NodeId],
    inFlight: Map[NodeId, List[Int]]
):
  import Lookup.*

  /** The queries to send now. */
  def next: (Lookup, List[Query]) =
    val room = math.min(Parallelism - inFlight.size, MaxQueries - asked.size)
    val queries =
      closest.filterNot(c => asked(c.id)).take(room).map(c => Query(c, distances(target, c.id))).toList
    val started = copy(
      asked = asked ++ queries.map(_.contact.id),
      inFlight = inFlight ++ queries.map(q => q.contact.id -> q.distances)
    )
    (started, queries)

  /** The node answered with these nodes, whose records the caller has checked. Also returns those of them that are new
    * to this lookup. Nodes at a distance we did not ask for are left out. An answer nobody waits for changes nothing.
    */
  def answered(from: NodeId, nodes: Seq[Contact]): (Lookup, List[Contact]) =
    inFlight.get(from).fold((this, Nil)) { distances =>
      val found = nodes
        .filter(c => !seen(c.id) && distances.contains(NodeId.logDistance(from, c.id)))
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

  /** Distances asked for in one query. */
  val DistancesPerQuery: Int = 3

  /** Queries in one lookup at most. go-ethereum has no such limit; without it, someone who makes up ever closer nodes
    * keeps a lookup busy for as long as they like.
    */
  val MaxQueries: Int = 64

  /** Ask `contact` for its nodes at these distances from itself. */
  final case class Query(contact: Contact, distances: List[Int])

  /** @param start
    *   nodes to start from. The closest [[ResultSize]] are used.
    */
  def apply(localNodeId: NodeId, target: NodeId, start: Seq[Contact]): Lookup =
    val nodes = closestOf(target, start.filterNot(_.id == localNodeId).distinctBy(_.id).toVector)
    Lookup(target, nodes, nodes.map(_.id).toSet + localNodeId, Set.empty, Map.empty)

  /** The distances from `node` at which the nodes near `target` are, the best first: for a log-distance of 255 between
    * the two, 255, 256 and 254.
    */
  def distances(target: NodeId, node: NodeId): List[Int] =
    val distance = NodeId.logDistance(target, node)
    val neighbours = Iterator.from(1).flatMap(i => List(distance + i, distance - i)).filter(d => d > 0 && d <= 256)
    distance :: neighbours.take(DistancesPerQuery - 1).toList

  private def closestOf(target: NodeId, nodes: Vector[Contact]): Vector[Contact] =
    nodes.sorted(using Contact.byDistanceTo(target)).take(ResultSize)
