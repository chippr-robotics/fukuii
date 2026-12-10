package com.chipprbots.ethereum.stratum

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
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobManager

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
  */
object StratumConnection:

  /** What a connection needs from the server.
    *
    * @param submit
    *   judges a job's work (nonce, mix digest) at the share difficulty the job was sent with: the share validator
    * @param sessionCount
    *   a change of the authorized sessions of a dialect: `app_stratum_sessions`, or a test's own count
    * @param judged
    *   a submit the session judged itself (stale), from a session of a dialect: `app_stratum_shares_total`
    */
  final case class Deps(
      settings: Session.Settings,
      idleTimeout: FiniteDuration,
      jobs: ActorRef[JobManager.Command],
      submit: (Job, ByteString, ByteString, BigInt) => Future[SubmitOutcome],
      loginWait: FiniteDuration = LoginWait,
      maxOutbound: Int = MaxOutbound,
      nanoTime: () => Long = () => System.nanoTime(),
      firstRequestTimeout: FiniteDuration = FirstRequestTimeout,
      sessionCount: (String, Int) => Unit =
        (dialect, delta) => StratumMetrics.sessionAuthorized(dialect, "solo", delta),
      judged: (SubmitOutcome, String) => Unit = (outcome, dialect) => StratumMetrics.share(outcome, dialect, BigInt(0))
  )

  /** `first-request-timeout`'s default: a connection must log in this long after its accept. */
  val FirstRequestTimeout: FiniteDuration = scala.concurrent.duration.Duration(10, "seconds")

  /** How long a login's answer waits for its first job before it is answered `true` anyway. */
  val LoginWait: FiniteDuration = scala.concurrent.duration.Duration(3, "seconds")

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

  /** The connection's flow, for a remote address shown as `remote` in the logs. */
  def flow(deps: Deps, remote: String): Flow[ByteString, ByteString, NotUsed] =
    Flow[ByteString]
      .via(Framing.delimiter(ByteString("\n"), deps.settings.maxLineBytes, allowTruncation = true))
      .map(_.utf8String.stripSuffix("\r"))
      .via(new SessionStage(deps, remote))
      .map(line => ByteString(line + "\n"))

/** The session stage: it feeds a [[Session]] the lines read and the jobs the JobManager sends, and writes what it
  * answers. One request at a time (the next line is pulled only once the last is answered), so the answers keep the
  * order of the requests; pushes go out between them.
  */
final class SessionStage(deps: StratumConnection.Deps, remote: String) extends GraphStage[FlowShape[String, String]]:
  private val in = Inlet[String]("SessionStage.in")
  private val out = Outlet[String]("SessionStage.out")
  override val shape: FlowShape[String, String] = FlowShape(in, out)

  override def createLogic(inheritedAttributes: Attributes): TimerGraphStageLogic =
    new TimerGraphStageLogic(shape) with InHandler with OutHandler:
      private val log = LoggerFactory.getLogger(classOf[SessionStage])
      private val id = StratumConnection.newSessionId()
      private val session = new Session(deps.settings, deps.nanoTime)
      // lines to write, each with the head time of a push whose latency is counted when it is written
      private val outbound = mutable.Queue.empty[(String, Option[Long])]
      private var closing = false
      private var inputDone = false
      private var watcher: Option[ActorRef[JobManager.JobEvent]] = None
      private var watched: Option[Address] = None
      private var authorized: Option[String] = None
      // why the session ended, for its last DEBUG line: the peer's EOF, our close, a timer, a failure
      private var endReason: String = "stopped"

      // every logged text is sanitized: lines, worker names, close reasons and exception messages may carry the client's
      // control characters (a forged log line, a terminal escape)
      private def debug(message: => String): Unit =
        if log.isDebugEnabled then log.debug(s"stratum $id: ${StratumConnection.sanitize(message)}")

      private val submitted = getAsyncCallback[(JValue, Try[SubmitOutcome])] { case (requestId, result) =>
        // no stack trace: a miner's submits reach this, and one line is enough to find the cause
        result.failed.foreach(e =>
          log.warn(
            s"Stratum session $id: a submit failed: ${e.getClass.getSimpleName}: " +
              StratumConnection.sanitize(String.valueOf(e.getMessage).take(StratumConnection.LoggedLineChars))
          )
        )
        perform(session.onSubmitted(requestId, result.toEither))
      }

      override def preStart(): Unit =
        val stageActor = getStageActor {
          case (_, JobManager.JobIssued(job))     => perform(session.onJob(job))
          case (_, JobManager.Refused(_, reason)) => perform(session.onRefused(reason))
          case (_, _)                             => ()
        }
        watcher = Some(stageActor.ref.toTyped[JobManager.JobEvent])
        debug(s"connection from $remote opened")
        scheduleOnce(FirstRequestTimer, deps.firstRequestTimeout)
        active()
        pull(in)

      override def onPush(): Unit =
        val line = grab(in)
        // a blank line is skipped: not a request, not malformed, and no reset of the idle timeout
        if line.trim.nonEmpty then
          active()
          debug(s"< ${line.take(StratumConnection.LoggedLineChars)}")
          perform(session.onLine(line))
        pullIfReady()

      override def onUpstreamFinish(): Unit =
        inputDone = true
        endReason = "the peer closed its side (EOF)"
        debug(endReason)
        completeIfDone()

      override def onUpstreamFailure(ex: Throwable): Unit =
        ex match
          case _: Framing.FramingException =>
            inputDone = true
            perform(session.onLineTooLong())
          case other =>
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
        else if timerKey == FirstRequestTimer then
          if session.login.isEmpty then
            endReason = s"we closed it: no login within ${deps.firstRequestTimeout}"
            failStage(new TimeoutException(s"No stratum login within ${deps.firstRequestTimeout}"))
        else if timerKey == IdleTimer then
          endReason = s"we closed it: idle for ${deps.idleTimeout}"
          failStage(new TimeoutException(s"No stratum traffic for ${deps.idleTimeout}"))

      override def postStop(): Unit =
        debug(s"session from $remote ended: $endReason")
        unwatch()
        authorized.foreach(dialect => deps.sessionCount(dialect, -1))
        authorized = None

      private def perform(effects: Vector[Session.Effect]): Unit =
        effects.foreach {
          case Session.Reply(line)      => enqueue(line, None)
          case Session.Push(line, head) => enqueue(line, head)
          case Session.Watch(coinbase) =>
            debug(s"watch $coinbase")
            watcher.foreach(ref => deps.jobs ! JobManager.Watch(coinbase, ref))
            watched = Some(coinbase)
          case Session.Unwatch(_) => unwatch()
          case Session.AwaitLogin => scheduleOnce(LoginTimer, deps.loginWait)
          case Session.Submit(requestId, job, nonce, mix, difficulty) =>
            deps
              .submit(job, nonce, mix, difficulty)
              .onComplete(result => submitted.invoke((requestId, result)))(using ExecutionContext.parasitic)
          case Session.Judged(outcome) =>
            deps.judged(outcome, session.selectedDialect.fold("ethproxy")(_.label))
          case Session.Retargeted(difficulty) =>
            // DEBUG: one line per session per retarget
            debug(s"share difficulty now $difficulty")
          case Session.Authorized(login, dialect) =>
            if authorized.isEmpty then deps.sessionCount(dialect.label, 1)
            authorized = Some(dialect.label)
            cancelTimer(FirstRequestTimer)
            // DEBUG: a client can log in (and change its worker) at will
            debug(s"logged in as ${login.address}.${login.worker} (${dialect.label})")
          case Session.Deauthorized(login) =>
            debug(s"logged out ${login.address}.${login.worker}")
            authorized.foreach(dialect => deps.sessionCount(dialect, -1))
            authorized = None
          case Session.Close(reason) =>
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
          completeStage()
        else
          if isAvailable(out) && outbound.nonEmpty then write()
          pullIfReady()
          completeIfDone()

      private def enqueue(line: String, head: Option[Long]): Unit = outbound.enqueue(line -> head)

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
  private val FirstRequestTimer = "first-request"
