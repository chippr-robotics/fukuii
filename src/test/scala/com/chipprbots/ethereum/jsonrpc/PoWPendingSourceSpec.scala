package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Mocks.MockValidatorsAlwaysSucceed
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.ommers.OmmersPool.GetOmmers
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.FenceSignal

/** B-652, B-649, B-648, B-638: the pending block of a PoW node ([[PoWPendingSource]]) works as core-geth's miner worker
  * does: a template is built when the node starts and on each new head, with no reader asking; the last one is kept and
  * served while the next is built; nothing is built while the node is syncing; the notify URLs are told of each new
  * template, once; and the block's coinbase is the etherbase, or the zero address where there is none.
  */
class PoWPendingSourceSpec
    extends ScalaTestWithActorTestKit
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with org.scalamock.scalatest.MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(25, Millis))

  /** A chain of one block, the pools as probes that answer when the test says, a topic the importer would publish on,
    * and a source built on them.
    */
  class TestSetup(implicit system: ActorSystem) extends EphemBlockchainTestSetup:
    val blockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mining: TestMining =
      buildTestMining().withValidators(MockValidatorsAlwaysSucceed).withBlockGenerator(blockGenerator)
    override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig
    override lazy val coinbaseProvider: CoinbaseProvider = new CoinbaseProvider(miningConfig.coinbase)

    val pendingTransactions: TestProbe[PendingTransactionsManager.Command] =
      testKit.createTestProbe[PendingTransactionsManager.Command]()
    val ommers: TestProbe[OmmersPool.Command] = testKit.createTestProbe[OmmersPool.Command]()
    val topic: ActorRef[Topic.Command[NewBlockImported]] =
      testKit.spawn(Topic[NewBlockImported](s"pow-pending-source-heads-${java.util.UUID.randomUUID()}"))

    // whether the node is syncing, as the sync controller would say it: a test sets it
    @volatile var nodeSyncing: Boolean = false
    val syncingProbe: SyncingProbe = new SyncingProbe(
      IO(
        if nodeSyncing then SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(1, 100), None)
        else SyncProtocol.Status.NotSyncing
      ),
      cacheFor = 0.seconds
    )

    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(1)
    val genesis: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.save(genesis, Nil, weight, true)

    /** The block after `parent`, a block on it. */
    def child(parent: Block): Block =
      parent.copy(header = parent.header.copy(number = parent.header.number + 1, parentHash = parent.header.hash))

    val first: Block = child(genesis)
    val second: Block = child(first)

    val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      StateStorage.getReadOnlyStorage(EphemDataSource()),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    /** The block the generator makes on `parent`, told from the others by `tag`. */
    def madeOn(parent: Block, tag: String): PendingBlockAndState =
      val header = parent.header.copy(
        number = parent.header.number + 1,
        parentHash = parent.header.hash,
        extraData = ByteString(tag)
      )
      PendingBlockAndState(PendingBlock(Block(header, BlockBody.empty), Nil), world)

    /** The generator is to make `made`, for `beneficiary`: once, and after the builds expected before it. */
    def expectBuild(beneficiary: Address, made: PendingBlockAndState): Unit =
      (blockGenerator
        .generateBlock(
          _: Block,
          _: Seq[SignedTransaction],
          _: Address,
          _: Seq[BlockHeader],
          _: Option[InMemoryWorldStateProxy]
        )(using _: BlockchainConfig))
        .expects(*, *, beneficiary, *, *, *)
        .returning(made)

    /** The pools answer the build that asked them. */
    def answerPools(): Unit =
      pendingTransactions
        .expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq]
        .replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
      ommers.expectMessageType[OmmersPool.GetOmmers].replyTo ! OmmersPool.Ommers(Nil)

    /** The head moves to `block`, and the importer says so. */
    def importHead(block: Block): Unit =
      blockchainWriter.save(block, Nil, weight, true)
      topic ! Topic.Publish(NewBlockImported(block))

    /** The source is subscribed to the topic: what is published from here on reaches it. */
    def awaitWatching(): Unit =
      val stats = testKit.createTestProbe[Topic.TopicStats]()
      eventually {
        topic ! Topic.GetTopicStats[NewBlockImported](stats.ref)
        stats.expectMessageType[Topic.TopicStats].localSubscriberCount shouldBe 1
      }

    // the node's fence (spec 023 S5b-2): a test raises it
    val fence: FenceSignal = new FenceSignal

    def newSource(withTopic: Boolean = true, snapshotWait: FiniteDuration = 5.seconds): PoWPendingSource =
      mining.ifEthash[PoWPendingSource](ethash =>
        new PoWPendingSource(
          blockchainReader,
          ethash,
          ommers.ref,
          pendingTransactions.ref,
          20.seconds,
          coinbaseProvider,
          system,
          blockchainConfig,
          runtime,
          blockTopic = if withTopic then Some(topic) else None,
          syncing = syncingProbe,
          snapshotWait = snapshotWait,
          fence = fence
        )
      )(throw new IllegalStateException("the test mining is not Ethash"))

    /** Which build made the pending block of `source` now: its extra data. */
    def peeked(source: PoWPendingSource): Option[ByteString] = source.peek().map(_.block.header.extraData)

    /** Which build made the block a reader was given: its extra data, none if it was given none. */
    def made(read: Either[String, PendingBlockAndState]): Option[ByteString] =
      read.toOption.map(_.pendingBlock.block.header.extraData)

    /** The sealhash the notify URLs are told of a block, as the work array has it. */
    def sealhash(made: PendingBlockAndState): String =
      "0x" + Hex.toHexString(EthMiningService.workPackage(made.pendingBlock.block.header, 0L).powHeaderHash.toArray)

  "A PoW pending source" should "build on the head when it starts and on each new head, with no reader asking (B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    inSequence {
      expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
      expectBuild(miningConfig.coinbase, madeOn(first, "second"))
    }
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("first")))

    importHead(first)
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("second")))
    // that block is the pending one, and a reader is given it with no build
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("second"))
    pendingTransactions.expectNoMessage(200.millis)

  it should "build for the head of a move, and not for the blocks adopted below it" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("first")))

    topic ! Topic.Publish(NewBlockImported(first, head = false))
    pendingTransactions.expectNoMessage(300.millis)

  it should "serve the last block while the next is built, and the next once it is (B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    inSequence {
      expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
      expectBuild(miningConfig.coinbase, madeOn(first, "second"))
    }
    val source: PoWPendingSource = newSource(snapshotWait = 300.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("first")))

    importHead(first)
    // the build on the new head has asked the pools, and waits for them
    val poolAsked: GetPendingTransactionsReq =
      pendingTransactions.expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq]
    val ommersAsked: GetOmmers = ommers.expectMessageType[OmmersPool.GetOmmers]

    // no reader is given none: each waits a little for the block, and is given the last one when it does not come
    def served(block: PendingBlockAndState): Option[ByteString] = Some(block.pendingBlock.block.header.extraData)
    peeked(source) shouldBe Some(ByteString("first"))
    source.pending().flatMap(served) shouldBe Some(ByteString("first"))
    source.template.unsafeRunSync().toOption.flatMap(served) shouldBe Some(ByteString("first"))

    poolAsked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
    ommersAsked.replyTo ! OmmersPool.Ommers(Nil)
    eventually(peeked(source) shouldBe Some(ByteString("second")))
    source.pending().flatMap(served) shouldBe Some(ByteString("second"))

  // B-649, B-657, B-640: core-geth's commitWork builds nothing while the downloader runs, and the snapshot it would keep
  // is stale and holds the state view it was built on: it is let go at the first refusal, and no reader waits for a
  // build that will not come
  it should "build nothing while the node is syncing, let go of the last block, and answer none at once (B-649, B-657, B-640)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    inSequence {
      expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
      expectBuild(miningConfig.coinbase, madeOn(first, "second"))
    }
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("first")))

    // core-geth's commitWork returns early while the downloader runs: the head moves, and no pool is asked
    nodeSyncing = true
    importHead(first)
    pendingTransactions.expectNoMessage(300.millis)
    ommers.expectNoMessage(50.millis)
    // the refusal let go of the block kept, which the head had left
    eventually(peeked(source) shouldBe None)
    // the readers are answered none at once, and none of them builds one
    val began: Long = System.nanoTime()
    source.pending() shouldBe None
    source.template.unsafeRunSync() shouldBe Left(PoWPendingSource.Syncing)
    source.work.unsafeRunSync() shouldBe Left(PoWPendingSource.Syncing)
    (System.nanoTime() - began) should be < 2.seconds.toNanos
    pendingTransactions.expectNoMessage(200.millis)

    // the sync ends, and the next head is built on
    nodeSyncing = false
    topic ! Topic.Publish(NewBlockImported(first))
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("second")))

  // spec 023 S5b-2 (forge): a fenced node's head does not move, so the block kept would stay fresh and be served as work
  // for the whole fence; the fence refuses before it is served, and before any build
  it should "serve and build nothing while the node is fenced, not even the block kept, and build again after the unfence (S5b-2)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    inSequence {
      expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
      expectBuild(miningConfig.coinbase, madeOn(first, "after the unfence"))
    }
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("first")))

    fence.raise() shouldBe true
    // the block kept stands on the head, and is not served: the readers are answered at once, and none builds
    source.work.unsafeRunSync() shouldBe Left(PoWPendingSource.Fenced)
    source.template.unsafeRunSync() shouldBe Left(PoWPendingSource.Fenced)
    source.pending() shouldBe None
    source.peek() shouldBe None
    // a head that moves under the fence (an import that ran before the pause) begins no build
    importHead(first)
    pendingTransactions.expectNoMessage(300.millis)
    ommers.expectNoMessage(50.millis)

    // the unfence: the next reader builds on the head as it is then
    fence.lower() shouldBe true
    val read: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    made(Await.result(read, 10.seconds)) shouldBe Some(ByteString("after the unfence"))

  it should "let go of the last block when a reader finds the node syncing, with no head told (B-657)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    expectBuild(miningConfig.coinbase, madeOn(genesis, "first"))
    val source: PoWPendingSource = newSource(withTopic = false)
    val read: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    made(Await.result(read, 10.seconds)) shouldBe Some(ByteString("first"))

    // the head moves and the node syncs, with no word to the source: the first reader that finds the block stale is
    // refused, and the block is let go
    blockchainWriter.save(first, Nil, weight, true)
    nodeSyncing = true
    source.pending() shouldBe None
    peeked(source) shouldBe None
    pendingTransactions.expectNoMessage(200.millis)

  it should "have no pending block, and build none, while the node syncs before its first block (B-649)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    nodeSyncing = true
    val source: PoWPendingSource = newSource(withTopic = false)
    val began: Long = System.nanoTime()
    source.pending() shouldBe None
    source.peek() shouldBe None
    source.template.unsafeRunSync() shouldBe Left(PoWPendingSource.Syncing)
    // B-640: none of them waited for a build
    (System.nanoTime() - began) should be < 2.seconds.toNanos
    pendingTransactions.expectNoMessage(200.millis)

  it should "give the block the zero address for coinbase while the node has no etherbase, and build it again once one is set (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider: CoinbaseProvider =
      new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    val etherbase: Address = Address("0x1234567890123456789012345678901234567890")
    inSequence {
      expectBuild(Address(0), madeOn(genesis, "no etherbase"))
      expectBuild(etherbase, madeOn(genesis, "etherbase"))
    }
    val source: PoWPendingSource = newSource(withTopic = false)
    source.etherbase shouldBe None

    def tag(read: Future[Either[String, PendingBlockAndState]]): Option[ByteString] =
      Await.result(read, 10.seconds).toOption.map(_.pendingBlock.block.header.extraData)
    val noEtherbase: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    tag(noEtherbase) shouldBe Some(ByteString("no etherbase"))

    // miner_setEtherbase: the block built for the zero address is not the one to serve now
    coinbaseProvider.update(etherbase)
    source.etherbase shouldBe Some(etherbase)
    val withEtherbase: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    tag(withEtherbase) shouldBe Some(ByteString("etherbase"))
    // and that one is served as it stands, with the head where it was and the etherbase the same
    tag(source.template.unsafeToFuture()) shouldBe Some(ByteString("etherbase"))
    pendingTransactions.expectNoMessage(200.millis)
  )

  // core-geth's notifyWork runs when new work is made, not when a miner reads it (B-638): the URLs are told of the block
  // built on the head when the node starts and of the one built on each new head, once, with no miner asking for work
  it should "tell the notify URLs of each new template once, with no miner asking for work (B-638)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(notifyUrls = Seq(endpoint.url))
        val madeFirst: PendingBlockAndState = madeOn(genesis, "first")
        val madeSecond: PendingBlockAndState = madeOn(first, "second")
        inSequence {
          expectBuild(miningConfig.coinbase, madeFirst)
          expectBuild(miningConfig.coinbase, madeSecond)
        }
        val source: PoWPendingSource = newSource()
        awaitWatching()
        answerPools()
        eventually(endpoint.posts shouldBe 1)

        // read by a miner and by a reader of "pending": the same block, not told again
        source.template.unsafeRunSync().isRight shouldBe true
        source.pending().isDefined shouldBe true

        importHead(first)
        answerPools()
        eventually(endpoint.posts shouldBe 2)
        endpoint.bodies(0) should include(sealhash(madeFirst))
        endpoint.bodies(1) should include(sealhash(madeSecond))
    finally endpoint.stop()
  }

  // core-geth sets no coinbase and gives no work without an etherbase, and the work notifiers are told of work only
  it should "tell the notify URLs of a template only when the node has an etherbase to give work for (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(notifyUrls = Seq(endpoint.url))
        override lazy val coinbaseProvider: CoinbaseProvider =
          new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
        val etherbase: Address = Address("0x1234567890123456789012345678901234567890")
        val madeForNoOne: PendingBlockAndState = madeOn(genesis, "no etherbase")
        val madeForOwner: PendingBlockAndState = madeOn(genesis, "etherbase")
        inSequence {
          expectBuild(Address(0), madeForNoOne)
          expectBuild(etherbase, madeForOwner)
        }
        val source: PoWPendingSource = newSource(withTopic = false)

        // the pending block is built for a reader, and nothing is told: there is no work to give
        val noEtherbase: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
        answerPools()
        Await.result(noEtherbase, 10.seconds).isRight shouldBe true

        coinbaseProvider.update(etherbase)
        val withEtherbase: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
        answerPools()
        Await.result(withEtherbase, 10.seconds).isRight shouldBe true

        // the one that was told is the block built for the etherbase
        eventually(endpoint.posts shouldBe 1)
        endpoint.bodies.head should include(sealhash(madeForOwner))
        (endpoint.bodies.head should not).include(sealhash(madeForNoOne))
    finally endpoint.stop()
  }

  // forge's review of B-652: the work eth_getWork is given is the block of the etherbase, built on the head now. The last
  // block, built for the zero address while the node had no etherbase, is kept for the readers of "pending" and is never
  // work, however long the block of the new etherbase takes (the wait for it is over for a reader of "pending" at
  // `snapshotWait`, and for a miner at `PendingSource.ReaderWait`, 5 s, where it is none)
  it should "give a miner no block while the one for a new etherbase is built, and the readers of pending the last one (B-648, B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider: CoinbaseProvider =
      new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    val etherbase: Address = Address("0x1234567890123456789012345678901234567890")
    inSequence {
      expectBuild(Address(0), madeOn(genesis, "no etherbase"))
      expectBuild(etherbase, madeOn(genesis, "etherbase"))
    }
    val source: PoWPendingSource = newSource(withTopic = false, snapshotWait = 200.millis)

    // the first block is built for a reader of "pending", with no etherbase: for the zero address
    val noEtherbaseRead: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    made(Await.result(noEtherbaseRead, 10.seconds)) shouldBe Some(ByteString("no etherbase"))

    // miner_setEtherbase, and a miner asks for work: the build for the etherbase begins, and the pools hold it
    coinbaseProvider.update(etherbase)
    val work: Future[Either[String, PendingBlockAndState]] = source.work.unsafeToFuture()
    val poolAsked: GetPendingTransactionsReq =
      pendingTransactions.expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq]
    val ommersAsked: GetOmmers = ommers.expectMessageType[OmmersPool.GetOmmers]

    // the readers of "pending" wait for `snapshotWait` and are given the last block, as core-geth gives its snapshot
    peeked(source) shouldBe Some(ByteString("no etherbase"))
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("no etherbase"))
    made(source.template.unsafeRunSync()) shouldBe Some(ByteString("no etherbase"))

    // the miner is given none of it: its call still waits for the block of the etherbase, well past `snapshotWait`
    work.isCompleted shouldBe false

    // the pools answer, and the miner is given the block of the etherbase, which the readers have now too
    poolAsked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
    ommersAsked.replyTo ! OmmersPool.Ommers(Nil)
    made(Await.result(work, 10.seconds)) shouldBe Some(ByteString("etherbase"))
    peeked(source) shouldBe Some(ByteString("etherbase"))
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("etherbase"))
  )

  // the etherbase can be changed again while the block of the one before is built: that block is not work either
  it should "give a miner none of a block built for an etherbase that was changed while it was built, and build again for the next call (B-648, B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val coinbaseProvider: CoinbaseProvider =
      new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    val one: Address = Address("0x1111111111111111111111111111111111111111")
    val two: Address = Address("0x2222222222222222222222222222222222222222")
    inSequence {
      expectBuild(one, madeOn(genesis, "one"))
      expectBuild(two, madeOn(genesis, "two"))
    }
    val source: PoWPendingSource = newSource(withTopic = false)

    coinbaseProvider.update(one)
    val forOne: Future[Either[String, PendingBlockAndState]] = source.work.unsafeToFuture()
    val poolAsked: GetPendingTransactionsReq =
      pendingTransactions.expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq]
    val ommersAsked: GetOmmers = ommers.expectMessageType[OmmersPool.GetOmmers]

    // the block under way is for `one`, and the etherbase is `two` when it ends: it is no work
    coinbaseProvider.update(two)
    poolAsked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
    ommersAsked.replyTo ! OmmersPool.Ommers(Nil)
    Await.result(forOne, 10.seconds).isLeft shouldBe true
    // the readers of "pending" have it
    peeked(source) shouldBe Some(ByteString("one"))

    // and the next call builds for `two`
    val forTwo: Future[Either[String, PendingBlockAndState]] = source.work.unsafeToFuture()
    answerPools()
    made(Await.result(forTwo, 10.seconds)) shouldBe Some(ByteString("two"))
  )

  // a template begun while the node had no etherbase and ended after one was set is made for the zero address: it is not
  // told to the notify URLs (nobody could mine it: it is no work), and a miner is not given it. The next one is told.
  it should "tell the notify URLs nothing of a template begun with no etherbase and ended after one was set, and tell of the next (B-648, B-652)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(notifyUrls = Seq(endpoint.url))
        override lazy val coinbaseProvider: CoinbaseProvider =
          new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
        val etherbase: Address = Address("0x1234567890123456789012345678901234567890")
        val madeForNoOne: PendingBlockAndState = madeOn(genesis, "no etherbase")
        val madeForOwner: PendingBlockAndState = madeOn(genesis, "etherbase")
        inSequence {
          expectBuild(Address(0), madeForNoOne)
          expectBuild(etherbase, madeForOwner)
        }
        val source: PoWPendingSource = newSource(withTopic = false)

        // the build begins with no etherbase, and the pools hold it
        val begun: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
        val poolAsked: GetPendingTransactionsReq =
          pendingTransactions.expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq]
        val ommersAsked: GetOmmers = ommers.expectMessageType[OmmersPool.GetOmmers]

        // miner_setEtherbase while it runs, and the build ends
        coinbaseProvider.update(etherbase)
        poolAsked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
        ommersAsked.replyTo ! OmmersPool.Ommers(Nil)
        made(Await.result(begun, 10.seconds)) shouldBe Some(ByteString("no etherbase"))
        // the readers of "pending" have it, and a miner is given the block of the etherbase, built for it
        peeked(source) shouldBe Some(ByteString("no etherbase"))
        val work: Future[Either[String, PendingBlockAndState]] = source.work.unsafeToFuture()
        answerPools()
        made(Await.result(work, 10.seconds)) shouldBe Some(ByteString("etherbase"))

        // only the template made for the etherbase was told, and nothing after it
        eventually(endpoint.posts shouldBe 1)
        pendingTransactions.expectNoMessage(200.millis)
        endpoint.posts shouldBe 1
        endpoint.bodies.head should include(sealhash(madeForOwner))
        (endpoint.bodies.head should not).include(sealhash(madeForNoOne))
    finally endpoint.stop()
  }

  // the user's decision of 2026-12-02: only an etherbase an operator set counts, whether or not the built-in miner runs;
  // the shipped default coinbase is no etherbase on a node that mines (CoinbaseProviderSpec: ownBlocksEtherbase(true) is
  // the default, which is why the source asks with `miningEnabled = false`)
  it should "not count the shipped default coinbase as an etherbase, though the node mines (B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in (new TestSetup:
    override lazy val miningConfig: MiningConfig = MiningConfigs.miningConfig.copy(miningEnabled = true)
    override lazy val coinbaseProvider: CoinbaseProvider =
      new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
    // the block is built for the zero address, not the default the node would mine to
    expectBuild(Address(0), madeOn(genesis, "no etherbase"))
    val source: PoWPendingSource = newSource(withTopic = false)
    source.etherbase shouldBe None

    val read: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    made(Await.result(read, 10.seconds)) shouldBe Some(ByteString("no etherbase"))
  )
