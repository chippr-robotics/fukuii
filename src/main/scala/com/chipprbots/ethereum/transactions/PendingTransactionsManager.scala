package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.MailboxSelector
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.PreRestart
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.collection.immutable.VectorMap
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import com.google.common.cache.Cache
import com.google.common.cache.CacheBuilder
import com.google.common.cache.RemovalCause
import com.google.common.cache.RemovalNotification

import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.engine.ProposerTxSelection
import com.chipprbots.ethereum.db.storage.pathstate.ReadScope
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.jsonrpc.NewPendingTransaction
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.Command as PeerEventBusCommand
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.p2p.MessageSerializable
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetPooledTransactions.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewPooledTransactionHashes.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewPooledTransactionHashes72.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.TxPoolConfig
import com.chipprbots.ethereum.vm.EvmConfig

object PendingTransactionsManager:

  /** How far a delivered tx's size may differ from its announced size before the peer counts as lying about it. */
  private[transactions] val AnnouncedSizeSlackBytes: Int = 8

  /** The most hashes one GetPooledTransactions asks for: [[PendingAnnouncements.MaxTxRetrievals]]. */
  private[transactions] val MaxTxRetrievals: Int = PendingAnnouncements.MaxTxRetrievals

  /** The most announced hashes tracked for one peer at a time: go-ethereum's `maxTxAnnounces`
    * (eth/fetcher/tx_fetcher.go, 4096 at c6e3a0d7), "the maximum number of unique transaction a peer can announce in a
    * short time". The excess of an announcement is dropped before it is tracked or requested.
    *
    * Without it, one announcement is bounded only by the message size (`MessageCodec.MaxDecompressedLength`, 16 MiB:
    * hundreds of thousands of hashes), not by `announcement-max-entries`: every new hash is tracked, including those a
    * later hash of the same announcement then evicts. Counted as go-ethereum's `used` does
    * ([[PendingAnnouncements.announcedBy]]): hashes requested from the peer and hashes it is an alternate for.
    */
  private[transactions] val MaxTxAnnounces: Int = 4096

  /** How many mined local tx hashes the pool remembers, to take one back as local if a reorganisation moves its block
    * off the chain (B-712 review). Older ones are forgotten: one taken back after that is pooled as a peer's tx.
    */
  private[transactions] val MinedLocalMemory: Int = 4096

  /** The heads a pool remembers by hash, to tell whether a revalidation decided at an older head is on the chain of the
    * pool's head (B-858 review W4); past them it reads the stored headers.
    */
  private[transactions] val RecentHeadMemory: Int = 64

  /** EIP-8141 "Replacement and Eviction" (slice P6): the pool's capacity for frame transactions, in go-ethereum's
    * framepool slots of [[FrameSlotSize]] bytes (`config.go` `DefaultConfig.GlobalSlots`, `txSlotSize`). Policy. The
    * pool's own size bounds it too (`tx-pool-size`, which counts slots of every type but blob transactions).
    */
  private[transactions] val FrameSlots: Int = 1024

  /** How many times one incarnation of the pool replaces its own frame evaluator's executor after the watchdog gives a
    * job up (B-908). Each replacement can leave behind the threads that hang (an interrupt does not stop a thread in
    * native code or in an EVM loop), so this bounds them: at most this many times `parallelism` threads. Past it the
    * pool says so at ERROR at each give-up and keeps the executor it has. Policy; go-ethereum verifies on its fetcher's
    * goroutine and has no counterpart.
    */
  private[transactions] val MaxFrameExecutorReplacements: Int = 3

  /** Watchdog rounds in a row that gave a job up with every evaluation slot taken and no verdict back on time between
    * them, after which the pool says at ERROR that its evaluator looks wedged (B-908). Policy.
    */
  private[transactions] val WedgedGiveUps: Int = 3
  private[transactions] val FrameSlotSize: Long = 32L * 1024

  /** How many pooled senders' accounts a new head reads, beside those its blocks touched: a pool of 5,000 senders is
    * read through in about 20 heads.
    */
  private[transactions] val AccountsPerHead: Int = 256

  /** EIP-8141 "Replacement and Eviction": "A block producer SHOULD bound the unpaid validation work it spends on any
    * one pending frame transaction ... after a bounded number of consecutive block-building attempts ... the bound
    * SHOULD permit more than one attempt before eviction." Policy (B-878, `txPool.frame-unpaid-builds`, default 3, at
    * least 2): a pooled frame transaction that fails to approve payment in that many consecutive payload builds, on as
    * many distinct parents, is evicted; a payload build that includes it ([[FrameBuildPaid]]) starts the count again.
    * The delivering peer is not charged for it. go-ethereum's hegota-devnet-0 branch sets no such bound: its worker
    * skips a transaction that fails for that build only (`miner/worker.go` `commitTransactions`, `txs.Pop()`).
    *
    * FUKUII POLICY (B-858 review K1): a pooled frame transaction that the same number of head revalidations in a row,
    * each applied, could not decide (a missing node of its own part of the state:
    * [[FrameRevalidation.Decision.Undecided]]) is evicted, and not remembered, so that it can come back once the node
    * holds its state. Tied to the same key: a frame transaction is given that many heads' chances, whether the builder
    * or the revalidation is the one that cannot settle it, so one number explains both, and the EIP's reason for more
    * than one attempt (a failure that may be transient) holds for both. A local transaction is treated the same: a hole
    * in its own state is no more the user's fault than it is the peer's, and it can be sent again.
    */
  /** The node-fault verdicts of one debtor at one head that are free (B-858 S3, review K4): two, as a transaction gets
    * two attempts; each further one is charged the floor. FUKUII POLICY: go-ethereum charges a state-read failure after
    * an executed attempt the flat throttle, and fukuii none for the first two.
    */
  private[transactions] val FreeNodeFaultsPerHead: Int = 2

  /** The tickets of frame evaluation jobs ([[FrameEvaluationQueue.start]], B-892), drawn process-wide (beacon's review
    * N2): a completion that comes back to a restarted pool from a job of its previous incarnation carries a ticket no
    * job of the new one holds, so it cannot release the slot of a new job of the same hash or decide its transaction.
    */
  private val frameTicketSource = new java.util.concurrent.atomic.AtomicLong(0L)

  private[transactions] def nextFrameTicket(): Long = frameTicketSource.incrementAndGet()

  /** Whether `why` refuses a peer's frame transaction for the pool's state at that moment, which another block or
    * another transaction leaving the pool can undo, and which a relayer cannot see: such a refusal is not remembered
    * ([[refusedFrames]]), so that a later announcement of the transaction is fetched again (B-893, B-909). One rule at
    * every stage a peer's frame transaction meets the pool's rules: its delivery's dry run, its verdict and the
    * re-stamp when it starts. Each refusal is still charged as before at the stage that meets it
    * ([[FrameEvaluationConfig.admissionCharge]]); the redispatch dry run remembers and counts nothing, as before.
    *
    * Flood control takes each, at a delivery and at a verdict, as [[TxFloodControl.Outcome.Deferred]], as a full queue
    * is: toward the peer's throttle, never its disconnect (herald's review W1). A relay cannot see this node's pool, so
    * every honest announcer of a still-exposed transaction meets the same refusal; not counting it at all would make
    * the re-fetch free.
    *
    * `FrameSignerCap` is left out although it is as momentary: it is found only after the simulation, at the verdict,
    * so forgetting it would let each re-announcement cost a full evaluation for the floor charge (beacon's review N1).
    *
    * go-ethereum's tx fetcher (hegota-devnet-0 @ 94a7e8fa, `eth/fetcher/tx_fetcher.go` `handleAddErrors`) keeps only
    * `ErrUnderpriced`, `ErrReplaceUnderpriced` and `ErrTxGasPriceTooLow` in its `underpriced` set; framepool returns
    * for these:
    *   - the payer's exposure: `core.ErrInsufficientFunds` (`checkPayer`);
    *   - the paymaster cap and a delegated sender's in-flight limit: `txpool.ErrInflightTxLimitReached`;
    *   - the sender's pending frame transaction at another nonce: `ErrSenderPending` (`checkReplacement`);
    *   - another subpool's reservation: `txpool.ErrAlreadyReserved`.
    *
    * Still remembered, as go-ethereum keeps them: the frame capacity (`capacityVictims`: `ErrUnderpriced`) and an
    * underpriced replacement; and, as fukuii's policy for a frame transaction, the state rules (a nonce, a balance, the
    * expiry), the static rules and the claims. The type gate is not in this rule: at a delivery it is the peer's (it
    * sent a type this node's head does not take, counted and remembered as any fork rule), and at the re-stamp
    * ([[restampForgets]]) and the verdict (the stale-rules drop) it is this node's wait, forgotten and uncounted.
    *
    * None of them asks another announcer: the state that refused it holds still, so an announcer asked now would
    * deliver into the same refusal. A forgotten refusal costs this node one more fetch and dry run per announcement (no
    * claim is verified before the dry run passes), each deferred-counted against the peer that delivered it.
    */
  private[transactions] def momentaryPoolRefusal(why: TxAdmission.Rejection): Boolean =
    import TxAdmission.Rejection.*
    why match
      case _: FramePayerExposure | _: FramePaymasterCap                  => true
      case FrameSenderPending | InflightTxLimitReached | AlreadyReserved => true
      case PoolFull                                                      => true
      case _                                                             => false

  /** Whether a refusal at the dispatch-time re-stamp (a job read again at the head it starts at, or against a pool that
    * moved while it waited, B-858 S3, B-889) is forgotten (B-893): a [[momentaryPoolRefusal]], or the type gate at a
    * head across the fork (`ErrTxTypeNotSupported`), which the queue's wait caused, as the verdict's stale-rules drop
    * leaves it unremembered too.
    */
  private[transactions] def restampForgets(why: TxAdmission.Rejection): Boolean =
    momentaryPoolRefusal(why) || why.isInstanceOf[TxAdmission.Rejection.TypeNotSupported]

  /** The other announcers of a parked frame transaction kept for it (B-858 S3): asked, in announcement order, when the
    * intake leaves it undelivered at unpark. Four, so that a parked hash costs at most four peer ids more.
    */
  private[transactions] val ParkedAlternates: Int = 4

  /** FUKUII POLICY (B-858 review K2). How long a peer's frame transaction delivered while the pool is not reconciled
    * with its head is parked before it is dropped, unremembered. A window normally ends when the head's batch applies,
    * within a slot (12 s on Ethereum, about 13 s on ETC); a minute is five slots, so a few heads coalesced behind a
    * slow batch never drop one, while a pool left unreconciled by a failed batch and no new head does not keep a
    * delivery judged against a head a minute old. Dropped, it is fetched again from the next announcement.
    */
  private[transactions] val ParkedFrameMaxAge: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(1, scala.concurrent.duration.MINUTES)

  /** FUKUII POLICY (B-858 review K3). The most local frame submissions held, each waiting for the pool to reconcile
    * with its head, before a further one is refused retryably at once: one RPC caller's burst, not a queue.
    */
  private[transactions] val MaxHeldLocalSubmissions: Int = 16

  /** FUKUII POLICY (B-858 review K3). The longest a held local frame submission waits for the pool to reconcile: half
    * of the RPC's ask of the pool (`txPool.get-transaction-from-pool-timeout`, 60 s shipped,
    * `EthTxService.submitToPool`) and never more than this, so the answer, even a refusal, always reaches the caller
    * before its ask times out.
    */
  private[transactions] val HeldLocalMaxWait: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(10, scala.concurrent.duration.SECONDS)

  /** How many refused or evicted frame transaction hashes the pool remembers, and for how long, so that a peer's
    * announcement of one is not fetched again: go-ethereum's `maxTxUnderpricedSetSize` and `maxTxUnderpricedTimeout`
    * (eth/fetcher/tx_fetcher.go @ 94a7e8fa, hegota-devnet-0), the set its tx fetcher keeps for the same purpose.
    */
  private[transactions] val RefusedFrameMemory: Int = 32768

  /** The most sidecar bytes read back at once from the store at the start (B-1281). */
  private val RestoreBatchBytes: Long = 16L * 1024 * 1024

  /** How often a batch is tried again for which the head's state could not be read, though the head's is held. */
  private val MaxRestoreTries: Int = 5

  /** How long a transaction the pool had no room for is not fetched again (B-1281). FUKUII POLICY. */
  private[transactions] val RoomMemoryAge: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(2, "minutes")
  private[transactions] val RefusedFrameMemoryAge: scala.concurrent.duration.FiniteDuration =
    scala.concurrent.duration.FiniteDuration(5, scala.concurrent.duration.MINUTES)

  /** Pooled transactions that leave for another, each with why. */
  private type PoolVictims = Seq[(SignedTransactionWithSender, TxAdmission.Rejection)]

  sealed trait Command

  case class AddTransactions(signedTransactions: Set[SignedTransactionWithSender]) extends Command
  object AddTransactions:
    def apply(txs: SignedTransactionWithSender*): AddTransactions = AddTransactions(txs.toSet)

  case class AnnounceTransactions(signedTransactions: Seq[SignedTransaction], peerId: PeerId) extends Command

  /** Put a transaction in the pool, replacing any pooled transaction from the same sender with the same nonce, with no
    * pool-state check. Local submission goes through [[SubmitLocalTransaction]] instead.
    *
    * `blobTxRawBytes` is stored as the transaction's sidecar UNVERIFIED: no shape check, no KZG proof. The payload
    * build serves a stored version-1 sidecar's cell proofs as they are (B-910), so this command must never be reachable
    * from a peer or an RPC caller. Its only senders are the specs, which hand it shape-only sidecars; hence
    * `private[transactions]`. It applies no pool rule either: it bypasses the subpool reservation (B-907) and the
    * verified-sidecar invariant, so it stays test-only.
    */
  private[transactions] case class AddOrOverrideTransaction(
      signedTransaction: SignedTransaction,
      blobTxRawBytes: Option[ByteString] = None
  ) extends Command

  /** Pool a peer's blob transaction of which this node holds only some cells, verified. For the specs: nothing makes
    * one yet.
    */
  private[transactions] case class AddSampledTransaction(
      stx: SignedTransactionWithSender,
      held: BlobHolding.Sampled
  ) extends Command

  /** A locally submitted transaction (eth_sendRawTransaction, eth_sendTransaction, personal_sendTransaction, GraphQL
    * sendRawTransaction) that passed [[TxAdmission.validateLocal]] against `head`. The pool applies its own rules
    * against what it holds ([[TxAdmission.poolRejection]]: already known, overdraft, delegation limit, replacement
    * price bump; on ETC only a replacement's price bump and overdraft, B-880) and, if they pass, adds it as
    * [[AddOrOverrideTransaction]] does. The reply is the refusal, or `Right` once the transaction is pooled;
    * go-ethereum holds the pool lock across the same check and insert.
    *
    * @param account
    *   the sender's account in `head`'s state, as admission read it
    * @param frameDependencies
    *   for a frame transaction whose prefix admission simulated, the dependency set it recorded: the pool keeps it, and
    *   counts the prefix's EIP-8151 signers against their pending limit (spec 033 T007 P7)
    */
  case class SubmitLocalTransaction(
      signedTransaction: SignedTransaction,
      sender: Address,
      account: Account,
      head: BlockHeader,
      blobTxRawBytes: Option[ByteString],
      replyTo: ActorRef[Either[TxAdmission.Rejection, Unit]],
      frameDependencies: Option[FramePrefixSimulator.Dependencies] = None
  ) extends Command

  private case class NotifyPeers(signedTransactions: Seq[SignedTransactionWithSender], peers: Seq[Peer]) extends Command

  // Bridges Classic peerEventBus PeerEvent messages into the typed Command stream via a messageAdapter.
  // The Classic bus delivers raw PeerEvent values; the typed ActorAdapter would ClassCastException trying
  // to coerce them to Command, so we wrap them here (same pattern as SignedTransactionsFilterActor).
  // Public so tests can inject peer events directly without standing up a real peerEventBus.
  case class WrappedPeerEvent(event: PeerEvent) extends Command

  // Typed ask (used by EngineApiService, BlockchainHostActor — in-scope callers):
  case class GetPendingTransactionsReq(replyTo: ActorRef[PendingTransactionsResponse]) extends Command

  /** A peer's GetPooledTransactions (BlockchainHostActor forwards it): answer `peerId` with the pooled txs among
    * `hashes`, in request order. The pool answers because it knows the peer's protocol version: on eth/72 a blob tx is
    * served without its blobs (EIP-8070), on every earlier version with them.
    */
  case class ServePooledTransactions(requestId: BigInt, hashes: Seq[ByteString], peerId: PeerId) extends Command

  /** The network forms (full sidecars) the pool holds for the blob transactions among `hashes`: what answers an eth/72
    * GetCells. A blob-carrying frame transaction's is left out, as it is from every reply to a peer (B-901).
    */
  case class GetBlobSidecarsReq(hashes: Seq[ByteString], replyTo: ActorRef[BlobSidecarsResponse]) extends Command

  /** Those held whole, and those held in part. */
  case class BlobSidecarsResponse(
      networkForms: Map[ByteString, ByteString],
      sampled: Map[ByteString, BlobHolding.Sampled] = Map.empty
  )

  /** A blob tx an eth/72 peer delivered without its blobs, held while its cells are fetched (EIP-8070). */
  private[transactions] case class BloblessTx(
      stx: SignedTransactionWithSender,
      form: ByteString,
      sidecar: BlobSidecar
  )

  private def blobCount(stx: SignedTransactionWithSender): Int = stx.tx.tx match
    case bt: com.chipprbots.ethereum.domain.BlobTransaction => bt.blobVersionedHashes.size
    case _                                                  => 0

  /** The sidecar in a blob tx's network form, or why there is none to read. */
  private def parseSidecar(form: ByteString): Either[String, BlobSidecar] =
    try BlobSidecar.fromNetworkForm(form.toArray)
    catch case scala.util.control.NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  /** A blob tx delivered or rebuilt whole: `form` is its network form. With `cells`, which came from several peers, its
    * blobs are yet to be put into it; or, with `sample`, it is to be held without them.
    */
  private[transactions] case class WholeBlobTx(
      stx: SignedTransactionWithSender,
      form: ByteString,
      cells: Map[Int, BlobFetchPlanner.Given] = Map.empty,
      sample: Option[scala.collection.immutable.BitSet] = None
  ):
    /** The length of the form with its blobs. */
    def bytes: Long = form.length + (if cells.isEmpty then 0L else blobCount(stx).toLong * BlobCells.BlobSize)

  /** What the cheap checks of a reply's blob txs found: the txs that can be admitted now (none of them a blob tx whose
    * proofs are yet to be verified), those, the blob-less ones whose cells are to be fetched, and, if one failed a rule
    * that drops the peer, why.
    */
  private[transactions] case class SidecarsChecked(
      kept: Seq[SignedTransactionWithSender],
      toVerify: Seq[WholeBlobTx],
      needCells: Seq[BloblessTx],
      violation: Option[String]
  )

  private[transactions] case class SidecarVerified(
      job: SidecarVerifier.Job,
      result: Try[SidecarVerifier.Verdict]
  ) extends Command

  /** What a blob adds to the announced size of its tx, and what it adds (its commitment and 128 cell proofs) where the
    * tx is announced without its blobs, on eth/72.
    */
  private val AnnouncedBytesPerBlob: Int = 131072
  private val AnnouncedBytesPerBlobless: Int = 129 * 48

  /** How long a blob tx is left to the peers that have all its cells, before it is put together from those that have
    * some (in milliseconds, project policy): the proofs of the former were all checked, those of the latter only in
    * part.
    */
  private val PartsDelay: Long = 2000L

  /** Of how many blob txs held in part more is asked at one [[FetchTimeoutTick]], and how long until it is asked again
    * of one that nobody gave (in milliseconds): project policy, so that a change of role does not displace new txs.
    */
  private val MoreAskedAtOnce: Int = 8
  private val MoreAskedAgain: Long = 60000L
  private val GuessedHolders: Int = 3

  /** Those of `wanted` to ask more of at `now`, by when each was last `asked` for: never asked for first, and then the
    * longest ago, so that those nobody has do not stand before the others.
    */
  private[transactions] def moreDue(
      wanted: Iterator[ByteString],
      asked: Map[ByteString, Long],
      now: Long
  ): Vector[ByteString] =
    wanted
      .map(hash => hash -> asked.get(hash))
      .filter((_, at) => at.forall(_ + MoreAskedAgain <= now))
      .toVector
      .sortBy((_, at) => at.getOrElse(Long.MinValue))
      .take(MoreAskedAtOnce)
      .map(_._1)

  /** The limits of the fetches of blob txs' cells ([[BlobFetchPlanner]]). */
  private[transactions] def cellFetchLimits(requestTimeout: FiniteDuration): BlobFetchPlanner.Limits =
    BlobFetchPlanner.Limits(
      hashesPerRequest = MaxTxsPerCellRequest,
      requestMillis = requestTimeout.toMillis
    )

  /** The most txs one GetCells asks about. A reply is bounded by the responder's soft limit (go-ethereum: about 1024
    * cells, which is less than three six-blob txs' data cells), so a reply to a big request is cut short and the rest
    * is asked again.
    */
  private[transactions] val MaxTxsPerCellRequest: Int = 16

  /** How many transactions the pool holds, without copying them (B-196). */
  case class GetPoolSizeReq(replyTo: ActorRef[PoolSize]) extends Command

  /** @param size
    *   every pooled transaction
    * @param blobs
    *   the pooled blob transactions
    * @param capacity
    *   the slots of 32 KiB the pool holds (`tx-pool-size`), blob transactions not counted; most transactions take one
    */
  case class PoolSize(size: Int, blobs: Int, capacity: Int)

  /** The hashes the pool keeps frame bookkeeping for (spec 033 T007 P7): those with a prefix dependency set, and those
    * with EIP-8151 signer uses. Read by the pool's specs, to show that no entry outlives its transaction or is left by
    * one that was refused.
    */
  private[transactions] case class GetFrameBookkeepingReq(replyTo: ActorRef[FrameBookkeeping]) extends Command

  /** @param revalidating
    *   a head's batch is running or waiting ([[FrameRevalidation]]); frame transactions are not admitted meanwhile
    *   (B-858 review W1)
    * @param unreconciled
    *   the last batch failed, and none has applied since; frame transactions are not admitted either
    * @param heldVerdicts
    *   peers' verdicts held until the pool is reconciled
    * @param nodeFaults
    *   hashes held apart for a node fault at the pool's head (review K4)
    */
  private[transactions] case class FrameBookkeeping(
      dependencies: Set[ByteString],
      signerUses: Set[ByteString],
      revalidating: Boolean = false,
      unreconciled: Boolean = false,
      heldVerdicts: Int = 0,
      nodeFaults: Int = 0,
      // evaluation jobs under way, their slots taken (B-908 review)
      framesInFlight: Int = 0
  )

  // Legacy Classic case object — NOT a Command — used only by the Classic bridge actor in NodeBuilder
  // which translates it to GetPendingTransactionsReq for out-of-scope callers.
  case object GetPendingTransactions

  /** @param blobTxNetworkBytes
    *   the network forms of the blob transactions held whole
    * @param sampled
    *   the blob transactions held in part, which no block can be built with
    * @param slots
    *   how much of `tx-pool-size` is taken
    */
  case class PendingTransactionsResponse(
      pendingTransactions: Seq[PendingTransaction],
      blobTxNetworkBytes: Map[ByteString, ByteString] = Map.empty,
      sampled: Set[ByteString] = Set.empty,
      slots: Int = 0
  )

  case class RemoveTransactions(signedTransactions: Seq[SignedTransaction]) extends Command

  /** A payload build left out the pooled frame transaction `hash` because its frames did not approve payment on
    * `parent` (`FrameTxExecutor.execute` returned `Left`: EIP-8141 "Replacement and Eviction", unpaid validation work).
    * Told by the proposer, which never changes the pool itself; the pool counts the distinct parents and evicts the
    * transaction at `txPool.frame-unpaid-builds` (B-878).
    */
  case class FrameBuildUnpaid(hash: ByteString, parent: ByteString) extends Command

  /** A payload build included the pooled frame transactions `hashes`: their frames approved payment, so the unpaid
    * builds counted for them ([[FrameBuildUnpaid]]) are no longer consecutive and are forgotten. Told by the proposer
    * after the build, which it does not change.
    */
  case class FrameBuildPaid(hashes: Set[ByteString]) extends Command

  /** The head moved (B-253, [[TxPoolReset]]): go-ethereum's `LegacyPool.reset`, as one step of the pool so that no
    * other message sees half of it. The transactions of the blocks moved onto (`included`, one entry per block) leave
    * the pool; the nonce gate of every sender concerned is rebuilt from what the pool still holds, as go-ethereum
    * rebuilds its noncer from the new head's state; then `reinject`, the moved-off transactions the new chain does not
    * include, is admitted against the new head's state, as a peer's transactions are.
    */
  case class HeadReset(included: Seq[Seq[SignedTransaction]], reinject: Seq[SignedTransaction]) extends Command

  case class PendingTransaction(
      stx: SignedTransactionWithSender,
      addTimestamp: Long,
      receivedFromLocalSource: Boolean = false
  )

  case object ClearPendingTransactions extends Command

  /** What the store holds from an earlier run (B-1281). */
  final private case class BlobsStored(result: Try[Vector[BlobPoolStore.Stored]]) extends Command

  /** That, in batches to be read, and the hashes of what is not worth reading. */
  final private case class BlobsSorted(result: Try[(Vector[Vector[StoredBlobTx]], Vector[ByteString])]) extends Command

  final private case class BlobsRead(
      batch: Vector[StoredBlobTx],
      result: Try[Vector[(ByteString, BlobPoolStore.Entry)]]
  ) extends Command

  final private case class StoredBlobTx(stx: SignedTransactionWithSender, local: Boolean, arrival: Long, bytes: Int)

  /** Periodic: move GetPooledTransactions requests a peer has not answered in time to another announcer. */
  private case object FetchTimeoutTick extends Command

  /** The cells the consensus client keeps of every blob (engine_forkchoiceUpdatedV4's custodyColumns, a mask as in
    * [[BlobCells.indices]]). Until it says, and where it keeps none, every blob tx is fetched whole.
    */
  case class BlobCustody(columns: ByteString) extends Command

  /** The consensus client asked for a payload: this node builds blocks, for which it needs the blobs. From here on,
    * until it is started again, every blob tx is fetched whole, and those held in part are made whole.
    */
  case object BuildsBlocks extends Command

  // Sent to PTM by SignedTransactionsFilterActor once sender recovery completes
  case class ProperSignedTransactions(signedTransactions: Set[SignedTransactionWithSender], peerId: PeerId)
      extends Command

  /** The claims of a peer's frame transaction, verified off the pool actor ([[FrameEvaluation]], B-871): `result` is
    * the evaluator's verdict, or why the evaluator could not run it. `ticket` is the one its start was given: a result
    * whose job the watchdog gave up meanwhile is ignored (B-892).
    */
  final private[transactions] case class FrameClaimsEvaluated(
      job: FrameEvaluation.Job,
      result: Try[FrameEvaluation.Verdict],
      ticket: Long
  ) extends Command

  /** What `peer`'s debtor owes for frame validation, and what the node owes, in nanoseconds. Read by the pool's specs.
    */
  private[transactions] case class GetFrameDebtReq(peer: PeerId, replyTo: ActorRef[(Long, Long)]) extends Command

  /** A head's revalidation of the pooled frame transactions, run off the pool actor ([[FrameRevalidation]], B-858 S5):
    * the batch `id` the incarnation `incarnation` of the pool started, and its result, or why it failed. A supervised
    * restart keeps the actor's address, so a reply to an earlier incarnation can reach a later one: it is recognised by
    * `incarnation` and ignored (B-858 review N1).
    */
  final private[transactions] case class FrameRevalidated(
      incarnation: AnyRef,
      id: Long,
      result: Try[FrameRevalidation.Result]
  ) extends Command

  def apply(
      txPoolConfig: TxPoolConfig,
      peerManager: ActorRef[PeerManagerActor.Command],
      networkPeerManager: ActorRef[NetworkPeerManagerActor.Command],
      peerEventBus: ActorRef[PeerEventBusCommand],
      pendingTxTopic: ActorRef[Topic.Command[NewPendingTransaction]],
      blockchainReader: com.chipprbots.ethereum.domain.BlockchainReader = null,
      readsState: Boolean = false,
      chainConfig: BlockchainConfig = Config.blockchains.blockchainConfig,
      txGossipGate: TxGossipGate = TxGossipGate.alwaysOpen,
      metrics: TxPoolMetrics = TxPoolMetrics.Node,
      blobMetrics: BlobMetrics = BlobMetrics.Node,
      // The code store, for the rules on a sender's code: read at a peer's admission for a sender with code, on every
      // chain (TxAdmission.senderCodeRejection, B-859), and at each head reset where EIP-7851 is active
      // (TxAdmission.ecdsaDisabledRejection, B-844).
      // NodeBuilder passes the node's; a pool built without it reads no code, as one built without state reads none.
      codeByHash: CodeHash => Option[ByteString] = _ => None,
      // The simulation of an EIP-8141 validation prefix that runs code (spec 033 T007 P5): for a frame transaction a
      // reorganisation takes back, and at each head reset for the pooled ones. NodeBuilder passes the node's; a pool
      // built without it takes no such transaction back and evicts a pooled one at the next head.
      framePrefixSimulator: Option[FramePrefixSimulator] = None,
      // The pool's capacity for frame transactions, in slots of FrameSlotSize bytes (slice P6); a spec lowers it.
      frameSlots: Int = FrameSlots,
      // The clock the pool reads, in epoch milliseconds: when a request was sent, and so when it times out; when a tx
      // was pooled (`addTimestamp`), and so when a peer's tx ages out (B-712); how far a peer's frame validation debt
      // has decayed (B-871). A spec moves it by hand, so that a request times out, a tx ages out, or a debt decays, when
      // the spec says and not when a thread gets to it.
      clock: () => Long = () => System.currentTimeMillis(),
      // Where a peer's frame transaction has its proof claims verified, off this actor (B-871). None: on threads of the
      // pool's own (`txPool.frame-evaluation.parallelism`), started at the first frame transaction a peer sends and
      // stopped with the pool. A spec passes one it completes by hand.
      frameClaimEvaluator: Option[FrameClaimEvaluator] = None,
      // The executor the pool makes for its own evaluator, from `parallelism` (B-871); a spec records what it makes.
      frameExecutor: Int => java.util.concurrent.ExecutorService = FrameClaimEvaluator.newExecutor,
      // Where a head's revalidation of the pooled frame transactions runs, off this actor (B-858 S5). None: on one
      // daemon thread of the pool's own (batches are serialised), apart from the claim verifiers', started at the first
      // head with a frame transaction pooled and stopped with the pool. A spec passes one it runs by hand.
      frameRevalidationExecutor: Option[ExecutionContext] = None,
      // The draw behind the flood control's throttle (B-873): uniform in [0, bound). A spec fixes it.
      floodRandom: Int => Int = bound => java.util.concurrent.ThreadLocalRandom.current().nextInt(bound),
      // The pool's sidecar check of a peer's blob tx, KZG proofs included (TxAdmission.peerSidecarRejection, B-910).
      // None: that check. A spec wraps it to count how often a sidecar is verified.
      peerSidecarCheck: Option[
        (com.chipprbots.ethereum.domain.Transaction, Option[BlobSidecar], Timestamp) => Option[TxAdmission.Rejection]
      ] = None,
      // Where the proofs of a peer's blob txs are verified, off this actor (B-1281). None: on threads of the pool's own
      // (`txPool.blob-verify-threads`), started at the first such tx and stopped with the pool. A spec passes one it
      // runs by hand.
      sidecarExecutor: Option[ExecutionContext] = None,
      // The blobs of the pooled transactions by versioned hash, written here and read by the Engine API (B-1281).
      blobIndex: BlobIndex = new BlobIndex,
      // The number of the last finalized block, once a consensus client has named one: the sidecars of the transactions
      // included up to it are not kept (B-1281).
      finalizedNumber: () => Option[BigInt] = () => None,
      // Where the pooled blob transactions are written for the next start (B-1281). None: they do not survive one.
      blobStore: Option[BlobPoolStore] = None,
      // Of a hundred blob transactions, how many are fetched whole; of the others only some cells are (EIP-8070, the
      // sampler role, B-1281). Not to be lowered yet: a node that builds blocks needs them whole.
      blobFullFetchPercent: Int = 100
  ): Behavior[Command] = Behaviors.setup { context =>

    given blockchainConfig: BlockchainConfig = chainConfig

    // The chain head's timestamp. The pool admits a transaction under the rules of the fork active at the head, as
    // go-ethereum's pool does (txpool.ValidateTransaction against pool.currentHead). The stateless filter reads it
    // only on ETH-family chains. Genesis rules (timestamp 0) when there is no head to read: a pool built without a
    // reader, as some specs build one, or storage that holds no best block yet.
    def headTimestamp(): Timestamp =
      Option(blockchainReader).flatMap(_.getBestBlockHeader).map(_.unixTimestamp).getOrElse(Timestamp.Zero)

    // The peers the flood control leaves alone: the operator's trusted and maintained peers that are connected, by
    // connection id. Written on this actor, read on the filter actor's thread, so an atomic snapshot (B-873).
    val exemptPeers = new java.util.concurrent.atomic.AtomicReference[Set[PeerId]](Set.empty)
    // Per-peer flood control, shared with the filter actor (B-873).
    val flood = new TxFloodEnforcer(
      new TxFloodControl(txPoolConfig.floodControl, clock, floodRandom, peerId => exemptPeers.get.contains(peerId)),
      metrics,
      (peerId, reason) => peerManager ! PeerManagerActor.DisconnectPeerFireAndForgetCmd(peerId, reason)
    )

    // Spawn STFA as a child with a bounded mailbox (backpressure from network layer)
    context.spawn(
      SignedTransactionsFilterActor(
        context.self,
        peerEventBus,
        () => headTimestamp(),
        peerId => peerManager ! PeerManagerActor.DisconnectPeerFireAndForgetCmd(peerId),
        () => txGossipGate.acceptTxs,
        blockchainConfig,
        flood
      ),
      "stfa",
      MailboxSelector.bounded(50000)
    )

    // Message adapter: bridges Classic PeerEvent → typed WrappedPeerEvent Command.
    // We subscribe to the Classic peerEventBus using this adapter's Classic ref as the sender,
    // so the bus delivers PeerEvent values to the adapter, which wraps and routes them as Commands.
    val peerEventAdapter: ActorRef[PeerEvent] =
      context.messageAdapter[PeerEvent](WrappedPeerEvent.apply)

    // Subscribe to peer events via the peerEventBus
    peerEventBus ! SubscribeCmd(SubscriptionClassifier.PeerHandshaked, peerEventAdapter)
    peerEventBus ! SubscribeCmd(
      SubscriptionClassifier.PeerDisconnectedClassifier(
        com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector.AllPeers
      ),
      peerEventAdapter
    )
    // The operator's maintained and trusted peers, which flood control leaves alone (B-873)
    peerEventBus ! SubscribeCmd(SubscriptionClassifier.MaintainedPeersClassifier, peerEventAdapter)
    peerEventBus ! SubscribeCmd(SubscriptionClassifier.TrustedPeersClassifier, peerEventAdapter)
    // Subscribe to NewPooledTransactionHashes and PooledTransactions for tx pool protocol
    peerEventBus ! SubscribeCmd(
      SubscriptionClassifier.MessageClassifier(
        Set(Codes.NewPooledTransactionHashesCode, Codes.PooledTransactionsCode, Codes.CellsCode),
        com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector.AllPeers
      ),
      peerEventAdapter
    )

    /** stores information which tx hashes are "known" by which peers; bounded by size and age (see
      * [[KnownTransactions]])
      */
    val knownTransactions = new KnownTransactions(txPoolConfig.knownTxMaxEntries, txPoolConfig.knownTxTtl)

    /** The frame transactions (EIP-8141) this pool refused from a peer, or evicted at a head reset: not fetched again
      * when announced again, never announced or served (they are not pooled). See [[RefusedHashes]].
      */
    val refusedFrames = new RefusedHashes(RefusedFrameMemory, RefusedFrameMemoryAge, clock)

    /** The other transactions a peer delivered that this pool refused for a reason that stays true
      * ([[TxFloodControl.remembered]]): not fetched again when announced again, so the node does not fetch what it will
      * refuse and then count the refusal against the next honest peer that answers (B-884). Same bound and lifetime as
      * [[refusedFrames]]. Cleared with the pool and when a reorganisation reinjects transactions, which can make a used
      * nonce usable again. A refusal that is this node's own, or that the chain's progress can undo (a nonce too far
      * ahead, a balance, a full pool, a fork not yet active), is not remembered.
      */
    val refusedTxs = new RefusedHashes(RefusedFrameMemory, RefusedFrameMemoryAge, clock)

    /** Transactions evicted or refused for want of room (B-1281, B-1344): not fetched again for [[RoomMemoryAge]].
      * Cleared as [[refusedTxs]] is.
      */
    val roomless = new RefusedHashes(RefusedFrameMemory, RoomMemoryAge, clock)

    /** The accounts of the pooled transactions' senders, as read at their admission and at the heads since
      * ([[settleSenders]]), the least recently read first.
      */
    var senderFunds: VectorMap[Address, BlobEviction.Funds] = VectorMap.empty

    /** A peer's frame transactions have their proof claims verified off this actor, and a peer is charged for those
      * whose claims do not hold ([[FrameEvaluation]], B-871). The executor is made only for a frame transaction that
      * passed the type gate, so only where type 0x06 is active: on every shipped chain config none is started.
      */
    val frameConfig: FrameEvaluationConfig = txPoolConfig.frameEvaluation
    val frameDebt = new FrameDebt(frameConfig, clock)
    val frameQueue = new FrameEvaluationQueue(frameConfig)

    /** The threads of [[claimEvaluator]] when the pool made them itself; shut down when the pool stops or restarts. */
    var ownFrameExecutor: Option[java.util.concurrent.ExecutorService] = None

    /** [[claimEvaluator]] once made; replaced when the watchdog replaces the pool's own executor (B-908). */
    var claimEvaluatorNow: Option[FrameClaimEvaluator] = frameClaimEvaluator

    /** An evaluator on a new executor of the pool's own, which becomes [[ownFrameExecutor]]. */
    def ownClaimEvaluator(): FrameClaimEvaluator =
      val executor = frameExecutor(frameConfig.parallelism)
      ownFrameExecutor = Some(executor)
      FrameClaimEvaluator.onExecutor(
        ExecutionContext.fromExecutorService(executor),
        // B-858: a prefix that runs code is simulated in the job, off this actor. Unreachable while a peer's such
        // prefix is refused at intake (`frameSimulationRejection`): every job the pool makes runs no code
        simulate = framePrefixSimulator.fold(FrameClaimEvaluator.noSimulation)(FrameClaimEvaluator.simulation(_))
      )

    /** The evaluator a spec passed, or one on `frameConfig.parallelism` daemon threads of the pool's own, made at the
      * first frame transaction a peer sends, and made again on a new executor when the watchdog gives a job up
      * ([[replaceOwnFrameExecutor]], B-908). The pool never has more than that many verifications running
      * ([[FrameEvaluationQueue.next]]), so its executor's own queue stays empty while its threads finish their jobs.
      */
    def claimEvaluator: FrameClaimEvaluator =
      claimEvaluatorNow.getOrElse {
        val made = ownClaimEvaluator()
        claimEvaluatorNow = Some(made)
        made
      }

    /** How many times this incarnation replaced its own executor ([[MaxFrameExecutorReplacements]], B-908). */
    var frameExecutorReplacements: Int = 0

    /** Watchdog rounds in a row that gave a job up with every slot taken, no verdict back on time since
      * ([[WedgedGiveUps]], B-908).
      */
    var wedgedGiveUps: Int = 0

    /** The dependency set of each pooled frame transaction whose prefix was simulated (EIP-8141 "Acceptance Algorithm"
      * step 7), by hash: at a new head it is simulated again only if the head changed what the set records
      * ([[revalidateFrameTxs]]). Local submission simulates outside the pool and hands its set over with the
      * transaction ([[SubmitLocalTransaction]], since slice P7); a pooled one without an entry is simulated at the next
      * head, and its set recorded then. Entries of transactions no longer pooled are dropped at each revalidation.
      */
    var frameDependencies: Map[ByteString, FramePrefixSimulator.Dependencies] = Map.empty

    /** This incarnation of the pool: a reply a batch of an earlier incarnation sends (a supervised restart keeps the
      * actor's address) is recognised by it and ignored (B-858 review N1).
      */
    val incarnation: AnyRef = new Object

    /** The id of the last batch this incarnation started. */
    var revalidationIds: Long = 0L

    /** The batch running off the actor, if any: at most one ([[FrameRevalidation]], serialised as go-ethereum's
      * `Reset`), with the signer uses each of its transactions had when it was snapshotted.
      */
    var runningBatch: Option[(FrameRevalidation.Batch, Map[ByteString, Set[FrameSignerLimit.SignerUse]])] = None

    /** The head whose batch waits for the running one: the latest only (a newer head replaces it). */
    var waitingHead: Option[BlockHeader] = None

    /** The last batch failed and none has applied since: the pool is not reconciled with its head. */
    var unreconciled: Boolean = false

    /** The head of the last [[HeadReset]] the pool handled, and the recent ones by hash, so that a batch decided at an
      * older head is applied only if that head is on the chain of the pool's head (B-858 review W4).
      */
    var resetHead: Option[BlockHeader] = None
    var recentHeads: VectorMap[ByteString, BlockHeader] = VectorMap.empty

    /** Peers' verdicts that came back while the pool was not reconciled, applied once it is (B-858 review W1). At most
      * `frameConfig.parallelism`: no job is dispatched while the pool is not reconciled.
      */
    var heldVerdicts: Vector[(FrameEvaluation.Job, Try[FrameEvaluation.Verdict])] = Vector.empty

    /** Whether `hash`'s verdict is held (herald W4): known, so that no other copy is fetched or parked beside it. At
      * most `parallelism` are held.
      */
    def heldVerdict(hash: ByteString): Boolean = heldVerdicts.exists(_._1.hash == hash)

    /** While a verdict's transaction is decided again ([[onFrameClaimsEvaluated]]): why each frame transaction was
      * refused, so that the refusal is charged by its kind ([[FrameEvaluationConfig.admissionCharge]], B-858 S4).
      */
    var verdictRefusals: Option[scala.collection.mutable.Map[ByteString, TxAdmission.Rejection]] = None

    /** While a verdict whose head moved is decided again: its hash, which a refusal then neither counts against the
      * peer nor remembers (B-858 review W6).
      */
    var verdictUncounted: Option[ByteString] = None

    /** While a verdict's transaction is decided again at the head its job ran against: its hash and the dependency set
      * the job's simulation recorded at that head (B-858 S3), which [[frameSimulationRejection]] takes in place of a
      * simulation on this actor, so that the EIP-8151 signer cap counts it as it counts a local transaction's.
      */
    var verdictDependencies
        : Option[(ByteString, FramePrefixSimulator.Dependencies, com.chipprbots.ethereum.domain.BlockHash)] = None

    /** Set when [[admit]], deciding a verdict, read another head than the job's (beacon N1). */
    var verdictHeadMoved: Boolean = false

    /** While the dry run before a peer's evaluation job reads its transactions (B-858 S3): a prefix that runs code is
      * simulated in the job, not here. Outside it and [[verdictDependencies]], a peer's prefix that runs code is
      * refused: the pool holds one only when it has a dependency set for it at the pool's head.
      */
    var framePeerDryRun: Boolean = false

    /** While a queued job is read again at dispatch ([[restampAt]], B-893): its hash, and the refusal it met there, if
      * any. A refusal of that hash there is remembered only where [[restampForgets]] says so.
      */
    var restamping: Option[ByteString] = None

    /** While a peer's frame transactions meet the pool's rules at their delivery's dry run or at their verdict: their
      * hashes. A [[momentaryPoolRefusal]] of one of them is counted and charged, and not remembered (B-909).
      */
    var judgingPeerFrames: Set[ByteString] = Set.empty
    var restampRefusal: Option[TxAdmission.Rejection] = None

    /** A peer's frame transaction pooled with a short lifetime (B-858 S3, `expiry-charge-window`): whom its delivery is
      * charged to, what its evaluation measured (every attempt), and the admission head's timestamp. Charged once if
      * the head's revalidation evicts it as expired; dropped by the removal listener however else it leaves.
      */
    final case class ExpiryDebt(debtor: String, measuredNanos: Long, admittedAt: BigInt)
    val peerExpiries = scala.collection.mutable.HashMap.empty[ByteString, ExpiryDebt]

    /** FUKUII POLICY (B-858 S3, `peer-expiry-margin`): a peer's frame transaction whose deadline is below `head`'s
      * timestamp plus the margin. None with the margin 0, or for a transaction without an expiry verifier frame.
      */
    def peerExpiryRejection(ft: FrameTransaction, head: BlockHeader): Option[TxAdmission.Rejection] =
      val margin = frameConfig.peerExpiryMarginSeconds
      if margin <= 0 then None
      else
        FramePoolAdmission.deadlineOf(ft).flatMap { deadline =>
          val now = BigInt(head.unixTimestamp.toLong)
          Option.when(deadline < now + margin) {
            metrics.frameExpiresSoon()
            TxAdmission.Rejection.FrameExpiresSoon(deadline, now, margin)
          }
        }

    /** A [[HeadReset]] found no head to read ([[frameHead]] None: the best block's body missing): the pool cannot say
      * which head it is reconciled with, so it is not, until a head's batch applies (B-858 review, beacon's second
      * reading: without this a batch decided at the previous head reopened the gate).
      */
    var headUnread: Boolean = false

    /** How many applied batches in a row left each pooled frame transaction undecided (B-858 review K1). */
    var frameUndecided: Map[ByteString, Int] = Map.empty

    /** The head whose batch was last said to be slower than the chain (a WARN once per such head). */
    var slowWarnedAt: Option[ByteString] = None

    /** A peer's frame transaction delivered while the pool was not reconciled (B-858 review K2): judged by the normal
      * intake once it is ([[frameGateOpened]]), against the reconciled head.
      */
    final case class ParkedFrame(
        stx: SignedTransactionWithSender,
        peer: PeerId,
        debtor: String,
        bytes: Long,
        at: Long,
        // its other announcers when it was parked, at most ParkedAlternates: the delivery forgets them, and one is
        // asked if the intake leaves it undelivered at unpark (B-858 S3)
        alternates: Seq[PendingAnnouncements.Announcement] = Nil
    )

    /** The parked frame transactions by hash, in arrival order; with the queue's own they stay within the queue's
      * bounds (`max-queued`, `max-queued-bytes`, `max-queued-per-peer`), so the window adds no memory beyond what the
      * queue already allows.
      */
    val parkedFrames = scala.collection.mutable.LinkedHashMap.empty[ByteString, ParkedFrame]
    var parkedBytes: Long = 0L
    val parkedBy = scala.collection.mutable.HashMap.empty[String, Int]

    /** A local frame submission held while the pool is not reconciled (B-858 review K3), and when it is answered with a
      * retryable refusal if the pool has not reconciled by then.
      */
    final case class HeldLocal(msg: SubmitLocalTransaction, deadline: Long)
    var heldLocals: Vector[HeldLocal] = Vector.empty
    val heldLocalWait: FiniteDuration = (txPoolConfig.getTransactionFromPoolTimeout / 2).min(HeldLocalMaxWait)

    /** Frame transactions whose evaluation was undecided for a reason of this node's (a node fault, B-858 review K4):
      * not fetched or judged again until a batch applies at a new head, which may find the hole healed. Uncounted and
      * uncharged; at most one evaluation per hash per head. Bounded as the frame capacity, oldest first.
      */
    val nodeFaultFrames = new RefusedHashes(FrameSlots, RefusedFrameMemoryAge, clock)

    /** Node-fault verdicts at the pool's head, by debtor, since the last applied batch (B-858 S3, the K4 remainder):
      * the first [[FreeNodeFaultsPerHead]] of a debtor are free, each further one is charged the floor. A peer that
      * finds the hole a node fault leaves can otherwise send new hashes into it at no cost. Cleared with
      * [[nodeFaultFrames]]; at most one entry per debtor that had a verdict at this head.
      */
    val nodeFaultsBy = scala.collection.mutable.HashMap.empty[String, Int]
    var nodeFaultsHead: Option[com.chipprbots.ethereum.domain.BlockHash] = None

    def clearNodeFaults(): Unit =
      nodeFaultFrames.clear()
      nodeFaultsBy.clear()

    /** Whether frame transactions may be admitted: the pool is reconciled with its head, no batch running or waiting,
      * and the last one applied (B-858 review W1; go-ethereum's `add` waits on `resetDone` and refuses with
      * `errUnreconciled`, `framepool/admission.go:142-209`). Non-frame transactions never consult it.
      */
    def frameGateOpen: Boolean = runningBatch.isEmpty && waitingHead.isEmpty && !unreconciled && !headUnread

    val sidecarQueue = new SidecarQueue(txPoolConfig.blobVerifyThreads)

    /** The threads of [[sidecarVerifier]] when the pool made them itself; shut down when the pool stops. */
    var ownSidecarExecutor: Option[java.util.concurrent.ExecutorService] = None

    /** Made at the first blob tx to verify, so never on a chain without Cancun. */
    lazy val sidecarVerifier: SidecarVerifier =
      val ec = sidecarExecutor.getOrElse {
        val executor = SidecarVerifier.newExecutor(txPoolConfig.blobVerifyThreads)
        ownSidecarExecutor = Some(executor)
        ExecutionContext.fromExecutorService(executor)
      }
      val check = peerSidecarCheck.getOrElse(
        (
            tx: com.chipprbots.ethereum.domain.Transaction,
            sidecar: Option[BlobSidecar],
            head: Timestamp
        ) => TxAdmission.peerSidecarRejection(tx, sidecar, head)
      )
      SidecarVerifier.onExecutor(ec)(job =>
        SidecarVerifier.judge(job)(sidecar => check(job.stx.tx.tx, Some(sidecar), job.head))
      )

    /** Peers with a blob tx left announced for want of room to verify it, in the order they are asked once there is
      * ([[resumeSidecars]]).
      */
    val awaitingRoom: scala.collection.mutable.LinkedHashSet[PeerId] = scala.collection.mutable.LinkedHashSet.empty

    /** Connected peers this pool has told the peer manager to disconnect over a blob tx: asked for nothing, and nothing
      * they deliver verified, until their PeerDisconnected.
      */
    var droppedPeers: Set[PeerId] = Set.empty

    /** Said once: every blob tx fails the same way on such a host. */
    var kzgUnavailableSaid: Boolean = false

    /** The threads of [[revalidationContext]] when the pool made them itself; shut down when the pool stops. */
    var ownRevalidationExecutor: Option[java.util.concurrent.ExecutorService] = None

    /** Where a head's revalidation batch runs: the context a spec passed, or one thread of the pool's own, made at the
      * first head with a frame transaction pooled. Never the claim verifiers' threads.
      */
    lazy val revalidationContext: ExecutionContext = frameRevalidationExecutor.getOrElse {
      val executor = FrameRevalidation.newExecutor()
      ownRevalidationExecutor = Some(executor)
      ExecutionContext.fromExecutorService(executor)
    }

    /** Raw network-wrapped bytes for EIP-4844 blob txs (txHash → 0x03||rlp([payload,blobs,commitments,proofs])). Needed
      * to replay the sidecar in PooledTransactions responses (EIP-4844 requirement).
      *
      * Holds a sidecar only while its transaction is in `pendingTransactions`: it is stored after the transaction is
      * admitted, and the cache's removal listener drops it on every way out of the pool. Insertion-ordered, which tells
      * [[BlobEviction]] who came last. It used to be filled for every blob tx a peer delivered, BEFORE admission, and
      * emptied only by the listener's eviction branch (which never fires for a tx that was never admitted): a node in
      * SNAP sync, rejecting every tx for want of state, grew it to 2.6 GB and was OOM-killed.
      *
      * INVARIANT (B-910): a sidecar stored here was verified, KZG proofs included, against its transaction's versioned
      * hashes and commitments; the payload build serves a version-1 sidecar's cell proofs from here as they are. Its
      * two writers, both through [[storeSidecar]]: [[admit]], with the forms a peer's reply brought, each checked by
      * [[verifySidecars]] first (skipped only for the very bytes already held, [[alreadyVerified]]); and
      * [[addOrOverride]], from [[SubmitLocalTransaction]] (checked by `TxAdmission.admitLocal` before it is sent: a
      * blob transaction's, and a blob-carrying frame transaction's, B-901) and from [[AddOrOverrideTransaction]], which
      * stores its bytes unverified and is for the specs only. A [[HeadReset]] admits again with the bytes that were
      * here before ([[includedBlobs]]), and [[restore]] with those of an earlier run, which its store read back whole
      * by their digest.
      */
    var blobHoldings: VectorMap[ByteString, BlobHolding] = VectorMap.empty

    def isSampled(hash: ByteString): Boolean = blobHoldings.get(hash).exists(_.fullForm.isEmpty)

    /** The network form of the pooled blob tx `hash`, if it is held whole. */
    def fullForm(hash: ByteString): Option[ByteString] = blobHoldings.get(hash).flatMap(_.fullForm)

    /** What the sidecars in `blobHoldings` count ([[BlobHolding.chargedBytes]]), kept within
      * `txPoolConfig.blobSidecarBudgetBytes`.
      */
    var blobSidecarBytes: Long = 0L

    /** Peer tx messages dropped because the node is not synced (see [[TxGossipGate]]). Only for periodic logging. */
    var ignoredWhileUnsynced: Long = 0L

    /** The pool by sender, with the authorities its set-code transactions name ([[PoolSenderIndex]]): written as a
      * transaction is pooled ([[putPooled]]) and dropped by the cache's removal listener, so declared ahead of it.
      */
    val senderIndex: PoolSenderIndex = new PoolSenderIndex

    /** When each pooled peer tx is due to age out, kept as [[senderIndex]] is. */
    val expiries: PoolExpiries = new PoolExpiries

    /** What each pooled frame transaction holds against its payer (EIP-8141 "Paymasters", "Replacement and Eviction";
      * slice P6), by hash: the reservation is its `max_fee`. Written as it is pooled ([[putPooled]]) and dropped by the
      * cache's removal listener, the one place every way out of the pool passes (eviction, replacement, inclusion at a
      * [[HeadReset]], a reorganisation's removal), so a reservation is released exactly when its transaction leaves.
      * Declared ahead of the cache, as [[senderIndex]] is.
      */
    var framePayerUses: Map[ByteString, FramePoolAdmission.PayerUse] = Map.empty

    /** The EIP-8151 signer uses of each pooled frame transaction whose prefix ECRECOVER read a recovered address's code
      * (spec 033 T007 P7, [[FrameSignerLimit]]), by hash, with its sender. Written as it is pooled ([[putPooled]]) from
      * its dependency set, rebuilt at each head ([[revalidateFrameTxs]]), and dropped by the cache's removal listener
      * as [[framePayerUses]] is, so a transaction's count is released by every way out of the pool.
      */
    var frameSignerUses: Map[ByteString, (Address, Set[FrameSignerLimit.SignerUse])] = Map.empty

    /** The parents on which a payload build found each pooled frame transaction unpaid ([[FrameBuildUnpaid]]), by hash,
      * since the last payload build that included it ([[FrameBuildPaid]]). Dropped with the transaction.
      */
    var unpaidBuilds: Map[ByteString, Set[ByteString]] = Map.empty

    def noteBlobsHeld(): Unit = blobMetrics.holds(BlobMetrics.Held.Pooled, blobHoldings.size, blobSidecarBytes)

    /** Forget the sidecar of `hash`, if there is one. Defined ahead of the cache because its removal listener calls it.
      */
    def dropSidecar(hash: ByteString): Unit =
      blobHoldings.get(hash).foreach { held =>
        blobHoldings -= hash
        blobStore.foreach(_.delete(hash))
        blobSidecarBytes -= held.chargedBytes
        noteBlobsHeld()
        blobIndex.remove(hash)
      }

    /** Whether the store's entries of the last run are still to be brought back (B-1281, [[restoreNext]]). Read once a
      * process: an entry that stops the pool must not stop it again at each of its supervised restarts, after which the
      * store starts empty as the pool does.
      */
    var restoring: Boolean = blobStore.exists(!_.loadStarted)
    // What it holds is asked at once, before this pool writes to it: origin and age are as the last run left them
    blobStore.foreach { store =>
      if restoring then context.pipeToSelf(store.stored())(BlobsStored(_))
      else
        context.log.warn("The pool was restarted: the blob transactions on disk are dropped with those it held")
        store.clear()
    }

    /** Whether the next step waits for [[canRestore]]. */
    var restoreDue: Boolean = false

    /** What the store said it holds, until it is sorted at the head. */
    var restoreFrom: Vector[BlobPoolStore.Stored] = Vector.empty

    /** By hash, whether the last run held it as local and when it came, until it is brought back or given up. A
      * transaction that comes again meanwhile, from a peer or its user, is pooled as that ([[putPooled]]).
      */
    var storedOrigins: Map[ByteString, (Boolean, Long)] = Map.empty

    /** How often the head's state could not be read for the batch in hand. */
    var restoreTries: Int = 0

    /** The hashes being pooled from their files, which need not be written again. */
    var fromStore: Set[ByteString] = Set.empty

    /** The batches still to be read, once sorted. */
    var restoreQueue: Option[Vector[Vector[StoredBlobTx]]] = None

    /** The transactions brought back so far. */
    var restored: Int = 0

    /** The sidecars of the transactions that left the pool in a block that is not final yet (B-1281). */
    val includedBlobs: IncludedBlobs =
      new IncludedBlobs(
        blobIndex,
        txPoolConfig.includedBlobsBudgetBytes,
        blobMetrics.holds(BlobMetrics.Held.Included, _, _)
      )

    /** `removed` were included in blocks of the chain and are about to leave the pool: keep the sidecars it holds of
      * them. The blocks are told without their numbers, so each is kept as of the best block's, which is not below
      * them.
      */
    def keepIncludedBlobs(removed: Seq[SignedTransaction]): Unit =
      val carriers = removed.filter(tx => Transaction.blobVersionedHashes(tx.tx).nonEmpty)
      if carriers.nonEmpty then
        Option(blockchainReader).flatMap(_.getBestBlockHeader).foreach { head =>
          carriers.foreach { tx =>
            val hash = tx.hash.value
            fullForm(hash) match
              case Some(form) =>
                includedBlobs
                  .keep(hash, Transaction.blobVersionedHashes(tx.tx).map(_.value), form, head.number.value)
              case None => includedBlobs.includedAgain(hash, head.number.value)
          }
        }
      if !includedBlobs.isEmpty then finalizedNumber().foreach(includedBlobs.finalizedAt)

    def isBlobTx(tx: SignedTransaction): Boolean =
      tx.tx.isInstanceOf[com.chipprbots.ethereum.domain.BlobTransaction]

    /** The sidecars kept of the blob transactions among `reinject`, those the fork active at the head takes. Their
      * proofs were verified on the way into the pool and are not verified again.
      */
    def keptSidecars(reinject: Seq[SignedTransaction]): Map[ByteString, ByteString] =
      reinject.iterator
        .filter(isBlobTx)
        .flatMap(tx => includedBlobs.get(tx.hash.value).map(tx -> _))
        .filter { case (tx, form) =>
          parseSidecar(form).toOption
            .exists(s => TxAdmission.verifiedSidecarRejection(tx.tx, Some(s), headTimestamp()).isEmpty)
        }
        .map { case (tx, form) => tx.hash.value -> form }
        .toMap

    /** High-water mark of the next expected nonce per sender address. Once nonce N is accepted, pendingNonces(sender) =
      * max(current, N+1). Every sender with a tx pooled has one. It is cleared on ClearPendingTransactions, and set
      * again from what the pool holds of a sender when a tx of that sender leaves: for the senders of a [[HeadReset]],
      * and for a tx that aged out, was pushed out by the pool's size or was removed ([[settlePendingNonces]], B-895),
      * so a sender with nothing pooled has none. A tx below it is taken only once the head's state is read
      * ([[validateAgainstState]]): at the nonce of a pooled tx it may replace that one under the price bump (B-875); at
      * a nonce the pool holds no tx at, the account's nonce at the head decides, as in go-ethereum and core-geth, which
      * have no such mark (B-895). Without the head's state neither is taken, so a used nonce is not pooled or gossiped
      * then (it was added for hive's devp2p `InvalidTxs`, whose used nonce the state check refuses and whose same-fee
      * same-nonce tx is refused as underpriced).
      */
    var pendingNonces: Map[Address, BigInt] = Map.empty

    /** The senders of transactions that left the pool unmined since the last [[settlePendingNonces]]: aged out
      * ([[refresh]]), pushed out by the pool's size (the removal listener), removed ([[RemoveTransactions]]) or pushed
      * out by the blob sidecar budget ([[storeSidecar]], B-898).
      */
    var gatesToSettle: Set[Address] = Set.empty

    /** How long `tx` from a peer stays pooled unmined: `blob-transaction-timeout`, or `transaction-timeout`. */
    def lifetimeMillis(tx: SignedTransaction): Long =
      (if isBlobTx(tx) then txPoolConfig.blobTransactionTimeout else txPoolConfig.transactionTimeout).toMillis.max(1L)

    def expiryOf(ptx: PendingTransaction): Long = ptx.addTimestamp + lifetimeMillis(ptx.stx.tx)

    /** Which transactions leave when the pool is full. */
    val ranking: PoolRanking =
      new PoolRanking(
        senderIndex.entriesFrom,
        senderFunds.get(_),
        readsState && blockchainReader != null,
        txPoolConfig.txPoolSize
      )

    /** stores all pending transactions. Neither aged by the cache nor bounded by it ([[ranking]]) (B-712): [[refresh]]
      * ages out the transactions peers sent, never the ones submitted here.
      */
    val pendingTransactions: Cache[ByteString, PendingTransaction] = CacheBuilder
      .newBuilder()
      // Only this actor reads and writes the pool
      .concurrencyLevel(1)
      .removalListener(
        new com.google.common.cache.RemovalListener[ByteString, PendingTransaction]:
          // Every way a transaction leaves the pool (invalidate, invalidateAll) passes through here, so this is the one place its per-tx state is dropped. REPLACED is a put over the same hash: the tx
          // stays, and so does its state.
          def onRemoval(notification: RemovalNotification[ByteString, PendingTransaction]): Unit =
            // its entry is another's by now, or gone: [[putPooled]] adds the one that took its place
            if !notification.getValue.receivedFromLocalSource then
              expiries.remove(expiryOf(notification.getValue), notification.getKey)
            if notification.getCause != RemovalCause.REPLACED then
              knownTransactions.remove(notification.getKey)
              dropSidecar(notification.getKey)
              senderIndex.remove(notification.getValue.stx.senderAddress, notification.getKey)
              ranking.remove(notification.getValue.stx.senderAddress, notification.getKey)
              framePayerUses -= notification.getKey
              frameSignerUses -= notification.getKey
              frameDependencies -= notification.getKey
              unpaidBuilds -= notification.getKey
              peerExpiries -= notification.getKey
      )
      .build()

    /** Hashes of local txs that left the pool in a block (a [[HeadReset]]'s `included`), newest last, at most
      * [[MinedLocalMemory]]: a reorganisation that moves such a block off the chain takes the tx back as local, so that
      * it does not age out as a peer's would (B-712 review).
      */
    var minedLocal: VectorMap[ByteString, Unit] = VectorMap.empty

    /** Set the pending-nonce gate of each sender in [[gatesToSettle]] again from what the pool holds of it: the next
      * nonce after its highest pooled one, or none for a sender with nothing pooled (B-895). Before this the gate was
      * lowered only for the senders of a [[HeadReset]], so a tx that left unmined kept its sender's gate raised: a
      * peer's tx at that nonce was dropped until a block spent it, and the map grew by every such sender.
      */
    def settlePendingNonces(): Unit =
      if gatesToSettle.nonEmpty then
        val senders = gatesToSettle
        gatesToSettle = Set.empty
        // as [[updatePendingNonces]] sets it: the next nonce after the highest pooled
        senderFunds = senderFunds -- senders.filterNot(senderIndex.holds)
        pendingNonces = (pendingNonces -- senders) ++
          senders.iterator.flatMap(sender => senderIndex.highestNonce(sender).map(nonce => sender -> (nonce + 1)))

    /** The pool's cache maintenance, then the peers' transactions older than their [[lifetime]] aged out (B-712).
      *
      * A transaction submitted here (eth_sendRawTransaction and the other local paths, `receivedFromLocalSource`) does
      * not age out: its submitter was given a hash for it, and go-ethereum exempts locals from its pool `lifetime` too.
      * It used to: the cache aged every entry out `transaction-timeout` (2 minutes) after its write, at debug level. A
      * PoW node that took a tx while generating its first Ethash DAG, which takes minutes, mined no block before the tx
      * was gone, and nothing said so.
      *
      * Read on the pool's own clock (`clock`, epoch milliseconds), as `addTimestamp` is written, so a spec moves it.
      *
      * Only the transactions due are read ([[PoolExpiries]]). GetPoolSizeReq, read once a second by the TUI and
      * copy-free by design (B-196), does not call it.
      */
    def refresh(): Unit =
      pendingTransactions.cleanUp()
      val stale = expiries.at(clock()).flatMap(hash => Option(pendingTransactions.getIfPresent(hash)).map(hash -> _))
      if stale.nonEmpty then
        context.log.debug(
          "Ageing out {} peer transaction(s) unmined, e.g. {}",
          stale.size,
          stale.iterator.take(3).map(_._1.toHex).mkString(", ")
        )
        // Counted, for the dashboard (spec 029 FR-034): aged out unmined.
        stale.foreach(_ => metrics.expired())
        pendingTransactions.invalidateAll(stale.map(_._1).asJava)
        gatesToSettle ++= stale.iterator.map(_._2.stx.senderAddress)
      settlePendingNonces()

    /** The EIP-8151 signer uses of frame transaction `ft` (hash `hash`), from the dependency set its last simulation
      * recorded ([[frameDependencies]]); none for a prefix that was not simulated, or that recovered no address but its
      * sender's. The set is dropped whenever the prefix stops running code ([[forgetDependencies]]), so it is never one
      * left over from an earlier admission of the same hash.
      */
    def signerUsesOf(hash: ByteString, ft: FrameTransaction): Set[FrameSignerLimit.SignerUse] =
      frameDependencies.get(hash) match
        case None       => Set.empty
        case Some(deps) => FramePoolAdmission.classify(ft).fold(_ => Set.empty, FrameSignerLimit.uses(deps, _))

    /** Forget the dependency sets that [[frameSimulationRejection]] wrote for frame transactions of `txs` that were
      * then refused, by any later rule of the same admission, and are not pooled: a refusal leaves nothing behind.
      */
    def forgetUnpooled(txs: Set[SignedTransactionWithSender]): Unit =
      val pool = pendingTransactions.asMap()
      txs.iterator
        .filter(t => t.tx.tx.isInstanceOf[FrameTransaction] && !pool.containsKey(t.tx.hash.value))
        .foreach(t => forgetDependencies(t.tx.hash.value))

    /** Forget the dependency set of `hash`: its prefix is decided by direct evaluation now, and runs no code; or the
      * transaction was refused, or has left the pool.
      */
    def forgetDependencies(hash: ByteString): Unit =
      frameDependencies -= hash
      frameSignerUses -= hash

    def networkLength(stx: SignedTransaction): Int = SignedTransaction.byteArraySerializable.toBytes(stx).length

    /** Put `ptx` in the pool, and in what is kept of it. */
    def putPooled(tx: PendingTransaction): Unit =
      val hash = tx.stx.tx.hash.value
      val ptx = withStoredOrigin(tx)
      pendingTransactions.put(hash, ptx)
      if pendingTransactions.asMap().containsKey(hash) then
        if !ptx.receivedFromLocalSource then expiries.add(expiryOf(ptx), hash)
        val stx = ptx.stx.tx
        senderIndex.add(
          ptx.stx.senderAddress,
          hash,
          stx.tx,
          stx.tx match
            case sct: com.chipprbots.ethereum.domain.SetCodeTransaction => TxAdmission.setCodeAuthorities(sct)
            case _                                                      => Nil
        )
        if !isBlobTx(stx) then ranking.add(ptx.stx.senderAddress, hash, networkLength(stx), ptx.receivedFromLocalSource)
      ptx.stx.tx.tx match
        case ft: FrameTransaction if pendingTransactions.asMap().containsKey(hash) =>
          FramePoolAdmission.PayerUse.of(ft).foreach(use => framePayerUses = framePayerUses.updated(hash, use))
          val signers = signerUsesOf(hash, ft)
          if signers.nonEmpty then frameSignerUses = frameSignerUses.updated(hash, ft.sender -> signers)
        case _ => ()

    /** `p` with the origin and age the last run had it with ([[storedOrigins]]); as it is if those are past a peer's
      * lifetime, for then it has come anew (B-910).
      */
    def withStoredOrigin(p: PendingTransaction): PendingTransaction =
      storedOrigins.get(p.stx.tx.hash.value).fold(p) { (local, arrival) =>
        val known = p.copy(
          addTimestamp = p.addTimestamp.min(arrival),
          receivedFromLocalSource = p.receivedFromLocalSource || local
        )
        if known.receivedFromLocalSource || clock() < expiryOf(known) then known else p
      }

    /** What the pool holds that [[TxAdmission.poolRejection]] reads for a transaction from `sender` (hash `hash`). */
    def poolView(sender: Address, hash: ByteString): TxAdmission.PoolView =
      TxAdmission.PoolView(
        senderTxs = senderIndex.pooledFrom(sender, excluding = Some(hash)),
        hasPendingAuthorization = senderIndex.authorizes(sender),
        pooledFrom = address => senderIndex.pooledFrom(address)
      )

    /** The pooled transactions that hold a sidecar, in the order they came. */
    def blobEntries(): Vector[BlobEviction.Entry] =
      val pool = pendingTransactions.asMap()
      blobHoldings.iterator.zipWithIndex.flatMap { case ((hash, held), i) =>
        Option(pool.get(hash)).map { p =>
          BlobEviction.Entry(hash, p.stx.senderAddress, p.stx.tx.tx, held.chargedBytes, i.toLong)
        }
      }.toVector

    /** The fees of the block after the head, for [[BlobEviction]]. */
    def nextFees(): Option[BlobEviction.Fees] =
      Option(blockchainReader).flatMap(_.getBestBlockHeader).map { head =>
        val base = BaseFeeCalculator.calcBaseFee(head, blockchainConfig)
        val excess = BlobGasUtils.expectedExcessBlobGas(
          head.excessBlobGas.getOrElse(BigInt(0)),
          head.blobGasUsed.getOrElse(BigInt(0)),
          head.baseFee.getOrElse(BigInt(0)),
          head.unixTimestamp,
          blockchainConfig
        )
        BlobEviction.Fees(base, BlobGasUtils.getBlobGasPrice(excess, head.unixTimestamp, blockchainConfig))
      }

    /** Whether the pool has room for `t` with a sidecar of `bytes`, in the place of the one that holds one at its
      * sender and nonce: why not, or the pooled transactions to evict for it, each of which ranks lower
      * ([[BlobEviction]]). Changes nothing.
      *
      * @param returning
      *   it is back off the chain, or from the last run: the limit per sender is not applied, since later nonces of its
      *   sender may have taken the places meanwhile
      */
    def roomForBlobs(
        t: SignedTransactionWithSender,
        bytes: Long,
        returning: Boolean = false
    ): Either[TxAdmission.Rejection, Seq[BlobEviction.Entry]] =
      val (same, others) =
        blobEntries().partition(e => e.sender == t.senderAddress && e.tx.nonce == t.tx.tx.nonce)
      val limit = txPoolConfig.maxBlobTxsPerSender
      if bytes > txPoolConfig.blobSidecarBudgetBytes then Left(TxAdmission.Rejection.SidecarOverBudget)
      else if !returning && same.isEmpty && others.count(_.sender == t.senderAddress) >= limit then
        Left(TxAdmission.Rejection.BlobSenderLimit(limit))
      else
        val hash = t.tx.hash.value
        val out = BlobEviction.toFit(
          others :+ BlobEviction.Entry(hash, t.senderAddress, t.tx.tx, bytes, Long.MaxValue),
          txPoolConfig.blobSidecarBudgetBytes,
          nextFees(),
          senderFunds.get
        )
        Either.cond(!out.exists(_.hash == hash), out, TxAdmission.Rejection.BlobPoolFull)

    /** Note the accounts of the senders of `txs`, as just read at the head. */
    def noteFunds(txs: Iterable[SignedTransactionWithSender], accounts: Map[Address, Account]): Unit =
      noteAccounts(txs.iterator.map(_.senderAddress).flatMap(sender => accounts.get(sender).map(sender -> _)).toMap)

    def fundsOf(a: Account): BlobEviction.Funds = BlobEviction.Funds(a.nonce.toBigInt, a.balance.toBigInt)

    def noteAccounts(accounts: Map[Address, Account]): Unit =
      senderFunds = (senderFunds -- accounts.keys) ++
        accounts.transform((_, a) => fundsOf(a))
      accounts.keysIterator.foreach(ranking.accountRead)

    /** The base fee of the block after the head: 0 before the fee market, or with no head to read. */
    def nextBaseFee(): BigInt =
      Option(blockchainReader)
        .flatMap(_.getBestBlockHeader)
        .filter(head => blockchainConfig.isFeeMarketActive(head.number.value + 1, head.unixTimestamp))
        .fold(BigInt(0))(BaseFeeCalculator.calcBaseFee(_, blockchainConfig))

    /** What leaves for `t`, its sender's `account` as just read and `local` if submitted here, when the pool is full,
      * beside `leaving`, or its refusal ([[PoolRanking]]). Changes nothing. A blob transaction's room is
      * [[roomForBlobs]]'s.
      */
    def roomInPool(
        t: SignedTransactionWithSender,
        account: Option[Account],
        local: Boolean,
        leaving: PoolVictims
    ): Either[TxAdmission.Rejection, PoolVictims] =
      if isBlobTx(t.tx) || pendingTransactions.asMap().containsKey(t.tx.hash.value) then Right(Nil)
      else
        ranking
          .roomFor(
            t.senderAddress,
            t.tx.hash.value,
            t.tx.tx,
            networkLength(t.tx),
            local,
            account.map(fundsOf),
            leaving.groupMap(_._1.senderAddress)(_._1.tx.hash.value).transform((_, hashes) => hashes.toSet),
            nextBaseFee()
          )
          .toRight(TxAdmission.Rejection.PoolFull)
          .map(asVictims)

    def asVictims(hashes: Seq[ByteString]): PoolVictims =
      hashes
        .flatMap(hash => Option(pendingTransactions.getIfPresent(hash)))
        .map(_.stx -> TxAdmission.Rejection.PoolFull)

    /** Evict the blob transactions `out`, sidecar and transaction together. */
    def evictBlobs(out: Seq[BlobEviction.Entry]): Unit =
      out.foreach { e =>
        context.log.debug("Evicting blob tx {}: the sidecar budget is full", e.hash.toHex)
        // A local tx (one its submitter was given a hash for) leaving unmined is said, as on a size eviction (B-712).
        if Option(pendingTransactions.getIfPresent(e.hash)).exists(_.receivedFromLocalSource) then
          context.log.warn(
            "Dropping local transaction {} from the pool unmined: blob sidecar budget of {} bytes reached",
            e.hash.toHex,
            txPoolConfig.blobSidecarBudgetBytes
          )
        // Pushed out for room, like a transaction past the pool's size: the cache calls this removal explicit, so
        // its listener neither counts it nor queues its sender's gate to be settled (B-898)
        metrics.evicted()
        blobHoldings.get(e.hash).foreach(held => blobMetrics.evicted(held.chargedBytes))
        gatesToSettle += e.sender
        roomless.add(e.hash)
        pendingTransactions.invalidate(e.hash)
      }

    /** Write the pooled blob transaction `p` for the next start. */
    def persist(p: PendingTransaction, networkForm: ByteString): Unit =
      blobStore.foreach { store =>
        val tx = ByteString.fromArrayUnsafe(SignedTransaction.byteArraySerializable.toBytes(p.stx.tx))
        val entry = BlobPoolStore.Entry(p.receivedFromLocalSource, p.addTimestamp, tx, networkForm)
        store.put(p.stx.tx.hash.value, entry)
      }

    /** Keep `held` for the pooled blob tx `hash`, which [[roomForBlobs]] found room for. Past the byte budget all the
      * same (a caller that did not ask), the lowest-ranked blob txs leave. A sidecar larger than the whole budget
      * cannot be kept, and a blob tx cannot be served without it, so that tx leaves the pool.
      */
    def storeSidecar(hash: ByteString, held: BlobHolding): Unit =
      val budget = txPoolConfig.blobSidecarBudgetBytes
      if held.chargedBytes > budget then
        context.log.warn(
          "Dropping blob tx {}: its {}-byte sidecar exceeds the whole sidecar budget of {} bytes",
          hash.toHex,
          held.chargedBytes,
          budget
        )
        metrics.rejected(TxPoolMetrics.SidecarOverBudget)
        // an explicit removal, which the removal listener does not queue: its sender's gate is set again from what is
        // left of it at the next [[refresh]] (B-898), after the caller has raised it for this tx
        Option(pendingTransactions.getIfPresent(hash)).foreach(p => gatesToSettle += p.stx.senderAddress)
        pendingTransactions.invalidate(hash)
        dropSidecar(hash)
      else
        dropSidecar(hash)
        blobHoldings = blobHoldings.updated(hash, held)
        blobSidecarBytes += held.chargedBytes
        noteBlobsHeld()
        // a consensus client can have the cells of one held in part; it would be of no use after a restart
        held match
          case part: BlobHolding.Sampled =>
            Option(pendingTransactions.getIfPresent(hash)).foreach(p =>
              blobIndex.putPart(hash, Transaction.blobVersionedHashes(p.stx.tx.tx).map(_.value), part)
            )
          case _: BlobHolding.Full => ()
        for networkForm <- held.fullForm; p <- Option(pendingTransactions.getIfPresent(hash)) do
          blobIndex.put(hash, Transaction.blobVersionedHashes(p.stx.tx.tx).map(_.value), networkForm)
          if isBlobTx(p.stx.tx) && !fromStore(hash) then persist(p, networkForm)
        if blobSidecarBytes > budget then
          evictBlobs(BlobEviction.toFit(blobEntries(), budget, nextFees(), senderFunds.get))

    /** Whether to process a peer's tx message. When not, the message is dropped whole: nothing requested, stored or
      * marked known — go-ethereum's `if !backend.AcceptTxs() { return nil }`.
      */
    def acceptPeerTxs(): Boolean =
      val accept = txGossipGate.acceptTxs
      if !accept then
        ignoredWhileUnsynced += 1
        if ignoredWhileUnsynced % 10000 == 1 then
          context.log.debug("Node not synced: ignoring peer transaction messages ({} so far)", ignoredWhileUnsynced)
      accept

    /** Locally-cached set of connected peers, updated reactively via PeerHandshakeSuccessful/PeerDisconnected.
      * Eliminates the async ask to PeerManagerActor which added seconds of latency to tx propagation.
      */
    var connectedPeers: Map[PeerId, Peer] = Map.empty

    /** Negotiated ETH capability per connected peer, populated alongside `connectedPeers`. Needed so
      * `notifyPeersOfTransactions` can pick the correct NewPooledTransactionHashes wire shape: ETH72 replaced the
      * 3-field ETH68+ announcement with a 4-field form (adds a custody Mask, EIP-8070) — same wire code, but a peer
      * that negotiated ETH72 will fail to RLP-decode the 3-field form into its 4-field struct. Falls back to ETH68 (the
      * 3-field shape) for any peer this map has no entry for — matches the shape every version below ETH72 expects.
      */
    var connectedPeerCapabilities: Map[PeerId, Capability] = Map.empty

    /** What each connected peer says it runs, in its own words. */
    var peerClients: Map[PeerId, String] = Map.empty

    /** The node ids (lowercase hex) of the operator's maintained and trusted peers, as the peer manager last said them
      * on the event bus; the connected peers among them are the ones flood control leaves alone (B-873). The bus
      * carries a set only when it changes, so one set before this pool subscribed is missed until the next change.
      */
    var maintainedNodeIds: Set[String] = Set.empty
    var trustedNodeIds: Set[String] = Set.empty

    def refreshExemptPeers(): Unit =
      val ids = maintainedNodeIds ++ trustedNodeIds
      exemptPeers.set(
        if ids.isEmpty then Set.empty
        else connectedPeers.collect { case (id, peer) if peer.nodeId.exists(n => ids.contains(n.toHex)) => id }.toSet
      )

    // --- flood control (B-873) ---------------------------------------------------------------------------------------

    /** How a refusal that is not counted like the others was classified, by tx hash, while a peer's delivery is judged:
      * [[floodJudging]] is on only then, so a local submission or a reorganisation leaves nothing here. The pool's
      * judging functions drop a transaction without saying which one and why; a delivery's refusals are the
      * transactions it carried less the ones admitted, each counted unless this map says otherwise.
      */
    val floodAside = scala.collection.mutable.Map.empty[ByteString, TxFloodControl.Outcome]
    var floodJudging: Boolean = false

    /** Run `body` with flood judging on, and its notes dropped after. */
    def judgingDelivery[A](body: => A): A =
      floodJudging = true
      try body
      finally
        floodJudging = false
        floodAside.clear()

    /** `hash` was refused, and it is not counted like an ordinary refusal. */
    def noteFlood(hash: ByteString, outcome: TxFloodControl.Outcome): Unit =
      if flood.enabled && floodJudging && outcome != TxFloodControl.Outcome.Counted then
        floodAside.update(hash, outcome)

    /** `hash` was refused with `why`. */
    def noteRefused(hash: ByteString, why: TxAdmission.Rejection): Unit = noteFlood(hash, TxFloodControl.outcome(why))

    /** Report the `refused` hashes of a delivery by `peerId` to the flood control, each by its note or as counted, the
      * malformed first. Nothing for a peer no longer connected: its state went with it, and a late verdict must not
      * make a new one.
      */
    def reportRefused(peerId: PeerId, refused: IterableOnce[ByteString]): Unit =
      val hashes = refused.iterator.toSeq
      if hashes.nonEmpty then
        reportOutcomes(
          peerId,
          hashes.groupMapReduce(h => floodAside.getOrElse(h, TxFloodControl.Outcome.Counted))(_ => 1)(_ + _)
        )

    def reportOutcomes(peerId: PeerId, counts: Map[TxFloodControl.Outcome, Int]): Unit =
      if flood.enabled && counts.nonEmpty && connectedPeers.contains(peerId) then
        val ordered =
          counts.toSeq.sortBy((outcome, _) => if outcome == TxFloodControl.Outcome.Invalid then 0 else 1).iterator
        // one disconnect a batch: once the peer is to go, the rest of its report changes nothing
        var gone = false
        while !gone && ordered.hasNext do
          val (outcome, n) = ordered.next()
          gone = flood.disconnects(flood.report(peerId, outcome, n))

    /** Tracks announced tx metadata (type, size) from NewPooledTransactionHashes. Used to validate PooledTransactions
      * responses — disconnect peers that send txs with type/size mismatched from their announcement (EIP-4844 blob
      * violations).
      */
    val pendingAnnouncements =
      new PendingAnnouncements(
        txPoolConfig.announcementMaxEntries,
        txPoolConfig.announcementTimeout,
        txPoolConfig.announcementFetchTimeout,
        clock
      )

    /** Peers that answered while tx gossip was off: the requests they would have been sent next, asked for once gossip
      * is back (the next fetch-timeout tick after it reopens), never while it is off.
      */
    var fetchWhenGossipResumes: Set[PeerId] = Set.empty

    /** The blob txs whose cells are fetched over eth/72 (EIP-8070), and the peers that announced a blob tx as a
      * provider (every cell), so that a tx whose cells could not be had from one of them is fetched from another
      * (go-ethereum's blob fetcher keeps alternates). A provider goes when its tx is pooled, or when it fails to serve.
      */
    var cellFetches: BlobFetchPlanner[BloblessTx] =
      BlobFetchPlanner(
        cellFetchLimits(txPoolConfig.announcementFetchTimeout),
        salt = new java.security.SecureRandom().nextInt()
      )

    /** The blob txs whose cells of several peers did not fit together. */
    var cellDisputes: CellDisputes = CellDisputes.empty

    /** The cells the consensus client keeps; none if it did not say. */
    var custody: scala.collection.immutable.BitSet = scala.collection.immutable.BitSet.empty
    lazy val sampleRandom = new java.security.SecureRandom()
    def randomBytes(): ByteString =
      val bytes = new Array[Byte](32)
      sampleRandom.nextBytes(bytes)
      ByteString.fromArrayUnsafe(bytes)
    lazy val roleSecret: ByteString = randomBytes()
    var buildsBlocks: Boolean = false

    /** Whether the pooled blob tx `hash` is held in part, and more of it is wanted than its cells: the whole, or the
      * cells the consensus client has come to keep since.
      */
    def wantsMore(hash: ByteString): Boolean = blobHoldings.get(hash) match
      case Some(held: BlobHolding.Sampled) =>
        buildsBlocks || custody.size >= BlobCells.DataCellsPerBlob || !custody.subsetOf(held.announced)
      case _ => false

    /** Whether the tx `hash` is pooled, and nothing more of it is wanted. */
    def heldEnough(hash: ByteString): Boolean = pendingTransactions.asMap().containsKey(hash) && !wantsMore(hash)

    /** When more was last asked of those that [[wantsMore]]. */
    var moreAsked: Map[ByteString, Long] = Map.empty

    /** Whether some cells of the blob tx `stx` are enough here. The draw is the same each time, so that a tx announced
      * again is not drawn for again, and nobody else can tell what it is.
      */
    def samples(stx: SignedTransactionWithSender): Boolean =
      val hash = stx.tx.hash.value
      blobFullFetchPercent < 100 && !buildsBlocks &&
      // one that keeps half the cells can as well have the blobs
      custody.nonEmpty && custody.size < BlobCells.DataCellsPerBlob &&
      BigInt(1, com.chipprbots.ethereum.crypto.kec256((roleSecret ++ hash).toArray)) % 100 >= blobFullFetchPercent &&
      // the blobs settle whose cells were wrong; and the store has it whole
      !cellDisputes.byHash.contains(hash) && !restoring && !storedOrigins.contains(hash) &&
      chainConfig.isOsakaTimestamp(headTimestamp()) && !replacesWhole(stx)

    /** Whether `stx` would take the place of a tx submitted here or held whole, which one held in part may not. */
    def replacesWhole(stx: SignedTransactionWithSender): Boolean =
      pendingNonces.contains(stx.senderAddress) &&
        senderIndex
          .pooledAt(stx.senderAddress, stx.tx.tx.nonce, stx.tx.hash.value)
          .flatMap(h => Option(pendingTransactions.getIfPresent(h)))
          .exists(notForPart)
    def notForPart(old: PendingTransaction): Boolean =
      old.receivedFromLocalSource || !isSampled(old.stx.tx.hash.value)

    /** The blob txs that wait for enough peers with a part of their cells, by when they were first announced so, or for
      * a peer that can be asked for them ([[askPartHolders]]). Held to what [[cellFetches]] remembers.
      */
    var awaitingParts: Map[ByteString, Long] = Map.empty

    /** The peers that would not be asked now: too late with cells, judged for the largest blob tx, or with an answer.
      */
    def peersBehind(): Set[PeerId] =
      cellFetches.allBehind(TxAdmission.MaxBlobsPerTx, clock()) ++ pendingAnnouncements.stalled

    /** Blob txs asked for and not given: others are asked in the place of those that did not. */
    def noteUndelivered(): Unit =
      pendingAnnouncements.takeUndelivered().foreach { (hash, peer) =>
        if cellFetches.holders.contains(hash) then
          cellFetches = cellFetches.bodyUnserved(hash, peer, clock())
          awaitingParts = awaitingParts.updated(hash, 0L)
      }

    /** Who is to be asked for the blob tx `hash`, connected and not `behind` with cells, if its cells can be had: those
      * that hold them all before those that hold a part, and those that serve it with its blobs.
      */
    def blobSources(hash: ByteString, behind: => Set[PeerId]): Map[PeerId, BlobFetchPlanner.Holder] =
      if !cellFetches.holders.contains(hash) then Map.empty
      else
        cellFetches
          .bodySources(hash, behind, clock(), peer => connectedPeers.contains(peer) && mayServe(hash, peer))

    /** Whether `peerId` may be asked for the body of the blob tx `hash`, after disputes over it: one that has every
      * cell, or serves it with its blobs, always may.
      */
    def mayServe(hash: ByteString, peerId: PeerId): Boolean =
      cellDisputes.allows(hash, peerId) ||
        cellFetches.holders
          .get(hash)
          .flatMap(_.byPeer.get(peerId))
          .forall(h => h.whole || h.cells == BlobFetchPlanner.All)

    /** Whether the blob tx `hash` is here, on its way, or not wanted. */
    def blobTxSettled(hash: ByteString): Boolean =
      heldEnough(hash) || refusedTxs.contains(hash) || roomless.contains(hash)

    /** `peerId` announced blob txs of which it has only `cells`, not all the data cells: remembered, and fetched from
      * several peers once they have enough between them and nobody has them all.
      */
    def onPartAnnounced(
        txs: Seq[(ByteString, BigInt)],
        cells: scala.collection.immutable.BitSet,
        peerId: PeerId
    ): Unit =
      val now = clock()
      txs.iterator.filterNot((hash, _) => blobTxSettled(hash)).foreach { (hash, size) =>
        // it has none any more
        if cells.isEmpty then cellFetches = cellFetches.withdrawn(hash, peerId)
        else
          cellFetches = cellFetches.announced(peerId, hash, size, cells)
          if !awaitingParts.contains(hash) then awaitingParts = awaitingParts.updated(hash, now)
      }
      // no more than are remembered: an announcement may push others out
      if awaitingParts.size > 2 * cellFetches.limits.hashes then
        awaitingParts = awaitingParts.filter((hash, _) => cellFetches.holders.contains(hash))

    /** Ask for the blob txs that have waited [[PartsDelay]] and can be put together now. */
    def askPartHolders(): Unit =
      if awaitingParts.nonEmpty && txGossipGate.acceptTxs then
        val now = clock()
        awaitingParts = awaitingParts.filter((hash, _) => cellFetches.holders.contains(hash) && !blobTxSettled(hash))
        lazy val behind = peersBehind()
        val ready = awaitingParts.iterator
          .collect { case (hash, since) if now - since >= PartsDelay => hash }
          .filterNot { hash =>
            cellFetches.fetches.contains(hash) || sidecarQueue.holds(hash) ||
            pendingAnnouncements.requestedFrom(hash).isDefined
          }
          .map(hash => hash -> blobSources(hash, behind))
          .filter((_, sources) => sources.keysIterator.exists(!behind(_)))
          .toVector
        askSources(ready, "enough cells")

    /** Announce blob txs again as from these, and ask. Those that no peer could be asked for yet wait. */
    def askSources(txs: Seq[(ByteString, Map[PeerId, BlobFetchPlanner.Holder])], why: String): Unit =
      txs.foreach { (hash, sources) =>
        sources.foreach { (peer, h) =>
          if pendingAnnouncements.announcedBy(peer) < MaxTxAnnounces then
            pendingAnnouncements.announce(hash, com.chipprbots.ethereum.domain.Transaction.Type03, h.size, peer)
        }
      }
      val peers = txs.flatMap(_._2.keys).toSet
      if peers.nonEmpty then fetchFrom(peers, why)
      txs.foreach { (hash, _) =>
        if pendingAnnouncements.requestedFrom(hash).isDefined then awaitingParts -= hash
        else awaitingParts = awaitingParts.updated(hash, 0L)
      }

    /** Send the GetCells due now, and try the txs whose cells could not be had from their body's sender (they timed
      * out, never came, or it left) from their other providers. Nothing while tx gossip is off: it is caught up with at
      * the next [[FetchTimeoutTick]] after.
      */
    def fetchCells(): Unit =
      if txGossipGate.acceptTxs then
        val step = cellFetches.next(clock())
        cellFetches = step.planner
        step.asks.foreach { ask =>
          context.log.debug("Requesting cells of {} blob tx(s) from peer {}", ask.hashes.size, ask.peer)
          networkPeerManager ! NetworkPeerManagerActor.SendMessageCmd(
            ETHPackets.GetCells(ask.id, ask.hashes, BlobCells.maskOf(ask.cells)),
            ask.peer
          )
        }
        step.gaveUp.foreach { over =>
          context.log.debug("No cells of blob tx {}: {} other provider(s)", over.hash.toHex, over.parts.size)
          // forgotten there with the fetch: these are still providers of it
          cellFetches = cellFetches.restored(over)
        }
        askProviders(step.gaveUp.map(_.hash), "no cells")
        // complete without a reply: the last cell awaited was one asked again of a peer that did not answer
        verifyParts(headTimestamp())

    /** Whether the cells of `fetch` may be of others than the body's sender. */
    def ofSeveral(fetch: BlobFetchPlanner.Fetch[BloblessTx]): Boolean = fetch.split || fetch.sample.isDefined

    /** Have those verified whose cells are all here, of others than the bodies' senders: they are put together there,
      * for the peers that sent the bodies.
      */
    def verifyParts(head: Timestamp): Unit =
      val parts = cellFetches.completed.filter((_, f) => ofSeveral(f))
      cellFetches = parts.foldLeft(cellFetches)((planner, done) => planner.stop(done._1))
      parts.groupMap(_._2.source)(_._2).foreach { (source, fetches) =>
        val txs = fetches.map(f => WholeBlobTx(f.body.stx, f.body.form, f.cells, f.sample.map(_.cells)))
        putBack(verifySidecars(txs, source, head, fromCells = true))
      }

    /** `hashes` could not be had from `failed` (what it sent was bad): they are fetched from the other providers.
      * `failed` is forgotten as a provider of them, so each provider is tried at most once. The tx is fetched afresh,
      * with that peer's own sidecar proofs, so a bad copy from `failed` is not held against the next one.
      */
    def retryFromOtherProviders(hashes: Seq[ByteString], failed: PeerId, why: String): Unit =
      cellFetches = hashes.foldLeft(cellFetches)(_.withdrawn(_, failed))
      askProviders(hashes, why)

    /** Announce `hashes` again as from their [[blobSources]], and ask, `first` before the others. Those that nobody can
      * give now, but some have cells of, wait ([[askPartHolders]]); all of them while tx gossip is off.
      */
    def askProviders(hashes: Seq[ByteString], why: String, first: Set[PeerId] = Set.empty): Unit =
      lazy val behind = peersBehind()
      val (found, none) = hashes
        .filterNot(blobTxSettled)
        .map(hash => hash -> (if txGossipGate.acceptTxs then blobSources(hash, behind) else Map.empty))
        .partition(_._2.nonEmpty)
      none.foreach { (hash, _) =>
        if cellFetches.holders.contains(hash) then awaitingParts = awaitingParts.updated(hash, 0L)
      }
      val (now, _) = found.map((hash, of) => (hash, of.filter((peer, _) => first(peer)))).partition(_._2.nonEmpty)
      askSources(now, why)
      askSources(found, why)

    /** Ask for what is still wanted of txs held in part: a few at a time, and each again after a while. */
    def askForMore(): Unit =
      if blobFullFetchPercent < 100 && txGossipGate.acceptTxs then
        val now = clock()
        moreAsked = moreAsked.filter((hash, _) => wantsMore(hash))
        val due = moreDue(
          blobHoldings.keysIterator.filter(hash =>
            wantsMore(hash) && !cellFetches.fetches.contains(hash) && !sidecarQueue.holds(hash) &&
              pendingAnnouncements.requestedFrom(hash).isEmpty
          ),
          moreAsked,
          now
        )
        moreAsked ++= due.map(_ -> now)
        if due.nonEmpty then
          lazy val behind = peersBehind()
          due.filter(blobSources(_, behind).values.forall(_.unservedAt.isDefined)).foreach(guessHolders(_, behind))
          askProviders(due, "more of it wanted")

    /** Take a few eth/72 peers for holders of the pooled blob tx `hash`, held in part, whose holders are forgotten:
      * those that know it first, and others each time. One that does not have it says so. They announced no cells, so
      * they are not among those with every cell that a sample needs.
      */
    def guessHolders(hash: ByteString, behind: Set[PeerId]): Unit =
      for case BlobHolding.Sampled(body, _, _, _) <- blobHoldings.get(hash) do
        val tried = cellFetches.holders.get(hash).fold(Set.empty[PeerId])(_.byPeer.keySet)
        val others = connectedPeers.keysIterator
          .filter(peer =>
            connectedPeerCapabilities.get(peer).contains(Capability.ETH72) && !tried(peer) && !behind(peer) &&
              cellDisputes.allows(hash, peer)
          )
          .toVector
        val (know, rest) = scala.util.Random.shuffle(others).partition(knownTransactions.isKnown(hash, _))
        (know ++ rest).take(GuessedHolders).foreach { peer =>
          cellFetches = cellFetches.announced(peer, hash, BigInt(body.length), BlobFetchPlanner.Data)
        }

    /** What a new peer is told of: the pool, or [[MaxTxAnnounces]] of a larger one, as a peer tracks no more of one
      * other (go-ethereum's `maxQueuedTxAnns`). Each sender's earliest nonces are first, so that what is left out
      * leaves no gap.
      */
    def toldOnHandshake(): Seq[SignedTransactionWithSender] =
      val pool = pendingTransactions.asMap()
      if pool.size <= MaxTxAnnounces then pool.values().asScala.toSeq.map(_.stx)
      else
        senderIndex.senders
          .flatMap(senderIndex.entriesFrom(_).sortBy(_._2.nonce).map(_._1).zipWithIndex)
          .toVector
          .sortBy(_._2)
          .iterator
          .flatMap((hash, _) => Option(pool.get(hash)))
          .take(MaxTxAnnounces)
          .map(_.stx)
          .toVector

    /** Announce transaction hashes to connected peers via NewPooledTransactionHashes. */
    def notifyPeersOfTransactions(txs: Seq[SignedTransaction], peers: Seq[Peer]): Unit =
      if txs.nonEmpty && peers.nonEmpty then
        import com.chipprbots.ethereum.domain.*

        // EIP-8141 frame transactions (spec 033 T007 P4): announced by hash only, as a blob tx is, and only one the pool
        // holds now (an `AnnounceTransactions` for a peer's Transactions message names txs before admission, and an
        // evicted or refused one must not be re-propagated), with no blob versioned hashes ([[frameServable]]: a
        // blob-carrying one stays on this node, B-901) and only while type 6 is active at the head.
        val announceFrames = txs.exists(_.tx.isInstanceOf[FrameTransaction]) && frameGossipActive()
        val txSeq = txs
          .groupBy(_.hash)
          .values
          .map(_.head)
          .toSeq
          .filter(stx =>
            stx.tx match
              case ft: FrameTransaction => announceFrames && frameServable(ft, stx.hash.value)
              case _                    => true
          )

        /** The cells that an eth/72 peer is told of with `stx`. */
        def maskOf(stx: SignedTransaction): Option[ByteString] =
          blobHoldings.get(stx.hash.value) match
            case Some(held: BlobHolding.Sampled) => Some(BlobCells.maskOf(held.announced))
            case _                               => Option.when(isBlobTx(stx))(BlobCells.AllMask)
        for
          peer <- peers
          eth72 = connectedPeerCapabilities.get(peer.id).contains(Capability.ETH72)
          unknown = txSeq.filterNot(stx => isTxKnown(stx, peer.id) || (!eth72 && isSampled(stx.hash.value)))
          // a message has one mask, for all of its blob txs: one message for each, the other txs with the first
          masks = if eth72 then unknown.flatMap(maskOf).distinct else Nil
          mask <- if masks.isEmpty then Seq(None) else masks.map(Some(_))
        do
          val txsToNotify =
            if masks.sizeIs <= 1 then unknown
            else unknown.filter(stx => maskOf(stx).orElse(masks.headOption) == mask)
          if txsToNotify.nonEmpty then
            val hashes = txsToNotify.map(_.hash.value)
            val types = txsToNotify.map { stx =>
              stx.tx match
                case _: LegacyTransaction         => 0.toByte
                case _: TransactionWithAccessList => Transaction.Type01
                case _: TransactionWithDynamicFee => Transaction.Type02
                case _: BlobTransaction           => Transaction.Type03
                case _: SetCodeTransaction        => Transaction.Type04
                case _: FrameTransaction          => FrameTransaction.Type
            }
            // A blob tx travels in its network form, 0x03 || rlp([tx, blobs, commitments, proofs]). That is
            // what GetPooledTransactions serves, so its length is the size a peer checks the reply against. An
            // eth/72 peer is served the form without its blobs (EIP-8070), so it is told that form's length:
            // go-ethereum drops a peer whose delivery differs from its announcement by more than 8 bytes.
            val sizes = txsToNotify.map { stx =>
              blobHoldings.get(stx.hash.value) match
                case Some(held: BlobHolding.Sampled) => BigInt(held.body.length)
                case Some(BlobHolding.Full(networkForm)) =>
                  val served = if eth72 then BlobCells.stripBlobs(networkForm).getOrElse(networkForm) else networkForm
                  BigInt(served.length)
                case None => BigInt(ranking.bytesOf(stx.hash.value).getOrElse(networkLength(stx)))
            }
            // ETH72 peers require the 4-field announcement (adds a cell mask, EIP-8070) — same wire code as the
            // 3-field ETH68+ form, but a strictly different RLP shape (see ETHPackets.NewPooledTransactionHashes72's
            // doc comment). The mask covers every blob tx of the message: all ones for those this node holds in full
            // (a provider), the cells it keeps for others; one that has no blob tx carries no cells.
            val announcement: MessageSerializable =
              if eth72 then
                val cells = mask.getOrElse(ETHPackets.NewPooledTransactionHashes72.NoCustody)
                ETHPackets.NewPooledTransactionHashes72(types, sizes, hashes, cells): MessageSerializable
              else ETHPackets.NewPooledTransactionHashes(types, sizes, hashes): MessageSerializable
            networkPeerManager ! NetworkPeerManagerActor.SendMessageCmd(announcement, peer.id)
            txsToNotify.foreach(stx => setTxKnown(stx, peer.id))

    /** Handle an inbound NewPooledTransactionHashes announcement (ETH67+ 3-field, or ETH72's 4-field form): record each
      * announcement's (type, size) for later validation against this peer's PooledTransactions reply, and request the
      * hashes we neither hold nor are already fetching from another peer (see [[PendingAnnouncements]]: one requester
      * per hash, the other announcers are alternates). Shared by both wire shapes. ETH72's cell mask was applied by the
      * caller: the blob txs of an announcer that does not hold every cell are left out before this is called, and what
      * is fetched of the others is every data cell ([[requestCells]]).
      *
      * At most [[MaxTxAnnounces]] hashes are tracked for `peerId` at once: the excess of the hashes not in the pool is
      * dropped before it is recorded, as go-ethereum's tx fetcher drops it.
      */
    def requestUnknownAnnouncedHashes(
        hashes: Seq[ByteString],
        types: Seq[Byte],
        sizes: Seq[BigInt],
        peerId: PeerId
    ): Unit =
      // read once, and only for an announcement that names a type-6 hash
      lazy val frameFetchActive = frameGossipActive()
      // A peer above its frame validation debt ceiling, or any peer while the node is (B-871), has its type-6 hashes
      // left untracked: what it would deliver would be withheld unverified. Fetching an announced hash is optional, so
      // this is no wire change; another announcer's announcement is fetched as usual. A deliberate difference from
      // go-ethereum, whose tx fetcher tracks every announcement (`Notify` reads no debt) and withholds at delivery only;
      // herald judged it wire-legal (B-871 review).
      lazy val frameWithheld = frameDebt.withholds(debtorOf(peerId))
      val unknown: Vector[(ByteString, Byte, BigInt)] = hashes.iterator
        .zip(types)
        .zip(sizes)
        // A blob tx whose cells are on their way is held: asking for it again would fetch it twice.
        // A type-6 hash is fetched only where type 6 is active at the pool's point for the head (Nethermind's
        // `CanRequestPooledTransaction`, Eth68ProtocolHandler.cs:292-304 @ 5a0cbab4: no type-6 hash before the fork),
        // and not one this pool refused or evicted a moment ago (go-ethereum's `underpriced` set). An announcement
        // cannot tell a blob-carrying frame tx from a blob-less one; the delivery is refused (TxAdmission, P8).
        .collect {
          case ((hash, txType), size)
              if !heldEnough(hash) && !cellFetches.fetches.contains(hash) && !refusedTxs.contains(hash) &&
                !roomless.contains(hash) &&
                !sidecarQueue.holds(hash) &&
                (txType != com.chipprbots.ethereum.domain.Transaction.Type03 || mayServe(hash, peerId)) &&
                (txType != FrameTransaction.Type ||
                  (frameFetchActive && !refusedFrames.contains(hash) && !nodeFaultFrames.contains(hash) &&
                    !frameQueue.holds(hash) && !parkedFrames.contains(hash) && !heldVerdict(hash) &&
                    !frameWithheld)) =>
            (hash, txType, size)
        }
        .toVector
      hashes.iterator.zip(types).zip(sizes).foreach { case ((hash, txType), size) =>
        // it may be asked if the copy being verified is no good
        if sidecarQueue.holds(hash) then
          sidecarQueue.addAlternate(hash, PendingAnnouncements.Announcement(txType, size, peerId))
        // or if its cells cannot be had
        else if cellFetches.fetches.contains(hash) then noteWhole(hash, size, peerId)
      }
      val used = pendingAnnouncements.announcedBy(peerId)
      metrics.announcementsReceived(unknown.size)
      val tracked = unknown.take(math.max(0, MaxTxAnnounces - used))
      if tracked.size < unknown.size then
        context.log.debug(
          "Dropping {} of {} announced tx hash(es) from peer {}: {} already tracked (cap {})",
          unknown.size - tracked.size,
          unknown.size,
          peerId,
          used,
          MaxTxAnnounces
        )
      tracked.foreach { case (hash, txType, size) => pendingAnnouncements.announce(hash, txType, size, peerId) }
      fetchFrom(Seq(peerId), "announced")

    /** `peerId` serves the blob tx `hash` with its blobs, if it speaks no eth/72. */
    def noteWhole(hash: ByteString, size: BigInt, peerId: PeerId): Unit =
      if connectedPeers.contains(peerId) && !connectedPeerCapabilities.get(peerId).contains(Capability.ETH72) then
        cellFetches = cellFetches.announced(peerId, hash, size, BlobFetchPlanner.Whole)

    /** Send each of `peers` its next GetPooledTransactions, if it has none in flight and something to fetch
      * ([[PendingAnnouncements.schedule]]: one request per peer, at most [[MaxTxRetrievals]] hashes and 128 KiB of
      * announced txs, B-028), of the blob txs only those there is room to verify ([[roomFor]]).
      */
    def fetchFrom(peers: Iterable[PeerId], why: String): Unit = fetchWithin(peers, why, new BlobRoom)

    def fetchWithin(peers: Iterable[PeerId], why: String, room: BlobRoom): Unit =
      peers.iterator.filterNot(droppedPeers).foreach { peerId =>
        val requestId = ETHPackets.nextRequestId
        val hashes = pendingAnnouncements.schedule(peerId, requestId, roomFor(peerId, room))
        if hashes.nonEmpty then
          context.log.debug("Requesting {} announced tx(s) from peer {} ({})", hashes.size, peerId, why)
          metrics.fetchRequested(hashes.size)
          networkPeerManager ! NetworkPeerManagerActor.SendMessageCmd(
            ETHPackets.GetPooledTransactions(requestId, hashes),
            peerId
          )
      }

    /** Whether `sender`'s pending-nonce mark no longer stands for anything pooled, for a frame transaction below it
      * (B-889 review W1): where the pool-state rules apply and the sender has nothing in the pool. The head's state
      * then decides its nonce (`FramePoolAdmission.stateRejection`: the account's nonce exactly). Since B-895 the mark
      * of such a sender is taken away when its last transaction leaves ([[settlePendingNonces]]), at the next
      * [[refresh]]; this holds for the time between, and for a job that waited in the queue across it.
      */
    def frameMarkStale(sender: Address): Boolean =
      TxAdmission.poolStateRulesApply && senderIndex.pooledFrom(sender).isEmpty

    /** Update pendingNonces high-water mark for accepted transactions. */
    def updatePendingNonces(txs: Iterable[SignedTransactionWithSender]): Unit =
      txs.foreach { stx =>
        val nextNonce = stx.tx.tx.nonce + 1
        val current = pendingNonces.getOrElse(stx.senderAddress, BigInt(0))
        if nextNonce > current then pendingNonces = pendingNonces.updated(stx.senderAddress, nextNonce)
      }

    /** Peer transactions that passed [[validateAgainstState]], with what the pool-state rules read for them. */
    case class StateChecked(
        txs: Set[SignedTransactionWithSender],
        accounts: Map[Address, Account] = Map.empty,
        head: Option[BlockHeader] = None,
        // a frame transaction's payer other than its sender, as the head's state holds it (slice P6)
        payers: Map[Address, Option[Account]] = Map.empty,
        // B-875: the hashes among `txs` below their sender's pending-nonce gate, each at the nonce of a pooled tx it
        // may replace ([[admit]] applies the price bump and removes the pooled one)
        replacing: Set[ByteString] = Set.empty
    )

    /** The transactions of senders the pool already holds a nonce for: all it can take without the head's state. The
      * rest are refused for the node's own want of state, which flood control does not count against the peer.
      */
    def sendersWithNonces(txs: Set[SignedTransactionWithSender]): Set[SignedTransactionWithSender] =
      val kept = txs.filter(stx => pendingNonces.contains(stx.senderAddress))
      txs.foreach(stx => if !kept.contains(stx) then noteFlood(stx.tx.hash.value, TxFloodControl.Outcome.NotCounted))
      kept

    /** Validate transactions against the current chain state. Rejects: stale nonces, insufficient balance for value +
      * gas. Returns only transactions that pass state validation, with the senders' accounts and the head read.
      */
    def validateAgainstState(
        txs: Set[SignedTransactionWithSender],
        fromPeer: Boolean = true,
        claimsVerified: Set[ByteString] = Set.empty
    ): StateChecked =
      // 1. The pending-nonce gate first (no MPT state needed). A tx below it at the nonce of a pooled tx of its sender
      // may replace that one (B-875: go-ethereum's and core-geth's `list.Add`, which takes a remote replacement as a
      // local one). One at a nonce the pool holds no tx at (a tx that left the pool unmined while a later one of its
      // sender stayed, or a used nonce) is left to the account's nonce at the head (B-895: go-ethereum and core-geth
      // have no such gate, `txpool.ValidateTransactionWithState`), and is not taken without the head's state, as a
      // replacement is not. A frame transaction below it may replace only a pooled
      // frame transaction at its sender and nonce (B-889, EIP-8141 "Replacement and Eviction", go-ethereum framepool
      // `checkReplacement`), and only where the pool-state rules apply, which hold its price bump
      // ([[poolRuleRejection]]). Where they apply, a frame transaction whose sender has nothing pooled is not held by
      // the mark either ([[frameMarkStale]]); any other frame transaction below it is dropped uncounted, as before
      // (B-871's accounting pins it). The price bump is [[admit]]'s, once the head's state is read below.
      val replacing = Set.newBuilder[ByteString]
      // below the gate at a nonce the pool holds no tx at: the head's state decides (B-895)
      val belowGate = Set.newBuilder[ByteString]
      val afterPendingNonceCheck = txs.filter { stx =>
        pendingNonces.get(stx.senderAddress) match
          case Some(nextExpected) if stx.tx.tx.nonce < nextExpected && stx.tx.tx.isInstanceOf[FrameTransaction] =>
            val replaces = TxAdmission.poolStateRulesApply &&
              senderIndex.pooledFrameAt(stx.senderAddress, stx.tx.tx.nonce, stx.tx.hash.value).isDefined
            if replaces then replacing += stx.tx.hash.value
            replaces || frameMarkStale(stx.senderAddress)
          case Some(nextExpected) if stx.tx.tx.nonce < nextExpected =>
            val replaces = senderIndex.pooledAt(stx.senderAddress, stx.tx.tx.nonce, stx.tx.hash.value).isDefined
            if replaces then replacing += stx.tx.hash.value else belowGate += stx.tx.hash.value
            true
          case _ => true
      }
      val replacements = replacing.result()
      val unplaced = belowGate.result()
      // Without the head's state a replacement is not taken: its balance and nonce cannot be checked. Nor is a tx below
      // the gate at a nonce the pool holds no tx at (B-895), whose nonce may be one the chain used. Nor is a frame
      // transaction (B-858 review W3): its nonce, balance, expiry and prefix are checked only against the head's state,
      // and a peer's would reach its simulation with an empty account. Not the sender's fault: uncounted, unremembered.
      def withoutState(candidates: Set[SignedTransactionWithSender]): Set[SignedTransactionWithSender] =
        candidates.filter { stx =>
          val replaces = replacements.contains(stx.tx.hash.value)
          val frame = stx.tx.tx.isInstanceOf[FrameTransaction]
          val below = unplaced.contains(stx.tx.hash.value)
          if replaces then metrics.rejected(TxPoolMetrics.ReplacementWithoutState)
          if below then metrics.rejected(TxPoolMetrics.NonceBelowPending)
          if replaces || frame || below then noteFlood(stx.tx.hash.value, TxFloodControl.Outcome.NotCounted)
          !replaces && !frame && !below
        }

      // 2. Minimum tip: the pool's rule for the head, stated once in TxAdmission.tipRejection (ETH: tip cap >= minTip,
      // geth's txpool.pricelimit; ETC, ECIP-1122: the tip paid at the current base fee >= 1 wei (min-tip is not read on ETC),
      // minTip from it).
      val bestHeaderOpt = Option(blockchainReader).flatMap(_.getBestBlock).map(_.header)
      // 3. TxAdmission.headRejection, the rules local submission applies (go-ethereum and core-geth:
      // txpool.ValidateTransaction): its size, a type active at the head, and gas a block at the head can hold; for one
      // back from a reorganised block, returningRejection. No head (a pool built without a reader): no gate.
      val afterTipAndTypeCheck = afterPendingNonceCheck.filter { stx =>
        // 4. A frame transaction (EIP-8141, spec 033 T007), from a peer or taken back at a reorganisation, meets the
        // rules local submission applies to it that read no state, before any account is read: the static constraints,
        // the prefix and its caps, then the proof claims ("Acceptance Algorithm" steps 2, 3 and 5; go-ethereum's
        // `FrameTxValidateStatic` then `admission.go` claims-first order). Its sender's account is read after. A peer's
        // frame transaction whose claims were verified off this actor (`claimsVerified`, B-871) meets the rest again at
        // this head, its claims not verified twice.
        val rejection = TxAdmission
          .tipRejection(stx.tx.tx, bestHeaderOpt)
          .orElse(bestHeaderOpt.flatMap { head =>
            if fromPeer then TxAdmission.headRejection(stx.tx, head)
            else TxAdmission.returningRejection(stx.tx.tx, head)
          })
          .orElse(stx.tx.tx match
            case ft: FrameTransaction =>
              bestHeaderOpt match
                case Some(head) =>
                  val at = ForkPoint.admission(head)
                  (if claimsVerified.contains(stx.tx.hash.value) then FramePoolAdmission.preClaimAdmission(ft, at)
                   else FramePoolAdmission.admission(ft, at)).left.toOption
                // no head to evaluate against: a peer's is not taken; a reinjected one is as before
                case None =>
                  Option.when(fromPeer)(TxAdmission.Rejection.FrameNotYet("a chain head to evaluate at", "T009"))
            case _ => None
          )
        rejection match
          case Some(r) =>
            context.log.debug("Rejecting tx {} from {}: {}", stx.tx.hash.toHex, stx.senderAddress, r.message)
            metrics.rejected(r)
            refuseFrame(stx, r)
            false
          case None => true
      }

      if blockchainReader == null || !readsState then StateChecked(withoutState(afterTipAndTypeCheck))
      else
        try
          import com.chipprbots.ethereum.domain.Account
          import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
          import MerklePatriciaTrie.defaultByteArraySerializable

          // One scope of reads for the whole check (spec 018, B-238): the best block read here may be one the disk has
          // moved past by the time its state is taken, and a block behind the head is handed out only inside a scope.
          // Without one its state is not held, and the fallback below drops every transaction of an unseen sender.
          ReadScope.run(blockchainReader.getBestBlock match
            case Some(bestBlock) =>
              // The account trie of the best block, in that block's state (spec 018 Track C, C2b): any failure to read
              // it, a state that is not held included, is the fallback below.
              val mptStorage = blockchainReader.stateAt(bestBlock.header).forOwner(None)
              val stateTrie = MerklePatriciaTrie[Array[Byte], Account](bestBlock.header.stateRoot.toArray, mptStorage)(
                using
                defaultByteArraySerializable,
                Account.accountSerializer
              )

              val accountsBySender = afterTipAndTypeCheck
                .map(_.senderAddress)
                .map { senderAddress =>
                  val addressHash = com.chipprbots.ethereum.crypto.kec256(senderAddress.toArray)
                  senderAddress -> stateTrie.get(addressHash)
                }
                .toMap

              def accountAt(address: Address): Option[Account] =
                stateTrie.get(com.chipprbots.ethereum.crypto.kec256(address.toArray))
              // A frame transaction's sender with no account at the head is the empty account, as local submission and
              // the head's revalidation read it (a deploy's or a sponsored transaction's sender has none until its own
              // block): its frame rules decide on it. Any other transaction of a sender with no account is dropped here,
              // as before.
              def senderAccount(stx: SignedTransactionWithSender): Option[Account] =
                accountsBySender
                  .get(stx.senderAddress)
                  .flatten
                  .orElse(stx.tx.tx match
                    case _: FrameTransaction => Some(Account.empty(blockchainConfig.accountStartNonce))
                    case _                   => None
                  )
              val passed = afterTipAndTypeCheck.filter { stx =>
                senderAccount(stx).exists { account =>
                  val tx = stx.tx.tx
                  // Nonce not below the account's, a sender ECDSA may still sign for (EIP-7851) and balance covering
                  // the upfront cost: TxAdmission.stateRejection, the rule local submission applies. A peer's tx may
                  // not run more than 1024 ahead of the account. A frame transaction (here only one a reorganisation
                  // took off the chain) meets the rules local submission applies to it: the ones that read no state,
                  // then the direct evaluation of its prefix at the head.
                  val at = ForkPoint.admission(bestBlock.header)
                  val refused = tx match
                    case ft: FrameTransaction =>
                      FramePoolAdmission
                        .stateRejection(ft, account, bestBlock.header, accountAt)
                        .orElse(Option.when(fromPeer)(peerExpiryRejection(ft, bestBlock.header)).flatten)
                        .orElse(frameSimulationRejection(stx, ft, account, bestBlock.header, fromPeer))
                    case _ => TxAdmission.stateRejection(tx, stx.senderAddress, account, at, codeByHash)
                  val tooFarAhead = tx.nonce >= account.nonce.toBigInt + 1024
                  // Counted, for the dashboard: the rule's own reason, or the gap rule's name. The result is the same
                  // conjunction as before.
                  refused.foreach { r =>
                    metrics.rejected(r)
                    refuseFrame(stx, r)
                  }
                  if refused.isEmpty && tooFarAhead then metrics.rejected(TxPoolMetrics.NonceTooFarAhead)
                  refused.isEmpty && !tooFarAhead
                }
              }
              val payers = passed.iterator
                .flatMap(stx =>
                  stx.tx.tx match
                    case ft: FrameTransaction => FramePoolAdmission.PayerUse.of(ft).map(_.payer)
                    case _                    => None
                )
                .filterNot(accountsBySender.contains)
                .map(payer => payer -> accountAt(payer))
                .toMap
              // the frame senders' empty accounts too, so that the pool's rules decide on their transactions
              val frameSenders = passed.iterator
                .filter(_.tx.tx.isInstanceOf[FrameTransaction])
                .flatMap(stx => senderAccount(stx).map(stx.senderAddress -> _))
                .toMap
              StateChecked(
                passed,
                frameSenders ++ accountsBySender.collect { case (address, Some(account)) => address -> account },
                Some(bestBlock.header),
                payers,
                replacements.intersect(passed.map(_.tx.hash.value))
              )
            case None =>
              // No best block — only accept txs from senders we've already seen, and no replacement
              StateChecked(withoutState(sendersWithNonces(afterTipAndTypeCheck)))
          )
        catch
          case _: Exception =>
            // MPT failed — only accept txs from senders with established pending nonces
            // (unknown senders can't be validated without state), and no replacement
            StateChecked(withoutState(sendersWithNonces(afterTipAndTypeCheck)))

    /** EIP-7851 "Validation" (EIP-7851 @ 3e077bf4): "When processing a new block, transaction pools should also evict
      * pending ECDSA-authenticated transactions whose sender now has an ECDSA-disabled delegation." A sender's code
      * becomes `0xef0101 || delegate` through SETSELFDELEGATE, run by its delegate code from any transaction that calls
      * it, or through an EIP-8141 frame transaction's set-delegate; so the transactions of a block do not name who
      * changed, and every pooled sender is read at the best block, as go-ethereum's reset reads every pending sender
      * (`legacypool.demoteUnexecutables`, `txpool.IsEOA`; branch hegota-devnet-0). One account read per pooled sender,
      * a code read only for one with code; and only where EIP-7851 is active at the best block, so on every other chain
      * nothing is read. The rule is [[TxAdmission.ecdsaDisabledRejection]], the EIP-7851 part of what admission refuses
      * ([[TxAdmission.senderCodeRejection]]).
      *
      * Such a sender's key can never sign again, so its transactions are dropped, not kept for a reorganisation, and
      * its nonce gate is set again from what it has left (B-898). A state that cannot be read evicts nothing: the next
      * reset reads it again.
      */
    def evictEcdsaDisabledSenders(): Unit =
      if blockchainReader != null && readsState then
        val pool = pendingTransactions.asMap()
        val ecdsaTxs = pool
          .values()
          .asScala
          .iterator
          .map(_.stx)
          .filterNot(_.tx.tx.isInstanceOf[com.chipprbots.ethereum.domain.FrameTransaction])
          .toSeq
        if ecdsaTxs.nonEmpty then
          try
            ReadScope.run(blockchainReader.getBestBlock match
              case Some(best) =>
                val at = ForkPoint.admission(best.header)
                if EvmConfig.forBlock(at.number, at.timestamp, blockchainConfig).eip7851Enabled then
                  // The best block's state, read through the reader's view of that block (spec 018 Track C)
                  val state = blockchainReader.stateAt(best.header)
                  val bySender = ecdsaTxs.groupBy(_.senderAddress)
                  val disabled = bySender.keySet.filter { sender =>
                    blockchainReader.accountIn(state, best.header, sender).exists { account =>
                      TxAdmission
                        .ecdsaDisabledRejection(bySender(sender).head.tx.tx, sender, account, at, codeByHash)
                        .isDefined
                    }
                  }
                  if disabled.nonEmpty then
                    val evicted = disabled.toSeq.flatMap(bySender)
                    context.log.info(
                      "Evicting {} pending transaction(s) of {} sender(s) whose ECDSA key is disabled (EIP-7851) at " +
                        "block {}",
                      evicted.size,
                      disabled.size,
                      best.header.number.value
                    )
                    evicted.filter(t => Option(pool.get(t.tx.hash.value)).exists(_.receivedFromLocalSource)).foreach {
                      t =>
                        context.log.warn(
                          "Dropping local transaction {} from the pool unmined: its sender {} has disabled ECDSA",
                          t.tx.hash.toHex,
                          t.senderAddress
                        )
                    }
                    remove(evicted.map(_.tx))
                    // settled from what is left, not lifted (B-898, beacon's review W1). Defensive since B-907: a
                    // frame transaction is not ECDSA-authenticated and would stay, but the subpool reservation, now
                    // applied without the head's state too (`TxAdmission.poolOnlyRejection`), keeps a sender from
                    // holding one beside the evicted txs, so nothing is left here today and settling equals lifting.
                    // Kept so that a path that ever pools the two side by side does not leave the frame tx ungated
                    gatesToSettle ++= disabled
              case None => ()
            )
          catch
            case scala.util.control.NonFatal(e) =>
              context.log.warn("ECDSA-disabled senders not read at the head: {}", e.getMessage)

    /** EIP-8141 "Acceptance Algorithm" step 6 for a frame transaction whose prefix runs code (spec 033 T007 P5,
      * [[FramePoolAdmission.simulationRejection]]), at `head`, recording its dependency set. A peer's is simulated in
      * its evaluation job, off this actor (B-858 S3): the dry run before the job skips it ([[framePeerDryRun]]), and at
      * the verdict, at the head the job ran against, the job's dependency set is recorded here
      * ([[verdictDependencies]]) before the pool's rules read it (the EIP-8151 signer limit, slice P7). A peer's prefix
      * that runs code with neither is refused. A transaction a reorganisation took back was in a block, and is
      * simulated.
      */
    def frameSimulationRejection(
        stx: SignedTransactionWithSender,
        ft: FrameTransaction,
        account: Account,
        head: BlockHeader,
        fromPeer: Boolean
    ): Option[TxAdmission.Rejection] =
      if !FramePoolAdmission.runsCode(ft, account) then
        forgetDependencies(stx.tx.hash.value)
        None
      else if fromPeer then
        verdictDependencies match
          case Some((hash, deps, at)) if hash == stx.tx.hash.value && at == head.hash =>
            frameDependencies = frameDependencies.updated(hash, deps)
            None
          case Some((hash, _, _)) if hash == stx.tx.hash.value =>
            verdictHeadMoved = true
            Some(TxAdmission.Rejection.FrameRetry("the head moved while the verdict was decided"))
          case _ if framePeerDryRun => None
          case _                    =>
            // no simulation of it at this head: a pool without a prefix simulator, or a path that never ran one.
            // LEFT (herald N3): refused FrameNotYet and remembered, as a type the pool does not take yet; pinned by
            // FramePoolPeerDebtSpec "go to its job, and without a dependency set from it be refused at the verdict"
            Some(TxAdmission.Rejection.FrameNotYet("a validation prefix that runs code, not simulated", "B-858"))
      else
        FramePoolAdmission.classify(ft) match
          case Left(rejection) => Some(rejection)
          case Right(prefix)   =>
            // A simulation that throws (state the scratch world cannot read, a VM fault) refuses this transaction and
            // no other: the pool holds a code-running prefix only when it has simulated it. It is not left to the
            // caller's catch, which would stop the revalidation of every other pooled frame transaction, or admit this
            // one unsimulated on the add path (beacon's review of T007 P5).
            val simulated =
              try FramePoolAdmission.simulationRejection(ft, prefix, account, head, framePrefixSimulator)
              catch
                // the node's own fault (state it cannot read, either scheme): retryable, neither the sender's nor the
                // peer's (B-858 review W2)
                case fault @ FrameNodeFault(_) =>
                  context.log.warn(
                    "Frame transaction {}: validation prefix not simulated at block {}, state not read: {}",
                    stx.tx.hash.toHex,
                    head.number.value,
                    fault.toString
                  )
                  Left(TxAdmission.Rejection.FrameRetry("the head's state could not be read"))
                case scala.util.control.NonFatal(e) =>
                  context.log.warn(
                    "Frame transaction {}: validation prefix not simulated at block {}: {}",
                    stx.tx.hash.toHex,
                    head.number.value,
                    e.toString
                  )
                  Left(TxAdmission.Rejection.FramePrefixInvalid("the prefix could not be simulated at the head"))
            simulated match
              case Left(rejection) => Some(rejection)
              case Right(deps) =>
                deps.foreach(d => frameDependencies = frameDependencies.updated(stx.tx.hash.value, d))
                None

    /** The payer of a locally submitted frame transaction, its account at `head` (the state its admission read): the
      * sender's own (`account`) for a sender that pays, or read here for a paymaster. A state that cannot be read
      * refuses this transaction only.
      */
    def localPayerAccount(
        ft: FrameTransaction,
        sender: Address,
        account: Account,
        head: BlockHeader
    ): Either[TxAdmission.Rejection, Account] =
      FramePoolAdmission.PayerUse.of(ft).map(_.payer) match
        case None | Some(`sender`) => Right(account)
        case Some(_) if blockchainReader == null =>
          Left(
            TxAdmission.Rejection.FramePrefixInvalid("the payer's account cannot be read: the pool has no chain state")
          )
        case Some(payer) =>
          try
            Right(
              ReadScope
                .run(blockchainReader.accountAt(head, payer))
                .getOrElse(Account.empty(blockchainConfig.accountStartNonce))
            )
          catch
            // the node's own fault (state it cannot read, either scheme): retryable (B-858 review)
            case FrameNodeFault(fault) =>
              context.log.warn("Frame transaction from {}: payer {} not read at the head: {}", sender, payer, fault)
              Left(TxAdmission.Rejection.FrameRetry("the payer's account could not be read at the head"))
            case scala.util.control.NonFatal(e) =>
              context.log.warn(
                "Frame transaction from {}: payer {} not read at the head: {}",
                sender,
                payer,
                e.toString
              )
              Left(TxAdmission.Rejection.FramePrefixInvalid("the payer's account could not be read at the head"))

    /** EIP-8141 "Acceptance Algorithm" step 8 and "Replacement and Eviction" for a frame transaction the pool's other
      * rules admit (slice P6), against what the pool holds: the payer's exposure and the non-canonical paymaster cap
      * ([[FramePoolAdmission.payerRejection]], over [[framePayerUses]]), then EIP-8151's pending limit per recovered
      * address (slice P7, [[FrameSignerLimit.admission]] over [[frameSignerUses]]), then the pool's frame capacity
      * ([[frameCapacityVictims]]). `Right` holds the pooled frame transactions to evict for it, once it is pooled, each
      * with the reason it leaves.
      *
      * @param payer
      *   the payer's account at the head the transaction was admitted at (the empty account if it has none)
      * @param signers
      *   its prefix's signer uses ([[signerUsesOf]]); none for a prefix that was not simulated
      */
    def framePoolAdmits(
        stx: SignedTransactionWithSender,
        ft: FrameTransaction,
        payer: Account,
        head: BlockHeader,
        signers: Set[FrameSignerLimit.SignerUse]
    ): Either[TxAdmission.Rejection, Seq[(SignedTransactionWithSender, TxAdmission.Rejection)]] =
      FramePoolAdmission.classify(ft).flatMap { prefix =>
        FramePoolAdmission
          .payerRejection(ft, prefix, payer, framePayerUses.values.filter(_.payer == prefix.payer))
          .toLeft(())
          .flatMap(_ => frameSignerVictims(stx, ft, signers, head))
          .flatMap { forSigners =>
            val gone = forSigners.iterator.map(_._1.tx.hash.value).toSet
            frameCapacityVictims(stx, ft, head, gone)
              .map(forRoom => forSigners ++ forRoom.map(_ -> TxAdmission.Rejection.FrameCapacityUnderpriced))
          }
      }

    /** EIP-8151 "Pending Transaction Limit" for `stx` with `signers`, against the pooled frame transactions' uses
      * ([[frameSignerUses]]): the refusal, or the pooled ones a full other-digest share gives up for it.
      */
    def frameSignerVictims(
        stx: SignedTransactionWithSender,
        ft: FrameTransaction,
        signers: Set[FrameSignerLimit.SignerUse],
        head: BlockHeader
    ): Either[TxAdmission.Rejection, Seq[(SignedTransactionWithSender, TxAdmission.Rejection)]] =
      if signers.isEmpty then Right(Nil)
      else
        val pool = pendingTransactions.asMap()
        FrameSignerLimit
          .admission(
            stx.tx.hash.value,
            stx.senderAddress,
            signers,
            ft,
            signerPooled(),
            BaseFeeCalculator.calcBaseFee(head, blockchainConfig),
            txPoolConfig.frameSigners
          )
          .map(_.flatMap { case (hash, why) => Option(pool.get(hash)).map(_.stx -> why) })

    /** The pooled frame transactions that count against a signer, as [[FrameSignerLimit]] reads them. */
    def signerPooled(): Seq[FrameSignerLimit.Pooled] =
      val pool = pendingTransactions.asMap()
      frameSignerUses.iterator.flatMap { case (hash, (sender, uses)) =>
        Option(pool.get(hash)).map(_.stx.tx.tx).collect { case ft: FrameTransaction =>
          FrameSignerLimit.Pooled(hash, sender, uses, ft)
        }
      }.toSeq

    /** The pool's frame capacity, `frameSlots` slots of [[FrameSlotSize]] bytes (no more than `tx-pool-size`): the
      * pooled frame transactions to evict for `ft`, lowest in EIP-8141's eviction order first (the nearest expiry
      * deadline, then the lowest effective tip at the next block's base fee: [[FramePoolAdmission.evictionOrder]];
      * invalid ones have left at the last head), or a refusal when `ft` does not outrank each of them. The transaction
      * it replaces (the same sender) is not counted, nor are the ones leaving for it already (`leaving`: the signer
      * limit's victims). go-ethereum's framepool `capacityVictims` decides the same way.
      */
    def frameCapacityVictims(
        stx: SignedTransactionWithSender,
        ft: FrameTransaction,
        head: BlockHeader,
        leaving: Set[ByteString]
    ): Either[TxAdmission.Rejection, Seq[SignedTransactionWithSender]] =
      def slots(t: SignedTransaction): Long =
        (ProposerTxSelection.blockItemSize(t) + FrameSlotSize - 1) / FrameSlotSize
      val pooled = pendingTransactions
        .asMap()
        .values()
        .asScala
        .iterator
        .map(_.stx)
        .filter(p =>
          p.tx.tx.isInstanceOf[FrameTransaction] && p.senderAddress != stx.senderAddress &&
            !leaving.contains(p.tx.hash.value)
        )
        .toSeq
      val cap = frameSlots.toLong.min(txPoolConfig.txPoolSize.toLong)
      val needed = pooled.iterator.map(p => slots(p.tx)).sum + slots(stx.tx) - cap
      if needed <= 0 then Right(Nil)
      else
        val baseFee = BaseFeeCalculator.calcBaseFee(head, blockchainConfig)
        val rank = FramePoolAdmission.evictionRank(ft, baseFee)
        def asFrame(p: SignedTransactionWithSender) = p.tx.tx.asInstanceOf[FrameTransaction]
        val order = FramePoolAdmission.evictionOrder(pooled)(asFrame, _.tx.hash.value, baseFee)
        // the shortest run of the lowest that frees enough slots; each must rank strictly below the newcomer
        val freed = order.iterator.scanLeft(0L)((acc, p) => acc + slots(p.tx)).drop(1)
        val count = freed.indexWhere(_ >= needed) + 1
        val victims = if count == 0 then order else order.take(count)
        def below(p: SignedTransactionWithSender) =
          val r = FramePoolAdmission.evictionRank(asFrame(p), baseFee)
          r._1 < rank._1 || (r._1 == rank._1 && r._2 < rank._2)
        if count == 0 || !victims.forall(below) then Left(TxAdmission.Rejection.FrameCapacityUnderpriced)
        else Right(victims)

    /** Evict what a transaction is to take the place of: frame transactions for EIP-8141's limits, and the lowest of a
      * full pool.
      */
    def makeRoom(victims: PoolVictims): Unit =
      val (lowest, frames) = victims.partition(_._2 == TxAdmission.Rejection.PoolFull)
      evictFrames(frames, "for room")
      lowest.foreach { (stx, _) =>
        val hash = stx.tx.hash.value
        // one submitted here, whose submitter has its hash, is said where an operator sees it (B-712)
        if Option(pendingTransactions.getIfPresent(hash)).exists(_.receivedFromLocalSource) then
          context.log.warn(
            "Dropping local transaction {} from the pool unmined: the pool is full ({})",
            hash.toHex,
            txPoolConfig.txPoolSize
          )
        else context.log.debug("Evicting transaction {}: the pool is full", hash.toHex)
        metrics.evicted()
        gatesToSettle += stx.senderAddress
        roomless.add(hash)
        pendingTransactions.invalidate(hash)
      }

    /** Evict pooled frame transactions, each with the reason it leaves: said at WARN for one submitted here (its
      * submitter was given a hash), counted by reason, remembered as refused so that no peer's announcement of it is
      * fetched again and it is never re-propagated ("Evicted and replaced transactions must not be re-propagated"), and
      * its sender's nonce gate set again from what it has left (B-898). The payer's reservation goes with it
      * ([[framePayerUses]]).
      */
    def evictFrames(evicted: Seq[(SignedTransactionWithSender, TxAdmission.Rejection)], at: String): Unit =
      if evicted.nonEmpty then
        val pool = pendingTransactions.asMap()
        evicted.foreach { case (stx, why) =>
          val local = Option(pool.get(stx.tx.hash.value)).exists(_.receivedFromLocalSource)
          if local then
            context.log.warn(
              "Dropping local frame transaction {} from the pool unmined {}: {}",
              stx.tx.hash.toHex,
              at,
              why.message
            )
          else context.log.debug("Evicting frame transaction {} {}: {}", stx.tx.hash.toHex, at, why.message)
          metrics.rejected(why)
          refuseFrame(stx, why)
        }
        remove(evicted.map(_._1.tx))
        // Settled from what is left, at the next refresh, not lifted (B-898, beacon's review W1). Defensive since
        // B-907: one frame tx per sender and the subpool reservation (TxAdmission.framePoolRejection,
        // reservationRejection, and without the head's state poolOnlyRejection) leave such a sender nothing else, so
        // settling equals lifting on every path today. Kept so that a path that ever pools another tx beside a frame tx
        // does not leave it ungated (a second tx at its nonce pooled beside it, not judged as its replacement). The
        // explicit removal is not seen by the cache's removal listener.
        gatesToSettle ++= evicted.iterator.map(_._1.senderAddress)

    /** EIP-8141 "Revalidation" (spec 033 T007 P3, P5; off this actor since B-858 S5): at a new head, each pending frame
      * transaction meets its type gate and the checks of its prefix against the head's state
      * ([[FramePoolAdmission.stateRejection]]) again, and leaves the pool if it fails: its nonce spent or its balance
      * below `max_fee`, the canonical code gone from `EXPIRY_VERIFIER`, or its deadline below the head's timestamp. A
      * prefix direct evaluation decides is evaluated again; its claims depend on no state and are not verified again.
      *
      * A prefix that runs code ([[FramePoolAdmission.runsCode]]) is simulated again only when the head changed what its
      * dependency set recorded ([[frameDependencies]]: the tracked fields of each account it read, and the sender's
      * slots, and since slice P7 the code class of each address an EIP-8151 ECRECOVER recovered), or when it has none
      * recorded. A prefix that no longer runs code forgets its set. The EIP asks to re-simulate the transactions whose
      * tracked dependencies "were touched by the block"; comparing the values at the new head is that, read from the
      * state rather than from the block, so a reorganisation is covered too. go-ethereum's framepool keys the same
      * decision on the block's access list (`reset.go` `headChanges`); keying it on the head block's EIP-7928 access
      * list is B-863.
      *
      * The revalidation's state reads and simulations run off this actor, in one batch per head
      * ([[FrameRevalidation]]): batches are serialised (one running, one waiting at most, the waiting one the latest
      * head's), and until the pool is reconciled with its head no frame transaction is admitted ([[frameGateOpen]]).
      * What still reads state on this actor at a head: the reorganisation's reinjected transactions, admitted by
      * [[admit]] before this is called, a reinjected frame transaction whose prefix runs code simulated here too
      * ([[frameSimulationRejection]]); bounded by the frame transactions of the blocks the reorganisation dropped, one
      * pending per sender, each at most `MAX_VERIFY_GAS`. The sets and signer uses of transactions no longer pooled are
      * swept here, at every head, as before.
      */
    def revalidateFrameTxs(): Unit =
      if blockchainReader != null && readsState then
        val pool = pendingTransactions.asMap()
        // sets of transactions no longer pooled, swept at every head, a pool holding no frame tx included (the removal
        // listener drops each as its transaction leaves; this catches what a path that never pooled it left)
        frameDependencies = frameDependencies.filter((hash, _) => pool.containsKey(hash))
        frameSignerUses = frameSignerUses.filter((hash, _) => pool.containsKey(hash))
        frameUndecided = frameUndecided.filter((hash, _) => pool.containsKey(hash))
        val read = frameHead()
        headUnread = read.isEmpty
        if read.isEmpty then
          // reached on every chain at a head whose block is not held (after a SNAP pivot, say): a WARN only where a
          // frame transaction is pooled, which is where it has an effect
          if pool.values().asScala.exists(_.stx.tx.tx.isInstanceOf[FrameTransaction]) then
            context.log.warn("Frame transactions not revalidated: no head to read at a head reset")
          else context.log.debug("No head to read at a head reset; no frame transaction is pooled")
        read.foreach { head =>
          resetHead = Some(head)
          recentHeads = recentHeads.updated(head.hash.value, head)
          if recentHeads.size > RecentHeadMemory then
            recentHeads = recentHeads.drop(recentHeads.size - RecentHeadMemory)
          if runningBatch.isDefined then
            // one waits at most: a newer head replaces it, and is snapshotted only when it starts
            if waitingHead.isDefined then metrics.frameRevalidationCoalesced()
            waitingHead = Some(head)
          else startRevalidation(head)
        }

    /** Snapshot the pooled frame transactions and start their batch at `head`. With none pooled there is nothing to
      * reconcile: the pool is reconciled with `head` at once.
      */
    def startRevalidation(head: BlockHeader): Unit =
      val frameTxs = pendingTransactions
        .asMap()
        .values()
        .asScala
        .iterator
        .collect { case ptx if ptx.stx.tx.tx.isInstanceOf[FrameTransaction] => ptx }
        .toSeq
      if frameTxs.isEmpty then
        unreconciled = false
        clearNodeFaults() // a new head with nothing to revalidate: as an applied batch (review K4)
        frameGateOpened()
      else
        revalidationIds += 1
        val batch = FrameRevalidation.Batch(
          head,
          revalidationIds,
          frameTxs.map { ptx =>
            FrameRevalidation.Pooled(
              ptx.stx,
              ptx.stx.tx.tx.asInstanceOf[FrameTransaction],
              frameDependencies.get(ptx.stx.tx.hash.value),
              ptx
            )
          }
        )
        // the signer uses each had at the snapshot: what "held its room before this head" means at apply
        val before = frameTxs.iterator.flatMap { ptx =>
          frameSignerUses.get(ptx.stx.tx.hash.value).map { case (_, uses) => ptx.stx.tx.hash.value -> uses }
        }.toMap
        runningBatch = Some(batch -> before)
        val result =
          try FrameRevalidation.onExecutor(revalidationContext, batch, blockchainReader, framePrefixSimulator)
          catch case scala.util.control.NonFatal(e) => Future.failed(e)
        val token = incarnation
        context.pipeToSelf(result)(FrameRevalidated(token, batch.id, _))

    /** Whether `ancestor` is `head` or on the chain that leads to it, read from the heads this pool has reset to and,
      * past them, the stored headers. A link that cannot be read answers no.
      */
    def onChainOf(ancestor: BlockHeader, head: BlockHeader): Boolean =
      @scala.annotation.tailrec
      def walk(h: BlockHeader, steps: Int): Boolean =
        if h.hash == ancestor.hash then true
        else if h.number.value <= ancestor.number.value || steps <= 0 then false
        else
          val parent = recentHeads
            .get(h.parentHash.value)
            .orElse(
              try blockchainReader.getBlockHeaderByHash(h.parentHash)
              catch case scala.util.control.NonFatal(_) => None
            )
          parent match
            case Some(p) => walk(p, steps - 1)
            case None    => false
      walk(head, RecentHeadMemory)

    /** A head's revalidation batch is back ([[FrameRevalidation]]). A reply to an earlier incarnation of the pool, or
      * to a batch this one is not running, is ignored. Otherwise the batch is done, whatever its head: the waiting
      * batch, if any, starts after it.
      *
      * A result whose head is on the chain of the pool's head is applied, even if a newer head has arrived since (as
      * go-ethereum's serialised `Reset` always commits), in the order the synchronous revalidation had: evict the
      * transactions invalid at the head, rebuild the dependency sets, then each payer's accounting ([[payerOverflow]]),
      * then the EIP-8151 signer tallies ([[signerOverflow]]). Each decision touches a transaction only if it is still
      * the pooling that was snapshotted (the same entry: not removed, replaced, mined or pooled again since) and its
      * dependency set is the one snapshotted, so a set recorded at a newer head is never overwritten. A decision taken
      * at an older head on the same chain is what the synchronous revalidation would have applied at that head; the
      * waiting batch then corrects it at the pool's head.
      *
      * A result decided at a head a reorganisation abandoned is dropped whole (counted): its evictions were true of a
      * chain the node has left, and an eviction is remembered as refused. The waiting batch, at the pool's head,
      * decides instead.
      *
      * The evictions are the node's own maintenance, not a peer's refusal: they go through [[evictFrames]], which
      * charges no peer and reports nothing to flood control (B-873).
      *
      * A batch that failed (a state-read fault, a fatal error on its thread) evicts nothing, is said at WARN, and
      * leaves the pool unreconciled until a later batch applies: frame transactions are refused retryably meanwhile,
      * and the next head's batch reads every pooled frame transaction again. Until a batch applies the pool may hold a
      * transaction a head made invalid; a payload build drops it by import's frame execution.
      */
    def onFrameRevalidated(token: AnyRef, id: Long, result: Try[FrameRevalidation.Result]): Unit =
      runningBatch match
        case Some((batch, before)) if (token eq incarnation) && batch.id == id =>
          runningBatch = None
          result match
            case Failure(e) =>
              metrics.frameRevalidationFailed()
              unreconciled = true
              // the local submissions held for it are answered now, retryably, as a new one would be (review K3)
              val held = heldLocals
              heldLocals = Vector.empty
              held.foreach { h =>
                val why =
                  TxAdmission.Rejection.FrameRetry("the pool could not revalidate its frame transactions at the head")
                metrics.rejected(why)
                h.msg.replyTo ! Left(why)
              }
              // not silent (beacon's review of T007 P3): a state fault here leaves stale frame transactions pooled
              context.log.warn(
                "Pending frame transactions not revalidated at block {}; frame transactions refused until a later " +
                  "head's revalidation applies: {}",
                batch.head.number.value,
                e.toString
              )
            case Success(r) =>
              metrics.frameRevalidationDuration(r.durationNanos)
              // revalidation slower than the chain: a newer head already waits (said once per such head; the
              // coalesced metric counts every head that never got its own batch)
              waitingHead.filterNot(h => slowWarnedAt.contains(h.hash.value)).foreach { next =>
                slowWarnedAt = Some(next.hash.value)
                context.log.warn(
                  "Frame revalidation at block {} took {} ms; block {} arrived meanwhile and waits",
                  r.head.number.value,
                  r.durationNanos / 1_000_000L,
                  next.number.value
                )
              }
              if resetHead.forall(h => onChainOf(r.head, h)) then
                metrics.frameRevalidationApplied()
                unreconciled = false
                // a hole a node fault met may be healed at this head: those hashes may be judged again (review K4)
                clearNodeFaults()
                applyRevalidation(batch, before, r)
              else
                metrics.frameRevalidationDropped()
                context.log.debug(
                  "Frame revalidation at block {} dropped: a reorganisation left it",
                  r.head.number.value
                )
          waitingHead match
            case Some(next) =>
              waitingHead = None
              startRevalidation(next)
            case None => if frameGateOpen then frameGateOpened()
        case _ =>
          context.log.debug("Frame revalidation reply {} ignored: not a batch this pool is running", id)

    def applyRevalidation(
        batch: FrameRevalidation.Batch,
        before: Map[ByteString, Set[FrameSignerLimit.SignerUse]],
        r: FrameRevalidation.Result
    ): Unit =
      val pool = pendingTransactions.asMap()
      val at = s"at block ${r.head.number.value}"
      val snapshotted = batch.txs.iterator.map(p => p.hash -> p).toMap
      // the same pooling as at the snapshot, its dependency set unchanged since
      def same(hash: ByteString): Option[SignedTransactionWithSender] =
        snapshotted.get(hash).flatMap { p =>
          Option(pool.get(hash))
            .filter(ptx => (ptx: AnyRef) eq p.entry)
            .filter(_ => frameDependencies.get(hash) == p.dependencies)
            .map(_.stx)
        }
      val decided = r.decisions.flatMap((hash, decision) => same(hash).map(stx => (hash, stx, decision)))
      val invalid = decided.collect { case (hash, stx, FrameRevalidation.Decision.Invalid(why, crash)) =>
        crash.foreach(e =>
          context.log.warn("Frame transaction {}: validation prefix not simulated {}: {}", hash.toHex, at, e)
        )
        stx -> why
      }
      // undecided (a hole in its own state, review K1): kept as it was, counted; at the limit evicted unremembered
      val undecided = decided.collect { case (hash, stx, FrameRevalidation.Decision.Undecided(fault)) =>
        (hash, stx, fault)
      }
      metrics.frameRevalidationUndecided(undecided.size)
      frameUndecided = frameUndecided -- decided.iterator.map(_._1).filterNot(undecided.map(_._1).contains)
      val unsettled = undecided.flatMap { (hash, stx, fault) =>
        val times = frameUndecided.getOrElse(hash, 0) + 1
        frameUndecided = frameUndecided.updated(hash, times)
        Option.when(times >= txPoolConfig.frameUnpaidBuilds) {
          val local = Option(pool.get(hash)).exists(_.receivedFromLocalSource)
          context.log.warn(
            "Evicting {}frame transaction {} {}, unremembered: its state could not be read at {} heads in a row: {}",
            if local then "local " else "",
            hash.toHex,
            at,
            times,
            fault
          )
          frameUndecided = frameUndecided - hash
          stx -> TxAdmission.Rejection.FrameRetry(s"its state could not be read at $times heads in a row")
        }
      }
      // a peer's transaction pooled with a short lifetime and expired unmined charges its debtor, once (B-858 S3);
      // read before the eviction, whose removal listener drops the record
      invalid.foreach {
        case (stx, _: TxAdmission.Rejection.FrameExpired) =>
          peerExpiries.remove(stx.tx.hash.value).foreach { e =>
            val nanos = frameConfig.expiryCharge(e.measuredNanos)
            frameDebt.charge(e.debtor, nanos)
            metrics.frameExpiryCharged()
            context.log.debug(
              "Debtor {} charged {} µs: its frame transaction {}, pooled at timestamp {}, expired {} unmined",
              e.debtor,
              nanos / 1_000L,
              stx.tx.hash.toHex,
              e.admittedAt,
              at
            )
          }
        case _ => ()
      }
      // invalid against the head first ("Replacement and Eviction"); the unsettled with them, unremembered (FrameRetry)
      evictFrames(invalid ++ unsettled, at)
      // then the dependency sets of those still pooled, as the head left them
      decided.foreach {
        case (hash, _, FrameRevalidation.Decision.RunsNoCode) if pool.containsKey(hash) => forgetDependencies(hash)
        case (hash, _, FrameRevalidation.Decision.Simulated(deps)) if pool.containsKey(hash) =>
          deps.foreach(d => frameDependencies = frameDependencies.updated(hash, d))
        case _ => ()
      }
      // then each payer's accounting, over the payers the batch read (one with a transaction pooled since the snapshot
      // alone was checked against its head at its admission)
      val frameTxs = pool
        .values()
        .asScala
        .iterator
        .map(_.stx)
        .filter(stx =>
          stx.tx.tx match
            case ft: FrameTransaction => FramePoolAdmission.PayerUse.of(ft).exists(u => r.payers.contains(u.payer))
            case _                    => false
        )
        .toSeq
      evictFrames(payerOverflow(frameTxs, r.head, r.payers.get), at)
      // then the signer tallies, from the sets as they now are; "held its room before" is the snapshot's, so that a
      // transaction pooled after it never wins a tie against one that held its room (beacon's review of S5)
      evictFrames(signerOverflow(r.head, before), at)

    /** The pool is reconciled with its head. In this order: the peers' verdicts held meanwhile are decided (each finds
      * its head moved: a verdict that read the state, a node fault's included, is re-dispatched at this head on its
      * first attempt and refused retryably on its second, B-858 S3; the node-fault memory was cleared before this is
      * called, so a node fault of an older head marks nothing at this one); the local submissions held meanwhile are
      * answered by the normal local admission, read again at this head (review K3, N-W1); the peers' parked deliveries
      * go through the normal intake, each peer's in the order they came (review K2), and the ones it leaves undelivered
      * are asked of their other announcers; then queued jobs are dispatched.
      */
    def frameGateOpened(): Unit =
      if heldVerdicts.nonEmpty then
        val held = heldVerdicts
        heldVerdicts = Vector.empty
        held.foreach((job, verdict) => onFrameClaimsEvaluated(job, verdict))
      if heldLocals.nonEmpty then
        val held = heldLocals
        heldLocals = Vector.empty
        held.foreach(h => submitLocal(h.msg))
      if parkedFrames.nonEmpty then
        val parked = parkedFrames.values.toVector
        parkedFrames.clear()
        parkedBy.clear()
        parkedBytes = 0L
        metrics.framesUnparked(parked.size)
        // by peer, in the order each peer's first came, and within a peer in arrival order
        // (parkedFrames is insertion-ordered; the clock is too coarse to order by)
        val byPeer = scala.collection.mutable.LinkedHashMap.empty[(PeerId, String), Vector[SignedTransactionWithSender]]
        parked.foreach(p =>
          byPeer.update((p.peer, p.debtor), byPeer.getOrElse((p.peer, p.debtor), Vector.empty) :+ p.stx)
        )
        val kept = parked.iterator.map(p => p.stx.tx.hash.value -> p.alternates).toMap
        byPeer.foreach { case ((peer, debtor), txs) =>
          val undelivered = judgingDelivery(takeFramesFromPeer(txs, peer, Some(debtor), kept))
          // withheld for the debt, the queue full, the sender queued: its delivery forgot its other announcers, so
          // one kept at parking is asked (go-ethereum leaves such a transaction "undelivered for other announcers").
          // herald N6: the kept map is built once, so the unpark is O(parked) (bounded by max-queued, 1,024), no longer
          // a scan of every parked delivery per peer group
          undelivered.foreach(hash => askAlternate(hash, kept.getOrElse(hash, Nil), "parked delivery not taken"))
        }
      dispatchFrameEvaluations()

    /** The other announcers of `hash` to keep (B-858 S3): those `peer` is not, still tracked, then any kept earlier; at
      * most [[ParkedAlternates]].
      */
    def alternatesOf(
        hash: ByteString,
        peer: PeerId,
        kept: Map[ByteString, Seq[PendingAnnouncements.Announcement]] = Map.empty
    ): Seq[PendingAnnouncements.Announcement] =
      (pendingAnnouncements.announcersOf(hash) ++ kept.getOrElse(hash, Nil))
        .filterNot(_.peerId == peer)
        .distinctBy(_.peerId)
        .take(ParkedAlternates)

    /** Park `stx` from `peer` while the pool is not reconciled, if the queue's bounds, which parked and queued share,
      * have room for it (review K2): per debtor `max-queued-per-peer` against its queued and running jobs and its
      * parked ones; in all `max-queued` against the waiting jobs and the parked ones, and `max-queued-bytes` the same.
      */
    def park(stx: SignedTransactionWithSender, peer: PeerId, debtor: String): Boolean =
      val bytes = ProposerTxSelection.blockItemSize(stx.tx).toLong
      val fits =
        frameQueue.heldFor(debtor) + parkedBy.getOrElse(debtor, 0) < frameConfig.maxQueuedPerPeer &&
          frameQueue.queued + parkedFrames.size < frameConfig.maxQueued &&
          frameQueue.bytes + parkedBytes + bytes <= frameConfig.maxQueuedBytes
      if fits then
        val alternates = alternatesOf(stx.tx.hash.value, peer)
        parkedFrames.update(stx.tx.hash.value, ParkedFrame(stx, peer, debtor, bytes, clock(), alternates))
        parkedBy.update(debtor, parkedBy.getOrElse(debtor, 0) + 1)
        parkedBytes += bytes
      fits

    /** The held local submissions past their deadline are answered with a retryable refusal; the parked deliveries past
      * [[ParkedFrameMaxAge]] are dropped, unremembered (on the fetch-timeout tick).
      */
    def expireHeldFrames(): Unit =
      val now = clock()
      val (late, waiting) = heldLocals.partition(_.deadline <= now)
      heldLocals = waiting
      late.foreach { h =>
        val why =
          TxAdmission.Rejection.FrameRetry("the pool did not finish revalidating its frame transactions in time")
        metrics.rejected(why)
        h.msg.replyTo ! Left(why)
      }
      val tooOld = parkedFrames.valuesIterator.filter(_.at <= now - ParkedFrameMaxAge.toMillis).toVector
      tooOld.foreach { p =>
        parkedFrames.remove(p.stx.tx.hash.value)
        parkedBytes -= p.bytes
        parkedBy.updateWith(p.debtor)(_.map(_ - 1).filter(_ > 0))
        askAlternate(p.stx.tx.hash.value, p.alternates, "parked too long")
      }
      if tooOld.nonEmpty then
        metrics.framesDeferredForRevalidation(tooOld.size)
        context.log.debug("Dropped {} parked frame transaction(s), unreconciled for {}", tooOld.size, ParkedFrameMaxAge)

    /** A local submission ([[SubmitLocalTransaction]]): the pool's own rules against what it holds, then pooled or
      * refused, the answer to `msg.replyTo`.
      */
    def submitLocal(msg: SubmitLocalTransaction): Unit =
      (msg.signedTransaction.tx, frameHead()) match
        case (ft: FrameTransaction, Some(now)) if now.hash != msg.head.hash =>
          localFrameAt(ft, msg.sender, msg.frameDependencies, now, msg.head) match
            case Left(r) =>
              context.log.debug(
                "Refusing local tx {} from {}: {}",
                msg.signedTransaction.hash.toHex,
                msg.sender,
                r.message
              )
              metrics.rejected(r)
              msg.replyTo ! Left(r)
            case Right((account, deps)) =>
              submitLocalAt(msg.copy(account = account, head = now, frameDependencies = deps))
        case _ => submitLocalAt(msg)

    /** A local frame submission admitted at another head than the pool's (B-858 S3, beacon's N-W1): held while the pool
      * reconciled and answered at a later head, or raced by a head the pool took after the admission read its state.
      * Its sender is read again at `head` and the state rules applied ([[FramePoolAdmission.stateRejection]]); a prefix
      * that runs code at `head` is taken only with a dependency set the head left unchanged
      * ([[FramePrefixSimulator.unchangedAt]]), otherwise it is refused retryably: this actor does not simulate it
      * again, and resubmitting does, at the new head. Returns the sender's account and the dependency set to admit it
      * with.
      */
    def localFrameAt(
        ft: FrameTransaction,
        sender: Address,
        deps: Option[FramePrefixSimulator.Dependencies],
        head: BlockHeader,
        admittedAt: BlockHeader
    ): Either[TxAdmission.Rejection, (Account, Option[FramePrefixSimulator.Dependencies])] =
      // across a fork boundary the static and claim rules the admission applied may not be this head's (beacon N6):
      // not re-run here, so refused retryably; a resubmission is admitted under this head's rules
      val (was, now) = (ForkPoint.admission(admittedAt), ForkPoint.admission(head))
      val (evmWas, evmNow) =
        (
          EvmConfig.forBlock(was.number, was.timestamp, blockchainConfig),
          EvmConfig.forBlock(now.number, now.timestamp, blockchainConfig)
        )
      // a fee schedule may be an overlay's own instance: compared by its class, the rest of the config by value
      val sameEvm = evmWas.copy(feeSchedule = evmNow.feeSchedule) == evmNow &&
        evmWas.feeSchedule.getClass == evmNow.feeSchedule.getClass
      if FramePoolAdmission.claimRules(was) != FramePoolAdmission.claimRules(now) || !sameEvm then
        Left(TxAdmission.Rejection.FrameRetry("the fork rules changed since the transaction was admitted"))
      else
        try
          ReadScope.run {
            val state = blockchainReader.stateAt(head)
            def accountAt(address: Address): Option[Account] = blockchainReader.accountIn(state, head, address)
            val account = accountAt(sender).getOrElse(Account.empty(blockchainConfig.accountStartNonce))
            TxAdmission
              .typeRejection(ft, head)
              .orElse(FramePoolAdmission.stateRejection(ft, account, head, accountAt)) match
              case Some(r)                                           => Left(r)
              case None if !FramePoolAdmission.runsCode(ft, account) => Right((account, None))
              case None if deps.exists(d => framePrefixSimulator.exists(_.unchangedAt(d, head))) =>
                Right((account, deps))
              case None =>
                Left(
                  TxAdmission.Rejection.FrameRetry(
                    "the head moved while the transaction was admitted, and its validation prefix must be simulated again"
                  )
                )
          }
        catch
          case scala.util.control.NonFatal(e) =>
            context.log.warn(
              "Frame transaction: the sender's state at block {} not read: {}",
              head.number.value,
              e.toString
            )
            Left(TxAdmission.Rejection.FrameRetry("the head's state could not be read"))

    /** Whether `networkForm` is an EIP-8141 frame transaction's (its type byte leads it), not a blob transaction's. */
    def isFrameForm(networkForm: ByteString): Boolean = networkForm.headOption.contains(FrameTransaction.Type)

    /** The pool's own guard on a blob-carrying frame transaction a local submission hands it (B-901): refused where
      * this node takes none, and one without its sidecar's network form wherever it does. Admission
      * ([[TxAdmission.frameSidecarRejection]]) has verified the sidecar before it is sent here; this only keeps a
      * caller that skipped it from pooling one that a payload could not carry.
      */
    def blobFrameRejection(
        stx: SignedTransaction,
        networkForm: Option[ByteString],
        head: BlockHeader
    ): Option[TxAdmission.Rejection] =
      stx.tx match
        case ft: FrameTransaction if ft.blobVersionedHashes.nonEmpty =>
          if !TxAdmission.blobFramesTaken(txPoolConfig.localBlobFrames, head.unixTimestamp) then
            FramePoolAdmission.notYetRejection(ft)
          else Option.unless(networkForm.exists(isFrameForm))(TxAdmission.Rejection.MissingSidecar)
        case _ => None

    /** [[submitLocal]] at the head its admission read. */
    def submitLocalAt(msg: SubmitLocalTransaction): Unit =
      val SubmitLocalTransaction(stx, sender, account, head, blobRawBytesOpt, replyTo, deps) = msg
      refresh()
      val hash = stx.hash.value
      // the signers of the dependency set admission's simulation recorded (slice P7), counted now; the set itself is
      // kept only once the transaction is pooled (below), so a refused submission leaves nothing behind
      val signers: Set[FrameSignerLimit.SignerUse] = (stx.tx, deps) match
        case (ft: FrameTransaction, Some(d)) =>
          FramePoolAdmission.classify(ft).fold(_ => Set.empty, FrameSignerLimit.uses(d, _))
        case _ => Set.empty
      def poolRules: Option[TxAdmission.Rejection] =
        if !TxAdmission.poolStateRulesApply then
          // ETC (B-880, owner's decision 2026-12-12): of the pool-state rules only the two a replacement meets, as
          // core-geth applies them to a local tx too: the price bump (legacypool `list.Add`) and the overdraft of
          // the bump against the sender's pending txs (`validateTx`, B-875 review W3). A new nonce meets neither
          // here. Resending the pooled tx itself is not a replacement and still succeeds.
          val senderTxs = senderIndex.pooledFrom(sender, excluding = Some(hash))
          TxAdmission
            .replacementRejection(stx.tx, senderTxs, txPoolConfig.priceBump, txPoolConfig.blobPriceBump)
            .orElse(TxAdmission.replacementOverdraftRejection(stx.tx, account, senderTxs))
        else
          TxAdmission.poolRejection(
            stx.tx,
            // one held in part is not known until it is held whole
            alreadyKnown =
              pendingTransactions.asMap().containsKey(hash) && !(isSampled(hash) && blobRawBytesOpt.isDefined),
            account,
            poolView(sender, hash),
            head,
            txPoolConfig.priceBump,
            txPoolConfig.blobPriceBump
          )
      // the sidecar budget is what bounds the pooled blob transactions: none without one (B-1281)
      def sidecarless: Option[TxAdmission.Rejection] =
        Option.when(TxAdmission.poolStateRulesApply && isBlobTx(stx) && blobRawBytesOpt.isEmpty)(
          TxAdmission.Rejection.MissingSidecar
        )
      val rejection = blobFrameRejection(stx, blobRawBytesOpt, head).orElse(poolRules).orElse(sidecarless)
      // EIP-8141 step 8 (slice P6): the payer's exposure, the paymaster cap and the frame capacity
      val frameVictims: Either[TxAdmission.Rejection, Seq[(SignedTransactionWithSender, TxAdmission.Rejection)]] =
        (rejection, stx.tx) match
          case (None, ft: FrameTransaction) if TxAdmission.poolStateRulesApply =>
            localPayerAccount(ft, sender, account, head).flatMap { payer =>
              framePoolAdmits(SignedTransactionWithSender(stx, sender), ft, payer, head, signers)
            }
          case _ => Right(Nil)
      noteFunds(Seq(SignedTransactionWithSender(stx, sender)), Map(sender -> account))
      val refused = rejection.orElse(frameVictims.left.toOption)
      val room = (refused, blobRawBytesOpt) match
        case (None, Some(form)) => roomForBlobs(SignedTransactionWithSender(stx, sender), form.length.toLong)
        case _                  => Right(Nil)
      val victims =
        if refused.isEmpty && room.isRight then
          val frames = frameVictims.getOrElse(Nil)
          roomInPool(SignedTransactionWithSender(stx, sender), Some(account), local = true, leaving = frames).map(
            frames ++ _
          )
        else Right(Nil)
      refused.orElse(room.left.toOption).orElse(victims.left.toOption) match
        case Some(r) =>
          context.log.debug("Refusing local tx {} from {}: {}", stx.hash.toHex, sender, r.message)
          metrics.rejected(r)
          replyTo ! Left(r)
        case None =>
          makeRoom(victims.getOrElse(Nil))
          evictBlobs(room.getOrElse(Nil))
          // the dependency set (slices P5, P7), kept as the transaction is pooled: the next head re-simulates the
          // prefix only if something it read changed, and `putPooled` counts its signers from it
          stx.tx match
            case _: FrameTransaction if !pendingTransactions.asMap().containsKey(hash) =>
              deps match
                case Some(d) => frameDependencies = frameDependencies.updated(hash, d)
                case None    => forgetDependencies(hash)
            case _ => ()
          addOrOverride(stx, sender, blobRawBytesOpt)
          // again: with its sender's last gone to make room, its account went too
          noteFunds(Seq(SignedTransactionWithSender(stx, sender)), Map(sender -> account))
          replyTo ! Right(())

    /** EIP-8151 "Pending Transaction Limit" at a new head (slice P7): every pooled frame transaction's signer uses are
      * read again from its dependency set (a re-simulation may have recorded others), and each recovered address's
      * tallies are rebuilt highest-ranked first ([[FrameSignerLimit.overflow]]); the transactions that no longer fit
      * are returned to evict. Run after the other evictions of the head, on the transactions still pooled. `before`:
      * the uses each counted when the head's batch was snapshotted; on equal rank one that held them keeps its room.
      */
    def signerOverflow(
        head: BlockHeader,
        before: Map[ByteString, Set[FrameSignerLimit.SignerUse]]
    ): Seq[(SignedTransactionWithSender, TxAdmission.Rejection)] =
      val pool = pendingTransactions.asMap()
      frameSignerUses = pool
        .values()
        .asScala
        .iterator
        .map(_.stx)
        .flatMap { stx =>
          stx.tx.tx match
            case ft: FrameTransaction =>
              val uses = signerUsesOf(stx.tx.hash.value, ft)
              Option.when(uses.nonEmpty)(stx.tx.hash.value -> (stx.senderAddress -> uses))
            case _ => None
        }
        .toMap
      if frameSignerUses.isEmpty then Nil
      else
        FrameSignerLimit
          .overflow(
            signerPooled(),
            BaseFeeCalculator.calcBaseFee(head, blockchainConfig),
            txPoolConfig.frameSigners,
            before
          )
          .flatMap { case (hash, why) => Option(pool.get(hash)).map(_.stx -> why) }

    /** EIP-8141 "Replacement and Eviction" at a new head (slice P6): each payer's pending frame transactions, taken in
      * the EIP's eviction order from the highest, are kept while their summed `max_fee` stays within the payer's
      * balance at the head and, for a paymaster with code, while they number no more than
      * `MAX_PENDING_TXS_USING_NON_CANONICAL_PAYMASTER`; the rest are returned to evict. A balance that fell, or a payer
      * that gained code, so evicts only the lowest. go-ethereum's framepool `Reset` rebuilds its payer accounting the
      * same way. `frameTxs` are the pooled frame transactions still valid at the head.
      */
    def payerOverflow(
        frameTxs: Seq[SignedTransactionWithSender],
        head: BlockHeader,
        accountAt: Address => Option[Account]
    ): Seq[(SignedTransactionWithSender, TxAdmission.Rejection)] =
      val baseFee = BaseFeeCalculator.calcBaseFee(head, blockchainConfig)
      val withUse = frameTxs.flatMap(t => framePayerUses.get(t.tx.hash.value).map(t -> _))
      withUse.groupBy(_._2.payer).toSeq.flatMap { case (payer, uses) =>
        val account = accountAt(payer).getOrElse(Account.empty(blockchainConfig.accountStartNonce))
        val balance = account.balance.toBigInt
        val coded = account.codeHash != Account.EmptyCodeHash
        val highestFirst = FramePoolAdmission
          .evictionOrder(uses)(_._1.tx.tx.asInstanceOf[FrameTransaction], _._1.tx.hash.value, baseFee)
          .reverse
        val running = highestFirst
          .scanLeft((BigInt(0), 0)) { case ((reserved, paying), (_, use)) =>
            (reserved + use.maxFee, paying + (if use.payFrame then 1 else 0))
          }
          .drop(1)
        val keep = running.indexWhere { case (reserved, paying) =>
          reserved > balance || (coded && paying > FramePoolAdmission.MaxPendingTxsUsingNonCanonicalPaymaster)
        }
        if keep < 0 then Nil
        else
          val reserved = running(keep)._1
          val why =
            if reserved > balance then
              val maxFee = highestFirst(keep)._2.maxFee
              TxAdmission.Rejection.FramePayerExposure(payer, balance, reserved - maxFee, maxFee)
            else
              TxAdmission.Rejection.FramePaymasterCap(payer, FramePoolAdmission.MaxPendingTxsUsingNonCanonicalPaymaster)
          highestFirst.drop(keep).map { case (t, _) => t -> why }
      }

    /** A frame transaction the pool refused or evicted is remembered ([[refusedFrames]]), so that no peer's
      * announcement of it is fetched again for a while. Every refusal counts, not only the ones that cost proof
      * verification: this pool runs no EVM for a peer's transaction, so each is cheap, and the fetch it saves is the
      * point. Except a refusal for the pool's state at the moment, at a peer's delivery, verdict or re-stamp
      * ([[momentaryPoolRefusal]], B-909): deferred for flood control, and not remembered, as go-ethereum's fetcher does
      * not. One the pool had no room for is kept in [[roomless]] for a shorter while (B-1344).
      */
    def refuseFrame(stx: SignedTransactionWithSender, why: TxAdmission.Rejection): Unit =
      val hash = stx.tx.hash.value
      verdictRefusals.foreach(_.update(hash, why))
      why match
        case TxAdmission.Rejection.PoolFull | _: TxAdmission.Rejection.GappedLimit => roomless.add(hash)
        case _                                                                     => ()
      // a verdict decided after its head moved (B-858 review W6), or a refusal of the node's own that can be retried:
      // neither counted against the peer nor remembered, so the transaction is decided again when fetched again
      // an expiry-margin refusal stays remembered there too (B-858 S3): the deadline does not move with the head
      // and a refusal at the re-stamp that go-ethereum's fetcher would not keep either (B-893)
      val atRestamp = restamping.contains(hash)
      if atRestamp then restampRefusal = Some(why)
      val retried = (verdictUncounted.contains(hash) && !why.isInstanceOf[TxAdmission.Rejection.FrameExpiresSoon]) ||
        why.isInstanceOf[TxAdmission.Rejection.FrameRetry] || (atRestamp && restampForgets(why))
      // and at a delivery or a verdict a refusal for the pool's state at the moment: not remembered, and Deferred for
      // flood control, toward the throttle and never the disconnect: a relay cannot see this node's pool (B-909,
      // herald's review W1)
      val momentary = judgingPeerFrames.contains(hash) && momentaryPoolRefusal(why)
      if retried then noteFlood(hash, TxFloodControl.Outcome.NotCounted)
      else if momentary then noteFlood(hash, TxFloodControl.Outcome.Deferred)
      else noteRefused(hash, why)
      if floodJudging && !stx.tx.tx.isInstanceOf[FrameTransaction] && TxFloodControl.remembered(why) then
        refusedTxs.add(hash)
      if stx.tx.tx.isInstanceOf[FrameTransaction] then
        // the next head's gas limit can fit it: refused, but not remembered
        if !retried && !momentary && why != TxAdmission.Rejection.ExceedsBlockGasLimit then refusedFrames.add(hash)
        context.log.debug("Frame transaction {} refused: {}", stx.tx.hash.toHex, why.message)

    /** Whom a peer's frame validation work is charged to: its node id, so that the debt outlives a reconnection from
      * another port (go-ethereum keys it by node id). The node id is known only while the pool holds the peer's
      * handshake: a message handled before the pool has seen `PeerHandshakeSuccessful`, or after `PeerDisconnected`, is
      * charged to the connection id (the remote address) instead, a debtor of its own. Both are rare (the pool's events
      * are published by the peer's own actor in order, but they reach the pool through the event bus), and the cost is
      * a debt split in two, not one lost.
      */
    def debtorOf(peerId: PeerId): String =
      connectedPeers.get(peerId).flatMap(_.nodeId).map(_.toHex).getOrElse(peerId.value)

    /** The chain head every frame-evaluation decision reads (B-871): the best block's header, read as
      * [[validateAgainstState]] reads it, so that a best block whose body is missing refuses a frame transaction (T009)
      * before any claim is verified, and the queue, the stale check and [[admit]] agree on what the head is.
      */
    def frameHead(): Option[BlockHeader] = Option(blockchainReader).flatMap(_.getBestBlock).map(_.header)

    /** The hash of the pooled frame transaction that the peer's frame transaction `stx` replaces (B-889), if the dry
      * run `checked` took it as a replacement (the pending-nonce gate's [[StateChecked.replacing]]).
      */
    def replacedFrame(
        stx: SignedTransactionWithSender,
        checked: StateChecked
    ): Option[ByteString] =
      if !checked.replacing.contains(stx.tx.hash.value) then None
      else if !TxAdmission.poolStateRulesApply then None
      else senderIndex.pooledFrameAt(stx.senderAddress, stx.tx.tx.nonce, stx.tx.hash.value)

    /** A peer's frame transactions, delivered (`PooledTransactions`) or broadcast (`Transactions`), up to the point
      * where their proof claims would be verified (B-871). In go-ethereum's order, cheapest first, on this actor and
      * uncharged, everything that verifies no signature:
      *
      *   1. a hash already pooled, refused a moment ago, or queued is skipped (O(1) each, before the cap, so that a
      *      message opening with known hashes does not push its new ones past it);
      *   1. at most `frameConfig.maxQueuedPerPeer` of the rest are taken; the others are dropped unprocessed (counted,
      *      not remembered, left undelivered);
      *   1. a peer above its debt ceiling, or any peer while the node is ([[FrameDebt.withholds]]): withheld;
      *   1. a sender with a transaction of this peer's (debtor's) already queued or under verification: not queued, so
      *      that one peer cannot buy k verifications for the one pool slot a sender may hold. Scoped to the debtor, so
      *      that a peer queueing a transaction that names someone else's sender cannot turn away that sender's real
      *      transaction from other peers ([[FrameEvaluationQueue]]). A replacement this peer sends while its original
      *      (or an earlier replacement of its own) waits is dropped this way, not remembered, so a later announcement
      *      brings it back if the first is refused. Once the original is pooled, a peer's same-nonce replacement is
      *      queued like any other (B-889): the pending-nonce gate of [[validateAgainstState]] lets a frame transaction
      *      through only to replace a pooled frame transaction at its sender and nonce, and the job carries that
      *      transaction's hash ([[FrameEvaluation.Job.replaces]]). Two peers' replacements of one sender are both
      *      queued; the first pooled at its verdict wins, and the other must outbid it there or is refused;
      *   1. [[validateAgainstState]] with the claims left for later: the pending-nonce gate, tip, type gate, static
      *      constraints, prefix and caps, the sender's state and the direct evaluation of its prefix at the head, and
      *      the B-858 refusal of a prefix that runs code. Direct evaluation reads which claims the proof frames assert
      *      (`FrameTransaction.proofClaims`), never whether they hold, so a refusal there is right whatever the claims
      *      turn out to be; an approval is acted on only once the claims are verified;
      *   1. the pool's rules as a dry run ([[poolRuleRejection]]): replacement (the price bump, both `max_fee` and the
      *      tip cap by `price-bump`%, so an underpriced replacement costs no claim verification or simulation), one
      *      pending per sender, the payer's exposure and the paymaster cap, the frame capacity, each crediting what the
      *      replaced transaction holds (its reservation and count for the same payer, its signer uses, its slots).
      *
      * A refusal in any of these is counted and remembered exactly as the same refusal is on every other path. What is
      * left is queued for claim verification ([[dispatchFrameEvaluations]]) unless the queue or the peer's share of it
      * is full.
      *
      * While the pool is not reconciled with its head ([[frameGateOpen]], B-858 review W1) nothing of this is done: the
      * stateful checks and the dry run would read tallies the head's revalidation has not rebuilt yet. The frame
      * transactions are parked instead ([[park]], review K2), delivered as far as the peer and the announcements are
      * concerned, uncounted, and judged here once the pool is reconciled ([[frameGateOpened]]); those past the queue's
      * bounds are left undelivered, uncounted and unremembered. A hash the pool holds, refused, has queued or parked,
      * or held apart for a node fault, is not parked again (a second deliverer's copy: delivered, uncounted, and not
      * recorded as another source). Without the head's state ([[validateAgainstState]]'s fallback): no job is made
      * (review W3).
      *
      * @param debtorOverride
      *   the debtor recorded when a parked delivery came, for its peer may have left since (the debt is keyed by node
      *   id)
      *
      * @return
      *   the hashes neither refused nor queued: left out of the peer's delivery, so that their other announcers are
      *   asked (go-ethereum leaves a withheld frame transaction "undelivered for other announcers")
      */
    def takeFramesFromPeer(
        frames: Seq[SignedTransactionWithSender],
        peerId: PeerId,
        debtorOverride: Option[String] = None,
        // the other announcers kept for a parked delivery (its own announcements are forgotten by then)
        keptAlternates: Map[ByteString, Seq[PendingAnnouncements.Announcement]] = Map.empty
    ): Set[ByteString] =
      if frames.isEmpty then Set.empty
      else if !frameGateOpen then
        val debtor = debtorOverride.getOrElse(debtorOf(peerId))
        val pool = pendingTransactions.asMap()
        val overflow = Set.newBuilder[ByteString]
        var parked = 0
        frames.distinctBy(_.tx.hash.value).foreach { stx =>
          val hash = stx.tx.hash.value
          val known = pool.containsKey(hash) || refusedFrames.contains(hash) || nodeFaultFrames.contains(hash) ||
            frameQueue.holds(hash) || parkedFrames.contains(hash) || heldVerdict(hash)
          if !known then
            if park(stx, peerId, debtor) then parked += 1
            else overflow += hash
        }
        val left = overflow.result()
        metrics.framesParkedForRevalidation(parked)
        metrics.framesDeferredForRevalidation(left.size)
        left
      else
        val debtor = debtorOverride.getOrElse(debtorOf(peerId))
        val pool = pendingTransactions.asMap()
        // A hash repeated within the message is taken once: its second copy would otherwise meet the sender rule below
        // and be left undelivered, and another announcer asked for a transaction this pool already holds.
        val unknown = frames
          .filterNot { stx =>
            val hash = stx.tx.hash.value
            pool.containsKey(hash) || refusedFrames.contains(hash) || nodeFaultFrames.contains(hash) ||
            frameQueue.holds(hash) || heldVerdict(hash)
          }
          .distinctBy(_.tx.hash.value)
        val (fresh, unprocessed) = unknown.splitAt(frameConfig.maxQueuedPerPeer)
        // flood control (B-873): what this delivery adds, by outcome. A hash the pool holds, refused, or has queued, or
        // repeated within the message, is a refusal as an already known transaction is (Nethermind counts it).
        val flooded = scala.collection.mutable.Map.empty[TxFloodControl.Outcome, Int].withDefaultValue(0)
        def flooding(outcome: TxFloodControl.Outcome, n: Int): Unit =
          if flood.enabled && n > 0 then flooded(outcome) += n
        // one held apart for a node fault (review K4) is the node's, not counted
        val faulted = frames.count(stx => nodeFaultFrames.contains(stx.tx.hash.value))
        flooding(TxFloodControl.Outcome.Counted, frames.size - unknown.size - faulted)
        flooding(TxFloodControl.Outcome.Counted, unprocessed.size)
        val undelivered = Set.newBuilder[ByteString]
        undelivered ++= unprocessed.map(_.tx.hash.value)
        metrics.framesUnprocessed(unprocessed.size)
        if unprocessed.nonEmpty then
          context.log.debug(
            "Dropping {} frame transaction(s) of one message from peer {} unprocessed: past {} a message",
            unprocessed.size,
            peerId,
            frameConfig.maxQueuedPerPeer
          )
        def sender(stx: SignedTransactionWithSender): Address = stx.tx.tx.asInstanceOf[FrameTransaction].sender
        var withheld = 0
        var full = 0
        var senderQueued = 0
        if frameDebt.withholds(debtor) then
          withheld = fresh.size
          undelivered ++= fresh.map(_.tx.hash.value)
          // a delivery withheld for the peer's debt is its own refusal (Nethermind FramePeerValidationBudgetSpent)
          flooding(TxFloodControl.Outcome.Counted, fresh.size)
        else
          val (busy, candidates) = fresh.partition(stx => frameQueue.holdsSender(debtor, sender(stx)))
          senderQueued += busy.size
          undelivered ++= busy.map(_.tx.hash.value)
          flooding(TxFloodControl.Outcome.Counted, busy.size)
          if candidates.nonEmpty then
            framePeerDryRun = true
            val checked =
              try
                validateAgainstState(
                  candidates.toSet,
                  fromPeer = true,
                  claimsVerified = candidates.iterator.map(_.tx.hash.value).toSet
                )
              finally framePeerDryRun = false
            val head = checked.head.orElse(frameHead())
            val rules = head.map(h => FramePoolAdmission.claimRules(ForkPoint.admission(h)))
            // refused by the rules that read no claims: each by its note, or counted; one left out for want of the head's
            // state (no head read) is not the peer's: undelivered, uncounted (B-858 review W3)
            candidates.iterator.filterNot(checked.txs.contains).foreach { stx =>
              if checked.head.isEmpty then undelivered += stx.tx.hash.value
              else flooding(floodAside.getOrElse(stx.tx.hash.value, TxFloodControl.Outcome.Counted), 1)
            }
            candidates.iterator.filter(checked.txs.contains).foreach { stx =>
              poolRuleRejection(stx, checked) match
                case Left(r) =>
                  context.log.debug("Rejecting tx {} from {}: {}", stx.tx.hash.toHex, stx.senderAddress, r.message)
                  metrics.rejected(r)
                  judgingPeerFrames = Set(stx.tx.hash.value)
                  try refuseFrame(stx, r)
                  finally judgingPeerFrames = Set.empty
                  // a refusal for the pool's state at the moment: toward the throttle only (B-909, herald W1)
                  flooding(
                    if momentaryPoolRefusal(r) then TxFloodControl.Outcome.Deferred else TxFloodControl.outcome(r),
                    1
                  )
                case Right(_) =>
                  head.zip(rules).foreach { (h, r) =>
                    val job = FrameEvaluation.Job(
                      stx,
                      stx.tx.tx.asInstanceOf[FrameTransaction],
                      peerId,
                      debtor,
                      ProposerTxSelection.blockItemSize(stx.tx),
                      r,
                      h,
                      // the sender's account as the state check read it, at this head (a sender with none: empty)
                      checked.accounts
                        .get(stx.senderAddress)
                        .getOrElse(Account.empty(blockchainConfig.accountStartNonce)),
                      alternates = alternatesOf(stx.tx.hash.value, peerId, keptAlternates),
                      replaces = replacedFrame(stx, checked)
                    )
                    frameQueue.offer(job) match
                      case Right(_) => ()
                      case Left(why) =>
                        if why == frameQueue.Refusal.SenderQueued then
                          senderQueued += 1
                          flooding(TxFloodControl.Outcome.Counted, 1)
                        else
                          full += 1
                          // the node's own queue is full: counted toward the throttle only (Nethermind
                          // FrameSimulationDeferred)
                          flooding(TxFloodControl.Outcome.Deferred, 1)
                        undelivered += stx.tx.hash.value
                  }
            }
        metrics.framesWithheld(withheld)
        metrics.framesQueueFull(full)
        metrics.framesSenderQueued(senderQueued)
        if withheld > 0 then
          context.log.debug(
            "Withholding {} frame transaction(s) from peer {}: validation debt {} ms, the node's {} ms, ceiling {}",
            withheld,
            peerId,
            frameDebt.owedBy(debtor) / 1_000_000L,
            frameDebt.owedByNode / 1_000_000L,
            frameConfig.debtCeiling
          )
        if full > 0 then
          context.log.debug(
            "Not queueing {} frame transaction(s) from peer {}: the queue or its share full, {} queued ({} bytes), {} running",
            full,
            peerId,
            frameQueue.queued,
            frameQueue.bytes,
            frameQueue.inFlight
          )
        if senderQueued > 0 then
          context.log.debug(
            "Not queueing {} frame transaction(s) from peer {}: it has one of their sender's queued already",
            senderQueued,
            peerId
          )
        reportOutcomes(peerId, flooded.toMap)
        dispatchFrameEvaluations()
        undelivered.result()

    /** Start the claim verification of queued frame transactions, while fewer than `frameConfig.parallelism` run: each
      * on [[claimEvaluator]], its verdict piped back as [[FrameClaimsEvaluated]]. The job carries only the transaction
      * and the rules it is verified under, nothing of this actor's state. One taken from the queue is first checked
      * again: pooled or refused meanwhile, it is dropped; its peer (or the node) above the debt ceiling by now, it is
      * withheld.
      */
    def dispatchFrameEvaluations(): Unit =
      // none while the pool is not reconciled with its head: the verdict would be held (B-858 review W1)
      var next = if frameGateOpen then frameQueue.next() else None
      // the head every job started now runs against (B-858 S3, M1: go-ethereum reads `p.head` at each attempt)
      lazy val headNow = frameHead()
      // the pooled frame transaction at a job's sender and nonce now, which it would replace (B-889); only where a
      // peer's replacement is taken ([[validateAgainstState]]'s gate)
      def targetNow(job: FrameEvaluation.Job): Option[ByteString] =
        if !TxAdmission.poolStateRulesApply || !pendingNonces.contains(job.stx.senderAddress) then None
        else senderIndex.pooledFrameAt(job.stx.senderAddress, job.tx.nonce, job.hash)
      while next.isDefined do
        val queued = next.get
        if pendingTransactions.asMap().containsKey(queued.hash) || refusedFrames.contains(queued.hash) then
          frameQueue.discard(queued)
        else if pendingNonces.get(queued.stx.senderAddress).exists(queued.tx.nonce < _) && targetNow(queued).isEmpty &&
          !frameMarkStale(queued.stx.senderAddress)
        then
          // its sender's nonce is pooled meanwhile, and not in a frame transaction it could replace (beacon N5):
          // superseded, not simulated; a sender with nothing pooled is judged as new (B-889 review W1)
          frameQueue.discard(queued)
          context.log.debug("Frame transaction {}: its sender's nonce is pooled; not evaluated", queued.hash.toHex)
        else if frameDebt.withholds(queued.debtor) then
          frameQueue.discard(queued)
          metrics.framesWithheld(1)
          context.log.debug(
            "Withholding frame transaction {} from peer {}: validation debt",
            queued.hash.toHex,
            queued.peer
          )
          // withheld at dispatch for the debt the peer's earlier claims ran up: a refusal like the one at delivery; a
          // re-dispatched job's end is uncounted, as every end of a second attempt the peer did not cause (herald W5)
          if queued.attempt == 1 then reportOutcomes(queued.peer, Map(TxFloodControl.Outcome.Counted -> 1))
          askAlternate(queued.hash, queued.alternates, "withheld at dispatch")
        else
          // the transaction it replaces is no longer the one pooled at its sender and nonce (pooled, replaced or gone
          // since it was queued): the pool's rules read it again before anything runs (B-889)
          restampAt(queued, headNow, poolMoved = targetNow(queued) != queued.replaces) match
            case None =>
              frameQueue.discard(queued)
              // a drop without a refusal: an alternate is asked; a refusal there, remembered or not: no one is (a
              // remembered one is settled for the helper; an unremembered one would meet the same refusal, B-893)
              if restampRefusal.isEmpty then askAlternate(queued.hash, queued.alternates, "dropped at dispatch")
            case Some(job) =>
              val ticket = nextFrameTicket()
              frameQueue.start(job, ticket, clock())
              val verdict =
                try claimEvaluator.evaluate(job)
                catch case scala.util.control.NonFatal(e) => Future.failed(e)
              context.pipeToSelf(verdict)(FrameClaimsEvaluated(job, _, ticket))
        next = frameQueue.next()

    /** The watchdog (B-892), on the fetch-timeout tick: an evaluation job under way for `job-timeout` or longer on the
      * pool's clock is given up. Its slot is released and the queue moves on. Its transaction is remembered as refused
      * ([[refusedFrames]], as a stack overflow is: bytes that hang the evaluator are not fetched and run again for
      * free), but neither charged nor counted by flood control (the fault may be the node's), and no other announcer is
      * asked for it. Said at ERROR, and counted (`frameGivenUp`). A completion that comes back after it is ignored
      * ([[FrameClaimsEvaluated]]'s ticket), so the slot is not released twice and a stale verdict admits nothing.
      *
      * Then, when the pool made the evaluator's executor itself, that executor is replaced (B-908,
      * [[replaceOwnFrameExecutor]]), so that a thread that hangs does not hold the jobs after it: at `parallelism` 1
      * every later job would otherwise queue behind it on the executor and be given up in turn. An evaluator a spec
      * passed is not replaced. A round that gave a job up while every slot was taken counts toward [[WedgedGiveUps]]; a
      * verdict back on time resets the count.
      *
      * What it recovers: a job whose result never comes back because an `OutOfMemoryError` was thrown again inside the
      * evaluator's own handlers, and the jobs queued on an executor behind a thread that hangs (they run on the new
      * one). What it does not: the hung thread itself (see [[replaceOwnFrameExecutor]]).
      */
    def giveUpOverdueFrameJobs(): Unit =
      val overdue = frameQueue.overdue(clock() - frameConfig.jobTimeout.toMillis)
      if overdue.nonEmpty then
        val saturated = frameQueue.inFlight >= frameConfig.parallelism
        var givenUp = 0
        overdue.foreach { (job, ticket) =>
          if frameQueue.finish(job, ticket) then
            givenUp += 1
            refusedFrames.add(job.hash)
            context.log.error(
              "Frame transaction {} from peer {}: its evaluation has not come back in {}; given up, remembered as " +
                "refused, uncharged, its slot released ({} of {} still running)",
              job.hash.toHex,
              job.peer,
              frameConfig.jobTimeout,
              frameQueue.inFlight,
              frameConfig.parallelism
            )
        }
        if givenUp > 0 then
          metrics.framesGivenUp(givenUp)
          if saturated then
            wedgedGiveUps += 1
            if wedgedGiveUps >= WedgedGiveUps then
              context.log.error(
                "The frame evaluator looks wedged: {} watchdog rounds in a row gave a job up with all {} evaluation " +
                  "slot(s) taken and no verdict back on time between them; peers' frame transactions are not being " +
                  "verified ({} executor replacement(s) so far, at most {}). Restart the node if it persists",
                wedgedGiveUps,
                frameConfig.parallelism,
                frameExecutorReplacements,
                MaxFrameExecutorReplacements
              )
          replaceOwnFrameExecutor()
        dispatchFrameEvaluations()

    /** After a give-up (B-908): replace the pool's own executor with a new one, at most
      * [[MaxFrameExecutorReplacements]] times in this incarnation; past that, said at ERROR, and the executor kept.
      * Nothing when a spec passed the evaluator. The old executor is shut down at once (`shutdownNow`); the tasks it
      * had not started are run on the new one, so their verdicts come back under their own tickets; the next jobs start
      * on the new one.
      *
      * `shutdownNow` interrupts the old executor's threads, and an interrupt is advisory. What that recovers and what
      * it does not:
      *   - a thread blocked in an interruptible wait (a lock, a queue, interruptible I/O) wakes. If the job throws
      *     `InterruptedException` its future fails and the pool drops the transaction, uncharged; a
      *     `ClosedByInterruptException` from interruptible I/O is an ordinary exception there, a crash verdict, which
      *     is charged (no job the pool makes today does interruptible I/O: state is read through RocksDB's JNI);
      *   - a thread in native code (a KZG or RocksDB call through JNI) or computing (a verifier, an EVM loop of a
      *     simulation) does not check the interrupt and is not stopped. It finishes when it finishes, and its verdict
      *     is ignored if its job was given up; if it never finishes, the thread is lost (a daemon thread: it does not
      *     hold the process at exit). The bound on replacements bounds these threads at `MaxFrameExecutorReplacements *
      *     parallelism`;
      *   - a job of the old executor that was not overdue and is still running is not moved: its verdict comes back
      *     from the old thread if it finishes, or the watchdog gives it up in turn.
      */
    def replaceOwnFrameExecutor(): Unit =
      ownFrameExecutor.foreach { old =>
        if frameExecutorReplacements >= MaxFrameExecutorReplacements then
          context.log.error(
            "Frame evaluator's executor not replaced: replaced {} time(s) already, the most this pool does; jobs may " +
              "queue behind a hung thread. Restart the node to recover",
            frameExecutorReplacements
          )
        else
          frameExecutorReplacements += 1
          val replacement = ownClaimEvaluator()
          claimEvaluatorNow = Some(replacement)
          val unstarted = old.shutdownNow()
          ownFrameExecutor.foreach(fresh => unstarted.forEach(fresh.execute(_)))
          metrics.frameExecutorReplaced()
          context.log.error(
            "Frame evaluator's executor replaced after a give-up ({} of at most {}); {} unstarted job(s) moved to the " +
              "new one, its old threads interrupted (a thread in native code or computing is not stopped by that)",
            frameExecutorReplacements,
            MaxFrameExecutorReplacements,
            unstarted.size
          )
      }

    /** `job` taken from the queue to start, stamped with the head it will run against (B-858 S3, M1). A job queued at
      * the pool's current head starts as it is. One that waited across a head is read again at `head` by the intake's
      * dry run (the state rules, the expiry margin, the pool rules), and stamped with that head's account and claim
      * rules; no attempt is counted (nothing has run), and claims held by a second attempt are verified again if the
      * rules moved. A refusal there is the one a delivery at this head would meet: remembered (the transaction is
      * invalid at this head; fetching it again is waste), except for those go-ethereum's fetcher does not keep and the
      * wait can cause ([[restampForgets]], B-893: the pool's state at the time, and the type gate across the fork), and
      * uncharged (nothing ran); its reason is left in [[restampRefusal]]. It is not counted by flood control, unlike a
      * fresh delivery's: the transaction was valid when the peer sent it and turned stale while it waited in this
      * node's queue, which a peer cannot see, and a backlog across one block could otherwise count hundreds of an
      * honest peer's transactions against it. A transaction the dry run drops without a refusal (its sender's nonce
      * pooled, no head state) is dropped. None: not started.
      *
      * The same at the job's own head when the pool moved under it (`poolMoved`, B-889): the pooled frame transaction
      * at its sender and nonce is not the one it was judged against (one was pooled there meanwhile, or the one it
      * replaces left or was replaced), so the replacement price bump and the pool's other rules are read again before
      * its claims are verified, as at delivery (go-ethereum `precheck`). A refusal there is remembered, uncharged and
      * uncounted, as a head move's.
      */
    def restampAt(
        job: FrameEvaluation.Job,
        head: Option[BlockHeader],
        poolMoved: Boolean
    ): Option[FrameEvaluation.Job] =
      head match
        case Some(h) if h.hash == job.head.hash && !poolMoved => Some(job)
        case None => Some(job) // no head to read: the verdict's own checks decide
        case Some(_) =>
          framePeerDryRun = true
          restamping = Some(job.hash)
          restampRefusal = None
          try
            val checked =
              validateAgainstState(Set(job.stx), fromPeer = true, claimsVerified = Set(job.hash))
            checked.head.zip(checked.txs.find(_.tx.hash.value == job.hash)).flatMap { (h, stx) =>
              poolRuleRejection(stx, checked) match
                case Left(r) =>
                  context.log.debug("Rejecting tx {} from {}: {}", job.hash.toHex, stx.senderAddress, r.message)
                  metrics.rejected(r)
                  refuseFrame(stx, r)
                  None
                case Right(_) =>
                  val rules = FramePoolAdmission.claimRules(ForkPoint.admission(h))
                  Some(
                    job.copy(
                      head = h,
                      rules = rules,
                      account = checked.accounts
                        .get(stx.senderAddress)
                        .getOrElse(Account.empty(blockchainConfig.accountStartNonce)),
                      claimsHeld = job.claimsHeld && rules == job.rules,
                      replaces = replacedFrame(stx, checked)
                    )
                  )
            }
          finally
            framePeerDryRun = false
            restamping = None

    /** The claims' verdict on a peer's frame transaction is back (B-871). Decided against what the pool holds now:
      *
      *   - pooled meanwhile (another copy, a local submission) or refused or evicted meanwhile: nothing to decide;
      *   - the head has moved to fork rules other than those the claims were verified under ([[FramePoolAdmission
      *     .ClaimRules]]), or to one where type 0x06 is not active: the verdict is stale and is dropped, not
      *     remembered, so the transaction can be fetched again;
      *   - the evaluator could not run it (`Failure`: the node's fault, not the peer's): said at ERROR, dropped, not
      *     charged, and not remembered, except for a `StackOverflowError`, the one fatal error crafted bytes could
      *     plausibly cause every time: its hash is remembered as refused, uncharged, so the same bytes are not verified
      *     again;
      *   - a claim that does not hold, or a verifier that threw on the transaction's bytes, or a prefix its simulation
      *     refused at the job's head: refused, remembered, and CHARGED to the peer, and its share to the node, by what
      *     the relayer could have found on its own ([[FrameEvaluationConfig.verdictCharge]]: claims and forbidden
      *     operations `charge-factor`, any other simulated refusal its measured time once);
      *   - the job could not be decided for a reason of this node's ([[FrameEvaluation.Verdict.nodeFault]]: the head's
      *     state was not available to the simulation, B-858): dropped, not charged, not remembered, so the transaction
      *     can be fetched again; a debtor's third and later at one head are charged the floor (B-858 S3);
      *   - a verdict that read the head's state (a pass, a simulation's refusal, a node fault) when the head has moved
      *     since the job was made: on the first attempt the job is made again at the new head ([[redispatchFrame]]), on
      *     the second the transaction is refused retryably ([[refuseHeadMovedTwice]]), uncharged (B-858 S3);
      *   - otherwise every rule again, at the job's head and against the pool as it is now ([[admit]] with the claims
      *     marked verified and the job's dependency set, [[verdictDependencies]]). Whatever it decides is applied as
      *     the pool's rules say, and a refusal there is charged by its kind ([[FrameEvaluationConfig.admissionCharge]],
      *     B-858 S4): the measured time for the EIP-8151 signer cap; the floor (`charge-moved-pool`) for a pool rule
      *     the dry run passed and the pool's move since fails; nothing for any other.
      */
    def onFrameClaimsEvaluated(job: FrameEvaluation.Job, result: Try[FrameEvaluation.Verdict]): Unit =
      val hash = job.hash
      // the head moved to other fork rules for the claims, or to one where type 0x06 is not active (a reorganisation
      // across the fork): not the peer's doing
      // the head read once for the whole decision (beacon N1)
      val headNow = frameHead()
      val staleRules = headNow.forall { h =>
        FramePoolAdmission.claimRules(ForkPoint.admission(h)) != job.rules ||
        TxAdmission.typeRejection(job.tx, h).isDefined
      }
      if pendingTransactions.asMap().containsKey(hash) || refusedFrames.contains(hash) then
        context.log.debug("Frame transaction {}: pooled or refused while its claims were verified", hash.toHex)
      else if staleRules then
        context.log.debug("Frame transaction {}: the fork rules changed while its claims were verified", hash.toHex)
        askAlternate(hash, job.alternates, "fork rules changed")
      else
        // At the head its job ran against, or not: a verdict that read the head's state (a simulation's refusal, a
        // node fault, a pass) is of that head only. On a first move the job runs again at the new head; on a second
        // the transaction is refused retryably (go-ethereum `framepool` `add`, `admitAttempts = 2`, then
        // `ErrHeadChanged`). A claim's refusal does not read the state, and stands (the rules are the same: above).
        val atHead = headNow.exists(_.hash == job.head.hash)
        def readState(v: FrameEvaluation.Verdict): Boolean = v.nodeFault.isDefined || v.simulated || v.rejection.isEmpty
        result match
          case Success(verdict) if !atHead && readState(verdict) =>
            if job.attempt < 2 then redispatchFrame(job, verdict.elapsedNanos) else refuseHeadMovedTwice(job)
          case Failure(e) =>
            // a fatal error reaches a promise boxed in an ExecutionException; the evaluator's thread has reported its
            // stack already
            val cause = e match
              case boxed: java.util.concurrent.ExecutionException if boxed.getCause != null => boxed.getCause
              case other                                                                    => other
            context.log.error(
              "Frame transaction {} from peer {} dropped: the claim evaluator could not run: {}",
              hash.toHex,
              job.peer,
              cause.toString
            )
            cause match
              case _: StackOverflowError => refusedFrames.add(hash) // replayable for free otherwise; not charged
              case _                     => ()
          case Success(verdict) if verdict.nodeFault.isDefined =>
            // the node's fault at the pool's head, not the peer's: no refusal remembered, nothing for the flood
            // control. Held apart until a batch applies at a new head (review K4), so that the same hash is not
            // fetched and evaluated again at this head. A debtor's first two at a head are free; each further one is
            // charged the floor (FreeNodeFaultsPerHead)
            nodeFaultFrames.add(hash)
            // counted per head (beacon N3): a dropped batch reopens the gate without clearing them
            if !nodeFaultsHead.contains(job.head.hash) then
              nodeFaultsBy.clear()
              nodeFaultsHead = Some(job.head.hash)
            val faults = nodeFaultsBy.getOrElse(job.debtor, 0) + 1
            nodeFaultsBy.update(job.debtor, faults)
            val nanos = if faults > FreeNodeFaultsPerHead then frameConfig.chargeFloor.toNanos else 0L
            if nanos > 0 then frameDebt.charge(job.debtor, nanos)
            context.log.debug(
              "Frame transaction {} from peer {} dropped undecided ({} µs charged): {}",
              hash.toHex,
              job.peer,
              nanos / 1_000L,
              verdict.nodeFault.getOrElse("")
            )
          case Success(verdict) =>
            verdict.crash.foreach { e =>
              context.log.warn(
                "Frame transaction {} from peer {}: its evaluation threw on it: {}",
                hash.toHex,
                job.peer,
                e
              )
            }
            verdict.rejection match
              case Some(r) =>
                context.log.debug("Rejecting tx {} from {}: {}", hash.toHex, job.stx.senderAddress, r.message)
                metrics.rejected(r)
                refuseFrame(job.stx, r)
                // a claim that does not hold, or a prefix refused at the pool's head, is charged as debt above, and is
                // a refusal here
                reportOutcomes(job.peer, Map(TxFloodControl.outcome(r) -> 1))
                // by what the relayer could have found on its own (claims, a forbidden operation: the factor; a
                // state-dependent simulated refusal: its measured time once)
                val nanos =
                  frameConfig.verdictCharge(r, verdict.elapsedNanos, verdict.simulated, verdict.crash.isDefined)
                frameDebt.charge(job.debtor, nanos)
                context.log.debug(
                  "Peer {} charged {} µs for frame transaction {} ({}); it owes {} ms, the node {} ms",
                  job.peer,
                  nanos / 1_000L,
                  hash.toHex,
                  r.message,
                  frameDebt.owedBy(job.debtor) / 1_000_000L,
                  frameDebt.owedByNode / 1_000_000L
                )
              case None =>
                // a replacement whose target left the pool while it ran (replaced by another, evicted at this head,
                // aged out or removed; with nothing else of its sender pooled it is judged as new, B-889 review W1):
                // admit judges it against what is pooled at its sender and nonce now, as go-ethereum's `commit` does
                // (B-889); the pool's move is charged by its kind below if that refuses it
                job.replaces.filterNot(pendingTransactions.asMap().containsKey).foreach { gone =>
                  context.log.debug(
                    "Frame transaction {}: {}, which it replaces, left the pool while it was evaluated",
                    hash.toHex,
                    gone.toHex
                  )
                }
                // at the head the job ran against: its dependency set is the one valid at the pool's head
                val refusals = scala.collection.mutable.Map.empty[ByteString, TxAdmission.Rejection]
                verdictRefusals = Some(refusals)
                verdictDependencies = verdict.dependencies.map(d => (hash, d, job.head.hash))
                verdictHeadMoved = false
                judgingPeerFrames = Set(hash)
                try
                  judgingDelivery {
                    val admitted = admit(Set(job.stx), Map.empty, claimsVerified = Set(hash))
                    if admitted.nonEmpty then
                      setPooledTxsKnown(admitted, job.peer)
                      // a short lifetime: charged if it expires in the pool unmined (B-858 S3)
                      FramePoolAdmission.deadlineOf(job.tx).foreach { deadline =>
                        val admittedAt = BigInt(job.head.unixTimestamp.toLong)
                        if frameConfig.chargesExpiry(deadline - admittedAt) then
                          peerExpiries.update(
                            hash,
                            ExpiryDebt(job.debtor, job.priorNanos + verdict.elapsedNanos, admittedAt)
                          )
                      }
                    // a set recorded for a transaction a later rule refused is not kept: admit's forgetUnpooled
                    else reportRefused(job.peer, Seq(hash))
                  }
                finally
                  verdictRefusals = None
                  verdictDependencies = None
                  judgingPeerFrames = Set.empty
                // the best block moved between this decision's read and admit's own (beacon N1): the set is of the
                // job's head, so the job runs again, as for any head move
                if verdictHeadMoved then
                  verdictHeadMoved = false
                  if job.attempt < 2 then redispatchFrame(job, verdict.elapsedNanos) else refuseHeadMovedTwice(job)
                refusals.get(hash).foreach { r =>
                  val nanos = frameConfig.admissionCharge(r, verdict.elapsedNanos, headMoved = false)
                  if nanos > 0 then
                    frameDebt.charge(job.debtor, nanos)
                    context.log.debug(
                      "Peer {} charged {} µs for frame transaction {} refused at its verdict ({}); it owes {} ms",
                      job.peer,
                      nanos / 1_000L,
                      hash.toHex,
                      r.message,
                      frameDebt.owedBy(job.debtor) / 1_000_000L
                    )
                }

    /** The head moved while `job`'s first attempt ran (B-858 S3): the dry run again at the new head, then the job again
      * at it, its claims held, through the queue's bounds (go-ethereum `framepool` `add`, second attempt). Whatever
      * stops it here (the peer's debt, a refusal by the dry run, a full queue, no head) is uncharged, uncounted by the
      * flood control and unremembered: the peer chose neither the head nor when it moved.
      */
    def redispatchFrame(job: FrameEvaluation.Job, elapsedNanos: Long): Unit =
      val hash = job.hash
      if frameDebt.withholds(job.debtor) then
        metrics.framesWithheld(1)
        context.log.debug(
          "Frame transaction {} from peer {} not evaluated again: validation debt",
          hash.toHex,
          job.peer
        )
        askAlternate(hash, job.alternates, "re-dispatch withheld")
      else
        verdictUncounted = Some(hash)
        framePeerDryRun = true
        try
          judgingDelivery {
            val checked =
              validateAgainstState(Set(job.stx), fromPeer = true, claimsVerified = Set(hash))
            checked.head.zip(checked.txs.find(_.tx.hash.value == hash)) match
              case None =>
                context.log.debug("Frame transaction {}: refused by the dry run at the new head", hash.toHex)
              case Some((head, stx)) =>
                poolRuleRejection(stx, checked) match
                  case Left(r) =>
                    context.log.debug("Rejecting tx {} from {}: {}", hash.toHex, stx.senderAddress, r.message)
                    metrics.rejected(r)
                    refuseFrame(stx, r)
                  case Right(_) =>
                    val again = job.copy(
                      head = head,
                      account = checked.accounts
                        .get(stx.senderAddress)
                        .getOrElse(Account.empty(blockchainConfig.accountStartNonce)),
                      attempt = job.attempt + 1,
                      claimsHeld = true,
                      priorNanos = job.priorNanos + elapsedNanos,
                      replaces = replacedFrame(stx, checked)
                    )
                    // ahead of every waiting job, so that only a head landing during its own run frees it (M1)
                    frameQueue.offerFirst(again) match
                      case Right(_) =>
                        metrics.frameRedispatched()
                        context.log.debug(
                          "Frame transaction {}: the head moved during its evaluation; evaluated again at block {}",
                          hash.toHex,
                          head.number.value
                        )
                      case Left(why) =>
                        context.log.debug("Frame transaction {} not evaluated again: {}", hash.toHex, why.toString)
                        askAlternate(hash, job.alternates, "re-dispatch not queued")
          }
        finally
          verdictUncounted = None
          framePeerDryRun = false

    /** The head moved during `job`'s second attempt too: refused retryably, uncharged, uncounted and unremembered
      * (go-ethereum `ErrHeadChanged`; its charge is not taken, [[FrameEvaluationConfig.admissionCharge]]).
      */
    def refuseHeadMovedTwice(job: FrameEvaluation.Job): Unit =
      val why = TxAdmission.Rejection.FrameRetry("the head moved twice while the validation prefix was simulated")
      metrics.rejected(why)
      metrics.frameHeadMovedTwice()
      refuseFrame(job.stx, why)
      context.log.debug("Frame transaction {} from peer {}: {}", job.hash.toHex, job.peer, why.message)
      askAlternate(job.hash, job.alternates, "head moved twice")

    /** Ask one other announcer of `hash` for it (B-858 S3, herald W2, W3): the transaction left this pool neither
      * pooled nor remembered, and its delivery forgot its other announcers. The first of `alternates` (read when it was
      * delivered or parked, at most [[ParkedAlternates]]) that is still connected, not withheld for its own validation
      * debt and not throttled by flood control is announced again and asked; one ask per end, so an alternate's own
      * delivery, which carries no alternates of this one, cannot start a cycle. Not applied here: the node-wide
      * `acceptTxs` gate is (a node not taking peer transactions asks no one); the per-peer `MaxTxAnnounces` cap is not,
      * as it bounds what a peer announces, and this is one hash this node chose to ask for.
      *
      * No one is asked while type 0x06 is not active at the best block ([[frameGossipActive]], the gate a peer's
      * announcement of one meets; B-893, herald's review W1): the alternate's delivery would meet the type gate at its
      * intake, be counted against it by flood control and remembered, blaming an honest peer for a delivery this node
      * asked for and leaving the hash unfetchable once the head is past the fork again. The verdict's stale-rules drop
      * across the fork is covered by this too.
      */
    def askAlternate(hash: ByteString, alternates: Seq[PendingAnnouncements.Announcement], why: String): Unit =
      val settled = pendingTransactions.asMap().containsKey(hash) || refusedFrames.contains(hash) ||
        frameQueue.holds(hash) || parkedFrames.contains(hash)
      if !settled && alternates.nonEmpty && txGossipGate.acceptTxs && frameGossipActive() then
        alternates
          .find { a =>
            connectedPeers.contains(a.peerId) && !frameDebt.withholds(debtorOf(a.peerId)) &&
            !(flood.enabled && flood.control.enforcing && flood.control.isDowngraded(a.peerId))
          }
          .foreach { a =>
            pendingAnnouncements.announce(hash, a.txType, a.size, a.peerId)
            context.log.debug("Frame transaction {}: asking peer {} for it ({})", hash.toHex, a.peerId, why)
            fetchFrom(Seq(a.peerId), why)
          }

    /** Report to flood control each transaction of a peer's reply that the stateless filter dropped: by the rule that
      * refused it, or counted where the filter names none (a sender that did not recover).
      */
    def floodStatelessDrops(
        delivered: Seq[SignedTransaction],
        valid: Seq[SignedTransactionWithSender],
        peerId: PeerId,
        head: Timestamp
    ): Unit =
      if flood.enabled && valid.size != delivered.size then
        val kept = valid.iterator.map(_.tx.hash.value).toSet
        val counts = delivered.iterator
          .filterNot(stx => kept.contains(stx.hash.value))
          .map { stx =>
            TxAdmission.peerStatelessRejection(stx, head).fold(TxFloodControl.Outcome.Counted)(TxFloodControl.outcome)
          }
          .toSeq
          .groupMapReduce(identity)(_ => 1)(_ + _)
        reportOutcomes(peerId, counts)

    /** The frame transactions of a peer's reply that the stateless filter dropped (a static constraint, the chain id)
      * are counted under the rule that refused them, and remembered as refused ([[refusedFrames]]): the filter reads no
      * state and verifies no proof, and drops no peer ([[TxAdmission.dropsPeer]]).
      */
    def countStatelessFrameRefusals(
        delivered: Seq[SignedTransaction],
        valid: Seq[SignedTransactionWithSender],
        head: Timestamp
    ): Unit =
      val frames = delivered.filter(_.tx.isInstanceOf[FrameTransaction])
      if frames.nonEmpty then
        val kept = valid.iterator.map(_.tx.hash.value).toSet
        frames.filterNot(stx => kept.contains(stx.hash.value)).foreach { stx =>
          val why = TxAdmission.peerStatelessRejection(stx, head).getOrElse(TxAdmission.Rejection.InvalidSignature)
          metrics.rejected(why)
          refusedFrames.add(stx.hash.value)
          context.log.debug("Frame transaction {} refused: {}", stx.hash.toHex, why.message)
        }

    /** Whether EIP-8141 frame transactions travel on the wire now: type 0x06 is active at the pool's point for the best
      * block ([[TxTypeGate.activeTypes]], Bogotá on an ETH chain; never on ETC). No head, no gossip of them. A pool
      * that holds one past the fork's end (a reorganisation) announces and serves none until [[revalidateFrameTxs]]
      * drops it.
      */
    def frameGossipActive(): Boolean =
      Option(blockchainReader)
        .flatMap(_.getBestBlockHeader)
        .exists(head => TxTypeGate.activeTypes(ForkPoint.admission(head)).contains(FrameTransaction.Type))

    /** Whether the pooled frame transaction `hash` may be announced or served: pooled, and without blob versioned
      * hashes. A blob-carrying one is pooled only when submitted to this node (`txPool.local-blob-frame-transactions`,
      * B-901), for the node's own payloads: the pool's support for it is not agreed between clients yet, so it stays
      * off the wire in every form, its cells among them ([[GetBlobSidecarsReq]]).
      */
    def frameServable(ft: FrameTransaction, hash: ByteString): Boolean =
      ft.blobVersionedHashes.isEmpty && pendingTransactions.asMap().containsKey(hash)

    def isTxKnown(signedTransaction: SignedTransaction, peerId: PeerId): Boolean =
      knownTransactions.isKnown(signedTransaction.hash.value, peerId)

    def setTxKnown(signedTransaction: SignedTransaction, peerId: PeerId): Unit =
      knownTransactions.markKnown(signedTransaction.hash.value, peerId)

    /** Record that `peerId` knows the txs it sent us, for those now in the pool. A tx the pool rejected has no entry to
      * remove it later, so marking it would leak; and it is never announced, so there is nothing to suppress.
      */
    def setPooledTxsKnown(txs: Iterable[SignedTransactionWithSender], peerId: PeerId): Unit =
      val pool = pendingTransactions.asMap()
      txs.foreach(stx => if pool.containsKey(stx.tx.hash.value) then setTxKnown(stx.tx, peerId))

    /** Whether `form` is the sidecar the pool holds for the pooled tx `hash`: every sidecar the pool stores was
      * verified on its way in, so the same bytes need not be verified again.
      */
    def alreadyVerified(hash: ByteString, form: Option[ByteString]): Boolean =
      pendingTransactions.asMap().containsKey(hash) && form.exists(fullForm(hash).contains)

    /** The checks a peer's blob txs from a PooledTransactions reply get on this thread, in go-ethereum's order:
      *   1. its handler's, on every blob tx ([[TxAdmission.peerDeliveryRejection]]): a sidecar present, commitments
      *      matching the versioned hashes, and the blob count, none from an ETH72 peer;
      *   1. the pool's sidecar checks but for the KZG proofs ([[TxAdmission.peerSidecarShapeRejection]]): version, blob
      *      and proof counts. Its proofs are then verified beside the pool ([[verifySidecars]]). Skipped only for a tx
      *      the pool holds with these very bytes as its sidecar ([[alreadyVerified]]), which were verified on the way
      *      in. Holding the tx is not enough (B-910): [[admit]] first ages peer txs out ([[refresh]]), so a tx held
      *      here and past its lifetime is admitted again, as new, with the sidecar this reply brought; and the payload
      *      build serves a version-1 sidecar's cell proofs as they are stored.
      *
      * Both only from Cancun at the head: before it the type gate refuses every blob tx on a real chain.
      *
      * A blob tx from an ETH72 peer (`blobless`) passes the handler's checks without its blobs and, once the shape of
      * its sidecar is checked ([[TxAdmission.bloblessSidecarRejection]]), is returned apart: its blobs are fetched as
      * cells, as go-ethereum's blob fetcher does, and it goes through these checks again, whole, once they have arrived
      * (`blobless` false).
      *
      * A tx that fails a rule that drops the peer ([[TxAdmission.dropsPeer]]) ends the processing of the reply, as in
      * go-ethereum: the txs after it are left out unchecked ([[SidecarsChecked.violation]]).
      */
    def checkSidecars(
        txs: Seq[SignedTransactionWithSender],
        networkForms: Map[ByteString, ByteString],
        head: Timestamp,
        blobless: Boolean
    ): SidecarsChecked =
      if !blockchainConfig.isCancunTimestamp(head) then SidecarsChecked(txs, Nil, Nil, None)
      else
        val kept = Vector.newBuilder[SignedTransactionWithSender]
        val toVerify = Vector.newBuilder[WholeBlobTx]
        val needCells = Vector.newBuilder[BloblessTx]
        var violation: Option[String] = None
        val remaining = txs.iterator
        while remaining.hasNext && violation.isEmpty do
          val t = remaining.next()
          val hash = t.tx.hash.value
          t.tx.tx match
            case bt: com.chipprbots.ethereum.domain.BlobTransaction =>
              val verified = !blobless && alreadyVerified(hash, networkForms.get(hash))
              val parsedForm = networkForms.get(hash).map(parseSidecar)
              val rejection = parsedForm match
                case Some(Left(error)) => Some(TxAdmission.Rejection.SidecarFormat(error))
                case parsed =>
                  val sidecar = parsed.flatMap(_.toOption)
                  TxAdmission
                    .peerDeliveryRejection(bt, sidecar, blobless)
                    .orElse(
                      if blobless then sidecar.flatMap(TxAdmission.bloblessSidecarRejection(bt, _))
                      else if verified then TxAdmission.verifiedSidecarRejection(bt, sidecar, head)
                      else TxAdmission.peerSidecarShapeRejection(bt, sidecar, head)
                    )
              rejection match
                case None =>
                  // The form is there: peerDeliveryRejection refuses a blob tx with no sidecar.
                  if verified then kept += t
                  else if !blobless then networkForms.get(hash).foreach(form => toVerify += WholeBlobTx(t, form))
                  else if !heldEnough(hash) then
                    for form <- networkForms.get(hash); sc <- parsedForm.flatMap(_.toOption) do
                      needCells += BloblessTx(t, form, sc)
                case Some(r) =>
                  context.log.debug("Peer blob tx {} not admitted: {}", t.tx.hash.toHex, r.message)
                  // the peer is dropped for it below where `dropsPeer`: flood control adds nothing to that
                  noteFlood(
                    hash,
                    if TxAdmission.dropsPeer(r) then TxFloodControl.Outcome.NotCounted else TxFloodControl.outcome(r)
                  )
                  if TxAdmission.dropsPeer(r) then violation = Some(s"tx ${t.tx.hash.toHex}: ${r.message}")
            case _ => kept += t
        SidecarsChecked(kept.result(), toVerify.result(), needCells.result(), violation)

    // --- blob proofs, verified beside the pool ([[SidecarVerifier]]) ---------------------------------------------------

    /** Everyone known to have announced the blob tx `hash`: on eth/71 and below ([[pendingAnnouncements]], read before
      * the delivery is settled there), and as an eth/72 provider.
      */
    def blobAnnouncers(hash: ByteString): Vector[PendingAnnouncements.Announcement] =
      val providers = blobSources(hash, peersBehind()).iterator.map { case (peer, h) =>
        PendingAnnouncements.Announcement(com.chipprbots.ethereum.domain.Transaction.Type03, h.size, peer)
      }
      (pendingAnnouncements.announcersOf(hash).iterator ++ providers).distinctBy(_.peerId).toVector

    /** [[blobAnnouncers]], `peerId` among them, which has delivered `hash` in `size` bytes. */
    def blobAnnouncersWith(hash: ByteString, peerId: PeerId, size: => Int): Vector[PendingAnnouncements.Announcement] =
      val known = blobAnnouncers(hash)
      if known.exists(_.peerId == peerId) then known
      else known :+ PendingAnnouncements.Announcement(com.chipprbots.ethereum.domain.Transaction.Type03, size, peerId)

    /** Have the proofs of the blob txs `candidates` verified, whose sidecars passed [[checkSidecars]] at `head`. First
      * the rest of what is cheap: whether the pool holds them, the fees, and the sender's nonce and balance at the head
      * ([[validateAgainstState]]). What fails there is reported to flood control here, for a delivery judged by
      * [[judgingDelivery]].
      *
      * Returns those there is no room for, with who announced them: for [[putBack]], once the delivery is settled in
      * [[pendingAnnouncements]]. Rare, since only what there is room for is asked for ([[roomFor]]).
      */
    def verifySidecars(
        candidates: Seq[WholeBlobTx],
        peerId: PeerId,
        head: Timestamp,
        fromCells: Boolean
    ): Seq[(ByteString, Vector[PendingAnnouncements.Announcement])] =
      if candidates.isEmpty then Nil
      else
        // a pooled tx past its lifetime goes first, to be admitted again with the bytes of this delivery (B-910)
        refresh()
        val pool = pendingTransactions.asMap()
        val fresh = candidates.filterNot(c => pool.containsKey(c.stx.tx.hash.value))
        // pooled already, and in the budget as if whole
        val more = candidates.iterator.map(_.stx.tx.hash.value).filter(wantsMore).toSet
        val checked = validateAgainstState(fresh.map(_.stx).toSet)
        noteFunds(checked.txs, checked.accounts)
        // room is judged again when it is admitted, against what the pool holds then
        val payable = fresh.iterator
          .filter(c => checked.txs.contains(c.stx))
          .filter(c => blobRoomFor(c.stx, c.bytes).isDefined)
          .map(_.stx.tx.hash.value)
          .toSet
        val (wanted, refused) =
          candidates.partition(c => payable.contains(c.stx.tx.hash.value) || more(c.stx.tx.hash.value))
        if !fromCells then reportRefused(peerId, refused.map(_.stx.tx.hash.value))
        val owner = debtorOf(peerId)
        val noRoom = wanted.sortBy(_.stx.tx.tx.nonce).flatMap { c =>
          val hash = c.stx.tx.hash.value
          // as an eth/72 peer announced it: without its blobs
          def size = if fromCells then BlobCells.stripBlobs(c.form).fold(_ => c.form.length, _.length)
          else c.form.length
          val announcers = blobAnnouncersWith(hash, peerId, size)
          if sidecarQueue.holds(hash) then
            announcers.foreach(sidecarQueue.addAlternate(hash, _))
            None
          else
            val job = SidecarVerifier.Job(
              c.stx,
              c.form,
              blobCount(c.stx),
              peerId,
              owner,
              head,
              fromCells,
              announcers.filterNot(_.peerId == peerId).take(SidecarVerifier.MaxAlternates),
              c.cells,
              cellDisputes.evidence(hash),
              c.sample
            )
            Option.unless(!droppedPeers.contains(peerId) && sidecarQueue.offer(job))(hash -> announcers)
        }
        startSidecars()
        noRoom

    /** Announce again the blob txs [[verifySidecars]] or [[requestCells]] had no room for, as from their announcers:
      * [[fetchFrom]] asks for them once there is.
      */
    def putBack(noRoom: Seq[(ByteString, Vector[PendingAnnouncements.Announcement])]): Unit =
      metrics.sidecarsDeferred(noRoom.size)
      noRoom.foreach { case (hash, announcers) =>
        context.log.debug("Blob tx {}: no room to verify it now", hash.toHex)
        announcers.filter(a => connectedPeers.contains(a.peerId)).foreach { a =>
          pendingAnnouncements.announce(hash, a.txType, a.size, a.peerId)
          awaitingRoom += a.peerId
        }
      }

    /** Whether to ask `peerId` now for what it announced, asked for each hash in turn as its next request is made up
      * ([[PendingAnnouncements.schedule]]): anything but a blob tx whose blobs do not fit in `room`, or whose cells it
      * is too far behind to be asked for. That tx and the peer's later blob txs stay announced, in their order, and the
      * peer [[awaitingRoom]].
      */
    def roomFor(peerId: PeerId, room: BlobRoom): PendingAnnouncements.Announcement => Boolean =
      lazy val owner = debtorOf(peerId)
      lazy val asCells = connectedPeerCapabilities.get(peerId).contains(Capability.ETH72)
      var held = false
      a =>
        a.txType != com.chipprbots.ethereum.domain.Transaction.Type03 || {
          if !held && ((asCells && cellFetches.behind(peerId, announcedBlobs(a), clock())) ||
              !room.take(owner, announcedBlobs(a), asCells))
          then
            held = true
            awaitingRoom += peerId
          !held
        }

    /** The room there is in [[sidecarQueue]] for blobs asked for in one pass, beside those in the queue and those asked
      * for before and not here yet. The latter count in full against their peer's own share, and against the room of
      * all up to [[SidecarVerifier.MaxBlobsReserved]], so that every peer finds room as the queue is worked off. Cells
      * have a limit of their own besides, [[SidecarVerifier.MaxCellBlobsOnTheWay]].
      */
    final class BlobRoom:
      private lazy val onTheWay = blobsOnTheWay()
      private lazy val reserved = math.min(onTheWay.valuesIterator.sum, SidecarVerifier.MaxBlobsReserved)
      private var taken = Map.empty[String, Int]
      private var takenInAll = 0
      private lazy val cellsOnTheWay = cellFetches.fetches.valuesIterator.map(_.blobs).sum
      private var cellsTaken = 0
      private var full = false

      /** Whether a blob tx was refused for want of room for anyone, rather than of its own peer's share. */
      def isFull: Boolean = full

      def takenSoFar: Int = takenInAll

      /** Whether `blobs` more of `owner` fit, to be asked for as cells or whole; they are taken then. */
      def take(owner: String, blobs: Int, asCells: Boolean): Boolean =
        val forOwner = onTheWay.getOrElse(owner, 0) + taken.getOrElse(owner, 0)
        val fits = sidecarQueue.hasRoom(owner, blobs, reserved + takenInAll, forOwner) &&
          (!asCells || cellsOnTheWay + cellsTaken + blobs <= SidecarVerifier.MaxCellBlobsOnTheWay)
        if fits then
          if asCells then cellsTaken += blobs
          taken = taken.updated(owner, taken.getOrElse(owner, 0) + blobs)
          takenInAll += blobs
        else if sidecarQueue.blobs + reserved + takenInAll + blobs > SidecarVerifier.MaxBlobs then full = true
        fits

    /** The blobs asked for and not here yet, by owner: of the blob txs under request, and of those whose cells are
      * fetched.
      */
    def blobsOnTheWay(): Map[String, Int] =
      val requested = pendingAnnouncements.underRequest
        .filter(_.txType == com.chipprbots.ethereum.domain.Transaction.Type03)
        .map(a => a.peerId -> announcedBlobs(a))
      val cells = cellFetches.fetches.valuesIterator.map(f => f.source -> f.blobs)
      (requested ++ cells).foldLeft(Map.empty[String, Int]) { case (byOwner, (peer, blobs)) =>
        val owner = debtorOf(peer)
        byOwner.updated(owner, byOwner.getOrElse(owner, 0) + blobs)
      }

    /** Ask `peerId` for the data cells of the blob-less blob txs `txs` it delivered (EIP-8070, provider role: this node
      * fetches every blob tx in full, so it asks for the first half of the extended blob, as go-ethereum's blob fetcher
      * does for a full fetch). What cannot be held now (past [[cellFetchLimits]]) is left out: a later announcement of
      * it starts over. What there is no room to verify now is put back ([[putBack]]).
      */
    def requestCells(txs: Seq[BloblessTx], peerId: PeerId): Unit =
      val room = math.max(0, cellFetches.limits.fetches - cellFetches.fetches.size)
      val owner = debtorOf(peerId)
      val blobRoom = new BlobRoom
      val (accepted, noRoom) = txs
        .filterNot(t => cellFetches.fetches.contains(t.stx.tx.hash.value) || sidecarQueue.holds(t.stx.tx.hash.value))
        .take(room)
        .partition(t => blobRoom.take(owner, blobCount(t.stx), asCells = true))
      putBack(
        noRoom.map(t => t.stx.tx.hash.value -> blobAnnouncersWith(t.stx.tx.hash.value, peerId, t.form.length))
      )
      if accepted.size < txs.size then
        context.log.debug(
          "Not fetching cells of {} of {} blob tx(s) from {}",
          txs.size - accepted.size,
          txs.size,
          peerId
        )
      accepted.foreach { t =>
        val hash = t.stx.tx.hash.value
        // it has the tx, whether or not it is remembered to have announced it: with the data cells, for all that is known
        val holder = cellFetches.holders.get(hash).flatMap(_.byPeer.get(peerId))
        val known =
          if holder.isDefined then cellFetches
          else cellFetches.announced(peerId, hash, t.form.length, BlobFetchPlanner.Data)
        // One that announced every cell has checked every proof, and gives all the data cells or is at fault. Another, or
        // one not remembered, is not to blame for the proofs of cells it may not have, and others give what it lacks.
        val hasAll = holder.exists(h => h.cells == BlobFetchPlanner.All && h.full)
        if holder.exists(!_.full) && t.sidecar.version != BlobSidecar.Version1 then
          // without cell proofs nobody's cells can be told apart: of no use from one that has not all the data
          cellFetches = cellFetches.withdrawn(hash, peerId)
          askProviders(Seq(hash), "no cell proofs")
        else
          val split = !hasAll && t.sidecar.version == BlobSidecar.Version1
          val sample = Option.when(t.sidecar.version == BlobSidecar.Version1 && samples(t.stx))(
            BlobFetchPlanner.Sample(custody, randomBytes(), clock() + PartsDelay)
          )
          known.start(hash, peerId, t, t.form.length, blobCount(t.stx), split, clock(), sample) match
            case Right(started) => cellFetches = started
            case Left(why)      => context.log.debug("Not fetching cells of blob tx {}: {}", hash.toHex, why)
      }
      fetchCells()

    /** How many blobs an announced blob tx has, by its size: from an eth/72 peer, which announces it without its blobs,
      * by its cell proofs.
      */
    def announcedBlobs(a: PendingAnnouncements.Announcement): Int =
      val each =
        if connectedPeerCapabilities.get(a.peerId).contains(Capability.ETH72) then AnnouncedBytesPerBlobless
        else AnnouncedBytesPerBlob
      (a.size / each).max(1).min(TxAdmission.MaxBlobsPerTx).toInt

    def startSidecars(): Unit =
      var next = sidecarQueue.next()
      while next.isDefined do
        next.foreach(job => context.pipeToSelf(sidecarVerifier.verify(job))(SidecarVerified(job, _)))
        next = sidecarQueue.next()

    /** Ask for the blob txs left announced for want of room, as far as there is room now: the peers that wait take
      * turns, one request each. One whose next blob tx is larger than the room left keeps its turn, so that none of
      * those behind it takes the room first.
      */
    def resumeSidecars(): Unit =
      if awaitingRoom.nonEmpty && sidecarQueue.blobs < SidecarVerifier.MaxBlobs && txGossipGate.acceptTxs then
        val room = new BlobRoom
        val turns = scala.collection.mutable.Queue.from(awaitingRoom)
        awaitingRoom.clear()
        var turnKept = Option.empty[PeerId]
        while turns.nonEmpty && !room.isFull do
          val peerId = turns.dequeue()
          val before = room.takenSoFar
          fetchWithin(Seq(peerId), "room to verify blobs", room)
          if room.isFull && room.takenSoFar == before then turnKept = Some(peerId)
        // those served and still waiting come after those that had no turn
        val served = awaitingRoom.toVector.filterNot(turnKept.contains)
        awaitingRoom.clear()
        awaitingRoom ++= turnKept.iterator ++ turns ++ served

    /** The proofs of `sent`'s sidecar were verified, or could not be. */
    def onSidecarVerified(sent: SidecarVerifier.Job, result: Try[SidecarVerifier.Verdict]): Unit =
      import SidecarVerifier.Verdict
      sidecarQueue.finish(sent) match
        case None => context.log.debug("Ignoring a verdict on blob tx {}: not under way here", sent.hash.toHex)
        case Some(job) =>
          result match
            case Success(Verdict.Good(form, liars)) =>
              cellDisputes = cellDisputes.settled(job.hash)
              admitVerified(job.copy(form = form))
              liars.filter(connectedPeers.contains).foreach { peer =>
                dropPeerOverCells(peer, s"tx ${job.hash.toHex}: the cells it gave are not its blobs'")
              }
            case Success(Verdict.InPart(held)) => admitInPart(job, held)
            case Success(Verdict.Refused(r: TxAdmission.Rejection.KzgUnavailable)) =>
              sidecarUnverifiable(job, r.message)
            case Success(Verdict.Refused(r))      => refuseSidecar(job, r)
            case Success(Verdict.Disputed(wrong)) => cellsDisputed(job, wrong)
            case Failure(e)                       => sidecarUnverifiable(job, e.toString)
          startSidecars()
          resumeSidecars()

    /** The cells of `job`, of several peers, do not fit the proofs of the peer that sent its body, and it is not told
      * whose fault it is: nobody is dropped, and the tx is fetched again with another's body. Those in `wrong` are
      * asked for theirs first: their cells are then held to their own proofs.
      */
    def cellsDisputed(job: SidecarVerifier.Job, wrong: Map[PeerId, CellDisputes.Evidence]): Unit =
      context.log.debug("Blob tx {}: cells of {} peer(s) do not fit the body's proofs", job.hash.toHex, wrong.size)
      job.alternates.foreach(a => noteWhole(job.hash, a.size, a.peerId))
      cellDisputes.recorded(job.hash, job.peer, wrong, clock()) match
        case Some(recorded) =>
          cellDisputes = recorded
          cellFetches = wrong.keysIterator.foldLeft(cellFetches)(_.doubt(job.hash, _))
        // no room to remember it: the sender alone is asked no more
        case None => cellFetches = cellFetches.withdrawn(job.hash, job.peer)
      askProviders(Seq(job.hash), "cells disputed", first = wrong.keySet)

    /** Admit a blob tx whose proofs hold, judged at the head as it is now: the fork's sidecar rules again if the head
      * has moved, and everything [[admit]] checks. The peer may have left meanwhile; the blobs are good all the same.
      */
    def admitVerified(job: SidecarVerifier.Job): Unit =
      if acceptPeerTxs() then
        val head = headTimestamp()
        val stale =
          if head == job.head then None
          else TxAdmission.verifiedSidecarRejection(job.stx.tx.tx, parseSidecar(job.form).toOption, head)
        stale match
          case Some(r) => context.log.debug("Blob tx {} not admitted at the new head: {}", job.hash.toHex, r.message)
          case None if isSampled(job.hash) =>
            holdMore(job, BlobHolding.Full(job.form))
            if fullForm(job.hash).isDefined then blobMetrics.completed()
            cellFetches = cellFetches.forget(Seq(job.hash))
          case None =>
            judgingDelivery {
              // pooled meanwhile, from elsewhere, or the head has moved (it may be mined): not held against the peer
              val moved = head != job.head || pendingTransactions.asMap().containsKey(job.hash)
              val admitted = admit(Set(job.stx), Map(job.hash -> job.form))
              if admitted.isEmpty && !moved && !job.fromCells then reportRefused(job.peer, Seq(job.hash))
            }
            setPooledTxsKnown(Seq(job.stx), job.peer)
            if pendingTransactions.asMap().containsKey(job.hash) then cellFetches = cellFetches.forget(Seq(job.hash))

    /** The pooled tx of `job`, held in part, is held as `held` from now on, and every peer is told again: those of
      * before eth/72 were told nothing, and the others of fewer cells.
      */
    def holdMore(job: SidecarVerifier.Job, held: BlobHolding): Unit =
      storeSidecar(job.hash, held)
      pendingAnnouncements.remove(job.hash)
      knownTransactions.remove(job.hash)
      setPooledTxsKnown(Seq(job.stx), job.peer)
      val peers = connectedPeers.values.toSeq
      if peers.nonEmpty then context.self ! NotifyPeers(Seq(job.stx), peers)

    /** [[admitVerified]] for one held in part. Who has the rest of it stays known. */
    def admitInPart(job: SidecarVerifier.Job, held: BlobHolding.Sampled): Unit =
      if acceptPeerTxs() && chainConfig.isOsakaTimestamp(headTimestamp()) then
        if wantsMore(job.hash) then
          // what was fetched may be short of what is wanted by now: that is asked for in its turn
          if !buildsBlocks then holdMore(job, held)
        else
          val _ = judgingDelivery(admit(Set(job.stx), Map.empty, sampled = Map(job.hash -> held)))
        setPooledTxsKnown(Seq(job.stx), job.peer)
        // one that is whole, or submitted here, has come to its place meanwhile: only the whole of it may replace that
        if !pendingTransactions.asMap().containsKey(job.hash) && replacesWhole(job.stx) then
          askProviders(Seq(job.hash), "wanted whole")

    /** The node could not verify a sidecar: the tx is not pooled, no peer is blamed or asked again. */
    def sidecarUnverifiable(job: SidecarVerifier.Job, why: String): Unit =
      if kzgUnavailableSaid then context.log.debug("Blob tx {} not verified: {}", job.hash.toHex, why)
      else
        kzgUnavailableSaid = true
        context.log.warn("Peer blob tx {} not admitted, its proofs could not be verified: {}", job.hash.toHex, why)

    /** The proofs of `job`'s sidecar do not hold, or its version is not the fork's. As in go-ethereum, a rule that
      * drops the peer also ends the processing of what else it delivered; those txs are asked of their other
      * announcers.
      */
    def refuseSidecar(job: SidecarVerifier.Job, r: TxAdmission.Rejection): Unit =
      context.log.debug("Peer blob tx {} not admitted: {}", job.hash.toHex, r.message)
      if TxAdmission.dropsPeer(r) then
        val reason = s"tx ${job.hash.toHex}: ${r.message}"
        if job.fromCells then dropPeerOverCells(job.peer, reason) else dropPeerOverSidecar(job.peer, reason)
        (job +: sidecarQueue.dropWaiting(job.peer)).foreach(askOtherAnnouncers(_, "sidecar refused"))
      else
        judgingDelivery {
          noteRefused(job.hash, r)
          if !job.fromCells then reportRefused(job.peer, Seq(job.hash))
        }

    def askOtherAnnouncers(job: SidecarVerifier.Job, why: String): Unit =
      if txGossipGate.acceptTxs && !heldEnough(job.hash) then
        retryFromOtherProviders(Seq(job.hash), job.peer, why)
        val others = job.alternates.filter(a => a.peerId != job.peer && connectedPeers.contains(a.peerId))
        others.foreach(a => pendingAnnouncements.announce(job.hash, a.txType, a.size, a.peerId))
        fetchFrom(others.map(_.peerId), why)

    /** Disconnect `peerId`, and ask it for nothing meanwhile ([[droppedPeers]]): what it was asked for or announced,
      * its other announcers are asked for now rather than when its PeerDisconnected arrives (only after the
      * disconnect-poison-pill-timeout).
      *
      * @param over
      *   the blob data it is over, if any: counted once a connection
      */
    def dropPeer(peerId: PeerId, over: Option[BlobMetrics.Over]): Unit =
      if connectedPeers.contains(peerId) && !droppedPeers.contains(peerId) then
        over.foreach(blobMetrics.peerDropped(_, peerClients.getOrElse(peerId, "")))
      peerManager ! PeerManagerActor.DisconnectPeerFireAndForgetCmd(peerId)
      if connectedPeers.contains(peerId) then droppedPeers += peerId
      cellFetches = cellFetches.gone(peerId)
      val next = pendingAnnouncements.removePeer(peerId)
      noteUndelivered()
      fetchFrom(next, "requester dropped")
      fetchCells()

    /** What `peerId` says it runs, to be logged. */
    def clientOf(peerId: PeerId): String =
      peerClients.get(peerId).map(BlobMetrics.printable).filter(_.nonEmpty).getOrElse("unknown client")

    /** Disconnect `peerId`, whose PooledTransactions reply carried an invalid blob tx. */
    def dropPeerOverSidecar(peerId: PeerId, reason: String): Unit =
      context.log.info(
        "PooledTransactions from peer {} ({}) carries an invalid blob transaction — disconnecting: {}",
        peerId,
        clientOf(peerId),
        reason
      )
      dropPeer(peerId, over = Some(BlobMetrics.Over.Sidecar))

    /** Admit `signedTransactions` to the pool: those not already pending that pass [[validateAgainstState]]. Blob txs
      * get their sidecar from `blobSidecars` (network form, by tx hash), or `sampled`, once admitted, never before. A
      * tx whose hash `local` holds is pooled as locally submitted (a reinjected local tx). Returns the txs admitted.
      */
    def admit(
        signedTransactions: Set[SignedTransactionWithSender],
        blobSidecars: Map[ByteString, ByteString],
        local: ByteString => Boolean = _ => false,
        fromPeer: Boolean = true,
        replaces: Map[ByteString, SignedTransaction] = Map.empty,
        claimsVerified: Set[ByteString] = Set.empty,
        onChecked: StateChecked => Unit = _ => (),
        sampled: Map[ByteString, BlobHolding.Sampled] = Map.empty
    ): Set[SignedTransactionWithSender] =
      val holdings: Map[ByteString, BlobHolding] =
        blobSidecars.transform((_, form) => BlobHolding.Full(form)) ++ sampled
      // first: it ages peers' txs out and sets their senders' pending-nonce gates again ([[settlePendingNonces]]),
      // which [[validateAgainstState]] reads below
      refresh()
      val pool = pendingTransactions.asMap()
      val newTxs = signedTransactions.filterNot(stx => pool.containsKey(stx.tx.hash.value))
      context.log.debug(
        "Adding {} txs ({} new, {} in pool)",
        signedTransactions.size,
        newTxs.size,
        pool.size
      )
      // Validate against chain state (nonce, balance) before adding to pool
      val checked = validateAgainstState(newTxs, fromPeer, claimsVerified)
      onChecked(checked)
      val transactionsToAdd = checked.txs
      noteFunds(transactionsToAdd, checked.accounts)
      if transactionsToAdd.isEmpty then
        forgetUnpooled(newTxs)
        Set.empty
      else
        val timestamp = clock()
        // One tx at a time, its sidecar right after its put: a later put can size-evict an earlier tx, and the removal
        // listener must then find that tx's sidecar already stored to drop it. In nonce order per sender, so the
        // pool-state rules see each sender's earlier txs from this batch as pooled ([[putPooled]] indexes
        // it). Two txs at one sender and nonce go in hash order, so that which is judged against
        // the other is the same on every run (B-879).
        // those of this batch in the pool: one that a later one pushes out is not counted as refused
        val put = scala.collection.mutable.Set.empty[ByteString]
        // the senders this batch has put a tx of: they have one pooled, though their gate is moved only after the batch
        val putSenders = scala.collection.mutable.Set.empty[Address]
        val ordered =
          transactionsToAdd.toSeq.sortBy(t => (t.senderAddress.toUnprefixedString, t.tx.tx.nonce, t.tx.hash.toHex))
        ordered.foreach { t =>
          val hash = t.tx.hash.value
          // The pooled tx at its sender and nonce that this one would take the place of, read now, so that a second tx
          // at one sender and nonce in this batch meets the first, pooled by then (B-875, B-879): a reinjected tx's from
          // `replaces` ([[replacing]]); otherwise looked up, only for a sender with a tx pooled (every pooled tx's
          // sender has a pending-nonce gate, but for a reset's reinjected senders, whose `replaces` say it).
          val displaced: Option[PendingTransaction] =
            replaces
              .get(hash)
              .map(_.hash.value)
              .orElse(
                Option
                  .when(pendingNonces.contains(t.senderAddress) || putSenders(t.senderAddress))(())
                  .flatMap(_ => senderIndex.pooledAt(t.senderAddress, t.tx.tx.nonce, hash))
              )
              .flatMap(h => Option(pendingTransactions.getIfPresent(h)))
          val isLocal = local(hash)
          // all of what it pushes out is known before any of it leaves
          val room =
            if sampled.contains(hash) && displaced.exists(notForPart) then None
            else
              for
                victims <- poolAdmits(t, checked, fromPeer)
                if replacementAdmits(t, displaced, checked)
                blobs <- holdings
                  .get(hash)
                  .fold(Option(Seq.empty[BlobEviction.Entry]))(held =>
                    blobRoomFor(t, held.chargedBytes, returning = !fromPeer || fromStore(hash))
                  )
              yield (victims, blobs)
          room.foreach { (victims, blobs) =>
            makeRoom(victims)
            victims.iterator
              .map(_._1.tx.hash.value)
              .filter(put)
              .foreach(noteFlood(_, TxFloodControl.Outcome.Deferred))
            evictBlobs(blobs)
            // The tx it replaces leaves first, and its reservation with it (the removal listener). Nothing after this
            // can refuse the new tx: there is room for it and for its sidecar.
            displaced.foreach { old =>
              if fromPeer && old.receivedFromLocalSource then
                context.log.info(
                  "Peer transaction {} replaces local transaction {} of {} at nonce {}",
                  hash.toHex,
                  old.stx.tx.hash.toHex,
                  t.senderAddress,
                  t.tx.tx.nonce
                )
              remove(Seq(old.stx.tx))
            }
            putPooled(PendingTransaction(t, timestamp, receivedFromLocalSource = isLocal))
            put += hash
            putSenders += t.senderAddress
            if displaced.isDefined then metrics.replaced(1)
            // Held now: no announcement of it is fetched again, whoever announced it (B-028 review).
            pendingAnnouncements.remove(hash)
            holdings.get(hash).foreach { held =>
              storeSidecar(hash, held)
              if fromPeer && !isLocal && !fromStore(hash) && isBlobTx(t.tx) && blobHoldings.contains(hash) then
                blobMetrics.taken(held)
            }
          }
        }
        // those that a block gave back were put without asking for room ([[poolAdmits]])
        makeRoom(asVictims(ranking.past(nextBaseFee())))
        val admitted = transactionsToAdd.filter(t => pool.containsKey(t.tx.hash.value))
        forgetUnpooled(newTxs)
        senderFunds = senderFunds -- transactionsToAdd.map(_.senderAddress).filterNot(senderIndex.holds)
        updatePendingNonces(admitted)
        admitted.foreach(t => pendingTxTopic ! Topic.Publish(NewPendingTransaction(t)))
        val peers = connectedPeers.values.toSeq
        if peers.nonEmpty && admitted.nonEmpty then context.self ! NotifyPeers(admitted.toSeq, peers)
        admitted

    // ---- the blob transactions of the last run (B-1281) ---------------------------------------------------------

    /** Whether the stored transactions can be judged: the node follows the chain, and holds the head's state. */
    def canRestore(): Boolean =
      txGossipGate.acceptTxs && blockchainReader != null && readsState &&
        (try
          // the best block with its body, as [[validateAgainstState]] reads it
          ReadScope.run(blockchainReader.getBestBlock.map(_.header).exists { best =>
            blockchainReader.accountIn(blockchainReader.stateAt(best), best, Address(0)): Unit
            true
          })
        catch case scala.util.control.NonFatal(_) => false)

    def restoreNext(): Unit =
      blobStore.foreach { store =>
        restoreQueue.map(_.headOption) match
          case None =>
            store.startLoad()
            val (stored, head, now) = (restoreFrom, headTimestamp(), clock())
            restoreFrom = Vector.empty
            context.pipeToSelf(Future(toRestore(stored, head, now))(using context.executionContext))(BlobsSorted(_))
          case Some(Some(batch)) =>
            context.pipeToSelf(store.read(batch.map(_.stx.tx.hash.value)))(BlobsRead(batch, _))
          case Some(None) =>
            restoring = false
            restoreQueue = None
            if restored > 0 then context.log.info("{} blob transactions of the last run are pooled again", restored)
      }

    def restoreFailed(e: Throwable): Unit =
      restoring = false
      context.log.warn("The blob transactions of the last run were not read: {}", e.toString)

    /** Those of `stored` worth reading, each sender's in nonce order, in batches of [[RestoreBatchBytes]], and the
      * hashes of the others, past their lifetime or refused by the head's stateless rules. Off this actor.
      */
    def toRestore(
        stored: Vector[BlobPoolStore.Stored],
        head: Timestamp,
        now: Long
    ): (Vector[Vector[StoredBlobTx]], Vector[ByteString]) =
      val decoded = stored.flatMap { s =>
        Try(SignedTransaction.byteArraySerializable.fromBytes(s.tx.toArray)).toOption
          .filter(tx => tx.hash.value == s.hash && isBlobTx(tx))
          .filter(tx => s.local || now < s.arrival + lifetimeMillis(tx))
          .map(_ -> s)
      }
      val byHash = decoded.map((tx, s) => tx.hash.value -> s).toMap
      val kept = SignedTransactionWithSender.getSignedTransactions(decoded.map(_._1), head).map { t =>
        val s = byHash(t.tx.hash.value)
        StoredBlobTx(t, s.local, s.arrival, s.formBytes)
      }
      val keptHashes = kept.iterator.map(_.stx.tx.hash.value).toSet
      val batches = Vector.newBuilder[Vector[StoredBlobTx]]
      var batch = Vector.empty[StoredBlobTx]
      var bytes = 0L
      kept.sortBy(b => (b.stx.senderAddress.toUnprefixedString, b.stx.tx.tx.nonce)).foreach { b =>
        if batch.nonEmpty && bytes + b.bytes > RestoreBatchBytes then
          batches += batch
          batch = Vector.empty
          bytes = 0L
        batch :+= b
        bytes += b.bytes
      }
      if batch.nonEmpty then batches += batch
      (batches.result(), stored.map(_.hash).filterNot(keptHashes))

    /** Admit what was read of `batch` as a peer's delivery is, with its own origin and arrival; what is refused leaves
      * the store. Its proofs were verified before it was written, and the store checked that it reads what it wrote.
      * False if the head's state could not be read for it: then nothing has left the store.
      */
    def restore(batch: Vector[StoredBlobTx], read: Map[ByteString, BlobPoolStore.Entry]): Boolean =
      val pool = pendingTransactions.asMap()
      val candidates = batch.filter { b =>
        val hash = b.stx.tx.hash.value
        read.contains(hash) && !pool.containsKey(hash)
      }
      val fitting = candidates.filter { b =>
        parseSidecar(read(b.stx.tx.hash.value).networkForm).toOption
          .exists(s => TxAdmission.verifiedSidecarRejection(b.stx.tx.tx, Some(s), headTimestamp()).isEmpty)
      }
      val byHash = fitting.map(b => b.stx.tx.hash.value -> b).toMap
      var judged = false
      fromStore = byHash.keySet
      val admitted = admit(
        fitting.map(_.stx).toSet,
        fitting.map(b => b.stx.tx.hash.value -> read(b.stx.tx.hash.value).networkForm).toMap,
        onChecked = checked => judged = checked.head.isDefined
      )
      fromStore = Set.empty
      restored += admitted.size
      if judged then
        storedOrigins = storedOrigins -- batch.map(_.stx.tx.hash.value)
        candidates.iterator.map(_.stx.tx.hash.value).filterNot(pool.containsKey).foreach { hash =>
          if byHash.get(hash).exists(_.local) then
            context.log.warn("Local blob transaction {} of the last run is not pooled again: refused", hash.toHex)
          blobStore.foreach(_.delete(hash))
        }
      judged

    /** The pool-state rules ([[TxAdmission.poolRejection]]) for a peer's tx, as go-ethereum applies them to remote txs
      * too. Only where they apply ([[TxAdmission.poolStateRulesApply]]); where the head's state was not read, only
      * those that read the pool alone ([[TxAdmission.poolOnlyRejection]], B-907: the subpool reservation). A peer's tx
      * at the nonce of a pooled one reaches here with that one still held (B-875, [[StateChecked.replacing]]), as does
      * a reinjected frame transaction ([[replacing]]): the replacement rules here (the price bump, the overdraft of the
      * bump) see it, and [[admit]] removes it as this one goes in.
      */
    def poolAdmits(
        t: SignedTransactionWithSender,
        checked: StateChecked,
        fromPeer: Boolean
    ): Option[PoolVictims] =
      val tooFarAhead = fromPeer && !isBlobTx(t.tx) && ranking.gappedPast(t.senderAddress, t.tx.hash.value, t.tx.tx)
      (if tooFarAhead then Left(TxAdmission.Rejection.GappedLimit(PoolRanking.GappedSlots))
       // A tx back from a block asks for no room: until its sender's others are back too, those pooled behind them
       // would rank as waiting for an earlier nonce. [[admit]] makes the room once all are in the pool.
       else if !fromPeer then poolStateRejection(t, checked)
       else poolRuleRejection(t, checked)) match
        case Left(r) =>
          context.log.debug("Rejecting tx {} from {}: {}", t.tx.hash.toHex, t.senderAddress, r.message)
          metrics.rejected(r)
          refuseFrame(t, r)
          // B-907 review N1: refused without the head's state for a pooled blob tx alone, which the state would have
          // let through were the blob gapped: this node's conservative choice, not counted against the peer (and, as
          // any AlreadyReserved, not remembered)
          if r == TxAdmission.Rejection.AlreadyReserved && withoutHeadState(t, checked) &&
            TxAdmission.reservedOnlyByBlob(t.tx.tx, poolView(t.senderAddress, t.tx.hash.value))
          then noteFlood(t.tx.hash.value, TxFloodControl.Outcome.NotCounted)
          None
        case Right(victims) => Some(victims)

    /** Whether `t` may take the place of `displaced`, the pooled tx at its sender and nonce ([[admit]]): a peer's tx
      * below the pending-nonce gate, a second tx at one sender and nonce in a batch, or a reinjected tx (B-875, B-879).
      * Where the pool-state rules apply (ETH), [[poolAdmits]] has already applied them all, the price bump and the
      * overdraft of the bump among them. Elsewhere (ETC) two of them, and no other (B-875 review W3):
      *   - the price bump of core-geth's legacypool `list.Add`: both the fee cap and the tip cap raised by
      *     `price-bump`% (`blob-price-bump`% and the blob fee cap too for a blob tx replacing one);
      *   - the overdraft of the bump ([[TxAdmission.replacementOverdraftRejection]], core-geth's `validateTx`): the
      *     balance covers the sender's pending txs with this one in the place of the one it replaces. Read against the
      *     account [[validateAgainstState]] read; with none read (no state: a peer's tx below the gate does not get
      *     here then, only a second tx of one batch or a reinjected tx), the price bump alone.
      *
      * A pooled frame transaction is replaced only by a frame transaction, whose rules [[poolAdmits]] applied (a peer's
      * reaches here only where they apply: the gate of [[validateAgainstState]], B-889). With nothing displaced (gone
      * since the gate read it: aged out, evicted) the tx is admitted as any other.
      */
    def replacementAdmits(
        t: SignedTransactionWithSender,
        displaced: Option[PendingTransaction],
        checked: StateChecked
    ): Boolean =
      displaced.forall { old =>
        val rejection = (old.stx.tx.tx, t.tx.tx) match
          case (_: FrameTransaction, _: FrameTransaction) => None
          case (_: FrameTransaction, _)                   => Some(TxAdmission.Rejection.AlreadyReserved)
          case _ if TxAdmission.poolStateRulesApply       => None
          case _ =>
            TxAdmission
              .replacementRejection(t.tx.tx, Seq(old.stx.tx.tx), txPoolConfig.priceBump, txPoolConfig.blobPriceBump)
              .orElse(checked.accounts.get(t.senderAddress).flatMap { account =>
                TxAdmission.replacementOverdraftRejection(
                  t.tx.tx,
                  account,
                  senderIndex.pooledFrom(t.senderAddress, excluding = Some(t.tx.hash.value))
                )
              })
        rejection.foreach { r =>
          context.log.debug("Rejecting tx {} from {}: {}", t.tx.hash.toHex, t.senderAddress, r.message)
          metrics.rejected(r)
        }
        rejection.isEmpty
      }

    /** `t` was refused by [[roomForBlobs]]: this node's own bound, not held against the peer. */
    def refuseForRoom(t: SignedTransactionWithSender, why: TxAdmission.Rejection): Unit =
      context.log.debug("No room for blob tx {} from {}: {}", t.tx.hash.toHex, t.senderAddress, why.message)
      metrics.rejected(why)
      noteRefused(t.tx.hash.value, why)
      roomless.add(t.tx.hash.value)

    /** [[roomForBlobs]], a refusal said ([[refuseForRoom]]). */
    def blobRoomFor(
        t: SignedTransactionWithSender,
        bytes: Long,
        returning: Boolean = false
    ): Option[Seq[BlobEviction.Entry]] =
      roomForBlobs(t, bytes, returning) match
        case Left(why) =>
          refuseForRoom(t, why)
          None
        case Right(out) => Some(out)

    /** Whether [[poolRuleRejection]] judges `t` without the head's state ([[TxAdmission.poolOnlyRejection]]). */
    def withoutHeadState(t: SignedTransactionWithSender, checked: StateChecked): Boolean =
      checked.accounts.get(t.senderAddress).isEmpty || checked.head.isEmpty

    /** The refusal of `t`, or the pooled transactions to evict for it. Reads the pool and changes nothing, so a peer's
      * frame transaction can meet the pool's rules before its claims are verified (B-871; go-ethereum's
      * `checkReplacement` and `capacityVictims` run before `verifyProtocolClaims`, `framepool/admission.go:122-133`),
      * and again when its verdict comes back.
      */
    def poolRuleRejection(
        t: SignedTransactionWithSender,
        checked: StateChecked
    ): Either[TxAdmission.Rejection, PoolVictims] =
      poolStateRejection(t, checked).flatMap { frames =>
        roomInPool(t, checked.accounts.get(t.senderAddress), local = false, leaving = frames).map(frames ++ _)
      }

    /** [[poolRuleRejection]] but for the pool's size. */
    def poolStateRejection(
        t: SignedTransactionWithSender,
        checked: StateChecked
    ): Either[TxAdmission.Rejection, PoolVictims] =
      if !TxAdmission.poolStateRulesApply then Right(Nil)
      else
        (checked.accounts.get(t.senderAddress), checked.head) match
          case (Some(account), Some(head)) =>
            TxAdmission.poolRejection(
              t.tx.tx,
              alreadyKnown = false,
              account,
              poolView(t.senderAddress, t.tx.hash.value),
              head,
              txPoolConfig.priceBump,
              txPoolConfig.blobPriceBump
            ) match
              case Some(r) => Left(r)
              case None =>
                t.tx.tx match
                  case ft: FrameTransaction =>
                    // the payer's account as the state check read it: the sender's, or one read for a paymaster
                    val payer = FramePoolAdmission.PayerUse.of(ft).map(_.payer).getOrElse(t.senderAddress)
                    val payerAccount =
                      if payer == t.senderAddress then account
                      else
                        checked.accounts
                          .get(payer)
                          .orElse(checked.payers.get(payer).flatten)
                          .getOrElse(Account.empty(blockchainConfig.accountStartNonce))
                    // the signers its simulation recorded, in this same check, for a prefix that runs code (a peer's:
                    // its evaluation job's set, recorded at the verdict, B-858 S3)
                    val signers =
                      if FramePoolAdmission.runsCode(ft, account) then signerUsesOf(t.tx.hash.value, ft)
                      else Set.empty
                    framePoolAdmits(t, ft, payerAccount, head, signers)
                  case _ => Right(Nil)
          case _ =>
            // without the head's state (the read failed, or the pool has no reader): the rules that read only the
            // pool, the subpool reservation first (B-907); the rest need the state
            TxAdmission
              .poolOnlyRejection(
                t.tx.tx,
                poolView(t.senderAddress, t.tx.hash.value),
                checked.head.orElse(frameHead())
              )
              .toLeft(Nil)

    /** What [[replacing]] decided: the reinjected txs to admit, and, by a replacing tx's hash, the pooled transaction
      * it replaces, removed only once the replacement is admitted ([[admit]]'s `replaces`).
      */
    final case class Replacing(
        toAdmit: Set[SignedTransactionWithSender],
        replaces: Map[ByteString, SignedTransaction]
    )

    /** The reinjected txs of a [[HeadReset]] that are to be admitted, against the txs the pool holds at their sender
      * and nonce. With the nonce gate lifted, [[admit]] would pool a reinjected tx beside a pooled one at the same
      * sender and nonce unless told which one it replaces. go-ethereum's and core-geth's `list.Add`, on both chains
      * (B-875; ETC before it kept the pooled tx): a reinjected tx that meets the replacement price bump replaces the
      * pooled one, and one that does not is dropped. The pooled one stays in place while [[admit]] decides on the
      * replacement (B-875 review W2: it used to leave here, and a replacement the new head then refused took the
      * sender's tx with it): the state at the new head and the pool's rules (on ETH all of them; on ETC the overdraft
      * of the bump; for a frame transaction, EIP-8141, payer exposure, the paymaster cap, capacity, the prefix at the
      * new head) see it held, as local submission does, and it leaves only when the replacement is admitted. Refused,
      * the replacement leaves the pooled one where it was.
      */
    def replacing(reinjected: Seq[SignedTransactionWithSender]): Replacing =
      val decided = reinjected.iterator.flatMap { r =>
        senderIndex
          .pooledAt(r.senderAddress, r.tx.tx.nonce, r.tx.hash.value)
          .flatMap(hash => Option(pendingTransactions.getIfPresent(hash))) match
          case None => Some(r -> None)
          case Some(pooled) =>
            val replaces =
              TxAdmission
                .replacementRejection(
                  r.tx.tx,
                  Seq(pooled.stx.tx.tx),
                  txPoolConfig.priceBump,
                  txPoolConfig.blobPriceBump
                )
                .isEmpty
            // kept until the replacement is pooled: [[admit]] may still refuse it (the new head's state, the tip and
            // type gates, the pool's rules), and then the pooled one stays (B-875 review W2)
            Option.when(replaces)(r -> Some(pooled.stx.tx))
      }.toSeq
      Replacing(
        decided.iterator.map(_._1).toSet,
        decided.iterator.collect { case (r, Some(pooled)) => r.tx.hash.value -> pooled }.toMap
      )

    /** Drop `signedTransactions` from the pool, with whatever is kept beside each. */
    def remove(signedTransactions: Seq[SignedTransaction]): Unit =
      pendingTransactions.invalidateAll(signedTransactions.map(_.hash.value).asJava)
      context.log.debug("Removing transactions: {}", signedTransactions.map(_.hash.toHex))
      // The removal listener has dropped what was pooled; a hash that was not pooled may still have an entry.
      knownTransactions.removeAll(signedTransactions.map(_.hash.value))
      signedTransactions.foreach(stx => dropSidecar(stx.hash.value))

    /** Local transactions in a block, or whose nonce one used: back off the chain, they are local again. */
    def rememberMinedLocal(pooled: Seq[PendingTransaction]): Unit =
      pooled.iterator.filter(_.receivedFromLocalSource).foreach { p =>
        minedLocal = minedLocal.updated(p.stx.tx.hash.value, ())
      }
      if minedLocal.size > MinedLocalMemory then minedLocal = minedLocal.drop(minedLocal.size - MinedLocalMemory)

    /** At a new head, read the accounts of pooled senders again: of `touched`, the senders of its blocks' transactions,
      * of every blob transaction's sender, and of the [[AccountsPerHead]] others read least recently, so that a head
      * costs the same however many senders are pooled (B-1344). An account that another's transaction changed (an
      * EIP-7702 authority, a delegated account that creates) is read in its turn. The transactions whose nonce the
      * chain has used leave, as in go-ethereum's reset; a frame transaction's nonce is [[revalidateFrameTxs]]'s. So do
      * a sender's blob transactions from the first that its balance no longer covers together with the ones before it,
      * as in go-ethereum's blobpool (B-1281). A state that cannot be read changes nothing: a later reset reads it.
      */
    def settleSenders(touched: Set[Address]): Unit =
      senderFunds = senderFunds.filter((sender, _) => senderIndex.holds(sender))
      if blockchainReader != null && readsState then
        try
          val blobs = blobHoldings.keysIterator
            .flatMap(hash => Option(pendingTransactions.getIfPresent(hash)))
            .filter(p => isBlobTx(p.stx.tx))
            .toVector
          val now = (touched.iterator.filter(senderIndex.holds) ++ blobs.iterator.map(_.stx.senderAddress)).toSet
          val others = (senderIndex.senders.filterNot(senderFunds.contains) ++ senderFunds.keysIterator)
            .filterNot(now)
            .take(AccountsPerHead)
          val senders = now ++ others
          if senders.nonEmpty then
            ReadScope.run(blockchainReader.getBestBlockHeader.foreach { best =>
              val state = blockchainReader.stateAt(best)
              noteAccounts(
                senders.iterator
                  .map(sender =>
                    sender -> blockchainReader
                      .accountIn(state, best, sender)
                      .getOrElse(Account.empty(blockchainConfig.accountStartNonce))
                  )
                  .toMap
              )
            })
          val spent = senders.toVector
            .flatMap { sender =>
              senderFunds.get(sender).fold(Nil) { funds =>
                senderIndex.entriesFrom(sender).collect {
                  case (hash, tx) if !tx.isInstanceOf[FrameTransaction] && tx.nonce < funds.nonce => hash
                }
              }
            }
            .flatMap(hash => Option(pendingTransactions.getIfPresent(hash)))
          // The head read can be past the one this reset is about, and a block between them hold these: kept as included
          // ones are, for that block's own reset no longer finds them in the pool
          keepIncludedBlobs(spent.map(_.stx.tx))
          rememberMinedLocal(spent)
          val held = blobs.filterNot(spent.contains)
          val unpaid = held
            .groupBy(_.stx.senderAddress)
            .flatMap { (sender, own) =>
              senderFunds.get(sender).fold(Nil) { funds =>
                val inOrder = own.sortBy(_.stx.tx.tx.nonce)
                val costs = inOrder.scanLeft(BigInt(0))((sum, p) => sum + TxAdmission.upfrontCost(p.stx.tx.tx)).tail
                inOrder.drop(costs.takeWhile(_ <= funds.balance).size)
              }
            }
            .toVector
          Seq(spent -> "its nonce is used", unpaid -> "its sender's balance no longer covers it").foreach {
            (gone, why) =>
              gone.filter(_.receivedFromLocalSource).foreach { p =>
                context.log.warn("Local transaction {} leaves the pool: {}", p.stx.tx.hash.toHex, why)
              }
          }
          val gone = spent ++ unpaid
          if gone.nonEmpty then
            remove(gone.map(_.stx.tx))
            gatesToSettle ++= gone.map(_.stx.senderAddress)
        catch
          case scala.util.control.NonFatal(e) =>
            context.log.warn("Pooled transactions' senders not read at the head: {}", e.getMessage)

    /** Put a local tx in the pool, first dropping any pooled tx from the same sender with the same nonce. */
    def addOrOverride(newStx: SignedTransaction, newStxSender: Address, blobRawBytesOpt: Option[ByteString]): Unit =
      refresh()
      context.log.debug("Overriding transaction: {}", newStx.hash.toHex)
      // The same tx sent again is not obsolete: the put below replaces it in place and its state stays.
      val obsoleteTxs = senderIndex.allAt(newStxSender, newStx.tx.nonce, excluding = newStx.hash.value)
      pendingTransactions.invalidateAll(obsoleteTxs.asJava)
      metrics.replaced(obsoleteTxs.size)

      // held in part until now: it was told of when it came
      val upgraded = isSampled(newStx.hash.value)
      val timestamp = clock()
      val newPendingTx = SignedTransactionWithSender(newStx, newStxSender)
      putPooled(PendingTransaction(newPendingTx, timestamp, receivedFromLocalSource = true))
      pendingAnnouncements.remove(newStx.hash.value)
      blobRawBytesOpt.foreach(raw => storeSidecar(newStx.hash.value, BlobHolding.Full(raw)))
      // every peer is told that all of it is here
      if upgraded then knownTransactions.remove(newStx.hash.value)
      // for a caller that did not ask for room
      makeRoom(asVictims(ranking.past(nextBaseFee())))
      updatePendingNonces(Seq(newPendingTx))
      if !upgraded then pendingTxTopic ! Topic.Publish(NewPendingTransaction(newPendingTx))
      val peers = connectedPeers.values.toSeq
      if peers.nonEmpty then context.self ! NotifyPeers(Seq(newPendingTx), peers)

    /** Disconnect `peerId`, which sent a tx's cells that are not what its announcement and delivery promised. */
    def dropPeerOverCells(peerId: PeerId, reason: String): Unit =
      context.log.info("Cells from peer {} ({}) are invalid — disconnecting: {}", peerId, clientOf(peerId), reason)
      dropPeer(peerId, over = Some(BlobMetrics.Over.Cells))

    /** Count what of `msg` is blob transactions, before anything is judged: a peer sent it all the same. */
    def noteBlobsReceived(msg: ETHPackets.PooledTransactions, peerId: PeerId): Unit =
      val bytes = msg.txs.iterator
        .zip(msg.originalSizes.iterator)
        .collect { case (stx, size) if isBlobTx(stx) => size.toLong }
        .sum
      val blobless = connectedPeerCapabilities.get(peerId).contains(Capability.ETH72)
      if bytes > 0 then blobMetrics.received(if blobless then BlobMetrics.Form.Body else BlobMetrics.Form.Whole, bytes)

    /** The same of cells, asked for or not. */
    def noteCellsReceived(msg: ETHPackets.Cells, peerId: PeerId): Unit =
      val samples = cellFetches.request(peerId, msg.requestId).fold(Set.empty[ByteString])(_.samples)
      def size(cells: Seq[ByteString]): Long = cells.iterator.map(_.length.toLong).sum
      val sampled =
        msg.hashes.iterator.zip(msg.cells.iterator).collect { case (h, cells) if samples(h) => size(cells) }.sum
      blobMetrics.received(BlobMetrics.Form.Sample, sampled)
      blobMetrics.received(BlobMetrics.Form.Cells, msg.cells.iterator.map(size).sum - sampled)

    /** A peer's answer to a GetCells of ours (EIP-8070). Checked as go-ethereum's handler checks it: the hashes are
      * ones asked about, each at most once, with exactly the cells of the reply's own mask. That mask may leave out
      * cells that were asked for (devp2p `Cells`: a responder clears the bits of what it does not have) but never add
      * one. A reply without every data cell cannot be rebuilt: it is no fault of the peer's, which stays connected, and
      * the txs it answered for are asked of another provider. The blobs rebuilt from the cells make the full network
      * form, which then goes through the checks of a tx delivered whole before it is admitted: there the KZG proofs are
      * verified against the commitments (the cell proofs of a version-1 sidecar, the blob proof of a version-0 one),
      * which a wrong cell fails, so the peer that sent it is dropped. A failure drops the peer and ends the processing
      * of its reply; what was not delivered is asked of another provider.
      */
    def onCells(msg: ETHPackets.Cells, peerId: PeerId): Unit =
      cellFetches.request(peerId, msg.requestId) match
        case None =>
          // Never sent, or too long ago: nothing waits for it.
          context.log.debug("Ignoring Cells {} from peer {}: no such request", msg.requestId, peerId)
        case Some(request) =>
          // lazy: the mask is the peer's, of any length, and is read only once `subset` has found it well-formed
          lazy val indices = BlobCells.indices(msg.mask)
          def expectedCells(hash: ByteString): Int = request.blobs(hash) * indices.size
          val framing: Option[String] =
            if !BlobCells.subset(msg.mask, of = BlobCells.maskOf(request.cells)) then
              Some("the cell mask has cells not asked for")
            else if msg.hashes.size != msg.cells.size then Some("hashes and cells differ in number")
            else if msg.hashes.distinct.size != msg.hashes.size then Some("a hash is repeated")
            else
              msg.hashes.iterator
                .zip(msg.cells.iterator)
                .collectFirst {
                  case (h, _) if !request.blobs.contains(h) => s"cells of ${h.toHex}, which was not asked for"
                  case (h, cells) if cells.size != expectedCells(h) =>
                    s"${cells.size} cells of ${h.toHex}, want ${expectedCells(h)}"
                  case (h, cells) if cells.exists(_.length != BlobCells.CellSize) =>
                    s"a cell of ${h.toHex} is not ${BlobCells.CellSize} bytes"
                }
          framing match
            // what it was asked for is asked of the other providers
            case Some(reason) => dropPeerOverCells(peerId, reason)
            case None =>
              val received = msg.hashes.iterator
                .zip(msg.cells.iterator)
                .map((h, cells) => h -> BlobCells.byIndex(cells, indices, request.blobs(h)))
                .toMap
              val replied = cellFetches.replied(peerId, msg.requestId, received)
              val completed = replied.completed.filterNot((_, f) => ofSeveral(f))
              // from here on it is held by the queue of those to verify, or not at all
              cellFetches = completed.foldLeft(replied)((planner, done) => planner.stop(done._1))
              val forms = Map.newBuilder[ByteString, ByteString]
              val delivered = Vector.newBuilder[SignedTransactionWithSender]
              var violation: Option[String] = None
              val remaining = completed.iterator
              while remaining.hasNext && violation.isEmpty do
                val (hash, fetch) = remaining.next()
                val full = BlobCells
                  .blobsFromAnyCells(fetch.cells.transform((_, cell) => cell.ofBlobs), fetch.blobs)
                  .left
                  .map(_.toString)
                  .flatMap(BlobCells.withBlobs(fetch.body.form, _))
                full match
                  case Right(form) =>
                    forms += (hash -> form)
                    delivered += fetch.body.stx
                  case Left(error) => violation = Some(s"tx ${hash.toHex}: $error")
              val fullForms = forms.result()
              val head = headTimestamp()
              val checked =
                if violation.isEmpty then checkSidecars(delivered.result(), fullForms, head, false)
                else SidecarsChecked(Nil, Nil, Nil, violation)
              // pooled meanwhile with these very bytes
              if checked.kept.nonEmpty then
                admit(checked.kept.toSet, fullForms)
                setPooledTxsKnown(checked.kept, peerId)
                cellFetches = cellFetches.forget(checked.kept.map(_.tx.hash.value))
              putBack(verifySidecars(checked.toVerify, peerId, head, fromCells = true))
              verifyParts(head)
              checked.violation match
                case Some(reason) =>
                  dropPeerOverCells(peerId, reason)
                  val taken = (checked.kept ++ checked.toVerify.map(_.stx)).map(_.tx.hash.value).toSet
                  retryFromOtherProviders(completed.map(_._1).filterNot(taken), peerId, "cells refused")
                // a reply cut short is asked for the rest from the same peer
                case None => fetchCells()

    // scalastyle:off method.length
    val receive: Behavior[Command] = Behaviors
      .receiveMessage[Command] {
        case WrappedPeerEvent(PeerEvent.PeerHandshakeSuccessful(peer, handshakeResult)) =>
          connectedPeers += (peer.id -> peer)
          refreshExemptPeers()
          handshakeResult match
            case pi: PeerInfo =>
              connectedPeerCapabilities += (peer.id -> pi.remoteStatus.capability)
              peerClients += (peer.id -> pi.remoteStatus.remoteClientId)
            case _ => // non-ETH handshake result — leave unset, falls back to the ETH68 wire shape
          refresh()
          context.self ! NotifyPeers(toldOnHandshake(), Seq(peer))
          Behaviors.same

        case WrappedPeerEvent(PeerEvent.MaintainedPeersChanged(nodeIds)) =>
          maintainedNodeIds = nodeIds
          refreshExemptPeers()
          Behaviors.same

        case WrappedPeerEvent(PeerEvent.TrustedPeersChanged(nodeIds)) =>
          trustedNodeIds = nodeIds
          refreshExemptPeers()
          Behaviors.same

        case WrappedPeerEvent(PeerEvent.PeerDisconnected(peerId)) =>
          connectedPeers -= peerId
          refreshExemptPeers()
          flood.control.remove(peerId)
          connectedPeerCapabilities -= peerId
          peerClients -= peerId
          droppedPeers -= peerId
          awaitingRoom -= peerId
          fetchWhenGossipResumes -= peerId
          cellFetches = cellFetches.gone(peerId)
          fetchCells()
          // Its outstanding requests will never be answered: ask the peers that also announced those txs.
          val next = pendingAnnouncements.removePeer(peerId)
          noteUndelivered()
          fetchFrom(next, "requester disconnected")
          // Its frame transactions waiting for verification go (B-871); those under verification are decided as usual.
          // Its debt stays: it is the node's (by node id), not the connection's.
          val purged = frameQueue.removePeer(peerId)
          if purged > 0 then
            context.log.debug(
              "Dropped {} frame transaction(s) of disconnected peer {} awaiting verification",
              purged,
              peerId
            )
          Behaviors.same

        case BlobCustody(columns) =>
          val now = scala.collection.immutable.BitSet.fromSpecific(BlobCells.indices(columns))
          if now != custody then
            context.log.info("The consensus client keeps {} of {} blob cells", now.size, BlobCells.CellsPerBlob)
            custody = now
            askForMore()
          Behaviors.same

        case BuildsBlocks =>
          if !buildsBlocks then
            buildsBlocks = true
            if blobFullFetchPercent < 100 then
              context.log.info("This node builds blocks: every blob transaction is fetched whole from now on")
            cellFetches = cellFetches.withoutSamples
            askForMore()
          Behaviors.same

        case FetchTimeoutTick =>
          // Counted from the tracker's own tally, not from the requests it hands back: a hash with nobody left to ask
          // timed out too, and is in no request.
          val unansweredBefore = pendingAnnouncements.unansweredRequests
          val timedOut = pendingAnnouncements.timedOut()
          metrics.fetchTimedOut((pendingAnnouncements.unansweredRequests - unansweredBefore).toInt)
          noteUndelivered()
          fetchFrom(timedOut, "request timed out")
          expireHeldFrames()
          giveUpOverdueFrameJobs()
          fetchCells()
          cellDisputes = cellDisputes.expired(clock())
          askForMore()
          askPartHolders()
          resumeSidecars()
          if fetchWhenGossipResumes.nonEmpty && txGossipGate.acceptTxs then
            fetchFrom(fetchWhenGossipResumes, "tx gossip resumed")
            fetchWhenGossipResumes = Set.empty
          if restoreDue && canRestore() then
            restoreDue = false
            restoreNext()
          Behaviors.same

        case BlobsStored(result) =>
          result match
            // cleared meanwhile, or asked for by this pool before it was restarted
            case _ if !restoring || blobStore.exists(_.loadStarted) => ()
            case scala.util.Success(stored) if stored.isEmpty       => restoring = false
            case scala.util.Success(stored) =>
              context.log.info(
                "{} blob transactions of the last run are on disk: pooled once this node follows the chain",
                stored.size
              )
              storedOrigins = stored.iterator.map(s => s.hash -> (s.local, s.arrival)).toMap
              // those submitted before this answer came
              stored.iterator.flatMap(s => Option(pendingTransactions.getIfPresent(s.hash))).toVector.foreach { p =>
                putPooled(p)
                val hash = p.stx.tx.hash.value
                for
                  now <- Option(pendingTransactions.getIfPresent(hash))
                  form <- fullForm(hash)
                do persist(now, form)
              }
              restoreFrom = stored
              restoreDue = true
            case scala.util.Failure(e) => restoreFailed(e)
          Behaviors.same

        case BlobsSorted(result) =>
          result match
            case _ if !restoring => ()
            case scala.util.Success((batches, refused)) =>
              val pool = pendingTransactions.asMap()
              refused.filterNot(pool.containsKey).foreach(hash => blobStore.foreach(_.delete(hash)))
              storedOrigins = storedOrigins -- refused
              restoreQueue = Some(batches)
              restoreNext()
            case scala.util.Failure(e) => restoreFailed(e)
          Behaviors.same

        case BlobsRead(batch, result) =>
          if restoring then
            // whether the same batch is due again, or why it is given up
            val (again, givenUp) = result match
              case scala.util.Failure(e)                                  => (false, Some(e.toString))
              case scala.util.Success(_) if !canRestore()                 => (true, None)
              case scala.util.Success(read) if restore(batch, read.toMap) => (false, None)
              case _ if restoreTries < MaxRestoreTries =>
                restoreTries += 1
                (true, None)
              case _ => (false, Some("the head's state could not be read for them"))
            givenUp.foreach { why =>
              context.log.warn(
                "{} blob transactions of the last run stay on disk until the next start: {}",
                batch.size,
                why
              )
            }
            if again then restoreDue = true
            else
              restoreTries = 0
              restoreQueue = restoreQueue.map(_.drop(1))
              restoreNext()
          Behaviors.same

        case AnnounceTransactions(signedTransactions, peerId) =>
          signedTransactions.foreach(tx => setTxKnown(tx, peerId))
          notifyPeersOfTransactions(signedTransactions, connectedPeers.values.toSeq)
          Behaviors.same

        case AddTransactions(signedTransactions) =>
          admit(signedTransactions, Map.empty)
          Behaviors.same

        case AddSampledTransaction(stx, held) =>
          val _ = admit(Set(stx), Map.empty, sampled = Map(stx.tx.hash.value -> held))
          Behaviors.same

        case AddOrOverrideTransaction(newStx, blobRawBytesOpt) =>
          // Only validated transactions are added this way, it is safe to call get
          val newStxSender = SignedTransaction
            .getSender(newStx)
            .getOrElse(
              throw new IllegalStateException("Unable to get sender from validated transaction")
            )
          addOrOverride(newStx, newStxSender, blobRawBytesOpt)
          Behaviors.same

        case msg @ SubmitLocalTransaction(stx, _, _, _, _, replyTo, _)
            if stx.tx.isInstanceOf[FrameTransaction] && !frameGateOpen =>
          // not decided against tallies the head's revalidation has not rebuilt (B-858 review W1). While a batch runs
          // it is held and decided once the pool is reconciled, as go-ethereum's `add` waits on `resetDone` (review
          // K3); up to MaxHeldLocalSubmissions, for at most `heldLocalWait` (both FUKUII POLICY). A pool left
          // unreconciled by a failed batch, or with no head read, refuses at once, retryably, as `errUnreconciled`
          if !unreconciled && !headUnread && heldLocals.size < MaxHeldLocalSubmissions then
            heldLocals = heldLocals :+ HeldLocal(msg, clock() + heldLocalWait.toMillis)
          else
            val why = TxAdmission.Rejection.FrameRetry(
              if unreconciled || headUnread then "the pool could not revalidate its frame transactions at the head"
              else "the pool is revalidating its frame transactions at a new head"
            )
            metrics.rejected(why)
            replyTo ! Left(why)
          Behaviors.same

        case msg: SubmitLocalTransaction =>
          submitLocal(msg)
          Behaviors.same

        case FrameBuildUnpaid(hash, parent) =>
          Option(pendingTransactions.getIfPresent(hash)).map(_.stx).foreach { stx =>
            if stx.tx.tx.isInstanceOf[FrameTransaction] then
              val parents = unpaidBuilds.getOrElse(hash, Set.empty) + parent
              if parents.size >= txPoolConfig.frameUnpaidBuilds then
                evictFrames(Seq(stx -> TxAdmission.Rejection.FrameUnpaidBuilds(parents.size)), "after unpaid builds")
              else unpaidBuilds = unpaidBuilds.updated(hash, parents)
          }
          Behaviors.same

        case FrameBuildPaid(hashes) =>
          unpaidBuilds = unpaidBuilds -- hashes
          Behaviors.same

        case NotifyPeers(signedTransactions, peers) =>
          refresh()
          context.log.debug(
            "Notifying peers {} about transactions {}",
            peers.map(_.nodeId.map(_.toHex)),
            signedTransactions.map(_.tx.hash.toHex)
          )
          val pendingTxMap = pendingTransactions.asMap()
          val stillPending = signedTransactions
            .filter(stx => pendingTxMap.containsKey(stx.tx.hash))
            .map(_.tx)

          notifyPeersOfTransactions(stillPending, peers)
          Behaviors.same

        // ETH67-71 NewPooledTransactionHashes (3-field) — request unknown tx hashes via GetPooledTransactions
        case WrappedPeerEvent(
              com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
                .MessageFromPeer(msg: ETHPackets.NewPooledTransactionHashes, peerId)
            ) =>
          if acceptPeerTxs() && flood.allowed(peerId, "announcements") then
            requestUnknownAnnouncedHashes(msg.hashes, msg.types, msg.sizes, peerId)
          Behaviors.same

        // ETH72 NewPooledTransactionHashes72 (4-field, adds a custody Mask — EIP-8070) — same wire code as
        // the 3-field form above but a DIFFERENT, non-subtype case class (see its doc comment in
        // ETHPackets.scala), so it needs its own case: a peer that negotiated ETH72 sends this shape, never
        // the 3-field one, and without this arm the message matched no case here at all — silently dropped,
        // so fukuii never issued GetPooledTransactions for an ETH72 peer's announcement. That is what hive's
        // TestNewPooledTxs and TestBlobViolations were observing as a read timeout waiting for
        // GetPooledTransactions ("reading pooled tx request failed: i/o timeout"), not a decode failure —
        // ETH72MessageDecoder already decoded the message correctly; nothing downstream ever acted on it.
        case WrappedPeerEvent(
              com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
                .MessageFromPeer(msg: ETHPackets.NewPooledTransactionHashes72, peerId)
            ) =>
          if !BlobCells.wellFormed(msg.mask) then
            // go-ethereum decodes the mask into a [16]byte: any other width fails the decode and drops the peer.
            context.log.info(
              "NewPooledTransactionHashes from peer {} ({}) has a {}-byte cell mask, want {} — disconnecting",
              peerId,
              clientOf(peerId),
              msg.mask.length,
              BlobCells.MaskBytes
            )
            dropPeer(peerId, over = Some(BlobMetrics.Over.Cells))
          else if acceptPeerTxs() && flood.allowed(peerId, "announcements") then
            // This node fetches every blob tx in full (a provider, EIP-8070). One that has all the data cells is asked for
            // it now; one that has some of its cells is one of several to ask, later. The rest of the message is
            // unaffected.
            val cells = scala.collection.immutable.BitSet.fromSpecific(BlobCells.indices(msg.mask))
            val provider = BlobFetchPlanner.Data.subsetOf(cells)
            val (hashes, types, sizes) = (msg.hashes.toIndexedSeq, msg.types.toIndexedSeq, msg.sizes.toIndexedSeq)
            val (blobTxs, others) =
              hashes.indices.partition(i => types(i) == com.chipprbots.ethereum.domain.Transaction.Type03)
            if provider then
              blobTxs.foreach(i => cellFetches = cellFetches.announced(peerId, hashes(i), sizes(i), cells))
            else onPartAnnounced(blobTxs.map(i => hashes(i) -> sizes(i)), cells, peerId)
            val keep = if provider then hashes.indices else others
            requestUnknownAnnouncedHashes(keep.map(hashes), keep.map(types), keep.map(sizes), peerId)
            // one more that has every cell may be what a sample waits for
            if provider && blobTxs.exists(i => cellFetches.fetches.get(hashes(i)).exists(_.sample.isDefined)) then
              fetchCells()
          Behaviors.same

        // ETH66+ PooledTransactions response — add received txs to pool
        case WrappedPeerEvent(
              com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
                .MessageFromPeer(msg: ETHPackets.PooledTransactions, peerId)
            ) if acceptPeerTxs() =>
          noteBlobsReceived(msg, peerId)
          // Validate received txs against their announcements (type/size mismatch = blob violation)
          import com.chipprbots.ethereum.domain.*
          // Read by each tx's position below. `originalSizes` is a decoded list of a length the peer chooses, and indexing
          // a linear Seq is O(i) per read, so index one indexed copy (no copy when it already is one) (#1675).
          val deliveredSizes: IndexedSeq[Int] = msg.originalSizes.toIndexedSeq
          // and whether the tx is a blob tx
          val announcementViolation: Option[(String, Boolean)] = msg.txs.zipWithIndex.iterator
            .flatMap { case (stx, idx) =>
              pendingAnnouncements.get(stx.hash.value, peerId).flatMap {
                case PendingAnnouncements.Announcement(announcedType, announcedSize, _) =>
                  val actualType: Byte = stx.tx match
                    case _: LegacyTransaction         => 0.toByte
                    case _: TransactionWithAccessList => Transaction.Type01
                    case _: TransactionWithDynamicFee => Transaction.Type02
                    case _: BlobTransaction           => Transaction.Type03
                    case _: SetCodeTransaction        => Transaction.Type04
                    case _: FrameTransaction          => FrameTransaction.Type
                  val typeMismatch = actualType != announcedType
                  // Wire size from the PooledTransactions decode, against the announcement with go-ethereum's slack: it
                  // drops a peer only when the two are more than 8 bytes apart (eth/fetcher/tx_fetcher.go), because the
                  // size it announces is not always the exact wire length. For a blob tx its Transaction.Size() prices the
                  // outer list header as if it wrapped the sidecar alone, one byte short when the sidecar is tiny — a blob
                  // tx sent without blobs. Dropping on any difference disconnected go-ethereum peers over that byte.
                  val deliveredSize = deliveredSizes.lift(idx).map(BigInt(_))
                  val sizeMismatch = deliveredSize.exists(size => (size - announcedSize).abs > AnnouncedSizeSlackBytes)
                  Option.when(typeMismatch || sizeMismatch)(
                    s"tx ${stx.hash.toHex} announced as type $announcedType, $announcedSize bytes; " +
                      s"delivered as type $actualType, ${deliveredSize.getOrElse("?")} bytes" -> isBlobTx(stx)
                  )
              }
            }
            .nextOption()
          announcementViolation match
            case Some((violation, ofBlobTx)) =>
              context.log.info(
                "PooledTransactions from peer {} ({}) contradicts its announcement — disconnecting: {}",
                peerId,
                clientOf(peerId),
                violation
              )
              // Nothing it sent is taken, so the txs are still wanted: its other announcers are asked.
              dropPeer(peerId, over = Option.when(ofBlobTx)(BlobMetrics.Over.Sidecar))
            case None =>
              // Sidecars travel with the txs and are kept only for those admitted (see `blobHoldings`).
              val head = headTimestamp()
              val statelessValid = SignedTransactionWithSender.getSignedTransactions(msg.txs, head)
              countStatelessFrameRefusals(msg.txs, statelessValid, head)
              floodStatelessDrops(msg.txs, statelessValid, peerId, head)
              // An eth/72 peer delivers a blob tx without its blobs (EIP-8070): its cells are fetched next.
              val blobless = connectedPeerCapabilities.get(peerId).contains(Capability.ETH72)
              val (SidecarsChecked(validTxs, _, needCells, violation), noRoom) = judgingDelivery {
                val checked = checkSidecars(statelessValid, msg.blobTxRawBytes, head, blobless)
                // the sidecar refusals: not kept, nor waiting for cells or for its proofs (a blob tx whose peer is
                // disconnected for it is noted not counted)
                val settled = (checked.kept.iterator ++ checked.toVerify.iterator.map(_.stx) ++
                  checked.needCells.iterator.map(_.stx)).map(_.tx.hash.value).toSet
                reportRefused(peerId, statelessValid.iterator.map(_.tx.hash.value).filterNot(settled))
                // before the reply is settled below, which forgets who else announced its txs
                checked.needCells.foreach { t =>
                  val hash = t.stx.tx.hash.value
                  pendingAnnouncements.announcersOf(hash).foreach(a => noteWhole(hash, a.size, a.peerId))
                }
                (checked, verifySidecars(checked.toVerify, peerId, head, fromCells = false))
              }
              // Frame transactions have their claims verified off this actor (B-871); those withheld for debt, or not
              // queued, count as not delivered.
              val (frames, others) = validTxs.partition(_.tx.tx.isInstanceOf[FrameTransaction])
              val undelivered = judgingDelivery(takeFramesFromPeer(frames, peerId))
              // Its one request is answered: what it left out it does not have, and it may be asked for more (B-028).
              val next = pendingAnnouncements.delivered(
                peerId,
                msg.requestId,
                msg.txs.iterator.map(_.hash.value).filterNot(undelivered.contains).toSeq
              )
              putBack(noRoom)
              if others.nonEmpty then
                judgingDelivery {
                  val admitted = admit(others.toSet, msg.blobTxRawBytes)
                  reportRefused(peerId, others.iterator.map(_.tx.hash.value).filterNot(admitted.map(_.tx.hash.value)))
                }
                setPooledTxsKnown(others, peerId)
              if violation.isEmpty && needCells.nonEmpty then
                // Only a tx the node would take on its own account and nonce is worth its cells.
                val (more, fresh) = needCells.partition(t => wantsMore(t.stx.tx.hash.value))
                val checked = validateAgainstState(fresh.map(_.stx).toSet)
                noteFunds(checked.txs, checked.accounts)
                requestCells(
                  more ++ fresh.iterator
                    .filter(t => checked.txs.contains(t.stx))
                    .take(
                      math.max(0, cellFetches.limits.fetches - cellFetches.fetches.size)
                    ) // each is weighed against the whole pool
                    .filter(t =>
                      blobRoomFor(t.stx, t.form.length + blobCount(t.stx) * BlobGasUtils.GAS_PER_BLOB.toLong).isDefined
                    )
                    .toSeq,
                  peerId
                )
              violation.foreach(dropPeerOverSidecar(peerId, _))
              noteUndelivered()
              // last: the cells just asked for have the first claim on the room there is
              fetchFrom(next, "request answered")
          Behaviors.same

        // A reply while the node is not taking peer txs: nothing in it is taken, but it answers the peer's one request in
        // flight, which must not keep the peer busy for good (B-028). What it was asked for is given up; the peers that
        // could be asked next are asked once gossip is back, never while it is off.
        case WrappedPeerEvent(
              com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
                .MessageFromPeer(msg: ETHPackets.PooledTransactions, peerId)
            ) =>
          noteBlobsReceived(msg, peerId)
          fetchWhenGossipResumes ++= pendingAnnouncements.delivered(peerId, msg.requestId, Nil)
          // not for want of an answer
          val _ = pendingAnnouncements.takeUndelivered()
          Behaviors.same

        // ETH72 Cells (EIP-8070): the answer to a GetCells of ours.
        case WrappedPeerEvent(
              com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
                .MessageFromPeer(msg: ETHPackets.Cells, peerId)
            ) =>
          noteCellsReceived(msg, peerId)
          if acceptPeerTxs() then onCells(msg, peerId)
          else
            // The reply to a request sent before the node stopped taking peer txs: what it asked for is given up.
            cellFetches.request(peerId, msg.requestId).foreach { request =>
              cellFetches = request.blobs.keysIterator
                .filter(hash => cellFetches.fetches.get(hash).exists(_.awaits((peerId, msg.requestId))))
                .foldLeft(cellFetches)(_.stop(_))
                .replied(peerId, msg.requestId, Map.empty)
            }
          Behaviors.same

        // A peer's GetPooledTransactions, forwarded by BlockchainHostActor.
        case ServePooledTransactions(requestId, hashes, peerId) =>
          refresh()
          val eth72 = connectedPeerCapabilities.get(peerId).contains(Capability.ETH72)
          val pool = pendingTransactions.asMap()
          // A frame transaction (EIP-8141, spec 033 T007 P4) is served as the pool holds it, its plain payload: pooled, no
          // blob versioned hashes, type 6 active at the head. A refused or evicted one is not pooled and is left out.
          lazy val framesActive = frameGossipActive()
          val pooled = hashes.distinct
            .flatMap(h => Option(pool.get(h)).map(h -> _.stx.tx))
            .filter { case (h, stx) =>
              stx.tx match
                case ft: FrameTransaction => framesActive && frameServable(ft, h)
                case _                    => true
            }
          // A blob tx is served in its network form, sidecar and all; to an eth/72 peer without the blobs. One whose
          // form cannot be stripped is left out rather than served in a shape the peer would drop us for.
          val served = pooled.flatMap { case (hash, stx) =>
            blobHoldings.get(hash) match
              case Some(BlobHolding.Full(form)) if eth72 =>
                BlobCells.stripBlobs(form).toOption.map(f => (stx, Some(hash -> f)))
              case Some(BlobHolding.Full(form)) => Some((stx, Some(hash -> form)))
              // without its blobs it is nothing to a peer that asks for no cells
              case Some(held: BlobHolding.Sampled) => Option.when(eth72)((stx, Some(hash -> held.body)))
              case None                            => Some((stx, None))
          }
          networkPeerManager ! NetworkPeerManagerActor.SendMessageCmd(
            ETHPackets.PooledTransactions(requestId, served.map(_._1), blobTxRawBytes = served.flatMap(_._2).toMap),
            peerId
          )
          Behaviors.same

        case GetBlobSidecarsReq(hashes, replyTo) =>
          // what answers a peer's GetCells: a blob transaction's sidecar only, never a frame transaction's
          // ([[frameServable]], B-901)
          val held = hashes.iterator.flatMap(h => blobHoldings.get(h).map(h -> _)).toMap
          replyTo ! BlobSidecarsResponse(
            held.collect { case (h, BlobHolding.Full(form)) if !isFrameForm(form) => h -> form },
            held.collect { case (h, sampled: BlobHolding.Sampled) => h -> sampled }
          )
          Behaviors.same

        // The pool's size without a copy of it (B-196): what a once-a-second watcher needs.
        case GetPoolSizeReq(replyTo) =>
          // Cache maintenance only, no scan for aged peer txs: a peer tx past its age counts until the next message
          // that reads the pool's contents ages it out.
          pendingTransactions.cleanUp()
          val pool = pendingTransactions.asMap()
          replyTo ! PoolSize(
            pool.size,
            blobHoldings.keysIterator.count(hash => Option(pool.get(hash)).exists(p => isBlobTx(p.stx.tx))),
            txPoolConfig.txPoolSize
          )
          Behaviors.same

        case GetFrameBookkeepingReq(replyTo) =>
          // cache maintenance first, so that the removal listener has run for every transaction that left
          pendingTransactions.cleanUp()
          replyTo ! FrameBookkeeping(
            frameDependencies.keySet,
            frameSignerUses.keySet,
            runningBatch.isDefined || waitingHead.isDefined,
            unreconciled,
            heldVerdicts.size,
            nodeFaultFrames.size,
            frameQueue.inFlight
          )
          Behaviors.same

        case GetPendingTransactionsReq(replyTo) =>
          refresh()
          replyTo ! PendingTransactionsResponse(
            pendingTransactions.asMap().asScala.values.toSeq,
            blobHoldings.collect { case (hash, BlobHolding.Full(form)) => hash -> form },
            blobHoldings.iterator.collect { case (hash, _: BlobHolding.Sampled) => hash }.toSet,
            ranking.size
          )
          Behaviors.same

        case RemoveTransactions(signedTransactions) =>
          val pool = pendingTransactions.asMap()
          // read before the removal; their senders' gates are set again from what is left of them (B-895)
          gatesToSettle ++= signedTransactions.iterator
            .flatMap(tx => Option(pool.get(tx.hash.value)))
            .map(_.stx.senderAddress)
          remove(signedTransactions)
          settlePendingNonces()
          Behaviors.same

        case HeadReset(included, reinject) =>
          val removed = included.flatten
          if reinject.nonEmpty then refusedTxs.clear() // a reorganisation can undo a used nonce
          if reinject.nonEmpty then roomless.clear()
          // A blob transaction comes back only with its sidecar; the admission below refuses a frame transaction that
          // carries blobs. Read before the sidecars of this reset's blocks are kept, which can push it out for room, and
          // before those of a block now final go: the same reset can finalize the height its block was at
          val sidecars = keptSidecars(reinject)
          // before [[refresh]], which can age out a transaction these blocks hold
          keepIncludedBlobs(removed)
          refresh()
          val pool = pendingTransactions.asMap()
          // read before the removal, which empties what they are read from
          val removedSenders: Set[Address] =
            removed.iterator.flatMap(tx => Option(pool.get(tx.hash.value))).map(_.stx.senderAddress).toSet
          // local txs mined: remembered, so that a reorganisation that moves their block off takes them back as local
          rememberMinedLocal(removed.flatMap(tx => Option(pool.get(tx.hash.value))))
          remove(removed)
          settleSenders(removed.iterator.flatMap(SignedTransaction.getSender(_)).toSet)
          reinject
            .filter(tx => isBlobTx(tx) && !sidecars.contains(tx.hash.value) && minedLocal.contains(tx.hash.value))
            .foreach { tx =>
              context.log.warn(
                "Local blob transaction {} was moved off the chain and does not return to the pool: {}",
                tx.hash.toHex,
                if includedBlobs.get(tx.hash.value).isEmpty then "its sidecar is no longer held"
                else "the new head does not take its sidecar's version"
              )
            }
          val reinjected = SignedTransactionWithSender.getSignedTransactions(
            reinject.filter(tx => !isBlobTx(tx) || sidecars.contains(tx.hash.value)),
            headTimestamp()
          )
          val senders = removedSenders ++ reinjected.map(_.senderAddress)
          // The gate is the high-water mark of every nonce the pool ever took, which a tx moved back off the chain is
          // below: lifted for these senders, so that the state check alone (nonce not below the account's at the new
          // head) decides on their reinjected txs, as go-ethereum's reset decides on them against its new noncer
          pendingNonces = pendingNonces -- senders
          val replaced = replacing(reinjected)
          // Admitted ungated, whether or not a revalidation batch is out (B-858 review): a transaction moved back off the
          // chain is checked against the new head here, and the waiting batch's snapshot, which includes it, corrects
          // the tallies. One refused with `FrameRetry` (its prefix not simulated for want of state) is not retried: it
          // came back from a block, and is not remembered, so a peer or the sender can deliver it again.
          val admitted =
            admit(replaced.toAdmit, sidecars, minedLocal.contains, fromPeer = false, replaces = replaced.replaces)
          admitted.foreach(tx => includedBlobs.drop(tx.tx.hash.value)) // the pool holds it now
          reinjected
            .filter(t => minedLocal.contains(t.tx.hash.value) && !pool.containsKey(t.tx.hash.value))
            .foreach { t =>
              context.log.warn(
                "Local transaction {} was moved off the chain and does not return to the pool: refused at the new head",
                t.tx.hash.toHex
              )
            }
          minedLocal = minedLocal -- reinjected.map(_.tx.hash.value)
          // EIP-7851: the pending txs of a sender the new head has made ECDSA-disabled leave the pool
          evictEcdsaDisabledSenders()
          // EIP-8141: the pending frame transactions the new head makes invalid leave the pool
          revalidateFrameTxs()
          // and set again from what the pool now holds of them: the next nonce after the highest
          senders.foreach { sender =>
            senderIndex.highestNonce(sender).foreach { nonce =>
              pendingNonces = pendingNonces.updated(sender, pendingNonces.getOrElse(sender, BigInt(0)).max(nonce + 1))
            }
          }
          context.log.debug(
            "Head reset: {} txs of {} blocks removed, {} of {} reinjected",
            removed.size,
            included.size,
            admitted.size,
            reinject.size
          )
          // a tx the reset could not take back is said: a nonce the new chain spent, a pooled tx at its nonce, or the new
          // head's state not read (the pool then takes back no tx of a sender whose gate the reset lifted)
          if admitted.size < reinject.size then
            context.log.info(
              "Head reset: {} of {} txs moved off the chain not taken back into the pool",
              reinject.size - admitted.size,
              reinject.size
            )
          Behaviors.same

        // From SignedTransactionsFilterActor, which drops peer Transactions messages itself while the node is not synced.
        case ProperSignedTransactions(transactions, peerId) =>
          // Frame transactions have their claims verified off this actor (B-871). Nothing was requested, so one withheld
          // settles no request: it is dropped unverified.
          val (frames, others) = transactions.partition(_.tx.tx.isInstanceOf[FrameTransaction])
          judgingDelivery {
            takeFramesFromPeer(frames.toSeq, peerId)
            val admitted = admit(others, Map.empty)
            // flood control: what the delivery carried and the pool did not take, a tx it already held included
            reportRefused(peerId, others.iterator.map(_.tx.hash.value).filterNot(admitted.map(_.tx.hash.value)))
          }
          setPooledTxsKnown(others, peerId)
          Behaviors.same

        case GetFrameDebtReq(peer, replyTo) =>
          replyTo ! (frameDebt.owedBy(debtorOf(peer)) -> frameDebt.owedByNode)
          Behaviors.same

        case FrameRevalidated(token, id, result) =>
          onFrameRevalidated(token, id, result)
          Behaviors.same

        case FrameClaimsEvaluated(job, result, ticket) =>
          if frameQueue.finish(job, ticket) then
            wedgedGiveUps = 0 // a verdict back on time: the evaluator runs (B-908)
            // held while the pool is not reconciled with its head (B-858 review W1): decided once it is. No job is
            // dispatched meanwhile, so at most `parallelism` are held
            if frameGateOpen then onFrameClaimsEvaluated(job, result)
            else heldVerdicts = heldVerdicts :+ (job -> result)
            dispatchFrameEvaluations()
          else
            // given up by the watchdog (B-892): its slot was released then, and a result this late decides nothing
            context.log.warn(
              "Frame transaction {} from peer {}: its evaluation came back after it was given up; ignored ({})",
              job.hash.toHex,
              job.peer,
              result.fold(_.toString, _ => "a verdict")
            )
          Behaviors.same

        case SidecarVerified(job, result) =>
          onSidecarVerified(job, result)
          Behaviors.same

        case ClearPendingTransactions =>
          context.log.debug("Dropping all cached transactions")
          pendingTransactions.invalidateAll()
          pendingNonces = Map.empty
          gatesToSettle = Set.empty
          minedLocal = VectorMap.empty
          knownTransactions.clear()
          refusedFrames.clear()
          refusedTxs.clear()
          roomless.clear()
          senderFunds = VectorMap.empty
          pendingAnnouncements.clear()
          cellFetches = cellFetches.clear
          cellDisputes = CellDisputes.empty
          awaitingParts = Map.empty
          blobHoldings = VectorMap.empty
          includedBlobs.clear()
          blobIndex.clear()
          blobStore.foreach(_.clear())
          restoring = false
          restoreDue = false
          restoreQueue = None
          restoreFrom = Vector.empty
          storedOrigins = Map.empty
          blobSidecarBytes = 0L
          noteBlobsHeld()
          // frame transactions waiting for verification go; those running come back and are decided as usual. A peer's
          // validation debt is about the peer, not the pool, and stays.
          frameQueue.clearWaiting()
          sidecarQueue.clear()
          // and those parked for a revalidation (review K2), and the node-fault memory (review K4)
          parkedFrames.clear()
          parkedBy.clear()
          parkedBytes = 0L
          clearNodeFaults()
          frameUndecided = Map.empty
          Behaviors.same

        // Any other PeerEvent (e.g. a MessageFromPeer whose payload isn't a tx-pool message we
        // subscribed for) is ignored — keeps the total match exhaustive without a MatchError.
        case WrappedPeerEvent(_) =>
          Behaviors.same
      }
      .receiveSignal { case (_, PostStop | PreRestart) =>
        // the local submissions held for a revalidation are answered, retryably, rather than left to the caller's
        // ask timeout (B-858 S3)
        heldLocals.foreach { h =>
          h.msg.replyTo ! Left(TxAdmission.Rejection.FrameRetry("the transaction pool stopped"))
        }
        heldLocals = Vector.empty
        // LEFT (B-858 S3 review): the held verdicts and the parked deliveries go with the actor, silently. Nothing
        // waits on them (a peer's delivery has no reply), nothing was charged or remembered for them, and a peer that
        // announces them again to the next incarnation is fetched from as any
        // the frame evaluator's threads, if the pool made them (B-871); a verdict still running is not waited for. On a
        // restart (the pool is supervised) the new incarnation makes its own at its first peer frame transaction.
        ownFrameExecutor.foreach(_.shutdownNow())
        // and the revalidation's (B-858 S5); a batch still running is not waited for, and its result goes nowhere
        ownRevalidationExecutor.foreach(_.shutdownNow())
        ownSidecarExecutor.foreach(_.shutdownNow())
        // the next incarnation of the pool starts empty, and so does what the Engine API reads of it
        blobIndex.clear()
        BlobMetrics.Held.values.foreach(blobMetrics.holds(_, 0, 0L))
        Behaviors.same
      }
    // scalastyle:on method.length

    Behaviors.withTimers[Command] { timers =>
      // A request is moved on between fetchTimeout and 1.2 x fetchTimeout after it was sent.
      timers.startTimerWithFixedDelay(FetchTimeoutTick, (txPoolConfig.announcementFetchTimeout / 5).max(50.millis))
      receive
    }
  }
