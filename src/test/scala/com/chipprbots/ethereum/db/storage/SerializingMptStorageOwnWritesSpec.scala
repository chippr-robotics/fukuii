package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.testing.Tags.*

/** B-1074: a staged block's storage reads the trie nodes it wrote itself back without hashing them again, by comparing
  * the bytes it read with the bytes it hashed when it wrote them. Anything else it reads is hashed as before (H3):
  * bytes that differ from what it wrote, nodes stored raw (from peers), and everything past its budget.
  */
class SerializingMptStorageOwnWritesSpec extends AnyFlatSpec with Matchers:

  private val blockHash = kec256(ByteString("block-1"))

  private def key(i: Int): ByteString = kec256(ByteString(s"key$i"))
  private def slot(i: Int): ByteString = ByteString(s"slot-$i-padding-to-force-a-hashed-leaf-node")

  private def contentOf(ds: EphemDataSource): Map[Seq[Byte], Seq[Byte]] =
    ds.storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap

  /** 25 transactions over `storage`, each removing ten keys, writing two and reading three back: every transaction
    * starts from the root the previous one wrote, so it reads that transaction's nodes.
    */
  private def txs(storage: MptStorage, root0: ByteString): ByteString =
    (0 until 25).foldLeft(root0) { (root, t) =>
      val parent = MerklePatriciaTrie[ByteString, ByteString](root.toArray, storage)
      (0 until 3).foreach(i => parent.get(key(1000 + t - 1 - i)))
      val trie = (t * 10 until t * 10 + 10).foldLeft(parent)((tr, i) => tr.remove(key(i)))
      ByteString(trie.put(key(1000 + t), slot(t)).put(key(2000 + t), slot(t)).getRootHash)
    }

  private class Chain(archive: Boolean):
    val dataSource: EphemDataSource = EphemDataSource()
    // No decoded-node cache: every read reaches the store, so every read is one this change can skip a hash on.
    val stateStorage: StateStorage =
      if archive then new ArchiveStateStorage(new NodeStorage(dataSource))
      else new ReferenceCountedStateStorage(new NodeStorage(dataSource), 4, 0L)
    val root0: ByteString =
      val empty = MerklePatriciaTrie[ByteString, ByteString](stateStorage.getBackingStorage(0))
      ByteString((0 until 300).foldLeft(empty)((t, i) => t.put(key(i), slot(i))).getRootHash)

  "A staged block's storage" should "commit what direct execution writes, reading its own nodes unhashed" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    Seq(false, true).foreach { archive =>
      val direct = new Chain(archive)
      val staged = new Chain(archive)
      val directRoot = txs(direct.stateStorage.getBackingStorage(1), direct.root0)
      val st = staged.stateStorage.stageBlock(1)
      val stagedRoot = txs(st.storage, staged.root0)
      st.commitWith(1, blockHash, None)

      stagedRoot shouldBe directRoot
      st.storage.asInstanceOf[SerializingMptStorage].ownWriteReads should be > 25L
      // The staged block writes an undo record that direct execution does not; the rest is the same, byte for byte.
      val undoKeys: Set[Seq[Byte]] =
        Set(ReferenceCountNodeStorage.abandonRecordKey(blockHash), ReferenceCountNodeStorage.abandonIndexKey(1))
          .map(k => Namespaces.NodeNamespace.toSeq ++ k.toSeq)
      def withoutUndo(ds: EphemDataSource) = contentOf(ds).filterNot { case (k, _) => undoKeys.contains(k) }
      withoutUndo(staged.dataSource) shouldBe withoutUndo(direct.dataSource)
    }
  }

  /** A storage over a private buffer, as `stageBlock` builds one, with `budget` bytes for its own writes. */
  private class Staged(budget: Long):
    val dataSource: EphemDataSource = EphemDataSource()
    val buffered: BufferedNodeStorage = new BufferedNodeStorage(new NodeStorage(dataSource))
    val storage: SerializingMptStorage =
      new SerializingMptStorage(new ReferenceCountNodeStorage(buffered, 1), None, budget)
    val root: ByteString =
      val empty = MerklePatriciaTrie[ByteString, ByteString](storage)
      ByteString((0 until 50).foldLeft(empty)((t, i) => t.put(key(i), slot(i))).getRootHash)

  it should "hash a read whose bytes differ from what it wrote, and fail it when they are not the key's" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val run = new Staged(SerializingMptStorage.StagedOwnWritesBudget)
    val before = run.storage.ownWriteReads // building the trie read some of its nodes back already
    run.storage.get(run.root.toArray) // its own write, read back
    run.storage.ownWriteReads shouldBe before + 1
    // Something under the buffer changes the root's bytes: the read no longer matches what was hashed.
    val stored = encoding.storedNodeFromBytes(run.buffered.get(run.root).get)
    val tampered = stored.nodeEncoded.toArray
    tampered(tampered.length - 1) = (tampered(tampered.length - 1) ^ 1).toByte
    val rewrapped = encoding.storedNodeToBytes(stored.copy(nodeEncoded = ByteString(tampered)))
    run.buffered.update(Nil, Seq(run.root -> rewrapped))
    intercept[CorruptNodeException](run.storage.get(run.root.toArray))
    run.storage.ownWriteReads shouldBe before + 1
  }

  it should "hash nodes stored raw, which may come from peers" taggedAs (UnitTest, DatabaseTest) in {
    val run = new Staged(SerializingMptStorage.StagedOwnWritesBudget)
    val before = run.storage.ownWriteReads // building the trie read some of its nodes back already
    val good = MptTraversals.encodeNode(LeafNode(ByteString(Array[Byte](1, 2, 3)), slot(7)))
    val hash = kec256(ByteString(good))
    val junk = MptTraversals.encodeNode(LeafNode(ByteString(Array[Byte](1, 2, 3)), slot(8)))
    run.storage.storeRawNodes(Seq(hash -> junk)) // under the hash of other bytes
    intercept[CorruptNodeException](run.storage.get(hash.toArray))
    run.storage.ownWriteReads shouldBe before
    // A node stored raw under its own hash reads, hashed.
    val other = new Staged(SerializingMptStorage.StagedOwnWritesBudget)
    val otherBefore = other.storage.ownWriteReads
    other.storage.storeRawNodes(Seq(hash -> good))
    other.storage.get(hash.toArray) shouldBe a[LeafNode]
    other.storage.ownWriteReads shouldBe otherBefore
  }

  it should "hash every read past its budget, and remember nothing without one" taggedAs (UnitTest, DatabaseTest) in {
    Seq(0L, 1L).foreach { budget =>
      val run = new Staged(budget)
      val trie = MerklePatriciaTrie[ByteString, ByteString](run.root.toArray, run.storage)
      (0 until 50).foreach(i => trie.get(key(i)) shouldBe Some(slot(i)))
      run.storage.ownWriteReads shouldBe 0L
    }
    // Its own writes are the same nodes either way: one with a budget reads them all without a hash.
    val remembered = new Staged(SerializingMptStorage.StagedOwnWritesBudget)
    remembered.root shouldBe new Staged(0L).root
    val trie = MerklePatriciaTrie[ByteString, ByteString](remembered.root.toArray, remembered.storage)
    (0 until 50).foreach(i => trie.get(key(i)) shouldBe Some(slot(i)))
    remembered.storage.ownWriteReads should be > 0L
  }

  "A storage that is not a staged block's" should "hash every read, as before" taggedAs (UnitTest, DatabaseTest) in {
    val chain = new Chain(archive = false)
    val storage = chain.stateStorage.getBackingStorage(1).asInstanceOf[SerializingMptStorage]
    txs(storage, chain.root0)
    storage.ownWriteReads shouldBe 0L
  }
