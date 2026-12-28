package com.chipprbots.ethereum.blockchain.sync.snap.heal

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.blockchain.sync.BackgroundAudit
import com.chipprbots.ethereum.blockchain.sync.BackgroundAudit.Command
import com.chipprbots.ethereum.blockchain.sync.regular.BlockFetcher.FetchedStateNode
import com.chipprbots.ethereum.blockchain.sync.regular.StateNodeFetcher
import com.chipprbots.ethereum.db.storage.BadEntryDelete
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.RawNodeRead
import com.chipprbots.ethereum.db.storage.RepairOutcome
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.pathstate.BlockRef
import com.chipprbots.ethereum.db.storage.pathstate.PositionKey
import com.chipprbots.ethereum.db.storage.pathstate.PositionRepairFixture
import com.chipprbots.ethereum.db.storage.pathstate.PositionRepairs
import com.chipprbots.ethereum.db.storage.pathstate.StateUnavailable
import com.chipprbots.ethereum.testing.Tags.*

/** What the audit does with the answer of a repair (spec 018 C5b part 1 review): the write runs off the actor, a store
  * that has failed closed stops the audit and not the actor, and a position the anchor keeps declining is given up
  * after a bound.
  */
class BackgroundAuditRepairFlowSpec
    extends ScalaTestWithActorTestKit(
      com.typesafe.config.ConfigFactory
        .parseString("sync-dispatcher { type = Dispatcher, executor = default-executor }")
    )
    with AnyFlatSpecLike
    with Matchers
    with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(Span(10, Seconds), Span(10, Millis))

  private val settings = BackgroundAudit.Settings(readFactor = 0)

  private def serve(fetch: StateNodeFetcher.FetchStateNode, bytes: Array[Byte]): Unit =
    fetch.originalSender ! FetchedStateNode(Seq(ByteString(bytes)))

  private def statusOf(audit: ActorRef[Command]): BackgroundAudit.Status =
    val probe = createTestProbe[BackgroundAudit.Status]()
    audit ! BackgroundAudit.GetStatus(probe.ref)
    probe.receiveMessage()

  private def logsOf[T](f: => T): (T, Seq[ILoggingEvent]) =
    val logger = LoggerFactory.getLogger(BackgroundAudit.LoggerName).asInstanceOf[ch.qos.logback.classic.Logger]
    val before = logger.getLevel
    logger.setLevel(Level.INFO)
    val appender = com.chipprbots.ethereum.testing.LogCapture.open(logger.getName)
    try
      val result = f
      (result, appender.list.toArray(Array.empty[ILoggingEvent]).toSeq)
    finally
      appender.close()
      logger.setLevel(before)

  private def fetcherTo(probe: TestProbe[StateNodeFetcher.FetchStateNode]): BackgroundAudit.FetcherFactory = ctx =>
    ctx.spawn(
      Behaviors.receiveMessage[StateNodeFetcher.StateNodeFetcherCommand] {
        case fetch: StateNodeFetcher.FetchStateNode =>
          probe.ref ! fetch
          Behaviors.same
        case _ => Behaviors.same
      },
      "fake-fetcher"
    )

  // ---- by position ---------------------------------------------------------------------------------------------------

  /** The real position store, with the answer of a repair and of a delete under a spec's hand. */
  private class StubRepairs(f: PositionRepairFixture) extends PositionRepairs:
    @volatile var onRepair: () => RepairOutcome = () => RepairOutcome.Written
    val repairCalls = new AtomicInteger(0)
    override def anchor: Option[BlockRef] = f.state.anchor
    override def rawRowsAt(requests: Seq[(PositionKey, ByteString)]): Seq[RawNodeRead] = f.state.rawRowsAt(requests)
    override def repairNodeAt(position: PositionKey, expectedHash: ByteString, bytes: Array[Byte]): RepairOutcome =
      repairCalls.incrementAndGet()
      onRepair()
    override def deleteBadNodeAt(position: PositionKey, expectedHash: ByteString): BadEntryDelete =
      f.state.deleteBadNodeAt(position, expectedHash)

  private class PositionNode(f: PositionRepairFixture, ec: ExecutionContext):
    val now = new AtomicLong(1_000_000_000_000L)
    f.appState.putSnapSyncPivotBlock(5).commit()
    f.appState.snapSyncDone().commit()
    val f0 = f
    val stub = new StubRepairs(f)
    val fetches: TestProbe[StateNodeFetcher.FetchStateNode] = createTestProbe[StateNodeFetcher.FetchStateNode]()
    val (position, bytes) = f.innerRow(None)
    f.remove(position)

    def spawn(): ActorRef[Command] =
      val code = new EvmCodeStorage(f.source)
      testKit.spawn(
        BackgroundAudit(
          BackgroundAudit.Deps(
            f.appState,
            new SnapSyncProgressStorage(f.source),
            stub,
            code,
            new BackgroundAudit.PositionReader(_ => Some(now.get / 1000), stub, code),
            fetcherTo(fetches),
            nowMillis = () => now.addAndGet(1500),
            readEc = Some(ec),
            settings = settings
          )
        )
      )

  it should "run a repair off the actor: the audit still answers while it waits for a head move" taggedAs UnitTest in {
    val pool = Executors.newFixedThreadPool(2)
    try
      val n = new PositionNode(new PositionRepairFixture, ExecutionContext.fromExecutor(pool))
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      n.stub.onRepair = () =>
        entered.countDown()
        release.await(10, TimeUnit.SECONDS) shouldBe true
        RepairOutcome.Written
      val audit = n.spawn()
      serve(n.fetches.expectMessageType[StateNodeFetcher.FetchStateNode], n.bytes)
      entered.await(10, TimeUnit.SECONDS) shouldBe true
      // The write is held; an actor that made it itself could not answer.
      val held = statusOf(audit)
      held.fetching should not be empty
      held.counters.repaired shouldBe 0L
      release.countDown()
      eventually(statusOf(audit).counters.repaired shouldBe 1L)
      testKit.stop(audit)
    finally pool.shutdownNow()
  }

  it should "stop itself, logged, when the store has failed closed, and not kill the actor with the throw" taggedAs UnitTest in {
    val n = new PositionNode(new PositionRepairFixture, ExecutionContext.parasitic)
    n.stub.onRepair = () => throw new StateUnavailable("this node's state takes no write")
    val (_, events) = logsOf {
      val audit = n.spawn()
      serve(n.fetches.expectMessageType[StateNodeFetcher.FetchStateNode], n.bytes)
      // A throw out of the actor would restart it under its supervisor: it would not terminate.
      createTestProbe().expectTerminated(audit, 10.seconds)
    }
    val refused = events.filter(e => e.getLevel == Level.ERROR && e.getFormattedMessage.contains("refused"))
    refused should have size 1
    refused.head.getFormattedMessage should include("this node's state takes no write")
    n.f0.appState.getSnapAuditCleanAnchor() shouldBe None
  }

  it should "give a position up as unresolved after a bounded number of declines, and end the pass" taggedAs UnitTest in {
    val n = new PositionNode(new PositionRepairFixture, ExecutionContext.parasitic)
    // The anchor's root never agrees with the walk about this position: every repair is declined.
    n.stub.onRepair = () => RepairOutcome.NotReached
    val audit = n.spawn()
    (1 to 3).foreach(_ => serve(n.fetches.expectMessageType[StateNodeFetcher.FetchStateNode], n.bytes))
    val st = eventually {
      val st = statusOf(audit)
      st.waitingForNextPass shouldBe true
      st
    }
    n.stub.repairCalls.get() shouldBe 3
    st.counters.unresolved shouldBe 1L
    st.counters.moved shouldBe 3L
    n.f0.appState.getSnapAuditCleanAnchor() shouldBe None
    testKit.stop(audit)
  }
