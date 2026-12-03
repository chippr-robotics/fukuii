package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.annotation.unused
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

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
import com.chipprbots.ethereum.consensus.blocks.BlockTimestampProvider
import com.chipprbots.ethereum.consensus.blocks.DefaultBlockTimestampProvider
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.blocks.TestBlockGenerator
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.mining.MiningConfigs
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.mining.ifEthash
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.blocks.TimestampedBlockGenerator
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.network.discovery.DiscoveryRuntime
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.transactions.PendingTransactionsManager.GetPendingTransactionsReq
import com.chipprbots.ethereum.utils.BlockchainConfig

/** B-627, B-650, B-644: the PoW source builds its template again for the transactions the pool takes in, as core-geth's
  * miner worker does (`miner/worker.go`).
  *
  *   - B-627, `newWorkLoop`: while a miner works on the template (`isRunning`), at the recommit interval, only if
  *     transactions came since (`newTxs > 0`), and with the timestamp of the head (`commit` hands the loop's
  *     `timestamp` to every recommit);
  *   - B-650, `mainLoop`'s `txsCh` case: while none does, the new transactions are applied to the pending block as they
  *     come, so that the readers of `pending` see them; here at a bounded rate, as a build is the whole block again;
  *   - B-644: a build that fails is not tried again before its failure is forgotten, and the round does not spin on it.
  *
  * The generator is a recording one over a clock the test sets, which takes the timestamp it is given where it can
  * (`TimestampedBlockGenerator`), and the pools are probes the test answers.
  */
class PoWPendingSourceRecommitSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with Eventually:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicActorSystem: ActorSystem = system.toClassic

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(8, Seconds), interval = Span(25, Millis))

  /** One build the source asked of the generator: on the block of this number, with this many transactions, and, if the
    * source gave one, this timestamp.
    */
  final private case class Call(parent: BigInt, txCount: Int, at: Option[Timestamp])

  /** A generator that makes a block of no execution at all: the header of the parent a block on, with the timestamp it
    * is given or the test's clock, a tag in its extra data that says which build made it (`build n`, or one tag for all
    * with `sameBlock`), and the transactions it is given. A build can be made to fail.
    */
  final private class RecordingGenerator(world: InMemoryWorldStateProxy)
      extends PoWBlockGenerator
      with TimestampedBlockGenerator:
    @volatile var clock: Long = 1000L
    @volatile var sameBlock: Boolean = false
    @volatile var failWith: Option[RuntimeException] = None
    val calls = new ConcurrentLinkedQueue[Call]()
    // the name of the thread each build ran on (B-660)
    val threads = new ConcurrentLinkedQueue[String]()
    private val built = new AtomicInteger(0)

    private def made(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        at: Option[Timestamp]
    ): PendingBlockAndState =
      calls.add(Call(parent.header.number.value, transactions.size, at))
      threads.add(Thread.currentThread().getName)
      failWith.foreach(fault => throw fault)
      val tag = if sameBlock then "same" else s"build ${built.incrementAndGet()}"
      val header = parent.header.copy(
        number = parent.header.number + 1,
        parentHash = parent.header.hash,
        beneficiary = beneficiary.bytes,
        extraData = ByteString(tag),
        unixTimestamp = at.getOrElse(Timestamp(clock))
      )
      PendingBlockAndState(PendingBlock(Block(header, BlockBody(transactions, Nil)), Nil), world)

    def generateBlock(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        @unused x: Ommers,
        @unused initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy]
    )(implicit @unused blockchainConfig: BlockchainConfig): PendingBlockAndState =
      made(parent, transactions, beneficiary, None)

    def generateBlockAt(
        parent: Block,
        transactions: Seq[SignedTransaction],
        beneficiary: Address,
        @unused x: Ommers,
        @unused initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy],
        timestamp: Timestamp
    )(implicit @unused blockchainConfig: BlockchainConfig): PendingBlockAndState =
      made(parent, transactions, beneficiary, Some(timestamp))

    def emptyX: Ommers = Nil
    def getPrepared(@unused powHeaderHash: ByteString): Option[PendingBlock] = None
    def getPendingBlock: Option[PendingBlock] = None
    def getPendingBlockAndState: Option[PendingBlockAndState] = None
    def blockTimestampProvider: BlockTimestampProvider = DefaultBlockTimestampProvider
    def withBlockTimestampProvider(@unused provider: BlockTimestampProvider): TestBlockGenerator = this

  /** A chain of one block, the pools as probes the test answers, the two topics the node publishes on, and a source
    * built on them over the recording generator.
    */
  private class TestSetup(implicit system: ActorSystem) extends EphemBlockchainTestSetup:
    def notifyUrls: Seq[String] = Nil

    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(1)
    val genesis: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.save(genesis, Nil, weight, true)

    /** The block after `parent`, a block on it. */
    def child(parent: Block): Block =
      parent.copy(header = parent.header.copy(number = parent.header.number + 1, parentHash = parent.header.hash))

    val first: Block = child(genesis)

    lazy val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getReadOnlyMptStorage(),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    lazy val generator = new RecordingGenerator(world)
    override lazy val mining: TestMining =
      buildTestMining().withValidators(MockValidatorsAlwaysSucceed).withBlockGenerator(generator)
    override lazy val miningConfig: MiningConfig =
      MiningConfigs.miningConfig.copy(recommitInterval = 1.second, notifyUrls = notifyUrls)
    override lazy val coinbaseProvider: CoinbaseProvider = new CoinbaseProvider(miningConfig.coinbase)

    val pendingTransactions: TestProbe[PendingTransactionsManager.Command] =
      testKit.createTestProbe[PendingTransactionsManager.Command]()
    val ommers: TestProbe[OmmersPool.Command] = testKit.createTestProbe[OmmersPool.Command]()
    val blockTopic: ActorRef[Topic.Command[NewBlockImported]] =
      testKit.spawn(Topic[NewBlockImported](s"pow-recommit-heads-${java.util.UUID.randomUUID()}"))
    val txTopic: ActorRef[Topic.Command[NewPendingTransaction]] =
      testKit.spawn(Topic[NewPendingTransaction](s"pow-recommit-txs-${java.util.UUID.randomUUID()}"))

    // whether the node is syncing, as the sync controller would say it: a test sets it
    @volatile var nodeSyncing: Boolean = false
    val syncingProbe: SyncingProbe = new SyncingProbe(
      IO(
        if nodeSyncing then SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(1, 100), None)
        else SyncProtocol.Status.NotSyncing
      ),
      cacheFor = 0.seconds
    )

    /** What the pool answers a build with: these transactions. */
    @volatile var poolTxs: Seq[SignedTransaction] = Nil

    /** The transaction `i` of the fixture block: any signed transaction does. */
    def tx(i: Int): SignedTransaction = Fixtures.Blocks.Block3125369.body.transactionList(i)

    /** The pools answer the build that asked them. */
    def answerPools(): Unit =
      pendingTransactions
        .expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq](5.seconds)
        .replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
        poolTxs.map(stx =>
          PendingTransactionsManager.PendingTransaction(SignedTransactionWithSender(stx, Address(1)), 0L)
        )
      )
      ommers.expectMessageType[OmmersPool.GetOmmers](5.seconds).replyTo ! OmmersPool.Ommers(Nil)

    /** The pool takes a transaction in, and says so as it does. */
    def announce(stx: SignedTransaction): Unit =
      txTopic ! Topic.Publish(NewPendingTransaction(SignedTransactionWithSender(stx, Address(1))))

    /** The head moves to `block`, and the importer says so. */
    def importHead(block: Block): Unit =
      blockchainWriter.save(block, Nil, weight, true)
      blockTopic ! Topic.Publish(NewBlockImported(block))

    /** The source is subscribed to both topics: what is published from here on reaches it. */
    def awaitWatching(): Unit =
      val stats = testKit.createTestProbe[Topic.TopicStats]()
      eventually {
        blockTopic ! Topic.GetTopicStats[NewBlockImported](stats.ref)
        stats.expectMessageType[Topic.TopicStats].localSubscriberCount shouldBe 1
      }
      eventually {
        txTopic ! Topic.GetTopicStats[NewPendingTransaction](stats.ref)
        stats.expectMessageType[Topic.TopicStats].localSubscriberCount shouldBe 1
      }

    def newSource(
        gap: FiniteDuration = 100.millis,
        withTopics: Boolean = true,
        builtInMinerRuns: Option[() => Boolean] = None,
        sourceRuntime: IORuntime = runtime
    ): PoWPendingSource =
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
          sourceRuntime,
          blockTopic = if withTopics then Some(blockTopic) else None,
          syncing = syncingProbe,
          pendingTxTopic = if withTopics then Some(txTopic) else None,
          pendingRefreshGap = gap,
          builtInMinerRuns = builtInMinerRuns
        )
      )(throw new IllegalStateException("the test mining is not Ethash"))

    /** Which build made the pending block of `source` now: its extra data. */
    def peeked(source: PoWPendingSource): Option[ByteString] = source.peek().map(_.block.header.extraData)

    /** The sealhash the notify URLs are told of the pending block of `source`, as the work array has it. */
    def sealhash(source: PoWPendingSource): String =
      "0x" + Hex.toHexString(
        EthMiningService
          .workPackage(source.peek().getOrElse(fail("no pending block")).block.header, 0L)
          .powHeaderHash
          .toArray
      )

    /** The calls the generator has had: the number of the block each was on, and the timestamp it was given. */
    def calledWith: List[(BigInt, Option[Timestamp])] = generator.calls.asScala.map(c => (c.parent, c.at)).toList

  // B-627
  "A PoW pending source" should "build the template again for the transactions announced, at the recommit interval, while a miner works on it, with the timestamp of the first (B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    // a miner reads the work, the clock moves on, and a transaction comes
    source.minerActive(30.seconds)
    generator.clock = 1013L
    poolTxs = Seq(tx(0))
    announce(tx(0))
    eventually(source.poolAnnouncements shouldBe 1L)

    // not before the recommit interval, a second after the template was built: the template is served as it is
    pendingTransactions.expectNoMessage(400.millis)
    peeked(source) shouldBe Some(ByteString("build 1"))
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 2")))
    // with the timestamp of the first block, not the clock's, and with the transaction
    calledWith shouldBe List((genesis.header.number.value, None), (genesis.header.number.value, Some(Timestamp(1000L))))
    source.peek().map(_.block.header.unixTimestamp) shouldBe Some(Timestamp(1000L))
    source.peek().map(_.block.body.transactionList.size) shouldBe Some(1)
    generator.calls.asScala.map(_.txCount).toList shouldBe List(0, 1)
    // and it is the block `eth_getWork` gives: served on, with no build
    source.work.unsafeRunSync().map(_.pendingBlock.block.header.extraData) shouldBe Right(ByteString("build 2"))

  it should "not build the template again while no transaction came, however long a miner works on it (B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource()
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    source.minerActive(30.seconds)
    pendingTransactions.expectNoMessage(1500.millis)
    generator.calls.size shouldBe 1

  it should "build no template again for transactions where it has no topic of the pool's" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(withTopics = false)
    val read: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    answerPools()
    scala.concurrent.Await.result(read, 10.seconds).isRight shouldBe true
    source.minerActive(30.seconds)
    announce(tx(0))
    pendingTransactions.expectNoMessage(1500.millis)
    generator.calls.size shouldBe 1

  it should "count a miner as working on the template for the time it is told, and the built-in miner while it runs" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(withTopics = false)
    source.servingWork shouldBe false
    source.minerActive(300.millis)
    source.servingWork shouldBe true
    eventually(source.servingWork shouldBe false)

    var builtInRuns: Boolean = false
    val withBuiltIn: PoWPendingSource = newSource(withTopics = false, builtInMinerRuns = Some(() => builtInRuns))
    withBuiltIn.servingWork shouldBe false
    builtInRuns = true
    withBuiltIn.servingWork shouldBe true

  // B-650
  it should "show the readers of pending the transactions announced, built into the template, while no miner works on it (B-650)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(gap = 300.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))
    source.servingWork shouldBe false

    generator.clock = 1013L
    poolTxs = Seq(tx(0), tx(1))
    val announced: Long = System.nanoTime()
    announce(tx(0))
    announce(tx(1))
    eventually(source.poolAnnouncements shouldBe 2L)
    answerPools()
    // within the gap, and not at the recommit interval, which is not the rate of a refresh no miner works on
    (System.nanoTime() - announced) should be < 950.millis.toNanos
    eventually(peeked(source) shouldBe Some(ByteString("build 2")))
    source.pending().map(_.pendingBlock.block.body.transactionList.size) shouldBe Some(2)
    // the timestamp is the first block's: the pending block is the same block, with the transactions
    calledWith shouldBe List((genesis.header.number.value, None), (genesis.header.number.value, Some(Timestamp(1000L))))
    source.pending().map(_.pendingBlock.block.header.unixTimestamp) shouldBe Some(Timestamp(1000L))

  it should "build once for a burst of transactions, and again, no sooner than the gap, for one that comes while it builds (B-650)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(gap = 400.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    poolTxs = Seq(tx(0))
    (1 to 5).foreach(_ => announce(tx(0)))
    eventually(source.poolAnnouncements shouldBe 5L)
    // the build for the burst asks the pools, and a transaction comes while they are asked
    val asked: GetPendingTransactionsReq =
      pendingTransactions.expectMessageType[PendingTransactionsManager.GetPendingTransactionsReq](5.seconds)
    announce(tx(1))
    eventually(source.poolAnnouncements shouldBe 6L)
    asked.replyTo ! PendingTransactionsManager.PendingTransactionsResponse(
      Seq(PendingTransactionsManager.PendingTransaction(SignedTransactionWithSender(tx(0), Address(1)), 0L))
    )
    ommers.expectMessageType[OmmersPool.GetOmmers](5.seconds).replyTo ! OmmersPool.Ommers(Nil)
    eventually(peeked(source) shouldBe Some(ByteString("build 2")))
    val keptAt: Long = System.nanoTime()

    // the transaction that came meanwhile is built in, but not before the gap
    pendingTransactions.expectNoMessage(200.millis)
    poolTxs = Seq(tx(0), tx(1))
    answerPools()
    (System.nanoTime() - keptAt) should be >= 300.millis.toNanos
    eventually(peeked(source) shouldBe Some(ByteString("build 3")))
    source.peek().map(_.block.body.transactionList.size) shouldBe Some(2)
    // and then there is nothing to build for
    pendingTransactions.expectNoMessage(900.millis)
    generator.calls.size shouldBe 3

  it should "build for the new head, with the clock, when the head moves before the transactions are built in (B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(gap = 600.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    poolTxs = Seq(tx(0))
    announce(tx(0))
    eventually(source.poolAnnouncements shouldBe 1L)
    generator.clock = 1500L
    importHead(first)
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 2")))
    // built on the new head with the clock's timestamp: the timestamp of a head is not the next head's
    calledWith shouldBe List((genesis.header.number.value, None), (first.header.number.value, None))
    source.peek().map(_.block.header.unixTimestamp) shouldBe Some(Timestamp(1500L))
    // the transaction was in the pool the head build asked: nothing is left to build for
    pendingTransactions.expectNoMessage(900.millis)
    generator.calls.size shouldBe 2

  it should "build nothing for new transactions while the node is syncing, and let go of the block (B-640, B-657)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(gap = 100.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    nodeSyncing = true
    poolTxs = Seq(tx(0))
    announce(tx(0))
    pendingTransactions.expectNoMessage(700.millis)
    eventually(peeked(source) shouldBe None)
    generator.calls.size shouldBe 1

  // B-644
  it should "wait out a build that failed before it builds again for the transactions, and not spin on it (B-644)" taggedAs (
    UnitTest,
    RPCTest
  ) in new TestSetup:
    val source: PoWPendingSource = newSource(gap = 100.millis)
    awaitWatching()
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 1")))

    generator.failWith = Some(new RuntimeException("the build failed"))
    poolTxs = Seq(tx(0))
    announce(tx(0))
    // the build asks the pools, and the generator fails it
    answerPools()
    eventually(generator.calls.size shouldBe 2)
    // the failure is remembered for a second: no pool is asked, and the block kept is served as it was
    pendingTransactions.expectNoMessage(600.millis)
    peeked(source) shouldBe Some(ByteString("build 1"))
    generator.calls.size shouldBe 2

    // forgotten, the build is tried again, and made
    generator.failWith = None
    answerPools()
    eventually(peeked(source) shouldBe Some(ByteString("build 2")))
    source.peek().map(_.block.body.transactionList.size) shouldBe Some(1)

  // B-660: the build executes the block and reads the node's stores, and waits on them: it ran on a thread of the compute
  // pool, which block import and every other effect share. On a runtime whose compute pool is no pool of blocking
  // hints (one thread, a plain executor), `IO.blocking` runs on the runtime's blocking pool, whose threads are named
  // apart: the generator is entered on one of them.
  it should "build on a blocking thread, and not on one of the compute pool (B-660)" taggedAs (UnitTest, RPCTest) in
    (new TestSetup:
      val custom: IORuntime = DiscoveryRuntime(1)
      try
        val source: PoWPendingSource = newSource(sourceRuntime = custom)
        awaitWatching()
        answerPools()
        eventually(peeked(source) shouldBe Some(ByteString("build 1")))
        val threadNames = generator.threads.asScala.toList
        threadNames should have size 1
        threadNames.head should startWith("discovery-blocking")
        (threadNames.head should not).startWith(DiscoveryRuntime.ComputeThreadPrefix)
      finally custom.shutdown()
    )

  // B-672: core-geth's notifyWork pushes every new work to its --miner.notify endpoints, the recommits included, so a miner
  // that only listens to them and never reads eth_getWork is served as one that polls. B-627, B-638: the work notifiers
  // are told of each template made for a miner, once for a sealhash.
  it should "tell the notify URLs of each template built again for new transactions, with no miner reading eth_getWork (B-672, B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override def notifyUrls: Seq[String] = Seq(endpoint.url)
        val source: PoWPendingSource = newSource(gap = 100.millis)
        awaitWatching()
        answerPools()
        eventually(endpoint.posts shouldBe 1)
        // no miner has read eth_getWork: the notify URLs and the etherbase are what serve the work
        source.servingWork shouldBe true

        // so the template is built again at the recommit interval, a second after it was built, and not at the 100 ms
        // of the refresh a reader of pending is given
        poolTxs = Seq(tx(0))
        announce(tx(0))
        pendingTransactions.expectNoMessage(400.millis)
        answerPools()
        eventually(peeked(source) shouldBe Some(ByteString("build 2")))
        // and the new work is pushed
        eventually(endpoint.posts shouldBe 2)
        endpoint.bodies(1) should include(sealhash(source))
        // with the timestamp of the head
        calledWith shouldBe List(
          (genesis.header.number.value, None),
          (genesis.header.number.value, Some(Timestamp(1000L)))
        )
    finally endpoint.stop()
  }

  it should "not take notify URLs for work served where the node has no etherbase, and push nothing (B-672, B-648)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override def notifyUrls: Seq[String] = Seq(endpoint.url)
        override lazy val coinbaseProvider: CoinbaseProvider =
          new CoinbaseProvider(MiningConfig.DefaultCoinbase, initiallyChosen = false)
        val source: PoWPendingSource = newSource(withTopics = false)
        source.etherbase shouldBe None
        source.servingWork shouldBe false
        // a template is built for the readers of pending, for the zero address, and no one is told
        val read: Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
        answerPools()
        scala.concurrent.Await.result(read, 10.seconds).isRight shouldBe true
        pendingTransactions.expectNoMessage(300.millis)
        endpoint.posts shouldBe 0
    finally endpoint.stop()
  }

  it should "tell the notify URLs once for a sealhash: a template built again to the same header is not told again (B-642)" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val endpoint = NotifyEndpoint.start()
    try
      new TestSetup:
        override def notifyUrls: Seq[String] = Seq(endpoint.url)
        generator.sameBlock = true
        val source: PoWPendingSource = newSource(gap = 100.millis)
        awaitWatching()
        answerPools()
        eventually(endpoint.posts shouldBe 1)

        source.minerActive(30.seconds)
        poolTxs = Seq(tx(0))
        announce(tx(0))
        answerPools()
        eventually(generator.calls.size shouldBe 2)
        // the timestamp is kept, so the header is the same: the sealhash was told, and is not told again
        pendingTransactions.expectNoMessage(400.millis)
        endpoint.posts shouldBe 1
    finally endpoint.stop()
  }
