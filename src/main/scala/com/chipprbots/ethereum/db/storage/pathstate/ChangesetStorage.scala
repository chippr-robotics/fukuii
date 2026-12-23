package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSourceRangeDelete
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.storage.Namespaces

/** The changeset records of CF `v` (spec 018 data-model 4.1, 4.5), by kind, height and hash:
  *
  * {{{
  * 0x01 ++ number(8, BE) ++ blockHash(32)  -> the block's undo record (UndoRecord)
  * 0x03 ++ number(8, BE) ++ blockHash(32)  -> its redo record (RedoRecord), once it was reversed
  * }}}
  *
  * Kind 2 is reserved (spec 025). The records of a range of heights are one range of keys for each kind, and retention
  * deletes them as that. Its caller keeps the height it has pruned up to: every reader takes what is below it for gone,
  * whether or not it still is there.
  *
  * Every write is offered as updates for the caller's batch: a record belongs in the same atomic write as the rows it
  * describes (data-model 7.1). They are asked for under the state lock ([[StateLockHeld]]).
  */
final class ChangesetStorage(val dataSource: DataSource):
  import BlockDiffCodec.{Header, RedoKind, Rejected, UndoKind}
  import ChangesetStorage.*

  private val namespace: IndexedSeq[Byte] = Namespaces.StateChangesetNamespace

  /** The updates that record `diff`: its undo record. */
  def recordUpdates(diff: BlockDiff)(using StateLockHeld): Seq[DataSourceUpdateOptimized] =
    Seq(written(undoKey(diff.number, diff.blockHash), BlockDiffCodec.encode(diff)))

  /** The updates that record what a reversed block left, already encoded (its size is held to a bound first). It belongs
    * in the batch that reverses the block.
    */
  def redoUpdates(number: BigInt, blockHash: ByteString, encoded: Array[Byte])(using
      StateLockHeld
  ): Seq[DataSourceUpdateOptimized] = Seq(written(redoKey(number, blockHash), encoded))

  /** The removal of a redo record that is not its block's: it is a copy of what executing the block makes. */
  def redoRemoval(number: BigInt, blockHash: ByteString)(using StateLockHeld): Seq[DataSourceUpdateOptimized] =
    Seq(DataSourceUpdateOptimized(namespace, toRemove = Seq(redoKey(number, blockHash)), toUpsert = Nil))

  private def written(key: Array[Byte], record: Array[Byte]): DataSourceUpdateOptimized =
    DataSourceUpdateOptimized(namespace, toRemove = Nil, toUpsert = Seq(key -> record))

  /** The undo record of a block: `None` when there is none, and why it was refused when what is stored is not one. */
  def undo(number: BigInt, blockHash: ByteString): Option[Either[Rejected, UndoRecord]] =
    val key = undoKey(number, blockHash)
    dataSource.getOptimized(namespace, key).map(BlockDiffCodec.decodeUndo(key, _))

  /** [[undo]] for a move of the head, which reads the record of every block it reverses or applies again, once: read
    * through the block cache they would push out what block import keeps there (vault).
    */
  def undoUncached(number: BigInt, blockHash: ByteString): Option[Either[Rejected, UndoRecord]] =
    val key = undoKey(number, blockHash)
    dataSource.getOptimizedNoFill(namespace, key).map(BlockDiffCodec.decodeUndo(key, _))

  /** The redo record of a block, read as [[undoUncached]] is. */
  def redoUncached(number: BigInt, blockHash: ByteString): Option[Either[Rejected, RedoRecord]] =
    val key = redoKey(number, blockHash)
    dataSource.getOptimizedNoFill(namespace, key).map(BlockDiffCodec.decodeRedo(key, _))

  /** [[undo]] for a walk back along a chain of records. The walk keeps what it reads, and reading many large records
    * through the block cache would push out what block import keeps there. A record of more than `maxEncodedBytes` is
    * not decoded: a record may be far larger than what a walk may hold, and decoding it builds every entry first
    * (vault).
    */
  def undoForWalk(number: BigInt, blockHash: ByteString, maxEncodedBytes: Long): Walked =
    val key = undoKey(number, blockHash)
    dataSource.getOptimizedNoFill(namespace, key) match
      case None                                            => Walked.Absent
      case Some(record) if record.length > maxEncodedBytes => Walked.TooLarge(record.length)
      case Some(record) =>
        BlockDiffCodec.decodeUndo(key, record).fold(Walked.Unreadable(_), Walked.Read(_))

  /** The header of a block's undo record: which block came before it, and whether the record is a tombstone. */
  def undoHeader(number: BigInt, blockHash: ByteString): Option[Either[Rejected, Header]] =
    undoHeaderAndLength(number, blockHash).map(_._1)

  /** [[undoHeader]], and how many bytes the record is: what a move of the head reads a record's size from, in the one
    * read it makes of it to plan.
    */
  def undoHeaderAndLength(number: BigInt, blockHash: ByteString): Option[(Either[Rejected, Header], Long)] =
    headerAndLength(UndoKind, undoKey(number, blockHash))

  def redoHeaderAndLength(number: BigInt, blockHash: ByteString): Option[(Either[Rejected, Header], Long)] =
    headerAndLength(RedoKind, redoKey(number, blockHash))

  private def headerAndLength(kind: Byte, key: Array[Byte]): Option[(Either[Rejected, Header], Long)] =
    dataSource
      .getOptimizedNoFill(namespace, key)
      .map(record => (BlockDiffCodec.decodeHeader(kind, key, record), record.length.toLong))

  /** The removal of every record, by its key, for one batch; `None` when there are more than `maxKeys` of them. For the
    * destruction of a small state as a whole (test mode's new genesis).
    */
  def removalOfEverything(maxKeys: Long): Option[Seq[DataSourceUpdateOptimized]] =
    import cats.effect.unsafe.implicits.global
    // RocksDbDataSource yields keys without the namespace byte; the in-memory EphemDataSource keeps it
    val strip =
      if dataSource.isInstanceOf[com.chipprbots.ethereum.db.dataSource.EphemDataSource] then namespace.length else 0
    val keys = dataSource
      .iterate(namespace)
      .take(maxKeys + 1)
      .map {
        case Right((key, _)) => key.drop(strip)
        case Left(err)       => throw new IllegalStateException("Changeset iteration failed", err.ex)
      }
      .compile
      .toVector
      .unsafeRunSync()
    Option.when(keys.size <= maxKeys)(
      if keys.isEmpty then Nil else Seq(DataSourceUpdateOptimized(namespace, toRemove = keys, toUpsert = Nil))
    )

  /** Whether the column family holds nothing at all. One seek, run to its end on the calling thread: for a caller at
    * start-up, as the genesis commit is, and not for one inside an `IO`.
    */
  def isEmpty: Boolean =
    import cats.effect.unsafe.implicits.global
    dataSource.iterate(namespace).take(1).compile.last.unsafeRunSync().isEmpty

  /** The updates that delete the records of heights `from` (inclusive) to `floor` (exclusive), at most `maxHeights`
    * heights of them, undo and redo; and the height the next call starts from. Nothing is read. They go in the batch
    * that moves the mark of what was pruned, before what that batch records: so no record is left below the mark, also
    * by a crash, and each call's ranges begin where the last one's ended (data-model 4.5).
    */
  def pruneUpdates(
      from: BigInt,
      floor: BigInt,
      maxHeights: Int = DefaultPruneHeights
  )(using StateLockHeld): (Seq[DataSourceRangeDelete], BigInt) =
    val until = floor.min(from + maxHeights)
    if until <= from then (Nil, from)
    else
      val ranges = Seq(UndoKind, RedoKind).map { kind =>
        DataSourceRangeDelete(namespace, BlockDiffCodec.prefix(kind, from), BlockDiffCodec.prefix(kind, until))
      }
      (ranges, until)

object ChangesetStorage:

  /** What a walk finds for a block. */
  enum Walked:
    case Absent
    case TooLarge(encodedBytes: Int)
    case Unreadable(rejected: BlockDiffCodec.Rejected)
    case Read(record: UndoRecord)

  /** How many heights one commit's batch prunes: enough to follow the head, and to catch up when the floor moved. */
  val DefaultPruneHeights: Int = 16

  def undoKey(number: BigInt, blockHash: ByteString): Array[Byte] =
    BlockDiffCodec.key(BlockDiffCodec.UndoKind, number, blockHash)

  def redoKey(number: BigInt, blockHash: ByteString): Array[Byte] =
    BlockDiffCodec.key(BlockDiffCodec.RedoKind, number, blockHash)
