package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.ReorgStateHandler
import com.chipprbots.ethereum.db.storage.pathstate.FinalizedBlock
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.ReorgRefusal
import com.chipprbots.ethereum.db.storage.pathstate.ReorgTooDeep
import com.chipprbots.ethereum.db.storage.pathstate.StateBusy
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.CanonicalMove
import com.chipprbots.ethereum.jsonrpc.NewBlockImported
import com.chipprbots.ethereum.ledger.AdoptedChainWeights
import com.chipprbots.ethereum.ledger.MovedBlocks
import com.chipprbots.ethereum.utils.Logger

/** Thread-safe manager for CL-driven fork choice (post-Merge Ethereum).
  *
  * When active, this replaces total-difficulty-based fork choice with CL-driven fork choice. The CL (Prysm, Lighthouse,
  * etc.) drives the canonical chain via forkchoiceUpdated calls.
  *
  * Also publishes [[ForkChoiceManager.BeaconHead]] events to a registered listener every time the CL pushes a new fork
  * choice — this is the wire used by [[com.chipprbots.ethereum.blockchain.sync.SyncController]] to drive SNAP-sync
  * pivot selection on post-merge chains. Closes #1207.
  */
class ForkChoiceManager(
    blockchainReader: BlockchainReader,
    blockchainWriter: BlockchainWriter,
    // What the canonical index move means for the state's reference counts: the blocks it drops are undone, the ones it
    // adopts are put back (idempotent). NoOp for callers with no reference-counted state; the node passes its
    // BlockchainImpl.
    reorgState: ReorgStateHandler = ReorgStateHandler.NoOp,
    // B-245: told of each block a fork choice makes canonical, after the move is committed, lowest first, with whether
    // it is the new head. The node passes the publish to the `eth_subscribe` block topic: logs for every block, newHeads
    // for the head only (go-ethereum's SetCanonical). The Engine API never reaches BlockImporter, which is the other
    // publisher. A notification only: it takes no part in the move.
    onNewCanonical: NewBlockImported => Unit = _ => ()
) extends Logger:

  // EXECUTED heads only. Written solely by the head-known branch of `applyForkChoiceState`, never by
  // `notifyBeaconHead`. Everything that treats the head as validated (isActive, safe/finalized reads, RPC) reads this.
  private val currentState: AtomicReference[Option[ForkChoiceState]] =
    new AtomicReference(None)

  // The headBlockHash of the most recent fork-choice request that reached this manager through EITHER entry point,
  // executed or not. Deliberately separate from `currentState`: see `getRequestedHeadBlockHash` for why the p2p fork
  // choice needs this and must not read `currentState`, and why `currentState` must not be widened to cover it.
  private val requestedHead: AtomicReference[Option[ByteString]] =
    new AtomicReference(None)

  // Listener that wants to know whenever the CL publishes a head, even when the head is unknown
  // (Left("SYNCING") branch) — that's exactly the trigger SNAP needs to begin / re-pivot. Set
  // by SyncController on post-merge chains; never set on ETC mainnet (terminalTotalDifficulty=None).
  private val listenerRef: AtomicReference[Option[TypedActorRef[ForkChoiceManager.BeaconHead]]] =
    new AtomicReference(None)

  def isActive: Boolean = currentState.get().isDefined

  def getState: Option[ForkChoiceState] = currentState.get()

  /** The head of the last fork choice we EXECUTED and applied. Stays on the old head while the CL points at a head we
    * have only stored by hash — see [[getRequestedHeadBlockHash]] for the value that follows the CL in that case.
    */
  def getHeadBlockHash: Option[ByteString] = currentState.get().map(_.headBlockHash)

  /** The `headBlockHash` the consensus layer most recently asked for, whether or not we have executed it — the input to
    * PoS fork choice on the p2p import path ([[DesignatedHead]]).
    *
    * WHY NOT [[getHeadBlockHash]]. That reads `currentState`, which only the head-known branch of
    * [[applyForkChoiceState]] writes. The one situation p2p fork choice exists for — the CL names a side-chain head
    * that arrived via `engine_newPayload`, was stored by hash only (ACCEPTED), and whose ancestors we still have to
    * fetch from a peer — is routed by `EngineApiService.forkchoiceUpdated` through [[notifyBeaconHead]], which by
    * design leaves `currentState` alone. So `getHeadBlockHash` still names the OLD canonical head exactly when a
    * competing branch arrives, the ancestry walk from it never meets the branch tip, and the branch is dropped as
    * `NoChainSwitch` unexecuted. Measured on hive `engine` 4854b7d20: 0 of 28 `Invalid Missing Ancestor Syncing ReOrg …
    * CanonicalReOrg=True` / `Withdrawals … Re-Org Sync` targets cleared while bound to `getHeadBlockHash`.
    *
    * WHY NOT WIDEN `currentState` INSTEAD. `currentState` is read as "validated": [[notifyBeaconHead]]'s scaladoc
    * records the consensus defect caused the last time an unexecuted head was treated as applied. This value carries no
    * such claim. [[DesignatedHead]] reads it, and so do import's follow rule, the state recovery and the status of a
    * payload that was not executed: a head that was answered without being followed must not stay here
    * ([[forgetRefused]]).
    *
    * WHY IT IS SAFE TO FOLLOW. It only ever lets the importer ATTEMPT a branch that leads to this head; every block is
    * still executed by `ConsensusImpl`, and an invalid one is reported through `InvalidChainReporter`. Heads already
    * known INVALID never reach this manager: `forkchoiceUpdated` answers INVALID before calling either entry point.
    */
  def getRequestedHeadBlockHash: Option[ByteString] = requestedHead.get()

  def getSafeBlockHash: Option[ByteString] = currentState.get().map(_.safeBlockHash)

  def getFinalizedBlockHash: Option[ByteString] = currentState.get().map(_.finalizedBlockHash)

  /** The number of the last block the consensus client named final: none before it has named one (the zero hash), or
    * when this node does not hold the block's header.
    */
  def finalizedBlockNumber: Option[BigInt] =
    getFinalizedBlockHash
      .filter(_ != ForkChoiceManager.ZeroHash)
      .flatMap(hash => blockchainReader.getBlockHeaderByHash(BlockHash(hash)))
      .map(_.number.value)

  /** Register a listener to receive [[ForkChoiceManager.BeaconHead]] messages. Replaces any previously-registered
    * listener. Only registered on post-merge chains (gated by `blockchainConfig.terminalTotalDifficulty.isDefined` in
    * SyncController).
    */
  def setListener(ref: TypedActorRef[ForkChoiceManager.BeaconHead]): Unit = listenerRef.set(Some(ref))

  /** Unregister the current listener (e.g. on shutdown / mode switch). */
  def clearListener(): Unit = listenerRef.set(None)

  /** Apply a new fork choice state from the CL via engine_forkchoiceUpdated.
    *
    * @param newState
    *   the fork choice state from CL
    * @return
    *   Right(()) when the head was followed; Left with a [[ForkChoiceManager.Refusal]] saying why it was not
    */
  def applyForkChoiceState(newState: ForkChoiceState): Either[ForkChoiceManager.Refusal, Unit] =
    applying.incrementAndGet()
    try
      // One at a time, as go-ethereum's `forkchoiceLock`: the head, and what is recorded of it here, are the same
      // fork choice's (B-1177). Taken before every lock of a move. A caller that takes the head's lock or the chain's
      // and applies a fork choice inside them takes this one first, through `exclusively` (B-1225): the other order
      // is two threads waiting for each other.
      oneAtATime.lock()
      try applyNow(newState)
      finally oneAtATime.unlock()
    finally applying.decrementAndGet(): Unit

  private val oneAtATime = new java.util.concurrent.locks.ReentrantLock()

  /** `body` with the fork choice's lock held, for a writer that takes the head's lock or the chain's and applies a fork
    * choice inside them (`testing_commitBlockV1`): every fork choice takes this lock first and those after it, so the
    * writer must too. Reentrant: [[applyForkChoiceState]] inside `body` takes it again. A fork choice that comes
    * meanwhile waits for `body`.
    */
  def exclusively[A](body: => A): A =
    oneAtATime.lock()
    try body
    finally oneAtATime.unlock()

  /** Whether the calling thread holds the fork choice's lock. */
  private[ethereum] def heldByThisThread: Boolean = oneAtATime.isHeldByCurrentThread

  /** Whether a fork choice waits for another to be made. */
  private[ethereum] def hasWaiting: Boolean = oneAtATime.hasQueuedThreads

  // the fork choices being applied now (B-1147)
  private val applying = new java.util.concurrent.atomic.AtomicInteger(0)

  /** Whether a fork choice is being applied: it may have moved the head and not recorded it as followed yet. Once this
    * is false, the head of every one applied before is [[getHeadBlockHash]]'s (B-1147).
    */
  def isApplying: Boolean = applying.get() > 0

  private def applyNow(newState: ForkChoiceState): Either[ForkChoiceManager.Refusal, Unit] =
    requestedHead.set(Some(newState.headBlockHash))
    val maybeHeader = blockchainReader.getBlockHeaderByHash(BlockHash(newState.headBlockHash))

    // Publish to the listener regardless of head-known status — SNAP needs the
    // unknown-head case as its trigger to start / re-pivot. The listener message
    // is fire-and-forget; the rest of this method's behavior is unchanged.
    // B-317: a known head on the unified layout is published once its move is decided, and not at all when it is
    // refused for the finalized block (-38002): an inconsistent fork choice is no pivot hint. That is the only branch
    // that refuses -38002; every other is published first, as before.
    val decidedFirst = maybeHeader.isDefined && blockchainWriter.holdsStateInPlace
    if !decidedFirst then publishBeaconHead(newState.headBlockHash, maybeHeader)

    if maybeHeader.isEmpty then
      log.info(s"Fork choice head ${newState.headBlockHash} not known yet (SYNCING)")
      Left(ForkChoiceManager.Refusal.Syncing)
    else if blockchainWriter.holdsStateInPlace then
      maybeHeader.fold[Either[ForkChoiceManager.Refusal, Unit]](Left(ForkChoiceManager.Refusal.Syncing)) { header =>
        val decided = confirmHeldHead(newState, header)
        decided match
          case Left(ForkChoiceManager.Refusal.FinalizedReversed(_)) => ()
          case _ => publishBeaconHead(newState.headBlockHash, maybeHeader)
        decided
      }
    else
      log.info(
        s"Fork choice updated: head=${newState.headBlockHash}, " +
          s"safe=${newState.safeBlockHash}, finalized=${newState.finalizedBlockHash}"
      )
      currentState.set(Some(newState))

      // One batch: the number→hash index becomes exactly the head's ancestry (the new branch written, every entry
      // above the head deleted) and the best-block pointer moves to the head — whether the head moved up, sideways,
      // or DOWN to an ancestor or a shorter side chain.
      maybeHeader.foreach { header =>
        // Under the head's lock (B-511), the move with the reference counts that follow it: a branch the p2p import
        // executes and settles holds it, so this moves the head from the index that settle leaves, and the settle
        // never sees the head moved under it.
        // Reference counts follow the canonical index: a block is applied exactly while it is canonical (see
        // ReorgStateHandler). The blocks the move adopts are put back before its batch is written, and those it drops
        // are taken out after, as ConsensusImpl.settleHead does (BlockchainWriter.promoteToCanonicalHeadCounted).
        val move = blockchainWriter.promoteToCanonicalHeadCounted(
          header,
          blockchainReader,
          reorgState,
          s"the fork choice to block ${header.number.value}"
        )
        rederiveWeights(move.adopted.map(_._2))
        // After the move is committed (and the head's lock released), the blocks it made canonical: every block above
        // the old best block on the head's ancestry, and the lower ones that changed, as the move computed them under
        // the lock. Not "the blocks the index did not name" (B-1043): a newPayload's storeBlock writes the index for its
        // block, so a head that extends the chain would be found canonical already, and newHeads would be told nothing.
        // A block at or below the old best that the index already named is not in it, so it is not told again.
        publishCanonical(boundedForPublish(move.adopted.map(_._2), header), droppedBlocks(move), header)
      }

      Right(())

  /** The fork choice on the unified state layout (spec 018 C4b part 3b), where the head moves with the state or not at
    * all: through [[BlockchainWriter.moveHeadInPlace]], never [[BlockchainWriter.promoteToCanonicalHead]], which
    * refuses there.
    *
    * `EngineApiService.forkchoiceUpdated` lets through only a head that is the block whose state is held, and a commit
    * of the next block in place may land between that look and this write. So the head is confirmed by a move of
    * nothing, written under the state lock against the anchor it was planned from: a commit that landed first makes it
    * a move back, which is refused, and the best block stays on the block just committed (beacon, plan.md "C4b part 3"
    * T145). Since C4d part 2b a fork choice moves the head up a chain of executed blocks, or across a fork along the
    * changeset records and the other branch's executed blocks ([[BlockchainWriter.moveHeadInPlace]]); and since B-1177
    * down to an ancestor too, from a head the consensus layer set (`admit` below). The reference counts of the hash
    * store are not touched: the changeset records are what the unified layout keeps of a block it leaves.
    *
    * `currentState` is set only when the head was confirmed: it is read as the head that was executed and applied.
    *
    * @return
    *   `Left(Refusal.Syncing)` when the head was not followed, and nothing was written (its state is not held: a block
    *   whose executed state was not kept, or a fork beyond the records; or an ancestor of a head that a commit in place
    *   made, not the consensus layer); when the plan found the records corrupt, the state has failed closed too, and
    *   the refusal is a [[ForkChoiceManager.Refusal.LocalFault]]. `Left(Refusal.FinalizedReversed)` when the move would
    *   reverse the finalized block
    */
  private def confirmHeldHead(newState: ForkChoiceState, header: BlockHeader): Either[ForkChoiceManager.Refusal, Unit] =
    import ForkChoiceManager.Refusal
    def notMoved(why: String): Either[Refusal, Unit] =
      log.warn(s"Fork choice head ${header.number.value} ${header.hashAsHexString} not applied (SYNCING): $why")
      Left(Refusal.Syncing)
    // the finalized block it names, by its header (the Engine API has found it on the head's chain); the zero hash
    // names none, and leaves the one named before (C4d part 1)
    val finalized =
      Option.when(newState.finalizedBlockHash != ForkChoiceManager.ZeroHash)(newState.finalizedBlockHash).flatMap {
        hash =>
          val named = blockchainReader
            .getBlockHeaderByHash(BlockHash(hash))
            .map(finalizedHeader => FinalizedBlock(finalizedHeader.number.value, finalizedHeader.hash.value))
          if named.isEmpty then
            log.warn(
              s"Fork choice names finalized block ${ForkChoiceManager.hex(hash)}, whose header is not stored: the one named before is kept"
            )
          named.foreach { block =>
            // taken, as go-ethereum's SetFinalized takes it: on the held state's chain it only loosens what is kept
            blockchainWriter.finalizedOfTheState.filter(_.number > block.number).foreach { before =>
              log.warn(
                s"Fork choice names finalized block ${block.number}, below the one named before (${before.number})"
              )
            }
          }
          named
      }
    // the blocks the move makes canonical: read before it, while the index is still the old head's ancestry (B-126);
    // re-derived once it has returned, or thrown having made some of them canonical (a move of more than one batch
    // refused part way, B-510); a block's exact weight is right whether or not the head stays on it. For the weights
    // only: the read is outside the state lock, so a block committed in place since may be in it (B-1061), which a
    // re-derive leaves right. What is told is what the move did ([[madeCanonicalBy]]). And the blocks the plan the move
    // was written by applies, when it applies more (B-1066): another writer that took the head down or across between
    // the read and the move left blocks of the head's chain off the index, which the move makes canonical again
    val adopting = notCanonicalBelow(header)
    val planned = new AdoptedChainWeights.PlannedForward
    // why the last plan was not admitted, when it was not
    var notAdmitted: Option[Refusal] = None
    try
      val moved = rederivingAfter(planned.orRead(adopting)) {
        blockchainWriter.moveHeadInPlace(
          header,
          blockchainReader,
          finalized = finalized,
          // made while the fork choice's recovery adopts a branch in place: that adoption follows the head named, and
          // stops when another is (B-294)
          forkChoice = true,
          // up a chain of executed blocks, or across a fork along the records and the executed blocks of the other
          // branch; and down to an ancestor of the head, which is how a consensus client takes a late block off to
          // propose on its parent (B-1177), when a fork choice put the head where it is, and no more than
          // `MaxHeadRewind` blocks. A head that a commit in place has taken past it (the p2p import's, T145) is not one
          // the consensus layer asks to leave: the Engine API answers that one VALID, and moves nothing. The Engine API
          // has asked both; asked again of the plan, whose anchor the move is checked against under the state lock, so
          // that a commit that lands in between is met here
          admit = planned.admitting { plan =>
            notAdmitted =
              if plan.forward.nonEmpty || plan.reverse.isEmpty then None
              else if plan.reverse.size > ForkChoiceManager.MaxHeadRewind then
                Some(Refusal.Unreachable(ForkChoiceManager.tooDeep(plan.reverse.size)))
              else Option.when(!blockchainWriter.isSetByForkChoice(plan.anchor.hash))(Refusal.Syncing)
            notAdmitted.map(why =>
              s"block ${header.number.value} is an ancestor of the head (${plan.anchor.show}), which is not moved down " +
                s"to it: ${if why == Refusal.Syncing then "no fork choice set that head" else why.describe}"
            )
          }
        )
      }
      // after the move returned: nothing is told of a move that threw part way
      val (made, left) = madeCanonicalBy(moved, header)
      publishCanonical(made, left, header)
      log.info(
        s"Fork choice updated: head=${newState.headBlockHash} ($moved), " +
          s"safe=${newState.safeBlockHash}, finalized=${newState.finalizedBlockHash}"
      )
      currentState.set(Some(newState))
      Right(())
    catch
      // a block on the way up has no state held, and the chain is held up to `heldTo`: the Engine API has the blocks
      // above it executed again (C4d part 3), and answers SYNCING meanwhile
      // Another thread's adoption is moving the head (B-294): nothing was written. No fault of this node, so never a
      // LocalFault, which the escalation counts: SYNCING, and the next fork choice is made once it ends (B-462)
      case busy: StateBusy => notMoved(busy.getMessage)
      case unavailable: StateUnavailable if notAdmitted.isDefined =>
        notMoved(unavailable.reason)
        Left(notAdmitted.getOrElse(Refusal.Syncing))
      case unavailable: StateUnavailable if unavailable.heldTo.isDefined =>
        notMoved(unavailable.reason)
        Left(Refusal.NotHeld(unavailable.reason))
      // The head was not moved to, and no block of its chain is said to be held. That is many things: a move the fork
      // choice does not make (down from a head no fork choice set), a node with no state yet, a state that has failed
      // closed. Only the last is said for what it is, this node's fault: every fork choice refused while the state is
      // closed counts towards giving it up (spec 018 C5a part 6). The others say nothing of whether the chain can be
      // followed.
      case unavailable: StateUnavailable =>
        notMoved(unavailable.reason)
        if blockchainWriter.stateFailedClosed then Left(Refusal.LocalFault(unavailable.reason))
        else Left(Refusal.Syncing)
      // A record that is not what it should be is this datadir's fault, not the fork choice's: the state fails closed
      // (no further in-place write, no state given out, ERROR) and the head is answered as one not followed (plan.md
      // "C4b part 1": `Corrupt` fails closed at the Engine API; the escalation is C4d's)
      case refused: ReorgTooDeep if refused.reason == ReorgRefusal.Corrupt =>
        blockchainWriter.failStateClosed(s"the changeset records are corrupt (${refused.getMessage})")
        notMoved(refused.getMessage)
        Left(Refusal.LocalFault(refused.getMessage))
      // a move that would reverse the finalized block: the fork choice is not consistent with what it finalized
      // (go-ethereum: "final block not in canonical chain"), answered -38002 and not SYNCING (the user's decision of
      // 2026-11-14)
      case refused: ReorgTooDeep if refused.reason == ReorgRefusal.Finalized =>
        log.warn(s"Fork choice head ${header.number.value} ${header.hashAsHexString} refused: ${refused.getMessage}")
        Left(Refusal.FinalizedReversed(refused.getMessage))
      // deeper than the records reach, past a record that is not whole, or below the block the state began at: the
      // records that would take the state there are gone, and no wait brings them back
      case refused: ReorgTooDeep
          if refused.reason == ReorgRefusal.Deep || refused.reason == ReorgRefusal.Incomplete ||
            refused.reason == ReorgRefusal.Pivot =>
        notMoved(refused.getMessage)
        Left(Refusal.Unreachable(refused.getMessage))
      // `BeyondTheFetch` is said by proof-of-work regular sync only, never by a move of the head: not met here
      case refused: ReorgTooDeep => notMoved(refused.getMessage)

  /** B-245: tells [[onNewCanonical]] of the blocks a fork choice made canonical, lowest first, once each, the last as
    * the head. A block that was canonical already (imported and published by BlockImporter) is not in `adopting`, and a
    * fork choice to the head already held tells nothing. A listener's failure is logged and never fails the fork
    * choice, which has been committed.
    *
    * B-1068: a move that took blocks off the chain and made none canonical (the head moved back to `newHead`, an
    * ancestor, B-1177) tells `newHead` with them, as canonical already (`madeCanonical = false`): `newHeads`
    * subscribers are sent it, as go-ethereum's SetCanonical sends it, and `logs` subscribers the removed logs.
    */
  private def publishCanonical(adopting: Seq[BlockHash], dropped: Seq[Block], newHead: BlockHeader): Unit =
    def tell(event: NewBlockImported): Unit =
      try onNewCanonical(event)
      catch
        case scala.util.control.NonFatal(e) =>
          log.warn(s"New-head notification of block ${event.block.number.value} failed: ${e.getMessage}")
    if adopting.isEmpty && dropped.nonEmpty then
      blockchainReader.getBlockByHash(newHead.hash) match
        case Some(block) => tell(NewBlockImported(block, head = true, removed = dropped, madeCanonical = false))
        case None =>
          log.warn(s"Removed-log notification skipped: body of head block ${newHead.hashAsHexString} is not stored")
    val head = adopting.lastOption
    // B-1060: the blocks the move took off the chain go with the first block told, once
    var removed = dropped
    adopting.foreach { hash =>
      blockchainReader.getBlockByHash(hash) match
        case Some(block) =>
          val told = removed
          removed = Nil
          tell(NewBlockImported(block, head.contains(hash), told))
        case None =>
          log.warn(s"New-head notification skipped: body of canonical block ${hash.toHexString} is not stored")
    }

  /** B-1061: the blocks a move of the head on the unified layout made canonical, lowest first, the head last: the
    * head's chain above the fork of the plan the move was written by, which it checked against the anchor under the
    * state lock. Not the blocks the index did not name before the move ([[notCanonicalBelow]]): that is read outside
    * the state lock, and a block committed in place between the read and the move (the p2p import's, which
    * BlockImporter tells the block topic of itself) would be told twice, or the head told of a move of nothing. A move
    * to the head already held (`AlreadyThere`) tells nothing. At most the newest [[AdoptedChainWeights.MaxWalk]], as
    * [[boundedForPublish]].
    *
    * B-1060, B-1067: and the blocks the move took off the chain, oldest first: the `reversed` blocks below the old
    * anchor (`from`), walked down by parent hash and never read from the index, which a concurrent commit may have
    * moved. Their bodies stay stored by hash. A move down to an ancestor (B-1177) has them and no adopted block.
    */
  private def madeCanonicalBy(
      moved: PathStateStorage.MoveOutcome,
      head: BlockHeader
  ): (Seq[BlockHash], Seq[Block]) =
    MovedBlocks.of(moved, head, blockchainReader, "Fork choice")

  /** B-1060: the blocks a hash-layout move took off the canonical chain, oldest first (go-ethereum's `reorg` emits the
    * deleted logs oldest first, "for legacy reasons"), the newest [[AdoptedChainWeights.MaxWalk]] of them; one whose
    * body is not stored is skipped. Only entries at or below the old best block: an entry above it was written by
    * `newPayload`'s `storeBlock` and was never the head, so it has no logs to take back. Their receipts stay stored by
    * hash, so a `logs` subscriber is told their logs as removed.
    */
  private def droppedBlocks(move: CanonicalMove): Seq[Block] =
    move.dropped
      .filter(_._1 <= move.previousBest)
      .sortBy(_._1)
      .takeRight(AdoptedChainWeights.MaxWalk)
      .flatMap { case (_, hash) => blockchainReader.getBlockByHash(hash) }

  /** The newest [[AdoptedChainWeights.MaxWalk]] of `adopted`, which always keeps the head. A jump longer than that (the
    * first fork choice after a sync, say) is not replayed to newHeads and logs subscribers block by block: geth sends
    * newHeads for the head only, and fukuii tells the head and the blocks just under it, and says what it skipped.
    */
  private def boundedForPublish(adopted: Seq[BlockHash], head: BlockHeader): Seq[BlockHash] =
    if adopted.size <= AdoptedChainWeights.MaxWalk then adopted
    else
      log.warn(
        s"Fork choice to block ${head.number.value} made ${adopted.size} blocks canonical: new-head notifications " +
          s"for the oldest ${adopted.size - AdoptedChainWeights.MaxWalk} are skipped"
      )
      adopted.takeRight(AdoptedChainWeights.MaxWalk)

  /** The blocks a move of the head to `head` makes canonical ([[AdoptedChainWeights.notCanonicalBelow]]). */
  private def notCanonicalBelow(head: BlockHeader): Seq[BlockHash] =
    AdoptedChainWeights.notCanonicalBelow(head, blockchainReader, WeightsBy)

  /** '''Re-derives the weights of the blocks a fork choice made canonical''' (B-126; [[AdoptedChainWeights.rederive]]).
    * On the unified layout every payload is stored by its hash only, with the weight `newPayload` derived from its
    * parent's then; a side payload is so on the hash layout too.
    */
  private def rederiveWeights(adopted: Seq[BlockHash]): Unit =
    AdoptedChainWeights.rederive(adopted, blockchainReader, blockchainWriter, WeightsBy)

  /** `body`, then [[rederiveWeights]] of `adopted`, whether `body` returns or throws
    * ([[AdoptedChainWeights.rederivingAfter]], B-510).
    */
  private def rederivingAfter[A](adopted: => Seq[BlockHash])(body: => A): A =
    AdoptedChainWeights.rederivingAfter(adopted, blockchainReader, blockchainWriter, WeightsBy)(body)

  private val WeightsBy = "Fork choice (B-126)"

  /** Publish the CL head to the registered listener and record it as the requested head — **nothing else**.
    *
    * This is the notify-only half of [[applyForkChoiceState]], for the SYNCING branches of `engine_forkchoiceUpdated`.
    * Those branches need the [[ForkChoiceManager.BeaconHead]] publish — it is the trigger SyncController forwards as
    * `CLPivotHint` to drive SNAP-sync pivot selection (#1207) — but they must NOT write a canonical number→hash
    * mapping, must NOT move the best-block pointer, and must NOT cache `currentState`: the head they are reporting on
    * has not been executed by us. It DOES record the head as requested ([[getRequestedHeadBlockHash]]), which claims
    * nothing about execution and is what lets the p2p import path fetch and execute the branch that leads to it.
    *
    * Calling [[applyForkChoiceState]] here instead was a consensus defect. When the head was present by hash but
    * unexecuted (stored via `storeBlockByHashOnly`), the header lookup succeeded, so the canonical-head write
    * (`BlockchainWriter.promoteToCanonicalHead`) wrote number→hash for a block we never validated.
    * `engine_newPayload`'s dedup branch then read that mapping back as proof of prior successful execution and answered
    * VALID for an invalid block. hive `invalid_payload.go:242` ("Invalid NewPayload, Transaction *, Syncing=True")
    * requires INVALID there.
    */
  def notifyBeaconHead(newState: ForkChoiceState): Unit =
    requestedHead.set(Some(newState.headBlockHash))
    val maybeHeader = blockchainReader.getBlockHeaderByHash(BlockHash(newState.headBlockHash))
    log.info(
      "Fork choice head {} not executed yet (SYNCING, notify-only): headerKnown={}",
      newState.headBlockHash,
      maybeHeader.isDefined
    )
    publishBeaconHead(newState.headBlockHash, maybeHeader)

  /** A head the Engine API refused as inconsistent with the finalized block (-38002) is not the head the consensus
    * layer asks for (spec 018 C5a, B-297): left as the requested head, the p2p import path would go on following its
    * branch, which is refused at every attempt. The requested head goes back to the head of the last fork choice
    * followed. Called as well for a head the Engine API answered without following it: an ancestor of the head that the
    * update skipped (B-1177, B-1218).
    *
    * Only while it is still `hash`: a fork choice that has named another head since is not overwritten. Compared by
    * value, as two refused fork choices to the same head hold two different `Option`s.
    */
  def forgetRefused(hash: ByteString): Unit =
    val now = requestedHead.updateAndGet(current =>
      if current.contains(hash) then currentState.get().map(_.headBlockHash) else current
    )
    if !now.contains(hash) then
      log.info(
        s"Fork choice head ${ForkChoiceManager.hex(hash)} refused: the requested head is ${now.map(ForkChoiceManager.hex)}"
      )

  /** Clear fork choice state (e.g., on shutdown or mode switch). */
  def clear(): Unit =
    currentState.set(None)
    requestedHead.set(None)

  private def publishBeaconHead(headHash: ByteString, knownHeader: Option[BlockHeader]): Unit =
    listenerRef.get().foreach { ref =>
      ref ! ForkChoiceManager.BeaconHead(headHash, knownHeader)
    }

object ForkChoiceManager:

  /** Why [[ForkChoiceManager.applyForkChoiceState]] did not follow a head (B-005). Typed, so the Engine API matches on
    * the case and not on the start of a message: these were string prefixes ("LOCAL FAULT: ", "NOT HELD: ", ...) until
    * B-005, and a reason that happened to start with another prefix would have been read as that refusal.
    *
    * Only [[Refusal.FinalizedReversed]] is answered -38002; every other refusal is answered SYNCING to the consensus
    * client, and differs in what the node does about it.
    */
  enum Refusal:
    /** The head is not known, or is not followed for a reason that says nothing of whether the chain can be followed (a
      * move down from a head that no fork choice set, a node with no state yet).
      */
    case Syncing

    /** The head's chain is held up to a block below it, and the blocks above that have no state held: they are executed
      * again, and the head is not moved meanwhile (spec 018 C4d part 3).
      */
    case NotHeld(reason: String)

    /** The head is on a chain this node's state does not reach: deeper than its records, or below the block its state
      * began at (spec 018 C5a part 6).
      */
    case Unreachable(reason: String)

    /** The head was not followed for a fault of this node: records that are corrupt, a state that has failed closed
      * (spec 018 C5a part 6). Counts towards giving the state up.
      */
    case LocalFault(reason: String)

    /** The head's chain would reverse the finalized block: an inconsistent fork choice state, not one this node has yet
      * to sync. Answered -38002 (the user's decision of 2026-11-14).
      */
    case FinalizedReversed(reason: String)

    /** For a log line. */
    def describe: String = this match
      case Syncing                   => "SYNCING"
      case NotHeld(reason)           => s"NOT HELD: $reason"
      case Unreachable(reason)       => s"UNREACHABLE: $reason"
      case LocalFault(reason)        => s"LOCAL FAULT: $reason"
      case FinalizedReversed(reason) => s"FINALIZED: $reason"

  /** How many blocks a fork choice may take the head back to an ancestor of it, on the unified layout: go-ethereum's
    * default (`ethconfig.Defaults.EngineMaxReorgDepth`). Deeper is answered -38006 (B-1177). A move across a fork is
    * bounded by the records kept (`state.reorg.max-depth`) and the finalized block, not by this.
    */
  val MaxHeadRewind: Int = 32

  private[engine] def tooDeep(depth: BigInt): String = s"reorg depth $depth exceeds limit $MaxHeadRewind"

  /** The hash a fork choice names when it names no block (a safe or finalized block before there is one). */
  val ZeroHash: ByteString = ByteString(new Array[Byte](32))

  private[engine] def hex(hash: ByteString): String =
    com.chipprbots.ethereum.utils.Hex.toHexString(hash.toArray).take(16)

  /** Notification sent by [[ForkChoiceManager]] to its registered listener whenever the CL pushes a fork choice via
    * engine_forkchoiceUpdated. Carries both the head hash (always) and the locally-stored header (when we already have
    * it). When `knownHeader` is `None`, the listener may need to fetch the header by hash from peers — that's the
    * post-merge initial-sync case where the EL is far behind the CL.
    */
  final case class BeaconHead(headHash: ByteString, knownHeader: Option[BlockHeader])
