package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockDiffCodec.Rejected

/** What a spec asks of the changeset records and a node never does: a record by its block's hash alone, the blocks that
  * have one at a height, and a record written outside a commit. The first walks every record's key.
  */
extension (records: ChangesetStorage)

  /** The keys of the records of `kind`, whole, in order. */
  def keysOf(kind: Byte): Vector[ByteString] =
    records.dataSource
      .scanRange(Namespaces.StateChangesetNamespace, Array(kind), Array((kind + 1).toByte))
      .map((key, _) => ByteString(key))
      .toVector

  private def keyOf(kind: Byte, hash: ByteString): Option[Array[Byte]] =
    keysOf(kind).find(_.drop(9) == hash).map(_.toArray)

  private def valueOf(key: Array[Byte]): Array[Byte] =
    records.dataSource.getOptimized(Namespaces.StateChangesetNamespace, key).get

  def undoOf(hash: ByteString): Option[Either[Rejected, UndoRecord]] =
    keyOf(BlockDiffCodec.UndoKind, hash).map(key => BlockDiffCodec.decodeUndo(key, valueOf(key)))

  def redoOf(hash: ByteString): Option[Either[Rejected, RedoRecord]] =
    keyOf(BlockDiffCodec.RedoKind, hash).map(key => BlockDiffCodec.decodeRedo(key, valueOf(key)))

  /** The hashes of the blocks with an undo record at height `number`, in their own order. */
  def hashesAt(number: BigInt): Seq[ByteString] =
    val at = ByteString(BlockDiffCodec.prefix(BlockDiffCodec.UndoKind, number))
    keysOf(BlockDiffCodec.UndoKind).filter(_.startsWith(at)).map(_.drop(9))

  def write(key: Array[Byte], record: Array[Byte]): Unit =
    records.dataSource.update(
      Seq(DataSourceUpdateOptimized(Namespaces.StateChangesetNamespace, Nil, Seq(key -> record)))
    )

  def putUndo(undo: UndoRecord): Unit =
    write(ChangesetStorage.undoKey(undo.number, undo.blockHash), BlockDiffCodec.encode(undo))

  def dropRedo(number: BigInt, hash: ByteString): Unit =
    records.dataSource.update(
      Seq(
        DataSourceUpdateOptimized(
          Namespaces.StateChangesetNamespace,
          Seq(ChangesetStorage.redoKey(number, hash)),
          Nil
        )
      )
    )

  def putRedo(redo: RedoRecord): Unit =
    write(ChangesetStorage.redoKey(redo.number, redo.blockHash), BlockDiffCodec.encode(redo))

extension (undo: UndoRecord)
  /** The whole diff the record is of, its nexts read from `after`, the rows of the state the block left: each must have
    * the checksum the record gives.
    */
  def diffOver(after: PositionKey => Option[ByteString]): BlockDiff =
    val changes = undo.entries.map { (position, entry) =>
      val next = after(position)
      require(entry.left(next), s"${position.show}: the row is not the one the block left")
      position -> Change(entry.prior, next)
    }
    BlockDiff(
      undo.blockHash,
      undo.number,
      undo.parentHash,
      undo.preStateRoot,
      undo.postStateRoot,
      changes,
      undo.incomplete
    )
