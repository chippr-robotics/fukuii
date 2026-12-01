package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.domain.BlockHeader

/** `pivot`'s cutoff at a SNAP hand-off (spec 018 C9 decision 1a; forge's F-B2 and F-B3): what the hand-off at a pivot
  * records of history, decided from what the node holds. Not consensus: it decides which bodies and receipts are kept,
  * never what is validated.
  *
  *   - '''The first hand-off''' with `pivot` records (P + 1, anchored on P's hash): P + 1 is not stored at the hand-off
  *     (the header download ends at P), and an ordinary proof-of-work reorg can replace it while P stays.
  *   - '''A re-SNAP''' to P2 (an escalation's, after a hand-off) keeps the number and never lowers it. Whether every
  *     block from the cutoff to P2 is held, body and receipts, is judged by a walk of parent hashes down from P2, never
  *     by number (`ancestry-not-index.md`): P2 may be on another branch. Held: the cutoff stays, and its anchor becomes
  *     the block under it on P2's chain. Not held, with `pivot`: the cutoff rises to P2 + 1, anchored on P2, through
  *     the intent write before the hand-off ([[HistoryIntent]]), not in it.
  *   - With `none` a hand-off writes nothing of history (decision 11: `none` is inert), whatever was recorded before:
  *     nothing reads the anchor of a cutoff then (the start-up check runs for `pivot` only, and the header download
  *     does not hold an anchored cutoff to its anchor), and a walk down to it could be the whole chain since.
  *   - A named or custom point is the operator's: a hand-off leaves it, unless `pivot` finds the range from it to the
  *     pivot not held, and raises it as for a re-SNAP.
  */
object PivotCutoff:

  enum AtHandOff:
    /** Nothing to write. */
    case Keep

    /** Written in the hand-off's own synced batch ([[handOffRecords]]). */
    case Record(cutoff: HistoryCutoff)

    /** Written before the hand-off, through the intent ([[HistoryIntent]]); the hand-off waits for it. */
    case Raise(cutoff: HistoryCutoff)

  /** The longest walk [[atHandOff]] makes on its caller's thread, in blocks. A walk is bounded by the distance from the
    * pivot down to the cutoff; a re-SNAP's pivot can be millions of blocks above a cutoff whose range regular sync has
    * imported since, and the SNAP actor serves nothing while it walks. Longer walks run off that thread
    * ([[HandOff.walksFar]], [[HandOff.decision]]).
    */
  val InlineWalkBlocks: Int = 256

  /** Whether [[atHandOff]] at `pivot` may walk more than [[InlineWalkBlocks]] blocks: `pivot` in force, a cutoff
    * recorded, and the pivot that far above it. Every other decision reads nothing block by block.
    */
  def walksFar(policy: HistoryPolicy, recorded: Option[HistoryCutoff], pivot: BlockHeader): Boolean =
    policy == HistoryPolicy.Pivot && recorded.exists(r => pivot.number.value - r.number >= InlineWalkBlocks)

  /** (P + 1, anchored on P's hash): `pivot`'s cutoff at a hand-off at `pivot`. */
  def of(pivot: BlockHeader): HistoryCutoff =
    HistoryCutoff(pivot.number.value + 1, pivot.hash.value, anchored = true)

  /** What a hand-off at `pivot` writes of history.
    *
    * @param headerByHash
    *   the stored header by hash, for the walk down from the pivot
    * @param held
    *   whether a block's body and receipts are both stored
    */
  def atHandOff(
      policy: HistoryPolicy,
      recorded: Option[HistoryCutoff],
      pivot: BlockHeader,
      headerByHash: ByteString => Option[BlockHeader],
      held: BlockHeader => Boolean
  ): AtHandOff =
    val pivotMode = policy == HistoryPolicy.Pivot
    recorded match
      case _ if !pivotMode => AtHandOff.Keep
      case None            => AtHandOff.Record(of(pivot))
      case Some(r) =>
        val p = pivot.number.value
        if p < r.number then reanchorBelow(r, pivot)
        else
          walk(pivot, r, headerByHash, held) match
            case Walked.NotHeld => AtHandOff.Raise(of(pivot))
            case Walked.Under(header) if r.anchored && header.hash.value != r.hash =>
              AtHandOff.Record(HistoryCutoff(r.number, header.hash.value, anchored = true))
            case Walked.Under(header) if r.anchored && r.anchorAt.isDefined =>
              AtHandOff.Record(HistoryCutoff(r.number, header.hash.value, anchored = true))
            case _ => AtHandOff.Keep

  /** A pivot at or below the block under the cutoff: nothing from the cutoff to it is to be judged, and the number is
    * never lowered. An anchored cutoff is anchored on the pivot itself, the one block of the chain the node now follows
    * that it can name at or below its anchor; at the block under the cutoff that is the usual anchor.
    */
  private def reanchorBelow(r: HistoryCutoff, pivot: BlockHeader): AtHandOff =
    if !r.anchored then AtHandOff.Keep
    else
      val p = pivot.number.value
      val moved = HistoryCutoff(
        r.number,
        pivot.hash.value,
        anchored = true,
        anchorAt = Option.when(p < r.number - 1)(p)
      )
      if moved == r then AtHandOff.Keep else AtHandOff.Record(moved)

  private enum Walked:
    /** A block from the cutoff to the pivot is not held, or a header on the way is not stored. */
    case NotHeld

    /** The walk reached the block under the cutoff: this header, on the pivot's chain. */
    case Under(header: BlockHeader)

  /** Down from `pivot` by parent hashes to the block under the cutoff `r`; every block from the cutoff to the pivot
    * must be held. Bounded by the distance from the pivot to the cutoff, and it stops at the first block not held: a
    * re-SNAP's pivot above the old head stops at once. The hand-off decides once per pivot (`SnapFinalization`).
    */
  private def walk(
      pivot: BlockHeader,
      r: HistoryCutoff,
      headerByHash: ByteString => Option[BlockHeader],
      held: BlockHeader => Boolean
  ): Walked =
    @tailrec
    def down(header: BlockHeader): Walked =
      if header.number.value < r.number then Walked.Under(header)
      else if !held(header) then Walked.NotHeld
      else
        headerByHash(header.parentHash.value) match
          case Some(parent) if parent.number.value == header.number.value - 1 => down(parent)
          case _                                                              => Walked.NotHeld
    down(pivot)

  /** The hand-off's write of `decision` at `pivot`, for its own synced batch, after its other cursor writes: the
    * cutoff, with the body and receipt cursors at the pivot, never under the block under the cutoff
    * ([[AppStateStorage.recordPivotCutoff]]). Empty for [[AtHandOff.Keep]].
    *
    * @throws IllegalStateException
    *   for [[AtHandOff.Raise]]: a raise is the intent's, written and acknowledged before the hand-off, so that a kill
    *   between the two leaves a datadir that resumes
    */
  def handOffRecords(appState: AppStateStorage, decision: AtHandOff, pivot: BigInt): DataSourceBatchUpdate =
    decision match
      case AtHandOff.Keep           => appState.emptyBatchUpdate
      case AtHandOff.Record(cutoff) => appState.recordPivotCutoff(cutoff, pivot)
      case AtHandOff.Raise(cutoff) =>
        throw new IllegalStateException(
          s"[HISTORY] the hand-off at $pivot was to raise the history cutoff to ${cutoff.describe} through the intent " +
            "first: a raise is never written in the hand-off's batch"
        )

  /** [[atHandOff]] over the node's stores, with the policy in force. */
  def atHandOff(
      appState: AppStateStorage,
      pivot: BlockHeader,
      reader: com.chipprbots.ethereum.domain.BlockchainReader
  ): AtHandOff =
    onStores(appState.historyPolicy, appState.getHistoryCutoff(), pivot, reader)

  /** [[atHandOff]] with `policy` and `recorded` as read, over the chain reader (thread-safe: a walk off the actor's
    * thread reads only it).
    */
  private def onStores(
      policy: HistoryPolicy,
      recorded: Option[HistoryCutoff],
      pivot: BlockHeader,
      reader: com.chipprbots.ethereum.domain.BlockchainReader
  ): AtHandOff =
    atHandOff(
      policy,
      recorded,
      pivot,
      hash => reader.getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(hash)),
      header => reader.getBlockBodyByHash(header.hash).isDefined && reader.hasReceipts(header.hash)
    )

  /** One SNAP sync's view of history at its hand-off, over the node's AppState and chain reader: the decision, taken
    * once for what it is decided on (the pivot's hash, the recorded cutoff, the policy), since a held range is walked
    * block by block and the hand-off is retried on every hold tick; the hand-off's write; the intent's write.
    */
  final class HandOff(appState: AppStateStorage, reader: com.chipprbots.ethereum.domain.BlockchainReader):
    import HandOff.{Decided, Key}
    private var decided: Option[Decided] = None

    /** The cutoff the datadir recorded, if any. */
    def recorded: Option[HistoryCutoff] = appState.getHistoryCutoff()

    /** What the decision at `pivot` is taken on, as it is now. */
    def key(pivot: BlockHeader): Key = Key(pivot.hash.value, recorded, appState.historyPolicy)

    /** The decision at `pivot` already taken on what is on disk now, if any. */
    def known(pivot: BlockHeader): Option[AtHandOff] =
      val now = key(pivot)
      decided.collect { case Decided(on, decision) if on == now => decision }

    /** Whether deciding at `pivot` may walk more than [[InlineWalkBlocks]] blocks ([[PivotCutoff.walksFar]]). */
    def walksFar(pivot: BlockHeader): Boolean = PivotCutoff.walksFar(appState.historyPolicy, recorded, pivot)

    /** [[atHandOff]] at `pivot`, decided again only when what it is decided on changes (the intent's write among it).
      * On the caller's thread: for a decision that [[walksFar]], take [[decision]] off it and [[settle]] its result.
      */
    def decide(pivot: BlockHeader): AtHandOff =
      known(pivot).getOrElse {
        val decision = (this.decision(pivot))().decision
        settle(Decided(key(pivot), decision))
        decision
      }

    /** The decision at `pivot`, to be run on another thread: what it is decided on is read here, on the caller's, and
      * the thunk reads only the chain reader. Its result is given back with [[settle]].
      */
    def decision(pivot: BlockHeader): () => Decided =
      val on = key(pivot)
      () => Decided(on, onStores(on.policy, on.recorded, pivot, reader))

    /** A decision taken (here or off the thread). It is used only while what it was taken on is what is on disk. */
    def settle(result: Decided): Unit = decided = Some(result)

    /** [[handOffRecords]] of the decision at `pivot`, for the hand-off's synced write. */
    def records(pivot: BlockHeader): DataSourceBatchUpdate =
      handOffRecords(appState, decide(pivot), pivot.number.value)

    /** After the hand-off's write of `records`: the range the node advertises and answers moves with it. */
    def written(records: DataSourceBatchUpdate): Unit =
      if records.updates.nonEmpty then
        val _ = appState.historyRange.refresh()

    /** The intent, written here ([[HistoryIntent.write]]). */
    def write(cutoff: HistoryCutoff, by: String): HistoryIntent.Recorded = HistoryIntent.write(appState, cutoff, by)

  object HandOff:

    /** What a decision is taken on: the pivot's hash, the recorded cutoff, the policy. */
    final case class Key(pivotHash: ByteString, recorded: Option[HistoryCutoff], policy: HistoryPolicy)

    /** A decision and what it was taken on. */
    final case class Decided(on: Key, decision: AtHandOff)
