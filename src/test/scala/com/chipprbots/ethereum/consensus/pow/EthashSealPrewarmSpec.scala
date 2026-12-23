package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.pow.validators.EthashBlockHeaderValidator
import com.chipprbots.ethereum.consensus.pow.validators.PoWBlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError.HeaderPoWError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.ForkBlockNumbers

/** B-1049: seals checked ahead of the import on other threads give the import thread the result it would have computed
  * itself, each seal computed once, and the prewarm never builds or evicts a light cache.
  */
class EthashSealPrewarmSpec extends AnyFlatSpec with Matchers:

  // Two consecutive ETC headers, 19 and 20, with real Ethash seals (as ConsensusAdapterForkHeaderHoleSpec)
  private val header19: BlockHeader = BlockHeader(
    parentHash = BlockHash(ByteString(Hex.decode("677a5fb51d52321b03552e3c667f602cc489d15fc1d7824445aee6d94a9db2e7"))),
    ommersHash = BlockHash(ByteString(Hex.decode("1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347"))),
    beneficiary = ByteString(Hex.decode("95f484419881c6e9b6de7fb3f8ad03763bd49a89")),
    stateRoot = TrieRoot(ByteString(Hex.decode("cddeeb071e2f69ad765406fb7c96c0cd42ddfc6ec54535822b564906f9e38e44"))),
    transactionsRoot =
      TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
    receiptsRoot = TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
    logsBloom = BloomFilter(ByteString(Hex.decode("00" * 256))),
    difficulty = Difficulty(BigInt("989289")),
    number = BlockNumber(19),
    gasLimit = GasAmount(131749155),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(1486752440),
    extraData = ByteString(Hex.decode("d783010507846765746887676f312e372e33856c696e7578")),
    mixHash = BlockHash(ByteString(Hex.decode("7f9ac1ddeafff0f926ed9887b8cf7d50c3f919d902e618b957022c46c8b404a6"))),
    nonce = ByteString(Hex.decode("3fc7bc671f7cee70"))
  )

  private val header20: BlockHeader = BlockHeader(
    parentHash = BlockHash(ByteString(Hex.decode("d882d5c210bab4cb7ef0b9f3dc2130cb680959afcd9a8f9bf83ee6f13e2f9da3"))),
    ommersHash = BlockHash(ByteString(Hex.decode("1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347"))),
    beneficiary = ByteString(Hex.decode("95f484419881c6e9b6de7fb3f8ad03763bd49a89")),
    stateRoot = TrieRoot(ByteString(Hex.decode("634a2b20c9e02afdda7157afe384306c5acc4fb9c09b45dc0203c0fbb2fed0e6"))),
    transactionsRoot =
      TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
    receiptsRoot = TrieRoot(ByteString(Hex.decode("56e81f171bcc55a6ff8345e692c0f86e5b48e01b996cadc001622fb5e363b421"))),
    logsBloom = BloomFilter(ByteString(Hex.decode("00" * 256))),
    difficulty = Difficulty(BigInt("989772")),
    number = BlockNumber(20),
    gasLimit = GasAmount(131620495),
    gasUsed = GasAmount.Zero,
    unixTimestamp = Timestamp(1486752441),
    extraData = ByteString(Hex.decode("d783010507846765746887676f312e372e33856c696e7578")),
    mixHash = BlockHash(ByteString(Hex.decode("6bc729364c9b682cfa923ba9480367ebdfa2a9bca2a652fe975e8d5958f696dd"))),
    nonce = ByteString(Hex.decode("797a8f3a494f937b"))
  )

  // Block 20 with another nonce: its seal fails
  private val badSeal20: BlockHeader = header20.copy(nonce = ByteString(Hex.decode("0b80f001ae0c017f")))

  private given BlockchainConfig = Config.blockchains.blockchainConfig.copy(
    forkBlockNumbers = ForkBlockNumbers.Empty.copy(frontierBlockNumber = 0, ecip1099BlockNumber = 11_700_000L)
  )
  private val ecip1099: Long = 11_700_000L

  /** Runs each task on the calling thread, at once. */
  private val direct: Executor = (r: Runnable) => r.run()

  /** Holds the tasks until [[runAll]]. */
  private class HeldExecutor extends Executor:
    val tasks: mutable.Queue[Runnable] = mutable.Queue.empty
    override def execute(r: Runnable): Unit = tasks.enqueue(r)
    def runAll(): Unit = while tasks.nonEmpty do tasks.dequeue().run()

  /** A seal check that counts its calls and answers by the header's number: odd numbers fail. */
  private class CountingCheck:
    val calls = new AtomicInteger(0)
    val check: (BlockHeader, EthashLightCache) => Either[BlockHeaderError, BlockHeaderValid] = (h, _) =>
      calls.incrementAndGet()
      if h.number.value.testBit(0) then Left(HeaderPoWError) else Right(BlockHeaderValid)

  /** A tiny light cache per epoch, counted: these tests check the prewarm's bookkeeping, not Ethash. */
  private class CountingBuilder:
    val calls = new AtomicInteger(0)
    val build: (Long, ByteString) => Array[Int] = (epoch, _) =>
      calls.incrementAndGet()
      Array(epoch.toInt)

  private def at(n: Long): BlockHeader = header20.copy(number = BlockNumber(n))

  "EthashSealPrewarm" should "give inline results, bad seal mid-batch included" taggedAs (UnitTest, ConsensusTest) in {
    val caches = new EthashCacheProvider()
    val cache = caches.forBlock(19L, ecip1099) // the import thread built epoch 0 on an earlier block
    val prewarm = new EthashSealPrewarm(caches, direct)
    val batch = List(header19, badSeal20, header20)

    prewarm.prewarm(batch) shouldBe 3
    val taken = batch.map(h => prewarm.take(h))
    val inlineResults = batch.map(h => Some(EthashSeal.check(h, cache)))
    taken shouldBe inlineResults
    taken shouldBe List(Some(Right(BlockHeaderValid)), Some(Left(HeaderPoWError)), Some(Right(BlockHeaderValid)))
    prewarm.held shouldBe 0
    // taken once: a second take finds no cell, and the caller checks inline
    prewarm.take(header19) shouldBe None
  }

  it should "leave the validator's results unchanged by the prewarm" taggedAs (UnitTest, ConsensusTest) in {
    val batch = List(header19, badSeal20, header20)
    val withoutPrewarm = batch.map(h => EthashBlockHeaderValidator.validateHeader(h))
    EthashSealPrewarm.shared.prewarm(batch) // epoch 0 is held now: the calls above built it
    val withPrewarm = batch.map(h => EthashBlockHeaderValidator.validateHeader(h))
    withPrewarm shouldBe withoutPrewarm
    withPrewarm shouldBe List(Right(BlockHeaderValid), Left(HeaderPoWError), Right(BlockHeaderValid))
  }

  it should "keep the header rules ahead of the seal" taggedAs (UnitTest, ConsensusTest) in {
    // a bad seal and an over-long extra data: the extra data is a parent rule, checked before the seal
    val both = badSeal20.copy(extraData = ByteString(new Array[Byte](33)))
    val without = PoWBlockHeaderValidator.validate(both, header19)
    EthashBlockHeaderValidator.validateHeader(header19) shouldBe Right(BlockHeaderValid) // epoch 0 held: prewarmed
    EthashSealPrewarm.shared.prewarm(List(both))
    PoWBlockHeaderValidator.validate(both, header19) shouldBe without
    without.isLeft shouldBe true
    without should not be Left(HeaderPoWError)
  }

  it should "compute an unstarted cell on the import thread, once" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    caches.forBlock(100L, ecip1099)
    val counting = new CountingCheck
    val held = new HeldExecutor
    val prewarm = new EthashSealPrewarm(caches, held, check = counting.check)

    prewarm.prewarm(List(at(100), at(101))) shouldBe 2
    counting.calls.get shouldBe 0
    prewarm.take(at(101)) shouldBe Some(Left(HeaderPoWError)) // no worker yet: computed here
    counting.calls.get shouldBe 1
    held.runAll() // block 101's worker finds its cell taken and skips it; block 100's computes
    counting.calls.get shouldBe 2
    prewarm.take(at(100)) shouldBe Some(Right(BlockHeaderValid)) // already computed: not again
    counting.calls.get shouldBe 2
  }

  it should "make the import thread join a seal in flight" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    caches.forBlock(100L, ecip1099)
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val calls = new AtomicInteger(0)
    val blocking: (BlockHeader, EthashLightCache) => Either[BlockHeaderError, BlockHeaderValid] = (_, _) =>
      calls.incrementAndGet()
      entered.countDown()
      val _ = release.await(30, TimeUnit.SECONDS)
      Right(BlockHeaderValid)
    val worker = Executors.newSingleThreadExecutor()
    val importer = Executors.newSingleThreadExecutor()
    try
      val prewarm = new EthashSealPrewarm(caches, worker, check = blocking)
      prewarm.prewarm(List(at(100))) shouldBe 1
      entered.await(30, TimeUnit.SECONDS) shouldBe true // the worker is inside the check
      val taken = Future(prewarm.take(at(100)))(using ExecutionContext.fromExecutor(importer))
      release.countDown()
      Await.result(taken, 30.seconds) shouldBe Some(Right(BlockHeaderValid))
      calls.get shouldBe 1 // the import thread joined the worker's computation
    finally
      worker.shutdownNow()
      importer.shutdownNow()
  }

  it should "not keep a check that threw on a worker" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    caches.forBlock(100L, ecip1099)
    val calls = new AtomicInteger(0)
    val failsOnce: (BlockHeader, EthashLightCache) => Either[BlockHeaderError, BlockHeaderValid] = (_, _) =>
      if calls.incrementAndGet() == 1 then throw new OutOfMemoryErrorLike
      Right(BlockHeaderValid)
    val prewarm = new EthashSealPrewarm(caches, direct, check = failsOnce)
    prewarm.prewarm(List(at(100))) shouldBe 1 // the worker's check threw, and was dropped
    prewarm.take(at(100)) shouldBe Some(Right(BlockHeaderValid))
    calls.get shouldBe 2
  }

  it should "never build a cache nor change the epochs held" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    val counting = new CountingCheck
    val prewarm = new EthashSealPrewarm(caches, direct, check = counting.check)

    // nothing held (a chain whose seals no one checked yet, or no proof of work at all): nothing prewarmed
    prewarm.prewarm(List(at(100), at(30_100))) shouldBe 0
    b.calls.get shouldBe 0
    caches.heldEpochs shouldBe Nil

    caches.forBlock(29_990L, ecip1099) // epoch 0, built by the import thread
    b.calls.get shouldBe 1
    val heldBefore = caches.heldEpochs
    // A batch across the boundary into epoch 1, and a header claiming a far epoch: only epoch 0's are prewarmed
    prewarm.prewarm(List(at(29_998), at(29_999), at(30_000), at(30_001), at(900_000_000L))) shouldBe 2
    b.calls.get shouldBe 1
    caches.heldEpochs shouldBe heldBefore
    prewarm.take(at(30_000)) shouldBe None // checked inline, which builds epoch 1 as it always did
  }

  it should "tell an ECIP-1099 epoch from its pre-fork namesake" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    val counting = new CountingCheck
    val prewarm = new EthashSealPrewarm(caches, direct, check = counting.check)
    // after ECIP-1099 (60,000-block epochs), block 11,760,000 is epoch 196; before it, block 5,880,000 was epoch 196
    caches.forBlock(11_760_002L, ecip1099)
    EthashUtils.epoch(11_760_002L, ecip1099) shouldBe EthashUtils.epoch(5_880_002L, ecip1099)
    prewarm.prewarm(List(at(5_880_002L))) shouldBe 0 // its seed differs: not the cache held
    prewarm.prewarm(List(at(11_760_002L))) shouldBe 1
    b.calls.get shouldBe 1
  }

  it should "skip difficulty 0 and drop the oldest past capacity" taggedAs (UnitTest, ConsensusTest) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    caches.forBlock(100L, ecip1099)
    val held = new HeldExecutor
    val counting = new CountingCheck
    val prewarm = new EthashSealPrewarm(caches, held, capacity = 2, check = counting.check)

    prewarm.prewarm(List(at(100).copy(difficulty = Difficulty.Zero))) shouldBe 0
    prewarm.prewarm(List(at(100), at(102), at(104))) shouldBe 3
    prewarm.held shouldBe 2
    prewarm.take(at(100)) shouldBe None // dropped: checked inline
    prewarm.prewarm(List(at(102))) shouldBe 0 // already held
    held.runAll()
    counting.calls.get shouldBe 2 // the dropped cell's worker computed nothing
  }

  // B-1092: the offline import releases the cells of the blocks it read ahead and did not import
  it should "release cells, so that a worker computes nothing for them and the header is checked inline" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val b = new CountingBuilder
    val caches = new EthashCacheProvider(build = b.build)
    caches.forBlock(100L, ecip1099)
    val held = new HeldExecutor
    val counting = new CountingCheck
    val prewarm = new EthashSealPrewarm(caches, held, check = counting.check)

    prewarm.prewarm(List(at(100), at(102), at(104))) shouldBe 3
    prewarm.release(List(at(102), at(104), at(106))) // 106 has no cell: nothing to drop
    prewarm.held shouldBe 1
    held.runAll()
    counting.calls.get shouldBe 1 // only block 100's cell was computed
    prewarm.take(at(102)) shouldBe None // released: checked inline
    prewarm.take(at(100)).isDefined shouldBe true
    prewarm.release(Nil)
    prewarm.held shouldBe 0
  }

  /** A failure of the check that is no verdict on the seal. */
  final private class OutOfMemoryErrorLike extends RuntimeException("check failed")
