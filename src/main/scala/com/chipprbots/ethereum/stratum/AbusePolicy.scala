package com.chipprbots.ethereum.stratum

import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.stratum.protocol.StratumError

/** An address block (`abuse.whitelist`), such as a farm's LAN: `198.51.100.0/24`, or one address with no `/`. */
final case class Cidr(network: InetAddress, prefix: Int):
  private val bytes = network.getAddress

  def contains(ip: InetAddress): Boolean =
    val other = ip.getAddress
    other.length == bytes.length && {
      val full = prefix / 8
      val rest = prefix % 8
      (0 until full).forall(i => other(i) == bytes(i)) &&
      (rest == 0 || ((other(full) ^ bytes(full)) & (0xff << (8 - rest)) & 0xff) == 0)
    }

  override def toString: String = s"${network.getHostAddress}/$prefix"

object Cidr:
  /** A CIDR block of an IP literal (never resolved, [[BlockedIPRegistry.canonical]]). Left: why it is not one. */
  def parse(raw: String): Either[String, Cidr] =
    val (addressText, prefixText) = raw.trim.split("/", 2) match
      case Array(a, p) => (a, Some(p))
      case Array(a)    => (a, None)
      case _           => (raw, None)
    for
      canonical <- BlockedIPRegistry.canonical(addressText).toRight(s"'$raw' is not an IP address or CIDR block")
      address = InetAddress.getByName(canonical) // a literal: no lookup
      bits = address.getAddress.length * 8
      prefix <- prefixText match
        case None => Right(bits)
        case Some(p) =>
          p.trim.toIntOption.filter(n => n >= 0 && n <= bits).toRight(s"'$raw': the prefix must be within 0 and $bits")
    yield Cidr(address, prefix)

/** `fukuii.mining.stratum.abuse` beyond S3's per-connection `malformed-limit` and `invalid-share-limit` (spec 031 S6,
  * research R-15).
  *
  * @param invalidRatio
  *   the share of invalid, low-difficulty and duplicate submits above which an IP address is struck, judged every
  *   `checkAfterShares` judged submits from it
  * @param malformedLimit
  *   malformed requests and unknown methods from one IP address in `window`, over all its connections, that strike it
  * @param busyLimit
  *   busy answers (error 26) to one IP address in `window` that throttle it: the server's capacity, so it never bans
  * @param authorizeFailureLimit
  *   bad logins (error 24) from one IP address in `window` that strike it
  * @param connectionRefusalLimit
  *   connections from one IP address refused at `max-connections-per-ip` in `window` that strike it
  * @param maxCoinbasesPerIp
  *   distinct login addresses one IP address may have logged in at once; one more is refused with error 27, so that one
  *   address cannot hold every `solo.max-coinbases` slot of a head. Whitelisted addresses are exempt
  * @param window
  *   the counting window of the counts above, and how long a strike, or a throttle, lasts
  * @param banDuration
  *   how long an automatic ban lasts
  * @param throttleDifficultyFactor
  *   a throttled session's share difficulty is raised by this factor (still capped at the network difficulty)
  * @param throttleSubmitsPerMinute
  *   the submits a throttled session may have verified per minute; one sooner is answered busy, unverified
  * @param whitelist
  *   address blocks never banned automatically (strikes stop at a disconnect), nor held to `maxCoinbasesPerIp`. Their
  *   shares are verified like any other
  * @param maxTracked
  *   the IP addresses scored at once, and the bans held; the least recently seen is forgotten past it
  */
final case class AbuseSettings(
    invalidRatio: Double = 0.3,
    checkAfterShares: Int = 30,
    malformedLimit: Int = 5,
    busyLimit: Int = 200,
    authorizeFailureLimit: Int = 10,
    connectionRefusalLimit: Int = 100,
    maxCoinbasesPerIp: Int = 8,
    window: FiniteDuration = 10.minutes,
    banDuration: FiniteDuration = 30.minutes,
    throttleDifficultyFactor: Int = 4,
    throttleSubmitsPerMinute: Int = 60,
    whitelist: Seq[Cidr] = Nil,
    maxTracked: Int = 100000
):
  /** The least time between two verified submits of a throttled session. */
  def throttleInterval: FiniteDuration = (60000L / throttleSubmitsPerMinute.max(1)).millis

/** What the policy does about a connection (research R-15): each strike against an IP address within `window` goes one
  * step further.
  */
enum AbuseAction(val label: String):
  /** Its sessions' difficulty is raised and their verified submits rate-capped for `window`. */
  case Throttle extends AbuseAction("throttle")

  /** The connection that caused the strike is closed. */
  case Disconnect extends AbuseAction("disconnect")

  /** Every connection from the address is closed, and new ones are refused until the ban ends. */
  case Ban extends AbuseAction("ban")

/** A ban key, as `admin_stratumBan` and `pool_bans` write it: `ip:<address>` or `login:<0x address>`. */
enum BanKey:
  case Ip(address: InetAddress)
  case Login(address: Address)

  def kind: String = this match
    case Ip(_)    => "ip"
    case Login(_) => "login"

  override def toString: String = this match
    case Ip(a)    => s"ip:${a.getHostAddress}"
    case Login(a) => s"login:${a.toString}"

object BanKey:
  private val LoginHex = "0x[0-9a-fA-F]{40}".r

  /** `ip:<IP literal>` (never resolved) or `login:<0x + 40 hex>`. Left: why it is not a key. */
  def parse(raw: String): Either[String, BanKey] =
    raw.trim.split(":", 2) match
      case Array("ip", ip) =>
        BlockedIPRegistry
          .canonical(ip)
          .map(c => Ip(InetAddress.getByName(c)))
          .toRight("an ip: key takes an IP address literal")
      case Array("login", login) if LoginHex.matches(login.trim) => Right(Login(Address(login.trim)))
      case Array("login", _) => Left("a login: key takes a 0x address of 40 hex digits")
      case _                 => Left("a key is ip:<address> or login:<0x address>")

/** A ban: its key, why, and until when (epoch millis). An admin ban is never lifted by the policy before `until`. */
final case class BanEntry(key: BanKey, reason: String, until: Long, admin: Boolean)

/** The abuse policy of the stratum server (spec 031 S6, research R-15): the memory across connections that S3's
  * per-connection limits lack (a client that reconnects starts S3's counts again, and this policy's not).
  *
  * **Scores, per remote IP address**, counted within `window`:
  *   - the ratio of invalid, low-difficulty and duplicate submits, judged every `check-after-shares` judged submits;
  *   - malformed requests and unknown methods (`malformed-limit`), over all the address's connections;
  *   - bad logins, error 24 (`authorize-failure-limit`);
  *   - connections refused at `max-connections-per-ip` (`connection-refusal-limit`);
  *   - a session closed for `invalid-share-limit` invalid submits in a row;
  *   - busy answers, error 26 (`busy-limit`): the server's capacity, not the client's fault, so it throttles and never
  *     strikes.
  *
  * An accepted share clears the address's malformed and bad-login counts, as it clears a session's (S3).
  *
  * **Escalation.** Each strike within `window` of the last goes one step further: throttle, then disconnect, then a ban
  * of `ban-duration`. A whitelisted address is never banned: its strikes stop at a disconnect.
  *
  * **Only IP addresses are banned automatically.** A login is an address anyone may type, so a client sending junk
  * under someone else's address must not get that address banned; `login:` bans come from the operator
  * (`admin_stratumBan`) only. An operator's ban applies to a whitelisted address too: it is an explicit act.
  *
  * **Bans take effect** at the accept (refused, `refused_ban`), at the login (a banned login gets error 24), and on the
  * connections open: each registers with [[register]], and a ban closes the ones it covers.
  *
  * **IPv6.** An IPv6 address is scored, banned and counted by its /64 ([[AbusePolicy.subject]]): one client is
  * routinely given a whole /64, and per-address keys would let it start afresh from each address in it.
  *
  * Every table is bounded by `max-tracked`, the least recently seen entry forgotten first; expiry is computed on read
  * against `now`, so no timer runs and a test's clock drives it all. Thread-safe: every method holds the policy's lock
  * briefly, and no callback is run under it.
  *
  * @param now
  *   the clock, epoch milliseconds
  * @param onAction
  *   each action taken, for `stratum_abuse_actions_total`
  */
final class AbusePolicy(
    val settings: AbuseSettings,
    now: () => Long = () => System.currentTimeMillis(),
    onAction: AbuseAction => Unit = StratumMetrics.abuseAction
):
  import AbusePolicy.*

  private val windowMillis = settings.window.toMillis

  private val scores = new BoundedMap[InetAddress, Score](settings.maxTracked)
  private val banned = new BoundedMap[BanKey, BanEntry](settings.maxTracked)
  private val live = ConcurrentHashMap.newKeySet[Live]()

  /** Whether `ip` is in `abuse.whitelist`. */
  def whitelisted(ip: InetAddress): Boolean = settings.whitelist.exists(_.contains(ip))

  // ── bans ──────────────────────────────────────────────────────────────────

  /** The ban of `key` in force, if any. */
  def banOf(key: BanKey): Option[BanEntry] = synchronized {
    val k = normalized(key)
    banned.get(k).flatMap { entry =>
      if entry.until > now() then Some(entry)
      else
        banned.remove(k)
        None
    }
  }

  /** Whether a connection from `ip` is refused at its accept. */
  def bannedIp(ip: InetAddress): Option[BanEntry] = banOf(BanKey.Ip(ip))

  /** Bans `key` for `duration`, and closes every connection open that it covers. An operator's ban. */
  def ban(key: BanKey, duration: FiniteDuration, reason: String): BanEntry =
    val k = normalized(key)
    val entry = synchronized {
      val e = BanEntry(k, reason, now() + duration.toMillis, admin = true)
      banned.put(k, e)
      e
    }
    kick(k, s"banned: $reason")
    entry

  /** Lifts the ban of `key`; whether there was one in force. Its scores start again. */
  def unban(key: BanKey): Boolean = synchronized {
    val k = normalized(key)
    val was = banOf(k).isDefined
    banned.remove(k)
    k match
      case BanKey.Ip(ip) => scores.remove(ip)
      case _             => ()
    was
  }

  /** The bans in force, the soonest to end first. */
  def bans: Seq[BanEntry] = synchronized {
    val t = now()
    banned.values.filter(_.until > t).toSeq.sortBy(_.until)
  }

  /** The bans in force of `kind` (`ip`, `login`): the `stratum_bans` gauge. */
  def banCount(kind: String): Int = bans.count(_.key.kind == kind)

  // ── the connections open ──────────────────────────────────────────────────

  /** A connection open from `ip`, whose login (if any) `login` reads, closed by `kick` with a reason. */
  def register(ip: InetAddress, login: () => Option[Address], kick: String => Unit): Live =
    val l = new Live(ip, login, kick)
    live.add(l)
    l

  def unregister(l: Live): Unit = live.remove(l): Unit

  private def kick(key: BanKey, reason: String): Unit =
    live.asScala.toSeq
      .filter(l =>
        key match
          case BanKey.Ip(ip)       => subject(l.ip) == ip
          case BanKey.Login(login) => l.login().contains(login)
      )
      .foreach(_.kick(reason))

  // ── logins ────────────────────────────────────────────────────────────────

  /** Whether a connection from `ip` may log in as `address`: refused with error 24 where the login is banned, and with
    * error 27 where `ip` already has `max-coinbases-per-ip` other addresses logged in (not for the whitelist).
    */
  def admitLogin(ip: InetAddress, address: Address): Option[StratumError] =
    banOf(BanKey.Login(address)) match
      case Some(entry)             => Some(StratumError.unauthorized(s"Login banned: ${entry.reason}"))
      case None if whitelisted(ip) => None
      case None =>
        val s = subject(ip)
        val others = live.asScala.iterator.filter(l => subject(l.ip) == s).flatMap(_.login()).toSet - address
        Option.when(others.size >= settings.maxCoinbasesPerIp)(
          StratumError.soloLimit(
            s"At most ${settings.maxCoinbasesPerIp} login addresses at once from one IP address on this node"
          )
        )

  // ── scores ────────────────────────────────────────────────────────────────

  /** A submit from `ip` judged `outcome`. */
  def onShare(ip: InetAddress, outcome: SubmitOutcome): Option[AbuseAction] =
    score(ip) { s =>
      outcome match
        case o if o.accepted =>
          s.shares += 1
          s.malformed = 0
          s.authFailures = 0
          ratio(s)
        case SubmitOutcome.Invalid | SubmitOutcome.LowDifficulty | SubmitOutcome.Duplicate =>
          s.shares += 1
          s.invalid += 1
          ratio(s)
        case SubmitOutcome.Busy =>
          s.busy += 1
          if s.busy >= settings.busyLimit then
            s.busy = 0
            Signal.Capacity
          else Signal.Nothing
        // stale is the network's pace, not the miner's fault; malformed is counted by onMalformed
        case _ => Signal.Nothing
    }

  /** A malformed request or an unknown method from `ip`. */
  def onMalformed(ip: InetAddress): Option[AbuseAction] =
    score(ip) { s =>
      s.malformed += 1
      if s.malformed >= settings.malformedLimit then
        s.malformed = 0
        Signal.Strike
      else Signal.Nothing
    }

  /** A bad login (error 24) from `ip`. */
  def onAuthorizeFailure(ip: InetAddress): Option[AbuseAction] =
    score(ip) { s =>
      s.authFailures += 1
      if s.authFailures >= settings.authorizeFailureLimit then
        s.authFailures = 0
        Signal.Strike
      else Signal.Nothing
    }

  /** A session from `ip` closed for `invalid-share-limit` invalid submits in a row. */
  def onInvalidRun(ip: InetAddress): Option[AbuseAction] = score(ip)(_ => Signal.Strike)

  /** A connection from `ip` refused at `max-connections-per-ip`. */
  def onConnectionRefused(ip: InetAddress): Option[AbuseAction] =
    score(ip) { s =>
      s.refusals += 1
      if s.refusals >= settings.connectionRefusalLimit then
        s.refusals = 0
        Signal.Strike
      else Signal.Nothing
    }

  /** Whether sessions from `ip` are throttled now. */
  def throttled(ip: InetAddress): Boolean = synchronized {
    scores.get(subject(ip)).exists(_.throttledUntil > now())
  }

  // the ratio, judged once check-after-shares submits are counted; the count then starts again
  private def ratio(s: Score): Signal =
    if s.shares < settings.checkAfterShares then Signal.Nothing
    else
      val over = s.invalid.toDouble / s.shares > settings.invalidRatio
      s.shares = 0
      s.invalid = 0
      if over then Signal.Strike else Signal.Nothing

  private def score(address: InetAddress)(update: Score => Signal): Option[AbuseAction] =
    val ip = subject(address)
    val (action, banned) = synchronized {
      val t = now()
      val s = scores.get(ip).getOrElse(new Score(t))
      scores.put(ip, s)
      if t - s.windowStart >= windowMillis then s.resetCounts(t)
      update(s) match
        case Signal.Nothing => (None, None)
        case Signal.Capacity =>
          s.throttledUntil = t + windowMillis
          (Some(AbuseAction.Throttle), None)
        case Signal.Strike =>
          if t - s.lastStrikeAt >= windowMillis then s.strikes = 0
          s.strikes += 1
          s.lastStrikeAt = t
          val action =
            if s.strikes == 1 then AbuseAction.Throttle
            else if s.strikes == 2 || whitelisted(address) then AbuseAction.Disconnect
            else AbuseAction.Ban
          s.throttledUntil = t + windowMillis
          if action == AbuseAction.Ban then
            val key = BanKey.Ip(ip)
            val entry = BanEntry(key, s"${s.strikes} abuse strikes", t + settings.banDuration.toMillis, admin = false)
            this.banned.put(key, entry)
            scores.remove(ip)
            (Some(action), Some(key))
          else (Some(action), None)
    }
    action.foreach(onAction)
    banned.foreach(key => kick(key, "banned for abuse"))
    action

object AbusePolicy:

  /** What the policy scores and bans for a remote address: an IPv4 address itself, an IPv6 address's /64. */
  def subject(ip: InetAddress): InetAddress = ip match
    case v6: java.net.Inet6Address => InetAddress.getByAddress(v6.getAddress.take(8) ++ new Array[Byte](8))
    case other                     => other

  private def normalized(key: BanKey): BanKey = key match
    case BanKey.Ip(ip) => BanKey.Ip(subject(ip))
    case login         => login

  /** A connection open: see [[AbusePolicy.register]]. Compared by identity. */
  final class Live(val ip: InetAddress, val login: () => Option[Address], val kick: String => Unit)

  private enum Signal:
    case Nothing, Capacity, Strike

  final private class Score(var windowStart: Long):
    var shares: Int = 0
    var invalid: Int = 0
    var malformed: Int = 0
    var authFailures: Int = 0
    var busy: Int = 0
    var refusals: Int = 0
    var strikes: Int = 0
    var lastStrikeAt: Long = Long.MinValue / 2
    var throttledUntil: Long = Long.MinValue

    def resetCounts(t: Long): Unit =
      windowStart = t
      shares = 0
      invalid = 0
      malformed = 0
      authFailures = 0
      busy = 0
      refusals = 0

  /** A map of at most `max` entries, the least recently touched forgotten first. Not thread-safe: the policy's lock. */
  final private class BoundedMap[K, V](max: Int):
    private val underlying = new BoundedMap.Lru[K, V](max)

    def get(k: K): Option[V] = Option(underlying.get(k))
    def put(k: K, v: V): Unit = underlying.put(k, v): Unit
    def remove(k: K): Unit = underlying.remove(k): Unit
    def values: Iterable[V] = underlying.values().asScala
    def size: Int = underlying.size()

  private object BoundedMap:
    final class Lru[K, V](max: Int) extends java.util.LinkedHashMap[K, V](16, 0.75f, true):
      override def removeEldestEntry(eldest: java.util.Map.Entry[K, V]): Boolean = size() > max
