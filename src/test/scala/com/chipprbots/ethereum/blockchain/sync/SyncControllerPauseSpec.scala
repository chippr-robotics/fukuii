package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.ExplicitlyTriggeredScheduler
import org.apache.pekko.testkit.TestActorRef
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.LongPatience
import com.chipprbots.ethereum.Mocks
import com.chipprbots.ethereum.blockchain.sync.regular.ImportLock
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.consensus.mining.TestMining
import com.chipprbots.ethereum.consensus.validators.Validators
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.VMImpl
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** Spec 023 S5b-1: SyncController's pause and resume, the mechanism the fence (S5b-4) uses. A pause stops everything
  * the controller runs and is answered only once nothing of the sync can write or import any more; a resume starts the
  * sync again from idle, without the first start's one-shot overrides.
  *
  * The work a pause waits for is held by the test (the import lock, the off-actor write counter, the checkpoint
  * client): latches and promises, no sleeps.
  */
class SyncControllerPauseSpec extends AnyFlatSpec with Matchers with Eventually with LongPatience:

  "SyncController's pause" should "be answered only once the import under way has ended" taggedAs (
    UnitTest,
    SyncTest
  ) in withSetup() { setup =>
    import setup.*
    startRegularSync()
    // an import under way holds the import lock to its end, as BlockImporter's does
    val importEnds = Promise[Unit]()
    holdImportLock(importEnds)

    val pauser = TestProbe()
    syncController ! wrap(SyncProtocol.Pause(pauser.ref.toTyped))
    eventually {
      someTimePasses()
      regularSyncChildren shouldBe empty
    }
    pauser.expectNoMessage(300.millis)

    importEnds.success(())
    pauser.expectMsg(SyncProtocol.Paused)
  }

  it should "start no import while paused, and keep answering GetStatus as syncing" taggedAs (
    UnitTest,
    SyncTest
  ) in withSetup() { setup =>
    import setup.*
    startRegularSync()
    pause()
    syncController.children shouldBe empty
    val bestBefore = appState.getBestBlockNumber()

    // what would start a sync or an import while running starts nothing while paused
    syncController ! wrap(SyncProtocol.Start)
    syncController ! wrap(
      SyncProtocol.MinedBlock(Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body))
    )
    syncController ! wrap(SyncProtocol.RegularSyncStuck(BigInt(500), "deadbeef"))
    (1 to 3).foreach(_ => someTimePasses())
    syncController.children shouldBe empty
    appState.getBestBlockNumber() shouldBe bestBefore
    // nothing holds the import lock: a pause leaves no import behind it
    importLock.heldBy shouldBe None
    importLock.waiting shouldBe 0

    expectSyncing()
    // a second pause is answered at once
    pause()
  }

  "SyncController's resume" should "start the sync again after a pause, and import again" taggedAs (
    UnitTest,
    SyncTest
  ) in withSetup() { setup =>
    import setup.*
    val first = startRegularSync()
    pause()
    resume()
    val second = regularSyncChild()
    second should not be first
    // a second resume is answered at once and starts nothing more
    resume()
    regularSyncChild() shouldBe second
  }

  it should "start a controller that was never started" taggedAs (UnitTest, SyncTest) in withSetup() { setup =>
    import setup.*
    syncController.children shouldBe empty
    resume()
    regularSyncChild()
  }

  it should "start, at the resume, a controller paused before it was ever started" taggedAs (
    UnitTest,
    SyncTest
  ) in withSetup() { setup =>
    import setup.*
    pause()
    syncController ! wrap(SyncProtocol.Start)
    (1 to 2).foreach(_ => someTimePasses())
    syncController.children shouldBe empty
    resume()
    regularSyncChild()
  }

  "A pause during a SNAP sync" should "stop the SNAP sync and be answered only after it has terminated and its writes have returned" taggedAs (
    UnitTest,
    SyncTest
  ) in withSetup(doSnapSync = true) { setup =>
    import setup.*
    syncController ! wrap(SyncProtocol.Start)
    val snap = awaitSnapStarted()
    val watcher = TestProbe()
    watcher.watch(snap)
    // a healed-node flush under way off the SNAP sync's threads
    val flushRuns = new java.util.concurrent.CountDownLatch(1)
    val flushEnds = new java.util.concurrent.CountDownLatch(1)
    val flush = offActorWrites.run {
      flushRuns.countDown()
      flushEnds.await(60, java.util.concurrent.TimeUnit.SECONDS)
    }(using scala.concurrent.ExecutionContext.global)
    flushRuns.await()

    val pauser = TestProbe()
    syncController ! wrap(SyncProtocol.Pause(pauser.ref.toTyped))
    watcher.expectTerminated(snap)
    pauser.expectNoMessage(300.millis)

    flushEnds.countDown()
    Await.result(flush, 10.seconds) shouldBe true
    pauser.expectMsg(SyncProtocol.Paused)
    syncController.children shouldBe empty
    expectSyncing()
  }

  it should "not give the state up for a verdict told while paused" taggedAs (UnitTest, SyncTest) in withSetup() {
    setup =>
      import setup.*
      val port = new CountingEscalationPort
      stateEscalation = Some(port)
      startRegularSync()
      pause()

      syncController ! wrap(
        SyncProtocol.StateEscalationRequested(
          EscalationWatch.Request(
            com.chipprbots.ethereum.db.storage.pathstate.EscalationKind.Unreachable,
            None,
            None,
            "the heavier branch [4001-4050] cannot be reached"
          )
        )
      )
      (1 to 3).foreach(_ => someTimePasses())
      port.asked.get() shouldBe 0
      port.clears.get() shouldBe 0
      port.branchRetryClears.get() shouldBe 0
      syncController.children shouldBe empty
  }

  it should "not apply -Dfukuii.snap.clearDoneOnStart again at the resume" taggedAs (UnitTest, SyncTest) in withSetup(
    doSnapSync = true
  ) { setup =>
    import setup.*
    val key = "fukuii.snap.clearDoneOnStart"
    val before = Option(System.getProperty(key))
    System.setProperty(key, "true")
    try
      appState.snapSyncDone().commit()
      syncController ! wrap(SyncProtocol.Start)
      awaitSnapStarted()
      withClue("the first start applies it: ")(appState.isSnapSyncDone() shouldBe false)
      pause()

      // the SNAP sync finished before the fence (as far as the store says)
      appState.snapSyncDone().commit()
      resume()
      eventually {
        someTimePasses()
        syncController.children should not be empty
      }
      withClue("a resume is no new start: ")(appState.isSnapSyncDone() shouldBe true)
    finally before.fold(System.clearProperty(key))(System.setProperty(key, _): Unit)
  }

  "A pause during a checkpoint import" should "be answered when the import ends, with no sync started after it" taggedAs (
    UnitTest,
    SyncTest
  ) in {
    val onTheClient = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    val setup = new Setup(doSnapSync = true, checkpointUrl = Some("https://checkpoint.invalid/archive"))
    setup.checkpointHttpClient = () =>
      onTheClient.countDown()
      release.await(60, java.util.concurrent.TimeUnit.SECONDS)
      Left("no client in this test")
    try
      import setup.*
      syncController ! wrap(SyncProtocol.Start)
      onTheClient.await()

      val pauser = TestProbe()
      syncController ! wrap(SyncProtocol.Pause(pauser.ref.toTyped))
      pauser.expectNoMessage(300.millis)
      expectSyncing()

      release.countDown()
      pauser.expectMsg(SyncProtocol.Paused)
      (1 to 3).foreach(_ => someTimePasses())
      withClue("the start went straight to paused: ")(syncController.children shouldBe empty)

      // and the resume starts the sync, without the checkpoint import again
      resume()
      awaitSnapStarted()
    finally
      release.countDown()
      setup.cleanup()
  }

  // ---- fixture -----------------------------------------------------------------------------------------------------

  private def wrap(m: SyncProtocol.SyncProtocolMsg): SyncController.WrappedSyncProtocol =
    SyncController.WrappedSyncProtocol(m)

  /** Counts what the controller asks of the state escalation; the handler would give the state up every time. */
  private class CountingEscalationPort extends SyncController.StateEscalationPort:
    import com.chipprbots.ethereum.db.storage.pathstate.EscalationKind
    import com.chipprbots.ethereum.db.storage.pathstate.GivenUpBranch
    import com.chipprbots.ethereum.db.storage.pathstate.StateEscalation
    val asked = new java.util.concurrent.atomic.AtomicInteger(0)
    val clears = new java.util.concurrent.atomic.AtomicInteger(0)
    val branchRetryClears = new java.util.concurrent.atomic.AtomicInteger(0)
    private val record =
      StateEscalation(1763236800000L, EscalationKind.Unreachable, ByteString(Array.fill[Byte](32)(0x21)), 4001)
    def decide(request: EscalationWatch.Request, nowMillis: Long): EscalationHandler.Outcome =
      asked.incrementAndGet()
      EscalationHandler.Outcome.Escalate(
        record,
        Some(GivenUpBranch(4001, record.headHash)),
        "a branch cannot be reached"
      )
    def clear(record: StateEscalation, givenUpFor: Option[GivenUpBranch]): Boolean =
      clears.incrementAndGet()
      true
    def escalated(kind: EscalationKind): Unit = ()
    def regularSyncStarted(): Unit = ()
    def clearRefused(): Unit = ()
    def clearForBranchRetry(): Boolean =
      branchRetryClears.incrementAndGet()
      true

  class Setup(doSnapSync: Boolean = false, checkpointUrl: Option[String] = None)
      extends EphemBlockchainTestSetup
      with TestSyncPeers
      with TestSyncConfig:

    implicit override lazy val system: ActorSystem =
      ActorSystem("SyncControllerPauseSpec_System", ConfigFactory.load("explicit-scheduler"))

    override lazy val vm: VMImpl = new VMImpl
    override lazy val validators: Validators = new Mocks.MockValidatorsAlwaysSucceed
    override lazy val mining: TestMining = buildTestMining().withValidators(validators)

    override def defaultSyncConfig: SyncConfig = super.defaultSyncConfig.copy(
      doSnapSync = doSnapSync,
      checkpointSyncUrl = checkpointUrl,
      branchResolutionRequestSize = 30,
      checkForNewBlockInterval = 1.second,
      blockHeadersPerRequest = 10,
      blockBodiesPerRequest = 10,
      peersScanInterval = 1.second,
      redownloadMissingStateNodes = false,
      blacklistDuration = 1.second,
      peerResponseTimeout = 2.seconds
    )

    val networkPeerManager: TestProbe = TestProbe()
    val peerMessageBus: TypedActorRef[PeerEventBusActor.Command] =
      system.spawn(PeerEventBusActor.behavior(), "peer-event-bus")
    val pendingTransactionsManager: TestProbe = TestProbe()
    val ommersPool: TestProbe = TestProbe()
    val blacklist: CacheBasedBlacklist = CacheBasedBlacklist.empty(100)

    /** The node's import lock and off-actor write counter, held by the tests as an import or a flush under way. */
    val importLock: ImportLock = ImportLock()
    val offActorWrites: OffActorWrites = new OffActorWrites

    var stateEscalation: Option[SyncController.StateEscalationPort] = None
    var checkpointHttpClient: () => Either[String, java.net.http.HttpClient] =
      () => Right(com.chipprbots.ethereum.blockchain.checkpoint.CheckpointDownloader.defaultHttpClient)

    lazy val blockTopic: org.apache.pekko.actor.typed.ActorRef[
      org.apache.pekko.actor.typed.pubsub.Topic.Command[com.chipprbots.ethereum.jsonrpc.NewBlockImported]
    ] = system.spawn(
      org.apache.pekko.actor.typed.pubsub.Topic[com.chipprbots.ethereum.jsonrpc.NewBlockImported](
        "block-imported-topic"
      ),
      "block-imported-topic"
    )

    // As SyncControllerSpec: spawned through PropsAdapter, so that `children` can be inspected.
    lazy val syncController: TestActorRef[Nothing] = TestActorRef(
      org.apache.pekko.actor.typed.scaladsl.adapter.PropsAdapter(
        SyncController(
          blockchain,
          blockchainReader,
          blockchainWriter,
          storagesInstance.storages.appStateStorage,
          storagesInstance.storages.evmCodeStorage,
          storagesInstance.storages.stateStorage,
          storagesInstance.storages.flatSlotStorage,
          storagesInstance.storages.fastSyncStateStorage,
          consensusAdapter,
          validators,
          peerMessageBus,
          pendingTransactionsManager.ref
            .toTyped[com.chipprbots.ethereum.transactions.PendingTransactionsManager.Command],
          blockTopic,
          ommersPool.ref,
          networkPeerManager.ref,
          blacklist,
          syncConfig,
          this,
          externalSchedulerOpt = Some(system.scheduler),
          backgroundAuditEnabled = false,
          chainWeightReconcileOn = false,
          stateEscalation = stateEscalation,
          checkpointHttpClient = checkpointHttpClient,
          importLock = importLock,
          offActorWrites = offActorWrites
        )
      )
    )

    def appState: com.chipprbots.ethereum.db.storage.AppStateStorage = storagesInstance.storages.appStateStorage

    blockchainWriter.storeChainWeight(Fixtures.Blocks.Genesis.header.parentHash, ChainWeight.zero).commit()

    private def testScheduler = system.scheduler.asInstanceOf[ExplicitlyTriggeredScheduler]

    def someTimePasses(): Unit = testScheduler.timePasses(3000.millis)

    def regularSyncChildren: Set[String] =
      syncController.children.map(_.path.name).filter(_.startsWith("regular-sync-")).toSet

    /** The regular-sync child running now (the latest generation). */
    def regularSyncChild(): String =
      eventually {
        someTimePasses()
        regularSyncChildren.maxBy(_.stripPrefix("regular-sync-").toIntOption.getOrElse(-1))
      }

    /** Starts the controller into regular sync (SNAP off, nothing to recover): the regular-sync child's name. */
    def startRegularSync(): String =
      syncController ! wrap(SyncProtocol.Start)
      regularSyncChild()

    /** The latest SNAP sync child, once it answers. */
    def awaitSnapStarted(): org.apache.pekko.actor.ActorRef =
      val snapSync = eventually {
        someTimePasses()
        syncController.children
          .filter(_.path.name.startsWith("snap-sync-"))
          .maxBy(_.path.name.stripPrefix("snap-sync-").toLong)
      }
      val progress = TestProbe()
      snapSync.toTyped[SNAPSyncController.Command] ! SNAPSyncController.GetProgress(progress.ref.toTyped)
      progress.expectMsgType[com.chipprbots.ethereum.blockchain.sync.snap.SyncProgress]
      snapSync

    /** Holds the import lock as an import under way would, until `ends` completes; returns once it is held. */
    def holdImportLock(ends: Promise[Unit]): Unit =
      val held = new java.util.concurrent.CountDownLatch(1)
      val _ = importLock
        .guardAs("a test's import")(IO(held.countDown()) >> IO.fromFuture(IO(ends.future)))
        .unsafeToFuture()(using IORuntime.global)
      held.await()

    def pause(): Unit =
      val pauser = TestProbe()
      syncController ! wrap(SyncProtocol.Pause(pauser.ref.toTyped))
      pauser.expectMsg(SyncProtocol.Paused): Unit

    def resume(): Unit =
      val resumer = TestProbe()
      syncController ! wrap(SyncProtocol.Resume(resumer.ref.toTyped))
      resumer.expectMsg(SyncProtocol.Resumed): Unit

    def expectSyncing(): Unit =
      val asker = TestProbe()
      syncController ! wrap(SyncProtocol.GetStatus(asker.ref.toTyped[SyncProtocol.Status]))
      asker.expectMsgType[SyncProtocol.Status.Syncing]: Unit

    def cleanup(): Unit =
      Await.result(system.terminate(), 10.seconds): Unit

  private def withSetup(doSnapSync: Boolean = false)(test: Setup => Any): Unit =
    val setup = new Setup(doSnapSync)
    try test(setup)
    finally setup.cleanup()
