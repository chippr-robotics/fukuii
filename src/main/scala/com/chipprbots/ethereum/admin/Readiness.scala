package com.chipprbots.ethereum.admin

import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.concurrent.duration.*

import com.chipprbots.ethereum.consensus.engine.EngineCallLog
import com.chipprbots.ethereum.consensus.engine.EngineCallRecord
import com.chipprbots.ethereum.utils.Logger

/** One reason why a node is not ready (B-1336): a `code` for a machine, which does not change, and a `message` for its
  * operator.
  */
final case class NotReady(code: String, message: String)

object NotReady:
  val Lifecycle = "lifecycle"
  val NoHead = "no_head"
  val SyncStopped = "sync_stopped"
  val SyncSilent = "sync_silent"
  val NoPeers = "no_peers"
  val HeadOld = "head_old"
  val HeadNotAdvancing = "head_not_advancing"
  val Behind = "behind"
  val LagUnknown = "lag_unknown"
  val NoForkChoice = "no_fork_choice"
  val ConsensusClientSilent = "consensus_client_silent"
  val ForkChoiceRefused = "fork_choice_refused"
  val FollowerNotReady = "follower_not_ready"
  val Settling = "settling"

  /** A time as a reason says it: `73 s`, `12 min`, `5 h`. */
  private[admin] def span(d: FiniteDuration): String =
    val s = d.toSeconds.max(0L)
    if s < 180 then s"$s s" else if s < 3 * 3600 then s"${s / 60} min" else s"${s / 3600} h"

/** What is said of a node's readiness: what it is refused for, and what is wrong and waived while no consensus client
  * has called ([[IngestReadiness.awaitsClient]]). It is ready when nothing is in `notReady`.
  */
final case class Verdict(notReady: List[NotReady], waived: List[NotReady] = Nil)

/** What the Engine API knows of the consensus client, each time in milliseconds of a monotonic clock
  * ([[HealthSources.monotonic]]), which a correction of the wall clock does not move.
  *
  * @param lastCallAt
  *   its last engine call of any kind, `engine_exchangeCapabilities` included; none since the node started, or none
  *   kept
  * @param lastForkChoiceAt
  *   its last `engine_forkchoiceUpdated`, whatever it was answered
  * @param refusedSince
  *   the first fork choice of the run answered with anything but VALID (SYNCING, INVALID, an error) that is still open;
  *   none when the last one was VALID
  * @param lastAnswer
  *   what the last fork choice was answered
  * @param unauthorized
  *   the requests refused for their JWT since the node started
  */
final case class ConsensusClientView(
    lastCallAt: Option[Long] = None,
    lastForkChoiceAt: Option[Long] = None,
    refusedSince: Option[Long] = None,
    lastAnswer: Option[String] = None,
    unauthorized: Long = 0L
)

object ConsensusClientView:

  /** From the calls the node keeps (`EngineCallLog`). */
  def of(kept: Seq[EngineCallRecord], unauthorized: Long): ConsensusClientView =
    val calls = kept.sortBy(_.endedNanos)
    def at(call: EngineCallRecord): Long = call.endedNanos / 1_000_000L
    val forkChoices = calls.filter(_.method.startsWith("engine_forkchoiceUpdated"))
    val refused = forkChoices.reverseIterator.takeWhile(!_.status.contains("VALID")).toList
    ConsensusClientView(
      lastCallAt = calls.lastOption.map(at),
      // none among a full log: the last one is older than every call kept
      lastForkChoiceAt = forkChoices.lastOption
        .orElse(calls.headOption.filter(_ => calls.size >= EngineCallLog.Capacity))
        .map(at),
      refusedSince = refused.lastOption.map(at),
      lastAnswer = forkChoices.lastOption.map(_.status.getOrElse("nothing")),
      unauthorized = unauthorized
    )

/** When an `ingest` node's head is fresh enough to serve (B-1336).
  *
  * @param maxHeadAge
  *   how old the head block may be, by its own timestamp, and how long the consensus client may be silent; None: not
  *   judged, for a chain that has no steady pace (a devnet, a test chain). A client's silence is not judged then
  *   either: one behind a chain that stands still has nothing to send, and the two look the same
  * @param readyAfter
  *   how long everything must have been well before a node that was not ready is ready again
  */
final case class ReadinessLimits(maxHeadAge: Option[FiniteDuration], readyAfter: FiniteDuration)

object ReadinessLimits:

  /** Two slots: how long fork choices may be answered with anything but VALID, and how long the lag of a node that was
    * ready may be unknown. Shorter is the usual race of a fork choice with the payload it names.
    */
  val Grace: FiniteDuration = 24.seconds

  /** A chain behind a consensus client that sets no number of its own: ten slots, met by nine missed slots in a row.
    * Sepolia missed one in seven when this was chosen, and would meet six slots every few days.
    */
  val EthDefault: FiniteDuration = 2.minutes

  /** A proof-of-work chain that sets none: 46 times the mean block time of 13 s, so that a test network that lost most
    * of its hash rate is still ready.
    */
  val PowDefault: FiniteDuration = 10.minutes

  /** @param setting
    *   the operator's `network.rpc.health.max-head-age`
    * @param ofChain
    *   the chain's `ready-max-head-age`
    */
  def apply(
      setting: Option[FiniteDuration],
      ofChain: Option[FiniteDuration],
      ethFamily: Boolean,
      readyAfter: FiniteDuration
  ): ReadinessLimits =
    val chosen = setting.orElse(ofChain).getOrElse(if ethFamily then EthDefault else PowDefault)
    ReadinessLimits(Option.when(chosen > Duration.Zero)(chosen), readyAfter)

/** Keeps a node that was not ready from being ready again at once (B-1336): a head at the edge of a limit would take it
  * in and out of a load balancer with every block. It is ready when nothing has been wrong for `readyAfter`. A node on
  * which nothing was wrong since it started is ready at once.
  *
  * The state is made of times, not of polls: whoever asks, and however often, moves it in the same way.
  */
final class ReadinessGate(val limits: ReadinessLimits) extends Logger:

  // once ready, and nothing wrong since
  private var wasReady = false
  private var wasRefused = false
  private var wellSince: Option[Long] = None
  private var lagUnknownSince: Option[Long] = None
  // what the log says already: the codes said last, and that no client has called
  private var said: Option[Set[String]] = None
  private var saidNoClient = false

  /** What stands against `reasons`: themselves, or [[NotReady.Settling]] while the node has not been well for long
    * enough. A [[NotReady.LagUnknown]] alone on a node that was ready counts once it has lasted
    * [[ReadinessLimits.Grace]].
    *
    * The log says the first verdict after the start, and each change of it; and once that no consensus client has
    * called yet.
    *
    * @param now
    *   milliseconds of a monotonic clock
    * @param waived
    *   what is wrong and does not count ([[Verdict]])
    */
  def judge(now: Long, reasons: List[NotReady], waived: List[NotReady] = Nil): List[NotReady] = synchronized {
    if waived.nonEmpty && !saidNoClient then
      saidNoClient = true
      log.warn(
        "No consensus client has called since this node started, and it follows no chain without one. Until the first " +
          "call the readiness endpoints answer 200 all the same, or a client that reaches the node through them never " +
          "could: {}",
        waived.map(_.message).mkString("; ")
      )
    val verdict = standing(now, reasons)
    val codes = verdict.map(_.code).toSet
    if !said.contains(codes) then
      def why = verdict.map(_.message).mkString("; ")
      if verdict.isEmpty then
        if said.isEmpty then log.info("Ready")
        else log.info("Ready again: nothing was wrong for {}", NotReady.span(limits.readyAfter))
      else if said.forall(_.isEmpty) then
        log.warn(if said.isEmpty then "Not ready: {}" else "Not ready any more: {}", why)
      else log.info("Still not ready: {}", why)
      said = Some(codes)
    verdict
  }

  private def standing(now: Long, reasons: List[NotReady]): List[NotReady] =
    val unknown = reasons.exists(_.code == NotReady.LagUnknown)
    if !unknown then lagUnknownSince = None
    else if lagUnknownSince.isEmpty then lagUnknownSince = Some(now)
    val excused = wasReady && lagUnknownSince.exists(now - _ <= ReadinessLimits.Grace.toMillis)
    val standing = if excused then reasons.filterNot(_.code == NotReady.LagUnknown) else reasons
    if standing.nonEmpty then
      wasReady = false
      wasRefused = true
      wellSince = None
      standing
    else if wasReady then Nil
    else
      if wellSince.isEmpty then wellSince = Some(now)
      val well = wellSince.fold(0L)(now - _).millis
      if !wasRefused || well >= limits.readyAfter then
        wasReady = true
        Nil
      else
        List(
          NotReady(
            NotReady.Settling,
            s"nothing is wrong now, and has not been for ${NotReady.span(well)}: ready after " +
              NotReady.span(limits.readyAfter)
          )
        )

/** The rules for an `ingest` node (B-1336), over values already read. */
object IngestReadiness:
  import NotReady.*

  /** @param now
    *   milliseconds since the epoch: for the head's age alone, which only the wall clock gives
    * @param monotonic
    *   milliseconds of a monotonic clock: for every time since something happened here
    * @param advancing
    *   the head's number has changed within `no-update-duration-threshold`
    * @param lagExpected
    *   whether the lag should be known now: an unknown one is then a reason
    */
  final case class Facts(
      now: Long,
      monotonic: Long,
      head: BlockRef,
      advancing: Boolean,
      lag: Option[Long],
      lagExpected: Boolean,
      peers: Int,
      behindConsensusClient: Boolean,
      forkChoiceSeen: Boolean,
      consensusClient: ConsensusClientView
  )

  /** No consensus client has made an engine call since this node started. Refused then, a node that its client reaches
    * only through a Service or a proxy that leaves out nodes that are not ready would never be called, and after a
    * joint restart or an upgrade the two would wait for each other for ever. So what only a client can mend is waived
    * until its first call, and from then on nothing is.
    */
  def awaitsClient(f: Facts): Boolean = f.behindConsensusClient && f.consensusClient.lastCallAt.isEmpty

  /** What only a consensus client can mend: that it has not called, the age of the head by either measure, and a lag
    * that is not known, since behind a client it is the distance to the head that client named.
    */
  private val MendedByTheClient = Set(ConsensusClientSilent, HeadOld, HeadNotAdvancing, LagUnknown)

  def verdict(f: Facts, limits: ReadinessLimits, maxLag: Long): Verdict =
    val all = reasons(f, limits, maxLag)
    if !awaitsClient(f) then Verdict(all)
    else
      val (waived, standing) = all.partition(r => MendedByTheClient.contains(r.code))
      Verdict(standing, waived)

  def reasons(f: Facts, limits: ReadinessLimits, maxLag: Long): List[NotReady] =
    val client = if f.behindConsensusClient then ofTheClient(f, limits) else None
    List(
      client,
      Option.when(!f.behindConsensusClient && f.peers < 1)(NotReady(NoPeers, "no peer is connected")),
      headOld(f, limits, clientIsWell = client.isEmpty),
      Option.when(!f.advancing)(
        NotReady(HeadNotAdvancing, "the head has not changed for network.rpc.health.no-update-duration-threshold")
      ),
      f.lag
        .filter(_ > maxLag)
        .map(l =>
          NotReady(Behind, s"$l blocks behind the best block known, and fukuii.admin.ready-lag-blocks is $maxLag")
        ),
      Option.when(f.lag.isEmpty && f.lagExpected)(
        NotReady(LagUnknown, "it is not known how far the node is behind: no sync has a target now")
      )
    ).flatten

  // a century at the most: a `FiniteDuration` holds no more than 292 years, and refuses them with an exception
  private def since(now: Long, at: Long): FiniteDuration =
    (BigInt(now) - at).max(0).min(100L * 365 * 86400 * 1000).toLong.millis

  /** The time since `timestamp`, a header's, in seconds; none for one still to come, as far as that may be. */
  private[admin] def ageOf(now: Long, timestamp: Long): FiniteDuration =
    if timestamp < 0 || timestamp > Long.MaxValue / 1000L then Duration.Zero else since(now, timestamp * 1000L)

  private def headOld(f: Facts, limits: ReadinessLimits, clientIsWell: Boolean): Option[NotReady] =
    for
      max <- limits.maxHeadAge
      age = f.head.timestamp.map(ageOf(f.now, _))
      if age.forall(_ > max)
    yield
      // said only where nothing else is wrong: the node cannot tell a chain that stands still from one it is not told of
      val why =
        if f.lag.exists(_ > 0) then ""
        else if f.behindConsensusClient then
          if clientIsWell then
            ". The consensus client still names this head: it is behind itself, or the chain stands still"
          else ""
        else if f.peers > 0 then
          ". No peer is known to be ahead: the chain may stand still, or the node is not told of its blocks"
        else ""
      NotReady(
        HeadOld,
        s"block ${f.head.number} is ${age.fold("of an unknown age")(a => s"${span(a)} old")}, and the limit on this " +
          s"chain is ${span(max)}$why. Measured with this machine's clock, which says " +
          s"${Instant.ofEpochMilli(f.now).truncatedTo(ChronoUnit.SECONDS)}: if that is wrong, so is the age"
      )

  /** The gravest of what the Engine API says of the consensus client, if anything. */
  private def ofTheClient(f: Facts, limits: ReadinessLimits): Option[NotReady] =
    val c = f.consensusClient
    def over(at: Option[Long], max: FiniteDuration): Option[FiniteDuration] =
      at.map(since(f.monotonic, _)).filter(_ > max)
    // where the age is not judged, a head that has stood still for `no-update-duration-threshold` refuses by itself:
    // then a client that is silent is named, for it may be why
    val limit = limits.maxHeadAge.orElse(Option.when(!f.advancing)(ReadinessLimits.EthDefault))
    val silent = limit.flatMap(over(c.lastCallAt, _))
    val noForkChoice = limit.flatMap(over(c.lastForkChoiceAt, _))
    val refused = over(c.refusedSince, ReadinessLimits.Grace)
    def answer = c.lastAnswer.getOrElse("nothing")
    if c.lastCallAt.isEmpty then
      val jwt =
        if c.unauthorized > 0 then s". Requests refused for their JWT: ${c.unauthorized}; compare the two secrets"
        else ""
      Some(NotReady(ConsensusClientSilent, s"no consensus client has called since the node started$jwt"))
    else if silent.isDefined then
      silent.map(d => NotReady(ConsensusClientSilent, s"the consensus client has made no engine call for ${span(d)}"))
    else if noForkChoice.isDefined then
      noForkChoice.map(d =>
        NotReady(NoForkChoice, s"the consensus client calls, and its last fork choice was ${span(d)} ago")
      )
    else if refused.isDefined then
      refused.map(d =>
        NotReady(
          ForkChoiceRefused,
          s"the node has not followed a fork choice of its consensus client for ${span(d)} (last answer: $answer)"
        )
      )
    else
      Option.when(!f.forkChoiceSeen)(
        NotReady(NoForkChoice, "no fork choice of the consensus client was followed since the node started")
      )
