package com.chipprbots.ethereum.jsonrpc

import java.time.Duration

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.syntax.parallel.*

import com.typesafe.config.Config as TypesafeConfig

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.*
import com.chipprbots.ethereum.healthcheck.HealthcheckResponse
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByNumberRequest
import com.chipprbots.ethereum.jsonrpc.NetService.*
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.utils.AsyncConfig

class NodeJsonRpcHealthChecker(
    netService: NetService,
    ethBlocksService: EthBlocksService,
    syncingController: TypedActorRef[SyncController.Command],
    config: JsonRpcHealthConfig,
    asyncConfig: AsyncConfig,
    scheduler: Scheduler
) extends JsonRpcHealthChecker:

  given askTimeout: Timeout = asyncConfig.askTimeout
  private given typedScheduler: Scheduler = scheduler

  protected def mainService: String = "node health"

  private val headAdvance = new HeadAdvanceTracker(config.noUpdateDurationThreshold)

  private val peerCountHC = JsonRpcHealthcheck
    .fromServiceResponse("peerCount", netService.peerCount(PeerCountRequest()))
    .map(
      _.withInfo(_.value.toString)
        .withPredicate("peer count is 0")(_.value > 0)
    )

  private val storedBlockHC = JsonRpcHealthcheck
    .fromServiceResponse(
      "bestStoredBlock",
      ethBlocksService.getBlockByNumber(BlockByNumberRequest(BlockParam.Latest, fullTxs = true))
    )
    .map(
      _.collect("No block is currently stored") { case EthBlocksService.BlockByNumberResponse(Some(v)) => v }
        .withInfo(_.number.toString)
    )

  private val bestKnownBlockHC = JsonRpcHealthcheck
    .fromServiceResponse("bestKnownBlock", getBestKnownBlockTask)
    .map(_.withInfo(_.toString))

  private val fetchingBlockHC = JsonRpcHealthcheck
    .fromServiceResponse("bestFetchingBlock", getBestFetchingBlockTask)
    .map(
      _.collect("no best fetching block") { case Some(v) => v }
        .withInfo(_.toString)
    )

  private val updateStatusHC = JsonRpcHealthcheck
    .fromServiceResponse("updateStatus", getBestFetchingBlockTask)
    .map(
      _.collect("no best fetching block") { case Some(v) => v }
        .withPredicate(s"block did not change for more than ${config.noUpdateDurationThreshold.getSeconds()} s")(
          blockNumberHasChanged
        )
    )

  // NotSyncing is said both before a sync starts and by a node following the head one block behind the block a peer
  // announced (B-682): only a node with no block past genesis is STARTING (beacon review)
  private val syncStatusHC =
    JsonRpcHealthcheck
      .fromTask(
        "syncStatus",
        syncingController
          .askForTyped[SyncProtocol.Status](replyTo =>
            SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
          )
          .flatMap {
            case NotSyncing =>
              ethBlocksService
                .bestBlockNumber(EthBlocksService.BestBlockNumberRequest())
                .map(best => (NotSyncing, best.exists(_.bestBlockNumber > 0)))
            // neither syncing nor synced: the check fails, with why (B-1149: an archive that waits for its operator)
            case Stopped(why) => IO.raiseError(new IllegalStateException(s"the sync stopped: $why"))
            case other        => IO.pure((other, true))
          }
      )
      .map(_.withInfo {
        case (NotSyncing, false)                                      => "STARTING"
        case (s: Syncing, _) if isConsideredSyncing(s.blocksProgress) => "SYNCING"
        case _                                                        => "SYNCED"
      })

  override def healthCheck: IO[HealthcheckResponse] =
    val responseTask = List(
      peerCountHC,
      storedBlockHC,
      bestKnownBlockHC,
      fetchingBlockHC,
      updateStatusHC,
      syncStatusHC
    ).parSequence
      .map(_.map(_.toResult))
      .map(HealthcheckResponse.apply)

    handleResponse(responseTask)

  override def readinessCheck(): IO[HealthcheckResponse] =
    // Readiness checks: DB opened (storedBlock exists), peers > 0, tip advancing (updateStatus)
    val responseTask = List(
      peerCountHC,
      storedBlockHC,
      updateStatusHC
    ).parSequence
      .map(_.map(_.toResult))
      .map(HealthcheckResponse.apply)

    handleResponse(responseTask)

  private def blockNumberHasChanged(newBestFetchingBlock: BigInt) = headAdvance.advanced(newBestFetchingBlock)

  /** Try to fetch best block number from the sync controller or fallback to ethBlocksService */
  private def getBestKnownBlockTask =
    syncingController
      .askForTyped[SyncProtocol.Status](replyTo => SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)))
      .flatMap {
        case NotSyncing | SyncDone =>
          ethBlocksService
            .bestBlockNumber(EthBlocksService.BestBlockNumberRequest())
            .map(_.map(_.bestBlockNumber))
        case Syncing(_, progress, _) => IO.pure(Right(progress.target))
        case Stopped(why)            => IO.pure(Left(stopped(why)))
      }

  /** Try to fetch best fetching number from the sync controller or fallback to ethBlocksService */
  private def getBestFetchingBlockTask =
    syncingController
      .askForTyped[SyncProtocol.Status](replyTo => SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)))
      .flatMap {
        case NotSyncing | SyncDone =>
          // the head, not the pending block: a node with no pending block (B-624) is not an unhealthy one
          ethBlocksService
            .getBlockByNumber(BlockByNumberRequest(BlockParam.Latest, fullTxs = true))
            .map(_.map(_.blockResponse.map(_.number)))
        case Syncing(_, progress, _) => IO.pure(Right(Some(progress.current)))
        case Stopped(why)            => IO.pure(Left(stopped(why)))
      }

  private def stopped(why: String): JsonRpcError = JsonRpcError.LogicError(s"the sync stopped: $why")

  private def isConsideredSyncing(progress: Progress) =
    progress.target - progress.current > config.syncingStatusThreshold

object NodeJsonRpcHealthChecker:
  case class JsonRpcHealthConfig(noUpdateDurationThreshold: Duration, syncingStatusThreshold: Int)

  object JsonRpcHealthConfig:
    def apply(rpcConfig: TypesafeConfig): JsonRpcHealthConfig =
      JsonRpcHealthConfig(
        noUpdateDurationThreshold = rpcConfig.getDuration("health.no-update-duration-threshold"),
        syncingStatusThreshold = rpcConfig.getInt("health.syncing-status-threshold")
      )
