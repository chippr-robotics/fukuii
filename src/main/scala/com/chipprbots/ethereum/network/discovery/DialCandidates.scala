package com.chipprbots.ethereum.network.discovery

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Ref
import cats.effect.std.Semaphore
import cats.syntax.all.*

import scala.collection.immutable.Queue
import scala.collection.immutable.VectorMap

import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.network.discovery.NodeSource.Found

/** Nodes to dial that wait for somebody who wants one: a bounded queue for each protocol, emptied in turn, so that
  * neither protocol starves the other.
  *
  * A node that both protocols found is dialled once: it waits in one of the queues only, and is always given out at the
  * same address, the one in the record with the highest sequence number. The dialler skips an address it is dialling or
  * connected to.
  */
final class DialCandidates private (
    state: Ref[IO, DialCandidates.State],
    room: Map[Protocol, Semaphore[IO]],
    waiting: Semaphore[IO]
):

  /** Add a node. Waits while the queue of this protocol is full; does nothing if the node waits in the other one. */
  def offer(protocol: Protocol, found: Found): IO[Unit] =
    state
      .modify { s =>
        val learned = s.learn(found)
        (learned, learned.isWaitingElsewhere(protocol, found.node.id))
      }
      .flatMap {
        case true => IO.unit
        case false =>
          IO.uncancelable { poll =>
            poll(room(protocol).acquire) >> state
              .modify(s =>
                // The other protocol may have found it while we waited.
                if s.isWaitingElsewhere(protocol, found.node.id) then (s, false)
                else (s.add(protocol, found.node), true)
              )
              .ifM(waiting.release, room(protocol).release)
          }
      }

  /** Take a node, as soon as there is one. */
  def take: IO[Node] = IO.uncancelable { poll =>
    poll(waiting.acquire) >> state.modify(_.next).flatMap { case (protocol, node) =>
      room(protocol).release.as(node)
    }
  }

object DialCandidates:
  /** How many nodes to remember the best address of. */
  private[discovery] val MaxRemembered: Int = 4096

  def apply(capacity: Int): IO[DialCandidates] =
    for
      state <- Ref[IO].of(State(Protocol.values.map(_ -> Queue.empty[Node]).toMap))
      room <- Protocol.values.toList.traverse(p => Semaphore[IO](capacity.toLong).map(p -> _))
      waiting <- Semaphore[IO](0L)
    yield new DialCandidates(state, room.toMap, waiting)

  /** @param best
    *   what we know best of each node, the oldest first
    * @param turn
    *   the protocol whose turn it is
    */
  final private[discovery] case class State(
      queues: Map[Protocol, Queue[Node]],
      best: VectorMap[ByteString, Found] = VectorMap.empty,
      turn: Protocol = Protocol.Discv4
  ):
    def learn(found: Found): State =
      val id = found.node.id
      val better = best.get(id).fold(found)(known => if known.isNewerThan(found) then known else found)
      val updated = (best - id).updated(id, better)
      copy(best = if updated.size > MaxRemembered then updated.tail else updated)

    def isWaitingElsewhere(protocol: Protocol, id: ByteString): Boolean =
      queues.exists { case (other, nodes) => other != protocol && nodes.exists(_.id == id) }

    def add(protocol: Protocol, node: Node): State = copy(queues = queues.updated(protocol, queues(protocol) :+ node))

    /** There must be a node waiting. */
    def next: (State, (Protocol, Node)) =
      val other = Protocol.values.find(_ != turn).getOrElse(turn)
      val protocol = if queues(turn).nonEmpty then turn else other
      val (node, rest) = queues(protocol).dequeue
      val following = if protocol == turn then other else turn
      (
        copy(queues = queues.updated(protocol, rest), turn = following),
        (protocol, best.get(node.id).fold(node)(_.node))
      )
