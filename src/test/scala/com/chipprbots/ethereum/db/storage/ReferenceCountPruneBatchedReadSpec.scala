package com.chipprbots.ethereum.db.storage

import java.nio.file.Files
import java.nio.file.Path

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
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
  *
  * B-1077: the import scenario runs once per position of the `fukuii.db.state-node-reads` switches, each built from the
  * config as a node reads it, against all three off (the reads before B-1073 and B-1074): every switch, alone and
  * together, leaves the same database. Each arm also shows its switches reached the reads they name.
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
  trait Store:
    def dataSource: DataSource
    def reopen(): Unit
    def content: Map[Seq[Byte], Seq[Byte]]
    def close(): Unit

  /** An EphemDataSource that counts its batched reads, to see which switch reached which read. */
  final private class CountingEphemDataSource extends EphemDataSource(Map()):
    var batchedReads: Int = 0
    override def multiGetOptimized(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
      batchedReads += 1
      super.multiGetOptimized(namespace, keys)

  final private class EphemStore extends Store:
    val dataSource: CountingEphemDataSource = new CountingEphemDataSource
    def reopen(): Unit = ()
    def content: Map[Seq[Byte], Seq[Byte]] = dataSource.storage.map { case (k, v) => k.array().toSeq -> v.toSeq }.toMap
    def close(): Unit = ()

  /** The node column family of a RocksDB in a temp dir; a restart closes the database and opens the same files. */
  final private class RocksStore extends Store:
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

  /** The switches as a node reads them: its config, these three keys set, everything else the shipped defaults. */
  private def switches(prune: Boolean, upsert: Boolean, ownWrites: Boolean): StateNodeReads =
    StateNodeReads.fromConfig(
      ConfigFactory
        .parseString(
          s"""fukuii.db.state-node-reads {
             |  prune-batched-reads = $prune
             |  upsert-batched-reads = $upsert
             |  own-write-hash-skip = $ownWrites
             |}""".stripMargin
        )
        .withFallback(ConfigFactory.load())
    )

  private val allOff: StateNodeReads = switches(prune = false, upsert = false, ownWrites = false)

  /** Each switch alone, each switch off from the default, and the default. */
  private val positions: Seq[(String, StateNodeReads)] = Seq(
    "prune-batched-reads only" -> switches(prune = true, upsert = false, ownWrites = false),
    "upsert-batched-reads only" -> switches(prune = false, upsert = true, ownWrites = false),
    "own-write-hash-skip only" -> switches(prune = false, upsert = false, ownWrites = true),
    "prune-batched-reads off" -> switches(prune = false, upsert = true, ownWrites = true),
    "upsert-batched-reads off" -> switches(prune = true, upsert = false, ownWrites = true),
    "own-write-hash-skip off" -> switches(prune = true, upsert = true, ownWrites = false),
    "the default" -> switches(prune = true, upsert = true, ownWrites = true)
  )

  /** One node: a store, the basic-pruning state storage over it, and the switches of its reads. */
  final private class Arm(val store: Store, val reads: StateNodeReads):
    var allowDeletes: Boolean = true
    val roots: scala.collection.mutable.Map[String, ByteString] = scala.collection.mutable.Map.empty
    var state: ReferenceCountedStateStorage = open()

    /** Batched reads the data source took during trie writes (genesis, blocks) and during saves (prunes), and the reads
      * the staged blocks answered from their own writes. Counted on EphemDataSource only.
      */
    var updateBatches: Int = 0
    var pruneBatches: Int = 0
    var ownWriteReads: Long = 0L

    private def batches: Int = store.dataSource match
      case counting: CountingEphemDataSource => counting.batchedReads
      case _                                 => 0

    private def counted(add: Int => Unit)(f: => Unit): Unit =
      val before = batches
      f
      add(batches - before)

    private def open(): ReferenceCountedStateStorage =
      new ReferenceCountedStateStorage(
        new NodeStorage(store.dataSource),
        history,
        8L * 1024 * 1024,
        nodesMayBeDeleted = () => allowDeletes,
        reads = reads
      )

    /** The prune cursor and the decoded-node cache are gone, and a RocksDB is closed and opened again. */
    def restart(): Unit =
      store.reopen()
      state = open()

    def genesis(): Unit = counted(n => updateBatches += n) {
      val storage = state.getBackingStorage(0)
      val trie = (0 until keyCount).foldLeft(MerklePatriciaTrie[ByteString, ByteString](storage)) { (t, i) =>
        t.put(key(i), value("g", i))
      }
      roots("c0") = ByteString(trie.getRootHash)
    }

    /** Block `tag``bn` on `parent`: six transactions over the block's staged buffer, each persisting the trie,
      * committed with the block as import does. Even transactions delete a key and odd ones put it back, so nodes die
      * more than once in a block and its death row lists them more than once.
      */
    def run(bn: Int, parent: String, tag: String): Unit = counted(n => updateBatches += n) {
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
      val readsOfOwnWrites = staged.storage match
        case serializing: SerializingMptStorage => serializing.ownWriteReads
        case other                              => fail(s"a staged block's storage is ${other.getClass}")
      ownWriteReads += readsOfOwnWrites
      roots(s"$tag$bn") = root
    }

    def save(bn: Int, best: Int): Unit = counted(n => pruneBatches += n)(state.onBlockSave(bn, best)(() => ()))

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
        step("node deletion off")(arm => arm.allowDeletes = false)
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
    positions.foreach { case (positionName, position) =>
      val title = s"leave the database all three off leaves, step by step: $positionName ($storeName)"
      "The state-node-reads switches" should title taggedAs (UnitTest, DatabaseTest) in {
          val old = new Arm(newStore(), allOff)
          val arm = new Arm(newStore(), position)
          try
            var genesisKeys = Set.empty[Seq[Byte]]
            scenario.foreach { case (name, run) =>
              run(old)
              run(arm)
              val content = arm.store.content
              withClue(s"after $name: ") {
                content shouldBe old.store.content
                arm.roots shouldBe old.roots
              }
              if name == "genesis" then genesisKeys = content.keySet
            }
            // The sequence did delete nodes (genesis nodes the first blocks replaced), and the head state is whole.
            (genesisKeys -- arm.store.content.keySet) should not be empty
            (35 to 38).foreach { bn =>
              noException should be thrownBy arm.readWholeState(s"w$bn")
              noException should be thrownBy old.readWholeState(s"w$bn")
            }
            // Each switch reached the read it names, and only that one: all off reads point by point and hashes every
            // read; a switch on shows in its own read.
            old.ownWriteReads shouldBe 0L
            (arm.ownWriteReads > 0L) shouldBe position.ownWriteHashSkip
            if storeName == "EphemDataSource" then
              old.updateBatches shouldBe 0
              old.pruneBatches shouldBe 0
              (arm.updateBatches > 0) shouldBe position.upsertBatchedReads
              (arm.pruneBatches > 0) shouldBe position.pruneBatchedReads
          finally
            old.store.close()
            arm.store.close()
        }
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
  final private class CountingNodeStorage(ds: DataSource) extends NodeStorage(ds):
    var nodeGets: Int = 0
    var batches: Vector[Int] = Vector.empty
    override def get(key: NodeHash): Option[NodeEncoded] =
      if key.length == ReferenceCountNodeStorage.nodeKeyLength then nodeGets += 1
      super.get(key)
    override def multiGet(keys: Seq[NodeHash]): Seq[Option[NodeEncoded]] =
      batches = batches :+ keys.size
      super.multiGet(keys)

  stores.foreach { case (storeName, newStore) =>
    val reportTitle = s"report the same nodes in the same order, duplicates included, over chunks ($storeName)"
    "A batched prune read" should reportTitle taggedAs (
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

  "StateNodeReads" should "read every switch on from the shipped config, and each key alone" taggedAs UnitTest in {
    val shipped = ConfigFactory.load()
    Seq("prune-batched-reads", "upsert-batched-reads", "own-write-hash-skip").foreach { key =>
      withClue(s"$key is documented in base/db.conf: ")(shipped.hasPath(s"${StateNodeReads.Path}.$key") shouldBe true)
    }
    StateNodeReads.fromConfig(shipped) shouldBe StateNodeReads.Defaults
    StateNodeReads.Defaults shouldBe StateNodeReads(true, true, true)
    StateNodeReads.fromConfig(ConfigFactory.empty()) shouldBe StateNodeReads.Defaults
    def only(key: String): StateNodeReads =
      StateNodeReads.fromConfig(ConfigFactory.parseString(s"${StateNodeReads.Path}.$key = false"))
    only("prune-batched-reads") shouldBe StateNodeReads.Defaults.copy(pruneBatchedReads = false)
    only("upsert-batched-reads") shouldBe StateNodeReads.Defaults.copy(upsertBatchedReads = false)
    only("own-write-hash-skip") shouldBe StateNodeReads.Defaults.copy(ownWriteHashSkip = false)
    only("own-write-hash-skip").stagedOwnWritesBudget shouldBe 0L
    StateNodeReads.Defaults.stagedOwnWritesBudget shouldBe SerializingMptStorage.StagedOwnWritesBudget
  }
