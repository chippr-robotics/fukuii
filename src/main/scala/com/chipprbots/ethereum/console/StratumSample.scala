package com.chipprbots.ethereum.console

import java.time.Duration
import java.time.Instant

/** One stratum listener as the Mining view shows it (spec 031 S8, `contracts/observability.md`).
  *
  * @param address
  *   `interface:port`
  * @param plaintextPublic
  *   plaintext on an interface other hosts reach, allowed by `allow-plaintext-public`: drawn as a warning
  * @param up
  *   bound now
  */
final case class StratumListenerRow(
    address: String,
    tls: Boolean,
    plaintextPublic: Boolean,
    dialects: Seq[String],
    up: Boolean
)

/** One worker: a (login, worker) the node counts shares under (`pool_workers`).
  *
  * @param hashrate
  *   hashes a second, from the difficulty credited to its accepted shares over the last 10 minutes
  */
final case class StratumWorkerRow(
    login: String,
    worker: String,
    sessions: Int,
    hashrate: Long,
    accepted: Long,
    stale: Long,
    invalid: Long,
    difficulty: BigInt,
    lastShareAt: Option[Instant]
):
  def key: String = StratumWorkerRow.key(login, worker)

object StratumWorkerRow:
  /** What the selection and the worker detail know a worker by. */
  def key(login: String, worker: String): String = s"$login/$worker"

/** One connection open: its session id, what it logged in as, and its share difficulty now. */
final case class StratumSessionRow(
    id: String,
    login: Option[String],
    worker: Option[String],
    dialect: Option[String],
    remote: String,
    openedAt: Instant,
    difficulty: BigInt
)

/** A found block (`pool_foundBlocks`): `status` is `pending` until a checkpoint judged it. */
final case class StratumFoundRow(
    height: Long,
    hash: String,
    login: String,
    worker: String,
    status: String,
    depth: Long,
    foundAt: Instant
)

/** A ban in force (`pool_bans`): `admin` for the operator's, else the abuse policy's. */
final case class StratumBanRow(key: String, reason: String, until: Instant, admin: Boolean)

/** The service's counters at one moment, for the share chart and the windowed alerts: the judged submits by outcome,
  * the difficulty credited, and the event reads refused with `gap` and streams ended `lagging`, each since the node
  * started.
  */
final case class StratumPoint(at: Instant, shares: Map[String, Long], difficulty: Double, gaps: Long, lagging: Long):
  def share(outcome: String): Long = shares.getOrElse(outcome, 0L)

/** The event outbox (`pool_status`' `outbox`): its state, and from `open` on its seqs, retention, commit time,
  * subscribers, and what it refused.
  */
final case class StratumOutboxRow(
    state: String,
    nextSeq: Long = 0L,
    oldestSeq: Long = 0L,
    retentionCount: Long = 0L,
    commitP99: Option[Duration] = None,
    subscribers: Long = 0L,
    gaps: Long = 0L,
    lagging: Long = 0L,
    dropped: Long = 0L
)

/** A found block the probe saw turn `orphaned` while the dashboard watched. */
final case class StratumOrphan(height: Long, hash: String, at: Instant, count: Int = 1)

/** One pool of a managed miner (spec 031 FR-068), as its last poll listed it.
  *
  * @param active
  *   the pool it works for ([[com.chipprbots.ethereum.stratum.miners.CgPool.active]])
  * @param ours
  *   its `host:port` is this node's stratum
  */
final case class MinerPoolRow(
    index: Int,
    url: String,
    user: String,
    status: String,
    priority: Int,
    active: Boolean,
    ours: Boolean,
    accepted: Long,
    rejected: Long
)

/** One device of a managed miner. `temperature` is None where it reports none. */
final case class MinerDeviceRow(
    index: Int,
    name: String,
    status: String,
    temperature: Option[Double],
    hashrate: Option[Long]
)

/** What `point-here` recorded: the pool to go back to, and the pool it added. */
final case class MinerPoint(
    beforeUrl: String,
    beforeUser: String,
    ourUrl: String,
    ourUser: String,
    added: Boolean = true
)

/** One managed miner (spec 031 FR-068, `contracts/observability.md` § Miner management), as the node's poll last found
  * it. Its pool URLs, users and device names are the miner's own text.
  *
  * @param reachable
  *   None until its first poll; then whether it answered
  * @param hashrate
  *   its five-minute hash rate, hashes a second, as it reports it
  * @param temperatures
  *   every temperature it reports, devices' and `stats`'; empty where it reports none
  * @param fans
  *   its fans' speeds, rpm; empty where it reports none
  */
final case class MinerRow(
    name: String,
    address: String,
    api: String,
    write: Boolean,
    reachable: Option[Boolean] = None,
    error: Option[String] = None,
    changedAt: Option[Instant] = None,
    polledAt: Option[Instant] = None,
    version: Option[String] = None,
    hashrate: Option[Long] = None,
    accepted: Long = 0L,
    rejected: Long = 0L,
    stale: Long = 0L,
    hardwareErrors: Long = 0L,
    temperatures: Vector[Double] = Vector.empty,
    fans: Vector[Int] = Vector.empty,
    uptimeSeconds: Option[Long] = None,
    pools: Vector[MinerPoolRow] = Vector.empty,
    devices: Vector[MinerDeviceRow] = Vector.empty,
    point: Option[MinerPoint] = None
):
  def activePool: Option[MinerPoolRow] = pools.find(_.active)

/** The stratum service, as the probe read it (spec 031 S8): present only on an ETC node with stratum enabled, so its
  * presence is what puts the stratum rows, alerts and the Mining view's panels on screen. The lists (workers, sessions,
  * bans) are read only while the Mining view is on screen ([[TuiState.stratumWant]]); the counters always are.
  *
  * @param points
  *   the counters, a point every five seconds over the last ten minutes, oldest first
  * @param workers
  *   the workers by hashrate, highest first, at most [[StratumSample.MaxWorkers]]; `workerCount` is how many there are
  * @param workerMinutes
  *   the difficulty credited each minute to the worker whose detail is open, oldest first
  * @param newestFound
  *   the block found last, as it was found: the Overview's row, read whatever is on screen
  * @param listsRead
  *   whether the lists (workers, sessions, bans, found blocks) were read for this sample: false until the Mining view
  *   has been on screen for one poll, and drawn as being read, never as empty
  * @param miners
  *   the managed miners (S8c, FR-068), as their own poll last found them: read every poll, a copy of what the poller
  *   holds; empty where none is registered
  */
final case class StratumSample(
    listeners: Seq[StratumListenerRow] = Nil,
    connections: Int = 0,
    maxConnections: Int = 0,
    draining: Boolean = false,
    sessions: Long = 0L,
    jobHeight: Option[Long] = None,
    jobIssuedAt: Option[Instant] = None,
    jobClean: Option[Boolean] = None,
    jobLatencyP50: Option[Duration] = None,
    jobLatencyP99: Option[Duration] = None,
    buildPoolP99: Option[Duration] = None,
    buildSoloP99: Option[Duration] = None,
    soloUsed: Long = 0L,
    soloMax: Long = 0L,
    points: Vector[StratumPoint] = Vector.empty,
    verifyMode: String = "light",
    verifyThreads: Int = 0,
    verifyQueue: Int = 0,
    verifyCapacity: Int = 0,
    verifyP99: Option[Duration] = None,
    workers: Vector[StratumWorkerRow] = Vector.empty,
    workerCount: Int = 0,
    sessionsOpen: Vector[StratumSessionRow] = Vector.empty,
    found: Vector[StratumFoundRow] = Vector.empty,
    orphans: Vector[StratumOrphan] = Vector.empty,
    bans: Vector[StratumBanRow] = Vector.empty,
    banCounts: (Int, Int) = (0, 0),
    abuseActions: Map[String, Long] = Map.empty,
    outbox: Option[StratumOutboxRow] = None,
    workerMinutes: Option[(String, Vector[BigInt])] = None,
    newestFound: Option[StratumFoundRow] = None,
    listsRead: Boolean = false,
    miners: Vector[MinerRow] = Vector.empty
):
  import StratumSample.*

  /** The newest point, and the oldest at most `span` before it (the oldest kept, while fewer have been read). */
  private def ends(span: Duration): Option[(StratumPoint, StratumPoint)] =
    points.lastOption.map { last =>
      val from = last.at.minus(span)
      last -> points.find(p => !p.at.isBefore(from)).getOrElse(last)
    }

  /** The time the points cover, up to `span`. */
  def covered(span: Duration): Duration =
    ends(span).fold(Duration.ZERO)((last, first) => Duration.between(first.at, last.at))

  /** The submits judged `outcome` over the last `span` (or as much of it as is kept). */
  def sharesIn(outcome: String, span: Duration): Long =
    ends(span).fold(0L)((last, first) => (last.share(outcome) - first.share(outcome)).max(0L))

  /** Every judged submit but `busy` (a refusal, not a judgement) over the last `span`. */
  def judgedIn(span: Duration): Long = Outcomes.filter(_ != "busy").map(sharesIn(_, span)).sum

  /** The stale and invalid submits: the bad-share alert's count (`contracts/observability.md`). */
  def badIn(span: Duration): Long = Bad.map(sharesIn(_, span)).sum

  /** The pool's hashrate: the difficulty credited over the last [[HashrateWindow]], a second; None before two points.
    */
  def hashrate: Option[Long] =
    ends(HashrateWindow).flatMap { (last, first) =>
      val seconds = Duration.between(first.at, last.at).toMillis / 1000.0
      Option.when(seconds > 0)(((last.difficulty - first.difficulty).max(0.0) / seconds).round)
    }

  /** Accepted submits a minute, over the last minute kept. */
  def acceptedPerMinute: Long = sharesIn("accepted", Minute)

  /** Stale over every judged submit of the last ten minutes, if any was judged. */
  def staleShare: Option[Double] =
    val judged = judgedIn(Window)
    Option.when(judged > 0)(sharesIn("stale", Window).toDouble / judged)

  /** Event reads refused `gap`, and streams ended `lagging`, over the last ten minutes. */
  def eventTrouble: (Long, Long) =
    ends(Window).fold((0L, 0L))((last, first) =>
      ((last.gaps - first.gaps).max(0L), (last.lagging - first.lagging).max(0L))
    )

  /** The newest found block: from the list while it is read, else the tracker's last (read without its lock). */
  def lastFound: Option[StratumFoundRow] = found.headOption.orElse(newestFound)

object StratumSample:

  /** The window of the share figures, the chart and the alerts. */
  val Window: Duration = Duration.ofMinutes(10)
  val Minute: Duration = Duration.ofMinutes(1)

  /** The pool hashrate's window, as Grafana's `rate(stratum_share_difficulty_total[5m])`. */
  val HashrateWindow: Duration = Duration.ofMinutes(5)

  /** The outcomes of `stratum_shares_total`, in the order the view lists them. */
  val Outcomes: Seq[String] =
    Seq("accepted", "stale", "duplicate", "low_difficulty", "invalid", "malformed", "busy")

  /** The outcomes the bad-share alert counts: stale and invalid, as the contract's alert row says. */
  val Bad: Seq[String] = Seq("stale", "invalid")

  /** The most workers the probe hands the view: more than any screen lists. */
  val MaxWorkers: Int = 200

  /** The found blocks the view keeps, newest first. */
  val MaxFound: Int = 50

/** What the probe reads of the stratum service each poll: the counters only, the lists too while the Mining view is on
  * screen, and one worker's minutes while its detail is open.
  */
enum StratumWant:
  case Counters
  case Lists
  case Worker(login: String, worker: String)
