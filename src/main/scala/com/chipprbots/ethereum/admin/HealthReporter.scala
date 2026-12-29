package com.chipprbots.ethereum.admin

import org.apache.pekko.util.ByteString

import cats.effect.IO

import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.jsonrpc.HeadAdvanceTracker
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.Role

/** A block as the health body names it: `{ "number", "hash" }`. */
final case class BlockRef(number: BigInt, hash: ByteString)

/** 025's exporter, once it registers (spec 023 data-model §3). Nothing registers one yet, so an `ingest` health body
  * carries the `export*` fields as `null`.
  */
trait ExporterHealthSource:
  def exportLag: Option[Long]
  def exportQueueDepth: Option[Long]
  def exportBufferBytes: Option[Long]
  def exportLastError: Option[String]

  /** `0` running, `1` halted, `2` fenced. */
  def exportState: Option[Int]

/** 026's retention window, once it registers: `(fromBlock, toBlock)`. An `archive` reports `fromBlock = 0`. */
trait RetentionWindowSource:
  def window: Option[(BigInt, BigInt)]

/** 026's follower fault and seed block, once it registers. */
trait FollowerFaultSource:
  def fault: Option[String]
  def seedBlock: Option[BlockRef]

/** What the health body is read from. The node's builder implements it over the live node; a test over fakes.
  *
  * Reads that can fail (an ask to a stopped actor, a closed store) are the caller's to survive: [[HealthReporter]]
  * treats a source that fails as one that does not know.
  */
trait HealthSources:
  def role: Role
  def chainKey: String
  def chainId: BigInt
  def version: String

  /** An ETH-family chain (PoS, a fork choice finalizes blocks) rather than an ETC one (only genesis is final). */
  def ethFamily: Boolean

  /** The best stored block; for `sim`, the follower head it last pinned. */
  def head: () => Option[BlockRef]

  /** The genesis block, which the ETC family reports as its finalized block. */
  def genesis: () => Option[BlockRef]

  /** The fork choice's finalized block (ETH family); `None` until the first `forkchoiceUpdated` names one. */
  def forkChoiceFinalized: () => Option[BlockRef]

  /** `ingest` only: the sync controller's status. */
  def syncStatus: IO[SyncProtocol.Status]

  /** `ingest` only: the handshaked peers. */
  def peerCount: IO[Int]

  /** `ingest` only, ETH family: the Engine API is configured to run on this node. */
  def engineApiEnabled: Boolean

  /** `ingest` only, ETH family: a `forkchoiceUpdated` has been applied. */
  def forkchoiceSeen: () => Boolean

  /** Followers and `sim`: the source lag; `None` until spec 026 registers its source (a follower is then not ready). */
  def followerSourceLag: IO[Option[Long]] = IO.pure(None)

  def lifecycle: () => LifecycleState

  /** Whether the head moved lately: `ingest` readiness. */
  def headAdvance: HeadAdvanceTracker

  def exporter: Option[ExporterHealthSource] = None
  def retention: Option[RetentionWindowSource] = None
  def followerFault: Option[FollowerFaultSource] = None

  /** `sim`: whether the follower it reads answers `GET /health` with `ready: true`. */
  def followerHealth: Option[IO[Boolean]] = None

  /** Milliseconds since the epoch. */
  def now: () => Long = () => System.currentTimeMillis()

/** The health body of spec 023 data-model §3, as data. `Option` is a field that may be `null`; the role decides which
  * fields are written at all ([[HealthReporter.toJson]]).
  */
final case class HealthSnapshot(
    role: Role,
    chainKey: String,
    chainId: BigInt,
    head: Option[BlockRef],
    finalized: Option[BlockRef],
    sourceLag: Option[Long],
    ready: Boolean,
    fenced: Boolean,
    lifecycle: LifecycleState,
    exportLag: Option[Long],
    exportQueueDepth: Option[Long],
    exportBufferBytes: Option[Long],
    exportLastError: Option[String],
    exportState: Option[Int],
    retentionWindow: Option[(BigInt, BigInt)],
    fault: Option[String],
    seedBlock: Option[BlockRef],
    version: String,
    timestamp: Long,
    // `ingest`: why the sync has stopped, when it has (B-1149)
    syncStopped: Option[String] = None
)

object HealthReporter:
  import SyncProtocol.Status

  /** Reads every source once and decides readiness (contracts/role-matrix.md §Readiness). Never fails: a source that
    * throws is a value that is not known, and what depends on it is not ready.
    */
  def snapshot(sources: HealthSources, config: AdminConfig): IO[HealthSnapshot] = IO.defer {
    // Everything is read when the IO runs, not when it is built: the node builds it once and runs it on every request
    // and tick, so a read in this method's body would freeze the head and the lifecycle at their first values.
    def known[A](read: => A): Option[A] = scala.util.Try(read).toOption
    def attempt[A](io: => IO[A]): IO[Option[A]] = IO.defer(io).attempt.map(_.toOption)
    val role = sources.role
    val ingest = role == Role.Ingest
    // Only an ingest node has peers and a sync controller; a follower never asks for either (FR-004, SC-005)
    val statusIO: IO[Option[Status]] = if ingest then attempt(sources.syncStatus) else IO.pure(None)
    val peersIO: IO[Option[Int]] = if ingest then attempt(sources.peerCount) else IO.pure(None)
    val followerLagIO: IO[Option[Long]] =
      if ingest then IO.pure(None) else attempt(sources.followerSourceLag).map(_.flatten)
    val simFollowerIO: IO[Boolean] =
      if role == Role.Sim then sources.followerHealth.fold(IO.pure(false))(io => attempt(io).map(_.contains(true)))
      else IO.pure(false)
    // the store reads block, so they run on the blocking pool, not on a compute thread
    val storeIO: IO[(LifecycleState, Option[BlockRef], Option[BlockRef])] = IO.blocking {
      val state = sources.lifecycle()
      val head = known(sources.head()).flatten
      // ETC: only genesis is final (research D-6); ETH: whatever the fork choice has finalized
      val finalized =
        if sources.ethFamily then known(sources.forkChoiceFinalized()).flatten else known(sources.genesis()).flatten
      (state, head, finalized)
    }
    for
      (state, head, finalized) <- storeIO
      status <- statusIO
      peers <- peersIO
      followerLag <- followerLagIO
      simFollowerReady <- simFollowerIO
    yield
      val lag = if ingest then status.flatMap(ingestLag) else followerLag
      val fenced = state == LifecycleState.Fenced
      val running = state == LifecycleState.Running
      val withinLag = lag.forall(_ <= config.readyLagBlocks)
      val ready = role match
        case Role.Ingest =>
          // a sync that stopped for good, or a controller that does not answer, is not ready
          val syncAlive = status.exists { case Status.Stopped(_) => false; case _ => true }
          running && syncAlive && head.exists(h => sources.headAdvance.advanced(h.number)) &&
          chainSignal(sources, peers) && withinLag
        case Role.Replica | Role.Archive =>
          // spec 026 registers the follower's source; until it does the lag is null, and a follower with no known lag is
          // not ready (nothing says it is within the bound)
          running && head.isDefined && lag.exists(_ <= config.readyLagBlocks)
        case Role.Sim =>
          running && simFollowerReady && lag.exists(_ <= config.readyLagBlocks)
      val exporter = if ingest then sources.exporter else None
      val retention = if role.isFollower then sources.retention.flatMap(r => known(r.window).flatten) else None
      val fault = if role.isFollower then sources.followerFault else None
      HealthSnapshot(
        role = role,
        chainKey = sources.chainKey,
        chainId = sources.chainId,
        head = head,
        finalized = finalized,
        sourceLag = lag,
        ready = ready,
        fenced = fenced,
        lifecycle = state,
        exportLag = exporter.flatMap(e => known(e.exportLag).flatten),
        exportQueueDepth = exporter.flatMap(e => known(e.exportQueueDepth).flatten),
        exportBufferBytes = exporter.flatMap(e => known(e.exportBufferBytes).flatten),
        exportLastError = exporter.flatMap(e => known(e.exportLastError).flatten),
        exportState = exporter.flatMap(e => known(e.exportState).flatten),
        retentionWindow = retention,
        fault = fault.flatMap(f => known(f.fault).flatten),
        seedBlock = fault.flatMap(f => known(f.seedBlock).flatten),
        version = sources.version,
        timestamp = sources.now(),
        syncStopped = status.collect { case Status.Stopped(why) => why }
      )
  }

  /** `ingest`'s `sourceLag`: the best known peer height minus the head. `NotSyncing` is said before a sync starts and
    * by a node level with its peers alike, so it is unknown (`null`), not zero; `Stopped` has no lag.
    */
  private[admin] def ingestLag(status: Status): Option[Long] = status match
    case Status.Syncing(_, progress, _) => Some((progress.target - progress.current).max(0).min(Long.MaxValue).toLong)
    case Status.SyncDone                => Some(0L)
    case Status.NotSyncing              => None
    case Status.Stopped(_)              => None

  /** ETC family: at least one peer. ETH family: the Engine API runs and has seen a `forkchoiceUpdated`, or (before the
    * merge, on a devnet) a peer.
    */
  private def chainSignal(sources: HealthSources, peers: Option[Int]): Boolean =
    val peered = peers.exists(_ >= 1)
    if sources.ethFamily then
      peered || (sources.engineApiEnabled && scala.util.Try(sources.forkchoiceSeen()).getOrElse(false))
    else peered

  // ---- JSON ----

  /** The body, with the keys and the order of data-model §3. Exporter fields are written for `ingest` only,
    * `retentionWindow`, `fault` and `seedBlock` for the followers only; everything else is always there, `null` where
    * not known.
    */
  def toJson(s: HealthSnapshot): JObject =
    def num(n: BigInt): JValue = JInt(n)
    def opt[A](a: Option[A])(f: A => JValue): JValue = a.fold[JValue](JNull)(f)
    def block(b: Option[BlockRef]): JValue =
      JObject(
        "number" -> opt(b.map(_.number))(num),
        "hash" -> opt(b.map(r => "0x" + Hex.toHexString(r.hash.toArray)))(JString(_))
      )
    val common: List[JField] = List(
      "role" -> JString(s.role.key),
      "chainKey" -> JString(s.chainKey),
      "chainId" -> JInt(s.chainId),
      "head" -> block(s.head),
      "finalized" -> block(s.finalized),
      "sourceLag" -> opt(s.sourceLag)(l => JLong(l)),
      "ready" -> JBool(s.ready),
      "fenced" -> JBool(s.fenced),
      "lifecycle" -> JString(s.lifecycle.key)
    )
    val exporter: List[JField] =
      if s.role == Role.Ingest then
        List(
          "exportLag" -> opt(s.exportLag)(JLong(_)),
          "exportQueueDepth" -> opt(s.exportQueueDepth)(JLong(_)),
          "exportBufferBytes" -> opt(s.exportBufferBytes)(JLong(_)),
          "exportLastError" -> opt(s.exportLastError)(JString(_)),
          "exportState" -> opt(s.exportState)(i => JInt(i)),
          "syncStopped" -> opt(s.syncStopped)(JString(_))
        )
      else Nil
    val follower: List[JField] =
      if s.role.isFollower then
        List(
          "retentionWindow" -> opt(s.retentionWindow) { case (from, to) =>
            JObject("fromBlock" -> num(from), "toBlock" -> num(to))
          },
          "fault" -> opt(s.fault)(JString(_)),
          "seedBlock" -> block(s.seedBlock)
        )
      else Nil
    JObject(common ++ exporter ++ follower ++ List("version" -> JString(s.version), "timestamp" -> JLong(s.timestamp)))

  def render(s: HealthSnapshot): String = JsonMethods.compact(JsonMethods.render(toJson(s)))
