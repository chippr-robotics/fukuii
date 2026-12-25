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

    /** The head: the genesis, until [[parentOfNumber]] is asked for more. */
    def genesisBlock: Block = blockchainReader.getBestBlock.get

    /** A block of the number given, made like the genesis: the parent of a block of the next number. It becomes the
      * head, on the block of the number before it, so that its state is held.
      */
    def parentOfNumber(number: Int, at: Timestamp = genesisBlock.header.unixTimestamp): Block =
      val head = genesisBlock
      if head.number.value == number then head
      else
        head.number.value shouldBe BigInt(number - 1)
        val next =
          head.copy(header = head.header.copy(number = BlockNumber(number), parentHash = head.hash, unixTimestamp = at))
        commitExecuted(next, ChainWeight.zero)
        next

    /** The block built on `parent` with the clock at `now`: a template, or a recommit that takes the clock. */
    def build(parent: Block, now: Long): PendingBlockAndState =
      clock.now = now
      generator.generateBlock(parent, Nil, miner, Nil, None)

    /** The block built on `parent` with the clock at `now`, paying `beneficiary`. */
    def buildPaying(parent: Block, now: Long, beneficiary: Address): PendingBlockAndState =
      clock.now = now
      generator.generateBlock(parent, Nil, beneficiary, Nil, None)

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

    // B-678: the pending block of a node with no etherbase pays the zero address, and its work is never given out nor
    // taken
    it should "keep no work and no cached block for a block that pays the zero address, and keep every other as before (B-678)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val node = new Node(restricted, cacheBlocks = 2)
      val head = node.parentOfNumber(0)
      val genesisTime = node.genesisBlock.header.unixTimestamp.toLong

      val paid = node.build(head, genesisTime + 15)
      // built as ever, and returned, and no work for it
      val unpaid = node.buildPaying(head, genesisTime + 16, Address(0))
      unpaid.pendingBlock.block.header.beneficiary shouldBe PoWBlockGeneratorImpl.ZeroCoinbase
      node.prepared(unpaid) shouldBe None
      // the work for the block that pays is where it was, and the block cache is not one block the less for the
      // refresh: the newest block it names is the paid one, though the block that pays no one is a second newer
      node.prepared(paid) shouldBe Some(paid.pendingBlock)
      node.generator.getPendingBlock shouldBe Some(paid.pendingBlock)
      node.generator.getPendingBlockAndState shouldBe Some(paid)

      // however many refreshes there are, none of them displaces the blocks of a miner
      (1 to 5).foreach(i => node.buildPaying(head, genesisTime + 20 + i, Address(0)))
      node.prepared(paid) shouldBe Some(paid.pendingBlock)
      node.generator.getPendingBlock shouldBe Some(paid.pendingBlock)

      // an address that is not the zero address is work, as is the miner's again once an etherbase is set
      val other = node.buildPaying(head, genesisTime + 30, Address(1))
      node.prepared(other) shouldBe Some(other.pendingBlock)
      val again = node.build(head, genesisTime + 31)
      node.prepared(again) shouldBe Some(again.pendingBlock)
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
      val head = node.parentOfNumber(1, Timestamp(parentTime))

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
        DifficultyCalculator.calculateDifficulty(BigInt(2), raised.unixTimestamp, head.header)(using
          node.blockchainConfig
        )
    }

  /** The work number `tag` for the block `number`: told from the others by its extra data, so by its hash. */
  private def work(number: Int, tag: Int): PoWBlockGeneratorImpl.Work =
    val header = com.chipprbots.ethereum.Fixtures.Blocks.Genesis.header
      .copy(number = BlockNumber(number), extraData = ByteString(s"work $tag"))
    PoWBlockGeneratorImpl.Work(
      PoWBlockGeneratorImpl.sealHash(header),
      BigInt(number),
      PendingBlock(Block(header, BlockBody.empty), Nil)
    )

  /** The works of the numbers `numbers`, `each` of them for each, newest first as the generator keeps them. */
  private def worksOf(numbers: Seq[Int], each: Int): List[PoWBlockGeneratorImpl.Work] =
    numbers.sorted.reverse.flatMap(n => (1 to each).reverse.map(i => work(n, i))).toList

  // B-679: core-geth prunes its works by block number alone; a count bound for all of them reached the works of the
  // older numbers of the stale window on a slow chain, where there are many builds for each number
  "The works of a window" should "all be kept, however many builds each number has, so long as it is not beyond the bound for a number (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // seven numbers of the window, 80 works each: 560, more than the 512 that were the count bound for all of them
    val works = worksOf(100 to 106, each = 80)
    works should have size 560
    PoWBlockGeneratorImpl.pruned(works, BigInt(106), staleThreshold = 7) shouldBe works

    // and the most the bounds allow with no backstop: the head at the bound for a number, and each number below it at
    // what a chain that keeps a block a minute makes of one, 1927 works in all
    val most = worksOf(Seq(106), each = PoWBlockGeneratorImpl.MaxWorksPerNumber) ++
      worksOf(100 to 105, each = PoWBlockGeneratorImpl.WorksPerOlderNumber)
    most.size should be <= PoWBlockGeneratorImpl.maxWorks(7)
    val kept = PoWBlockGeneratorImpl.prune(most, BigInt(106), staleThreshold = 7)
    kept.works shouldBe most
    kept.backstopped shouldBe false
  }

  it should "bound the works of one number, keep its newest, and take none of another number's (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val max = PoWBlockGeneratorImpl.MaxWorksPerNumber
    // a head that has stood far longer than a block takes, built for over and over, and the number below it
    val stood = worksOf(Seq(106), each = max + 50)
    val before = worksOf(Seq(105), each = 3)
    val kept = PoWBlockGeneratorImpl.pruned(stood ++ before, BigInt(106), staleThreshold = 7)

    kept.filter(_.number == BigInt(106)) shouldBe stood.take(max)
    kept.filter(_.number == BigInt(105)) shouldBe before
    // the oldest of the head's are the ones let go
    kept.filter(_.number == BigInt(106)).map(_.block.block.header.extraData).last shouldBe ByteString("work 51")
  }

  it should "still go with the window, by number alone (B-637, B-679)" taggedAs (UnitTest, ConsensusTest) in {
    val works = worksOf(98 to 106, each = 2)
    // block 106 being made, with a threshold of 7: the work for 99 is let go (99 + 7 = 106), and for 100 it is not
    val kept = PoWBlockGeneratorImpl.pruned(works, BigInt(106), staleThreshold = 7)
    kept.map(_.number.toInt).distinct.sorted shouldBe (100 to 106).toList
    kept should have size 14
    // and the work of the number being made is kept whatever the threshold
    PoWBlockGeneratorImpl.pruned(works, BigInt(106), staleThreshold = 0).map(_.number).distinct shouldBe
      List(BigInt(106))
  }

  it should "have a bound for a number that covers ten minutes of builds at the shortest gap, and more than the old count bound (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val covered = PoWBlockGeneratorImpl.ShortestBuildGap * PoWBlockGeneratorImpl.MaxWorksPerNumber.toLong
    covered.toMillis should be >= PoWBlockGeneratorImpl.SlowestBlockInterval.toMillis
    // 512 was the bound for the whole window, and the bound for one number is above it
    PoWBlockGeneratorImpl.MaxWorksPerNumber should be > 512
  }

  // B-679, forge's review: with no count bound on the whole, a window of heads that each stood for the bound of a number
  // held 7 * 1201 works. The backstop is what a window of a chain that keeps its minute makes of it
  it should "have a bound in all that is the head's number at its bound and each other number of the window at a minute's builds (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val older = PoWBlockGeneratorImpl.WorksPerOlderNumber
    val covered = PoWBlockGeneratorImpl.ShortestBuildGap * older.toLong
    covered.toMillis should be >= PoWBlockGeneratorImpl.RealisticBlockInterval.toMillis
    PoWBlockGeneratorImpl.maxWorks(7) shouldBe PoWBlockGeneratorImpl.MaxWorksPerNumber + 7 * older
    PoWBlockGeneratorImpl.maxWorks(7) shouldBe 2048
    // never below what the head's number may hold, whatever the threshold
    PoWBlockGeneratorImpl.maxWorks(0) shouldBe PoWBlockGeneratorImpl.MaxWorksPerNumber
    PoWBlockGeneratorImpl.maxWorks(-3) shouldBe PoWBlockGeneratorImpl.MaxWorksPerNumber
    PoWBlockGeneratorImpl.maxWorks(100) shouldBe PoWBlockGeneratorImpl.MaxWorksPerNumber + 100 * older
  }

  it should "take the excess of the oldest numbers first, down to a minute's builds each, and the head's number none (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val max = PoWBlockGeneratorImpl.MaxWorksPerNumber
    val older = PoWBlockGeneratorImpl.WorksPerOlderNumber
    val cap = PoWBlockGeneratorImpl.maxWorks(7)
    // every number of the window stalled for the bound of a number: 8407 works, and the head's own is 1201 of them
    val head = worksOf(Seq(106), each = max)
    val below = worksOf(100 to 105, each = max)
    val pruning = PoWBlockGeneratorImpl.prune(head ++ below, BigInt(106), staleThreshold = 7)

    pruning.backstopped shouldBe true
    pruning.works should have size cap
    // the head's number is as it was
    pruning.works.filter(_.number == BigInt(106)) shouldBe head
    // the oldest numbers are cut to what a minute's builds make, and the excess came out of them first: 6359 of it,
    // which the five oldest numbers (1080 over the floor each) and 959 of the sixth hold
    (100 to 104).foreach { n =>
      pruning.works.count(_.number == BigInt(n)) shouldBe older
    }
    pruning.works.count(_.number == BigInt(105)) shouldBe max - 959
    // and it was the oldest works of each that went, so that the newest are the ones that stay
    pruning.works.filter(_.number == BigInt(100)) shouldBe below.filter(_.number == BigInt(100)).take(older)
    pruning.works.filter(_.number == BigInt(105)) shouldBe below.filter(_.number == BigInt(105)).take(max - 959)
    // the order is the one it had
    pruning.works shouldBe (head ++ below).filter(pruning.works.toSet)
  }

  it should "take a number to none only where cutting every other to its floor is not enough, and never the head's (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val max = PoWBlockGeneratorImpl.MaxWorksPerNumber
    // a threshold of 0 holds the head's number alone, and the numbers above it that a reorg left stay (they are no older
    // than the head): the head's 1201 are all the bound allows
    val head = worksOf(Seq(106), each = max)
    val above = worksOf(Seq(107, 108), each = 5)
    val pruning = PoWBlockGeneratorImpl.prune(head ++ above, BigInt(106), staleThreshold = 0)

    pruning.backstopped shouldBe true
    pruning.works shouldBe head
  }

  it should "not apply the backstop to a window that is within its bound, whatever the numbers hold (B-679)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val max = PoWBlockGeneratorImpl.MaxWorksPerNumber
    // the head's number over its own bound is cut by it, which is not the backstop
    val pruning = PoWBlockGeneratorImpl.prune(worksOf(Seq(106), each = max + 10), BigInt(106), staleThreshold = 7)
    pruning.works should have size max
    pruning.backstopped shouldBe false
    // and nothing at all is cut from a window that holds less
    val few = worksOf(100 to 106, each = 3)
    PoWBlockGeneratorImpl.prune(few, BigInt(106), staleThreshold = 7) shouldBe
      PoWBlockGeneratorImpl.Pruned(few, backstopped = false)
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
