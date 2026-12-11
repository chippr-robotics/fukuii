package com.chipprbots.ethereum.console

import java.time.Clock
import java.time.Duration
import java.time.Instant

import com.chipprbots.ethereum.metrics.LatencyHistogram
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.StratumPool

/** The stratum service as the TUI reads it (spec 031 S8), on the probe's thread, from the node's own objects: the
  * [[StratumPool]] the `pool` namespace reads and the in-process figures of [[StratumMetrics]]. It calls no RPC and
  * changes nothing.
  *
  * Each poll reads the counters, which are atomic reads. The lists that copy a table under a lock the sessions take
  * (the workers, the sessions open, the bans) are read only while `want` says the Mining view is on screen, and at most
  * once a second however often the probe polls. One worker's minutes are read only while its detail is open.
  *
  * It keeps a point of the counters every five seconds for ten minutes (the share chart, the windowed alerts) and a
  * snapshot of each latency histogram as often, whose difference over the window gives the percentiles. A found block
  * it sees turn `orphaned` is remembered for ten minutes (the alert); the found blocks it sees at its first poll are
  * its baseline, so an orphan from before the dashboard opened raises nothing.
  *
  * Not thread-safe: only the probe thread calls it.
  */
final class StratumReader(pool: StratumPool, want: () => StratumWant, clock: Clock = Clock.systemUTC())
    extends (() => Option[StratumSample]):
  import StratumReader.*

  private var points: Vector[StratumPoint] = Vector.empty
  private var latencies: Vector[(Instant, Latencies)] = Vector.empty
  private var statuses: Option[Map[String, String]] = None
  private var orphans: Vector[StratumOrphan] = Vector.empty
  private var lists: Option[(Instant, Lists)] = None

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
    val found = pool.tracker.fold(Vector.empty[StratumFoundRow])(
      _.snapshot(None, Int.MaxValue).map(foundRow).sortBy(b => (-b.height, b.hash)).toVector
    )
    observe(found, now)
    val wanted = want()
    val listed = wanted match
      case StratumWant.Counters => None
      case _ =>
        if lists.forall((at, _) => Duration.between(at, now).compareTo(ListEvery) >= 0) then
          lists = Some(now -> readLists())
        lists.map(_._2)
    if wanted == StratumWant.Counters then lists = None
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
            plaintextPublic =
              !l.tls && !com.chipprbots.ethereum.jsonrpc.server.RpcExposureCheck.isLoopback(l.interface),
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
        found = found.take(StratumSample.MaxFound),
        orphans = orphans,
        bans = listed.fold(Vector.empty[StratumBanRow])(_.bans),
        banCounts = (pool.abuse.banCount("ip"), pool.abuse.banCount("login")),
        abuseActions = com.chipprbots.ethereum.stratum.AbuseAction.values.toSeq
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
        workerMinutes = wanted match
          case StratumWant.Worker(login, worker) =>
            scala.util
              .Try(com.chipprbots.ethereum.domain.Address(login))
              .toOption
              .map(address => StratumWorkerRow.key(login, worker) -> pool.stats.minutes(address, worker))
          case _ => None
      )
    )

  /** A found block's status as it was at the last poll, and the ones that turned `orphaned` since. */
  private def observe(found: Vector[StratumFoundRow], now: Instant): Unit =
    val current = found.map(b => b.hash -> b.status).toMap
    statuses.foreach { before =>
      found
        .filter(b => b.status == "orphaned" && !before.get(b.hash).contains("orphaned"))
        .foreach(b => orphans :+= StratumOrphan(b.height, b.hash, now))
    }
    statuses = Some(current)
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
    Lists(workers, all.size, sessions, bans.toVector)

object StratumReader:

  /** A point of the counters every five seconds, kept ten minutes (and one more step, so a window is whole). */
  val Step: Duration = Duration.ofSeconds(5)
  val Kept: Duration = StratumSample.Window.plus(Step)

  /** The lists are read at most this often. */
  val ListEvery: Duration = Duration.ofSeconds(1)

  final private case class Lists(
      workers: Vector[StratumWorkerRow],
      workerCount: Int,
      sessions: Vector[StratumSessionRow],
      bans: Vector[StratumBanRow]
  )

  private def foundRow(b: com.chipprbots.ethereum.stratum.FoundBlock): StratumFoundRow =
    StratumFoundRow(
      b.height.toLong,
      "0x" + org.bouncycastle.util.encoders.Hex.toHexString(b.blockHash.toArray),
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
