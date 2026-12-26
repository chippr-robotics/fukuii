package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceClosedException
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceException
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.mpt.HexPrefix
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.CorruptNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingNodeException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingRootNodeException
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NodesKeyValueStorage
import com.chipprbots.ethereum.mpt.NullNode
import com.chipprbots.ethereum.testing.Tags.*

/** A stored entry that is not the node its key names reads as a missing node, never as a decode error (spec 022 T062).
  *
  * The three classes are the ones the T062 run injected on Mordor: 0x01 (no RLP list, "Invalid Node"), 0xc1 (a list
  * header with nothing behind it, an out-of-bounds read) and 0x80 (decodes, to an empty value, and served a balance of
  * 0 over RPC with no error).
  */
class SerializingMptStorageCorruptSpec extends AnyFlatSpec with Matchers:

  private val leaf: Array[Byte] =
    MptTraversals.encodeNode(LeafNode(ByteString(Array.fill[Byte](4)(3)), ByteString(Array.fill[Byte](40)(4))))
  private val leafHash: NodeHash = ByteString(kec256(leaf))

  private val classes: Seq[(String, Array[Byte])] =
    Seq("invalid-node" -> Array(0x01.toByte), "out-of-bounds" -> Array(0xc1.toByte), "null-node" -> Array(0x80.toByte))

  /** Raw bytes under their key, as archive pruning keeps them. */
  private class Archive:
    val nodes: NodeStorage = new NodeStorage(EphemDataSource())
    val store: SerializingMptStorage = StateStorage.mptStorageFromNodeStorage(nodes)

  /** The same, with a decoded-node cache in front of it for execution. */
  private class Cached extends Archive:
    val cache: DecodedNodeCache = DecodedNodeCache.withOwnBudget(1024L * 1024, strongValues = true)
    val backing = new SerializingMptStorage(new ArchiveNodeStorage(nodes), Some(cache))

    /** The entry reads as corrupt through the store and through the cache, which keeps nothing from it. */
    def corruptThroughBoth(hash: NodeHash): Unit =
      Seq(backing, backing.cachedForExecution).foreach(corruptAt(_, hash))
      withClue("the decoded-node cache keeps nothing from it: ")(cache.entries shouldBe 0)

  private def corruptAt(store: MptStorage, hash: NodeHash): CorruptNodeException =
    val thrown = intercept[CorruptNodeException](store.get(hash.toArray))
    thrown.hash shouldBe hash
    thrown

  "SerializingMptStorage.get" should "read each corrupt class stored raw under a node's key as a corrupt node" taggedAs (
    UnitTest,
    StateTest
  ) in {
    classes.foreach { case (name, bytes) =>
      withClue(s"$name: ") {
        val arc = new Archive
        arc.nodes.put(leafHash, bytes)
        corruptAt(arc.store, leafHash) shouldBe a[MissingNodeException]
      }
    }
  }

  it should "read each corrupt class as a corrupt node through the execution cache, which keeps none" taggedAs (
    UnitTest,
    StateTest
  ) in {
    classes.foreach { case (name, bytes) =>
      withClue(s"$name: ") {
        val c = new Cached
        c.nodes.put(leafHash, bytes)
        c.corruptThroughBoth(leafHash)
      }
    }
  }

  it should "keep what reading the entry threw as the cause, through the trie's walk too" taggedAs (
    UnitTest,
    StateTest
  ) in {
    // Keccak first (H3): bytes that fail their hash are never decoded, so what keeps a cause is bytes that pass it.
    val outOfBounds = Array(0xc1.toByte)
    val outOfBoundsKey = ByteString(kec256(outOfBounds))
    val arc = new Archive
    arc.nodes.put(outOfBoundsKey, outOfBounds)
    val thrown = corruptAt(arc.store, outOfBoundsKey)
    thrown.getCause should not be null
    thrown.getCause.isInstanceOf[CorruptNodeException] shouldBe false
    (thrown.withLocation(ByteString(Array[Byte](0))).getCause should be).theSameInstanceAs(thrown.getCause)
    withClue("a bare value that fails its hash threw nothing, so it has no cause: ") {
      arc.nodes.put(leafHash, Array(0x80.toByte))
      corruptAt(arc.store, leafHash).getCause shouldBe null
    }
  }

  it should "still decode the empty trie's root, the one bare value stored under its own hash" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val emptyRoot = ByteString(MerklePatriciaTrie.EmptyRootHash)
    val arc = new Archive
    arc.nodes.put(emptyRoot, MerklePatriciaTrie.EmptyEncoded)
    arc.store.get(emptyRoot.toArray) shouldBe NullNode
  }

  it should "decode a good node, and say an absent one is missing, not corrupt" taggedAs (UnitTest, StateTest) in {
    val arc = new Archive
    arc.nodes.put(leafHash, leaf)
    arc.store.get(leafHash.toArray).hash.toSeq shouldBe leafHash.toSeq
    val absent = ByteString(kec256(Array[Byte](7, 7, 7)))
    val missing = intercept[MissingNodeException](arc.store.get(absent.toArray))
    missing shouldBe a[MissingRootNodeException]
    missing.isInstanceOf[CorruptNodeException] shouldBe false
  }

  it should "let a failing database through as it is: a disk error is never called corrupt" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val failures: Seq[RuntimeException] = Seq(
      RocksDbDataSourceException("read failed", new RuntimeException("io")),
      RocksDbDataSourceClosedException("closed"),
      new MissingNodeException(leafHash)
    )
    failures.foreach { failure =>
      val failing = new NodesKeyValueStorage:
        override def get(key: NodeHash): Option[NodeEncoded] = throw failure
        override def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, NodeEncoded)]): NodesKeyValueStorage =
          this
        override def persist(): Unit = ()
      withClue(s"${failure.getClass.getSimpleName}: ") {
        val thrown = intercept[RuntimeException](new SerializingMptStorage(failing).get(leafHash.toArray))
        (thrown should be).theSameInstanceAs(failure)
      }
    }
  }

  it should "keep the corrupt type through the trie's walk, with the position it was met at" taggedAs (
    UnitTest,
    StateTest
  ) in {
    import MerklePatriciaTrie.defaultByteArraySerializable
    val arc = new Archive
    arc.nodes.put(leafHash, Array(0x01.toByte))
    val trie = MerklePatriciaTrie[Array[Byte], Array[Byte]](leafHash.toArray, arc.store)
    val thrown = intercept[CorruptNodeException](trie.get(Array[Byte](1, 2)))
    thrown.hash shouldBe leafHash
    thrown.location shouldBe Some(ByteString(HexPrefix.encode(Array.empty[Byte], isLeaf = false)))
  }

  it should "log a corrupt hash once, and forget the least recently met past its bound" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val first = ByteString(kec256("logged once".getBytes))
    SerializingMptStorage.firstReport(first) shouldBe true
    SerializingMptStorage.firstReport(first) shouldBe false
    (0 until SerializingMptStorage.MaxLoggedCorrupt).foreach(i =>
      SerializingMptStorage.firstReport(ByteString(kec256(s"other $i".getBytes)))
    )
    withClue("bounded, so the first one is forgotten and would log again: ") {
      SerializingMptStorage.firstReport(first) shouldBe true
    }
  }

  "PrefetchNodeReader" should "fail a corrupt node's read as a hint, caching and counting nothing" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val arc = new Archive
    arc.nodes.put(leafHash, Array(0x80.toByte))
    val cache = DecodedNodeCache.withOwnBudget(1024L * 1024)
    val reader = new PrefetchNodeReader(arc.store, Some(cache), 1024L * 1024)
    corruptAt(reader, leafHash)
    cache.entries shouldBe 0
    reader.nodesLoaded shouldBe 0L
  }

  // ---- H3: keccak on every read that reaches the store -------------------------------------------------------------

  /** Another leaf's bytes: a valid node, which decodes, under the leaf's key. */
  private val otherLeaf: Array[Byte] =
    MptTraversals.encodeNode(LeafNode(ByteString(Array.fill[Byte](4)(5)), ByteString(Array.fill[Byte](40)(6))))

  "SerializingMptStorage.get (H3)" should "read a list stored under the wrong hash as a corrupt node, through the store and the execution cache" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val arc = new Archive
    arc.nodes.put(leafHash, otherLeaf)
    corruptAt(arc.store, leafHash)
    val c = new Cached
    c.nodes.put(leafHash, otherLeaf)
    c.corruptThroughBoth(leafHash)
  }

  "SerializingMptStorage.multiGetNodes (H3)" should "read a list stored under the wrong hash as a corrupt node, naming its key" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val arc = new Archive
    arc.nodes.put(leafHash, otherLeaf)
    intercept[CorruptNodeException](arc.store.multiGetNodes(Seq(leafHash.toArray))).hash shouldBe leafHash
  }

  it should "name the corrupt entry of a batch, and still read good and absent entries" taggedAs (
    UnitTest,
    StateTest
  ) in {
    val goodHash = ByteString(kec256(otherLeaf))
    val absent = ByteString(kec256(Array[Byte](7, 7, 7)))
    val arc = new Archive
    arc.nodes.put(goodHash, otherLeaf)
    arc.nodes.put(leafHash, Array[Byte](1, 2, 3))
    intercept[CorruptNodeException](
      arc.store.multiGetNodes(Seq(goodHash.toArray, leafHash.toArray, absent.toArray))
    ).hash shouldBe leafHash
    arc.store.multiGetNodes(Seq(goodHash.toArray, absent.toArray)).map(_.map(n => ByteString(n.hash))) shouldBe
      Seq(Some(goodHash), None)
  }
