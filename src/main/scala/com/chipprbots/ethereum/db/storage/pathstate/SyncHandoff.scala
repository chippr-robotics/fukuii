package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.AncestorWindow
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockBodiesStorage
import com.chipprbots.ethereum.db.storage.BlockHeadersStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.ChainWeightStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.PathHandoffSample
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.appstate.BlockInfo

/** The end of a sync from scratch on the unified state layout (spec 018 Track C, C5a part 5; data-model 7.4), for the
  * sync that ends: the sample of the rows it wrote, and the one write that makes them the node's state. Nothing is
  * copied.
  *
  * The sync says what it decided (the pivot, its weight, what its recoveries are owed); what is written, and that it is
  * one synced batch with the state's anchor, is this class's and [[PathStateStorage.commitHandoff]]'s. The stores are
  * over the one data source.
  */
final class SyncHandoff(
    state: PathStateStorage,
    rows: PathNodeStorage,
    appState: AppStateStorage,
    headers: BlockHeadersStorage,
    blockNumberMappingStorage: BlockNumberMappingStorage,
    weights: ChainWeightStorage,
    bodies: BlockBodiesStorage,
    codes: EvmCodeStorage
):

  /** The rows sampled from `stateRoot` ([[PathHandoffSample.run]]). Blocking: for a worker thread, with nothing writing
    * the rows.
    *
    * @param accountsLeftOut
    *   whether the sync left accounts out, whose storage is fetched when a block asks for it
    * @throws IllegalStateException
    *   when the sample stops the hand-off
    */
  def sample(stateRoot: ByteString, accountsLeftOut: Boolean): PathHandoffSample.Result =
    PathHandoffSample.run(rows, stateRoot, hash => codes.get(hash).isDefined, accountsLeftOut = accountsLeftOut)

  /** What the node does not hold of the window below `pivot` ([[AncestorWindow.check]]): the headers of the 256 blocks
    * below it, each found by the hash its child names, and on a proof-of-work chain the bodies of the pivot and the
    * four below it that have ommers. `BLOCKHASH` and the check of ommers read them in the first blocks above the pivot,
    * so a sync does not hand off while any is missing.
    */
  def windowMissing(pivot: BlockHeader, proofOfWork: Boolean): AncestorWindow.Missing =
    AncestorWindow.check(pivot, proofOfWork, hash => headers.get(hash.value), hash => bodies.get(hash.value))

  private def trimIndexAbove(number: BigInt): Unit =
    // The entries of the index by number above the pivot, which an earlier, higher pivot's bootstrap left (forge, spec
    // 018 C5a part 10): read by number they name blocks of no chain this state is of. Regular sync writes those heights
    // again as it imports; below the pivot the header download overwrote each one it validated. Deleted a chunk at a
    // time before the synced write, which makes them durable with it (vault): a range can be large, and a kill before
    // it leaves entries that were of no state anyway.
    val highest = appState.highestIndexedHeight(h => headers.get(h).map(_.number.value))
    Iterator
      .iterate(number + 1)(_ + PathStateStorage.IndexTrimChunk)
      .takeWhile(_ <= highest)
      .foreach { from =>
        val to = (from + PathStateStorage.IndexTrimChunk - 1).min(highest)
        blockNumberMappingStorage.update(toRemove = from to to, toUpsert = Nil).commit()
      }

  /** '''One synced batch''': the pivot's header and its place in the index of blocks by number (and no entry above it),
    * its weight, the best block, the flags of the recoveries (set or cleared, never left as an earlier sync wrote
    * them), the scan that was owed no longer owed, the heal's marker removed when asked, and with them the state's
    * anchor, the block the state began at and that the sync is done.
    *
    * The best block and the index move here with the state, in its batch: the one way they may on this layout.
    *
    * @param storageRecoveryDone
    *   whether no account's storage is known to be missing
    * @param bytecodeRecoveryDone
    *   whether no account's code is known to be missing
    * @param cleanDecision
    *   whether the heal decided cleanly on the pivot's root. Without that, the marker that says "present means
    *   complete" goes, in the same write (spec 022 T043)
    * @param history
    *   `pivot`'s history cutoff and its cursors (spec 018 C9 d1a,
    *   [[com.chipprbots.ethereum.db.storage.history .PivotCutoff.handOffRecords]]), written last in the same synced
    *   write
    * @return
    *   whether the marker stood and was removed
    * @throws IllegalStateException
    *   as [[PathStateStorage.commitHandoff]]: the datadir holds a state already, or is not this layout's, or the rows
    *   do not begin at the pivot's state root
    */
  def commit(
      pivot: BlockHeader,
      weight: ChainWeight,
      storageRecoveryDone: Boolean,
      bytecodeRecoveryDone: Boolean,
      cleanDecision: Boolean,
      history: Option[DataSourceBatchUpdate] = None
  ): Boolean =
    val hash = pivot.hash.value
    val number = pivot.number.value
    trimIndexAbove(number)
    val records = headers
      .put(hash, pivot)
      .and(blockNumberMappingStorage.put(number, hash))
      .and(appState.backfillCursorsAtMost(number, hash))
      .and(weights.put(hash, weight))
      .and(appState.putBestBlockInfo(BlockInfo(hash, number)))
      .and(if storageRecoveryDone then appState.storageRecoveryDone() else appState.clearStorageRecoveryDone())
      .and(if bytecodeRecoveryDone then appState.bytecodeRecoveryDone() else appState.clearBytecodeRecoveryDone())
      .and(appState.clearSnapCodeScanOwed())
      // the sync after an escalation took its pivot where it was to (B-307): the next sync is bound by nothing
      .and(appState.removePivotOnBranch())
    val unmarked = !cleanDecision && appState.isSnapHealInvariantPresent()
    val marked = if unmarked then records.and(appState.clearSnapHealInvariant()) else records
    // `pivot`'s history cutoff (spec 018 C9 d1a), last: its cursors are the ones that stand
    val batch = history.fold(marked)(marked.and(_))
    state.commitHandoff(BlockRef(hash, number, pivot.stateRoot.value), Some(batch))
    unmarked

  /** The end of a checkpoint import (spec 018 C5c PR3; data-model E.1, step 6): the checkpoint block `c` is the pivot,
    * and the rows the import wrote are the state of it from here on. '''One synced batch''' through
    * [[PathStateStorage.commitHandoff]]: `records` (the importer's own: `c`'s header and its ancestor window's, the
    * window's bodies, the trusted weight, the best block, the flags of the recoveries and the end of the import key),
    * with the anchor, the block the state began at (`state.origin`, which closes B-243's checkpoint half) and that the
    * sync is done. `snapSyncDone` is what an import sets: regular sync routes by it, and the importer's hash path set
    * it as well.
    *
    * Where [[commit]] writes the pivot's header, weight and flags itself, an import's are the archive's, so they come
    * in `records`. What is shared is the index above the block: a SNAP run that this import replaced may have left
    * entries there, deleted before the synced write.
    *
    * @throws IllegalStateException
    *   as [[PathStateStorage.commitHandoff]]
    */
  def commitCheckpoint(
      c: BlockHeader,
      records: DataSourceBatchUpdate,
      history: Option[DataSourceBatchUpdate] = None
  ): Unit =
    trimIndexAbove(c.number.value)
    // the header download's cursors of a SNAP run this import replaced go no higher than the checkpoint, as for a pivot;
    // `pivot`'s history cutoff (spec 018 C9 d1a) last, so its cursors are the ones that stand
    val clamped = records.and(appState.backfillCursorsAtMost(c.number.value, c.hash.value))
    val withCursors = history.fold(clamped)(clamped.and(_))
    state.commitHandoff(BlockRef(c.hash.value, c.number.value, c.stateRoot.value), Some(withCursors))
