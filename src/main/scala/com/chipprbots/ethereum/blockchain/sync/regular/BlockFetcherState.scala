package com.chipprbots.ethereum.blockchain.sync.regular

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.ByteString

import cats.data.NonEmptyList
import cats.implicits.*

import scala.annotation.tailrec
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*

import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.FetchResponse
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcherState.*
import com.chipprbots.ethereum.blockchain.sync.regular.BlockImporter
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.HeadersSeq
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlockHashes.BlockHash

// scalastyle:off number.of.methods
/** State used by the BlockFetcher
  *
  * @param importer
  *   the BlockImporter actor reference
  * @param readyBlocks
  *   blocks fetched in full, oldest first, waiting to be imported
  * @param waitingHeaders
  *   headers whose bodies are still to be fetched, oldest first. Both are `Vector`s: the fetcher reads their sizes and
  *   last elements on every step, which a `Queue` computes in O(n) (#1675)
  * @param inFlightHeaders
  *   number of header requests currently outstanding (replies expected and will be processed)
  * @param headersToIgnore
  *   number of outstanding header requests whose replies must be discarded (dispatched before an invalidation event; we
  *   must drain them before dispatching new requests)
  * @param nextDispatchBlock
  *   the block number to use as the start of the NEXT header dispatch — advanced by blockHeadersPerRequest on each
  *   dispatch so concurrent requests cover disjoint ranges
  * @param fetchingBodiesState
  *   the current state of the bodies fetching, whether we
  *   - haven't fetched any yet
  *   - are awaiting a response
  *   - are awaiting a response but it should be ignored due to blocks being invalidated
  * @param lastBlock
  * @param knownTop
  * @param blockProviders
  */
case class BlockFetcherState(
    importer: ActorRef[BlockImporter.Command],
    blockValidator: BlockValidator,
    readyBlocks: Vector[Block],
    waitingHeaders: Vector[BlockHeader],
    inFlightHeaders: Int,
    headersToIgnore: Int,
    nextDispatchBlock: BigInt,
    fetchingBodiesState: FetchingBodiesState,
    lastBlock: BigInt,
    knownTop: BigInt,
    blockProviders: Map[BigInt, PeerId],
    // Count of consecutive header-fetch rejections since the last successful appendHeaders.
    // Bumps on every peer response that fails chain-validation; resets on any successful
    // append. Used by BlockFetcher to detect "stale tip" situations (all peers consistently
    // reject — Bug 31) and trigger a rewind via InvalidateBlocksFrom so we can recover
    // instead of looping on the same poisoned queue state indefinitely.
    consecutiveHeaderRejections: Int = 0,
    // stateRoot of the highest header we've seen via appendHeaders. Used by StateNodeFetcher
    // as a recent-and-servable fallback root when the parent's stateRoot is too old (>~128
    // blocks behind tip) for any SNAP peer to serve from. Trie nodes are content-addressed,
    // so the same nibble path against a recent root usually leads to the same node — provided
    // the account's subtree hasn't been touched in the gap.
    recentCanonicalStateRoot: Option[TrieRoot] = None,
    lastPrintBlock: BigInt = BigInt(0),
    lastPrintTimeMs: Long = 0L,
    // Out-of-order header responses from concurrent slots, keyed by the first block number
    // in each response. Drained in ascending order by drainOrderedHeaders before appendHeaders
    // is called, so waitingHeaders always grows monotonically even when slot responses arrive
    // out of sequence. Cleared by clearQueues() on any invalidation.
    responseBuffer: SortedMap[BigInt, Seq[BlockHeader]] = SortedMap.empty,
    // The number of an announced block handed to the importer, which has not said it imported it (B-139). The
    // importer drops an announce while it is busy, resolving a branch, or lacking the parent, so `lastBlock` at it is a
    // guess: a child announced next would be handed over on that guess and read as an orphan, costing a rewind.
    unconfirmedHandover: Option[BigInt] = None,
    // The highest block fetching may go back to for a branch the consensus layer names (B-589): the head it last moved
    // forward to without fetching the blocks below, then the one below each block it went back for.
    jumpedTo: Option[BigInt] = None,
    // when fetching last went back for a branch the node has not executed (B-1106); none once a head is executed
    wentBackAt: Option[FiniteDuration] = None,
    // The deep branch being fetched for the importer (T362): the one time more blocks than the importer's backpressure
    // allows are held ready. Ended with the queues, whatever clears them.
    following: Option[BlockFetcherState.FollowedBranch] = None
):

  /** The queues are replaced by `headers`, validated by the importer: exactly their bodies are fetched next, from any
    * peer, and no header is asked for until they are picked or given up (T362). `now` is a monotonic clock's reading.
    */
  def followingBranch(headers: NonEmptyList[BlockHeader], maxBytes: Long, now: FiniteDuration): BlockFetcherState =
    val below = headers.head.number.value - 1
    val tip = headers.last
    clearQueues()
      .copy(
        waitingHeaders = headers.toList.toVector,
        lastBlock = below,
        nextDispatchBlock = tip.number.value + 1,
        unconfirmedHandover = None,
        following = Some(BlockFetcherState.FollowedBranch(tip.hash, headers.size, maxBytes, 0L, now, now))
      )
      .withPossibleNewTopAt(tip.number.value)

  /** `blocks` of the branch being fetched arrived at `now`, from `peer`: their bytes are counted against its bound. */
  def countedForTheBranch(blocks: Seq[Block], now: FiniteDuration, peer: Option[PeerId] = None): BlockFetcherState =
    copy(following = following.map { f =>
      f.copy(
        bytes = f.bytes + blocks.iterator.map(Block.size).sum,
        arrived = f.arrived + blocks.size,
        progressAt = if blocks.isEmpty then f.progressAt else now,
        lastPeer = peer.orElse(f.lastPeer)
      )
    })

  /** An announced block is handed to the importer: it is the last block, until the importer says otherwise. */
  def handedOver(nr: BigInt): BlockFetcherState =
    copy(lastBlock = nr, knownTop = nr, unconfirmedHandover = Some(nr))

  /** The importer imported announced block `nr`. A handover rolled back meanwhile (see [[withoutUnconfirmedHandover]])
    * is the last block again when it is the one right after it and nothing is queued.
    */
  def handoverImported(nr: BigInt): BlockFetcherState =
    if unconfirmedHandover.exists(_ <= nr) then copy(unconfirmedHandover = None)
    else if hasEmptyBuffer && nr == lastBlock + 1 then copy(lastBlock = nr)
    else this

  /** The block handed over without an answer is not counted as the last: back to before it, so what follows it is
    * fetched with it, whatever became of it.
    */
  def withoutUnconfirmedHandover: BlockFetcherState =
    unconfirmedHandover.fold(this)(nr => copy(lastBlock = nr - 1, unconfirmedHandover = None))

  /** The node's own chain has executed up to block `nr` without regular sync (`engine_newPayload` and the fork choice):
    * with nothing queued, fetching goes on from the block after it. A request from below would ask peers for blocks
    * this node holds, and past the head of a peer that is no further than this node. Ignored with blocks queued, which
    * carry their own position, and for a head at or below the last block, where only an invalidation moves back. The
    * answer to a request already with a peer is discarded, as [[clearQueues]] does: it starts below the new position.
    * `stateRoot` is the recent root peers can serve, which the headers no longer fetched would have brought.
    */
  def advancedToCanonicalHead(nr: BigInt, stateRoot: TrieRoot): BlockFetcherState =
    if nr > lastBlock && hasEmptyBuffer then
      withPossibleNewTopAt(nr)
        .copy(lastBlock = nr)
        .clearQueues()
        .copy(
          unconfirmedHandover = None,
          recentCanonicalStateRoot = Some(stateRoot),
          jumpedTo = Some(nr),
          wentBackAt = None
        )
    else copy(wentBackAt = None)

  /** The consensus layer named a head the node has not executed, on a branch whose lowest block to import is `nr`. When
    * [[advancedToCanonicalHead]] took fetching past `nr`, that branch's blocks would never be asked for: every request
    * starts above them. So fetching goes back to `from`, at or below `nr`: low enough to start on this node's own
    * chain, below where the branch leaves it. Blocks that start on the branch have no known parent, and the importer
    * then waits for a branch as high as its best block, which peers may not have. The head is named again every slot,
    * and going back again would discard the request in flight, so until the next such move forward it goes back for a
    * lower block still, or, while no head is executed, once per [[BlockFetcherState.GoBackAgainAfter]] when fetching
    * has passed `nr` again: peers that did not have the branch yet served the chain it leaves (B-1106). Ignored with
    * blocks queued, as there. `now` is a monotonic clock's reading.
    */
  def backToUnexecutedBranch(nr: BigInt, from: BigInt, now: FiniteDuration): BlockFetcherState =
    val leftBehind = jumpedTo.exists(nr <= _)
    val passedAgain = nr <= lastBlock && wentBackAt.exists(now - _ >= BlockFetcherState.GoBackAgainAfter)
    if from <= lastBlock && (leftBehind || passedAgain) && hasEmptyBuffer then
      // the next block asked for is the one below the block it is given
      invalidateBlocksFrom(from + 1, None)._2.copy(jumpedTo = Some(nr - 1), wentBackAt = Some(now))
    else this

  def isFetching: Boolean = isFetchingHeaders || isFetchingBodies

  // true if at least one header request is outstanding (either live or pending discard)
  def isFetchingHeaders: Boolean = inFlightHeaders > 0 || headersToIgnore > 0

  // true if we can dispatch a new header request right now
  def canDispatchHeaders: Boolean = headersToIgnore == 0 && inFlightHeaders < MaxConcurrentHeaderSlots

  def hasEmptyBuffer: Boolean = readyBlocks.isEmpty && waitingHeaders.isEmpty

  def hasFetchedTopHeader: Boolean = nextBlockToFetch == knownTop + 1

  def isOnTop: Boolean = hasFetchedTopHeader && hasEmptyBuffer

  def hasReachedSize(size: Int): Boolean = (readyBlocks.size + waitingHeaders.size) >= size

  // Import backpressure: importer can't keep up — pause the whole pipeline.
  def hasImporterBackpressure(maxReady: Int): Boolean = readyBlocks.size >= maxReady

  // Header pre-fetch depth: enough headers are already queued ahead of body fetching.
  def hasEnoughWaitingHeaders(maxWaiting: Int): Boolean = waitingHeaders.size >= maxWaiting

  def lowestBlock: BigInt =
    readyBlocks.headOption
      .map(_.number.value)
      .orElse(waitingHeaders.headOption.map(_.number.value))
      .getOrElse(lastBlock)

  /** Next block number to be fetched, calculated in a way to maintain local queues consistency, even if `lastBlock`
    * property is much higher - it's more important to have this consistency here and allow standard
    * rollback/reorganization mechanisms to kick in if we get too far with mining, therefore `lastBlock` is used here
    * only if blocks and headers queues are empty
    */
  def nextBlockToFetch: BigInt = waitingHeaders.lastOption
    .map(_.number.value)
    .orElse(readyBlocks.lastOption.map(_.number.value))
    .getOrElse(lastBlock) + 1

  def takeHashes(amount: Int): Seq[ByteString] = waitingHeaders.take(amount).map(_.hash.value)

  def appendHeaders(headers: Seq[BlockHeader]): Either[ValidationErrors, BlockFetcherState] =
    validatedHeaders(headers.sortBy(_.number)).map { validHeaders =>
      val lastNumber = HeadersSeq.lastNumber(validHeaders)
      val newRecentRoot = validHeaders.lastOption.map(_.stateRoot).orElse(recentCanonicalStateRoot)
      withPossibleNewTopAt(lastNumber)
        .copy(
          waitingHeaders = waitingHeaders ++ validHeaders,
          // Any successful append clears the consecutive-rejection counter
          consecutiveHeaderRejections = 0,
          recentCanonicalStateRoot = newRecentRoot
        )
    }

  /** Record that a header-fetch response was rejected by validation. Incremented on every rejection; reset to 0 by
    * appendHeaders on success. The threshold at which BlockFetcher should trigger a stale-tip recovery is
    * [[BlockFetcher.HeaderRejectionRewindThreshold]].
    */
  def recordHeaderRejection(): BlockFetcherState =
    copy(consecutiveHeaderRejections = consecutiveHeaderRejections + 1)

  /** Add a header response to the out-of-order buffer, keyed by the first block number in the batch. */
  def bufferHeaders(headers: Seq[BlockHeader]): BlockFetcherState =
    headers.headOption.fold(this)(h => copy(responseBuffer = responseBuffer.updated(h.number.value, headers)))

  /** Drain all contiguous buffered header batches whose first block immediately follows the current waitingHeaders tail
    * (or lastBlock+1 if waitingHeaders is empty). Returns the drained headers and the new state with those entries
    * removed from the buffer.
    */
  def drainOrderedHeaders: (Seq[BlockHeader], BlockFetcherState) =
    val nextExpected = waitingHeaders.lastOption
      .map(_.number.value + 1)
      .orElse(readyBlocks.lastOption.map(_.number.value + 1))
      .getOrElse(lastBlock + 1)

    @tailrec
    def collect(
        expected: BigInt,
        buf: SortedMap[BigInt, Seq[BlockHeader]],
        acc: Seq[BlockHeader]
    ): (Seq[BlockHeader], SortedMap[BigInt, Seq[BlockHeader]]) =
      buf.headOption match
        case Some((startNr, hdrs)) if startNr == expected =>
          val nextEnd = hdrs.lastOption.map(_.number.value + 1).getOrElse(expected)
          collect(nextEnd, buf.tail, acc ++ hdrs)
        case _ => (acc, buf)

    val (drained, newBuf) = collect(nextExpected, responseBuffer, Seq.empty)
    (drained, copy(responseBuffer = newBuf))

  /** True when enough independent peers have rejected the current queue state to conclude our waitingHeaders /
    * readyBlocks tip is stale (e.g. orphaned after a tip reorg, or seeded wrong at the fast-sync → regular-sync
    * handoff). Caller should rewind with [[InvalidateBlocksFrom]] and refresh from storage.
    */
  def shouldRewindOnRejections(threshold: Int): Boolean =
    consecutiveHeaderRejections >= threshold

  /** Validates received headers consistency and their compatibility with the state
    */
  private def validatedHeaders(headers: Seq[BlockHeader]): Either[ValidationErrors, Seq[BlockHeader]] =
    if headers.isEmpty then Right(headers)
    else
      headers
        .asRight[ValidationErrors]
        .ensure(HeadersNotFormingSeq)(HeadersSeq.areChain)
        .ensure(HeadersNotMatchingReadyBlocks)(checkConsistencyWithReadyBlocks)
        .ensure(HeadersNotMatchingWaitingHeaders)(headers =>
          (waitingHeaders.lastOption, headers.headOption).mapN(_.isParentOf(_)).getOrElse(true)
        )

  private def checkConsistencyWithReadyBlocks(headers: Seq[BlockHeader]): Boolean =
    (readyBlocks.lastOption, headers.headOption) match
      case (Some(last), Some(head)) if waitingHeaders.isEmpty => last.header.isParentOf(head)
      case _                                                  => true

  def validateNewBlockHashes(hashes: Seq[BlockHash]): Either[String, Seq[BlockHash]] =
    hashes
      .asRight[String]
      .ensure("Hashes are empty")(_.nonEmpty)
      .ensure("Hashes should form a chain")(hashes =>
        hashes.zip(hashes.tail).forall { case (a, b) =>
          a.number + 1 == b.number
        }
      )

  /** When bodies are requested, the response don't need to be a complete sub chain, even more, we could receive an
    * empty chain and that will be considered valid. Here we just validate that the received bodies corresponds to an
    * ordered subset of the requested headers.
    */
  def validateBodies(receivedBodies: Seq[BlockBody]): Either[BlacklistReason, Seq[Block]] =
    bodiesAreOrderedSubsetOfRequested(waitingHeaders, receivedBodies)
      .toRight(BlacklistReason.UnrequestedBodies)

  // Checks that the received block bodies are an ordered subset of the ones requested
  @annotation.nowarn("id=E029")
  // DEFERRED 2026-11-05 (spec 020 DC-4, see specs/020-scala-3-9-lts-migration/dc4-ledger.md): Scala 3.9 says this
  // match may not be exhaustive (counter-example `(_, Seq(_, _*))`). The cases look complete, so it may be a false
  // positive on `Seq()` / `+:`, but adding a case would be a behaviour change (DC-8): analysed in a follow-up (#1716).
  @tailrec
  private def bodiesAreOrderedSubsetOfRequested(
      requestedHeaders: Seq[BlockHeader],
      respondedBodies: Seq[BlockBody],
      matchedBlocks: Vector[Block] = Vector.empty
  ): Option[Seq[Block]] =
    (requestedHeaders, respondedBodies) match
      case (Seq(), _ +: _) => None
      case (_, Seq())      => Some(matchedBlocks)
      case (header +: remainingHeaders, body +: remainingBodies) =>
        val doMatch = blockValidator.validateHeaderAndBody(header, body).isRight
        if doMatch then
          bodiesAreOrderedSubsetOfRequested(remainingHeaders, remainingBodies, matchedBlocks :+ Block(header, body))
        else bodiesAreOrderedSubsetOfRequested(remainingHeaders, respondedBodies, matchedBlocks)

  /** If blocks is empty collection - headers in queue are removed as the cause is:
    *   - the headers are from rejected fork and therefore it won't be possible to resolve blocks for them
    *   - given peer is still syncing (quite unlikely due to preference of peers with best total difficulty when making
    *     a request)
    */
  def handleRequestedBlocks(blocks: Seq[Block], fromPeer: PeerId): BlockFetcherState =
    if blocks.isEmpty then
      // the headers of a branch the importer validated are not those of a rejected fork: a peer that lacks the bodies
      // says nothing of them, and another is asked (T362)
      if following.isDefined then this
      else copy(waitingHeaders = Vector.empty)
    else
      blocks.foldLeft(this) { case (state, block) =>
        state.enqueueRequestedBlock(block, fromPeer)
      }

  /** If the requested block is not the next in the line in the waiting headers queue, we opt for not adding it in the
    * ready blocks queue.
    */
  def enqueueRequestedBlock(block: Block, fromPeer: PeerId): BlockFetcherState =
    waitingHeaders.headOption
      .map { waitingHeader =>
        if waitingHeader.hash == block.hash then
          enqueueReadyBlock(block, fromPeer)
            .withPossibleNewTopAt(block.number.value)
            .copy(
              waitingHeaders = waitingHeaders.tail
            )
        else this
      }
      .getOrElse(this)

  def enqueueReadyBlock(block: Block, fromPeer: PeerId): BlockFetcherState =
    withPeerForBlocks(fromPeer, Seq(block.number.value))
      .copy(readyBlocks = readyBlocks :+ block)

  def pickBlocks(amount: Int): Option[(NonEmptyList[Block], BlockFetcherState)] =
    if readyBlocks.nonEmpty then
      val (picked, rest) = readyBlocks.splitAt(amount)
      Some(
        (
          NonEmptyList(picked.head, picked.tail.toList),
          copy(readyBlocks = rest, lastBlock = picked.last.number.value, unconfirmedHandover = None)
        )
      )
    else None

  /** Returns all the ready blocks but only if it includes blocks with number:
    *   - lower = min(from, atLeastWith)
    *   - upper = max(from, atLeastWith)
    */
  def strictPickBlocks(from: BigInt, atLeastWith: BigInt): Option[(NonEmptyList[Block], BlockFetcherState)] =
    val lower = from.min(atLeastWith)
    val upper = from.max(atLeastWith)

    readyBlocks.some
      .filter(_.headOption.exists(block => block.number.value <= lower))
      .filter(_.lastOption.exists(block => block.number.value >= upper))
      .filter(_.nonEmpty)
      .map(blocks =>
        (
          NonEmptyList(blocks.head, blocks.tail.toList),
          copy(
            readyBlocks = Vector.empty,
            lastBlock = blocks.last.number.value,
            unconfirmedHandover = None,
            following = None
          )
        )
      )

  def clearQueues(): BlockFetcherState =
    // We can't start completely from scratch as requests could be in progress; keep special
    // track of them so their responses are discarded rather than applied to the new state.
    // Move all live in-flight headers to the "ignore" bucket; new dispatches are blocked
    // until headersToIgnore drains to zero.
    val newFetchingBodiesState =
      if fetchingBodiesState == AwaitingBodies then AwaitingBodiesToBeIgnored else fetchingBodiesState
    copy(
      readyBlocks = Vector.empty,
      waitingHeaders = Vector.empty,
      responseBuffer = SortedMap.empty,
      headersToIgnore = headersToIgnore + inFlightHeaders,
      inFlightHeaders = 0,
      // Reset the dispatch window to after lastBlock so when dispatching resumes
      // it starts from the right position.
      nextDispatchBlock = lastBlock + 1,
      fetchingBodiesState = newFetchingBodiesState,
      following = None
    )

  def invalidateBlocksFrom(nr: BigInt): (Option[PeerId], BlockFetcherState) = invalidateBlocksFrom(nr, Some(nr))

  def invalidateBlocksFrom(nr: BigInt, toBlacklist: Option[BigInt]): (Option[PeerId], BlockFetcherState) =
    val newLastBlock = (nr - 2).max(0)
    (
      toBlacklist.flatMap(blockProviders.get),
      this
        .clearQueues()
        .copy(
          lastBlock = newLastBlock,
          unconfirmedHandover = None,
          // clearQueues() sets nextDispatchBlock = old lastBlock + 1; override it to match the new lastBlock
          // so the next dispatch starts from the correct position after invalidation.
          nextDispatchBlock = newLastBlock + 1,
          blockProviders = blockProviders - nr
        )
    )

  def exists(hash: ByteString): Boolean = existsInReadyBlocks(hash) || existsInWaitingHeaders(hash)

  private def existsInWaitingHeaders(hash: ByteString): Boolean = waitingHeaders.exists(_.hash.value == hash)

  private def existsInReadyBlocks(hash: ByteString): Boolean = readyBlocks.exists(_.hash.value == hash)

  def withLastBlock(nr: BigInt): BlockFetcherState = copy(lastBlock = nr, unconfirmedHandover = None)

  def withKnownTopAt(nr: BigInt): BlockFetcherState = copy(knownTop = nr)

  def withPossibleNewTopAt(nr: BigInt): BlockFetcherState =
    if nr > knownTop then withKnownTopAt(nr)
    else this
  def withPossibleNewTopAt(nr: Option[BigInt]): BlockFetcherState = nr.map(withPossibleNewTopAt).getOrElse(this)

  def withPeerForBlocks(peerId: PeerId, blocks: Seq[BigInt]): BlockFetcherState =
    copy(blockProviders = blockProviders ++ blocks.map(block => block -> peerId))

  // Advance the dispatch window for one new request of the given size.
  def withNewHeadersFetch(requestSize: BigInt): BlockFetcherState =
    copy(
      inFlightHeaders = inFlightHeaders + 1,
      nextDispatchBlock = nextDispatchBlock + requestSize
    )

  // Called when a header response arrives — decrements the appropriate counter.
  def withHeaderFetchReceived: BlockFetcherState =
    if headersToIgnore > 0 then copy(headersToIgnore = headersToIgnore - 1)
    else copy(inFlightHeaders = (inFlightHeaders - 1).max(0))

  def isFetchingBodies: Boolean = fetchingBodiesState != NotFetchingBodies
  def withNewBodiesFetch: BlockFetcherState = copy(fetchingBodiesState = AwaitingBodies)
  def withBodiesFetchReceived: BlockFetcherState = copy(fetchingBodiesState = NotFetchingBodies)

  def status: Map[String, Any] = Map(
    "ready blocks" -> readyBlocks.size,
    "known top" -> knownTop,
    "is on top" -> isOnTop
  )

  def statusDetailed: Map[String, Any] = Map(
    "fetched headers" -> waitingHeaders.size,
    "inFlightHeaders" -> inFlightHeaders,
    "headersToIgnore" -> headersToIgnore,
    "nextDispatchBlock" -> nextDispatchBlock,
    "fetching bodies" -> isFetchingBodies,
    "fetched top header" -> hasFetchedTopHeader,
    "first header" -> waitingHeaders.headOption.map(_.number),
    "first block" -> readyBlocks.headOption.map(_.number),
    "last block" -> lastBlock
  )

object BlockFetcherState:

  /** A branch being fetched whole for the importer, which validated its headers and found them the heavier (T362).
    *
    * @param tip
    *   its last block, which names it
    * @param blocks
    *   how many blocks it has
    * @param maxBytes
    *   the most bytes of its blocks that may wait in memory
    * @param bytes
    *   the bytes of those that arrived
    * @param startedAt
    *   when it was begun, and `progressAt` when a block of it last arrived: a monotonic clock's readings
    * @param arrived
    *   how many of its blocks arrived
    * @param lastPeer
    *   who answered last, with blocks of it or with none
    */
  final case class FollowedBranch(
      tip: com.chipprbots.ethereum.domain.BlockHash,
      blocks: Int,
      maxBytes: Long,
      bytes: Long,
      startedAt: FiniteDuration,
      progressAt: FiniteDuration,
      arrived: Int = 0,
      lastPeer: Option[PeerId] = None
  ):
    def overTheCap: Boolean = bytes > maxBytes

    /** Whether it is given up at `now`: no block of it for three of the longest waits for a peer, or, however it
      * trickles in, that and a second for each of its blocks.
      */
    def stalled(now: FiniteDuration, longestWait: FiniteDuration): Boolean =
      now - progressAt >= longestWait * 3 || now - startedAt >= longestWait * 3 + blocks.seconds

  /** How long fetching waits before it goes back again for a branch that peers did not serve the last time (B-1106). */
  val GoBackAgainAfter: FiniteDuration = 1.minute

  case class StateNodeFetcher(hash: ByteString, replyTo: ActorRef[FetchResponse])

  // Maximum number of concurrent in-flight header requests per sync session.
  // Each slot dispatches to the best available peer for a disjoint block range.
  // go-ethereum uses dynamic capacity per peer; 3 is a conservative static limit
  // that already eliminates the single-slot bottleneck without risking bandwidth waste.
  // Concurrency limit for parallel header fetch slots. Set to 1 until the sync tests
  // are updated for the multi-slot model in TEST-001c ([15]).
  val MaxConcurrentHeaderSlots: Int = 1

  def initial(
      importer: ActorRef[BlockImporter.Command],
      blockValidator: BlockValidator,
      lastBlock: BigInt
  ): BlockFetcherState =
    BlockFetcherState(
      importer = importer,
      blockValidator = blockValidator,
      readyBlocks = Vector.empty,
      waitingHeaders = Vector.empty,
      inFlightHeaders = 0,
      headersToIgnore = 0,
      nextDispatchBlock = lastBlock + 1,
      fetchingBodiesState = NotFetchingBodies,
      lastBlock = lastBlock,
      knownTop = lastBlock + 1,
      blockProviders = Map()
    )

  trait FetchingBodiesState
  case object NotFetchingBodies extends FetchingBodiesState
  case object AwaitingBodies extends FetchingBodiesState

  /** Bodies request in progress but will be ignored due to invalidation State used to keep track of pending request to
    * prevent multiple requests in parallel
    */
  case object AwaitingBodiesToBeIgnored extends FetchingBodiesState

  sealed trait ValidationErrors:
    def description: String
  case object HeadersNotFormingSeq extends ValidationErrors:
    val description = "Given headers should form a sequence without gaps"
  case object HeadersNotMatchingReadyBlocks extends ValidationErrors:
    val description = "Given headers should form a sequence with ready blocks"
  case object HeadersNotMatchingWaitingHeaders extends ValidationErrors:
    val description = "Given headers should form a chain with waiting headers"
