package com.chipprbots.ethereum.stratum

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.util.Try

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.Es1Codec
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login
import com.chipprbots.ethereum.stratum.protocol.EthProxyWork
import com.chipprbots.ethereum.stratum.protocol.StratumError
import com.chipprbots.ethereum.stratum.protocol.StratumRequest
import com.chipprbots.ethereum.stratum.share.Difficulty
import com.chipprbots.ethereum.stratum.share.Vardiff

/** One miner's connection as a state machine (spec 031 data-model § Session): `Connected` → `Authorized` → `Closed` for
  * EthProxy, whose login is the authorize step, and `Connected` → `Subscribed` → `Authorized` → `Closed` for
  * EthereumStratum/1.0.0 (ES1, S5). It holds no Pekko: the connection stage feeds it lines and job events and carries
  * out the [[Session.Effect]]s it returns, in order. Both dialects share every path below; only the wire forms differ.
  *
  *   - **Dialect.** The first request picks it (research R-07). A dialect the listener does not list, or anything else,
  *     is answered with error 20 and the connection is closed.
  *   - **ES1 (S5).** `mining.subscribe` must name `EthereumStratum/1.0.0` (another version: error 20, closed) and is
  *     given an extranonce from the node's [[ExtranonceAllocator]] (none free: error 20, closed), held until the
  *     session ends ([[end]]). It is the only first message that selects ES1, so an ES1 session is always subscribed
  *     before any other request (error 25 cannot arise). `mining.authorize` is the login below, its password's `d=`
  *     (NiceHash units) the session's initial difficulty within the vardiff's bounds. Before the first job, and before
  *     any job whose share difficulty differs from the last one sent, the session sends `mining.set_difficulty` with
  *     [[share.Difficulty.es1Wire]] of the job's difficulty, so the target the miner derives is never easier than the
  *     one its shares are judged against. Jobs go out as `mining.notify`, kept by job id; a `mining.submit`'s full
  *     nonce is the job's extranonce ‖ the miner nonce. `mining.extranonce.subscribe` is answered `true`, and only such
  *     a session is ever sent `mining.set_extranonce` ([[moveExtranonce]]). ES1 sends no mix digest: the validator
  *     recomputes it.
  *   - **Login.** `eth_submitLogin` watches the login's coinbase at the JobManager, and its answer waits for the first
  *     job (`true`), the solo cap's refusal (error 27) or the stage's login wait (`true`; the work comes as a push). A
  *     bad login is error 24; the third error 24 closes the connection. A session may change its login
  *     [[Session.Settings.maxLoginChanges]] times; a further change is error 24, counted as a bad login. A login with
  *     the same address and a new worker name is a worker change, not a new login.
  *   - **Work.** Every job for the login is pushed (EthProxy: the push form, kept by its seal hash; ES1: notify, kept
  *     by its job id) and kept among the session's last [[Session.Settings.recentJobs]]; `eth_getWork` answers the
  *     latest. A job that comes while a submit waits for its judgement is pushed right after the submit's answer, or
  *     after the connection's push hold where the judgement is slower (B-818); a login that submitted shares and then
  *     went quiet (no share submitted, no job sent) for the connection's `quiet-resend` is sent its latest job again,
  *     once per job (B-818: an Etchash ASIC can ignore the job after a block it found, and takes it sent again). Still
  *     quiet one more `quiet-resend` after that, it asks the JobManager for a freshly built job, one with a new seal
  *     hash on the same parent ([[job.JobManager.FreshJobs]], B-855: the miner can ignore a job it has already seen),
  *     once until it submits or a new head comes; ES1 sends that job with clean_jobs true. The share difficulty sent is
  *     the session's vardiff difficulty ([[share.Vardiff]], research R-10), but never harder than the job's network
  *     difficulty (a miner always sends the solutions that are blocks), then raised to the `min-share-difficulty`
  *     floor; its target is [[share.Difficulty.target]]. A retarget is asked for at each job, so a new difficulty
  *     applies to the next job only; EthProxy has no message that changes a sent job's target, so the job is not sent
  *     again. A job sent twice under one seal hash is judged and credited at the easier of its difficulties.
  *   - **Submit.** Work for a seal hash the session was not sent, or no longer keeps, is stale (21); work for a kept
  *     job is judged by the stage's share validator, at the difficulty the job was sent with. An accepted share (a
  *     block, a sibling or a share) is credited to the vardiff at that difficulty.
  *     [[Session.Settings.invalidShareLimit]] invalid, low-difficulty or duplicate submits in a row close the
  *     connection: they hold verification threads that blocks need.
  *   - **Abuse.** A malformed request (-1) counts once; the connection is closed at the listener's `malformed-limit`. A
  *     request the codec cannot decode for any reason is malformed. An unknown method (20) is not: miners probe for
  *     methods on each connect, so it is answered and counted apart, closing only at [[Session.UnknownMethodLimit]].
  *     The counts, and the count of error 24, are a budget between accepted shares: a share or a block resets them. A
  *     login the solo cap refuses (27) counts as an error 24, so a client cannot loop login, refusal, login.
  *   - **Abuse policy (S6).** The session reports what the [[AbusePolicy]] scores across connections as [[Signal]]s
  *     (each malformed request, each error 24, a close for invalid submits in a row or for a flood) and every judged
  *     submit as [[Scored]]; a login to a new address is first put to `admit` (a banned login is error 24, the per-IP
  *     coinbase limit error 27, both counted as a bad login). While [[throttled]], each job is sent at
  *     `throttleDifficultyFactor` times the vardiff difficulty (still capped at the network's), and a submit sooner
  *     than `throttleInterval` after the last verified one is answered busy (26) without being verified.
  *
  * A session handles one request at a time: the stage reads no further line while a login or a submit waits ([[busy]]),
  * so the answers keep the order of the requests.
  *
  * @param nanoTime
  *   the clock of the head → notify latency (a session counts only the heads that came after it was authorized), and of
  *   the throttle's submit interval
  * @param admit
  *   whether a login to a new address is admitted: None, or the error it is refused with (the abuse policy's)
  * @param extranonces
  *   the node's ES1 extranonces: the stage passes the one shared by every connection
  */
final class Session(
    settings: Session.Settings,
    nanoTime: () => Long,
    admit: Address => Option[StratumError] = _ => None,
    extranonces: ExtranonceAllocator = new ExtranonceAllocator(2)
):
  import Session.*

  private var state: State = State.Connected
  private var dialect: Option[Dialect] = None
  private var authorizedAt: Long = Long.MaxValue
  // a login whose answer waits for its first job
  private var pendingLogin: Option[JValue] = None
  // a submit whose answer waits for its judgement: its job's key, and the difficulty the job was sent with
  private var pendingSubmit: Option[(ByteString, BigInt, Job)] = None
  // the request id of that submit, for the answer a verification deadline gives (B-836)
  private var pendingSubmitId: JValue = JNothing
  // the job pushes that came while a submit waited for its judgement, sent right after its answer (B-818)
  private val held = mutable.ArrayBuffer.empty[Effect]
  // the quiet re-send (B-818): whether the login has had a share accepted (a stale or refused submit does not count),
  // when it last sent one or was last sent work, and whether its latest job was already sent again
  private var sharing: Boolean = false
  private var lastActivityAt: Long = nanoTime()
  private var quietResent: Boolean = false
  // B-855, step 2 of the quiet re-send: a fresh job came in this quiet episode (until a submit or a new head), so the
  // session asks no more; and an ask is out, its job still to come
  private var freshAsked: Boolean = false
  private var freshPending: Boolean = false
  // the ask counts as answered only by a job that comes before this (twice the quiet period after it): a recommit
  // long after a refused ask is not the fresh job
  private var freshExpiresAt: Long = 0L
  // per kept job (by its key: the seal hash for EthProxy, the job id for ES1): this session's submits that hold a mark
  // in the validator's shared set, accepted or waiting (forge's S4 review: a session cannot fill a job's set alone)
  private val marked = mutable.Map.empty[ByteString, Int]
  private val vardiffSettings = settings.vardiff.copy(floor = settings.minShareDifficulty)
  private var vardiff: Vardiff = new Vardiff(vardiffSettings, settings.shareDifficulty, nanoTime())
  private val recent = mutable.LinkedHashMap.empty[ByteString, Sent]
  private var latest: Option[Sent] = None
  private var unauthorized: Int = 0
  private var abuse: Int = 0
  private var loginChanges: Int = 0
  private var invalidInARow: Int = 0
  private var throttledNow: Boolean = false
  // when the last submit was handed to verification while throttled
  private var lastVerifiedAt: Option[Long] = None
  // max-requests-per-second: a token bucket of twice the rate, full at the start; and the seconds over it, counted at
  // most one a second of elapsed time and decaying by one a quiet second (overRun), with the time of the last counted
  private var tokens: Double = 2.0 * settings.maxRequestsPerSecond
  private var tokensAt: Long = nanoTime()
  private var overCountedAt: Long = Long.MinValue / 2
  private var overRun: Int = 0
  // when the last job of a new head came: a stale submit within staleGrace of it is not the miner's fault
  private var lastHeadAt: Long = Long.MinValue / 2
  // unknown methods since the last accepted share: answered 20, never malformed (miners probe), closed at a high bound
  private var unknownMethods: Int = 0
  // ES1: the extranonce held (from the subscribe to the end), whether the miner subscribed for set_extranonce, the
  // subscription id, and the share difficulty of the last set_difficulty sent
  private var extranonce: Option[ByteString] = None
  private var extranonceSubscribed: Boolean = false
  private lazy val subscriptionId: String = Es1Codec.newSubscriptionId()
  private var es1Difficulty: Option[BigInt] = None

  /** The miner's last reported hashrate (`eth_submitHashrate`); never used for accounting. */
  var reportedHashrate: Option[BigInt] = None

  def login: Option[Login] = state match
    case State.Authorized(login) => Some(login)
    case _                       => None

  def isClosed: Boolean = state == State.Closed

  /** A login or a submit waits for its answer: no further request is read. */
  def busy: Boolean = pendingLogin.isDefined || pendingSubmit.isDefined

  /** The session's vardiff difficulty: what its next job is sent with, before the network cap and the floor. */
  def shareDifficulty: BigInt = vardiff.difficulty

  def selectedDialect: Option[Dialect] = dialect

  /** The ES1 extranonce the session holds: from its subscribe until [[end]]. */
  def heldExtranonce: Option[ByteString] = extranonce

  /** The connection ended: the ES1 extranonce goes back to the allocator. Idempotent. */
  def end(): Unit =
    extranonce.foreach(extranonces.release)
    extranonce = None

  /** Moves an ES1 session that subscribed for it (`mining.extranonce.subscribe`) to a new extranonce: it is sent
    * `mining.set_extranonce`, and the jobs sent after it use the new value (a kept job keeps the one it was sent with).
    * A session that did not subscribe for it, or when no value is free, keeps its own and is sent nothing.
    *
    * Nothing in the node moves a session in R1 (R-09: only when the allocator must); the allocator never needs to.
    */
  def moveExtranonce(): Vector[Effect] =
    if isClosed || !extranonceSubscribed || extranonce.isEmpty then Vector.empty
    else
      extranonces.allocate() match
        case None => Vector.empty
        case Some(next) =>
          extranonce.foreach(extranonces.release)
          extranonce = Some(next)
          Vector(Push(Es1Codec.setExtranonce(next), None))

  /** Whether the abuse policy throttles the session: see the class comment. */
  def throttled: Boolean = throttledNow

  def throttle(on: Boolean): Unit =
    if on != throttledNow then lastVerifiedAt = None
    throttledNow = on

  /** A blank line (whitespace only): not a request, never answered, but it spends the request budget as a request does
    * (`max-requests-per-second`), so a client cannot flood blank lines unchecked. Over the rate in [[FloodSeconds]]
    * seconds, the session is closed for a flood as [[onLine]] closes one; nothing otherwise.
    */
  def onBlankLine(): Vector[Effect] =
    if isClosed || !overRate() then Vector.empty
    else if overRun >= FloodSeconds then flooded()
    else Vector.empty

  /** One request line, without its newline. */
  def onLine(line: String): Vector[Effect] =
    if isClosed then Vector.empty
    else if overRate() then
      // past max-requests-per-second: answered unread (id null). Over it in FloodSeconds seconds (see overRate):
      // closed, and the address struck
      if overRun >= FloodSeconds then flooded()
      else Vector(Reply(errorLine(JNull, StratumError.malformed("Too many requests"))))
    else
      // no exception of the parser or the codec leaves the session: whatever cannot be read is malformed (-1)
      Try(StratumRequest.parse(line)).toEither.left
        .map(e => unreadable("request", e, StratumRequest.Malformed(JNull, "unreadable")))
        .flatten match
        case Left(StratumRequest.Malformed(id, reason)) => malformedRequest(id, s"Malformed request: $reason")
        case Right(request) =>
          dialect match
            case Some(Dialect.EthProxy) => ethProxy(request)
            case Some(Dialect.Es1)      => es1(request)
            case None =>
              Dialect.detect(request) match
                case Dialect.Detection.Selected(selected) if settings.dialects(selected) =>
                  dialect = Some(selected)
                  if selected == Dialect.Es1 then es1(request) else ethProxy(request)
                case Dialect.Detection.Selected(selected) =>
                  // answered in the form of the dialect the miner speaks
                  val error = StratumError.other(s"Dialect ${selected.label} is not served on this listener")
                  val line =
                    if selected == Dialect.Es1 then Es1Codec.error(request.id, error)
                    else EthProxyCodec.error(request.id, error)
                  state = State.Closed
                  Vector(Reply(line), Close(error.message))
                case Dialect.Detection.Unrecognised =>
                  close(request.id, StratumError.other("Unknown stratum dialect: login first"))

  /** A line longer than the listener's `max-line-bytes`: answered -1, and the connection closed. */
  def onLineTooLong(): Vector[Effect] =
    if isClosed then Vector.empty
    else close(JNull, StratumError.malformed(s"Request longer than ${settings.maxLineBytes} bytes"))

  /** A job for a coinbase this session watches. */
  def onJob(job: Job): Vector[Effect] =
    login.filter(_.address == job.coinbase) match
      case None => Vector.empty
      case Some(_) =>
        val retargeted = vardiff.retarget(nanoTime()).toVector.map(Retargeted(_))
        val difficulty = shareDifficultyOf(job)
        val key = keyOf(job)
        // the job asked for by a quiet session's step 2 (B-855): the first after the ask, on the same parent, with a
        // new seal hash. A job on another parent is a new head, and starts the quiet episode again
        val sameParent = latest.exists(_.job.parentHash == job.parentHash)
        val fresh = freshPending && nanoTime() - freshExpiresAt <= 0L && sameParent && latest.exists(
          _.job.sealHash != job.sealHash
        )
        freshPending = false
        if !sameParent then freshAsked = false
        else if fresh then freshAsked = true
        // a job sent again under one key is judged at the easier of its difficulties: a share the miner found at the
        // first send's target is not refused as low
        val judged = recent.get(key).fold(difficulty)(_.shareDifficulty.min(difficulty))
        val sent = Sent(job, judged, Difficulty.targetBytes(difficulty), extranonce.getOrElse(ByteString.empty))
        recent.update(key, sent)
        while recent.size > settings.recentJobs do
          val (evicted, _) = recent.head
          recent.remove(evicted)
          marked.remove(evicted)
        latest = Some(sent)
        lastActivityAt = nanoTime()
        quietResent = false
        if job.clean then lastHeadAt = nanoTime()
        // the latency of a head's first job, for a session that was authorized before the head came (SC-003)
        val measured = Option.when(job.clean && job.headSeenNanos > authorizedAt)(job.headSeenNanos)
        val pushes =
          if isEs1 then
            // set_difficulty before the first job and before any job whose difficulty is not the last one sent
            val setDifficulty = Option.when(!es1Difficulty.contains(difficulty)) {
              Push(Es1Codec.setDifficulty(Difficulty.es1Wire(difficulty)), None)
            }
            es1Difficulty = Some(difficulty)
            // a fresh job replaces the work the miner ignored: clean, so that it drops it (B-855)
            setDifficulty.toVector :+
              Push(Es1Codec.notify(job.id.hex, job.seedHash, job.sealHash, job.clean || fresh), measured)
          else Vector(Push(EthProxyCodec.push(sent.work), measured))
        val freshSent = if fresh then Vector(FreshJobSent) else Vector.empty
        pendingLogin match
          case Some(id) =>
            pendingLogin = None
            (retargeted :+ Reply(resultLine(id, JBool(true)))) ++ pushes ++ freshSent
          case None if pendingSubmit.isDefined =>
            // a block's import publishes the next head before the block's submit is answered. A miner sent that job
            // before the answer can drop it and idle until the head after (B-818, seen on an Etchash ASIC), so the
            // push waits for the answer, as open-etc-pool and core-geth answer first
            held ++= pushes
            retargeted ++ freshSent
          case None => retargeted ++ pushes ++ freshSent

  /** The JobManager withdrew its jobs (B-1149): no work is given until the next one, so `eth_getWork` answers that none
    * is ready, a quiet login is sent nothing, and a job that waited for a submit's answer is not sent. No dialect has a
    * message that takes a job back: a miner goes on with the one it has, and its shares are answered stale. The login
    * stands.
    */
  def onWithdrawn(): Unit =
    latest = None
    freshAsked = false
    freshPending = false
    if held.nonEmpty then
      held.clear()
      es1Difficulty = None // it may have been among what was held: said again with the next job

  /** The JobManager refused the login's coinbase: the cap of solo coinbases on this head is reached (research R-03). */
  def onRefused(reason: String): Vector[Effect] =
    login match
      case None => Vector.empty
      case Some(refused) =>
        state = loggedOut
        authorizedAt = Long.MaxValue
        recent.clear()
        marked.clear()
        latest = None
        sharing = false
        freshAsked = false
        freshPending = false
        es1Difficulty = None
        pendingLogin match
          case Some(id) =>
            pendingLogin = None
            // counted as a bad login, so that login, refusal, login cannot loop
            unauthorized += 1
            val error = StratumError.soloLimit(reason)
            if unauthorized >= settings.unauthorizedLimit then
              state = State.Closed
              Vector(Deauthorized(refused), Reply(errorLine(id, error)), Close(s"coinbase refused: $reason"))
            else Vector(Deauthorized(refused), Reply(errorLine(id, error)))
          case None =>
            state = State.Closed
            Vector(Deauthorized(refused), Close(s"coinbase refused: $reason"))

  /** The login's wait for its first job ran out (the node is syncing, or the build is slow): it is answered `true`, and
    * the work comes as a push when it is built.
    */
  def onLoginWaitOver(): Vector[Effect] =
    pendingLogin match
      case Some(id) =>
        pendingLogin = None
        Vector(Reply(resultLine(id, JBool(true))))
      case None => Vector.empty

  /** A login that has had a share accepted, and since then has submitted no work on its latest job and been sent no job
    * for `quiet`: its latest job is sent again, once, as it was sent (B-818). An Etchash ASIC (cgminer, EthProxy) can
    * drop the job that follows a block it found and idle until the next head; on a chain it mines alone the next head
    * never comes. A job sent again is one the miner can take, and a share on it is judged as on the first send. A
    * session that never had a share accepted (a login without hardware, one that sends only stale or junk submits, a
    * slow miner at the floor difficulty before its first share) is not sent anything, and asks for no fresh job.
    *
    * Step 2 (B-855): a session still quiet `quiet` after its job was sent again asks for a freshly built job
    * ([[AskFreshJobs]]): a miner can ignore a job it has already seen, the same job sent again included, and take one
    * with a new seal hash. The JobManager may refuse the ask (a round under way, the clock not past the head's
    * timestamp, too soon): a session that is still quiet, and that was sent no job, asks again one quiet period later,
    * and so on while the episode lasts; an ask no job follows within two quiet periods lapses, so a later recommit is
    * not taken for the fresh job. The episode ends at a submit or at a job on a new parent, and the fresh job ends the
    * asking (it is sent again once by step 1, as any job is). The first job on the same parent with a new seal hash
    * after the ask is the fresh one ([[FreshJobSent]]).
    */
  def onQuietCheck(quiet: scala.concurrent.duration.FiniteDuration): Vector[Effect] =
    if isClosed || busy || !sharing || login.isEmpty then Vector.empty
    else if nanoTime() - lastActivityAt < quiet.toNanos then Vector.empty
    else
      // the ask of the last check, if no job came after it: it was refused (the JobManager declines a rebuild while a
      // round is under way, before the clock has moved, or too soon) or lost. It lapses here, and the session asks
      // again, once a quiet period, for as long as the episode lasts
      freshPending = false
      latest match
        case None => Vector.empty
        case Some(_) if quietResent =>
          if freshAsked then Vector.empty
          else
            val now = nanoTime()
            freshPending = true
            freshExpiresAt = now + 2 * quiet.toNanos
            lastActivityAt = now
            Vector(AskFreshJobs)
        case Some(sent) =>
          quietResent = true
          lastActivityAt = nanoTime()
          if isEs1 then
            Vector(Push(Es1Codec.notify(sent.job.id.hex, sent.job.seedHash, sent.job.sealHash, sent.job.clean), None))
          else Vector(Push(EthProxyCodec.push(sent.work), None))

  /** Job pushes wait for a pending submit's answer (B-818). */
  def holding: Boolean = held.nonEmpty

  /** The submit's judgement is slower than the connection's hold: the held pushes go out now, before its answer, so the
    * miner is not left without the head's work.
    */
  def onHoldOver(): Vector[Effect] =
    val release = held.toVector
    held.clear()
    if isClosed then Vector.empty else release

  /** The pending submit's verification passed its deadline (B-836): it is answered busy, as a submit the verification
    * queue refuses is, so the miner retries and the session reads its next request again. The busy is the node's, not
    * the miner's, so the abuse policy does not count it. The pushes held for the answer go out after it, as they do
    * after a judgement. Nothing where no submit waits.
    */
  def onSubmitTimedOut(): Vector[Effect] =
    if pendingSubmit.isEmpty then Vector.empty
    else
      // no validator counted this share, so the session does, as it counts a busy of its own
      val answered = onSubmitted(pendingSubmitId, Right(SubmitOutcome.Busy)).map {
        case scored: Scored => scored.copy(counted = false)
        case other          => other
      }
      if answered.isEmpty then answered else Judged(SubmitOutcome.Busy) +: answered

  /** The judgement of the submit `id`. */
  def onSubmitted(id: JValue, outcome: Either[Throwable, SubmitOutcome]): Vector[Effect] =
    val pending = pendingSubmit
    val credited = pending.map(_._2)
    val job = pending.map(_._3)
    pendingSubmit = None
    val release = held.toVector
    held.clear()
    // only an accepted share keeps its mark in the validator
    if !outcome.exists(_.accepted) then
      pending.foreach((sealHash, _, _) => marked.get(sealHash).foreach(n => marked.update(sealHash, (n - 1).max(0))))
    if isClosed then Vector.empty
    else
      outcome match
        case Right(SubmitOutcome.Invalid | SubmitOutcome.LowDifficulty | SubmitOutcome.Duplicate) => invalidInARow += 1
        case Right(accepted) if accepted.accepted                                                 =>
          // an accepted share: the error budgets start again, and the vardiff counts it at its job's difficulty; the
          // login has shared, so the quiet re-send may now serve it
          sharing = true
          invalidInARow = 0
          abuse = 0
          unauthorized = 0
          unknownMethods = 0
          credited.foreach(vardiff.onShare)
        case _ => ()
      val scored =
        outcome.toOption.map(o => Scored(o, credited.getOrElse(BigInt(0)), counted = !graced(o), job = job)).toVector
      val reply = outcome match
        case Right(SubmitOutcome.Block | SubmitOutcome.Sibling | SubmitOutcome.Share) => resultLine(id, JBool(true))
        case Right(SubmitOutcome.Stale)         => errorLine(id, StratumError.Stale)
        case Right(SubmitOutcome.Duplicate)     => errorLine(id, StratumError.Duplicate)
        case Right(SubmitOutcome.LowDifficulty) => errorLine(id, StratumError.LowDifficulty)
        case Right(SubmitOutcome.Invalid)       => errorLine(id, StratumError.Invalid)
        case Right(SubmitOutcome.Busy)          => errorLine(id, StratumError.Busy)
        case Right(SubmitOutcome.Malformed)     => errorLine(id, StratumError.malformed("Malformed share"))
        case Left(_)                            => errorLine(id, StratumError.other("Internal error"))
      if invalidInARow >= settings.invalidShareLimit then
        val leave = login.toVector.flatMap(l => Vector(Unwatch(l.address), Deauthorized(l)))
        state = State.Closed
        scored ++ Vector(Reply(reply), Signal(AbuseSignal.InvalidRun)) ++ leave :+
          Close(s"$invalidInARow invalid, low-difficulty or duplicate submits in a row")
      else (scored :+ Reply(reply)) ++ release

  // ── EthProxy ───────────────────────────────────────────────────────────────

  private def ethProxy(request: StratumRequest): Vector[Effect] =
    val decoded = Try(EthProxyCodec.decode(request)).toEither.left
      .map(e => unreadable("params", e, EthProxyCodec.Refused(request.id, StratumError.malformed("Unreadable params"))))
      .flatten
    decoded match
      case Left(EthProxyCodec.Refused(id, error)) if error.code == StratumError.malformed("").code =>
        // an eth_submitWork whose params cannot be read is a malformed share too (stratum_shares_total)
        val share =
          if request.method == "eth_submitWork" then
            Vector(Judged(SubmitOutcome.Malformed), Scored(SubmitOutcome.Malformed, BigInt(0)))
          else Vector.empty
        share ++ malformedRequest(id, error.message)
      case Left(EthProxyCodec.Refused(id, error)) if error.code == StratumError.unauthorized("").code =>
        unauthorizedRequest(id, error)
      case Left(EthProxyCodec.Refused(id, error)) if error.code == StratumError.other("").code =>
        unknownMethod(id, error)
      case Left(EthProxyCodec.Refused(id, error))         => Vector(Reply(EthProxyCodec.error(id, error)))
      case Right(EthProxyCodec.SubmitLogin(id, newLogin)) => loginAs(id, newLogin, None)
      case Right(other) =>
        login match
          case None => unauthorizedRequest(other.id, StratumError.unauthorized("Unauthorized: login first"))
          case Some(_) =>
            other match
              case EthProxyCodec.GetWork(id) =>
                latest match
                  case Some(sent) => Vector(Reply(EthProxyCodec.work(id, sent.work)))
                  case None       => Vector(Reply(EthProxyCodec.error(id, StratumError.other("Work not ready"))))
              case EthProxyCodec.SubmitWork(id, nonce, sealHash, mixDigest) =>
                submitTo(id, sealHash, _ => Some(nonce), Some(mixDigest))
              case EthProxyCodec.SubmitHashrate(id, rate) =>
                rate.foreach(r => reportedHashrate = Some(r))
                Vector(Reply(EthProxyCodec.result(id, JBool(true))))
              case _: EthProxyCodec.SubmitLogin => Vector.empty // handled above

  // ── EthereumStratum/1.0.0 (S5) ─────────────────────────────────────────────

  private def es1(request: StratumRequest): Vector[Effect] =
    val nonceLength = extranonce.fold(extranonces.bytes)(_.length)
    val decoded = Try(Es1Codec.decode(request, nonceLength)).toEither.left
      .map(e => unreadable("params", e, Es1Codec.Refused(request.id, StratumError.malformed("Unreadable params"))))
      .flatten
    decoded match
      case Left(Es1Codec.Refused(id, error)) if error.code == StratumError.malformed("").code =>
        // a mining.submit whose params cannot be read (a miner nonce of the wrong length) is a malformed share too
        val share =
          if request.method == "mining.submit" then
            Vector(Judged(SubmitOutcome.Malformed), Scored(SubmitOutcome.Malformed, BigInt(0)))
          else Vector.empty
        share ++ malformedRequest(id, error.message)
      case Left(Es1Codec.Refused(id, error)) if error.code == StratumError.unauthorized("").code =>
        unauthorizedRequest(id, error)
      case Left(Es1Codec.Refused(id, error)) if error.code == StratumError.other("").code => unknownMethod(id, error)
      case Left(Es1Codec.Refused(id, error)) => Vector(Reply(errorLine(id, error)))
      case Right(Es1Codec.Subscribe(id, _, version)) =>
        if version != Es1Codec.Version then
          close(id, StratumError.other(s"Unsupported protocol version: ${version.take(64)} (${Es1Codec.Version} only)"))
        else
          extranonce.orElse(extranonces.allocate()) match
            case None => close(id, StratumError.other("No extranonce is free: the node is full"))
            case Some(held) =>
              extranonce = Some(held)
              if state == State.Connected then state = State.Subscribed
              Vector(Reply(Es1Codec.subscribed(id, subscriptionId, held)))
      case Right(Es1Codec.ExtranonceSubscribe(id)) =>
        extranonceSubscribed = true
        Vector(Reply(resultLine(id, JBool(true))))
      case Right(Es1Codec.Authorize(id, next, options)) => loginAs(id, next, options.difficulty)
      case Right(other) =>
        login match
          case None => unauthorizedRequest(other.id, StratumError.unauthorized("Unauthorized: authorize first"))
          case Some(_) =>
            other match
              case Es1Codec.Submit(id, jobId, nonce) =>
                // the full nonce: the extranonce the job was sent with, high-order, then the miner's part
                // the miner's bytes after the extranonce the job was sent with; a full nonce must start with that one,
                // not the session's current one: a job kept across a set_extranonce is still mined with its own
                submitTo(
                  id,
                  ByteString(jobId),
                  sent =>
                    if nonce.length == 8 then Some(nonce).filter(_.take(sent.extranonce.length) == sent.extranonce)
                    else Some(sent.extranonce ++ nonce).filter(_.length == 8),
                  None
                )
              case Es1Codec.SubmitHashrate(id, rate) =>
                rate.foreach(r => reportedHashrate = Some(r))
                Vector(Reply(resultLine(id, JBool(true))))
              case _ => Vector.empty // handled above

  // ── both dialects ──────────────────────────────────────────────────────────

  // a submit on the kept job `key`, with the full nonce the job gives and the miner's mix digest where it sends one
  private def submitTo(
      id: JValue,
      key: ByteString,
      nonceOf: Sent => Option[ByteString],
      mixDigest: Option[ByteString]
  ): Vector[Effect] =
    // `sharing` (the quiet re-send's gate) is set by an accepted share only (onSubmitted): a stale or junk submit from
    // a login without hardware must not start the re-send and the fresh-job asks, which rebuild every miner's job
    // only work on the latest job shows the miner took it (B-855). A miner still hashing a job it was moved off, such
    // as the job of a block it just found, keeps submitting; that must not hide that it ignores the latest job
    if latest.forall(sent => keyOf(sent.job) == key) then
      lastActivityAt = nanoTime()
      quietResent = false
      freshAsked = false
      freshPending = false
    recent.get(key).map(sent => sent -> nonceOf(sent)) match
      case None =>
        Vector(
          Judged(SubmitOutcome.Stale),
          Scored(SubmitOutcome.Stale, BigInt(0), counted = !graced(SubmitOutcome.Stale)),
          Reply(errorLine(id, StratumError.Stale))
        )
      case Some((sent, None)) =>
        // a full nonce whose prefix is not the extranonce this job was sent with: malformed, never verified, and not
        // counted against the job's share cap
        Vector(Judged(SubmitOutcome.Malformed), Scored(SubmitOutcome.Malformed, BigInt(0), job = Some(sent.job))) ++
          malformedRequest(id, "The full nonce must start with the job's extranonce")
      case Some((sent, Some(_))) if marked.getOrElse(key, 0) >= settings.maxSharesPerJob || throttledTooSoon() =>
        // the session's share of the job's bounded nonce set is used up, or it is throttled and submits faster than
        // its cap: busy, never verified. The throttle's own busy is not the server's capacity, so the abuse policy does
        // not count it toward busy-limit; where the job's nonce cap and the throttle both apply, it is the nonce cap's
        // busy: counted
        val throttleOnly = marked.getOrElse(key, 0) < settings.maxSharesPerJob
        Vector(
          Judged(SubmitOutcome.Busy),
          Scored(SubmitOutcome.Busy, BigInt(0), counted = !throttleOnly, job = Some(sent.job)),
          Reply(errorLine(id, StratumError.Busy))
        )
      case Some((sent, Some(nonce))) =>
        if throttledNow then lastVerifiedAt = Some(nanoTime())
        pendingSubmit = Some((key, sent.shareDifficulty, sent.job))
        pendingSubmitId = id
        marked.update(key, marked.getOrElse(key, 0) + 1)
        Vector(Submit(id, sent.job, nonce, mixDigest, sent.shareDifficulty))

  // an unknown method: miners probe (mining.extranonce.subscribe and the like on each connect), so it is not malformed
  // and the abuse policy never hears of it; a session that does nothing else is closed, and that close is scored once
  // as malformed (a reconnect cycler)
  private def unknownMethod(id: JValue, error: StratumError): Vector[Effect] =
    unknownMethods += 1
    if unknownMethods >= UnknownMethodLimit then Signal(AbuseSignal.Malformed) +: close(id, error)
    else Vector(Reply(errorLine(id, error)))

  // `difficulty`: an ES1 authorize's d=, in NiceHash units: the new coinbase's initial difficulty, within the vardiff's
  // bounds
  private def loginAs(id: JValue, next: Login, difficulty: Option[Double]): Vector[Effect] =
    val speaking = dialect.getOrElse(Dialect.EthProxy)
    login match
      case Some(current) if current == next => Vector(Reply(resultLine(id, JBool(true))))
      case _ if loginChanges >= settings.maxLoginChanges && login.isDefined =>
        unauthorizedRequest(id, StratumError.unauthorized("Too many login changes on one connection"))
      case Some(current) if current.address == next.address =>
        // a worker change: the same coinbase, so the same jobs
        loginChanges += 1
        state = State.Authorized(next)
        Vector(Reply(resultLine(id, JBool(true))), Authorized(next, speaking))
      case previous =>
        admit(next.address) match
          case Some(error) => refusedLogin(id, error)
          case None =>
            if previous.isDefined then loginChanges += 1
            val leave = previous.toVector.flatMap(p => Vector(Unwatch(p.address), Deauthorized(p)))
            recent.clear()
            marked.clear()
            latest = None
            sharing = false
            freshAsked = false
            freshPending = false
            es1Difficulty = None
            state = State.Authorized(next)
            authorizedAt = nanoTime()
            // a new coinbase starts at the initial difficulty: the dialect's, or the ES1 password's d=, clamped
            val initial = difficulty.fold(
              if speaking == Dialect.Es1 then settings.es1ShareDifficulty else settings.shareDifficulty
            )(Difficulty.fromEs1)
            vardiff = new Vardiff(vardiffSettings, initial, authorizedAt)
            pendingLogin = Some(id)
            leave ++ Vector(Authorized(next, speaking), Watch(next.address), AwaitLogin)

  // refused by the abuse policy: a banned login (24) or the per-IP coinbase limit (27). The current login, if any,
  // stays; it counts as a bad login, so a client cannot loop on it
  private def refusedLogin(id: JValue, error: StratumError): Vector[Effect] =
    unauthorized += 1
    val signal = Option.when(error.code == StratumError.unauthorized("").code)(Signal(AbuseSignal.AuthorizeFailure))
    if unauthorized >= settings.unauthorizedLimit then signal.toVector ++ close(id, error)
    else signal.toVector :+ Reply(errorLine(id, error))

  private def unauthorizedRequest(id: JValue, error: StratumError): Vector[Effect] =
    unauthorized += 1
    val signal = Signal(AbuseSignal.AuthorizeFailure)
    if unauthorized >= settings.unauthorizedLimit then signal +: close(id, error)
    else Vector(signal, Reply(errorLine(id, error)))

  private def malformedRequest(id: JValue, message: String): Vector[Effect] =
    abusive(id, StratumError.malformed(message))

  // a protocol error, malformed (-1): one count, closed at malformed-limit
  private def abusive(id: JValue, error: StratumError): Vector[Effect] =
    abuse += 1
    val signal = Signal(AbuseSignal.Malformed)
    if abuse >= settings.malformedLimit then signal +: close(id, error)
    else Vector(signal, Reply(errorLine(id, error)))

  // one more line: whether the token bucket is empty. An empty bucket counts one more second over in overRun at most
  // once a second (elapsed, not a clock bucket), less one for each whole quiet second since the last: two seconds over
  // and one quiet still adds up, so a flooder cannot reset it by pausing
  private def overRate(): Boolean =
    val t = nanoTime()
    val rate = settings.maxRequestsPerSecond.toDouble
    tokens = (tokens + (t - tokensAt).max(0L) * rate / 1e9).min(2 * rate)
    tokensAt = t
    if tokens >= 1 then
      tokens -= 1
      false
    else
      val elapsed = t - overCountedAt
      if elapsed >= OneSecondNanos then
        val quiet = (elapsed / OneSecondNanos - 1).min(Int.MaxValue.toLong).toInt
        overRun = (overRun - quiet).max(0) + 1
        overCountedAt = t
      true

  // over max-requests-per-second in FloodSeconds seconds: closed, and the address struck
  private def flooded(): Vector[Effect] =
    val leave = loginLeave()
    state = State.Closed
    pendingLogin = None
    Vector(Signal(AbuseSignal.Flood), Reply(errorLine(JNull, StratumError.malformed("Too many requests")))) ++ leave :+
      Close(s"over ${settings.maxRequestsPerSecond} requests a second for $FloodSeconds seconds in a row")

  private def loginLeave(): Vector[Effect] = login.toVector.flatMap(l => Vector(Unwatch(l.address), Deauthorized(l)))

  // a stale submit within staleGrace of a new head: a job lag or a reorg, not counted by the abuse policy
  private def graced(outcome: SubmitOutcome): Boolean =
    outcome == SubmitOutcome.Stale && nanoTime() - lastHeadAt < settings.staleGrace.toNanos

  // throttled, and the last verified submit was less than throttleInterval ago
  private def throttledTooSoon(): Boolean =
    throttledNow && lastVerifiedAt.exists(at => nanoTime() - at < settings.throttleInterval.toNanos)

  private def close(id: JValue, error: StratumError): Vector[Effect] =
    val leave = loginLeave()
    state = State.Closed
    pendingLogin = None
    Vector(Reply(errorLine(id, error))) ++ leave :+ Close(error.message)

  private def isEs1: Boolean = dialect.contains(Dialect.Es1)

  // the answers in the session's dialect: EthProxy's form until a dialect is picked
  private def resultLine(id: JValue, result: JValue): String =
    if isEs1 then Es1Codec.result(id, result) else EthProxyCodec.result(id, result)

  private def errorLine(id: JValue, error: StratumError): String =
    if isEs1 then Es1Codec.error(id, error) else EthProxyCodec.error(id, error)

  // where a job is kept: by its seal hash for EthProxy (eth_submitWork names it), by its job id for ES1
  private def keyOf(job: Job): ByteString = if isEs1 then ByteString(job.id.hex) else job.sealHash

  // the state a refused login falls back to: an ES1 session stays subscribed, with its extranonce
  private def loggedOut: State = if extranonce.isDefined then State.Subscribed else State.Connected

  // the session's share difficulty for `job`: its vardiff difficulty, never harder than the job's network difficulty,
  // and never easier than the listener's min-share-difficulty floor where one is set (R-08: one unit for both)
  private def shareDifficultyOf(job: Job): BigInt =
    val networkDifficulty = job.template.block.header.difficulty.value
    val raised = if throttledNow then vardiff.difficulty * settings.throttleDifficultyFactor else vardiff.difficulty
    raised.min(networkDifficulty).max(settings.minShareDifficulty).max(BigInt(1))

object Session:

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[Session])

  // a parser or codec exception, answered -1: logged at DEBUG, since any client can cause one
  private def unreadable[A](what: String, e: Throwable, answer: A): A =
    log.debug(s"Stratum $what unreadable: ${e.getClass.getSimpleName}: ${e.getMessage}")
    answer

  /** @param dialects
    *   the dialects the listener serves
    * @param shareDifficulty
    *   an EthProxy session's initial share difficulty in expected hashes (`difficulty.initial-ethproxy`, clamped)
    * @param es1ShareDifficulty
    *   an ES1 session's initial share difficulty in expected hashes (`difficulty.initial-es1`, clamped); an authorize
    *   password's `d=` overrides it
    * @param recentJobs
    *   how many of the jobs sent the session keeps for submits: at ETC's 13 s blocks and a 2 s recommit, about the
    *   stale threshold's seven blocks of a head's first jobs, or two heads of recommits
    * @param invalidShareLimit
    *   invalid or low-difficulty submits in a row that close the session (`abuse.invalid-share-limit`)
    * @param minShareDifficulty
    *   the floor of the share difficulty (`min-share-difficulty`), applied after the cap at the network difficulty, and
    *   the floor of the vardiff
    * @param vardiff
    *   the vardiff's interval, retarget triggers and bounds (`difficulty.*`); its floor is `minShareDifficulty`
    * @param maxSharesPerJob
    *   the accepted or waiting shares the session may hold on one job; a submit past it is busy (26)
    * @param maxLoginChanges
    *   the login changes (a new address or a new worker) a session may make after its first login
    * @param throttleDifficultyFactor
    *   a throttled session's jobs are sent at this times its vardiff difficulty (`abuse.throttle.difficulty-factor`)
    * @param throttleInterval
    *   the least time between two verified submits of a throttled session (`abuse.throttle.submits-per-minute`)
    * @param maxRequestsPerSecond
    *   the request lines the session may send a second, with a burst of twice that (`abuse.max-requests-per-second`);
    *   one more is answered -1 unread, and a session over it in [[Session.FloodSeconds]] seconds (less one a quiet
    *   second) is closed
    * @param staleGrace
    *   a stale submit this soon after a new head's job is not counted by the abuse policy (still counted stale)
    */
  final case class Settings(
      dialects: Set[Dialect],
      shareDifficulty: BigInt,
      maxLineBytes: Int,
      malformedLimit: Int,
      unauthorizedLimit: Int = 3,
      recentJobs: Int = 16,
      invalidShareLimit: Int = 10,
      maxLoginChanges: Int = 3,
      minShareDifficulty: BigInt = BigInt(0),
      vardiff: Vardiff.Settings = Vardiff.Settings(),
      maxSharesPerJob: Int = Session.MaxSharesPerJob,
      throttleDifficultyFactor: Int = 4,
      throttleInterval: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration(1, "second"),
      maxRequestsPerSecond: Int = 50,
      staleGrace: scala.concurrent.duration.FiniteDuration = Session.StaleGrace,
      es1ShareDifficulty: BigInt = BigInt(8589934592L)
  )

  /** The grace after a new head within which a stale submit is not counted by the abuse policy. */
  val StaleGrace: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration(5, "seconds")

  /** The seconds over `max-requests-per-second` (counted once a second, less one a quiet second) that close a session
    * and strike its address.
    */
  val FloodSeconds: Int = 3

  private val OneSecondNanos: Long = 1000000000L

  /** Unknown methods since the last accepted share that close a session doing nothing else. Each is never malformed;
    * the close is reported to the abuse policy once, as one malformed request.
    */
  val UnknownMethodLimit: Int = 100

  /** The accepted or waiting shares one session may hold on one job: a sixteenth of the validator's per-job bound
    * ([[share.ShareValidator.MaxSharesPerJob]]), far above the 18 or so a job's life gives at the 5 s interval.
    * Deliberately not a config key: it is a memory bound against a flooding session, not a tuning knob, and the
    * validator's bound assumes it. `Settings.maxSharesPerJob` exists for tests only.
    */
  val MaxSharesPerJob: Int = 4096

  enum State:
    case Connected

    /** ES1: subscribed, with an extranonce, and not (or no longer) authorized. */
    case Subscribed
    case Authorized(login: Login)
    case Closed

  /** A job as it was sent: with the share difficulty its shares are judged and credited at, the share target sent (the
    * target of that difficulty, or of a harder one where the job was sent again), and the ES1 extranonce it was sent
    * under (empty for EthProxy), the high-order bytes of its shares' nonces.
    */
  final case class Sent(job: Job, shareDifficulty: BigInt, shareTarget: ByteString, extranonce: ByteString):
    def work: EthProxyWork = EthProxyWork(job.sealHash, job.seedHash, shareTarget, job.height)

  sealed trait Effect

  /** A response line. */
  final case class Reply(line: String) extends Effect

  /** A pushed job; `headSeenNanos` where its latency is to be counted when it is written. */
  final case class Push(line: String, headSeenNanos: Option[Long]) extends Effect

  final case class Watch(coinbase: Address) extends Effect
  final case class Unwatch(coinbase: Address) extends Effect

  /** The login waits for its first job: the stage arms the login wait. */
  case object AwaitLogin extends Effect

  /** Judge this work at `shareDifficulty`, the difficulty its job was sent with; the answer goes to
    * [[Session.onSubmitted]]. `nonce` is the full 8-byte nonce; `mixDigest` the miner's, where the dialect sends one
    * (EthProxy; None for ES1).
    */
  final case class Submit(
      id: JValue,
      job: Job,
      nonce: ByteString,
      mixDigest: Option[ByteString],
      shareDifficulty: BigInt
  ) extends Effect

  /** A submit the session judged itself (a seal hash it does not keep is stale), for the metrics. */
  final case class Judged(outcome: SubmitOutcome) extends Effect

  /** Every judged submit, by the session or the validator, with the difficulty it is credited at (0 where it is not
    * accepted): for the worker statistics and the abuse policy (S6). `counted`: whether the abuse policy counts it; not
    * a busy answer of the throttle's own rate cap (it would throttle the throttled), nor a stale submit within
    * `staleGrace` of a new head. `job`: the kept job it was for, where it named one (the `share.*` events, S7).
    */
  final case class Scored(outcome: SubmitOutcome, difficulty: BigInt, counted: Boolean = true, job: Option[Job] = None)
      extends Effect

  /** What the abuse policy scores across connections (S6). */
  enum AbuseSignal:
    /** A malformed request: an unreadable line or a protocol violation (never an unknown method). */
    case Malformed

    /** A bad login, or a request before the login: error 24. */
    case AuthorizeFailure

    /** The session is closed for `invalid-share-limit` invalid submits in a row. */
    case InvalidRun

    /** The session is closed for being over `max-requests-per-second` in several seconds in a row. */
    case Flood

  final case class Signal(signal: AbuseSignal) extends Effect

  /** The vardiff moved the session's difficulty; the next job carries it. */
  final case class Retargeted(difficulty: BigInt) extends Effect

  final case class Authorized(login: Login, dialect: Dialect) extends Effect
  final case class Deauthorized(login: Login) extends Effect

  /** Step 2 of the quiet re-send (B-855): ask the JobManager for a freshly built job on the same head. */
  case object AskFreshJobs extends Effect

  /** The job asked for by [[AskFreshJobs]] was sent: for the metric and the log. */
  case object FreshJobSent extends Effect

  /** Close the connection once the replies before it are written. */
  final case class Close(reason: String) extends Effect
