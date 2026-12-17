package com.chipprbots.ethereum.probe

import java.net.InetAddress
import java.security.SecureRandom
import java.util.Random

import org.bouncycastle.util.encoders.Hex

/** What a case saw the node do to the probe's connection (or, for discovery, to its datagram). */
sealed trait Outcome:
  def show: String

object Outcome:
  /** The node sent a Disconnect frame with this reason, then closed. */
  final case class Disconnected(reason: Long) extends Outcome:
    def show: String = s"disconnect(0x${reason.toHexString})"

  /** The node closed the TCP connection without a Disconnect frame. */
  final case class ClosedSilently(why: String = "") extends Outcome:
    def show: String = if why.isEmpty then "closed" else s"closed($why)"

  /** The connection stayed up and the node answered the sentinel Ping. */
  case object StaysOpen extends Outcome:
    def show: String = "open"

  /** The connection is still up but the node answered nothing, not even the sentinel Ping. */
  case object Stuck extends Outcome:
    def show: String = "stuck"

  /** UDP: the node sent something back. */
  final case class Replied(kind: String) extends Outcome:
    def show: String = s"replied($kind)"

  /** UDP: nothing came back inside the window. */
  case object NoReply extends Outcome:
    def show: String = "no-reply"

  /** The case could not reach the state it tests (the node never opened the exchange it needs). Counted, not failed. */
  final case class Inconclusive(why: String) extends Outcome:
    def show: String = s"inconclusive($why)"

/** The outcome the node's own code prescribes for a case (spec 037 T050). `describe` is what the report says. */
sealed trait Expect:
  def accepts(o: Outcome): Boolean
  def describe: String

object Expect:
  import Outcome.*

  /** A Disconnect frame with one of these reasons. */
  final case class DisconnectWith(reasons: Set[Long]) extends Expect:
    def accepts(o: Outcome): Boolean = o match
      case Disconnected(r) => reasons.contains(r)
      case _               => false
    def describe: String = s"disconnect(${reasons.toSeq.sorted.map(r => s"0x${r.toHexString}").mkString("|")})"

  /** The connection ends, with or without a Disconnect frame. */
  case object Closed extends Expect:
    def accepts(o: Outcome): Boolean = o match
      case _: Disconnected | _: ClosedSilently => true
      case _                                   => false
    def describe: String = "closed"

  /** The connection ends without a Disconnect frame (the node never got as far as sending one). */
  case object ClosedWithoutFrame extends Expect:
    def accepts(o: Outcome): Boolean = o.isInstanceOf[ClosedSilently]
    def describe: String = "closed-silently"

  /** The message is ignored and the connection is usable. */
  case object Open extends Expect:
    def accepts(o: Outcome): Boolean = o == StaysOpen
    def describe: String = "open"

  /** The connection stays up but the node answers nothing: it holds a read that cannot finish (no frame deadline). */
  case object Held extends Expect:
    def accepts(o: Outcome): Boolean = o == Stuck
    def describe: String = "held-open"

  /** UDP: no datagram comes back. */
  case object Silence extends Expect:
    def accepts(o: Outcome): Boolean = o == NoReply
    def describe: String = "no-reply"

  /** The node took a Disconnect: it ends the connection, or holds it silent until its poison-pill timer fires. */
  case object ClosedOrHeld extends Expect:
    def accepts(o: Outcome): Boolean = o match
      case _: Disconnected | _: ClosedSilently | Stuck => true
      case _                                           => false
    def describe: String = "closed-or-held"

  /** UDP: nothing, or a reply of any kind (a well-formed discv5 header may be answered with WHOAREYOU). */
  case object SilenceOrReply extends Expect:
    def accepts(o: Outcome): Boolean = o == NoReply || o.isInstanceOf[Replied]
    def describe: String = "no-reply-or-reply"

  /** UDP: among the datagrams that come back there is one of this kind (a node bonds back with its own Ping too). */
  final case class ReplyIncl(kind: String) extends Expect:
    def accepts(o: Outcome): Boolean = o match
      case Replied(k) => k.split('+').contains(kind)
      case _          => false
    def describe: String = s"replied($kind)"

/** What a case returns: what the node did, and the bytes the case sent (the reproducer). */
final case class CaseResult(
    outcome: Outcome,
    request: Array[Byte],
    observed: String = "",
    /** Set by a case whose expected outcome depends on what it generated (the node's decoders predict it). */
    expected: Option[Expect] = None
)

/** A case's context: the target, the seeded randomness and the means to open peers. */
final class CaseEnv(
    val target: Target,
    val rng: Random,
    val secureRandom: SecureRandom,
    val sourceIp: Option[InetAddress],
    val round: Int
):
  /** The eth version this round negotiates: 69 and 68 alternate, whichever the node offers. */
  def eth: Int =
    val offered = target.ethVersions
    if round % 2 == 0 && offered.contains(69) then 69 else if offered.contains(68) then 68 else offered.max

final case class ProbeCase(
    id: String,
    family: String,
    expect: Expect,
    body: CaseEnv => CaseResult,
    /** Run once per probe run, not once per round: it takes seconds (a timeout the node must hit). */
    oncePerRun: Boolean = false
)

/** The node under probe. `nodeId` is the 64-byte secp256k1 public key, hex (the enode's user part). */
final case class Target(
    host: String,
    port: Int,
    nodeId: String,
    profile: String,
    /** The eth versions and snap the node advertises, read from its Hello when the control peer connects. */
    ethVersions: Set[Int] = Set(68, 69),
    snap: Boolean = true
)

object Hexes:
  def hex(b: Array[Byte]): String = Hex.toHexString(b)

  /** The reproducer text: the first `max` bytes in hex, then the total length when cut. */
  def clipped(b: Array[Byte], max: Int = 4096): String =
    if b.length <= max then hex(b) else s"${hex(b.take(max))}...(+${b.length - max} bytes of ${b.length})"

object Seeds:
  /** A case's own seed: the run's seed, the round and the case id, so a case replays with the same bytes. */
  def forCase(seed: Long, round: Int, id: String): Long =
    var h = seed * 0x9e3779b97f4a7c15L + round.toLong * 0xbf58476d1ce4e5b9L
    id.foreach(c => h = (h ^ c.toLong) * 0x100000001b3L)
    h

  def random(seed: Long): Random = new Random(seed)

  /** A SecureRandom that is repeatable given the seed (SHA1PRNG seeded before its first use). */
  def secure(seed: Long): SecureRandom =
    val sr = SecureRandom.getInstance("SHA1PRNG")
    sr.setSeed(seed)
    sr

object Bytes:
  def random(rng: Random, n: Int): Array[Byte] =
    val a = new Array[Byte](n)
    rng.nextBytes(a)
    a

  def flip(a: Array[Byte], at: Int): Array[Byte] =
    val c = a.clone()
    if c.nonEmpty then c(math.floorMod(at, c.length)) = (c(math.floorMod(at, c.length)) ^ 0x01).toByte
    c

  /** RLP lists nested `depth` deep, built from the inside out (no recursion): `c1 c1 ... c0`. */
  def nestedLists(depth: Int): Array[Byte] =
    var cur: Array[Byte] = Array(0xc0.toByte)
    var i = 0
    while i < depth do
      cur = listOf(cur)
      i += 1
    cur

  /** One RLP list holding `payload` (already encoded items). */
  def listOf(payload: Array[Byte]): Array[Byte] =
    val n = payload.length
    if n < 56 then (0xc0 + n).toByte +: payload
    else
      val lenBytes = lengthBytes(n)
      ((0xf7 + lenBytes.length).toByte +: lenBytes) ++ payload

  def stringOf(payload: Array[Byte]): Array[Byte] =
    val n = payload.length
    if n == 1 && (payload(0) & 0xff) < 0x80 then payload
    else if n < 56 then (0x80 + n).toByte +: payload
    else
      val lenBytes = lengthBytes(n)
      ((0xb7 + lenBytes.length).toByte +: lenBytes) ++ payload

  private def lengthBytes(n: Int): Array[Byte] =
    val full = java.nio.ByteBuffer.allocate(4).putInt(n).array()
    full.dropWhile(_ == 0)

  /** An RLP unsigned integer, big-endian without leading zeros (0 is the empty string). */
  def uint(v: BigInt): Array[Byte] =
    if v.signum == 0 then Array(0x80.toByte)
    else stringOf(v.toByteArray.dropWhile(_ == 0))

  def concat(parts: Array[Byte]*): Array[Byte] = parts.foldLeft(Array.emptyByteArray)(_ ++ _)
