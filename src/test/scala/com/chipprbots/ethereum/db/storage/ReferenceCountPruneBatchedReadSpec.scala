package com.chipprbots.ethereum.db.storage

import java.nio.file.Files
import java.nio.file.Path

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeEncoded
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.mpt.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.testing.TempDirs

/** B-1073: a prune reads its death row's nodes in batches (`multiGet`, one RocksDB `multiGetAsList` per chunk), where
  * it read them with one `get` per node. Pruning deletes state, so what it deletes, keeps and reports must not change
  * by a byte. Each case runs the old read (`batchedReads = false`) and the batched one over the same sequence and
  * compares the whole database after every step, on EphemDataSource and on a real RocksDB: EphemDataSource's
  * `multiGetOptimized` is the per-key loop, so only RocksDB runs the native batch.
  */
class ReferenceCountPruneBatchedReadSpec extends AnyFlatSpec with Matchers:

  private val history = 4
  private val keyCount = 300

  private def key(i: Int): ByteString = kec256(ByteString(s"k$i"))
  private def value(tag: String, i: Int): ByteString = ByteString(s"$tag-$i-padding-to-force-a-hashed-leaf-node")
  private def raw(i: Int): NodeEncoded = ByteString(s"node-$i").toArray
  private def hashOf(tag: String, bn: Int): ByteString = kec256(ByteString(s"block-$tag-$bn"))

  private def rocksConfig(dbPath: String): RocksDbConfig =
    new RocksDbConfig:
      override val createIfMissing: Boolean = true
      override val paranoidChecks: Boolean = true
      override val path: String = dbPath
      override val maxThreads: Int = 1
      override val maxOpenFiles: Int = 32
      override val verifyChecksums: Boolean = true
      override val levelCompaction: Boolean = true
      override val blockSize: Long = 16384
      override val blockCacheSize: Long = 33554432
      override val enableStatistics: Boolean = false

  /** Where an arm keeps its data, and how a restart opens it again. */
  private trait Store:
    def dataSource: DataSource
    def reopen(): Unit
    def content: Map[Seq[Byte], Seq[Byte]]
    def close(): Unit

  private final class EphemStore extends Store:
    val dataSource: EphemDataSource = EphemDataSource()
    def reopen(): Unit = ()
    def content: Map[Seq[Byte], Seq[Byte]] = dataSource.storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap
    def close(): Unit = ()

  /** The node column family of a RocksDB in a temp dir; a restart closes the database and opens the same files. */
  private final class RocksStore extends Store:
    private val dir: Path = Files.createTempDirectory("b1073-prune-reads")
    private var ds: RocksDbDataSource = open()
    private def open(): RocksDbDataSource =
      RocksDbDataSource(rocksConfig(dir.toAbsolutePath.toString), Namespaces.nsSeq)
    def dataSource: DataSource = ds
    def reopen(): Unit =
      ds.close()
      ds = open()
    def content: Map[Seq[Byte], Seq[Byte]] =
      ds.iterate(Namespaces.NodeNamespace)
        .compile
        .toVector
        .unsafeRunSync()(using IORuntime.global)
        .map {
          case Right((k, v)) => k.toSeq -> v.toSeq
          case Left(error)   => fail(s"iterating the node column family failed: $error")
        }
        .toMap
    def close(): Unit =
      try ds.destroy()
      finally TempDirs.deleteRecursively(dir)

  private val stores: Seq[(String, () => Store)] =
    Seq("EphemDataSource" -> (() => new EphemStore), "RocksDB" -> (() => new RocksStore))

  /** One node: a store, the basic-pruning state storage over it, and which read its prunes use. */
  private final class Arm(val store: Store, batched: Boolean):
    var allowDeletes: Boolean = true
    val roots: scala.collection.mutable.Map[String, ByteString] = scala.collection.mutable.Map.empty
    var state: ReferenceCountedStateStorage = open()

    private def open(): ReferenceCountedStateStorage =
      new ReferenceCountedStateStorage(
        new NodeStorage(store.dataSource),
        history,
        8L * 1024 * 1024,
        nodesMayBeDeleted = () => allowDeletes,
        pruneReadsBatched = batched
      )

    /** The prune cursor and the decoded-node cache are gone, and a RocksDB is closed and opened again. */
    def restart(): Unit =
      store.reopen()
      state = open()

    def genesis(): Unit =
      val storage = state.getBackingStorage(0)
      val trie = (0 until keyCount).foldLeft(MerklePatriciaTrie[ByteString, ByteString](storage)) { (t, i) =>
        t.put(key(i), value("g", i))
      }
      roots("c0") = ByteString(trie.getRootHash)

    /** Block `tag``bn` on `parent`: six transactions over the block's staged buffer, each persisting the trie,
      * committed with the block as import does. Even transactions delete a key and odd ones put it back, so nodes die
      * more than once in a block and its death row lists them more than once.
      */
    def run(bn: Int, parent: String, tag: String): Unit =
      val staged = state.stageBlock(bn)
      val root = (0 until 6).foldLeft(roots(parent)) { (acc, t) =>
        val trie = MerklePatriciaTrie[ByteString, ByteString](acc.toArray, staged.storage)
        val touched = (0 until 8).map(j => (bn * 31 + t * 7 + j * 13) % keyCount)
        val written = touched.foldLeft(trie)((tr, i) => tr.put(key(i), value(s"$tag$bn.$t", i)))
        val churned =
          if t % 2 == 0 then written.remove(key((bn * 5 + t) % keyCount))
          else written.put(key((bn * 5 + t - 1) % keyCount), value(s"$tag$bn.back", t))
        ByteString(churned.getRootHash)
      }
      staged.commitWith(bn, hashOf(tag, bn), None)
      roots(s"$tag$bn") = root

    def save(bn: Int, best: Int): Unit = state.onBlockSave(bn, best)(() => ())

    /** Reads every key of a state: throws `MissingNodeException` if a prune deleted a node it still uses. */
    def readWholeState(root: String): Unit =
      val trie = MerklePatriciaTrie[ByteString, ByteString](roots(root).toArray, state.getReadOnlyStorage)
      (0 until keyCount).foreach(i => trie.get(key(i)))

  private def step(name: String)(f: Arm => Unit): (String, Arm => Unit) = name -> f

  /** `tag``from`..`tag``to` imported one at a time, each saved with its parent as the best block. */
  private def importLinear(tag: String, from: Int, to: Int, parent: String): Seq[(String, Arm => Unit)] =
    (from to to).map { bn =>
      step(s"$tag$bn") { arm =>
        arm.run(bn, if bn == from then parent else s"$tag${bn - 1}", tag)
        arm.save(bn, bn - 1)
      }
    }

  /** Imports, two restarts, a branch saved past the prune window and adopted by a reorg (the prune catches up),
    * siblings at one height abandoned and re-adopted, a duplicate commit, a stretch with node deletion off, and a tip
    * rolled back and re-imported. History 4, so heights from 1 to 34 are pruned along the way.
    */
  private val scenario: Seq[(String, Arm => Unit)] =
    Seq(step("genesis")(_.genesis())) ++
      importLinear("c", 1, 12, "c0") ++
      Seq(step("restart at c12")(_.restart())) ++
      importLinear("c", 13, 14, "c12") ++
      (12 to 20).map { bn =>
        step(s"x$bn saved with the head at c14") { arm =>
          arm.run(bn, if bn == 12 then "c11" else s"x${bn - 1}", "x")
          arm.save(bn, 14)
        }
      } ++
      Seq(
        step("reorg to x20: c12..c14 abandoned") { arm =>
          arm.state.onBlocksAbandoned((14 to 12 by -1).map(bn => BigInt(bn) -> hashOf("c", bn)))
        },
        step("x21, the prune catches up") { arm =>
          arm.run(21, "x20", "x")
          arm.save(21, 20)
        },
        step("y22") { arm =>
          arm.run(22, "x21", "y")
          arm.save(22, 21)
        },
        step("z22, a sibling at the same height") { arm =>
          arm.run(22, "x21", "z")
          arm.save(22, 21)
        },
        step("y22 abandoned")(_.state.onBlocksAbandoned(Seq(BigInt(22) -> hashOf("y", 22)))),
        step("y22 readopted, z22 abandoned") { arm =>
          arm.state.onBlocksReadopted(Seq(BigInt(22) -> hashOf("y", 22)))
          arm.state.onBlocksAbandoned(Seq(BigInt(22) -> hashOf("z", 22)))
        },
        step("z22 readopted, y22 abandoned") { arm =>
          arm.state.onBlocksReadopted(Seq(BigInt(22) -> hashOf("z", 22)))
          arm.state.onBlocksAbandoned(Seq(BigInt(22) -> hashOf("y", 22)))
        },
        step("z22 committed again (dropped as a duplicate)") { arm =>
          arm.run(22, "x21", "z")
          arm.save(22, 21)
        },
        step("node deletion off") { arm => arm.allowDeletes = false }
      ) ++
      importLinear("z", 23, 25, "z22") ++
      Seq(step("node deletion on, restart at z25") { arm =>
        arm.allowDeletes = true
        arm.restart()
      }) ++
      importLinear("z", 26, 32, "z25") ++
      Seq(
        step("z32 rolled back")(_.state.onBlockRollback(32, 31)(() => ())),
        step("w32 imported in its place") { arm =>
          arm.run(32, "z31", "w")
          arm.save(32, 31)
        },
        step("restart at w32")(_.restart())
      ) ++
      importLinear("w", 33, 38, "w32")

  stores.foreach { case (storeName, newStore) =>
    "A batched prune read" should s"leave the database the per-node read leaves, step by step ($storeName)" taggedAs (
      UnitTest,
      DatabaseTest
    ) in {
      val old = new Arm(newStore(), batched = false)
      val batched = new Arm(newStore(), batched = true)
      try
        var genesisKeys = Set.empty[Seq[Byte]]
        scenario.foreach { case (name, run) =>
          run(old)
          run(batched)
          val content = batched.store.content
          withClue(s"after $name: ") {
            content shouldBe old.store.content
            batched.roots shouldBe old.roots
          }
          if name == "genesis" then genesisKeys = content.keySet
        }
        // The sequence did delete nodes (genesis nodes the first blocks replaced), and the head state is whole.
        (genesisKeys -- batched.store.content.keySet) should not be empty
        (35 to 38).foreach { bn =>
          noException should be thrownBy batched.readWholeState(s"w$bn")
          noException should be thrownBy old.readWholeState(s"w$bn")
        }
      finally
        old.store.close()
        batched.store.close()
    }
  }

  /** Height 2's death row spans three read chunks. Every node is killed; the first 100 are brought back and killed
    * again (listed twice), 100..149 are brought back for good, 200..249 are used again at height 3, and 300..309 are
    * gone before the prune.
    */
  private val rowNodes = 2 * ReferenceCountNodeStorage.PruneReadChunkSize + 552
  private val rowLength = rowNodes + 100

  private def deathRowFixture(nodes: NodeStorage): Unit =
    new ReferenceCountNodeStorage(nodes, 1).update(Nil, (0 until rowNodes).map(i => key(i) -> raw(i)))
    val atTwo = new ReferenceCountNodeStorage(nodes, 2)
    atTwo.update((0 until rowNodes).map(key), Nil)
    atTwo.update(Nil, (0 until 150).map(i => key(i) -> raw(i)))
    atTwo.update((0 until 100).map(key), Nil)
    val atThree = new ReferenceCountNodeStorage(nodes, 3)
    atThree.update(Nil, (200 until 250).map(i => key(i) -> raw(i)))
    atThree.update((200 until 250).map(key), Nil)
    nodes.update((300 until 310).map(key), Nil)

  /** Counts the node reads a prune makes: point reads of 32-byte keys (trie nodes; the row, count and index keys are
    * shorter) and the keys of each batched read.
    */
  private final class CountingNodeStorage(ds: DataSource) extends NodeStorage(ds):
    var nodeGets: Int = 0
    var batches: Vector[Int] = Vector.empty
    override def get(key: NodeHash): Option[NodeEncoded] =
      if key.length == ReferenceCountNodeStorage.nodeKeyLength then nodeGets += 1
      super.get(key)
    override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
      batches = batches :+ keys.size
      super.multiGet(keys)

  stores.foreach { case (storeName, newStore) =>
    it should s"report the same nodes in the same order, duplicates included, over chunks ($storeName)" taggedAs (
      UnitTest,
      DatabaseTest
    ) in {
      val old = newStore()
      val batched = newStore()
      try
        val removed = Seq(old -> false, batched -> true).map { case (store, batchedReads) =>
          val nodes = new NodeStorage(store.dataSource)
          deathRowFixture(nodes)
          ReferenceCountNodeStorage.pruneReporting(2, nodes, inMemory = false, batchedReads = batchedReads)
        }
        removed(1) shouldBe removed(0)
        batched.content shouldBe old.content
        removed(1).size shouldBe rowLength - 50 - 50 - 10
        removed(1).count(_ == key(0)) shouldBe 2
        removed(1) should not contain key(120)
        removed(1) should not contain key(220)
        removed(1) should not contain key(305)
        new NodeStorage(batched.dataSource).get(key(0)) shouldBe None
        new NodeStorage(batched.dataSource).get(key(120)) should not be empty
      finally
        old.close()
        batched.close()
    }

    it should s"throw for a wrapper that does not unwrap and write nothing, as before ($storeName)" taggedAs (
      UnitTest,
      DatabaseTest
    ) in {
      val old = newStore()
      val batched = newStore()
      try
        val errors = Seq(old -> false, batched -> true).map { case (store, batchedReads) =>
          val nodes = new NodeStorage(store.dataSource)
          deathRowFixture(nodes)
          nodes.update(Nil, Seq(key(1500) -> Array(0xff.toByte)))
          val before = store.content
          val error = intercept[Exception] {
            ReferenceCountNodeStorage.pruneReporting(2, nodes, inMemory = false, batchedReads = batchedReads)
          }
          store.content shouldBe before
          error.getClass
        }
        errors(1) shouldBe errors(0)
      finally
        old.close()
        batched.close()
    }
  }

  it should "read the death row's nodes in chunks of PruneReadChunkSize, with no per-node read" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val chunk = ReferenceCountNodeStorage.PruneReadChunkSize
    Seq(true, false).foreach { batchedReads =>
      val nodes = new CountingNodeStorage(EphemDataSource())
      deathRowFixture(nodes)
      nodes.nodeGets = 0
      nodes.batches = Vector.empty
      ReferenceCountNodeStorage.pruneReporting(2, nodes, inMemory = false, batchedReads = batchedReads)
      if batchedReads then
        nodes.nodeGets shouldBe 0
        nodes.batches shouldBe Vector(chunk, chunk, rowLength - 2 * chunk)
      else
        nodes.nodeGets shouldBe rowLength
        nodes.batches shouldBe empty
    }
  }
