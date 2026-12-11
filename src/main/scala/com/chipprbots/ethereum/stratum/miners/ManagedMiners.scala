package com.chipprbots.ethereum.stratum.miners

import java.net.InetAddress
import java.time.Clock
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.stratum.StratumListener
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.protocol.Dialect

/** This node's stratum endpoints, as a miner's pool URL may name them (spec 031 FR-068): whether a miner's pool is this
  * node, and the URL `point-here` adds. Pure: the local addresses are handed in, and no name is ever looked up.
  *
  * A pool is this node where its `host:port` is, at a listener's port:
  *   - that listener's interface, where it is bound to one address;
  *   - any of this host's own addresses, where it is bound to all (`0.0.0.0` or `::`);
  *   - the configured public address (`fukuii.network.server-address.advertised-address`), at any listener's port;
  *   - a loopback address or `localhost`, only for a miner that is itself on this host (its address is loopback): a
  *     miner elsewhere that names 127.0.0.1 names itself.
  *
  * A pool named by a host name other than `localhost` is never this node: it is not looked up.
  *
  * @param local
  *   this host's own addresses, from its interfaces
  */
final case class StratumEndpoints(
    listeners: Seq[StratumListener],
    advertised: Option[String],
    local: Seq[InetAddress]
):
  import StratumEndpoints.*

  private val ports: Set[Int] = listeners.map(_.port).toSet

  private val remote: Set[(String, Int)] =
    val bound = listeners.flatMap { l =>
      host(l.interface) match
        case Some(h) if wildcard(h) => local.filterNot(_.isLoopbackAddress).map(a => (a.getHostAddress, l.port))
        // loopback names the miner's own host: only a miner on this host reaches it (loopbackPorts)
        case Some(h) if loopback(h) => Nil
        case Some(h)                => Seq((h, l.port))
        case None                   => Nil
    }
    val public = advertised.flatMap(host).toSeq.flatMap(h => ports.map(h -> _))
    (bound ++ public).map((h, p) => (canonicalHost(h), p)).toSet

  private val loopbackPorts: Set[Int] =
    listeners.filter(l => host(l.interface).exists(h => wildcard(h) || loopback(h))).map(_.port).toSet

  /** Whether `url` (`stratum+tcp://host:port`, or `host:port`) is one of this node's listeners, for a miner at
    * `minerAddress`.
    */
  def isOurs(url: String, minerAddress: String): Boolean =
    hostPort(url).exists { (h, p) =>
      remote.contains((h, p)) || (loopback(h) && loopback(minerAddress) && loopbackPorts.contains(p))
    }

  /** The URL `point-here` adds for a miner at `minerAddress`: a plaintext listener that serves EthProxy (what cgminer
    * firmware speaks), at an address the miner can reach: the listener's own, or where it is bound to all, the public
    * address, else this host's first private IPv4 address. Left says why there is none.
    */
  def pointUrl(minerAddress: String): Either[String, String] =
    val plain = listeners.filter(l => !l.tls && l.dialects.contains(Dialect.EthProxy))
    def reach(l: StratumListener): Option[String] =
      host(l.interface).flatMap { h =>
        if loopback(h) then Option.when(loopback(minerAddress))(h)
        else if wildcard(h) then
          if loopback(minerAddress) then Some("127.0.0.1")
          else
            advertised
              .flatMap(host)
              .orElse(
                local
                  .collectFirst { case a: java.net.Inet4Address if a.isSiteLocalAddress => a.getHostAddress }
                  .orElse(local.collectFirst {
                    case a: java.net.Inet4Address if !a.isLoopbackAddress && !a.isLinkLocalAddress => a.getHostAddress
                  })
              )
        else Some(h)
      }
    plain.iterator
      .flatMap(l => reach(l).map(h => s"stratum+tcp://${if h.contains(':') then s"[$h]" else h}:${l.port}"))
      .nextOption()
      .toRight(
        if plain.isEmpty then "no stratum listener serves ethproxy without TLS, which cgminer firmware speaks"
        else "no listener has an address this miner can reach: give the URL, miner <name> point-here <url>"
      )

object StratumEndpoints:

  /** This host's addresses, from its interfaces: no name is looked up. */
  def localAddresses(): Seq[InetAddress] =
    try
      Option(java.net.NetworkInterface.getNetworkInterfaces)
        .map(_.asScala.filter(i => scala.util.Try(i.isUp).getOrElse(false)).flatMap(_.getInetAddresses.asScala).toSeq)
        .getOrElse(Nil)
    catch case NonFatal(_) => Nil

  /** A host as written: an IP address canonical, else the name in lower case. */
  private[miners] def canonicalHost(h: String): String =
    BlockedIPRegistry.canonical(h).getOrElse(h.toLowerCase(Locale.ROOT))

  private def host(text: String): Option[String] =
    val t = text.trim.stripPrefix("[").stripSuffix("]")
    Option.when(t.nonEmpty)(canonicalHost(t))

  private def wildcard(h: String): Boolean = h == "0.0.0.0" || h == "0:0:0:0:0:0:0:0"

  private def loopback(h: String): Boolean =
    val c = canonicalHost(h.trim.stripPrefix("[").stripSuffix("]"))
    c == "localhost" || BlockedIPRegistry.canonical(c).exists(a => InetAddress.getByName(a).isLoopbackAddress)

  /** `host:port` of a pool URL, the host canonical; None where it has no port, or is not a URL. */
  def hostPort(url: String): Option[(String, Int)] =
    val t = url.trim
    val withScheme = if t.contains("://") then t else s"stratum+tcp://$t"
    scala.util
      .Try(new java.net.URI(withScheme))
      .toOption
      .flatMap(u => Option(u.getHost).filter(_.nonEmpty).map(h => (h.stripPrefix("[").stripSuffix("]"), u.getPort)))
      .filter((_, port) => port >= 1 && port <= 65535)
      .map((h, p) => (canonicalHost(h), p))

  /** Whether two pool URLs name the same `host:port`. */
  def samePlace(a: String, b: String): Boolean = hostPort(a).isDefined && hostPort(a) == hostPort(b)

/** What `point-here` recorded: the pool that was active before it, and the pool it added, each by URL and user. */
final case class PointRecord(beforeUrl: String, beforeUser: String, ourUrl: String, ourUser: String, at: Instant)

/** One managed miner as the last poll found it.
  *
  * @param reachable
  *   None until the first poll; then whether its `summary` answered
  * @param error
  *   why the last poll failed, where it did
  * @param changedAt
  *   when it last became reachable or unreachable
  */
final case class MinerStatus(
    miner: ManagedMiner,
    reachable: Option[Boolean] = None,
    error: Option[String] = None,
    polledAt: Option[Instant] = None,
    changedAt: Option[Instant] = None,
    version: Option[CgVersion] = None,
    summary: Option[CgSummary] = None,
    pools: Vector[CgPool] = Vector.empty,
    devices: Vector[CgDevice] = Vector.empty,
    stats: Option[CgStats] = None
)

/** The operator's registered miners (spec 031 FR-068): polled each about every ten seconds on threads of their own (at
  * most four, never the TUI's probe thread), the latest answer kept with whether the miner is reachable, and the
  * metrics `app_stratum_managed_miner_up{miner}` and `app_stratum_managed_miner_hashrate{miner}` set from it.
  *
  * The writes run on the caller's thread (the TUI's action runner), each sent once; a miner with `write = false` is
  * refused before anything is sent. `point-here` adds this node's stratum and switches to it, recording the pool that
  * was active; `restore` switches back to that pool and removes ours. The record is held in memory: a node restart
  * forgets it.
  */
final class ManagedMiners(
    val miners: Vector[ManagedMiner],
    val endpoints: StratumEndpoints,
    settings: CgminerClient.Settings = CgminerClient.Settings(),
    clock: Clock = Clock.systemUTC(),
    val interval: FiniteDuration = ManagedMiners.Interval
):
  import ManagedMiners.*

  private val statuses = new ConcurrentHashMap[String, MinerStatus]()
  private val records = new ConcurrentHashMap[String, PointRecord]()
  private val locks: Map[String, Object] = miners.map(_.name -> new Object).toMap
  @volatile private var scheduler: Option[ScheduledExecutorService] = None

  miners.foreach { m =>
    statuses.put(m.name, MinerStatus(m))
    StratumMetrics.managedMiner(m.name, up = false, hashrate = 0.0)
  }

  def find(name: String): Option[ManagedMiner] = miners.find(_.name.equalsIgnoreCase(name))

  /** The latest status of each miner, in the configured order. */
  def status: Vector[MinerStatus] = miners.flatMap(m => Option(statuses.get(m.name)))

  def status(name: String): Option[MinerStatus] = find(name).flatMap(m => Option(statuses.get(m.name)))

  /** What `point-here` recorded for `name`, until `restore` clears it. */
  def pointed(name: String): Option[PointRecord] = find(name).flatMap(m => Option(records.get(m.name)))

  /** Whether `url` is this node's stratum, for `miner`. */
  def isOurs(miner: ManagedMiner, url: String): Boolean = endpoints.isOurs(url, miner.address)

  def client(miner: ManagedMiner): CgminerClient = new CgminerClient(miner.address, miner.port, settings)

  // ---- polling ---------------------------------------------------------------------------------------------------

  /** Polls each miner every [[interval]], the first at once. */
  def start(): Unit = synchronized {
    if scheduler.isEmpty && miners.nonEmpty then
      val count = new AtomicInteger(0)
      val factory: ThreadFactory = r =>
        val t = new Thread(r, s"stratum-miners-${count.incrementAndGet()}")
        t.setDaemon(true)
        t
      val pool = new ScheduledThreadPoolExecutor(miners.size.min(MaxThreads), factory)
      pool.setRemoveOnCancelPolicy(true)
      miners.foreach { m =>
        // A task that throws is cancelled silently by the executor: nothing escapes pollOnce.
        val _ = pool.scheduleWithFixedDelay(() => pollOnce(m.name), 0L, interval.toMillis, TimeUnit.MILLISECONDS)
      }
      scheduler = Some(pool)
      log.info("Polling {} managed miner(s) every {} s (spec 031 FR-068)", miners.size, interval.toSeconds)
  }

  def stop(): Unit = synchronized {
    scheduler.foreach(_.shutdownNow(): Unit)
    scheduler = None
  }

  /** One poll of `name`: `summary`, then `pools`, `devs` and `stats` (and `version` while it is not known), stopping at
    * the first that fails. Never throws.
    */
  def pollOnce(name: String): Unit =
    // under the miner's lock (re-entrant): a poll begun before a write cannot overwrite what was read after it
    find(name).foreach(m => lockOf(m)(poll(m)))

  private def poll(m: ManagedMiner): Unit =
    locally {
      try
        val now = clock.instant()
        val before = Option(statuses.get(m.name)).getOrElse(MinerStatus(m))
        val c = client(m)
        val next = c.summary() match
          case Left(f) => before.copy(reachable = Some(false), error = Some(f.message), polledAt = Some(now))
          case Right(summary) =>
            val read = for
              version <- before.version.fold(c.version().map(Some(_)))(v => Right(Some(v)))
              pools <- c.pools()
              devs <- c.devs()
              stats <- c.stats()
            yield (version, pools, devs, stats)
            read match
              case Right((version, pools, devs, stats)) =>
                before.copy(
                  reachable = Some(true),
                  error = None,
                  polledAt = Some(now),
                  version = version,
                  summary = Some(summary),
                  pools = pools,
                  devices = devs,
                  stats = Some(stats)
                )
              case Left(f) =>
                before.copy(
                  reachable = Some(true),
                  error = Some(f.message),
                  polledAt = Some(now),
                  summary = Some(summary)
                )
        val changed = next.reachable != before.reachable
        val kept = if changed then next.copy(changedAt = Some(now)) else next
        statuses.put(m.name, kept)
        StratumMetrics.managedMiner(
          m.name,
          up = kept.reachable.contains(true),
          hashrate = if kept.reachable.contains(true) then kept.summary.flatMap(_.hashrate5m).getOrElse(0.0) else 0.0
        )
        if changed then
          if kept.reachable.contains(true) then log.info("Managed miner {} is reachable at {}", m.name, where(m))
          else log.warn("Managed miner {} is not reachable at {}: {}", m.name, where(m), kept.error.getOrElse("?"))
      catch case NonFatal(e) => log.warn(s"Managed miner ${m.name}: the poll failed: ${e.getMessage}")
    }

  // ---- writes ----------------------------------------------------------------------------------------------------

  /** One write to `name`, sent once. A write naming a pool by its number (`switchpool`, `enablepool`, `disablepool`,
    * `removepool`) names the pool `expected` (its URL and user, as the preview showed it): `pools` is read again first,
    * and where that number is now another pool, nothing is sent.
    */
  def command(name: String, write: MinerWrite, expected: Option[(String, String)] = None): Either[String, String] =
    writable(name).flatMap { m =>
      lockOf(m) {
        val c = client(m)
        val checked = (write, expected) match
          case (MinerWrite.SwitchPool(n), Some(e))  => samePool(c, n, e)
          case (MinerWrite.EnablePool(n), Some(e))  => samePool(c, n, e)
          case (MinerWrite.DisablePool(n), Some(e)) => samePool(c, n, e)
          case (MinerWrite.RemovePool(n), Some(e))  => samePool(c, n, e)
          case _                                    => Right(())
        val said = checked.flatMap { _ =>
          val result = write match
            case MinerWrite.AddPool(url, user, pass) => c.addPool(url, user, pass)
            case MinerWrite.SwitchPool(n)            => c.switchPool(n)
            case MinerWrite.EnablePool(n)            => c.enablePool(n)
            case MinerWrite.DisablePool(n)           => c.disablePool(n)
            case MinerWrite.RemovePool(n)            => c.removePool(n)
            case MinerWrite.Restart                  => c.restart()
          result.left.map(f => outcome(write.word, f))
        }
        // the next poll shows what changed; a write whose reply was lost is never sent again
        pollOnce(m.name)
        said.map(msg => s"${m.name}: ${write.word} done ($msg)").left.map(why => s"${m.name}: $why")
      }
    }

  /** Pool `n` of the miner now is `expected` (URL and user); Left, with nothing sent, where it is not. */
  private def samePool(c: CgminerClient, n: Int, expected: (String, String)): Either[String, Unit] =
    c.pools()
      .left
      .map(f => s"its pools could not be read, so nothing was sent: ${f.message}")
      .flatMap(pools =>
        pools.find(_.index == n) match
          case Some(p) if p.url == expected._1 && p.user == expected._2 => Right(())
          case Some(p) =>
            Left(s"pool $n is now ${p.url} as ${p.user}, not the pool confirmed: nothing was sent; look again")
          case None => Left(s"it lists no pool $n now: nothing was sent; look again")
      )

  /** Adds `url` as `user` to `name`'s pools, unless it has it, and switches to it; records the pool that was active, so
    * that `restore` can switch back. Refused while a record is held: a second `point-here` would overwrite the pool to
    * go back to.
    */
  def pointHere(name: String, url: String, user: String): Either[String, String] =
    writable(name).flatMap { m =>
      lockOf(m) {
        val c = client(m)
        val result = for
          _ <- Option(records.get(m.name))
            .map(r => s"point-here is recorded already (back to ${r.beforeUrl}): restore first")
            .toLeft(())
          pools <- c.pools().left.map(f => s"its pools could not be read: ${f.message}")
          active = CgPool.active(pools)
          before <- active
            .orElse(pools.sortBy(p => (p.priority, p.index)).headOption)
            .toRight("it has no pool: there would be nothing for restore to switch back to")
          _ <- Either.cond(
            !isOurs(m, before.url) && !StratumEndpoints.samePlace(before.url, url),
            (),
            "its active pool is this node already"
          )
          existing = pools.find(p => StratumEndpoints.samePlace(p.url, url) && p.user == user)
          added <- existing match
            case Some(p) => Right(p)
            case None =>
              val sent = c.addPool(url, user, PointPassword)
              // whatever addpool answered, the pools are read again: a lost reply is never followed by a second add
              c.pools()
                .left
                .map(f =>
                  s"addpool ${sent.fold(outcome("addpool", _), _ => "was sent")}; then its pools could not be read: " +
                    f.message
                )
                .flatMap(
                  _.find(p => StratumEndpoints.samePlace(p.url, url) && p.user == user)
                    .toRight(
                      s"${sent.fold(outcome("addpool", _), _ => "addpool answered")}: the pool is not in its list"
                    )
                )
          _ = records.put(m.name, PointRecord(before.url, before.user, url, user, clock.instant())): Unit
          _ <- c
            .switchPool(added.index)
            .left
            .map(f => s"pool ${added.index} (this node) is added, but ${outcome("switchpool", f)}; restore removes it")
        yield s"${m.name}: pointed at this node (pool ${added.index}, $url as $user); restore switches back to ${before.url}"
        pollOnce(m.name)
        result.left.map(why => s"${m.name}: $why")
      }
    }

  /** Switches `name` back to the pool `point-here` recorded and removes ours. The record is kept until both are done,
    * so a restore that stopped half-way can be run again.
    */
  def restore(name: String): Either[String, String] =
    writable(name).flatMap { m =>
      lockOf(m) {
        val c = client(m)
        val result = for
          r <- Option(records.get(m.name)).toRight("no point-here is recorded for it: there is nothing to restore")
          pools <- c.pools().left.map(f => s"its pools could not be read: ${f.message}")
          before <- pools
            .find(p => StratumEndpoints.samePlace(p.url, r.beforeUrl) && p.user == r.beforeUser)
            .toRight(s"the pool active before point-here (${r.beforeUrl}) is no longer in its list; switch by hand")
          _ <-
            if CgPool.active(pools).exists(_.index == before.index) then Right(())
            else c.switchPool(before.index).left.map(f => outcome("switchpool", f))
          now <- c.pools().left.map(f => s"switched back; then its pools could not be read: ${f.message}")
          said <- now.find(p => StratumEndpoints.samePlace(p.url, r.ourUrl) && p.user == r.ourUser) match
            case None =>
              records.remove(m.name)
              Right(s"switched back to ${r.beforeUrl}; this node's pool was gone already")
            case Some(ours) =>
              c.removePool(ours.index)
                .left
                .map(f => s"switched back to ${r.beforeUrl}, but ${outcome("removepool", f)}; restore again removes it")
                .map { _ =>
                  records.remove(m.name)
                  s"switched back to ${r.beforeUrl} and removed this node's pool"
                }
        yield s"${m.name}: $said"
        pollOnce(m.name)
        result.left.map(why => s"${m.name}: $why")
      }
    }

  private def writable(name: String): Either[String, ManagedMiner] =
    find(name) match
      case None                => Left(s"no managed miner is named $name")
      case Some(m) if !m.write => Left(ReadOnly(m.name))
      case Some(m)             => Right(m)

  private def lockOf[A](m: ManagedMiner)(body: => A): A = locks(m.name).synchronized(body)

object ManagedMiners:

  /** How often each miner is polled. */
  val Interval: FiniteDuration = 10.seconds

  /** The most polling threads: a miner that does not answer holds one for its timeouts. */
  val MaxThreads: Int = 4

  /** The password `point-here` gives its pool: the node's stratum reads none (`contracts/stratum.md`). */
  val PointPassword: String = "x"

  def ReadOnly(name: String): String =
    s"$name is read-only (write = false in fukuii.mining.stratum.managed-miners)"

  private val log = LoggerFactory.getLogger(classOf[ManagedMiners])

  private def where(m: ManagedMiner): String = s"${m.address}:${m.port}"

  /** A write that failed: whether it may still have been carried out. */
  private[miners] def outcome(word: String, f: CgminerFailure): String =
    if f.sent && !f.isInstanceOf[CgminerFailure.Refused] then
      s"$word's outcome is not known (${f.message}); it is not sent again: check the pools"
    else s"$word failed (${f.message})"

  /** The login `point-here` gives by default (`contracts/stratum.md`: `<address>.<worker>`, the address the coinbase of
    * the blocks the session finds): the node's coinbase, and the miner's name as the worker.
    */
  def defaultUser(coinbase: String, minerName: String): String = s"$coinbase.$minerName"

/** The writes of `miner <name> …`, each one cgminer command. */
enum MinerWrite(val word: String):

  /** Never the password: a write may be logged or shown. */
  override def toString: String = this match
    case MinerWrite.AddPool(url, user, _) => s"AddPool($url, $user, ***)"
    case other                            => s"${other.word}"

  case AddPool(url: String, user: String, pass: String) extends MinerWrite("addpool")
  case SwitchPool(index: Int) extends MinerWrite("switchpool")
  case EnablePool(index: Int) extends MinerWrite("enablepool")
  case DisablePool(index: Int) extends MinerWrite("disablepool")
  case RemovePool(index: Int) extends MinerWrite("removepool")
  case Restart extends MinerWrite("restart")
