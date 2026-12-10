package com.chipprbots.ethereum.consensus.pow

import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.pow.miners.EthashDagFile
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S1 (T005): the shared full-DAG provider, current and next epoch; S4 (B-784): lookup by (epoch, seed),
  * hysteresis at the lookahead threshold, and a backoff before a failed generation is retried.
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
        Using.resource(Files.walk(d))(
          _.sorted(Comparator.reverseOrder()).iterator.asScala.foreach(Files.deleteIfExists)
        )
    }

  /** A temp root holding only the DAG dir, so any file written outside the DAG dir shows up in the root. */
  private def namesIn(dir: Path): Set[String] =
    Using.resource(Files.list(dir))(_.iterator.asScala.map(_.getFileName.toString).toSet)

  private class Fixture(
      val lookahead: Long = 1_000L,
      lightCache: (Long, ByteString) => Array[Int] = syntheticCache,
      executorFor: Executor => Executor = identity,
      releaseMargin: Long = -1L,
      deleteFile: Path => Boolean = Files.deleteIfExists
  ):
    val clock = new java.util.concurrent.atomic.AtomicLong(0L)
    val root: Path = Files.createTempDirectory("ethash-dataset-provider")
    roots += root
    val dagDir: Path = root.resolve("dags")
    val executor = new ManualExecutor
    val provider = new EthashDatasetProvider(
      dagDir,
      lookahead,
      executorFor(executor),
      numItemsOf = _ => numItems,
      lightCache = lightCache,
      segmentShift = 4,
      releaseMargin = releaseMargin,
      retryBackoff = Backoff,
      nanoTime = () => clock.get,
      deleteFile = deleteFile
    )
    def files: Set[String] = if !Files.exists(dagDir) then Set.empty else namesIn(dagDir)
    def rootEntries: Set[String] = namesIn(root)
    def fileOf(block: Long, ecip1099: Long): String = EthashDagFile.fileName(EthashUtils.seed(block, ecip1099))

  private val noFork = Long.MaxValue

  private val Backoff = scala.concurrent.duration.Duration(1, "minute")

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

  /** A light cache whose first `failures` builds throw `failure`. */
  private def failingFirst(failures: Int, failure: () => Throwable): (Long, ByteString) => Array[Int] =
    val calls = new AtomicInteger(0)
    (epoch, seed) =>
      if calls.incrementAndGet() <= failures then throw failure()
      syntheticCache(epoch, seed)

  private def assertRetriedAfterFailure(f: Fixture): Unit =
    f.provider.heldEpochs shouldBe empty // the failed epoch is not left "generating"
    f.files shouldBe empty // and no temporary file is left behind
    // within the backoff, a head does not take it on again (B-784: not at every head)
    f.provider.onHead(100L, noFork)
    f.executor.pending shouldBe 0
    f.provider.lookup(100L, noFork) shouldBe None
    f.clock.addAndGet(Backoff.toNanos)
    f.provider.onHead(100L, noFork)
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(100L, noFork).map(_.epoch) shouldBe Some(0L)

  it should "take an epoch on again after its generation threw a RuntimeException" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lightCache = failingFirst(1, () => new IllegalStateException("cache build fails")))
    f.provider.onHead(100L, noFork)
    f.executor.runAll() // a non-fatal failure is logged, not thrown out of the task
    assertRetriedAfterFailure(f)
  }

  it should "take an epoch on again after its generation threw an Error" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture(lightCache = failingFirst(1, () => new AssertionError("cache build fails")))
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    assertRetriedAfterFailure(f)
  }

  it should "clean up, then rethrow, a VirtualMachineError thrown by a generation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lightCache = failingFirst(1, () => new StackOverflowError("test")))
    f.provider.onHead(100L, noFork)
    a[StackOverflowError] should be thrownBy f.executor.runAll()
    assertRetriedAfterFailure(f)
  }

  it should "not leave an epoch stuck when the executor rejects its generation" taggedAs (UnitTest, ConsensusTest) in {
    val rejections = new AtomicInteger(1)
    val f = new Fixture(executorFor =
      inner =>
        (r: Runnable) =>
          if rejections.getAndDecrement() > 0 then throw new RejectedExecutionException("executor shut down")
          inner.execute(r)
    )
    f.provider.onHead(100L, noFork) // the rejection is logged, not thrown
    f.executor.pending shouldBe 0
    assertRetriedAfterFailure(f)
  }

  it should "regenerate a truncated, bad-magic or garbage file at the target path instead of using it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val goodMagic = EthashDagFile.Magic.toArray
    val size = EthashDagFile.expectedFileSize(numItems).toInt
    val badFiles = Seq(
      "truncated" -> (goodMagic ++ Array.fill[Byte](100)(7)),
      "bad magic" -> Array.fill[Byte](size)(0),
      "garbage items" -> (goodMagic ++ Array.tabulate[Byte](size - goodMagic.length)(i => (i * 31).toByte))
    )
    badFiles.foreach { case (what, bytes) =>
      withClue(s"$what: ") {
        val f = new Fixture()
        Files.createDirectories(f.dagDir)
        val path = f.dagDir.resolve(f.fileOf(100L, noFork))
        Files.write(path, bytes)
        f.provider.onHead(100L, noFork)
        f.executor.runAll()
        val ds = f.provider.lookup(100L, noFork).get
        Files.size(path) shouldBe EthashDagFile.expectedFileSize(numItems)
        val cache = syntheticCache(0L, ds.seed)
        (0 until numItems).foreach(i => ds.dag.item(i) shouldEqual EthashUtils.calcDatasetItem(cache, i))
      }
    }
  }

  it should "queue every other epoch when queueing one throws a VirtualMachineError, then rethrow it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fatals = new AtomicInteger(1)
    val f = new Fixture(
      lookahead = 1_000L,
      executorFor = inner =>
        (r: Runnable) =>
          if fatals.getAndDecrement() > 0 then throw new StackOverflowError("queueing failed")
          inner.execute(r)
    )
    // near a boundary two epochs are launched: the first one's queueing fails fatally, the second is still queued
    a[StackOverflowError] should be thrownBy f.provider.onHead(29_100L, noFork)
    f.executor.pending shouldBe 1
  }

  it should "keep the next epoch across a reorg within the release margin (hysteresis), and keep generating it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lookahead = 1_000L)
    f.provider.onHead(29_100L, noFork)
    f.executor.pending shouldBe 2
    // a reorg back across the lookahead line while the next DAG generates: 1,500 blocks out, within 1,000 + 1,000
    f.provider.onHead(28_500L, noFork)
    f.provider.heldEpochs shouldBe Vector((0L, false), (1L, false))
    f.executor.runAll()
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)
    // flipping across the line again changes nothing and generates nothing
    f.provider.onHead(29_050L, noFork)
    f.provider.onHead(28_900L, noFork)
    f.executor.pending shouldBe 0
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, true))
  }

  it should "release the next epoch when the head steps back past the release margin, and take it on again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lookahead = 1_000L, releaseMargin = 500L)
    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, true))

    // a reorg to 28,000: 2,000 blocks out, past lookahead + margin, so the next epoch goes
    f.provider.onHead(28_000L, noFork)
    f.executor.pending shouldBe 0
    f.provider.heldEpochs shouldBe Vector((0L, true))
    f.provider.lookup(30_000L, noFork) shouldBe None
    f.files shouldBe Set(f.fileOf(0L, noFork))

    // nothing is stuck: back near the boundary, it is generated again
    f.provider.onHead(29_600L, noFork)
    f.executor.runAll()
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)
  }

  it should "launch no generation of an epoch taken on again while its file is deleted, and launch it when the delete is done" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // prism's S4 review (W2/W3): the delete runs outside the lock, here blocked until the test lets it go
    val inDelete = new java.util.concurrent.CountDownLatch(1)
    val letGo = new java.util.concurrent.CountDownLatch(1)
    val blocking = new java.util.concurrent.atomic.AtomicBoolean(true)
    val f = new Fixture(
      lookahead = 1_000L,
      releaseMargin = 500L,
      deleteFile = path =>
        if blocking.get then
          inDelete.countDown()
          letGo.await(10, java.util.concurrent.TimeUnit.SECONDS)
        Files.deleteIfExists(path)
    )
    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, true))

    // a reorg past lookahead + margin releases the next epoch; its delete blocks on another thread
    val releasing = new Thread(() => f.provider.onHead(28_000L, noFork), "release-epoch-1")
    releasing.start()
    inDelete.await(10, java.util.concurrent.TimeUnit.SECONDS) shouldBe true

    // back near the boundary mid-delete: the epoch is taken on, but its generation waits for the delete
    f.provider.onHead(29_600L, noFork)
    f.executor.pending shouldBe 0
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, false))

    // the delete ends: the epoch is launched then, not at the next head
    blocking.set(false)
    letGo.countDown()
    releasing.join(10_000L)
    releasing.isAlive shouldBe false
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)
    f.files shouldBe Set(f.fileOf(0L, noFork), f.fileOf(30_000L, noFork))
  }

  it should "let go of a path whose delete failed, a fatal error included, so the epoch is generated again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val failure = new java.util.concurrent.atomic.AtomicReference[Throwable](null)
    val f = new Fixture(
      lookahead = 1_000L,
      releaseMargin = 500L,
      deleteFile = path =>
        Option(failure.get) match
          case Some(ex) => throw ex
          case None     => Files.deleteIfExists(path)
    )
    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()

    // a failed delete (Windows refuses a mapped file) is logged, and the path is free: taken on again, it is generated
    failure.set(new java.io.IOException("file in use"))
    f.provider.onHead(28_000L, noFork)
    f.provider.onHead(29_600L, noFork)
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)

    // a fatal error goes on up, but the path is let go all the same
    failure.set(new StackOverflowError("deep"))
    a[StackOverflowError] should be thrownBy f.provider.onHead(28_000L, noFork)
    failure.set(null)
    f.provider.onHead(29_600L, noFork)
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(30_000L, noFork).map(_.epoch) shouldBe Some(1L)
  }

  it should "delete every released file after a fatal error in the first delete, leaving no path claimed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fatalOnce = new java.util.concurrent.atomic.AtomicBoolean(false)
    val f = new Fixture(
      lookahead = 1_000L,
      deleteFile = path =>
        if fatalOnce.getAndSet(false) then throw new StackOverflowError("deep")
        Files.deleteIfExists(path)
    )
    f.provider.onHead(29_500L, noFork)
    f.executor.runAll()
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, true))

    // a head far ahead releases both epochs at once; the first delete dies
    fatalOnce.set(true)
    a[StackOverflowError] should be thrownBy f.provider.onHead(100_000L, noFork)
    f.executor.runAll()

    // both paths were let go: taken on again, both epochs are generated
    f.provider.onHead(29_600L, noFork)
    f.executor.pending shouldBe 2
    f.executor.runAll()
    f.provider.heldEpochs shouldBe Vector((0L, true), (1L, true))
  }

  it should "look a DAG up by its epoch and seed, so a pre- and a post-ECIP-1099 epoch of one number differ" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fork = 60_000L // epoch 1 at 30k (30,000..59,999), then epoch 1 at 60k (60,000..119,999)
    val f = new Fixture(lookahead = 1_000L)
    f.provider.onHead(59_500L, fork)
    f.executor.runAll()
    val before = EthashUtils.seed(59_999L, fork)
    val after = EthashUtils.seed(60_000L, fork)
    EthashUtils.epoch(59_999L, fork) shouldBe 1L
    EthashUtils.epoch(60_000L, fork) shouldBe 1L
    before should not be after
    f.provider.lookup(1L, before).map(_.seed) shouldBe Some(before)
    f.provider.lookup(1L, after).map(_.seed) shouldBe Some(after)
    f.provider.lookup(2L, after) shouldBe None
  }

  it should "double the backoff at each failure in a row, and clear it after a success" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lightCache = failingFirst(2, () => new IllegalStateException("cache build fails")))
    f.provider.onHead(100L, noFork)
    f.executor.runAll() // failure 1: wait 1 min
    f.clock.addAndGet(Backoff.toNanos)
    f.provider.onHead(100L, noFork)
    f.executor.runAll() // failure 2: wait 2 min
    f.clock.addAndGet(Backoff.toNanos)
    f.provider.onHead(100L, noFork)
    f.executor.pending shouldBe 0
    f.clock.addAndGet(Backoff.toNanos)
    f.provider.onHead(100L, noFork)
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(100L, noFork).map(_.epoch) shouldBe Some(0L)
  }

  it should "drop the backoff of an epoch it releases, so the epoch taken on again later is generated at once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture(lightCache = failingFirst(1, () => new IllegalStateException("cache build fails")))
    f.provider.onHead(100L, noFork)
    f.executor.runAll() // epoch 0 fails: a minute of backoff
    f.provider.onHead(30_100L, noFork) // epoch 1; epoch 0 is released, and its backoff with it
    f.executor.runAll()
    f.provider.onHead(100L, noFork) // a reorg back into epoch 0, with no time passed
    f.executor.pending shouldBe 1
    f.executor.runAll()
    f.provider.lookup(100L, noFork).map(_.epoch) shouldBe Some(0L)
  }

  it should "leave no file behind when its generation is interrupted (a shutdownNow mid-generation), and generate the DAG next time" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // B-784 #5: shutdownNow interrupts the generating thread; the file channel closes on the interrupt
    val interrupting = new java.util.concurrent.atomic.AtomicBoolean(true)
    val f = new Fixture(executorFor =
      inner =>
        (r: Runnable) =>
          inner.execute { () =>
            if interrupting.get then Thread.currentThread.interrupt()
            try r.run()
            finally Thread.interrupted(): Unit
          }
    )
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    f.provider.lookup(100L, noFork) shouldBe None
    f.files shouldBe empty // no half-written tmp file, and nothing at the DAG's path
    interrupting.set(false)
    f.clock.addAndGet(Backoff.toNanos)
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    val ds = f.provider.lookup(100L, noFork).get
    val cache = syntheticCache(0L, ds.seed)
    (0 until numItems).foreach(i => ds.dag.item(i) shouldEqual EthashUtils.calcDatasetItem(cache, i))
  }

  it should "remove a dead process's half-written tmp file on the next start, and generate the DAG" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // B-784 #5: a crash (or a kill) mid-generation leaves `<file>.<pid>.<n>.tmp`; the DAG's own path is never written
    // until the atomic rename, so only the tmp file can be half-written
    val f = new Fixture()
    Files.createDirectories(f.dagDir)
    val name = f.fileOf(100L, noFork)
    val halfWritten = f.dagDir.resolve(s"$name.${Long.MaxValue}.3.tmp")
    Files.write(halfWritten, EthashDagFile.Magic.toArray ++ Array.fill[Byte](100)(7))
    f.provider.onHead(100L, noFork)
    f.executor.runAll()
    Files.exists(halfWritten) shouldBe false
    f.files shouldBe Set(name)
    Files.size(f.dagDir.resolve(name)) shouldBe EthashDagFile.expectedFileSize(numItems)
  }

  "EthashDagFile.generate" should "write through a temporary file of its own, leaving another live writer's alone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture()
    Files.createDirectories(f.dagDir)
    val path = f.dagDir.resolve("full-R23-0000000000000000")
    val pid = ProcessHandle.current().pid()
    // another generation of the same file in this process, in flight
    val otherWriter = f.dagDir.resolve(s"${path.getFileName}.$pid.${Long.MaxValue}.tmp")
    // a dead process's leftovers, in the old and the new name forms
    val deadOld = f.dagDir.resolve(s"${path.getFileName}.${Long.MaxValue}.tmp")
    val deadNew = f.dagDir.resolve(s"${path.getFileName}.${Long.MaxValue}.5.tmp")
    Seq(otherWriter, deadOld, deadNew).foreach(Files.write(_, Array[Byte](1)))

    EthashDagFile.generate(path, syntheticCache(0L, ByteString(new Array[Byte](32))), 2, _ => ())
    Files.exists(otherWriter) shouldBe true
    Files.size(otherWriter) shouldBe 1L // not truncated
    Files.exists(deadOld) shouldBe false
    Files.exists(deadNew) shouldBe false
    Files.size(path) shouldBe EthashDagFile.expectedFileSize(2)
  }
