package com.chipprbots.ethereum.stratum

import java.net.InetSocketAddress

import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.stratum.events.CloseReason
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.protocol.Dialect
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.Login

/** Where a connection's mining events go (spec 031 S7, `contracts/events-v1.md`): the event outbox, or nowhere where
  * `stratum.events.enabled = false`. Called on the connection's stage: every call returns at once and never throws.
  */
trait EventSink:
  /** The session `sessionId` logged in as `login` (again, for a login change). */
  def opened(sessionId: String, dialect: Dialect, login: Login, remote: InetSocketAddress): Unit

  /** The session, which had logged in, ended. */
  def closed(sessionId: String, reason: CloseReason): Unit

  /** A submit of the session judged `outcome`, on `job` where it named one, credited `difficulty` (0 where refused). */
  def judged(sessionId: String, login: Login, outcome: SubmitOutcome, job: Option[Job], difficulty: BigInt): Unit

  /** The session's work on `job` sealed `header`, handed to import. */
  def found(sessionId: String, login: Login, job: Job, header: BlockHeader): Unit

object EventSink:
  val Off: EventSink = new EventSink:
    def opened(sessionId: String, dialect: Dialect, login: Login, remote: InetSocketAddress): Unit = ()
    def closed(sessionId: String, reason: CloseReason): Unit = ()
    def judged(sessionId: String, login: Login, outcome: SubmitOutcome, job: Option[Job], difficulty: BigInt): Unit =
      ()
    def found(sessionId: String, login: Login, job: Job, header: BlockHeader): Unit = ()
