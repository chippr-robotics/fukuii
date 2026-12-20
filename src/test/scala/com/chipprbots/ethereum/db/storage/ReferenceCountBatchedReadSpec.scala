package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import scala.collection.mutable.ArrayBuffer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.db.storage.ReferenceCountNodeStorage.StoredNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.testing.Tags.*

/** B-1074: an update reads the stored records of the nodes it touches in one batched read (`multiGet`, chunked), not
  * one point read per node. What reaches the database must not change by a byte, nor the order it is written in. The
  * reference is the same class with `pointReads`, which reads each record when it needs it, as the code did before.
  *
  * Each scenario runs twice over its own database, once per read mode, and compares every write the data source took
  * (in order, with its bytes), the staged buffer's write order, the block's undo deltas, and the database after the
  * block is committed, undone, redone, pruned, rolled back and written to again by fresh instances (a restart).
  */
class ReferenceCountBatchedReadSpec extends AnyFlatSpec with Matchers:

  private val blockHash = kec256(ByteString("block-2"))

  private def key(i: Int): NodeHash = kec256(ByteString(s"key$i")) // not the hash of value(i): a non-hash key
  private def value(i: Int): NodeEncoded = ByteString(s"value$i").toArray

  // Keys that are the keccak of their node: the junk-wrapper rule only applies to these.
  private def node(i: Int): NodeEncoded = ByteString(s"node-$i-padded-past-thirty-two-bytes").toArray
  private def hashKey(i: Int): NodeHash = kec256(ByteString(node(i)))

  /** An in-memory data source that records every write, in order, and counts point and batched reads. */
  private class RecordingDataSource extends EphemDataSource(Map()):
    val writes: ArrayBuffer[Seq[(Seq[Byte], Option[Seq[Byte]])]] = ArrayBuffer.empty
    var pointReads: Int = 0
    var batchedReads: Int = 0

    private def op(key: Seq[Byte], value: Option[Seq[Byte]]): (Seq[Byte], Option[Seq[Byte]]) = key -> value

    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      writes += dataSourceUpdates.flatMap {
        case DataSourceUpdateOptimized(ns, toRemove, toUpsert) =>
          toRemove.map(k => op(ns.toSeq ++ k.toSeq, None)) ++
            toUpsert.map { case (k, v) => op(ns.toSeq ++ k.toSeq, Some(v.toSeq)) }
        case DataSourceUpdate(ns, toRemove, toUpsert) =>
          toRemove.map(k => op((ns ++ k).toSeq, None)) ++
            toUpsert.map { case (k, v) => op((ns ++ k).toSeq, Some(v.toSeq)) }
      }
      super.update(dataSourceUpdates)

    override def getOptimized(namespace: Namespace, key: Array[Byte]): Option[Array[Byte]] =
      pointReads += 1
      super.getOptimized(namespace, key)

    override def multiGetOptimized(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
      batchedReads += 1
      keys.map(k => super.getOptimized(namespace, k))

    def content: Map[Seq[Byte], Seq[Byte]] = storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap

  /** One database taken through blocks 1-4, reading records point by point or in batches. */
  private class Run(pointReads: Boolean):
    val dataSource: RecordingDataSource = new RecordingDataSource
    def nodeStorage: NodeStorage = new NodeStorage(dataSource)

    private def counted(storage: NodesStorage, bn: BigInt, recordSnapshots: Boolean = true): ReferenceCountNodeStorage =
      new ReferenceCountNodeStorage(storage, bn, recordSnapshots = recordSnapshots, pointReads = pointReads)

    // Block 1, direct: 600 keys once, the first 50 twice, and hashed nodes 0-9.
    locally {
      val genesis = counted(nodeStorage, 1)
      genesis.update(Nil, (0 until 600).map(i => key(i) -> value(i))) // more than one batch of MaxKeysPerRead
      genesis.update(Nil, (0 until 50).map(i => key(i) -> value(i)))
      genesis.update(Nil, (0 until 10).map(i => hashKey(i) -> node(i)))
      // Two junk entries under hashed keys, as a corrupt writer leaves them: a wrapper around the wrong bytes (counted
      // three times), and bytes that are no wrapper at all.
      nodeStorage.update(
        Nil,
        Seq(
          hashKey(100) -> encoding.storedNodeToBytes(StoredNode(ByteString("junk-bytes"), 3, BigInt(1))),
          hashKey(101) -> Array[Byte](1, 2, 3)
        )
      )
    }

    // Block 2, staged as `stageBlock` stages it.
    val buffered: BufferedNodeStorage = new BufferedNodeStorage(nodeStorage)
    val staged: ReferenceCountNodeStorage =
      new ReferenceCountNodeStorage(buffered, 2, trackNetDeltas = true, holdDeathRow = true, pointReads = pointReads)

    def executeBlock2(): Unit =
      (0 until 40).foreach { t =>
        val removes = (t * 6 until t * 6 + 6).map(key)
        // A node removed earlier in the block (in the buffer at refs 0) and upserted again; a node upserted twice in
        // one update; a node removed and upserted in one update; a stored node upserted (one more reference).
        val again = if t > 0 && t % 3 == 0 then Seq(key((t - 1) * 6)) else Nil
        val twice = Seq(key(20000 + t) -> value(20000 + t), key(20000 + t) -> value(20000 + t))
        val removeAndUpsert = if t % 4 == 1 then Seq(key(500 + t)) else Nil
        val stored = Seq(key(300 + t) -> value(300 + t))
        staged.update(
          removes ++ removeAndUpsert ++ removeAndUpsert, // and a removal twice in one update
          again.map(k => k -> value(0)) ++ twice ++ removeAndUpsert.map(k => k -> value(7)) ++ stored
        )
      }
      staged.update(Nil, Nil)
      // Hashed nodes: re-referenced, removed, junk wrapper replaced, unwrappable wrapper replaced as new.
      staged.update(Seq(hashKey(2)), (0 until 5).map(i => hashKey(i) -> node(i)))
      staged.update(Nil, Seq(hashKey(100) -> node(100), hashKey(101) -> node(101)))
      // One update larger than a batch, with duplicates and keys from the base and from the buffer.
      staged.update(
        (540 until 600).map(key),
        (0 until 1300).map(i => key(30000 + i % 1100) -> value(i)) ++ (240 until 260).map(i => key(i) -> value(i))
      )

    def bufferWrites: Seq[(Seq[Byte], Option[Seq[Byte]])] =
      staged.flushDeathRow()
      buffered.touchedKeys.map(k => k.toSeq -> buffered.get(k).map(_.toSeq))

    def commitBlock2(): Unit =
      val writes = ReferenceCountNodeStorage.abandonRecordWrites(2, blockHash, staged.netDeltas, buffered)
      if writes.nonEmpty then buffered.update(Nil, writes)
      staged.flushDeathRow()
      buffered.pending.commit()

    def block3Direct(): Unit =
      val direct = counted(nodeStorage, 3)
      direct.update((0 until 30).map(key), (0 until 30).map(i => key(40000 + i) -> value(i)))
      direct.update((40000 until 40010).map(key) :+ hashKey(1), Seq(hashKey(1) -> node(1)))

    def block3Bulk(): Unit =
      counted(nodeStorage, 3, recordSnapshots = false)
        .update((30 until 60).map(key), (0 until 700).map(i => key(50000 + i) -> value(i)))

    /** Fresh instances over the same database, as after a restart. */
    def block4AfterRestart(): Unit =
      val reopened = new NodeStorage(dataSource)
      counted(reopened, 4).update((60 until 90).map(key), (0 until 40).map(i => key(i) -> value(i)))

  private def both(scenario: Run => Unit): (Run, Run) =
    val old = new Run(pointReads = true)
    val batched = new Run(pointReads = false)
    scenario(old)
    scenario(batched)
    (old, batched)

  private def sameDatabase(old: Run, batched: Run): Unit =
    batched.dataSource.writes.toSeq shouldBe old.dataSource.writes.toSeq // every write, in order, byte for byte
    batched.dataSource.content shouldBe old.dataSource.content

  "Batched record reads" should "stage a block byte-identical to point reads, in the same order" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val (old, batched) = both(_.executeBlock2())
    batched.bufferWrites shouldBe old.bufferWrites
    batched.staged.netDeltas shouldBe old.staged.netDeltas
    old.commitBlock2()
    batched.commitBlock2()
    sameDatabase(old, batched)
    // The junk wrapper was replaced and kept its count; the unwrappable one was replaced as a new node.
    val replaced = encoding.storedNodeFromBytes(batched.nodeStorage.get(hashKey(100)).get)
    replaced.nodeEncoded shouldBe ByteString(node(100))
    replaced.references shouldBe 4
    encoding.storedNodeFromBytes(batched.nodeStorage.get(hashKey(101)).get).references shouldBe 1
  }

  it should "leave the same database through undo, redo, direct and bulk writes, prune, rollback, restart" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val (old, batched) = both { run =>
      run.executeBlock2()
      run.commitBlock2()
      ReferenceCountNodeStorage.undoBlock(2, blockHash, run.nodeStorage, inMemory = false)
      ReferenceCountNodeStorage.redoBlock(2, blockHash, run.nodeStorage, inMemory = false)
      run.block3Direct()
      run.block3Bulk()
      ReferenceCountNodeStorage.rollback(3, run.nodeStorage, inMemory = false)
      ReferenceCountNodeStorage.prune(1, run.nodeStorage, inMemory = false)
      ReferenceCountNodeStorage.prune(2, run.nodeStorage, inMemory = false)
      run.block4AfterRestart()
    }
    sameDatabase(old, batched)
  }

  it should "fail an update over an unwrappable record the same way, writing nothing" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    def attempt(run: Run, pointReads: Boolean): (String, Int) =
      val before = run.dataSource.writes.size
      // node(7) does not hash to hashKey(101), whose stored bytes do not unwrap: corrupt, thrown before any write.
      val error = intercept[CorruptNodeException] {
        new ReferenceCountNodeStorage(run.nodeStorage, 2, pointReads = pointReads)
          .update(Nil, Seq(key(1) -> value(1), hashKey(101) -> node(7)))
      }
      error.getMessage -> (run.dataSource.writes.size - before)
    val oldRun = new Run(pointReads = true)
    val batchedRun = new Run(pointReads = false)
    val (oldMessage, oldWrites) = attempt(oldRun, pointReads = true)
    val (batchedMessage, batchedWrites) = attempt(batchedRun, pointReads = false)
    batchedMessage shouldBe oldMessage
    oldWrites shouldBe 0
    batchedWrites shouldBe 0
    // A removal of it fails the same way.
    intercept[CorruptNodeException] {
      new ReferenceCountNodeStorage(batchedRun.nodeStorage, 2).update(Seq(hashKey(101)), Nil)
    }
    batchedRun.dataSource.content shouldBe oldRun.dataSource.content
  }

  it should "read an update's records in batches of MaxKeysPerRead, with no point read per node" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    def reads(pointReads: Boolean): (Int, Int) =
      val ds = new RecordingDataSource
      val storage = new ReferenceCountNodeStorage(new NodeStorage(ds), 1, pointReads = pointReads)
      storage.update((0 until 100).map(key), (0 until 1200).map(i => key(i) -> value(i)))
      ds.pointReads -> ds.batchedReads

    val (point, batched) = reads(pointReads = false)
    batched shouldBe 3 // 1200 distinct keys, 512 a batch
    point should be <= 2 // the block's snapshot count; no record read point by point
    val (oldPoint, oldBatched) = reads(pointReads = true)
    oldBatched shouldBe 0
    oldPoint should be >= 1200
  }
