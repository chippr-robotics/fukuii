package com.chipprbots.ethereum.admin

import org.apache.pekko.util.ByteString

import cats.effect.IO

import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.jsonrpc.HeadAdvanceTracker
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.Role

/** A block as the health body names it: `{ "number", "hash" }`. `timestamp` is its header's, in seconds, where a reader
  * needs it: the head's age is judged by it (B-1336).
  */
final case class BlockRef(number: BigInt, hash: ByteString, timestamp: Option[Long] = None)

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

  /** `ingest` only: the limits of this chain, and what keeps readiness from flapping. One for every reader of it. */
  def readiness: ReadinessGate

  /** By which rules the node is refused (B-1336). */
  def readinessRules: ReadinessRules

  /** `ingest` only, ETH family: what the Engine API knows of the consensus client (B-1336). */
  def consensusClient: () => ConsensusClientView

  /** `ingest` only, ETH family: the blocks between the head and the head the consensus client named last; `None` when
    * it named none, when its header is not stored, or when it is on another branch. Given the head already read.
    */
  def behindNamedHead: BlockRef => Option[Long]

  def exporter: Option[ExporterHealthSource] = None
  def retention: Option[RetentionWindowSource] = None
  def followerFault: Option[FollowerFaultSource] = None

  /** `sim`: whether the follower it reads answers `GET /health` with `ready: true`. */
  def followerHealth: Option[IO[Boolean]] = None

  /** Milliseconds of a clock that only goes forward, from any beginning: for how long something has lasted. */
  def monotonic: () => Long = () => System.nanoTime() / 1_000_000L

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
    syncStopped: Option[String] = None,
    // why `ready` is false; empty when it is true (B-1336)
    notReady: List[NotReady] = Nil,
    // `ingest`: the seconds since the head block's timestamp
    headAge: Option[Long] = None,
    // what the strict rules would refuse for, where they are not in force (B-1336)
    waived: List[NotReady] = Nil,
    strict: Boolean = true
):
  def verdict: Verdict = Verdict(notReady, waived, strict)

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
    val storeIO: IO[(LifecycleState, Option[BlockRef], Option[BlockRef], Option[Long])] = IO.blocking {
      val state = sources.lifecycle()
      val head = known(sources.head()).flatten
      // ETC: only genesis is final (research D-6); ETH: whatever the fork choice has finalized
      val finalized =
        if sources.ethFamily then known(sources.forkChoiceFinalized()).flatten else known(sources.genesis()).flatten
      val behindNamed =
        if ingest && sources.ethFamily then head.flatMap(h => known(sources.behindNamedHead(h)).flatten) else None
      (state, head, finalized, behindNamed)
    }
    for
      (state, head, finalized, behindNamed) <- storeIO
      status <- statusIO
      peers <- peersIO
      followerLag <- followerLagIO
      simFollowerReady <- simFollowerIO
    yield
      // "not syncing" is no lag; behind a consensus client the head it named last gives one (B-1336)
      val lag = if ingest then status.flatMap(s => ingestLag(s).orElse(behindNamed)) else followerLag
      val now = sources.now()
      val fenced = state == LifecycleState.Fenced
      def followerLagReasons: List[NotReady] = lag match
        // spec 026 registers the follower's source; until it does the lag is null, and a follower with no known lag is
        // not ready (nothing says it is within the bound)
        case None => List(NotReady(NotReady.LagUnknown, "it is not known how far the node is behind its source"))
        case Some(l) if l > config.readyLagBlocks =>
          List(
            NotReady(
              NotReady.Behind,
              s"$l blocks behind its source, and fukuii.admin.ready-lag-blocks is ${config.readyLagBlocks}"
            )
          )
        case Some(_) => Nil
      val noHead = Option.when(head.isEmpty)(NotReady(NotReady.NoHead, "no block is stored")).toList
      val lifecycle = Option
        .when(state != LifecycleState.Running)(NotReady(NotReady.Lifecycle, s"the node is ${state.key}"))
        .toList
      val strict = sources.readinessRules == ReadinessRules.Strict
      val judged = role match
        case Role.Ingest =>
          // a sync that stopped for good, or a controller that does not answer, is not ready
          val sync = status match
            case Some(Status.Stopped(why)) => List(NotReady(NotReady.SyncStopped, s"the sync stopped: $why"))
            case None                      => List(NotReady(NotReady.SyncSilent, "the sync controller does not answer"))
            case _                         => Nil
          val monotonic = sources.monotonic()
          val facts = head.map(factsOf(sources, _, status, peers, lag, now, monotonic))
          val reasons = sync ++ noHead ++
            facts.toList.flatMap(IngestReadiness.reasons(_, sources.readiness.limits, config.readyLagBlocks))
          val running = state == LifecycleState.Running
          sources.readinessRules match
            // a drained or fenced node is stopped on purpose: what that does to its sync is not judged as time unwell
            case ReadinessRules.Strict =>
              Verdict(if running then sources.readiness.judge(monotonic, reasons) else reasons)
            case ReadinessRules.AsBefore(advise) =>
              val refused = sync ++ noHead ++
                facts.toList.flatMap(IngestReadiness.reasonsAsBefore(_, status, config.readyLagBlocks))
              val waived =
                if running then sources.readiness.waived(monotonic, reasons, refused, advise)
                else reasons.filterNot(r => refused.exists(_.code == r.code))
              Verdict(refused, waived)
        case Role.Replica | Role.Archive => Verdict(noHead ++ followerLagReasons)
        case Role.Sim =>
          Verdict(
            Option
              .when(!simFollowerReady)(NotReady(NotReady.FollowerNotReady, "the follower it reads is not ready"))
              .toList ++ followerLagReasons
          )
      val notReady = lifecycle ++ judged.notReady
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
        ready = notReady.isEmpty,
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
        timestamp = now,
        syncStopped = status.collect { case Status.Stopped(why) => why },
        notReady = notReady,
        headAge = if ingest then head.flatMap(_.timestamp).map(IngestReadiness.ageOf(now, _).toSeconds) else None,
        waived = judged.waived,
        strict = strict
      )
  }

  /** `ingest`'s `sourceLag`: the best known peer height minus the head. `NotSyncing` is said before a sync starts and
    * by a node level with its peers alike, so it is unknown (`null`), not zero; `Stopped` has no lag. A sync with no
    * target is one that has not begun, is paused, or is between two attempts (`SyncController.replySyncing` answers
    * target 0): unknown too, and read as zero until B-1336.
    */
  private[admin] def ingestLag(status: Status): Option[Long] = status match
    case Status.Syncing(_, progress, _) if progress.target <= 0 => None
    case Status.Syncing(_, progress, _) => Some((progress.target - progress.current).max(0).min(Long.MaxValue).toLong)
    case Status.SyncDone                => Some(0L)
    case Status.NotSyncing              => None
    case Status.Stopped(_)              => None

  /** What [[IngestReadiness]] judges. Without a consensus client, "not syncing" is what a healthy node says while it
    * imports an announced block, and one whose peers are all behind it always (B-655, B-682): its lag is not expected
    * to be known, and the head's age bounds it. In every other state of the sync it is.
    */
  private def factsOf(
      sources: HealthSources,
      head: BlockRef,
      status: Option[Status],
      peers: Option[Int],
      lag: Option[Long],
      now: Long,
      monotonic: Long
  ): IngestReadiness.Facts =
    val behindClient = sources.ethFamily && sources.engineApiEnabled
    IngestReadiness.Facts(
      now = now,
      monotonic = monotonic,
      head = head,
      advancing = sources.headAdvance.advanced(head.number),
      lag = lag,
      lagExpected = status.exists {
        case Status.Syncing(_, _, _) => true
        case Status.NotSyncing       => behindClient
        case _                       => false
      },
      peers = peers.getOrElse(0),
      behindConsensusClient = behindClient,
      forkChoiceSeen = scala.util.Try(sources.forkchoiceSeen()).getOrElse(false),
      consensusClient =
        if behindClient then scala.util.Try(sources.consensusClient()).getOrElse(ConsensusClientView())
        else ConsensusClientView()
    )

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
      "notReady" -> reasonsJson(s.notReady),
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
          "syncStopped" -> opt(s.syncStopped)(JString(_)),
          "headAge" -> opt(s.headAge)(JLong(_)),
          "waived" -> reasonsJson(s.waived)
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

  private def reasonsJson(reasons: List[NotReady]): JArray =
    JArray(reasons.map(r => JObject("code" -> JString(r.code), "message" -> JString(r.message))))

  /** The body of a `GET /ready` that is answered 200: what was waived with it, where something was. */
  def readyJson(s: HealthSnapshot): JObject =
    JObject(("ready" -> JBool(true)) :: Option.when(s.waived.nonEmpty)("waived" -> reasonsJson(s.waived)).toList)

  def render(s: HealthSnapshot): String = JsonMethods.compact(JsonMethods.render(toJson(s)))
