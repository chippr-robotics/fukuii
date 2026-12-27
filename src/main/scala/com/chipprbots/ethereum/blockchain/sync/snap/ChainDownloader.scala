package com.chipprbots.ethereum.blockchain.sync.snap

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.annotation.tailrec
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason.*
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.LackingTracker
import com.chipprbots.ethereum.blockchain.sync.PeerListHelper
import com.chipprbots.ethereum.blockchain.sync.PeerListSupportNg.PeerWithInfo
import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler
import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler.RequestFailed
import com.chipprbots.ethereum.blockchain.sync.PeerRequestHandler.ResponseReceived
import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator.BlockReceiptsHashError
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.AncestorWindow
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.PeerDisconnected
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockBodies.GetBlockBodiesEnc
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders.GetBlockHeadersEnc
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetReceipts.GetReceiptsEnc
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetReceipts70.GetReceipts70Enc
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** Downloads block headers, bodies, and receipts from genesis to a target block in parallel with SNAP state sync.
  *
  * This follows the Geth/Nethermind pattern of overlapping chain download with state download. Chain data (headers,
  * bodies, receipts) is canonical and valid regardless of which pivot block is used for state sync. By downloading
  * chain data during SNAP sync, the node is ready for regular sync immediately after state download completes.
  *
  * Uses a simple pipeline: headers first, then bodies and receipts for downloaded headers. Each peer gets at most one
  * outstanding request to avoid contention with SNAP state sync (which has higher priority).
  *
  * Pekko Typed migration (Group S6): the Classic `context.become` state machine becomes named `Behavior` factories
  * (`idle` / `downloading`). Peer-list responsibilities move to the composed [[PeerListHelper]] (replacing the
  * self-typed `PeerListSupportNg` trait); the periodic `GetHandshakedPeers` poll is owned here via
  * `Behaviors.withTimers`. The dispatch tick that was a `scheduler.scheduleWithFixedDelay(self, Dispatch)` is now a
  * Typed timer keyed `DispatchKey`.
  *
  * The behavior type is `Behavior[Command]` with a sealed ADT. `PeerRequestHandler` (already Typed[Cmd]) sends
  * `ResponseReceived` / `RequestFailed` replies to `prhResultAdapter`; the adapter wraps them into `PeerResult` before
  * delivery. `PeerDisconnected` events arrive via `peerDisconnectedAdapter` wrapped as `PeerGone`. `HandshakedPeers`
  * from `NetworkPeerManagerActor` arrive via `handshakedPeersAdapter` wrapped as `HandshakedPeersMsg`. Because replies
  * no longer arrive via `sender()`, the body/receipt in-flight maps are keyed by `PeerId` (carried on every response)
  * instead of the handler `ActorRef`.
  */
class ChainDownloader private (
    context: ActorContext[ChainDownloader.Command],
    timers: TimerScheduler[ChainDownloader.Command],
    blockchainReader: BlockchainReader,
    blockchainWriter: BlockchainWriter,
    appStateStorage: AppStateStorage,
    networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command],
    peerEventBus: TypedActorRef[PeerEventBusActor.Command],
    blacklist: Blacklist,
    syncConfig: SyncConfig,
    peerListHelper: PeerListHelper,
    initialMaxConcurrentRequests: Int,
    requestTimeout: FiniteDuration,
    snapServerPeerNodeIds: Set[ByteString],
    replyTo: TypedActorRef[ChainDownloader.Done.type],
    cursorScanCap: Long,
    deferBodiesAndReceipts: Boolean,
    emptyHeaderBackoff: Option[FiniteDuration],
    nowMs: () => Long,
    headerChainCheck: HeaderChainCheck,
    sharedBlacklist: Option[Blacklist],
    lackingBackoff: FiniteDuration
):

  import ChainDownloader.*

  require(cursorScanCap >= 1, s"cursorScanCap must be at least 1, was $cursorScanCap")

  // How many header ranges are outstanding at once (in flight, or answered and waiting for the ranges below them),
  // within `maxConcurrentRequests`, and how long the range right above the cursor waits before it is asked of one more
  // peer (B-522). From the sync configuration, which this downloader's request size comes from too.
  private val headerWindow: Int = syncConfig.chainDownloadHeaderWindow.max(1)
  private val headerHedgeDelay: FiniteDuration = syncConfig.chainDownloadHeaderHedgeDelay

  // Hash of the stored header at `bestHeaderNumber`: the parent the next response must extend, read by hash so that
  // another writer of the number→hash index cannot change it. Settled by `establishTip` on every (re)start, then
  // advanced with each stored response (and persisted with the cursor as `BackfillBestHeaderHash`).
  private var tipHash: Option[ByteString] = None

  // Peers passed over for the hashes they answered empty for, for `lackingBackoff` (B-552, spec 018 C9a). A peer that
  // has pruned old history answers empty for it, honestly: it is passed over for those blocks and asked for others,
  // where the blacklist lost it for everything. The entry lapses, so a peer that was only behind is asked again.
  private val lacking: LackingTracker = new LackingTracker(nowMs, lackingBackoff)

  // The range a peer advertised when each outstanding body / receipt request was sent to it (None: it advertised none,
  // as an eth/68 peer does). Compared with the range it advertises when it answers empty: a range that moved since is
  // no fault of the peer's (B-552).
  private var bodyRangeSent: Map[PeerId, Option[(BigInt, BigInt)]] = Map.empty
  private var receiptRangeSent: Map[PeerId, Option[(BigInt, BigInt)]] = Map.empty

  // Block number of a queued hash, for the check against a peer's range (the queues hold hashes). The header is stored
  // before its hash is queued.
  private var heightByHash: Map[ByteString, BigInt] = Map.empty

  // Empty replies from a peer that sent a range, waiting for a live read of its range (see handleEmptyReply).
  private var pendingEmptyReplies: Vector[PendingEmptyReply] = Vector.empty

  // Peer-list replies still to come: the initial ask (made when the actor is spawned) and each ask since.
  private var peerListRepliesDue: Int = 1

  // When the no-peer-holds-the-block warning was last checked (rate-limited like the all-blacklisted one).
  private var lastNoCoverCheckMs: Option[Long] = None

  // When the all-peers-blacklisted warning was last logged (rate-limited: the dispatch tick runs every 200 ms - 2 s).
  private var lastAllBlacklistedWarnMs: Long = 0L

  private val prhResultAdapter: TypedActorRef[PeerRequestHandler.Result] =
    context.messageAdapter[PeerRequestHandler.Result](PeerResult(_))

  private val handshakedPeersAdapter: TypedActorRef[NetworkPeerManagerActor.HandshakedPeers] =
    context.messageAdapter[NetworkPeerManagerActor.HandshakedPeers](hp => HandshakedPeersMsg(hp.peers))

  private def log = context.log

  private var targetBlock: BigInt = 0
  private var bestHeaderNumber: BigInt = 0
  private var paused = false

  // SNAP state-sync IO contention fix: while true, headers are downloaded as usual but NO body or receipt is queued or
  // fetched (bodies/receipts are the column-family "b" write pressure). `ReleaseBodiesAndReceipts` clears it once SNAP
  // state is finalised and rebuilds the queues from the stored headers. Never completes while true.
  private var bodiesReceiptsDeferred: Boolean = deferBodiesAndReceipts

  // Lazy body/receipt queue fill after ReleaseBodiesAndReceipts (see refillQueuesWindow): headers `scanPos+1..scanLimit`
  // have not yet been checked for a missing body/receipt. Both are 0 outside that mode (nothing left to scan).
  private var scanPos: BigInt = 0
  private var scanLimit: BigInt = 0

  // Queues of block hashes needing bodies/receipts
  private var bodiesQueue: Vector[ByteString] = Vector.empty
  // The bodies last asked for ahead of the rest (FetchBodies, and the window at a release): the scan passes over them,
  // so none is queued twice. A handful.
  private var askedAhead: Set[ByteString] = Set.empty
  private var receiptsQueue: Vector[ByteString] = Vector.empty

  // Track in-flight requests to limit concurrency. Body/receipt maps are keyed by PeerId (carried on
  // every PeerRequestHandler reply) because the Classic handler now replies to `context.parent` (= this
  // Typed actor) rather than as its own `sender()`. Each peer has at most one outstanding request per
  // category, so PeerId is a unique correlation key.
  // A header request records the range it asked for: several ranges are in flight at once (B-522), and a response is
  // matched to the range its peer was asked for.
  private var headerRequestPeers: Map[PeerId, HeaderRange] = Map.empty

  // Header responses that begin above the block after the cursor, by their first block number, each with the peer that
  // served it (B-522). Nothing in here has been checked or stored: a response is validated against its stored parent
  // when the cursor reaches it, in `storeHeaderRun`, and its peer answers for it then. At most `headerWindow` ranges
  // are outstanding (in flight or held here), so at most that many responses are held.
  private var headerBuffer: SortedMap[BigInt, BufferedHeaders] = SortedMap.empty

  // Raised whenever the cursor is moved other than by a stored response (a restart, a rewind, a repair): a response to
  // a request sent before that is not held, since the chain it was asked to extend may no longer be the one stored.
  private var headerEpoch: Long = 0L

  // A peer that answered with nothing for a range ahead of the cursor has shown only that it lacks that range (a peer
  // that is itself syncing, say): it is not asked for a range starting at or above that block until the entry lapses
  // (as `emptyHeaderPeers` entries do), and is asked for lower ranges as before.
  private var headerCeiling: Map[PeerId, (BigInt, Long)] = Map.empty

  // When the range right above the cursor was first asked for since the cursor last moved. The second request for it
  // is timed from here and not from its latest request: a peer that answers quickly with nothing usable is asked
  // again at once, and would otherwise keep that range young for ever.
  private var headFirstAskedMs: Option[Long] = None

  // Peers that served another chain at the height of the branch the sync is bound to (B-307), until when: not asked
  // for headers, bodies or receipts, and nothing they answer in that time is stored or held. Apart from
  // `emptyHeaderPeers`, which a later answer with headers clears: with several ranges in flight such a peer may have
  // another answer on its way when it is refused.
  private var offBranchPeers: Map[PeerId, Long] = Map.empty

  // The networks (`HeaderForkSearch.networkOf`) of peers that served headers found wrong (B-1231), until when: node
  // identities cost nothing, so a peer passed over by its identity alone could come back under another.
  private var offBranchNetworks: Map[String, Long] = Map.empty

  private def networkOffBranch(peerId: PeerId): Boolean =
    offBranchNetworks.nonEmpty && {
      offBranchNetworks = offBranchNetworks.filter(_._2 > nowMs())
      def passedOver(p: PeerWithInfo): Boolean = offBranchNetworks.contains(HeaderForkSearch.networkOf(p.peer))
      // not when every peer left is of such a network: somebody has to be asked
      peersToDownloadFrom.get(peerId).exists(passedOver) && !peersToDownloadFrom.valuesIterator.forall(passedOver)
    }

  private def offBranch(peerId: PeerId): Boolean =
    offBranchPeers.get(peerId) match
      case _ if networkOffBranch(peerId)              => true
      case Some(expiresAtMs) if expiresAtMs > nowMs() => true
      case Some(_) =>
        offBranchPeers -= peerId
        false
      case None => false

  // Peers whose headers do not follow the tip, on a chain chosen by weight: each one's chain is compared with the
  // stored one (B-1166, `HeaderForkProbe`), and the peer is asked for nothing else meanwhile. One probe for each peer,
  // the one asked longest ago first, so that a peer that answers slowly, or lies, holds up only itself.
  private var forkProbes: Vector[HeaderForkProbe] = Vector.empty

  private def probeOf(peerId: PeerId): Option[HeaderForkProbe] = forkProbes.find(_.peer.id == peerId)

  private def endProbe(peerId: PeerId): Unit = forkProbes = forkProbes.filterNot(_.peer.id == peerId)

  /** `probe` as its peer's, in the place the peer has in the order. */
  private def updateProbe(probe: HeaderForkProbe): Unit =
    forkProbes = forkProbes.map(p => if p.peer.id == probe.peer.id then probe else p)

  // The proof of work the last branch adopted was judged by, every seal of it checked. It may reach above the target,
  // where nothing is stored: the next branch has to beat this, or two forks could take turns.
  private var adoptedWeight: Option[ChainWeight] = None

  // The search for where the stored chain leaves the one most peers hold (B-1231, `HeaderForkSearch`), on a chain whose
  // pivot the consensus layer chose; the peers whose headers did not follow the tip meanwhile; and the rewind to
  // genesis that waits for the outcome, if finalisation asked for one.
  private var forkSearch: Option[HeaderForkSearch] = None
  private var forkRoundStartMs: Long = 0L
  private var dissenters: Vector[Peer] = Vector.empty
  private var pendingRewind: Option[PendingRewind] = None
  // When the search for it begins again, after one that too few peers answered.
  private var searchAgainMs: Long = 0L
  private var noPeersSaidMs: Long = 0L

  // How many rewinds to genesis have been held for a search: after `MaxRewindSearches` they go to genesis at once.
  private var rewindSearches: Int = 0

  // The last responses stored, with the peers that served them: the one that served the first header a search finds
  // wrong is not asked again for a while. Only kept where a search may run.
  private var servedRanges: Vector[(BigInt, BigInt, Peer)] = Vector.empty

  // When a peer of each network was last asked for headers that extend the chain, as a count of such requests. Kept
  // when the peer leaves.
  private var headersAsked: Long = 0L
  private var lastAskedForHeaders: Map[String, Long] = Map.empty
  // The same for each peer connected, for the order within a network.
  private var lastAskedPeers: Map[PeerId, Long] = Map.empty

  private def noteAsked(peer: Peer): Unit =
    if headerChainCheck.trustsPinnedPivot then
      headersAsked += 1
      if lastAskedForHeaders.size >= AskedNetworksCap then lastAskedForHeaders = Map.empty
      lastAskedForHeaders += HeaderForkSearch.networkOf(peer) -> headersAsked
      lastAskedPeers += peer.id -> headersAsked

  /** `peers` in the order they are asked for headers. Where headers carry no seal, the one whose network was asked
    * longest ago comes first: were the order fixed, the same few peers could serve every range, and no other would show
    * that their chain is another. One not seen before stands behind those that wait: connecting anew does not bring a
    * peer forward.
    */
  private def inHeaderOrder(peers: List[Peer]): List[Peer] =
    if !headerChainCheck.trustsPinnedPivot then peers
    else
      val withNetwork = peers.map(p => p -> HeaderForkSearch.networkOf(p))
      withNetwork.foreach((_, n) => if !lastAskedForHeaders.contains(n) then lastAskedForHeaders += n -> headersAsked)
      withNetwork.sortBy((p, n) => (lastAskedForHeaders(n), lastAskedPeers.getOrElse(p.id, 0L))).map(_._1)

  /** The requests in flight that count against the budget: all but votes. */
  private def requestsInFlight: Int =
    headerRequestPeers.valuesIterator.count(_.use != HeaderUse.Vote) + bodyRequestPeers.size + receiptRequestPeers.size

  // SNAP finalisation has asked whether the header at the target is on the heaviest chain (`CheckTarget`).
  private var targetCheck: Option[TargetCheck] = None

  /** The header ranges in flight, without those of a fork probe, which are not of the chain being extended. */
  private def headerRangesInFlight: Iterator[HeaderRange] =
    headerRequestPeers.valuesIterator.filter(r => r.epoch == headerEpoch && r.use == HeaderUse.Extend)

  private def resetHeaderWindow(): Unit =
    forkProbes = Vector.empty
    forkSearch = None
    dissenters = Vector.empty
    pendingRewind = None
    servedRanges = Vector.empty
    headerBuffer = SortedMap.empty
    headerEpoch += 1
    headFirstAskedMs = None

  /** Drop what is held from `peerId`: a peer refused or rejected for one response does not answer for the others it
    * sent before that (their ranges are asked for again).
    */
  private def dropHeldFrom(peerId: PeerId): Unit =
    headerBuffer = headerBuffer.filterNot { case (_, held) => held.peer.id == peerId }

  /** Whether `peerId` may be asked for the headers from `start`: false while it is known to lack them. */
  private def servesHeadersFrom(peerId: PeerId, start: BigInt): Boolean =
    headerCeiling.get(peerId) match
      case Some((ceiling, expiresAtMs)) if expiresAtMs > nowMs() => start < ceiling
      case Some(_) =>
        headerCeiling -= peerId
        true
      case None => true
  private var bodyRequestPeers: Map[PeerId, (Peer, Seq[ByteString])] = Map.empty
  private var receiptRequestPeers: Map[PeerId, (Peer, Seq[ByteString])] = Map.empty

  // go-ethereum behavioural backoff: peers that returned empty headers are excluded from
  // header dispatch (capacity-to-zero equivalent). They are left out of body and receipt requests too, as is a peer on
  // another chain than the branch the pivot is to be on (B-307 c2, `offBranchPeers`): an empty bodies or receipts reply
  // blacklists its
  // peer, and a peer that has not the headers has not their bodies or receipts either (B-310, forge). SNAP unaffected.
  // With `emptyHeaderBackoff` set (deferred-backfill mode) an entry expires after that period: an excluded peer is never
  // asked again, so nothing else would clear it, and one transient empty reply would otherwise exclude the peer for
  // good (stalling the header download on a small peer set). Unset keeps the original permanent exclusion.
  private var emptyHeaderPeers: Map[PeerId, Long] = Map.empty

  /** After an escalation for a branch the sync's pivot is to be on that branch (B-307 c2): a response that holds
    * another block at the branch's height is not stored, and its peer is not asked for headers for
    * [[ChainDownloader.OffBranchHeaderBackoff]]. The peer is not blacklisted: it follows another chain, honestly.
    */
  private def offTheRequiredBranch(peer: Peer, usable: IndexedSeq[BlockHeader]): Boolean =
    PivotAnchor.branchGate(appStateStorage, usable, nowMs()) match
      case PivotAnchor.BranchGate.Pass => false
      case PivotAnchor.BranchGate.Expired(why) =>
        log.error(PivotAnchor.requirementDroppedText(why))
        false
      case PivotAnchor.BranchGate.Refuse(required, found) =>
        log.warn(
          s"${PivotAnchor.PivotOnBranchTag} Chain download: peer ${peer.id} serves ${found.hashAsHexString} at block " +
            s"${required.number}, and the branch this node gave its state up for has another block there: nothing of " +
            s"its response is stored, and it is not asked for headers for ${ChainDownloader.OffBranchHeaderBackoff}"
        )
        offBranchPeers += peer.id -> (nowMs() + ChainDownloader.OffBranchHeaderBackoff.toMillis)
        dropHeldFrom(peer.id)
        true

  private def headerExcluded(peerId: PeerId): Boolean =
    val answeredEmpty = emptyHeaderPeers.get(peerId) match
      case Some(expiresAtMs) if expiresAtMs > nowMs() => true
      case Some(_) =>
        emptyHeaderPeers -= peerId
        false
      case None => false
    // A peer that lacks the range ahead lacks the block after the cursor once the cursor has reached that range.
    answeredEmpty || offBranch(peerId) || probeOf(peerId).isDefined ||
    !servesHeadersFrom(peerId, bestHeaderNumber + 1)

  // ETH70 partial receipt tracking: hash → next resume index (receipts already received)
  private var partialReceiptState: Map[ByteString, Long] = Map.empty
  // ETH70 partial receipt buffer: hash → receipts accumulated so far
  private var partialReceiptBuffer: Map[ByteString, Seq[Receipt]] = Map.empty

  // Stats
  private var headersDownloaded: BigInt = 0
  private var bodiesDownloaded: BigInt = 0
  private var receiptsDownloaded: BigInt = 0
  private var lastLogTime: Long = 0

  // Concurrency — starts conservative during SNAP state sync, boosted after state completes
  private var maxConcurrentRequests: Int = initialMaxConcurrentRequests

  private def peersToDownloadFrom: Map[PeerId, PeerWithInfo] = peerListHelper.peersToDownloadFrom

  /** Shared peer-list / scan handling for every state. Returns `Some(next)` if the message was handled. */
  private def handleCommon(message: Command): Option[Behavior[Command]] = message match
    case ScanPeers =>
      askForPeerList()
      Some(Behaviors.same)
    case HandshakedPeersMsg(peers) =>
      peerListHelper.handleHandshakedPeers(peers)
      peerListRepliesDue = (peerListRepliesDue - 1).max(0)
      resolveEmptyReplies()
      Some(Behaviors.same)
    case PeerGone(peerId) =>
      peerListHelper.handlePeerDisconnected(peerId)
      lacking.forget(peerId)
      lastAskedPeers -= peerId
      Some(Behaviors.same)
    case ReleaseBodiesAndReceipts =>
      releaseBodiesAndReceipts()
      Some(Behaviors.same)
    case FetchBodies(hashes) =>
      fetchBodiesNow(hashes)
      Some(Behaviors.same)
    case CheckTarget(replyTo) =>
      targetCheck = Some(TargetCheck(replyTo, Set.empty, nowMs() + TargetCheckLimit.toMillis))
      Some(Behaviors.same) // the dispatch tick asks a peer
    // spec 018 C9 d5 (a), V-B6: the intent, written in this actor's own message, between its stores, which read the
    // floor in theirs: nothing this downloader stores after it lands below the new floor
    case RecordHistoryCutoff(cutoff, replyTo) =>
      replyTo ! com.chipprbots.ethereum.db.storage.history.HistoryIntent
        .write(appStateStorage, cutoff, ChainDownloader.IntentWriter)
      Some(Behaviors.same)
    case _ => None

  /** Queues `hashes` at the front of the body queue, deferred or not, and dispatches soon: the bodies of the window
    * below a pivot ([[ChainDownloader.FetchBodies]]). A hash is passed over when its header is not stored (a body is
    * checked against its header), when its body is stored and fits its header, or when it is on its way already: so the
    * same hashes can be sent again and again, as the tick of a hold does. One that is queued further back is moved to
    * the front.
    */
  private def fetchBodiesNow(hashes: Seq[ByteString]): Unit =
    val onTheirWay = bodyRequestPeers.valuesIterator.flatMap(_._2).toSet
    val wanted = hashes.distinct.filter { hash =>
      !onTheirWay.contains(hash) &&
      blockchainReader.getBlockHeaderByHash(BlockHash(hash)).exists(header => !bodyStoredFor(header))
    }
    val atTheFront = bodiesQueue.take(wanted.size) == wanted.toVector
    if wanted.nonEmpty && !atTheFront then
      log.info("Chain download: {} bodies asked for ahead of the rest (the window below a pivot)", wanted.size)
      val ahead = wanted.toSet
      bodiesQueue = wanted.toVector ++ bodiesQueue.filterNot(ahead)
      askedAhead = ahead
      scheduleDispatch(200.millis)

  /** Stop deferring. Cheap by design: no walk over the chain. `bestHeaderNumber` is already live (every stored header
    * advanced it, and the header cursor with it), so release only records the window of headers still to be checked for
    * a missing body/receipt (`scanPos..scanLimit`, starting at the lower of the two cursors); `refillQueuesWindow` then
    * feeds the queues a bounded window at a time. Headers downloaded after this point queue themselves in
    * `handleHeaders`.
    */
  private def releaseBodiesAndReceipts(): Unit =
    if bodiesReceiptsDeferred then
      bodiesReceiptsDeferred = false
      // The header chain is the pivot's from here on: nothing below it is replaced any more (B-1166)
      forkProbes = Vector.empty
      forkSearch = None
      answerTargetCheck(decided = false)
      scanPos = appStateStorage.getBackfillBestBody().min(appStateStorage.getBackfillBestReceipt())
      scanLimit = bestHeaderNumber
      log.info(
        "Chain download: SNAP state complete, releasing bodies and receipts. headers={}, scanning {}..{} lazily",
        bestHeaderNumber,
        scanPos + 1,
        scanLimit
      )
      // The window below the target first (spec 018 C5a, B-301): the scan runs up from the lowest block, so the bodies
      // just below a pivot would come last, and the ommers of the first blocks above it are checked against them.
      fetchBodiesNow(windowBelowTheTarget())
      scheduleDispatch(200.millis)

  /** The hashes of the target block and of the five below it, by a walk of parent hashes, when blocks above the target
    * may have ommers (its difficulty is not zero): the blocks whose bodies the check of ommers reads
    * ([[com.chipprbots.ethereum.db.storage.AncestorWindow]]). Empty where the target's header is not stored.
    */
  private def windowBelowTheTarget(): Seq[ByteString] =
    blockchainReader.getBlockHeaderByNumber(targetBlock).filter(_.difficulty.value > 0) match
      case None => Nil
      case Some(top) =>
        Iterator
          .iterate(Option(top))(_.flatMap(header => blockchainReader.getBlockHeaderByHash(header.parentHash)))
          .take(AncestorWindow.OmmerGenerations)
          .takeWhile(_.isDefined)
          .flatten
          .map(_.hash.value)
          .toSeq

  /** Queue missing bodies/receipts for the next window of at most `QueueWindow` headers above `scanPos`, when either
    * queue is running low. Ascending, so the lowest missing block is dispatched first (see findBestStoredHeader).
    * Bounded work per call (a few thousand header reads) and bounded heap, regardless of chain length.
    */
  private def refillQueuesWindow(): Unit =
    // Both queues must be low: the scan is paced by the SLOWER of the two fetch types, so neither queue can grow past
    // one low-water mark plus one window while the other lags.
    if !bodiesReceiptsDeferred && scanPos < scanLimit &&
      bodiesQueue.size < QueueLowWater && receiptsQueue.size < QueueLowWater
    then
      val bodyFloor = appStateStorage.getBackfillBestBody()
      val receiptFloor = appStateStorage.getBackfillBestReceipt()
      val end = (scanPos + QueueWindow).min(scanLimit)
      var i = scanPos + 1
      var stop = false
      while i <= end && !stop do
        blockchainReader.getBlockHeaderByNumber(i) match
          case Some(header) =>
            if i > bodyFloor && !askedAhead.contains(header.hash.value) && !bodyStoredFor(header) then
              bodiesQueue :+= header.hash.value
            if i > receiptFloor && !blockchainReader.hasReceipts(header.hash) then receiptsQueue :+= header.hash.value
            i += 1
          case None =>
            // The header cursor claimed this block was stored contiguously. It is not: do not skip it silently. Re-derive
            // from what is really on disk: pull the cursor and the live header position back so the forward download
            // fetches it (and everything above) again, and stop scanning at the gap.
            log.warn(
              "Chain download: header {} missing although the header cursor covered it; re-downloading from there",
              i
            )
            val lastGood = i - 1
            bestHeaderNumber = bestHeaderNumber.min(lastGood)
            scanLimit = scanLimit.min(lastGood)
            val lastGoodHash = blockchainReader.getBlockHeaderByNumber(lastGood).map(_.hash.value)
            appStateStorage
              .putBackfillBestHeader(lastGood)
              .and(lastGoodHash.fold(appStateStorage.emptyBatchUpdate)(appStateStorage.putBackfillBestHeaderHash))
              .commit()
            tipHash = lastGoodHash
            resetHeaderWindow()
            stop = true
      scanPos = (i - 1).min(scanLimit)

  def idle(): Behavior[Command] =
    Behaviors.receiveMessage { message =>
      handleCommon(message).getOrElse {
        message match
          case Start(target) =>
            targetBlock = target
            // Persist the target so a node restart mid-backfill can resume standalone (#1169).
            appStateStorage.putBackfillTarget(target).commit()
            // Find where we left off (check what's already stored)
            bestHeaderNumber = findBestStoredHeader()
            establishTip()
            resetHeaderWindow()
            log.info(
              "Chain download started: target={}, resuming from header {}, bodies queue={}, receipts queue={}",
              targetBlock,
              bestHeaderNumber,
              bodiesQueue.size,
              receiptsQueue.size
            )
            scheduleDispatch()
            downloading()

          case UpdateTarget(newTarget) =>
            // Re-start downloading if target was updated after completion (e.g. pivot refreshed from 0 to real block)
            if newTarget > targetBlock && newTarget > bestHeaderNumber then
              targetBlock = newTarget
              appStateStorage.putBackfillTarget(newTarget).commit()
              bestHeaderNumber = findBestStoredHeader()
              establishTip()
              resetHeaderWindow()
              log.info(
                "Chain download restarted with new target: {}, resuming from header {}",
                newTarget,
                bestHeaderNumber
              )
              scheduleDispatch()
              downloading()
            else Behaviors.same

          case BoostConcurrency(n) =>
            boostConcurrency(n)
            Behaviors.same

          case YieldToRegularSync(n) =>
            yieldToRegularSync(n)
            Behaviors.same

          case GetProgress(replyTo) =>
            replyTo ! Progress(
              headersDownloaded,
              bodiesDownloaded,
              receiptsDownloaded,
              targetBlock,
              bodiesQueue.size,
              receiptsQueue.size
            )
            Behaviors.same

          case RewindTo(forkPoint, replyTo) =>
            val searching = searchBeforeRewind(forkPoint, replyTo)
            if !searching then rewindAt(forkPoint, replyTo)
            if searching || targetBlock > bestHeaderNumber then
              scheduleDispatch()
              downloading()
            else Behaviors.same

          // A header request outlived its downloading() phase: Done fired (bodies/receipts already complete)
          // while this reply was still in flight. Route it through the same handling downloading() uses instead
          // of dropping it — see handleHeaderResult's doc (forge's ETC review, Defect 8). No dispatchRequests()
          // call: idle() has nothing else to send right now; any newly usable headers (and the body/receipt
          // hashes they queue) simply wait for the next Start/UpdateTarget to resume downloading().
          case PeerResult(ResponseReceived(_, peer, ETHPackets.BlockHeaders(_, headers), _)) =>
            handleHeaderResult(peer, headers)
            Behaviors.same

          case PeerResult(RequestFailed(_, peer, reason)) =>
            handleRequestFailed(peer, reason)
            Behaviors.same

          case _ => Behaviors.same
      }
    }

  def downloading(): Behavior[Command] =
    Behaviors.receiveMessage { message =>
      handleCommon(message).getOrElse {
        message match
          case Dispatch =>
            // dispatchRequests()'s result must be the returned Behavior, not discarded: it can be idle() (via
            // checkCompletion, e.g. Done firing off a Dispatch tick) rather than always Behaviors.same. A `val
            // x = dispatchRequests(); Behaviors.same` shape here used to silently drop that transition, leaving
            // the actor stuck in downloading() forever after a completion triggered from this handler — so a
            // later UpdateTarget landed in THIS behavior's simpler handler (below) instead of idle()'s (which
            // recomputes bestHeaderNumber via findBestStoredHeader), defeating the #33 follow-up's fix for a
            // pivot refresh after Done.
            if !paused then dispatchRequests() else Behaviors.same

          case Pause =>
            if !paused then
              paused = true
              log.info("Chain download paused (yielding peers for pivot bootstrap)")
            Behaviors.same

          case Resume =>
            if paused then
              paused = false
              log.info("Chain download resumed")
              dispatchRequests() // see Dispatch above — must be the returned Behavior, not discarded
            else Behaviors.same

          case UpdateTarget(newTarget) =>
            if newTarget > targetBlock then
              log.info("Chain download target updated: {} -> {}", targetBlock, newTarget)
              targetBlock = newTarget
              appStateStorage.putBackfillTarget(newTarget).commit()
            Behaviors.same

          case Stop =>
            log.info(
              "Chain download stopped. Headers: {}, Bodies: {}, Receipts: {}",
              headersDownloaded,
              bodiesDownloaded,
              receiptsDownloaded
            )
            timers.cancel(DispatchKey)
            resetHeaderWindow()
            idle()

          case BoostConcurrency(n) =>
            boostConcurrency(n)
            dispatchRequests() // Immediately use the new slots — see Dispatch above: must be the returned Behavior

          case YieldToRegularSync(n) =>
            yieldToRegularSync(n)
            Behaviors.same

          case GetProgress(replyTo) =>
            replyTo ! Progress(
              headersDownloaded,
              bodiesDownloaded,
              receiptsDownloaded,
              targetBlock,
              bodiesQueue.size,
              receiptsQueue.size
            )
            Behaviors.same

          case RewindTo(forkPoint, replyTo) =>
            if !searchBeforeRewind(forkPoint, replyTo) then rewindAt(forkPoint, replyTo)
            if !paused then dispatchRequests() else Behaviors.same // see Dispatch above: the returned Behavior

          // --- Header responses ---
          case PeerResult(ResponseReceived(_, peer, ETHPackets.BlockHeaders(_, headers), _)) =>
            handleHeaderResult(peer, headers)
            dispatchRequests()

          case PeerResult(RequestFailed(_, peer, reason)) =>
            handleRequestFailed(peer, reason)
            dispatchRequests()

          // --- Body responses ---
          case PeerResult(ResponseReceived(_, peer, ETHPackets.BlockBodies(_, bodies), _)) =>
            bodyRequestPeers.get(peer.id).foreach { case (_, requestedHashes) =>
              bodyRequestPeers -= peer.id
              handleBodies(peer, requestedHashes, bodies, takeSentRange(forBodies = true, peer.id))
            }
            dispatchRequests()

          // --- Receipt responses ---
          case PeerResult(ResponseReceived(_, peer, eth66Receipts: ETHPackets.Receipts68, _)) =>
            receiptRequestPeers.get(peer.id).foreach { case (_, requestedHashes) =>
              receiptRequestPeers -= peer.id
              handleReceipts(peer, requestedHashes, eth66Receipts, takeSentRange(forBodies = false, peer.id))
            }
            dispatchRequests()

          // ETH69 (EIP-7642): bloom-absent receipts, no partial delivery.
          case PeerResult(ResponseReceived(_, peer, receipts69: ETHPackets.Receipts69, _)) =>
            receiptRequestPeers.get(peer.id).foreach { case (_, requestedHashes) =>
              receiptRequestPeers -= peer.id
              handleReceipts69(peer, requestedHashes, receipts69, takeSentRange(forBodies = false, peer.id))
            }
            dispatchRequests()

          // ETH70 partial receipt delivery
          case PeerResult(ResponseReceived(_, peer, receipts70: ETHPackets.Receipts70, _)) =>
            receiptRequestPeers.get(peer.id).foreach { case (_, requestedHashes) =>
              receiptRequestPeers -= peer.id
              handleReceipts70(peer, requestedHashes, receipts70, takeSentRange(forBodies = false, peer.id))
            }
            dispatchRequests()

          case _ => Behaviors.same
      }
    }

  /** Shared logic for a BlockHeaders reply: clears the in-flight marker and either processes usable headers or records
    * an empty-headers backoff. Called from both downloading() (which additionally re-dispatches afterward) and idle() —
    * a header reply can arrive after checkCompletion() already fired Done (bodies/receipts drained while this request
    * was still outstanding; Done's own condition never checked headerRequestPeers). idle()'s `case _` used to silently
    * drop that reply on the floor without ever clearing headerRequestPeers, permanently excluding the peer from every
    * future dispatch (available's filter) and permanently occupying an inFlightCount slot; with the default
    * maxConcurrentRequests of 2 (sync.conf), two such leaks make dispatchRequests() return early at its very first
    * check, before ever reaching checkCompletion() again — a permanent stall (forge's ETC review, Defect 8).
    * checkCompletion()'s Done branch now also clears headerRequestPeers outright, so by the time a late reply like this
    * is processed the set is usually already empty; this handles it correctly instead of dropping it either way.
    * handleHeaders itself is safe to call while idle: its own bestHeaderNumber-relative staleness check (expectedStart)
    * treats a reply for an already-superseded range as stale and no-ops rather than assuming it's still "the"
    * outstanding request.
    */
  private def handleHeaderResult(peer: Peer, headers: Seq[BlockHeader]): Unit =
    val sent = headerRequestPeers.get(peer.id)
    headerRequestPeers -= peer.id
    if sent.exists(_.use == HeaderUse.Vote) then
      for
        range <- sent.filter(_.epoch == headerEpoch)
        search <- forkSearch.filter(_.at == range.start)
      do
        val vote = headers.headOption.filter(h => headers.size == 1 && h.number.value == search.at).map(_.hash)
        forkSearch = Some(search.answered(peer.id, vote)) // the dispatch that follows counts the votes
    else if offBranch(peer.id) then
      // Asked before it was refused for the branch: its chain is another, and that is no fault of its own.
      log.debug("Chain download: dropping {} header(s) from {}, which is on another branch", headers.size, peer.id)
    else if sent.exists(_.use == HeaderUse.Probe) then
      for
        range <- sent.filter(_.epoch == headerEpoch)
        asked <- probeOf(peer.id)
      do
        val probe = asked.copy(spentMs = asked.spentMs + (nowMs() - range.sentAtMs).max(0L))
        updateProbe(probe)
        if headers.isEmpty then passOver(probe, s"the peer has no block ${range.start}")
        else handleForkProbe(probe, range, headers.toIndexedSeq)
    else if headers.nonEmpty then
      emptyHeaderPeers -= peer.id
      if headerCeiling.get(peer.id).exists { case (ceiling, _) => headers.last.number.value >= ceiling } then
        headerCeiling -= peer.id
      handleHeaders(peer, headers, sent.filter(_.epoch == headerEpoch))
    else
      val expiresAtMs = emptyHeaderBackoff.fold(Long.MaxValue)(b => nowMs() + b.toMillis)
      // The range it was asked for, whatever has happened to the cursor since (a rewind, a restart).
      sent.filter(_.start > bestHeaderNumber + 1) match
        case Some(range) =>
          // Nothing for a range ahead of the cursor: the peer lacks that range, and may hold the ones below it.
          headerCeiling += peer.id -> (range.start, expiresAtMs)
          log.debug("Empty headers from {} for the range from {} — not asked for it or above", peer.id, range.start)
        case None =>
          emptyHeaderPeers += peer.id -> expiresAtMs
          log.debug("Empty headers from {} — excluding from header dispatch", peer.id)

  /** Shared logic for a failed request of any kind (header/body/receipt) — a peer only ever has at most one category
    * outstanding at a time (dispatchRequests' `available` filter excludes a peer already tracked in any of the three
    * in-flight maps), so exactly one of the three `foreach`/`-=` pairs below is ever non-trivial. Re-queues any
    * in-flight body/receipt hashes before dropping the peer so they aren't silently lost, then blacklists it. Called
    * from both downloading() (which additionally re-dispatches afterward) and idle() — see handleHeaderResult's doc for
    * why a request can still fail after Done already fired.
    */
  private def handleRequestFailed(peer: Peer, reason: String): Unit =
    val vote = headerRequestPeers.get(peer.id).exists(_.use == HeaderUse.Vote)
    headerRequestPeers -= peer.id
    // A vote not cast is no fault to be blamed for: the peer may still vote in another round (B-1231).
    if vote then log.debug("Chain download: no vote from peer {} ({})", peer.id, reason)
    else handleDownloadFailed(peer, reason)

  private def handleDownloadFailed(peer: Peer, reason: String): Unit =
    probeOf(peer.id).foreach(passOver(_, s"a request to the peer failed ($reason)"))
    bodyRequestPeers.get(peer.id).foreach { case (_, hashes) =>
      bodiesQueue = hashes.toVector ++ bodiesQueue
    }
    bodyRequestPeers -= peer.id
    receiptRequestPeers.get(peer.id).foreach { case (_, hashes) =>
      receiptsQueue = hashes.toVector ++ receiptsQueue
    }
    receiptRequestPeers -= peer.id
    bodyRangeSent -= peer.id
    receiptRangeSent -= peer.id
    log.debug("Chain download request failed for peer {}: {}", peer.id, reason)
    blacklist.add(peer.id, syncConfig.blacklistDuration, FastSyncRequestFailed(reason))

  private def dispatchRequests(): Behavior[Command] =
    refillQueuesWindow()
    warnIfNoPeerHolds()
    dispatchForkProbes()
    dispatchForkSearch()
    val inFlightCount = requestsInFlight
    if inFlightCount >= maxConcurrentRequests then Behaviors.same
    else
      val available = peersToDownloadFrom.filterNot { case (peerId, p) =>
        headerRequestPeers.contains(peerId) ||
        bodyRequestPeers.contains(peerId) ||
        receiptRequestPeers.contains(peerId) ||
        p.peer.nodeId.exists(snapServerPeerNodeIds.contains) ||
        headerExcluded(peerId)
      }

      if available.isEmpty then
        warnIfAllBlacklisted()
        Behaviors.same
      else
        val peers = available.values.toList
        var slotsLeft = maxConcurrentRequests - inFlightCount
        var peerIdx = 0

        // Priority 1: Headers (if we haven't reached target yet). Up to `headerWindow` ranges are outstanding at once
        // (B-522), each asked of another peer; they are stored in order, each checked against its stored parent.
        slotsLeft -= dispatchHeaderRanges(inHeaderOrder(peers.map(_.peer)), slotsLeft.min(headerSlotsLeft))

        // Priority 2: Bodies
        while slotsLeft > 0 && peerIdx < peers.size && bodiesQueue.nonEmpty do
          val peerWithInfo = peers(peerIdx)
          val peerId = peerWithInfo.peer.id
          if !headerRequestPeers.contains(peerId) &&
            !bodyRequestPeers.contains(peerId)
          then if requestBodies(peerWithInfo) then slotsLeft -= 1
          peerIdx += 1

        peerIdx = 0

        // Priority 3: Receipts
        while slotsLeft > 0 && peerIdx < peers.size && receiptsQueue.nonEmpty do
          val peerWithInfo = peers(peerIdx)
          val peerId = peerWithInfo.peer.id
          if !headerRequestPeers.contains(peerId) &&
            !bodyRequestPeers.contains(peerId) &&
            !receiptRequestPeers.contains(peerId)
          then if requestReceipts(peerWithInfo) then slotsLeft -= 1
          peerIdx += 1

        // Log progress periodically
        val now = System.currentTimeMillis()
        if now - lastLogTime > 30000 then
          lastLogTime = now
          val pct = if targetBlock > 0 then (bestHeaderNumber * 100 / targetBlock).toInt else 0
          log.info(
            s"Chain download: headers=$bestHeaderNumber/$targetBlock(${pct}%), bodies=$bodiesDownloaded, receipts=$receiptsDownloaded, peers=${available.size}, inflight=$inFlightCount, " +
              s"headerRanges=${headerRequestPeers.size} in flight/${headerBuffer.size} held"
          )

        // Check if we're done — returns `idle()` on completion, else `Behaviors.same`.
        checkCompletion()

  /** The first block above the cursor that no header request in flight and no held response covers, and the first
    * covered block above it, if any (the range to ask for ends before that one).
    */
  private def nextUncoveredHeader(): (BigInt, Option[BigInt]) =
    val covered =
      (headerRangesInFlight.map(r => r.start -> r.end) ++
        headerBuffer.iterator.map { case (start, held) => start -> (start + held.headers.size - 1) }).toVector
        .sortBy(_._1)
    var start = bestHeaderNumber + 1
    var next: Option[BigInt] = None
    val it = covered.iterator
    while next.isEmpty && it.hasNext do
      val (from, to) = it.next()
      if from <= start then start = start.max(to + 1) else next = Some(from)
    (start, next)

  /** How many more header requests may be sent now. While bodies and receipts are held back (SNAP state sync) the
    * headers have the whole budget. Once they are fetched too, header requests take at most half of it (at least one)
    * whenever a body or a receipt is waiting, so that the window does not starve them: before B-522 one header request
    * went out per dispatch and the rest of the budget was theirs.
    */
  private def headerSlotsLeft: Int =
    val othersWait = !bodiesReceiptsDeferred && (bodiesQueue.nonEmpty || receiptsQueue.nonEmpty)
    if othersWait then (maxConcurrentRequests / 2).max(1) - headerRequestPeers.size else Int.MaxValue

  /** Send header requests to `peers` (none of which has a request in flight), at most `slots` of them, and answer how
    * many were sent. In order:
    *   - the range right above the cursor, when nothing in flight covers it: always, whatever is outstanding;
    *   - the same range again from another peer, when it has been asked for since `headerHedgeDelay` for each request
    *     for it now in flight (so one more peer every `headerHedgeDelay` while the cursor stands still): every later
    *     range waits on this one, so a slow peer here stalls the download;
    *   - the next ranges above, while fewer than `headerWindow` are outstanding (in flight or held).
    */
  private def dispatchHeaderRanges(peers: List[Peer], slots: Int): Int =
    // One reading of the clock for the whole dispatch: a request is in its handler's hands as soon as it is sent, so a
    // second reading after the send could be later than the time the request carries.
    val now = nowMs()
    var free = peers
    var sent = 0
    // The first of `free` that may be asked for the headers from `start`, taken out of `free`.
    def takePeer(start: BigInt): Option[Peer] =
      val found = free.find(p => servesHeadersFrom(p.id, start))
      found.foreach(p => free = free.filterNot(_.id == p.id))
      found
    def send(start: BigInt, limit: BigInt): Boolean =
      takePeer(start) match
        case Some(peer) if limit > 0 =>
          requestHeaders(peer, start, limit.toInt, now)
          sent += 1
          true
        case _ => false
    def outstanding: Int =
      headerRangesInFlight.map(_.start).toSet.size + headerBuffer.size

    var more = bestHeaderNumber < targetBlock
    while more && sent < slots && free.nonEmpty do
      val head = bestHeaderNumber + 1
      val (start, nextCovered) = nextUncoveredHeader()
      val limit = BigInt(syncConfig.blockHeadersPerRequest)
        .min(targetBlock - start + 1)
        .min(nextCovered.fold(BigInt(syncConfig.blockHeadersPerRequest))(_ - start))
      val headRequests = headerRangesInFlight.filter(_.covers(head)).toVector
      // A range asked for ahead of the cursor that the cursor has now reached is timed from here.
      if headRequests.nonEmpty && headFirstAskedMs.isEmpty then headFirstAskedMs = Some(now)
      if start == head then
        more = send(start, limit)
        if more && headFirstAskedMs.isEmpty then headFirstAskedMs = Some(now)
      else if headRequests.nonEmpty &&
        headFirstAskedMs.exists(_ + headerHedgeDelay.toMillis * headRequests.size <= now)
      then more = send(head, headRequests.map(_.end).max - head + 1)
      else if start <= targetBlock && outstanding < headerWindow then more = send(start, limit)
      else more = false
    sent

  private def requestHeaders(
      peer: Peer,
      start: BigInt,
      limit: Int,
      now: Long,
      use: HeaderUse = HeaderUse.Extend
  ): Unit =
    if limit > 0 then
      headerRequestPeers += peer.id -> HeaderRange(start, limit, now, headerEpoch, use)
      if use == HeaderUse.Extend then noteAsked(peer)

      val requestMsg = ETHPackets.GetBlockHeaders(
        ETHPackets.nextRequestId,
        Left(start),
        limit,
        skip = 0,
        reverse = false
      )

      context.spawn(
        PeerRequestHandler
          .behavior[ETHPackets.GetBlockHeaders, ETHPackets.BlockHeaders](
            peer,
            requestTimeout,
            networkPeerManager,
            peerEventBus,
            requestMsg,
            Codes.BlockHeadersCode,
            replyTo = prhResultAdapter,
            requestId = 0
          ),
        s"chain-headers-$start-${System.nanoTime()}"
      )

  /** The range `peerWithInfo` advertises: an eth/69+ peer's, from its Status and its BlockRangeUpdates. None for an
    * eth/68 peer, which advertises none, and for an eth/69+ peer whose range is not known.
    */
  private def rangeOf(peerWithInfo: PeerWithInfo): Option[(BigInt, BigInt)] =
    val status = peerWithInfo.peerInfo.remoteStatus
    if Capability.isEth69Plus(status.capability) then status.advertisedRange else None

  private def heightOf(hash: ByteString): Option[BigInt] =
    heightByHash.get(hash).orElse {
      val found = blockchainReader.getBlockHeaderByHash(BlockHash(hash)).map(_.number.value)
      found.foreach { number =>
        if heightByHash.size >= HeightCacheCap then heightByHash = Map.empty
        heightByHash += hash -> number
      }
      found
    }

  /** True if `peer` can be asked for `hash`: it is not passed over for it, and the block is inside the range it
    * advertised (an eth/69+ peer is asked only for blocks it says it holds). A block whose number is not known is not
    * kept from a peer.
    */
  private def canServe(peer: PeerWithInfo, hash: ByteString, range: Option[(BigInt, BigInt)]): Boolean =
    !lacking.isLacking(peer.peer.id, hash) && range.forall { case (earliest, latest) =>
      heightOf(hash).forall(number => number >= earliest && number <= latest)
    }

  /** The next batch of `queue` for `peer`, and the queue without it: the first `max` hashes the peer can be asked for
    * (see [[canServe]]), looking at most [[ChainDownloader.PeerScanWindow]] deep. Each batch is clipped at the peer's
    * earliest block that way: a request that begins below it would be answered with nothing, as a server stops at the
    * first block it does not hold. With no range and nothing passed over for the peer, the front of the queue, as ever.
    */
  private def takeBatch(
      queue: Vector[ByteString],
      peer: PeerWithInfo,
      max: Int
  ): (Vector[ByteString], Vector[ByteString]) =
    val range = rangeOf(peer)
    if range.isEmpty && lacking.isEmptyFor(peer.peer.id) then (queue.take(max), queue.drop(max))
    else
      val window = queue.take(PeerScanWindow)
      var picked = Vector.empty[ByteString]
      var lastPicked = -1
      var i = 0
      while i < window.size && picked.size < max do
        if canServe(peer, window(i), range) then
          picked :+= window(i)
          lastPicked = i
        i += 1
      val chosen = picked.toSet
      (picked, window.take(lastPicked + 1).filterNot(chosen.contains) ++ queue.drop(lastPicked + 1))

  /** A rate-limited WARN when work is queued and no connected peer can be asked for some of it: every one has pruned
    * the block (its advertised earliest is above it) or is passed over for it. The download goes on with the rest and
    * waits for these, so it is not silent (B-552).
    */
  private def warnIfNoPeerHolds(): Unit =
    val now = nowMs()
    val due = lastNoCoverCheckMs.forall(now - _ >= AllBlacklistedWarnIntervalMs)
    val workLeft = bodiesQueue.nonEmpty || receiptsQueue.nonEmpty
    val candidates = peersToDownloadFrom.values.toVector
    if due && workLeft && candidates.nonEmpty then
      lastNoCoverCheckMs = Some(now)
      def uncovered(queue: Vector[ByteString]): Vector[ByteString] =
        queue.take(PeerScanWindow).filterNot(hash => candidates.exists(p => canServe(p, hash, rangeOf(p))))
      val noBodyHolder = uncovered(bodiesQueue)
      val noReceiptHolder = uncovered(receiptsQueue)
      if noBodyHolder.nonEmpty || noReceiptHolder.nonEmpty then
        val lowest = (noBodyHolder ++ noReceiptHolder).flatMap(heightOf(_)).minOption
        log.warn(
          s"Chain download: none of the ${candidates.size} connected peer(s) holds ${noBodyHolder.size} queued " +
            s"bod${if noBodyHolder.size == 1 then "y" else "ies"} and ${noReceiptHolder.size} queued receipt " +
            s"set(s), the lowest at block ${lowest.getOrElse("?")}: each has pruned it (its advertised earliest block " +
            "is above it) or answered empty for it; the download waits for a peer that has it"
        )

  /** Sends the next batch of bodies to `peerWithInfo`. False if it can be asked for none of the queued ones. */
  private def requestBodies(peerWithInfo: PeerWithInfo): Boolean =
    val peer = peerWithInfo.peer
    val (batch, rest) = takeBatch(bodiesQueue, peerWithInfo, syncConfig.blockBodiesPerRequest)
    if batch.nonEmpty then
      bodiesQueue = rest
      bodyRangeSent += peer.id -> rangeOf(peerWithInfo)

      val requestMsg = ETHPackets.GetBlockBodies(ETHPackets.nextRequestId, batch)

      context.spawn(
        PeerRequestHandler
          .behavior[ETHPackets.GetBlockBodies, ETHPackets.BlockBodies](
            peer,
            requestTimeout,
            networkPeerManager,
            peerEventBus,
            requestMsg,
            Codes.BlockBodiesCode,
            replyTo = prhResultAdapter,
            requestId = 0
          ),
        s"chain-bodies-${System.nanoTime()}"
      )

      bodyRequestPeers += (peer.id -> (peer, batch))
    batch.nonEmpty

  /** Sends the next batch of receipts to `peerWithInfo`. False if it can be asked for none of the queued ones. */
  private def requestReceipts(peerWithInfo: PeerWithInfo): Boolean =
    val (batch, rest) = takeBatch(receiptsQueue, peerWithInfo, syncConfig.receiptsPerRequest)
    if batch.nonEmpty then
      receiptsQueue = rest
      receiptRangeSent += peerWithInfo.peer.id -> rangeOf(peerWithInfo)

      val peer = peerWithInfo.peer
      // ETH71/72 keep ETH70's GetReceipts70/Receipts70 wire shape unchanged (go-ethereum's eth71/eth72
      // handler maps both still route GetReceiptsMsg/ReceiptsMsg to handleGetReceipts70/handleReceipts70)
      // — same partial-delivery resume logic applies to all three.
      val isEth70OrNewer = peerWithInfo.peerInfo.remoteStatus.capability match
        case Capability.ETH70 | Capability.ETH71 | Capability.ETH72 => true
        case _                                                      => false

      if isEth70OrNewer then
        // ETH70's GetReceipts70 can only resume ONE block per request — firstBlockResumeIdx applies solely to
        // batch.head on the wire (go-ethereum's serviceGetReceiptsQuery70 only reads index 0). If a hash with a
        // buffered partial (from an earlier truncation) is anywhere else in this batch — the resume push in
        // handleReceipts70 lands it at the front, but a subsequent re-queue (RequestFailed, or another
        // truncation's own resume-push) can land in front of IT, displacing it to batch.tail — that buffer can
        // no longer be resumed: the peer will send the block fresh from receipt 0, and handleReceipts70 would
        // otherwise prepend the stale buffered prefix to the fresh full receipts, duplicating the first k
        // receipts, failing the receiptsRoot check, and blacklisting the (blameless) peer that answered
        // correctly (#32). Drop it instead — the peer's full response covers those receipts anyway, so nothing
        // is lost, only the resume optimisation for this one block.
        batch.tail.foreach { hash =>
          if partialReceiptBuffer.contains(hash) then
            log.debug(
              "Chain download ETH70: dropping stale partial-receipt buffer for {} — displaced from batch head",
              s"0x${hash.toArray.take(4).map("%02x".format(_)).mkString}"
            )
            partialReceiptState -= hash
            partialReceiptBuffer -= hash
        }
        // Resume partial delivery from the buffered index for the first block in batch
        val firstBlockResumeIdx = partialReceiptState.getOrElse(batch.head, 0L)
        val requestMsg = ETHPackets.GetReceipts70(ETHPackets.nextRequestId, firstBlockResumeIdx, batch)
        context.spawn(
          PeerRequestHandler
            .behavior[ETHPackets.GetReceipts70, ETHPackets.Receipts70](
              peer,
              requestTimeout,
              networkPeerManager,
              peerEventBus,
              requestMsg,
              Codes.ReceiptsCode,
              replyTo = prhResultAdapter,
              requestId = 0
            ),
          s"chain-receipts-eth70-${System.nanoTime()}"
        )
      else if peerWithInfo.peerInfo.remoteStatus.capability == Capability.ETH69 then
        // ETH69 (EIP-7642): the wire request is byte-identical to ETH68's GetReceipts — only the response
        // shape changes (bloom-absent Receipts69, decoded by ETH69MessageDecoder). PeerRequestHandler
        // filters a reply by the caller-supplied ResponseMsg type via TypeTest (`case responseMsg: ResponseMsg`
        // / `case _ => Behaviors.same`); a peer negotiated at ETH69 sends back a Receipts69, so asking with
        // Receipts68 as the expected type makes every reply fall through the wildcard and the request always
        // times out.
        val requestMsg = ETHPackets.GetReceipts(ETHPackets.nextRequestId, batch)
        context.spawn(
          PeerRequestHandler
            .behavior[ETHPackets.GetReceipts, ETHPackets.Receipts69](
              peer,
              requestTimeout,
              networkPeerManager,
              peerEventBus,
              requestMsg,
              Codes.ReceiptsCode,
              replyTo = prhResultAdapter,
              requestId = 0
            ),
          s"chain-receipts-eth69-${System.nanoTime()}"
        )
      else
        val requestMsg = ETHPackets.GetReceipts(ETHPackets.nextRequestId, batch)
        context.spawn(
          PeerRequestHandler
            .behavior[ETHPackets.GetReceipts, ETHPackets.Receipts68](
              peer,
              requestTimeout,
              networkPeerManager,
              peerEventBus,
              requestMsg,
              Codes.ReceiptsCode,
              replyTo = prhResultAdapter,
              requestId = 0
            ),
          s"chain-receipts-${System.nanoTime()}"
        )

      receiptRequestPeers += (peer.id -> (peer, batch))
    batch.nonEmpty

  /** A response to a header request. One that begins at or below the block after the cursor is checked and stored now
    * (`storeHeaderRun`), and the held responses that then follow it are stored after it, in order. One that begins
    * above is held, when it answers the range `asked` of its peer; any other is dropped, as it always was.
    */
  private def handleHeaders(peer: Peer, headers: Seq[BlockHeader], asked: Option[HeaderRange]): Unit =
    val first = headers.head.number.value
    val holdable = asked.exists(r => r.start == first && headers.size <= r.limit) && first <= targetBlock &&
      !headerBuffer.contains(first) && headerBuffer.size < headerWindow && !blacklist.isBlacklisted(peer.id)
    if first > bestHeaderNumber + 1 && holdable then
      // What can be checked without the parent is checked now: consecutive numbers, each header naming the one before
      // it. A response that fails is its peer's fault on any chain, and is not held in the place of a good one.
      val run = headers.toIndexedSeq
      val linked = (1 until run.size).forall { i =>
        run(i).number.value == first + i && run(i).parentHash == run(i - 1).hash
      }
      if linked then
        headerBuffer += first -> BufferedHeaders(peer, run)
        log.debug(
          "Chain download: holding headers {}-{} from {} until the cursor reaches them",
          first,
          headers.last.number,
          peer.id
        )
      else
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: the headers from block $first that peer ${peer.id} sent are " +
            "not a chain (numbers or parent hashes do not follow); rejecting the response and blacklisting the peer"
        )
        rejectPeer(peer, ErrorInBlockHeaders, HeaderChainCheck.ParentLinkReason)
    else
      storeUsableHeaders(peer, headers)
      drainHeaderBuffer()

  /** Store the held responses the cursor has reached, lowest first. Each is checked against the stored tip like any
    * response; one that fails leaves the cursor where it is (its peer is blacklisted, and the range is asked again).
    */
  private def drainHeaderBuffer(): Unit =
    var reached = true
    while reached do
      headerBuffer.headOption match
        case Some((start, held)) if start <= bestHeaderNumber + 1 =>
          headerBuffer -= start
          storeUsableHeaders(held.peer, held.headers)
        case _ => reached = false

  private def storeUsableHeaders(peer: Peer, headers: Seq[BlockHeader]): Unit =
    val expectedStart = bestHeaderNumber + 1

    // Find usable headers: skip any before our expected start, use what extends our chain
    val usableOpt: Option[Seq[BlockHeader]] =
      if headers.head.number.value == expectedStart then Some(headers)
      else if headers.head.number.value < expectedStart && headers.last.number.value >= expectedStart then
        // Response overlaps — trim to the portion we need
        val trimmed = headers.dropWhile(_.number.value < expectedStart)
        log.debug(
          "Chain download: trimmed overlapping headers {}-{} to start at {} ({} usable)",
          headers.head.number,
          headers.last.number,
          expectedStart,
          trimmed.size
        )
        Some(trimmed)
      else if headers.head.number.value > expectedStart then
        // Gap — can't use without the intervening headers
        log.debug(
          "Chain download: peer {} sent headers starting at {} but we need {} (gap)",
          peer.id,
          headers.head.number,
          expectedStart
        )
        None
      else
        // All stale (before our cursor)
        log.debug(
          "Chain download: peer {} sent stale headers {}-{}, already past {}",
          peer.id,
          headers.head.number,
          headers.last.number,
          expectedStart
        )
        None

    // Nothing above the target is stored: the run that reaches the target ends at it.
    usableOpt.foreach(usable => storeHeaderRun(peer, usable.toIndexedSeq.takeWhile(_.number.value <= targetBlock)))

  /** A rate-limited WARN when every connected peer is blacklisted while there is work left, so a download stalled on
    * its blacklist is not silent.
    */
  private def warnIfAllBlacklisted(): Unit =
    val connected = peerListHelper.handshakedPeers
    val workLeft = bestHeaderNumber < targetBlock || bodiesQueue.nonEmpty || receiptsQueue.nonEmpty
    if workLeft && connected.nonEmpty && connected.keys.forall(blacklist.isBlacklisted) then
      val now = nowMs()
      if now - lastAllBlacklistedWarnMs >= AllBlacklistedWarnIntervalMs then
        lastAllBlacklistedWarnMs = now
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: all ${connected.size} connected peer(s) are blacklisted; the " +
            s"download waits until one is released (headers at $bestHeaderNumber of $targetBlock)"
        )

  /** Check one response's usable headers (ascending, starting right above the tip, none above the target) and store the
    * accepted run.
    *
    * Each header must name the previous one (the tip, for the first) as its parent, and pass `headerChainCheck` against
    * it: on proof-of-work chains the block-import header rules, with the seal on the positions `sealPositions` picks;
    * on chains with a terminal total difficulty the post-merge rules and the transition, read from the parent's weight.
    * A response that does not follow the tip at all is no peer's fault on a proof-of-work chain while bodies are held
    * back: the tip may be the wrong one, and the two chains are weighed (`forkFound`, B-1166). Where the consensus
    * layer chose the pivot, the peers are asked instead (`forkDisputed`, B-1231). Otherwise, on the first header that
    * fails, the peer that served the response is blacklisted (`ErrorInBlockHeaders` for a broken parent link,
    * `BlockHeaderValidationFailed` for a rule), so the next dispatch asks another peer for the same range. A validated
    * chain stores nothing from such a response; the parent-link-only check keeps the linked prefix, as it always did.
    *
    * The accepted run is stored in one write with each header's chain weight (the tip's plus the run's difficulties),
    * the cursor and the tip hash (#1169: the cursor never runs ahead of the data on disk), and, for the run that
    * reaches the target, the target's hash (`BackfillTargetHash`).
    */
  private def storeHeaderRun(peer: Peer, usable: IndexedSeq[BlockHeader]): Unit =
    if usable.nonEmpty then
      tipHash.flatMap(h => blockchainReader.getBlockHeaderByHash(BlockHash(h))) match
        case None =>
          log.warn(
            "Chain download: the tip header at block {} is not stored — aborting batch (cursor stays at {})",
            bestHeaderNumber,
            bestHeaderNumber
          )
        case Some(tip) =>
          blockchainReader.getChainWeightByHash(tip.hash) match
            case None =>
              // Parent weight missing means the pivot TD was not seeded for this hash.
              // Storing TD=0 here would corrupt every subsequent header's accumulated weight.
              // Abort this batch; the backfill cursor stays at bestHeaderNumber so the next
              // request will retry from the last committed position.
              log.warn(
                "Chain download: parent chain weight missing for block {} parentHash={} — aborting batch (cursor stays at {})",
                usable.head.number,
                tip.hash,
                bestHeaderNumber
              )
            case Some(_) if usable.head.parentHash != tip.hash && comparesForks(usable) =>
              forkFound(peer, tip, usable)
            case Some(_) if usable.head.parentHash != tip.hash && votesOnForks(usable) =>
              forkDisputed(peer, tip, usable)
            case Some(tipWeight) =>
              val seals = headerChainCheck.sealPositions(usable, targetBlock)
              // spec 018 C9 d4: the configured hash at the history cutoff, read in this message
              val cutoff = appStateStorage.getHistoryCutoff()
              // This thread checks the headers in order and waits for a seal a worker has begun (B-1246): it waits less
              // than it computed before, and no other message is handled between the check and the commit
              val CheckedRun(accepted, _, failure) =
                headerChainCheck.withSealsAhead(tip, usable, seals, syncConfig.blockHeadersPerRequest) {
                  checkRun(peer, usable, tip, tipWeight, cutoff)((i, _) => seals(i))
                }
              val valid = if failure.isDefined && headerChainCheck.validatesChain then 0 else accepted
              // B-307: asked of the headers that passed, so that a header no chain has is its peer's fault and
              // begins no wait for the branch (forge)
              val stored = if valid > 0 && offTheRequiredBranch(peer, usable.take(valid)) then 0 else valid
              if stored > 0 then
                val run = usable.take(stored)
                val weights = run.scanLeft(tipWeight)((weight, header) => weight.increase(header)).tail
                val atTarget = run
                  .find(_.number.value == targetBlock)
                  .fold(appStateStorage.emptyBatchUpdate)(h => appStateStorage.putBackfillTargetHash(h.hash.value))
                run
                  .zip(weights)
                  .map { case (header, weight) =>
                    blockchainWriter
                      .storeBlockHeader(header)
                      .and(blockchainWriter.storeChainWeight(header.hash, weight))
                  }
                  .reduce(_.and(_))
                  .and(appStateStorage.putBackfillBestHeader(run.last.number.value))
                  .and(appStateStorage.putBackfillBestHeaderHash(run.last.hash.value))
                  .and(atTarget)
                  .commit()

                if !bodiesReceiptsDeferred then
                  // below the history floor no body or receipt is asked for (spec 018 C9 d4); the headers are stored
                  val floor = cutoff.fold(BigInt(0))(_.number)
                  run.filter(_.number.value >= floor).foreach { header =>
                    bodiesQueue :+= header.hash.value
                    receiptsQueue :+= header.hash.value
                  }
                tipHash = Some(run.last.hash.value)
                bestHeaderNumber += stored
                headersDownloaded += stored
                headFirstAskedMs = None
                headerChainCheck.headersStored(bestHeaderNumber, targetBlock)
                if headerChainCheck.trustsPinnedPivot then
                  servedRanges = (servedRanges :+ (run.head.number.value, run.last.number.value, peer))
                    .takeRight(ServedRangesKept)

              failure.foreach { case (reason, metricReason) => rejectPeer(peer, reason, metricReason) }

  /** What [[checkRun]] found: how many headers passed, the chain weight after them, and, for the first that failed, the
    * blacklist reason and the metric's reason.
    */
  final private case class CheckedRun(
      accepted: Int,
      weight: ChainWeight,
      failure: Option[(Blacklist.BlacklistReason, String)]
  )

  /** Check `usable` (ascending) on top of `on`, whose chain weight is `onWeight`, up to the first header that fails:
    * its parent link, the configured history cutoff, and `headerChainCheck`, with the seal where `checkSeal` says so,
    * given the position and the parent's weight (as it is stored: `onWeight`, then each accepted header's difficulty
    * added).
    */
  private def checkRun(
      peer: Peer,
      usable: IndexedSeq[BlockHeader],
      on: BlockHeader,
      onWeight: ChainWeight,
      cutoff: Option[HistoryCutoff]
  )(checkSeal: (Int, ChainWeight) => Boolean): CheckedRun =
    var parent = on
    var parentWeight = onWeight
    var accepted = 0
    var failure: Option[(Blacklist.BlacklistReason, String)] = None
    while failure.isEmpty && accepted < usable.size do
      val header = usable(accepted)
      if header.parentHash != parent.hash then
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: header ${header.number} from peer ${peer.id} does not " +
            "name the previous header as its parent"
        )
        failure = Some((ErrorInBlockHeaders, HeaderChainCheck.ParentLinkReason))
      else if HeaderChainCheck.offTheCutoff(header, cutoff) then
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: header ${header.number} (${header.hashAsHexString}) " +
            s"from peer ${peer.id} is not the configured history cutoff's block " +
            s"(${cutoff.fold("")(_.describe)}); rejecting its response and blacklisting the peer"
        )
        failure = Some((BlockHeaderValidationFailed, HeaderChainCheck.HistoryCutoffReason))
      else
        val seal = checkSeal(accepted, parentWeight)
        headerChainCheck.checkLinked(header, parent, parentWeight, seal) match
          case Left(error) =>
            log.warn(
              s"${HeaderChainCheck.LogTag} Chain download: header ${header.number} (${header.hashAsHexString}) " +
                s"from peer ${peer.id} failed validation ($error, seal checked: $seal); rejecting " +
                s"its response of ${usable.size} header(s) from block ${usable.head.number} and blacklisting " +
                s"the peer for ${BlockHeaderValidationFailed.duration(syncConfig.blacklistDuration)}"
            )
            failure = Some((BlockHeaderValidationFailed, HeaderChainCheck.rejectionReason(error)))
          case Right(_) =>
            parent = header
            parentWeight = parentWeight.increase(header)
            accepted += 1
    CheckedRun(accepted, parentWeight, failure)

  // ── A chain that does not follow the tip (B-1166) ──────────────────────────────────────────────────────────────────

  /** Whether `usable`, which does not follow the tip, is a reason to compare its peer's chain with the stored one: the
    * chain is chosen by weight, bodies and receipts are still held back (none belongs to a header that may be
    * replaced), and the response is itself a chain that ends in a sealed header. Anything else is the peer's fault, as
    * before.
    */
  private def comparesForks(usable: IndexedSeq[BlockHeader]): Boolean =
    headerChainCheck.choosesByWeight && bodiesReceiptsDeferred &&
      HeaderForkProbe.isRun(usable, usable.head.number.value) &&
      headerChainCheck.validateHeaderOnly(usable.last).isRight

  /** `peer`'s headers do not follow the tip, and nothing says yet whose chain is the wrong one: nobody is blamed. The
    * peer's chain is compared with the stored one.
    */
  private def forkFound(peer: Peer, tip: BlockHeader, usable: IndexedSeq[BlockHeader]): Unit =
    dropHeldFrom(peer.id)
    if !headerExcluded(peer.id) then
      log.info(
        s"${HeaderChainCheck.LogTag} Chain download: header ${usable.head.number} from peer ${peer.id} does not " +
          s"follow the stored tip ${tip.idTag}; comparing the two chains by their proof of work"
      )
      forkProbes :+= HeaderForkProbe.begin(peer, tip, ofTheTarget = false)

  /** Send the fork probes' next requests, the peer asked longest ago first, in up to half of the request slots: peers
    * that lie about their chain do not take the download's others. A probe ends when its peer is gone or has used up
    * its limits.
    */
  private def dispatchForkProbes(): Unit =
    if targetCheck.exists(nowMs() >= _.untilMs) then answerTargetCheck(decided = false)
    if forkProbes.nonEmpty || targetCheck.nonEmpty then
      val peers = peersToDownloadFrom
      forkProbes = forkProbes.filter(probe => peers.contains(probe.peer.id))
      forkProbes
        .filter(probe => probe.expired && !requestInFlight(probe.peer.id))
        .foreach(passOver(_, "the peer did not show its chain within its limits"))
      beginTargetCheck(peers)
      val inFlight = requestsInFlight
      val slots = (maxConcurrentRequests - inFlight)
        .min((maxConcurrentRequests / 2).max(1) - headerRequestPeers.valuesIterator.count(_.use == HeaderUse.Probe))
      val asked = forkProbes.filterNot(probe => requestInFlight(probe.peer.id)).take(slots.max(0))
      asked.foreach { probe =>
        endProbe(probe.peer.id)
        forkProbes :+= probe.copy(requests = probe.requests + 1)
        requestHeaders(probe.peer, probe.next, syncConfig.blockHeadersPerRequest, nowMs(), HeaderUse.Probe)
      }

  private def requestInFlight(peerId: PeerId): Boolean =
    headerRequestPeers.contains(peerId) || bodyRequestPeers.contains(peerId) || receiptRequestPeers.contains(peerId)

  private def storedTip: Option[BlockHeader] =
    tipHash.flatMap(h => blockchainReader.getBlockHeaderByHash(BlockHash(h)))

  /** Ask every peer about the header at the target: the first whose chain decides it answers the check, and only the
    * time limit ends it without an outcome.
    */
  private def beginTargetCheck(peers: Map[PeerId, PeerWithInfo]): Unit =
    targetCheck.foreach { check =>
      if !headerChainCheck.choosesByWeight || !bodiesReceiptsDeferred then answerTargetCheck(decided = false)
      else
        // below the target there is nothing to check yet: the download goes on, within the time limit
        storedTip.filter(_.number.value >= targetBlock).foreach { stored =>
          val next = peers.valuesIterator
            .map(_.peer)
            .filter(p =>
              !check.asked.contains(p.id) && !headerExcluded(p.id) && !p.nodeId.exists(snapServerPeerNodeIds.contains)
            )
            .toVector
          targetCheck = Some(check.copy(asked = check.asked ++ next.map(_.id)))
          forkProbes ++= next.map(HeaderForkProbe.begin(_, stored, ofTheTarget = true))
        }
    }

  private def answerTargetCheck(decided: Boolean): Unit =
    targetCheck.foreach(_.replyTo ! TargetChecked(decided))
    targetCheck = None
    forkProbes = forkProbes.filterNot(_.ofTheTarget)

  /** The stored chain from block `from` up to the tip, by parent hash (never by the number index, which others write).
    * None when a header on the way is not stored, or the tip is more than twice the deepest probe above `from`.
    */
  private def storedChainFrom(from: BigInt): Option[Vector[BlockHeader]] =
    def loop(header: BlockHeader, above: List[BlockHeader]): Option[List[BlockHeader]] =
      if header.number.value == from then Some(header :: above)
      else
        blockchainReader.getBlockHeaderByHash(header.parentHash) match
          case Some(parent) if parent.number.value == header.number.value - 1 => loop(parent, header :: above)
          case _                                                              => None
    storedTip
      .filter(tip => tip.number.value >= from && tip.number.value - from <= 2 * HeaderForkProbe.Depths.last)
      .flatMap(loop(_, Nil))
      .map(_.toVector)

  /** A fork probe's answer: deeper while the peer's run does not join the stored chain, then its headers above the fork
    * point, checked with every seal up to the one that makes them heavier (and on a sample after it).
    */
  private def handleForkProbe(probe: HeaderForkProbe, range: HeaderRange, run: IndexedSeq[BlockHeader]): Unit =
    val peer = probe.peer
    if run.size > range.limit || !HeaderForkProbe.isRun(run, range.start) then
      log.warn(
        s"${HeaderChainCheck.LogTag} Chain download: the headers from block ${range.start} that peer ${peer.id} sent " +
          "are not a chain (numbers or parent hashes do not follow); blacklisting the peer"
      )
      endProbe(peer.id)
      rejectPeer(peer, ErrorInBlockHeaders, HeaderChainCheck.ParentLinkReason)
    else
      probe.branch match
        case Some(branch) if run.head.parentHash != branch.tip.hash =>
          // The peer has reorganised since its last answer: no fault of its own.
          updateProbe(probe.again)
        case Some(branch) => extendBranch(probe, branch, run)
        case None =>
          storedChainFrom(range.start - 1) match
            case None => passOver(probe, "the stored chain has gone on far past the fork")
            case Some(ours) if ours.head.hash != run.head.parentHash => probeDeeper(probe, range, run)
            case Some(ours) =>
              blockchainReader.getChainWeightByHash(ours.head.hash) match
                case None => passOver(probe, s"no chain weight is stored for ${ours.head.idTag}")
                case Some(weight) =>
                  val above = ours.tail.map(_.hash)
                  extendBranch(probe, HeaderForkProbe.Branch(ours.head, Vector.empty, ours.head, weight, above), run)

  /** The run does not stand on the stored chain. Its seals are sampled, so that a peer cannot make a probe go on with
    * headers nobody mined.
    */
  private def probeDeeper(probe: HeaderForkProbe, range: HeaderRange, run: IndexedSeq[BlockHeader]): Unit =
    // no target: a sample of the run, and its last header
    val sampled = run.zip(headerChainCheck.sealPositions(run, BigInt(Long.MaxValue)))
    sampled.iterator
      .collect { case (header, true) => headerChainCheck.validateHeaderOnly(header) }
      .collectFirst { case Left(error) => error } match
      case Some(error) =>
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: a header from block ${range.start} on from peer " +
            s"${probe.peer.id} failed validation ($error); blacklisting the peer"
        )
        endProbe(probe.peer.id)
        rejectPeer(probe.peer, BlockHeaderValidationFailed, HeaderChainCheck.rejectionReason(error))
      case None if range.start == 1 =>
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: block 1 from peer ${probe.peer.id} is not on this chain's genesis"
        )
        endProbe(probe.peer.id)
        rejectPeer(probe.peer, ErrorInBlockHeaders, HeaderChainCheck.ParentLinkReason)
      case None =>
        probe.deeper match
          case Some(deeper) => updateProbe(deeper)
          case None =>
            log.error(
              s"${HeaderChainCheck.LogTag} Chain download: peer ${probe.peer.id}'s chain has no block in common with " +
                s"the stored one within ${HeaderForkProbe.Depths.last} blocks below ${probe.tip.idTag}. If every peer's " +
                "is so, the stored headers are of another chain and the download cannot go on"
            )
            passOver(probe, s"it parts from the stored chain more than ${HeaderForkProbe.Depths.last} blocks down")

  /** The next headers of a branch that has joined the stored chain. While they do not decide, the peer is asked for the
    * ones after them until it has none: a server may send fewer than it was asked for.
    */
  private def extendBranch(
      probe: HeaderForkProbe,
      joined: HeaderForkProbe.Branch,
      answer: IndexedSeq[BlockHeader]
  ): Unit =
    val peer = probe.peer
    // Above the target, the seals on the stored header there are what a check of the target asks for: all are checked.
    val (before, run) = joined.past(answer, Option.when(probe.ofTheTarget)(targetBlock))
    val stored = tipHash.flatMap(h => blockchainReader.getChainWeightByHash(BlockHash(h))).getOrElse(ChainWeight.zero)
    val toBeat = adoptedWeight.fold(stored)(adopted => if adopted > stored then adopted else stored)
    // The highest block whose seal is checked whatever the branch weighs: what decides the header at the target.
    val decidedAt = if probe.ofTheTarget then targetBlock + HeaderForkProbe.TargetConfirmations else BigInt(0)
    // After what decides it, the headers that may be stored are checked like any response's; those above the target are
    // not stored, and nothing is concluded from them.
    val sampled = headerChainCheck.sealPositions(run, targetBlock)
    var decidedWeight = before.weight
    val checked = checkRun(peer, run, before.tip, before.weight, appStateStorage.getHistoryCutoff()) { (i, weight) =>
      val decides = weight <= toBeat || run(i).number.value <= decidedAt
      if decides then decidedWeight = weight.increase(run(i))
      decides || (sampled(i) && run(i).number.value <= targetBlock)
    }
    checked.failure match
      case Some((reason, metricReason)) =>
        endProbe(peer.id)
        rejectPeer(peer, reason, metricReason)
      case None =>
        val branch = before.extended(run, checked.weight)
        val farEnough = branch.tip.number.value >= decidedAt
        if farEnough && probe.ofTheTarget && branch.forkPoint.number.value >= targetBlock then
          log.info(
            s"${HeaderChainCheck.LogTag} Chain download: peer ${peer.id} holds the stored header at the target " +
              s"$targetBlock and ${branch.tip.number.value - targetBlock} sealed block(s) on it"
          )
          answerTargetCheck(decided = true)
        else if farEnough && branch.weight > toBeat then adoptBranch(probe, branch, decidedWeight)
        else if branch.headers.size <= HeaderForkProbe.Depths.last then
          updateProbe(probe.copy(branch = Some(branch), next = branch.tip.number.value + 1))
          // The headers the probes hold together: past the limit the longest branch goes, which costs the most work to
          // make, and which an honest peer needs only against a stored fork as long.
          def held(p: HeaderForkProbe): Int = p.branch.fold(0)(_.headers.size)
          if forkProbes.iterator.map(held).sum > ChainDownloader.ProbedHeadersLimit then
            passOver(forkProbes.maxBy(held), "the branches being compared hold too many headers")
        else passOver(probe, s"it does not have more proof of work after ${branch.headers.size} blocks")

  /** The probe ends with the stored chain kept: its peer is on another one, honestly, and is not asked for a while. A
    * peer asked about the target has served nothing that did not fit, and is not passed over.
    */
  private def passOver(probe: HeaderForkProbe, why: String): Unit =
    log.info(
      s"${HeaderChainCheck.LogTag} Chain download: keeping the stored chain (tip at $bestHeaderNumber), not peer " +
        s"${probe.peer.id}'s: $why"
    )
    if !probe.ofTheTarget then
      offBranchPeers += probe.peer.id -> (nowMs() + OffBranchHeaderBackoff.toMillis)
      dropHeldFrom(probe.peer.id)
    endProbe(probe.peer.id)

  /** Replace the stored headers above the branch's fork point with the branch's, up to the target, in one write: the
    * headers with their weights, the cursor and the tip hash, the target's hash (removed when the branch ends below
    * it), and the body and receipt cursors lowered to the fork point where they are above it. A kill leaves the old
    * chain or the new one. The headers replaced stay stored by hash; where the branch is the shorter one, the number
    * index names them above the new tip until the download passes, as after a rewind.
    */
  private def adoptBranch(probe: HeaderForkProbe, branch: HeaderForkProbe.Branch, decidedWeight: ChainWeight): Unit =
    val fork = branch.forkPoint
    val run = branch.headers.takeWhile(_.number.value <= targetBlock)
    endProbe(probe.peer.id)
    // B-307: a sync bound to a branch takes no other, whatever it weighs (its peer is then passed over there)
    if run.nonEmpty && !offTheRequiredBranch(probe.peer, run) then
      blockchainReader.getChainWeightByHash(fork.hash).foreach { forkWeight =>
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: peer ${probe.peer.id}'s chain has more proof of work than the " +
            s"stored one, whose headers ${fork.number.value + 1}..$bestHeaderNumber were not canonical; replacing them " +
            s"with ${run.size} header(s) above ${fork.idTag}"
        )
        def lowered(cursor: BigInt, put: BigInt => DataSourceBatchUpdate): DataSourceBatchUpdate =
          if cursor > fork.number.value then put(fork.number.value) else appStateStorage.emptyBatchUpdate
        val weights = run.scanLeft(forkWeight)((weight, header) => weight.increase(header)).tail
        val target = run.last.number.value == targetBlock
        // One array of updates: `and` copies both of its sides, and a branch may have thousands of headers.
        // The fork point is among them for its entry in the number index, as after a rewind.
        val headers = ((fork -> forkWeight) +: run.zip(weights)).flatMap { case (header, weight) =>
          blockchainWriter.storeBlockHeader(header).updates ++
            blockchainWriter.storeChainWeight(header.hash, weight).updates
        }
        DataSourceBatchUpdate(appStateStorage.emptyBatchUpdate.dataSource, headers.toArray)
          .and(appStateStorage.putBackfillBestHeader(run.last.number.value))
          .and(appStateStorage.putBackfillBestHeaderHash(run.last.hash.value))
          .and(
            if target then appStateStorage.putBackfillTargetHash(run.last.hash.value)
            else appStateStorage.removeBackfillTargetHash()
          )
          .and(lowered(appStateStorage.getBackfillBestBody(), appStateStorage.putBackfillBestBody))
          .and(lowered(appStateStorage.getBackfillBestReceipt(), appStateStorage.putBackfillBestReceipt))
          .commit()
        headersDownloaded += run.size
        bestHeaderNumber = run.last.number.value
        tipHash = Some(run.last.hash.value)
        adoptedWeight = Some(decidedWeight)
        resetHeaderWindow()
        bodiesQueue = Vector.empty
        receiptsQueue = Vector.empty
        if probe.ofTheTarget then answerTargetCheck(decided = true)
        else targetCheck = targetCheck.map(_.copy(asked = Set.empty)) // the header at the target is another now
      }

  // ── A chain that does not follow the tip, where headers carry no seal (B-1231) ─────────────────────────────────────

  /** Whether `usable`, which does not follow the tip, is a reason to ask the peers which chain is right: the consensus
    * layer chose the pivot, bodies and receipts are still held back, and the response is itself a chain. Anything else
    * is the peer's fault, as before.
    */
  private def votesOnForks(usable: IndexedSeq[BlockHeader]): Boolean =
    headerChainCheck.trustsPinnedPivot && bodiesReceiptsDeferred &&
      HeaderForkProbe.isRun(usable, usable.head.number.value)

  /** `peer`'s headers do not follow the tip: nobody is blamed, and the peers vote on the tip. This peer is asked for
    * nothing else until they have.
    */
  private def forkDisputed(peer: Peer, tip: BlockHeader, usable: IndexedSeq[BlockHeader]): Unit =
    dropHeldFrom(peer.id)
    notAskedFor(peer.id, DissentBackoff)
    if !dissenters.exists(_.id == peer.id) then dissenters :+= peer
    if forkSearch.isEmpty then
      log.info(
        s"${HeaderChainCheck.LogTag} Chain download: header ${usable.head.number} from peer ${peer.id} does not " +
          s"follow the stored tip ${tip.idTag}; asking the peers which chain they hold"
      )
      if !beginForkSearch(tip) then log.debug("Chain download: no peer to ask which chain is right")

  private def notAskedFor(peerId: PeerId, duration: FiniteDuration): Unit =
    offBranchPeers += peerId -> (nowMs() + duration.toMillis)

  /** Do not ask `peer`, which served or insisted on headers found wrong, for headers for a while, nor another peer of
    * its network, unless only such peers are left (`networkOffBranch`).
    */
  private def notAskedForNetworkOf(peer: Peer): Unit =
    offBranchNetworks += HeaderForkSearch.networkOf(peer) -> (nowMs() + OffBranchHeaderBackoff.toMillis)

  /** The peer that served the stored header at `height`, if it is remembered. */
  private def serverOf(height: BigInt): Option[Peer] =
    servedRanges.reverseIterator.collectFirst { case (from, to, peer) if from <= height && height <= to => peer }

  /** Rewind to `forkPoint` as SNAP finalisation asks. Where that is the block at which the stored chain leaves the
    * pinned pivot's, the peer that served the header above it is not asked again for a while.
    */
  private def rewindAt(forkPoint: BlockHeader, replyTo: TypedActorRef[Rewound]): Unit =
    val server = if forkPoint.number.value > 0 then serverOf(forkPoint.number.value + 1) else None
    rewindTo(forkPoint)
    server.foreach(notAskedForNetworkOf)
    replyTo ! Rewound(forkPoint.number.value)

  /** Begin a search at the stored `tip`: false when there is no peer to ask. */
  private def beginForkSearch(tip: BlockHeader): Boolean =
    val voters = votersAt(tip.number.value, _ => true)
    if voters.nonEmpty then beginRound(HeaderForkSearch.begin(tip.number.value, tip.hash, voters))
    voters.nonEmpty

  /** The peers to ask for the header at `height`: chosen at random, one of each network, from those that `may` vote and
    * do not say that their chain ends below it. Those not asked for headers at present are among them.
    */
  private def votersAt(height: BigInt, may: PeerId => Boolean): Set[PeerId] =
    val peers = peersToDownloadFrom.valuesIterator
      .filter(p => may(p.peer.id) && rangeOf(p).forall(_._2 >= height))
      .map(_.peer)
      .filterNot(_.nodeId.exists(snapServerPeerNodeIds.contains))
      .toVector
    HeaderForkSearch.voters(scala.util.Random.shuffle(peers))

  private def beginRound(search: HeaderForkSearch): Unit =
    forkRoundStartMs = nowMs()
    forkSearch = Some(search)

  /** SNAP finalisation found that the stored header at the pivot is not the pinned one, and no common header: it asks
    * for a rewind to genesis. One peer that ended the download in headers of its own is enough for that, so where the
    * chain leaves the peers' is searched for first. The tip needs no vote: it descends from the wrong header. The next
    * dispatch with peers begins the search, and one that too few peers answer begins again (`SearchAgain`): the header
    * chain is not discarded because nobody could be asked. The hold's stall restart ends the wait. True when the rewind
    * waits for the search.
    */
  private def searchBeforeRewind(forkPoint: BlockHeader, replyTo: TypedActorRef[Rewound]): Boolean =
    val searches = forkPoint.number.value == 0 && bestHeaderNumber > 0 && headerChainCheck.trustsPinnedPivot &&
      bodiesReceiptsDeferred && rewindSearches < MaxRewindSearches
    storedTip.filter(_ => searches) match
      case None => false
      case Some(_) =>
        rewindSearches += 1
        log.info(
          s"${HeaderChainCheck.LogTag} Chain download: asking the peers where the stored chain (tip at " +
            s"$bestHeaderNumber) leaves theirs, before it is discarded from genesis"
        )
        pendingRewind = Some(PendingRewind(forkPoint, replyTo))
        forkSearch = None // the tip is known to be wrong: no vote on it is needed
        searchAgainMs = nowMs()
        true

  /** Send the fork search's requests, one header each, and go on with it when its round is over. */
  @tailrec
  private def dispatchForkSearch(): Unit =
    forkSearch match
      case None if pendingRewind.isDefined && nowMs() >= searchAgainMs && peersToDownloadFrom.nonEmpty =>
        storedTip match
          case Some(tip) => take(HeaderForkSearch.below(tip.number.value, tip.hash))
          case None      => endForkSearch(None, "the stored tip is not found")
        if forkSearch.isDefined then dispatchForkSearch()
      case None if pendingRewind.isDefined && peersToDownloadFrom.isEmpty =>
        if nowMs() - noPeersSaidMs >= NoPeersSaidEvery.toMillis then
          noPeersSaidMs = nowMs()
          log.warn(
            s"${HeaderChainCheck.LogTag} Chain download: no peer is connected to ask where the stored chain (tip at " +
              s"$bestHeaderNumber) leaves theirs; waiting for one"
          )
      case None => ()
      case Some(before) =>
        val peers = peersToDownloadFrom
        def votes(peerId: PeerId): Boolean = headerRequestPeers.get(peerId).exists(_.use == HeaderUse.Vote)
        val search = before.keeping(peers.contains, votes)
        val now = search.toAsk.filterNot(requestInFlight).take(VoteSlots - search.asked.size)
        now.foreach(id => requestHeaders(peers(id).peer, search.at, 1, nowMs(), HeaderUse.Vote))
        val sent = now.foldLeft(search)(_.sent(_))
        val late = nowMs() - forkRoundStartMs >= HeaderForkSearch.RoundLimit.toMillis
        val round = if late then sent.closed else sent
        forkSearch = Some(round)
        if round.roundOver then
          forkSearch = None
          take(round.settle)
          dispatchForkSearch()

  /** Go on with the fork search as `step` says. */
  private def take(step: HeaderForkSearch.Step): Unit =
    import HeaderForkSearch.Step
    step match
      case Step.Ask(next, height) =>
        blockchainReader.getBlockHeaderByNumber(height) match
          case Some(stored) => beginRound(next.round(height, stored.hash, votersAt(height, next.mayVote(_, height))))
          case None         => endForkSearch(None, s"no header is stored at block $height")
      case Step.Kept(true) =>
        dissenters.foreach(notAskedForNetworkOf)
        endForkSearch(None, "most peers hold its tip")
      case Step.Kept(false) => endForkSearch(None, "as many peers hold its tip as another")
      case Step.Undecided if pendingRewind.isDefined =>
        searchAgainMs = nowMs() + SearchAgain.toMillis
        log.info(
          s"${HeaderChainCheck.LogTag} Chain download: too few peers answered to say where the stored chain leaves " +
            s"theirs; asking again in $SearchAgain"
        )
      case Step.Undecided => endForkSearch(None, "too few peers answered")
      case Step.ForkAt(height, exact) =>
        storedForkPoint(height) match
          case Some(fork) if exact => endForkSearch(Some(fork), "most peers hold another chain above it", exact)
          case Some(fork)          => endForkSearch(Some(fork), "too few peers answered to say where above it", exact)
          case None => endForkSearch(None, s"the stored headers at blocks $height and ${height + 1} do not link")

  /** The stored header at `height`, found by number, where the stored header above it names it as its parent. The
    * number index has other writers, and entries of discarded headers above the tip.
    */
  private def storedForkPoint(height: BigInt): Option[BlockHeader] =
    for
      header <- blockchainReader.getBlockHeaderByNumber(height)
      above <- blockchainReader.getBlockHeaderByNumber(height + 1)
      if above.parentHash == header.hash && height < bestHeaderNumber
      _ <- blockchainReader.getChainWeightByHash(header.hash)
    yield header

  /** The search is over. With a fork point, the stored headers above it are discarded; the peers that did not follow
    * them were right and are asked again, and the one that served the first of them is not for a while. Without one the
    * stored chain stays, unless finalisation has shown it wrong: it then goes back to genesis.
    */
  private def endForkSearch(forkPoint: Option[BlockHeader], why: String, exact: Boolean = false): Unit =
    val rewind = pendingRewind
    (forkPoint, rewind) match
      case (Some(fork), _) =>
        val server = if exact then serverOf(fork.number.value + 1) else None
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: the stored chain leaves the peers' above ${fork.idTag}: $why" +
            server.fold("")(p => s". Peer ${p.id} served its first header there")
        )
        dissenters.foreach(p => offBranchPeers -= p.id)
        rewindTo(fork)
        server.foreach(notAskedForNetworkOf)
        rewind.foreach(_.replyTo ! Rewound(fork.number.value))
      case (None, Some(PendingRewind(genesis, replyTo))) =>
        log.warn(s"${HeaderChainCheck.LogTag} Chain download: no fork point found ($why); going back to genesis")
        rewindTo(genesis)
        replyTo ! Rewound(genesis.number.value)
      case (None, None) =>
        log.info(
          s"${HeaderChainCheck.LogTag} Chain download: keeping the stored chain (tip at $bestHeaderNumber): $why"
        )
    dissenters = Vector.empty
    pendingRewind = None

  /** Blacklist the peer that served a rejected response, for the reason's duration. A header that failed validation
    * also goes to the node's shared sync blacklist (`sharedBlacklist`), so the rest of sync stops asking that peer too:
    * a header that fails the block-import rules is not a transient fault, and this download blacklists any peer for it,
    * whatever its standing. A broken parent link (a fork, a reorg) stays in this download's own list.
    */
  private def rejectPeer(peer: Peer, reason: Blacklist.BlacklistReason, metricReason: String): Unit =
    SNAPSyncMetrics.incrementHeaderRejected(metricReason, HeaderChainCheck.Phase.HeaderDownload)
    val duration = reason.duration(syncConfig.blacklistDuration)
    blacklist.add(peer.id, duration, reason)
    if reason == BlockHeaderValidationFailed then sharedBlacklist.foreach(_.add(peer.id, duration, reason))
    dropHeldFrom(peer.id)

  /** Settle the tip after (re)computing `bestHeaderNumber`: the stored header at that height, by the recorded tip hash
    * when it names one, else through the number index (a datadir whose headers predate the recorded hash).
    *
    * Before the SNAP hand-off on a validated chain (bodies still held for finalisation, which anchors the pivot to
    * these headers), two repairs:
    *   - headers stored without a valid recorded tip are downloaded again from genesis: a missing tip means a build
    *     that did not validate them stored them; a recorded tip that names no stored header at the cursor means the
    *     record cannot be trusted (logged as an ERROR). The header, body and receipt cursors are reset in one write.
    *   - when the number index does not name the recorded tip at the tip's height (another header, or no entry), the
    *     entry is put back to the downloaded header.
    * Elsewhere (the parent-link-only check on ETH, and after the hand-off) neither runs.
    */
  private def establishTip(): Unit =
    val anchoring = headerChainCheck.validatesChain && bodiesReceiptsDeferred
    val recordedHash = appStateStorage.getBackfillBestHeaderHash()
    def recordedTip: Option[BlockHeader] =
      recordedHash
        .flatMap(h => blockchainReader.getBlockHeaderByHash(BlockHash(h)))
        .filter(_.number.value == bestHeaderNumber)
    if anchoring && bestHeaderNumber > 0 && recordedTip.isEmpty then
      recordedHash match
        case None =>
          log.warn(
            s"${HeaderChainCheck.LogTag} Chain download: the $bestHeaderNumber headers stored before a validated tip was " +
              "recorded are downloaded again from genesis, so that every stored header is validated against its parent"
          )
        case Some(h) =>
          val found = blockchainReader
            .getBlockHeaderByHash(BlockHash(h))
            .fold("is not stored")(header => s"names block ${header.number}")
          log.error(
            s"${HeaderChainCheck.LogTag} Chain download: the recorded tip ${ByteStringUtils.hash2string(h)} $found, not " +
              s"block $bestHeaderNumber (the cursor); downloading the header chain again from genesis"
          )
      appStateStorage
        .putBackfillBestHeader(0)
        .and(appStateStorage.putBackfillBestBody(0))
        .and(appStateStorage.putBackfillBestReceipt(0))
        .and(appStateStorage.removeBackfillTargetHash())
        .commit()
      bestHeaderNumber = 0
    val byRecord = recordedTip
    val byIndex = blockchainReader.getBlockHeaderByNumber(bestHeaderNumber)
    if anchoring then
      byRecord.filterNot(tip => byIndex.exists(_.hash == tip.hash)).foreach { tip =>
        log.warn(
          s"${HeaderChainCheck.LogTag} Chain download: the number index names " +
            s"${byIndex.fold("no header")(_.hashAsHexString)} at block $bestHeaderNumber, not the downloaded header " +
            s"${tip.hashAsHexString}; restoring the entry"
        )
        blockchainWriter.storeBlockHeader(tip).commit()
      }
    tipHash = byRecord.orElse(byIndex).map(_.hash.value)

  /** [[RewindTo]]: make `forkPoint`, a stored header of this chain, the tip, so the headers above it are downloaded
    * again. One write: the header cursor and the tip hash, the target hash removed (it named a header above the fork
    * point), the fork point's number→hash index entry put back (so a restart before the download passes it again finds
    * it at its height), and the body and receipt cursors lowered to the fork point where they are above it. The body
    * and receipt queues are dropped and the lazy scan clamped (they are rebuilt from the cursors). A header response
    * still in flight is matched against the new tip like any other. A fork point at or above the cursor changes
    * nothing.
    *
    * Only SNAP finalisation's header hold sends it, and the hold keeps bodies and receipts deferred: no body or receipt
    * above the fork point has been fetched, and on a restart [[findBestStoredHeader]] trusts the cursor without
    * scanning the number index above it. Sent at any other time, it is refused (an ERROR), and still answered.
    */
  private def rewindTo(forkPoint: BlockHeader): Unit =
    val n = forkPoint.number.value
    if !bodiesReceiptsDeferred then
      log.error(
        s"${HeaderChainCheck.LogTag} Chain download: not rewinding to ${forkPoint.idTag}: bodies and receipts are no " +
          "longer deferred, and a rewind is only valid during SNAP finalisation's header hold"
      )
    else if n < bestHeaderNumber then
      log.warn(
        s"${HeaderChainCheck.LogTag} Chain download: discarding the stored headers ${n + 1}..$bestHeaderNumber above " +
          s"${forkPoint.idTag} and downloading them again"
      )
      def lowered(cursor: BigInt, put: BigInt => DataSourceBatchUpdate): DataSourceBatchUpdate =
        if cursor > n then put(n) else appStateStorage.emptyBatchUpdate
      appStateStorage
        .putBackfillBestHeader(n)
        .and(appStateStorage.putBackfillBestHeaderHash(forkPoint.hash.value))
        .and(appStateStorage.removeBackfillTargetHash())
        .and(blockchainWriter.storeBlockHeader(forkPoint))
        .and(lowered(appStateStorage.getBackfillBestBody(), appStateStorage.putBackfillBestBody))
        .and(lowered(appStateStorage.getBackfillBestReceipt(), appStateStorage.putBackfillBestReceipt))
        .commit()
      bestHeaderNumber = n
      tipHash = Some(forkPoint.hash.value)
      adoptedWeight = None
      resetHeaderWindow()
      bodiesQueue = Vector.empty
      receiptsQueue = Vector.empty
      scanPos = scanPos.min(n)
      scanLimit = scanLimit.min(n)

  /** The range a peer advertised when the request now answered was sent to it, taken out of the record. */
  private def takeSentRange(forBodies: Boolean, peerId: PeerId): Option[(BigInt, BigInt)] =
    if forBodies then
      val sent = bodyRangeSent.getOrElse(peerId, None)
      bodyRangeSent -= peerId
      sent
    else
      val sent = receiptRangeSent.getOrElse(peerId, None)
      receiptRangeSent -= peerId
      sent

  /** What an answer of nothing to a request for bodies or receipts costs the peer (B-552, spec 018 C9a).
    *
    * Only a peer that advertised a range, was asked for blocks inside it, and still advertises the same range is
    * blamed: it said it held them. That peer is blacklisted, as before (`blame`). Any other is passed over for these
    * hashes for `lackingBackoff`, and asked for others: an eth/68 peer advertises no range, so its empty answer proves
    * nothing (a go-ethereum node run with `--history.chain=postmerge` answers empty for pre-merge blocks); a peer whose
    * range moved since the request (it pruned meanwhile, or has gone from the peer list) had the blocks when it said
    * so. The entry lapses, so that a peer that was only behind is asked again (go-ethereum `MarkLacking`).
    */
  private def handleEmptyReply(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      sentRange: Option[(BigInt, BigInt)],
      forBodies: Boolean,
      what: String,
      blame: => Blacklist.BlacklistReason
  ): Unit =
    if sentRange.isEmpty then settleEmptyReply(peer, requestedHashes, sentRange, None, forBodies, what, blame)
    else
      // The peer-list copy here is as old as the last refresh, and a peer that pruned since would be blamed for it. The
      // range is read live instead: the peer list is asked for again, and the answer decides (resolveEmptyReplies).
      // NetworkPeerManagerActor takes a BlockRangeUpdate before it takes this ask, so the answer holds every update the
      // peer sent before its empty reply. Until then the request stays in flight, so the peer is not asked again, the
      // hashes are not queued, and the download does not end.
      if forBodies then bodyRequestPeers += (peer.id -> (peer, requestedHashes))
      else receiptRequestPeers += (peer.id -> (peer, requestedHashes))
      askForPeerList()
      pendingEmptyReplies :+= PendingEmptyReply(
        peer,
        requestedHashes,
        sentRange,
        forBodies,
        what,
        () => blame,
        peerListRepliesDue
      )

  /** Ask for the peer list. The replies come in the order asked, so a count of the ones due says which one answers a
    * given ask.
    */
  private def askForPeerList(): Unit =
    peerListRepliesDue += 1
    networkPeerManager ! NetworkPeerManagerActor.GetHandshakedPeersCmd(handshakedPeersAdapter)

  /** A peer list has come in: settle each empty reply that waited for it. */
  private def resolveEmptyReplies(): Unit =
    if pendingEmptyReplies.nonEmpty then
      val (ready, waiting) =
        pendingEmptyReplies.map(p => p.copy(repliesToWait = p.repliesToWait - 1)).partition(_.repliesToWait <= 0)
      pendingEmptyReplies = waiting
      ready.foreach { p =>
        if p.forBodies then bodyRequestPeers -= p.peer.id else receiptRequestPeers -= p.peer.id
        val live = peerListHelper.handshakedPeers.get(p.peer.id).flatMap(rangeOf)
        settleEmptyReply(p.peer, p.hashes, p.sentRange, live, p.forBodies, p.what, p.blame())
      }
      if ready.nonEmpty then scheduleDispatch(200.millis)

  /** Re-queue the hashes of an empty reply, and blame the peer or pass it over. `currentRange` is the peer's range now.
    */
  private def settleEmptyReply(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      sentRange: Option[(BigInt, BigInt)],
      currentRange: Option[(BigInt, BigInt)],
      forBodies: Boolean,
      what: String,
      blame: => Blacklist.BlacklistReason
  ): Unit =
    if forBodies then bodiesQueue = requestedHashes.toVector ++ bodiesQueue
    else receiptsQueue = requestedHashes.toVector ++ receiptsQueue
    if sentRange.isDefined && sentRange == currentRange then blacklist.add(peer.id, syncConfig.blacklistDuration, blame)
    else
      lacking.mark(peer.id, requestedHashes)
      log.debug(
        "Chain download: peer {} answered with no {} for {} block(s) (range sent under {}, now {}): passed over for " +
          "them for {}, not blacklisted",
        peer.id,
        what,
        requestedHashes.size,
        sentRange,
        currentRange,
        lackingBackoff
      )

  private def handleBodies(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      bodies: Seq[BlockBody],
      sentRange: Option[(BigInt, BigInt)]
  ): Unit =
    if bodies.isEmpty then
      handleEmptyReply(
        peer,
        requestedHashes,
        sentRange,
        forBodies = true,
        "bodies",
        EmptyBlockBodies(requestedHashes.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}"))
      )
    else
      val (toRequeue, unmatchedError) = storeBodiesAndAdvanceCursor(requestedHashes, bodies)
      unmatchedError match
        case Some(error) => rejectMismatchedBodies(peer, toRequeue, error)
        case None        => if toRequeue.nonEmpty then bodiesQueue = toRequeue.toVector ++ bodiesQueue
  // else bodies.isEmpty

  /** Matches `items` against `requestedHashes` as an ORDERED SUBSEQUENCE, not a strict 1:1 zip: each delivered item is
    * assigned to the next requested hash whose header it `validates` against, skipping over (not blacklisting) any
    * requested hash the peer had nothing for. Mirrors regular sync's
    * `BlockFetcherState.bodiesAreOrderedSubsetOfRequested` (BlockFetcherState.scala:216-229) and go-ethereum's own
    * server-side behavior — core-geth's `ServiceGetBlockBodiesQuery`/`ServiceGetReceiptsQuery` `continue` on a missing
    * entry rather than padding the response — so an honest peer that skips a block it doesn't have is never penalized
    * for it (#1, forge's review of #33/7f173d50b).
    *
    * "A reply is matched to the request by position" no longer means "same index": it means "the next request the item
    * satisfies", so a shorter-than-requested response no longer misaligns everything after the first gap.
    *
    * Returns the matched (hash, item) pairs in delivery order, and `Some(item)` only when a delivered item matches none
    * of the requested hashes remaining at that point — genuinely unrequested/wrong data, not an honest skip. Once that
    * happens, matching stops (nothing later in `items` is tried either — position is unrecoverable past a response that
    * doesn't correspond to what was asked for).
    */
  @annotation.nowarn("id=E029")
  // DEFERRED 2026-11-05 (spec 020 DC-4, see specs/020-scala-3-9-lts-migration/dc4-ledger.md): Scala 3.9 says this
  // match may not be exhaustive (counter-example `(_, Seq(_, _*))`). The cases look complete, so it may be a false
  // positive on `Seq()` / `+:`, but adding a case would be a behaviour change (DC-8): analysed in a follow-up (#1716).
  @tailrec
  private def matchOrderedSubsequence[Item](
      remainingHashes: Seq[ByteString],
      remainingItems: Seq[Item],
      validates: (BlockHeader, Item) => Boolean,
      matched: Vector[(ByteString, Item)] = Vector.empty
  ): (Vector[(ByteString, Item)], Option[Item]) =
    (remainingHashes, remainingItems) match
      case (_, Seq()) => (matched, None) // nothing left delivered; any remaining hashes simply weren't in this reply
      case (Seq(), unmatched +: _) => (matched, Some(unmatched)) // items remain, no hash left to try them against
      case (hash +: restHashes, item +: restItems) =>
        val ok = blockchainReader.getBlockHeaderByHash(BlockHash(hash)).exists(h => validates(h, item))
        if ok then matchOrderedSubsequence(restHashes, restItems, validates, matched :+ (hash -> item))
        else matchOrderedSubsequence(restHashes, remainingItems, validates, matched) // skip hash; retry item vs next

  /** A body counts as stored only when it is present AND its shape does not contradict its header
    * (`BlockBody.shapeMismatch`, O(1): no trie work, so it costs nothing over the read the presence check already did).
    * CQ-020-07: SNAP finalization once wrote an empty placeholder body for the pivot, and a presence-only check meant
    * the backfill never replaced it. A body this check rejects is fetched again and validated like any other.
    *
    * Unlike receipts (a raw presence check, `hasReceipts`), this has to decode the body when one is stored: the shape
    * check reads whether its transaction, ommer and withdrawal lists are empty, and the stored (boopickle) form only
    * says that after every transaction before them is read. An absent body costs only the read, and the scans call this
    * once per block above the body cursor (#1675).
    */
  private def bodyStoredFor(header: BlockHeader): Boolean =
    blockchainReader.getBlockBodyByHash(header.hash).exists(body => BlockBody.shapeMismatch(header, body).isEmpty)

  /** Advance the body backfill cursor only over the prefix that is actually contiguous on disk from `cursor+1` onward
    * (#33). Bodies are fetched by several concurrent peers and a failed batch is re-queued (7b7a61708), so batches
    * complete out of order: a batch that fills blocks far above the cursor can commit while a lower block's fetch is
    * still in flight or retrying. The old code advanced the cursor to `max(cursor, highest block number JUST stored)`,
    * so the cursor could sit above a gap — and findBestStoredHeader's restart rescan trusts everything at or below the
    * cursor as stored (`i > bodyFloor` is the only condition that triggers a presence check), so a gap below the cursor
    * was never re-queued after a crash and that body was lost for good.
    *
    * Scanning forward from `cursor+1` and stopping at the first missing body makes the cursor mean what the rescan
    * assumes: every block at or below it is stored. A crash between the store above and this call simply leaves the
    * cursor at its old (safe, possibly stale) value — never past a gap — so an old cursor written by a pre-#33 build,
    * or one left behind mid-crash, costs at most a few redundant re-fetches on restart, never data loss. In the common
    * case (single peer, in-order delivery) this scans exactly one block per call — but is NOT unbounded in general:
    * after a restart, findBestStoredHeader's rebuild scan now queues the lowest missing block first (ascending, see
    * below), so a long-already-stored run can become newly contiguous all at once. Bounded to `cursorScanCap` blocks
    * (and never past `targetBlock`) per call for that case (#33 follow-up) — a single actor message can only ever read
    * up to the cap, not the whole remaining chain; a later store call continues the scan from wherever this one
    * stopped.
    */
  private def advanceBodyCursor(): Unit =
    val current = appStateStorage.getBackfillBestBody()
    val limit = (current + cursorScanCap).min(targetBlock)
    var n = current + 1
    while n <= limit && blockchainReader
        .getBlockHeaderByNumber(n)
        .exists(bodyStoredFor)
    do n += 1
    if n - 1 > current then appStateStorage.putBackfillBestBody(n - 1).commit()

  /** Store received bodies whose transactions/ommers hash to their header (and pass validateHeaderAndBody's other
    * consensus checks — withdrawals presence/root, blob gas), then advance the body cursor over the contiguous run now
    * on disk (#18, #33). Reuses the SAME check block import makes (StdBlockValidator.validateHeaderAndBody) rather than
    * re-implementing it — the same call regular sync's BlockFetcherState.validateBodies makes via
    * blockValidator.validateHeaderAndBody (BlockFetcherState.scala:226).
    *
    * Matches `bodies` against `requestedHashes` as an ordered subsequence (matchOrderedSubsequence) rather than a
    * strict positional zip, so a peer that honestly skips a block it doesn't have shifts nothing — every match is
    * stored, and only the skipped-over (or never-reached) hashes are returned for re-queuing. Returns those hashes to
    * re-queue, and `Some(error)` only when a delivered body matches none of the remaining requested hashes — genuinely
    * wrong data, the caller's cue to blacklist.
    */
  private def storeBodiesAndAdvanceCursor(
      requestedHashes: Seq[ByteString],
      bodies: Seq[BlockBody]
  ): (Seq[ByteString], Option[StdBlockValidator.BlockError]) =
    val (matched, unmatchedBody) =
      matchOrderedSubsequence[BlockBody](
        requestedHashes,
        bodies,
        // The shape check is the same one bodyStoredFor applies on every scan: a body it would reject must never be
        // stored, or the backfill re-fetches it forever (e.g. a 3-item body under a Shanghai header with the empty
        // withdrawalsRoot, which the root check alone accepts because an absent list hashes like an empty one).
        (header, body) =>
          BlockBody.shapeMismatch(header, body).isEmpty && StdBlockValidator.validateHeaderAndBody(header, body).isRight
      )
    val kept = matched.filter { case (hash, _) => storableAboveTheFloor(hash, mayBeWindow = true) }
    if kept.nonEmpty then
      kept
        .map { case (hash, body) =>
          // spec 018 C9 d4 (V-W8): below the transaction-index window (`fukuii.history.transactions`) the rows are not
          // written; the number is the validated header's, which the match above found
          blockchainReader.getBlockHeaderByHash(BlockHash(hash)) match
            case Some(header) =>
              blockchainWriter.storeBackfilledBlockBody(BlockHash(hash), header.number.value, body)
            case None => blockchainWriter.storeBlockBody(BlockHash(hash), body)
        }
        .reduce(_.and(_))
        .commit()
      bodiesDownloaded += kept.size
      advanceBodyCursor()
    val matchedHashes = matched.map(_._1).toSet
    val toRequeue = requestedHashes.filterNot(matchedHashes.contains)
    (toRequeue, unmatchedBody.map(_ => StdBlockValidator.BlockTransactionsHashError))

  /** Whether a body (or, with `mayBeWindow` false, receipts) delivered for `hash` is stored (spec 018 C9 d4, V-B6): at
    * or above the history floor, read in this message. Below it a delivery is dropped (the cutoff may have been
    * recorded after the request was sent), except for a body asked for ahead of the rest (the ancestor window below a
    * pivot, [[FetchBodies]]) and the pivot's own body: the check of ommers reads them (F-B3). Dropped, not re-queued.
    */
  private def storableAboveTheFloor(hash: ByteString, mayBeWindow: Boolean): Boolean =
    val floor = appStateStorage.historyFloor
    floor <= 0 || blockchainReader.getBlockHeaderByHash(BlockHash(hash)).forall { header =>
      header.number.value >= floor ||
      (mayBeWindow && (askedAhead.contains(hash) || header.number.value == targetBlock))
    }

  /** A delivered body matches none of the requested hashes still outstanding — genuinely unrequested/wrong data
    * (StdBlockValidator.validateHeaderAndBody failed against every remaining candidate), not an honest skip. Peers that
    * only skip blocks they lack never reach here (matchOrderedSubsequence re-queues those without calling this).
    * Re-queue `toRequeue` (the skipped-over and/or unreached hashes from this batch) and blacklist the peer. Mirrors
    * rejectMismatchedReceipts.
    */
  private def rejectMismatchedBodies(
      peer: Peer,
      toRequeue: Seq[ByteString],
      error: StdBlockValidator.BlockError
  ): Unit =
    val hashStrings = toRequeue.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}")
    log.warn(
      "Chain download: body from peer {} matched none of the requested blocks: {}; re-queuing {} block(s)",
      peer.id,
      error,
      toRequeue.size
    )
    bodiesQueue = toRequeue.toVector ++ bodiesQueue
    blacklist.add(peer.id, syncConfig.blacklistDuration, InvalidBodies(hashStrings, error))

  /** Store per-block receipts, then advance the backfill receipt cursor over the contiguous run now on disk (#1169,
    * #33). Shared by handleReceipts (eth/68) and handleReceipts69 (eth/69) — the two decoders differ only in wire
    * shape, not in how a decoded batch is matched and persisted. handleReceipts70's complete-block path does NOT use
    * this (see storeReceiptsPrefixAndAdvanceCursor) — its `completeByHash` is already a strict positional pairing built
    * from `requestedHashes(idx)`, not independently-delivered items, so there is no real "skip" for ordered-subsequence
    * matching to recover: attempting it would compare a block's receipts against the WRONG header's root instead of
    * correctly detecting a skip. Fixing that would mean teaching handleReceipts70's own complete/incomplete split to
    * detect skips before it assumes position `idx` — out of scope here; flagged in this task's report.
    *
    * Matches `receiptsByBlock` against `requestedHashes` as an ordered subsequence (matchOrderedSubsequence) rather
    * than a strict positional zip, so a peer that honestly skips a block it doesn't have shifts nothing — every match
    * is stored, and only the skipped-over (or never-reached) hashes are returned for re-queuing. Each match is checked
    * against its header's receiptsRoot, the same check block validation makes (StdBlockValidator.validateReceipts via
    * MptListValidator). Returns the hashes to re-queue, and `true` only when a delivered receipt list matches none of
    * the remaining requested hashes — genuinely wrong data, the caller's cue to blacklist.
    */
  private def storeReceiptsAndAdvanceCursor(
      requestedHashes: Seq[ByteString],
      receiptsByBlock: Seq[Seq[Receipt]]
  ): (Seq[ByteString], Boolean) =
    val (matched, unmatchedReceipts) =
      matchOrderedSubsequence[Seq[Receipt]](
        requestedHashes,
        receiptsByBlock,
        (header, receipts) =>
          MptListValidator.isValid[Receipt](header.receiptsRoot.toArray, receipts, Receipt.byteArraySerializable)
      )
    if matched.nonEmpty then
      matched.foreach { case (hash, receipts) =>
        if storableAboveTheFloor(hash, mayBeWindow = false) then
          blockchainWriter.storeReceipts(BlockHash(hash), receipts).commit()
      }
      receiptsDownloaded += matched.size
      advanceReceiptCursor()
    val matchedHashes = matched.map(_._1).toSet
    val toRequeue = requestedHashes.filterNot(matchedHashes.contains)
    (toRequeue, unmatchedReceipts.isDefined)

  /** handleReceipts70's own equivalent of storeReceiptsAndAdvanceCursor — NOT ordered-subsequence matching (see that
    * method's doc for why). `receiptsByHash` is handleReceipts70's `completeByHash`: already paired
    * `requestedHashes(idx) -> completeItems(idx)`, so this keeps the original prefix semantics (stop storing at the
    * first block whose receipts don't hash to its receiptsRoot) — unchanged behavior from before this task.
    */
  private def storeReceiptsPrefixAndAdvanceCursor(receiptsByHash: Seq[(ByteString, Seq[Receipt])]): Int =
    val verified = receiptsByHash.iterator
      .map { case (hash, receipts) => (hash, receipts, blockchainReader.getBlockHeaderByHash(BlockHash(hash))) }
      .takeWhile { case (_, receipts, header) =>
        header.exists(h =>
          MptListValidator.isValid[Receipt](h.receiptsRoot.toArray, receipts, Receipt.byteArraySerializable)
        )
      }
      .toVector
    if verified.nonEmpty then
      verified.foreach { case (hash, receipts, _) =>
        if storableAboveTheFloor(hash, mayBeWindow = false) then
          blockchainWriter.storeReceipts(BlockHash(hash), receipts).commit()
      }
      receiptsDownloaded += verified.size
      advanceReceiptCursor()
    verified.size

  /** See advanceBodyCursor — same contiguous-prefix reasoning, same `cursorScanCap`/`targetBlock` bound, applied to the
    * receipt cursor (#33, #33 follow-up).
    */
  private def advanceReceiptCursor(): Unit =
    val current = appStateStorage.getBackfillBestReceipt()
    val limit = (current + cursorScanCap).min(targetBlock)
    var n = current + 1
    while n <= limit && blockchainReader
        .getBlockHeaderByNumber(n)
        .exists(h => blockchainReader.hasReceipts(h.hash))
    do n += 1
    if n - 1 > current then appStateStorage.putBackfillBestReceipt(n - 1).commit()

  /** Called for genuinely wrong receipt data — from handleReceipts/handleReceipts69, a delivered receipt list that
    * matches none of the requested hashes still outstanding (peers that only skip blocks they lack never reach here —
    * matchOrderedSubsequence re-queues those without calling this); from handleReceipts70, its own prefix check finding
    * a block whose receipts don't hash to its receiptsRoot (storeReceiptsPrefixAndAdvanceCursor, unchanged prefix
    * semantics). Re-queue `toRequeue`, drop any eth/70 partial state for them (it may hold receipts for the wrong
    * block), and blacklist the peer.
    */
  private def rejectMismatchedReceipts(peer: Peer, toRequeue: Seq[ByteString]): Unit =
    val hashStrings = toRequeue.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}")
    log.warn(
      "Chain download: receipts from peer {} did not validate; re-queuing {} block(s)",
      peer.id,
      toRequeue.size
    )
    toRequeue.foreach { h =>
      partialReceiptState -= h; partialReceiptBuffer -= h
    }
    receiptsQueue = toRequeue.toVector ++ receiptsQueue
    blacklist.add(peer.id, syncConfig.blacklistDuration, InvalidReceipts(hashStrings, BlockReceiptsHashError))

  private def handleReceipts(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      eth66Receipts: ETHPackets.Receipts68,
      sentRange: Option[(BigInt, BigInt)]
  ): Unit =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.TypedTransaction.*

    val hashStrings = requestedHashes.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}")
    val receiptsRlp = eth66Receipts.receiptsForBlocks
    if receiptsRlp.items.isEmpty then
      handleEmptyReply(peer, requestedHashes, sentRange, forBodies = false, "receipts", EmptyReceipts(hashStrings))
    else
      try
        // Decode using the same approach as ETH63.Receipts.ReceiptsDec
        val receiptsByBlock: Seq[Seq[Receipt]] = receiptsRlp.items.collect { case blockReceipts: RLPList =>
          blockReceipts.items
            .flatMap {
              case v: RLPValue =>
                val receiptBytes = v.bytes
                if receiptBytes.nonEmpty && (receiptBytes(0) & 0xff) < 0x7f && receiptBytes.length > 1 then
                  try Seq(RLPValue(Array(receiptBytes(0))), rawDecodeExact(receiptBytes.tail))
                  catch case _: Exception => Seq(v)
                else Seq(v)
              case other => Seq(other)
            }
            .toTypedRLPEncodables
            .map(_.toReceipt)
        }

        // Store receipts, then advance the backfill receipt cursor over the contiguous run now on disk (#1169, #33).
        val (toRequeue, unmatched) = storeReceiptsAndAdvanceCursor(requestedHashes, receiptsByBlock)
        if unmatched then rejectMismatchedReceipts(peer, toRequeue)
        else if toRequeue.nonEmpty then receiptsQueue = toRequeue.toVector ++ receiptsQueue
      catch
        case ex: Exception =>
          log.warn("Chain download: failed to decode receipts from peer {}: {}", peer.id, ex.getMessage)
          receiptsQueue = requestedHashes.toVector ++ receiptsQueue
          blacklist.add(
            peer.id,
            syncConfig.blacklistDuration,
            FastSyncRequestFailed(s"Invalid receipts: ${ex.getMessage}")
          )

  /** ETH69 (EIP-7642) receipt handler. Unlike eth/70+, eth/69 has no partial-delivery flag — a response is either the
    * full batch of usable blocks or nothing — so this needs none of handleReceipts70's resume bookkeeping. Each
    * per-block RLP list decodes through `toEth69Receipt`, the strict `[txType, postStateOrStatus, cumulativeGasUsed,
    * logs]` decoder (no bloom on the wire, recomputed from the logs); a malformed receipt fails the whole response and
    * blacklists the peer that sent it, same as handleReceipts and handleReceipts70.
    */
  private def handleReceipts69(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      receipts69: ETHPackets.Receipts69,
      sentRange: Option[(BigInt, BigInt)]
  ): Unit =
    val hashStrings = requestedHashes.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}")
    val receiptsRlp = receipts69.receiptsForBlocks
    if receiptsRlp.items.isEmpty then
      handleEmptyReply(peer, requestedHashes, sentRange, forBodies = false, "receipts", EmptyReceipts(hashStrings))
    else
      try
        // Every item must decode as a block's receipt list; a malformed one fails the whole response (caught
        // below). A peer that HONESTLY has fewer items than requested (it lacks some of the blocks) is not an
        // error here — storeReceiptsAndAdvanceCursor matches items to hashes as an ordered subsequence, so a
        // shorter response no longer misaligns anything.
        val receiptsByBlock: Seq[Seq[Receipt]] = receiptsRlp.items.map {
          case blockReceipts: RLPList => blockReceipts.items.map(_.toEth69Receipt)
          case other                  => throw new RuntimeException(s"block receipts are not a list: $other")
        }

        // Store receipts, then advance the backfill receipt cursor over the contiguous run now on disk (#1169, #33).
        val (toRequeue, unmatched) = storeReceiptsAndAdvanceCursor(requestedHashes, receiptsByBlock)
        if unmatched then rejectMismatchedReceipts(peer, toRequeue)
        else if toRequeue.nonEmpty then receiptsQueue = toRequeue.toVector ++ receiptsQueue
      catch
        case ex: Exception =>
          log.warn("Chain download ETH69: failed to decode receipts from peer {}: {}", peer.id, ex.getMessage)
          receiptsQueue = requestedHashes.toVector ++ receiptsQueue
          blacklist.add(
            peer.id,
            syncConfig.blacklistDuration,
            FastSyncRequestFailed(s"Invalid receipts (ETH69): ${ex.getMessage}")
          )

  // Self-contained ETH70 receipt handler — does NOT delegate to handleReceipts.
  // Handles partial delivery (lastBlockIncomplete=true) via partialReceiptState/Buffer.
  private def handleReceipts70(
      peer: Peer,
      requestedHashes: Seq[ByteString],
      receipts70: ETHPackets.Receipts70,
      sentRange: Option[(BigInt, BigInt)]
  ): Unit =
    val hashStrings = requestedHashes.map(h => s"0x${h.toArray.map("%02x".format(_)).mkString}")
    val receiptsRlp = receipts70.receiptsForBlocks
    val lastBlockIncomplete = receipts70.lastBlockIncomplete

    if receiptsRlp.items.isEmpty && !lastBlockIncomplete then
      handleEmptyReply(peer, requestedHashes, sentRange, forBodies = false, "receipts", EmptyReceipts(hashStrings))
      // Peer can no longer serve these — clear partial state so we don't re-request with a stale index
      requestedHashes.foreach { h =>
        partialReceiptState -= h; partialReceiptBuffer -= h
      }
    else
      try
        val responseItems: Seq[RLPList] = receiptsRlp.items.collect { case rl: RLPList => rl }
        val responseCount = responseItems.size

        // eth/70+ receipts are the eth/69 network form (EIP-7642): one four-item list per receipt, typed or not, so
        // the item count of a block's list is its receipt count — the resume index for a truncated block. Decoding
        // each chunk as it arrives charges a malformed one to the peer that sent it.
        def decodeBlock(blockRlp: RLPList): Seq[Receipt] = blockRlp.items.map(_.toEth69Receipt)

        // Split: complete blocks vs. the possibly-truncated last block
        val (completeItems, incompleteItemOpt) =
          if lastBlockIncomplete && responseItems.nonEmpty then (responseItems.init, Some(responseItems.last))
          else (responseItems, None)

        // Build (hash, receipts) pairs for all complete blocks, merging any buffered partial data
        val completeByHash: Seq[(ByteString, Seq[Receipt])] =
          completeItems.zipWithIndex.map { case (blockRlp, idx) =>
            val hash = requestedHashes(idx)
            val existing = partialReceiptBuffer.getOrElse(hash, Seq.empty)
            val decoded = existing ++ decodeBlock(blockRlp)
            partialReceiptState -= hash
            partialReceiptBuffer -= hash
            (hash, decoded)
          }

        // Store complete receipts + advance backfill cursor (#1169 pattern)
        val stored = storeReceiptsPrefixAndAdvanceCursor(completeByHash)
        if stored < completeByHash.size then rejectMismatchedReceipts(peer, requestedHashes.drop(stored))
        else
          // Accumulate partial receipts for the truncated last block and re-queue it
          incompleteItemOpt.foreach { blockRlp =>
            val incompleteHashIdx = completeItems.size
            val hash = requestedHashes(incompleteHashIdx)
            val existing = partialReceiptBuffer.getOrElse(hash, Seq.empty)
            val accumulated = existing ++ decodeBlock(blockRlp)
            partialReceiptBuffer = partialReceiptBuffer.updated(hash, accumulated)
            partialReceiptState = partialReceiptState.updated(hash, accumulated.size.toLong)
            // Push back at front of queue so the next dispatch resumes this block first
            receiptsQueue = hash +: receiptsQueue
            log.debug(
              "RECEIPTS_ETH70_PARTIAL: hash={} buffered={} receipts, resumeIdx={}",
              s"0x${hash.toArray.take(4).map("%02x".format(_)).mkString}",
              accumulated.size,
              accumulated.size
            )
          }

          // Re-queue any hashes the server didn't return at all (beyond responseCount)
          val remaining = requestedHashes.drop(responseCount)
          if remaining.nonEmpty then receiptsQueue = remaining.toVector ++ receiptsQueue

      catch
        case ex: Exception =>
          log.warn("Chain download ETH70: failed to decode receipts from peer {}: {}", peer.id, ex.getMessage)
          receiptsQueue = requestedHashes.toVector ++ receiptsQueue
          blacklist.add(
            peer.id,
            syncConfig.blacklistDuration,
            FastSyncRequestFailed(s"Invalid receipts (ETH70): ${ex.getMessage}")
          )

  private def checkCompletion(): Behavior[Command] =
    if !bodiesReceiptsDeferred &&
      bestHeaderNumber >= targetBlock &&
      scanPos >= scanLimit &&
      bodiesQueue.isEmpty &&
      receiptsQueue.isEmpty &&
      bodyRequestPeers.isEmpty &&
      receiptRequestPeers.isEmpty
    then
      log.info(
        "Chain download COMPLETE: {} headers, {} bodies, {} receipts downloaded to block {}",
        headersDownloaded,
        bodiesDownloaded,
        receiptsDownloaded,
        targetBlock
      )
      // Seed (don't delete) the header/body/receipt cursors at bestHeaderNumber, and remove only the backfill
      // target (#33 follow-up — a Forge-found performance bug, ETC mainnet scale). bodiesQueue/receiptsQueue
      // being empty is exactly the completion condition above, and handleBodies/handleReceipts* always re-queue
      // anything that doesn't match (never silently drop a hash — see storeBodiesAndAdvanceCursor /
      // storeReceiptsAndAdvanceCursor), so an empty queue here already proves every block up to bestHeaderNumber
      // has a stored body and stored receipts: seeding the cursors at bestHeaderNumber is a direct consequence of
      // that proof, not a blind trust of a stale value the way the pre-#33 bug was.
      //
      // The old clearBackfillCursors() call deleted all four keys, including the three cursors. SNAPSyncController
      // keeps this actor alive after Done rather than stopping it, and can send UpdateTarget on a later pivot
      // refresh — landing in idle()'s handler, which calls findBestStoredHeader() again. That rebuild trusts the
      // cursors as a floor to skip re-walking anything already confirmed on disk; with them deleted, the floor
      // reset to 0 every time, so findBestStoredHeader's rebuild scan walked the ENTIRE already-backfilled range
      // (potentially the whole chain, e.g. ETC mainnet's ~25M blocks) from scratch on every single pivot refresh.
      // removeBackfillTarget() alone is sufficient for needsBackfillResume() to report "nothing to resume" on a
      // fresh startup (it short-circuits as soon as the target is <= 0), so nothing is lost by keeping the other
      // three.
      appStateStorage
        .putBackfillBestHeader(bestHeaderNumber)
        .and(tipHash.fold(appStateStorage.emptyBatchUpdate)(appStateStorage.putBackfillBestHeaderHash))
        .and(appStateStorage.putBackfillBestBody(bestHeaderNumber))
        .and(appStateStorage.putBackfillBestReceipt(bestHeaderNumber))
        .and(appStateStorage.removeBackfillTarget())
        // spec 018 C9 d6: the history below the pivot is held from here on, in the batch of the last cursor
        .and(HistoryRange.backfillCompleted(appStateStorage, bestHeaderNumber))
        .commit()
      appStateStorage.historyRange.refresh()
      // checkCompletion's own condition above never checks headerRequestPeers (only body/receipt in-flight maps),
      // so Done can fire while a header request is still outstanding — a peer answers something else last and
      // crosses bestHeaderNumber >= targetBlock while an earlier, redundant header request to a DIFFERENT peer is
      // still in flight. Clearing it here (rather than leaving it to accumulate across completions) is what
      // prevents that leak from ever reaching maxConcurrentRequests and permanently wedging dispatchRequests()
      // before it can reach this method again (forge's ETC review, Defect 8 — see handleHeaderResult's doc for the
      // idle()-side half of this fix). headerRequestPeers has no "in-flight hashes" to put back the way
      // bodyRequestPeers/receiptRequestPeers do (a header range is asked for by number, and the next dispatch asks
      // again for whatever is not stored), so clearing it, and the held responses with it, is the complete fix.
      headerRequestPeers = Map.empty
      resetHeaderWindow()
      timers.cancel(DispatchKey)
      replyTo ! Done
      idle()
    else Behaviors.same

  private def findBestStoredHeader(): BigInt =
    // Fast skip: trust the persisted cursor when its header is on disk (#1169).
    // The cursor is updated atomically with each storeBlockHeader commit so it never
    // overstates progress. We still validate by reading the header at the cursor —
    // if the cursor was somehow corrupted (manual DB intervention, downgrade), fall
    // back to the binary search.
    val cursorHeader = appStateStorage.getBackfillBestHeader()
    // On a validated chain before the hand-off the recorded tip vouches for the cursor too, when the number index has
    // lost its entry: establishTip then puts the entry back, instead of the download starting again from genesis.
    def recordedTipAtCursor: Boolean =
      headerChainCheck.validatesChain && bodiesReceiptsDeferred &&
        appStateStorage
          .getBackfillBestHeaderHash()
          .flatMap(h => blockchainReader.getBlockHeaderByHash(BlockHash(h)))
          .exists(_.number.value == cursorHeader)
    val (low0, best0) =
      if cursorHeader > 0 && (blockchainReader.getBlockHeaderByNumber(cursorHeader).isDefined || recordedTipAtCursor)
      then (cursorHeader + 1, cursorHeader)
      else (BigInt(0), BigInt(0))

    // Deferred bodies/receipts: no queue is built, so the contiguity walk and the binary search (which could latch
    // onto the isolated pivot header, Defect 9) have no job. The header cursor IS the contiguous best (written
    // atomically with each stored header), so trust it; that also keeps a mid-SNAP restart O(1) on mainnet.
    if bodiesReceiptsDeferred then best0
    // Quick check: if genesis+1 doesn't exist, start from 0 (only meaningful for fresh runs).
    else if best0 == 0 && blockchainReader.getBlockHeaderByNumber(1).isEmpty then 0
    else
      // Binary search above the cursor for the highest stored header. With cursor-fast-skip
      // this almost always finds `best == cursorHeader` after one probe.
      var low: BigInt = low0
      var high: BigInt = targetBlock
      var best: BigInt = best0

      while low <= high do
        val mid = (low + high) / 2
        if blockchainReader.getBlockHeaderByNumber(mid).isDefined then
          best = mid
          low = mid + 1
        else high = mid - 1

      // Rebuild the body/receipt queues for headers we have but bodies/receipts we don't. Use the body/receipt
      // cursors as the floor so we don't re-walk every header — #33 made each cursor mean "every block at or below
      // it is stored" (a verified contiguous prefix advanced by ChainDownloader.advanceBodyCursor /
      // advanceReceiptCursor's own scan), not "committed atomically together with its write" — so anything at or
      // below those cursors is still safe to skip re-checking, just via a different guarantee than before.
      //
      // Ascending, not descending (#33 follow-up, per Forge's ETC review of b4b2a50b8): this walk seeds
      // bodiesQueue/receiptsQueue, and requestBodies/requestReceipts always take from the FRONT of the queue —
      // appending low-to-high means the LOWEST missing block is dispatched FIRST. That matters because
      // advanceBodyCursor/advanceReceiptCursor can only advance past a gap, never over one: with the old
      // descending order the lowest missing block was queued LAST (fetched last), so nothing could advance the
      // cursor until it landed — and once it did, everything above it could already be contiguously present,
      // so a single advanceBodyCursor call had an effectively unbounded range to walk (on ETC mainnet, close to
      // the whole chain after a restart deep into a backfill: Forge's estimate was ~75M reads in one actor
      // message, 5-10 min warm / 1-2h cold). Ascending order — combined with cursorScanCap bounding each
      // individual scan call regardless — lets the cursor advance incrementally as each low block lands, the same
      // way it does during normal (non-restart) operation.
      val bodyFloor = appStateStorage.getBackfillBestBody()
      val receiptFloor = appStateStorage.getBackfillBestReceipt()
      val lowestFloor = bodyFloor.min(receiptFloor)

      // Both the binary search above and the cursor fast-skip at the top of this method assume contiguity —
      // "header exists at N" is treated as evidence about everything below N too. That assumption breaks for an
      // isolated header: PivotHeaderBootstrap.storeBlockHeader (running(), Fetched branch) stores a SNAP pivot
      // header on its own, with no corresponding headers below it yet and no cursor update — so `best` above can
      // legitimately be a header that exists with a genuine gap underneath it, not a verified contiguous prefix
      // (forge's ETC review of 43d1c3eee, Defect 9). This walk was already sequential (it exists to rebuild
      // bodiesQueue/receiptsQueue), so it's the natural place to verify contiguity too: `case None` used to
      // silently skip a missing header and keep walking, letting `best` (and therefore bestHeaderNumber) overstate
      // what's actually been fetched — the gap was never queued for re-fetch by anything, since
      // dispatchRequests' header-priority loop only ever asks starting at bestHeaderNumber+1, assuming everything
      // at or below it is already there. Clamp `best` to the last confirmed-contiguous block instead, and stop
      // the walk there — anything above a real gap isn't confirmed either, so there's nothing left to check.
      // The walk also checks that the headers are contiguous, from the header cursor up: with a history floor above it
      // (spec 018 C9 d4) the body and receipt cursors read at the floor, and a walk from there would vouch for headers
      // under it that were never checked
      var i = lowestFloor.min(best0) + 1
      var contiguousBest = best
      var gapFound = false
      while i <= best && !gapFound do
        blockchainReader.getBlockHeaderByNumber(i) match
          case Some(header) =>
            val needsBodyCheck = i > bodyFloor
            val needsReceiptCheck = i > receiptFloor
            if !bodiesReceiptsDeferred && needsBodyCheck && !bodyStoredFor(header)
            then bodiesQueue :+= header.hash.value
            if !bodiesReceiptsDeferred && needsReceiptCheck && !blockchainReader.hasReceipts(header.hash)
            then receiptsQueue :+= header.hash.value
            i += 1
          case None =>
            contiguousBest = i - 1
            gapFound = true

      contiguousBest

  private def boostConcurrency(n: Int): Unit =
    val prev = maxConcurrentRequests
    maxConcurrentRequests = n
    log.info("Chain download concurrency boosted: {} -> {} (state sync complete, all peers available)", prev, n)
    // Reschedule dispatch at faster interval — 2s was conservative to avoid SNAP contention
    scheduleDispatch(200.millis)

  private def yieldToRegularSync(n: Int): Unit =
    // Clamp to >=1: zero would wedge dispatch (inFlightCount >= maxConcurrentRequests is immediately
    // true), preventing any new work from starting and stranding the parent waiting for ChainDownloader.Done
    // forever. If the operator wants no backfill, they should disable it via chain-download-enabled=false.
    val clamped = math.max(n, 1)
    val prev = maxConcurrentRequests
    maxConcurrentRequests = clamped
    if clamped != n then log.warn("YieldToRegularSync({}) clamped to {} to prevent dispatch wedge", n, clamped)
    log.info(
      "Chain download yielding to regular sync: {} -> {} concurrent requests (background backfill)",
      prev,
      clamped
    )
    // Slow the dispatch tick so backfill doesn't fight regular sync for the actor mailbox or peers.
    scheduleDispatch(2.seconds)

  // Typed timer replacing the Classic `scheduler.scheduleWithFixedDelay(self, Dispatch)`. `startTimerWithFixedDelay`
  // replaces any prior timer under the same key, so changing the interval (boost/yield) just re-arms it.
  private def scheduleDispatch(interval: FiniteDuration = 2.seconds): Unit =
    timers.startTimerWithFixedDelay(DispatchKey, Dispatch, interval)

object ChainDownloader:

  /** An empty reply held until the peer list asked for after it has come in: `repliesToWait` more replies, the last
    * being the one to the ask made for it.
    */
  final private case class PendingEmptyReply(
      peer: Peer,
      hashes: Seq[ByteString],
      sentRange: Option[(BigInt, BigInt)],
      forBodies: Boolean,
      what: String,
      blame: () => Blacklist.BlacklistReason,
      repliesToWait: Int
  )

  /** How long a peer that served another chain at the height of the branch a sync is bound to (B-307) is not asked for
    * headers. Long enough that the other peers are asked first, short enough that a peer whose chain has since
    * reorganized onto the branch is asked again within the wait ([[PivotAnchor.BranchWaitMillis]]).
    */
  val OffBranchHeaderBackoff: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(10, java.util.concurrent.TimeUnit.MINUTES)

  /** A [[CheckTarget]] being answered: the peers asked so far, and when it is answered without an outcome. */
  final private case class TargetCheck(replyTo: TypedActorRef[TargetChecked], asked: Set[PeerId], untilMs: Long)

  /** The longest a [[CheckTarget]] takes. Shorter than the header hold's stall timeout, which restarts the download. */
  val TargetCheckLimit: FiniteDuration = 4.minutes

  /** How many headers the fork probes may hold together (some 600 bytes each). */
  private val ProbedHeadersLimit: Int = 4 * HeaderForkProbe.Depths.last

  /** What a header request is for. Only the answers of `Extend` extend the stored chain. */
  private enum HeaderUse:
    case Extend

    /** A fork probe's (B-1166): the answer is compared with the stored chain. */
    case Probe

    /** A fork search's (B-1231): the answer is one peer's vote on one height. */
    case Vote

  /** How many of a fork search's requests, one header each, may be in flight. They are beside the request budget, which
    * is two during state sync.
    */
  private val VoteSlots: Int = 8

  /** How long a peer whose headers do not follow the tip is not asked for headers while the peers vote on it, and after
    * a vote that did not settle it.
    */
  private val DissentBackoff: FiniteDuration = 1.minute

  /** How many rewinds to genesis are held for a fork search in a download's life. */
  private val MaxRewindSearches: Int = 3

  /** How long a rewind to genesis waits before the peers are asked again, when too few have answered. */
  private val SearchAgain: FiniteDuration = 10.seconds

  /** How often a rewind that waits for a peer to be connected says so. */
  private val NoPeersSaidEvery: FiniteDuration = 30.seconds

  /** How many networks are remembered with when a peer of theirs was last asked for headers. */
  private val AskedNetworksCap: Int = 4096

  /** How many of the last stored responses are remembered with the peer that served them. */
  private val ServedRangesKept: Int = 256

  /** A rewind to genesis that waits for a fork search, which may find that far fewer headers have to go. */
  final private case class PendingRewind(genesis: BlockHeader, replyTo: TypedActorRef[Rewound])

  /** The headers `start..end` asked of a peer at `sentAtMs`, in the header epoch `epoch`. */
  final private case class HeaderRange(
      start: BigInt,
      limit: Int,
      sentAtMs: Long,
      epoch: Long,
      use: HeaderUse
  ):
    def end: BigInt = start + limit - 1
    def covers(number: BigInt): Boolean = start <= number && number <= end

  /** A header response held until the cursor reaches it, with the peer that answers for it. */
  final private case class BufferedHeaders(peer: Peer, headers: IndexedSeq[BlockHeader])

  /** Sealed inbound protocol. Classic parents (SyncController / SNAPSyncController) send the public cases via the
    * Classic co-existence bridge; co-existence mode delivers them to the typed mailbox and all arrive as `Command`.
    */
  sealed trait Command

  // Public protocol
  case class Start(targetBlock: BigInt) extends Command
  case class UpdateTarget(newTarget: BigInt) extends Command
  case object Pause extends Command
  case object Resume extends Command
  case object Stop extends Command
  case object Done // outbound to parent — NOT a Command
  case class BoostConcurrency(maxConcurrent: Int) extends Command
  // Sent when SNAP state is finalised and regular sync is taking over. Backfill drops to a smaller
  // concurrency budget so it competes politely for peer slots. Mirrors `BoostConcurrency` but downward.
  case class YieldToRegularSync(maxConcurrent: Int) extends Command
  // SNAP finalised: start fetching bodies and receipts (they were deferred at construction).
  case object ReleaseBodiesAndReceipts extends Command

  /** Fetch the bodies of these blocks now, ahead of everything queued, while bodies are deferred too (spec 018 C5a,
    * B-301). For the window below a pivot: a sync on the unified state layout hands off only once the bodies of the
    * pivot and the four below it that have ommers are stored, since the ommers of the first blocks above it are checked
    * against them, and the backfill that would fetch them runs up from the genesis, after the hand-off. The headers
    * must be stored: a body is checked against its header before it is kept. Sent as often as wanted: what is stored,
    * queued or on its way is passed over.
    */
  final case class FetchBodies(hashes: Seq[ByteString]) extends Command

  /** Write a history cutoff, with the cursors raised (spec 018 C9 d5 (a), V-B6): on this actor's thread, so that no
    * store of this downloader lands below the new floor after it, and acknowledged to `replyTo`.
    */
  final case class RecordHistoryCutoff(
      cutoff: com.chipprbots.ethereum.db.storage.history.HistoryCutoff,
      replyTo: TypedActorRef[com.chipprbots.ethereum.db.storage.history.HistoryIntent.Recorded]
  ) extends Command
  case class GetProgress(replyTo: TypedActorRef[Progress]) extends Command

  /** Discard the stored headers above `forkPoint`, a header of the stored chain, and download them again from there:
    * SNAP finalisation sends it where the pivot's hash comes from the consensus layer and the stored chain does not
    * reach it (HeaderChainCheck.trustsPinnedPivot). Applied on this actor's thread, so no response it is handling can
    * write over it; [[Rewound]] is sent to `replyTo` once it is.
    */
  final case class RewindTo(forkPoint: BlockHeader, replyTo: TypedActorRef[Rewound]) extends Command

  /** The reply to [[RewindTo]]: the header cursor is at `forkPoint` (or was already at or below it). NOT a Command. */
  final case class Rewound(forkPoint: BigInt)

  /** Whether the stored header at the target is on the heaviest chain (B-1166): SNAP finalisation asks before it moves
    * the pivot to that header, which one peer served and which may be an uncle. Peers are asked, one after another, for
    * the headers around the target and [[HeaderForkProbe.TargetConfirmations]] above it; a heavier chain that holds
    * another header there replaces the stored one. [[TargetChecked]] is sent once a peer's chain has decided it, or
    * when none has within a time limit: the stored header then stands.
    */
  final case class CheckTarget(replyTo: TypedActorRef[TargetChecked]) extends Command

  /** The reply to [[CheckTarget]]. `decided` is false when no peer showed a chain that settles it. NOT a Command. */
  final case class TargetChecked(decided: Boolean)

  case class Progress( // outbound reply type — NOT a Command
      headersDownloaded: BigInt,
      bodiesDownloaded: BigInt,
      receiptsDownloaded: BigInt,
      targetBlock: BigInt,
      bodiesQueued: Int = 0,
      receiptsQueued: Int = 0
  )

  // Lazy queue fill after release: at most this many headers are examined per fill, when a queue holds fewer than
  // QueueLowWater hashes. Bounds heap and per-message work independent of chain length.
  private val QueueWindow: Int = 2000
  private val QueueLowWater: Int = 1000

  // How deep into a queue a batch for one peer is looked for (see takeBatch); the queues hold a few thousand hashes.
  private val PeerScanWindow: Int = 4096

  // The most block numbers kept for the check against a peer's range.
  private val HeightCacheCap: Int = 50000

  // The all-peers-blacklisted warning at most once a minute.
  private val AllBlacklistedWarnIntervalMs: Long = 60000L

  /** How an intent this downloader wrote is answered ([[RecordHistoryCutoff]]). */
  val IntentWriter: String = "chain-downloader"

  // Internal — timer ticks
  private case object Dispatch extends Command
  private case object ScanPeers extends Command

  // Adapter wrappers — bridge external message types into the sealed Command domain
  private case class PeerResult(result: PeerRequestHandler.Result) extends Command
  private case class HandshakedPeersMsg(peers: Map[Peer, PeerInfo]) extends Command
  private case class PeerGone(peerId: PeerId) extends Command

  // Timer keys
  private val ScanKey: String = "ScanPeers"
  private val DispatchKey: String = "Dispatch"

  // scalastyle:off parameter.number
  def apply(
      blockchainReader: BlockchainReader,
      blockchainWriter: BlockchainWriter,
      appStateStorage: AppStateStorage,
      networkPeerManager: TypedActorRef[NetworkPeerManagerActor.Command],
      peerEventBus: TypedActorRef[PeerEventBusActor.Command],
      syncConfig: SyncConfig,
      replyTo: TypedActorRef[Done.type],
      maxConcurrentRequests: Int = 4,
      requestTimeout: FiniteDuration = 10.seconds,
      snapServerPeerNodeIds: Set[ByteString] = Set.empty,
      blacklist: Blacklist = CacheBasedBlacklist.empty(1000),
      // Bounds how many blocks a single advanceBodyCursor/advanceReceiptCursor call scans (#33 follow-up). Without
      // a cap, a long contiguous run becoming available at once (e.g. after a restart whose rescan queues fill in
      // a large stretch) forces one actor message to read potentially the whole chain synchronously — on ETC
      // mainnet (~25M blocks) that was estimated at ~75M reads in one message, minutes warm / 1-2h cold. A cap
      // means the scan yields after cursorScanCap blocks; the next successful store continues it from the new
      // cursor. "A few thousand" per forge's review — 5000 is a few dispatch cycles' worth of throughput, not a
      // noticeable latency hit, while bounding worst-case single-message cost to a few thousand DB reads.
      cursorScanCap: Long = 5000L,
      // Download headers only; hold bodies/receipts until `ReleaseBodiesAndReceipts` (SNAP IO-contention fix).
      deferBodiesAndReceipts: Boolean = false,
      // How long a peer that answered a header request with nothing stays excluded from header dispatch. None keeps the
      // original permanent exclusion (ETC / switch off).
      emptyHeaderBackoff: Option[FiniteDuration] = None,
      // Clock for the empty-header exclusion; injectable so tests need not sleep.
      nowMs: () => Long = () => System.currentTimeMillis(),
      // How each stored header is checked against its parent (HeaderChainCheck.forChain). No default: every caller states
      // it, so a proof-of-work spawn cannot fall back to the parent-link-only check by omission.
      headerChainCheck: HeaderChainCheck,
      // The node's shared sync blacklist: a peer that served a header failing validation is added to it as well as to
      // `blacklist` (SNAP and the standalone backfill pass it). None: `blacklist` only.
      sharedBlacklist: Option[Blacklist] = None,
      // How long a peer that answered a request for bodies or receipts with nothing is passed over for those blocks
      // when that proves nothing against it (B-552). Injectable so that tests need not wait.
      lackingBackoff: FiniteDuration = LackingTracker.DefaultTtl
  ): Behavior[Command] =
    Behaviors.setup { context =>
      Behaviors.withTimers { timers =>
        val peerDisconnectedAdapter: TypedActorRef[PeerEvent] =
          context.messageAdapter[PeerEvent] {
            case PeerDisconnected(peerId) => PeerGone(peerId)
            case e                        => throw new MatchError(s"unexpected PeerEvent from bus: $e")
          }

        val peerListHelper = new PeerListHelper(
          peerEventBus,
          blacklist,
          peerDisconnectedAdapter,
          context.log
        )

        val downloader = new ChainDownloader(
          context,
          timers,
          blockchainReader,
          blockchainWriter,
          appStateStorage,
          networkPeerManager,
          peerEventBus,
          blacklist,
          syncConfig,
          peerListHelper,
          maxConcurrentRequests,
          requestTimeout,
          snapServerPeerNodeIds,
          replyTo,
          cursorScanCap,
          deferBodiesAndReceipts,
          emptyHeaderBackoff,
          nowMs,
          headerChainCheck,
          sharedBlacklist,
          lackingBackoff
        )

        // Immediate poll, then periodic poll for handshaked peers (replaces PeerListSupportNg's scheduleWithFixedDelay).
        networkPeerManager ! NetworkPeerManagerActor.GetHandshakedPeersCmd(downloader.handshakedPeersAdapter)
        timers.startTimerWithFixedDelay(ScanKey, ScanPeers, syncConfig.peersScanInterval)

        downloader.idle()
      }
    }
  // scalastyle:on parameter.number
