package com.chipprbots.ethereum.consensus.blocks

import java.lang.ref.WeakReference

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.data.GenesisDataLoader
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGeneratorImpl
import com.chipprbots.ethereum.consensus.pow.blocks.RestrictedPoWBlockGeneratorImpl
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.*

/** B-637, B-627: the blocks a PoW generator prepares are kept as work for as long as a solution for them can be taken,
  * as core-geth's remote sealer keeps its `works` map (consensus/ethash/sealer.go): pruned when `number +
  * staleThreshold <= currentBlock.number`, the current block being the latest work made, and never by how many there
  * are. With each head built again at every recommit, the last `block-cache-size` blocks held a few heads at best, and
  * the work of a block still inside the stale window could be gone before its solution came.
  *
  * A block can also be built with the timestamp it is given (`generateBlockAt`), which is how a recommit keeps the
  * timestamp of the head (core-geth's `newWorkLoop`).
  *
  * Both generators, the plain one and the restricted one, which signs the blocks it builds.
  */
class PoWBlockGeneratorWorksSpec extends AnyFlatSpec with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(10, Seconds), interval = Span(100, Millis))

  private val keyPair: AsymmetricCipherKeyPair =
    keyPairFromPrvKey(BigInt(1, Hex.decode("f3202185c84325302d43887e90a2e23e7bc058d0450bb58ef2f7585765d7d48b")))
  private val miner = Address(0xc0ffee)

  final private class Clock extends BlockTimestampProvider:
    @volatile var now: Long = 0L
    override def getEpochSecond: Long = now

  /** A chain of its genesis block, and a generator over a clock the test sets, with the cache of `cacheBlocks` blocks
    * and the stale window of `staleWindow` blocks.
    */
  final private class Node(restricted: Boolean, cacheBlocks: Int = 2, staleWindow: Int = 7)
      extends EphemBlockchainTestSetup:
    implicit override lazy val blockchainConfig: BlockchainConfig = BlockchainConfig(
      forkBlockNumbers = ForkBlockNumbers.Empty.copy(
        homesteadBlockNumber = 1150000,
        eip155BlockNumber = 0,
        difficultyBombPauseBlockNumber = 3000000,
        difficultyBombContinueBlockNumber = 5000000,
        difficultyBombRemovalBlockNumber = 5900000
      ),
      chainId = ChainId(0x3d),
      networkId = 1,
      customGenesisFileOpt = Some("test-genesis.json"),
      customGenesisJsonOpt = None,
      monetaryPolicyConfig =
        MonetaryPolicyConfig(5000000, 0.2, 5000000000000000000L, 3000000000000000000L, 2000000000000000000L),
      maxCodeSize = None,
      accountStartNonce = UInt256.Zero,
      daoForkConfig = None,
      bootstrapNodes = Set(),
      ethCompatibleStorage = true
    )

    override lazy val miningConfig: MiningConfig =
      MiningConfigs.miningConfig.copy(blockCacheSize = cacheBlocks, staleThreshold = staleWindow)

    GenesisDataLoader.over(blockchainReader, blockchainWriter, storagesInstance.storages).loadGenesisData()

    val clock = new Clock
    lazy val generator: PoWBlockGeneratorImpl =
      if restricted then
        new RestrictedPoWBlockGeneratorImpl(
          storagesInstance.storages.evmCodeStorage,
          MockValidatorsAlwaysSucceed,
          blockchainReader,
          miningConfig,
          mining.blockPreparator,
          DifficultyCalculator,
          keyPair,
          clock
        )
      else
        new PoWBlockGeneratorImpl(
          storagesInstance.storages.evmCodeStorage,
          MockValidatorsAlwaysSucceed,
          blockchainReader,
          miningConfig,
          mining.blockPreparator,
          DifficultyCalculator,
          clock
        )

    def genesisBlock: Block = blockchainReader.getBestBlock.get

    /** A block of the number given, made like the genesis (so that its state is held): the parent of a block of the
      * next number.
      */
    def parentOfNumber(number: Int): Block =
      genesisBlock.copy(header = genesisBlock.header.copy(number = BlockNumber(number)))

    /** The block built on `parent` with the clock at `now`: a template, or a recommit that takes the clock. */
    def build(parent: Block, now: Long): PendingBlockAndState =
      clock.now = now
      generator.generateBlock(parent, Nil, miner, Nil, None)

    /** The block built on `parent` with the timestamp `at`, whatever the clock says. */
    def buildAt(parent: Block, now: Long, at: Timestamp): PendingBlockAndState =
      clock.now = now
      generator.generateBlockAt(parent, Nil, miner, Nil, None, at)

    /** The work `eth_submitWork` finds for the block `of`, by the hash `eth_getWork` gave for it. */
    def prepared(of: PendingBlockAndState): Option[PendingBlock] =
      generator.getPrepared(PoWBlockGeneratorImpl.sealHash(of.pendingBlock.block.header))

  /** `count` builds on `head`, each with the clock a second after the one before, of which only a weak reference to the
    * world is kept: in a method of its own, so that no frame of the test holds what the generator's builds returned.
    */
  private def buildAndForget(node: Node, head: Block, genesisTime: Long, count: Int): Seq[WeakReference[AnyRef]] =
    (1 to count).map(i => new WeakReference[AnyRef](node.build(head, genesisTime + 15 + i).worldState))

  for restricted <- Seq(false, true) do
    val generatorName = if restricted then "the restricted generator" else "the generator"

    s"The prepared work of $generatorName" should
      "be kept for the head's recommits, however many they are, and not only for the last block-cache-size blocks (B-637)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        val node = new Node(restricted, cacheBlocks = 2)
        val head = node.parentOfNumber(0)
        val genesisTime = node.genesisBlock.header.unixTimestamp.toLong

        // a template, and nine recommits on the same head, each with its own clock: ten blocks of the same number
        val built = (1 to 10).map(i => node.build(head, genesisTime + 15 + i))
        built.map(_.pendingBlock.block.header.number.value).distinct shouldBe Seq(BigInt(1))
        built.map(b => PoWBlockGeneratorImpl.sealHash(b.pendingBlock.block.header)).distinct should have size 10

        // every one of them is found, by its own hash, though the cache keeps two states; and finding it takes nothing
        // from the work, as core-geth's `works[sealhash]` is read and left (B-625)
        built.foreach(b => node.prepared(b) shouldBe Some(b.pendingBlock))
        built.foreach(b => node.prepared(b) shouldBe Some(b.pendingBlock))
        // the cache itself is what `block-cache-size` bounds, and still serves the newest block
        node.generator.getPendingBlock.map(_.block.header.unixTimestamp) shouldBe
          Some(built.last.pendingBlock.block.header.unixTimestamp)
        // and the state of the last block, as long as something holds it (here `built`)
        node.generator.getPendingBlockAndState shouldBe Some(built.last)
      }

    // B-661: the cache held the world of each of the last `block-cache-size` blocks, each over a layer of its own build,
    // though only the blocks were read. The worlds are held by whoever serves the block, the node's pending source.
    it should "keep the last blocks, and no world of theirs that nothing else holds (B-661)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted, cacheBlocks = 3)
      val head = node.parentOfNumber(0)
      val genesisTime = node.genesisBlock.header.unixTimestamp.toLong

      // six builds whose results nobody keeps: only a weak reference to each world is
      val worlds = buildAndForget(node, head, genesisTime, 6)
      eventually {
        System.gc()
        worlds.count(_.get != null) shouldBe 0
      }
      // the blocks are still there, the last three, and the newest is the one `getPendingBlock` names
      node.generator.getPendingBlock.map(_.block.header.unixTimestamp) shouldBe Some(Timestamp(genesisTime + 15 + 6))
      node.generator.getPendingBlockAndState shouldBe None
    }

    it should "answer the state of the last block while a holder keeps it, and the blocks whatever" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted, cacheBlocks = 2)
      val head = node.parentOfNumber(0)
      val genesisTime = node.genesisBlock.header.unixTimestamp.toLong
      node.generator.getPendingBlock shouldBe None
      node.generator.getPendingBlockAndState shouldBe None

      val kept = node.build(head, genesisTime + 15)
      node.generator.getPendingBlockAndState shouldBe Some(kept)
      node.generator.getPendingBlock shouldBe Some(kept.pendingBlock)
      // a later block is the last, and the cache keeps two: the newest block, by timestamp
      val later = node.build(head, genesisTime + 16)
      node.generator.getPendingBlockAndState shouldBe Some(later)
      node.generator.getPendingBlock shouldBe Some(later.pendingBlock)
    }

    it should "go with the window: dropped once the work being made is staleThreshold blocks above it (B-637)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted, cacheBlocks = 2, staleWindow = 7)
      val genesisTime = node.genesisBlock.header.unixTimestamp.toLong

      // block 1, then the work for blocks 2 to 7: block 1 + 7 > 7, so the work for block 1 can still be taken
      val first = node.build(node.parentOfNumber(0), genesisTime + 15)
      val later = (1 to 6).map(n => node.build(node.parentOfNumber(n), genesisTime + 15 + n))
      later.map(_.pendingBlock.block.header.number.value) shouldBe (2 to 7).map(BigInt(_))
      node.prepared(first) shouldBe Some(first.pendingBlock)
      later.foreach(b => node.prepared(b) shouldBe Some(b.pendingBlock))

      // the work for block 8: 1 + 7 <= 8, and the work for block 1 is let go; block 2 + 7 > 8 is not
      val eighth = node.build(node.parentOfNumber(7), genesisTime + 30)
      eighth.pendingBlock.block.header.number.value shouldBe BigInt(8)
      node.prepared(first) shouldBe None
      node.prepared(later.head) shouldBe Some(later.head.pendingBlock)
      node.prepared(eighth) shouldBe Some(eighth.pendingBlock)
    }

    it should "keep the work being made whatever the threshold, even none (B-637)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted, staleWindow = 0)
      val made = node.build(node.parentOfNumber(0), node.genesisBlock.header.unixTimestamp.toLong + 15)
      node.prepared(made) shouldBe Some(made.pendingBlock)
    }

    it should "find nothing for a hash it never prepared, nor for the hash of the whole header in place of the work's" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted)
      val made = node.build(node.parentOfNumber(0), node.genesisBlock.header.unixTimestamp.toLong + 15)
      node.generator.getPrepared(ByteString(Array.fill[Byte](32)(1))) shouldBe None
      // the hash of the sealed header is not the hash of the work: work is named without its seal
      node.generator.getPrepared(made.pendingBlock.block.header.hash.value) shouldBe None
    }

    s"$generatorName builds" should
      "give a block the timestamp it is asked for, and keep it as work as any other (B-627)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        val node = new Node(restricted)
        val genesisTime = node.genesisBlock.header.unixTimestamp.toLong
        val head = node.parentOfNumber(0)

        // the clock says +15, and the recommit keeps the +40 of the head it was first built on
        val at = Timestamp(genesisTime + 40)
        val again = node.buildAt(head, genesisTime + 15, at)
        again.pendingBlock.block.header.unixTimestamp shouldBe at
        node.prepared(again) shouldBe Some(again.pendingBlock)

        // the same call with the clock's timestamp is the clock's, and is another block
        val fromClock = node.build(head, genesisTime + 15)
        fromClock.pendingBlock.block.header.unixTimestamp shouldBe Timestamp(genesisTime + 15)
        PoWBlockGeneratorImpl.sealHash(fromClock.pendingBlock.block.header) should not be
          PoWBlockGeneratorImpl.sealHash(again.pendingBlock.block.header)

        // a block built again on the same timestamp with the same transactions is the same work: the same header
        val twice = node.buildAt(head, genesisTime + 99, at)
        PoWBlockGeneratorImpl.sealHash(twice.pendingBlock.block.header) shouldBe
          PoWBlockGeneratorImpl.sealHash(again.pendingBlock.block.header)
        node.prepared(twice) shouldBe Some(twice.pendingBlock)
      }

    // B-671: core-geth's prepareWork, `if parent.Time() >= timestamp { timestamp = parent.Time() + 1 }`; import refuses a
    // timestamp not past the parent's (HeaderTimestampError)
    it should "give a block one second past its parent where the clock is not past it, and the clock's second where it is (B-671)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted)
      // the test genesis has timestamp 0: a parent made like it, at a time a clock can be behind
      val parentTime = 1_700_000_000L
      val head = node.genesisBlock.copy(header = node.genesisBlock.header.copy(unixTimestamp = Timestamp(parentTime)))

      def timestampAt(now: Long): Timestamp = node.build(head, now).pendingBlock.block.header.unixTimestamp

      withClue("the clock behind the parent: ")(timestampAt(parentTime - 30) shouldBe Timestamp(parentTime + 1))
      withClue("the clock at the parent's second: ")(timestampAt(parentTime) shouldBe Timestamp(parentTime + 1))
      withClue("the clock one second past: ")(timestampAt(parentTime + 1) shouldBe Timestamp(parentTime + 1))
      withClue("the clock ahead: ")(timestampAt(parentTime + 20) shouldBe Timestamp(parentTime + 20))

      // a recommit's kept timestamp is raised the same way; one past the parent is kept as it is
      node.buildAt(head, parentTime + 50, Timestamp(parentTime)).pendingBlock.block.header.unixTimestamp shouldBe
        Timestamp(parentTime + 1)
      node.buildAt(head, parentTime, Timestamp(parentTime + 7)).pendingBlock.block.header.unixTimestamp shouldBe
        Timestamp(parentTime + 7)

      // the difficulty is the one of the timestamp the block carries, as import computes it
      val raised = node.build(head, parentTime - 30).pendingBlock.block.header
      raised.difficulty shouldBe
        DifficultyCalculator.calculateDifficulty(BigInt(1), raised.unixTimestamp, head.header)(using
          node.blockchainConfig
        )
    }

  "PoWBlockGeneratorImpl.workTimestamp" should "be max(given or clock, parent + 1) (B-671)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val parent = com.chipprbots.ethereum.Fixtures.Blocks.Genesis.header.copy(unixTimestamp = Timestamp(1000L))
    PoWBlockGeneratorImpl.workTimestamp(999L, None, parent) shouldBe Timestamp(1001L)
    PoWBlockGeneratorImpl.workTimestamp(1000L, None, parent) shouldBe Timestamp(1001L)
    PoWBlockGeneratorImpl.workTimestamp(1001L, None, parent) shouldBe Timestamp(1001L)
    PoWBlockGeneratorImpl.workTimestamp(1050L, None, parent) shouldBe Timestamp(1050L)
    PoWBlockGeneratorImpl.workTimestamp(5000L, Some(Timestamp(1000L)), parent) shouldBe Timestamp(1001L)
    PoWBlockGeneratorImpl.workTimestamp(0L, Some(Timestamp(1040L)), parent) shouldBe Timestamp(1040L)
  }
