package com.chipprbots.ethereum.console

import java.time.Clock
import java.time.Duration
import java.time.Instant

import scala.util.Try

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck
import com.chipprbots.ethereum.metrics.LatencyHistogram
import com.chipprbots.ethereum.stratum.AbuseAction
import com.chipprbots.ethereum.stratum.FoundBlock
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.miners.CgPool
import com.chipprbots.ethereum.stratum.miners.ManagedMiners
import com.chipprbots.ethereum.stratum.miners.MinerStatus

/** The stratum service as the TUI reads it (spec 031 S8), on the probe's thread, from the node's own objects: the
  * [[StratumPool]] the `pool` namespace reads and the in-process figures of [[StratumMetrics]]. It calls no RPC and
  * changes nothing.
  *
  * Each poll reads the counters, which are atomic or volatile reads. What copies a table under a lock the sessions, the
  * abuse policy or the found-block tracker take (the workers, the sessions open, the bans and their counts, the found
  * blocks) is read only while `want` says the Mining view is on screen, and about once a second (one probe period late
  * at most) however often the probe polls; at once when the view opens, or a worker's detail opens or closes. One
  * worker's minutes are read only while its detail is open, on their own once-a-second gate: moving to another worker
  * reads its minutes alone. A clock that stepped back expires both. Off the view, nothing of them is kept.
  *
  * It keeps a point of the counters every five seconds for ten minutes (the share chart, the windowed alerts) and a
  * snapshot of each latency histogram as often, whose difference over the window gives the percentiles. A found block
  * the tracker turns `orphaned` is remembered for ten minutes (the alert), read from the tracker's count of them; the
  * count at the first poll is the baseline, so an orphan from before the dashboard opened raises nothing.
  *
  * Not thread-safe: only the probe thread calls it.
  */
final class StratumReader(
    pool: StratumPool,
    want: () => StratumWant,
    clock: Clock = Clock.systemUTC(),
    miners: () => Vector[MinerRow] = () => Vector.empty
) extends (() => Option[StratumSample]):
  import StratumReader.*

  private var points: Vector[StratumPoint] = Vector.empty
  private var latencies: Vector[(Instant, Latencies)] = Vector.empty
  private var orphanedSeen: Option[Long] = None
  private var orphans: Vector[StratumOrphan] = Vector.empty
  // when read, and whether for a worker's detail (its opening or closing reads them again)
  private var lists: Option[(Instant, Boolean, Lists)] = None
  private var minutes: Option[(Instant, (String, String), Option[(String, Vector[BigInt])])] = None

  def apply(): Option[StratumSample] =
    val now = clock.instant()
    val config = pool.config
    val point = StratumPoint(
      now,
      StratumMetrics.shareTotals,
      StratumMetrics.shareDifficultyTotal,
      StratumMetrics.eventsGapTotal,
      StratumMetrics.eventsLaggingTotal
    )
    if points.lastOption.forall(p => Duration.between(p.at, now).compareTo(Step) >= 0) then
      points = (points :+ point).filter(p => Duration.between(p.at, now).compareTo(Kept) <= 0)
      latencies =
        (latencies :+ (now -> Latencies.now())).filter((at, _) => Duration.between(at, now).compareTo(Kept) <= 0)
    // the latest point always: the figures are of now, the chart steps every five seconds
    val shown = points.init :+ point
    val windowed = latencies.headOption.fold(Latencies.now())(oldest => Latencies.now().since(oldest._2))
    observeOrphans(now)
    val wanted = want()
    val listed = wanted match
      case StratumWant.Counters =>
        lists = None
        None
      case _ =>
        val detail = wanted.isInstanceOf[StratumWant.Worker]
        if lists.forall((at, was, _) => was != detail || expired(at, now)) then lists = Some((now, detail, readLists()))
        lists.map(_._3)
    val workerMinutes = wanted match
      case StratumWant.Worker(login, worker) =>
        if minutes.forall((at, key, _) => key != (login, worker) || expired(at, now)) then
          minutes = Some((now, (login, worker), readMinutes(login, worker)))
        minutes.flatMap(_._3)
      case _ =>
        minutes = None
        None
    val (outbox, state) = pool.eventsSnapshot
    val up = StratumMetrics.listenersUp
    val (used, max) = StratumMetrics.soloCoinbasesNow
    val job = pool.currentJob
    Some(
      StratumSample(
        listeners = config.listeners.map { l =>
          val address = s"${l.interface}:${l.port}"
          StratumListenerRow(
            address,
            l.tls,
            plaintextPublic = !l.tls && !RpcExposureCheck.isLoopback(l.interface),
            l.dialects.map(_.label).toSeq.sorted,
            // a listener not yet tried is not said to be down: the server sets each once its bind ends
            up.getOrElse(address, true)
          )
        },
        connections = pool.connectionsOpen,
        maxConnections = config.maxConnections,
        draining = pool.isDraining,
        sessions = pool.sessions,
        jobHeight = job.map(_.height.toLong),
        jobIssuedAt = job.map(_.issuedAt),
        jobClean = job.map(_.clean),
        jobLatencyP50 = windowed.job.percentile(0.50).map(Duration.ofNanos),
        jobLatencyP99 = windowed.job.percentile(0.99).map(Duration.ofNanos),
        buildPoolP99 = windowed.poolBuild.percentile(0.99).map(Duration.ofNanos),
        buildSoloP99 = windowed.soloBuild.percentile(0.99).map(Duration.ofNanos),
        soloUsed = used,
        soloMax = max,
        points = shown,
        verifyMode = config.verification.mode.label,
        verifyThreads = config.verificationThreads,
        verifyQueue = StratumMetrics.verifyQueueNow,
        verifyCapacity = config.verificationQueue,
        verifyP99 = windowed.verify.percentile(0.99).map(Duration.ofNanos),
        workers = listed.fold(Vector.empty[StratumWorkerRow])(_.workers),
        workerCount = listed.fold(0)(_.workerCount),
        sessionsOpen = listed.fold(Vector.empty[StratumSessionRow])(_.sessions),
        found = listed.fold(Vector.empty[StratumFoundRow])(_.found),
        newestFound = pool.tracker.flatMap(_.newest).map(foundRow),
        listsRead = listed.isDefined,
        orphans = orphans,
        bans = listed.fold(Vector.empty[StratumBanRow])(_.bans),
        banCounts = listed.fold((0, 0))(_.banCounts),
        abuseActions = AbuseAction.values.toSeq
          .map(a => a.label -> StratumMetrics.abuseActionCount(a).toLong)
          .toMap,
        outbox = Some(
          outbox.fold(StratumOutboxRow(state.label))(o =>
            StratumOutboxRow(
              state.label,
              nextSeq = o.nextSeq,
              oldestSeq = o.oldestSeq,
              retentionCount = config.events.retentionCount,
              commitP99 = windowed.commit.percentile(0.99).map(Duration.ofNanos),
              subscribers = StratumMetrics.eventSubscribersNow,
              gaps = StratumMetrics.eventsGapTotal,
              lagging = StratumMetrics.eventsLaggingTotal,
              dropped = o.dropped
            )
          )
        ).filter(_ => config.events.enabled),
        workerMinutes = workerMinutes,
        miners = miners()
      )
    )

  /** The judgements that turned a block `orphaned` since the last poll, from the tracker's volatile count: each is
    * remembered for ten minutes, with the last block turned. The count at the first poll is the baseline.
    */
  private def observeOrphans(now: Instant): Unit =
    pool.tracker.foreach { tracker =>
      val (count, last) = tracker.orphaned
      // several between two polls are one entry: how many, and the last block turned
      orphanedSeen.filter(count > _).foreach { seen =>
        last.foreach((height, hash) =>
          orphans :+= StratumOrphan(height.toLong, "0x" + Hex.toHexString(hash.toArray), now, (count - seen).toInt)
        )
      }
      orphanedSeen = Some(count)
    }
    orphans = orphans.filter(o => Duration.between(o.at, now).compareTo(StratumSample.Window) <= 0)

  private def readLists(): Lists =
    val all = pool.stats.snapshot
    val workers = all
      .sortBy(w => (-w.hashrateEstimate, w.login.toString, w.worker))
      .take(StratumSample.MaxWorkers)
      .map(w =>
        StratumWorkerRow(
          w.login.toString,
          w.worker,
          w.sessions,
          w.hashrateEstimate.min(BigInt(Long.MaxValue)).toLong,
          w.accepted,
          w.stale,
          w.invalid,
          w.shareDifficulty,
          w.lastShareAt.map(Instant.ofEpochMilli)
        )
      )
      .toVector
    val sessions = pool.abuse.open
      .map(l =>
        StratumSessionRow(
          l.id,
          l.login().map(_.toString),
          l.worker,
          l.dialect,
          l.remote.fold(l.ip.getHostAddress)(r => s"${r.getAddress.getHostAddress}:${r.getPort}"),
          Instant.ofEpochMilli(l.openedAt),
          l.difficulty
        )
      )
      .sortBy(s => (s.openedAt, s.id))
      .toVector
    val bans = pool.abuse.bans.map(b => StratumBanRow(b.key.toString, b.reason, Instant.ofEpochMilli(b.until), b.admin))
    val found = pool.tracker.fold(Vector.empty[StratumFoundRow])(
      _.snapshot(None, Int.MaxValue)
        .map(foundRow)
        .sortBy(b => (-b.height, b.hash))
        .take(StratumSample.MaxFound)
        .toVector
    )
    val banCounts = (pool.abuse.banCount("ip"), pool.abuse.banCount("login"))
    Lists(workers, all.size, sessions, bans.toVector, found, banCounts)

  private def readMinutes(login: String, worker: String): Option[(String, Vector[BigInt])] =
    Try(Address(login)).toOption match
      case Some(address) => Some(StratumWorkerRow.key(login, worker) -> pool.stats.minutes(address, worker))
      case None =>
        log.debug(s"Stratum worker detail: '$login' is not an address; its minutes are not read")
        None

object StratumReader:

  /** A point of the counters every five seconds, kept ten minutes (and one more step, so a window is whole). */
  val Step: Duration = Duration.ofSeconds(5)
  val Kept: Duration = StratumSample.Window.plus(Step)

  /** The lists are read at most this often. */
  val ListEvery: Duration = Duration.ofSeconds(1)

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[StratumReader])

  /** The managed miners as the poller last found them (S8c, FR-068): its copy, read without waiting on a miner. */
  def minerRows(miners: ManagedMiners): Vector[MinerRow] = miners.status.map(minerRow(miners, _))

  def minerRow(miners: ManagedMiners, s: MinerStatus): MinerRow =
    val m = s.miner
    val active = CgPool.active(s.pools).map(_.index)
    MinerRow(
      name = m.name,
      address = s"${m.address}:${m.port}",
      api = m.api,
      write = m.write,
      reachable = s.reachable,
      error = s.error,
      changedAt = s.changedAt,
      polledAt = s.polledAt,
      version = s.version.map(v => s"cgminer ${v.miner}, API ${v.api}"),
      hashrate = s.summary.flatMap(_.hashrate5m).map(h => h.min(Long.MaxValue.toDouble).round),
      accepted = s.summary.fold(0L)(_.accepted),
      rejected = s.summary.fold(0L)(_.rejected),
      stale = s.summary.fold(0L)(_.stale),
      hardwareErrors = s.summary.fold(0L)(_.hardwareErrors),
      temperatures = s.devices.flatMap(_.temperature) ++ s.stats.fold(Vector.empty[Double])(_.temperatures),
      fans = s.stats.fold(Vector.empty[Int])(_.fans),
      uptimeSeconds = s.summary.map(_.elapsedSeconds),
      pools = s.pools.map(p =>
        MinerPoolRow(
          p.index,
          p.url,
          p.user,
          p.status,
          p.priority,
          active.contains(p.index),
          miners.isOurs(m, p.url),
          p.accepted,
          p.rejected
        )
      ),
      devices = s.devices.map(d =>
        MinerDeviceRow(
          d.index,
          d.name,
          d.status,
          d.temperature,
          d.hashrate5m.map(h => h.min(Long.MaxValue.toDouble).round)
        )
      ),
      point = miners.pointed(m.name).map(r => MinerPoint(r.beforeUrl, r.beforeUser, r.ourUrl, r.ourUser, r.added))
    )

  final private case class Lists(
      workers: Vector[StratumWorkerRow],
      workerCount: Int,
      sessions: Vector[StratumSessionRow],
      bans: Vector[StratumBanRow],
      found: Vector[StratumFoundRow],
      banCounts: (Int, Int)
  )

  /** A copy read at `at` is read again from `at + ListEvery`, or at once if the clock is now before `at`. */
  private[console] def expired(at: Instant, now: Instant): Boolean =
    now.isBefore(at) || !now.isBefore(at.plus(ListEvery))

  private def foundRow(b: FoundBlock): StratumFoundRow =
    StratumFoundRow(
      b.height.toLong,
      "0x" + Hex.toHexString(b.blockHash.toArray),
      b.login.toString,
      b.worker,
      b.statusLabel,
      b.depth,
      Instant.ofEpochMilli(b.foundAt)
    )

  /** The in-process latency histograms at one moment. */
  final private case class Latencies(
      job: LatencyHistogram.Snapshot,
      poolBuild: LatencyHistogram.Snapshot,
      soloBuild: LatencyHistogram.Snapshot,
      verify: LatencyHistogram.Snapshot,
      commit: LatencyHistogram.Snapshot
  ):
    /** What was recorded after `older`: each bucket's count less its count then. */
    def since(older: Latencies): Latencies =
      Latencies(
        diff(job, older.job),
        diff(poolBuild, older.poolBuild),
        diff(soloBuild, older.soloBuild),
        diff(verify, older.verify),
        diff(commit, older.commit)
      )

  private object Latencies:
    def now(): Latencies =
      val r = StratumMetrics.Recent
      Latencies(
        r.jobLatency.snapshot,
        r.poolBuild.snapshot,
        r.soloBuild.snapshot,
        r.verify.snapshot,
        r.eventsCommit.snapshot
      )

  /** The recordings of `newer` not in `older`. The maximum is `newer`'s: the longest since the start, which only caps a
    * percentile from above.
    */
  private[console] def diff(
      newer: LatencyHistogram.Snapshot,
      older: LatencyHistogram.Snapshot
  ): LatencyHistogram.Snapshot =
    LatencyHistogram.Snapshot(
      newer.counts.zipAll(older.counts, 0L, 0L).map((n, o) => (n - o).max(0L)),
      (newer.sumNanos - older.sumNanos).max(0L),
      newer.maxNanos
    )
