package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.pathstate.BlockDiffCodec.Rejection
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, T067: the changeset records of CF `v` (data-model 4.1, 4.5): a record under its kind, its block's
  * height and its hash, and pruning below a floor, on `EphemDataSource` and on RocksDB.
  */
class ChangesetStorageSpec extends AnyFlatSpec with Matchers:
  import PathStateTestKit.dataSources

  private val namespace = Namespaces.StateChangesetNamespace

  // What the state lock hands its holder (C3b). A test of this package may make one: nothing here runs beside it.
  private given StateLockHeld = new StateLockHeld()

  private def fill(byte: Int, length: Int = 32): ByteString = ByteString(Array.fill[Byte](length)(byte.toByte))

  /** A block's diff: one node written in the account trie. `tag` tells two blocks of one height apart. */
  private def diff(number: Int, tag: Int = 0): BlockDiff =
    BlockDiff(
      blockHash = (ByteString(tag.toByte) ++ fill(number)).take(32),
      number = number,
      parentHash = fill(number - 1),
      preStateRoot = fill(0x33),
      postStateRoot = fill(0x44),
      changes = Map(PositionKey.at(None, NibblePath(number % 16)) -> Change(None, Some(fill(number, 40))))
    )

  private def redo(of: BlockDiff): RedoRecord =
    RedoRecord(
      of.blockHash,
      of.number,
      of.parentHash,
      of.preStateRoot,
      of.postStateRoot,
      of.changes.view.mapValues(_.next).toMap
    )

  extension (storage: ChangesetStorage)
    private def put(block: BlockDiff): Unit = storage.dataSource.update(storage.recordUpdates(block))
    private def undoOf(block: BlockDiff): Option[Either[BlockDiffCodec.Rejected, UndoRecord]] =
      storage.undo(block.number, block.blockHash)
    private def prune(from: BigInt, floor: BigInt, maxHeights: Int = ChangesetStorage.DefaultPruneHeights): BigInt =
      val (updates, next) = storage.pruneUpdates(from, floor, maxHeights)
      storage.dataSource.update(updates)
      next

  private def read(block: BlockDiff): Option[Either[BlockDiffCodec.Rejected, UndoRecord]] =
    Some(Right(UndoRecord.of(block)))

  private def allKeys(dataSource: DataSource): Seq[ByteString] =
    dataSource
      .scanRange(namespace, Array.emptyByteArray, Array.fill[Byte](42)(0xff.toByte))
      .map((k, _) => ByteString(k))
      .toSeq

  dataSources.foreach { case (name, onDataSource) =>
    s"The changeset storage on $name" should "give back the record it was given, and none for a block it was not" taggedAs
      UnitTest in {
        onDataSource { dataSource =>
          val storage = new ChangesetStorage(dataSource)
          val block = diff(7)
          storage.undoOf(block) shouldBe None
          storage.put(block)
          storage.undoOf(block) shouldBe read(block)
          storage.undoUncached(7, block.blockHash) shouldBe read(block)
          // another hash at the height, and the hash at another height
          storage.undo(7, fill(0xee)) shouldBe None
          storage.undo(8, block.blockHash) shouldBe None
          // no redo record until the block is reversed
          storage.redoUncached(7, block.blockHash) shouldBe None

          // the bytes under the key are the codec's, and a tombstone is a record like any other
          ByteString(
            dataSource.getOptimized(namespace, ChangesetStorage.undoKey(7, block.blockHash)).get
          ) shouldBe ByteString(BlockDiffCodec.encode(block))
          val tombstone = diff(8).copy(changes = Map.empty, incomplete = true)
          storage.put(tombstone)
          storage.undoOf(tombstone) shouldBe read(tombstone)

          dataSource.update(storage.redoUpdates(7, block.blockHash, BlockDiffCodec.encode(redo(block))))
          storage.redoUncached(7, block.blockHash) shouldBe Some(Right(redo(block)))
          storage.undoOf(block) shouldBe read(block)
          storage.redoHeaderAndLength(7, block.blockHash).map(_._1) shouldBe
            storage.undoHeader(7, block.blockHash)
          dataSource.update(storage.redoRemoval(7, block.blockHash))
          storage.redoUncached(7, block.blockHash) shouldBe None
          storage.undoOf(block) shouldBe read(block)
        }
      }

    it should "keep a record for every block at a height, and put the records of a kind in the order of their heights" taggedAs
      UnitTest in {
        onDataSource { dataSource =>
          val storage = new ChangesetStorage(dataSource)
          // proof-of-work hashes begin with zero bytes: the height is what orders them
          val mined = diff(9).copy(number = 25000009, blockHash = ByteString(new Array[Byte](6)) ++ fill(0x5a, 26))
          val (first, sibling) = (diff(7, tag = 1), diff(7, tag = 2))
          Seq(mined, sibling, diff(200), first, diff(8)).foreach(storage.put)
          storage.hashesAt(7) shouldBe Seq(first.blockHash, sibling.blockHash)
          val keys = allKeys(dataSource)
          keys.map(_.drop(1).take(8)).map(number => BigInt(number.toArray)) shouldBe
            Seq[BigInt](7, 7, 8, 200, 25000009)
          keys.map(_.head).toSet shouldBe Set(BlockDiffCodec.UndoKind)
          keys.map(_.length).toSet shouldBe Set(BlockDiffCodec.KeyLength)
          // recording a block again changes nothing
          storage.put(first)
          allKeys(dataSource) shouldBe keys
        }
      }

    it should "prune the heights below a floor, a bounded number at a time, every sibling and both kinds" taggedAs
      UnitTest in {
        onDataSource { dataSource =>
          val storage = new ChangesetStorage(dataSource)
          val blocks = (1 to 10).map(diff(_)) :+ diff(3, tag = 9)
          blocks.foreach { block =>
            storage.put(block)
            dataSource.update(storage.redoUpdates(block.number, block.blockHash, BlockDiffCodec.encode(redo(block))))
          }
          def left: Set[(BigInt, Boolean, Boolean)] = blocks.map { block =>
            (
              block.number,
              storage.undoOf(block).isDefined,
              storage.redoUncached(block.number, block.blockHash).isDefined
            )
          }.toSet
          def from(height: Int): Set[(BigInt, Boolean, Boolean)] =
            (1 to 10).map(n => (BigInt(n), n >= height, n >= height)).toSet

          // at most three heights a batch
          storage.prune(from = 1, floor = 8, maxHeights = 3) shouldBe 4
          left shouldBe from(4)
          // the rest, up to the floor and not past it
          storage.prune(from = 4, floor = 8, maxHeights = 16) shouldBe 8
          left shouldBe from(8)
          allKeys(dataSource).size shouldBe 6
          // again, at the floor, and from above it: nothing changes
          storage.prune(4, 8) shouldBe 8
          storage.pruneUpdates(8, 8) shouldBe (Nil, BigInt(8))
          storage.pruneUpdates(9, 8) shouldBe (Nil, BigInt(9))
          left shouldBe from(8)
        }
      }

    it should "keep what a batch records after it pruned, at the first height it did not prune" taggedAs UnitTest in {
      onDataSource { dataSource =>
        val storage = new ChangesetStorage(dataSource)
        (1 to 5).foreach(n => storage.put(diff(n)))
        val (deletes, next) = storage.pruneUpdates(1, 6)
        next shouldBe 6
        dataSource.update(deletes ++ storage.recordUpdates(diff(6)))
        allKeys(dataSource) shouldBe Seq(ByteString(ChangesetStorage.undoKey(6, diff(6).blockHash)))
      }
    }

    it should "say why a stored value is not a record, and not call it absent" taggedAs UnitTest in {
      onDataSource { dataSource =>
        val storage = new ChangesetStorage(dataSource)
        val block = diff(7)
        val key = ChangesetStorage.undoKey(7, block.blockHash)
        val damaged = BlockDiffCodec.encode(block)
        damaged(145) = (damaged(145) ^ 0x10).toByte
        storage.write(key, damaged)
        storage.undoOf(block).map(_.left.map(_.reason)) shouldBe Some(Left(Rejection.BadCrc))

        // another block's record under this block's key
        storage.write(key, BlockDiffCodec.encode(diff(8)))
        storage.undoOf(block).map(_.left.map(_.reason)) shouldBe Some(Left(Rejection.KeyMismatch))
      }
    }
  }
