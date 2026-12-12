package com.chipprbots.ethereum.blockchain.sync.regular

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.Deferred
import cats.effect.IO

import scala.concurrent.Future
import scala.concurrent.duration.*

import org.scalamock.scalatest.AsyncMockFactory
import org.scalatest.Assertion
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.WordSpecBase
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.SyncConfig
import com.chipprbots.ethereum.utils.FenceSignal

/** Spec 023 S5b-2 (B-828, forge): the import sink refuses a sealed block while the node is fenced. Every producer's
  * block (the built-in and mocked miners, `eth_submitWork`, stratum) reaches `BlockImporter.MinedBlock`; while the
  * fence is up it is dropped there, said at WARN and counted under `regularsync.mined.dropped.total{reason=fenced}`,
  * and never kept: not imported, not stashed for after the unfence. With the fence down a mined block is imported as
  * before.
  */
class BlockImporterFenceSpec extends WordSpecBase with Matchers with AsyncMockFactory with RegularSyncFixtures:

  def sync[T <: RegularSyncFixture](test: => T): Future[Assertion] =
    import scala.concurrent.ExecutionContext.Implicits.global
    Future {
      val fixture = test
      try succeed
      finally fixture.shutdownFixture()
    }

  class FenceFixture extends RegularSyncFixture:

    override lazy val syncConfig: SyncConfig = defaultSyncConfig.copy(syncRetryInterval = 1.hour)

    val fence: FenceSignal = new FenceSignal

    def spawnImporter(fetcher: TestProbe, name: String): TypedActorRef[BlockImporter.Command] =
      testKit.spawn(
        BlockImporter.apply(
          fetcher.ref.toTyped[BlockFetcher.FetchCommand],
          consensusAdapter,
          blockchainReader,
          blockchainWriter,
          stateStorage,
          evmCodeStorage,
          branchResolution,
          syncConfig,
          ommersPool.ref.toTyped[com.chipprbots.ethereum.ommers.OmmersPool.Command],
          TestProbe().ref,
          pendingTransactionsManager.ref
            .toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
          blockTopic,
          TestProbe().ref,
          peerEventBus.ref,
          networkPeerManager.ref,
          blockchain,
          blacklist,
          this,
          exhausts = exhausts,
          importLock = importLock,
          fence = fence
        ),
        name
      )

    def mined(tag: String): Block =
      val own = testBlocks.head
      own.copy(header = own.header.copy(extraData = ByteString(tag)))

    // the counter is the process's: a suite run alongside may count too, so it is checked to have grown, and the block's
    // own fate by didTryToImportBlock
    def fencedDrops: Double = RegularSyncMetrics.minedBlocksDropped(RegularSyncMetrics.MinedDroppedFenced)

  "BlockImporter, while the node is fenced" should {

    "refuse a sealed block, count it under reason fenced, never import it, and import one after the unfence" taggedAs (
      UnitTest,
      SyncTest
    ) in sync(
      new FenceFixture:
        val fetcher: TestProbe = TestProbe("fenced-fetcher")
        val importer: TypedActorRef[BlockImporter.Command] = spawnImporter(fetcher, "fenced-importer")
        fetcher.expectMsgClass(10.seconds, classOf[BlockFetcher.Start])

        fence.raise() shouldBe true
        val refused: Block = mined("fenced")
        val before: Double = fencedDrops
        importer ! BlockImporter.MinedBlock(refused)
        awaitCond(fencedDrops >= before + 1, 10.seconds)
        didTryToImportBlock(_ == refused) shouldBe false

        // the fence lowered: a mined block is imported as it always was, and the refused one is not given back
        fence.lower() shouldBe true
        val accepted: Block = mined("unfenced")
        importer ! BlockImporter.MinedBlock(accepted)
        awaitCond(didTryToImportBlock(_ == accepted), 10.seconds)
        didTryToImportBlock(_ == refused) shouldBe false
        fencedDrops should be >= (before + 1)
        testKit.stop(importer)
    )

    "refuse a sealed block while it waits for the import lock to start, and keep only the ones that came unfenced" taggedAs (
      UnitTest,
      SyncTest
    ) in sync(
      new FenceFixture:
        // an import a stopped importer left running holds the lock: the new importer waits in `starting`
        val held = new CountDownLatch(1)
        val release: Deferred[IO, Unit] = Deferred.unsafe[IO, Unit]
        importLock.guard(IO(held.countDown()) *> release.get).unsafeRunAndForget()(using ioRuntime)
        held.await(10, TimeUnit.SECONDS) shouldBe true
        val fetcher: TestProbe = TestProbe("starting-fetcher")
        val importer: TypedActorRef[BlockImporter.Command] = spawnImporter(fetcher, "starting-importer")

        fence.raise() shouldBe true
        val refused: Block = mined("fenced-at-start")
        val before: Double = fencedDrops
        importer ! BlockImporter.MinedBlock(refused)
        awaitCond(fencedDrops >= before + 1, 10.seconds)

        fence.lower() shouldBe true
        val kept: Block = mined("kept-at-start")
        importer ! BlockImporter.MinedBlock(kept)

        release.complete(()).unsafeRunSync()(using ioRuntime)
        fetcher.expectMsgClass(10.seconds, classOf[BlockFetcher.Start])
        awaitCond(didTryToImportBlock(_ == kept), 10.seconds)
        didTryToImportBlock(_ == refused) shouldBe false
        fencedDrops should be >= (before + 1)
        testKit.stop(importer)
    )
  }
