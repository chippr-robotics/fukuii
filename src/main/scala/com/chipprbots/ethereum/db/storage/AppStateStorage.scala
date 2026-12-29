package com.chipprbots.ethereum.db.storage

import java.math.BigInteger

import org.apache.pekko.util.ByteString

import scala.collection.immutable.ArraySeq

import com.chipprbots.ethereum.chainspec.DatadirChainRecord
import com.chipprbots.ethereum.chainspec.GenesisHash
import com.chipprbots.ethereum.chainspec.StoredDatadirRecord
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.AppStateStorage.*
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.utils.Hex

/** This class is used to store app state variables Key: see AppStateStorage.Keys Value: stored string value
  */
class AppStateStorage(val dataSource: DataSource) extends TransactionalKeyValueStorage[Key, Value]:

  val namespace: IndexedSeq[Byte] = Namespaces.AppStateNamespace
  def keySerializer: Key => IndexedSeq[Byte] = k =>
    ArraySeq.unsafeWrapArray(k.getBytes(StorageStringCharset.UTF8Charset))

  def keyDeserializer: IndexedSeq[Byte] => Key = k => new String(k.toArray, StorageStringCharset.UTF8Charset)
  def valueSerializer: String => IndexedSeq[Byte] = k =>
    ArraySeq.unsafeWrapArray(k.getBytes(StorageStringCharset.UTF8Charset))
  def valueDeserializer: IndexedSeq[Byte] => String = (valueBytes: IndexedSeq[Byte]) =>
    new String(valueBytes.toArray, StorageStringCharset.UTF8Charset)

  def getBestBlockNumber(): BigInt =
    getBigInt(Keys.BestBlockNumber)

  def getBestBlockInfo(): BlockInfo =
    BlockInfo(
      get(Keys.BestBlockHash).map(v => ByteString(Hex.decode(v))).getOrElse(ByteString.empty),
      getBigInt(Keys.BestBlockNumber)
    )

  def putBestBlockInfo(b: BlockInfo): DataSourceBatchUpdate =
    put(Keys.BestBlockNumber, b.number.toString)
      .and(put(Keys.BestBlockHash, Hex.toHexString(b.hash.toArray)))

  def putBestBlockNumber(bestBlockNumber: BigInt): DataSourceBatchUpdate =
    put(Keys.BestBlockNumber, bestBlockNumber.toString)

  /** The block whose state the position-keyed trie store holds (spec 018 data-model 5.1), or `None` when the datadir
    * has no such anchor. A stored value this build cannot read throws: an unreadable anchor is not an absent one.
    */
  def getStateAnchor(): Option[pathstate.BlockRef] = get(Keys.StateAnchor).map(pathstate.StateAnchor.decode)

  /** The update that sets the state anchor. It belongs in the same batch as the rows it describes, and that batch is
    * written as a move of the state's clock (`pathstate.StateMoveLog.inFlight`), which is why only the path state
    * storage may build it. An anchor written past the clock would leave views of a block the disk no longer holds
    * looking current, and every row they then met would be called corrupt (`AppStateAnchorRatchetSpec`).
    */
  private[storage] def putStateAnchor(block: pathstate.BlockRef): DataSourceBatchUpdate =
    put(Keys.StateAnchor, pathstate.StateAnchor.encode(block))

  /** The layout stamp of this datadir (spec 018 data-model 5.2): present, with the one value this build knows, when its
    * state lives in the position-keyed rows under a state anchor. A datadir of the hash layout has none.
    */
  def getStateLayout(): Option[String] = get(Keys.StateLayout)

  /** The update that stamps the datadir as the unified layout's. It belongs in the batch that first gives the datadir a
    * state anchor, which only the path state storage builds.
    */
  private[storage] def putStateLayout(): DataSourceBatchUpdate =
    put(Keys.StateLayout, pathstate.StateLayout.PathLive2)

  /** The format of the whole database, as it is stored ([[DatabaseFormat]]): written with the genesis. */
  def getDatabaseFormat(): Option[String] = get(Keys.DatabaseFormat)

  /** The height the changeset records have been pruned up to (spec 018 data-model 4.5): every height below it has had
    * its records deleted, or never had one. `None` on a datadir no block has been committed to in place. Whoever reads
    * the records takes one below it for gone, whether or not its bytes are.
    */
  def getChangesetPrunedTo(): Option[BigInt] = get(Keys.StateChangesetPrunedTo).map(BigInt(_))

  /** The removal of everything that says this datadir holds a state on the unified layout: the anchor, the layout stamp
    * and the count of pruned changeset records. The database's format stays: it is not the state's. It belongs in the
    * batch that deletes every row and every record, and nowhere else:
    * [[pathstate.PathStateStorage.destroyStateForNewGenesis]], which only test mode may call.
    */
  private[storage] def removeStateMarks(): DataSourceBatchUpdate =
    update(
      Seq(
        Keys.StateAnchor,
        Keys.StateOrigin,
        Keys.StateLayout,
        Keys.StateChangesetPrunedTo,
        Keys.StateFinalized,
        Keys.StateFollowedHead,
        Keys.StateFault,
        Keys.StateArchive,
        // what an archive waited for its operator's word on: this clear is what the word permitted
        Keys.StateArchiveHold,
        Keys.StateImportIncomplete
      ),
      Nil
    )

  /** The last time this datadir's state was cleared for a sync from scratch (spec 018 C5a), or none. A stored value
    * this build cannot read throws ([[pathstate.StateEscalation.decode]]).
    */
  def getStateEscalationLast(): Option[pathstate.StateEscalation] =
    get(Keys.StateEscalationLast).map(pathstate.StateEscalation.decode)

  /** The branches a proof-of-work node gave its state up for ([[pathstate.GivenUpBranches]]), or none. A stored value
    * this build cannot read throws.
    */
  def getStateEscalationGivenUp(): Set[pathstate.GivenUpBranch] =
    get(Keys.StateEscalationGivenUp).fold(Set.empty[pathstate.GivenUpBranch])(pathstate.GivenUpBranches.decode)

  /** The update an operator ends the loop guard with: every branch given up may be escalated for again. '''At a start
    * only, before anything syncs, and written synced''' (vault, forge): a clear reads the list and writes it back under
    * the state's locks, which this does not take, and an unsynced removal that a kill loses would bring the list back
    * with nothing said.
    */
  def forgetGivenUpBranches(): DataSourceBatchUpdate = remove(Keys.StateEscalationGivenUp)

  /** The update that removes the record of the last escalation: for the operator's switch, and only for a record that
    * cannot be read (the cool-down is counted from one that can).
    */
  def forgetStateEscalationLast(): DataSourceBatchUpdate = remove(Keys.StateEscalationLast)

  /** The branch the sync after an escalation is to take its pivot on ([[pathstate.PivotOnBranch]]), or none. A stored
    * value this build cannot read throws.
    */
  def getPivotOnBranch(): Option[pathstate.PivotOnBranch] =
    get(Keys.PivotOnBranch).map(pathstate.PivotOnBranch.decode)

  def putPivotOnBranch(pivot: pathstate.PivotOnBranch): DataSourceBatchUpdate =
    put(Keys.PivotOnBranch, pathstate.PivotOnBranch.encode(pivot))

  /** The update that ends the requirement: a sync handed off, or the requirement was dropped. */
  def removePivotOnBranch(): DataSourceBatchUpdate = remove(Keys.PivotOnBranch)

  /** The entries of the index by number that a clear still has to delete ([[pathstate.StateResetTrim]]), or none. */
  def getStateResetTrim(): Option[pathstate.StateResetTrim] =
    get(Keys.StateResetTrim).map(pathstate.StateResetTrim.decode)

  /** The highest height the index by number may have an entry at: the best block, and what a sync's header download
    * reached or aimed at.
    */
  def highestIndexedHeight(numberOf: ByteString => Option[BigInt] = _ => None): BigInt =
    Seq(
      getBestBlockNumber(),
      getBackfillBestHeader(),
      getBackfillTarget(),
      getSnapSyncPivotBlock().getOrElse(BigInt(0)),
      // a pivot's header is stored, with its place in the index, before the pivot's number is written down: the
      // target it was fetched for, and the header its hash names, say where (vault)
      getSnapSyncBootstrapTarget().getOrElse(BigInt(0)),
      getSnapSyncPivotHash().flatMap(numberOf).getOrElse(BigInt(0))
    ).max

  /** The update that sets what the header download keeps of its run back to `commonBlock` (B-303; vault): its cursors
    * no higher than it, with the hash of the block there, and no target. Left as they were after a clear for an
    * escalation, the download resumes above the chain that was left and refuses every header of the chain it is to
    * follow, since none stands on the tip it remembers.
    *
    * @param hashAt
    *   the index of blocks by number
    */
  private[storage] def headerCursorsBackTo(
      commonBlock: BigInt,
      hashAt: BigInt => Option[ByteString]
  ): DataSourceBatchUpdate =
    val reached = getBackfillBestHeader().min(commonBlock)
    // a cursor at a height the index has nothing at is no place to go on from: the download begins again (vault)
    val (header, tip) = hashAt(reached) match
      case Some(hash) => (reached, putBackfillBestHeaderHash(hash))
      case None       => (BigInt(0), remove(Keys.BackfillBestHeaderHash))
    putBackfillBestHeader(header)
      .and(tip)
      .and(putBackfillBestBody(getBackfillBestBody().min(header)))
      .and(putBackfillBestReceipt(getBackfillBestReceipt().min(header)))
      .and(update(toRemove = Seq(Keys.BackfillTarget, Keys.BackfillTargetHash), toUpsert = Nil))

  /** The update that holds the next sync to `branch` on the hash layout (B-351): the requirement that it take its pivot
    * on the branch, and the header download's cursors set back to the block under the branch's first one, the block the
    * chains share ([[headerCursorsBackTo]]), as the clear of an escalation writes them for the sync after it on the
    * unified layout (B-307, B-303). Nothing of the index is deleted here: the download writes each height above the
    * common block again from the branch, and the hand-off clears what lies above its pivot.
    *
    * @param hashAt
    *   the index of blocks by number
    */
  def holdTheSyncToTheBranch(
      branch: pathstate.PivotOnBranch,
      hashAt: BigInt => Option[ByteString]
  ): DataSourceBatchUpdate =
    putPivotOnBranch(branch).and(headerCursorsBackTo(branch.number - 1, hashAt))

  /** The update that takes the header download's cursors no higher than the pivot a sync hands off at (spec 018 C5a
    * part 10, forge): an earlier, higher pivot's target left above it would be resumed from where the index no longer
    * has an entry, and download every header again from the genesis, writing entries above the head as it goes. The
    * target stays, at the pivot, so the bodies below it are still backfilled; nothing is written for a cursor at or
    * below it.
    */
  def backfillCursorsAtMost(pivot: BigInt, pivotHash: ByteString): DataSourceBatchUpdate =
    val target =
      if getBackfillTarget() > pivot then putBackfillTarget(pivot).and(putBackfillTargetHash(pivotHash))
      else update(toRemove = Nil, toUpsert = Nil)
    val header =
      if getBackfillBestHeader() > pivot then
        putBackfillBestHeader(pivot)
          .and(putBackfillBestHeaderHash(pivotHash))
          .and(putBackfillBestBody(getBackfillBestBody().min(pivot)))
          .and(putBackfillBestReceipt(getBackfillBestReceipt().min(pivot)))
      else update(toRemove = Nil, toUpsert = Nil)
    target.and(header)

  /** The update that says the entries of [[pathstate.StateResetTrim]] are deleted. Written synced, with
    * [[removeStateResetPending]].
    */
  private[storage] def removeStateResetTrim(): DataSourceBatchUpdate = remove(Keys.StateResetTrim)

  /** The update that records what a clear is to delete of the index by number: with the clear's first batch, and again
    * when an interrupted clear is finished, with the heights a sync has reached since.
    */
  private[storage] def putStateResetTrim(trim: pathstate.StateResetTrim): DataSourceBatchUpdate =
    put(Keys.StateResetTrim, pathstate.StateResetTrim.encode(trim))

  /** Why this datadir's state failed closed, and when, if it did ([[pathstate.StateFaultMark]], B-252). */
  def getStateFault(): Option[String] = get(Keys.StateFault).map(pathstate.StateFaultMark.describe)

  /** The update that records that this datadir's state failed closed. Written synced, as the fault is found. */
  private[storage] def putStateFault(atMillis: Long, why: String): DataSourceBatchUpdate =
    put(Keys.StateFault, pathstate.StateFaultMark.encode(atMillis, why))

  /** Whether a clear of the state was begun and not seen to its end: its rows may be there still, with no anchor over
    * them ([[pathstate.StateResetPending]]).
    */
  def isStateResetPending(): Boolean = get(Keys.StateResetPending).isDefined

  /** The update that says the rows of a cleared state are gone. Written synced, after the range deletes: a synced write
    * makes what was written before it durable with it, so the mark never goes while a delete could be lost.
    */
  private[storage] def removeStateResetPending(): DataSourceBatchUpdate = remove(Keys.StateResetPending)

  /** '''The one batch that begins a clear of the state''' on the unified layout (spec 018 C5a part 3; data-model D.3):
    * for an escalation to a sync from scratch, and for the genesis state cleared as SNAP starts. It belongs to
    * [[pathstate.PathStateStorage.clearForResync]], which writes it synced as a move of the state's clock, and to
    * nothing else.
    *
    * In one write, so that no kill leaves a datadir that says its sync is done over a state with no anchor, or an
    * anchor over rows that are being deleted:
    *   - the sync is no longer done ([[clearSnapSyncDone]], and the flag fast sync left);
    *   - the state's anchor, the block it began at, the finalized block named on it and the height its records were
    *     pruned to are removed. '''The layout marker stays''': the directory is still the unified layout's;
    *   - '''what SNAP keeps of its run is removed''': its pivot, its roots, its progress and resume point, its flags of
    *     a phase done, the files it wrote. Left, a flag that says the accounts are complete over rows that are gone
    *     lets the next run skip them (vault, forge); and the next run starts as on a new datadir, with no repair pass
    *     owed;
    *   - the best block is the genesis again, as on a datadir that has synced nothing. The headers, the bodies and the
    *     index of the chain it had stay: they are of blocks, not of the state;
    *   - for an escalation, '''what is to be deleted of the index of blocks by number'''
    *     ([[pathstate.StateResetTrim]]), and the header download's cursors set back to the block the two chains share
    *     (B-303). The headers, the bodies and the weights of the chain that was left stay, by their hashes: they are of
    *     blocks, and nothing reads them as the chain;
    *   - the escalation, when there is one, the branch it gives the state up for, when it is for one, and the mark that
    *     the rows are still to be deleted. In the same write as the clear: a branch recorded with no clear would never
    *     be escalated for, and a clear with no branch recorded could be repeated for it.
    *
    * @param genesisHash
    *   the hash of the block at height 0, which the best block is set back to
    * @param givenUpFor
    *   on proof of work, the branch the state is given up for: its first block above the block it leaves the chain at.
    *   The list it is added to is read here, and '''a list that cannot be read throws''' before anything is written:
    *   the escalation's guard says no to such a list, so a caller that asked the guard does not get here with one
    */
  private[storage] def stateClearBatch(
      genesisHash: ByteString,
      atMillis: Long,
      escalation: Option[pathstate.StateEscalation],
      givenUpFor: Option[pathstate.GivenUpBranch] = None,
      trim: Option[(pathstate.StateResetTrim, BigInt => Option[ByteString])] = None,
      retry: Option[pathstate.PivotOnBranch] = None
  ): DataSourceBatchUpdate =
    require(givenUpFor.isEmpty || escalation.isDefined, "a branch is given up for by an escalation only")
    require(
      trim.isEmpty || escalation.isDefined || retry.isDefined,
      "the index by number is trimmed by an escalation, or by the sync that is begun again after one"
    )
    require(retry.isEmpty || escalation.isEmpty, "a sync begun again for its branch is no new escalation")
    val marked = escalation.foldLeft(put(Keys.StateResetPending, pathstate.StateResetPending.encode(atMillis))) {
      (batch, last) => batch.and(put(Keys.StateEscalationLast, pathstate.StateEscalation.encode(last)))
    }
    val recorded = givenUpFor.foldLeft(marked) { (batch, branch) =>
      batch.and(
        put(Keys.StateEscalationGivenUp, pathstate.GivenUpBranches.encode(getStateEscalationGivenUp() + branch))
      )
    }
    // B-307: the sync that follows an escalation for a branch takes its pivot on the branch. A clear for no branch
    // ends a requirement an earlier one left: the sync it begins is not bound by it.
    // A sync that is begun again because its headers were of another chain keeps the requirement, as counted.
    val required = retry match
      case Some(counted) => recorded.and(putPivotOnBranch(counted))
      case None =>
        givenUpFor.fold(recorded.and(removePivotOnBranch())) { branch =>
          recorded.and(putPivotOnBranch(pathstate.PivotOnBranch(branch.number, branch.hash)))
        }
    // B-303: what is to be deleted of the index by number is written down here, and the header download's cursors are
    // set back, in the same write as the clear: a kill after it finds both, and deletes the entries at the next start
    val trimmed = trim.foldLeft(required) { case (batch, (above, hashAt)) =>
      batch
        .and(putStateResetTrim(above))
        .and(headerCursorsBackTo(above.commonBlock, hashAt))
    }
    stateClearRemovals(Some(genesisHash)).and(trimmed)

  /** What [[stateClearBatch]] removes and sets back, without its marks: also what the end of an interrupted clear
    * writes again before it deletes the rows ([[pathstate.PathStateStorage.finishPendingClear]]), since a sync that ran
    * between the two with the mark still set has written its own record over rows that are then deleted. Writing it
    * twice changes nothing.
    */
  private[storage] def stateClearRemovals(genesisHash: Option[ByteString]): DataSourceBatchUpdate =
    val removed = update(
      toRemove = Seq(
        Keys.StateAnchor,
        Keys.StateOrigin,
        Keys.StateFinalized,
        Keys.StateFollowedHead,
        Keys.StateChangesetPrunedTo,
        // the offline import that left the state without its undo depth (B-1145): there is no head to undo any more
        Keys.StateImportIncomplete,
        Keys.StateArchive,
        // the fault found in the state goes with it (B-252)
        Keys.StateFault,
        Keys.FastSyncDone,
        Keys.SnapSyncPivotBlock,
        Keys.SnapSyncMinPivotBlock,
        Keys.SnapSyncStateRoot,
        Keys.SnapSyncPivotHash,
        Keys.SnapSyncProgress,
        Keys.SnapAccountResumeCheckpoint,
        Keys.SnapSyncBootstrapTarget,
        Keys.SnapSyncAccountsComplete,
        Keys.SnapSyncStorageComplete,
        Keys.SnapSyncBytecodeComplete,
        Keys.SnapSyncCodeHashesPath,
        Keys.SnapSyncStorageFilePath,
        Keys.SnapSyncStorageFileCount,
        Keys.SnapSyncCodeHashesCount,
        Keys.SnapSyncFinalizedRoot,
        // what was owed or done for a state that is gone: a checkpoint import half made (left, the next sync takes
        // the datadir for one that owes a repair pass), the recoveries after a sync, the code scan, and the count
        // and the height of the times regular sync was stuck on it
        Keys.CheckpointImportInProgress,
        Keys.BytecodeRecoveryDone,
        Keys.StorageRecoveryDone,
        Keys.RecoveryProgress,
        Keys.SnapCodeScanOwed,
        Keys.RegularSyncStuckResnaps,
        Keys.RegularSyncStuckBaseline
      ),
      toUpsert = Nil
    )
    val bestIsTheGenesis = genesisHash.fold(removed)(hash => removed.and(putBestBlockInfo(BlockInfo(hash, 0))))
    clearSnapSyncDone().and(bestIsTheGenesis)

  /** The finalized block as the consensus client last named it with a fork choice this node followed (spec 018 C4d part
    * 1): what retention keeps above, and what a move of the head must not reverse, across a restart. `None` before one
    * was named, and on a datadir of the hash layout.
    */
  def getStateFinalized(): Option[pathstate.FinalizedBlock] =
    get(Keys.StateFinalized).map(pathstate.FinalizedBlock.decode)

  /** The update that sets [[getStateFinalized]]. It belongs in the batch of the move of the head that follows the fork
    * choice that named the block, which only the path state storage builds: a fork choice that was refused names
    * nothing.
    */
  private[storage] def putStateFinalized(block: pathstate.FinalizedBlock): DataSourceBatchUpdate =
    put(Keys.StateFinalized, pathstate.FinalizedBlock.encode(block))

  /** The block the last move of the head that a consensus client's fork choice asked for left the head on (B-1177), by
    * its hash; `None` before one was made. While it is the head, the consensus layer put the head there and may take it
    * back to an ancestor; a head an import took past it is not one the consensus layer set.
    *
    * Every batch of such a move names the block that batch ends on, with the anchor: so it holds across a restart, and
    * for a move stopped between two batches, whose fork choice is then made again.
    *
    * An addition to format 1 that raises no number (data-model 4.4): a build that does not know the key reads nothing
    * else differently, and one that finds it stale or absent keeps the head until a fork choice to it is followed.
    */
  def getStateFollowedHead(): Option[ByteString] =
    get(Keys.StateFollowedHead).map(v => ByteString(org.bouncycastle.util.encoders.Hex.decode(v)))

  /** The update that sets [[getStateFollowedHead]]. It belongs in the batches of a fork choice's move of the head. */
  def putStateFollowedHead(hash: ByteString): DataSourceBatchUpdate =
    put(Keys.StateFollowedHead, org.bouncycastle.util.encoders.Hex.toHexString(hash.toArray))

  /** The block this datadir's state on the unified layout began at (spec 018 plan.md "C4b: the move core"): its
    * genesis, or the block a sync or an imported checkpoint left the state of. No state before it was ever here, so no
    * move of the head goes below it. `None` on a datadir of the hash layout, and on one whose anchor was made before
    * this was kept.
    */
  def getStateOrigin(): Option[pathstate.BlockRef] = get(Keys.StateOrigin).map(pathstate.StateAnchor.decode)

  /** The update that sets [[getStateOrigin]]. It belongs in the batch that gives the datadir a state anchor where it
    * had none, which only the path state storage builds.
    */
  private[storage] def putStateOrigin(block: pathstate.BlockRef): DataSourceBatchUpdate =
    put(Keys.StateOrigin, pathstate.StateAnchor.encode(block))

  /** The update that moves [[getChangesetPrunedTo]]. It belongs in the batch that deletes the records below it, which
    * is the canonical commit's.
    */
  private[storage] def putChangesetPrunedTo(height: BigInt): DataSourceBatchUpdate =
    put(Keys.StateChangesetPrunedTo, height.toString)

  /** The offline chain import that wrote blocks with no changeset record and has not yet given the head back its undo
    * depth ([[pathstate.StateImportIncomplete]], B-1145), or none.
    */
  def getStateImportIncomplete(): Option[pathstate.StateImportIncomplete] =
    get(Keys.StateImportIncomplete).map(pathstate.StateImportIncomplete.decode)

  /** The updates that set and remove [[getStateImportIncomplete]]. Each belongs in the batch of the block that makes it
    * so, which only the path state storage builds.
    */
  private[storage] def putStateImportIncomplete(mark: pathstate.StateImportIncomplete): DataSourceBatchUpdate =
    put(Keys.StateImportIncomplete, pathstate.StateImportIncomplete.encode(mark))
  private[storage] def removeStateImportIncomplete(): DataSourceBatchUpdate = remove(Keys.StateImportIncomplete)

  /** The lowest block whose state the history of this archive serves ([[pathstate.ArchiveStart]], B-1149), or none on a
    * datadir that keeps no history.
    */
  def getArchiveStart(): Option[pathstate.ArchiveStart] = get(Keys.StateArchive).map(pathstate.ArchiveStart.decode)

  /** The updates that set and remove [[getArchiveStart]], which only the path state storage builds. */
  private[storage] def putArchiveStart(start: pathstate.ArchiveStart): DataSourceBatchUpdate =
    put(Keys.StateArchive, pathstate.ArchiveStart.encode(start))
  private[storage] def removeArchiveStart(): DataSourceBatchUpdate = remove(Keys.StateArchive)

  /** Why this archive stopped and waits for its operator ([[pathstate.ArchiveHold]], B-1149), while it does. A value
    * that cannot be read throws, and is to be taken for a hold.
    */
  def getArchiveHold(): Option[pathstate.ArchiveHold] = get(Keys.StateArchiveHold).map(pathstate.ArchiveHold.decode)

  /** The updates that set and remove [[getArchiveHold]]: [[com.chipprbots.ethereum.blockchain.sync.ArchiveHolds]]'s,
    * which commits them synced. A clear of the state removes it as well ([[stateClearRemovals]]).
    */
  def putArchiveHold(hold: pathstate.ArchiveHold): DataSourceBatchUpdate =
    put(Keys.StateArchiveHold, pathstate.ArchiveHold.encode(hold))
  def removeArchiveHold(): DataSourceBatchUpdate = remove(Keys.StateArchiveHold)

  /** Whether fast sync finished on this node. Fast sync was removed and nothing in the node sets this flag any more; a
    * database that fast sync completed earlier still carries it. `SyncController` reads it in two places: to tell a
    * stranded fast sync from a finished one, and, with SNAP on and not done, to send a node where fast sync finished
    * and SNAP has no stake (accounts not complete, saved pivot not the best block) to regular sync instead of SNAP. Its
    * recovery paths clear it.
    */
  def isFastSyncDone(): Boolean =
    get(Keys.FastSyncDone).exists(_.toBoolean)

  def fastSyncDone(): DataSourceBatchUpdate =
    put(Keys.FastSyncDone, true.toString)

  def clearFastSyncDone(): DataSourceBatchUpdate =
    remove(Keys.FastSyncDone)

  def getEstimatedHighestBlock(): BigInt =
    getBigInt(Keys.EstimatedHighestBlock)

  def putEstimatedHighestBlock(n: BigInt): DataSourceBatchUpdate =
    put(Keys.EstimatedHighestBlock, n.toString)

  def getSyncStartingBlock(): BigInt =
    getBigInt(Keys.SyncStartingBlock)

  def putSyncStartingBlock(n: BigInt): DataSourceBatchUpdate =
    put(Keys.SyncStartingBlock, n.toString)

  private def getBigInt(key: Key): BigInt =
    get(key).map(BigInt(_)).getOrElse(BigInt(BigInteger.ZERO))

  /** Get the bootstrap pivot block number (highest bootstrap checkpoint)
    * @return
    *   Bootstrap pivot block number, or 0 if not set
    */
  def getBootstrapPivotBlock(): BigInt =
    getBigInt(Keys.BootstrapPivotBlock)

  /** Get the bootstrap pivot block hash (highest bootstrap checkpoint)
    * @return
    *   Bootstrap pivot block hash, or empty ByteString if not set
    */
  def getBootstrapPivotBlockHash(): ByteString =
    get(Keys.BootstrapPivotBlockHash).map(v => ByteString(Hex.decode(v))).getOrElse(ByteString.empty)

  /** Store the bootstrap pivot block info (number and hash of highest bootstrap checkpoint)
    * @param number
    *   The block number of the highest bootstrap checkpoint
    * @param hash
    *   The block hash of the highest bootstrap checkpoint
    */
  def putBootstrapPivotBlock(number: BigInt, hash: ByteString): DataSourceBatchUpdate =
    put(Keys.BootstrapPivotBlock, number.toString)
      .and(put(Keys.BootstrapPivotBlockHash, Hex.toHexString(hash.toArray)))

  /** Check if SNAP sync has completed
    * @return
    *   true if SNAP sync is done, false otherwise
    */
  def isSnapSyncDone(): Boolean =
    get(Keys.SnapSyncDone).exists(_.toBoolean)

  /** Mark SNAP sync as completed
    * @return
    *   DataSourceBatchUpdate for committing
    */
  def snapSyncDone(): DataSourceBatchUpdate =
    put(Keys.SnapSyncDone, true.toString)

  /** Clear the SNAP-sync-done flag. Used by the regular-sync stuck escape valve to force a SNAP re-sync from a recent
    * pivot when post-SNAP regular sync hits permanently-unfetchable state nodes (e.g., stuck many blocks behind
    * canonical tip with no peer able to serve our parent stateRoot).
    *
    * The heal invariant marker goes in the same write (spec 022 D7): every caller re-enters SNAP on state that regular
    * sync has written to, or that was found wanting (a stuck import, a failed hand-off, `clearDoneOnStart`), so what is
    * present there is not vouched for any more. Here, so that no caller can forget it.
    *
    * The audit's clean anchor and its place go with it (spec 022 T053): a re-SNAP can land on the same pivot, and a
    * clean pass of the state it replaced says nothing of the state it writes.
    */
  def clearSnapSyncDone(): DataSourceBatchUpdate =
    update(toRemove = Seq(Keys.SnapSyncDone, Keys.SnapHealInvariant, Keys.SnapAuditCleanAnchor), toUpsert = Nil)
      .and(SnapSyncProgressStorage.forgetAudit(dataSource))

  // ========================================
  // Heal invariant marker (spec 022 D7, data-model.md "Invariant marker")
  // ========================================

  /** Whether the marker stands: "everything present here was written under present implies complete". It does NOT mean
    * complete. A value of another version does not stand.
    */
  def hasSnapHealInvariant(): Boolean =
    get(Keys.SnapHealInvariant).contains(SnapHealInvariantVersion)

  /** Whether a marker of any version is there. What decides a removal: nothing vouches for what this binary writes
    * under another version's rule, so that marker goes as this version's does. Only "it stands" looks at the version.
    */
  def isSnapHealInvariantPresent(): Boolean =
    get(Keys.SnapHealInvariant).isDefined

  /** Stamp the marker. One write with the removal of the checkpoint key, since the stamp means whatever an interrupted
    * import left has been repaired. Commit with `commitSync` (T042).
    */
  def stampSnapHealInvariant(): DataSourceBatchUpdate =
    update(
      toRemove = Seq(Keys.CheckpointImportInProgress),
      toUpsert = Seq(Keys.SnapHealInvariant -> SnapHealInvariantVersion)
    )

  /** Remove the marker. Commit with `commitSync` (T042). */
  def clearSnapHealInvariant(): DataSourceBatchUpdate =
    remove(Keys.SnapHealInvariant)

  /** Why this datadir's next finalisation may not claim that no account's bytecode is missing, if it may not (spec 022
    * T050a, data-model.md "Invariant marker"). The walk reads no code, so only the recovery scan can settle this.
    */
  def getSnapCodeScanOwed(): Option[String] =
    get(Keys.SnapCodeScanOwed)

  /** What is present is not vouched for and the code scan is owed: the marker goes and `reason` is recorded, in one
    * write. Commit with `commitSync`.
    */
  def markSnapCodeScanOwed(reason: String): DataSourceBatchUpdate =
    update(toRemove = Seq(Keys.SnapHealInvariant), toUpsert = Seq(Keys.SnapCodeScanOwed -> reason))

  /** The finalisation that withholds `bytecodeRecoveryDone` takes this with it: from there the flag carries the debt.
    */
  def clearSnapCodeScanOwed(): DataSourceBatchUpdate =
    remove(Keys.SnapCodeScanOwed)

  /** What the last clean background-audit pass covered (spec 022 decision 7): the SNAP pivot, or
    * [[AppStateStorage.AuditNoPivot]] on a node with no pivot. A pass is owed when this differs from the current one.
    */
  def getSnapAuditCleanAnchor(): Option[String] =
    get(Keys.SnapAuditCleanAnchor)

  def putSnapAuditCleanAnchor(anchor: String): DataSourceBatchUpdate =
    put(Keys.SnapAuditCleanAnchor, anchor)

  /** What a clean pass records now, and what [[isSnapAuditOwed]] compares with: this datadir's SNAP pivot. A
    * checkpoint-synced node sets the done flags and no pivot, so it has the fixed value.
    */
  def snapAuditAnchor(): String =
    getSnapSyncPivotBlock().fold(AppStateStorage.AuditNoPivot)(_.toString)

  /** #1692: owe this datadir one more full audit pass, once. Before the fix, pruning on a store SNAP or a checkpoint
    * filled could delete a node another position still used, and a clean pass the audit finished earlier says nothing
    * of a hole that appeared after it. So the clean anchor goes, with the audit's place and its record of bad entries
    * (a pass resumed from before the upgrade would skip what it had already walked), and the key that says this was
    * done goes in the same write: a crash leaves all of it or none, and a start that finds the key owes no more. True
    * when it forced a pass.
    */
  def forceAuditPassOnce(): Boolean =
    if get(Keys.SnapAuditForcedOnce).isDefined then false
    else
      update(
        toRemove = Seq(Keys.SnapAuditCleanAnchor),
        toUpsert = Seq(Keys.SnapAuditForcedOnce -> RefCountsMarkerValue)
      ).and(SnapSyncProgressStorage.forgetAudit(dataSource)).commitSync()
      true

  /** Owes this datadir one more full audit pass: the clean anchor goes, with the audit's place and its record of bad
    * entries, in one write for the caller to commit (with the writes it belongs with, if any). Unlike
    * [[forceAuditPassOnce]] it leaves no once-only key: it is what the offline fault-injection tool (`fukuii cli
    * state-fault-inject --owe-audit`, spec 018 T257) uses, so that a datadir whose audit has run clean is audited again
    * after faults are put into it. The audit runs only for a node that finished SNAP or a checkpoint
    * ([[isSnapSyncDone]]); the tool refuses otherwise.
    */
  def oweAuditPass(): DataSourceBatchUpdate =
    update(toRemove = Seq(Keys.SnapAuditCleanAnchor), toUpsert = Nil)
      .and(SnapSyncProgressStorage.forgetAudit(dataSource))

  /** A node SNAP or a checkpoint finished owes one clean pass per anchor, and one pass of any kind while a recovery
    * flag is down: a flag says a pass ran, and the audit is what pays it (decision 14), so with the anchor matching and
    * a flag down, as after a bulk recovery that left it, nothing else would. A node that never finished either owes
    * none.
    */
  def isSnapAuditOwed(): Boolean =
    isSnapSyncDone() &&
      (!getSnapAuditCleanAnchor().contains(snapAuditAnchor()) || !isBytecodeRecoveryDone() || !isStorageRecoveryDone())

  /** The running or interrupted checkpoint import, `<state root hex>:<start ms>`, if any. While it is here the datadir
    * is pre-invariant, whatever else it holds.
    */
  def getCheckpointImportInProgress(): Option[String] =
    get(Keys.CheckpointImportInProgress)

  /** A checkpoint import is about to write: the importer writes parent-first, so a present node can sit over an absent
    * child until it ends. The marker goes in the same write, so no crash can leave it standing over that. Commit with
    * `commitSync`, before the first node (T042).
    *
    * The audit's clean anchor and its place go too: every checkpoint import has the same anchor, so nothing else would
    * say the state is new (spec 022 T053).
    */
  def beginCheckpointImport(
      stateRoot: ByteString,
      startMs: Long,
      archiveId: Option[ByteString] = None
  ): DataSourceBatchUpdate =
    update(
      // #1692: the stamp goes in the same write as the first node, on any scheme: until the import ends, counts are
      // partial, and a kill leaves it absent. A hash-layout import that succeeds restores it in its final batch when it
      // stood before (B-377: format version 2 counts every occurrence, as block import does); nothing else does.
      // #1654: the importer stores the archive's weight for the checkpoint block, trusted and not derived from
      // genesis, so the chain-weight marker goes too; `ChainWeightReconcile` checks it once the headers below are in.
      toRemove = Seq(Keys.SnapHealInvariant, Keys.SnapAuditCleanAnchor, Keys.RefCountsExact, Keys.ChainWeightInvariant),
      // the archive's id rides in the same write (spec 018 E.1, "A failed or killed import"): a start that finds the key
      // set records that archive as refused, and the id is not otherwise known to it
      toUpsert = Seq(
        Keys.CheckpointImportInProgress ->
          (Seq(Hex.toHexString(stateRoot.toArray), startMs.toString) ++ archiveId.map(id =>
            Hex.toHexString(id.toArray)
          ))
            .mkString(":")
      )
    ).and(SnapSyncProgressStorage.forgetAudit(dataSource))

  /** The id of the archive the running or interrupted import was reading (keccak of its header block), when the key
    * names it: a key an earlier release wrote is `<root>:<start ms>` and names none.
    */
  def getCheckpointImportArchive(): Option[ByteString] =
    getCheckpointImportInProgress()
      .map(_.split(':'))
      .filter(_.length >= 3)
      .flatMap(parts => scala.util.Try(ByteString(Hex.decode(parts(2)))).toOption)
      .filter(_.length == AppStateStorage.CheckpointArchiveIdBytes)

  /** The archives this node refused to import, most recent last (spec 018 E.1, "no retry"; the key is
    * `checkpoint.import.refused`, comma-separated hex ids). It is not among [[stateClearRemovals]]: the clear that
    * follows a refusal must not forget it, or the next start would run the same archive again over the SNAP run that
    * the refusal fell back to.
    */
  def getRefusedCheckpointArchives(): Seq[ByteString] =
    get(Keys.CheckpointImportRefused).toSeq
      .flatMap(_.split(','))
      .filter(_.nonEmpty)
      .flatMap(id => scala.util.Try(ByteString(Hex.decode(id))).toOption)

  def isCheckpointArchiveRefused(id: ByteString): Boolean = getRefusedCheckpointArchives().contains(id)

  /** Records `id` as refused, keeping the last [[AppStateStorage.MaxRefusedCheckpointArchives]]. Commit with
    * `commitSync`.
    */
  def recordRefusedCheckpoint(id: ByteString): DataSourceBatchUpdate =
    val kept =
      (getRefusedCheckpointArchives().filterNot(_ == id) :+ id).takeRight(AppStateStorage.MaxRefusedCheckpointArchives)
    put(Keys.CheckpointImportRefused, kept.map(k => Hex.toHexString(k.toArray)).mkString(","))

  /** `id` is no longer refused: an import of it, which the operator asked for, succeeded. */
  def forgetRefusedCheckpoint(id: ByteString): DataSourceBatchUpdate =
    val kept = getRefusedCheckpointArchives().filterNot(_ == id)
    if kept.isEmpty then remove(Keys.CheckpointImportRefused)
    else put(Keys.CheckpointImportRefused, kept.map(k => Hex.toHexString(k.toArray)).mkString(","))

  /** The import that failed for a reason that is not its archive's content is not to be recorded as refused by the next
    * start (B-384): the key keeps its root and its start, and loses the archive's id. Commit with `commitSync`.
    */
  def forgetCheckpointImportArchive(): DataSourceBatchUpdate =
    getCheckpointImportInProgress() match
      case Some(key) => put(Keys.CheckpointImportInProgress, key.split(':').take(2).mkString(":"))
      case None      => update(Seq.empty, Seq.empty)

  /** The import's CRC checked: it goes in the batch that writes the import's done flags. */
  def endCheckpointImport(): DataSourceBatchUpdate =
    remove(Keys.CheckpointImportInProgress)

  /** Whether CF `g` has had its one-time clear (spec 022 D6). */
  def isHealingFrontierRetired(): Boolean =
    get(Keys.SnapHealFrontierRetired).exists(_.toBoolean)

  /** The one-time clear of CF `g` is done. Commit with `commitSync`. */
  def markHealingFrontierRetired(): DataSourceBatchUpdate =
    put(Keys.SnapHealFrontierRetired, true.toString)

  /** Whether this datadir's genesis was first stored by a binary that writes under the invariant, so that no older
    * binary's state can be in it unless a sync's own keys say so (see `HealInvariant.isEmpty`).
    */
  def isDatadirCreatedUnderInvariant(): Boolean =
    get(Keys.SnapHealDatadirCreated).contains(SnapHealDatadirCreatedVersion)

  /** The genesis has just been stored for the first time. */
  def markDatadirCreatedUnderInvariant(): DataSourceBatchUpdate =
    put(Keys.SnapHealDatadirCreated, SnapHealDatadirCreatedVersion)

  // ========================================
  // Whether basic pruning may delete by reference count (#1692)
  // ========================================
  //
  // A node's count is the number of positions that emitted it. Block import emits once per position, so its counts are
  // exact. A writer that skips a node already present (SNAP heal and resume, the checkpoint importer, an old fast sync)
  // leaves counts too low, and pruning then deletes a node another position still uses. So prune deletes no trie node
  // unless this datadir has been exact since it was created, on either scheme. One key says so: the genesis write sets
  // it, when the genesis counts every position, and nothing sets it again. It is taken away, in a synced write before
  // the first write that could count a node short: a Hash SNAP start, a checkpoint import, and a Path publish of a
  // hand-off that is not clean. Counts can go negative, so a stamp set again after a stretch without pruning could meet
  // a live node at zero in a death row. A datadir an older binary made has no stamp, and keeps every trie node.

  /** Whether the stamp "every count here is exact" stands. Only the genesis write sets it (see [[markDatadirCreated]]).
    */
  def hasRefCountsExact(): Boolean =
    get(Keys.RefCountsExact).contains(RefCountsMarkerValue)

  /** The stamp, for the write that stores the genesis. */
  def markRefCountsExact(): DataSourceBatchUpdate =
    put(Keys.RefCountsExact, RefCountsMarkerValue)

  /** Take the stamp away. Commit with `commitSync`, before the first node a de-duplicating writer puts in. */
  def clearRefCountsExact(): DataSourceBatchUpdate =
    remove(Keys.RefCountsExact)

  /** The write that follows a datadir's genesis being stored for the first time: who created it, the database's format
    * ([[DatabaseFormat]]), and, when `countsExact`, that its counts are exact. One write, so a crash cannot leave one
    * without the other. `countsExact` is what the genesis load says (`GenesisDataLoader.countsExact`): a genesis that
    * puts a shared subtree under two accounts counts it once, and its datadir is left unstamped. A crash between the
    * genesis and this write leaves a datadir with no stamp, which only costs it the reclaiming of dead nodes.
    *
    * It also sets the chain-weight marker (#1654): the only stored weight is the genesis's own difficulty, and import
    * derives every later one from its parent. A crash before this write costs one `ChainWeightReconcile` pass.
    */
  def markDatadirCreated(countsExact: Boolean): DataSourceBatchUpdate =
    val created = markDatadirCreatedUnderInvariant()
      .and(markChainWeightInvariant())
      .and(put(Keys.DatabaseFormat, DatabaseFormat.Current.toString))
    if countsExact then created.and(markRefCountsExact()) else created

  // ========================================
  // Stored chain weights (#1654)
  // ========================================
  //
  // Fork choice compares stored weights (`ConsensusImpl.importToNewBranch`, `BlockQueue`), so one weight that does not
  // follow from its parent's is a jump that every fork branching below it is weighed across. The marker says there is
  // none: every stored weight on the canonical chain is the genesis weight plus the difficulties of the blocks after
  // genesis up to it, as import writes it (parent + difficulty). It is set by the genesis write, by a SNAP hand-off that
  // began on an exact chain and ends on an exact pivot weight (`ChainWeightReconcile.atSnapHandOff`), and by
  // `ChainWeightReconcile` once it has checked or repaired every
  // canonical weight. It is taken away by a SNAP start (the pivot carries an estimate until the headers reach it), a
  // checkpoint import (the archive's weight is trusted, not derived), an operator seed, and any estimate written over a
  // weight. A datadir an older binary made has no marker, and gets one reconcile pass.

  /** Whether every stored canonical weight is the genesis weight plus the difficulties up to its block. */
  def hasChainWeightInvariant(): Boolean =
    get(Keys.ChainWeightInvariant).contains(ChainWeightInvariantVersion)

  def markChainWeightInvariant(): DataSourceBatchUpdate =
    put(Keys.ChainWeightInvariant, ChainWeightInvariantVersion)

  def clearChainWeightInvariant(): DataSourceBatchUpdate =
    remove(Keys.ChainWeightInvariant)

  /** Set at a SNAP start that found the marker standing (or a datadir with no header above genesis), and kept across
    * restarts of that SNAP: only then may its hand-off set the marker again (`ChainWeightReconcile.atSnapHandOff`).
    * Removed at the hand-off and at any regular-sync start.
    */
  def isChainWeightSnapPending(): Boolean =
    get(Keys.ChainWeightSnapPending).contains(ChainWeightInvariantVersion)

  def markChainWeightSnapPending(): DataSourceBatchUpdate =
    put(Keys.ChainWeightSnapPending, ChainWeightInvariantVersion)

  def clearChainWeightSnapPending(): DataSourceBatchUpdate =
    remove(Keys.ChainWeightSnapPending)

  /** The chain this datadir was made for and the fork schedule it was last opened with (spec 024 DC-6): all three keys,
    * or none on a datadir from before spec 024. Kept across a state clear: the chain does not change with it.
    */
  def getDatadirChainRecord(): Option[StoredDatadirRecord] =
    for
      key <- get(Keys.ChainSpecChainKey)
      genesis <- get(Keys.ChainSpecGenesisHash)
      schedule <- get(Keys.ChainSpecForkSchedule)
    yield StoredDatadirRecord(key, genesis, schedule)

  /** The three keys in one batch; commit it with `commitSync`, so a crash cannot leave a record half written. */
  def putDatadirChainRecord(r: DatadirChainRecord): DataSourceBatchUpdate =
    update(
      Nil,
      Seq(
        Keys.ChainSpecChainKey -> r.chainKey,
        Keys.ChainSpecGenesisHash -> GenesisHash.render(r.genesisHash),
        Keys.ChainSpecForkSchedule -> r.renderedSchedule
      )
    )

  /** The role this datadir was made for (spec 023 data-model §4), a [[com.chipprbots.ethereum.utils.Role]] key; none on
    * a datadir from before spec 023 S2. Kept across a state clear, as the chain record is.
    */
  def getFleetRole(): Option[String] = get(Keys.FleetRole)

  /** Commit it with `commitSync`, as the chain record. */
  def putFleetRole(roleKey: String): DataSourceBatchUpdate = put(Keys.FleetRole, roleKey)

  /** Whether this datadir is fenced (spec 023 data-model §4, `fleet.fenced`): an ingest node that starts with it comes
    * up `Fenced`, with no import, no export and no Engine API listener, until `POST /lifecycle/unfence`. Kept across a
    * state clear, as the role is.
    */
  def isFenced(): Boolean = get(Keys.FleetFenced).isDefined

  /** When the fence's marker was written, in epoch milliseconds; none when the datadir is not fenced. A value this
    * build cannot read throws: an unreadable marker is not an absent one, and a node that took it for absent would
    * import.
    */
  def fencedAt(): Option[Long] = get(Keys.FleetFenced).map(_.toLong)

  /** The fence's step 7 (spec 023 contracts/admin-api.md): one write, synced (`commitSync`), the last step of a fence,
    * so that a crash before it restarts unfenced. Writes no other key.
    */
  def setFenced(nowMillis: Long): Unit = put(Keys.FleetFenced, nowMillis.toString).commitSync()

  /** The unfence's first step: the marker removed in one synced write. A datadir with none is left as it is. */
  def clearFenced(): Unit = remove(Keys.FleetFenced).commitSync()

  /** `ChainWeightReconcile`'s saved place, in its own encoding (`ChainWeightReconcile.Progress`). */
  def getChainWeightReconcileProgress(): Option[String] =
    get(Keys.ChainWeightReconcileProgress)

  def putChainWeightReconcileProgress(encoded: String): DataSourceBatchUpdate =
    put(Keys.ChainWeightReconcileProgress, encoded)

  def removeChainWeightReconcileProgress(): DataSourceBatchUpdate =
    remove(Keys.ChainWeightReconcileProgress)

  /** True when SNAP sync has started but has not yet completed — i.e., the node is mid-SNAP.
    *
    * In this state `AppStateStorage.bestBlock` is set to the pivot block number whose header is stored, but the full
    * block body is never persisted, and headers 0..pivot don't exist either. Phase-5 DB consistency checks must skip:
    * they would see "best block hash not in block storage" and falsely conclude the DB is corrupt.
    *
    * Signals "in progress" when any of these keys are set AND `SnapSyncDone` isn't:
    *   - `SnapSyncPivotBlock` / `SnapSyncStateRoot` — set as soon as the pivot is chosen (before the account-range
    *     actor starts persisting `SnapSyncProgress`). The early-window scenario between pivot selection and the first
    *     progress write is exactly the one Bug 28 hit.
    *   - `SnapSyncProgress` — set after the first AccountRangeProgress message is received.
    *
    * `isSnapSyncDone` wins over all of these; once SNAP completes we transition out of the partial state even if
    * pivot/root records remain from the last run.
    */
  def isSnapSyncInProgress(): Boolean =
    !isSnapSyncDone() && (
      getSnapSyncPivotBlock().isDefined ||
        getSnapSyncStateRoot().isDefined ||
        getSnapSyncProgress().isDefined ||
        getSnapAccountResumeCheckpoint().isDefined
    )

  /** Check if bytecode recovery scan has completed (Bug 20 hardening) */
  def isBytecodeRecoveryDone(): Boolean =
    get(Keys.BytecodeRecoveryDone).exists(_.toBoolean)

  /** Mark bytecode recovery as completed */
  def bytecodeRecoveryDone(): DataSourceBatchUpdate =
    put(Keys.BytecodeRecoveryDone, true.toString)

  /** Mark bytecode recovery as NOT done, so the next start's recovery scan runs (or resumes). Written when block import
    * finds contract code missing and escalates to a bulk bytecode recovery: whatever happens next, a node that stops
    * part-way must not come back believing its bytecode is complete.
    */
  def clearBytecodeRecoveryDone(): DataSourceBatchUpdate =
    put(Keys.BytecodeRecoveryDone, false.toString)

  /** How many bulk bytecode recoveries (triggered by block import) have finished with the triggering code still
    * missing. Persisted so that a code no peer serves stops costing a full trie scan on every restart.
    */
  def bulkBytecodeRecoveryFailures(): Int =
    get(Keys.BulkBytecodeRecoveryFailures).flatMap(v => scala.util.Try(v.toInt).toOption).getOrElse(0)

  def putBulkBytecodeRecoveryFailures(count: Int): DataSourceBatchUpdate =
    put(Keys.BulkBytecodeRecoveryFailures, count.toString)

  /** H3: SNAP re-syncs regular sync has asked for in a row, with no block imported in between. Read by SyncController's
    * `RegularSyncStuck` handler, which waits before a re-SNAP from the third on.
    */
  def regularSyncStuckResnaps(): Int =
    get(Keys.RegularSyncStuckResnaps).flatMap(v => scala.util.Try(v.toInt).toOption).getOrElse(0)

  /** H3: the best block an import is measured from: the best block at the last `RegularSyncStuck` that did not re-SNAP
    * at once, or where the first regular sync after a re-SNAP started. `None` while a re-SNAP runs (its pivot is not an
    * import), and when nothing was ever stuck.
    */
  def resnapBaseline(): Option[BigInt] =
    get(Keys.RegularSyncStuckBaseline).flatMap(v => scala.util.Try(BigInt(v)).toOption)

  /** The count and its baseline, in one batch, so a restart never finds one without the other. */
  def putRegularSyncStuck(count: Int, baseline: Option[BigInt]): DataSourceBatchUpdate =
    val counted = put(Keys.RegularSyncStuckResnaps, count.toString)
    baseline.fold(counted.and(remove(Keys.RegularSyncStuckBaseline)))(b =>
      counted.and(put(Keys.RegularSyncStuckBaseline, b.toString))
    )

  /** Check if storage recovery scan has completed (Bug 20 hardening) */
  def isStorageRecoveryDone(): Boolean =
    get(Keys.StorageRecoveryDone).exists(_.toBoolean)

  /** Mark storage recovery as completed */
  def storageRecoveryDone(): DataSourceBatchUpdate =
    put(Keys.StorageRecoveryDone, true.toString)

  /** Mark storage recovery as NOT done, so the next start's recovery scan runs. Written when a finalisation withholds
    * it (spec 022 T050a): a datadir SNAP has been through before can hold `true` from that cycle.
    */
  def clearStorageRecoveryDone(): DataSourceBatchUpdate =
    put(Keys.StorageRecoveryDone, false.toString)

  // ========================================
  // Resumable recovery scan progress
  // ========================================
  //
  // The post-SNAP recovery scan walks the full state trie to find missing bytecode/storage. On a
  // large chain (ETC ~86M accounts) that scan runs for hours, and an OOM/restart used to discard
  // ALL of it — the next startup re-scanned from account 0. These methods persist per-shard
  // progress (which shards are done) together with the gaps found so far, so a restart resumes from
  // the last completed shard. The whole progress is one value under one key, so a shard's
  // completion and its found-gaps always commit atomically — a crash can't desync them.

  /** Persist recovery-scan progress (completed shards + accumulated gaps). One atomic value. */
  def putRecoveryProgress(progress: RecoveryProgress): DataSourceBatchUpdate =
    put(Keys.RecoveryProgress, RecoveryProgress.serialize(progress))

  /** Read persisted recovery-scan progress, or None if absent or unparseable (a torn/corrupt write degrades to a fresh
    * scan rather than a silently-incomplete gap set).
    */
  def getRecoveryProgress(): Option[RecoveryProgress] =
    get(Keys.RecoveryProgress).flatMap(RecoveryProgress.deserialize)

  /** Tag-validated read: returns persisted progress ONLY if it was recorded for the same scan root and shard fanout. A
    * pivot/finalized-root change or a partition reconfig makes prior shard indices meaningless, so a tag mismatch is
    * treated as "no progress" — forcing a correct fresh scan instead of trusting stale, possibly-incomplete state.
    */
  def getRecoveryProgressFor(scanRoot: ByteString, shardCount: Int): Option[RecoveryProgress] =
    getRecoveryProgress().filter(p => p.scanRoot == scanRoot && p.shardCount == shardCount)

  /** Clear persisted recovery progress. Called once recovery completes so the next startup starts clean. */
  def clearRecoveryProgress(): DataSourceBatchUpdate =
    remove(Keys.RecoveryProgress)

  /** Atomically mark BOTH recovery scans done AND clear the resumable checkpoint, in a single batch.
    *
    * The combined recovery driver calls this once the single-pass scan + gap download finishes. Doing it as one atomic
    * write closes the crash window that separate commits would open: there is never a restart that sees a done-flag set
    * with a stale checkpoint still lingering, nor a cleared checkpoint with the done-flag unset (→ a needless full
    * re-scan). Either the whole "recovery is finished and the checkpoint is gone" fact is durable, or none of it is.
    */
  def recoveryDone(): DataSourceBatchUpdate =
    put(Keys.BytecodeRecoveryDone, true.toString)
      .and(put(Keys.StorageRecoveryDone, true.toString))
      .and(remove(Keys.RecoveryProgress))

  /** Get the SNAP sync pivot block number
    * @return
    *   SNAP sync pivot block number, or None if not set
    */
  def getSnapSyncPivotBlock(): Option[BigInt] =
    get(Keys.SnapSyncPivotBlock).map(BigInt(_))

  /** Store the SNAP sync pivot block number
    * @param pivotBlock
    *   The block number to use as the pivot for SNAP sync
    * @return
    *   DataSourceBatchUpdate for committing
    */
  def putSnapSyncPivotBlock(pivotBlock: BigInt): DataSourceBatchUpdate =
    put(Keys.SnapSyncPivotBlock, pivotBlock.toString)

  /** The lowest block SNAP may take as its pivot, set when the node was found stranded by an interrupted fast sync: the
    * best block that fast sync reached has no state behind it, so a pivot at or below it would pass for "already
    * synced". Persisted so a restart before SNAP commits a pivot keeps the floor; cleared once SNAP finalizes.
    */
  def getSnapSyncMinPivotBlock(): Option[BigInt] =
    get(Keys.SnapSyncMinPivotBlock).map(BigInt(_))

  def putSnapSyncMinPivotBlock(minPivotBlock: BigInt): DataSourceBatchUpdate =
    put(Keys.SnapSyncMinPivotBlock, minPivotBlock.toString)

  def clearSnapSyncMinPivotBlock(): DataSourceBatchUpdate =
    remove(Keys.SnapSyncMinPivotBlock)

  /** Get the SNAP sync state root hash
    * @return
    *   SNAP sync state root hash, or None if not set
    */
  def getSnapSyncStateRoot(): Option[ByteString] =
    get(Keys.SnapSyncStateRoot).map(v => ByteString(Hex.decode(v)))

  /** Store the SNAP sync state root hash
    * @param stateRoot
    *   The state root hash for SNAP sync
    * @return
    *   DataSourceBatchUpdate for committing
    */
  def putSnapSyncStateRoot(stateRoot: ByteString): DataSourceBatchUpdate =
    put(Keys.SnapSyncStateRoot, Hex.toHexString(stateRoot.toArray))

  /** The hash of the header the SNAP pivot was taken from: written in the same batch as `SnapSyncPivotBlock` and
    * `SnapSyncStateRoot` wherever a pivot is committed. Finalisation compares it with the header the validated header
    * download holds at the pivot's number. Absent on a datadir whose pivot was committed before this key existed, and
    * where the committed pivot's header could not be identified; finalisation then compares the state root only.
    */
  def getSnapSyncPivotHash(): Option[ByteString] =
    get(Keys.SnapSyncPivotHash).map(v => ByteString(Hex.decode(v)))

  def putSnapSyncPivotHash(hash: ByteString): DataSourceBatchUpdate =
    put(Keys.SnapSyncPivotHash, Hex.toHexString(hash.toArray))

  def removeSnapSyncPivotHash(): DataSourceBatchUpdate =
    remove(Keys.SnapSyncPivotHash)

  /** Get the SNAP sync progress (optional - for progress persistence across restarts)
    *
    * NOTE: This is infrastructure for future use. Currently not integrated into SNAPSyncController. Integration is
    * planned to enable resumable SNAP sync after process restarts.
    *
    * This method retrieves a JSON representation of the SNAP sync progress. The JSON format is flexible and not tied to
    * any specific case class structure, allowing for evolution of the progress format over time without breaking
    * compatibility.
    *
    * Example JSON format:
    * ```json
    * {
    *   "phase": "AccountRangeSync",
    *   "accountsSynced": 1000,
    *   "bytecodesDownloaded": 50,
    *   "storageSlotsSynced": 200,
    *   "nodesHealed": 10
    * }
    * ```
    *
    * @return
    *   Optional JSON string if progress has been saved, None otherwise
    */
  def getSnapSyncProgress(): Option[String] =
    get(Keys.SnapSyncProgress)

  /** Store the SNAP sync progress (optional - for progress persistence across restarts)
    *
    * NOTE: This is infrastructure for future use. Currently not integrated into SNAPSyncController. Integration is
    * planned to enable resumable SNAP sync after process restarts.
    *
    * This method stores a JSON representation of the SNAP sync progress. The JSON format is flexible and allows the
    * caller to determine what fields to include. This design provides forward/backward compatibility as the progress
    * tracking evolves.
    *
    * @param progressJson
    *   JSON string representation of the sync progress
    * @return
    *   DataSourceBatchUpdate for committing
    */
  def putSnapSyncProgress(progressJson: String): DataSourceBatchUpdate =
    put(Keys.SnapSyncProgress, progressJson)

  /** Versioned account-phase resume checkpoint (JSON, see `snap.AccountResumeCheckpoint`): per-range cursors, the root
    * and pivot they were downloaded against, and the contract task files (paths + entry counts) that hold the
    * storage/bytecode work derived from every account below those cursors. Stored under a fixed key — NOT keyed by the
    * state root — so a process restart that picks a fresh pivot still finds it.
    */
  def getSnapAccountResumeCheckpoint(): Option[String] =
    get(Keys.SnapAccountResumeCheckpoint)

  def putSnapAccountResumeCheckpoint(json: String): DataSourceBatchUpdate =
    put(Keys.SnapAccountResumeCheckpoint, json)

  def removeSnapAccountResumeCheckpoint(): DataSourceBatchUpdate =
    remove(Keys.SnapAccountResumeCheckpoint)

  /** Get the target block number for SNAP sync bootstrap via regular sync. This is used when SNAP sync requires a
    * minimum number of blocks to start.
    * @return
    *   Target block number for bootstrap, or None if not set
    */
  def getSnapSyncBootstrapTarget(): Option[BigInt] =
    get(Keys.SnapSyncBootstrapTarget).map(BigInt(_))

  /** Store the target block number for SNAP sync bootstrap. Regular sync will sync to this block number before
    * transitioning to SNAP sync.
    * @param targetBlock
    *   The block number to reach before starting SNAP sync
    * @return
    *   DataSourceBatchUpdate for chaining
    */
  def putSnapSyncBootstrapTarget(targetBlock: BigInt): DataSourceBatchUpdate =
    put(Keys.SnapSyncBootstrapTarget, targetBlock.toString)

  /** Clear the SNAP sync bootstrap target (called after transition to SNAP sync)
    * @return
    *   DataSourceBatchUpdate for chaining
    */
  def clearSnapSyncBootstrapTarget(): DataSourceBatchUpdate =
    update(toRemove = Seq(Keys.SnapSyncBootstrapTarget), toUpsert = Nil)

  /** Check if SNAP sync account download phase has completed. Used to skip account re-download on process restart
    * during bytecode/storage phase.
    */
  def isSnapSyncAccountsComplete(): Boolean =
    get(Keys.SnapSyncAccountsComplete).exists(_.toBoolean)

  /** Mark SNAP sync account download as complete (or incomplete on full restart). */
  def putSnapSyncAccountsComplete(complete: Boolean): DataSourceBatchUpdate =
    put(Keys.SnapSyncAccountsComplete, complete.toString)

  /** Check if SNAP sync storage download phase has completed. Used to skip storage re-download on restart. */
  def isSnapSyncStorageComplete(): Boolean =
    get(Keys.SnapSyncStorageComplete).exists(_.toBoolean)

  /** Mark SNAP sync storage download as complete (or incomplete on full restart). */
  def putSnapSyncStorageComplete(complete: Boolean): DataSourceBatchUpdate =
    put(Keys.SnapSyncStorageComplete, complete.toString)

  /** Check if SNAP sync bytecode download phase has completed. Used to skip bytecode re-download on restart. */
  def isSnapSyncBytecodeComplete(): Boolean =
    get(Keys.SnapSyncBytecodeComplete).exists(_.toBoolean)

  /** Mark SNAP sync bytecode download as complete (or incomplete on full restart). */
  def putSnapSyncBytecodeComplete(complete: Boolean): DataSourceBatchUpdate =
    put(Keys.SnapSyncBytecodeComplete, complete.toString)

  /** Get the persisted path to the unique codeHashes file for bytecode sync recovery. */
  def getSnapSyncCodeHashesPath(): Option[String] =
    get(Keys.SnapSyncCodeHashesPath)

  /** Persist the path to the unique codeHashes file so bytecode sync can resume after restart. */
  def putSnapSyncCodeHashesPath(path: String): DataSourceBatchUpdate =
    put(Keys.SnapSyncCodeHashesPath, path)

  /** Entry count the codeHashes file held when it was finalized. Lets recovery tell an empty-by-design file (count 0)
    * from a lost one. `None` for legacy data persisted before the count existed, or after a reset.
    */
  def getSnapSyncCodeHashesCount(): Option[Long] =
    get(Keys.SnapSyncCodeHashesCount).filter(_.nonEmpty).flatMap(_.toLongOption)

  /** Persist the codeHashes file entry count; an empty string clears it. */
  def putSnapSyncCodeHashesCount(count: Option[Long]): DataSourceBatchUpdate =
    put(Keys.SnapSyncCodeHashesCount, count.fold("")(_.toString))

  /** Entry count the contract storage-task file held when it was finalized (see [[getSnapSyncCodeHashesCount]]). */
  def getSnapSyncStorageFileCount(): Option[Long] =
    get(Keys.SnapSyncStorageFileCount).filter(_.nonEmpty).flatMap(_.toLongOption)

  /** Persist the storage-task file entry count; an empty string clears it. */
  def putSnapSyncStorageFileCount(count: Option[Long]): DataSourceBatchUpdate =
    put(Keys.SnapSyncStorageFileCount, count.fold("")(_.toString))

  /** Get the persisted path to the contract storage file for storage sync recovery. */
  def getSnapSyncStorageFilePath(): Option[String] =
    get(Keys.SnapSyncStorageFilePath)

  /** Persist the path to the contract storage file so storage sync can resume after restart. */
  def putSnapSyncStorageFilePath(path: String): DataSourceBatchUpdate =
    put(Keys.SnapSyncStorageFilePath, path)

  /** Get the finalized account trie root hash produced by finalizeTrie(). This may differ from the pivot block header's
    * stateRoot after pivot refreshes.
    */
  def getSnapSyncFinalizedRoot(): Option[ByteString] =
    get(Keys.SnapSyncFinalizedRoot).map(v => ByteString(Hex.decode(v)))

  /** Store the finalized account trie root hash from finalizeTrie(). */
  def putSnapSyncFinalizedRoot(root: ByteString): DataSourceBatchUpdate =
    put(Keys.SnapSyncFinalizedRoot, Hex.toHexString(root.toArray))

  // ========================================
  // Background chain backfill cursors (#1169)
  // ========================================
  //
  // After SNAP completes, `ChainDownloader` continues to backfill genesis→pivot in the background
  // (#1162). If the node is killed mid-backfill we want regular sync to come back up immediately
  // and *also* resume backfill from where it stopped. These cursors give us:
  //
  //   1. A fast skip-to-current path on resume (no full binary search across the chain).
  //   2. A predicate (`needsBackfillResume`) for `SyncController.start()` to decide whether to
  //      spawn a standalone `ChainDownloader` alongside regular sync.
  //
  // Three separate cursors because `ChainDownloader` writes headers, bodies, and receipts on
  // independent commit paths — they don't all advance in lockstep and must be tracked
  // separately. The header cursor is updated atomically with its `storeBlockHeader` commit (one
  // write batch, headers validated and stored strictly in order) so a crash mid-write never
  // leaves it ahead of the data on disk. Bodies and receipts are fetched by several peers
  // concurrently and can complete out of order, so their cursors instead mean "every block at or
  // below this number has its body/receipts stored" and are advanced by a separate
  // contiguous-prefix scan AFTER each store commit (`ChainDownloader.advanceBodyCursor` /
  // `advanceReceiptCursor`, #33) rather than bundled atomically with the store itself — but the
  // scan only ever advances over what it has just verified is on disk, so the same
  // never-ahead-of-data guarantee holds by construction, not by a single write batch.
  //
  // "The scan only ever advances over what it has just verified" is a claim about how FAR the scan trusts
  // itself to advance — it does NOT mean a header existing at some number N is by itself evidence that 1..N
  // are all present. `PivotHeaderBootstrap` (running(), Fetched branch) stores a SNAP pivot header directly,
  // with no cursor update and nothing underneath it yet, so `getBlockHeaderByNumber` can return `Some` for a
  // block far above a genuine gap. Neither the header cursor above nor a header existing at a high number
  // implies contiguity below it (forge's ETC review of 43d1c3eee, Defect 9) — `ChainDownloader.
  // findBestStoredHeader`'s own rebuild walk is what actually verifies the contiguous prefix (its own
  // sequential, header-by-header check, independent of the cursor or the binary search that seeds it) and
  // clamps `bestHeaderNumber` to the last confirmed-contiguous block rather than trusting an isolated header.

  /** Highest backfill target the node was working toward when it last saved progress. Set when `ChainDownloader`
    * starts; cleared after `Done` so future startups don't spuriously resume.
    */
  def getBackfillTarget(): BigInt =
    getBigInt(Keys.BackfillTarget)

  def putBackfillTarget(target: BigInt): DataSourceBatchUpdate =
    put(Keys.BackfillTarget, target.toString)

  /** Highest header number whose `storeBlockHeader` commit has succeeded via `ChainDownloader`'s OWN sequential fetch
    * path specifically — not merely "the highest block number with a header on disk from any source". A pivot header
    * stored by `PivotHeaderBootstrap` doesn't advance this cursor and can leave a genuine gap beneath it;
    * `ChainDownloader.findBestStoredHeader` accounts for that with its own contiguity walk rather than trusting this
    * value (or a higher header found by its binary search) blindly.
    */
  def getBackfillBestHeader(): BigInt =
    getBigInt(Keys.BackfillBestHeader)

  def putBackfillBestHeader(n: BigInt): DataSourceBatchUpdate =
    put(Keys.BackfillBestHeader, n.toString)

  /** Hash of the header at `BackfillBestHeader`, the tip of the header chain `ChainDownloader` stored: written in the
    * same batch as the cursor whenever the download stores headers. The download continues from this header, and SNAP
    * finalisation finds the downloaded chain's header at the pivot from it by parent hash, so neither depends on the
    * number→hash index, which other writers (the pivot bootstrap) also update. A value that does not name a stored
    * header at the cursor's height is stale; readers check that. Absent on a datadir whose headers were stored before
    * this key existed.
    */
  def getBackfillBestHeaderHash(): Option[ByteString] =
    get(Keys.BackfillBestHeaderHash).map(v => ByteString(Hex.decode(v)))

  def putBackfillBestHeaderHash(hash: ByteString): DataSourceBatchUpdate =
    put(Keys.BackfillBestHeaderHash, Hex.toHexString(hash.toArray))

  /** Hash of the header `ChainDownloader` stored at its target block (`BackfillTarget`, the SNAP pivot), written in the
    * batch that stores it. SNAP finalisation reads the downloaded chain's header at the pivot from it, without walking
    * back from the tip; readers check the header's number. Removed when the download starts again from genesis.
    */
  def getBackfillTargetHash(): Option[ByteString] =
    get(Keys.BackfillTargetHash).map(v => ByteString(Hex.decode(v)))

  def putBackfillTargetHash(hash: ByteString): DataSourceBatchUpdate =
    put(Keys.BackfillTargetHash, Hex.toHexString(hash.toArray))

  def removeBackfillTargetHash(): DataSourceBatchUpdate =
    remove(Keys.BackfillTargetHash)

  /** Highest block number N such that every block from the history floor to N has a `storeBlockBody` commit on disk — a
    * verified contiguous prefix (`ChainDownloader.advanceBodyCursor`, #33), not merely the highest individual body that
    * has ever been stored (bodies land out of order across concurrent peers). May lag the header cursor. The floor is
    * the recorded history cutoff ([[historyFloor]], spec 018 C9 d4), 1 with none: with none recorded this is "every
    * block from 1 to N", as it always was.
    *
    * "Every block from the floor to N" is only as trustworthy as the header cursor it walks against:
    * `advanceBodyCursor` checks a block's body via its header, so a gap in the HEADERS themselves (see
    * `getBackfillBestHeader`'s doc) bounds how far this can validly advance too, not just how far bodies happen to be
    * fetched.
    *
    * Read as `max(stored, floor - 1)` (V-B5): a value written before the cutoff was recorded (a pre-C9a datadir, a
    * point set mid-backfill, a key removed by [[clearBackfillCursors]]) must not send the backfill below the floor.
    */
  def getBackfillBestBody(): BigInt =
    atTheFloor(getBigInt(Keys.BackfillBestBody))

  /** Stores `max(floor - 1, n)` (V-B5): no writer of the cursor (a reset to 0, a rewind, a repair's re-arm, a clear's
    * set-back) puts it below the history floor.
    */
  def putBackfillBestBody(n: BigInt): DataSourceBatchUpdate =
    put(Keys.BackfillBestBody, atTheFloor(n).toString)

  /** Highest block number N such that every block from the history floor to N has a `storeReceipts` commit on disk — a
    * verified contiguous prefix (`ChainDownloader.advanceReceiptCursor`, #33), not merely the highest individual
    * receipt set that has ever been stored. May lag the body cursor. Floored on read and write as
    * [[getBackfillBestBody]].
    *
    * Same header-contiguity caveat as `getBackfillBestBody`'s doc: this cursor's own scan is only as trustworthy as the
    * headers it checks against.
    */
  def getBackfillBestReceipt(): BigInt =
    atTheFloor(getBigInt(Keys.BackfillBestReceipt))

  def putBackfillBestReceipt(n: BigInt): DataSourceBatchUpdate =
    put(Keys.BackfillBestReceipt, atTheFloor(n).toString)

  /** `max(n, floor - 1)`: a body or receipt cursor never names a block below the one under the history floor. */
  private def atTheFloor(n: BigInt): BigInt = n.max(historyFloor - 1)

  /** The history cutoff this datadir recorded (spec 018 C9, decisions 1 and 3): the first block whose body and receipts
    * it keeps, and the hash that identifies it. Written at start when a cutoff is configured (and, with `pivot`, at the
    * hand-off), always with the cursors raised in the same batch ([[recordHistoryCutoff]]). Kept with `none` too: a
    * datadir does not fetch back what it did not keep. Not among [[stateClearRemovals]] (V-W5): it survives an
    * escalation's clear.
    */
  def getHistoryCutoff(): Option[history.HistoryCutoff] =
    get(Keys.HistoryCutoff).map(history.HistoryCutoff.decode)

  /** The first block the backfill fetches and stores bodies and receipts for (spec 018 C9 d4): the recorded cutoff, or
    * 0 when none is recorded (`none` on a datadir that never had one).
    */
  def historyFloor: BigInt = getHistoryCutoff().fold(BigInt(0))(_.number)

  /** The write that records `cutoff`, with the body and receipt cursors raised to `cutoff - 1` in the same batch (V-B5:
    * every write that records a cutoff raises them). The cursors are written as stored values, not read through the
    * floor, so the batch is right whatever cutoff was recorded before it.
    */
  def recordHistoryCutoff(cutoff: history.HistoryCutoff): DataSourceBatchUpdate =
    val under = cutoff.number - 1
    put(Keys.HistoryCutoff, cutoff.encode)
      .and(put(Keys.BackfillBestBody, getBigInt(Keys.BackfillBestBody).max(under).toString))
      .and(put(Keys.BackfillBestReceipt, getBigInt(Keys.BackfillBestReceipt).max(under).toString))

  /** The write that records a cutoff at a hand-off at `pivot` (spec 018 C9 d1a), for the hand-off's own batch, after
    * its other cursor writes: the body and receipt cursors are no higher than the pivot and no lower than the block
    * under the cutoff (V-B5), whatever an earlier write of the same batch set.
    */
  def recordPivotCutoff(cutoff: history.HistoryCutoff, pivot: BigInt): DataSourceBatchUpdate =
    val under = cutoff.number - 1
    def cursor(key: String): String = getBigInt(key).min(pivot).max(under).toString
    put(Keys.HistoryCutoff, cutoff.encode)
      .and(put(Keys.BackfillBestBody, cursor(Keys.BackfillBestBody)))
      .and(put(Keys.BackfillBestReceipt, cursor(Keys.BackfillBestReceipt)))

  @volatile private var historyPolicyInForce: history.HistoryPolicy = history.HistoryPolicy.KeepAll

  /** The history policy this run resolved at start ([[history.HistoryStartup]]), `none` until then: what a SNAP
    * hand-off and a checkpoint import read to know whether to record the pivot as the cutoff. Not stored: a datadir
    * keeps its recorded cutoff, and the mode is the operator's for each run.
    */
  def historyPolicy: history.HistoryPolicy = historyPolicyInForce

  def setHistoryPolicy(policy: history.HistoryPolicy): Unit = historyPolicyInForce = policy

  /** Clear all backfill cursors + target. A full reset — no code currently calls this on the "backfill just finished,
    * still-alive downloader may run again" path (see `removeBackfillTarget`); this remains for a genuine fresh-start
    * reset (e.g. a future admin/debug entry point).
    */
  def clearBackfillCursors(): DataSourceBatchUpdate =
    update(
      toRemove = Seq(
        Keys.BackfillTarget,
        Keys.BackfillBestHeader,
        Keys.BackfillBestHeaderHash,
        Keys.BackfillTargetHash,
        Keys.BackfillBestBody,
        Keys.BackfillBestReceipt
      ),
      toUpsert = Nil
    )

  /** Remove only the backfill target, leaving the header/body/receipt cursors in place. `needsBackfillResume()`
    * short-circuits to `false` as soon as `getBackfillTarget() <= 0`, so this alone is sufficient to tell a FRESH
    * startup "no backfill to resume" — the same signal `clearBackfillCursors()` gave.
    *
    * `ChainDownloader.checkCompletion` uses this instead of `clearBackfillCursors()` on `Done` (a bug Forge's ETC
    * review of the #33 follow-up found, ETC mainnet scale): `SNAPSyncController` keeps the downloader alive after
    * `Done` and can send it `UpdateTarget` on a later pivot refresh, landing in `idle()`'s handler, which calls
    * `findBestStoredHeader()` again. That rebuild trusts the header/body/receipt cursors as a floor to avoid re-walking
    * everything already confirmed on disk (#33) — deleting them on every completion meant that floor reset to 0 every
    * time, so the SAME already-backfilled range (potentially the whole chain) got walked from scratch on every single
    * pivot refresh. Leaving the three cursors at their completed values means the next `findBestStoredHeader()` call
    * only walks the NEW incremental range above them.
    */
  def removeBackfillTarget(): DataSourceBatchUpdate =
    remove(Keys.BackfillTarget)

  /** `history.earliest` (spec 018 C9, decision 6): the lowest block from which every block to the head has its body and
    * its receipts, written only where that is proven: by the batch of a backfill's last cursor, by a checkpoint
    * import's final batch (its block + 1), or once at start ([[history.HistoryRange.Live.deriveAtStart]]). Read by
    * [[history.HistoryRange.lowestHeld]], never alone. Not among [[stateClearRemovals]] (spec 018 T303, V-W5): a SNAP
    * pivot's record guards it through the cursors instead. A number in decimal; text after a `:` is reserved for the
    * hash a later writer may add, and is ignored here.
    */
  def getHistoryEarliest(): Option[BigInt] =
    get(Keys.HistoryEarliest).map { v =>
      val number = v.takeWhile(_ != ':')
      scala.util
        .Try(BigInt(number))
        .toOption
        .filter(_ >= 0)
        .getOrElse(throw new IllegalStateException(s"AppState ${Keys.HistoryEarliest} is not a block number: '$v'"))
    }

  def putHistoryEarliest(number: BigInt): DataSourceBatchUpdate =
    require(number >= 0, s"${Keys.HistoryEarliest} is a block number, not $number")
    put(Keys.HistoryEarliest, number.toString)

  /** `history.earliest` as the end of a prune writes it (spec 018 C9 d5 (c), decision 6): `<number>:0x<hash>`, the hash
    * that of the cutoff block the prune ran to. The hash is the positive record that ''everything below the number was
    * pruned'' ([[getHistoryPrunedTo]]), which a marker with no hash ([[putHistoryEarliest]]'s) never says.
    */
  def putHistoryEarliest(number: BigInt, hash: ByteString): DataSourceBatchUpdate =
    require(number >= 0, s"${Keys.HistoryEarliest} is a block number, not $number")
    require(hash.length == 32, s"${Keys.HistoryEarliest}'s hash is 32 bytes, not ${hash.length}")
    put(Keys.HistoryEarliest, s"$number:0x${Hex.toHexString(hash.toArray)}")

  /** The hash `history.earliest` carries, if the marker was written by a prune ([[putHistoryEarliest]] with a hash). */
  def getHistoryEarliestHash(): Option[ByteString] =
    get(Keys.HistoryEarliest).flatMap { v =>
      Option.when(v.contains(':'))(v.dropWhile(_ != ':').drop(1)).flatMap(history.HistoryPolicy.parseHash)
    }

  /** The block below which a completed prune deleted every body, receipt and transaction-index row: the number of
    * `history.earliest` when it carries a hash. A marker with no hash (a backfill's, a checkpoint import's) says only
    * that blocks from it are held, and is no such record.
    */
  def getHistoryPrunedTo(): Option[BigInt] =
    getHistoryEarliestHash().flatMap(_ => getHistoryEarliest())

  /** `history.prune.cursor` (spec 018 C9 d5): the next block the prune visits, written in the batch of the deletes that
    * end at the block before it. Present from the prune's intent until its end write.
    */
  def getHistoryPruneCursor(): Option[BigInt] =
    get(Keys.HistoryPruneCursor).map(v =>
      scala.util
        .Try(BigInt(v))
        .toOption
        .filter(_ >= 1)
        .getOrElse(throw new IllegalStateException(s"AppState ${Keys.HistoryPruneCursor} is not a block number: '$v'"))
    )

  def putHistoryPruneCursor(next: BigInt): DataSourceBatchUpdate =
    require(next >= 1, s"${Keys.HistoryPruneCursor} is at least 1: the genesis body is never pruned, not $next")
    put(Keys.HistoryPruneCursor, next.toString)

  def removeHistoryPruneCursor(): DataSourceBatchUpdate = remove(Keys.HistoryPruneCursor)

  /** `history.compaction.pending` (spec 018 C9 d5 (d)): the next slice of the compaction a prune owes, as `<namespace
    * index>:<slice>`. Set with the prune's intent, advanced by each compacted slice and removed after the last; never
    * set without a prune.
    */
  def getHistoryCompactionPending(): Option[history.CompactionSlice] =
    get(Keys.HistoryCompactionPending).map(history.CompactionSlice.decode)

  def putHistoryCompactionPending(next: history.CompactionSlice): DataSourceBatchUpdate =
    put(Keys.HistoryCompactionPending, next.encode)

  def removeHistoryCompactionPending(): DataSourceBatchUpdate = remove(Keys.HistoryCompactionPending)

  /** `history.txindex.tail` (spec 018 C9 d10): the first block whose transactions are in the index `l`, while a window
    * is set. None: every held block is indexed.
    */
  def getHistoryTxIndexTail(): Option[BigInt] =
    get(Keys.HistoryTxIndexTail).map(v =>
      scala.util
        .Try(BigInt(v))
        .toOption
        .filter(_ >= 0)
        .getOrElse(throw new IllegalStateException(s"AppState ${Keys.HistoryTxIndexTail} is not a block number: '$v'"))
    )

  def putHistoryTxIndexTail(tail: BigInt): DataSourceBatchUpdate =
    require(tail >= 0, s"${Keys.HistoryTxIndexTail} is a block number, not $tail")
    put(Keys.HistoryTxIndexTail, tail.toString)

  def removeHistoryTxIndexTail(): DataSourceBatchUpdate = remove(Keys.HistoryTxIndexTail)

  @volatile private var txIndexWindowValue: BigInt = BigInt(0)

  /** `fukuii.history.transactions` (spec 018 C9 d10): how many recent blocks keep their transactions in the index; 0 is
    * every held block. Set once at start from the configuration, before any writer runs; read by the backfill's body
    * store (no `l` rows below `head - W`) and by the un-indexer. Held here for the same reason as [[historyRange]]: one
    * per datadir, which every writer shares.
    */
  def txIndexWindow: BigInt = txIndexWindowValue

  def setTxIndexWindow(window: BigInt): Unit =
    require(window >= 0, s"fukuii.history.transactions is not negative: $window")
    txIndexWindowValue = window

  /** The range of history this datadir holds, as its readers see it at send time (spec 018 C9, decisions 6 and 8). One
    * per AppState, so every reader and writer of the node shares it; built on first use.
    */
  lazy val historyRange: history.HistoryRange.Live = new history.HistoryRange.Live(this)

  /** True iff SNAP is done AND a backfill target was previously persisted AND any of the three cursors is below the
    * target. `SyncController.start()` uses this to spawn a standalone `ChainDownloader` alongside regular sync.
    */
  def needsBackfillResume(): Boolean =
    // the body and receipt cursors are read through the history floor: below it nothing is to be resumed (spec 018 C9 d4)
    if !isSnapSyncDone() then false
    else
      val target = getBackfillTarget()
      if target <= 0 then false
      else
        getBackfillBestHeader() < target ||
        getBackfillBestBody() < target ||
        getBackfillBestReceipt() < target

object AppStateStorage:
  type Key = String
  type Value = String

  /** The value of `snap.heal.invariant`. A later version of the rule writes another, and older marks do not stand. 3:
    * version 2 stamped an empty datadir and then downloaded with spec 022's H0 and H1 still open, so its mark says less
    * than this one's (research R-5d). 4: this version is the first reader that skips a walk on the marker's word, and a
    * run of an earlier jar can have lost track with its marker standing, so a version 3 mark costs one walk (research
    * R-5g).
    */
  val SnapHealInvariantVersion: Value = "4"

  /** An archive's id is keccak of its header block (spec 018 E.1). */
  val CheckpointArchiveIdBytes: Int = 32

  /** How many refused archives are remembered: the bound of the record, oldest dropped first. */
  val MaxRefusedCheckpointArchives: Int = 32

  /** The value of `snap.heal.datadirCreated`. Apart from the marker's: it says who created the datadir, and that did
    * not change with version 4. A datadir with an older value counts as not empty.
    */
  val SnapHealDatadirCreatedVersion: Value = "3"

  /** [[getSnapAuditCleanAnchor]]'s value on a node with no SNAP pivot. */
  val AuditNoPivot: Value = "no-pivot"

  /** The value of `state.refcounts.exact` and `snap.heal.auditForcedOnce`: the keys say it by being there. */
  val RefCountsMarkerValue: Value = "1"

  /** The value of `chain.weight.invariant` (#1654). A later rule writes another, and older marks do not stand. */
  val ChainWeightInvariantVersion: Value = "1"

  object Keys:
    val BestBlockNumber = "BestBlockNumber"
    val BestBlockHash = "BestBlockHash"
    val FastSyncDone = "FastSyncDone"
    val EstimatedHighestBlock = "EstimatedHighestBlock"
    val SyncStartingBlock = "SyncStartingBlock"
    val BootstrapPivotBlock = "BootstrapPivotBlock"
    val BootstrapPivotBlockHash = "BootstrapPivotBlockHash"
    val SnapSyncDone = "SnapSyncDone"
    val SnapSyncPivotBlock = "SnapSyncPivotBlock"
    val SnapSyncMinPivotBlock = "SnapSyncMinPivotBlock"
    val SnapSyncStateRoot = "SnapSyncStateRoot"
    val SnapSyncPivotHash = "SnapSyncPivotHash"
    val SnapSyncProgress = "SnapSyncProgress"
    val SnapAccountResumeCheckpoint = "SnapAccountResumeCheckpoint"
    val SnapSyncBootstrapTarget = "SnapSyncBootstrapTarget"
    val BytecodeRecoveryDone = "BytecodeRecoveryDone"
    val BulkBytecodeRecoveryFailures = "BulkBytecodeRecoveryFailures"
    val RegularSyncStuckResnaps = "RegularSyncStuckResnaps"
    val RegularSyncStuckBaseline = "RegularSyncStuckBaseline"
    val StorageRecoveryDone = "StorageRecoveryDone"
    val RecoveryProgress = "RecoveryProgress"
    val SnapSyncAccountsComplete = "SnapSyncAccountsComplete"
    val SnapSyncStorageComplete = "SnapSyncStorageComplete"
    val SnapSyncBytecodeComplete = "SnapSyncBytecodeComplete"
    val SnapSyncCodeHashesPath = "SnapSyncCodeHashesPath"
    val SnapSyncStorageFilePath = "SnapSyncStorageFilePath"
    val SnapSyncStorageFileCount = "SnapSyncStorageFileCount"
    val SnapSyncCodeHashesCount = "SnapSyncCodeHashesCount"
    val SnapSyncFinalizedRoot = "SnapSyncFinalizedRoot"
    val BackfillTarget = "BackfillTarget"
    val BackfillBestHeader = "BackfillBestHeader"
    val BackfillBestHeaderHash = "BackfillBestHeaderHash"
    val BackfillTargetHash = "BackfillTargetHash"
    val BackfillBestBody = "BackfillBestBody"
    val BackfillBestReceipt = "BackfillBestReceipt"
    val HistoryEarliest = "history.earliest"
    val HistoryCutoff = "history.cutoff"
    val HistoryPruneCursor = "history.prune.cursor"
    val HistoryCompactionPending = "history.compaction.pending"
    val HistoryTxIndexTail = "history.txindex.tail"
    val SnapHealInvariant = "snap.heal.invariant"
    val CheckpointImportInProgress = "checkpoint.import.inProgress"
    val CheckpointImportRefused = "checkpoint.import.refused"
    val SnapHealFrontierRetired = "snap.heal.frontierRetired"
    val SnapHealDatadirCreated = "snap.heal.datadirCreated"
    val SnapCodeScanOwed = "snap.heal.codeScanOwed"
    val SnapAuditCleanAnchor = "snap.heal.auditCleanAnchor"
    val SnapAuditForcedOnce = "snap.heal.auditForcedOnce"
    val RefCountsExact = "state.refcounts.exact"
    val StateAnchor = com.chipprbots.ethereum.db.storage.pathstate.StateAnchor.Key
    val StateOrigin = "state.origin"
    val StateFinalized = "state.finalized"
    val StateFollowedHead = "state.followed-head"
    val StateEscalationLast = com.chipprbots.ethereum.db.storage.pathstate.StateEscalation.Key
    val StateEscalationGivenUp = com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranches.Key
    val StateResetPending = com.chipprbots.ethereum.db.storage.pathstate.StateResetPending.Key
    val StateFault = com.chipprbots.ethereum.db.storage.pathstate.StateFaultMark.Key
    val StateImportIncomplete = com.chipprbots.ethereum.db.storage.pathstate.StateImportIncomplete.Key
    val StateArchive = com.chipprbots.ethereum.db.storage.pathstate.ArchiveStart.Key
    val StateArchiveHold = com.chipprbots.ethereum.db.storage.pathstate.ArchiveHold.Key
    val StateResetTrim = com.chipprbots.ethereum.db.storage.pathstate.StateResetTrim.Key
    val PivotOnBranch = com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch.Key
    val StateChangesetPrunedTo = "state.changeset.pruned-to"
    val DatabaseFormat = com.chipprbots.ethereum.db.storage.DatabaseFormat.Key
    val StateLayout = com.chipprbots.ethereum.db.storage.pathstate.StateLayout.Key
    val ChainWeightInvariant = "chain.weight.invariant"
    val ChainWeightReconcileProgress = "chain.weight.reconcileProgress"
    val ChainWeightSnapPending = "chain.weight.snapPending"
    val ChainSpecChainKey = "chain.spec.chainKey"
    val ChainSpecGenesisHash = "chain.spec.genesisHash"
    val ChainSpecForkSchedule = "chain.spec.forkSchedule"
    // spec 023 data-model §4: the role the datadir was made for, beside 024's chain record
    val FleetRole = "fleet.role"
    // spec 023 data-model §4: the durable fence of an ingest node, epoch milliseconds of the fence's marker write
    val FleetFenced = "fleet.fenced"
