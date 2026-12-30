package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetSocketAddress

import scala.collection.mutable

import cats.effect.IO
import cats.effect.std.Queue
import cats.effect.std.unsafe.BoundedQueue
import scodec.bits.ByteVector

/** What happens to a request of ours, from the network thread to whoever waits for the answer. */
enum CallEvent:
  /** The node challenged the request, and the request went out again in a handshake. The answer may take as long as if
    * it had just been sent.
    */
  case HandshakeSent

  /** A packet of the answer: of the type that goes with the request, and from the node and address we asked. */
  case Answer(response: Payload.Response)

/** One request of ours, from before it is sent until it is answered or given up.
  *
  * @param nonce
  *   the nonce of the packet that carries it first; a challenge names the packet it is about by this
  */
final class Call private (
    val peer: Contact,
    val request: Payload.Request,
    val nonce: ByteVector,
    events: BoundedQueue[IO, CallEvent]
):
  /** The next event, whenever it comes. */
  def next: IO[CallEvent] = events.take

  /** Never blocks, from any thread. False if the call has as many events waiting as one can need. */
  private[v5] def offer(event: CallEvent): Boolean = events.unsafeTryOffer(event)

  private[v5] def isAnsweredBy(response: Payload.Response): Boolean =
    response.requestId == request.requestId && ((request, response) match
      case (_: Payload.Ping, _: Payload.Pong)                => true
      case (_: Payload.FindNode, _: Payload.Nodes)           => true
      case (_: Payload.TalkRequest, _: Payload.TalkResponse) => true
      case _                                                 => false
    )

object Call:
  /** The packets of the longest answer we take, and the handshake before it. */
  private[v5] val MaxEvents: Int = DiscoveryNetwork.MaxNodesPackets + 1

  def apply(peer: Contact, request: Payload.Request, nonce: ByteVector): IO[Call] =
    Queue.unsafeBounded[IO, CallEvent](MaxEvents).map(new Call(peer, request, nonce, _))

/** The requests of ours that wait for an answer: at most one for each node, and `maxCalls` in all.
  *
  * The caller registers a call before it sends the packet, so that no answer can overtake it, and removes it however it
  * ends. In between, the network thread finds it here. Safe to use from several threads; the lock is held for map
  * operations only.
  */
final class ActiveCalls(maxCalls: Int = ActiveCalls.DefaultMaxCalls):
  require(maxCalls > 0, "maxCalls must be positive")

  private val byNode = mutable.HashMap.empty[NodeId, Call]
  // The calls that may still answer a challenge.
  private val byNonce = mutable.HashMap.empty[ByteVector, Call]

  /** False, and nothing changes, if there is a call to this node already or no room. */
  def register(call: Call): Boolean = synchronized {
    val free = byNode.size < maxCalls && !byNode.contains(call.peer.id) && !byNonce.contains(call.nonce)
    if free then
      byNode.put(call.peer.id, call)
      byNonce.put(call.nonce, call)
    free
  }

  /** Does nothing if this very call is not registered. */
  def remove(call: Call): Unit = synchronized {
    if byNode.get(call.peer.id).exists(_ eq call) then
      byNode.remove(call.peer.id)
      byNonce.remove(call.nonce)
  }

  /** The call whose packet a challenge names, if it went to the address the challenge comes from. Whoever gets the call
    * answers the challenge: there is no second time. A challenge from elsewhere changes nothing.
    */
  def takeChallenge(nonce: ByteVector, source: InetSocketAddress): Option[Call] = synchronized {
    val call = byNonce.get(nonce).filter(_.peer.udpAddress == source)
    call.foreach(_ => byNonce.remove(nonce))
    call
  }

  /** Hand a response, received in the session with `from`, to the call it answers. False if there is none, or if the
    * call has had more packets than it takes.
    */
  def answered(from: Session.SessionId, response: Payload.Response): Boolean =
    synchronized(byNode.get(from.nodeId))
      .filter(call => call.peer.udpAddress == from.addr && call.isAnsweredBy(response))
      .exists(_.offer(CallEvent.Answer(response)))

  def size: Int = synchronized(byNode.size)

  /** How many calls may still answer a challenge. */
  private[v5] def challengeableCount: Int = synchronized(byNonce.size)

object ActiveCalls:
  /** Far more than lookups and checks have under way at a time. */
  val DefaultMaxCalls: Int = 256
