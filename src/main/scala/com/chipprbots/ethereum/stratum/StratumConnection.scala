package com.chipprbots.ethereum.stratum

import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.TimeoutException

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.stream.Attributes
import org.apache.pekko.stream.FlowShape
import org.apache.pekko.stream.Inlet
import org.apache.pekko.stream.Outlet
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Framing
import org.apache.pekko.stream.stage.GraphStage
import org.apache.pekko.stream.stage.InHandler
import org.apache.pekko.stream.stage.OutHandler
import org.apache.pekko.stream.stage.TimerGraphStageLogic
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.Try

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.JValue
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.events.CloseReason
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login
import com.chipprbots.ethereum.stratum.share.Judgement

/** One stratum connection as a stream (spec 031 research R-06): bytes in, bytes out.
  *
  * {{{
  * bytes ─▶ Framing.delimiter("\n", max-line-bytes) ─▶ UTF-8 lines ─▶ SessionStage ─▶ lines + "\n" ─▶ bytes
  * }}}
  *
  * A line longer than `max-line-bytes` fails the framing; the session stage answers it with error -1 and completes. The
  * session stage also keeps two deadlines, its own timers rather than the stream's `idleTimeout`, so that they run on
  * the actor system's scheduler (and a test's manual time):
  *
  *   - **First request.** A connection that has not logged in `first-request-timeout` after it was accepted (the stage
  *     starts at the accept, so a slow TLS handshake counts) fails with a `TimeoutException`.
  *   - **Idle.** A connection on which no request is read and no line written for `idle-timeout` fails with a
  *     `TimeoutException`. A blank line is not a request: it neither resets the timer nor counts as malformed. A push
  *     counts, as the de-facto EthProxy servers count it; the trade-off is that a miner which vanished without closing
  *     its connection (half-open) keeps its slot while jobs are pushed, until TCP keepalive (on for every stratum
  *     socket) or a failed write finds it gone.
  *
  * The stage also carries out the [[AbusePolicy]] (S6): it registers the connection with it (a ban closes it), reports
  * the session's signals and judged submits to it, and throttles, disconnects or closes the session as it answers. It
  * keeps the [[WorkerStats]] and the opt-in per-login series of each judged submit.
  *
  * It reports the session's mining events to the [[EventSink]] (S7): `session.opened` at each login, `share.*` for each
  * judged submit, `block.found` for a block handed to import (after that submit's `share.accepted`, and told even where
  * the session ended while the block was verified), and `session.closed`, with why, when a session that had logged in
  * ends.
  */
object StratumConnection:

  /** What a connection needs from the server.
    *
    * @param submit
    *   judges a job's work (the full nonce, the miner's mix digest where its dialect sends one) at the share difficulty
    *   the job was sent with, from a session of the dialect: the share validator
    * @param extranonces
    *   the node's ES1 extranonces (`extranonce-bytes`): one allocator for every listener's connections, so that no two
    *   live sessions hold the same
    * @param sessionCount
    *   a change of the authorized sessions of a dialect: `app_stratum_sessions`, or a test's own count
    * @param judged
    *   a submit the session judged itself (stale), from a session of a dialect: `app_stratum_shares_total`
    * @param abuse
    *   the abuse policy across connections (S6): no default, so that no wiring can leave it out
    * @param stats
    *   the worker statistics (S6)
    * @param perLogin
    *   the opt-in per-login series (`metrics.per-login`)
    * @param events
    *   the mining events (S7): the outbox, or nowhere
    * @param verifyDeadline
    *   how long a submit's verification may take (`verification.deadline`) before the session is answered busy and
    *   reads its next request, whatever the verification does later
    * @param shuttingDown
    *   whether the server is stopping: a session that ends then is closed for `shutdown`
    * @param draining
    *   whether the operator drained the service (`admin_stratumDrain`, S8): new connections are refused, and the
    *   sessions open keep working
    */
  final case class Deps(
      settings: Session.Settings,
      idleTimeout: FiniteDuration,
      jobs: ActorRef[JobManager.Command],
      submit: (Job, ByteString, Option[ByteString], BigInt, Dialect) => Future[Judgement],
      abuse: AbusePolicy,
      stats: WorkerStats,
      extranonces: ExtranonceAllocator = new ExtranonceAllocator(2),
      perLogin: PerLoginMetrics = PerLoginMetrics.Off,
      loginWait: FiniteDuration = LoginWait,
      pushHold: FiniteDuration = PushHold,
      verifyDeadline: FiniteDuration = VerifyDeadline,
      // off here, for the tests; the node passes stratum's quiet-resend (15s by default)
      quietResend: FiniteDuration = scala.concurrent.duration.Duration.Zero,
      maxOutbound: Int = MaxOutbound,
      nanoTime: () => Long = () => System.nanoTime(),
      firstRequestTimeout: FiniteDuration = FirstRequestTimeout,
      sessionCount: (String, Int) => Unit =
        (dialect, delta) => StratumMetrics.sessionAuthorized(dialect, "solo", delta),
      judged: (SubmitOutcome, String) => Unit = (outcome, dialect) => StratumMetrics.share(outcome, dialect, BigInt(0)),
      events: EventSink = EventSink.Off,
      shuttingDown: () => Boolean = () => false,
      draining: () => Boolean = () => false
  )

  /** A `submit` that judges an outcome only (no sealed header): for the tests' fakes. */
  def outcomeOnly(
      submit: (Job, ByteString, Option[ByteString], BigInt, Dialect) => Future[SubmitOutcome]
  ): (Job, ByteString, Option[ByteString], BigInt, Dialect) => Future[Judgement] =
    (job, nonce, mix, difficulty, dialect) =>
      submit(job, nonce, mix, difficulty, dialect).map(Judgement(_))(using ExecutionContext.parasitic)

  /** `first-request-timeout`'s default: a connection must log in this long after its accept. */
  val FirstRequestTimeout: FiniteDuration = scala.concurrent.duration.Duration(10, "seconds")

  /** How long a login's answer waits for its first job before it is answered `true` anyway. */
  val LoginWait: FiniteDuration = scala.concurrent.duration.Duration(3, "seconds")

  /** How long job pushes wait for a pending submit's answer (B-818) before they are written anyway: far above a share's
    * verification (p99 tens of milliseconds), so only a stuck or very slow judgement reaches it, and a miner is never
    * left without the head's work for longer.
    */
  val PushHold: FiniteDuration = scala.concurrent.duration.Duration(2, "seconds")

  /** `verification.deadline`'s default: how long a submit's verification may take before the session is answered busy
    * (B-836). Far above a share's verification (milliseconds), and above a light-cache build at an epoch boundary, so
    * only a wedged verification thread reaches it.
    */
  val VerifyDeadline: FiniteDuration = scala.concurrent.duration.Duration(30, "seconds")

  /** The lines a connection may have waiting to be written; one more closes it (a miner that does not read). The stage
    * reads no request while this many wait, so only pushes can pass it.
    */
  val MaxOutbound: Int = 64

  private val random = new SecureRandom()

  /** A logged line or message is cut to this many characters (a line may be max-line-bytes). */
  val LoggedLineChars: Int = 512

  /** `text` with each ISO control character (CR, LF, ESC, NUL and the rest) as `?`: client text cannot forge a log line
    * or drive a terminal. Truncate first, then sanitize.
    */
  def sanitize(text: String): String = text.map(c => if Character.isISOControl(c) then '?' else c)

  /** A random 16-byte session id (data-model § Session), for the logs. */
  def newSessionId(): String =
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    Hex.toHexString(bytes)

  /** The connection's flow, for a client at `remote`: its IP address is what the abuse policy scores. */
  def flow(deps: Deps, remote: InetSocketAddress): Flow[ByteString, ByteString, NotUsed] =
    Flow[ByteString]
      .via(Framing.delimiter(ByteString("\n"), deps.settings.maxLineBytes, allowTruncation = true))
      .map(_.utf8String.stripSuffix("\r"))
      .via(new SessionStage(deps, remote))
      .map(line => ByteString(line + "\n"))

/** The session stage: it feeds a [[Session]] the lines read and the jobs the JobManager sends, and writes what it
  * answers. One request at a time (the next line is pulled only once the last is answered), so the answers keep the
  * order of the requests; pushes go out between them.
  */
final class SessionStage(deps: StratumConnection.Deps, remote: InetSocketAddress)
    extends GraphStage[FlowShape[String, String]]:
  private val in = Inlet[String]("SessionStage.in")
  private val out = Outlet[String]("SessionStage.out")
  override val shape: FlowShape[String, String] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): TimerGraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler:
      private val log = LoggerFactory.getLogger(classOf[SessionStage])
      private val id = StratumConnection.newSessionId()
      private val ip = remote.getAddress
      // a login is admitted against this connection's registration (made in preStart, before any line is read), which
      // holds the address from the admission on
      private val session = new Session(
        deps.settings,
        deps.nanoTime,
        address => registration.fold(deps.abuse.admitLogin(ip, address))(l => deps.abuse.admitLogin(l, address)),
        deps.extranonces
      )
      // the login, as the abuse policy reads it from other threads (a ban by login)
      @volatile private var loggedIn: Option[Address] = None
      private var registration: Option[AbusePolicy.Live] = None
      // the (login, worker) the worker statistics count this session under
      private var statsKey: Option[(Address, String)] = None
      // lines to write, each with the head time of a push whose latency is counted when it is written
      private val outbound = mutable.Queue.empty[(String, Option[Long])]
      private var closing = false
      private var inputDone = false
      private var watcher: Option[ActorRef[JobManager.JobEvent]] = None
      private var watched: Option[Address] = None
      private var authorized: Option[String] = None
      // why the session ended, for its last DEBUG line: the peer's EOF, our close, a timer, a failure
      private var endReason: String = "stopped"
      // and for its session.closed event (S7)
      private var closeReason: CloseReason = CloseReason.Client
      // the login session.opened was told of, for the share and block events; None before the first login
      private var eventLogin: Option[Login] = None
      private var opened: Boolean = false

      // every logged text is sanitized: lines, worker names, close reasons and exception messages may carry the client's
      // control characters (a forged log line, a terminal escape)
      private def debug(message: => String): Unit =
        if log.isDebugEnabled then log.debug(s"stratum $id: ${StratumConnection.sanitize(message)}")

      // the submit whose verification is awaited: a result of any other (one that passed its deadline) is late
      private var submitSeq = 0L
      private var awaitedSeq = -1L

      // a submit's answer, on the stage. block.found is not told here: see foundOnce
      private val submitted = getAsyncCallback[(Long, JValue, Try[Judgement])] { case (seq, requestId, result) =>
        val late = seq != awaitedSeq
        // no stack trace: a miner's submits reach this, and one line is enough to find the cause
        result.failed.foreach(e =>
          log.warn(
            s"Stratum session $id: a submit failed${if late then " after its deadline" else ""}: " +
              s"${e.getClass.getSimpleName}: " +
              StratumConnection.sanitize(String.valueOf(e.getMessage).take(StratumConnection.LoggedLineChars))
          )
        )
        // a late result was answered busy already: it answers nothing now, and the session may be waiting for
        // another submit. The block it found, if any, was handed to import, and is still told of.
        if !late then
          awaitedSeq = -1L
          cancelTimer(VerifyTimer)
          perform(session.onSubmitted(requestId, result.toEither.map(_.outcome)))
          // the pushes it held went out after its answer
          cancelTimer(HoldTimer)
      }

      // block.found for a submit's block, told once the stage has handled the submit's answer (so after its
      // share.accepted), or once the stage can no longer handle it (it ended while the block was verified: a peer
      // disconnect, a kick or ban, a timeout, a stop). The block was handed to import either way, so it is told either
      // way (events-v1.md: never dropped). `login` and `sealedJob` are the submit's, taken when it was sent; the
      // feedback completes exactly once, so the block is told once.
      private def foundOnce(result: Try[Judgement], login: Option[Login], sealedJob: Job): Unit =
        for
          judgement <- result.toOption
          header <- judgement.block
          who <- login
        do
          try deps.events.found(id, who, sealedJob, header)
          catch
            case scala.util.control.NonFatal(e) =>
              log.error(
                s"Stratum session $id: block.found of block ${header.number.value} was not told: " +
                  s"${e.getClass.getSimpleName}: " +
                  StratumConnection.sanitize(String.valueOf(e.getMessage).take(StratumConnection.LoggedLineChars))
              )

      // a ban (by the policy or the operator) that covers this connection closes it, once the replies already queued
      // are written (a peer that does not read them meets the idle timeout)
      private val kicked = getAsyncCallback[String] { reason =>
        if !closing then
          endReason = s"we closed it: $reason"
          closeReason = CloseReason.Abuse
          debug(endReason)
          closing = true
        completeIfDone()
      }

      override def preStart(): Unit =
        val stageActor = getStageActor {
          case (_, JobManager.JobIssued(job)) =>
            refreshThrottle()
            perform(session.onJob(job))
          case (_, JobManager.Withdrawn)          => session.onWithdrawn()
          case (_, JobManager.Refused(_, reason)) => perform(session.onRefused(reason))
          case (_, _)                             => ()
        }
        watcher = Some(stageActor.ref.toTyped[JobManager.JobEvent])
        registration = Some(deps.abuse.register(ip, () => loggedIn, reason => kicked.invoke(reason), id, Some(remote)))
        // a ban between the server's accept check and this registration would miss this connection
        deps.abuse.bannedIp(ip).foreach(entry => kicked.invoke(s"banned: ${entry.reason}"))
        debug(s"connection from $remote opened")
        scheduleOnce(FirstRequestTimer, deps.firstRequestTimeout)
        active()
        pull(in)

      override def onPush(): Unit =
        val line = grab(in)
        // a blank line is not a request, not malformed, and no reset of the idle timeout; it still spends the session's
        // request budget, so a flood of blank lines is closed as any flood is
        if line.trim.nonEmpty then
          active()
          debug(s"< ${line.take(StratumConnection.LoggedLineChars)}")
          refreshThrottle()
          perform(session.onLine(line))
        else perform(session.onBlankLine())
        pullIfReady()

      override def onUpstreamFinish(): Unit =
        inputDone = true
        if !closing then closeReason = CloseReason.Client
        endReason = "the peer closed its side (EOF)"
        debug(endReason)
        completeIfDone()

      override def onUpstreamFailure(ex: Throwable): Unit =
        ex match
          case _: Framing.FramingException =>
            inputDone = true
            perform(session.onLineTooLong())
            // after the close it performs, which would read a close without a signal as an error
            closeReason = CloseReason.Abuse
          case other =>
            closeReason = CloseReason.Error
            endReason = s"the read failed: ${other.getClass.getSimpleName}: " +
              String.valueOf(other.getMessage).take(StratumConnection.LoggedLineChars)
            failStage(other)

      override def onDownstreamFinish(cause: Throwable): Unit =
        endReason = s"the peer stopped reading or the connection closed (${cause.getClass.getSimpleName})"
        super.onDownstreamFinish(cause)

      override def onPull(): Unit =
        if outbound.nonEmpty then write()
        pullIfReady()
        completeIfDone()

      override protected def onTimer(timerKey: Any): Unit =
        if timerKey == LoginTimer then perform(session.onLoginWaitOver())
        else if timerKey == HoldTimer then perform(session.onHoldOver())
        else if timerKey == VerifyTimer then
          if awaitedSeq >= 0 then
            awaitedSeq = -1L
            val effects = session.onSubmitTimedOut()
            // none when the session is closed: nothing was answered busy
            if effects.nonEmpty then
              log.warn(
                s"Stratum session $id: a submit's verification passed its deadline of ${deps.verifyDeadline}; " +
                  "answered busy"
              )
              StratumMetrics.verificationTimedOut()
            perform(effects)
            cancelTimer(HoldTimer)
        else if timerKey == QuietTimer then
          val resent = session.onQuietCheck(deps.quietResend)
          // step 1 (B-818) sends the job again; step 2 (B-855) asks for a fresh one, counted when it is sent
          if resent.exists(_.isInstanceOf[Session.Push]) then
            StratumMetrics.quietResent()
            log.info(
              s"Stratum session $id: quiet for ${deps.quietResend}; its job was sent again" +
                session.login.fold("")(l => s" (${StratumConnection.sanitize(l.worker)})")
            )
          perform(resent)
        else if timerKey == FirstRequestTimer then
          if session.login.isEmpty then
            closeReason = CloseReason.Idle
            endReason = s"we closed it: no login within ${deps.firstRequestTimeout}"
            failStage(new TimeoutException(s"No stratum login within ${deps.firstRequestTimeout}"))
        else if timerKey == IdleTimer then
          closeReason = CloseReason.Idle
          endReason = s"we closed it: idle for ${deps.idleTimeout}"
          failStage(new TimeoutException(s"No stratum traffic for ${deps.idleTimeout}"))

      override def postStop(): Unit =
        debug(s"session from $remote ended: $endReason")
        unwatch()
        authorized.foreach(dialect => deps.sessionCount(dialect, -1))
        authorized = None
        registration.foreach(deps.abuse.unregister)
        registration = None
        statsKey.foreach(deps.stats.closed)
        statsKey = None
        // the ES1 extranonce goes back to the node's allocator
        session.end()
        if opened then deps.events.closed(id, if deps.shuttingDown() then CloseReason.Shutdown else closeReason)

      private def perform(effects: Vector[Session.Effect]): Unit =
        performAll(effects)
        // a push held for a pending submit's answer waits at most pushHold (B-818)
        if session.holding && !session.isClosed && !isTimerActive(HoldTimer) then scheduleOnce(HoldTimer, deps.pushHold)

      private def performAll(effects: Vector[Session.Effect]): Unit =
        effects.foreach {
          case Session.Reply(line)      => enqueue(line, None)
          case Session.Push(line, head) => enqueue(line, head)
          case Session.Watch(coinbase) =>
            debug(s"watch $coinbase")
            watcher.foreach(ref => deps.jobs ! JobManager.Watch(coinbase, ref))
            watched = Some(coinbase)
          case Session.Unwatch(_)   => unwatch()
          case Session.AwaitLogin   => scheduleOnce(LoginTimer, deps.loginWait)
          case Session.AskFreshJobs =>
            // the JobManager begins the head again at most once a quiet-resend, across every session (B-855)
            debug("still quiet after the re-send: a freshly built job asked for")
            deps.jobs ! JobManager.FreshJobs(deps.quietResend)
          case Session.FreshJobSent =>
            StratumMetrics.quietFreshJobSent()
            log.info(
              s"Stratum session $id: still quiet after the re-send; a freshly built job was sent" +
                session.login.fold("")(l => s" (${StratumConnection.sanitize(l.worker)})")
            )
          case Session.Submit(requestId, job, nonce, mix, difficulty) =>
            submitSeq += 1
            val seq = submitSeq
            awaitedSeq = seq
            // a verification that never ends must not leave the session unanswered and unread (B-836)
            scheduleOnce(VerifyTimer, deps.verifyDeadline)
            // the login and job of this submit: block.found names them, whatever the session does meanwhile
            val submitLogin = eventLogin
            deps
              .submit(job, nonce, mix, difficulty, session.selectedDialect.getOrElse(Dialect.EthProxy))
              .onComplete { result =>
                // completed once the stage handled the answer, or failed once it can no longer (it has stopped)
                submitted
                  .invokeWithFeedback((seq, requestId, result))
                  .onComplete(_ => foundOnce(result, submitLogin, job))(using ExecutionContext.parasitic)
              }(using ExecutionContext.parasitic)
          case Session.Judged(outcome) =>
            deps.judged(outcome, session.selectedDialect.fold("ethproxy")(_.label))
          case Session.Scored(outcome, difficulty, counted, job) =>
            eventLogin.foreach(login => deps.events.judged(id, login, outcome, job, difficulty))
            statsKey.foreach(deps.stats.judged(_, outcome, difficulty))
            loggedIn.foreach(login => deps.perLogin.judged(login.toString, outcome, difficulty))
            if counted then act(deps.abuse.onShare(ip, outcome))
          case Session.Signal(signal) =>
            act(signal match
              case Session.AbuseSignal.Malformed        => deps.abuse.onMalformed(ip)
              case Session.AbuseSignal.AuthorizeFailure => deps.abuse.onAuthorizeFailure(ip)
              case Session.AbuseSignal.InvalidRun       => deps.abuse.onInvalidRun(ip)
              case Session.AbuseSignal.Flood            => deps.abuse.onFlood(ip)
            )
          case Session.Retargeted(difficulty) =>
            // DEBUG: one line per session per retarget
            debug(s"share difficulty now $difficulty")
            registration.foreach(_.difficulty = difficulty)
          case Session.Authorized(login, dialect) =>
            if authorized.isEmpty then deps.sessionCount(dialect.label, 1)
            authorized = Some(dialect.label)
            loggedIn = Some(login.address)
            statsKey.foreach(deps.stats.closed)
            statsKey = deps.stats.opened(login.address, login.worker)
            cancelTimer(FirstRequestTimer)
            startQuietCheck()
            // a ban of the login made while this session was logging in
            deps.abuse.banOf(BanKey.Login(login.address)).foreach(_ => kicked.invoke("the login is banned"))
            eventLogin = Some(login)
            registration.foreach { l =>
              l.dialect = Some(dialect.label)
              l.worker = Some(login.worker)
              l.difficulty = session.shareDifficulty
            }
            opened = true
            deps.events.opened(id, dialect, login, remote)
            // DEBUG: a client can log in (and change its worker) at will
            debug(s"logged in as ${login.address}.${login.worker} (${dialect.label})")
          case Session.Deauthorized(login) =>
            debug(s"logged out ${login.address}.${login.worker}")
            authorized.foreach(dialect => deps.sessionCount(dialect, -1))
            authorized = None
            loggedIn = None
            registration.foreach(deps.abuse.loggedOut(_, login.address))
            statsKey.foreach(deps.stats.closed)
            statsKey = None
          case Session.Close(reason) =>
            // a close the session's limits make (it reported a signal with it) is abuse; any other (a coinbase refused,
            // a protocol version the node does not speak) an error
            closeReason =
              if effects.exists(_.isInstanceOf[Session.Signal]) then CloseReason.Abuse else CloseReason.Error
            endReason = s"we closed it: $reason"
            debug(s"closing: $reason")
            closing = true
        }
        if !session.busy then cancelTimer(LoginTimer)
        // logged out and not closing (the solo cap refused its address): it must log in again within the deadline. A
        // closing session gets no new deadline, so its last reply is written before it ends.
        if !closing && session.login.isEmpty && effects.exists(_.isInstanceOf[Session.Deauthorized]) then
          scheduleOnce(FirstRequestTimer, deps.firstRequestTimeout)
        if outbound.size > deps.maxOutbound then
          endReason = s"we closed it: ${outbound.size} lines unread by the peer"
          // a miner that stops reading is the client's end (CloseReason.Client), unless the node was closing it already
          if !closing then closeReason = CloseReason.Client
          completeStage()
        else
          if isAvailable(out) && outbound.nonEmpty then write()
          pullIfReady()
          completeIfDone()

      // B-818: a session that shared and went quiet is sent its job again, and still quiet after that, a freshly built
      // one (B-855); checked a third of the quiet time apart. The
      // check starts at the session's first login (B-831): until then there is nothing to send, and a connection that
      // never logs in (a scanner, a health probe) costs no timer. It runs for the rest of the connection, through a
      // later logout and login, where onQuietCheck finds nothing to send without a login.
      private def startQuietCheck(): Unit =
        if deps.quietResend > scala.concurrent.duration.Duration.Zero && !isTimerActive(QuietTimer) then
          val tick = (deps.quietResend / 3).max(scala.concurrent.duration.Duration(1, "second"))
          scheduleWithFixedDelay(QuietTimer, tick, tick)

      private def enqueue(line: String, head: Option[Long]): Unit = outbound.enqueue(line -> head)

      private def refreshThrottle(): Unit = session.throttle(deps.abuse.throttled(ip))

      // the policy's answer to a strike: a throttle applies to the next job and submit; a disconnect closes this
      // connection once the replies before it are written; a ban closes every connection of the address (this one too)
      private def act(action: Option[AbuseAction]): Unit = action.foreach {
        case AbuseAction.Throttle =>
          debug("throttled by the abuse policy")
          session.throttle(true)
        case AbuseAction.Disconnect | AbuseAction.Ban =>
          closeReason = CloseReason.Abuse
          endReason = s"we closed it: abuse policy (${action.fold("")(_.label)})"
          debug(endReason)
          closing = true
      }

      private def write(): Unit =
        val (line, head) = outbound.dequeue()
        // the exact bytes, less the newline the flow adds
        debug(s"> ${line.take(StratumConnection.LoggedLineChars)}")
        push(out, line)
        active()
        head.foreach(seen => StratumMetrics.jobLatency(deps.nanoTime() - seen))

      // the next request is read once the last is answered and the replies are written out
      private def pullIfReady(): Unit =
        if !closing && !inputDone && !session.busy && outbound.isEmpty && !hasBeenPulled(in) && !isClosed(in) then
          pull(in)

      private def completeIfDone(): Unit =
        if outbound.isEmpty && (closing || (inputDone && !session.busy)) then completeStage()

      // a line read or written: the idle timeout starts again
      private def active(): Unit = scheduleOnce(IdleTimer, deps.idleTimeout)

      private def unwatch(): Unit =
        for
          coinbase <- watched
          ref <- watcher
        do
          debug(s"unwatch $coinbase")
          deps.jobs ! JobManager.Unwatch(coinbase, ref)
        watched = None

      setHandlers(in, out, this)

  private val LoginTimer = "login-wait"
  private val IdleTimer = "idle"
  private val HoldTimer = "push-hold"
  private val VerifyTimer = "verify-deadline"
  private val QuietTimer = "quiet-resend"
  private val FirstRequestTimer = "first-request"
