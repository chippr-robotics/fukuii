package com.chipprbots.ethereum.blockchain.sync

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.Scheduler
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout

import scala.annotation.tailrec
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerManagerActor.PeerConfiguration
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.MessageSerializable
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.rlp.encode
import com.chipprbots.ethereum.rlp.rawDecode
import com.chipprbots.ethereum.transactions.BlobCells
import com.chipprbots.ethereum.transactions.BlobHolding
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.ByteStringUtils

/** BlockchainHost actor is in charge of replying to the peer's requests for blockchain data, which includes both node
  * and block data.
  */
object BlockchainHostActor:

  sealed trait Command
  final private[sync] case class PeerEventReceived(ev: PeerEvent) extends Command

  private val requestMsgsCodes =
    Set(
      Codes.GetReceiptsCode,
      Codes.GetBlockBodiesCode,
      Codes.GetBlockHeadersCode,
      Codes.GetPooledTransactionsCode,
      Codes.GetBlockAccessListsCode,
      Codes.GetCellsCode
    )

  /** EIP-8159: "The recommended soft limit for `BlockAccessLists` responses is 2 MiB" (go-ethereum
    * `softResponseLimit`).
    */
  private val BlockAccessListsSoftLimitBytes: Long = 2L * 1024 * 1024

  /** Most entries one `BlockAccessLists` response carries, bounding the store reads a single request can cause
    * (go-ethereum `maxBALsServe`; EIP-8159 leaves the count "subject to implementation-defined limits").
    */
  private val MaxBlockAccessListsServe: Int = 1024

  /** The peers with a parity `GetCells` queued or running: at most one each. Cleared when the task ends, however it
    * ends, so a peer that disconnects leaves nothing behind.
    */
  private val parityPeers: java.util.Set[com.chipprbots.ethereum.network.PeerId] =
    java.util.concurrent.ConcurrentHashMap.newKeySet[com.chipprbots.ethereum.network.PeerId]()

  /** Where the KZG work of a `GetCells` runs: two daemon threads and 32 waiting requests, never the actor's dispatcher.
    */
  private val kzgExecutor: ThreadPoolExecutor =
    val executor = new ThreadPoolExecutor(
      2,
      2,
      30,
      TimeUnit.SECONDS,
      new ArrayBlockingQueue[Runnable](32),
      (r: Runnable) =>
        val t = new Thread(r, "host-cells-kzg")
        t.setDaemon(true)
        t
    )
    executor.allowCoreThreadTimeOut(true)
    executor

  /** go-ethereum `softResponseLimit`: about 2 MiB of cells in one `Cells` reply. */
  private val CellsSoftLimitBytes: Int = 2 * 1024 * 1024

  /** Most hashes one `GetCells` is answered for (go-ethereum `maxCellsServe`). */
  private val MaxCellsServe: Int = 4096

  /** An EIP-8159 entry for a list this node does not hold: the RLP empty string, 0x80. */
  private val UnavailableBlockAccessList: RLPValue = RLPValue(Array.emptyByteArray)

  def apply(
      blockchainReader: BlockchainReader,
      peerConfiguration: PeerConfiguration,
      peerEventBusActor: typed.ActorRef[PeerEventBusCommand],
      networkPeerManagerActor: typed.ActorRef[NetworkPeerManagerActor.Command],
      pendingTransactionsManager: typed.ActorRef[
        com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
      ],
      cellsExecutor: Executor = kzgExecutor
  ): Behavior[Command] = Behaviors.setup { context =>
    given ec: ExecutionContext = context.executionContext
    given timeout: Timeout = Timeout(3.seconds)
    given scheduler: Scheduler = context.system.scheduler
    // The logger, taken here: an ask's callback runs off the actor thread, where `context` may not be used.
    val log = context.log

    // Typed subscriber ref: PEA's Classic shell captures sender() as the subscriber. The adapter lifts
    // delivered PeerEvents into this behavior's Command, then routes them back through the Classic event bus.
    val peerEventAdapter: typed.ActorRef[PeerEvent] =
      context.messageAdapter[PeerEvent](PeerEventReceived(_))

    peerEventBusActor ! SubscribeCmd(MessageClassifier(requestMsgsCodes, PeerSelector.AllPeers), peerEventAdapter)

    /** A peer's GetPooledTransactions is answered by the pool, which knows the peer's protocol version: from eth/72 on
      * a blob tx is served without its blobs (EIP-8070).
      */
    def handleGetPooledTransactions(
        txHashes: Seq[ByteString],
        requestId: BigInt,
        peerId: com.chipprbots.ethereum.network.PeerId
    ): Unit =
      pendingTransactionsManager ! PendingTransactionsManager.ServePooledTransactions(requestId, txHashes, peerId)

    /** ETH72 GetCells (EIP-8070): the requested cells of the blob txs the pool holds, from their stored sidecars. As
      * go-ethereum's answerGetCells: a tx this node holds no blobs of is left out of the reply, the rest keep their
      * request order, and the mask is echoed, or narrowed to what is held in part ([[BlobHolding.servedMask]]). The
      * reply stops after about 2 MiB of cells (go-ethereum `softResponseLimit / cell size`) and after [[MaxCellsServe]]
      * hashes looked at, so one request cannot cost unbounded KZG work.
      */
    def handleGetCells(
        requestId: BigInt,
        hashes: Seq[ByteString],
        mask: ByteString,
        peerId: com.chipprbots.ethereum.network.PeerId
    ): Unit =
      import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
      val asked = hashes.take(MaxCellsServe)
      if !BlobCells.wellFormed(mask) then
        log.debug("HOST_CELLS: requestId={} has a {}-byte mask, answering with none", requestId, mask.length)
        networkPeerManagerActor ! NetworkPeerManagerActor.SendMessageCmd(
          ETHPackets.Cells(requestId, Seq.empty, Seq.empty, mask),
          peerId
        )
      else
        pendingTransactionsManager
          .ask[PendingTransactionsManager.BlobSidecarsResponse](ref =>
            PendingTransactionsManager.GetBlobSidecarsReq(asked, ref)
          )
          .foreach { response =>
            val budget = CellsSoftLimitBytes / BlobCells.CellSize
            val served =
              BlobHolding.servedMask(mask, response.networkForms.nonEmpty, asked.flatMap(response.sampled.get))
            def answer(): Vector[(ByteString, Seq[ByteString])] =
              BlobCells.answer(asked, response.networkForms, served, budget, sampled = response.sampled)
            def reply(answered: Seq[(ByteString, Seq[ByteString])]): Unit =
              log.debug(
                "HOST_CELLS: requestId={} requested={} returned={} cells={}",
                requestId,
                hashes.size,
                answered.size,
                answered.iterator.map(_._2.size).sum
              )
              networkPeerManagerActor ! NetworkPeerManagerActor.SendMessageCmd(
                ETHPackets.Cells(requestId, answered.map(_._1), answered.map(_._2), served),
                peerId
              )
            if !BlobCells.needsParity(mask) || response.networkForms.isEmpty then
              // Data cells are slices of the blob, and those of a tx held in part are stored, no KZG: answered here, whatever the executor below is busy with.
              reply(answer())
            else if !parityPeers.add(peerId) then
              // One parity request per peer at a time: it is how a peer keeps the executor full.
              log.debug("HOST_CELLS: peer {} already has a parity request queued, answering with none", peerId)
              reply(Nil)
            else
              // Off the dispatcher: a parity cell is a KZG computation of its whole blob. The pool is bounded; a request
              // it has no room for is answered with no cells, which asks nothing of the peer but to try later.
              try
                cellsExecutor.execute { () =>
                  try
                    // no native KZG library: a LinkageError, which Try does not take; the peer is answered all the same
                    val answered =
                      try answer()
                      catch case _: LinkageError => Nil
                    reply(answered)
                  finally parityPeers.remove(peerId)
                }
              catch
                case _: RejectedExecutionException =>
                  parityPeers.remove(peerId)
                  reply(Nil)
          }

    /** Cutoff first, as JSON-RPC (spec 018 C9 d8, herald's note): a block below the history cutoff is served as not
      * held, whether its rows still exist or not, so a peer is answered by what this node advertises. The prefix rule
      * below then gives an empty reply to an ascending run that starts below the cutoff and the prefix of a descending
      * one, as go-ethereum's handlers do for a pruned node. Reads no header with no cutoff recorded.
      */
    def servedAboveTheCutoff(): ByteString => Boolean =
      val cutoff = blockchainReader.historyRange.current.cutoff
      if cutoff <= 0 then _ => true
      else hash => blockchainReader.getBlockHeaderByHash(BlockHash(hash)).forall(_.number.value >= cutoff)

    /** Receipts for the requested blocks, stopping at the first block we lack, as go-ethereum does (`if results == nil
      * { break }`). A reply is matched to the request by position, so skipping a block would shift every later block's
      * receipts onto the wrong hash in the requester's hands.
      */
    def receiptsPrefix(blockHashes: Seq[ByteString]): Seq[Seq[Receipt]] =
      val served = servedAboveTheCutoff()
      blockHashes.iterator
        .take(peerConfiguration.fastSyncHostConfiguration.maxReceiptsPerMessage)
        .map(hash => Option.when(served(hash))(()).flatMap(_ => blockchainReader.getReceiptsByHash(BlockHash(hash))))
        .takeWhile(_.isDefined)
        .flatten
        .toSeq

    /** Bodies for the requested blocks, stopping at the first block we lack — same "reply matched by position"
      * reasoning as receiptsPrefix (#18) — and once the bytes already accumulated reach go-ethereum's softResponseLimit
      * (2 MiB, eth/protocols/eth/handler.go's ServiceGetBlockBodiesQuery), whichever comes first. Still capped at
      * maxBlocksBodiesPerMessage. Previously this used `hashes.take(N).flatMap(getBlockBodyByHash)`, which silently
      * DROPPED a missing body and kept going — `flatMap` discards `None`s rather than stopping — so a later known body
      * shifted into the earlier missing block's reply slot.
      *
      * The budget check happens BEFORE fetching/measuring the next candidate body, using only the bytes already
      * accumulated from PRIOR bodies — exactly go-ethereum's `if bytes >= softResponseLimit { break }`, checked ahead
      * of `bytes += len(data)`. This means the response can overshoot the 2 MiB budget by up to one body's size, and
      * the body that crosses the limit is still included — not "a body that would blow the budget is left out": a
      * `cumBytes + bodyBytes > limit` look-ahead check (the earlier version of this comment/code) would exclude a body
      * whose OWN size exceeds 2 MiB even when it's the very first candidate, so a peer asking for a single block whose
      * body alone is over 2 MiB would get an empty BlockBodies every time and could never fetch that block from fukuii
      * — a liveness bug, not a safety one. Only a body requested AFTER the budget is already exhausted gets left out.
      */
    def bodiesPrefix(blockHashes: Seq[ByteString]): Seq[BlockBody] =
      import com.chipprbots.ethereum.domain.BlockBody.BlockBodyEnc
      val SoftResponseLimitBytes = 2L * 1024 * 1024 // go-ethereum eth/protocols/eth/handler.go softResponseLimit

      val served = servedAboveTheCutoff()
      val available = blockHashes.iterator
        .take(peerConfiguration.fastSyncHostConfiguration.maxBlocksBodiesPerMessage)
        .map(hash => Option.when(served(hash))(()).flatMap(_ => blockchainReader.getBlockBodyByHash(BlockHash(hash))))
        .takeWhile(_.isDefined)
        .flatten
        .toSeq

      val (fitting, _, _) = available.foldLeft((Vector.empty[BlockBody], 0L, false)) {
        case (acc @ (_, _, true), _) => acc
        case ((bodies, cumBytes, false), _) if cumBytes >= SoftResponseLimitBytes =>
          (bodies, cumBytes, true) // budget already exhausted by prior bodies — stop before this one
        case ((bodies, cumBytes, false), body) =>
          // Always include: this may push cumBytes past the limit, which is correct — go-ethereum measures a
          // body only AFTER deciding to include it, so the body that crosses the limit still ships.
          val bodyBytes = encode(body.toRLPEncodable).length.toLong
          (bodies :+ body, cumBytes + bodyBytes, false)
      }
      fitting

    /** The EIP-8159 `BlockAccessLists` entries for a `GetBlockAccessLists` request, with how many of them are lists and
      * their total size.
      *
      * One entry per requested hash, in request order ("Each element corresponds to a block hash from the request, in
      * order"): the EIP-7928 list stored for that block (`BlockchainReader.getBlockAccessListByHash`) as it is stored —
      * the canonical RLP written once the block validated against it, whose keccak256 is the header's
      * `blockAccessListHash` — or, when this node holds none (an unknown block, a block before Amsterdam or on ETC, a
      * list never stored), the RLP empty string: "The RLP empty string (`0x80`) is returned for blocks where the BAL is
      * unavailable." An empty LIST (0xc0) is itself a valid access list, so it cannot stand for absence, and no entry
      * is skipped: the requester matches entries to hashes by position.
      *
      * Stops before an entry, cutting the tail, once the lists already served reach the 2 MiB soft limit or the
      * response holds 1,024 entries. That is go-ethereum `serviceGetBlockAccessListsQuery`
      * (eth/protocols/eth/handlers.go), which checks `bytes >= softResponseLimit || bals.Len() >= maxBALsServe` ahead
      * of each lookup and counts only served lists: the list that crosses the limit still ships, and one list over 2
      * MiB is served alone — "the soft limit governs when to stop appending additional items, not the maximum size of
      * an individual item" (EIP-8159).
      *
      * A stored list goes into the response through the RLP reader; the writer gives back exactly the bytes read for
      * any canonical encoding, and every stored list is one (`BlockAccessList.toBytes`). One that cannot be read (a
      * damaged store) is logged at ERROR and answered as unavailable, rather than failing the response and stopping
      * this actor, which serves every peer.
      */
    def blockAccessListEntries(blockHashes: Seq[ByteString]): (Vector[RLPEncodeable], Int, Long) =
      @tailrec
      def serve(
          requested: List[ByteString],
          entries: Vector[RLPEncodeable],
          lists: Int,
          bytes: Long
      ): (Vector[RLPEncodeable], Int, Long) =
        requested match
          case hash :: rest if bytes < BlockAccessListsSoftLimitBytes && entries.size < MaxBlockAccessListsServe =>
            blockchainReader.getBlockAccessListByHash(BlockHash(hash)) match
              case None => serve(rest, entries :+ UnavailableBlockAccessList, lists, bytes)
              case Some(stored) =>
                Try(rawDecode(stored.toArray)) match
                  case Success(list) => serve(rest, entries :+ list, lists + 1, bytes + stored.length)
                  case Failure(error) =>
                    context.log.error(
                      "HOST_BLOCK_ACCESS_LISTS: stored access list of block {} ({} bytes) is unreadable, " +
                        "answering it as unavailable: {}",
                      ByteStringUtils.hash2string(hash),
                      stored.length,
                      error.getMessage,
                      error
                    )
                    serve(rest, entries :+ UnavailableBlockAccessList, lists, bytes)
          case _ => (entries, lists, bytes)
      serve(blockHashes.toList, Vector.empty, 0, 0L)

    /** Handles request for block data, which includes receipts, block bodies and headers (all requested by hash)
      *
      * @param message
      *   to be processed
      * @return
      *   message response if message is a request for block data or None if not
      */
    def handleBlockFastDownload(message: Message): Option[MessageSerializable] = message match
      // ETH68 GetReceipts — bloom-inclusive response
      case ETHPackets.GetReceipts(requestId, blockHashes) =>
        import ETHPackets.ReceiptBloomEnc
        val receipts = receiptsPrefix(blockHashes)
        val receiptsRLP = RLPList(receipts.map(rs => RLPList(rs.map(_.toRLPEncodable)*))*)
        context.log.info("HOST_RECEIPTS_ETH68: requestId={} blocks={}", requestId, receipts.size)
        Some(ETHPackets.Receipts68(requestId, receiptsRLP))

      // ETH69 GetReceipts — bloom-ABSENT response per EIP-7642
      case ETHPackets.GetReceipts69(requestId, blockHashes) =>
        import ETHPackets.ReceiptBloomFreeEnc
        val receipts = receiptsPrefix(blockHashes)
        val receiptsRLP = RLPList(receipts.map(rs => RLPList(rs.map(_.toRLPEncodable)*))*)
        context.log.info(
          "HOST_RECEIPTS_ETH69: requestId={} blocks={} (bloom-absent, EIP-7642)",
          requestId,
          receipts.size
        )
        Some(ETHPackets.Receipts69(requestId, receiptsRLP))

      // ETH70 GetReceipts — partial receipt delivery per EIP-7706, mirroring go-ethereum's
      // serviceGetReceiptsQuery70/blockReceiptsToNetwork (eth/protocols/eth/handlers.go, receipt.go).
      // firstBlockReceiptIndex: skip already-received receipts in the first requested block (client resume).
      //
      // Response budget is maxPacketSize (10 MiB — the devp2p wire packet limit go-ethereum's eth/handler.go
      // documents as "commonly enforced by clients"), NOT the 2 MiB softResponseLimit used for
      // headers/bodies/ETH69 receipts. EIP-7706's whole point is letting a receipts response approach the wire
      // limit via chunked delivery instead of being held to the conservative single-shot target — the smaller
      // constant chunked hive's >10 MiB TestGetLargeReceipts block far more finely than go-ethereum would. (That
      // test's empty-trie receipt root was a different defect: the shape of each receipt, see ReceiptBloomFreeEnc.)
      //
      // If the FIRST still-needed receipt of a block does not fit at all (`fittingEncs` empty while there was at
      // least one receipt left to serve), go-ethereum omits that block from the response entirely — never an
      // empty placeholder — and does not flag the response incomplete (`blockReceiptsToNetwork` returns
      // `(nil, false, nil)`; the caller `break`s without appending). Once at least one receipt of a block HAS
      // been included, hitting the limit on a later one truncates normally: that block's partial list is
      // included and `lastBlockIncomplete=true`. A block already fully resumed (`toServe` empty) still gets an
      // explicit empty list and does not stop serving — that is a confirmation, not a truncation.
      case ETHPackets.GetReceipts70(requestId, firstBlockReceiptIndex, blockHashes) =>
        import ETHPackets.ReceiptBloomFreeEnc
        val MaxResponseBytes = 10L * 1024 * 1024 // maxPacketSize per go-ethereum eth/handler.go
        val served = servedAboveTheCutoff() // a block below the history cutoff is not held (spec 018 C9 d8)

        // State: (accumulated per-block RLP lists, lastBlockIncomplete, cumulative bytes, done flag)
        val (blockReceiptLists, lastBlockIncomplete, _, _) =
          blockHashes
            .take(peerConfiguration.fastSyncHostConfiguration.maxReceiptsPerMessage)
            .zipWithIndex
            .foldLeft((Vector.empty[RLPList], false, 0L, false)) {
              case (acc @ (_, _, _, true), _) => acc // already stopped serving — skip remaining
              case ((lists, _, cumBytes, false), (hash, blockIdx)) =>
                Option.when(served(hash))(()).flatMap(_ => blockchainReader.getReceiptsByHash(BlockHash(hash))) match
                  case None => (lists, false, cumBytes, true) // unknown block — stop, like the nil-results break below
                  case Some(receipts) =>
                    val toServe = if blockIdx == 0 then receipts.drop(firstBlockReceiptIndex.toInt) else receipts
                    // Encode per receipt, stopping once the NEXT one would exceed the budget.
                    val (fittingEncs, truncatedMidBlock, newBytes) =
                      toServe.foldLeft((Vector.empty[RLPEncodeable], false, cumBytes)) {
                        case (acc2 @ (_, true, _), _) => acc2
                        case ((encs, false, cb), receipt) =>
                          val enc = receipt.toRLPEncodable
                          val encBytes = encode(enc).length.toLong
                          if cb + encBytes > MaxResponseBytes then (encs, true, cb)
                          else (encs :+ enc, false, cb + encBytes)
                      }
                    if fittingEncs.isEmpty && toServe.nonEmpty then
                      // Nothing fit, even for the first still-needed receipt: omit this block and stop —
                      // matches go-ethereum's (nil, false, nil) / "if results == nil { break }".
                      (lists, false, cumBytes, true)
                    else
                      val blockRLP = RLPList(fittingEncs*)
                      (lists :+ blockRLP, truncatedMidBlock, newBytes, truncatedMidBlock)
            }

        val receiptsRLP = RLPList(blockReceiptLists*)
        context.log.info(
          "HOST_RECEIPTS_ETH70: requestId={} blocks={} incomplete={}",
          requestId,
          blockReceiptLists.size,
          lastBlockIncomplete
        )
        Some(ETHPackets.Receipts70(requestId, lastBlockIncomplete, receiptsRLP))

      // ETH68 GetBlockBodies (via ETHPackets)
      case ETHPackets.GetBlockBodies(requestId, hashes) =>
        val blockBodies = bodiesPrefix(hashes)
        context.log.debug(
          "HOST_BLOCK_BODIES_ETH68: requestId={} requested={} returning={}",
          requestId,
          hashes.size,
          blockBodies.size
        )
        Some(ETHPackets.BlockBodies(requestId, blockBodies))

      // ETH68 GetBlockHeaders (via ETHPackets)
      case ETHPackets.GetBlockHeaders(requestId, block, maxHeaders, skip, reverse) =>
        handleGetBlockHeadersRequest(block, maxHeaders, skip, reverse, Some(requestId))

      // ETH71 GetBlockAccessLists (EIP-8159): the stored EIP-7928 lists, 0x80 for any this node does
      // not hold, in request order — see blockAccessListEntries.
      case ETHPackets.GetBlockAccessLists(requestId, blockHashes) =>
        val (entries, lists, bytes) = blockAccessListEntries(blockHashes)
        context.log.debug(
          "HOST_BLOCK_ACCESS_LISTS: requestId={} requested={} returned={} lists={} bytes={}",
          requestId,
          blockHashes.size,
          entries.size,
          lists,
          bytes
        )
        Some(ETHPackets.BlockAccessLists(requestId, entries))

      case _ => None

    /** Common logic for handling GetBlockHeaders requests from both ETH62 and ETH66+ protocols
      *
      * @param block
      *   Either block number or block hash
      * @param maxHeaders
      *   Maximum number of headers to return
      * @param skip
      *   Number of blocks to skip between headers
      * @param reverse
      *   Whether to return headers in reverse order
      * @param requestIdOpt
      *   Optional request ID for ETH66+ protocol
      * @return
      *   Response message with block headers or None if request is invalid
      */
    def handleGetBlockHeadersRequest(
        block: Either[BigInt, ByteString],
        maxHeaders: BigInt,
        skip: BigInt,
        reverse: Boolean,
        requestIdOpt: Option[BigInt]
    ): Option[MessageSerializable] =
      val blockNumber =
        block.fold(a => Some(a), b => blockchainReader.getBlockHeaderByHash(BlockHash(b)).map(_.number.value))

      blockNumber match
        case Some(startBlockNumber) if startBlockNumber >= 0 && maxHeaders >= 0 && skip >= 0 =>
          val headersCount: BigInt =
            maxHeaders.min(peerConfiguration.fastSyncHostConfiguration.maxBlocksHeadersPerMessage)

          val range =
            if reverse then
              // nosemgrep: fukuii.unbounded-collect (the peer's skip sets the step; the length is headersCount, clamped above)
              startBlockNumber to (startBlockNumber - (skip + 1) * headersCount + 1) by -(skip + 1)
            else
              // nosemgrep: fukuii.unbounded-collect (the peer's skip sets the step; the length is headersCount, clamped above)
              startBlockNumber to (startBlockNumber + (skip + 1) * headersCount - 1) by (skip + 1)

          // Stop at first missing header (contiguous prefix — matches Besu EthServer.java break behavior)
          val blockHeaders: Seq[BlockHeader] =
            LazyList
              .from(range)
              .map(a => blockchainReader.getBlockHeaderByNumber(a))
              .takeWhile(_.isDefined)
              .flatten
              .toSeq

          context.log.debug(
            "GetBlockHeaders: start={} maxReq={} → returning {} headers",
            startBlockNumber,
            headersCount,
            blockHeaders.size
          )

          // Return with requestId (ETH68+ always uses request-id; fallback to 0)
          val requestId = requestIdOpt.getOrElse(BigInt(0))
          Some(ETHPackets.BlockHeaders(requestId, blockHeaders))

        case _ =>
          // Starting block not found in DB — respond with empty list (matches Besu EthServer.java:158-160).
          // Never leave the requester waiting with no response; timeouts cause immediate peer drops.
          context.log.warn(
            "GetBlockHeaders: starting block not found (block={} maxHeaders={} skip={} reverse={}) — responding empty",
            block.fold(_.toString, h => s"0x${h.toArray.map("%02x".format(_)).mkString}"),
            maxHeaders,
            skip,
            reverse
          )
          val requestId = requestIdOpt.getOrElse(BigInt(0))
          Some(ETHPackets.BlockHeaders(requestId, Seq.empty))

    Behaviors.receiveMessage {
      case PeerEventReceived(MessageFromPeer(message, peerId)) =>
        // Handle GetPooledTransactions asynchronously (requires ask to PendingTransactionsManager)
        message match
          case ETHPackets.GetPooledTransactions(requestId, txHashes) =>
            handleGetPooledTransactions(txHashes, requestId, peerId)
          case ETHPackets.GetCells(requestId, hashes, mask) =>
            handleGetCells(requestId, hashes, mask, peerId)
          case _ =>
            val responseOpt = handleBlockFastDownload(message)
            responseOpt.foreach { response =>
              networkPeerManagerActor ! NetworkPeerManagerActor.SendMessageCmd(response, peerId)
              // BLOCK-SERVE: INFO log so we can see which peers are requesting our chain
              // data — useful for detecting when we're serving from an orphan fork.
              val reqLabel = message match
                case ETHPackets.GetBlockHeaders(_, block, max, _, _) =>
                  s"GetBlockHeaders(start=${block.fold(_.toString, h => ByteStringUtils.hash2string(h).take(8))} max=$max)"
                case ETHPackets.GetBlockBodies(_, hashes) => s"GetBlockBodies(${hashes.size})"
                case ETHPackets.GetReceipts(_, hashes)    => s"GetReceipts(${hashes.size})"
                case ETHPackets.GetReceipts69(_, hashes)  => s"GetReceipts69(${hashes.size})"
                case ETHPackets.GetReceipts70(_, firstIdx, hashes) =>
                  s"GetReceipts70(${hashes.size} firstIdx=$firstIdx)"
                case other => other.getClass.getSimpleName
              context.log.debug("BLOCK-SERVE: peer={} req={}", peerId, reqLabel)
            }
        Behaviors.same

      case PeerEventReceived(_) =>
        Behaviors.same
    }
  }
