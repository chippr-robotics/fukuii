package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.kernel.Deferred
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.scalamock.scalatest.MockFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.db.storage.history.HistoryRange
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.jsonrpc.FilterManager.*
import com.chipprbots.ethereum.keystore.KeyStore
import com.chipprbots.ethereum.ledger.BloomFilter as LedgerBloomFilter
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.FilterConfig
import com.chipprbots.ethereum.utils.TxPoolConfig

/** B-1338: log scans run beside [[FilterManager]] and not in it, are bounded, stop when nobody waits for them, and may
  * be limited. The chain is a stand-in that can hold a scan at one block, so nothing here waits on the clock.
  */
class FilterManagerScanSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers with MockFactory:

  implicit val runtime: IORuntime = IORuntime.global
  implicit private val classicSystem: ActorSystem = system.toClassic

  private val Held = 500

  /** Blocks 0 .. `head`, each with one transaction that logged twice. */
  class Chain:
    private val fixture = Fixtures.Blocks.Block3125369
    private val logs = Seq(
      TxLogEntry(Address(1), Seq(ByteString(1)), ByteString("a")),
      TxLogEntry(Address(2), Seq(ByteString(2)), ByteString("b"))
    )
    private val bloom = BloomFilter(LedgerBloomFilter.create(logs))
    private val body = fixture.body.copy(transactionList = fixture.body.transactionList.take(1))
    private val receipts = Seq(LegacyReceipt.withHashOutcome(ByteString(), 0, bloom, logs))

    val head = new AtomicInteger(1000)
    val reads = new AtomicInteger(0)
    val missing = new AtomicReference[Set[BigInt]](Set.empty)
    val broken = new AtomicBoolean(false)
    // the branch the chain is on, told apart by a byte of the header
    val branch = new AtomicInteger(0)
    // headers of three forks by number, and typed receipts
    val forked = new AtomicBoolean(false)

    def header(number: BigInt): BlockHeader =
      val extraFields =
        if !forked.get || number < 300 then HeaderExtraFields.HefEmpty
        else if number < 600 then HeaderExtraFields.HefPostOlympia(7)
        else HeaderExtraFields.HefPostCancun(7, ByteString("w"), 0, 0, ByteString("p"))
      fixture.header.copy(
        number = BlockNumber(number),
        logsBloom = bloom,
        extraData = ByteString(branch.get.toByte),
        extraFields = extraFields
      )

    // while armed, a read of block `Held` says so on `reached` and waits for `released`
    val armed = new AtomicBoolean(false)
    val reached = new CountDownLatch(1)
    val released = new CountDownLatch(1)

    val reader: BlockchainReader = new BlockchainReader(null, null, null, null, null, null, null):
      override def getBestBlockNumber: BigInt = head.get
      override def getBlockHeaderByNumber(number: BigInt): Option[BlockHeader] =
        if broken.get then throw new IllegalStateException("the store is broken")
        reads.incrementAndGet()
        if number == Held && armed.compareAndSet(true, false) then
          reached.countDown()
          assert(released.await(30, TimeUnit.SECONDS), "the held scan was never released")
        Option.unless(missing.get.contains(number))(header(number))
      override def getReceiptsByHash(hash: BlockHash): Option[Seq[Receipt]] =
        Some(if forked.get then receipts.map(Type02Receipt(_)) else receipts)
      override def getBlockBodyByHash(hash: BlockHash): Option[BlockBody] = Some(body)

    def hold(): Unit = armed.set(true)
    def awaitHeld(): Unit = assert(reached.await(30, TimeUnit.SECONDS), "no scan reached the held block")
    def release(): Unit = released.countDown()

    def manager(blockRange: Long = 0, logLimit: Int = 0, wideScans: Int = 1): ActorRef[FilterManager.Command] =
      val filterConfig = new FilterConfig:
        override val filterTimeout: FiniteDuration = 5.minutes
        override val filterManagerQueryTimeout: FiniteDuration = 1.minute
        override val maxBlockRange: Long = blockRange
        override val maxLogs: Int = logLimit
        override val maxConcurrentLogScans: Int = wideScans
      val txPoolConfig = new TxPoolConfig:
        override val txPoolSize: Int = 30
        override val pendingTxManagerQueryTimeout: FiniteDuration = 5.seconds
        override val transactionTimeout: FiniteDuration = 5.seconds
        override val getTransactionFromPoolTimeout: FiniteDuration = 5.seconds
      val pendingSource = new PendingSource:
        def peek(): Option[PendingBlock] = None
        def pending(): Option[PendingBlockAndState] = None
        def template: IO[Either[String, PendingBlockAndState]] = IO.pure(Left("no pending block"))
        override def servesWork: Boolean = true
      testKit.spawn(
        FilterManager(
          reader,
          pendingSource,
          mock[KeyStore],
          testKit.createTestProbe[PendingTransactionsManager.Command]().ref,
          filterConfig,
          txPoolConfig,
          () => HistoryRange.Full
        )
      )

  private def blocks(from: Int, to: Int): (Option[BlockParam], Option[BlockParam]) =
    (Some(BlockParam.WithNumber(from)), Some(BlockParam.WithNumber(to)))

  private def ask(
      manager: ActorRef[FilterManager.Command],
      from: Int,
      to: Int,
      gone: AtomicBoolean = new AtomicBoolean()
  ): TestProbe[LogsReply] =
    val probe = testKit.createTestProbe[LogsReply]()
    val (first, last) = blocks(from, to)
    manager ! GetLogs(first, last, None, Nil, probe.ref, gone)
    probe

  private def logsOf(probe: TestProbe[LogsReply]): Seq[TxLog] =
    probe.expectMessageType[LogFilterLogs](30.seconds).logs

  private def errorOf(probe: TestProbe[LogsReply]): JsonRpcError =
    probe.expectMessageType[LogsUnavailable](30.seconds).error

  private def newLogFilter(manager: ActorRef[FilterManager.Command], from: Int): BigInt =
    val probe = testKit.createTestProbe[NewLogFilterReply]()
    manager ! NewLogFilter(Some(BlockParam.WithNumber(from)), None, None, Nil, probe.ref)
    probe.expectMessageType[NewFilterResponse].id

  private def positions(logs: Seq[TxLog]): Seq[(BigInt, BigInt)] = logs.map(l => (l.blockNumber, l.logIndex))

  private def allOf(from: Int, to: Int): Seq[(BigInt, BigInt)] =
    for
      block <- from to to
      index <- 0 to 1
    yield (BigInt(block), BigInt(index))

  "FilterManager" should "answer polls and narrow queries while a query over the whole chain runs" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager()
    val logFilter = newLogFilter(manager, 0)
    val blockFilter = testKit.createTestProbe[NewFilterResponse]()
    manager ! NewBlockFilter(blockFilter.ref)
    val blockFilterId = blockFilter.receiveMessage().id

    chain.hold()
    val wholeChain = ask(manager, 0, 1000)
    chain.awaitHeld()
    chain.head.set(1002)

    val changes = testKit.createTestProbe[FilterChanges]()
    manager ! GetFilterChanges(logFilter, changes.ref)
    positions(changes.expectMessageType[LogFilterChanges](30.seconds).logs) shouldBe allOf(1001, 1002)
    manager ! GetFilterChanges(blockFilterId, changes.ref)
    changes.expectMessageType[BlockFilterChanges](30.seconds).blockHashes should have size 2
    positions(logsOf(ask(manager, 10, 12))) shouldBe allOf(10, 12)
    wholeChain.expectNoMessage(Duration.Zero)

    chain.release()
    positions(logsOf(wholeChain)) shouldBe allOf(0, 1000)
  }

  it should "run no more wide scans at once than it is set to" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager(wideScans = 1)
    chain.hold()
    val first = ask(manager, 0, 1000)
    chain.awaitHeld()
    val second = ask(manager, 0, 600)
    // the actor has taken the second up once it answers a narrow query asked after it
    logsOf(ask(manager, 1, 1))
    chain.reads.get shouldBe Held + 2 // blocks 0..500 of the first, and the narrow one's: none of the second

    chain.release()
    positions(logsOf(first)) shouldBe allOf(0, 1000)
    positions(logsOf(second)) shouldBe allOf(0, 600)
  }

  it should "stop a scan whose caller is gone" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager()
    val gone = new AtomicBoolean()
    chain.hold()
    val abandoned = ask(manager, 0, 1000, gone)
    chain.awaitHeld()
    gone.set(true)
    chain.release()

    errorOf(abandoned) shouldBe JsonRpcError.RequestTimeout
    chain.reads.get shouldBe Held + 1
  }

  it should "stop the scan of a cancelled eth_getLogs" taggedAs UnitTest in {
    val chain = new Chain
    val filterConfig = new FilterConfig:
      override val filterTimeout: FiniteDuration = 5.minutes
      override val filterManagerQueryTimeout: FiniteDuration = 1.minute
    val manager = chain.manager()
    val service = new EthFilterService(manager, filterConfig, chain.reader)
    val (from, to) = blocks(0, 1000)
    chain.hold()
    val request = service
      .getLogs(EthFilterService.GetLogsRequest(EthFilterService.Filter(from, to, None, Nil)))
      .start
      .unsafeRunSync()
    chain.awaitHeld()
    request.cancel.unsafeRunSync()
    chain.release()

    // the one wide lane is free only once the cancelled scan has ended
    positions(logsOf(ask(manager, 0, 300))) shouldBe allOf(0, 300)
    chain.reads.get shouldBe (Held + 1) + 301
  }

  it should "answer request timed out, having read nothing, where no lane came free in time" taggedAs UnitTest in {
    val chain = new Chain
    val scans = new LogScans(chain.reader, 1)
    val filter = LogFilter(0, None, None, None, Nil)
    def scan(timeUp: IO[Unit]): IO[Either[JsonRpcError, Seq[TxLog]]] =
      scans.run(filter, 0, 1000, Nil, 0, new AtomicBoolean(), timeUp)
    chain.hold()
    val first = scan(IO.never).start.unsafeRunSync()
    chain.awaitHeld()

    scan(IO.unit).unsafeRunSync() shouldBe Left(JsonRpcError.RequestTimeout)
    chain.reads.get shouldBe Held + 1

    chain.release()
    first.joinWithNever.unsafeRunSync().map(_.size) shouldBe Right(2002)
  }

  it should "answer the logs of a range across forks in their order, with typed receipts" taggedAs UnitTest in {
    val chain = new Chain
    chain.forked.set(true)
    val logs = logsOf(ask(chain.manager(), 0, 1000))

    positions(logs) shouldBe allOf(0, 1000)
    logs.map(_.blockHash) shouldBe logs.map(l => chain.header(l.blockNumber).hash.value)
  }

  // the range is read height by height, not from one view of the chain, as it was inside the actor
  it should "show the new branch for the heights not read yet when the chain reorganises during a scan" taggedAs UnitTest in {
    val chain = new Chain
    chain.hold()
    val probe = ask(chain.manager(), 0, 1000)
    chain.awaitHeld()
    val before = (0 to 1000).map(n => chain.header(n).hash.value)
    chain.branch.set(1)
    chain.release()
    val after = (0 to 1000).map(n => chain.header(n).hash.value)

    logsOf(probe).map(_.blockHash).distinct shouldBe before.take(Held) ++ after.drop(Held)
  }

  it should "stop a running scan when its time is up" taggedAs UnitTest in {
    val chain = new Chain
    val scans = new LogScans(chain.reader, 1)
    val due = Deferred.unsafe[IO, Unit]
    val told = new CountDownLatch(1)
    chain.hold()
    val scan = scans
      .run(LogFilter(0, None, None, None, Nil), 0, 1000, Nil, 0, new AtomicBoolean(), due.get, () => told.countDown())
      .start
      .unsafeRunSync()
    chain.awaitHeld()
    due.complete(()).unsafeRunSync()
    assert(told.await(30, TimeUnit.SECONDS), "the scan was never told")
    chain.release()

    scan.joinWithNever.unsafeRunSync() shouldBe Left(JsonRpcError.RequestTimeout)
    chain.reads.get shouldBe Held + 1
  }

  it should "refuse a range above max-block-range in go-ethereum's words, and answer one at it" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager(blockRange = 100)

    errorOf(ask(manager, 0, 101)) shouldBe JsonRpcError(-32602, "exceed maximum block range 100", None)
    chain.reads.get shouldBe 0
    positions(logsOf(ask(manager, 0, 100))) shouldBe allOf(0, 100)
  }

  it should "refuse more logs than max-logs, and read no further than it takes to know" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager(logLimit = 10)

    errorOf(ask(manager, 0, 1000)) shouldBe JsonRpcError(-32005, "query returned more than 10 results", None)
    chain.reads.get shouldBe 6
    logsOf(ask(manager, 0, 4)) should have size 10
  }

  it should "hand eth_getFilterChanges everything, whatever the limits" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager(blockRange = 1, logLimit = 1)
    val filter = newLogFilter(manager, 0)
    chain.head.set(1010)
    val changes = testKit.createTestProbe[FilterChanges]()
    manager ! GetFilterChanges(filter, changes.ref)

    positions(changes.expectMessageType[LogFilterChanges](30.seconds).logs) shouldBe allOf(1001, 1010)
  }

  it should "refuse a wide range with a block that is not held, and never skip it" taggedAs UnitTest in {
    val chain = new Chain
    chain.missing.set(Set(BigInt(700)))

    errorOf(ask(chain.manager(), 0, 1000)) shouldBe JsonRpcError.BlockBodyNotFound
  }

  it should "answer an internal error for a scan that fails, and give its lane back" taggedAs UnitTest in {
    val chain = new Chain
    val manager = chain.manager()
    chain.broken.set(true)
    errorOf(ask(manager, 0, 1000)) shouldBe JsonRpcError.InternalError

    chain.broken.set(false)
    positions(logsOf(ask(manager, 0, 1000))) shouldBe allOf(0, 1000)
  }
