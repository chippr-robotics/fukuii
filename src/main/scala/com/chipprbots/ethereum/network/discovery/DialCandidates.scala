package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Ref
import cats.effect.std.Semaphore
import cats.syntax.all.*

import scala.annotation.tailrec
import scala.collection.immutable.Queue
import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.ethereum.AddressLimits
import com.chipprbots.scalanet.discovery.ethereum.AddressTally

import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.network.discovery.NodeSource.Found

/** Nodes to dial that wait for somebody who wants one: a bounded queue for each protocol, emptied in turn, so that
  * neither protocol starves the other.
  *
  * A node that both protocols found is dialled once: it waits in one of the queues only, and is always given out at the
  * same address, the one in the record with the highest sequence number. The dialler skips an address it is dialling or
  * connected to.
  *
  * Within [[DialCandidates.AdmissionTime]], at most two nodes of one address and four of one network become candidates
  * ([[AddressLimits.Dialling]]), whichever protocol finds them; one that waits for longer than that is dropped. A node
  * that was given out is not offered again for [[DialCandidates.RetryAfter]]. Offer only nodes that have answered at
  * their address.
  */
final class DialCandidates private (
    state: Ref[IO, DialCandidates.State],
    room: Map[Protocol, Semaphore[IO]],
    waiting: Semaphore[IO]
):
  import DialCandidates.*

  /** Add a node. Waits while the queue of this protocol is full. False, at once, if the node is not taken: it waits
    * already, was given out a moment ago, or there are enough of its network.
    */
  def offer(protocol: Protocol, found: Found): IO[Boolean] =
    consider(_.learn(found, _)).flatMap {
      case false => IO.pure(false)
      case true =>
        IO.uncancelable { poll =>
          // Things may have changed while we waited.
          poll(room(protocol).acquire) >> consider { (s, now) =>
            s.learn(found, now) match
              case (learned, true) => (learned.add(protocol, found.node.id), true)
              case refused         => refused
          }.flatTap(if _ then waiting.release else room(protocol).release)
        }
    }

  /** Wait until the queue of this protocol has room: as long as it has none, nobody needs more nodes. */
  def awaitRoom(protocol: Protocol): IO[Unit] = room(protocol).permit.surround(IO.unit)

  /** Take a node, as soon as there is one. */
  def take: IO[Node] =
    IO.uncancelable { poll =>
      poll(waiting.acquire) >> now.flatMap(time => state.modify(_.next(time))).flatMap { case (protocol, node) =>
        room(protocol).release.as(node)
      }
    }.flatMap(_.fold(take)(IO.pure))

  private def consider(change: (State, Long) => (State, Boolean)): IO[Boolean] =
    now.flatMap(time => state.modify(change(_, time)))

object DialCandidates:
  /** How many nodes to remember, configured ones not counted. No more are taken until the time of the oldest is over,
    * so that none is counted for less than [[AdmissionTime]].
    */
  private[discovery] val MaxRemembered: Int = 4096

  /** How long a node counts for the limits of its address and network, and how long it can wait. */
  val AdmissionTime: FiniteDuration = 30.minutes

  /** How long not to offer a node again that was given out. */
  val RetryAfter: FiniteDuration = 1.minute

  private val now: IO[Long] = IO.monotonic.map(_.toNanos)

  /** @param isConfigured
    *   bootstrap, static and trusted nodes, by id, for which there are no limits
    */
  def apply(capacity: Int, isConfigured: ByteString => Boolean = _ => false): IO[DialCandidates] =
    for
      state <- Ref[IO].of(State.empty(isConfigured))
      room <- Protocol.values.toList.traverse(p => Semaphore[IO](capacity.toLong).map(p -> _))
      waiting <- Semaphore[IO](0L)
    yield new DialCandidates(state, room.toMap, waiting)

  /** The place of a node in a queue. It is void when the node is forgotten, also if it is admitted again later. */
  final private[discovery] case class Place(id: ByteString, admittedAt: Long)

  /** A node we remember.
    *
    * @param found
    *   what we know best of it
    * @param takenAt
    *   when it was given out last
    * @param isCounted
    *   whether the tally has its address. Remembered here, as a node can be configured later, or not any more.
    * @param isWaiting
    *   whether it is in a queue
    */
  final private[discovery] case class Known(
      found: Found,
      admittedAt: Long,
      isCounted: Boolean,
      isWaiting: Boolean = false,
      takenAt: Option[Long] = None
  )

  /** @param known
    *   the nodes we remember
    * @param order
    *   their ids, each once, in the order of admission
    * @param tally
    *   their addresses
    * @param turn
    *   the protocol whose turn it is
    */
  final private[discovery] case class State(
      queues: Map[Protocol, Queue[Place]],
      known: Map[ByteString, Known],
      order: Queue[ByteString],
      tally: AddressTally,
      turn: Protocol,
      isConfigured: ByteString => Boolean
  ):
    /** Remember what is new about this node, and say whether it can be a candidate now. */
    def learn(found: Found, now: Long): (State, Boolean) =
      val id = found.node.id
      val current = withoutExpired(now)
      current.known.get(id) match
        case Some(before) =>
          val isDue = !before.isWaiting && !before.takenAt.exists(now - _ < RetryAfter.toNanos)
          (current.updated(before, found), isDue)
        case None if !isConfigured(id) && !current.hasRoomFor(found.node) => (current, false)
        case None =>
          val node = Known(found, now, isCounted = !isConfigured(id))
          val admitted = current.copy(
            known = current.known.updated(id, node),
            order = current.order :+ id,
            tally = if node.isCounted then current.tally.add(found.node.addr) else current.tally
          )
          (admitted, true)

    private def hasRoomFor(node: Node): Boolean = known.size < MaxRemembered && tally.hasRoom(node.addr)

    /** The better of two sightings, unless there is no room at the address of the new one. */
    private def updated(before: Known, seen: Found): State =
      val id = seen.node.id
      val better = Found.merge(before.found, seen)
      if better == before.found then this
      else
        val without = tallyWithout(before)
        val ip = better.node.addr
        if isConfigured(id) then
          copy(known = known.updated(id, before.copy(found = better, isCounted = false)), tally = without)
        else if without.hasRoom(ip) then
          copy(known = known.updated(id, before.copy(found = better, isCounted = true)), tally = without.add(ip))
        else this

    private def tallyWithout(node: Known): AddressTally =
      if node.isCounted then tally.remove(node.found.node.addr) else tally

    /** Without those whose time is over, whether or not they wait. */
    @tailrec private def withoutExpired(now: Long): State =
      order.headOption.flatMap(known.get) match
        case Some(oldest) if now - oldest.admittedAt >= AdmissionTime.toNanos =>
          val (id, rest) = order.dequeue
          copy(known = known - id, order = rest, tally = tallyWithout(oldest)).withoutExpired(now)
        case _ => this

    /** Put this node, which [[learn]] has just taken, into the queue. */
    def add(protocol: Protocol, id: ByteString): State =
      known.get(id).fold(this) { node =>
        copy(
          queues = queues.updated(protocol, queues(protocol) :+ Place(id, node.admittedAt)),
          known = known.updated(id, node.copy(isWaiting = true))
        )
      }

    /** The protocol whose queue has one place less now, and the node that was there, unless its time is over. There
      * must be a place in one of the queues.
      */
    def next(now: Long): (State, (Protocol, Option[Node])) =
      val current = withoutExpired(now)
      val other = Protocol.values.find(_ != turn).getOrElse(turn)
      val protocol = if queues(turn).nonEmpty then turn else other
      val (place, rest) = queues(protocol).dequeue
      val taken = current.known
        .get(place.id)
        .filter(_.admittedAt == place.admittedAt)
        .map(_.copy(isWaiting = false, takenAt = Some(now)))
      val after = current.copy(
        queues = queues.updated(protocol, rest),
        turn = if protocol == turn then other else turn,
        known = taken.fold(current.known)(current.known.updated(place.id, _))
      )
      (after, (protocol, taken.map(_.found.node)))

  private[discovery] object State:
    def empty(isConfigured: ByteString => Boolean = _ => false): State =
      State(
        queues = Protocol.values.map(_ -> Queue.empty[Place]).toMap,
        known = Map.empty,
        order = Queue.empty,
        tally = AddressLimits.Dialling.empty,
        turn = Protocol.Discv4,
        isConfigured = isConfigured
      )
