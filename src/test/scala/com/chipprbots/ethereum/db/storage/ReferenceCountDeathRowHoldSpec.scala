package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*

/** B-1062: a staged block holds its death row (`dr<bn>`) in memory and writes it once, instead of reading the whole row
  * back and writing it again on every update (once per transaction before Byzantium: quadratic in the nodes a block
  * kills). What reaches the database must not change by a byte. The reference here is the same class without
  * `holdDeathRow`, which runs the old code unchanged: read the row, append, write the row, every update.
  */
class ReferenceCountDeathRowHoldSpec extends AnyFlatSpec with Matchers:

  private val bn = BigInt(2)
  private val blockHash = kec256(ByteString("block-2"))

  private def key(i: Int): NodeHash = kec256(ByteString(s"key$i"))
  private def value(i: Int): NodeEncoded = ByteString(s"value$i").toArray

  private def contentOf(ds: EphemDataSource): Map[Seq[Byte], Seq[Byte]] =
    ds.storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap

  /** One block's per-transaction updates over a private buffer, as `stageBlock` runs them. */
  private class Run(hold: Boolean, genesisKeys: Int = 400, sibling: Boolean = false, baseMidBlock: Boolean = false):
    val dataSource: EphemDataSource = EphemDataSource()
    val nodeStorage = new NodeStorage(dataSource)

    // Block 1: every key once, the first 50 twice (their first removal at block 2 leaves them alive).
    private val genesis = new ReferenceCountNodeStorage(nodeStorage, 1)
    genesis.update(Nil, (0 until genesisKeys).map(i => key(i) -> value(i)))
    genesis.update(Nil, (0 until 50).map(i => key(i) -> value(i)))

    // A sibling at the same height, committed before this block is staged: `dr<2>` is already there.
    if sibling then new ReferenceCountNodeStorage(nodeStorage, bn).update(Seq(key(genesisKeys - 1)), Nil)

    val buffered = new BufferedNodeStorage(nodeStorage)
    val counted = new ReferenceCountNodeStorage(buffered, bn, trackNetDeltas = true, holdDeathRow = hold)

    /** Transactions `from until txs`; transaction t kills six nodes, re-creates and kills again one killed before,
      * upserts one node twice, and some transactions are small (4 or fewer changes) or empty.
      */
    def execute(txs: Int, from: Int = 0): Unit =
      (from until txs).foreach { t =>
        // A sibling commits under the buffer before this block's first death: the row is read through until then.
        if baseMidBlock && t == 4 then
          new ReferenceCountNodeStorage(nodeStorage, bn).update(Seq(key(genesisKeys - 2)), Nil)
        if t % 11 == 10 then counted.update(Nil, Nil)
        else if t % 5 == 4 then counted.update(Nil, Seq(key(10000 + t) -> value(10000 + t)))
        else
          val removes = (t * 6 until t * 6 + 6).map(key)
          val again = if t % 7 == 0 && t > 0 then Seq((t - 1) * 6) else Nil // dead last update: zeroed twice
          val twice =
            if t % 2 == 0 then Seq(key(20000 + t) -> value(20000 + t), key(20000 + t) -> value(20000 + t))
            else Nil
          counted.update(removes ++ again.map(key), again.map(i => key(i) -> value(i)) ++ twice)
      }

    /** The buffer's writes in order, as `pending` hands them over (the held row written first, as stageBlock does). */
    def buffer: Seq[(Seq[Byte], Option[Seq[Byte]])] =
      counted.flushDeathRow()
      buffered.touchedKeys.map(k => k.toSeq -> buffered.get(k).map(_.toSeq))

    def commit(): Unit =
      val writes = ReferenceCountNodeStorage.abandonRecordWrites(bn, blockHash, counted.netDeltas, buffered)
      if writes.nonEmpty then buffered.update(Nil, writes)
      counted.flushDeathRow()
      buffered.pending.commit()

    def content: Map[Seq[Byte], Seq[Byte]] = contentOf(dataSource)

  private def pair(txs: Int, sibling: Boolean, baseMidBlock: Boolean = false): (Run, Run) =
    val old = new Run(hold = false, sibling = sibling, baseMidBlock = baseMidBlock)
    val held = new Run(hold = true, sibling = sibling, baseMidBlock = baseMidBlock)
    old.execute(txs)
    held.execute(txs)
    (old, held)

  "A held death row" should "buffer and commit byte-identical rows over many per-tx updates" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    Seq((false, false), (true, false), (false, true)).foreach { case (sibling, baseMidBlock) =>
      val (old, held) = pair(txs = 60, sibling, baseMidBlock)
      held.buffer shouldBe old.buffer // same keys, same order, same bytes
      val row = held.buffered.get(ReferenceCountNodeStorage.drRowKey(bn)).get
      row.length should be > 32 * 150 // the block killed hundreds of nodes (223)
      old.commit()
      held.commit()
      held.content shouldBe old.content
    }
  }

  it should "leave the same database after pruning the block" taggedAs (UnitTest, DatabaseTest) in {
    Seq(false, true).foreach { sibling =>
      val (old, held) = pair(txs = 60, sibling)
      old.commit()
      held.commit()
      val before = held.content
      ReferenceCountNodeStorage.prune(bn, old.nodeStorage, inMemory = false)
      ReferenceCountNodeStorage.prune(bn, held.nodeStorage, inMemory = false)
      held.content shouldBe old.content
      held.content.size should be < before.size // the prune deleted the dead nodes
    }
  }

  it should "leave the same database after rolling the block back" taggedAs (UnitTest, DatabaseTest) in {
    Seq(false, true).foreach { sibling =>
      val (old, held) = pair(txs = 60, sibling)
      old.commit()
      held.commit()
      ReferenceCountNodeStorage.rollback(bn, old.nodeStorage, inMemory = false)
      ReferenceCountNodeStorage.rollback(bn, held.nodeStorage, inMemory = false)
      held.content shouldBe old.content
      held.nodeStorage.get(ReferenceCountNodeStorage.drRowKey(bn)) shouldBe None
    }
  }

  it should "write nothing for the death row before the block's first death, and keep a flush idempotent" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val run = new Run(hold = true)
    run.execute(txs = 8) // keys 0..47 are referenced twice: no death yet
    run.buffered.get(ReferenceCountNodeStorage.drRowKey(bn)) shouldBe None
    run.execute(txs = 20, from = 8)
    val once = run.buffer
    run.buffer shouldBe once
  }

  it should "copy death-row bytes linearly in the nodes a block kills, the old code quadratically" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    def copied(hold: Boolean, txs: Int): (Long, Int) =
      val run = new Run(hold, genesisKeys = txs * 6 + 10)
      run.execute(txs)
      run.counted.flushDeathRow()
      run.counted.deathRowBytesCopied -> run.buffered.get(ReferenceCountNodeStorage.drRowKey(bn)).get.length

    val (held100, row100) = copied(hold = true, txs = 100)
    val (held200, row200) = copied(hold = true, txs = 200)
    val (old200, oldRow200) = copied(hold = false, txs = 200)
    oldRow200 shouldBe row200
    // held: each key appended once, plus the first write and the flush; bounded by a small multiple of the row
    held100 should be <= 4L * row100
    held200 should be <= 4L * row200
    // the old code reads and writes the whole row on every update
    old200 should be > 20L * row200
  }

  "stageBlock" should "commit what direct execution writes when transactions delete many nodes" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    class Chain:
      val dataSource: EphemDataSource = EphemDataSource()
      val stateStorage = new ReferenceCountedStateStorage(new NodeStorage(dataSource), 4, 8L * 1024 * 1024)
      val root0: ByteString =
        val empty = MerklePatriciaTrie[ByteString, ByteString](stateStorage.getBackingStorage(0))
        val trie = (0 until 300).foldLeft(empty) { (t, i) =>
          t.put(key(i), ByteString(s"slot-$i-padding-to-force-a-hashed-leaf-node"))
        }
        ByteString(trie.getRootHash)

      /** 25 transactions, each removing ten keys and writing one. */
      def txs(storage: MptStorage): ByteString =
        (0 until 25).foldLeft(root0) { (root, t) =>
          val parent = MerklePatriciaTrie[ByteString, ByteString](root.toArray, storage)
          val trie = (t * 10 until t * 10 + 10).foldLeft(parent)((tr, i) => tr.remove(key(i)))
          ByteString(trie.put(key(1000 + t), ByteString(s"new-$t-padding-to-force-a-hashed-leaf-node")).getRootHash)
        }

    val direct = new Chain
    val staged = new Chain
    val directRoot = direct.txs(direct.stateStorage.getBackingStorage(1))
    val st = staged.stateStorage.stageBlock(1)
    val stagedRoot = staged.txs(st.storage)
    st.commitWith(1, blockHash, None)

    stagedRoot shouldBe directRoot
    val drKey = ReferenceCountNodeStorage.drRowKey(1)
    val nodes = new NodeStorage(staged.dataSource)
    nodes.get(drKey).map(_.toSeq) shouldBe new NodeStorage(direct.dataSource).get(drKey).map(_.toSeq)
    nodes.get(drKey).get.length should be > 32 * 100
    // direct execution writes no undo record; drop it before comparing the rest
    val undoKeys: Set[Seq[Byte]] =
      Set(ReferenceCountNodeStorage.abandonRecordKey(blockHash), ReferenceCountNodeStorage.abandonIndexKey(1))
        .map(k => Namespaces.NodeNamespace.toSeq ++ k.toSeq)
    def withoutUndo(ds: EphemDataSource) = contentOf(ds).filterNot { case (k, _) => undoKeys.contains(k) }
    withoutUndo(staged.dataSource) shouldBe withoutUndo(direct.dataSource)
  }
