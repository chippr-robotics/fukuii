package com.chipprbots.ethereum.admin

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

/** What the Engine API knows of the consensus client, each time in milliseconds since the epoch.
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

  /** From the calls the node keeps (`EngineCallLog`), oldest first. */
  def of(calls: Seq[EngineCallRecord], unauthorized: Long): ConsensusClientView =
    val forkChoices = calls.filter(_.method.startsWith("engine_forkchoiceUpdated"))
    val refused = forkChoices.reverseIterator.takeWhile(!_.status.contains("VALID")).toList
    ConsensusClientView(
      lastCallAt = calls.lastOption.map(_.atMs),
      // none among a full log: the last one is older than every call kept
      lastForkChoiceAt = forkChoices.lastOption
        .orElse(calls.headOption.filter(_ => calls.size >= EngineCallLog.Capacity))
        .map(_.atMs),
      refusedSince = refused.lastOption.map(_.atMs),
      lastAnswer = forkChoices.lastOption.map(_.status.getOrElse("nothing")),
      unauthorized = unauthorized
    )

/** When an `ingest` node's head is fresh enough to serve (B-1336).
  *
  * @param maxHeadAge
  *   how old the head block may be, by its own timestamp, and how long the consensus client may be silent; None: not
  *   judged, for a chain that has no steady pace (a devnet, a test chain)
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
    * Sepolia missed nearly one in five when this was chosen, and would meet six slots twice a day.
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

  /** What stands against `reasons`: themselves, or [[NotReady.Settling]] while the node has not been well for long
    * enough. A [[NotReady.LagUnknown]] alone on a node that was ready counts once it has lasted
    * [[ReadinessLimits.Grace]].
    *
    * @param now
    *   milliseconds since the epoch
    */
  def judge(now: Long, reasons: List[NotReady]): List[NotReady] = synchronized {
    val unknown = reasons.exists(_.code == NotReady.LagUnknown)
    if !unknown then lagUnknownSince = None
    else if lagUnknownSince.forall(_ > now) then lagUnknownSince = Some(now)
    val excused = wasReady && lagUnknownSince.exists(now - _ <= ReadinessLimits.Grace.toMillis)
    val standing = if excused then reasons.filterNot(_.code == NotReady.LagUnknown) else reasons
    if standing.nonEmpty then
      if wasReady then log.warn("Not ready any more: {}", standing.map(_.message).mkString("; "))
      wasReady = false
      wasRefused = true
      wellSince = None
      standing
    else if wasReady then Nil
    else
      // a clock that went back begins the wait again
      if wellSince.forall(_ > now) then wellSince = Some(now)
      val well = wellSince.fold(0L)(now - _).millis
      if !wasRefused || well >= limits.readyAfter then
        if wasRefused then log.info("Ready again: nothing was wrong for {}", NotReady.span(well))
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
  }

/** The rules for an `ingest` node (B-1336), over values already read. */
object IngestReadiness:
  import NotReady.*

  /** @param now
    *   milliseconds since the epoch
    * @param advancing
    *   the head's number has changed within `no-update-duration-threshold`
    * @param lagExpected
    *   whether the lag should be known now: an unknown one is then a reason
    */
  final case class Facts(
      now: Long,
      head: BlockRef,
      advancing: Boolean,
      lag: Option[Long],
      lagExpected: Boolean,
      peers: Int,
      behindConsensusClient: Boolean,
      forkChoiceSeen: Boolean,
      consensusClient: ConsensusClientView
  )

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

  private def since(now: Long, at: Long): FiniteDuration = (now - at).max(0L).millis

  private def headOld(f: Facts, limits: ReadinessLimits, clientIsWell: Boolean): Option[NotReady] =
    for
      max <- limits.maxHeadAge
      age = f.head.timestamp.map(t => since(f.now, t * 1000L))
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
          s"chain is ${span(max)}$why"
      )

  /** The gravest of what the Engine API says of the consensus client, if anything. */
  private def ofTheClient(f: Facts, limits: ReadinessLimits): Option[NotReady] =
    val c = f.consensusClient
    def over(at: Option[Long], max: FiniteDuration): Option[FiniteDuration] =
      at.map(since(f.now, _)).filter(_ > max)
    val silent = limits.maxHeadAge.flatMap(over(c.lastCallAt, _))
    val noForkChoice = limits.maxHeadAge.flatMap(over(c.lastForkChoiceAt, _))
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
