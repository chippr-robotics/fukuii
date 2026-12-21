package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import scala.util.control.NonFatal

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.db.storage.pruning.PruneSupport
import com.chipprbots.ethereum.mpt.NodesKeyValueStorage
import com.chipprbots.ethereum.utils.Logger

import encoding.*

/** This class helps to deal with two problems regarding MptNodes storage: 1) Define a way to delete ones that are no
  * longer needed but allow rollbacks to be performed 2) Avoids removal of nodes that can be used in different trie
  * branches because the hash is the same
  *
  * To deal with (1) when a node is no longer needed, block number alongside with a stored node snapshot is saved so it
  * can be restored in case of rollback.
  *
  * In order to solve (2), before saving a node, it's wrapped with the number of references it has.
  *
  * Using this storage will change data to be stored in nodeStorage in two ways (and it will, as consequence, make
  * different pruning mechanisms incompatible):
  *   - Instead of saving KEY -> VALUE, it will store KEY -> STORED_NODE(VALUE, REFERENCE_COUNT, LAST_USED_BY_BLOCK)
  *
  * Also, additional data will be saved in this storage:
  *   - For each block: BLOCK_NUMBER_TAG -> NUMBER_OF_SNAPSHOTS
  *   - For each node changed within a block: (BLOCK_NUMBER_TAG ++ SNAPSHOT_INDEX) -> SNAPSHOT
  *
  * Storing snapshot info this way allows for easy construction of snapshot key (based on a block number and number of
  * snapshots) and therefore, fast access to each snapshot individually.
  *
  * An update reads the stored record of every node it touches, to count one more or one fewer reference. It reads them
  * all in one batched read (`NodesStorage.multiGet`, chunked) before it computes anything, instead of one point read
  * per node (B-1074): the update writes nothing until it has computed everything, so each record reads the same either
  * way. `pointReads` keeps the per-node reads, as the reference the differential test compares against.
  */
class ReferenceCountNodeStorage(
    nodeStorage: NodesStorage,
    bn: BigInt,
    trackNetDeltas: Boolean = false,
    recordSnapshots: Boolean = true,
    holdDeathRow: Boolean = false,
    pointReads: Boolean = false
) extends NodesKeyValueStorage:

  import ReferenceCountNodeStorage.*

  /** This block's death row (`dr<bn>`), held here once it is not empty, when `holdDeathRow` is set (B-1062).
    *
    * Without it every `update` reads the whole row back, appends the keys it sent to zero and writes the whole row
    * again. Execution persists the trie after every transaction before Byzantium, so a block that kills n nodes over t
    * updates copies O(n * t) bytes: 70-93 s blocks in the ETC DoS era, a third of import CPU in this method.
    *
    * Held, an update appends only its own keys, and [[flushDeathRow]] writes the row once. Only a store nobody else
    * writes `dr<bn>` into may hold it: `stageBlock`'s private [[BufferedNodeStorage]], flushed by `pending`. There the
    * old code read the row from the buffer, so after its first non-empty write it read back exactly what it wrote, and
    * the row ends byte-identical. Until then the row is read through on every update, as before, so a base row that
    * appears under the buffer before the block's first death is picked up as it was. The first non-empty row is written
    * at once, so the row's key keeps its place in the buffer's write order.
    */
  private val heldRow = new java.io.ByteArrayOutputStream()
  private var rowHeld = false
  private var rowDirty = false

  /** Death-row bytes this instance has copied (read back, appended, written), for the B-1062 scaling test. */
  private var deathRowBytes: Long = 0L
  private[storage] def deathRowBytesCopied: Long = deathRowBytes

  /** Writes the held death row into the store, when an update added to it since the last write. Idempotent; a no-op on
    * an instance that does not hold its death row.
    */
  def flushDeathRow(): Unit =
    if rowDirty then
      val row = heldRow.toByteArray
      deathRowBytes += row.length
      nodeStorage.updateCond(Nil, Seq(drRowKey(bn) -> row), inMemory = true)
      rowDirty = false

  /** Net reference-count change this instance has applied per node (the sum over its `update` calls). A staged block
    * owns one instance for its whole execution, so this is exactly what the block did to the counts; it becomes the
    * block's undo record (see [[ReferenceCountNodeStorage.abandonRecordWrites]]).
    *
    * Filled only when `trackNetDeltas` is set, which `stageBlock` alone does: one entry per node the instance touches,
    * held until it is dropped, so it is bounded by one block's writes there and by nothing on an instance that lives
    * through a bulk load. The Path publish (`PathToHashExporter`) streams the whole state through one instance and kept
    * ~100 B per node, an OutOfMemoryError at Sepolia's size (T063, spec 022 Gate 2). Nothing reads the deltas of an
    * instance that was not asked to track them, so the counts it writes are the same either way.
    */
  private val netDeltaByNode = scala.collection.mutable.LinkedHashMap.empty[NodeHash, Int]

  /** Non-zero net reference-count changes applied so far, in first-touched order. Throws on an instance that does not
    * track them: an empty answer there would drop the block's `bd` undo record without a word.
    */
  def netDeltas: Seq[(NodeHash, Int)] =
    if !trackNetDeltas then
      throw new IllegalStateException(
        "ReferenceCountNodeStorage was not created with trackNetDeltas: it keeps no per-node deltas to report"
      )
    netDeltaByNode.iterator.filter(_._2 != 0).toSeq

  /** How many nodes' deltas this instance holds right now (0 unless it tracks them). */
  private[storage] def trackedDeltaEntries: Int = netDeltaByNode.size

  def get(key: ByteString): Option[NodeEncoded] =
    nodeStorage.get(key).map(node => storedNodeFromBytes(node).nodeEncoded.toArray)

  /** Batched read: the trait default is `keys.map(get)`, which on basic pruning degrades to N serial point lookups
    * (~50K per chunk during the post-SNAP healing walk). Route through the inner `nodeStorage.multiGet` (a single
    * `dataSource.multiGetOptimized` JNI call) and apply the SAME ref-count unwrap as `get`, so the result is
    * byte-identical element-for-element (including `None` for absent keys). Mirrors `ArchiveNodeStorage.multiGet`.
    * (spec 002 US7 / FR-021, FR-022)
    */
  override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
    nodeStorage.multiGet(keys).map(_.map(node => storedNodeFromBytes(node).nodeEncoded.toArray))

  /** As [[multiGet]] for a walk: no block-cache fill, and an entry that does not unwrap is that entry's result, where
    * [[multiGet]] throws for the batch (spec 022 T053).
    */
  override def multiGetRaw(keys: Seq[NodeHash]): Seq[RawNodeRead] =
    nodeStorage.multiGetNoFill(keys).map {
      case None => RawNodeRead.Absent
      case Some(stored) =>
        try RawNodeRead.Bytes(storedNodeFromBytes(stored).nodeEncoded.toArray)
        catch case NonFatal(_) => RawNodeRead.Undecodable
    }

  def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): ReferenceCountNodeStorage =

    val deathRowKey = drRowKey(bn)

    // Held (see `heldRow`): the base row is read only until the row is first written, and keys are appended in memory.
    val heldBase: Array[Byte] =
      if holdDeathRow && !rowHeld then nodeStorage.get(deathRowKey).getOrElse(Array.emptyByteArray)
      else Array.emptyByteArray
    val killed = scala.collection.mutable.ArrayBuffer.empty[NodeHash]
    var currentDeathRow = if holdDeathRow then ByteString.empty else getDeathRow(deathRowKey, nodeStorage)
    if !holdDeathRow then deathRowBytes += currentDeathRow.length
    // Process upsert changes. As the same node might be changed twice within the same update, we need to keep changes
    // within a map. There is also stored the snapshot version before changes
    val stored = storedRecords(toUpsert, toRemove)
    val upsertChanges = prepareUpsertChanges(toUpsert, bn, stored)
    val changes = prepareRemovalChanges(toRemove, upsertChanges, bn, stored)

    if trackNetDeltas then
      changes.foreach { case (key, (storedNode, snapshot)) =>
        val delta = storedNode.references - snapshot.storedNode.fold(0)(_.references)
        if delta != 0 then netDeltaByNode.update(key, netDeltaByNode.getOrElse(key, 0) + delta)
      }

    val (toUpsertUpdated, snapshots) =
      // Use List prepend (O(1)) instead of Seq append (O(n)) to avoid O(n²) for large node sets
      val (upsertRevAcc, snapshotRevAcc) =
        changes.foldLeft((List.empty[(NodeHash, NodeEncoded)], List.empty[StoredNodeSnapshot])) {
          case ((upsertAcc, snapshotAcc), (key, (storedNode, theSnapshot))) =>
            // if after update number references drop to zero mark node as possible for deletion after x blocks
            if storedNode.references == 0 then
              if holdDeathRow then killed += key else currentDeathRow = currentDeathRow ++ key

            ((key -> storedNodeToBytes(storedNode)) :: upsertAcc, theSnapshot :: snapshotAcc)
        }
      (upsertRevAcc.reverse, snapshotRevAcc.reverse)

    // A bulk load (`recordSnapshots = false`) is never rolled back by block number, so it keeps no rows to roll back
    // with. They were one `sk` row per trie node, and the `sck` count they add up to is what a prune of that height has
    // to read back (see `pruneReporting`).
    val snapshotToSave: Seq[(NodeHash, Array[Byte])] =
      if recordSnapshots then getSnapshotsToSave(bn, snapshots) else Nil

    val firstHeld: Option[Array[Byte]] = if holdDeathRow then firstHeldRow(heldBase, killed) else None
    val deathRow: Seq[(NodeHash, Array[Byte])] =
      if holdDeathRow then firstHeld.map(deathRowKey -> _).toSeq
      else if currentDeathRow.nonEmpty then
        deathRowBytes += currentDeathRow.length
        Seq(deathRowKey -> currentDeathRow.toArray[Byte])
      else Seq()

    nodeStorage.updateCond(Nil, deathRow ++ toUpsertUpdated ++ snapshotToSave, inMemory = true)
    // Only once the write is in: the held row never lists a node whose write did not land.
    if holdDeathRow then holdKilled(firstHeld, killed)
    this

  override def persist(): Unit = flushDeathRow()

  /** On an instance that holds its death row, the whole row to write in this update: the first time it is not empty, as
    * the old code wrote it, and never after that (the keys then go to `heldRow` for [[flushDeathRow]]).
    */
  private def firstHeldRow(base: Array[Byte], killed: scala.collection.Seq[NodeHash]): Option[Array[Byte]] =
    if rowHeld || (base.isEmpty && killed.isEmpty) then None
    else
      val row = new java.io.ByteArrayOutputStream(base.length + killed.size * nodeKeyLength)
      row.write(base)
      killed.foreach(key => row.write(key.toArray))
      val bytes = row.toByteArray
      deathRowBytes += base.length + bytes.length
      Some(bytes)

  private def holdKilled(firstHeld: Option[Array[Byte]], killed: scala.collection.Seq[NodeHash]): Unit =
    firstHeld match
      case Some(row) =>
        heldRow.write(row)
        rowHeld = true
      case None =>
        if rowHeld && killed.nonEmpty then
          killed.foreach { key =>
            heldRow.write(key.toArray)
            deathRowBytes += key.length
          }
          rowDirty = true

  /** The stored record of each node an update touches, by key, as `nodeStorage.get` returns it.
    *
    * The update reads the record of a node the first time the node comes up, and only then: later in the same update
    * the node is in its change map. That is every distinct key of `toUpsert` and `toRemove`, and the update writes
    * nothing before it has read them all, so one batched read up front returns what the point reads returned, in
    * whatever order. The batch is read in chunks of [[MaxKeysPerRead]]: a batched read holds the data source's read
    * lock for the whole batch, and a bulk load or a heal chain sends updates of thousands of nodes.
    *
    * With `pointReads` the update reads each record when it needs it, as before.
    *
    * The keys are deduplicated and looked up through [[NodeKey]], which hashes each key once (B-1077). Keyed on the
    * `ByteString` itself, the `distinct`, the map's put and its get each hashed the 32 bytes boxed, byte by byte: in
    * the B-1048 profile this method spent more import CPU on that than on its reads. The keys are read in the order
    * they are first met, as before.
    */
  private def storedRecords(
      toUpsert: Seq[(NodeHash, NodeEncoded)],
      toRemove: Seq[NodeHash]
  ): NodeHash => Option[NodeEncoded] =
    if pointReads then nodeStorage.get
    else
      val found = new java.util.HashMap[NodeKey, Option[NodeEncoded]](math.max(16, (toUpsert.size + toRemove.size) * 2))
      val distinct = new scala.collection.mutable.ArrayBuffer[NodeKey](toUpsert.size + toRemove.size)
      def meet(key: NodeHash): Unit =
        val nodeKey = new NodeKey(key)
        // None until the read below replaces it; `putIfAbsent` answers null only for a key not met before.
        if found.putIfAbsent(nodeKey, None) == null then distinct += nodeKey
      toUpsert.foreach(upsert => meet(upsert._1))
      toRemove.foreach(meet)
      var from = 0
      while from < distinct.size do
        val until = math.min(from + MaxKeysPerRead, distinct.size)
        val chunk = distinct.view.slice(from, until).map(_.hash).toVector
        val read = nodeStorage.multiGet(chunk)
        if read.size != chunk.size then
          throw new IllegalStateException(s"multiGet returned ${read.size} records for ${chunk.size} keys")
        var i = from
        read.foreach { record =>
          found.put(distinct(i), record)
          i += 1
        }
        from = until
      key =>
        val record = found.get(new NodeKey(key))
        // Every key the update looks up is in the batch; a miss here is a bug, and is read as before, not guessed.
        if record eq null then nodeStorage.get(key) else record

  private def prepareUpsertChanges(
      toUpsert: Seq[(NodeHash, NodeEncoded)],
      blockNumber: BigInt,
      stored: NodeHash => Option[NodeEncoded]
  ): Changes =
    toUpsert.foldLeft(Map.empty[NodeHash, (StoredNode, StoredNodeSnapshot)]) { (storedNodes, toUpsertItem) =>
      val (nodeKey, nodeEncoded) = toUpsertItem
      val (storedNode, snapshot) = storedNodes
        .get(nodeKey)
        .orElse(readForUpsert(nodeKey, nodeEncoded, stored(nodeKey)))
        .getOrElse(
          StoredNode.withoutReferences(nodeEncoded) -> StoredNodeSnapshot(nodeKey, None)
        ) // if it's new, return an empty stored node

      storedNodes + (nodeKey -> ((storedNode.incrementReferences(1, blockNumber), snapshot)))
    }

  /** The stored entry an upsert of `nodeKey` with `incoming` builds on. An upsert of a node that is stored keeps the
    * stored bytes and counts one more reference, except when those bytes are a junk wrapper: they do not hash to the
    * key while `incoming` does (B-009). SNAP healing re-fetches a node that is on disk as junk (an earlier writer, a
    * corrupt wrapper) and the old rule kept the junk for good.
    *
    * The replacement keeps the stored reference count: the count is the number of positions that emitted the node,
    * which the bytes being wrong does not change, so resetting it would let a later removal prune a node another
    * position still reads. The snapshot is the entry as it was stored, so a rollback puts the old bytes back with the
    * old count, as for any other change. A wrapper that does not unwrap at all is replaced the same way (as a new node:
    * its count is unreadable, and its snapshot is None) when `incoming` hashes to the key, and throws as before when it
    * does not.
    *
    * Bound on the hot path: the hash is taken only when the stored node bytes differ from `incoming`, which for an
    * upsert of a node that is already stored correctly is a byte compare. When `incoming` does not hash to the key the
    * stored node is kept, whatever it is: a node that is not the key's must never overwrite one. Keys that are not
    * hashes of their node (test stores, non-hash keys) therefore behave as before.
    *
    * `record` is what `nodeStorage.get(nodeKey)` returns (see [[storedRecords]]). The byte compare reads the stored
    * node's bytes in place: they are not copied, and not written to.
    */
  private def readForUpsert(
      nodeKey: NodeHash,
      incoming: NodeEncoded,
      record: Option[NodeEncoded]
  ): Option[(StoredNode, StoredNodeSnapshot)] =
    record.map { stored =>
      val decoded =
        try Right(storedNodeFromBytes(stored))
        catch case NonFatal(e) => Left(e)
      decoded match
        case Right(sn) =>
          if !sameBytes(sn.nodeEncoded, incoming) &&
            hashesTo(incoming, nodeKey) && !hashesTo(sn.nodeEncoded.toArray, nodeKey)
          then
            logReplacedJunk(nodeKey)
            sn.copy(nodeEncoded = ByteString(incoming)) -> StoredNodeSnapshot(nodeKey, Some(sn))
          else sn -> StoredNodeSnapshot(nodeKey, Some(sn))
        case Left(e) =>
          if hashesTo(incoming, nodeKey) then
            StoredNode.withoutReferences(incoming) -> StoredNodeSnapshot(nodeKey, None)
          else
            throw SerializingMptStorage.corrupt(
              nodeKey,
              s"stored wrapper does not unwrap: ${e.getClass.getSimpleName}: ${e.getMessage}",
              Some(e)
            )
    }

  private def hashesTo(bytes: Array[Byte], key: NodeHash): Boolean =
    java.util.Arrays.equals(kec256(bytes), key.toArray)

  /** `stored` and `incoming` hold the same bytes. Lengths first, so most differing nodes are told apart without
    * touching the bytes; `toArrayUnsafe` is the ByteString's own array when it is a whole one, a copy otherwise.
    * Read-only either way.
    */
  private def sameBytes(stored: ByteString, incoming: Array[Byte]): Boolean =
    stored.length == incoming.length && java.util.Arrays.equals(stored.toArrayUnsafe(), incoming)

  private def prepareRemovalChanges(
      toRemove: Seq[NodeHash],
      changes: Map[NodeHash, (StoredNode, StoredNodeSnapshot)],
      blockNumber: BigInt,
      stored: NodeHash => Option[NodeEncoded]
  ): Changes =
    toRemove.foldLeft(changes) { (storedNodes, nodeKey) =>
      val maybeStoredNode: Option[(StoredNode, StoredNodeSnapshot)] =
        getFromChangesOrStorage(nodeKey, storedNodes, stored)

      maybeStoredNode.fold(storedNodes) { case (storedNode, snapshot) =>
        storedNodes + (nodeKey -> ((storedNode.decrementReferences(1, blockNumber), snapshot)))
      }
    }

  private def getSnapshotsToSave(
      blockNumber: BigInt,
      snapshots: Seq[StoredNodeSnapshot]
  ): Seq[(NodeHash, Array[Byte])] =
    if snapshots.nonEmpty then
      // If not empty, snapshots will be stored indexed by block number and index
      val snapshotCountKey = getSnapshotsCountKey(blockNumber)
      val getSnapshotKeyFn = getSnapshotKey(blockNumber)(_)
      val blockNumberSnapshotsCount: BigInt =
        nodeStorage.get(snapshotCountKey).map(snapshotsCountFromBytes).getOrElse(0)
      val snapshotsToSave = snapshots.zipWithIndex.map { case (snapshot, index) =>
        getSnapshotKeyFn(blockNumberSnapshotsCount + index) -> snapshotToBytes(snapshot)
      }
      // Save snapshots and latest snapshot index
      (snapshotCountKey -> snapshotsCountToBytes(blockNumberSnapshotsCount + snapshotsToSave.size)) +: snapshotsToSave
    else Nil

  private def getFromChangesOrStorage(
      nodeKey: NodeHash,
      storedNodes: Changes,
      stored: NodeHash => Option[NodeEncoded]
  ): Option[(StoredNode, StoredNodeSnapshot)] =
    storedNodes
      .get(nodeKey)
      .orElse(
        stored(nodeKey).map(unwrapStored(nodeKey, _)).map(sn => sn -> StoredNodeSnapshot(nodeKey, Some(sn)))
      )

  /** The wrapper stored under `nodeKey`, read to count a reference to it. One that does not unwrap is a corrupt node,
    * as a read of it is (spec 022 T062): thrown raw, a decode error is no `MPTException`, so block execution did not
    * catch it and the import blamed the peer that sent the block. It throws before `update` writes anything. The read
    * itself is outside the check: a failing database goes through as it is.
    */
  private def unwrapStored(nodeKey: NodeHash, stored: Array[Byte]): StoredNode =
    try storedNodeFromBytes(stored)
    catch
      case NonFatal(e) =>
        throw SerializingMptStorage.corrupt(
          nodeKey,
          s"stored wrapper does not unwrap: ${e.getClass.getSimpleName}: ${e.getMessage}",
          Some(e)
        )

object ReferenceCountNodeStorage extends PruneSupport with Logger:

  val nodeKeyLength = 32

  /** How many stored records one batched read of an update asks for at most (see `storedRecords`). */
  private[storage] val MaxKeysPerRead = 512

  private def logReplacedJunk(nodeKey: NodeHash): Unit =
    log.warn(
      s"Replacing stored node ${nodeKey.take(4).toArray.map("%02x".format(_)).mkString}...: its bytes do not hash to the key"
    )

  /** The reference count of a node the background audit repaired (spec 022 decision 1). Its real count cannot be known:
    * the blocks that referenced it incremented a node that was not there. A low guess is how a node gets pruned while
    * live, the next decrement sends it to a death row with other tries still using it, so it is pinned high instead and
    * never reaches zero: a leak of a few nodes, not a loss. 2^30, not `Int.MaxValue`: `incrementReferences` adds
    * without a check, and a wrapped count is negative. This leaves about a billion steps each way, for increments, for
    * decrements and for `setBlockApplied`'s undo.
    */
  val RepairedNodeReferences: Int = 1 << 30

  def drRowKey(bn: BigInt): ByteString =
    ByteString("dr".getBytes()) ++ ByteString(bn.toByteArray)

  def getDeathRow(key: ByteString, nodeStorage: NodesStorage): ByteString =
    ByteString(nodeStorage.get(key).getOrElse(Array[Byte]()))

  type Changes = Map[NodeHash, (StoredNode, StoredNodeSnapshot)]

  /** Fetches snapshots stored in the DB for the given block number and deletes the stored nodes, referred to by these
    * snapshots, that meet criteria for deletion (see `getNodesToBeRemovedInPruning` for details).
    *
    * All snapshots for this block are removed, which means state can no longer be rolled back to this point.
    *
    * @param blockNumber
    *   BlockNumber to prune
    * @param nodeStorage
    *   NodeStorage
    */
  override def prune(blockNumber: BigInt, nodeStorage: NodesStorage, inMemory: Boolean): Unit =
    val _ = pruneReporting(blockNumber, nodeStorage, inMemory)

  /** [[prune]], returning the hashes of the trie nodes it deleted, so a cache of decoded nodes can drop them.
    *
    * With `deleteNodes` false (#1692) it deletes no trie node: the height's death row, snapshot rows and undo records
    * go as they always did, and the nodes that would have gone stay. A count is the number of positions that emitted a
    * node, and a store that a de-duplicating writer filled (SNAP heal, the checkpoint importer) has counts that are too
    * low where a subtree is shared, so a node at zero may be one another position still reads. The nodes it kept are
    * counted in [[PruningMetrics]]: that is the disk this costs.
    *
    * `batchedReads` (B-1073) reads the death row's nodes [[PruneReadChunkSize]] at a time through `multiGet` (one
    * RocksDB `multiGetAsList` per chunk) instead of one `get` per node. The reads, the decisions and the write are the
    * same; false is the old per-node read, kept as the reference the differential test compares against.
    */
  def pruneReporting(
      blockNumber: BigInt,
      nodeStorage: NodesStorage,
      inMemory: Boolean,
      deleteNodes: Boolean = true,
      batchedReads: Boolean = true
  ): Seq[NodeHash] =
    log.debug(s"Pruning block $blockNumber")

    var removed: Seq[NodeHash] = Nil
    withSnapshotCount(blockNumber, nodeStorage) { (snapshotsCountKey, snapshotCount) =>
      val deathRowKey = drRowKey(blockNumber)
      val candidates = getNodesToBeRemovedInPruning(blockNumber, deathRowKey, nodeStorage, batchedReads)
      val toBeRemoved: Seq[NodeHash] = if deleteNodes then candidates.map(_._1) else Nil
      if !deleteNodes && candidates.nonEmpty then
        PruningMetrics.recordRetained(candidates.size, candidates.iterator.map(_._2.toLong).sum)
      // A block's snapshot rows go in this write, as they always did. A height written in bulk has one row per node
      // (a datadir an earlier version published at Sepolia's pivot: tens of millions, one per trie node), and holding
      // all those keys at once, twice over, is what ran a 4 GB heap out: they go first, in bounded writes. The count
      // key and the death row stay for the last write, so an interrupted prune finds its `sck` and finishes the rest.
      val inThisWrite: Seq[NodeHash] =
        if snapshotCount <= MaxSnapshotKeysPerWrite then snapshotKeysUpTo(blockNumber, snapshotCount)
        else
          deleteSnapshotRowsInBatches(blockNumber, snapshotCount, nodeStorage, inMemory)
          Nil
      nodeStorage.updateCond((deathRowKey +: snapshotsCountKey +: inThisWrite) ++ toBeRemoved, Nil, inMemory)
      removed = toBeRemoved
    }

    pruneAbandonRecords(blockNumber, nodeStorage, inMemory)

    log.debug(s"Pruned block $blockNumber")
    removed

  /** Looks for the StoredNode snapshots based on block number and saves (or deletes) them
    *
    * @param blockNumber
    *   BlockNumber to rollback
    * @param nodeStorage
    *   NodeStorage
    */
  override def rollback(blockNumber: BigInt, nodeStorage: NodesStorage, inMemory: Boolean): Unit =
    val _ = rollbackReporting(blockNumber, nodeStorage, inMemory)

  /** [[rollback]], returning the hashes of the trie nodes it removed, so a cache of decoded nodes can drop them.
    *
    * A block's snapshots are appended in write order, and one block can write the same node more than once (every
    * transaction persists the trie, so a hot node is rewritten per transaction). Only the FIRST snapshot of a hash
    * holds its value from before the block; the later ones are intermediate states the block itself produced. They are
    * coalesced to that first value so each hash gets exactly one action: restored, or deleted when it did not exist
    * before the block. Replaying them all emitted both a delete and an upsert for such a hash and the upsert won,
    * leaving a node the block had created behind with a reference count.
    *
    * The individual snapshot keys go too, as [[pruneReporting]] does, so a rolled-back block leaves nothing behind.
    *
    * NOT a general undo. Snapshots hold absolute values, so restoring one overwrites any LATER writer of the same node.
    * It is only correct for the tip of a chain whose later blocks have been undone first; the import path does not use
    * it (a failed block stages nothing, see [[com.chipprbots.ethereum.db.storage.StagedBlockState]]).
    */
  def rollbackReporting(
      blockNumber: BigInt,
      nodeStorage: NodesStorage,
      inMemory: Boolean,
      deleteNodes: Boolean = true
  ): Seq[NodeHash] =
    var removed: Seq[NodeHash] = Nil
    withSnapshotCount(blockNumber, nodeStorage) { (snapshotsCountKey, snapshotCount) =>
      val snapshotKeys = snapshotKeysUpTo(blockNumber, snapshotCount)
      // Snapshots in write order; keep the earliest per node: that is the value from before the block.
      val earliest = snapshotKeys
        .flatMap(key => nodeStorage.get(key).map(snapshotFromBytes))
        .foldLeft(Vector.empty[StoredNodeSnapshot] -> Set.empty[NodeHash]) { case ((kept, seen), snapshot) =>
          if seen.contains(snapshot.nodeKey) then (kept, seen) else (kept :+ snapshot, seen + snapshot.nodeKey)
        }
        ._1
      // We need to delete deathrow for rollbacked block
      val deathRowKey = drRowKey(blockNumber)
      // Transform them to db operations: disjoint by construction, one per node
      // With `deleteNodes` false (#1692, see [[pruneReporting]]) the nodes the block created stay too: a position the
      // block did not count may use them. The upserts below still put the counts of the others back.
      val toRemove: Seq[NodeHash] =
        if deleteNodes then earliest.collect { case StoredNodeSnapshot(nodeHash, None) => nodeHash }
        else Nil
      val toUpsert = earliest.collect { case StoredNodeSnapshot(nodeHash, Some(sn)) =>
        nodeHash -> storedNodeToBytes(sn)
      }
      // also remove the snapshots as we have done a rollback
      nodeStorage.updateCond(toRemove ++ snapshotKeys :+ snapshotsCountKey :+ deathRowKey, toUpsert, inMemory)
      removed = toRemove ++ toUpsert.map(_._1) // upserted nodes get their old reference counts back; drop them too
    }
    removed

  // ---- Undo records for blocks that stop being canonical (execute-first reorganisation) ----
  //
  // Snapshots, `sck` and `dr` are keyed by block NUMBER and hold absolute pre-images: two siblings at one height write
  // into the same rows and nothing separates one block's effect from the other's, so a block that is abandoned by a
  // reorg cannot be undone by number (see [[rollbackReporting]]). Yet its reference-count decrements stay applied, and
  // a node only that block replaced (the old coinbase leaf) is still live in the sibling that won, at refs 0 on
  // `dr<number>`: pruned `history` blocks later, found missing much later.
  //
  // So each staged block also stores its NET per-node reference-count change, keyed by block HASH, and an abandoned
  // block is undone RELATIVELY (refs -= delta), which commutes with every other block's writes. The record carries an
  // applied flag so the undo is idempotent and reversible: a side block that is adopted again (as the parent of a new
  // branch) has its delta put back.

  private val abandonRecordPrefix = ByteString("bd".getBytes)
  private val abandonIndexPrefix = ByteString("bdh".getBytes)
  private val deltaEntryLength = nodeKeyLength + 4

  /** True when `blockHash` has a committed, not-undone record: its reference-count changes are applied right now. */
  def isBlockApplied(blockHash: ByteString, nodeStorage: NodesStorage): Boolean =
    nodeStorage.get(abandonRecordKey(blockHash)).exists(bytes => bytes.nonEmpty && bytes(0) == 1.toByte)

  /** `bd<blockHash>` -> flag byte (1 applied, 0 undone) ++ (32-byte node hash ++ 4-byte big-endian delta)*. */
  def abandonRecordKey(blockHash: ByteString): ByteString = abandonRecordPrefix ++ blockHash

  /** `bdh<blockNumber>` -> the 32-byte hashes of the blocks at that height that have a record; lets prune delete them.
    */
  def abandonIndexKey(bn: BigInt): ByteString = abandonIndexPrefix ++ ByteString(bn.toByteArray)

  private def encodeAbandonRecord(applied: Boolean, deltas: Seq[(NodeHash, Int)]): Array[Byte] =
    val buf = java.nio.ByteBuffer.allocate(1 + deltas.size * deltaEntryLength)
    buf.put(if applied then 1.toByte else 0.toByte)
    deltas.foreach { case (key, delta) => buf.put(key.toArray).putInt(delta) }
    buf.array()

  private def decodeAbandonRecord(bytes: Array[Byte]): (Boolean, Seq[(NodeHash, Int)]) =
    val buf = java.nio.ByteBuffer.wrap(bytes)
    val applied = buf.get() == 1.toByte
    val entries = (0 until (bytes.length - 1) / deltaEntryLength).map { _ =>
      val key = new Array[Byte](nodeKeyLength)
      buf.get(key)
      ByteString.fromArrayUnsafe(key) -> buf.getInt()
    }
    (applied, entries)

  /** The writes that store a block's undo record next to the block: the record itself (applied) and its entry in the
    * per-height index. Empty when the block changed no reference count.
    */
  def abandonRecordWrites(
      bn: BigInt,
      blockHash: ByteString,
      deltas: Seq[(NodeHash, Int)],
      nodeStorage: NodesStorage
  ): Seq[(NodeHash, Array[Byte])] =
    if deltas.isEmpty then Nil
    else
      val indexKey = abandonIndexKey(bn)
      val index = ByteString(nodeStorage.get(indexKey).getOrElse(Array.emptyByteArray))
      val known = index.grouped(nodeKeyLength).contains(blockHash)
      val indexWrite = if known then Nil else Seq(indexKey -> (index ++ blockHash).toArray)
      (abandonRecordKey(blockHash) -> encodeAbandonRecord(applied = true, deltas)) +: indexWrite

  /** Take the reference-count changes of the block `blockHash` (at height `bn`) back out, because it is no longer
    * canonical. No-op when there is no record (pruned, written before undo records existed, or already undone).
    */
  def undoBlock(bn: BigInt, blockHash: ByteString, nodeStorage: NodesStorage, inMemory: Boolean): Unit =
    setBlockApplied(bn, blockHash, applied = false, nodeStorage, inMemory)

  /** The inverse of [[undoBlock]]: the block is canonical again without being executed again. */
  def redoBlock(bn: BigInt, blockHash: ByteString, nodeStorage: NodesStorage, inMemory: Boolean): Unit =
    setBlockApplied(bn, blockHash, applied = true, nodeStorage, inMemory)

  private def setBlockApplied(
      bn: BigInt,
      blockHash: ByteString,
      applied: Boolean,
      nodeStorage: NodesStorage,
      inMemory: Boolean
  ): Unit =
    val recordKey = abandonRecordKey(blockHash)
    nodeStorage.get(recordKey).map(decodeAbandonRecord).foreach { case (currentlyApplied, deltas) =>
      if currentlyApplied != applied then
        val sign = if applied then 1 else -1
        val deathRowKey = drRowKey(bn)
        var deathRow = getDeathRow(deathRowKey, nodeStorage)
        val upserts = deltas.flatMap { case (key, delta) =>
          nodeStorage.get(key).map(storedNodeFromBytes).map { node =>
            val updated = node.copy(references = node.references + sign * delta)
            // A node left unreferenced must be on a death row, or it is never deleted: nothing else will list it.
            if updated.references == 0 && !deathRow.grouped(nodeKeyLength).contains(key) then deathRow = deathRow ++ key
            key -> storedNodeToBytes(updated)
          }
        }
        val deathRowWrite = if deathRow.nonEmpty then Seq(deathRowKey -> deathRow.toArray[Byte]) else Nil
        nodeStorage.updateCond(
          Nil,
          upserts ++ deathRowWrite :+ (recordKey -> encodeAbandonRecord(applied, deltas)),
          inMemory
        )
    }

  private def pruneAbandonRecords(blockNumber: BigInt, nodeStorage: NodesStorage, inMemory: Boolean): Unit =
    val indexKey = abandonIndexKey(blockNumber)
    nodeStorage.get(indexKey).foreach { index =>
      val hashes = ByteString(index).grouped(nodeKeyLength).toSeq
      nodeStorage.updateCond(indexKey +: hashes.map(abandonRecordKey), Nil, inMemory)
    }

  private def withSnapshotCount(blockNumber: BigInt, nodeStorage: NodesStorage)(
      f: (ByteString, BigInt) => Unit
  ): Unit =
    val snapshotsCountKey = getSnapshotsCountKey(blockNumber)
    // Look for snapshot count for given block number
    val maybeSnapshotCount = nodeStorage.get(snapshotsCountKey).map(snapshotsCountFromBytes)
    maybeSnapshotCount match
      case Some(snapshotCount) => f(snapshotsCountKey, snapshotCount)
      case None                => ()

  /** How many snapshot keys one prune write carries at most (see [[pruneReporting]]). */
  private[storage] val MaxSnapshotKeysPerWrite = 10000

  private def deleteSnapshotRowsInBatches(
      blockNumber: BigInt,
      snapshotCount: BigInt,
      nodeStorage: NodesStorage,
      inMemory: Boolean
  ): Unit =
    val keyOf = getSnapshotKey(blockNumber)(_)
    var from = BigInt(0)
    while from < snapshotCount do
      val until = (from + MaxSnapshotKeysPerWrite).min(snapshotCount)
      nodeStorage.updateCond((from until until).map(keyOf), Nil, inMemory)
      from = until

  private def snapshotKeysUpTo(blockNumber: BigInt, snapshotCount: BigInt): Seq[ByteString] =
    val getSnapshotKeyFn = getSnapshotKey(blockNumber)(_)
    (BigInt(0) until snapshotCount).map(snapshotIndex => getSnapshotKeyFn(snapshotIndex))

  /** Within death row of this block, it looks for Nodes that are not longer being used in order to remove them from DB.
    * To do so, it checks if nodes marked in death row have still reference count equal to 0 and are not used by future
    * blocks.
    * @param blockNumber
    * @param deadRowKey
    * @param nodeStorage
    * @return
    */
  private def getNodesToBeRemovedInPruning(
      blockNumber: BigInt,
      deadRowKey: ByteString,
      nodeStorage: NodesStorage,
      batchedReads: Boolean
  ): Seq[(NodeHash, Int)] =
    var nodesToRemove = List.empty[(NodeHash, Int)]
    val deathRow = getDeathRow(deadRowKey, nodeStorage).grouped(nodeKeyLength)

    // Every entry of the row in row order, duplicates included (a node that died twice in the block is listed twice),
    // decoded as it is reached: the same list, and the same first throw for a wrapper that does not unwrap.
    def consider(key: NodeHash, stored: Option[Array[Byte]]): Unit =
      stored.map(storedNodeFromBytes).foreach { node =>
        if node.references == 0 && node.lastUsedByBlock <= blockNumber then
          nodesToRemove = (key -> node.nodeEncoded.size) :: nodesToRemove
      }

    if batchedReads then
      deathRow.grouped(PruneReadChunkSize).foreach { chunk =>
        chunk.iterator.zip(nodeStorage.multiGet(chunk)).foreach { case (key, stored) => consider(key, stored) }
      }
    else deathRow.foreach(key => consider(key, nodeStorage.get(key)))

    nodesToRemove

  /** How many death-row nodes one prune read asks for at once (B-1073). RocksDB's `multiGetAsList` holds the data
    * source's read lock for the whole batch and a writer queues behind it, so the batch is bounded; a few hundred keys
    * already amortise the per-call JNI and lock cost. An ETC DoS-era block kills tens of thousands of nodes.
    */
  private[storage] val PruneReadChunkSize: Int = 1024

  /** Wrapper of MptNode in order to store number of references it has.
    *
    * @param nodeEncoded
    *   Encoded Mpt Node to be used in MerklePatriciaTrie
    * @param references
    *   Number of references the node has. Each time it's updated references are increased and everytime it's deleted,
    *   decreased
    * @param lastUsedByBlock
    *   Block Number where this node was last used
    */
  case class StoredNode(nodeEncoded: ByteString, references: Int, lastUsedByBlock: BigInt):
    def incrementReferences(amount: Int, blockNumber: BigInt): StoredNode =
      copy(references = references + amount, lastUsedByBlock = blockNumber)

    def decrementReferences(amount: Int, blockNumber: BigInt): StoredNode =
      copy(references = references - amount, lastUsedByBlock = blockNumber)

  object StoredNode:
    def withoutReferences(nodeEncoded: Array[Byte]): StoredNode = new StoredNode(ByteString(nodeEncoded), 0, 0)

  /** Key to be used to store BlockNumber -> Snapshots Count
    *
    * @param blockNumber
    *   Block Number Tag
    * @return
    *   Key
    */
  private def getSnapshotsCountKey(blockNumber: BigInt): ByteString = ByteString(
    "sck".getBytes ++ blockNumber.toByteArray
  )

  /** Returns a snapshot key given a block number and a snapshot index
    * @param blockNumber
    *   Block Number Ta
    * @param index
    *   Snapshot Index
    * @return
    */
  private def getSnapshotKey(blockNumber: BigInt)(index: BigInt): ByteString = ByteString(
    ("sk".getBytes ++ blockNumber.toByteArray) ++ index.toByteArray
  )

  /** Used to store a node snapshot in the db. This will be used to rollback a transaction.
    * @param nodeKey
    *   Node's key
    * @param storedNode
    *   Stored node that can be rolledback. If None, it means that node wasn't previously in the DB
    */
  case class StoredNodeSnapshot(nodeKey: NodeHash, storedNode: Option[StoredNode])
