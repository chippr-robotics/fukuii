package com.chipprbots.ethereum.consensus.pow

import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.Executor

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.pow.miners.EthashDagFile
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S1 (T005): the shared full-DAG provider, current and next epoch.
  *
  * A real DAG of a modern epoch is 3–4 GiB, so the DAGs here are tiny: `numItemsOf` gives each epoch a few hundred
  * items, and the light cache is a small synthetic one per seed. The file layout, naming, reuse check and generation
  * are the production `EthashDagFile` ones. Background generation runs on a manual executor the test drains, so there
  * is no sleep and no race.
  */
class EthashDatasetProviderSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val numItems: Int = 256

  /** A light cache of 16 hash-sized rows, distinct per seed: enough for `calcDatasetItem`, tiny to build. */
  private def syntheticCache(epoch: Long, seed: ByteString): Array[Int] =
    val words = 16 * 16
    val out = new Array[Int](words)
    var h = kec256((seed ++ ByteString(BigInt(epoch).toByteArray)).toArray)
    var i = 0
    while i < words do
      if i % 8 == 0 && i > 0 then h = kec256(h)
      val o = (i % 8) * 4
      out(i) = ((h(o) & 0xff) << 24) | ((h(o + 1) & 0xff) << 16) | ((h(o + 2) & 0xff) << 8) | (h(o + 3) & 0xff)
      i += 1
    out

  /** Runs submitted tasks only when the test says so. */
  private class ManualExecutor extends Executor:
    private val queue = mutable.Queue.empty[Runnable]
    def execute(r: Runnable): Unit = queue.enqueue(r)
    def pending: Int = queue.size
    def runAll(): Unit = while queue.nonEmpty do queue.dequeue().run()

  private val roots = mutable.ListBuffer.empty[Path]
  override def afterAll(): Unit =
    roots.foreach { d =>
      if Files.exists(d) then
        Files.walk(d).sorted(Comparator.reverseOrder()).iterator.asScala.foreach(Files.deleteIfExists)
    }

  /** A temp root holding only the DAG dir, so any file written outside the DAG dir shows up in the root. */
  private class Fixture(val lookahead: Long = 1_000L):
    val root: Path = Files.createTempDirectory("ethash-dataset-provider")
    roots += root
    val dagDir: Path = root.resolve("dags")
    val executor = new ManualExecutor
    val provider = new EthashDatasetProvider(
      dagDir,
      lookahead,
      executor,
      numItemsOf = _ => numItems,
      lightCache = syntheticCache,
      segmentShift = 4
    )
    def files: Set[String] =
      if !Files.exists(dagDir) then Set.empty
      else Files.list(dagDir).iterator.asScala.map(_.getFileName.toString).toSet
    def rootEntries: Set[String] = Files.list(root).iterator.asScala.map(_.getFileName.toString).toSet
    def fileOf(block: Long, ecip1099: Long): String = EthashDagFile.fileName(EthashUtils.seed(block, ecip1099))

  private val noFork = Long.MaxValue

  "EthashDatasetProvider" should "generate the current epoch's DAG in the background and serve it when ready" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture()
    f.provider.onHead(100L, noFork)
    f.provider.lookup(100L, noFork) shouldBe None // generation is queued, not done
    f.executor.pending shouldBe 1
    f.executor.runAll()

    val ds = f.provider.lookup(100L, noFork).get
    ds.epoch shouldBe 0L
    ds.seed shouldBe EthashUtils.seed(100L, noFork)
    ds.dagSize shouldBe numItems.toLong * EthashUtils.HASH_BYTES
    f.files shouldBe Set(f.fileOf(100L, noFork))
    f.provider.lookup(30_000L, noFork) shouldBe None // the next epoch is not wanted yet
  }

  it should "give the same proof of work from the mapped DAG as the light cache does" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture()
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    val ds = f.provider.lookup(100L, noFork).get
    val cache = syntheticCache(0L, ds.seed)
    val header = kec256(Array[Byte](1, 2, 3))
    val nonce = Array[Byte](0, 0, 0, 0, 0, 0, 0, 42)
    EthashUtils.hashimoto(header, nonce, ds.dagSize, ds.dag.item) shouldBe
      EthashUtils.hashimotoLight(header, nonce, ds.dagSize, cache)
  }

  it should "hold the current and the next epoch near a boundary, and serve the previous one until the next rotation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lookahead = 1_000L)
    f.provider.onHead(100L, noFork)
    f.executor.runAll()

    // within 1,000 blocks of 30,000: the next epoch is generated beside the current one
    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()
    f.provider.lookup(29_999L, noFork).map(_.epoch) shouldBe Some(0L)
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)
    f.files shouldBe Set(f.fileOf(0L, noFork), f.fileOf(30_000L, noFork))

    // past the boundary: a job issued at 29,999 is still served, nothing is deleted
    f.provider.onHead(30_001L, noFork)
    f.executor.pending shouldBe 0
    f.provider.lookup(29_999L, noFork).map(_.epoch) shouldBe Some(0L)
    f.provider.lookup(30_001L, noFork).map(_.epoch) shouldBe Some(1L)
    f.files shouldBe Set(f.fileOf(0L, noFork), f.fileOf(30_000L, noFork))

    // the next rotation: epoch 2 is wanted, epoch 0 goes, and its file with it
    f.provider.onHead(59_200L, noFork)
    f.provider.lookup(29_999L, noFork) shouldBe None
    f.files shouldBe Set(f.fileOf(30_000L, noFork))
    f.executor.runAll()
    f.provider.lookup(59_999L, noFork).map(_.epoch) shouldBe Some(1L)
    f.provider.lookup(60_000L, noFork).map(_.epoch) shouldBe Some(2L)
    f.files shouldBe Set(f.fileOf(30_000L, noFork), f.fileOf(60_000L, noFork))
    f.provider.heldEpochs.size shouldBe 2
  }

  it should "follow the ECIP-1099 changeover: the next epoch is the one of the first block after the boundary" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val ecip1099 = 120_000L // aligned on a 60k boundary, as on ETC and Mordor
    val f = new Fixture(lookahead = 1_000L)
    f.provider.onHead(119_500L, ecip1099)
    f.executor.runAll()
    f.provider.lookup(119_999L, ecip1099).map(_.epoch) shouldBe Some(3L) // 119,999 / 30,000
    val next = f.provider.lookup(120_000L, ecip1099).get
    next.epoch shouldBe 2L // 120,000 / 60,000: the epoch number drops
    next.seed shouldBe EthashUtils.seed(120_000L, ecip1099)
    next.seed should not be EthashUtils.seed(119_999L, ecip1099)
  }

  it should "create and remove files only in its DAG dir, and leave files it did not make alone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lookahead = 1_000L)
    Files.createDirectories(f.dagDir)
    val foreign = f.dagDir.resolve("full-R23-0123456789abcdef")
    Files.write(foreign, Array[Byte](1, 2, 3))

    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()
    f.provider.onHead(59_500L, noFork)
    f.executor.runAll()
    f.provider.onHead(89_500L, noFork)
    f.executor.runAll()

    f.rootEntries shouldBe Set("dags")
    f.files shouldBe Set(foreign.getFileName.toString, f.fileOf(60_000L, noFork), f.fileOf(90_000L, noFork))
  }

  it should "delete a DAG that was released while it was being generated, once its generation ends" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lookahead = 1_000L)
    f.provider.onHead(100L, noFork) // epoch 0 queued
    f.provider.onHead(70_000L, noFork) // the head moved two epochs on before it ran: epoch 0 is no longer wanted
    f.executor.runAll()
    f.provider.lookup(100L, noFork) shouldBe None
    f.files shouldBe Set(f.fileOf(70_000L, noFork))
  }

  it should "reuse a valid DAG file it finds for the epoch instead of generating it again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture()
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    val path = f.dagDir.resolve(f.fileOf(100L, noFork))
    val stamp = Files.getLastModifiedTime(path)

    val again = new EthashDatasetProvider(
      f.dagDir,
      1_000L,
      f.executor,
      numItemsOf = _ => numItems,
      lightCache = syntheticCache,
      segmentShift = 4
    )
    again.onHead(200L, noFork)
    f.executor.runAll()
    again.lookup(200L, noFork).map(_.epoch) shouldBe Some(0L)
    Files.getLastModifiedTime(path) shouldBe stamp
  }
