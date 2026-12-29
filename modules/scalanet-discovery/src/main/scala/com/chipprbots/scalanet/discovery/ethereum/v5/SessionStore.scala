package com.chipprbots.scalanet.discovery.ethereum.v5

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration.*

import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import scodec.bits.ByteVector

/** The sessions and the open challenges of the discv5 endpoint, both bounded.
  *
  *   - At most `maxSessions` sessions, each with a node at an address; the least recently used one makes room for a new
  *     one. A session at another address leaves the first alone: the address may be an old one, or somebody else's, and
  *     the keys of a session we start are unproven until an answer comes.
  *   - At most [[SessionStore.MaxSessionsPerNode]] of them with one node, so that a node cannot fill the store by
  *     changing its address.
  *   - At most `maxChallenges` open challenges, each open for `challengeTtl`; the oldest one makes room for a new one.
  *
  * Safe to use from several threads. One lock covers both maps, is held for map operations only, and no cryptography
  * runs under it.
  *
  * @param nanoTime
  *   the clock, in nanoseconds; only differences are used
  * @param randomBytes
  *   the source of the random part of message nonces
  */
final class SessionStore(
    maxSessions: Int = SessionStore.DefaultMaxSessions,
    maxChallenges: Int = SessionStore.DefaultMaxChallenges,
    challengeTtl: FiniteDuration = SessionStore.DefaultChallengeTtl,
    nanoTime: () => Long = () => System.nanoTime(),
    randomBytes: Int => ByteVector = Session.randomBytes
):
  import SessionStore.*

  require(maxSessions > 0, "maxSessions must be positive")
  require(maxChallenges > 0, "maxChallenges must be positive")

  private val sessions = BoundedMap[Session.SessionId, ActiveSession](maxSessions, touchOnGet = true)
  // Kept in the order they were opened. They all live equally long, so the expired ones are at the front.
  private val challenges = BoundedMap[Session.SessionId, OpenChallenge](maxChallenges, touchOnGet = false)

  /** The session with this node at this address, if there is one; counts as a use of it. */
  def session(id: Session.SessionId): Option[ActiveSession] = synchronized {
    sessions.get(id)
  }

  /** A session with these keys, not in use yet: see [[useSession]]. */
  def newSession(keys: Session.Keys, record: Option[EthereumNodeRecord]): ActiveSession =
    new ActiveSession(keys, record, randomBytes)

  /** Use a session that we started ourselves, by answering a challenge. It replaces the one with the node at this
    * address.
    *
    * A challenge of ours to the node stays open: when both nodes start at once, its answer is still to come, and
    * without the challenge each would drop the handshake of the other.
    */
  def useSession(id: Session.SessionId, session: ActiveSession): Unit = synchronized {
    sessions.put(id, session)
    sessions.keepNewest(MaxSessionsPerNode)(_.nodeId == id.nodeId)
  }

  /** Start a session with these keys, from a handshake that answers our challenge, which is over with that. It replaces
    * the one with the node at this address.
    */
  def startSession(
      id: Session.SessionId,
      keys: Session.Keys,
      record: Option[EthereumNodeRecord] = None
  ): ActiveSession = synchronized {
    val session = newSession(keys, record)
    useSession(id, session)
    challenges.remove(id)
    session
  }

  /** The challenge this node at this address still has time to answer. */
  def challenge(id: Session.SessionId): Option[Challenge] = synchronized {
    dropExpired()
    challenges.get(id).map(_.challenge)
  }

  /** Remember a challenge that is about to be sent. Its time starts now. */
  def openChallenge(id: Session.SessionId, challenge: Challenge): Unit = synchronized {
    dropExpired()
    challenges.put(id, OpenChallenge(challenge, nanoTime()))
  }

  /** We are about to send a PING with this request id in the session. */
  def awaitPong(session: ActiveSession, requestId: ByteVector): Unit =
    session.awaitedPong.set(Some(AwaitedPong(requestId, nanoTime())))

  def isAwaitingPong(session: ActiveSession): Boolean = session.awaitedPong.get.exists(isOpen)

  /** Whether a PONG with this request id, received in the session, is the one awaited there. It counts once. */
  def pongArrived(session: ActiveSession, requestId: ByteVector): Boolean =
    val awaited = session.awaitedPong.get
    awaited.exists(a => a.requestId == requestId && isOpen(a)) && session.awaitedPong.compareAndSet(awaited, None)

  private def isOpen(awaited: AwaitedPong): Boolean = nanoTime() - awaited.since < PongTimeout.toNanos

  def sessionCount: Int = synchronized(sessions.size)

  def challengeCount: Int = synchronized(challenges.size)

  private def dropExpired(): Unit =
    val now = nanoTime()
    challenges.removeOldestWhile(open => now - open.openedAt >= challengeTtl.toNanos)

object SessionStore:
  val DefaultMaxSessions: Int = 1024

  /** Room for a node that moves, or has an IPv4 and an IPv6 address, and a few addresses more. */
  val MaxSessionsPerNode: Int = 4

  /** Enough that a stream of packets from made-up addresses does not push out a challenge before its answer had time to
    * arrive.
    */
  val DefaultMaxChallenges: Int = 16384
  val DefaultChallengeTtl: FiniteDuration = 1.second

  /** A WHOAREYOU we sent.
    *
    * @param data
    *   the unmasked packet, `masking-iv || static-header || authdata`: input to the id signature and salt of the keys
    * @param wire
    *   the packet as sent, to send the same challenge again while it is open
    * @param record
    *   the record we held of the node, whose sequence number the challenge carries. A node with no newer record leaves
    *   it out of its handshake, which is then checked against this one.
    */
  final case class Challenge(data: ByteVector, wire: ByteVector, record: Option[EthereumNodeRecord])

  /** How long an answer to a PING of ours counts, the delay before we send it included. */
  val PongTimeout: FiniteDuration = 5.seconds

  final private[v5] case class AwaitedPong(requestId: ByteVector, since: Long)

  final private case class OpenChallenge(challenge: Challenge, openedAt: Long)

  /** The keys of one completed handshake, and the message nonces used with them.
    *
    * A nonce must never repeat under a key, so it starts with a counter; the rest is random, as the specification
    * recommends.
    *
    * @param record
    *   the node's record as checked in the handshake
    */
  final class ActiveSession private[v5] (
      val keys: Session.Keys,
      val record: Option[EthereumNodeRecord],
      randomBytes: Int => ByteVector
  ):
    private[v5] val awaitedPong = new AtomicReference[Option[AwaitedPong]](None)
    private val messagesSent = new AtomicInteger(0)

    def nextNonce(): ByteVector =
      val counter = ByteVector.fromInt(messagesSent.incrementAndGet())
      counter ++ randomBytes(Packet.NonceSize - counter.size.toInt)
