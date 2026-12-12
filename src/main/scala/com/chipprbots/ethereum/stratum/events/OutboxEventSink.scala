package com.chipprbots.ethereum.stratum.events

import java.net.Inet6Address
import java.net.InetSocketAddress

import scala.concurrent.ExecutionContext

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.EventSink
import com.chipprbots.ethereum.stratum.FoundBlockTracker
import com.chipprbots.ethereum.stratum.SubmitOutcome
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login

/** The connections' events, into the outbox (spec 031 S7): share and session events group-committed, `block.found`
  * through the [[FoundBlockTracker]], which commits it at once with the record it follows the block by.
  *
  * Every call returns at once: an append only queues for the outbox's writer, and one the writer's queue refuses (it is
  * full, or the outbox closed) is counted, never thrown.
  *
  * @param includeRemoteAddr
  *   `session.opened` carries the miner's `IP:port` (`stratum.events.include-remote-addr`, FR-027)
  * @param shares
  *   the `share.*` and `session.*` events are written (`stratum.events.shares`, B-845); off, only `block.*` events are,
  *   so the found-block tracker keeps working without a store that grows by every share
  */
final class OutboxEventSink(
    outbox: EventOutbox,
    tracker: FoundBlockTracker,
    includeRemoteAddr: Boolean,
    shares: Boolean = true,
    clock: OutboxClock = OutboxClock.System
) extends EventSink:
  import PoolEventBody.*

  private val log = LoggerFactory.getLogger(classOf[OutboxEventSink])

  def opened(sessionId: String, dialect: Dialect, login: Login, remote: InetSocketAddress): Unit =
    if shares then
      val address = Option.when(includeRemoteAddr)(OutboxEventSink.render(remote))
      outbox.append(
        SessionOpened(sessionId, dialect.label, login.address, login.worker, SessionMode.Solo, address)
      ): Unit

  def closed(sessionId: String, reason: CloseReason): Unit =
    if shares then outbox.append(SessionClosed(sessionId, reason)): Unit

  def judged(sessionId: String, login: Login, outcome: SubmitOutcome, job: Option[Job], difficulty: BigInt): Unit =
    if shares then judgedEvent(sessionId, login, outcome, job, difficulty)

  private def judgedEvent(
      sessionId: String,
      login: Login,
      outcome: SubmitOutcome,
      job: Option[Job],
      difficulty: BigInt
  ): Unit =
    val body = RejectReason.of(outcome) match
      case None =>
        job.map(j =>
          ShareAccepted(
            sessionId,
            login.address,
            login.worker,
            j.id.hex,
            j.height,
            difficulty,
            j.template.block.header.difficulty.value,
            blockCandidate = outcome == SubmitOutcome.Block || outcome == SubmitOutcome.Sibling
          )
        )
      case Some(reason) =>
        Some(ShareRejected(sessionId, login.address, login.worker, job.map(_.id.hex), job.map(_.height), reason))
    body.foreach(outbox.append(_): Unit)

  def found(sessionId: String, login: Login, job: Job, header: BlockHeader): Unit =
    val event = BlockFound(
      header.hash.value,
      header.number.value,
      job.sealHash,
      header.nonce,
      header.mixHash.value,
      Address(header.beneficiary),
      sessionId,
      login.address,
      login.worker
    )
    tracker
      .found(event, clock.millis())
      .foreach {
        case Left(error) =>
          log.error(
            s"The block.found of block ${header.number.value} (${PoolEventCodec.hexOf(header.hash.value)}) " +
              s"was not committed: $error"
          )
        case Right(_) => ()
      }(using ExecutionContext.parasitic)

object OutboxEventSink:
  /** `IP:port`, an IPv6 address in brackets. */
  def render(remote: InetSocketAddress): String =
    Option(remote.getAddress) match
      case Some(v6: Inet6Address) => s"[${v6.getHostAddress}]:${remote.getPort}"
      case Some(v4)               => s"${v4.getHostAddress}:${remote.getPort}"
      case None                   => s"${remote.getHostString}:${remote.getPort}"
