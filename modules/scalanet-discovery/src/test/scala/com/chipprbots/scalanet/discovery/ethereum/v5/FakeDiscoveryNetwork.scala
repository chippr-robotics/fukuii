package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetSocketAddress

import scala.collection.mutable
import scala.concurrent.duration.*

import cats.effect.IO
import com.chipprbots.scalanet.discovery.ethereum.v5.DiscoveryNetwork.{FoundNodes, PingResult}

/** Nodes that answer requests without packets or keys. For virtual time: not safe to use from several threads. */
class FakeDiscoveryNetwork(delay: () => FiniteDuration = () => 50.millis) extends DiscoveryNetwork:
  import FakeDiscoveryNetwork.*

  val peers: mutable.Map[NodeId, Peer] = mutable.Map.empty
  val calls: mutable.ArrayBuffer[Request] = mutable.ArrayBuffer.empty

  def join(contact: Contact, knows: => Vector[Contact] = Vector.empty): Peer =
    joinWith(contact)(distances =>
      val byDistance = knows.groupBy(c => NodeId.logDistance(contact.id, c.id))
      distances.toVector.flatMap(byDistance.getOrElse(_, Vector.empty))
    )

  /** With what the node knows at the distances it is asked for. */
  def joinWith(contact: Contact)(knownAt: List[Int] => Vector[Contact]): Peer =
    val peer = new Peer(contact, knownAt)
    peers.put(contact.id, peer)
    peer

  def to(id: NodeId): Vector[Request] = calls.filter(_.to == id).toVector

  private def request[A](kind: String, node: Contact)(answer: Peer => A): IO[CallResult[A]] =
    IO.monotonic.flatMap { now =>
      calls += Request(kind, node.id, now)
      peers.get(node.id).fold(Reaction.Silent)(_.reaction) match
        case Reaction.Unsendable => IO.pure(CallResult.NotSent)
        case Reaction.Silent     => IO.sleep(DiscoveryNetwork.DefaultRequestTimeout).as(CallResult.NoAnswer)
        case Reaction.Answers    => IO.sleep(delay()) >> IO(CallResult.Answered(answer(peers(node.id))))
    }

  override def ping(node: Contact): IO[CallResult[PingResult]] =
    request("ping", node)(peer => PingResult(peer.contact.record.fold(0L)(_.content.seq), Some(Us)))

  override def findNode(node: Contact, distances: List[Int]): IO[CallResult[FoundNodes]] =
    request("findNode", node) { peer =>
      FoundNodes(peer.knownAt(distances).take(16).map(checked), complete = true)
    }

  override def requestEnr(node: Contact): IO[CallResult[Option[CheckedNode]]] =
    request("requestEnr", node)(peer => peer.contact.record.map(_ => checked(peer.contact)))

object FakeDiscoveryNetwork:

  /** Where all of them see us. */
  val Us: InetSocketAddress = new InetSocketAddress("81.250.1.1", 30303)

  final case class Request(kind: String, to: NodeId, at: FiniteDuration)

  enum Reaction:
    case Answers, Silent, Unsendable

  final class Peer(var contact: Contact, val knownAt: List[Int] => Vector[Contact]):
    var reaction: Reaction = Reaction.Answers

  private def checked(contact: Contact): CheckedNode =
    CheckedNode(contact.id, contact.publicKey, contact.address, contact.record.get)
