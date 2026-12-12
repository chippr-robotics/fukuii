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
  *   `checkAfterShares` submits from it that were verified (stale and busy ones are not, so they cannot dilute it)
  * @param staleRatio
  *   the share of stale submits above which an IP address is struck, judged every `checkAfterShares` submits from it,
  *   stale ones included: a stale submit costs the server a lookup only, but a client that sends nothing else is not
  *   mining the jobs it is sent. A stale submit within a few seconds of a new head is not counted (the session's grace:
  *   a job lag or a reorg is not the miner's fault)
  * @param malformedLimit
  *   malformed requests and unknown methods from one IP address in `window`, over all its connections, that strike it
  * @param busyLimit
  *   busy answers (error 26) to one IP address in `window` that throttle it: the server's capacity, so it never bans.
  *   The busy answers of the throttle's own rate cap are not counted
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
  *   the submits a throttled session may have verified per minute; one sooner is answered busy, unverified. A cap per
  *   session, not per address
  * @param maxRequestsPerSecond
  *   the request lines one session may send a second, with a burst of twice that (a token bucket); one more is answered
  *   -1 unread. A session over it in several seconds in a row is closed, and its address struck
  * @param whitelist
  *   address blocks never banned automatically (strikes stop at a disconnect), nor held to `maxCoinbasesPerIp`. Their
  *   shares are verified like any other
  * @param maxTracked
  *   the IP addresses scored at once, and the bans held; the least recently seen is forgotten past it
  */
final case class AbuseSettings(
    invalidRatio: Double = 0.3,
    staleRatio: Double = 0.5,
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
    maxRequestsPerSecond: Int = 50,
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

/** A ban: its key, why, and until when (epoch millis). An admin ban is never lifted, replaced or shortened by the
  * policy: it is held apart from the automatic ones, and never forgotten for room.
  */
final case class BanEntry(key: BanKey, reason: String, until: Long, admin: Boolean)

/** The abuse policy of the stratum server (spec 031 S6, research R-15): the memory across connections that S3's
  * per-connection limits lack (a client that reconnects starts S3's counts again, and this policy's not).
  *
  * **Scores, per remote IP address**, counted within `window`:
  *   - the ratio of invalid, low-difficulty and duplicate submits to the verified ones, and of stale submits to all,
  *     each judged every `check-after-shares` of its submits. At most one strike a `window` comes from the ratios: a
  *     farm behind one address that a job lag or a reorg hits is throttled, never banned, by them;
  *   - malformed requests, unreadable lines and protocol violations (`malformed-limit`), over all the address's
  *     connections; an unknown method is not one, since miners probe for methods on each connect;
  *   - a session over `max-requests-per-second` in several seconds in a row;
  *   - bad logins, error 24 (`authorize-failure-limit`);
  *   - connections refused at `max-connections-per-ip` (`connection-refusal-limit`);
  *   - a session closed for `invalid-share-limit` invalid submits in a row;
  *   - busy answers, error 26 (`busy-limit`): the server's capacity, not the client's fault, so it throttles and never
  *     strikes. The busy answers of the throttle's own rate cap are not counted: they would throttle the throttled.
  *
  * An accepted share clears a session's error budgets (S3), never the address's counts: those end with `window`, or a
  * client could clear them with one share between bursts of junk on other connections.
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
  * **Collateral.** An address is what is scored and banned, so every client behind one NAT, or in one IPv6 /64, shares
  * the throttle and the ban that one of them earns. A TCP load balancer in front of the node makes every client one
  * address: no proxy protocol is read, and whitelisting the balancer turns automatic bans off for all of them.
  *
  * The automatic tables are bounded by `max-tracked`, the least recently seen entry forgotten first; the operator's
  * bans are never forgotten for room. Expiry is computed on read against `now`, so no timer runs and a test's clock
  * drives it all. Thread-safe: every method holds the policy's lock briefly, and no callback is run under it.
  *
  * @param now
  *   the clock, epoch milliseconds
  * @param onAction
  *   each action taken, for `stratum_abuse_actions_total`
  * @param maxAdminBans
  *   the operator's bans held at once ([[AbusePolicy.MaxAdminBans]]; smaller in tests)
  */
final class AbusePolicy(
    val settings: AbuseSettings,
    now: () => Long = () => System.currentTimeMillis(),
    onAction: AbuseAction => Unit = StratumMetrics.abuseAction,
    maxAdminBans: Int = AbusePolicy.MaxAdminBans
):
  import AbusePolicy.*

  private val windowMillis = settings.window.toMillis

  private val scores = new BoundedMap[InetAddress, Score](settings.maxTracked)
  // the policy's own bans, forgotten for room; the operator's, held apart and never forgotten (an auto ban never
  // replaces or shortens one)
  private val banned = new BoundedMap[BanKey, BanEntry](settings.maxTracked)
  private val adminBans = scala.collection.mutable.HashMap.empty[BanKey, BanEntry]
  private val live = ConcurrentHashMap.newKeySet[Live]()

  /** Whether `ip` is in `abuse.whitelist`. */
  def whitelisted(ip: InetAddress): Boolean = settings.whitelist.exists(_.contains(ip))

  // ── bans ──────────────────────────────────────────────────────────────────

  /** The ban of `key` in force, if any. */
  def banOf(key: BanKey): Option[BanEntry] = synchronized {
    val k = normalized(key)
    val t = now()
    val admin = adminBans.get(k).filter(_.until > t)
    if admin.isEmpty then adminBans.remove(k): Unit
    val auto = banned.get(k).filter(_.until > t)
    if auto.isEmpty then banned.remove(k)
    // the one that ends last; the operator's where both end together
    (admin ++ auto).maxByOption(e => (e.until, e.admin))
  }

  /** Whether a connection from `ip` is refused at its accept. */
  def bannedIp(ip: InetAddress): Option[BanEntry] = banOf(BanKey.Ip(ip))

  /** Bans `key` for `duration`, and closes every connection open that it covers. An operator's ban: it replaces the
    * operator's earlier ban of `key`, and the policy's own ban of it (so that the operator's duration is the one that
    * holds).
    */
  def ban(key: BanKey, duration: FiniteDuration, reason: String): BanEntry =
    tryBan(key, duration, reason).fold(why => throw new IllegalStateException(why), identity)

  /** [[ban]], refused (Left: why) where `maxAdminBans` other keys are banned by the operator already. */
  def tryBan(key: BanKey, duration: FiniteDuration, reason: String): Either[String, BanEntry] =
    val k = normalized(key)
    val made = synchronized {
      val t = now()
      // expired bans are purged only when the table is full: the cap counts bans in force
      if adminBans.size >= maxAdminBans then adminBans.filterInPlace((_, e) => e.until > t)
      if adminBans.size >= maxAdminBans && !adminBans.contains(k) then
        Left(s"$maxAdminBans keys are banned by the operator already: lift one first")
      else
        val e = BanEntry(k, reason, t + duration.toMillis, admin = true)
        adminBans.put(k, e)
        banned.remove(k)
        Right(e)
    }
    made.foreach { entry =>
      log.info(s"Stratum: $k banned by the operator until ${java.time.Instant.ofEpochMilli(entry.until)}: $reason")
      kick(k, "banned by the operator")
    }
    made

  /** Lifts the ban of `key`; whether there was one in force. Its scores start again. */
  def unban(key: BanKey): Boolean = synchronized {
    val k = normalized(key)
    val was = banOf(k).isDefined
    banned.remove(k)
    adminBans.remove(k)
    k match
      case BanKey.Ip(ip) => scores.remove(ip)
      case _             => ()
    was
  }

  /** The bans in force, the soonest to end first; equal ends in key order, so `pool_bans` pages a stable order. */
  def bans: Seq[BanEntry] =
    val held = synchronized {
      val t = now()
      // a key banned by both: the one that ends last, as banOf answers
      (adminBans.values ++ banned.values)
        .filter(_.until > t)
        .groupBy(_.key)
        .values
        .map(_.maxBy(e => (e.until, e.admin)))
        .toVector
    }
    held.sortBy(e => (e.until, e.key.toString))

  /** The keys of `kind` (`ip`, `login`) banned now: the `stratum_bans` gauge, counted without a sort. */
  def banCount(kind: String): Int = synchronized {
    val t = now()
    val admin = adminBans.valuesIterator.filter(e => e.until > t && e.key.kind == kind).map(_.key).toSet
    admin.size + banned.values.count(e => e.until > t && e.key.kind == kind && !admin(e.key))
  }

  // ── the connections open ──────────────────────────────────────────────────

  /** A connection open from `ip`, whose login (if any) `login` reads, closed by `kick` with a reason. `id` and `remote`
    * name it to the operator (the TUI's sessions, `admin_stratumKick`, S8); it opened at `now()`.
    */
  def register(
      ip: InetAddress,
      login: () => Option[Address],
      kick: String => Unit,
      id: String = "",
      remote: Option[java.net.InetSocketAddress] = None
  ): Live =
    val l = new Live(ip, login, kick, id, remote, now())
    live.add(l)
    l

  def unregister(l: Live): Unit = live.remove(l): Unit

  /** The connections open now, in no order (S8: the TUI's worker detail). */
  def open: Seq[Live] = live.asScala.toVector

  /** Closes the connection `id` names, as a ban closes one (`admin_stratumKick`, S8); whether one was open. */
  def kickSession(id: String, reason: String): Boolean =
    val found = live.asScala.filter(l => l.id.nonEmpty && l.id == id).toVector
    found.foreach(_.kick(reason))
    found.nonEmpty

  private def kick(key: BanKey, reason: String): Unit =
    live.asScala.toSeq
      .filter(l =>
        key match
          case BanKey.Ip(ip)       => subject(l.ip) == ip
          case BanKey.Login(login) => l.login().contains(login) || l.reserved.contains(login)
      )
      .foreach(_.kick(reason))

  // ── logins ────────────────────────────────────────────────────────────────

  /** Whether a connection from `ip` may log in as `address`: refused with error 24 where the login is banned, and with
    * error 27 where `ip` already has `max-coinbases-per-ip` other addresses logged in (not for the whitelist). A check
    * only: a session logs in with `admitLogin(live, address)`, which holds its place.
    */
  def admitLogin(ip: InetAddress, address: Address): Option[StratumError] = synchronized(check(ip, address, None))

  /** `admitLogin(ip, address)` for the connection `l`, which on admission holds `address` as its login from now on: the
    * check and the hold are one step under the policy's lock, so two logins at once from one address cannot both take
    * its last place, and a ban of the login made from now on finds it before its session reports it.
    */
  def admitLogin(l: Live, address: Address): Option[StratumError] = synchronized {
    val refused = check(l.ip, address, Some(l))
    if refused.isEmpty then l.reserved = Some(address)
    refused
  }

  /** The connection `l` logged out of `address`: it no longer holds its place (a later login holds its own). */
  def loggedOut(l: Live, address: Address): Unit = synchronized {
    if l.reserved.contains(address) then l.reserved = None
  }

  private def check(ip: InetAddress, address: Address, self: Option[Live]): Option[StratumError] =
    banOf(BanKey.Login(address)) match
      case Some(entry) =>
        // the operator's reason stays in the log: the miner is told only that it is banned
        log.debug(s"Stratum login $address from ${ip.getHostAddress} refused: banned (${entry.reason})")
        Some(StratumError.unauthorized(LoginBanned))
      case None if whitelisted(ip) => None
      case None =>
        val s = subject(ip)
        val others = live.asScala.iterator
          .filter(l => subject(l.ip) == s && !self.contains(l))
          .flatMap(l => l.reserved.orElse(l.login()))
          .toSet - address
        Option.when(others.size >= settings.maxCoinbasesPerIp)(
          StratumError.soloLimit(
            s"At most ${settings.maxCoinbasesPerIp} login addresses at once from one IP address on this node"
          )
        )

  // ── scores ────────────────────────────────────────────────────────────────

  /** A submit from `ip` judged `outcome`. A busy answer of the throttle's own rate cap is not reported here. */
  def onShare(ip: InetAddress, outcome: SubmitOutcome): Option[AbuseAction] =
    score(ip) { s =>
      outcome match
        // the address's malformed and bad-login counts are not cleared: they end with the window
        case o if o.accepted => ratio(s, verified = true, invalid = false, stale = false)
        case SubmitOutcome.Invalid | SubmitOutcome.LowDifficulty | SubmitOutcome.Duplicate =>
          ratio(s, verified = true, invalid = true, stale = false)
        case SubmitOutcome.Stale => ratio(s, verified = false, invalid = false, stale = true)
        case SubmitOutcome.Busy =>
          s.busy += 1
          if s.busy >= settings.busyLimit then
            s.busy = 0
            Signal.Capacity
          else Signal.Nothing
        // malformed is counted by onMalformed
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

  /** A session from `ip` closed for sending over `max-requests-per-second` in several seconds in a row. */
  def onFlood(ip: InetAddress): Option[AbuseAction] = score(ip)(_ => Signal.Strike)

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

  // the two ratios, each judged once check-after-shares of its submits are counted, its counts then starting again:
  // invalid to verified submits, and stale to all submits. One strike a window comes from them, so a reorg burst only
  // throttles; a further one only for an address still throttled whose every judgement has been over since the last
  // ratio strike, at least half a window ago (persistent abuse escalates: throttle, disconnect, ban within a window)
  private def ratio(s: Score, verified: Boolean, invalid: Boolean, stale: Boolean): Signal =
    s.shares += 1
    if stale then s.stale += 1
    if verified then s.verified += 1
    if invalid then s.invalid += 1
    var over = false
    var judged = false
    if s.verified >= settings.checkAfterShares then
      judged = true
      over = s.invalid.toDouble / s.verified > settings.invalidRatio
      s.verified = 0
      s.invalid = 0
    if s.shares >= settings.checkAfterShares then
      judged = true
      over = over || s.stale.toDouble / s.shares > settings.staleRatio
      s.shares = 0
      s.stale = 0
    if judged && !over then s.overSinceRatioStrike = false
    val sinceStrike = s.seenAt - s.lastRatioStrikeAt
    val persistent =
      s.overSinceRatioStrike && s.throttledUntil > s.seenAt && sinceStrike >= windowMillis / 2
    if over && (sinceStrike >= windowMillis || persistent) then
      s.lastRatioStrikeAt = s.seenAt
      s.overSinceRatioStrike = true
      Signal.Strike
    else Signal.Nothing

  private def score(address: InetAddress)(update: Score => Signal): Option[AbuseAction] =
    val ip = subject(address)
    val (action, banned) = synchronized {
      val t = now()
      val s = scores.get(ip).getOrElse(new Score(t))
      scores.put(ip, s)
      if t - s.windowStart >= windowMillis then s.resetCounts(t)
      s.seenAt = t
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

  /** The operator's bans held at once; `AbusePolicy.tryBan` refuses one more key (`admin_stratumBan`: -32602). */
  val MaxAdminBans: Int = 100000

  /** The error-24 message to a banned login; the operator's reason is logged, never sent. */
  val LoginBanned: String = "Login banned"

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[AbusePolicy])

  /** A connection open: see [[AbusePolicy.register]]. Compared by identity. `reserved` is the last login the policy
    * admitted for it (`AbusePolicy.admitLogin(live, address)`), held from the admission on.
    */
  final class Live(
      val ip: InetAddress,
      val login: () => Option[Address],
      val kick: String => Unit,
      val id: String = "",
      val remote: Option[java.net.InetSocketAddress] = None,
      val openedAt: Long = 0L
  ):
    @volatile private[AbusePolicy] var reserved: Option[Address] = None

    /** The dialect and worker it logged in with, and its share difficulty now: set by its stage for the TUI (S8). */
    @volatile var dialect: Option[String] = None
    @volatile var worker: Option[String] = None
    @volatile var difficulty: BigInt = BigInt(0)

  private enum Signal:
    case Nothing, Capacity, Strike

  final private class Score(var windowStart: Long):
    var shares: Int = 0
    var invalid: Int = 0
    var verified: Int = 0
    var stale: Int = 0
    var seenAt: Long = windowStart
    var lastRatioStrikeAt: Long = Long.MinValue / 2
    // every ratio judgement since the last ratio strike was over
    var overSinceRatioStrike: Boolean = false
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
      verified = 0
      stale = 0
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
