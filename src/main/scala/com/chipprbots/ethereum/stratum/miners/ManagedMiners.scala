package com.chipprbots.ethereum.stratum.miners

import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.console.Sanitize
import com.chipprbots.ethereum.stratum.StratumMetrics

/** What `point-here` recorded: the pool that was active before it, and the pool it switched to, each by URL and user.
  *
  * @param added
  *   whether `point-here` added that pool: where the miner listed it already, `restore` leaves it in the list
  */
final case class PointRecord(
    beforeUrl: String,
    beforeUser: String,
    ourUrl: String,
    ourUser: String,
    added: Boolean,
    at: Instant
)

/** One managed miner as the last poll found it.
  *
  * @param reachable
  *   None until the first poll; then whether its `summary` answered
  * @param error
  *   why the last poll failed, or what part of it did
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
  * The writes run on the caller's thread (the TUI's action runner), each sent once, under the miner's lock, which a
  * poll takes too. A miner with `write = false`, or one whose last poll it did not answer (or that has not been polled
  * yet), is refused before anything is sent. `point-here` adds this node's stratum and switches to it, recording the
  * pool that was active; `restore` switches back to that pool and removes ours where `point-here` added it. The record
  * is held in memory: a node restart forgets it, and `forget` drops it without sending anything.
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
  private val locks: Map[String, ReentrantLock] = miners.map(_.name -> new ReentrantLock()).toMap

  /** Set while a write to the miner runs, from before it waits for the lock: a second write is refused, never queued.
    */
  private val inFlight: Map[String, AtomicBoolean] = miners.map(_.name -> new AtomicBoolean(false)).toMap
  @volatile private var scheduler: Option[ScheduledThreadPoolExecutor] = None

  miners.foreach { m =>
    statuses.put(m.name, MinerStatus(m))
    StratumMetrics.managedMiner(m.name, up = false, hashrate = 0.0)
  }

  def find(name: String): Option[ManagedMiner] = miners.find(_.name.equalsIgnoreCase(name))

  /** The latest status of each miner, in the configured order. */
  def status: Vector[MinerStatus] = miners.flatMap(m => Option(statuses.get(m.name)))

  def status(name: String): Option[MinerStatus] = find(name).flatMap(m => Option(statuses.get(m.name)))

  /** What `point-here` recorded for `name`, until `restore` or `forget` clears it. */
  def pointed(name: String): Option[PointRecord] = find(name).flatMap(m => Option(records.get(m.name)))

  /** Whether `url` is this node's stratum, for `miner`. */
  def isOurs(miner: ManagedMiner, url: String): Boolean = endpoints.isOurs(url, miner.address)

  /** A client of `miner`; `until`, a deadline (`System.nanoTime`) its calls share. */
  def client(miner: ManagedMiner, until: Option[Long] = None): CgminerClient =
    new CgminerClient(miner.address, miner.port, settings, until)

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
        // A task that throws is cancelled by the executor, and that miner is polled no more: nothing escapes the task.
        val task: Runnable = () => pollTask(m.name)
        val _ = pool.scheduleWithFixedDelay(task, 0L, interval.toMillis, TimeUnit.MILLISECONDS)
      }
      scheduler = Some(pool)
      log.info("Polling {} managed miner(s) every {} s (spec 031 FR-068)", miners.size, interval.toSeconds)
  }

  private def pollTask(name: String): Unit =
    try pollOnce(name)
    catch case NonFatal(e) => log.warn("Managed miner {}: the poll task failed", name, e)

  def stop(): Unit = synchronized {
    scheduler.foreach(_.shutdownNow(): Unit)
    scheduler = None
  }

  /** [[stop]], then waits up to `timeout` for a poll in progress to end; whether it did. */
  private[miners] def stopAndWait(timeout: FiniteDuration): Boolean =
    val running = synchronized(scheduler)
    stop()
    running.forall(_.awaitTermination(timeout.toMillis, TimeUnit.MILLISECONDS))

  /** The polling threads: how many there are now (for tests; none before [[start]] or after [[stop]]). */
  private[miners] def pollingThreads: Int = scheduler.fold(0)(_.getPoolSize)

  /** One poll of `name`, within one deadline for all its calls (twice a call's): `summary` and `pools`, which it needs,
    * then `devs`, `stats` and `version` (while it is not known), each kept where it answers and the last kept where it
    * does not. Never throws.
    */
  def pollOnce(name: String): Unit =
    // under the miner's lock (re-entrant): a poll begun before a write cannot overwrite what was read after it
    find(name).foreach(m => lockOf(m)(poll(m)))

  private def poll(m: ManagedMiner): Unit =
    try
      val now = clock.instant()
      val before = Option(statuses.get(m.name)).getOrElse(MinerStatus(m))
      val c = client(m, Some(System.nanoTime() + (settings.callTimeout * PollCalls).toNanos))
      def down(f: CgminerFailure, what: String) =
        before.copy(reachable = Some(false), error = Some(s"$what${f.message}"), polledAt = Some(now))
      val next = c.summary() match
        case Left(f) => down(f, "")
        // pools is required as summary is: a miner whose pools cannot be read is not written to
        case Right(summary) =>
          c.pools() match
            case Left(f)      => down(f, "pools: ").copy(summary = Some(summary))
            case Right(pools) =>
              // the optional sections: each one that fails keeps what the last poll read, and says so
              val version = if before.version.isDefined then Right(before.version.get) else c.version()
              val devs = c.devs()
              val stats = c.stats()
              val failed = Seq("version" -> version, "devs" -> devs, "stats" -> stats).collect { case (word, Left(f)) =>
                s"$word: ${f.message}"
              }
              before.copy(
                reachable = Some(true),
                error = Option.when(failed.nonEmpty)(failed.mkString("; ")),
                polledAt = Some(now),
                version = version.toOption.orElse(before.version),
                summary = Some(summary),
                pools = pools,
                devices = devs.getOrElse(before.devices),
                stats = stats.toOption.orElse(before.stats)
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
        else
          log.warn(
            "Managed miner {} is not reachable at {}: {}",
            m.name,
            where(m),
            Sanitize.joined(kept.error.getOrElse("?"))
          )
    catch case NonFatal(e) => log.warn("Managed miner {}: the poll failed", m.name, e)

  // ---- writes ----------------------------------------------------------------------------------------------------

  /** One write to `name`, sent once. A write naming a pool by its number (`switchpool`, `enablepool`, `disablepool`,
    * `removepool`) must name the pool `expected` (its URL and user, as the operator confirmed it): `pools` is read
    * again first, and where that number is now another pool, nothing is sent.
    */
  def command(
      name: String,
      write: MinerWrite,
      expected: Option[(String, String)] = None,
      until: Option[Long] = None
  ): Either[MinerWriteFailure, String] =
    writable(name).flatMap { m =>
      writing(m, until) {
        val c = client(m, until)
        val checked = (write, expected) match
          case (MinerWrite.SwitchPool(n), Some(e))  => samePool(c, n, e).map(_ => ())
          case (MinerWrite.EnablePool(n), Some(e))  => samePool(c, n, e).map(_ => ())
          case (MinerWrite.DisablePool(n), Some(e)) => samePool(c, n, e).flatMap(notActive(n, "disablepool"))
          case (MinerWrite.RemovePool(n), Some(e))  => samePool(c, n, e).flatMap(notActive(n, "removepool"))
          case (
                MinerWrite.SwitchPool(_) | MinerWrite.EnablePool(_) | MinerWrite.DisablePool(_) |
                MinerWrite.RemovePool(_),
                None
              ) =>
            Left(
              notSent(
                "a pool's number is not enough: the pool confirmed (its URL and user) is needed; nothing was sent"
              )
            )
          case _ => Right(())
        val said = checked.flatMap { _ =>
          val result = write match
            case MinerWrite.AddPool(url, user, pass) => c.addPool(url, user, pass)
            case MinerWrite.SwitchPool(n)            => c.switchPool(n)
            case MinerWrite.EnablePool(n)            => c.enablePool(n)
            case MinerWrite.DisablePool(n)           => c.disablePool(n)
            case MinerWrite.RemovePool(n)            => c.removePool(n)
            case MinerWrite.Restart                  => c.restart()
          result.left.map(failed(write.word, _))
        }
        // the next poll shows what changed; a write whose reply was lost is never sent again
        pollAfter(m, until)
        said.map(msg => s"${m.name}: ${write.word} done ($msg)").left.map(_.of(m.name))
      }
    }

  /** Pool `n` of the miner now is `expected` (URL and user), with the pools it was read with; Left, with nothing sent,
    * where it is not.
    */
  private def samePool(
      c: CgminerClient,
      n: Int,
      expected: (String, String)
  ): Either[MinerWriteFailure, (CgPool, Vector[CgPool])] =
    poolsBefore(c)
      .flatMap(pools =>
        pools.find(_.index == n) match
          case Some(p) if p.url == expected._1 && p.user == expected._2 => Right((p, pools))
          case Some(p) =>
            Left(notSent(s"pool $n is now ${p.url} as ${p.user}, not the pool confirmed: nothing was sent; look again"))
          case None => Left(notSent(s"it lists no pool $n now: nothing was sent; look again"))
      )

  /** The pools, read before anything is sent. */
  private def poolsBefore(c: CgminerClient): Either[MinerWriteFailure, Vector[CgPool]] =
    c.pools()
      .left
      .map(f => MinerWriteFailure.unread(f, s"its pools could not be read, so nothing was sent: ${f.message}"))

  /** Left, with nothing sent, where pool `n` became the one the miner works for since it was confirmed. */
  private def notActive(n: Int, word: String)(found: (CgPool, Vector[CgPool])): Either[MinerWriteFailure, Unit] =
    Either.cond(
      !CgPool.active(found._2).exists(_.index == found._1.index),
      (),
      notSent(s"pool $n is the one it works for now: $word is not sent; switchpool to another first")
    )

  /** Adds `url` as `user` to `name`'s pools, unless it lists that pool (same scheme, `host:port` and user), and
    * switches to it. `before` is the pool the operator confirmed it works for (URL and user): where its active pool is
    * another now, nothing is sent. Refused while a record is held: a second `point-here` would overwrite the pool to go
    * back to. The record is written before addpool and the switch, so a pool added, or a switch, whose reply is lost
    * can still be restored.
    */
  def pointHere(
      name: String,
      url: String,
      user: String,
      before: (String, String),
      until: Option[Long] = None
  ): Either[MinerWriteFailure, String] =
    writable(name).flatMap { m =>
      writing(m, until) {
        val c = client(m, until)
        val result = for
          // what addpool cannot carry is refused before anything is read, recorded or sent: no record is left behind
          _ <- CgminerClient
            .poolRefusal(url, user, PointPassword)
            .map(why => notSent(s"$why: nothing was sent"))
            .toLeft(())
          _ <- Option(records.get(m.name))
            .map(r => notSent(s"point-here is recorded already (back to ${r.beforeUrl}): restore first"))
            .toLeft(())
          pools <- poolsBefore(c)
          active <- CgPool
            .active(pools)
            .orElse(pools.sortBy(p => (p.priority, p.index)).headOption)
            .toRight(notSent("it has no pool: there would be nothing for restore to switch back to"))
          _ <- Either.cond(
            active.url == before._1 && active.user == before._2,
            (),
            notSent(
              s"it works for ${active.url} as ${active.user} now, not the pool confirmed (${before._1}): nothing was " +
                "sent; look again"
            )
          )
          _ <- Either.cond(
            !isOurs(m, active.url) && !StratumEndpoints.samePlace(active.url, url),
            (),
            notSent("its active pool is this node already")
          )
          existing = pools.find(p => StratumEndpoints.samePool(p.url, url) && p.user == user)
          // recorded before anything is sent: a pool addpool may have added is never left without a record, whatever
          // follows (restore removes ours where it is listed, and copes where it is gone; forget drops the record). It
          // is taken back only where this call ends with nothing sent: a retry would be refused for it
          _ = records.put(
            m.name,
            PointRecord(active.url, active.user, url, user, added = existing.isEmpty, clock.instant())
          ): Unit
          ours <- existing match
            case Some(p) => Right(p)
            case None =>
              addedPool(m, c, url, user)
          _ <- c.switchPool(ours.index).left.map { f =>
            if existing.isDefined && !f.sent then unrecorded(m, "switchpool", f)
            else
              MinerWriteFailure(
                MinerWriteFailure.kindOf(f, changed = existing.isEmpty),
                s"pool ${ours.index} (this node) is ${if existing.isEmpty then "added" else "listed"}, but " +
                  s"${outcome("switchpool", f)}; restore switches back"
              )
          }
        yield s"${m.name}: pointed at this node (pool ${ours.index}, $url as $user" +
          s"${if existing.isEmpty then ", added" else ", listed already"}); restore switches back to ${active.url}"
        pollAfter(m, until)
        result.left.map(_.of(m.name))
      }
    }

  /** Adds this node's pool, and finds it in the miner's list. */
  private def addedPool(
      m: ManagedMiner,
      c: CgminerClient,
      url: String,
      user: String
  ): Either[MinerWriteFailure, CgPool] =
    c.addPool(url, user, PointPassword) match
      case Left(f) if !f.sent => Left(unrecorded(m, "addpool", f))
      case sent               =>
        // whatever addpool answered, the pools are read again: a lost reply is never followed by a second add
        // what is known of it where the pool is not seen in the list: only an add the miner took changed anything
        val kind = sent.fold(MinerWriteFailure.kindOf(_, changed = false), _ => MinerWriteFailure.Kind.Partial)
        c.pools()
          .left
          .map(f =>
            s"addpool ${sent.fold(outcome("addpool", _), _ => "was sent")}; then its pools could not be read: " +
              f.message
          )
          .flatMap(
            _.find(p => StratumEndpoints.samePool(p.url, url) && p.user == user)
              .toRight(
                s"${sent.fold(outcome("addpool", _), _ => "addpool answered")}: the pool is not in its list"
              )
          )
          .left
          .map(why =>
            MinerWriteFailure(kind, s"$why; the point-here record is kept: restore removes ours if it is there")
          )

  /** The failure of a `point-here` that ended in `f` with nothing sent: its record is taken back. */
  private def unrecorded(m: ManagedMiner, word: String, f: CgminerFailure): MinerWriteFailure =
    records.remove(m.name): Unit
    MinerWriteFailure(
      MinerWriteFailure.kindOf(f, changed = false),
      s"${outcome(word, f)}: nothing was sent, and no point-here record is kept"
    )

  /** Switches `name` back to the pool `point-here` recorded, then removes ours where `point-here` added it and the
    * miner no longer works for it. The record is kept until both are done, so a restore that stopped half-way can be
    * run again; [[forget]] drops one that cannot be.
    */
  def restore(name: String, until: Option[Long] = None): Either[MinerWriteFailure, String] =
    writable(name).flatMap { m =>
      writing(m, until) {
        val c = client(m, until)
        val result = for
          r <- Option(records.get(m.name))
            .toRight(notSent("no point-here is recorded for it: there is nothing to restore"))
          pools <- poolsBefore(c)
          before <- pools
            .find(p => StratumEndpoints.samePool(p.url, r.beforeUrl) && p.user == r.beforeUser)
            .toRight(
              notSent(
                s"the pool active before point-here (${r.beforeUrl}) is no longer in its list; switch by hand, then " +
                  s"miner ${m.name} restore forget"
              )
            )
          // whether this call changed the miner: not where it works for that pool already
          switched = !CgPool.active(pools).exists(_.index == before.index)
          _ <- if switched then c.switchPool(before.index).left.map(failed("switchpool", _)) else Right(())
          now <- c.pools().left.map { f =>
            val why = s"switched back; then its pools could not be read: ${f.message}"
            if switched then MinerWriteFailure(MinerWriteFailure.Kind.Partial, why)
            else MinerWriteFailure.unread(f, why)
          }
          ours = now.find(p => StratumEndpoints.samePool(p.url, r.ourUrl) && p.user == r.ourUser)
          said <- ours match
            case None =>
              records.remove(m.name)
              Right(s"switched back to ${r.beforeUrl}; this node's pool was gone already")
            case Some(o) if CgPool.active(now).exists(_.index == o.index) =>
              Left(
                MinerWriteFailure(
                  if switched then MinerWriteFailure.Kind.Partial else MinerWriteFailure.Kind.NotSent,
                  s"it still works for this node's pool ${o.index} after the switch: it is not removed, and the " +
                    "record is kept; restore again once it has moved"
                )
              )
            case Some(_) if !r.added =>
              records.remove(m.name)
              Right(s"switched back to ${r.beforeUrl}; this node's pool was listed before point-here, so it stays")
            case Some(o) =>
              c.removePool(o.index)
                .left
                .map(f =>
                  MinerWriteFailure(
                    MinerWriteFailure.kindOf(f, changed = switched),
                    s"switched back to ${r.beforeUrl}, but ${outcome("removepool", f)}; restore again removes it"
                  )
                )
                .map { _ =>
                  records.remove(m.name)
                  s"switched back to ${r.beforeUrl} and removed this node's pool"
                }
        yield s"${m.name}: $said"
        pollAfter(m, until)
        result.left.map(_.of(m.name))
      }
    }

  /** Drops what `point-here` recorded for `name`, sending nothing: for a record `restore` cannot finish (the pool to go
    * back to was removed by hand). The miner is left as it is.
    */
  def forget(name: String): Either[MinerWriteFailure, String] =
    find(name).toRight(notManaged(name)).flatMap { m =>
      lockOf(m) {
        Option(records.remove(m.name))
          .toRight(notSent(s"${m.name}: no point-here is recorded for it"))
          .map(r => s"${m.name}: the point-here record (back to ${r.beforeUrl}) is dropped; nothing was sent")
      }
    }

  /** A miner a write may be sent to: registered, `write = true`, and answering its last poll. */
  private def writable(name: String): Either[MinerWriteFailure, ManagedMiner] =
    find(name) match
      case None                => Left(notManaged(name))
      case Some(m) if !m.write => Left(notSent(ReadOnly(m.name)))
      case Some(m) =>
        Option(statuses.get(m.name)).getOrElse(MinerStatus(m)) match
          case s if s.reachable.contains(true) => Right(m)
          case s if s.reachable.isEmpty => Left(MinerWriteFailure(MinerWriteFailure.Kind.NotPolled, NotPolled(m.name)))
          case s =>
            Left(
              notSent(s"${m.name} did not answer its last poll (${s.error.getOrElse("no answer")}): nothing is sent")
            )

  private def lockOf[A](m: ManagedMiner)(body: => A): A =
    val lock = locks(m.name)
    lock.lock()
    try body
    finally lock.unlock()

  /** A write to `m`: refused where another is in flight; then under the miner's lock, waited for until `until` (a
    * `System.nanoTime` deadline) where one is given, and refused, with nothing sent, where it is not free by then.
    */
  private def writing(m: ManagedMiner, until: Option[Long])(
      body: => Either[MinerWriteFailure, String]
  ): Either[MinerWriteFailure, String] =
    val flag = inFlight(m.name)
    if !flag.compareAndSet(false, true) then Left(MinerWriteFailure(MinerWriteFailure.Kind.InFlight, InFlight(m.name)))
    else
      try
        val lock = locks(m.name)
        val held =
          until.fold { lock.lock(); true }(t => lock.tryLock((t - System.nanoTime()).max(0L), TimeUnit.NANOSECONDS))
        if !held then
          Left(
            MinerWriteFailure(
              MinerWriteFailure.Kind.OutOfTime,
              s"${m.name}: a poll held it past the write's deadline: nothing was sent; read its status, then try again"
            )
          )
        else
          try body
          finally lock.unlock()
      finally flag.set(false)

  /** The poll after a write, under the miner's lock: skipped where `until` leaves less than a whole poll's deadline, so
    * a bounded write ends by its deadline and a short poll never marks the miner down; the next scheduled poll reads
    * it.
    */
  private def pollAfter(m: ManagedMiner, until: Option[Long]): Unit =
    if until.forall(t => t - System.nanoTime() >= (settings.callTimeout * PollCalls).toNanos) then poll(m)

object ManagedMiners:

  /** How often each miner is polled. */
  val Interval: FiniteDuration = 10.seconds

  /** The most polling threads: a miner that does not answer holds one for its timeouts. */
  val MaxThreads: Int = 4

  /** One poll's deadline, in calls' timeouts: its five calls together take no longer than two would. */
  val PollCalls: Int = 2

  /** The password `point-here` gives its pool: the node's stratum reads none (`contracts/stratum.md`). */
  val PointPassword: String = "x"

  def ReadOnly(name: String): String =
    s"$name is read-only (write = false in fukuii.mining.stratum.managed-miners)"

  def NotPolled(name: String): String = s"$name has not answered a poll yet: nothing is sent to it"

  /** What a write's answer says where a command may have reached the miner and no reply told how it ended. */
  val OutcomeUnknown: String = "outcome is not known"

  /** A write while another to the same miner runs: refused, so a client that retries cannot queue a duplicate. */
  def InFlight(name: String): String =
    s"a write to $name is in flight: nothing was sent; read its status once it ends, then try again"

  private val log = LoggerFactory.getLogger(classOf[ManagedMiners])

  private def where(m: ManagedMiner): String = s"${m.address}:${m.port}"

  /** A write that failed: whether it may still have been carried out. */
  private[miners] def outcome(word: String, f: CgminerFailure): String =
    if MinerWriteFailure.lost(f) then s"$word's $OutcomeUnknown (${f.message}); it is not sent again: check the pools"
    else s"$word failed (${f.message})"

  private def failed(word: String, f: CgminerFailure): MinerWriteFailure =
    MinerWriteFailure(MinerWriteFailure.kindOf(f, changed = false), outcome(word, f))

  private def notSent(why: String): MinerWriteFailure = MinerWriteFailure(MinerWriteFailure.Kind.NotSent, why)

  private def notManaged(name: String): MinerWriteFailure =
    MinerWriteFailure(MinerWriteFailure.Kind.NotManaged, s"no managed miner is named $name")

  /** The login `point-here` gives by default (`contracts/stratum.md`: `<address>.<worker>`, the address the coinbase of
    * the blocks the session finds): the node's coinbase, and the miner's name as the worker.
    */
  def defaultUser(coinbase: String, minerName: String): String = s"$coinbase.$minerName"
