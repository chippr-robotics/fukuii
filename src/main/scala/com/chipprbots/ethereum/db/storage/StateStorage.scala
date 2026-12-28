package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import scala.annotation.unused

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash

/** The state writes of ONE block under execution, held back until the block is accepted.
  *
  * Execution persists the trie after every transaction. Applied straight to the database, a block that then fails (a
  * missing node on transaction 5, a state-root mismatch after the last) leaves its writes behind, and the retry starts
  * from them (devnet-8, block 320603).
  *
  * A staged block writes into a buffer instead. `pending` is the buffer as a batch update the caller commits in the
  * SAME atomic write as the block's header, receipts, chain weight and best-block pointer, so a block's state exists if
  * and only if the block does. A failed block is `discard`ed and leaves nothing. No snapshot is ever rolled back by
  * block number: there is nothing to roll back.
  */
trait StagedBlockState:
  /** The storage block execution reads and writes. */
  def storage: MptStorage

  /** Buffered writes to commit atomically with the block; `None` when this mode writes straight through. */
  def pending: Option[DataSourceBatchUpdate]

  /** A read-only, thread-safe view of the committed (parent) state for the BAL prefetch, or `None` when this mode has
    * none. `budgetBytes` caps what it inserts into the decoded-node cache; `onLoaded` sees each inserted hash.
    */
  def prefetchReader(budgetBytes: Long, onLoaded: ByteString => Unit): Option[PrefetchNodeReader] = None

  /** [[pending]] plus, for the modes that keep one, the block's undo record, which must be committed in the SAME atomic
    * write as the block it describes. `pending` itself is unchanged.
    */
  def pendingWith(@unused blockNumber: BigInt, @unused blockHash: ByteString): Option[DataSourceBatchUpdate] = pending

  private var stagedCode: Option[DataSourceBatchUpdate] = None

  /** The write of the contract code this block deployed, held until its state is committed and written in the SAME
    * atomic batch as that state (B-454): a block's code exists on disk if and only if its state does (with the one
    * exception [[commitApart]] names on the unified layout). Execution hands it over once the block is valid, and an
    * execution run again replaces it; a block that is discarded leaves it unwritten. A staged state that wraps another
    * forwards this, as it forwards the commit.
    */
  def stageCode(write: DataSourceBatchUpdate): Unit = synchronized {
    stagedCode = Some(write)
  }

  /** The state root the block's execution computed, handed over once the block is valid, before it is committed
    * (B-1080), for a staged state that writes only what this root reaches. The unified layout holds the block's rows by
    * position, so an intermediate version was replaced already, and ignores it.
    */
  def stageStateRoot(@unused root: ByteString): Unit = ()

  /** The block is of an offline chain import that needs no changeset record below height `from` (B-1145). The unified
    * layout alone keeps such records ([[pathstate.PathStagedBlock]]); the others have nothing to leave out. A staged
    * state that wraps another and does not forward this has every record written.
    */
  def recordsNeededFrom(@unused from: BigInt): Unit = ()

  /** The staged code write, taken: it is written by the commit that takes it, once. */
  final protected def takeStagedCode(): Option[DataSourceBatchUpdate] = synchronized {
    val taken = stagedCode
    stagedCode = None
    taken
  }

  /** `extra` with the staged code write ([[stageCode]]) in front of it, in one batch: what a commit of this block's
    * state writes beside the state.
    */
  final protected def withStagedCode(extra: Option[DataSourceBatchUpdate]): Option[DataSourceBatchUpdate] =
    (takeStagedCode(), extra) match
      case (Some(code), Some(other)) => Some(code.and(other))
      case (code, other)             => code.orElse(other)

  /** Commit this block's state (with `extra`, the block's other writes, and its code ([[stageCode]]) in the SAME atomic
    * batch), state ONCE: the Engine API `newPayload` path and the regular-sync importer may each execute a block the
    * other has not committed yet, and a staged state whose second commit would not be the first again overrides this to
    * drop it.
    */
  def commitWith(blockNumber: BigInt, blockHash: ByteString, extra: Option[DataSourceBatchUpdate]): Unit =
    (pendingWith(blockNumber, blockHash), withStagedCode(extra)) match
      case (Some(state), Some(other)) => other.and(state).commit()
      case (Some(state), None)        => state.commit()
      case (None, Some(other))        => other.commit()
      case (None, None)               => ()

  /** Commit this block's state apart from the block, for a block executed without being adopted (a payload ahead of the
    * head, a side branch): its state is kept beside the head, and the block itself is stored by its caller. On the
    * modes that write a block's state with no head behind it, that is [[commitWith]] with nothing else in the batch but
    * the block's code. On the unified layout it is a forward layer beside the state the disk holds (spec 018 C4d part
    * 2a), and the head does not move.
    */
  def commitApart(blockNumber: BigInt, blockHash: ByteString): Unit = commitApart(blockNumber, blockHash, None)

  /** [[commitApart]] for a block of a branch under execution: on the unified layout its layer is held by the branch's
    * pin until the branch is settled (spec 018 C4e). The other modes have no layers, and no pin to honour.
    *
    * @throws com.chipprbots.ethereum.db.storage.pathstate.BranchTooLarge
    *   on the unified layout, when the branch's pinned layers would hold more than they may
    */
  def commitApart(
      blockNumber: BigInt,
      blockHash: ByteString,
      @unused pin: Option[com.chipprbots.ethereum.db.storage.pathstate.BranchPin]
  ): Unit = commitWith(blockNumber, blockHash, None)

  /** Whether committing this block moves the state on disk to it, in place (the unified layout, before its overlay).
    * Such a commit is only possible in the batch that makes the block the best block, so a block that is executed
    * without being adopted cannot be staged this way: its caller asks, and refuses before the block runs.
    */
  def commitsInPlace: Boolean = false

  /** True when this block's state changes are committed and in force right now (committed, not undone). Only the mode
    * that keeps per-block undo records can say so; the others answer false, which makes callers execute.
    */
  def isBlockApplied(@unused blockHash: ByteString): Boolean = false

  /** Drop the buffered writes and evict what execution read back from them out of the decoded-node cache. */
  def discard(): Unit

object StagedBlockState:
  /** Write-through, for execution whose writes are not committed (a proposer's scratch): nothing to hold back. */
  def direct(backing: MptStorage): StagedBlockState = new StagedBlockState:
    override def storage: MptStorage = backing
    override def pending: Option[DataSourceBatchUpdate] = None
    override def discard(): Unit = ()

/** What a conditional repair write did. */
enum RepairOutcome:
  case Written

  /** Valid bytes were already there, and they stay as they are. */
  case AlreadyValid

  /** The bytes offered do not hash to the key: nothing was written. */
  case Rejected

  /** A position store only (spec 018 data-model 7.5): the anchor's root no longer reaches the node at that position, or
    * there is no anchor, or the anchor is not the block the caller judged the position under. Nothing was written: it
    * is not this state's repair, and the caller looks the position up again.
    */
  case NotReached

  /** A position store only: the row at the position was a node that decodes and is not the one expected there, and the
    * anchor's root names the expected node at that position, so the row was replaced (data-model 7.5, the user's
    * decision of 2026-11-18). The old row is in the state move's log. Told at ERROR, and counted.
    */
  case Overwrote

/** What a delete of a provably bad entry did. */
enum BadEntryDelete:
  case Deleted

  /** A read now finds the entry good, or gone. */
  case NoLongerBad

  /** The bytes hash to the key, though not in the format this store reads: another pruning mode's, say. They are the
    * node, so they stay, and this store still cannot use them.
    */
  case PassesKeccakElsewhere

  /** Still bad, and the current root no longer needs it there: it stays. A position store says the same when the anchor
    * moved or there is none: nothing is judged under a root that is not the anchor's.
    */
  case NotReached

  /** A position store only (spec 018 data-model 6.5, 7.5): the row is a node that decodes and is not the one expected
    * at the position. That is another view's node, and it is never deleted on this path.
    */
  case DifferentNode

/** Node stores that keep nodes by hash, for the tries that are no state of a node, and what a repair and a delete of a
  * stored entry have in common. The state of a node is [[pathstate.PathStateStorage]].
  */
object StateStorage:

  /** Whether `encoded` is the node stored under `hash`. */
  private[storage] def hashesTo(hash: NodeHash, encoded: Array[Byte]): Boolean =
    java.util.Arrays.equals(kec256(encoded), hash.toArray)

  /** The shape of every audit delete (spec 022 decision 15): `kept` reads the entry and says why it stays, if it does.
    * Asked before the look from the root and again after it, since nothing holds off an on-demand write in between.
    */
  private[storage] def deleteUnless(kept: => Option[BadEntryDelete], stillReached: () => Boolean)(
      delete: () => Unit
  ): BadEntryDelete =
    kept.getOrElse {
      if !stillReached() then BadEntryDelete.NotReached
      else
        kept.getOrElse {
          delete()
          BadEntryDelete.Deleted
        }
    }

  /** A trie of nodes by hash in memory: the list tries (transactions, receipts, withdrawals), whose root is worked out
    * and compared, and the genesis state where it is read before it is placed.
    */
  def getReadOnlyStorage(source: EphemDataSource): MptStorage =
    mptStorageFromNodeStorage(new NodeStorage(source))

  def mptStorageFromNodeStorage(storage: NodeStorage): SerializingMptStorage =
    new SerializingMptStorage(new ArchiveNodeStorage(storage))
