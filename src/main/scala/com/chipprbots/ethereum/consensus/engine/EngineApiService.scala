package com.chipprbots.ethereum.consensus.engine

import java.security.MessageDigest

import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.util.control.NonFatal

import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator
import com.chipprbots.ethereum.consensus.validators.std.StdBlockValidator
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.domain.Withdrawal.*
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.ChainInsertLock
import com.chipprbots.ethereum.mpt.ByteArraySerializable
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp.encode as rlpEncode
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.PendingTransactionsResponse
import com.chipprbots.ethereum.transactions.TxPoolReset
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.EvmThreads

/** Core Engine API logic. Converts ExecutionPayloads to Blocks, validates, and executes them. Integrates with
  * ForkChoiceManager for CL-driven fork choice.
  */
class EngineApiService(
    blockchainReader: BlockchainReader,
    blockchainWriter: BlockchainWriter,
    blockExecution: BlockExecution,
    forkChoiceManager: ForkChoiceManager,
    pendingTransactionsManager: Option[org.apache.pekko.actor.typed.ActorRef[
      com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command
    ]],
    // How long engine_getPayload may spend bringing a payload up to date with the pool before it serves the payload
    // as built (see resolvePayload). Unbounded here, which keeps the specs deterministic; the node passes
    // EngineApiService.GetPayloadRebuildBudget (NodeBuilder), because the CL gives engine_getPayload 1 s.
    getPayloadRebuildBudget: scala.concurrent.duration.Duration = scala.concurrent.duration.Duration.Inf,
    // The gas limit this node's payloads move toward when the CL names none: go-ethereum's `--miner.gaslimit`
    // (`miner.Config.GasCeil`), see enginePayloadGasLimit. The node passes its `mining.gas-limit-target`; the default is
    // go-ethereum's own, which keeps the specs short.
    builderGasCeil: BigInt = EngineApiService.DefaultBuilderGasCeil,
    // Reference-count side of an executed payload that does not become canonical (see ReorgStateHandler). NoOp for
    // specs with no reference-counted state; the node passes its BlockchainImpl.
    reorgState: com.chipprbots.ethereum.consensus.ReorgStateHandler =
      com.chipprbots.ethereum.consensus.ReorgStateHandler.NoOp,
    // Marked synced by every forkchoiceUpdated that sets the head, as go-ethereum calls SetSynced() there; that is what
    // lets the pool take transactions from peers. None for specs; the node passes its gate.
    txGossipGate: Option[com.chipprbots.ethereum.transactions.TxGossipGate] = None,
    // The unified state layout before its overlay (spec 018 C3b): the hash of the block whose state the disk holds,
    // which is the only block the head can be. `None` on the hash store, and for specs; the node passes its path
    // state storage's anchor.
    stateHeldInPlace: Option[() => Option[ByteString]] = None,
    // The recovery of a state that is no longer held (spec 018 C4d part 3): the stored blocks of a head whose state was
    // lost (a restart, a layer that did not fit) are executed again on a thread of its own, while the consensus client
    // is answered ACCEPTED or SYNCING. Only on the unified layout; `None` on the hash store and for specs.
    stateRecovery: Option[com.chipprbots.ethereum.ledger.StateRecovery] = None,
    // What is made of each recovery a fork choice asked for (spec 018 C5a part 6): when the node cannot follow the
    // head it is named, it says that its state is to be given up for a sync from scratch. It says only, for now.
    escalationWatch: Option[com.chipprbots.ethereum.blockchain.sync.EscalationWatch] = None,
    // The head the tx pool was last reset to (B-253, B-515): the node's one, shared with regular sync's importer, which
    // resets the pool on the moves it makes. A fork choice after one of them resets the pool from the head it left.
    txPoolHead: com.chipprbots.ethereum.transactions.TxPoolHead = new com.chipprbots.ethereum.transactions.TxPoolHead,
    // The extra data of this node's payloads: go-ethereum's `miner.ExtraData` (B-666). The node passes its
    // `mining.header-extra-data`; the default is what `conf/base/mining.conf` ships, the bytes payloads always carried.
    builderExtraData: ByteString = EngineApiService.DefaultBuilderExtraData,
    // B-1139: how long a forkchoiceUpdated whose head's state is no longer held waits for the recovery it asks for,
    // when that recovery executes no more than the recovery's layered bound (StateRecovery.recoversAsLayers), before it
    // answers SYNCING: go-ethereum executes such a head again inside the fork choice (`SetCanonical`'s
    // `recoverAncestors`) and answers VALID. The execution stays on the recovery's thread (data-model Part 2 D, "never
    // inline"); only the answer waits. Zero, no wait, for specs; the node passes EngineApiService.ForkChoiceRecoveryWait.
    forkChoiceRecoveryWait: scala.concurrent.duration.FiniteDuration = scala.concurrent.duration.Duration.Zero,
    // The blobs of the node's pool by versioned hash (B-1281), for engine_getBlobs.
    blobIndex: com.chipprbots.ethereum.transactions.BlobIndex = new com.chipprbots.ethereum.transactions.BlobIndex
)(implicit blockchainConfig: BlockchainConfig, typedScheduler: org.apache.pekko.actor.typed.Scheduler)
    extends Logger:

  // The gate for a head on the unified layout and the layout itself are wired apart: they must agree, or an executed
  // payload would be indexed by number on that layout, and the fork choice's head left ungated (beacon, C4d part 2a).
  // (a spec's stand-in service, which overrides what it answers, may be built with no writer at all)
  require(
    Option(blockchainWriter).forall(writer => stateHeldInPlace.isDefined == writer.holdsStateInPlace),
    "the Engine API is told the block whose state is held exactly when the state is held in place"
  )
  require(stateRecovery.isEmpty || stateHeldInPlace.isDefined, "a state is recovered only on the unified layout")

  import org.apache.pekko.util.Timeout
  import scala.concurrent.duration.*
  implicit private val askTimeout: Timeout = Timeout(3.seconds)

  /** Reset the tx pool from the head it was last reset to onto `head`, which a fork choice has just set (B-253). Pool
    * hygiene only: a reset that fails is logged and the fork choice is answered as it would have been, its head set.
    * Run inline, before the payload build that follows, which then reads the pool as reset: its reads are bounded (a
    * few hundred point reads at worst, on a reorganisation, which is rare), so it is not moved to a blocking thread.
    */
  private def resetThePool(
      pool: org.apache.pekko.actor.typed.ActorRef[PendingTransactionsManager.Command],
      head: ByteString
  ): Unit =
    // From the head the pool was last reset to, by a fork choice or by regular sync's importer (`txPoolHead`, B-515),
    // under its lock, which orders the resets of two writers at once: the pool is never told a move from B back to A
    // while the head is at B. A reset that throws records nothing, and the next one starts from the head before it.
    try
      blockchainReader.getBlockHeaderByHash(BlockHash(head)).foreach { newHead =>
        txPoolHead.resetOnto(newHead, pool)(from => poolReset(from, newHead))
      }
    catch
      case NonFatal(e) =>
        log.error(s"[ENGINE-API] the tx pool was not reset onto ${hexOf(head)}: ${e.getMessage}", e)

  /** engine_forkchoiceUpdatedV4's custodyColumns, for the pool, where there are any: without, the consensus client
    * keeps what it said before (EIP-8070: null is a no-op). It has no part in the fork choice (amsterdam.md, point
    * 3.4).
    */
  def noteCustody(columns: ByteString): Unit =
    pendingTransactionsManager.foreach(_ ! PendingTransactionsManager.BlobCustody(columns))

  /** The consensus client asks for a payload: this node builds blocks, and the pool is to hold what they need. */
  def noteBuildsBlocks(): Unit =
    pendingTransactionsManager.foreach(_ ! PendingTransactionsManager.BuildsBlocks)

  /** The pool reset of a fork choice ([[resetThePool]]), for a head this service's pool follows that was set without
    * one: `testing_commitBlockV1`, which commits the block it built and makes it the head through the fork choice
    * manager directly (B-498). From the head the pool was last reset to, recorded in the node's one record of it, so
    * that the fork choice or the importer that moves the head next resets the pool from where it stands.
    */
  def resetThePoolOnto(head: ByteString): Unit = pendingTransactionsManager.foreach(resetThePool(_, head))

  /** What the pool is told on a move of the head from `from` to `to` ([[TxPoolReset.between]]). */
  protected def poolReset(from: Option[BlockHeader], to: BlockHeader): TxPoolReset.Reset =
    TxPoolReset.between(from, to, blockchainReader)

  // spec 022 FR-014: what `newPayload` could not execute a block over. Says so and changes nothing.
  private val stateHoles = new EngineStateHoles(message => log.warn(message))

  /*
   * EVICTION POLICY (CLASS A — BEACON approved 2026-06-21):
   * Cap = 64 entries per map.  TTL = 12.8 minutes (2 epochs, 12_800_000_000_000 ns).
   * The CL never sends a "discard payload" call, so eviction is EL self-managed.
   * Two triggers:
   *   PUT: evict the oldest entry (smallest insertedAt across all pending maps) when size >= cap.
   *   GET (getPayload only): if age > TTL, remove from all pending maps and return 404.
   * Nothing else removes a payload's entries: a payload and everything served with it (receipts,
   * execution requests, blobs bundle, block access list) share one lifetime, however often
   * engine_getPayload reads them.
   */
  private val PayloadCap = 64
  private val PayloadTtlNs = 12_800_000_000_000L // 12.8 min in nanoseconds
  private val evictionLock = new Object()

  /** Pending payloads built by forkchoiceUpdated, keyed by payloadId. */
  private val pendingPayloads = new java.util.concurrent.ConcurrentHashMap[ByteString, Block]()
  // EIP-7685 executionRequests associated with each payloadId, returned by getPayloadV4.
  private val pendingPayloadRequests =
    new java.util.concurrent.ConcurrentHashMap[ByteString, Seq[ByteString]]()
  // Receipts produced while building each payload. Used by engine_getPayloadV2+ to compute the
  // `blockValue` field (sum of priority-fee revenue) per EIP-3675 V2 envelope spec. Without this
  // the envelope returns blockValue=0x0 and the hive engine-withdrawals "GetPayloadV2 Block
  // Value" test fails with want=N, got=0.
  private val pendingPayloadReceipts =
    new java.util.concurrent.ConcurrentHashMap[ByteString, Seq[com.chipprbots.ethereum.domain.Receipt]]()
  // EIP-4844 blob sidecars (blobs, commitments, proofs) for each payload's blob txs. The hive
  // engine-cancun suite's VerifyBlobBundle asserts (a) matching counts, (b) byte-equality
  // against the sidecars the test submitted via eth_sendRawTransaction. We capture sidecars
  // during the proposer's GetPendingTransactions call and hand them to engine_getPayloadV3's
  // blobsBundle envelope.
  // cellProofsPerBlob stashes EIP-7594 PeerDAS cell proofs (128 × 48 bytes per blob)
  // for use by engine_getBlobsV2 (§ETH-T10-B).
  private val pendingPayloadBlobsBundle =
    new java.util.concurrent.ConcurrentHashMap[ByteString, BlobsBundleData]()
  // EIP-7928: the RLP block access list of each Amsterdam payload, which engine_getPayloadV6 serves in its
  // ExecutionPayloadV4. The block does not carry it (its header holds only the hash), so it is kept beside the block.
  private val pendingPayloadAccessLists = new java.util.concurrent.ConcurrentHashMap[ByteString, ByteString]()
  // Insertion timestamps (System.nanoTime) shared by all the maps above, used for eviction.
  private val pendingPayloadTimestamps = new java.util.concurrent.ConcurrentHashMap[ByteString, Long]()

  /** What a payload's build process builds from: its parent and attributes, and the hashes of the pending transactions
    * the pool held when the current version was built, without those held in part and those the build blamed — the test
    * for whether engine_getPayload has anything to add.
    */
  final private case class PayloadBuildProcess(
      parent: Block,
      attrs: PayloadAttributes,
      poolTxs: Set[ByteString],
      startedAtNanos: Long
  )
  private val payloadBuildProcesses = new java.util.concurrent.ConcurrentHashMap[ByteString, PayloadBuildProcess]()

  /** The answer of the first engine_getPayload that returned each payload; every later call gets the same one. */
  private val servedPayloads =
    new java.util.concurrent.ConcurrentHashMap[ByteString, cats.effect.Deferred[IO, Either[String, ServedPayload]]]()

  /** go-ethereum stops improving a payload SECONDS_PER_SLOT after its build started (miner/payload_building.go). */
  private val PayloadBuildLifetimeNs = 12_000_000_000L

  /** Remove a payloadId from every pending map and the timestamp index. */
  private def removePayloadEntry(payloadId: ByteString): Unit =
    pendingPayloads.remove(payloadId)
    pendingPayloadRequests.remove(payloadId)
    pendingPayloadReceipts.remove(payloadId)
    pendingPayloadBlobsBundle.remove(payloadId)
    pendingPayloadAccessLists.remove(payloadId)
    pendingPayloadTimestamps.remove(payloadId)
    payloadBuildProcesses.remove(payloadId)
    servedPayloads.remove(payloadId)

  /** Forgets every payload built, with everything served alongside it, and every build process and served answer (spec
    * 023 S5b-3): the unfence clears them before the fence is lowered. A payload built before the fence stands on a head
    * the consensus client may since have moved past on another node, and a served answer whose handler was cut off by a
    * listener's teardown would otherwise keep a later engine_getPayload for its id waiting. Under the eviction lock, as
    * an eviction removes them.
    *
    * @return
    *   how many payloads were forgotten
    */
  def clearPayloadBuildState(): Int = evictionLock.synchronized {
    val ids = new java.util.HashSet[ByteString]()
    ids.addAll(pendingPayloadTimestamps.keySet())
    ids.addAll(pendingPayloads.keySet())
    ids.addAll(payloadBuildProcesses.keySet())
    ids.addAll(servedPayloads.keySet())
    ids.forEach(id => removePayloadEntry(id))
    if !ids.isEmpty then log.info(s"[FENCE] Engine API payload-build state cleared: ${ids.size} payload(s) forgotten")
    ids.size
  }

  /** The payloads held now: built and not yet evicted. */
  def payloadsHeld: Int = pendingPayloadTimestamps.size

  /** One version of a payload: what engine_getPayload serves for it; with the pool transactions its build blamed and
    * told the pool to drop (B-903), which the build process does not count as pool contents (B-903 review N3).
    */
  final private case class EnginePayload(
      built: BuiltBlock,
      blobsBundle: BlobsBundleData,
      leftOut: Set[ByteString] = Set.empty
  )

  /** Build a payload on `parent` from `attrs` and the pool contents `pool`: the engine path's policy — the gas limit of
    * [[enginePayloadGasLimit]], the configured header extra-data, and LENIENT handling of a failed transaction —
    * through the single proposer-side builder.
    *
    * Every selected transaction's share of the blobs bundle is taken BEFORE the block is built (B-903). A transaction
    * whose share cannot be given for its own sidecar's sake ([[BlobsBundleFault.culprit]]) is left out with its
    * sender's later transactions, which cannot follow the nonce it leaves unused, and the pool is told to drop it
    * ([[leaveOutUnbundleable]]). go-ethereum's miner holds each blob tx's sidecar before it commits the tx
    * (miner/worker.go `commitBlobTransaction`) and drops a sender's remaining transactions when one cannot be committed
    * (`commitTransactions`, `txs.Pop()`). Before, the bundle was assembled after the build and its fault failed the
    * whole build, so one such pooled transaction made every build and rebuild of every slot the empty block until it
    * left the pool. A fault no transaction explains is still thrown, and forkchoiceUpdated keeps the empty block.
    *
    * The cost moves, it does not grow: each selected blob transaction's proofs are computed once, before the build
    * instead of after it, so a blob transaction the lenient build leaves out has had its proofs computed for nothing.
    */
  private def buildEnginePayload(
      parent: Block,
      attrs: PayloadAttributes,
      pool: PendingTransactionsResponse
  ): EnginePayload =
    val (selected, blobTxRawBytesFromPool) =
      selectFromPool(pool, parent.header, Timestamp(attrs.timestamp), attrs.withdrawals)
    // EIP-4844: the blob sidecars of every blob tx in the payload, so engine_getPayloadV3 can emit the blobsBundle
    // envelope. Without them the envelope has empty arrays while the payload body has blob txs; the hive engine-cancun
    // VerifyBlobBundle step fails with "expected N blob, got 0".
    //
    // EIP-7594 cell proofs only for an Osaka-or-later payload: engine_getPayloadV5 is their only reader here, and the
    // controller refuses V5 for anything earlier. See buildBlobsBundle for what they cost. The payload's header carries
    // the attributes' timestamp.
    val withCellProofs = blockchainConfig.isOsakaTimestamp(Timestamp(attrs.timestamp))
    val (pendingTxsForBlock, parts, blamed) =
      leaveOutUnbundleable(parent.header, selected, blobTxRawBytesFromPool, withCellProofs)
    val built = buildBlockOnParent(
      parent,
      attrs,
      pendingTxsForBlock,
      builderExtraData,
      enginePayloadGasLimit(parent.header, attrs),
      strict = false
    ) match
      case Right(built) => built
      case Left(err)    =>
        // Unreachable: with strict = false buildBlockOnParent returns Left only for Amsterdam attributes without a slot
        // number, which forkchoiceUpdated refuses before any build process (and so any rebuild) exists.
        throw new IllegalStateException(s"lenient proposer build returned Left: $err")
    // The lenient build keeps a subset of what it was handed, in that order, and each of those has its part.
    EnginePayload(built, blobsBundleOf(built.block.body.transactionList, parts), blamed.map(_.hash.value).toSet)

  /** The blobs bundle of `txs`, the transactions of a built block in its order, from each one's share taken before the
    * build ([[leaveOutUnbundleable]]). A transaction with no share was not handed to the build: that is a bug here.
    */
  private[ethereum] def blobsBundleOf(
      txs: Seq[SignedTransaction],
      parts: Map[TxHash, BlobsBundleData]
  ): BlobsBundleData =
    joinBlobsBundles(txs.map { stx =>
      parts.getOrElse(
        stx.hash,
        throw new IllegalStateException(s"the build included ${stx.hash.toHex}, which it was not handed")
      )
    })

  /** `selected` without each transaction whose share of the blobs bundle ([[blobsBundlePart]]) faults for its own
    * sidecar's sake, nor its sender's later transactions; with the share of every transaction kept (B-903).
    *
    * The pool is told to drop each one ([[PendingTransactionsManager.RemoveTransactions]]): its sidecar is the pool's
    * own bytes, which its admission verified and which do not change, so it could never be in a payload of this node.
    * Its sender's later transactions stay pooled and wait on the nonce gap, as after any removal. A fault no
    * transaction explains is thrown.
    *
    * The removal is all the pool is told: it does not remember the hash, so a peer's announcement of the same
    * transaction is fetched again, and admitted again if it passes, and the next slot's build blames it again. Each
    * slot then costs one WARN and one removal, and the rest of its payload is built (B-903 review N2).
    *
    * Blame is bounded (B-903 review N1): when two or more blob transactions are tried and every one of them fails to
    * decode, the decoder is what disagrees with the pool's admission, which decoded each of them. That is this node's
    * fault: no transaction is blamed, the pool is told nothing, and it is said at ERROR. The payload is still built,
    * from the rest: those blob transactions are left out with their senders' later ones, as for any left-out sender,
    * and the bundle is empty (B-903 review N-B). Throwing instead kept the empty block, so a decoder regression lost
    * every proposal's transactions for as long as it lasted. They stay pooled and are not reported as left out, so the
    * build process counts them as pool contents: engine_getPayload rebuilds only once the pool really changes. One
    * undecodable sidecar of one is still that transaction's.
    *
    * @return
    *   the transactions kept, each one's share, and the transactions blamed
    */
  private def leaveOutUnbundleable(
      parent: BlockHeader,
      selected: Seq[SignedTransaction],
      blobTxRawBytes: Map[ByteString, ByteString],
      withCellProofs: Boolean
  ): (Seq[SignedTransaction], Map[TxHash, BlobsBundleData], Seq[SignedTransaction]) =
    val kept = Seq.newBuilder[SignedTransaction]
    val parts = Map.newBuilder[TxHash, BlobsBundleData]
    val faulted = Seq.newBuilder[(SignedTransaction, BlobsBundleFault)]
    var blobTxsTried = 0
    // Per sender, `selected` holds its transactions in nonce order (selectFromPool), so a sender's transactions after
    // its faulted one are left out with it, untried, as the lenient build leaves out a failed transaction's.
    val faultedSenders = scala.collection.mutable.Set.empty[Option[Address]]
    selected.foreach { stx =>
      val sender = SignedTransaction.getSender(stx)
      if !faultedSenders(sender) then
        if Transaction.blobVersionedHashes(stx.tx).nonEmpty then blobTxsTried += 1
        try
          parts += stx.hash -> blobsBundlePart(stx, blobTxRawBytes, withCellProofs)
          kept += stx
        catch
          case fault: BlobsBundleFault if fault.culprit.contains(stx.hash) =>
            faultedSenders += sender
            faulted += stx -> fault
    }
    val unbundleable = faulted.result()
    if unbundleable.size >= 2 && unbundleable.size == blobTxsTried && unbundleable.forall(_._2.undecodable) then
      log.error(
        "[ENGINE-API] Payload build on block {}: none of the {} blob transactions tried decodes, though the pool's " +
          "admission decoded each: this node's decoder is at fault. Building without them; no transaction is blamed " +
          "({})",
        parent.number,
        unbundleable.size,
        unbundleable.head._2.getMessage
      )
      (kept.result(), parts.result(), Nil)
    else
      unbundleable.foreach { (stx, fault) =>
        log.warn(
          "[ENGINE-API] Payload build on block {}: leaving out {} with its sender's later transactions, and " +
            "telling the pool to drop it: {}",
          parent.number,
          stx.hash.toHex,
          fault.getMessage
        )
      }
      val blamed = unbundleable.map(_._1)
      if blamed.nonEmpty then
        pendingTransactionsManager.foreach(_ ! PendingTransactionsManager.RemoveTransactions(blamed))
      (kept.result(), parts.result(), blamed)

  /** Make `payload` what engine_getPayload serves for `payloadId`, replacing every part of an earlier version. */
  private def storeEnginePayload(payloadId: ByteString, payload: EnginePayload): Unit =
    pendingPayloads.put(payloadId, payload.built.block)
    // Also stash executionRequests so getPayloadV4 can emit them.
    if payload.built.executionRequests.nonEmpty then
      pendingPayloadRequests.put(payloadId, payload.built.executionRequests)
    else pendingPayloadRequests.remove(payloadId)
    // Stash receipts so getPayloadV2+ can compute the blockValue envelope field.
    if payload.built.receipts.nonEmpty then pendingPayloadReceipts.put(payloadId, payload.built.receipts)
    else pendingPayloadReceipts.remove(payloadId)
    if payload.blobsBundle.blobs.nonEmpty then pendingPayloadBlobsBundle.put(payloadId, payload.blobsBundle)
    else pendingPayloadBlobsBundle.remove(payloadId)
    // EIP-7928: an Amsterdam payload's access list, for engine_getPayloadV6; the block holds only its hash.
    payload.built.blockAccessList match
      case Some(accessList) => pendingPayloadAccessLists.put(payloadId, accessList.toBytes)
      case None             => pendingPayloadAccessLists.remove(payloadId)

  /** Make `payload`, built at forkchoiceUpdated from `pool`, the first version of `payloadId`: stored for
    * engine_getPayload, with the build process engine_getPayload improves it through ([[resolvePayload]]).
    */
  private def keepFirstBuild(
      payloadId: ByteString,
      parent: Block,
      attrs: PayloadAttributes,
      pool: PendingTransactionsResponse,
      payload: EnginePayload
  ): Unit =
    evictOldestIfAtCapacity()
    pendingPayloadTimestamps.put(payloadId, System.nanoTime())
    storeEnginePayload(payloadId, payload)
    payloadBuildProcesses.put(
      payloadId,
      PayloadBuildProcess(parent, attrs, poolTxHashes(pool) -- payload.leftOut, System.nanoTime())
    )
    servedPayloads.remove(payloadId)
    // Noted for the dashboard (spec 029 FR-040): two atomic writes, which cannot throw.
    EngineCallLog.Node.payloadBuilt(
      payload.built.block.header.number.toLong,
      payload.built.block.body.transactionList.size
    )

  /** forkchoiceUpdated's build of `payloadId` failed with `failure`: the payload is the block with no pool transaction,
    * as go-ethereum's `buildPayload` starts from (miner/payload_building.go: the empty block first, "something to
    * deliver for not missing slot", and the error only if that fails). It goes through the same builder as every
    * payload, so its withdrawals, system calls, requests and access list are a build's from an empty pool. It is kept
    * as the first version, built from no pool transaction, so engine_getPayload rebuilds it from the pool of the moment
    * ([[resolvePayload]]) and serves the full block if that succeeds. `None` once it is stored; the reason, for an
    * invalid-attributes answer with no id, if it fails too (B-902).
    */
  private def emptyPayloadAfter(
      failure: Throwable,
      payloadId: ByteString,
      parent: Block,
      attrs: PayloadAttributes
  ): IO[Option[String]] =
    // executes a block, off the compute pool as every payload build does (B-916), on one EVM thread (B-1057)
    EvmThreads
      .blocking {
        EngineCallLog.Node.payloadBuildFailed()
        val noPool = PendingTransactionsResponse(Seq.empty)
        val payload = buildEnginePayload(parent, attrs, noPool)
        keepFirstBuild(payloadId, parent, attrs, noPool, payload)
        EngineApiMetrics.recordPayloadBuildFallback(EngineApiMetrics.PayloadFallbackEmptyKept)
        log.error(
          s"[ENGINE-API] forkchoiceUpdated: the build of payload ${hexOf(payloadId)} on block ${parent.header.number} " +
            s"failed (${why(failure)}); the empty block ${payload.built.block.header.number} was kept in its place",
          failure
        )
        Option.empty[String]
      }
      .handleError { emptyFailure =>
        // no id is handed out, so nothing either build may have stored for it stays
        removePayloadEntry(payloadId)
        EngineApiMetrics.recordPayloadBuildFallback(EngineApiMetrics.PayloadFallbackFailed)
        log.error(
          s"[ENGINE-API] forkchoiceUpdated: no payload ${hexOf(payloadId)} built on block ${parent.header.number}: the " +
            s"build failed (${why(failure)}), and so did the empty block's (${why(emptyFailure)})",
          emptyFailure
        )
        Some(s"no payload could be built on the head: ${why(failure)}; the empty block: ${why(emptyFailure)}")
      }

  private def why(e: Throwable): String = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)

  /** The first builds forkchoiceUpdated is running now, by payload id, each with the answer it will give
    * ([[oneFirstBuild]]).
    */
  private val firstBuilds =
    new java.util.concurrent.ConcurrentHashMap[ByteString, cats.effect.Deferred[IO, Option[String]]]()

  /** `build`, the first build of `payloadId`, unless one is running: then that one's answer, once it has it. Nothing
    * else serialises forkchoiceUpdated here (go-ethereum holds `forkchoiceLock` over the whole call, eth/catalyst/
    * api.go), so two calls with one head and the same attributes, a consensus client's retry of a slow call, would each
    * find no build process and build: the later store replaced a payload engine_getPayload may have served, and one
    * whose builds both failed removed what the other had stored under the id it had answered with (B-902 review).
    * `build` decides inside whether a payload is already held for the id.
    */
  private def oneFirstBuild(payloadId: ByteString)(build: IO[Option[String]]): IO[Option[String]] =
    IO.uncancelable { poll =>
      IO.deferred[Option[String]].flatMap { mine =>
        IO(Option(firstBuilds.putIfAbsent(payloadId, mine))).flatMap {
          case Some(running) => poll(running.get)
          case None =>
            poll(build).guaranteeCase { outcome =>
              val answer: IO[Option[String]] = outcome match
                case cats.effect.Outcome.Succeeded(answered) => answered
                case cats.effect.Outcome.Errored(e) =>
                  IO.pure(Some(s"no payload could be built on the head: ${why(e)}"))
                case cats.effect.Outcome.Canceled() =>
                  IO.pure(Some("no payload could be built on the head: its build was cancelled"))
              // answered first, then released: a call arriving between the two reads the answer
              answer.flatMap(mine.complete) >> IO(firstBuilds.remove(payloadId, mine)).void
            }
        }
      }
    }

  /** The transactions a block could be built with. One whose blobs are held in part is not, until it is made whole. */
  private def poolTxHashes(pool: PendingTransactionsResponse): Set[ByteString] =
    pool.pendingTransactions.iterator.map(_.stx.tx.hash.value).toSet -- pool.sampled

  private def hexOf(bytes: ByteString): String = bytes.toArray.map("%02x".format(_)).mkString

  /** If the timestamp map is at cap, find the oldest entry and remove it from all four maps. */
  private def evictOldestIfAtCapacity(): Unit = evictionLock.synchronized {
    if pendingPayloadTimestamps.size() >= PayloadCap then
      var oldestKey: ByteString = null
      var oldestTs: Long = Long.MaxValue
      val iter = pendingPayloadTimestamps.entrySet().iterator()
      while iter.hasNext do
        val e = iter.next()
        if e.getValue < oldestTs then
          oldestTs = e.getValue
          oldestKey = e.getKey
      if oldestKey ne null then removePayloadEntry(oldestKey)
  }

  /** Blocks found INVALID. Maps blockHash → the latest valid block of its chain, as this node knows it: the hash of a
    * block that was executed, or None when no validated ancestor is known (a header rule failed on a parent that was
    * stored and never executed, B-1196). forkchoiceUpdated does not accept these as head. Children of invalid blocks
    * inherit the value of their invalid parent. The value is the block itself, also when it is a proof-of-work block:
    * [[reportedLatestValid]] turns that into the answer.
    */
  private val invalidBlocks = new java.util.concurrent.ConcurrentHashMap[ByteString, Option[ByteString]]()
  // Index of optimistically-accepted (by-hash-only) blocks, keyed by parentHash → set of child
  // hashes. Used to recursively invalidate descendants when an ancestor is later revealed as
  // INVALID. The hive "Invalid Missing Ancestor Syncing ReOrg" family (24 tests) hangs without
  // this because the test waits up to its internal timeout for our client to detect the invalid
  // chain through an optimistically-accepted descendant.
  private val acceptedChildrenByParent =
    new java.util.concurrent.ConcurrentHashMap[ByteString, java.util.Set[ByteString]]()
  private val zeroHash = ForkChoiceManager.ZeroHash

  /** Mark `hash` as INVALID and recursively invalidate every optimistically-accepted descendant. All descendants
    * inherit the same `latestValidHash`.
    *
    * THE FIRST BLOCK NAMED WINS. A latest valid block already recorded is never replaced by another; descendants
    * inherit the STORED one. Every legitimate writer derives the value the same way (the invalid block's own parent, or
    * the value already stored for an invalid ancestor), so two writers for one hash agree, and a disagreement means the
    * later one is wrong. That is not hypothetical: a failed p2p reorg used to re-report its already-correct verdict
    * with the batch head's parent as latestValidHash, and `put` replaced the right answer with the wrong one (see
    * BlockImportFailedAt). A conflict is logged at WARN rather than silently dropped. The finalized-watermark prune in
    * `forkchoiceUpdated` still removes entries; this only governs a second write to a live one.
    *
    * "Not known" (None) is not a block named: it gives way to the first block a later writer names (B-1196). A payload
    * refused by a header rule on an unexecuted parent is recorded with None; when that parent is executed, or found
    * invalid with a known ancestor, and the payload is sent again, the answer is the block now known.
    *
    * @return
    *   the latest valid block kept for `hash`
    */
  private def markInvalidRecursive(hash: ByteString, lvh: Option[ByteString]): Option[ByteString] =
    val effectiveLvh = invalidBlocks.merge(
      hash,
      lvh,
      (existing, now) =>
        (existing, now) match
          case (Some(kept), Some(other)) if kept != other =>
            log.warn(
              "[ENGINE-API] block {} already INVALID with latestValidHash={}; ignoring conflicting latestValidHash={}",
              com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(hash),
              com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(kept),
              com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(other)
            )
            existing
          case _ => existing.orElse(now)
    )
    val children = Option(acceptedChildrenByParent.remove(hash))
    children.foreach { set =>
      val iter = set.iterator()
      while iter.hasNext do
        val child = iter.next()
        removeInvalidBlock(BlockHash(child))
        markInvalidRecursive(child, effectiveLvh): Unit
    }
    effectiveLvh

  /** The `latestValidHash` of an INVALID answer, from the latest valid block the registry holds for it.
    *
    * execution-apis paris.md, payload validation point 3: 32 zero bytes when "the above conditions are satisfied by a
    * PoW block", null when no such block is known. go-ethereum's `invalid` and `checkInvalidAncestor`
    * (eth/catalyst/api.go) return the zero hash for a latest valid header with a non-zero difficulty. On a chain that
    * was proof-of-stake from genesis the genesis block has difficulty 0 (hive) or 1 (Hoodi, Ephemery): on the second an
    * invalid block 1 used to be answered with the genesis hash (B-1197). The registry keeps the block itself, which
    * [[backFromInvalid]] needs to find the chain the head was left on.
    */
  private def reportedLatestValid(latestValid: Option[ByteString]): Option[ByteString] =
    latestValid.map { hash =>
      val proofOfWork = blockchainReader.getBlockHeaderByHash(BlockHash(hash)).exists(_.difficulty.value > 0)
      if proofOfWork then zeroHash else hash
    }

  /** A block found invalid, or standing on one, is removed: its header and body, and on the hash layout the entry of
    * the index of blocks by number that names it, in the same batch, under the head's lock (B-511): the look at the
    * index and the write are one step that a fork choice is not between, and no entry is left naming a block that is
    * gone (`engine_newPayload` writes an entry for a payload that extends the index, ahead of the best block). On the
    * unified layout the index is the held head's ancestry and moves only with it, and names no such block: only the
    * block goes, as before.
    */
  private[engine] def removeInvalidBlock(hash: BlockHash): Unit =
    if stateHeldInPlace.isDefined then blockchainWriter.removeBlockByHash(hash).commit()
    else
      CanonicalHeadLock.held(s"the removal of invalid block ${hash.toHexString}") {
        val entry = blockchainReader
          .getBlockHeaderByHash(hash)
          .map(_.number.value)
          .filter(n => blockchainReader.getCanonicalHashByNumber(n).contains(hash))
        entry.foreach(n =>
          log.warn(
            "[ENGINE-API] block #{} {} is invalid and its entry of the index of blocks by number is removed with it",
            n,
            hash.toHexString
          )
        )
        entry
          .fold(blockchainWriter.removeBlockByHash(hash))(n =>
            blockchainWriter.removeBlockByHash(hash).and(blockchainWriter.removeBlockNumberMapping(n))
          )
          .commit()
      }

  /** Read-only copy of the invalid-block registry (blockHash -> latestValidHash), for specs that must assert the WHOLE
    * registry — "these entries and nothing else" — rather than probe it hash by hash through forkchoiceUpdated, which
    * has side effects.
    */
  private[engine] def invalidBlocksSnapshot: Map[ByteString, Option[ByteString]] =
    import scala.jdk.CollectionConverters.*
    invalidBlocks.asScala.toMap

  /** Give an engine-executed block a `ChainWeight`, so the p2p import path can still resolve branches across it.
    *
    * WHY THIS EXISTS. `storeBlock`/`storeBlockByHashOnly` write a header and a body and nothing else
    * (BlockchainWriter.scala), and neither this class nor `ForkChoiceManager` wrote a weight before this. A node whose
    * chain was built entirely through `engine_newPayload` therefore had NO weight for any of its own blocks, and the
    * first time a competing branch arrived over p2p, `BranchResolution.compareBranch` could not resolve the fork point
    * and bailed:
    *
    * {{{
    * ERROR [BranchResolution] ChainWeight for 6: c05c5658… not found when resolving branch: List(BlockHeader{…})
    * }}}
    *
    * Measured on hive `engine` 6c8bc97: that line appears in 32 of 486 client logs, and those 32 map to all 24 `Invalid
    * Missing Ancestor Syncing ReOrg … CanonicalReOrg=True` failures plus all 4 `Withdrawals … Re-Org Sync` timeouts.
    * The branch was fetched and then discarded unexecuted, so the invalid block on it was never found and the CL was
    * never told.
    *
    * WHAT THE VALUE MEANS — very little, and that is the point. Post-merge every header carries `difficulty = 0`, so
    * `ChainWeight.increase` is the identity and every block on a PoS chain has the genesis weight. The number is not a
    * fork-choice input any more (see `BranchResolution`'s PoS arm, which asks the consensus layer instead). What
    * matters is that the entry EXISTS, because the lookup being `None` is what aborts branch resolution.
    *
    * If the parent has no stored weight we write nothing rather than inventing one. That case means the local chain was
    * seeded by some path that skipped weights (and this method, applied from the next block on, cannot repair history);
    * a fabricated weight would be a worse answer than an absent one on a chain where the number still means something.
    */
  /** What is kept of a block that was executed, besides the block and its state: its receipts, its EIP-7928 access list
    * and its chain weight. For a payload `newPayload` executed, and for a block a recovery executed again.
    */
  private def keepExecuted(
      block: Block,
      parentHeader: Option[BlockHeader],
      receipts: Seq[Receipt],
      blockAccessList: Option[BlockAccessList]
  ): Unit =
    blockchainWriter.storeReceipts(block.header.hash, receipts).commit()
    // EIP-7928: execution produced this list and validated the header against it (the CL's bytes hash to the same
    // commitment), so it is the list to keep and to serve.
    blockAccessList.foreach(bal => blockchainWriter.storeBlockAccessList(block.header.hash, bal).commit())
    storeChainWeightFor(block, parentHeader)

  /** What a recovery does with the blocks it executes: what `newPayload` does with an executed payload, and with one
    * that fails a rule of consensus (spec 018 C4d part 3). The block is stored by its hash already.
    */
  private val recoverySink: com.chipprbots.ethereum.ledger.StateRecovery.Sink =
    new com.chipprbots.ethereum.ledger.StateRecovery.Sink:
      def executed(block: Block, receipts: Seq[Receipt], accessList: Option[BlockAccessList]): Unit =
        keepExecuted(
          block,
          blockchainReader.getBlockHeaderByHash(BlockHash(block.header.parentHash.value)),
          receipts,
          accessList
        )

      // an adoption goes on while the consensus client names its head, and a branch that fails takes the head back to
      // the last one followed (C4d part 4)
      override def requestedHead: Option[ByteString] = forkChoiceManager.getRequestedHeadBlockHash
      override def followedHead: Option[ByteString] = forkChoiceManager.getHeadBlockHash
      override def forkChoiceApplying: Boolean = forkChoiceManager.isApplying

      def rejected(
          block: Block,
          error: com.chipprbots.ethereum.ledger.BlockExecutionError,
          above: List[Block]
      ): Unit =
        log.warn("[ENGINE-API] block #{} executed again: INVALID reason={}", block.number, error.describe)
        // its parent's state was held or executed: the latest valid block, of it and of every block that stands on it.
        // Those of the head's chain are marked here: after a restart no payload of theirs is remembered (beacon)
        val latestValid = block.header.parentHash.value
        (block :: above).foreach { invalid =>
          markInvalidRecursive(invalid.header.hash.value, Some(latestValid)): Unit
          removeInvalidBlock(invalid.header.hash)
        }

      // the rest of a catch-up's chain above a block that was rejected: marked and removed as those are (C5a part 8)
      override def rejectedAbove(
          latestValid: ByteString,
          above: List[com.chipprbots.ethereum.domain.BlockHeader]
      ): Unit =
        above.foreach { invalid =>
          markInvalidRecursive(invalid.hash.value, Some(latestValid)): Unit
          removeInvalidBlock(invalid.hash)
        }

  /** Has the state of the head `hash` names recovered, when this node recovers states: the stored blocks of its chain
    * above the highest one whose state is held are executed again, apart (spec 018 C4d part 3). Asked by a fork choice
    * that names the head, a branch longer than the forward layers may hold is committed in place, the head moved with
    * it (C4d part 4); asked for a payload, never.
    */
  private def recoverStateOf(
      hash: ByteString,
      why: String,
      authority: com.chipprbots.ethereum.ledger.StateRecovery.Authority =
        com.chipprbots.ethereum.ledger.StateRecovery.Authority.Payload
  ): Unit =
    val _ = recoveryOf(hash, why, authority)

  /** [[recoverStateOf]], and the recovery asked for: `None` when none was (no recovery on this layout, or no state held
    * to recover from).
    */
  private def recoveryOf(
      hash: ByteString,
      why: String,
      authority: com.chipprbots.ethereum.ledger.StateRecovery.Authority
  ): Option[com.chipprbots.ethereum.ledger.StateRecovery.Ticket] =
    // With no state held, a sync from scratch runs (spec 018 C5a part 10, beacon C5): there is nothing to recover from,
    // and a walk from no anchor would end as a fault, or as a chain that cannot be reached, and be counted.
    if !stateHeldInPlace.forall(_().isDefined) then None
    else
      stateRecovery.map { recovery =>
        val ticket = recovery.requestFor(hash, recoverySink, why, authority)
        // Only what a fork choice asked for is counted: the consensus client names a head with it, and a payload's
        // recovery never moves the head. A recovery that is cooling down ends at once, with what it ended with last:
        // each fork choice that names the head again counts once. Fork choices that find a recovery under way share its
        // ticket, and count once for all of them: while it runs the node is at work on the head, not refusing it.
        if authority == com.chipprbots.ethereum.ledger.StateRecovery.Authority.ForkChoice then
          escalationWatch.foreach { watch =>
            if watchedRecoveries.add(ticket) then
              val askedIn = watch.currentRun
              ticket.outcome.whenComplete { (outcome, failure) =>
                watchedRecoveries.remove(ticket)
                try
                  if failure == null then watch.ended(outcome, hexOf(hash), askedIn, Some(hash))
                  else log.error("[STATE-ESCALATION] a recovery ended with no outcome", failure)
                catch
                  case scala.util.control.NonFatal(e) =>
                    log.error("[STATE-ESCALATION] the end of a recovery could not be counted", e)
              }
          }
        ticket
      }

  /** The consensus layer's branch handed over by the p2p import path (spec 018 C5a, B-297): a branch longer than the
    * executed blocks kept beside the disk, or one that forks below what a view reaches, whose blocks are stored. Its
    * tip is asked for as a fork choice asks for a head, through the same sink, and so is committed in place while the
    * consensus client names it or a block its chain leads to. Not counted by the escalation's watch, which counts what
    * the consensus client's fork choices come to: the next fork choice shares this recovery's ticket, and is counted
    * once for it (beacon).
    *
    * @return
    *   false when this node recovers no state (the hash layout)
    */
  def handOffBranch(tip: ByteString, why: String): Boolean =
    stateRecovery.exists { recovery =>
      recovery.requestFor(tip, recoverySink, why, com.chipprbots.ethereum.ledger.StateRecovery.Authority.ForkChoice)
      true
    }

  /** B-1139: for a fork choice whose head's state is not held, the recovery of it asked for and waited for, at most
    * `forkChoiceRecoveryWait`, when it executes the blocks below the head again as forward layers and no more than the
    * recovery's layered bound ([[com.chipprbots.ethereum.ledger.StateRecovery.recoversAsLayers]]): what it came to, or
    * `None` when none was waited for (no wait configured, a longer chain, one adopted in place) or the wait ran out.
    * `asked` is set when a recovery was asked for, so that the fork choice does not ask again.
    *
    * The blocks execute on the recovery's own thread, as they would without the wait; the fork choice holds no lock
    * while it waits, and no thread: the wait is on a copy of the ticket's future, so one that runs out cancels nothing
    * (the ticket is shared with the escalation's watch, and with other fork choices that name the head).
    */
  private def recoveryAwaited(
      head: ByteString,
      asked: java.util.concurrent.atomic.AtomicBoolean
  ): IO[Option[com.chipprbots.ethereum.ledger.StateRecovery.Outcome]] =
    if forkChoiceRecoveryWait <= Duration.Zero || stateRecovery.isEmpty then IO.pure(None)
    else
      IO.blocking(stateRecovery.flatMap(_.recoversAsLayers(head))).flatMap {
        case None => IO.pure(None)
        case Some(blocks) =>
          recoveryOf(
            head,
            "forkchoiceUpdated to a head whose state is not held",
            com.chipprbots.ethereum.ledger.StateRecovery.Authority.ForkChoice
          ) match
            case None => IO.pure(None)
            case Some(ticket) =>
              asked.set(true)
              log.info(
                "[ENGINE-API] forkchoiceUpdated names {}: {} block(s) below it are executed again, waited for up to {}",
                hexOf(head),
                blocks,
                forkChoiceRecoveryWait
              )
              IO.fromCompletableFuture(IO(ticket.outcome.copy()))
                .map(Option(_))
                .timeoutTo(
                  forkChoiceRecoveryWait,
                  IO {
                    log.info(
                      "[ENGINE-API] forkchoiceUpdated names {}: its recovery did not end within {}, answered SYNCING",
                      hexOf(head),
                      forkChoiceRecoveryWait
                    )
                    None
                  }
                )
      }

  // the recoveries whose end the escalation's watch is told of: each once
  private val watchedRecoveries =
    java.util.concurrent.ConcurrentHashMap.newKeySet[com.chipprbots.ethereum.ledger.StateRecovery.Ticket]()

  /** Whether `head`'s chain, followed down by its stored headers, leaves out the finalized block this node was told of
    * last (spec 018 C4d part 4b). A chain whose headers run out above that height, or that is not followed that far,
    * says nothing: no.
    */
  private def reversesTheFinalized(head: Option[BlockHeader]): Boolean =
    (head, blockchainWriter.finalizedOfTheState) match
      case (Some(top), Some(finalized)) =>
        @scala.annotation.tailrec
        def down(at: BlockHeader, left: Int): Boolean =
          if at.number.value < finalized.number then
            // below the finalized block the index is its ancestry: another block named there is a reversal, and an
            // empty place says nothing (a consensus client resyncing from an older checkpoint; beacon)
            blockchainReader.getBlockHeaderByNumber(at.number.value).exists(_.hash != at.hash)
          else if at.number.value == finalized.number then at.hash.value != finalized.hash
          // a block of the index at or above the finalized height: the chain from here down is the head's, which holds it
          else if blockchainReader.getCanonicalHashByNumber(at.number.value).contains(at.hash) then false
          else if left == 0 then false
          else
            blockchainReader.getBlockHeaderByHash(BlockHash(at.parentHash.value)) match
              case Some(parent) => down(parent, left - 1)
              case None         => false
        down(top, EngineApiService.FinalizedSearch)
      case _ => false

  private def storeChainWeightFor(block: Block, parentHeader: Option[BlockHeader]): Unit =
    // #1654: the parent's weight is read and the child's written under the chain insert lock (shared), so the
    // chain-weight repair's final step, which holds it exclusively, never sets its marker between the two.
    ChainInsertLock.shared {
      parentHeader.flatMap(p => blockchainReader.getChainWeightByHash(p.hash)) match
        case Some(parentWeight) =>
          blockchainWriter.storeChainWeight(block.header.hash, parentWeight.increase(block.header)).commit()
        case None =>
          log.debug(
            "[ENGINE-API] no stored ChainWeight for the parent of block {} — not writing one for the child either",
            block.number
          )
    }

  /** The one-way entry point the p2p import path uses to put a block into `invalidBlocks`.
    *
    * `invalidBlocks` and `markInvalidRecursive` stay private: this is deliberately the only door, it takes exactly the
    * two values the registry stores, and it returns nothing. A consensus-invalid block found by `BlockImporter` is
    * otherwise invisible to `newPayload`/`forkchoiceUpdated`, which then answer SYNCING/ACCEPTED forever.
    *
    * Recursion is intentional and is the same `markInvalidRecursive` the engine path uses: descendants that were
    * optimistically accepted while their ancestor was unknown must inherit the verdict and the same `latestValidHash`.
    * Unlike the engine-side call sites this does NOT remove the reported block itself from storage — on the import path
    * a block that failed execution was never saved (`BlockExecution.executeAndValidateBlocks` only writes on `Right`),
    * and `BlockImporter` separately tells `BlockFetcher` to invalidate and blacklist it.
    *
    * See [[InvalidChainReporter]] for which errors may legitimately arrive here.
    */
  val invalidChainReporter: InvalidChainReporter =
    (blockHash, latestValidHash) =>
      log.warn(
        "[ENGINE-API] import path reported block {} consensus-invalid, latestValidHash={}",
        com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(blockHash),
        com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(latestValidHash)
      )
      EngineApiMetrics.recordImportPathInvalidReport()
      // a hash the import path reports is kept as reported (hive's missing-ancestor cases read it back)
      markInvalidRecursive(blockHash, Some(latestValidHash)): Unit

  /** Return the latest block number from the blockchain storage. */
  def getLatestBlockNumber: BigInt =
    blockchainReader.getBestBlockNumber

  /** engine_newPayloadV1/V2/V3/V4 — Validate and execute a new payload from the CL.
    *
    * Decided in this order, which is go-ethereum's (`ExecutableDataToBlock`, then `newPayload`):
    *   1. A fault in the payload or in the call's arguments: a transaction that does not decode, `extraData` above 32
    *      bytes, expected blob versioned hashes that differ from the transactions', a block access list that does not
    *      decode, a block hash that is not the header's. Each is INVALID with `latestValidHash` null, and nothing is
    *      recorded or removed: the block hash the payload claims is not established.
    *   1. A block already stored and executed → VALID.
    *   1. A parent known to be invalid → INVALID, with the latest valid hash recorded for it.
    *   1. A parent that is known and validated → execution and validation.
    *   1. Otherwise the block is stored unexecuted (ACCEPTED or SYNCING), which lets the node follow the consensus
    *      client's head without the history behind it.
    *
    * On a thread that may block (B-511): on the hash layout the look at the index and the write of the payload's entry
    * wait for the head's lock, which a branch the p2p import executes and settles holds; on the unified layout the
    * payload's state is written under the state's lock. A compute thread parked behind either starves the runtime.
    *
    * That thread is an EVM thread, for the whole of the call, as block import's is (B-1057): the block's transactions
    * and system calls execute on the thread that holds its locks, and none of them changes threads.
    */
  def newPayload(payload: ExecutionPayload): IO[PayloadStatusV1] = EvmThreads.blocking {
    // A transaction that does not decode makes the payload INVALID with latestValidHash null, decided first, as
    // go-ethereum's ExecutableDataToBlock ("invalid transaction %d: %v") answered through api.invalid(err, nil). The
    // verdict is about the envelope, so the block is not recorded as invalid.
    decodePayloadTransactions(payload) match
      case Left(error) =>
        log.warn("[ENGINE-API] newPayload #{}: {}", payload.blockNumber, error)
        EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
        PayloadStatusV1(Invalid, latestValidHash = None, validationError = Some(error))
      // extraData is at most 32 bytes (B-1175). This path runs with alreadyValidated = true, so
      // BlockHeaderValidatorSkeleton's rule (HeaderExtraDataError) never sees a payload. Decided here, as
      // go-ethereum's ExecutableDataToBlock does (beacon/engine/types.go, "invalid extradata length: %v"): after the
      // transactions decode and before the access list, the block hash and every lookup, so a payload this node
      // already holds, one below the history cutoff and one on an unknown parent are refused as well. Like the other
      // verdicts on the envelope it answers latestValidHash null (api.invalid(err, nil)) and records nothing: the
      // claimed block hash is not checked yet and may name a real block.
      case Right(_) if payload.extraData.length > BlockHeaderValidator.MaxExtraDataSize =>
        val error = s"EXTRA_DATA_TOO_BIG: invalid extradata length: ${payload.extraData.length}"
        log.warn("[ENGINE-API] newPayload #{}: {}", payload.blockNumber, error)
        EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
        PayloadStatusV1(Invalid, latestValidHash = None, validationError = Some(error))
      // logsBloom is 256 bytes (B-1189): go-ethereum's ExecutableDataToBlock checks it right after extraData, with the
      // same answer. The JSON decoder takes DATA of any length here, so that the fault is INVALID and not -32602.
      case Right(_) if payload.logsBloom.length != com.chipprbots.ethereum.ledger.BloomFilter.BloomFilterByteSize =>
        val error = s"invalid logsBloom length: ${payload.logsBloom.length}"
        log.warn("[ENGINE-API] newPayload #{}: {}", payload.blockNumber, error)
        EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
        PayloadStatusV1(Invalid, latestValidHash = None, validationError = Some(error))
      case Right(signedTxs) => newDecodedPayload(payload, payloadToBlock(payload, signedTxs))
  }

  /** [[newPayload]] once every transaction of the payload has decoded. */
  private def newDecodedPayload(payload: ExecutionPayload, block: Block): PayloadStatusV1 =

    // EIP-7928 (engine_newPayloadV5): the block access list must be the canonical RLP of a well-formed list, the empty
    // byte string included as a failure (the empty list is 0xc0). Undecodable is INVALID with latestValidHash null
    // (execution-apis amsterdam.md engine_newPayloadV5 point 3), decided BEFORE the block-hash check, as go-ethereum's
    // ExecutableDataToBlock does: the header commits to keccak256 of the raw bytes, so a broken encoding would
    // otherwise surface as a block-hash mismatch and hide the actual defect. Like the hash mismatch, the verdict is
    // about the envelope, so the block is not recorded as invalid.
    //
    // Until #1426 (EIP-7928 collection and validation) lands this is ALL the list is checked for: it is decoded, and
    // bound to the header through the block hash (payloadToBlock hashes these exact bytes), but its content is not
    // compared with what executing the block accesses. A well-formed list the CL supplies is trusted.
    val decodedBlockAccessList: Option[Either[String, BlockAccessList]] =
      payload.blockAccessList.map(BlockAccessList.decode)
    val blockAccessListError: Option[String] = decodedBlockAccessList.flatMap(_.left.toOption)

    // EIP-4844 (engine_newPayloadV3 on): the consensus client says which blob versioned hashes it expects, in order;
    // they are compared with those of the payload's transactions. execution-apis cancun.md: "Return {status: INVALID,
    // latestValidHash: null, validationError: errorMessage | null} if the expected and the actual arrays don't match.
    // This validation MUST be instantly run in all cases even during active sync process." (B-1190: the answer was the
    // parent's hash, or 32 zero bytes for a parent this node does not know.)
    //
    // Decided first here, as go-ethereum's ExecutableDataToBlock does (beacon/engine/types.go: after extraData,
    // before the access list and the block hash), so that two faults in one call are reported as it reports them.
    // That is also before the "already stored" branch below, which it has to be: hive's "NewPayloadV3 Versioned
    // Hashes" tests send one payload twice, with its own list (VALID, the block is stored) and with a tampered one
    // (INVALID), and the second call must not be answered from the store.
    //
    // Nothing is recorded and nothing is removed. The fault is in the call's second argument, not in the block: the
    // same block hash sent later with its own list is VALID (hive "Invalid NewPayload, VersionedHashes,
    // Syncing=True" does that, then expects forkchoiceUpdated to it to be VALID, not "previously invalidated"), and
    // the claimed block hash is not checked yet and may name a block this node holds.
    val versionedHashesError: Option[String] = payload.expectedBlobVersionedHashes.flatMap { expected =>
      val actual: Seq[ByteString] =
        block.body.transactionList.flatMap(stx => Transaction.blobVersionedHashes(stx.tx).map(_.value))
      def hex(hash: ByteString): String = "0x" + com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(hash)
      // go-ethereum's two messages, with the lengths in place of the lists it prints, behind the EEST name
      if expected.length != actual.length then
        Some(
          s"INVALID_VERSIONED_HASHES: invalid number of versionedHashes: ${expected.length} blobHashes: ${actual.length}"
        )
      else
        expected.zip(actual).zipWithIndex.collectFirst {
          case ((want, have), index) if want != have =>
            s"INVALID_VERSIONED_HASHES: invalid versionedHash at $index: ${hex(want)} blobHash: ${hex(have)}"
        }
    }

    if versionedHashesError.isDefined then
      log.warn("[ENGINE-API] newPayload #{}: {}", payload.blockNumber, versionedHashesError.getOrElse(""))
      EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
      PayloadStatusV1(Invalid, latestValidHash = None, validationError = versionedHashesError)
    else if blockAccessListError.isDefined then
      log.warn(
        "[ENGINE-API] newPayload #{}: undecodable block access list ({} bytes): {}",
        payload.blockNumber,
        payload.blockAccessList.map(_.length).getOrElse(0),
        blockAccessListError.getOrElse("")
      )
      EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
      PayloadStatusV1(
        Invalid,
        latestValidHash = None,
        validationError = blockAccessListError.map(err => s"INVALID_BLOCK_ACCESS_LIST: $err")
      )
    else if block.header.hash.value != payload.blockHash then
      log.warn(
        "[ENGINE-API] newPayload #{}: block-hash mismatch computed={} payload={}",
        payload.blockNumber,
        block.header.hashAsHexString,
        com.chipprbots.ethereum.utils.ByteStringUtils.hash2string(payload.blockHash)
      )
      // Hash mismatch: integrity error of the payload envelope. Per execution-apis PR #338
      // (https://github.com/ethereum/execution-apis/pull/338), starting from Shanghai (V2+)
      // the engine MUST return INVALID (not INVALID_BLOCK_HASH). V1 accepts either; returning
      // INVALID universally is compliant with all versions. latestValidHash must be null —
      // the corruption is in the payload itself, not attributable to any specific ancestor.
      //
      // Do NOT call removeBlockByHash here: payload.blockHash can collide with a legitimate
      // block (the hive "ParentHash equals BlockHash on NewPayload" test sets blockHash =
      // parentHash, which is the real parent's hash). Removing it would delete the parent.
      // We never stored anything under payload.blockHash in this call, so there is nothing
      // safe and correct to remove.
      PayloadStatusV1(Invalid, latestValidHash = None, validationError = Some("block hash mismatch"))
    else if blockchainReader.getBlockHeaderByHash(BlockHash(payload.blockHash)).exists { h =>
        // Stored AND executed. The receipts are the was-executed proof; the canonical number->hash mapping is NOT
        // required. A payload executed as a side block (newPayload's `sidechain=true` path: stored by hash only, its
        // receipts written, no mapping) has receipts and no mapping, and is just as executed. Requiring the mapping made
        // every re-send of such a payload re-execute it from scratch: on Platåberget a 190M-gas side payload takes
        // 6-60 s, Lighthouse's newPayload HTTP call times out at 8 s and re-sends, and each retry re-ran the block and
        // lost the race again - 108+ executions of block 327706, the CL never saw VALID and never advanced.
        // go-ethereum answers VALID for any block it already holds ("Ignoring already known beacon payload").
        blockchainReader.getReceiptsByHash(h.hash).isDefined
      }
    then
      // Already fully stored AND executed — skip re-execution.
      //
      // A canonical number→hash mapping alone is NOT proof of execution and must never be
      // used as one: several sync paths (SNAP pivot bootstrap, header backfill, fast-sync
      // state updates) legitimately publish a number→hash mapping for a block whose body and
      // receipts arrive later. Answering VALID off that mapping claims we validated a block
      // we never ran. Receipts are the codebase's existing was-executed predicate (see
      // `parentValidated` below and EthBlocksService's `isExposed`).
      //
      // Be precise about what this predicate does and does not prove. Receipts are NOT a
      // guarantee of local execution: ChainDownloader.scala:619/:703 store peer-supplied
      // receipts on the backfill path without executing anything, so on a SNAP-synced node a
      // block can have receipts it never earned. The predicate is header-by-hash AND receipts;
      // it no longer also requires a canonical number→hash entry, so it admits MORE than the
      // mapping-and-receipts form did: a side payload this node executed (stored by hash only,
      // receipts written by the sidechain path above) is now answered VALID on a re-send.
      // That widening is deliberate (a CL whose newPayload timed out re-sends the payload;
      // re-executing it each time never finished inside the CL's timeout). The only
      // non-newPayload receipt writers are the SNAP backfill (canonical blocks, which the old
      // form admitted too) and the test-only TestingService, so the new admissions are blocks
      // executed here.
      //
      // The one thing it does prove cleanly is the empty-block case: storeReceipts pickles a
      // non-empty value even for an empty Seq, so a zero-tx block yields Some(Nil), not None,
      // and is not forced into needless re-execution.
      PayloadStatusV1(Valid, latestValidHash = Some(payload.blockHash))
    else if anOldBlockBelowTheHistoryCutoff(payload) then
      // spec 018 C9 d7, T338 (beacon): a payload below the history cutoff, its header held and its receipts not kept,
      // is neither executed nor stored. Storing it by hash would write a body below the floor that the backfill and the
      // prune keep out, and its parent's state is not held there anyway. SYNCING or ACCEPTED, as for any payload this
      // node cannot judge now (execution-apis paris.md engine_newPayloadV1 point 6); never INVALID.
      val parentHeader = blockchainReader.getBlockHeaderByHash(BlockHash(payload.parentHash))
      val notExecuted = notExecutedStatus(payload.parentHash, parentHeader)
      log.info(
        "[ENGINE-API] newPayload #{}: below the history cutoff, {} (not executed, not stored)",
        payload.blockNumber,
        notExecuted.value
      )
      EngineApiMetrics.recordNewPayload(notExecuted.value, payload.blockNumber.toLong, payload.timestamp)
      PayloadStatusV1(notExecuted)
    else if invalidBlocks.containsKey(payload.parentHash) then
      // Parent was previously marked INVALID — child inherits invalidity.
      // Propagate the parent's latestValidHash (the last valid ancestor).
      val propagatedLvh = invalidBlocks.get(payload.parentHash) // non-null: containsKey guard
      blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
      val recorded = markInvalidRecursive(payload.blockHash, propagatedLvh)
      EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
      PayloadStatusV1(
        Invalid,
        latestValidHash = reportedLatestValid(recorded),
        validationError = Some("parent block was previously invalidated")
      )
    else
      // Try full execution if parent block is known
      val parentKnown = blockchainReader.getBlockHeaderByHash(BlockHash(payload.parentHash)).isDefined
      val parentHeader = blockchainReader.getBlockHeaderByHash(BlockHash(payload.parentHash))

      // Pre-execution header validation (catches modified Number, GasLimit, Timestamp, BlobGas)
      val headerInvalid: Option[String] = parentHeader.flatMap { parent =>
        lazy val expectedBaseFee = BaseFeeCalculator.calcBaseFee(parent, blockchainConfig)
        if block.header.number != parent.number + 1 then
          Some(s"invalid block number: expected ${parent.number + 1} got ${block.header.number}")
        else if block.header.unixTimestamp <= parent.unixTimestamp then
          Some(s"invalid timestamp: ${block.header.unixTimestamp} <= parent ${parent.unixTimestamp}")
        else if block.header.gasLimit < GasAmount(5000) then
          Some(s"gas limit below minimum: ${block.header.gasLimit} < 5000")
        // 2^63 - 1 is the protocol's maximum gas limit, and BlockHeaderValidatorSkeleton.validateGasLimit refuses more
        // before any other gas-limit rule. go-ethereum's beacon engine does too (consensus/beacon verifyHeader,
        // params.MaxGasLimit); its text is kept. Without it a parent already at the maximum lets 2^63 through the
        // window below (B-1174).
        else if block.header.gasLimit.value > BlockHeaderValidator.MaxGasLimit then
          Some(s"invalid gasLimit: have ${block.header.gasLimit.value}, max ${BlockHeaderValidator.MaxGasLimit}")
        else
          // EIP-1559 gas limit bounds: |gasLimit - effectiveParent| < effectiveParent / 1024.
          //
          // This inline check duplicates BlockHeaderValidatorSkeleton.validateGasLimit and MUST
          // stay in step with it — the engine newPayload path does not route through the skeleton
          // validator, so a rule applied in only one of the two makes the client accept blocks it
          // will not produce (or reject blocks it does produce). Extraction of a shared helper is
          // deliberately left to a separate commit.
          //
          // The parent's gas limit is the one the proposer uses (BlockchainConfig.gasLimitParentFor, proposer-import
          // parity): scaled once by the elasticity multiplier at the block that activates the fee market (London on
          // ETH, Wasp on ETC), where go-ethereum validates the ±1/1024 window around parent.gasLimit * multiplier.
          // Both the diff and the divisor come from the scaled value.
          //
          // As go-ethereum's VerifyGaslimit, with no exception for a gas limit that equals the raw parent's: at the
          // activation block that header is outside the window, and import refuses it (B-1191). The exception was
          // there for a bound of 0. A block that keeps its parent's limit has at least 5,000 gas (the rule above),
          // so its parent has, and the bound is at least 4; a parent below 1,024 gas has no valid child, as in
          // go-ethereum.
          val effectiveParentGasLimit =
            blockchainConfig.gasLimitParentFor(parent, block.header.number.value, block.header.unixTimestamp)
          val diff = (block.header.gasLimit - effectiveParentGasLimit).abs
          val limit = effectiveParentGasLimit / 1024
          if diff >= limit then Some(s"invalid gas limit change: diff=$diff exceeds bound=$limit")
          // EIP-1559: baseFeePerGas must equal the value computed from the parent (go-ethereum
          // consensus/misc/eip1559.VerifyEIP1559Header, "invalid baseFee"). Like the gas-limit
          // check above, this duplicates a BlockHeaderValidatorSkeleton rule (validateBaseFee)
          // because this path executes with alreadyValidated = true and never reaches the
          // skeleton. Without it a payload whose baseFee is wrong but whose transactions do not
          // depend on it (e.g. an empty block) executes to the header's own state root and is
          // answered VALID. BaseFeeCalculator.calcBaseFee is the same function the skeleton and
          // this service's payload builder use, so validator and producer cannot disagree.
          // payloadToBlock always populates baseFee from payload.baseFeePerGas; the None arm is
          // unreachable today and is rejected rather than skipped should that ever change.
          else if !block.header.baseFee.contains(expectedBaseFee) then
            Some(
              s"INVALID_BASEFEE_PER_GAS: invalid baseFee: have ${block.header.baseFee.getOrElse("none")}, " +
                s"want $expectedBaseFee, parentBaseFee ${parent.baseFee.getOrElse("none")}, " +
                s"parentGasUsed ${parent.gasUsed}"
            )
          // EIP-4844: Validate excessBlobGas against parent.
          // EIP-7691 (Prague) raises target 3→6 blobs; EIP-7892 BPO1/BPO2 raise it 6→10→14.
          // Pass the right target based on the CHILD block's fork timestamp (child is the
          // one being validated; parent may precede the active BPO).
          else if block.header.excessBlobGas.isDefined then
            val parentExcess = parent.excessBlobGas.getOrElse(BigInt(0))
            val parentUsed = parent.blobGasUsed.getOrElse(BigInt(0))
            val parentBaseFee = parent.baseFee.getOrElse(BigInt(0))
            val expectedExcess = BlobGasUtils.expectedExcessBlobGas(
              parentExcess,
              parentUsed,
              parentBaseFee,
              block.header.unixTimestamp,
              blockchainConfig
            )
            val actual = block.header.excessBlobGas.get
            if actual != expectedExcess then
              // Include canonical EEST exception name so the test framework's mapper matches.
              Some(s"INCORRECT_EXCESS_BLOB_GAS: expected $expectedExcess got $actual")
            else
              // Validate blobGasUsed: count blob txs * GAS_PER_BLOB
              // Blob and (EIP-8141) frame transactions alike.
              val blobTxCount = block.body.transactionList.map(stx => Transaction.blobVersionedHashes(stx.tx).size).sum
              val expectedBlobGas = BigInt(blobTxCount) * BlobGasUtils.GAS_PER_BLOB
              val actualBlobGas = block.header.blobGasUsed.getOrElse(BigInt(0))
              if actualBlobGas != expectedBlobGas then
                Some(s"INCORRECT_BLOB_GAS_USED: expected $expectedBlobGas got $actualBlobGas")
              else
                // EIP-4844 / EIP-7691 / EIP-7892: the block's blob gas at most the fork's MAX_BLOB_GAS_PER_BLOCK, at
                // the block's own timestamp (the chain's blob schedule: Cancun, Prague, Osaka, BPO forks, Amsterdam).
                // Import applies it in BlockHeaderValidatorSkeleton.validateBlobGasAgainstParent; go-ethereum in
                // eip4844.VerifyEIP4844Header ("blob gas used %d exceeds maximum allowance %d"). Checked after the
                // equality above, so the header's figure is the body's: the transactions' blobs exceed the allowance,
                // execution-specs `check_transaction` BlobGasLimitExceededError (EEST
                // TYPE_3_TX_MAX_BLOB_GAS_ALLOWANCE_EXCEEDED). The total bounds every running sum, so this is the
                // same verdict as the per-transaction check.
                val maxBlobGas = BlobGasUtils.maxBlobGasPerBlock(block.header.unixTimestamp, blockchainConfig)
                if actualBlobGas > maxBlobGas then
                  Some(
                    s"TYPE_3_TX_MAX_BLOB_GAS_ALLOWANCE_EXCEEDED: blob gas used $actualBlobGas exceeds maximum " +
                      s"allowance $maxBlobGas"
                  )
                else None
          else None
      }
      // The expected blob versioned hashes were compared at the top of this method: a mismatch never reaches here.
      val preExecError = headerInvalid
      // Parent is "validated" iff it's canonical (has a number→hash mapping to itself) or
      // it's a known sidechain that we executed (has receipts stored). A parent we only
      // know by hash (via storeBlockByHashOnly, i.e. optimistic accept with unknown grand-
      // parent) has unverified ancestry, and a child built on it must NOT be claimed as
      // VALID — hive's "Invalid NewPayload, ParentHash" test expects ACCEPTED/SYNCING.
      val parentValidated = parentHeader.exists { p =>
        blockchainReader.getBlockHeaderByNumber(p.number.value).exists(_.hash == p.hash) ||
        blockchainReader.getReceiptsByHash(p.hash).isDefined
      }
      if preExecError.isDefined then
        // A header rule fails against the parent's header alone, so the payload is INVALID whatever the parent is.
        // Its parent is the latest valid block only when it was validated: a parent stored by hash and never executed
        // is not "the most recent valid block" of the branch (paris.md, payload validation point 3), and naming it
        // told the consensus client that an unexecuted block is valid. Then the answer is null (B-1196).
        val latestValid = if parentValidated then parentHeader.map(_.hash.value) else None
        blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
        val recorded = markInvalidRecursive(payload.blockHash, latestValid)
        EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
        PayloadStatusV1(
          Invalid,
          latestValidHash = reportedLatestValid(recorded),
          validationError = Some(preExecError.get)
        )
      else

        // Tracks the tx-level reason for an execution failure so we can surface it in
        // PayloadStatus.validationError (for EEST exception mapping, e.g.
        // INSUFFICIENT_ACCOUNT_FUNDS, NONCE_MISMATCH_TOO_LOW).
        val executionErrorReason = new java.util.concurrent.atomic.AtomicReference[Option[String]](None)

        // Evaluated only on the branch that is about to execute (see blockRlpSizeError).
        lazy val rlpSizeError = blockRlpSizeError(block)
        val executionResult =
          if parentKnown && parentValidated && rlpSizeError.isDefined then
            val lvh = Some(parentHeader.map(_.hash.value).getOrElse(zeroHash))
            blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
            markInvalidRecursive(payload.blockHash, lvh): Unit
            executionErrorReason.set(rlpSizeError)
            log.warn("[ENGINE-API] newPayload #{}: INVALID reason={}", payload.blockNumber, rlpSizeError.getOrElse(""))
            Some(false)
          else if parentKnown && parentValidated then
            try
              blockExecution.executeAndValidateBlockFull(
                block,
                alreadyValidated = true,
                // EIP-7928: the CL's list is only a prefetch hint here (checked against the header before use).
                suppliedBlockAccessList = decodedBlockAccessList.flatMap(_.toOption)
              ) match
                case Right((receipts, derivedRequests, blockAccessList)) =>
                  // EIP-7685: Per Engine API spec, verify the CL-supplied executionRequests match
                  // what block execution actually produced. Mismatch → INVALID (e.g. CL attempted
                  // to inject a deposit/withdrawal request that the execution layer didn't emit).
                  val suppliedRequests = payload.executionRequests.getOrElse(Nil)
                  val requestsMismatch =
                    blockchainConfig.isPragueTimestamp(block.header.unixTimestamp) &&
                      suppliedRequests != derivedRequests
                  if requestsMismatch then
                    val lvh = Some(parentHeader.map(_.hash.value).getOrElse(zeroHash))
                    if stateHeldInPlace.isDefined then
                      // The unified layout kept its state as a forward layer: the block is marked invalid first, so a
                      // fork choice that comes in between finds it so, and then its layer, with what stands on it, and
                      // the recorded execution go (spec 018 C4d part 2a; beacon).
                      markInvalidRecursive(payload.blockHash, lvh): Unit
                      // under the block's own gate, as the record it forgets is made under it
                      com.chipprbots.ethereum.ledger.BlockImportGate.withBlock(block.header.hash.value) {
                        blockchainWriter.dropForwardLayer(block.header.hash.value)
                        com.chipprbots.ethereum.ledger.BlockImportGate.forget(block.header.hash.value)
                      }
                      blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
                    else
                      // The block executed and its state is committed (applied); it will never be canonical.
                      reorgState.abandonBlockStates(Seq((block.header.number.value, block.header.hash.value)))
                      blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
                      markInvalidRecursive(payload.blockHash, lvh): Unit
                    executionErrorReason.set(
                      Some(
                        s"INVALID_REQUESTS: executionRequests mismatch " +
                          s"(supplied=${suppliedRequests.size}, derived=${derivedRequests.size})"
                      )
                    )
                    log.warn("[ENGINE-API] newPayload #{}: INVALID_REQUESTS", payload.blockNumber)
                    Some(false)
                  else
                    // Detect whether this payload extends canonical or is a sidechain. For
                    // canonical-extending payloads we write number→hash; for sidechains we store
                    // by-hash-only so later forkchoiceUpdated can promote via
                    // BlockchainWriter.promoteToCanonicalHead.
                    //
                    // "Extends canonical" needs BOTH a canonical parent AND a height no canonical block
                    // holds yet. A canonical parent alone is not enough: a SIBLING of a canonical block
                    // has one too, and writing its number→hash entry replaced the canonical block at
                    // that height without any forkchoiceUpdated — engine_newPayload must never move the
                    // canonical chain. hive `GetPayloadBodiesByRange (Sidechain) (Paris)` sends exactly
                    // that sibling (withdrawals shuffled), and engine_getPayloadBodiesByRangeV1 then
                    // answered with the sibling's body ("withdrawal 1 not equal").
                    def extendsCanonical: Boolean = parentHeader.exists { p =>
                      blockchainReader.getBlockHeaderByNumber(p.number.value).exists(_.hash == p.hash)
                    } && blockchainReader
                      .getBlockHeaderByNumber(block.header.number.value)
                      .forall(_.hash == block.header.hash)
                    // On the unified layout an executed payload is stored by its hash only, whatever its parent: the index
                    // of blocks by number is the ancestry of the block whose state is held, and moves with the state,
                    // in a fork choice's move of the head (spec 018 C4d part 2a; beacon). Its state is a forward layer,
                    // not a reference count to take back out.
                    val sidechain: Boolean =
                      if stateHeldInPlace.isDefined then
                        blockchainWriter.storeBlockByHashOnly(block).commit()
                        true
                      else
                        // The look at the index and the write of the payload's entry are one step under the head's
                        // lock (B-511), as go-ethereum's InsertBlockWithoutSetHead takes `chainmu`: a branch the p2p
                        // import executes meanwhile writes its blocks' entries as they are committed, and an entry
                        // written between the look and the write would land over one of them.
                        CanonicalHeadLock.held(s"newPayload #${payload.blockNumber}") {
                          val extendsIt = extendsCanonical
                          if extendsIt then blockchainWriter.storeBlock(block).commit()
                          else
                            blockchainWriter.storeBlockByHashOnly(block).commit()
                            // A side payload is executed but not canonical: take its reference-count changes back out
                            // NOW, not when it is eventually dropped. It shares nodes with the canonical chain (the one
                            // it replaced is live there), so left applied it pushes them to zero references and the
                            // prune deletes them. A forkchoiceUpdated that adopts it puts the changes back
                            // (ForkChoiceManager).
                            reorgState.abandonBlockStates(Seq((block.header.number.value, block.header.hash.value)))
                          !extendsIt
                        }
                    keepExecuted(block, parentHeader, receipts, blockAccessList)
                    // NB: do NOT remove txs from the pool here. A newPayload'd block is stored
                    // but not yet canonical (no FCU has advanced bestBlock); the same txs must
                    // remain available for an alternative sibling payload on the same parent
                    // (hive 'Sidechain Reorg' test). Pool removal happens in forkchoiceUpdated
                    // once the block is promoted.
                    log.info(
                      "[ENGINE-API] newPayload #{}: EXECUTED OK (txs={} sidechain={} requests={} headerStateRoot={}...)",
                      payload.blockNumber,
                      block.body.numberOfTxs,
                      // on the unified layout every executed payload is a forward layer until a fork choice moves to it
                      if stateHeldInPlace.isDefined then "layer" else sidechain.toString,
                      derivedRequests.size,
                      block.header.stateRoot.value.take(8).map("%02x".format(_)).mkString
                    )
                    Some(true) // fully executed
                case Left(error) =>
                  error match
                    case com.chipprbots.ethereum.ledger.BlockExecutionError.MPTError(_) |
                        com.chipprbots.ethereum.ledger.BlockExecutionError.MissingParentError =>
                      // Missing state, or a parent this node has not: it cannot be judged, so the block is stored by hash
                      // and answered SYNCING or ACCEPTED below (B-005). For missing state, regular sync's importer
                      // fetches it and runs the block when it reaches it (#1694); on the unified layout it fetches
                      // missing code only, and a node missing from the held state is a fault of this node (spec 018
                      // C5a part 10, beacon).
                      error match
                        case com.chipprbots.ethereum.ledger.BlockExecutionError.MPTError(hole) =>
                          stateHoles.report(payload.blockNumber, hole, parentHeader.map(_.stateRoot.value))
                        case _ => ()
                      log.warn("[ENGINE-API] newPayload #{}: missing state, not executed", payload.blockNumber)
                      None
                    case _ =>
                      // Genuine validation failure (wrong stateRoot, gasUsed, receipts, etc.)
                      val lvh = Some(parentHeader.map(_.hash.value).getOrElse(zeroHash))
                      blockchainWriter.removeBlockByHash(BlockHash(payload.blockHash)).commit()
                      markInvalidRecursive(payload.blockHash, lvh): Unit
                      executionErrorReason.set(Some(error.describe))
                      log.warn("[ENGINE-API] newPayload #{}: INVALID reason={}", payload.blockNumber, error.describe)
                      Some(false)
            catch
              case hole: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException =>
                // Missing state nodes: as above.
                stateHoles.report(payload.blockNumber, hole, parentHeader.map(_.stateRoot.value))
                log.warn("[ENGINE-API] newPayload #{}: MPT error, not executed", payload.blockNumber)
                None
              case unavailable: com.chipprbots.ethereum.db.storage.pathstate.StateFault =>
                // A condition of this node's own state, said as that: the payload is kept and answered SYNCING or
                // ACCEPTED below (B-005), never INVALID (spec 018 data-model 6.3.2).
                log.info("[ENGINE-API] newPayload #{}: not executed: {}", payload.blockNumber, unavailable.getMessage)
                None
              case e: Exception =>
                log.warn("[ENGINE-API] newPayload #{}: error={}, not executed", payload.blockNumber, e.getMessage)
                None
          else None // parent not known

        executionResult match
          case Some(true) =>
            // Fully executed and validated
            EngineApiMetrics.recordNewPayload("VALID", payload.blockNumber.toLong, payload.timestamp)
            PayloadStatusV1(Valid, latestValidHash = Some(payload.blockHash))

          case Some(false) =>
            // Execution failed — block is invalid. latestValidHash was stored in invalidBlocks above.
            val latestValid = reportedLatestValid(Option(invalidBlocks.get(payload.blockHash)).flatten)
            EngineApiMetrics.recordNewPayload("INVALID", payload.blockNumber.toLong, payload.timestamp)
            PayloadStatusV1(
              Invalid,
              latestValidHash = latestValid,
              validationError = Some(executionErrorReason.get().getOrElse("block execution failed"))
            )

          case None =>
            // Parent unknown, parent known but unvalidated (optimistic chain), or the parent's state missing. Store by
            // hash only so the block doesn't appear in eth_getBlockByNumber / eth_getBlock-
            // ByHash, but can be deduped and retroactively invalidated later.
            blockchainWriter.storeBlockByHashOnly(block).commit()
            // Record parent→child so that if the (still-unknown) ancestor chain is later
            // revealed as INVALID, we can retroactively invalidate this block too. Required
            // by hive's "Invalid Missing Ancestor Syncing ReOrg" tests.
            acceptedChildrenByParent
              .computeIfAbsent(
                payload.parentHash,
                _ => java.util.concurrent.ConcurrentHashMap.newKeySet[ByteString]()
              )
              .add(payload.blockHash)
            val notExecuted = notExecutedStatus(payload.parentHash, parentHeader)
            log.info("[ENGINE-API] newPayload #{}: {} (not executed)", payload.blockNumber, notExecuted.value)
            // on the unified layout a parent that is stored and whose state is not held has it again by the execution
            // of its chain: then this payload's (C4d part 3). The payload is stored first, as the recovery reads it.
            if parentKnown then recoverStateOf(payload.blockHash, s"newPayload #${payload.blockNumber}")
            EngineApiMetrics.recordNewPayload(notExecuted.value, payload.blockNumber.toLong, payload.timestamp)
            PayloadStatusV1(notExecuted)
      // end headerInvalid else

  /** Whether `payload` is a block this node already has below its history cutoff (spec 018 C9, T338): below the cutoff,
    * at or below the best block, and its header held. Its body and receipts are not kept by policy. A block below the
    * cutoff and above the head is not one: a node whose head is under the cutoff (after a checkpoint import below it,
    * F-W3) executes it to move on. Always false with no cutoff recorded.
    */
  private def anOldBlockBelowTheHistoryCutoff(payload: ExecutionPayload): Boolean =
    payload.blockNumber < blockchainReader.historyRange.current.cutoff &&
      payload.blockNumber <= blockchainReader.getBestBlockNumber &&
      blockchainReader.getBlockHeaderByHash(BlockHash(payload.blockHash)).isDefined

  /** What `newPayload` answers for a payload it stored and did not execute: its parent is not known, is known and was
    * never executed, or its parent's state is missing (B-005).
    *
    * SYNCING when the payload extends the chain this node is following, ACCEPTED when it is on a side branch.
    * execution-apis paris.md engine_newPayloadV1 point 6 answers SYNCING "if requisite data for the payload's
    * acceptance or validation is missing", and ACCEPTED only for a payload that "doesn't extend the canonical chain"
    * whose ancestors are known; Nethermind answers the same split. The payload extends the followed chain when its
    * parent:
    *   - is canonical at its height: the state below a canonical block is what this node is syncing or repairing (a
    *     hole met under the payload, #1694; a parent stored with its state yet to come);
    *   - or is the head the consensus layer last asked for ([[ForkChoiceManager.getRequestedHeadBlockHash]]), executed
    *     or not: the payload extends the head being synced to. This is go-ethereum's `delayPayloadImport`, which
    *     answers SYNCING when `Downloader.BeaconExtend` takes the payload onto the sync under way (its parent is the
    *     sync's head) and ACCEPTED otherwise.
    *
    * Every other payload, a parent unknown or a side branch's, is ACCEPTED, as before B-005. Both answers make the
    * consensus client import the block optimistically; neither claims it valid. ETH only: no ETC path reaches the
    * Engine API.
    */
  private def notExecutedStatus(parentHash: ByteString, parentHeader: Option[BlockHeader]): PayloadStatus =
    val parentCanonical = parentHeader.exists { p =>
      blockchainReader.getBlockHeaderByNumber(p.number.value).exists(_.hash == p.hash)
    }
    val parentIsRequestedHead = forkChoiceManager.getRequestedHeadBlockHash.contains(parentHash)
    if parentCanonical || parentIsRequestedHead then Syncing else Accepted

  /** EIP-7934 (Osaka): a block whose RLP encoding exceeds MAX_RLP_BLOCK_SIZE is invalid.
    *
    * `newPayload` executes with `alreadyValidated = true`, so `validateBlockBeforeExecution` — where block import
    * checks the cap — never runs on this path, and an oversized payload was once executed and answered VALID (EEST
    * `test_block_at_rlp_size_limit_boundary[max_rlp_size_plus_1_byte]`). This adds that one rule, not the rest of the
    * body validation, which a payload already satisfies: `payloadToBlock` derives the transactions, ommers and
    * withdrawals roots from the body itself, so the block-hash check covers them. Of the blob gas rules, `newPayload`'s
    * inline header checks above apply excessBlobGas against the parent, blobGasUsed equal to the body's blobs, and
    * blobGasUsed at most the fork's MAX_BLOB_GAS_PER_BLOCK; they are copies of import's rules, not the header validator
    * itself. The rule itself, fork gate included, is [[StdBlockValidator.validateBlockRLPSize]], the same one import
    * applies.
    *
    * Placed where go-ethereum checks it. `BlockValidator.ValidateBody` opens with `IsOsaka(number, time) &&
    * block.Size() > params.MaxBlockSize` (8,388,608) → `ErrBlockOversized`, and `newPayload` reaches it only through
    * `InsertBlockWithoutSetHead`, i.e. for a block whose parent it has with state; the failure is answered INVALID with
    * the parent as latest valid hash (`api.invalid(err, parent.Header())`). `block.Size()` is the RLP of [header,
    * transactions, uncles, withdrawals], exactly [[Block.size]] (execution-specs osaka `state_transition`:
    * `len(rlp.encode(block)) > MAX_RLP_BLOCK_SIZE`).
    *
    * Gated on the block's own timestamp: before Osaka go-ethereum and execution-specs apply no such cap, and neither
    * does this path. Only ETH chains reach the Engine API.
    */
  private def blockRlpSizeError(block: Block): Option[String] =
    StdBlockValidator.validateBlockRLPSize(block)(using blockchainConfig).left.toOption.map {
      case StdBlockValidator.BlockRLPSizeError(size, cap) =>
        s"RLP_BLOCK_LIMIT_EXCEEDED: block RLP size $size exceeds MAX_RLP_BLOCK_SIZE $cap"
      case other => other.toString
    }

  /** engine_forkchoiceUpdatedV1..V4 — Update fork choice state, optionally start payload building. Returns
    * Left(errorMessage) for JSON-RPC error responses (e.g. invalid forkchoice state), Right(response) for normal
    * payload status responses. V4's `custodyColumns` does not reach here: see [[noteCustody]].
    */
  def forkchoiceUpdated(
      forkChoiceState: ForkChoiceState,
      payloadAttributes: Option[PayloadAttributes]
  ): IO[Either[String, ForkchoiceUpdatedResponse]] = IO.defer {
    // Check invalid/unvalidated blocks BEFORE applying fork choice state
    // (applyForkChoiceState calls promoteToCanonicalHead, which would make the block canonical)
    val zeroHash = ForkChoiceManager.ZeroHash

    if forkChoiceState.headBlockHash == zeroHash then
      // A head of 32 zero bytes names no block. INVALID with nothing else, before anything is looked at, as
      // go-ethereum answers it (eth/catalyst/api.go: "Forkchoice requested update to zero hash", STATUS_INVALID);
      // paris.md does not speak of it. It was an unknown head here: SYNCING, with the zero hash recorded as the head
      // asked for and the sync told to fetch it (B-1216).
      log.warn("[ENGINE-API] forkchoiceUpdated names a zero head hash: INVALID, nothing changed")
      EngineApiMetrics.recordForkchoiceUpdated("INVALID")
      IO.pure(Right(ForkchoiceUpdatedResponse(payloadStatus = PayloadStatusV1(Invalid))))
    else if invalidBlocks.containsKey(forkChoiceState.headBlockHash) then
      val latestValid = Option(invalidBlocks.get(forkChoiceState.headBlockHash)).flatten
      EngineApiMetrics.recordForkchoiceUpdated("INVALID")
      // With no latest valid block known (the payload was refused on a parent that was never executed), the head is
      // not taken back from a catch-up that was on its way to this block. That is left as it is, on purpose (B-1209):
      // this call updates nothing (paris.md: the state is not updated on a failed validation), the head stands on an
      // executed, valid block, and the next fork choice to a valid head moves it; go-ethereum's checkInvalidAncestor
      // does not touch the head either. A catch-up that executes up to the block and finds it invalid records its
      // ancestor through the recovery's sink ("not known" gives way to it), and takes the head back only when the
      // followed head is above that ancestor or off its chain. Do not use the followed head alone here: without the
      // check that the head is on that chain it would pull the head off a branch the import follows.
      IO.blocking(latestValid.foreach(backFromInvalid(forkChoiceState.headBlockHash, _)))
        .as(
          Right(
            ForkchoiceUpdatedResponse(
              payloadStatus = PayloadStatusV1(
                Invalid,
                latestValidHash = reportedLatestValid(latestValid),
                validationError = Some("head block was previously invalidated")
              )
            )
          )
        )
    else
      // B-1341: each one, and not only those whose recovery ends: many share one that takes minutes
      escalationWatch.foreach(_.forkChoiceCame())
      // Check if the head block is fully stored (number→hash mapping exists).
      // Blocks stored via storeBlockByHashOnly (ACCEPTED) don't have this mapping.
      // Chain-imported blocks (chain.rlp) and newPayload VALID blocks DO have it.
      val headHeader = blockchainReader.getBlockHeaderByHash(BlockHash(forkChoiceState.headBlockHash))
      val blockFullyStored = headHeader.exists { header =>
        blockchainReader
          .getBlockHeaderByNumber(header.number.value)
          .exists(_.hash.value == forkChoiceState.headBlockHash)
      }
      val blockExistsByHash = headHeader.isDefined
      val isGenesis = forkChoiceState.headBlockHash == blockchainReader
        .getBlockHeaderByNumber(0)
        .map(_.hash)
        .getOrElse(ByteString.empty)

      // Per Engine API spec 5.4 + hive "In-Order Consecutive Payload Execution": if the
      // head itself is unknown, return SYNCING first — we can't meaningfully validate
      // safe/finalized ancestry against a head we don't have. The safe/finalized unknown
      // checks are only -38002 errors once we KNOW the head; otherwise the CL is still
      // driving us to sync and the correct response is SYNCING.
      val safeHash = forkChoiceState.safeBlockHash
      val finalizedHash = forkChoiceState.finalizedBlockHash
      val safeUnknown = safeHash != zeroHash && blockchainReader.getBlockHeaderByHash(BlockHash(safeHash)).isEmpty
      val finalizedUnknown =
        finalizedHash != zeroHash && blockchainReader.getBlockHeaderByHash(BlockHash(finalizedHash)).isEmpty
      // Head-known-but-unvalidated: the block was stored optimistically (storeBlockByHashOnly,
      // no receipts, no canonical number mapping) because its parent chain isn't traceable.
      // In this state we're still syncing, so ALL status flavors — including safe/finalized
      // unknown — should yield SYNCING, not -38002. Hive's 'Invalid NewPayload, *VersionedHashes,
      // Syncing=True' tests rely on this.
      val headOptimistic =
        blockExistsByHash && !blockFullyStored && !isGenesis &&
          blockchainReader.getReceiptsByHash(BlockHash(forkChoiceState.headBlockHash)).isEmpty
      val bestBlockNumber = blockchainReader.getBestBlockNumber
      // The head names a VALID ancestor of the canonical head: canonical at its height and below the best block (up to
      // the best block the index is the best block's ancestry, of executed or imported blocks).
      val headBehind = headHeader.filter(h => blockFullyStored && h.number.value < bestBlockNumber).map(behindTheHead)
      val skippedBehind = headBehind.collect { case BehindTheHead.Skipped(why) => why }
      val deepBehind = headBehind.collect { case BehindTheHead.TooDeep(why) => why }

      if !blockExistsByHash && !isGenesis then
        // Head unknown — client is still syncing to this head. Notify ForkChoiceManager
        // anyway so its BeaconHead listener (SyncController) can drive SNAP-sync pivot
        // selection. Without this, post-merge cold-start hangs forever in CL-PIVOT
        // wait state because the FCU short-circuits before publishBeaconHead fires.
        // notifyBeaconHead publishes and nothing else — see the headOptimistic branch below
        // for why this must not be applyForkChoiceState.
        forkChoiceManager.notifyBeaconHead(forkChoiceState)
        EngineApiMetrics.recordForkchoiceUpdated("SYNCING")
        IO.pure(Right(ForkchoiceUpdatedResponse(payloadStatus = PayloadStatusV1(Syncing))))
      else if headOptimistic && stateHeldInPlace.isDefined && reversesTheFinalized(headHeader) then
        // On the unified layout a head never executed has its branch adopted in place, which is refused, with nothing
        // moved, where it would reverse the finalized block the node was told of: such a fork choice is not consistent
        // with what it finalized, and is answered so, -38002, as the fork choice answers one it plans (C4d part 4b,
        // the user's decision of 2026-11-14), and not SYNCING for good
        log.warn(
          "[ENGINE-API] forkchoiceUpdated names {} #{}, whose chain does not hold the finalized block: -38002",
          hexOf(forkChoiceState.headBlockHash),
          headHeader.map(_.number.value).getOrElse(BigInt(-1))
        )
        // a fork choice that named it before, answered SYNCING, left it the head the import path follows (B-297)
        forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
        EngineApiMetrics.recordForkchoiceUpdated("INVALID")
        IO.pure(Left("invalid forkchoice state: the head's chain does not hold the finalized block"))
      else if headOptimistic then
        // Same rationale as the unknown-head case: drive ForkChoiceManager so SNAP sync
        // can re-pivot on the freshest CL head while we're still optimistically caught up.
        //
        // MUST be notifyBeaconHead, NOT applyForkChoiceState. The head here exists by hash
        // but was never executed (storeBlockByHashOnly: no receipts, no number→hash mapping).
        // applyForkChoiceState finds the header by hash, so it takes its head-known branch and
        // runs promoteToCanonicalHead — writing a canonical number→hash
        // mapping for a block we never validated. newPayload's dedup branch then reads that
        // mapping back as proof of execution and answers VALID for an invalid block; hive
        // invalid_payload.go:242 ("Invalid NewPayload, Transaction *, Syncing=True") requires
        // INVALID. The write also (a) makes headOptimistic self-falsifying, so a repeated FCU
        // took the full path and returned VALID where invalid_payload.go:253 allows only
        // SYNCING|INVALID, and (b) exposed the unexecuted block via eth_getBlockByHash
        // (EthBlocksService `isExposed`), breaking invalid_payload.go:258.
        forkChoiceManager.notifyBeaconHead(forkChoiceState)
        // on the unified layout the stored blocks that lead to it are executed, apart, when they lead to a state that is
        // held (C4d part 3)
        if headHeader.exists(h => blockchainReader.getBlockHeaderByHash(BlockHash(h.parentHash.value)).isDefined) then
          recoverStateOf(
            forkChoiceState.headBlockHash,
            "forkchoiceUpdated to a head never executed",
            com.chipprbots.ethereum.ledger.StateRecovery.Authority.ForkChoice
          )
        EngineApiMetrics.recordForkchoiceUpdated("SYNCING")
        IO.pure(Right(ForkchoiceUpdatedResponse(payloadStatus = PayloadStatusV1(Syncing))))
      else if skippedBehind.isDefined then
        // The head names a VALID ancestor of the canonical head that the head is not moved back to: VALID, no payload,
        // and nothing touched (paris.md point 2: "MUST return {payloadStatus: {status: VALID, latestValidHash:
        // forkchoiceState.headBlockHash, validationError: null}, payloadId: null}").
        log.info(
          "[ENGINE-API] forkchoiceUpdated names #{} {}, an ancestor of the canonical head #{}, {}: head kept, no payload built",
          headHeader.map(_.number.value).getOrElse(BigInt(-1)),
          hexOf(forkChoiceState.headBlockHash),
          bestBlockNumber,
          skippedBehind.getOrElse("")
        )
        escalationWatch.foreach(_.headMoved())
        EngineApiMetrics.recordForkchoiceUpdated("VALID")
        IO.pure(
          Right(
            ForkchoiceUpdatedResponse(
              payloadStatus = PayloadStatusV1(Valid, latestValidHash = Some(forkChoiceState.headBlockHash)),
              payloadId = None,
              updateSkipped = true
            )
          )
        )
      else if deepBehind.isDefined then
        // paris.md point 6: "MUST return -38006: Too deep reorg"; go-ethereum's bound on the same move (B-1177)
        tooDeepReorg(forkChoiceState.headBlockHash, deepBehind.getOrElse(""))
      else if safeUnknown || finalizedUnknown then
        val msg = if safeUnknown then "unknown safe block hash" else "unknown finalized block hash"
        EngineApiMetrics.recordForkchoiceUpdated("INVALID")
        IO.pure(Left(msg))
      else if headHeader.isDefined && !isAncestorOrEqual(safeHash, forkChoiceState.headBlockHash, zeroHash) then
        // as every -38002: a fork choice answered SYNCING before may have left it the head the import path follows
        forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
        EngineApiMetrics.recordForkchoiceUpdated("INVALID")
        IO.pure(Left("invalid forkchoice state: safe block is not an ancestor of head"))
      else if headHeader.isDefined && !isAncestorOrEqual(finalizedHash, forkChoiceState.headBlockHash, zeroHash)
      then
        forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
        EngineApiMetrics.recordForkchoiceUpdated("INVALID")
        IO.pure(Left("invalid forkchoice state: finalized block is not an ancestor of head"))
      else
        // On the unified state layout the fork choice confirms the head under the state lock, through a move of the
        // head, and may wait there behind a move under way: on a thread that may block (beacon, spec 018 C4b part 3b).
        // On the hash layout it may wait as long, for the head's lock, behind a branch the p2p import is executing and
        // settling (B-511): on a thread that may block too.
        val applied: IO[Either[ForkChoiceManager.Refusal, Unit]] =
          IO.blocking(forkChoiceManager.applyForkChoiceState(forkChoiceState))

        // B-1139: a head whose chain is held up to a block a few blocks below it (a layer evicted by the ones executed
        // after it, as by 80 sibling payloads on one parent) has those blocks executed again, on the recovery's
        // thread, and the answer waits for it, bounded: once they are held the fork choice is applied again, once, and
        // answered as any other (go-ethereum: `SetCanonical` executes them inside the fork choice and answers VALID).
        // A block found invalid on the way is answered INVALID below; anything else, or a wait that runs out, SYNCING,
        // with the recovery going on as before.
        val recoveryAsked = new java.util.concurrent.atomic.AtomicBoolean(false)
        val rejectedOnTheWay = new java.util.concurrent.atomic.AtomicReference[Option[String]](None)
        val appliedOrRecovered: IO[Either[ForkChoiceManager.Refusal, Unit]] = applied.flatMap {
          case notHeld @ Left(ForkChoiceManager.Refusal.NotHeld(_)) =>
            recoveryAwaited(forkChoiceState.headBlockHash, recoveryAsked).flatMap {
              case Some(
                    com.chipprbots.ethereum.ledger.StateRecovery.Outcome.Recovered(_) |
                    com.chipprbots.ethereum.ledger.StateRecovery.Outcome.AlreadyHeld |
                    com.chipprbots.ethereum.ledger.StateRecovery.Outcome.Adopted(_)
                  ) =>
                // Nothing serialises forkchoiceUpdated calls: a fork choice to another head that came during the wait
                // may have moved the head since, and this one, applied again, would move it back to a head the
                // consensus client has left (forge, B-1139). Applied again only while it is still the head named last
                // (applyForkChoiceState records it first); otherwise SYNCING, and nothing written.
                IO(forkChoiceManager.getRequestedHeadBlockHash.contains(forkChoiceState.headBlockHash)).flatMap {
                  case true => applied
                  case false =>
                    IO {
                      log.info(
                        "[ENGINE-API] forkchoiceUpdated names {}: its state is held again, and another head was " +
                          "named meanwhile: not applied, answered SYNCING",
                        hexOf(forkChoiceState.headBlockHash)
                      )
                      notHeld
                    }
                }
              case Some(com.chipprbots.ethereum.ledger.StateRecovery.Outcome.Invalid(block, reason)) =>
                IO {
                  rejectedOnTheWay.set(Some(s"block ${block.show} is invalid: $reason"))
                  notHeld
                }
              case _ => IO.pure(notHeld)
            }
          case other => IO.pure(other)
        }

        appliedOrRecovered.flatMap {
          case Left(_) if rejectedOnTheWay.get.isDefined && invalidBlocks.containsKey(forkChoiceState.headBlockHash) =>
            // B-1139: the head's chain was executed again while the fork choice waited, and a block of it, never
            // executed before, fails a rule of consensus: the recovery's sink marked it and what stands on it, the head
            // among them, with its parent the latest valid block (as engine_newPayload would have). Nothing was moved.
            val latestValid = reportedLatestValid(Option(invalidBlocks.get(forkChoiceState.headBlockHash)).flatten)
            // The manager recorded the head as the one asked for before it refused. An invalid head is not one: a
            // head known invalid on arrival never reaches the manager, and this one is answered the same (B-1221).
            forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
            log.warn(
              "[ENGINE-API] forkchoiceUpdated names {}, whose chain was executed again and found invalid: {}",
              hexOf(forkChoiceState.headBlockHash),
              rejectedOnTheWay.get.getOrElse("")
            )
            EngineApiMetrics.recordForkchoiceUpdated("INVALID")
            IO.pure(
              Right(
                ForkchoiceUpdatedResponse(
                  payloadStatus = PayloadStatusV1(
                    Invalid,
                    latestValidHash = latestValid,
                    validationError = rejectedOnTheWay.get
                  )
                )
              )
            )
          case Left(ForkChoiceManager.Refusal.Unreachable(reason))
              if stateHeldInPlace.isDefined && isNowAnAncestorOfTheHead(headHeader) =>
            // An ancestor of the head that the records kept do not lead back to (B-1177). The node is on the chain it
            // names, so this says nothing against the state: not told to the escalation watch. Nothing was moved.
            forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
            tooDeepReorg(forkChoiceState.headBlockHash, reason)
          // not a fault of this node: that is refused and counted below, as for any other head
          case Left(refused)
              if stateHeldInPlace.isDefined && !refused.isInstanceOf[ForkChoiceManager.Refusal.LocalFault] &&
                isNowAnAncestorOfTheHead(headHeader) =>
            // The head it names is a VALID ancestor of the canonical head, and the head was not moved back to it: the
            // next block was committed in place since it was looked at (T145), or the finalized block is
            // above it. Answered as the branch above answers one that is skipped. No payload is built.
            // The manager recorded it as the head asked for before it refused. It is behind the chain the node is
            // on, and import, a recovery and a not-executed payload's status all read the head asked for: it goes
            // back to the head last followed, as in the two arms beside this one (B-1218).
            forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
            log.info(
              "[ENGINE-API] forkchoiceUpdated names #{} {}, an ancestor of the head #{}, not moved back to ({}): head " +
                "kept, no payload built",
              headHeader.map(_.number.value).getOrElse(BigInt(-1)),
              hexOf(forkChoiceState.headBlockHash),
              blockchainReader.getBestBlockNumber,
              refused.describe
            )
            escalationWatch.foreach(_.headMoved())
            EngineApiMetrics.recordForkchoiceUpdated("VALID")
            IO.pure(
              Right(
                ForkchoiceUpdatedResponse(
                  payloadStatus = PayloadStatusV1(Valid, latestValidHash = Some(forkChoiceState.headBlockHash)),
                  payloadId = None,
                  updateSkipped = true
                )
              )
            )
          case Left(ForkChoiceManager.Refusal.FinalizedReversed(reason)) =>
            // the head's chain does not hold the block this node was told is finalized: -38002, nothing moved (after
            // the arm above: an ancestor of the head is VALID, whatever its walk back met; beacon)
            // and it is not the head the import path follows (B-297)
            forkChoiceManager.forgetRefused(forkChoiceState.headBlockHash)
            EngineApiMetrics.recordForkchoiceUpdated("INVALID")
            IO.pure(Left(s"invalid forkchoice state: $reason"))
          case Left(refused) =>
            // Head not known — return SYNCING so CL knows we need newPayload. On the unified layout a head whose chain is
            // held only up to a block below it has the blocks above that executed again meanwhile (C4d part 3).
            refused match
              // asked for already when the fork choice waited for it (B-1139)
              case ForkChoiceManager.Refusal.NotHeld(_) if recoveryAsked.get => ()
              case ForkChoiceManager.Refusal.NotHeld(_) =>
                recoverStateOf(
                  forkChoiceState.headBlockHash,
                  "forkchoiceUpdated to a head whose state is not held",
                  com.chipprbots.ethereum.ledger.StateRecovery.Authority.ForkChoice
                )
              // a head that no recovery is asked for: the fork choice itself says why it was not followed (C5a part 6)
              case ForkChoiceManager.Refusal.Unreachable(reason) =>
                escalationWatch.foreach(
                  _.refusedUnreachable(
                    hexOf(forkChoiceState.headBlockHash),
                    reason,
                    Some(forkChoiceState.headBlockHash)
                  )
                )
              case ForkChoiceManager.Refusal.LocalFault(reason) =>
                escalationWatch.foreach(
                  _.refusedForAFault(hexOf(forkChoiceState.headBlockHash), reason, Some(forkChoiceState.headBlockHash))
                )
              // FinalizedReversed is answered by the arm above
              case ForkChoiceManager.Refusal.Syncing | ForkChoiceManager.Refusal.FinalizedReversed(_) => ()
            EngineApiMetrics.recordForkchoiceUpdated("SYNCING")
            IO.pure(Right(ForkchoiceUpdatedResponse(payloadStatus = PayloadStatusV1(Syncing))))

          case Right(()) =>
            // the node follows the head it was named: whatever it could not follow before is behind it (the head is
            // set even when the attributes that came with it are refused below)
            escalationWatch.foreach(watch => headHeader.map(_.number.value).fold(watch.headMoved())(watch.headSet))
            // The head is set: go-ethereum's `api.eth.SetSynced()`, which opens tx gossip from peers (eth/catalyst/api.go,
            // after SetCanonical and before the finalized/safe updates and payload building).
            txGossipGate.foreach(_.markSynced("forkchoiceUpdated set the head"))
            // The pool is reset from the head it was last told of to this one (B-253): go-ethereum's LegacyPool.reset.
            // Every block moved onto leaves the pool, so the next build does not re-queue its txs (NONCE_MISMATCH_TOO_LOW),
            // and the txs of the blocks moved off that the new chain lacks go back to it. From the pool's head, not
            // from the best block before this fork choice: on the unified layout a commit in place or a recovery may
            // have moved the head since the last fork choice, and its blocks are told here.
            pendingTransactionsManager.foreach(resetThePool(_, forkChoiceState.headBlockHash))

            // CLASS B — finalized-watermark prune (BEACON approved 2026-06-21):
            // Remove stale invalidBlocks / acceptedChildrenByParent entries for blocks at
            // or below the finalized height. Blocks ABOVE the watermark are left intact —
            // a block invalid but not yet finalized may still be an FCU head candidate,
            // and premature eviction is a consensus fault.
            if finalizedHash != zeroHash then
              blockchainReader.getBlockHeaderByHash(BlockHash(finalizedHash)).foreach { finalizedHeader =>
                val finalizedNumber = finalizedHeader.number
                invalidBlocks.entrySet().removeIf { e =>
                  blockchainReader.getBlockHeaderByHash(BlockHash(e.getKey)).exists(_.number <= finalizedNumber)
                }
                acceptedChildrenByParent.entrySet().removeIf { e =>
                  blockchainReader.getBlockHeaderByHash(BlockHash(e.getKey)).exists(_.number <= finalizedNumber)
                }
              }

            // Validate payload attributes AFTER applying forkchoice — per engine-API spec
            // step ordering (apply forkchoiceState, THEN check attrs) and hive's
            // 'Invalid PayloadAttributes' test, which asserts the forkchoice IS applied
            // even when attrs are rejected with -38003.
            val invalidAttrsMsg: Option[String] = payloadAttributes.flatMap { attrs =>
              if attrs.timestamp == 0 then Some("invalid payload attributes: zero timestamp")
              else
                blockchainReader.getBlockHeaderByHash(BlockHash(forkChoiceState.headBlockHash)).flatMap { parent =>
                  // Wrap in Timestamp so the comparison is UNSIGNED. attrs.timestamp is a raw
                  // Long decoded from a uint64 Quantity; comparing it as a signed primitive
                  // rejects every payload attribute at or above 2^63 with -38003.
                  if Timestamp(attrs.timestamp) <= parent.unixTimestamp then
                    Some("invalid payload attributes: timestamp too low")
                  else None
                }
            }
            if invalidAttrsMsg.isDefined then
              EngineApiMetrics.recordForkchoiceUpdated("INVALID")
              IO.pure(Left("ATTR:" + invalidAttrsMsg.get))
            else
              payloadAttributes match
                case None =>
                  EngineApiMetrics.recordForkchoiceUpdated("VALID")
                  IO.pure(
                    Right(
                      ForkchoiceUpdatedResponse(
                        payloadStatus = PayloadStatusV1(Valid, latestValidHash = Some(forkChoiceState.headBlockHash)),
                        payloadId = None
                      )
                    )
                  )
                case Some(attrs) if amsterdamSlotMissing(attrs) =>
                  // An Amsterdam header carries the beacon slot (EIP-7843), which only the attributes can supply.
                  // go-ethereum's miner fails such a build ("no slot number set post-amsterdam", miner/worker.go
                  // `prepareWork`) and forkchoiceUpdated answers -38003 (`InvalidPayloadAttributes.With(err)`).
                  // engine_forkchoiceUpdatedV4 already refuses missing slotNumber before the service is asked; this is
                  // the service's own guard. The forkchoice state above is applied; the build is refused before a
                  // payload ID is handed out.
                  log.error(
                    "[ENGINE-API] forkchoiceUpdated asks for a payload at Amsterdam timestamp {} on #{}: {}",
                    attrs.timestamp,
                    headHeader.map(_.number.value).getOrElse(BigInt(-1)),
                    EngineApiService.AmsterdamSlotNumberMissing
                  )
                  EngineApiMetrics.recordForkchoiceUpdated("INVALID")
                  IO.pure(Left("ATTR:" + EngineApiService.AmsterdamSlotNumberMissing))
                case Some(attrs) =>
                  val id = EngineApiService.payloadId(forkChoiceState.headBlockHash, attrs)

                  val parentOpt = blockchainReader.getBlockByHash(BlockHash(forkChoiceState.headBlockHash))
                  parentOpt match
                    case None =>
                      // The head's header is held (the forkchoice state above was applied on it) and its body is not:
                      // nothing can be built on it. This arm answered VALID with an id and stored nothing under it.
                      // No build process is started, so -38003 with no id (paris.md, B-902). go-ethereum does not
                      // get this far without the head's block (it answers SYNCING before); a build without its
                      // parent fails there the same way ("missing parent", miner/worker.go `prepareWork`).
                      log.error(
                        "[ENGINE-API] forkchoiceUpdated: no payload built on head {}: its block is not held",
                        hexOf(forkChoiceState.headBlockHash)
                      )
                      EngineApiMetrics.recordForkchoiceUpdated("INVALID")
                      IO.pure(Left("ATTR:no payload could be built on the head: its block is not held"))
                    case Some(parent) =>
                      // A build process for these attributes already exists: return its id and leave it alone
                      // (paris.md "Payload building" point 6, "SHOULD NOT restart it"; go-ethereum
                      // `localBlocks.has(id)`). Restarting replaced a payload engine_getPayload may already have
                      // served. What reached the pool since is picked up by engine_getPayload (resolvePayload).
                      val alreadyBuilding =
                        IO(Option(pendingPayloadTimestamps.get(id)).exists(System.nanoTime() - _ <= PayloadTtlNs))
                      // `None` once a payload is stored under the id, which is then handed out; otherwise the reason
                      // no payload could be built, answered as invalid attributes with no id. An id is not handed
                      // out here for which getPayload has nothing (B-902). One build at a time for an id: a second
                      // call for it waits for the first's answer ([[oneFirstBuild]]).
                      val build: IO[Option[String]] = oneFirstBuild(id)(alreadyBuilding.flatMap {
                        case true =>
                          IO(log.debug("Payload {} is already being built; not restarting it", hexOf(id))).as(None)
                        case false =>
                          pendingPoolTransactions.flatMap { pool =>
                            // A build executes a block (about a second at 60M gas of transfers): on an EVM thread, as
                            // engine_getPayload's rebuild and newPayload run, not on a compute thread (B-916, B-1057).
                            EvmThreads
                              .blocking {
                                val payload = buildEnginePayload(parent, attrs, pool)
                                keepFirstBuild(id, parent, attrs, pool, payload)
                                log.info(
                                  "Built payload {} for block {} (baseFee={}, parent={}, fork={}, requests={})",
                                  hexOf(id),
                                  payload.built.block.header.number,
                                  payload.built.block.header.baseFee.getOrElse(BigInt(0)),
                                  parent.header.number,
                                  forkNameAt(payload.built.block.header.unixTimestamp),
                                  payload.built.executionRequests.size
                                )
                                Option.empty[String]
                              }
                              .handleErrorWith {
                                case fault: com.chipprbots.ethereum.db.storage.pathstate.StateFault
                                    if stateHeldInPlace.isDefined =>
                                  // The head is set and stays set; no payload was built, none is stored, and the
                                  // consensus client is told so where an id would be one getPayload cannot serve.
                                  // go-ethereum answers a BuildPayload that fails the same way (eth/catalyst/api.go:
                                  // `valid(nil), engine.InvalidPayloadAttributes.With(err)`).
                                  IO {
                                    log.warn(
                                      "[ENGINE-API] forkchoiceUpdated: no payload built on block {}: {}",
                                      parent.header.number,
                                      fault.getMessage
                                    )
                                    EngineCallLog.Node.payloadBuildFailed()
                                    Some(s"no payload could be built on the head: ${fault.getMessage}")
                                  }
                                case failure =>
                                  emptyPayloadAfter(failure, id, parent, attrs)
                              }
                          }
                      })
                      build
                        .map {
                          case Some(unbuilt) =>
                            EngineApiMetrics.recordForkchoiceUpdated("INVALID")
                            Left("ATTR:" + unbuilt)
                          case None =>
                            EngineApiMetrics.recordForkchoiceUpdated("VALID")
                            Right(
                              ForkchoiceUpdatedResponse(
                                payloadStatus =
                                  PayloadStatusV1(Valid, latestValidHash = Some(forkChoiceState.headBlockHash)),
                                payloadId = Some(id)
                              )
                            )
                        }
          // closes: parentOpt match
          // closes: payloadAttributes match
          // end else (invalidAttrs check)
          // end else (safe/finalized check)
          // end case Right
        }
      // end else (blockFullyStored check)
    // end else (invalidBlocks check)
  }

  /** B-1147: a fork choice answered INVALID leaves the head where the last one followed put it (execution-apis paris.md
    * engine_forkchoiceUpdatedV1 point 4, kept by shanghai.md's V2: "MUST NOT update the forkchoice state"), also when a
    * step before left it on the valid part of the invalid head's chain. go-ethereum's `checkInvalidAncestor` answers
    * and touches nothing: its fork choice sets the head at the end only, so it has nothing to take back. The answer
    * does not depend on the move.
    */
  private def backFromInvalid(head: ByteString, latestValid: ByteString): Unit =
    if stateHeldInPlace.exists(_().isDefined) then
      try stateRecovery.foreach(_.backFromInvalid(head, latestValid, recoverySink))
      catch
        case scala.util.control.NonFatal(e) =>
          log.error(s"[ENGINE-API] the head was not taken back from invalid head ${hexOf(head)}", e)

  /** What is done with a fork choice to a VALID ancestor of the canonical head ([[behindTheHead]], B-1177). */
  private enum BehindTheHead:
    case MovedBack
    case Skipped(why: String)
    case TooDeep(why: String)

  /** What a fork choice to `ancestor`, a VALID ancestor of the canonical head, does.
    *
    * The head is moved back to it, and a payload is built on it when attributes are given: a consensus client that
    * takes a late block off the chain proposes on its parent this way. execution-apis paris.md
    * engine_forkchoiceUpdatedV1 point 2, which V2 to V4 inherit, lets a client skip the update only "if there is a
    * known finalizedBlockHash and forkchoiceState.headBlockHash references a VALID ancestor of the latest known
    * finalized block". The point once said "of the head of canonical chain", go-ethereum v1.16 skipped every such
    * update ("Ignoring beacon update to old head"), and so did this method until B-1177.
    *
    * In go-ethereum's order:
    *   - skipped below the finalized block this node knows ("Skipping beacon update to finalized ancestor"): strictly
    *     below, the finalized block itself is moved back to;
    *   - too deep, -38006, more than [[ForkChoiceManager.MaxHeadRewind]] blocks back, whoever set the head;
    *   - skipped when no fork choice put the head where it is ([[BlockchainWriter.isSetByForkChoice]]). The p2p import
    *     took it there, and a consensus client that is behind (resyncing from an older checkpoint, say) must not pull
    *     it down block by block while the import takes it up. go-ethereum has no such import; its check in this place
    *     is `!Synced()` ("Ignoring beacon update to old head while syncing").
    *
    * The hash layout, which is on its way out (spec 018 C8b), skips every one as before: its move holds no lock against
    * an import from this look to its write.
    */
  private def behindTheHead(ancestor: BlockHeader): BehindTheHead =
    if stateHeldInPlace.isEmpty then BehindTheHead.Skipped("which the hash layout does not leave")
    else
      val number = ancestor.number.value
      val head = blockchainReader.getBestBlockHeader
      val depth = head.fold(BigInt(0))(_.number.value - number)
      blockchainWriter.finalizedOfTheState.map(_.number).filter(number < _) match
        case Some(finalized) => BehindTheHead.Skipped(s"below the finalized block #$finalized")
        case None if depth > ForkChoiceManager.MaxHeadRewind => BehindTheHead.TooDeep(ForkChoiceManager.tooDeep(depth))
        case None if !head.exists(h => blockchainWriter.isSetByForkChoice(h.hash.value)) =>
          // another fork choice may have moved the head between the two reads: they are of one head, or read again
          if blockchainReader.getBestBlockHeader.map(_.hash) != head.map(_.hash) then behindTheHead(ancestor)
          else BehindTheHead.Skipped("which is not a head that a fork choice set")
        case None => BehindTheHead.MovedBack

  /** -38006 (execution-apis paris.md engine_forkchoiceUpdatedV1 point 6): the head was not moved. */
  private def tooDeepReorg(head: ByteString, why: String): IO[Either[String, ForkchoiceUpdatedResponse]] =
    log.warn("[ENGINE-API] forkchoiceUpdated names {}, an ancestor of the head: too deep reorg, {}", hexOf(head), why)
    EngineApiMetrics.recordForkchoiceUpdated("INVALID")
    IO.pure(Left(EngineApiService.TooDeepReorgPrefix + why))

  /** Whether `head` is canonical at its height and below the best block: a VALID ancestor of the canonical head. */
  private def isNowAnAncestorOfTheHead(head: Option[BlockHeader]): Boolean =
    head.exists { header =>
      header.number.value < blockchainReader.getBestBlockNumber &&
      blockchainReader.getBlockHeaderByNumber(header.number.value).exists(_.hash == header.hash)
    }

  /** Mempool selection for a proposer build on `parent` at `timestamp`, in go-ethereum's miner order:
    *   1. chain-ID filter;
    *   1. per sender, the nonce-contiguous run executable on `parent`'s state ([[executableAtParent]]);
    *   1. [[ProposerTxSelection.select]]: each run cut at the first transaction the child block cannot pay for (base
    *      fee; blob base fee; any blob transaction before Cancun), the runs merged by effective tip, and blob
    *      transactions capped at the fork's MAX_BLOB_GAS_PER_BLOCK; from Osaka on, the selection ends at the first
    *      transaction the EIP-7934 size budget cannot take ([[proposerSizeBudget]]).
    *
    * The child's base fee and excess blob gas are derived exactly as [[buildBlockOnParent]] derives them, so a
    * transaction kept here passes the fee checks the proposer's own execution applies.
    *
    * `withdrawals` are the payload attributes' (they are the block body's, so they count towards its size).
    *
    * Returns the transactions to include and the network-wrapped raw bytes the pool captured for each blob tx. The
    * latter is not recoverable from the canonical transaction encoding, so it has to be carried out of here for
    * `blobsBundle` to be reconstructible.
    */
  def selectMempoolTransactions(
      parent: BlockHeader,
      timestamp: Timestamp,
      withdrawals: Option[Seq[Withdrawal]]
  ): IO[(Seq[SignedTransaction], Map[ByteString, ByteString])] =
    pendingPoolTransactions.map(selectFromPool(_, parent, timestamp, withdrawals))

  /** The `testing_*` namespace's build from the pool (B-915): [[selectMempoolTransactions]]' selection without each
    * transaction whose share of the blobs bundle cannot be given for its own sidecar's sake, nor its sender's later
    * transactions, with each kept one's share ([[leaveOutUnbundleable]], as the Engine API build does since B-903; the
    * pool is told to drop the ones blamed). The shares carry the cell proofs whatever the fork: testing_buildBlockV1
    * always answers a BlobsBundleV2 ([[blobsBundleFor]]). Join them with [[blobsBundleOf]] once the block is built.
    */
  def selectBundleableMempoolTransactions(
      parent: BlockHeader,
      timestamp: Timestamp,
      withdrawals: Option[Seq[Withdrawal]]
  ): IO[(Seq[SignedTransaction], Map[TxHash, BlobsBundleData])] =
    selectMempoolTransactions(parent, timestamp, withdrawals).flatMap { (selected, blobTxRawBytes) =>
      IO.blocking {
        val (kept, parts, _) = leaveOutUnbundleable(parent, selected, blobTxRawBytes, withCellProofs = true)
        (kept, parts)
      }
    }

  /** EIP-7934 (Osaka on): the size budget a proposer's transaction selection on `parent` at `timestamp` must stay
    * within, None before Osaka (no cap, selection unchanged).
    *
    * Without it the builder picked transactions by price alone, so under a high gas limit its own payload could exceed
    * MAX_RLP_BLOCK_SIZE ([[StdBlockValidator.BlockRLPSizeCap]]), be refused by every validating client, this one
    * included ([[blockRlpSizeError]]), and miss the slot.
    *
    * go-ethereum's miner (quoted from memory, miner/worker.go): the environment's size starts at the header plus the
    * withdrawals, grows by each committed transaction's `tx.Size()`, and a transaction goes in only while
    * `env.size+tx.Size() < params.MaxBlockSize-maxBlockSizeBufferZone`. The child header does not exist before the
    * build, so its parent's stands in for it: the two differ by a few fields at most (a fork's new header fields, a
    * longer extra-data), far inside the buffer zone.
    */
  private[engine] def proposerSizeBudget(
      parent: BlockHeader,
      timestamp: Timestamp,
      withdrawals: Option[Seq[Withdrawal]]
  ): Option[ProposerTxSelection.SizeBudget] =
    Option.when(blockchainConfig.isOsakaTimestamp(timestamp)) {
      ProposerTxSelection.SizeBudget(
        initialSize = Block.size(Block(parent, BlockBody(Nil, Nil, withdrawals))),
        limit = StdBlockValidator.BlockRLPSizeCap - ProposerTxSelection.BlockSizeBufferZone
      )
    }

  /** The pool's pending transactions, as the proposer build reads them. A pool that cannot be asked reads as empty. */
  private def pendingPoolTransactions: IO[PendingTransactionsResponse] =
    import com.chipprbots.ethereum.transactions.PendingTransactionsManager.*
    import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
    // Fetch pending transactions from the tx pool using IO.fromFuture so the
    // CE3 compute thread is not blocked waiting for the actor response.
    pendingTransactionsManager
      .map { ptm =>
        IO.fromFuture(
          IO(
            ptm.ask[PendingTransactionsResponse](ref => GetPendingTransactionsReq(ref))
          )
        ).handleErrorWith { e =>
          log.error("Failed to fetch pending txs: {}", e.getMessage)
          IO.pure(PendingTransactionsResponse(Seq.empty))
        }
      }
      .getOrElse(IO.pure(PendingTransactionsResponse(Seq.empty)))

  /** A line every proposer build logs: at INFO for a payload, at DEBUG for the node's pending block, which an RPC
    * caller polling "pending" builds every 2 s (B-631). Tagged by the caller with
    * [[EngineApiService.BuildPurpose.logTag]].
    */
  private def logPerBuild(purpose: EngineApiService.BuildPurpose, format: String, args: Any*): Unit =
    val refs = args.map(_.asInstanceOf[AnyRef])
    if purpose.perBuildAtInfo then log.underlying.info(format, refs*) else log.underlying.debug(format, refs*)

  /** [[selectMempoolTransactions]]' selection, from pool contents already read. `purpose` tags its log line only. */
  private[engine] def selectFromPool(
      response: PendingTransactionsResponse,
      parent: BlockHeader,
      timestamp: Timestamp,
      withdrawals: Option[Seq[Withdrawal]],
      purpose: EngineApiService.BuildPurpose = EngineApiService.BuildPurpose.Payload
  ): (Seq[SignedTransaction], Map[ByteString, ByteString]) =
    val expectedChainId = blockchainConfig.chainId.value
    val onChain = response.pendingTransactions.filter { ptx =>
      val txChainId: Option[BigInt] = ptx.stx.tx.tx match
        case t: com.chipprbots.ethereum.domain.TransactionWithAccessList => Some(t.chainId)
        case t: com.chipprbots.ethereum.domain.TransactionWithDynamicFee => Some(t.chainId)
        case t: com.chipprbots.ethereum.domain.BlobTransaction           => Some(t.chainId)
        case t: com.chipprbots.ethereum.domain.SetCodeTransaction        => Some(t.chainId)
        case t: com.chipprbots.ethereum.domain.FrameTransaction          => Some(t.chainId)
        case _ => None // legacy txs don't have explicit chainID
      txChainId.forall(_ == expectedChainId)
    }
    // A blob transaction goes in only with a sidecar the payload's blobs bundle can be built from ([[unbundleable]]):
    // the bundle must cover every versioned hash in the block. go-ethereum's blob pool never holds one without its
    // sidecar. Left out here, before executableAtParent, so the nonce gap it leaves also ends its sender's run. This is
    // the one place that decides it, so buildBlobsBundle never meets a sidecar it cannot use (B-754).
    // One the pool holds only some cells of is left out for good, and there is nothing in it to tell the operator.
    val withSidecars = onChain.filterNot(ptx => response.sampled(ptx.stx.tx.hash.value)).filter { ptx =>
      unbundleable(ptx.stx.tx, response.blobTxNetworkBytes, timestamp) match
        case None         => true
        case Some(reason) =>
          // said once per transaction where an operator sees it: every build and rebuild of a slot meets it again
          val hash = ptx.stx.tx.hash.value
          if leftOutSaid.getIfPresent(hash) == null then
            leftOutSaid.put(hash, java.lang.Boolean.TRUE)
            log.warn("Blob tx {} left out of the build on block {}: {}", ptx.stx.tx.hash.toHex, parent.number, reason)
          else
            log.debug("Blob tx {} left out of the build on block {}: {}", ptx.stx.tx.hash.toHex, parent.number, reason)
          false
    }
    // A frame transaction whose expiry verifier frame's deadline is below the built block's timestamp cannot be in
    // that block: the verifier fails where `timestamp > deadline` (EIP-8141 "Expiry Verifier Frame", which allows the
    // check without executing it). The pool holds it while the deadline is not below the HEAD's timestamp, so it is
    // valid there and fails every build on that head; left in, each one cost the build a re-execution, and nine
    // ranked first used up its retries (B-904, B-891). Left out here, like a blob transaction without its sidecar.
    // The deadline is read off the frame, without a look at the code at EXPIRY_VERIFIER: that is the canonical code
    // or none (no key exists for the address), and with none the frame fails whatever the time. A chain whose genesis
    // puts other code there only has such a transaction miss the block.
    // the timestamp is a uint64 held in a Long
    val builtAt = BigInt(java.lang.Long.toUnsignedString(timestamp.toLong))
    val unexpired = withSidecars.filter { ptx =>
      ptx.stx.tx.tx match
        case ft: com.chipprbots.ethereum.domain.FrameTransaction =>
          val deadline = ft.frames
            .find(com.chipprbots.ethereum.domain.FrameTransaction.isExpiryVerifierFrame)
            .map(com.chipprbots.ethereum.transactions.FramePoolAdmission.expiryDeadline)
          val expired = deadline.exists(_ < builtAt)
          if expired then
            log.debug(
              "Frame tx {} left out of the build on block {}: its deadline {} is before the block's timestamp {}",
              ptx.stx.tx.hash.toHex,
              parent.number,
              deadline.getOrElse(BigInt(0)),
              builtAt
            )
          !expired
        case _ => true
    }
    // executableAtParent needs each sender's transactions together and in nonce order (the pool
    // answers in no particular order); the order between senders is decided later, by price.
    val bySenderThenNonce =
      unexpired.groupBy(_.stx.senderAddress).values.toSeq.flatMap(_.sortBy(_.stx.tx.tx.nonce))
    val arrival = bySenderThenNonce.map(p => p.stx.tx.hash -> p).toMap
    val candidates = executableAtParent(parent, bySenderThenNonce.map(_.stx.tx), purpose).flatMap { stx =>
      arrival.get(stx.hash).map(p => ProposerTxSelection.Candidate(stx, p.stx.senderAddress, p.addTimestamp))
    }

    val baseFee = BaseFeeCalculator.calcBaseFee(parent, blockchainConfig)
    val isCancun = blockchainConfig.isCancunTimestamp(timestamp)
    // Blob transactions do not exist before Cancun: no blob base fee, no blob gas.
    // (BlobGasUtils.maxBlobGasPerBlock answers the Cancun cap for a pre-Cancun timestamp, so it
    // must not be asked here without this guard.)
    val blobBaseFee: Option[BigInt] = Option.when(isCancun) {
      val childExcessBlobGas = BlobGasUtils.expectedExcessBlobGas(
        parent.excessBlobGas.getOrElse(BigInt(0)),
        parent.blobGasUsed.getOrElse(BigInt(0)),
        parent.baseFee.getOrElse(BigInt(0)),
        timestamp,
        blockchainConfig
      )
      BlobGasUtils.getBlobGasPrice(childExcessBlobGas, timestamp, blockchainConfig)
    }
    val maxBlobGas = if isCancun then BlobGasUtils.maxBlobGasPerBlock(timestamp, blockchainConfig) else BigInt(0)
    val selected = ProposerTxSelection.select(
      candidates,
      baseFee,
      blobBaseFee,
      maxBlobGas,
      proposerSizeBudget(parent, timestamp, withdrawals)
    )

    if onChain.nonEmpty then
      logPerBuild(
        purpose,
        "{} on block {}: {} of {} pool transaction(s) selected (baseFee={}, blobBaseFee={})",
        purpose.logTag,
        parent.number,
        selected.size,
        onChain.size,
        baseFee,
        blobBaseFee.map(_.toString).getOrElse("n/a")
      )
    (selected, response.blobTxNetworkBytes)

  /** Why the sidecar `forms` holds for `stx` cannot go into the blobs bundle of a payload at `timestamp`; `None` when
    * it can, or when `stx` carries no blobs. A transaction carries blobs when it is type 3, or a type-6 frame
    * transaction with blob versioned hashes (EIP-8141 "Blob handling"). Its sidecar must be held, in the network form
    * of its own type, decode, and pass [[TxAdmission.sidecarShapeRejection]] under the payload's per-transaction blob
    * cap.
    *
    * The proofs are not verified again: the pool's admission did that (B-754). Neither is the sidecar's version held to
    * the fork: a version-0 sidecar pooled before Osaka still builds after it, its cell proofs computed by
    * [[buildBlobsBundle]].
    *
    * A decoded sidecar's verdict is remembered ([[sidecarVerdicts]]), so a transaction that stays pooled is decoded
    * once, not on every build and rebuild of every slot.
    */
  private[engine] def unbundleable(
      stx: SignedTransaction,
      forms: Map[ByteString, ByteString],
      timestamp: Timestamp
  ): Option[String] =
    import com.chipprbots.ethereum.domain.{BlobTransaction, FrameTransaction, Transaction}
    import com.chipprbots.ethereum.transactions.{BlobSidecar, TxAdmission}
    val txType: Option[Byte] = stx.tx match
      case _: BlobTransaction                                      => Some(Transaction.Type03)
      case ft: FrameTransaction if ft.blobVersionedHashes.nonEmpty => Some(FrameTransaction.Type)
      case _                                                       => None
    txType.flatMap { t =>
      forms.get(stx.hash.value) match
        case None => Some("the pool holds no sidecar for it")
        case Some(form) if form.isEmpty || form(0) != t =>
          Some(f"its sidecar is not in the network form of a type-0x$t%02x transaction")
        case Some(form) =>
          val maxBlobs = BlobGasUtils.maxBlobsPerTx(timestamp, blockchainConfig)
          val key = (stx.hash.value, maxBlobs, form.length)
          Option(sidecarVerdicts.getIfPresent(key)).getOrElse {
            val parsed =
              try BlobSidecar.fromNetworkForm(form.toArray)
              catch
                case scala.util.control.NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))
            val verdict = parsed match
              case Left(problem) => Some(s"its sidecar does not decode: $problem")
              case Right(sidecar) =>
                TxAdmission
                  .sidecarShapeRejection(Transaction.blobVersionedHashes(stx.tx).map(_.value), sidecar, maxBlobs)
                  .map(_.message)
            sidecarVerdicts.put(key, verdict)
            verdict
          }
    }

  /** What [[unbundleable]] found of each sidecar it decoded, by transaction hash, per-transaction blob cap and the
    * length of the network form. A pooled sidecar does not change (the pool's admission checked the one it stored), and
    * the pool hands every pooled blob transaction's to every build: without this, each build and rebuild of a slot
    * would decode all of them again (up to 6 blobs of 128 KiB each). Bounded; a sidecar the pool does not hold is not
    * remembered.
    */
  private val sidecarVerdicts: com.google.common.cache.Cache[(ByteString, Int, Int), Option[String]] =
    com.google.common.cache.CacheBuilder.newBuilder().maximumSize(4096L).build()

  /** The blob transactions a build has said it left out ([[selectFromPool]]), so each is said at WARN once. Bounded. */
  private val leftOutSaid: com.google.common.cache.Cache[ByteString, java.lang.Boolean] =
    com.google.common.cache.CacheBuilder.newBuilder().maximumSize(4096L).build()

  /** The prefix-by-sender of `txs` that can actually execute on top of `parent`: per sender, only the unbroken run of
    * nonces starting at that sender's nonce in `parent`'s state. `txs` must already have each sender's transactions
    * together and in nonce order, which [[selectMempoolTransactions]] guarantees.
    *
    * WHY THIS EXISTS. The pool can hold a transaction the chain has already included. Measured on hive `engine`
    * 13c1e5686, `Invalid Missing Ancestor Syncing ReOrg, GasLimit, EmptyTxs=False, CanonicalReOrg=True, Invalid P8`:
    * branch resolution re-adds the displaced canonical blocks' transactions to the pool before the reorg executes; the
    * pool validates them against whatever the best block is when the message lands, which was the partially-reorged
    * side tip (P7'), where canonical block 14's sender still had nonce 0; the forkchoice back to canonical 15 prunes
    * only block 15's transactions. Our next payload (block 17) then carried block 14's transaction again and every
    * client, us included, rejected it: `NONCE_MISMATCH_TOO_LOW: Got tx nonce 0 but sender in mpt is: 1`. The engine
    * build is LENIENT, so a failed transaction does not abort it — it yields a payload that can never validate.
    *
    * go-ethereum cannot get here: its pool resets on every head change and hands the miner only EXECUTABLE transactions
    * (nonce contiguous from the state nonce), and its miner additionally skips a nonce-too-low transaction rather than
    * including it. This applies the same executability rule at build time, against the parent's own state root, so it
    * holds however the pool came to be stale.
    *
    * Dropped: nonce below the parent-state nonce (already included, or replaced), a nonce gap (would fail with
    * NONCE_MISMATCH_TOO_HIGH), and an unrecoverable sender. A trie node missing at the parent root means we cannot
    * judge, so the list is returned unchanged — exactly the pre-existing behaviour.
    *
    * The parent's state is read through the door the build itself reads it through
    * ([[BlockchainReader.proposerStateOn]], .claude/agent-protocols/proposer-import-parity.md), one view for every
    * sender: on the unified layout that serves a parent that is an executed block kept beside the disk (a payload
    * newPayload executed and no forkchoiceUpdated has adopted yet) as the build serves it. The anchor-chain door
    * ([[BlockchainReader.accountAt]]) refuses such a parent, and the refusal failed the whole build (B-239). A fault of
    * that state ([[com.chipprbots.ethereum.db.storage.pathstate.StateFault]]) is still thrown: the build would meet the
    * same state, and skipping the filter instead would let a payload carry a transaction that can never validate. A
    * view that went stale under the filter is first made again on a fresh one, as the build's is ([[onFreshViews]],
    * B-451): the disk moved on, and the parent's state may still be held.
    */
  def executableAtParent(
      parent: BlockHeader,
      txs: Seq[SignedTransaction],
      // tags the log lines only (B-631)
      purpose: EngineApiService.BuildPurpose = EngineApiService.BuildPurpose.Payload
  ): Seq[SignedTransaction] =
    if txs.isEmpty then txs
    else
      try
        // all of it again on a fresh view: what a stale view gave is not kept
        val (kept, dropped) = onFreshViews(new FreshViews(parent, "pool filter", purpose)) {
          // with the guard off there is no proposer's door, and the read-only buffer over the hash store is read
          val parentState = blockchainReader.proposerStateOn(parent).getOrElse(blockchainReader.stateAt(parent))
          val parentAccounts = blockchainReader.accountsIn(parentState, parent)
          val nextNonce = scala.collection.mutable.Map.empty[Address, BigInt]
          txs.foldLeft((Vector.empty[SignedTransaction], Vector.empty[String])) { case ((keep, drop), stx) =>
            SignedTransaction.getSender(stx) match
              case None => (keep, drop :+ s"${stx.hash.toHex}: unrecoverable sender")
              case Some(sender) =>
                val expected = nextNonce.getOrElseUpdate(
                  sender,
                  // a fault of the state on the unified layout is the build's to answer
                  parentAccounts
                    .get(sender)
                    .map(_.nonce.toBigInt)
                    .getOrElse(blockchainConfig.accountStartNonce.toBigInt)
                )
                val nonce = stx.tx.nonce
                if nonce == expected then
                  nextNonce.update(sender, expected + 1)
                  (keep :+ stx, drop)
                else if nonce < expected then
                  (keep, drop :+ s"${stx.hash.toHex}: nonce $nonce below state nonce $expected")
                else (keep, drop :+ s"${stx.hash.toHex}: nonce $nonce leaves a gap after $expected")
          }
        }
        if dropped.nonEmpty then
          logPerBuild(
            purpose,
            "{} on block {}: excluding {} non-executable pool transaction(s): {}",
            purpose.logTag,
            parent.number,
            dropped.size,
            dropped.take(MaxDroppedInLog).mkString("; ") + (if dropped.sizeIs > MaxDroppedInLog then "; ..." else "")
          )
        kept
      catch
        case e: com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException =>
          log.warn(
            "{} on block {}: parent state unreadable ({}); not filtering pool transactions",
            purpose.logTag,
            parent.number,
            e.getMessage
          )
          txs

  /** The gasLimit a proposer puts in the child header.
    *
    * @param target
    *   `None` keeps the parent's gas limit. `Some(t)` converges toward `t` at go-ethereum's `CalcGasLimit` rate: the
    *   `testing_*` namespace passes its configured target, so fixtures generated against geth (which always has a
    *   `--miner.gaslimit`) match, and the engine path passes the target or gas ceiling of [[enginePayloadGasLimit]].
    *
    * Both branches respect the one-shot EIP-1559 elasticity scale at London activation (Wasp scales by 1): producer and
    * validator must agree, and BlockHeaderValidatorSkeleton.validateGasLimit centres its +-1/1024 window on the scaled
    * parent at exactly that block.
    *
    * The target is capped at the protocol's maximum gas limit, 2^63 - 1 (B-1176). From Amsterdam the consensus client
    * names it, a uint64, and the testing namespace takes one from its caller: a target above the maximum stepped the
    * header past it, and validation refuses such a header (B-1174). go-ethereum's `CalcGasLimit` has no such cap; no
    * chain is near it. The shared `GasLimitCalculator`, which the ETC miner uses, is not changed.
    */
  def proposerGasLimit(
      parent: BlockHeader,
      childNumber: BigInt,
      childTimestamp: Timestamp,
      target: Option[BigInt]
  ): GasAmount =
    // Import's own expression (BlockchainConfig.gasLimitParentFor), so proposer and validator cannot drift.
    val effectiveParent = blockchainConfig.gasLimitParentFor(parent, childNumber, childTimestamp)
    target match
      case None => effectiveParent
      case Some(t) =>
        val capped = t.min(com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator.MaxGasLimit)
        GasAmount(
          com.chipprbots.ethereum.consensus.blocks.GasLimitCalculator.calcGasLimit(effectiveParent.value, capped)
        )

  /** The gasLimit of the payload engine_forkchoiceUpdated builds on `parent` for `attrs`: go-ethereum's, on every fork
    * (miner/worker.go `prepareWork` at 920c077).
    *   - Lines 292-295: the desired limit is the node's gas ceiling `builderGasCeil` (`gasCeil :=
    *     miner.config.GasCeil`), replaced by PayloadAttributesV4's `targetGasLimit` when the block is Amsterdam and the
    *     field is present.
    *   - Line 300: the header takes `core.CalcGasLimit(parent.GasLimit, desired)`, a step of at most parent/1024 - 1
    *     toward it per block.
    *   - Lines 316-321: at the London activation block, `CalcGasLimit(parent.GasLimit * ElasticityMultiplier,
    *     GasCeil)`: [[proposerGasLimit]]'s one-shot elasticity scale. (That block precedes the merge on every real
    *     network, and cannot be an Amsterdam block, where go-ethereum would take the ceiling over the target there.)
    *
    * `CalcGasLimit` (core/block_validator.go:209) raises a desired limit below MinGasLimit to 5,000 first, on every
    * fork. The shared [[com.chipprbots.ethereum.consensus.blocks.GasLimitCalculator.calcGasLimit]], which the ETC miner
    * also uses, does not, and stays as it is: the raise is applied here, on the ETH engine path, so neither a target
    * nor a configured ceiling can take the header below the minimum validation enforces.
    *
    * Before this, a payload kept its parent's gas limit unless the CL named a target: a fukuii-built chain never moved
    * toward the ceiling every go-ethereum-built chain moves toward.
    */
  def enginePayloadGasLimit(parent: BlockHeader, attrs: PayloadAttributes): GasAmount =
    val amsterdamTarget =
      attrs.targetGasLimit.filter(_ => blockchainConfig.isAmsterdamTimestamp(Timestamp(attrs.timestamp)))
    val desired = amsterdamTarget
      .getOrElse(builderGasCeil)
      .max(com.chipprbots.ethereum.consensus.validators.BlockHeaderValidator.MinGasLimit)
    proposerGasLimit(parent, parent.number.value + 1, Timestamp(attrs.timestamp), Some(desired))

  /** Fork name for the proposer build log line. */
  private def forkNameAt(ts: Timestamp): String =
    if blockchainConfig.isAmsterdamTimestamp(ts) then "Amsterdam"
    else if blockchainConfig.isOsakaTimestamp(ts) then "Osaka"
    else if blockchainConfig.isPragueTimestamp(ts) then "Prague"
    else if blockchainConfig.isCancunTimestamp(ts) then "Cancun"
    else if blockchainConfig.isShanghaiTimestamp(ts) then "Shanghai"
    else "Paris"

  /** EIP-4844 sidecars for `txs`, given the network-wrapped raw bytes captured for each blob tx. */
  def blobsBundleFor(txs: Seq[SignedTransaction], blobTxRawBytes: Map[ByteString, ByteString]): BlobsBundleData =
    // testing_buildBlockV1 always answers a BlobsBundleV2, whatever the fork, so it always needs the cell proofs. A blob
    // tx the caller handed in its canonical form has no sidecar, and nothing in the bundle.
    buildBlobsBundle(txs, blobTxRawBytes, withCellProofs = true, sidecarless = true)

  /** Build a block on top of `parent` from CL/test-supplied payload attributes and an explicit transaction list.
    *
    * Single proposer-side block builder for the whole client: `engine_forkchoiceUpdated`'s payload build and the
    * `testing_*` namespace both go through here, so a payload produced by one can never disagree with the other on
    * header field derivation (withdrawalsRoot, excessBlobGas, requestsHash, bloom, roots).
    *
    * Side-effect free with respect to the canonical chain: nothing is stored, no head moves. On the hash store
    * `executeForProposer` does write trie nodes to the backing MPT storage (see BlockExecution.buildInitialWorld); on
    * the unified state layout it writes none. Neither writes a block, a receipt or a number->hash mapping.
    *
    * @param transactions
    *   exactly the transactions to include, in order. Caller does the mempool selection.
    * @param gasLimit
    *   the child header's gasLimit. The callers take it from [[proposerGasLimit]]: a step from the parent's (scaled
    *   once at the block that activates the fee market) toward a target, which for the engine's builds is the
    *   attributes' `targetGasLimit` or the node's gas ceiling, and for the testing namespace the attributes' or its own
    *   configured target.
    * @param strict
    *   true -> a failed transaction aborts the build with Left (the `testing_*` namespace: execution-apis says an
    *   unapplicable transaction MUST be a JSON-RPC error). false -> `engine_forkchoiceUpdated`: a transaction that
    *   cannot be applied is left out, see [[buildLeniently]].
    * @return
    *   Left, in either mode, for attributes at an Amsterdam timestamp that name no beacon slot
    *   ([[EngineApiService.AmsterdamSlotNumberMissing]]); otherwise Left only when `strict`.
    */
  def buildBlockOnParent(
      parent: Block,
      attrs: PayloadAttributes,
      transactions: Seq[SignedTransaction],
      extraData: ByteString,
      gasLimit: GasAmount,
      strict: Boolean
  ): Either[String, BuiltBlock] =
    // The one way into sealProposerBlock. An Amsterdam header carries the beacon slot (EIP-7843), which only the
    // attributes can supply, and SLOTNUM reads it while the block executes: without it nothing can be sealed.
    // engine_forkchoiceUpdated refuses such attributes before it gets here; this also covers a testing_buildBlockV1 /
    // testing_commitBlockV1 call that omits `slotNumber`, and anything added later.
    if amsterdamSlotMissing(attrs) then
      log.error(
        "Proposer build on block {} at Amsterdam timestamp {} refused: {}",
        parent.header.number,
        attrs.timestamp,
        EngineApiService.AmsterdamSlotNumberMissing
      )
      Left(EngineApiService.AmsterdamSlotNumberMissing)
    else if strict then
      sealProposerBlock(parent, attrs, transactions, extraData, gasLimit)(executeProposerBlock).left.map { err =>
        log.error("Proposer-mode execution failed: {}", err)
        err.describe
      }
    else Right(buildLeniently(parent, attrs, transactions, extraData, gasLimit))

  /** Attributes at an Amsterdam timestamp without the beacon slot the header must carry (EIP-7843). */
  private def amsterdamSlotMissing(attrs: PayloadAttributes): Boolean =
    blockchainConfig.isAmsterdamTimestamp(Timestamp(attrs.timestamp)) && attrs.slotNumber.isEmpty

  /** EIP-8141 "Replacement and Eviction", unpaid validation work (spec 033 T007 P6): a payload build that leaves out a
    * frame transaction because its frames did not approve payment (`FrameTxExecutor.execute` returned `Left`, which
    * block execution reports as `invalid frame transaction: ...`) tells the pool, which bounds the attempts and evicts
    * it. The build only tells; the pool decides, on its own actor. A pending-block build (RPC demand, its own header)
    * is not counted: anyone polling "pending" would otherwise spend the bound of another's transaction.
    */
  private def reportUnpaidFrame(
      failed: SignedTransaction,
      reason: String,
      parent: BlockHeader,
      purpose: EngineApiService.BuildPurpose
  ): Unit =
    (failed.tx, purpose) match
      case (_: com.chipprbots.ethereum.domain.FrameTransaction, EngineApiService.BuildPurpose.Payload)
          if reason.startsWith(EngineApiService.InvalidFrameTransaction) =>
        pendingTransactionsManager.foreach(
          _ ! com.chipprbots.ethereum.transactions.PendingTransactionsManager
            .FrameBuildUnpaid(failed.hash.value, parent.hash.value)
        )
      case _ => ()

  /** The other half of [[reportUnpaidFrame]]: the frame transactions a payload build holds paid for their inclusion, so
    * the pool counts only consecutive unpaid builds (EIP-8141 "Replacement and Eviction": "a bounded number of
    * consecutive block-building attempts"). Told after the build, which it does not change; a pending-block build is
    * not reported, for the reason [[reportUnpaidFrame]] gives.
    */
  private def reportPaidFrames(built: BuiltBlock, purpose: EngineApiService.BuildPurpose): Unit =
    purpose match
      case EngineApiService.BuildPurpose.Payload =>
        val paid = built.block.body.transactionList.collect {
          case stx if stx.tx.isInstanceOf[com.chipprbots.ethereum.domain.FrameTransaction] => stx.hash.value
        }
        if paid.nonEmpty then
          pendingTransactionsManager.foreach(
            _ ! com.chipprbots.ethereum.transactions.PendingTransactionsManager.FrameBuildPaid(paid.toSet)
          )
      case EngineApiService.BuildPurpose.Pending(_) => ()

  /** Re-executions a lenient build spends dropping failed transactions one by one before it falls back to keeping only
    * the transactions that ran before the failure. Each attempt re-executes the whole list, so this bounds the cost.
    *
    * One exception (B-891): when the failure that finds them spent is a frame transaction's (EIP-8141), the frame
    * transactions not yet run are left out, with their senders' later transactions, and every other one that still fits
    * is kept, once. Many pooled frame transactions can be valid at the head and invalid in the block built on it: an
    * earlier transaction of the block drains the sponsor they share, or a block did and the pool's revalidation at that
    * head has not applied yet. (Those whose deadline lies between the head's timestamp and the built block's never get
    * here: the selection leaves them out, B-904.) Keeping only what ran before the ninth of them dropped every later
    * transaction, the valid non-frame ones included: nine cheap frame transactions ranked first emptied the payload. A
    * frame transaction left out untried is reported to the pool as neither paid nor unpaid and stays in it, which
    * decides on it at the head; until the failing ones ranked before it leave the pool it misses each build. A ninth
    * failure that is thrown rather than returned (the bisection's arm) keeps what ran before it, as before.
    */
  private val LenientBuildRetries = 8

  /** How many of the pool transactions a build leaves out its log line names. */
  private val MaxDroppedInLog = 10

  /** Times a lenient build is made again because the view of its parent's state went stale under it (the unified state
    * layout). A view goes stale when the state on disk has moved on further than the log of moves reaches, so a fresh
    * one of the same parent is there only while that parent's state is still held; when it is not, the fresh view is
    * refused and the build ends with that.
    */
  private val StaleViewRebuilds = 3

  /** What one proposer read of its parent's state has left of [[StaleViewRebuilds]]: the pool's filter on that state
    * ([[executableAtParent]]) and the build ([[buildLeniently]]) each have their own, shared by all their attempts.
    */
  final private class FreshViews(
      val parent: BlockHeader,
      val what: String,
      val purpose: EngineApiService.BuildPurpose
  ):
    var left: Int = StaleViewRebuilds

  /** `read`, made again from the start when the view of the parent's state went stale under it (the unified layout), as
    * long as `views` has any left: a fresh view of the same parent is made by `read` itself. Then the
    * [[com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException]] is thrown, as every other fault of this
    * node's own state is: the parent's state is not held any more, and the caller answers that no payload was built.
    */
  private def onFreshViews[A](views: FreshViews)(read: => A): A =
    import com.chipprbots.ethereum.db.storage.pathstate.StaleStateViewException
    @scala.annotation.tailrec
    def again(): A =
      (try Right(read)
      catch case stale: StaleStateViewException => Left(stale)) match
        case Right(done)                        => done
        case Left(stale) if views.left > 0 =>
          views.left -= 1
          logPerBuild(
            views.purpose,
            "{} on block {}: the view of its parent's state went stale under the {} ({}); made again on a fresh one",
            views.purpose.logTag,
            views.parent.number,
            views.what,
            stale.getMessage
          )
          again()
        case Left(stale) => throw stale
    again()

  private def executeProposerBlock(
      block: Block
  ): Either[com.chipprbots.ethereum.ledger.BlockExecutionError, ProposerExecution] =
    blockExecution
      .executeForProposer(block)
      .map(r =>
        ProposerExecution(
          r.receipts,
          r.gasUsed,
          r.worldState.stateRootHash,
          r.executionRequests,
          r.blockAccessList,
          r.worldState.deployedCode
        )
      )

  /** [[executeProposerBlock]] for the node's pending block (B-624): on the scratch state of
    * [[com.chipprbots.ethereum.ledger.BlockExecution.executeForPending]], which writes nothing to the node store, and
    * with the world it left, which the `pending` tag's state readers read.
    */
  private def executePendingBlock(
      block: Block
  ): Either[com.chipprbots.ethereum.ledger.BlockExecutionError, ProposerExecution] =
    blockExecution
      .executeForPending(block)
      .map(r =>
        ProposerExecution(
          r.receipts,
          r.gasUsed,
          r.worldState.stateRootHash,
          r.executionRequests,
          r.blockAccessList,
          r.worldState.deployedCode,
          world = Some(r.worldState)
        )
      )

  /** The node's pending block on `parent` (B-624): go-ethereum's `Miner.getPending` → `generateWork` (miner/miner.go,
    * miner/worker.go), the block every reader of the `pending` tag sees when no consensus client is building one.
    *
    * The proposer path engine_forkchoiceUpdated builds a payload by — the pool's transactions selected as
    * [[selectMempoolTransactions]] selects them, the gas limit of [[enginePayloadGasLimit]], the header of
    * [[sealProposerBlock]] and the lenient handling of a failed transaction — but nothing of a payload is touched: no
    * payload id, no map of this service, its own record of raising transactions, no blobs bundle (no reader of the
    * pending block serves one), and the block is executed on scratch state ([[executePendingBlock]]), not on the node
    * store, so an RPC caller that asks for "pending" every two seconds writes no trie nodes.
    *
    * `attrs` are the pending block's (`EnginePendingSource.attributesOn`); they must name a slot from Amsterdam on, as
    * every proposer build's must.
    *
    * Where it differs from a payload, it follows go-ethereum's pending block:
    *   - extra data: `extraData`, the node's `mining.header-extra-data` (go-ethereum's `miner.ExtraData`, B-631);
    *   - no EIP-4788 call: go-ethereum passes `beaconRoot: nil` ([[executePendingBlock]], B-628);
    *   - before the merge, as go-ethereum's beacon engine asks it (`IsPostMerge(number, time)`, consensus/beacon
    *     `Prepare`), the block is ethash's: an ethash difficulty and the block reward paid to its coinbase (B-629);
    *   - logged as "Pending build", its per-build lines at DEBUG (B-631).
    *
    * @return
    *   the block, with its post-execution world in [[BuiltBlock.world]]; with none when not even the empty block could
    *   be executed (go-ethereum's `generateWork` then answers an error, and `getPending` no block). A fault of this
    *   node's own state is raised.
    */
  def buildPendingBlock(parent: Block, attrs: PayloadAttributes, extraData: ByteString): IO[BuiltBlock] =
    if amsterdamSlotMissing(attrs) then
      IO.raiseError(new IllegalArgumentException(EngineApiService.AmsterdamSlotNumberMissing))
    else
      val purpose = EngineApiService.BuildPurpose.Pending(
        proofOfWork = !blockchainConfig.isPostMerge(parent.header.number.value + 1, Timestamp(attrs.timestamp))
      )
      pendingPoolTransactions.flatMap { pool =>
        // block execution and the parent-state reads of the selection read the store: an EVM thread, which may block
        EvmThreads.blocking {
          val (transactions, _) =
            selectFromPool(pool, parent.header, Timestamp(attrs.timestamp), attrs.withdrawals, purpose)
          buildLeniently(
            parent,
            attrs,
            transactions,
            extraData,
            enginePayloadGasLimit(parent.header, attrs),
            purpose
          )
        }
      }

  /** `engine_forkchoiceUpdated`'s build: always a payload, and one that executes.
    *
    * A transaction the execution rejects (go-ethereum's `commitTransactions` default arm) is dropped, together with its
    * sender's later transactions (they cannot follow the nonce gap) and every later transaction whose gas limit no
    * longer fits what is left of the block; then the list is executed again. A failure that no transaction explains
    * (system call, deposit-log layout, missing state) yields the empty payload, as go-ethereum keeps its empty payload
    * when a full build fails.
    *
    * WHY. This used to keep EVERY transaction when execution failed and seal the block over the parent's state root
    * with no receipts: a payload that no client, this one included, can validate. hive `Blob Transactions On Block 1, *
    * (Cancun)` observed it as a 6-blob payload where an empty one was expected (the blob transaction could no longer
    * pay the blob base fee); on a live network it is a missed slot.
    *
    * Only when even the empty payload cannot be executed does it still fall back to that old shape — empty now — so
    * forkchoiceUpdated keeps answering with a payloadId.
    *
    * On the unified state layout a fault of this node's own state is neither of those: "missing state" there is a state
    * that is not held, and nothing can be built on it. It is thrown from here, past both fallbacks (a view that went
    * stale is first tried again on a fresh one), and the first build answers that no payload was built.
    */
  private def buildLeniently(
      parent: Block,
      attrs: PayloadAttributes,
      transactions: Seq[SignedTransaction],
      extraData: ByteString,
      gasLimit: GasAmount,
      // The node's pending block (B-624) is built with its own executor, on scratch state and with no EIP-4788 call,
      // and its own record of raising transactions, and is logged apart (B-631); every payload build takes the
      // default, as it did before the parameter existed.
      purpose: EngineApiService.BuildPurpose = EngineApiService.BuildPurpose.Payload
  ): BuiltBlock =
    import com.chipprbots.ethereum.ledger.BlockExecutionError.TxsExecutionError
    val executor: Block => Either[com.chipprbots.ethereum.ledger.BlockExecutionError, ProposerExecution] =
      purpose match
        case EngineApiService.BuildPurpose.Payload    => executeProposerBlock
        case EngineApiService.BuildPurpose.Pending(_) => executePendingBlock
    val raisingRecord: RaisingTransactions = purpose match
      case EngineApiService.BuildPurpose.Payload    => raisingTransactions
      case EngineApiService.BuildPurpose.Pending(_) => pendingRaisingTransactions
    val tag = purpose.logTag
    // One attempt, made again on a fresh view, with the list it had, when the view went stale under it (the unified
    // layout), as often as one build may ([[onFreshViews]]). Any other fault of this node's own state is thrown
    // through, past both fallbacks below: neither the empty payload nor a block sealed over its parent's state root
    // can be built on a state that is not held, and the caller answers that no payload was built.
    val views = new FreshViews(parent.header, "build", purpose)
    def attemptOn(txs: Seq[SignedTransaction]) =
      onFreshViews(views)(sealProposerBlock(parent, attrs, txs, extraData, gasLimit, purpose)(executor))
    // An exception no transaction is named in, from an attempt that is not a fault of this node's own state
    // ([[transactionAttributable]]): Left, for the bisection below to find the transaction that raised it.
    def attemptCatching(
        txs: Seq[SignedTransaction]
    ): Either[Throwable, Either[com.chipprbots.ethereum.ledger.BlockExecutionError, BuiltBlock]] =
      try Right(attemptOn(txs))
      catch case e: Throwable if transactionAttributable(e) => Left(e)
    // Whether the empty list raises such an exception: asked at most once per build.
    lazy val emptyRaises: Boolean = attemptCatching(Nil).isLeft
    // The first transaction whose prefix raises such an exception: the shortest prefix that raises it ends with it.
    // Execution is sequential and deterministic, so every longer prefix raises it too. None when the empty list
    // raises it as well: no transaction explains it. `txs` itself has just raised it twice.
    def raisingTransaction(txs: Seq[SignedTransaction]): Option[Int] =
      def raises(n: Int) = attemptCatching(txs.take(n)).isLeft
      if emptyRaises then None
      else
        var ok = 0 // a prefix that does not raise
        var raising = txs.size // one that does
        while raising - ok > 1 do
          val mid = (ok + raising) / 2
          if raises(mid) then raising = mid else ok = mid
        Some(raising - 1)
    // The transactions an earlier build on this parent found raising, and their senders' later ones, left out up front
    // so no rebuild pays the bisection for them again.
    val knownRaising = raisingRecord.on(parent.header.hash.value)
    val (start, skipped) =
      if knownRaising.isEmpty then (transactions, Nil)
      else
        val raisingFrom: Map[Option[Address], BigInt] = transactions
          .filter(stx => knownRaising(stx.hash.value))
          .groupMapReduce(stx => SignedTransaction.getSender(stx))(_.tx.nonce)(_ min _)
        transactions.partition(stx =>
          raisingFrom.get(SignedTransaction.getSender(stx)).forall(first => stx.tx.nonce < first)
        )
    if skipped.nonEmpty then
      logPerBuild(
        purpose,
        "{} on block {}: leaving out {} transaction(s) whose execution threw on an earlier build on it",
        tag,
        parent.header.number,
        skipped.size
      )
    @scala.annotation.tailrec
    def attempt(
        txs: Seq[SignedTransaction],
        retriesLeft: Int,
        known: Option[Either[Throwable, Either[com.chipprbots.ethereum.ledger.BlockExecutionError, BuiltBlock]]] = None
    ): BuiltBlock =
      known.getOrElse(attemptCatching(txs)) match
        case Left(thrown) if known.isEmpty =>
          // Made once more before anything is blamed: a throw that does not come again is no transaction's.
          attemptCatching(txs) match
            case Right(result) =>
              log.warn(
                "{} on block {}: an attempt threw ({}) and the same attempt made again did not",
                tag,
                parent.header.number,
                thrown.toString
              )
              attempt(txs, retriesLeft, Some(Right(result)))
            case again => attempt(txs, retriesLeft, Some(again))
        case Left(thrown) =>
          // One transaction's execution threw rather than failing (an unexpected exception from the VM or the
          // validator). It is left out like a transaction execution rejects, with its sender's later transactions,
          // instead of failing the whole build.
          raisingTransaction(txs) match
            case None => throw thrown
            case Some(failedAt) =>
              val failed = txs(failedAt)
              raisingRecord.add(parent.header.hash.value, failed.hash.value)
              val remaining =
                if retriesLeft > 0 then
                  val sender = SignedTransaction.getSender(failed)
                  val (ran, rest) = txs.splitAt(failedAt)
                  ran ++ rest.drop(1).filterNot(stx => SignedTransaction.getSender(stx) == sender)
                else txs.take(failedAt)
              log.warn(
                "{} on block {}: leaving out transaction {}, whose execution threw ({}); {} of {} " +
                  "transaction(s) remain",
                tag,
                parent.header.number,
                failed.hash.toHex,
                thrown.toString,
                remaining.size,
                txs.size
              )
              attempt(remaining, retriesLeft - 1)
        case Right(Right(built)) => built
        case Right(Left(TxsExecutionError(failed, before, reason))) =>
          reportUnpaidFrame(failed, reason, parent.header, purpose)
          val failedAt = txs.indexWhere(_.hash == failed.hash)
          // The retries are spent on a frame transaction: the frame transactions after it go untried, the rest stay
          // ([[LenientBuildRetries]], B-891). Once: a failure after that keeps what ran before it.
          val framesUntried = retriesLeft == 0 && failed.tx.isInstanceOf[FrameTransaction]
          // their senders: a later transaction of one of them cannot follow the nonce it leaves unused
          val untriedSenders: Set[Option[Address]] =
            if framesUntried && failedAt >= 0 then
              txs.drop(failedAt + 1).filter(_.tx.isInstanceOf[FrameTransaction]).map(SignedTransaction.getSender).toSet
            else Set.empty
          val remaining =
            if failedAt < 0 then Nil
            else if retriesLeft > 0 || framesUntried then
              val sender = SignedTransaction.getSender(failed)
              val (ran, rest) = txs.splitAt(failedAt)
              ran ++ rest.drop(1).filterNot { stx =>
                // The block's gas counters only grow, so a transaction that does not fit what was left
                // BEFORE the failed transaction can never fit later on either. "Fit" is block validation's
                // own rule: one counter before Amsterdam, EIP-8037's two dimensions from it, and a frame
                // transaction's own reservations in each (EIP-8141 "Block-level gas accounting").
                untriedSenders(SignedTransaction.getSender(stx)) ||
                SignedTransaction.getSender(stx) == sender ||
                StdSignedTransactionValidator
                  .blockGasCapacityErrorFor(
                    stx.tx,
                    gasLimit.value,
                    Timestamp(attrs.timestamp),
                    before.acumGas,
                    before.acumExecutionGas,
                    before.acumStateGas
                  )
                  .isDefined
              }
            else txs.take(failedAt)
          if framesUntried then
            val untried = txs.drop(failedAt + 1).count(_.tx.isInstanceOf[FrameTransaction])
            val said = "{} on block {}: {} transaction(s) failed, the last a frame transaction; leaving the {} " +
              "frame transaction(s) after it out of this build untried"
            purpose match
              case EngineApiService.BuildPurpose.Payload =>
                log.warn(said, tag, parent.header.number, LenientBuildRetries + 1, untried)
              // a poller may ask every 2 s
              case EngineApiService.BuildPurpose.Pending(_) =>
                logPerBuild(purpose, said, tag, parent.header.number, LenientBuildRetries + 1, untried)
          logPerBuild(
            purpose,
            "{} on block {}: leaving out transaction {} ({}); {} of {} transaction(s) remain",
            tag,
            parent.header.number,
            failed.hash.toHex,
            reason,
            remaining.size,
            txs.size
          )
          attempt(remaining, retriesLeft - 1)
        case Right(Left(other)) if txs.nonEmpty =>
          log.warn(
            "{} on block {}: execution failed for a reason no transaction explains ({}); building the empty block " +
              "instead",
            tag,
            parent.header.number,
            other.describe
          )
          attempt(Nil, retriesLeft)
        case Right(Left(other)) =>
          purpose match
            case EngineApiService.BuildPurpose.Payload =>
              log.error(
                "{} on block {}: even the empty payload failed to execute ({}); sealing it over the parent's " +
                  "state root",
                tag,
                parent.header.number,
                other.describe
              )
            case EngineApiService.BuildPurpose.Pending(_) =>
              // no world is carried out of the seal below, and the pending source serves no block (go-ethereum's
              // `getPending` answers nil when `generateWork` fails); at WARN, as a poller may ask every 2 s
              log.warn(
                "{} on block {}: even the empty block failed to execute ({}); no pending block",
                tag,
                parent.header.number,
                other.describe
              )
          // Nothing executed, so no block access list either: an Amsterdam payload sealed here is one
          // engine_getPayloadV6 refuses to serve (EngineApiController.blockAccessListServeError), rather than hand
          // the CL a block sealed over its parent's state root.
          sealProposerBlock(parent, attrs, Nil, extraData, gasLimit, purpose)(_ =>
            Right(ProposerExecution(Nil, BigInt(0), parent.header.stateRoot.value, Nil, None))
          ).fold(err => throw new IllegalStateException(s"sealing without execution failed: $err"), identity)
    val built = attempt(start, LenientBuildRetries)
    reportPaidFrames(built, purpose)
    built

  /** The transactions a lenient build found raising an exception, by the parent block they were built on: only the
    * latest parent's are kept, which is the one every rebuild of a payload builds on.
    */
  private val raisingTransactions = new RaisingTransactions

  /** [[raisingTransactions]] for the node's pending block (B-624): a set of its own, so that a pending build, which
    * runs on RPC demand with its own header (timestamp, fee recipient, zero randao), never adds to or replaces what a
    * payload build leaves out up front: engine_getPayload's contents do not depend on whether anyone read "pending".
    */
  private val pendingRaisingTransactions = new RaisingTransactions

  final private class RaisingTransactions:
    private val held =
      new java.util.concurrent.atomic.AtomicReference[(ByteString, Set[ByteString])]((ByteString.empty, Set.empty))

    def on(parent: ByteString): Set[ByteString] =
      val (heldParent, hashes) = held.get()
      if heldParent == parent then hashes else Set.empty

    def add(parent: ByteString, tx: ByteString): Unit =
      held.updateAndGet { case (heldParent, hashes) =>
        if heldParent == parent then (parent, hashes + tx) else (parent, Set(tx))
      }

  /** Whether an exception thrown by a proposer build attempt may be put down to one of its transactions: a non-fatal
    * one none of whose causes is a fault of this node's own storage or state. Such a fault is thrown through, and the
    * build fails loudly: no transaction is blamed for it, even one only that transaction's reads reach (a corrupt
    * node).
    *
    * A fault is any throwable in the cause chain that is a [[com.chipprbots.ethereum.db.storage.pathstate.StateFault]],
    * an [[com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException]], an exception of
    * [[com.chipprbots.ethereum.db.dataSource.RocksDbDataSource]] or an `org.rocksdb.RocksDBException`, is a class of
    * the `db` package, or was raised in it: a frame of the `db` package between where it was thrown and this service.
    * Block import is not changed: it never comes through here.
    */
  private[engine] def transactionAttributable(e: Throwable): Boolean =
    NonFatal(e) && !EngineApiService.causeChain(e).exists(EngineApiService.isStorageFault)

  /** What block execution hands the proposer's header derivation. */
  final private case class ProposerExecution(
      receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
      gasUsed: BigInt,
      stateRoot: ByteString,
      executionRequests: Seq[ByteString],
      // EIP-7928: the access list execution built (`BlockResult.blockAccessList`), Some exactly for an Amsterdam block.
      blockAccessList: Option[BlockAccessList],
      // The code the build deployed, by its hash: a build writes none (B-230).
      deployedCode: Map[ByteString, ByteString] = Map.empty,
      // The world execution left: set by the pending block's executor alone ([[executePendingBlock]], B-624), and
      // carried into [[BuiltBlock.world]]. Never read by the header derivation.
      world: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy] = None
  )

  /** Derive the proposer's header for exactly `transactions`, in order, executing the skeleton block with `execute`.
    * The single place every proposer-built header field comes from.
    *
    * `purpose` changes the header for the node's pending block before the merge alone (B-629,
    * [[EngineApiService.BuildPurpose.Pending]] with `proofOfWork`): go-ethereum's beacon engine hands such a block to
    * ethash (`Prepare`: `header.Difficulty = ethash.CalcDifficulty`), so it has the difficulty block import validates a
    * proof-of-work header with, and the base fee only from London on, as the proof-of-work block generator gives it.
    * Its execution then pays the block reward (`payBlockReward` pays a header with a difficulty), go-ethereum's ethash
    * `Finalize`. Every payload, and every pending block after the merge, has the header it always had.
    */
  private def sealProposerBlock(
      parent: Block,
      attrs: PayloadAttributes,
      transactions: Seq[SignedTransaction],
      extraData: ByteString,
      gasLimit: GasAmount,
      purpose: EngineApiService.BuildPurpose = EngineApiService.BuildPurpose.Payload
  )(
      execute: Block => Either[com.chipprbots.ethereum.ledger.BlockExecutionError, ProposerExecution]
  ): Either[com.chipprbots.ethereum.ledger.BlockExecutionError, BuiltBlock] =
    // EIP-1559 base fee for the block we are about to propose.
    //
    // Delegates to the canonical calculator rather than carrying an inline copy. The copy
    // that used to live here had a `parent.number == 0 => parentBaseFee` special case that
    // neither BaseFeeCalculator nor go-ethereum's consensus/misc/eip1559.CalcBaseFee has. On
    // a chain whose genesis is already London (Sepolia, and every hive sim that sets
    // HIVE_FORK_LONDON=0) that made us propose block 1 with the genesis base fee instead of
    // the 1/8 decrease an empty genesis earns: 1,000,000,000 where the rule gives 875,000,000.
    // Every other client computes the latter, so our block 1 was unacceptable to them —
    // invisible only because no validation path recomputed it.
    //
    // The London-activation exemption the copy was reaching for is already in calcBaseFee,
    // keyed correctly on the fee market's activation (isFeeMarketActive: London on ETH) rather than on the parent
    // being genesis. The copy
    // also floored the decrease at 0 instead of blockchainConfig.baseFeeFloor.
    val baseFee: BigInt = BaseFeeCalculator.calcBaseFee(parent.header, blockchainConfig)
    val emptyWithdrawalsRoot = ByteString(
      kec256(
        com.chipprbots.ethereum.rlp
          .encode(com.chipprbots.ethereum.rlp.RLPValue(Array.empty[Byte]))
      )
    )
    val emptyTrieRoot = ByteString(
      kec256(
        com.chipprbots.ethereum.rlp
          .encode(com.chipprbots.ethereum.rlp.RLPValue(Array.empty[Byte]))
      )
    )

    // Determine which fork is active at the proposed block's timestamp so we emit
    // the correct HeaderExtraFields variant and header fields.
    val attrTs = Timestamp(attrs.timestamp)
    val isShanghai = blockchainConfig.isShanghaiTimestamp(attrTs)
    val isCancun = blockchainConfig.isCancunTimestamp(attrTs)
    val isPrague = blockchainConfig.isPragueTimestamp(attrTs)
    val isAmsterdam = blockchainConfig.isAmsterdamTimestamp(attrTs)
    // EIP-7843: the beacon slot an Amsterdam header carries, from the attributes (go-ethereum `prepareWork`:
    // `header.SlotNumber = genParams.slotNum`). It goes into the skeleton header BEFORE execution, because SLOTNUM reads
    // the executing header's slot: sealed in afterwards, the proposer's state root would disagree with every validator's.
    // Read only on the Amsterdam branch below; buildBlockOnParent refuses Amsterdam attributes without one, so the throw
    // is unreachable.
    lazy val amsterdamSlot: BigInt =
      attrs.slotNumber.getOrElse(throw new IllegalStateException(EngineApiService.AmsterdamSlotNumberMissing))
    val withdrawals: Seq[com.chipprbots.ethereum.domain.Withdrawal] =
      attrs.withdrawals.getOrElse(Nil)

    // Compute withdrawalsRoot from attrs (Shanghai+ payload attributes).
    val computedWithdrawalsRoot =
      if withdrawals.nonEmpty then computeWithdrawalsRoot(withdrawals)
      else emptyWithdrawalsRoot

    // EIP-4844 / EIP-7691 / EIP-7892 / EIP-7918 excessBlobGas from parent.
    val parentExcessBlobGas = parent.header.excessBlobGas.getOrElse(BigInt(0))
    val parentBlobGasUsed = parent.header.blobGasUsed.getOrElse(BigInt(0))
    val parentBlobBaseFee = parent.header.baseFee.getOrElse(BigInt(0))
    val childExcessBlobGas = BlobGasUtils.expectedExcessBlobGas(
      parentExcessBlobGas,
      parentBlobGasUsed,
      parentBlobBaseFee,
      attrTs,
      blockchainConfig
    )

    val parentBeaconBlockRoot =
      attrs.parentBeaconBlockRoot.getOrElse(ByteString(new Array[Byte](32)))

    // The node's pending block before the merge (B-629): ethash's header. False for every payload.
    val proofOfWork = purpose match
      case EngineApiService.BuildPurpose.Pending(beforeTheMerge) => beforeTheMerge
      case EngineApiService.BuildPurpose.Payload                 => false
    val blockNumber = parent.header.number + 1

    // Placeholder extraFields — stateRoot / requestsHash / blobGasUsed / blockAccessListHash are filled in
    // AFTER executing the block (we can't know them yet). The slot is not a placeholder: see `amsterdamSlot`.
    val initialExtraFields =
      if isAmsterdam then
        HefPostAmsterdam(
          baseFee,
          computedWithdrawalsRoot,
          BigInt(0),
          childExcessBlobGas,
          parentBeaconBlockRoot,
          requestsHash = ByteString.empty,
          blockAccessListHash = ByteString.empty,
          slotNumber = amsterdamSlot
        )
      else if isPrague then
        HefPostPrague(
          baseFee,
          computedWithdrawalsRoot,
          BigInt(0),
          childExcessBlobGas,
          parentBeaconBlockRoot,
          ByteString.empty
        )
      else if isCancun then
        HefPostCancun(
          baseFee,
          computedWithdrawalsRoot,
          BigInt(0),
          childExcessBlobGas,
          parentBeaconBlockRoot
        )
      else if isShanghai then HefPostShanghai(baseFee, computedWithdrawalsRoot)
      else if proofOfWork && !blockchainConfig.isFeeMarketActive(blockNumber.value, attrTs) then
        // the pending block before the merge and before the fee market (London on ETH, Wasp on ETC): no base fee, the
        // header the proof-of-work block generator gives (BlockGeneratorSkeleton.baseFeeFields)
        HefEmpty
      else
        // Paris (post-merge, pre-Shanghai): HefPostOlympia holds only baseFee.
        // Using HefPostShanghai here breaks the blockHash round-trip: getPayloadV1
        // returns a payload with no withdrawals field, and newPayloadV1 reconstructs
        // the header as HefPostOlympia — different RLP, different hash, so every
        // Paris payload we build fails its own newPayload round-trip.
        HefPostOlympia(baseFee)

    // Build post-merge header with skeleton (difficulty=0 so payBlockReward skips PoW rewards). The pending block
    // before the merge has ethash's difficulty, by the calculator block import validates it with, and is paid the
    // block reward.
    val difficulty =
      if proofOfWork then
        com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
          .calculateDifficulty(blockNumber.value, attrTs, parent.header)
      else Difficulty.Zero
    val header = BlockHeader(
      parentHash = parent.header.hash,
      ommersHash = BlockHash(
        ByteString(
          kec256(com.chipprbots.ethereum.rlp.encode(com.chipprbots.ethereum.rlp.RLPList()))
        )
      ),
      beneficiary = attrs.suggestedFeeRecipient.bytes,
      stateRoot = TrieRoot.Empty,
      transactionsRoot = TrieRoot(emptyTrieRoot),
      receiptsRoot = TrieRoot(emptyTrieRoot),
      logsBloom = BloomFilter.Empty,
      difficulty = difficulty,
      number = blockNumber,
      gasLimit = gasLimit,
      gasUsed = GasAmount.Zero,
      unixTimestamp = Timestamp(attrs.timestamp),
      extraData = extraData,
      mixHash = BlockHash(attrs.prevRandao),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = initialExtraFields
    )
    val body = BlockBody(transactions.toList, Nil, withdrawals = attrs.withdrawals)
    val skeletonBlock = Block(header, body)

    // Route EVERY post-merge proposer build through executeForProposer (which
    // goes through BlockExecution.executeBlock — txs, payBlockReward, withdrawals
    // via processWithdrawals, Prague system calls, then persistState).
    // The previous `if (isPrague) …  else BlockPreparator.prepareBlock` branch
    // was broken for Shanghai/Cancun: BlockPreparator.prepareBlock does NOT call
    // processWithdrawals, so the proposer-built header contained a stateRoot that
    // did not reflect the withdrawals — every withdrawals hive test came back with
    // "Block has invalid state root hash" on its own payload round-trip.
    // executeBlock early-returns cleanly on pre-Prague (processPragueSystemCalls
    // is a no-op outside Prague), so there's nothing to lose by using it always.
    import com.chipprbots.ethereum.consensus.validators.std.MptListValidator.intByteArraySerializable
    import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
    import com.chipprbots.ethereum.domain.Receipt
    execute(skeletonBlock).map { executed =>
      val ProposerExecution(
        receipts,
        gasUsedTotal,
        finalStateRoot,
        executionRequests,
        blockAccessList,
        deployedCode,
        world
      ) = executed

      val receiptsLogs =
        BloomFilter.Empty.toArray +: receipts.map(_.logsBloomFilter.toArray)
      val bloomFilter = ByteString(com.chipprbots.ethereum.utils.ByteUtils.or(receiptsLogs*))
      def buildMpt[T](
          items: Seq[T],
          ser: com.chipprbots.ethereum.mpt.ByteArraySerializable[T]
      ): ByteString =
        val storage = new com.chipprbots.ethereum.db.storage.SerializingMptStorage(
          new com.chipprbots.ethereum.db.storage.ArchiveNodeStorage(
            new com.chipprbots.ethereum.db.storage.NodeStorage(
              com.chipprbots.ethereum.db.dataSource.EphemDataSource()
            )
          )
        )
        val trie = items.zipWithIndex.foldLeft(
          MerklePatriciaTrie[Int, T](storage)(using intByteArraySerializable, ser)
        ) { case (t, (item, idx)) =>
          t.put(idx, item)
        }
        ByteString(trie.getRootHash)

      // Blob-gas accounting: sum GAS_PER_BLOB * blob_count across blob txs.
      val blobGasUsed: BigInt = skeletonBlock.body.transactionList.map { stx =>
        BigInt(Transaction.blobVersionedHashes(stx.tx).size) * BlobGasUtils.GAS_PER_BLOB
      }.sum

      // Finalize extraFields with execution-derived values.
      val finalExtraFields = initialExtraFields match
        case HefPostAmsterdam(_, _, _, _, _, _, _, slot) =>
          // EIP-7685: the requests include EIP-8282's builder deposits (0x03) and exits (0x04) and, from Bogotá,
          // EIP-8483's validator (0x05) and builder (0x06) PQ registrations, which the shared executeBlock collects
          // from the system calls (BlockExecution.systemCallTargets).
          // EIP-7928: keccak256(rlp(list)) of the list execution built (go-ethereum AssembleBlock:
          // `header.BlockAccessListHash = bal.Hash()`), the same bytes engine_getPayloadV6 serves. Only the last-resort
          // seal, which executes nothing, has no list; its payload is then one getPayloadV6 refuses to serve.
          HefPostAmsterdam(
            baseFee,
            computedWithdrawalsRoot,
            blobGasUsed,
            childExcessBlobGas,
            parentBeaconBlockRoot,
            computeRequestsHash(executionRequests),
            blockAccessList.fold(BlockAccessList.EmptyHash)(_.hash),
            slot
          )
        case _: HefPostPrague =>
          HefPostPrague(
            baseFee,
            computedWithdrawalsRoot,
            blobGasUsed,
            childExcessBlobGas,
            parentBeaconBlockRoot,
            computeRequestsHash(executionRequests)
          )
        case _: HefPostCancun =>
          HefPostCancun(
            baseFee,
            computedWithdrawalsRoot,
            blobGasUsed,
            childExcessBlobGas,
            parentBeaconBlockRoot
          )
        case other => other

      val updatedHeader = header.copy(
        stateRoot = TrieRoot(finalStateRoot),
        receiptsRoot = TrieRoot(buildMpt(receipts, Receipt.byteArraySerializable)),
        transactionsRoot = TrieRoot(
          buildMpt(skeletonBlock.body.transactionList, SignedTransaction.byteArraySerializable)
        ),
        logsBloom = BloomFilter(bloomFilter),
        gasUsed = GasAmount(gasUsedTotal),
        extraFields = finalExtraFields
      )
      BuiltBlock(
        skeletonBlock.copy(header = updatedHeader),
        receipts,
        executionRequests,
        blockAccessList,
        deployedCode,
        world
      )
    }

  /** Writes the code a build deployed to the code store, in a write of its own: for a replay that keeps the build's own
    * writes as the block's state and stores the block after it (B-230).
    */
  def writeBuiltCode(built: BuiltBlock): Unit =
    blockExecution.writeDeployedCode(built.deployedCode)

  /** The write of the code a build deployed, not committed: `testing_commitBlockV1` on the hash store, which keeps the
    * build's own writes as the block's state, writes it in the one batch that stores the block (B-466). None when the
    * build deployed none.
    */
  def builtCodeWrite(built: BuiltBlock): Option[com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate] =
    blockExecution.deployedCodeWrite(built.deployedCode)

  /** The payload currently held for `payloadId`, exactly as stored — nothing is rebuilt. engine_getPayload answers with
    * [[resolvePayload]]; the controller reads this first only to check the method version against the payload's fork.
    */
  def getPayload(payloadId: ByteString): IO[Either[String, Block]] = IO {
    // Do NOT remove: the engine-api spec allows the CL to call getPayload multiple times for
    // the same id (e.g. first getPayloadV1 then getPayloadV2 for the same payload, as the
    // hive engine-withdrawals "Withdrawals Fork on Block N" tests do). Removing on the first
    // read makes any follow-up call fail with "Payload not available".
    //
    // TTL eviction: if the entry is older than PayloadTtlNs we treat it as gone, together with
    // everything served with it (removePayloadEntry).
    Option(pendingPayloads.get(payloadId)) match
      case Some(block) =>
        val age = Option(pendingPayloadTimestamps.get(payloadId)).map(System.nanoTime() - _).getOrElse(0L)
        if age > PayloadTtlNs then
          removePayloadEntry(payloadId)
          Left("Payload not available")
        else Right(block)
      case None => Left("Payload not available")
  }

  /** engine_getPayloadV1..V5 — the payload for `payloadId`, brought up to date with the pool ONCE, then served
    * unchanged to every later call.
    *
    * execution-apis paris.md engine_getPayloadV1: "MUST return the most recent version of the payload that is available
    * in the corresponding build process at the time of receiving the call"; "Payload building" point 3: the default
    * strategy keeps the transaction set up to date with the local mempool until getPayload. The build ran once, inside
    * forkchoiceUpdated, so a transaction that reached the pool in between was left out: hive `Blob Transaction
    * Ordering, Multiple Clients (Cancun)` saw 5 blobs where client B's gossiped 1-blob transaction made 6.
    *
    * So the first call rebuilds on the same parent and attributes when — and only when — the pool's pending set differs
    * from the one the current version was built from; an unchanged pool serves the stored payload itself. After that
    * the payload is frozen: go-ethereum stops its build process on the first getPayload (`Payload.Resolve`), and hive's
    * withdrawals tests fetch one id with V1 and then V2 and expect the same payload. A build process older than
    * SECONDS_PER_SLOT is not improved (go-ethereum's 12 s end timer).
    *
    * The rebuild is bounded by `getPayloadRebuildBudget`: the CL waits 1 s for engine_getPayload (execution-apis
    * common.md), and a build can take seconds (buildBlobsBundle: 6 Osaka blobs ≈ 4.3 s). Past the budget the stored
    * payload is served and the rebuild's result is discarded. The rebuild goes through the same buildBlockOnParent as
    * forkchoiceUpdated's build; like every proposer build it persists its trie nodes
    * (BlockExecution.executeForProposer).
    *
    * What is frozen is the whole answer ([[ServedPayload]]): the block with its receipts (`blockValue`), EIP-7685
    * execution requests, blobs bundle and, for an Amsterdam payload, EIP-7928 block access list. The requests matter
    * most — the header's requestsHash commits to them, so a CL that fetched the payload again and got another list
    * would propose a block no client validates; they used to be read once and removed, and every later
    * engine_getPayloadV4/V5 answered `executionRequests: []`.
    *
    * Concurrent calls for one id share the first call's answer.
    */
  def resolvePayload(payloadId: ByteString): IO[Either[String, ServedPayload]] =
    IO.deferred[Either[String, ServedPayload]].flatMap { mine =>
      IO(Option(servedPayloads.putIfAbsent(payloadId, mine))).flatMap {
        case Some(first) => first.get
        case None        =>
          // Uncancelable once owned: every later call for this id waits on `mine`, so it must always be completed.
          // Bounded all the same — the rebuild runs under getPayloadRebuildBudget.
          IO.uncancelable { _ =>
            refreshPayload(payloadId)
              .handleErrorWith { e =>
                IO(
                  log.warn(
                    "[ENGINE-API] payload {}: bringing it up to date failed ({}); serving it as built",
                    hexOf(payloadId),
                    e.getMessage
                  )
                ) *> storedPayload(payloadId)
              }
              .flatTap(mine.complete)
          }
      }
    }

  /** The payload held for `payloadId` now, with everything served alongside it. */
  private def storedPayload(payloadId: ByteString): IO[Either[String, ServedPayload]] =
    getPayload(payloadId).map(_.map { block =>
      ServedPayload(
        block,
        getPayloadReceipts(payloadId),
        getPayloadExecutionRequests(payloadId),
        getPayloadBlobsBundle(payloadId),
        Option(pendingPayloadAccessLists.get(payloadId))
      )
    })

  private def refreshPayload(payloadId: ByteString): IO[Either[String, ServedPayload]] =
    Option(payloadBuildProcesses.get(payloadId)) match
      case Some(process) if System.nanoTime() - process.startedAtNanos <= PayloadBuildLifetimeNs =>
        val rebuild: IO[Option[(EnginePayload, Set[ByteString])]] =
          pendingPoolTransactions.flatMap { pool =>
            val poolTxs = poolTxHashes(pool)
            if poolTxs == process.poolTxs then IO.pure(None)
            else
              EvmThreads
                .blocking(Some(buildEnginePayload(process.parent, process.attrs, pool) -> poolTxs))
                .onError { case e =>
                  IO(log.warn("[ENGINE-API] payload {}: rebuild failed: {}", hexOf(payloadId), e.getMessage))
                }
          }
        // The rebuild runs in its own fiber so the budget can abandon it: a started build is not interruptible, and
        // waiting on it through a timeout would wait for it to finish anyway.
        rebuild.start
          .flatMap(
            _.joinWithNever.timeoutTo(
              getPayloadRebuildBudget,
              IO(
                log.warn(
                  "[ENGINE-API] payload {}: rebuild did not finish within {}; serving the payload as built",
                  hexOf(payloadId),
                  getPayloadRebuildBudget
                )
              ).as(None)
            )
          )
          .flatMap {
            case Some((payload, poolTxs)) =>
              IO {
                // Not if eviction dropped the entry meanwhile: that would re-create it without a timestamp.
                if pendingPayloadTimestamps.containsKey(payloadId) then
                  storeEnginePayload(payloadId, payload)
                  // what the build blamed is leaving the pool, and does not make the pool differ (B-903 review N3)
                  payloadBuildProcesses.put(payloadId, process.copy(poolTxs = poolTxs -- payload.leftOut))
                log.info(
                  "Rebuilt payload {} for block {} with the pool as it is now: {} transaction(s)",
                  hexOf(payloadId),
                  payload.built.block.header.number,
                  payload.built.block.body.transactionList.size
                )
                Right(
                  ServedPayload(
                    payload.built.block,
                    payload.built.receipts,
                    payload.built.executionRequests,
                    payload.blobsBundle,
                    payload.built.blockAccessList.map(_.toBytes)
                  )
                )
              }
            case None => storedPayload(payloadId)
          }
      case _ => storedPayload(payloadId)

  /** Return the EIP-7685 executionRequests (typed byte strings, type-prefixed) associated with a payload we built. Only
    * non-empty for Prague+ blocks. Served in the engine_getPayloadV4/V5 envelope alongside the executionPayload.
    *
    * `get` (not `remove`), like the receipts and the blobs bundle: they live as long as the payload and go with it
    * (removePayloadEntry). Removing them on the first read made every later V4/V5 call for the id answer `[]`.
    */
  def getPayloadExecutionRequests(payloadId: ByteString): Seq[ByteString] =
    Option(pendingPayloadRequests.get(payloadId)).getOrElse(Nil)

  /** Receipts produced while building this payload. Used by engine_getPayloadV2+ to compute the `blockValue` envelope
    * field. `get` (not `remove`) because the CL may call getPayloadV1 and then getPayloadV2 for the same id (hive
    * withdrawals tests rely on this).
    */
  def getPayloadReceipts(payloadId: ByteString): Seq[com.chipprbots.ethereum.domain.Receipt] =
    Option(pendingPayloadReceipts.get(payloadId)).getOrElse(Nil)

  /** EIP-4844 sidecars for the blob txs included in this payload, for engine_getPayloadV3's blobsBundle envelope. Empty
    * when the payload has no blob txs.
    */
  def getPayloadBlobsBundle(payloadId: ByteString): BlobsBundleData =
    Option(pendingPayloadBlobsBundle.get(payloadId)).getOrElse(BlobsBundleData(Nil, Nil, Nil, Nil))

  /** Parse the network-form sidecar the pool captured for each blob tx, and return the concatenated sidecars for every
    * blob tx actually included in the built payload, in payload order. Both wrappers are read
    * ([[com.chipprbots.ethereum.transactions.BlobSidecar.fromNetworkForm]]): EIP-4844's `[tx, blobs, commitments,
    * proofs]` (version 0) and EIP-7594's `[tx, 1, blobs, commitments, cell_proofs]` (version 1), which a peer delivers
    * and eth_sendRawTransaction admits from Osaka. Every blob of an included tx is in the bundle, so its blobs and
    * commitments always match the payload's versioned hashes.
    *
    * `proofs` (BlobsBundleV1, engine_getPayloadV3/V4) are per-blob proofs: a version-0 sidecar's own; for a version-1
    * sidecar, whose proofs are cell proofs, they are computed (c-kzg `computeBlobKzgProof`) when the payload is
    * pre-Osaka, the only payloads a V1 reader is served. Cell proofs never go into `proofs`.
    *
    * @param withCellProofs
    *   also give the EIP-7594 cell proofs (`cellProofsPerBlob`), which only a BlobsBundleV2 reader needs:
    *   engine_getPayloadV5 (Osaka onwards) and the testing_* namespace. A version-1 sidecar's are its own, as they are
    *   held (B-910). Every version-1 sidecar a build reads was verified against its commitments on the way in:
    *   - the pool's admission, local and peer: `TxAdmission.blobRejection`, whose `osakaSidecarRejection` requires
    *     version 1 and runs `KzgCellProofs.verifyCellProofs`. Before Osaka `legacySidecarRejection` refuses a version-1
    *     sidecar, so none is pooled there. A peer's re-delivery of a pooled tx skips the check only for the very bytes
    *     the pool holds (`PendingTransactionsManager.alreadyVerified`).
    *   - the testing_* namespace's: `TxAdmission.sidecarRejection`.
    *
    * go-ethereum @ 94a7e8fa serves them the same way: its blob pool hands the miner only sidecars of the fork's version
    * (core/txpool/blobpool/blobpool.go `Pending`, `filter.BlobVersion`), and `BlockToExecutableData` copies each
    * sidecar's `Proofs` into the bundle as they are (beacon/engine/types.go). A version-0 sidecar, held from before
    * Osaka, has its cell proofs computed, one c-kzg `computeCellsAndKzgProofs` per blob ([[computeCellProofs]]): about
    * 340 ms a blob on a 4-core 2.1 GHz Xeon. That was every blob's cost until B-910, ~7.3 s for BPO2's 21.
    * @param sidecarless
    *   a blob tx with no entry in `blobTxRawBytes` brings no blobs (the `testing_*` namespace, for a blob tx handed in
    *   its canonical form); otherwise it is a [[BlobsBundleFault]].
    * @throws BlobsBundleFault
    *   for a blob tx whose sidecar is missing, in another type's network form or undecodable, or whose proofs or cell
    *   proofs cannot be computed ([[blobsBundlePart]]). The engine payload build never meets one here: it takes each
    *   transaction's part before it builds and leaves out a transaction whose part faults (B-903).
    */
  private[engine] def buildBlobsBundle(
      txs: Seq[SignedTransaction],
      blobTxRawBytes: Map[ByteString, ByteString],
      withCellProofs: Boolean,
      sidecarless: Boolean = false
  ): BlobsBundleData =
    joinBlobsBundles(txs.map(blobsBundlePart(_, blobTxRawBytes, withCellProofs, sidecarless)))

  /** The bundles of consecutive transactions as one, in their order. */
  private def joinBlobsBundles(parts: Seq[BlobsBundleData]): BlobsBundleData =
    BlobsBundleData(
      parts.flatMap(_.blobs),
      parts.flatMap(_.commitments),
      parts.flatMap(_.proofs),
      parts.flatMap(_.cellProofsPerBlob)
    )

  private val NoBlobs = BlobsBundleData(Nil, Nil, Nil, Nil)

  /** c-kzg `computeCellsAndKzgProofs`: the EIP-7594 cell proofs of `blob`, CELLS_PER_EXT_BLOB of them. A seam for the
    * specs, which count it.
    */
  private[engine] def computeCellProofs(blob: ByteString): Seq[ByteString] =
    com.chipprbots.ethereum.crypto.KzgCellProofs.computeCellsAndKzgProofs(blob.toArray)._2.toSeq.map(ByteString(_))

  /** c-kzg `computeBlobKzgProof`: the EIP-4844 proof of `blob` against `commitment`. A seam for the specs. */
  private[engine] def computeBlobProof(blob: ByteString, commitment: ByteString): ByteString =
    ByteString(ethereum.ckzg4844.CKZG4844JNI.computeBlobKzgProof(blob.toArray, commitment.toArray))

  /** One transaction's share of a payload's blobs bundle ([[buildBlobsBundle]]): empty unless the payload's versioned
    * hashes name its blobs, as for type 3 and a type-6 frame tx with blob versioned hashes (EIP-8141 "Blob handling").
    * Its sidecar must be in the network form of its own type. It depends on nothing but the sidecar the map holds for
    * it and `withCellProofs`, so a build can take it before the block is executed.
    *
    * @throws BlobsBundleFault
    *   when the part cannot be given. Its [[BlobsBundleFault.culprit]] is `stx` unless c-kzg could not run at all
    *   (B-903).
    */
  private[engine] def blobsBundlePart(
      stx: SignedTransaction,
      blobTxRawBytes: Map[ByteString, ByteString],
      withCellProofs: Boolean,
      sidecarless: Boolean = false
  ): BlobsBundleData =
    import com.chipprbots.ethereum.crypto.KzgCellProofs
    import com.chipprbots.ethereum.transactions.BlobSidecar
    val carried: Option[Byte] = stx.tx match
      case _: com.chipprbots.ethereum.domain.BlobTransaction => Some(com.chipprbots.ethereum.domain.Transaction.Type03)
      case ft: com.chipprbots.ethereum.domain.FrameTransaction if ft.blobVersionedHashes.nonEmpty =>
        Some(com.chipprbots.ethereum.domain.FrameTransaction.Type)
      case _ => None
    carried match
      case None => NoBlobs
      case Some(txType) =>
        val h = stx.hash
        def hex(b: ByteString): String = b.toArray.map("%02x".format(_)).mkString
        def why(e: Throwable): String = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        // Each arm that cannot give the tx's blobs, their proofs or its cell proofs is a fault of this node: the payload
        // would name versioned hashes its bundle does not cover. It is the tx's own (culprit) when its sidecar's bytes
        // explain it: they do not change, so every build would meet it again. selectFromPool leaves out every pooled
        // tx whose sidecar is missing, in another type's form or undecodable (unbundleable, B-754), and the pool's
        // admission verified its proofs, so from the pool only a pool bug reaches here. c-kzg refusing a blob or a
        // commitment as an argument (C_KZG_BADARGS) is the tx's; c-kzg failing for any other reason (no trusted setup,
        // an allocation) is no tx's, and the build is failed as before.
        def fault(cause: String, e: Option[Throwable] = None, undecodable: Boolean = false): Nothing =
          val theTxs = e.forall {
            case kzg: ethereum.ckzg4844.CKZGException =>
              kzg.getError == ethereum.ckzg4844.CKZGException.CKZGError.C_KZG_BADARGS
            case _ => false
          }
          throw BlobsBundleFault(s"blob tx 0x${hex(h.value)}: $cause", e.orNull, Option.when(theTxs)(h), undecodable)
        blobTxRawBytes.get(h.value) match
          case Some(raw) if raw.length > 1 && raw(0) == txType =>
            val parsed =
              try BlobSidecar.fromNetworkForm(raw.toArray)
              catch case e: Exception => Left(why(e))
            parsed match
              case Left(problem) => fault(s"its sidecar does not decode: $problem", undecodable = true)
              case Right(sidecar) =>
                val proofs: Seq[ByteString] =
                  if sidecar.version == BlobSidecar.Version0 then sidecar.proofs
                  else if !withCellProofs then
                    sidecar.blobs.zip(sidecar.commitments).map { case (blob, commitment) =>
                      try computeBlobProof(blob, commitment)
                      catch case e: Exception => fault(s"EIP-4844 blob proof computation failed: ${why(e)}", Some(e))
                    }
                  else Nil
                val cellProofsPerBlob: Seq[Seq[ByteString]] =
                  if !withCellProofs then Nil
                  else if sidecar.version == BlobSidecar.Version0 then
                    sidecar.blobs.map { blob =>
                      try computeCellProofs(blob)
                      catch case e: Exception => fault(s"EIP-7594 cell-proof computation failed: ${why(e)}", Some(e))
                    }
                  else
                    // its own, verified on the way in (B-910): CELLS_PER_EXT_BLOB a blob, in blob order
                    val want = sidecar.blobs.size * KzgCellProofs.CELLS_PER_EXT_BLOB
                    if sidecar.proofs.size != want then
                      fault(s"its version-1 sidecar holds ${sidecar.proofs.size} cell proofs, want $want")
                    sidecar.proofs.grouped(KzgCellProofs.CELLS_PER_EXT_BLOB).toSeq
                BlobsBundleData(sidecar.blobs, sidecar.commitments, proofs, cellProofsPerBlob)
          case Some(_) =>
            fault(f"its sidecar is not in the network form of a type-0x$txType%02x transaction")
          // testing_*: a blob tx handed in its canonical form brings no sidecar, and its bundle has nothing for it
          case None if sidecarless => NoBlobs
          case None                => fault("no sidecar is held for it")

  /** What `engine_getBlobsV1` (sidecar `version` 0) or V2 to V4 (version 1) found in the pool: one entry a hash, in
    * order, None for a blob not held in a sidecar of that version.
    */
  def getBlobs(
      versionedHashes: Seq[ByteString],
      version: Int
  ): Seq[Option[com.chipprbots.ethereum.transactions.BlobIndex.Blob]] = blobIndex.lookup(versionedHashes, version)

  /** What the pool holds of the blob `versionedHash`, by cell, where it holds its transaction in part (B-1281). */
  def blobCellsHeld(
      versionedHash: ByteString
  ): Option[Map[Int, com.chipprbots.ethereum.transactions.BlobIndex.CellAndProof]] =
    blobIndex.cellsHeld(versionedHash)

  /** Whether the node takes part in transaction gossip, so that its pool can hold a new block's blobs: not while it is
    * syncing ([[com.chipprbots.ethereum.transactions.TxGossipGate]]).
    */
  def poolInUse: Boolean = txGossipGate.forall(_.acceptTxs)

  /** Whether Osaka is active at the head. */
  def osakaAtHead: Boolean =
    Option(blockchainReader)
      .flatMap(_.getBestBlockHeader)
      .exists(head => blockchainConfig.isOsakaTimestamp(head.unixTimestamp))

  /** engine_exchangeCapabilities — return supported Engine API methods.
    *
    * The Amsterdam methods are advertised on every network, as go-ethereum advertises all of its methods: a CL picks
    * the version by fork. Lighthouse's Gloas code fails with RequiredMethodUnsupported when forkchoiceUpdatedV4 or
    * getPayloadV6 is missing, and sends attribute-less forkchoice updates through the highest forkchoiceUpdated
    * advertised — which V4 therefore serves at every fork. getPayloadV6 serves the Amsterdam payloads
    * forkchoiceUpdatedV4 builds (#1427). The payload-bodies V2 methods are advertised for the same reason: Lighthouse's
    * `get_payload_bodies_by_hash_v2` fails with PayloadBodiesByHashV2NotSupported unless the method is advertised.
    */
  def exchangeCapabilities(clCapabilities: Seq[String]): IO[Seq[String]] = IO {
    val supported = Seq(
      "engine_newPayloadV1",
      "engine_newPayloadV2",
      "engine_newPayloadV3",
      "engine_newPayloadV4",
      "engine_newPayloadV5",
      "engine_forkchoiceUpdatedV1",
      "engine_forkchoiceUpdatedV2",
      "engine_forkchoiceUpdatedV3",
      "engine_forkchoiceUpdatedV4",
      "engine_getPayloadV1",
      "engine_getPayloadV2",
      "engine_getPayloadV3",
      "engine_getPayloadV4",
      "engine_getPayloadV5",
      "engine_getPayloadV6",
      "engine_getBlobsV1",
      "engine_getBlobsV2",
      "engine_getBlobsV3",
      "engine_getBlobsV4",
      "engine_getPayloadBodiesByHashV1",
      "engine_getPayloadBodiesByHashV2",
      "engine_getPayloadBodiesByRangeV1",
      "engine_getPayloadBodiesByRangeV2",
      "engine_getClientVersionV1",
      "engine_exchangeCapabilities"
    )
    log.info("exchangeCapabilities: clMethods={} supported={}", clCapabilities.size, supported.size)
    supported
  }

  /** Walks back from `descendant`'s header chain up to 8192 blocks checking whether `ancestor` appears. Zero hash is
    * treated as "not present" and short-circuits to true (ancestor disabled). Used by forkchoiceUpdated to verify
    * safe/finalized are ancestors of head per Engine API spec §5.4.
    */
  private def isAncestorOrEqual(ancestor: ByteString, descendant: ByteString, zeroHash: ByteString): Boolean =
    if ancestor == zeroHash then true
    else if ancestor == descendant then true
    else
      var cursor: ByteString = descendant
      var steps = 0
      val maxWalk = 8192
      var found = false
      while !found && steps < maxWalk && cursor != zeroHash do
        blockchainReader.getBlockHeaderByHash(BlockHash(cursor)) match
          case Some(h) =>
            if h.parentHash.value == ancestor then found = true
            else
              cursor = h.parentHash.value; steps += 1
          case None =>
            // Missing ancestor data — assume not present rather than loop forever
            cursor = zeroHash
      found

  /** engine_getPayloadBodiesByHashV1: look up a block body by hash. Returns (rawTransactions, encodedWithdrawals) or
    * None if not found.
    */
  def getPayloadBodyByHash(hash: ByteString): Option[(Seq[ByteString], Option[Seq[org.json4s.JValue]])] =
    servedBody(hash).map(bodyToPayloadBody)

  /** engine_getPayloadBodiesByRangeV1: look up a block body by number. */
  def getPayloadBodyByNumber(number: BigInt): Option[(Seq[ByteString], Option[Seq[org.json4s.JValue]])] =
    blockchainReader.getBlockHeaderByNumber(number).flatMap { header =>
      servedBody(header.hash.value).map(bodyToPayloadBody)
    }

  /** The body served for block `hash`, cutoff first (spec 018 C9 d7): none for a block below the history cutoff, whose
    * body is not kept by policy whether its row still exists or not, as for a body this node does not hold (a `null`
    * entry). Reads no header when no cutoff is recorded.
    */
  private def servedBody(hash: ByteString): Option[BlockBody] =
    val cutoff = blockchainReader.historyRange.current.cutoff
    val belowTheCutoff =
      cutoff > 0 && blockchainReader.getBlockHeaderByHash(BlockHash(hash)).exists(_.number.value < cutoff)
    if belowTheCutoff then None else blockchainReader.getBlockBodyByHash(BlockHash(hash))

  /** engine_getPayloadBodiesByHashV2 (execution-apis amsterdam.md): the V1 body of block `hash`, found exactly as
    * [[getPayloadBodyByHash]] finds it (None, a `null` entry, for a body this node does not hold), plus its EIP-7928
    * block access list (see [[servedBlockAccessList]]).
    */
  def getPayloadBodyV2ByHash(hash: ByteString): Option[ExecutionPayloadBodyV2] =
    servedBody(hash).map { body =>
      payloadBodyV2(blockchainReader.getBlockHeaderByHash(BlockHash(hash)), body)
    }

  /** engine_getPayloadBodiesByRangeV2: [[getPayloadBodyV2ByHash]] for the canonical block `number`, found exactly as
    * [[getPayloadBodyByNumber]] finds it.
    */
  def getPayloadBodyV2ByNumber(number: BigInt): Option[ExecutionPayloadBodyV2] =
    blockchainReader.getBlockHeaderByNumber(number).flatMap { header =>
      servedBody(header.hash.value).map(body => payloadBodyV2(Some(header), body))
    }

  private def payloadBodyV2(header: Option[BlockHeader], body: BlockBody): ExecutionPayloadBodyV2 =
    val (transactions, withdrawals) = bodyToPayloadBody(body)
    ExecutionPayloadBodyV2(transactions, withdrawals, header.flatMap(servedBlockAccessList))

  /** The `blockAccessList` of an ExecutionPayloadBodyV2. execution-apis amsterdam.md, for both methods: "Client
    * software MUST set the `blockAccessList` field to `null` for blocks that predate the Amsterdam fork activation" and
    * "... to `null` if the block access list has been pruned from storage".
    *
    * Before Amsterdam — the block's timestamp against the chain's Amsterdam timestamp, so every ETC block and every
    * block of a chain that schedules no Amsterdam — the answer is None without reading the store. From Amsterdam it is
    * the list as stored (`BlockchainReader.getBlockAccessListByHash`): the canonical RLP written once the block
    * validated against it, served as it is. None when no list is held: fukuii prunes none, but a block this node never
    * executed has none — one below a snap-sync pivot, one accepted without execution, one imported before the store
    * existed.
    */
  private def servedBlockAccessList(header: BlockHeader): Option[ByteString] =
    if blockchainConfig.isAmsterdamTimestamp(header.unixTimestamp) then
      blockchainReader.getBlockAccessListByHash(header.hash)
    else None

  private def bodyToPayloadBody(body: BlockBody): (Seq[ByteString], Option[Seq[org.json4s.JValue]]) =
    val rawTxs = body.transactionList.map { stx =>
      ByteString(rlpEncode(SignedTransactionEnc(stx).toRLPEncodable))
    }
    val withdrawals = body.withdrawals.map { ws =>
      ws.map { w =>
        import org.json4s.JValue
        org.json4s.JObject(
          "index" -> org.json4s.JString(s"0x${w.index.toString(16)}"),
          "validatorIndex" -> org.json4s.JString(s"0x${w.validatorIndex.toString(16)}"),
          "address" -> org.json4s.JString(s"0x${w.address.bytes.map("%02x".format(_)).mkString}"),
          "amount" -> org.json4s.JString(s"0x${w.amount.toString(16)}")
        ): JValue
      }
    }
    (rawTxs, withdrawals)

  /** The payload's transactions, decoded in order; the first that does not decode is the error, worded as go-ethereum
    * words it.
    *
    * A payload carries each transaction in its canonical encoding, the one the header's transactionsRoot commits to
    * (execution-apis: `TransactionType || TransactionPayload` or `LegacyTransaction`, EIP-2718). The shared decoder
    * also reads an EIP-4844 blob transaction in its network form, `0x03 || rlp([tx_payload_body, blobs, commitments,
    * proofs])` or EIP-7594's five-element form with a wrapper version, and drops the sidecar: `eth_sendRawTransaction`
    * and the pooled-transaction paths rely on that (BlobTxSidecarWrapperSpec). In a block it is not a transaction:
    * execution-specs does not decode it, and go-ethereum refuses it ("unexpected blob sidecar in transaction at index
    * %d", `BlockValidator.ValidateBody`). It is refused here, before the block-hash check, as a transaction that does
    * not decode (EEST TYPE_3_TX_WITH_FULL_BLOBS).
    *
    * More generally, the decoded transaction's encoding must be the bytes the payload carries: `payloadToBlock` derives
    * the transactions root from the decoded transactions, so a decode that drops or normalises anything would otherwise
    * bind the block hash to bytes the payload does not carry (go-ethereum derives the root from the bytes it decoded,
    * sidecar included). For a payload whose bytes are canonical this holds by construction.
    */
  private def decodePayloadTransactions(payload: ExecutionPayload): Either[String, Seq[SignedTransaction]] =
    payload.transactions.zipWithIndex.foldLeft[Either[String, Vector[SignedTransaction]]](Right(Vector.empty)) {
      case (Right(decoded), (txBytes, index)) =>
        val bytes = txBytes.toArray
        scala.util.Try(bytes.toSignedTransaction) match
          case scala.util.Success(stx) =>
            val canonical = rlpEncode(SignedTransactionEnc(stx).toRLPEncodable)
            if java.util.Arrays.equals(canonical, bytes) then Right(decoded :+ stx)
            else if isBlobTxNetworkForm(bytes) then
              Left(
                s"invalid transaction $index: TYPE_3_TX_WITH_FULL_BLOBS: unexpected blob sidecar (network form) in " +
                  "a payload transaction"
              )
            else Left(s"invalid transaction $index: not the transaction's canonical encoding")
          case scala.util.Failure(e) =>
            Left(s"invalid transaction $index: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}")
      case (failed, _) => failed
    }

  /** Whether `bytes` are a type-3 transaction in its network form: the type byte, then a list whose first item is
    * itself a list (the transaction body), where the canonical form's first item is the chain id, a scalar. go-ethereum
    * `BlobTx.decode` tells the two apart the same way.
    */
  private def isBlobTxNetworkForm(bytes: Array[Byte]): Boolean =
    bytes.nonEmpty && bytes(0) == Transaction.Type03 &&
      scala.util
        .Try(com.chipprbots.ethereum.rlp.rawDecodeExact(bytes.tail))
        .toOption
        .exists {
          case com.chipprbots.ethereum.rlp.RLPList(_: com.chipprbots.ethereum.rlp.RLPList, _*) => true
          case _                                                                               => false
        }

  /** Convert an ExecutionPayload, whose transactions are already decoded, into a Block. */
  private def payloadToBlock(payload: ExecutionPayload, signedTxs: Seq[SignedTransaction]): Block =

    // Determine header extra fields based on which optional payload fields are present
    val withdrawalsRoot = computeWithdrawalsRoot(payload.withdrawals.getOrElse(Seq.empty))
    val pbbr = payload.parentBeaconBlockRoot.getOrElse(ByteString(new Array[Byte](32)))

    val extraFields =
      (payload.executionRequests, payload.blobGasUsed, payload.excessBlobGas, payload.withdrawals) match
        case (Some(requests), Some(bgu), Some(ebg), _) =>
          (payload.blockAccessList, payload.slotNumber) match
            case (Some(accessList), Some(slot)) =>
              // Amsterdam (ExecutionPayloadV4, reachable through engine_newPayloadV5 only — V4 refuses both fields):
              // the 23-field header. blockAccessListHash is keccak256 of the list's bytes EXACTLY as the CL sent them
              // (go-ethereum ExecutableDataToBlock), so newPayload's block-hash check binds those bytes to the header.
              HefPostAmsterdam(
                baseFee = payload.baseFeePerGas,
                withdrawalsRoot = withdrawalsRoot,
                blobGasUsed = bgu,
                excessBlobGas = ebg,
                parentBeaconBlockRoot = pbbr,
                requestsHash = computeRequestsHash(requests),
                blockAccessListHash = ByteString(kec256(accessList.toArray)),
                slotNumber = slot
              )
            case _ =>
              // Prague/Electra: has executionRequests → HefPostPrague with requestsHash
              HefPostPrague(
                baseFee = payload.baseFeePerGas,
                withdrawalsRoot = withdrawalsRoot,
                blobGasUsed = bgu,
                excessBlobGas = ebg,
                parentBeaconBlockRoot = pbbr,
                requestsHash = computeRequestsHash(requests)
              )
        case (None, Some(bgu), Some(ebg), _) =>
          // Cancun: has blob gas fields
          HefPostCancun(
            baseFee = payload.baseFeePerGas,
            withdrawalsRoot = withdrawalsRoot,
            blobGasUsed = bgu,
            excessBlobGas = ebg,
            parentBeaconBlockRoot = pbbr
          )
        case (_, _, _, Some(_)) =>
          HefPostShanghai(
            baseFee = payload.baseFeePerGas,
            withdrawalsRoot = withdrawalsRoot
          )
        case _ =>
          HefPostOlympia(baseFee = payload.baseFeePerGas)

    val header = BlockHeader(
      parentHash = BlockHash(payload.parentHash),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = payload.feeRecipient.bytes,
      stateRoot = TrieRoot(payload.stateRoot),
      transactionsRoot = TrieRoot(computeTransactionsRoot(signedTxs)),
      receiptsRoot = TrieRoot(payload.receiptsRoot),
      logsBloom = BloomFilter(payload.logsBloom),
      difficulty = Difficulty.Zero,
      number = BlockNumber(payload.blockNumber),
      gasLimit = GasAmount(payload.gasLimit),
      gasUsed = GasAmount(payload.gasUsed),
      unixTimestamp = Timestamp(payload.timestamp),
      extraData = payload.extraData,
      mixHash = BlockHash(payload.prevRandao),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = extraFields
    )

    val body = BlockBody(
      transactionList = signedTxs,
      uncleNodesList = Seq.empty,
      withdrawals = payload.withdrawals
    )

    Block(header, body)

  /** Compute requestsHash per EIP-7685: sha256(sha256(request_0) ++ sha256(request_1) ++ ...)
    */
  private def computeRequestsHash(requests: Seq[ByteString]): ByteString =
    val outerDigest = MessageDigest.getInstance("SHA-256")
    requests.foreach { request =>
      if request.length > 1 then
        val innerDigest = MessageDigest.getInstance("SHA-256")
        innerDigest.update(request.toArray)
        outerDigest.update(innerDigest.digest())
    }
    ByteString(outerDigest.digest())

  /** Compute the withdrawals trie root via ephemeral MPT (same approach as StdBlockValidator). */
  private def computeWithdrawalsRoot(withdrawals: Seq[Withdrawal]): ByteString =
    if withdrawals.isEmpty then BlockHeader.EmptyMpt
    else
      val serializable = new ByteArraySerializable[Withdrawal]:
        override def fromBytes(bytes: Array[Byte]): Withdrawal = bytes.toWithdrawal
        override def toBytes(input: Withdrawal): Array[Byte] = rlpEncode(WithdrawalEnc(input).toRLPEncodable)
      val stateStorage = com.chipprbots.ethereum.db.storage.StateStorage.getReadOnlyStorage(
        com.chipprbots.ethereum.db.dataSource.EphemDataSource()
      )
      val trie = com.chipprbots.ethereum.mpt.MerklePatriciaTrie[Int, Withdrawal](
        source = stateStorage
      )(using MptListValidator.intByteArraySerializable, serializable)
      val root = withdrawals.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash
      ByteString(root)

  /** Compute the transactions trie root via ephemeral MPT (same approach as StdBlockValidator). */
  private def computeTransactionsRoot(txs: Seq[SignedTransaction]): ByteString =
    if txs.isEmpty then BlockHeader.EmptyMpt
    else
      val stateStorage = com.chipprbots.ethereum.db.storage.StateStorage.getReadOnlyStorage(
        com.chipprbots.ethereum.db.dataSource.EphemDataSource()
      )
      val trie = com.chipprbots.ethereum.mpt.MerklePatriciaTrie[Int, SignedTransaction](
        source = stateStorage
      )(using MptListValidator.intByteArraySerializable, SignedTransaction.byteArraySerializable)
      val root = txs.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash
      ByteString(root)

/** EIP-4844 / EIP-7691 / EIP-7892 / EIP-7918 blob gas computation utilities.
  *
  * Blob parameters (target, max, base-fee update fraction) are per chain since #1637: each comes from the chain conf's
  * `blob-schedule` (EIP-7840), resolved at a timestamp by
  * [[com.chipprbots.ethereum.utils.BlockchainConfig.blobParamsAt]] exactly as go-ethereum's `eip4844.latestBlobConfig`.
  * mainnet and Sepolia declare go-ethereum's `Default{Cancun,Prague,BPO1,BPO2}BlobConfig` (3/6/3338477, 6/9/5007716,
  * 10/15/8346193, 14/21/11684671); Ephemery, for one, declares BPO1 8/12/6676955 and BPO2 10/15/8346193. Osaka and
  * Amsterdam inherit the latest entry.
  *
  * Before a chain's first blob fork (and on ETC, which has none) the fork-aware functions answer the EIP-4844 Cancun
  * constants, as they did when these were hard-coded; callers guard on Cancun, so no consensus path reaches that.
  *
  * The `CANCUN_*` .. `BPO2_*` constants are go-ethereum's default values, kept as named reference values (tests and the
  * default schedule use them). Consensus code must use the fork-aware functions, never the constants.
  */
object BlobGasUtils:
  import com.chipprbots.ethereum.utils.BlobParams

  val GAS_PER_BLOB: BigInt = BlobParams.GasPerBlob

  // go-ethereum params.Default*BlobConfig, in blob gas. Reference values only (see the object comment).
  val CANCUN_TARGET_BLOB_GAS: BigInt = BlobParams.Cancun.targetBlobGas // 3 * 131072 = 393216
  val CANCUN_MAX_BLOB_GAS: BigInt = BlobParams.Cancun.maxBlobGas // 6 * 131072 = 786432
  val PRAGUE_TARGET_BLOB_GAS: BigInt = BlobParams.Prague.targetBlobGas // 6 * 131072 = 786432
  val PRAGUE_MAX_BLOB_GAS: BigInt = BlobParams.Prague.maxBlobGas // 9 * 131072 = 1179648
  // Sepolia BPO1 was confirmed on chain: parent 0x90FFFF excess=655360 used=917504, child 0x910000 excess=262144
  // ⇒ target 1572864 - 262144 = 1310720 = 10 blobs; block 0x910002 used 1966080 = 15 blobs.
  val BPO1_TARGET_BLOB_GAS: BigInt = BlobParams.Bpo1.targetBlobGas // 10 * 131072 = 1310720
  val BPO1_MAX_BLOB_GAS: BigInt = BlobParams.Bpo1.maxBlobGas // 15 * 131072 = 1966080
  // Sepolia BPO2: parent 10817144 excess=8912666 used=1310720, child excess=8388378 ⇒ target 1835008 = 14 blobs.
  val BPO2_TARGET_BLOB_GAS: BigInt = BlobParams.Bpo2.targetBlobGas // 14 * 131072 = 1835008
  val BPO2_MAX_BLOB_GAS: BigInt = BlobParams.Bpo2.maxBlobGas // 21 * 131072 = 2752512

  // Default (Cancun) values
  val TARGET_BLOB_GAS_PER_BLOCK: BigInt = CANCUN_TARGET_BLOB_GAS
  val BLOB_BASE_FEE_UPDATE_FRACTION: BigInt = BlobParams.Cancun.baseFeeUpdateFraction // 3338477
  val PRAGUE_BLOB_BASE_FEE_UPDATE_FRACTION: BigInt = BlobParams.Prague.baseFeeUpdateFraction // 5007716
  val BPO1_BLOB_BASE_FEE_UPDATE_FRACTION: BigInt = BlobParams.Bpo1.baseFeeUpdateFraction // 8346193
  val BPO2_BLOB_BASE_FEE_UPDATE_FRACTION: BigInt = BlobParams.Bpo2.baseFeeUpdateFraction // 11684671
  val MIN_BLOB_BASE_FEE: BigInt = BlobParams.MinBlobBaseFee

  // EIP-7918: BLOB_BASE_COST = 2^13 — the per-blob execution gas cost used in the
  // reserve-price comparison. When `BLOB_BASE_COST * parent.baseFee > blobPrice(parent)`,
  // the alternate excess formula kicks in.
  val BLOB_BASE_COST: BigInt = BigInt(1) << 13

  /** The blob parameters in force at `blockTimestamp` on this chain, or the EIP-4844 Cancun constants before its first
    * blob fork (the pre-#1637 answer for such a timestamp). Returns a stored instance: no allocation.
    */
  def paramsAt(
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BlobParams =
    blockchainConfig.blobParamsAt(blockTimestamp).getOrElse(BlobParams.Cancun)

  /** Calculate excess blob gas for a block from its parent's excess and used blob gas. Per EIP-4844: if parent_excess +
    * parent_used < target then 0 else parent_excess + parent_used - target
    *
    * For post-Osaka EIP-7918 behaviour, use `calcExcessBlobGasOsaka` which adds the reserve-price-aware alternate
    * formula.
    */
  def calcExcessBlobGas(
      parentExcessBlobGas: BigInt,
      parentBlobGasUsed: BigInt,
      target: BigInt = TARGET_BLOB_GAS_PER_BLOCK
  ): BigInt =
    val total = parentExcessBlobGas + parentBlobGasUsed
    if total < target then BigInt(0)
    else total - target

  /** EIP-7918 (Osaka) excess-blob-gas calculation. Geth reference: `eip4844.calcExcessBlobGas` — post-Osaka, when
    * `reservePrice > blobPrice`, the protocol uses an alternate formula that preserves a fraction of
    * `parent.blobGasUsed` instead of subtracting `target`. This prevents the blob fee from collapsing in
    * low-utilisation regimes.
    *
    * Formula:
    * {{{
    *   total = parent.excess + parent.used
    *   if (total < target) return 0
    *   if (isOsaka && reservePrice > blobPrice(parent.excess)) {
    *     scaled = parent.used * (max - target) / max         // both in BLOB units
    *     return parent.excess + scaled                       // in GAS units
    *   }
    *   return total - target
    * }}}
    *
    * `reservePrice = BLOB_BASE_COST * parent.baseFee` (in wei) `blobPrice = fakeExponential(1, parent.excess,
    * updateFraction) * GAS_PER_BLOB` (in wei)
    */
  def calcExcessBlobGasOsaka(
      parentExcessBlobGas: BigInt,
      parentBlobGasUsed: BigInt,
      parentBaseFee: BigInt,
      targetGas: BigInt,
      maxGas: BigInt,
      updateFraction: BigInt
  ): BigInt =
    val total = parentExcessBlobGas + parentBlobGasUsed
    if total < targetGas then BigInt(0)
    else
      val reservePrice = BLOB_BASE_COST * parentBaseFee
      val blobBaseFee = fakeExponential(MIN_BLOB_BASE_FEE, parentExcessBlobGas, updateFraction)
      val blobPrice = blobBaseFee * GAS_PER_BLOB
      if reservePrice > blobPrice then
        // Both `targetGas` and `maxGas` are gas units; the blob-count ratio (Max-Target)/Max
        // is the same regardless of unit, so we can compute against gas directly. Integer
        // division truncates toward zero (same as geth's uint64 arithmetic).
        val scaled = parentBlobGasUsed * (maxGas - targetGas) / maxGas
        parentExcessBlobGas + scaled
      else total - targetGas

  /** Calculate the blob gas price using the fake exponential function. Per EIP-4844:
    * fake_exponential(MIN_BLOB_BASE_FEE, excess_blob_gas, BLOB_BASE_FEE_UPDATE_FRACTION)
    */
  def getBlobGasPrice(excessBlobGas: BigInt): BigInt =
    fakeExponential(MIN_BLOB_BASE_FEE, excessBlobGas, BLOB_BASE_FEE_UPDATE_FRACTION)

  /** Fork-aware blob gas price (go-ethereum `eip4844.CalcBlobFee`): the chain's update fraction at `blockTimestamp`. */
  def getBlobGasPrice(
      excessBlobGas: BigInt,
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    fakeExponential(MIN_BLOB_BASE_FEE, excessBlobGas, paramsAt(blockTimestamp, blockchainConfig).baseFeeUpdateFraction)

  /** The blob base fee of `header`'s block, 0 for a block before Cancun (no `excessBlobGas`). An EIP-8141 frame
    * transaction's GASPRICE reads it when the transaction carries blobs, so the RPC views of a mined transaction's
    * price pass it to [[com.chipprbots.ethereum.domain.Transaction.effectiveGasPrice]], as `TransactionReceiptResponse`
    * does.
    */
  def blobBaseFeeOf(header: BlockHeader, blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig): BigInt =
    header.excessBlobGas.fold(BigInt(0))(getBlobGasPrice(_, header.unixTimestamp, blockchainConfig))

  /** Fork-aware blob-base-fee update fraction from the chain's `blob-schedule`. */
  def updateFractionFor(
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    paramsAt(blockTimestamp, blockchainConfig).baseFeeUpdateFraction

  /** Compute the expected `excessBlobGas` of a child block given its parent and timestamp (go-ethereum
    * `eip4844.CalcExcessBlobGas`): the CHILD's blob parameters, and the EIP-7918 alternate formula once Osaka is active
    * at the child. This is the single canonical entry point for Engine-API payload validation, payload building and
    * BlockHeaderValidator.
    *
    * `parentBaseFee` is required post-Osaka (used in the reserve-price comparison). Pass `BigInt(0)` for pre-Osaka
    * chains; it's ignored.
    */
  def expectedExcessBlobGas(
      parentExcessBlobGas: BigInt,
      parentBlobGasUsed: BigInt,
      parentBaseFee: BigInt,
      childTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    val params = paramsAt(childTimestamp, blockchainConfig)
    if blockchainConfig.isOsakaTimestamp(childTimestamp) then
      calcExcessBlobGasOsaka(
        parentExcessBlobGas,
        parentBlobGasUsed,
        parentBaseFee,
        params.targetBlobGas,
        params.maxBlobGas,
        params.baseFeeUpdateFraction
      )
    else calcExcessBlobGas(parentExcessBlobGas, parentBlobGasUsed, params.targetBlobGas)

  /** Fork-aware MAX_BLOB_GAS_PER_BLOCK (go-ethereum `eip4844.MaxBlobGasPerBlock`): the chain's `max` at
    * `blockTimestamp`, in blob gas.
    */
  def maxBlobGasPerBlock(
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    paramsAt(blockTimestamp, blockchainConfig).maxBlobGas

  /** The most blobs one transaction may carry in a block at `blockTimestamp`, as import counts them: from Osaka
    * `params.BlobTxMaxBlobs` (EIP-7594; [[com.chipprbots.ethereum.ledger.StxLedger.BlobTxMaxBlobs]], what
    * `StdSignedTransactionValidator` refuses past, for type 3 and EIP-8141 frame transactions alike); before it, only
    * the block's own blob limit.
    */
  def maxBlobsPerTx(
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): Int =
    if blockchainConfig.isOsakaTimestamp(blockTimestamp) then com.chipprbots.ethereum.ledger.StxLedger.BlobTxMaxBlobs
    else (maxBlobGasPerBlock(blockTimestamp, blockchainConfig) / GAS_PER_BLOB).toInt

  /** Fork-aware TARGET_BLOB_GAS_PER_BLOCK used by `calcExcessBlobGas` and Engine API payload validation: the chain's
    * `target` at `blockTimestamp`, in blob gas. A wrong target is what surfaces as `INCORRECT_EXCESS_BLOB_GAS`.
    */
  def targetBlobGasPerBlock(
      blockTimestamp: Timestamp,
      blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig
  ): BigInt =
    paramsAt(blockTimestamp, blockchainConfig).targetBlobGas

  /** EIP-7918: Osaka blob base fee floored by execution gas cost. Prevents blob base fee from decoupling from execution
    * fee market. Formula (Osaka spec): blob_base_fee = max(current_blob_fee, (blob_base_fee_update_fraction *
    * block_base_fee) / (gas_per_blob * MAX_BLOBS_PER_BLOCK)) Simplified conservative floor: max(current, block_base_fee
    * / CEILING_RATIO).
    */
  def getBlobGasPriceOsaka(excessBlobGas: BigInt, blockBaseFee: BigInt): BigInt =
    val base = fakeExponential(MIN_BLOB_BASE_FEE, excessBlobGas, BLOB_BASE_FEE_UPDATE_FRACTION)
    val floor = blockBaseFee / BigInt(8) // conservative: blob_fee ≥ base_fee / 8
    base.max(floor).max(MIN_BLOB_BASE_FEE)

  /** fake_exponential: approximates factor * e^(numerator / denominator) using Taylor expansion. Per EIP-4844 spec. */
  private def fakeExponential(factor: BigInt, numerator: BigInt, denominator: BigInt): BigInt =
    BlobParams.fakeExponential(factor, numerator, denominator)

object EngineApiService:

  /** Marks an error `forkchoiceUpdated` returns as -38006, "Too deep reorg", as "ATTR:" marks one as -38003. */
  val TooDeepReorgPrefix: String = "TOO-DEEP-REORG:"

  /** `e` and its causes, outermost first; a cause seen before ends the chain. */
  private[engine] def causeChain(e: Throwable): List[Throwable] =
    Iterator
      .iterate(Option(e))(_.flatMap(t => Option(t.getCause)))
      .takeWhile(_.isDefined)
      .flatten
      .take(64)
      .foldLeft(List.empty[Throwable])((seen, t) => if seen.exists(_ eq t) then seen else t :: seen)
      .reverse

  private val DbPackage = "com.chipprbots.ethereum.db."

  /** One link of a cause chain that is a fault of this node's own storage or state ([[transactionAttributable]]). Its
    * frames are read from where it was thrown up to the first frame of this service: what the build called, not what
    * called the build.
    */
  private[engine] def isStorageFault(t: Throwable): Boolean =
    val name = t.getClass.getName
    t.isInstanceOf[com.chipprbots.ethereum.db.storage.pathstate.StateFault] ||
    t.isInstanceOf[com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException] ||
    t.isInstanceOf[org.rocksdb.RocksDBException] ||
    name.startsWith(DbPackage) ||
    t.getStackTrace.iterator
      .takeWhile(frame => !frame.getClassName.startsWith(classOf[EngineApiService].getName))
      .exists(_.getClassName.startsWith(DbPackage))

  /** How far down a head never executed its chain is followed to the finalized block's height, at most: one header read
    * each (spec 018 C4d part 4b).
    */
  val FinalizedSearch: Int = 1_024

  /** How long a forkchoiceUpdated waits for the execution again of the blocks below its head whose state is no longer
    * held, when they are no more than the recovery's layered bound (B-1139), before it answers SYNCING. The consensus
    * client gives engine_forkchoiceUpdated 8 s (execution-apis common.md, "Timeouts"), and a payload build may follow
    * the wait in the same call (a build with six Osaka blobs takes about 4.3 s, see resolvePayload): 2 s leaves the
    * build and the move of the head their room. A block that takes longer (6 to 60 s have been seen on Platåberget) is
    * answered SYNCING, as before, and the next fork choice finds its state.
    */
  val ForkChoiceRecoveryWait: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(2, java.util.concurrent.TimeUnit.SECONDS)

  /** How long engine_getPayload may spend bringing a payload up to date with the pool (`resolvePayload`) before it
    * serves the payload as built. The CL waits 1 s for engine_getPayload (execution-apis common.md, "Timeouts"); half
    * of it leaves room for the pool query and for encoding the envelope, whose blobs bundle alone can run to megabytes.
    */
  val GetPayloadRebuildBudget: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(500, java.util.concurrent.TimeUnit.MILLISECONDS)

  /** go-ethereum's default gas ceiling for the blocks it builds, `miner.DefaultConfig.GasCeil` (miner/miner.go:57 at
    * 920c077; the `--miner.gaslimit` default, cmd/utils/flags.go:577-582). fukuii's `mining.gas-limit-target` ships
    * with the same value, and the node passes that.
    */
  val DefaultBuilderGasCeil: BigInt = BigInt(60_000_000)

  /** The extra data of a service given none (B-666): `fukuii`, what `conf/base/mining.conf` ships as
    * `mining.header-extra-data` and what every payload carried before the setting reached them. The node passes its
    * configured value, as go-ethereum's miner takes `miner.ExtraData`.
    */
  val DefaultBuilderExtraData: ByteString = ByteString("fukuii".getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /** Why no payload is built for Amsterdam attributes without `slotNumber`: an Amsterdam header carries the beacon slot
    * (EIP-7843) and nothing else can supply it. go-ethereum's text (miner/worker.go `prepareWork`); its
    * forkchoiceUpdated answers the failed build with -38003, and so does ours.
    */
  val AmsterdamSlotNumberMissing: String = "no slot number set post-amsterdam"

  /** How block execution words a frame transaction whose frames make it invalid (`BlockPreparator`, the `Left` of
    * `FrameTxExecutor.execute`): the reason a payload build reports to the pool as unpaid (`reportUnpaidFrame`).
    * `EngineApiFrameLenientBuildSpec` pins the two together.
    */
  val InvalidFrameTransaction: String = "invalid frame transaction: "

  /** What a proposer-side build is for. One builder makes both; this says which one a build is, for the parts that
    * differ: the log tag and level (B-631), the executor and the record of raising transactions (B-624), and the
    * header's shape before the merge (B-629).
    */
  enum BuildPurpose(val logTag: String, val perBuildAtInfo: Boolean):

    /** engine_forkchoiceUpdated's payload, and the `testing_*` namespace's block: logged "Proposer build", at INFO. */
    case Payload extends BuildPurpose("Proposer build", perBuildAtInfo = true)

    /** The node's pending block (`buildPendingBlock`): logged "Pending build", its per-build lines at DEBUG, since an
      * RPC caller polling "pending" builds one every 2 s (go-ethereum's `pendingTTL`).
      *
      * @param proofOfWork
      *   the block is not after the merge (`BlockchainConfig.isPostMerge`): go-ethereum's beacon engine hands its
      *   `Prepare` and `Finalize` to ethash, which gives it an ethash difficulty and pays the block reward (B-629)
      */
    case Pending(proofOfWork: Boolean) extends BuildPurpose("Pending build", perBuildAtInfo = false)

  /** The engine_forkchoiceUpdated payload ID for building on `headBlockHash` with `attrs`: the first 8 bytes of a
    * keccak256 over every attribute, so each distinct attribute set gets its own build process (hive `Unique Payload
    * ID` changes one withdrawal field, or the beacon root, and expects a new ID; paris.md "Payload building" point 6).
    *
    * PayloadAttributesV4's `slotNumber` and `targetGasLimit` go in as 8-byte big-endian words when present, as
    * go-ethereum's `BuildPayloadArgs.Id` writes them. They are absent on V1-V3 calls, which therefore keep exactly the
    * IDs they had.
    */
  def payloadId(headBlockHash: ByteString, attrs: PayloadAttributes): ByteString =
    val withdrawalBytes: Array[Byte] =
      attrs.withdrawals.toSeq.flatMap { ws =>
        ws.flatMap { w =>
          w.index.toByteArray.toSeq ++
            w.validatorIndex.toByteArray.toSeq ++
            w.address.bytes.toArray.toSeq ++
            w.amount.toByteArray.toSeq
        }
      }.toArray
    val beaconRootBytes = attrs.parentBeaconBlockRoot.map(_.toArray).getOrElse(Array.emptyByteArray)
    def uint64Bytes(value: Option[BigInt]): Array[Byte] =
      value.map(v => java.nio.ByteBuffer.allocate(8).putLong(v.toLong).array()).getOrElse(Array.emptyByteArray)
    val idBytes = kec256(
      headBlockHash.toArray ++
        BigInt(attrs.timestamp).toByteArray ++
        attrs.prevRandao.toArray ++
        attrs.suggestedFeeRecipient.bytes.toArray ++
        withdrawalBytes ++
        beaconRootBytes ++
        uint64Bytes(attrs.slotNumber) ++
        uint64Bytes(attrs.targetGasLimit)
    )
    ByteString(idBytes.take(8))
