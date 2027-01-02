package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.AbstractBehavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import cats.data.NonEmptyList
import cats.effect.unsafe.IORuntime
import cats.instances.option.*

import scala.concurrent.duration.*

import mouse.all.*

import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.PeersClient.*
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.AwaitingBodiesToBeIgnored
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.HeadersNotFormingSeq
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.HeadersNotMatchingReadyBlocks
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.HeadersNotMatchingWaitingHeaders
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.MaxConcurrentHeaderSlots
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImporter
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImporter.ImportNewBlock
import com.chipprbots.ethereum.blockchain.sync.regular.RegularSync.ProgressProtocol
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlockHashes.NewBlockHashes
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.utils.FunctorOps.*

class BlockFetcher(
    val peersClient: ActorRef[PeersClient.Command],
    val peerEventBus: ActorRef[PeerEventBusCommand],
    val supervisor: ActorRef[RegularSync.ProgressProtocol],
    val syncConfig: SyncConfig,
    val blockValidator: BlockValidator,
    context: ActorContext[BlockFetcher.FetchCommand],
    timers: TimerScheduler[BlockFetcher.FetchCommand],
    // B-663: told each time a full batch of headers that follows the queue is taken in, a download under way
    val onFullHeaderBatch: () => Unit = () => (),
    // B-1050: told of the blocks each body response completed, as they join the queue (sender recovery starts there)
    val onBlocksReady: Seq[Block] => Unit = _ => (),
    // B-1050: told of the ready blocks an invalidation discards before they were picked (their senders are released)
    val onBlocksDropped: Seq[Block] => Unit = _ => ()
) extends AbstractBehavior[BlockFetcher.FetchCommand](context):

  import BlockFetcher.*

  given runtime: IORuntime = IORuntime.global
  given timeout: Timeout = syncConfig.peerResponseTimeout + 2.second // some margin for actor communication
  private val log = context.log

  val headersFetcher: ActorRef[HeadersFetcher.HeadersFetcherCommand] =
    context.spawn(
      HeadersFetcher(peersClient, syncConfig, context.self),
      "headers-fetcher"
    )
  context.watchWith(headersFetcher, ChildStopped("headers-fetcher"))

  val bodiesFetcher: ActorRef[BodiesFetcher.BodiesFetcherCommand] =
    context.spawn(
      BodiesFetcher(peersClient, syncConfig, context.self),
      "bodies-fetcher"
    )
  context.watchWith(bodiesFetcher, ChildStopped("bodies-fetcher"))

  // Nothing supervises it, so any failure stops it; it is then spawned again, under a new name (see ChildStopped).
  private var stateNodeFetcherSpawns: Int = 0
  private var stateNodeFetcher: ActorRef[StateNodeFetcher.StateNodeFetcherCommand] = spawnStateNodeFetcher()
  // Who the last fetch handed to it answers to: a fetch it stops holding is answered as exhausted.
  private var stateNodeReplyTo: Option[ActorRef[FetchResponse]] = None

  // The fetches of ancestor bodies running, by their child, with who each answers to and what it asked for (B-301).
  private var ancestorBodiesFetches
      : Map[ActorRef[AncestorBodiesFetcher.Command], (ActorRef[FetchResponse], Seq[BlockHeader])] = Map.empty
  private var ancestorBodiesFetcherSpawns: Long = 0L

  private def spawnStateNodeFetcher(): ActorRef[StateNodeFetcher.StateNodeFetcherCommand] =
    val name =
      if stateNodeFetcherSpawns == 0 then "state-node-fetcher" else s"state-node-fetcher-$stateNodeFetcherSpawns"
    stateNodeFetcherSpawns += 1
    val fetcher = context.spawn(StateNodeFetcher(peersClient, syncConfig, context.self), name)
    context.watchWith(fetcher, ChildStopped("state-node-fetcher"))
    fetcher

  // Who is told how the fetch of a deep branch ends, with its tip (T362). Set while the state follows one.
  private var followedFor: Option[(BlockHash, ActorRef[FetchResponse])] = None

  private def monotonicNow(): FiniteDuration = System.nanoTime().nanos

  /** The fetch of a deep branch is given up: its blocks are dropped, and who asked for it is told why, once. */
  private def branchGivenUp(state: BlockFetcherState, why: BranchFetchEnded.Why): BlockFetcherState =
    followedFor.foreach((tip, replyTo) => replyTo ! BranchFetchEnded(tip, why))
    followedFor = None
    log.warn(
      "[SYNC-FORK] The fetch of a deep branch is given up ({}): {}. Its blocks are dropped",
      why,
      state.following.fold("-") { branch =>
        s"${branch.arrived} of its ${branch.blocks} blocks arrived, ${branch.bytes} of at most ${branch.maxBytes} " +
          s"bytes, and peer ${branch.lastPeer.fold("-")(_.value)} answered last"
      }
    )
    RegularSyncMetrics.incrementDeepBranchFetches(why.toString)
    invalidating(state)(s => s.invalidateBlocksFrom(s.lowestBlock, None)._2)

  override def onMessage(message: FetchCommand): Behavior[FetchCommand] =
    message match
      case Start(importer, fromBlock) =>
        log.debug("BlockFetcher starting from block {} with importer {}", fromBlock, importer)
        // messageAdapter typed at PeerEvent so the ref satisfies SubscribeCmd's TypedActorRef[PeerEvent] parameter.
        // Only MessageFromPeer arrives here because the classifier filters to message codes only.
        val sa: ActorRef[PeerEventBusActor.PeerEvent] =
          context.messageAdapter[PeerEventBusActor.PeerEvent] { case MessageFromPeer(m, p) =>
            AdaptedMessageFromEventBus(m, p)
          }
        peerEventBus ! SubscribeCmd(
          MessageClassifier(
            Set(Codes.NewBlockCode, Codes.NewBlockHashesCode, Codes.BlockHeadersCode, Codes.BlockRangeUpdateCode),
            PeerSelector.AllPeers
          ),
          sa
        )
        log.debug("BlockFetcher subscribed to peer events")
        // 500ms stall-recovery heartbeat: fills open header slots if the primary reactive
        // triggers (BRU, response received) were missed or headersToIgnore just drained.
        timers.startTimerWithFixedDelay("tick-fetch", TickFetch, syncConfig.blockFetcherTickInterval)
        BlockFetcherState.initial(importer, blockValidator, fromBlock) |> fetchBlocks
      case ChildStopped(name) =>
        // Not started yet, so no fetch was lost, but every one after would go to a dead child: stop, and RegularSync
        // replaces the pipeline, as below (#1705).
        log.error("BlockFetcher child actor '{}' terminated before the fetcher started: stopping", name)
        Behaviors.stopped
      case msg =>
        log.debug("Fetcher subscribe adapter received unhandled message {}", msg)
        Behaviors.unhandled

  // scalastyle:off cyclomatic.complexity method.length
  private def processFetchCommands(state: BlockFetcherState): Behavior[FetchCommand] =
    Behaviors.receiveMessage {
      case PrintStatus =>
        val now = System.currentTimeMillis()
        val dt = if state.lastPrintTimeMs > 0 then (now - state.lastPrintTimeMs) / 1000.0 else 0.0
        val delta = state.lastBlock - state.lastPrintBlock
        val rate = if dt > 0 && state.lastPrintTimeMs > 0 then delta.toDouble / dt else 0.0
        val behind = (state.knownTop - state.lastBlock).max(0)
        val etaStr =
          if rate > 0 && behind > 0 then f"eta=${behind.toDouble / rate / 60.0}%.1fmin"
          else if behind == 0 then "caught-up"
          else "eta=?"
        log.info(
          "[RegularSync] block={} top={} behind={} rate={}/s {} ready={} waiting={}",
          state.lastBlock,
          state.knownTop,
          behind,
          f"$rate%.1f",
          etaStr,
          state.readyBlocks.size,
          state.waitingHeaders.size
        )
        log.debug("[RegularSync] detailed: {}", state.statusDetailed)
        val updatedState = state.copy(lastPrintBlock = state.lastBlock, lastPrintTimeMs = now)
        // Defense-in-depth: if stuck at chain head with no peer gossip (e.g., ETH/69 peers that
        // sent BlockRangeUpdate before we subscribed, or a quiet period), probe speculatively.
        // withPossibleNewTopAt(knownTop + 1) exits isOnTop and triggers tryFetchHeaders.
        if state.isOnTop then
          log.debug("BlockFetcher: isOnTop at knownTop={}, probing for next block", state.knownTop)
          fetchBlocks(updatedState.withPossibleNewTopAt(state.knownTop + 1))
        else fetchBlocks(updatedState)

      case FetchBranch(headers, maxBytes, replyTo) =>
        log.info(
          "[SYNC-FORK] Fetching the bodies of the {} blocks {} to {}, at most {} bytes of them",
          headers.size,
          headers.head.number,
          headers.last.number,
          maxBytes
        )
        followedFor.foreach((tip, asked) => asked ! BranchFetchEnded(tip, BranchFetchEnded.Why.Dropped))
        followedFor = Some((headers.last.hash, replyTo))
        fetchBlocks(invalidating(state)(_.followingBranch(headers, maxBytes, monotonicNow())))

      // the blocks of a deep branch are weighed whole: none is handed over on its own (T362)
      case PickBlocks(_, _) if state.following.isDefined => Behaviors.same

      case PickBlocks(amount, replyTo) =>
        log.debug("PickBlocks request for {} blocks (ready blocks: {})", amount, state.readyBlocks.size)
        state.pickBlocks(amount) |> handlePickedBlocks(state, replyTo) |> fetchBlocks

      case StrictPickBlocks(from, atLeastWith, replyTo) =>
        // from parameter could be negative or 0 so we should cap it to 1 if that's the case
        val fromCapped = from.max(1)
        val minBlock = fromCapped.min(atLeastWith).max(1)
        log.debug("Strict Pick blocks from {} to {}", fromCapped, atLeastWith)
        log.debug("Lowest available block is {}", state.lowestBlock)

        val newState =
          if minBlock < state.lowestBlock then invalidating(state)(_.invalidateBlocksFrom(minBlock, None)._2)
          else state.strictPickBlocks(fromCapped, atLeastWith) |> handlePickedBlocks(state, replyTo)

        fetchBlocks(newState)

      case InvalidateBlocksFrom(blockNr, reason, withBlacklist) =>
        log.debug("Invalidate blocks from {} requested. Reason: {}, Blacklist: {}", blockNr, reason, withBlacklist)
        val (blockProvider, newState) = state.invalidateBlocksFrom(blockNr, withBlacklist)
        dropped(state, newState)
        log.debug(
          "Invalidate blocks from {}. Provider to blacklist: {}, New last block: {}",
          blockNr,
          blockProvider,
          newState.lastBlock
        )
        blockProvider.foreach { peerId =>
          log.debug("Blacklisting peer {} due to block import error: {}", peerId, reason)
          peersClient ! BlacklistPeer(peerId, BlacklistReason.BlockImportError(reason))
        }
        fetchBlocks(newState)

      case ReceivedHeaders(peer, headers) if state.isFetchingHeaders =>
        // First successful fetch
        if state.waitingHeaders.isEmpty && state.headersToIgnore == 0 then
          log.debug("First successful header fetch, notifying supervisor to start fetching")
          supervisor ! ProgressProtocol.StartedFetching
        val newState =
          if state.headersToIgnore > 0 then
            log.debug(
              "Received {} headers starting from block {} that will be ignored (headersToIgnore: {})",
              headers.size,
              headers.headOption.map(_.number),
              state.headersToIgnore
            )
            state.withHeaderFetchReceived
          else
            log.debug(
              "Fetched {} headers starting from block {} (peer: {})",
              headers.size,
              headers.headOption.map(_.number),
              peer.id
            )
            if headers.isEmpty then log.debug("Received empty headers response from peer {}", peer.id)
            else
              log.debug(
                "Header range: {} to {} (last block in state: {})",
                headers.headOption.map(_.number),
                headers.lastOption.map(_.number),
                state.lastBlock
              )
            // Decrement the in-flight counter, then route through the buffer when multiple
            // slots are in flight so concurrent responses are processed in ascending order.
            // With a single slot (current MaxConcurrentHeaderSlots=1) pass headers directly
            // to appendHeaders — no gap is possible, buffering would break rejection handling.
            val afterReceive = state.withHeaderFetchReceived
            val (orderedHeaders, baseState) =
              if state.inFlightHeaders > 1 then afterReceive.bufferHeaders(headers).drainOrderedHeaders
              else (headers, afterReceive)

            val afterAppend: BlockFetcherState =
              if orderedHeaders.isEmpty && headers.nonEmpty then
                // Multiple slots in flight; a gap exists — waiting for earlier slot's response.
                baseState
              else
                baseState.appendHeaders(orderedHeaders) match
                  case Left(HeadersNotFormingSeq) =>
                    log.info(
                      "Dismissed received headers: {} (peer={}, first={}, last={}, count={})",
                      HeadersNotFormingSeq.description,
                      peer.id,
                      headers.headOption.map(_.number),
                      headers.lastOption.map(_.number),
                      headers.size
                    )
                    // No blacklist: valid peers on a different fork branch can trigger this during reorgs.
                    // Only blacklist on cryptographic invalidity (PoW failure, bad signature) — Besu AbstractPeerTask pattern.
                    // Reset nextDispatchBlock: it was advanced at dispatch time but nothing was appended to the queue,
                    // so the next dispatch must retry from the current queue tail (nextBlockToFetch), not the window end.
                    baseState
                      .recordHeaderRejection()
                      .copy(nextDispatchBlock = baseState.nextBlockToFetch)
                  case Left(HeadersNotMatchingReadyBlocks) =>
                    log.info(
                      "Dismissed received headers: {} (peer={}, readyTip={}, respFirst={})",
                      HeadersNotMatchingReadyBlocks.description,
                      peer.id,
                      state.readyBlocks.lastOption.map(_.number),
                      headers.headOption.map(_.number)
                    )
                    // No blacklist: during a fork reorg, honest peers on the reorg chain will not extend our ready blocks.
                    baseState
                      .recordHeaderRejection()
                      .copy(nextDispatchBlock = baseState.nextBlockToFetch)
                  case Left(HeadersNotMatchingWaitingHeaders) =>
                    log.debug(
                      "Dismissed received headers due to: {} (peer: {})",
                      HeadersNotMatchingWaitingHeaders.description,
                      peer.id
                    )
                    log.debug(
                      "Header validation failed: headers do not chain to waiting headers. Last waiting: {}, Headers first: {}",
                      state.waitingHeaders.lastOption.map(_.number),
                      headers.headOption.map(_.number)
                    )
                    // No blacklist: honest peers on an alternative chain head trigger this during reorgs.
                    baseState
                      .copy(nextDispatchBlock = baseState.nextBlockToFetch)
                  case Right(updatedState) =>
                    log.debug(
                      "Successfully validated and appended {} headers. New waiting headers count: {}",
                      orderedHeaders.size,
                      updatedState.waitingHeaders.size
                    )
                    // Full batch: peer likely has more blocks — eagerly advance knownTop.
                    // Partial batch (chain tip): reset nextDispatchBlock so the next fetch
                    // resumes from lastHeader+1, not from the pre-dispatch window. For
                    // concurrent slots, also drain any other in-flight windows (they'd fail
                    // chain validation anyway since the chain ends at lastHeader).
                    val finalState = if orderedHeaders.size.toLong >= syncConfig.blockHeadersPerRequest then
                      onFullHeaderBatch()
                      val lastHeader = orderedHeaders.maxBy(_.number)
                      updatedState.withPossibleNewTopAt((lastHeader.number + 1L).value)
                    else
                      val lastHeader = orderedHeaders.lastOption.map(_.number.value).getOrElse(updatedState.lastBlock)
                      updatedState.copy(
                        nextDispatchBlock = lastHeader + 1,
                        headersToIgnore = updatedState.headersToIgnore + (updatedState.inFlightHeaders - 1).max(0),
                        inFlightHeaders = math.min(updatedState.inFlightHeaders, 1)
                      )
                    log.info(
                      "[RegularSync] headers={} from={} range=[{}-{}] waiting={}",
                      orderedHeaders.size,
                      peer.id,
                      orderedHeaders.headOption.map(_.number).getOrElse("-"),
                      orderedHeaders.lastOption.map(_.number).getOrElse("-"),
                      finalState.waitingHeaders.size
                    )
                    finalState

            // Stale-tip recovery (Bug 31): when enough independent peers reject our queue
            // state in a row, assume the waitingHeaders/readyBlocks tip is orphaned and
            // rewind. Without this, the fetcher loops forever on a poisoned seed state —
            // notably observed on the fast-sync → regular-sync handoff.
            if afterAppend.shouldRewindOnRejections(BlockFetcher.HeaderRejectionRewindThreshold) then
              val rewindTarget = (afterAppend.lastBlock - BlockFetcher.HeaderRejectionRewindBlocks).max(0)
              log.warn(
                "Stale chain tip detected: {} consecutive header rejections across peers. " +
                  "Rewinding from block {} to block {} to recover.",
                afterAppend.consecutiveHeaderRejections,
                afterAppend.lastBlock,
                rewindTarget
              )
              val (_, rewoundState) = afterAppend.invalidateBlocksFrom(rewindTarget, None)
              dropped(afterAppend, rewoundState)
              rewoundState.copy(consecutiveHeaderRejections = 0)
            else afterAppend
        fetchBlocks(newState)

      case ReceivedHeaders(peer, _) if !state.isFetchingHeaders =>
        log.warn("Received late/duplicate headers from peer {} (not fetching). Clearing state.", peer.id)
        // Don't blacklist - this could be a late response from a previous request
        // Just ensure we're not stuck by attempting to fetch if needed
        fetchBlocks(state)

      case RetryHeadersRequest if state.isFetchingHeaders =>
        log.debug(
          "Retrying headers request (likely no suitable peer): inFlight={} toIgnore={}",
          state.inFlightHeaders,
          state.headersToIgnore
        )
        val baseRetry = state.withHeaderFetchReceived
        // When draining the ignore bucket (headersToIgnore > 0), nextDispatchBlock was already
        // correctly set by clearQueues() + invalidateBlocksFrom fix. Otherwise, reset it to the
        // queue tail so the retry dispatches from the right position.
        val retryState =
          if state.headersToIgnore > 0 then baseRetry
          else baseRetry.copy(nextDispatchBlock = state.nextBlockToFetch)
        fetchBlocks(retryState)

      case RetryHeadersRequest if !state.isFetchingHeaders =>
        log.warn("Received late RetryHeadersRequest (no in-flight headers). Triggering fetch.")
        fetchBlocks(state)

      case TickFetch =>
        // 500ms stall-recovery: re-evaluate dispatch in case state advanced without a reactive trigger
        log.debug(
          "[RegularSync] TickFetch: inFlight={} toIgnore={} nextDispatch={} top={}",
          state.inFlightHeaders,
          state.headersToIgnore,
          state.nextDispatchBlock,
          state.knownTop
        )
        // whether or not all its blocks are here: the importer picks them within a moment, unless it has forgotten the
        // branch, and would then wait for this fetch to end while it is waited for (herald, #2497)
        val stalled =
          state.following.exists(_.stalled(monotonicNow(), syncConfig.peerResponseTimeout))
        fetchBlocks(if stalled then branchGivenUp(state, BranchFetchEnded.Why.Stalled) else state)

      case ReceivedBodies(peer, bodies) if state.isFetchingBodies =>
        log.debug("Received {} block bodies from peer {}", bodies.size, peer.id)
        if state.fetchingBodiesState == AwaitingBodiesToBeIgnored then
          log.debug("Block bodies will be ignored due to an invalidation was requested for them")
          fetchBlocks(state.withBodiesFetchReceived)
        else
          if bodies.isEmpty then
            log.debug(
              "Received empty bodies response from peer {} (expected up to {} bodies)",
              peer.id,
              state.waitingHeaders.size.min(syncConfig.blockBodiesPerRequest)
            )
          else log.debug("Processing {} bodies. Waiting headers: {}", bodies.size, state.waitingHeaders.size)
          val newState =
            state.validateBodies(bodies) match
              case Left(err) =>
                log.debug("Body validation failed from peer {}: {}", peer.id, err)
                log.debug("Blacklisting peer {} due to validation error", peer.id)
                peersClient ! BlacklistPeer(peer.id, err)
                state.withBodiesFetchReceived
              case Right(newBlocks) =>
                log.debug("Successfully validated {} blocks from received bodies", newBlocks.size)
                if newBlocks.nonEmpty then onBlocksReady(newBlocks)
                if newBlocks.nonEmpty then
                  log.debug(
                    "Block range validated: {} to {}",
                    newBlocks.headOption.map(_.number),
                    newBlocks.lastOption.map(_.number)
                  )
                state.withBodiesFetchReceived.handleRequestedBlocks(newBlocks, peer.id)
          val waitingHeadersDequeued = state.waitingHeaders.size - newState.waitingHeaders.size
          log.debug(
            "Processed {} new blocks from received block bodies (remaining waiting headers: {})",
            waitingHeadersDequeued,
            newState.waitingHeaders.size
          )
          if state.following.isEmpty then fetchBlocks(newState)
          else
            val counted =
              newState.countedForTheBranch(
                newState.readyBlocks.drop(state.readyBlocks.size),
                monotonicNow(),
                Some(peer.id)
              )
            fetchBlocks(
              if counted.following.exists(_.overTheCap) then branchGivenUp(counted, BranchFetchEnded.Why.OverTheCap)
              else counted
            )

      case ReceivedBodies(peer, bodies) if !state.isFetchingBodies =>
        log.warn(
          "Received late/duplicate block bodies ({} bodies) from peer {} (not fetching). Clearing state.",
          bodies.size,
          peer.id
        )
        // Don't blacklist - this could be a late response from a previous request
        // Just ensure we're not stuck by attempting to fetch if needed
        fetchBlocks(state)

      case retry: RetryBodiesRequest if state.isFetchingBodies =>
        val updatedTriedPeers = retry.failedPeerId.fold(retry.triedPeers)(retry.triedPeers + _)
        val newRetryCount = retry.retryCount + 1
        val clearedState = state.withBodiesFetchReceived
        if newRetryCount > syncConfig.maxBodyFetchRetries then
          log.warn(
            "Body fetch exceeded max retries ({}), clearing tried peers and resetting",
            syncConfig.maxBodyFetchRetries
          )
          // Reset tried peers — previously failed peers may have recovered after blacklist expiry
          fetchBodiesWithRetryState(clearedState, Set.empty, 0)
          processFetchCommands(clearedState.withNewBodiesFetch)
        else
          log.debug(
            "Retrying bodies request (tried: {}, retry: {}/{})",
            updatedTriedPeers.size,
            newRetryCount,
            syncConfig.maxBodyFetchRetries
          )
          fetchBodiesWithRetryState(clearedState, updatedTriedPeers, newRetryCount)
          processFetchCommands(clearedState.withNewBodiesFetch)

      case _: RetryBodiesRequest if !state.isFetchingBodies =>
        log.warn("Received late/duplicate RetryBodiesRequest (not fetching). Clearing state and retrying fetch.")
        fetchBlocks(state)

      case FetchStateNode(hash, replyTo, stateRoot, paths, networkHead, isByteCode) =>
        val head = if networkHead > 0 then networkHead else state.knownTop
        log.debug(
          "Fetching state node for hash {}, networkHead={}, isByteCode={}",
          ByteStringUtils.hash2string(hash),
          head,
          isByteCode
        )
        // Forward the latest header stateRoot we've seen as a fallback. SNAP peers prune to ~128
        // blocks; if the requested parent stateRoot is older than that, every peer returns empty
        // TrieNodes and StateNodeFetcher exhausts. The recent canonical root IS servable, and
        // the same nibble path usually still leads to the same content-addressed node.
        val fallbackRoot = state.recentCanonicalStateRoot.map(_.value).filter(r => !stateRoot.contains(r))
        stateNodeReplyTo = Some(replyTo)
        stateNodeFetcher ! StateNodeFetcher.FetchStateNode(
          hash,
          replyTo,
          stateRoot,
          paths,
          head,
          isByteCode,
          fallbackRoot
        )
        Behaviors.same

      // Bodies of blocks already on this node's chain, wanted by the importer (B-301). Fetched by a child of their own
      // and answered to the importer directly: they are no part of the blocks this fetcher queues, and a body that
      // arrived as ReceivedBodies outside a fetch of its own would be taken for one of the waiting headers'.
      case FetchAncestorBodies(headers, replyTo) =>
        ancestorBodiesFetcherSpawns += 1
        val child = context.spawn(
          AncestorBodiesFetcher(peersClient, syncConfig, headers, context.self),
          s"ancestor-bodies-fetcher-$ancestorBodiesFetcherSpawns"
        )
        context.watchWith(child, AncestorBodiesFetcherStopped(child))
        ancestorBodiesFetches += child -> (replyTo, headers)
        log.debug("Fetching the bodies of {} ancestor blocks", headers.size)
        Behaviors.same

      case AncestorBodiesFetched(child, requested, bodies) =>
        ancestorBodiesFetches.get(child).foreach((replyTo, _) => replyTo ! FetchedAncestorBodies(requested, bodies))
        ancestorBodiesFetches -= child
        context.stop(child)
        Behaviors.same

      case AncestorBodiesFetcherStopped(child) =>
        // Stopped before it reported, so it failed: the fetch is answered as one that found nothing.
        ancestorBodiesFetches.get(child).foreach { (replyTo, requested) =>
          log.error("The fetch of {} ancestor bodies stopped before it ended: it is answered as empty", requested.size)
          replyTo ! FetchedAncestorBodies(requested, Nil)
        }
        ancestorBodiesFetches -= child
        Behaviors.same

      case AdaptedMessageFromEventBus(NewBlockHashes(hashes), _) =>
        log.debug("Received NewBlockHashes numbers {}", hashes.map(_.number).mkString(", "))
        val newState = state.validateNewBlockHashes(hashes) match
          case Left(err) =>
            log.debug("NewBlockHashes validation failed: {}", err)
            state
          case Right(validHashes) =>
            log.debug(
              "Validated {} new block hashes. Setting possible new top to {}",
              validHashes.size,
              validHashes.lastOption.map(_.number)
            )
            state.withPossibleNewTopAt(validHashes.lastOption.map(_.number))
        supervisor ! ProgressProtocol.GotNewBlock(newState.knownTop)
        fetchBlocks(newState)

      case AdaptedMessageFromEventBus(msg: ETHPackets.BlockRangeUpdate, _) =>
        log.debug("Received BlockRangeUpdate earliest={} latest={}", msg.earliestBlock, msg.latestBlock)
        val newState = state.withPossibleNewTopAt(msg.latestBlock)
        supervisor ! ProgressProtocol.GotNewBlock(newState.knownTop)
        fetchBlocks(newState)

      case AdaptedMessageFromEventBus(ETHPackets.NewBlock(block, _), peerId) =>
        handleNewBlock(block, peerId, state)

      case BlockImportFailed(blockNr, reason) =>
        log.debug("Block import failed for block {}: {}", blockNr, reason)
        val (peerId, newState) = state.invalidateBlocksFrom(blockNr)
        dropped(state, newState)
        peerId.foreach { id =>
          log.debug("Blacklisting peer {} due to block import failure", id)
          peersClient ! BlacklistPeer(id, reason)
        }
        fetchBlocks(newState)

      case BlamePeer(peerId, reason) =>
        log.debug("Blacklisting peer {} as the importer asked: {}", peerId, reason.description)
        peersClient ! BlacklistPeer(peerId, reason)
        Behaviors.same

      case AdaptedMessageFromEventBus(ETHPackets.BlockHeaders(_, headers), _) =>
        headers.lastOption
          .map { bh =>
            log.debug("Candidate for new top at block {}, current known top {}", bh.number, state.knownTop)
            val newState = state.withPossibleNewTopAt(bh.number.value)
            fetchBlocks(newState)
          }
          .getOrElse(processFetchCommands(state))
      // keep fetcher state updated in case new mined block was imported
      case InternalLastBlockImport(blockNr) =>
        log.debug("New mined block {} imported from the inside", blockNr)
        val newState = state.withLastBlock(blockNr).withPossibleNewTopAt(blockNr)
        fetchBlocks(newState)

      // the consensus layer moved the head to a block this node has executed (B-589)
      case CanonicalHeadImported(blockNr, stateRoot) =>
        fetchBlocks(state.advancedToCanonicalHead(blockNr, stateRoot))

      // it moved it to one this node has not, on a branch that may leave the chain below where fetching stands (B-589)
      case CanonicalHeadNotExecuted(lowestToImport, from) =>
        fetchBlocks(state.backToUnexecutedBranch(lowestToImport, from, System.nanoTime().nanos))

      // the importer imported an announced block: it is the last block for good (B-139)
      case AnnouncedBlockImported(blockNr) =>
        processFetchCommands(state.handoverImported(blockNr))

      case ChildStopped("state-node-fetcher") =>
        // Left stopped, every later fetch went to dead letters, and the importer, which escalates on exhausted fetches
        // only (#1694), waited on a missing node for good. So it is spawned again, and the fetch it held is answered as
        // exhausted: it did fail, and a fetcher that dies on every fetch then ends in the importer's re-SNAP, as a hole
        // no peer serves does. Not escalated like the other children (below): a new pipeline would drop that exhaust
        // and fetch the node again from its first try, so one that dies on every fetch would never reach the re-SNAP
        // (forge, #1694, #1705).
        log.error(
          "BlockFetcher child actor 'state-node-fetcher' terminated unexpectedly: spawning it again, its fetch counted as exhausted"
        )
        stateNodeFetcher = spawnStateNodeFetcher()
        stateNodeReplyTo.foreach(_ ! FetchedStateNode(Nil))
        stateNodeReplyTo = None
        Behaviors.same

      case ChildStopped(name) =>
        // A stopped headers or bodies fetcher took its request with it, and the request stayed counted in flight: with
        // one header slot nothing was dispatched again and fetching stalled for good, a warning its only trace (#1705).
        // This fetcher stops too, and RegularSync, which watches it, replaces the whole pipeline from the best block.
        log.error(
          "BlockFetcher child actor '{}' terminated unexpectedly: stopping, so regular sync starts a new pipeline",
          name
        )
        Behaviors.stopped

      case msg =>
        log.debug("Block fetcher received unhandled message {}", msg)
        Behaviors.unhandled
    }

  private def handleNewBlock(block: Block, peerId: PeerId, state: BlockFetcherState): Behavior[FetchCommand] =
    log.debug("Received NewBlock {} from peer {}", block.idTag, peerId)
    val newBlockNr = block.number.value
    val nextExpectedBlock = state.lastBlock + 1

    log.debug(
      "NewBlock analysis: block number {}, next expected {}, is on top: {}",
      newBlockNr,
      nextExpectedBlock,
      state.isOnTop
    )

    // The block before it was handed over and is not known imported (B-139): the importer may have dropped it, and this
    // one would read there as an orphan, costing a rewind. It is fetched with its parent instead.
    if state.unconfirmedHandover.isDefined && newBlockNr == nextExpectedBlock then
      log.debug("Block {} follows a handed-over block not confirmed imported: fetching both", newBlockNr)
      handleFutureBlock(block, state.withoutUnconfirmedHandover)
    else if state.hasEmptyBuffer && newBlockNr == nextExpectedBlock then
      log.debug("Passing block {} directly to importer (buffer empty and sequential)", newBlockNr)
      val newState = state
        .withPeerForBlocks(peerId, Seq(newBlockNr))
        .handedOver(newBlockNr)
      state.importer ! ImportNewBlock(block, peerId)
      supervisor ! ProgressProtocol.GotNewBlock(newState.knownTop, announcedParentAtTop(block, newState))
      processFetchCommands(newState)
    else
      log.debug(
        "Handling block {} as future block (on top: {}, expected: {}, received: {})",
        block.idTag,
        state.isOnTop,
        nextExpectedBlock,
        newBlockNr
      )
      handleFutureBlock(block, state)

  private def handleFutureBlock(block: Block, state: BlockFetcherState): Behavior[FetchCommand] =
    log.debug("Ignoring received block {} as it doesn't match local state or fetch side is not on top", block.idTag)
    log.debug(
      "Block number: {}, last block: {}, known top: {}, is on top: {}",
      block.number,
      state.lastBlock,
      state.knownTop,
      state.isOnTop
    )
    val newState = state.withPossibleNewTopAt(block.number.value)
    supervisor ! ProgressProtocol.GotNewBlock(newState.knownTop, announcedParentAtTop(block, newState))
    fetchBlocks(newState)

  /** The parent hash of the announced `block` when it is the known top: regular sync's status asks whether the top is
    * built on its head (B-682). None when the top is another block, of which only the number is known.
    */
  private def announcedParentAtTop(
      block: Block,
      state: BlockFetcherState
  ): Option[com.chipprbots.ethereum.domain.BlockHash] =
    Option.when(state.knownTop == block.number.value)(block.header.parentHash)

  private def handlePickedBlocks(
      state: BlockFetcherState,
      replyTo: ActorRef[FetchResponse]
  )(pickResult: Option[(NonEmptyList[Block], BlockFetcherState)]): BlockFetcherState =
    pickResult
      .tap { case (blocks, _) =>
        replyTo ! PickedBlocks(blocks)
        if followedFor.exists((tip, _) => blocks.last.hash == tip) then
          followedFor = None
          RegularSyncMetrics.incrementDeepBranchFetches("Picked")
      }
      .fold(state)(_._2)

  // B-1050: the ready blocks an invalidation took out of the queue, told to `onBlocksDropped`
  private def dropped(before: BlockFetcherState, after: BlockFetcherState): Unit =
    val kept = after.readyBlocks.iterator.map(_.hash).toSet
    val gone = before.readyBlocks.filterNot(b => kept.contains(b.hash))
    if gone.nonEmpty then onBlocksDropped(gone)

  private def invalidating(state: BlockFetcherState)(f: BlockFetcherState => BlockFetcherState): BlockFetcherState =
    val after = f(state)
    dropped(state, after)
    after

  private def fetchBlocks(state: BlockFetcherState): Behavior[FetchCommand] =
    // whatever cleared the queues ended the fetch of a deep branch with them, and the importer waits for it (T362)
    if state.following.isEmpty then
      followedFor.foreach { (tip, replyTo) =>
        replyTo ! BranchFetchEnded(tip, BranchFetchEnded.Why.Dropped)
        RegularSyncMetrics.incrementDeepBranchFetches(BranchFetchEnded.Why.Dropped.toString)
      }
      followedFor = None
    RegularSyncMetrics.setDeepBranch(
      state.following.fold(0L)(_.bytes),
      state.following.fold(0)(branch => branch.blocks - branch.arrived)
    )
    log.debug(
      "[RegularSync] state=ready:{} waiting:{} inFlight:{} toIgnore:{} fetchingBodies:{} nextDispatch:{}",
      state.readyBlocks.size,
      state.waitingHeaders.size,
      state.inFlightHeaders,
      state.headersToIgnore,
      state.isFetchingBodies,
      state.nextDispatchBlock
    )
    // Fill all available concurrent header slots, then dispatch bodies once.
    var s = state |> tryFetchBodies
    val slotsAvailable = MaxConcurrentHeaderSlots - s.inFlightHeaders
    var dispatched = 0
    while dispatched < slotsAvailable do
      val before = s
      s = s |> tryFetchHeaders
      if s eq before then dispatched = slotsAvailable // no progress — stop trying
      else dispatched += 1
    processFetchCommands(s)

  private def tryFetchHeaders(fetcherState: BlockFetcherState): BlockFetcherState =
    Some(fetcherState)
      // what is fetched of a deep branch is what the importer validated, and nothing above it (T362)
      .filter(_.following.isEmpty)
      .filter { state =>
        val canDispatch = state.canDispatchHeaders
        if !canDispatch then
          log.debug(
            "Skipping header fetch: inFlight={} toIgnore={} maxSlots={}",
            state.inFlightHeaders,
            state.headersToIgnore,
            MaxConcurrentHeaderSlots
          )
        canDispatch
      }
      .filter { state =>
        val notAtTop = state.nextDispatchBlock <= state.knownTop
        if !notAtTop then
          log.debug(
            "Skipping header fetch: dispatch window at top (nextDispatch: {}, known top: {})",
            state.nextDispatchBlock,
            state.knownTop
          )
        notAtTop
      }
      .filter { state =>
        val backpressure = state.hasImporterBackpressure(syncConfig.maxReadyBlocksQueueSize)
        if backpressure then
          log.debug(
            "[RegularSync] import backpressure: readyBlocks={} >= threshold={}, pausing header fetch",
            state.readyBlocks.size,
            syncConfig.maxReadyBlocksQueueSize
          )
        !backpressure
      }
      .filter { state =>
        val headersQueueFull = state.hasEnoughWaitingHeaders(syncConfig.maxFetcherQueueSize)
        if headersQueueFull then
          log.debug(
            "Skipping header fetch: waiting headers queue at depth {} (max: {})",
            state.waitingHeaders.size,
            syncConfig.maxFetcherQueueSize
          )
        !headersQueueFull
      }
      .tap(fetchHeaders)
      .map(s => s.withNewHeadersFetch(syncConfig.blockHeadersPerRequest))
      .getOrElse(fetcherState)

  private def fetchHeaders(state: BlockFetcherState): Unit =
    val blockNr = state.nextDispatchBlock
    val amount = syncConfig.blockHeadersPerRequest
    log.debug(
      "Initiating header fetch: block number {} for {} headers (inFlight: {}, known top: {})",
      blockNr,
      amount,
      state.inFlightHeaders,
      state.knownTop
    )
    headersFetcher ! HeadersFetcher.FetchHeadersByNumber(blockNr, amount)

  private def tryFetchBodies(fetcherState: BlockFetcherState): BlockFetcherState =
    Some(fetcherState)
      .filter { state =>
        val canFetch = !state.isFetchingBodies
        if !canFetch then log.debug("Skipping body fetch: already fetching bodies")
        canFetch
      }
      .filter { state =>
        val hasHeaders = state.waitingHeaders.nonEmpty
        if !hasHeaders then log.debug("Skipping body fetch: no waiting headers")
        else log.debug("Ready to fetch bodies for {} waiting headers", state.waitingHeaders.size)
        hasHeaders
      }
      .tap(fetchBodies)
      .map(_.withNewBodiesFetch)
      .getOrElse(fetcherState)

  private def fetchBodies(state: BlockFetcherState): Unit =
    fetchBodiesWithRetryState(state, triedPeers = Set.empty, retryCount = 0)

  private def fetchBodiesWithRetryState(
      state: BlockFetcherState,
      triedPeers: Set[PeerId],
      retryCount: Int
  ): Unit =
    val hashes = state.takeHashes(syncConfig.blockBodiesPerRequest)
    log.debug(
      "Initiating body fetch: {} hashes (max per request: {}, total waiting: {}, tried peers: {}, retry: {})",
      hashes.size,
      syncConfig.blockBodiesPerRequest,
      state.waitingHeaders.size,
      triedPeers.size,
      retryCount
    )
    log.debug(
      "First hash: {}, Last hash: {}",
      hashes.headOption.map(ByteStringUtils.hash2string),
      hashes.lastOption.map(ByteStringUtils.hash2string)
    )
    // the waiting headers are consecutive blocks: the first hash is the block of the first waiting header
    val firstBlock = state.waitingHeaders.headOption.map(_.number.value)
    bodiesFetcher ! BodiesFetcher.FetchBodies(hashes, triedPeers, retryCount, firstBlock)

object BlockFetcher:

  /** Number of consecutive header-rejection peers required before we conclude the queue state is stale and trigger an
    * InvalidateBlocksFrom rewind (Bug 31 recovery). With 3, we avoid churning on a single buggy peer but still catch
    * every "all peers reject" scenario well before the 60s blacklist cooldown completes on the first peer.
    */
  val HeaderRejectionRewindThreshold: Int = 3

  /** How far back from `lastBlock` to rewind when stale-tip recovery fires. One batch of headers is enough to land us
    * at a block that ALL peers still have cached, even in the presence of short reorgs.
    */
  val HeaderRejectionRewindBlocks: Int = 128

  def apply(
      peersClient: ActorRef[PeersClient.Command],
      peerEventBus: ActorRef[PeerEventBusCommand],
      supervisor: ActorRef[RegularSync.ProgressProtocol],
      syncConfig: SyncConfig,
      blockValidator: BlockValidator,
      onFullHeaderBatch: () => Unit = () => (),
      onBlocksReady: Seq[Block] => Unit = _ => (),
      onBlocksDropped: Seq[Block] => Unit = _ => ()
  ): Behavior[FetchCommand] =
    Behaviors.setup(context =>
      Behaviors.withTimers(timers =>
        new BlockFetcher(
          peersClient,
          peerEventBus,
          supervisor,
          syncConfig,
          blockValidator,
          context,
          timers,
          onFullHeaderBatch,
          onBlocksReady,
          onBlocksDropped
        )
      )
    )

  sealed trait FetchCommand
  final case class ChildStopped(name: String) extends FetchCommand
  final case class Start(importer: ActorRef[BlockImporter.Command], fromBlock: BigInt) extends FetchCommand
  final case class FetchStateNode(
      hash: ByteString,
      replyTo: ActorRef[FetchResponse],
      stateRoot: Option[ByteString] = None,
      paths: Option[Seq[Seq[ByteString]]] = None,
      networkHead: BigInt = BigInt(0),
      // True when `hash` is a contract codeHash and the recovery should use SNAP GetByteCodes.
      // False (default) means it's a trie-node hash and should use GetTrieNodes, which needs its position (`paths`).
      isByteCode: Boolean = false
  ) extends FetchCommand
  case object RetryFetchStateNode extends FetchCommand
  final case class PickBlocks(amount: Int, replyTo: ActorRef[FetchResponse]) extends FetchCommand
  final case class StrictPickBlocks(from: BigInt, atLEastWith: BigInt, replyTo: ActorRef[FetchResponse])
      extends FetchCommand

  /** Fetch the bodies of exactly these headers, consecutive and validated by the asker, for a [[StrictPickBlocks]] of
    * them all: a branch longer than is otherwise held ready (T362). At most `maxBytes` of its blocks, and one answer of
    * a peer more, wait in memory. Where it ends without that pick, `replyTo` is told, once.
    */
  final case class FetchBranch(headers: NonEmptyList[BlockHeader], maxBytes: Long, replyTo: ActorRef[FetchResponse])
      extends FetchCommand
  case object PrintStatus extends FetchCommand
  final case class InvalidateBlocksFrom(fromBlock: BigInt, reason: String, toBlacklist: Option[BigInt])
      extends FetchCommand

  object InvalidateBlocksFrom:

    def apply(from: BigInt, reason: String, shouldBlacklist: Boolean = true): InvalidateBlocksFrom =
      new InvalidateBlocksFrom(from, reason, if shouldBlacklist then Some(from) else None)

    def apply(from: BigInt, reason: String, toBlacklist: Option[BigInt]): InvalidateBlocksFrom =
      new InvalidateBlocksFrom(from, reason, toBlacklist)
  final case class BlockImportFailed(blockNr: BigInt, reason: BlacklistReason) extends FetchCommand

  /** Blame `peerId` itself, not whoever the fetcher recorded for a block number (B-140): handed to the peers client,
    * whose peer list exempts maintained (static and trusted) peers as it does for every other blacklisting.
    */
  final case class BlamePeer(peerId: PeerId, reason: BlacklistReason) extends FetchCommand

  /** The consensus layer named this node's own executed block `blockNr`, of state `stateRoot`, as the head (B-589). */
  final case class CanonicalHeadImported(blockNr: BigInt, stateRoot: TrieRoot) extends FetchCommand

  /** The consensus layer named a head this node has not executed; `lowestToImport` is the number of the lowest block to
    * import to reach it, and `from` the one to fetch from, on this node's own chain where the branch is not longer than
    * an import batch (B-589).
    */
  final case class CanonicalHeadNotExecuted(lowestToImport: BigInt, from: BigInt) extends FetchCommand

  final case class InternalLastBlockImport(blockNr: BigInt) extends FetchCommand

  /** The importer imported announced block `blockNr`, passed on by RegularSync (B-139). */
  final case class AnnouncedBlockImported(blockNr: BigInt) extends FetchCommand
  final case class RetryBodiesRequest(
      failedPeerId: Option[PeerId] = None,
      triedPeers: Set[PeerId] = Set.empty,
      retryCount: Int = 0
  ) extends FetchCommand
  case object RetryHeadersRequest extends FetchCommand
  // 500ms stall-recovery heartbeat — re-evaluates dispatch slots in case a state
  // transition (BRU, invalidation, peer change) happened without a reactive trigger.
  case object TickFetch extends FetchCommand
  final case class AdaptedMessageFromEventBus(message: Message, peerId: PeerId) extends FetchCommand
  final case class ReceivedHeaders(peer: Peer, headers: Seq[BlockHeader]) extends FetchCommand
  final case class ReceivedBodies(peer: Peer, bodies: Seq[BlockBody]) extends FetchCommand

  /** Fetch the bodies of these blocks, whose headers this node stores (B-301): answered with one
    * [[FetchedAncestorBodies]], holding only the bodies that are the ones their headers commit to.
    */
  final case class FetchAncestorBodies(headers: Seq[BlockHeader], replyTo: ActorRef[FetchResponse]) extends FetchCommand
  final private[regular] case class AncestorBodiesFetched(
      child: ActorRef[AncestorBodiesFetcher.Command],
      requested: Seq[BlockHeader],
      bodies: Seq[(BlockHeader, BlockBody)]
  ) extends FetchCommand
  final private[regular] case class AncestorBodiesFetcherStopped(child: ActorRef[AncestorBodiesFetcher.Command])
      extends FetchCommand

  sealed trait FetchResponse
  final case class PickedBlocks(blocks: NonEmptyList[Block]) extends FetchResponse
  sealed case class FetchedStateNode(nodes: Seq[ByteString]) extends FetchResponse

  /** The fetch of the node or code of hash `wanted` ended with nothing. A [[FetchedStateNode]] with no node, equal to
    * one and matched like one, that says which fetch it ends: by the time it is read another may have taken its place.
    */
  final class NoStateNode(val wanted: ByteString) extends FetchedStateNode(Nil)

  /** A [[FetchBranch]] of the branch with this tip ended without its blocks being picked. */
  final case class BranchFetchEnded(tip: BlockHash, why: BranchFetchEnded.Why) extends FetchResponse
  object BranchFetchEnded:
    enum Why:
      /** Its blocks take more than the bytes allowed. */
      case OverTheCap

      /** No peer served its bodies in time. */
      case Stalled

      /** The queues were cleared for something else. */
      case Dropped

  /** The answer to a [[FetchAncestorBodies]]: the headers it asked for, and the bodies found that match their headers,
    * each with its header. Empty when no peer served any.
    */
  final case class FetchedAncestorBodies(requested: Seq[BlockHeader], bodies: Seq[(BlockHeader, BlockBody)])
      extends FetchResponse
