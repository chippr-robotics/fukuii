package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetAddress
import java.security.MessageDigest

import scodec.bits.ByteVector

/** Limits how often something is done for each source network: an IPv4 /24, or an IPv6 /64 and, with a share
  * [[SourceLimiter.WideFactor]] times as large, the /48 around it, as one site often has a whole /48.
  *
  * There is no limit on all sources together. A source address can be made up, so whoever fills a common limit would
  * stop everybody else.
  *
  * The shares are a fixed table of `slots`, and a keyed hash assigns each network its slot. Many sources can therefore
  * neither use up memory nor push out, and so renew, a share that is used up. Two networks may have to share a slot;
  * which ones differs from one start to the next. Safe to use from several threads.
  */
final class SourceLimiter(
    rate: SourceLimiter.Rate,
    slots: Int = SourceLimiter.DefaultSlots,
    nanoTime: () => Long = () => System.nanoTime(),
    hashKey: ByteVector = Session.randomBytes(16)
):
  import SourceLimiter.*

  private val start = nanoTime()
  private val narrow = new Shares(rate, slots)
  private val wide = new Shares(rate.times(WideFactor), slots)
  private val hash = MessageDigest.getInstance("SHA-256")

  /** Whether `source` may do it now. A refusal uses up nothing. */
  def tryAcquire(source: InetAddress): Boolean = synchronized {
    val now = nanoTime() - start
    val slot = slotOf(SourceNetwork.narrow(source))
    val wideSlot = SourceNetwork.wide(source).map(slotOf)
    val allowed = narrow.isFree(slot, now) && wideSlot.forall(wide.isFree(_, now))
    if allowed then
      narrow.take(slot, now)
      wideSlot.foreach(wide.take(_, now))
    allowed
  }

  private def slotOf(network: ByteVector): Int =
    hash.update(hashKey.toArray)
    val digest = ByteVector.view(hash.digest(network.toArray))
    Math.floorMod(digest.take(4).toInt(), slots)

object SourceLimiter:
  val DefaultSlots: Int = 4096

  /** How much larger the share of an IPv6 /48 is than that of a /64. */
  val WideFactor: Int = 4

  /** `perSecond` on average, up to `burst` at once. */
  final case class Rate(perSecond: Int, burst: Int):
    require(perSecond > 0, "perSecond must be positive")
    require(burst > 0, "burst must be positive")

    def times(factor: Int): Rate = Rate(perSecond * factor, burst * factor)

  /** A token bucket per slot, each kept as the time at which it is full again. */
  final private class Shares(rate: Rate, slots: Int):
    private val nanosPerToken = 1_000_000_000L / rate.perSecond
    private val fullAt = new Array[Long](slots)

    def isFree(slot: Int, now: Long): Boolean = fullAt(slot) - now <= (rate.burst - 1) * nanosPerToken

    def take(slot: Int, now: Long): Unit = fullAt(slot) = math.max(fullAt(slot), now) + nanosPerToken

/** The network an address belongs to, as the leading bytes of the address. */
private[v5] object SourceNetwork:

  /** The /24 of an IPv4 address, the /64 of an IPv6 one. */
  def narrow(address: InetAddress): ByteVector =
    val bytes = ByteVector.view(address.getAddress)
    bytes.take(if bytes.size == 4L then 3L else 8L)

  /** The address without an IPv6 scope, which the address ranges cannot parse. */
  def withoutScope(address: InetAddress): InetAddress = InetAddress.getByAddress(address.getAddress)

  /** The /24, of IPv4 and of IPv6 alike, which go-ethereum's limits count by. */
  def slash24(address: InetAddress): ByteVector = ByteVector(address.getAddress.take(3))

  /** The /48 of an IPv6 address. */
  def wide(address: InetAddress): Option[ByteVector] =
    val bytes = ByteVector.view(address.getAddress)
    Option.when(bytes.size == 16L)(bytes.take(6L))

/** What the discv5 responder does for one source network at most.
  *
  * @param challenges
  *   WHOAREYOU packets sent. One is smaller than any packet that asks for it, so it is no use for amplification; the
  *   limit spares a network whose addresses someone makes up.
  * @param handshakes
  *   handshakes checked, each of which costs elliptic-curve operations on the network thread. A handshake proves only
  *   by its signature that its sender saw our challenge, so the cost of checking that is open to anyone who makes up a
  *   source address and asks for a challenge first.
  * @param requests
  *   requests answered, those that come within a handshake included
  */
final case class Discv5Limits(challenges: SourceLimiter, handshakes: SourceLimiter, requests: SourceLimiter)

object Discv5Limits:
  import SourceLimiter.Rate

  /** Room for a network that many nodes share, or that a whole test suite runs from, as hive's does. A handshake takes
    * about 2 ms to check and a forged one about 0.5 ms (measured on one desktop machine), so one network can keep the
    * network thread busy for a small part of its time only. All shares together are more than that thread can do, so
    * packets from many made-up addresses cannot use up the share of a network that sent nothing itself.
    */
  def default(nanoTime: () => Long = () => System.nanoTime()): Discv5Limits =
    Discv5Limits(
      challenges = new SourceLimiter(Rate(50, burst = 200), nanoTime = nanoTime),
      handshakes = new SourceLimiter(Rate(20, burst = 100), nanoTime = nanoTime),
      requests = new SourceLimiter(Rate(100, burst = 400), nanoTime = nanoTime)
    )
