package com.chipprbots.ethereum.jsonrpc

import cats.effect.IO

import scala.annotation.unused

import org.json4s.JsonAST.*

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.BanEntry
import com.chipprbots.ethereum.stratum.FoundBlock
import com.chipprbots.ethereum.stratum.StratumEventsConfig
import com.chipprbots.ethereum.stratum.StratumListener
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.WorkerSnapshot
import com.chipprbots.ethereum.stratum.events.EventOutbox
import com.chipprbots.ethereum.stratum.events.OutboxError
import com.chipprbots.ethereum.stratum.events.OutboxPage
import com.chipprbots.ethereum.stratum.job.Job

/** The `pool` JSON-RPC namespace (spec 031 S7, `contracts/pool-rpc.md`, research R-12): the stratum service's status,
  * workers, found blocks and bans, and the event outbox's pages (`pool_events`). `pool_subscribe` is served by the
  * WebSocket server ([[com.chipprbots.ethereum.jsonrpc.server.http.JsonRpcWsServer]]).
  *
  * Off by default (not in `DefaultHttpWsApis`) and a sensitive namespace: it carries miner addresses, and IPs where
  * opted in. While stratum is off every method answers `-32052 stratum disabled`, except `pool_status`, which answers
  * `enabled: false`. With stratum on and `events.enabled = false`, `pool_events` answers `-32052` too, naming the
  * events.
  *
  * @param pool
  *   the running service where stratum is enabled; None where it is off
  */
class PoolService(pool: Option[StratumPool]):
  import PoolService.*

  def status(@unused req: PoolStatusRequest): ServiceResponse[PoolStatusResponse] = IO {
    Right(PoolStatusResponse(pool.map { p =>
      val (used, max) = StratumMetrics.soloCoinbasesNow
      val (attached, state) = p.eventsSnapshot
      PoolStatus(
        listeners = p.config.listeners,
        sessions = p.sessions,
        workers = p.stats.size,
        sharesPerMin = p.shareRate.perMinute,
        currentJob = p.currentJob,
        soloCoinbases = (used, max),
        outbox = attached.map(o => OutboxStatus(o.oldestSeq, o.nextSeq, o.healthy, o.dropped)),
        events = state,
        draining = p.isDraining
      )
    }))
  }

  def workers(req: PoolWorkersRequest): ServiceResponse[PoolWorkersResponse] = withPool { p =>
    val all = req.login.fold(p.stats.snapshot)(p.stats.of)
    // nosemgrep: fukuii.unbounded-collect (limit is bounded to PoolService.MaxLimit when the request is decoded)
    Right(PoolWorkersResponse(all.drop(req.offset).take(req.limit)))
  }

  def foundBlocks(req: PoolFoundBlocksRequest): ServiceResponse[PoolFoundBlocksResponse] = withPool { p =>
    // no tracker is no list, not an empty one: answered as the events methods are (events-disabled, starting, stopping)
    p.tracker match
      case Some(t) => Right(PoolFoundBlocksResponse(t.snapshot(req.fromHeight, req.limit)))
      case None    => Left(outboxOf(p).left.getOrElse(EventsStarting))
  }

  // the policy's table is copied and sorted (soonest to end first) by `bans`; the page is cut from that, so the one
  // lock hold is the copy's
  def bans(req: PoolBansRequest): ServiceResponse[PoolBansResponse] =
    // nosemgrep: fukuii.unbounded-collect (limit is bounded to PoolService.MaxLimit when the request is decoded)
    withPool(p => Right(PoolBansResponse(p.abuse.bans.drop(req.offset).take(req.limit))))

  def events(req: PoolEventsRequest): ServiceResponse[PoolEventsResponse] = withPool { p =>
    outboxOf(p).flatMap(o => o.read(req.fromSeq, req.limit).left.map(errorOf(_, o.healthy)).map(PoolEventsResponse(_)))
  }

  /** The outbox `pool_subscribe` streams from: Left, the error it is answered with. */
  def outbox: Either[JsonRpcError, EventOutbox] = pool match
    case None    => Left(StratumDisabled)
    case Some(p) => outboxOf(p)

  // the outbox, or why it cannot serve: disabled by config and failed are permanent; starting and stopping pass
  private def outboxOf(p: StratumPool): Either[JsonRpcError, EventOutbox] =
    p.eventsSnapshot match
      case (Some(outbox), StratumPool.EventsState.Open) => Right(outbox)
      case (_, StratumPool.EventsState.Disabled)        => Left(EventsDisabled)
      case (_, StratumPool.EventsState.Failed)          => Left(EventsFailed)
      case (_, StratumPool.EventsState.Stopping)        => Left(EventsStopping)
      case _                                            => Left(EventsStarting)

  /** The events a live `pool_subscribe` stream holds (`stratum.events.subscription-buffer`). */
  def subscriptionBuffer: Int =
    pool.fold(StratumEventsConfig().subscriptionBuffer)(_.config.events.subscriptionBuffer)

  // reads the store or the service's tables: off the caller's thread
  private def withPool[A](f: StratumPool => Either[JsonRpcError, A]): ServiceResponse[A] =
    pool match
      case None    => IO.pure(Left(StratumDisabled))
      case Some(p) => IO.blocking(f(p))

object PoolService:

  /** `-32052 stratum disabled` (`contracts/pool-rpc.md`): the one `admin_stratumBan` answers. */
  val StratumDisabled: JsonRpcError = AdminService.StratumDisabled

  /** `-32052`, `data.reason` `events-disabled`: stratum is on and its event outbox is off (`stratum.events.enabled =
    * false`).
    */
  val EventsDisabled: JsonRpcError =
    JsonRpcError(-32052, "stratum events disabled", Some(JObject("reason" -> JString("events-disabled"))))

  /** `-32052`, `data.reason` `starting`: events are on, and the node has not opened the outbox yet. Transient: try
    * again.
    */
  val EventsStarting: JsonRpcError =
    JsonRpcError(-32052, "stratum events starting: try again", Some(JObject("reason" -> JString("starting"))))

  /** `-32052`, `data.reason` `failed`: the outbox's writer stopped on a fatal error; nothing is committed until the
    * node restarts. Permanent for this run.
    */
  val EventsFailed: JsonRpcError =
    JsonRpcError(
      -32052,
      "stratum events failed: the event writer stopped; restart the node",
      Some(JObject("reason" -> JString("failed")))
    )

  /** `-32052`, `data.reason` `stopping`: the outbox is closed, as the node stops. */
  val EventsStopping: JsonRpcError =
    JsonRpcError(-32052, "stratum events closed: the node is stopping", Some(JObject("reason" -> JString("stopping"))))

  val GapCode: Int = -32050
  val LaggingCode: Int = -32051

  /** `-32050 gap`: the events from `fromSeq` are no longer retained; `data.oldestSeq` is the oldest that is. */
  def gap(oldestSeq: Long): JsonRpcError =
    JsonRpcError(GapCode, "gap", Some(JObject("oldestSeq" -> JString(java.lang.Long.toUnsignedString(oldestSeq)))))

  /** `-32051 lagging`: the stream fell behind its send buffer; resume with `pool_events` from `data.nextSeq`. */
  def lagging(nextSeq: Long): JsonRpcError =
    JsonRpcError(LaggingCode, "lagging", Some(JObject("nextSeq" -> JString(java.lang.Long.toUnsignedString(nextSeq)))))

  /** The JSON-RPC error for `error`; `healthy` false (the writer stopped on a fatal error) makes a close `failed`,
    * permanent, rather than `stopping`.
    */
  def errorOf(error: OutboxError, healthy: Boolean = true): JsonRpcError = error match
    case OutboxError.Closed if !healthy => EventsFailed
    case OutboxError.Gap(oldest)        => gap(oldest)
    case OutboxError.Lagging(next)      => lagging(next)
    case OutboxError.Closed             => EventsStopping
    case OutboxError.Full               => JsonRpcError.InternalError
    case OutboxError.Storage(reason)    =>
      // the store's own words stay in the node's log: the caller gets the generic -32603
      log.error(s"pool events: the stratum event store failed a read: $reason")
      JsonRpcError.InternalError

  private val log = org.slf4j.LoggerFactory.getLogger(classOf[PoolService])

  /** The default and largest page of `pool_workers` and `pool_bans`. */
  val DefaultLimit: Int = 100
  val MaxLimit: Int = 1000

  final case class PoolStatus(
      listeners: Seq[StratumListener],
      sessions: Long,
      workers: Int,
      sharesPerMin: Long,
      currentJob: Option[Job],
      soloCoinbases: (Long, Long),
      outbox: Option[OutboxStatus],
      events: StratumPool.EventsState = StratumPool.EventsState.Open,
      draining: Boolean = false
  )

  /** `pool_status`' `outbox`: the retained range, whether the writer is running, and the share and session events
    * refused at `max-pending` since the node started.
    */
  final case class OutboxStatus(oldestSeq: Long, nextSeq: Long, healthy: Boolean, dropped: Long)

  case class PoolStatusRequest()
  case class PoolStatusResponse(status: Option[PoolStatus])

  case class PoolWorkersRequest(login: Option[Address] = None, limit: Int = DefaultLimit, offset: Int = 0)
  case class PoolWorkersResponse(workers: Seq[WorkerSnapshot])

  case class PoolFoundBlocksRequest(fromHeight: Option[BigInt] = None, limit: Int = DefaultLimit)
  case class PoolFoundBlocksResponse(blocks: Seq[FoundBlock])

  case class PoolBansRequest(limit: Int = DefaultLimit, offset: Int = 0)
  case class PoolBansResponse(bans: Seq[BanEntry])

  case class PoolEventsRequest(fromSeq: Long, limit: Int)
  case class PoolEventsResponse(page: OutboxPage)
