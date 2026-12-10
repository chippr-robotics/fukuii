package com.chipprbots.ethereum.stratum.share

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Instant

import org.apache.pekko.util.ByteString

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashDatasetProvider
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.stratum.job.Job
import com.chipprbots.ethereum.stratum.job.JobId
import com.chipprbots.ethereum.stratum.job.JobManager
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S4 (T050's measurement): verified shares per second per verification thread, through the [[ShareValidator]]
  * (lookup, duplicate mark, queue, hashimoto, judgement), on a real Mordor epoch (42, the first ECIP-1099 epoch, T006's
  * golden header 2,520,000). Wall-clock, so tagged `BenchmarkTest`: excluded from testEssential and testStandard, and
  * it asserts nothing but progress. Run it alone:
  *
  * {{{
  * ./scripts/fukuii-test only "*ShareVerificationBenchmarkSpec*"
  * }}}
  *
  * Environment:
  *   - `STRATUM_BENCH_SHARES` (default 2000): shares per measurement;
  *   - `STRATUM_BENCH_THREADS` (default min(4, cores)): the threads of the pool measurement;
  *   - `STRATUM_BENCH_DAG_DIR` (unset: full-DAG mode skipped): a directory for the epoch's full DAG (about 1.4 GiB;
  *     generated there once, minutes of one core, then reused), to measure full-DAG mode as well.
  */
class ShareVerificationBenchmarkSpec extends AnyFlatSpec with Matchers:

  private given ExecutionContext = ExecutionContext.global

  private val Ecip1099 = 2_520_000L
  private val shares = sys.env.get("STRATUM_BENCH_SHARES").flatMap(_.toIntOption).getOrElse(2000)
  private val poolThreads =
    sys.env.get("STRATUM_BENCH_THREADS").flatMap(_.toIntOption).getOrElse(Runtime.getRuntime.availableProcessors.min(4))

  private lazy val job: Job =
    val header = PowHeaderFixtures.acrossEcip1099.find(_.number.value == BigInt(Ecip1099)).get
    val unsealed =
      header.copy(nonce = ByteString(new Array[Byte](8)), mixHash = BlockHash(ByteString(new Array[Byte](32))))
    Job.of(
      JobId(1L, 1L),
      header.parentHash,
      PendingBlock(Block(unsealed, BlockBody.empty), Nil),
      Ecip1099,
      Instant.EPOCH,
      clean = true
    )

  private def nonce(n: Long): ByteString = ByteString(ByteBuffer.allocate(8).putLong(n).array())

  /** Shares per second through a validator of `threads` threads, `pow`; every share a fresh nonce. */
  private def measure(label: String, pow: ShareValidator.Pow, threads: Int, base: Long): Double =
    val pool = ShareValidator.verificationPool(threads, shares + 1)
    val validator = new ShareValidator(
      _ => Future.successful(JobManager.Found(job)),
      pow,
      _ => Right(()),
      _ => (),
      _ => false,
      () => job.height,
      staleThreshold = 7,
      pool,
      maxSharesPerJob = Int.MaxValue,
      recorder = new ShareRecorder:
        def share(outcome: com.chipprbots.ethereum.stratum.SubmitOutcome, dialect: String, credited: BigInt): Unit =
          ()
        def verified(mode: VerificationMode, nanos: Long): Unit = ()
    )
    // warm the JIT and the cache
    Await.result(
      Future.sequence((0 until 200).map(i => validator.submit(job, nonce(base - 1000 + i), job.sealHash, 1000))),
      5.minutes
    )
    val started = System.nanoTime()
    val outcomes =
      Await.result(
        Future.sequence((0 until shares).map(i => validator.submit(job, nonce(base + i), job.sealHash, 1000))),
        1.hour
      )
    val seconds = (System.nanoTime() - started) / 1e9
    pool.shutdown()
    outcomes should have size shares
    val rate = shares / seconds
    info(
      f"$label: $threads thread(s), $shares shares in $seconds%.2f s: $rate%.0f shares/s, ${rate / threads}%.0f per thread"
    )
    rate / threads

  "Light-mode verification" should "report verified shares/s per thread (Mordor epoch 42)" taggedAs BenchmarkTest in {
    val light = ShareValidator.lightPow(Ecip1099, new EthashCacheProvider())
    light(job, nonce(0)) // build the epoch's light cache outside the measurement
    measure("light", light, 1, 1_000_000L) should be > 0.0
    measure("light", light, poolThreads, 2_000_000L) should be > 0.0
  }

  "Full-DAG verification" should "report verified shares/s per thread where STRATUM_BENCH_DAG_DIR is set" taggedAs BenchmarkTest in {
    sys.env.get("STRATUM_BENCH_DAG_DIR") match
      case None => cancel("STRATUM_BENCH_DAG_DIR is not set: full-DAG mode not measured")
      case Some(dir) =>
        val dagDir = Paths.get(dir)
        Files.createDirectories(dagDir)
        // generated (or reused) on this thread: onHead returns once the DAG is ready
        val datasets = new EthashDatasetProvider(dagDir, 0L, (task: Runnable) => task.run())
        datasets.onHead(job.height.toLong, Ecip1099)
        val (epoch, seed) = ShareValidator.epochOf(job, Ecip1099)
        datasets.lookup(epoch, seed) should not be empty
        val full = ShareValidator.fullPow(Ecip1099, datasets.lookup, (_, _) => fail("full-DAG mode fell back to light"))
        measure("full-dag", full, 1, 3_000_000L) should be > 0.0
        measure("full-dag", full, poolThreads, 4_000_000L) should be > 0.0
  }
