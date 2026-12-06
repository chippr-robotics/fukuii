package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.utils.Logger

/** Whether the node is syncing, as `eth_syncing` says it (the sync controller's `SyncProtocol.GetStatus`): the signal
  * that `eth_getWork` and the PoW pending block's builds wait on (B-649). core-geth gives no work and builds no new
  * work while its downloader runs (`miner/worker.go` `commitWork` returns early while `syncing` is set), and
  * OpenEthereum answers `no_work`.
  *
  * The status is asked of the controller and kept for `cacheFor`: pools poll for work a few times a second, and each
  * poll must not be an ask. An ask that fails (the controller is starting, or importing a checkpoint, or the ask timed
  * out) is taken as the node syncing, and kept as such for the same time, as the built-in miner takes it
  * ([[com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator]], B-424): nothing is given until the controller says
  * the node is not syncing. A sync that has stopped for good ([[SyncProtocol.Status.Stopped]]) is not a node at the
  * head either.
  *
  * Whether the node is downloading toward a chain heavier than its own is decided where the status is made, so that
  * `eth_syncing`, this probe and the built-in miner agree: on proof of work, regular sync says it is syncing only while
  * a peer it would sync from has more total difficulty than its head (B-655, core-geth's `nextSyncOp`), and a SNAP sync
  * with no peer ahead of a head whose state it holds hands over to regular sync when its wait for peers ends (B-656).
  * Every other state of the sync controller (SNAP, its recoveries, a checkpoint import) imports no mined block, and
  * stays syncing here.
  *
  * @param status
  *   the sync controller's status, asked afresh at each run
  * @param cacheFor
  *   how long an answer is kept
  * @param nanoTime
  *   the clock of `cacheFor`
  */
final class SyncingProbe(
    status: IO[SyncProtocol.Status],
    cacheFor: FiniteDuration = SyncingProbe.CacheFor,
    nanoTime: () => Long = () => System.nanoTime()
) extends Logger:

  // when the answer was read (by the clock) and what it was
  private val last = new AtomicReference[Option[(Long, Boolean)]](None)

  def isSyncing: IO[Boolean] =
    IO.defer {
      val kept = last.get.collect { case (at, syncing) if nanoTime() - at < cacheFor.toNanos => syncing }
      kept.fold(
        status.attempt
          .flatMap {
            case Right(read) => IO.pure(SyncingProbe.syncing(read))
            case Left(fault) =>
              IO(log.debug("The sync status could not be read, the node is taken as syncing: {}", fault.getMessage))
                .as(true)
          }
          .flatTap(syncing => IO(last.set(Some(nanoTime() -> syncing))))
      )(IO.pure)
    }

object SyncingProbe:

  /** How long the answer is kept: a node that has caught up gives work again within this time. */
  val CacheFor: FiniteDuration = 1.second

  /** How long the sync controller is waited for: it answers `GetStatus` from every state, and a reader of work must not
    * wait on one that does not.
    */
  val AskTimeout: FiniteDuration = 1.second

  /** How far behind the best block known to the network the node is still taken as following the head: regular sync is
    * told of a block as it is announced and imports it a moment later, so a node that is at the head sees its status
    * say "syncing" for the import of each block. core-geth's downloader does not run for a block its fetcher imports.
    */
  val FollowingGap: Int = 1

  /** A node that is never syncing: the default of the services in tests. */
  val Never: SyncingProbe = new SyncingProbe(IO.pure(SyncProtocol.Status.NotSyncing))

  /** Whether `status` is a node that is not at the head. `eth_syncing` answers a status object for `Syncing`, an error
    * for `Stopped` and `false` for the others; a regular sync one block behind the best block known, with no state sync
    * under way, is following the head (see [[FollowingGap]]).
    */
  def syncing(status: SyncProtocol.Status): Boolean = status match
    case SyncProtocol.Status.Syncing(_, blocks, state) =>
      val gap = blocks.target - blocks.current
      !(state.isEmpty && gap > 0 && gap <= FollowingGap)
    case SyncProtocol.Status.Stopped(_)                                => true
    case SyncProtocol.Status.NotSyncing | SyncProtocol.Status.SyncDone => false

  /** The probe of a node: the sync controller asked as `eth_syncing` asks it, with a short timeout. */
  def fromController(controller: TypedActorRef[SyncController.Command], scheduler: Scheduler): SyncingProbe =
    new SyncingProbe(
      IO.defer(
        controller.askForTyped[SyncProtocol.Status](replyTo =>
          SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo))
        )(using timeout = Timeout(AskTimeout), scheduler = scheduler)
      )
    )
