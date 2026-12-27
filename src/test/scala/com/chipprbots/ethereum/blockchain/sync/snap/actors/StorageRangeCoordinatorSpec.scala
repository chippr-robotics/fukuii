package com.chipprbots.ethereum.blockchain.sync.snap.actors

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Span

import com.chipprbots.ethereum.blockchain.sync.OffActorWrites
import com.chipprbots.ethereum.blockchain.sync.snap.*
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Command
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.p2p.messages.SNAP.GetStorageRanges.GetStorageRangesEnc
import com.chipprbots.ethereum.network.p2p.messages.SNAP.StorageRanges
import com.chipprbots.ethereum.testing.PeerTestHelpers
import com.chipprbots.ethereum.testing.Tags.*

class StorageRangeCoordinatorSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem
  private val statusProbe = testKit.createTestProbe[StorageRangeCoordinator.SyncStatistics]()

  // StorageRangeCoordinator is a Typed actor (Group S3). These tests run in a Classic ActorSystem so they can keep
  // the established `system.actorOf` / `expectMsg` machinery; the coordinator is spawned through PropsAdapter to
  // bridge the Classic system to the Typed Behavior. Mirrors the `.props(...)` factory the actor previously exposed.
  private def srcProps(
      stateRoot: ByteString,
      networkPeerManager: org.apache.pekko.actor.typed.ActorRef[NetworkPeerManagerActor.Command],
      requestTracker: SNAPRequestTracker,
      flatSlotStorage: FlatSlotStorage,
      maxAccountsPerBatch: Int,
      maxInFlightRequests: Int,
      requestTimeout: FiniteDuration,
      snapSyncController: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      initialMaxInFlightPerPeer: Int = 5,
      backpressureHighWatermark: Int = 100000,
      backpressureLowWatermark: Int = 50000,
      deferredMerkleization: Boolean = true, // the coordinator's own default, which no production config uses
      recordStorageDone: Boolean = false,
      recordExcluded: Boolean = false
  ): org.apache.pekko.actor.typed.ActorRef[StorageRangeCoordinator.Command] =
    testKit.spawn(
      StorageRangeCoordinator(
        stateRoot = stateRoot,
        networkPeerManager = networkPeerManager,
        requestTracker = requestTracker,
        maxAccountsPerBatch = maxAccountsPerBatch,
        maxInFlightRequests = maxInFlightRequests,
        requestTimeout = requestTimeout,
        snapSyncController = snapSyncController,
        initialMaxInFlightPerPeer = initialMaxInFlightPerPeer,
        backpressureHighWatermark = backpressureHighWatermark,
        backpressureLowWatermark = backpressureLowWatermark,
        stateIngest = ingestOver(flatSlotStorage),
        deferredMerkleization = deferredMerkleization,
        recordStorageDone = recordStorageDone,
        recordExcluded = recordExcluded
      )
    )

  // spec 022 T033: where the coordinator records what it leaves incomplete. Shared by the spec's tests, whose account
  // hashes are unique.
  final private class SyncFailingDataSource extends EphemDataSource(Map.empty):
    @volatile var failSync: Boolean = false
    @volatile var syncs: Int = 0
    override def updateSync(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
      if failSync then throw new java.io.IOException("synthetic excluded-set write failure")
      syncs += 1
      super.updateSync(updates)
  private val progressSource = new SyncFailingDataSource
  // The app-state store a test points at a task file; none means the coordinator may not read it.
  private var taskFilePointer: Option[AppStateStorage] = None
  private val progressStore = new SnapSyncProgressStorage(progressSource)

  private def excluded(account: ByteString): Option[com.chipprbots.ethereum.db.storage.ExcludedAccount] =
    progressStore.excludedPage(None, 100000).find(_.subject == account)

  // The coordinator's StateIngest (spec 016 C-S2, C-S3): the coordinator reads only
  // `pathNodes` (a store of its own) and `flatSlots` (the test's flat-slot store) from it; every other member throws.
  private def ingestOver(flatSlotStore: FlatSlotStorage): StateIngest =
    new StateIngest:
      def appState: AppStateStorage = taskFilePointer.getOrElse(notReached("appState"))
      def flatSlots: FlatSlotStorage = flatSlotStore
      val pathNodes: Option[PathNodeStorage] = Some(new PathNodeStorage(EphemDataSource()))
      def bytecode: EvmCodeStorage = notReached("bytecode")
      def chainReader: BlockchainReader = notReached("chainReader")
      def chainWriter: BlockchainWriter = notReached("chainWriter")
      def durability: StateIngest.Durability = StateIngest.Durability.Default
      def snapProgress: SnapSyncProgressStorage = progressStore
      def storageDone: SnapStorageDoneStorage = notReached("storageDone")
      def bfsQueue: Option[BfsQueueStorage] = notReached("bfsQueue")
      def writes: OffActorWrites = OffActorWrites.Unwatched

  private def notReached(member: String): Nothing =
    throw new UnsupportedOperationException(s"StorageRangeCoordinator read StateIngest.$member")

  // Typed `StorageGetProgress` carries a `replyTo: ActorRef[SyncStatistics]`. In these Classic tests the reply target
  // is the test actor (ImplicitSender); adapt it to a typed ref so the coordinator can reply.
  private def getProgress: StorageRangeCoordinator.StorageGetProgress =
    StorageRangeCoordinator.StorageGetProgress(statusProbe.ref)

  // White-box helper: build the `StorageRangeCoordinatorImpl` directly through a synchronous `BehaviorTestKit`,
  // capturing the Impl instance so tests can drive `private[actors]` accumulator/counter logic in isolation (the
  // Typed coordinator has no `.underlyingActor`). `kit.run(msg)` processes a Command synchronously on the same Impl.
  // `flatBatchEcOverride` defaults to `Some(parasitic)` because `StorageRangeCoordinatorImpl` evaluates
  // `flatBatchEc` eagerly in its constructor; under BehaviorTestKit `context.system.classicSystem` is unavailable,
  // so the production `storage-writer-dispatcher` lookup must never be reached. Parasitic also keeps any flush the
  // test does trigger synchronous (see `newCoordWithFlatBatch`).
  private def newImpl(
      stateRoot: ByteString,
      flatSlotStorage: FlatSlotStorage,
      snapSyncControllerRef: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      flatBatchEntryThreshold: Int = 1000,
      flatBatchEcOverride: Option[scala.concurrent.ExecutionContext] = Some(
        scala.concurrent.ExecutionContext.parasitic
      ),
      maxAccountsPerBatch: Int = 8,
      maxInFlightRequests: Int = 8,
      backpressureHighWatermark: Int = 100000,
      backpressureLowWatermark: Int = 50000,
      // Defaults to the constructor's own default (true) to keep every EXISTING caller of newImpl
      // unchanged. Tests that need to inspect `pendingAccountTries` (the ordering-gate tests) must
      // pass `false` explicitly — with deferred merkleization on, applyReadyStorageChunk never
      // builds a trie at all (flat-slot writes only).
      deferredMerkleization: Boolean = true,
      recordStorageDone: Boolean = false,
      requestTimeout: FiniteDuration = 30.seconds,
      recordExcluded: Boolean = true,
      restartedIncarnation: Boolean = false
  ): (StorageRangeCoordinatorImpl, BehaviorTestKit[StorageRangeCoordinator.Command]) =
    var captured: StorageRangeCoordinatorImpl = null
    val behavior = Behaviors.setup[StorageRangeCoordinator.Command] { ctx =>
      Behaviors.withTimers { timers =>
        captured = new StorageRangeCoordinatorImpl(
          ctx,
          timers,
          initialStateRoot = stateRoot,
          networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]().ref,
          requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
          maxAccountsPerBatch = maxAccountsPerBatch,
          maxInFlightRequests = maxInFlightRequests,
          requestTimeout = requestTimeout,
          snapSyncController = snapSyncControllerRef,
          flatBatchEntryThreshold = flatBatchEntryThreshold,
          flatBatchEcOverride = flatBatchEcOverride,
          backpressureHighWatermark = backpressureHighWatermark,
          backpressureLowWatermark = backpressureLowWatermark,
          deferredMerkleization = deferredMerkleization,
          stateIngest = ingestOver(flatSlotStorage),
          recordStorageDone = recordStorageDone,
          recordExcluded = recordExcluded,
          restartedIncarnation = restartedIncarnation
        )
        captured.start()
      }
    }
    val kit = BehaviorTestKit(behavior)
    (captured, kit)

  "StorageRangeCoordinator" should "initialize correctly" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator should not be null
  }

  it should "handle peer availability" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val peerProbe = testKit.createTestProbe[Any]()

    val peer = PeerTestHelpers.createTestPeer("test-peer", peerProbe.ref.toClassic)

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.StoragePeerAvailable(peer)

    // Should handle peer availability (may or may not send request depending on tasks)
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]
  }

  it should "handle task completion" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StorageTaskComplete(BigInt(123), Right(10))

    // Coordinator should handle completion
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]
  }

  it should "report completion when no storage tasks" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)

    // Signal that no more tasks will arrive (sentinel pattern)
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks

    coordinator ! StorageRangeCoordinator.StorageCheckCompletion

    // Should complete immediately since no tasks and sentinel received
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
  }

  it should "handle task failures" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StorageTaskFailed(BigInt(123), "Test failure")

    // Coordinator should still be operational
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]
  }

  it should "accept AddStorageTasks and remain operational" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("test-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    val accountHash1 = kec256(ByteString("account-1"))
    val storageRoot1 = kec256(ByteString("storage-root-1"))
    val task = StorageTask.createStorageTask(accountHash1, storageRoot1)

    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task))

    // Should remain operational after adding tasks
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]
  }

  it should "accept StoragePivotRefreshed and update state root" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("old-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    val newStateRoot = kec256(ByteString("new-state-root"))
    coordinator ! StorageRangeCoordinator.StoragePivotRefreshed(newStateRoot)

    // Coordinator should still respond to progress queries after pivot refresh
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]
  }

  it should "signal StorageRangeSyncComplete to controller when NoMoreStorageTasks received with no pending tasks" taggedAs UnitTest in {
    // Verifies the sentinel pattern: when account download finishes with no storage accounts,
    // the coordinator must complete immediately on NoMoreStorageTasks + StorageCheckCompletion.
    val stateRoot = kec256(ByteString("empty-state-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
    coordinator ! StorageRangeCoordinator.StorageCheckCompletion

    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
  }

  // ── K5: Proof-of-absence (BUG fix b38050e49) ──────────────────────────────

  it should "accept proof-of-absence response (0 slots + proof) and not mark peer stateless" taggedAs UnitTest in {
    // Fix b38050e49: when a peer returns 0 slots + non-empty proof for a single-account batch, the
    // coordinator completes the task and does NOT mark the peer stateless. The peer must be immediately
    // eligible to receive the next task via dispatchIfPossible().
    //
    // This pins that liveness only. The proof here is a dummy and nothing checks one, so the response says nothing
    // about the account's storage (spec 022 T050a, H1): "A completion with no trie" below pins what it leaves behind.
    // This spec's `srcProps` runs the coordinator's default `deferredMerkleization = true`, which builds no trie.
    val stateRoot = kec256(ByteString("proof-of-absence-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val peerProbe = testKit.createTestProbe[Any]()

    val peer = PeerTestHelpers.createTestPeer("storage-peer-poa", peerProbe.ref.toClassic)

    val account1 = kec256(ByteString("account-poa-1"))
    val account2 = kec256(ByteString("account-poa-2"))
    val storageRoot = kec256(ByteString("storage-root-poa"))

    val task1 = StorageTask.createStorageTask(account1, storageRoot)
    val task2 = StorageTask.createStorageTask(account2, storageRoot)

    // maxAccountsPerBatch=1 forces single-account batches → tasks.size==1 in processStorageRanges,
    // satisfying the proof-of-absence guard (response.proof.nonEmpty && tasks.size == 1).
    // initialMaxInFlightPerPeer=1 ensures only one request is in-flight at a time so the
    // second request is sent only after the first is resolved.
    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 1,
      maxInFlightRequests = 2,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref,
      initialMaxInFlightPerPeer = 1
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task1, task2))
    coordinator ! StorageRangeCoordinator.StoragePeerAvailable(peer)

    // Coordinator dispatches task1 to peer
    val send1 = networkPeerManager.expectMessageType[NetworkPeerManagerActor.SendMessageCmd]
    val req1 = send1.message.asInstanceOf[GetStorageRangesEnc].underlyingMsg
    req1.accountHashes should have size 1
    req1.accountHashes.head shouldEqual account1

    // Inject proof-of-absence: 0 slots, 1 proof node — valid snap/1 empty-storage proof
    val dummyProofNode = ByteString(Array.fill(32)(0xab.toByte))
    coordinator ! StorageRangeCoordinator.StorageRangesResponseMsg(
      StorageRanges(req1.requestId, slots = Seq.empty, proof = Seq(dummyProofNode))
    )

    // Peer is NOT stateless — coordinator immediately pipelines task2 to the same peer
    val send2 = networkPeerManager.expectMessageType[NetworkPeerManagerActor.SendMessageCmd]
    val req2 = send2.message.asInstanceOf[GetStorageRangesEnc].underlyingMsg
    req2.accountHashes should have size 1
    req2.accountHashes.head shouldEqual account2

    // Progress is now correctly reported for the completed (proof-of-absence) account1: 1 of the
    // 2 contracts added via AddStorageTasks. Before the ordering-gate fix, handleProofOfAbsence
    // bypassed completedAccountCount entirely (see applyOrderedStorageChunk /
    // applyReadyStorageChunk in StorageRangeCoordinator.scala), so this message was silently never
    // sent for a proof-of-absence account — progress reporting under-counted completed contracts.
    snapSyncController.expectMessage(SNAPSyncController.ProgressStorageContracts(1, 2))
    // No pivot-refresh stall signal: peer served a valid proof-of-absence response.
    // Coordinator dispatches task2 immediately; no PivotStateUnservable expected.
    snapSyncController.expectNoMessage(300.millis)
  }

  // ── Category 1d: ForceCompleteStorage escape valve ─────────────────────────

  it should "signal StorageRangeSyncForceCompleted immediately on ForceCompleteStorage even with pending tasks" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("force-complete-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 4,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    // Add tasks that will not be dispatched (no peer)
    val accountHash = kec256(ByteString("account-force"))
    val storageRoot = kec256(ByteString("storage-root-force"))
    val task = StorageTask.createStorageTask(accountHash, storageRoot)
    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task))

    // Force completion without a peer — should immediately promote to healing
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage

    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
  }

  // spec 022 T061a follow-up (forge, beacon): a force-complete during the account phase, which the controller ignores
  // there, must not latch: a genuine stall after NoMoreStorageTasks has to be able to force-complete again.
  private def forceCompleteCoordinator(name: String, recordExcluded: Boolean = false) =
    val stateRoot = kec256(ByteString(s"$name-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]().ref,
      requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 4,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref,
      recordExcluded = recordExcluded
    )
    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    def task(n: Int) =
      StorageTask.createStorageTask(kec256(ByteString(s"$name-account-$n")), kec256(ByteString(s"$name-storage-$n")))
    (coordinator, snapSyncController, task)

  it should "force-complete again after NoMoreStorageTasks when an earlier force-complete ran in the account phase" taggedAs UnitTest in {
    val (coordinator, snapSyncController, task) = forceCompleteCoordinator("rearm")
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task(1)))
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage // during the account phase
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task(2))) // the account phase goes on
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage // a genuine stall after the phase switch
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
  }

  it should "stay latched when the force-complete followed NoMoreStorageTasks" taggedAs UnitTest in {
    val (coordinator, snapSyncController, task) = forceCompleteCoordinator("latched")
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task(1)))
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks // a repeat re-arms nothing
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage
    snapSyncController.expectNoMessage(300.millis)
  }

  it should "record what each force-complete abandons when it re-arms, with the excluded set on" taggedAs UnitTest in {
    val (coordinator, snapSyncController, task) = forceCompleteCoordinator("rearm-recorded", recordExcluded = true)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task(1)))
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage // during the account phase
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(task(2)))
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    excluded(task(1).accountHash) shouldBe defined
    excluded(task(2).accountHash) shouldBe defined
  }

  it should "leave the failure count alone at the end of the account phase when no force-complete ran" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("no-rearm-count-root"))
    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref
    )
    kit.run(StorageRangeCoordinator.StartStorageRangeSync(stateRoot))
    impl.consecutiveTaskFailures = 50
    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    impl.consecutiveTaskFailures shouldBe 50
  }

  it should "start the failure count again when it re-arms" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("rearm-count-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref
    )
    kit.run(StorageRangeCoordinator.StartStorageRangeSync(stateRoot))
    kit.run(StorageRangeCoordinator.ForceCompleteStorage) // during the account phase
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    impl.consecutiveTaskFailures = 100 // at the threshold when the phase switches
    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    impl.consecutiveTaskFailures shouldBe 0
  }

  // ── K5: No false stall signal when task queue is empty (BUG fix b07c363e9) ─

  it should "not emit PivotStateUnservable when no storage tasks are pending" taggedAs UnitTest in {
    // Fix b07c363e9: PivotStateUnservable must only be requested when tasks.nonEmpty.
    // During the account-range phase (before any storage tasks arrive), a StorageCheckCompletion
    // tick must be a no-op — not trigger a spurious pivot refresh that aborts the sync.
    val stateRoot = kec256(ByteString("no-stall-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val peerProbe = testKit.createTestProbe[Any]()

    val peer = PeerTestHelpers.createTestPeer("storage-peer-nostall", peerProbe.ref.toClassic)

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 1,
      maxInFlightRequests = 1,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    // Peer known but no tasks queued — simulates the window during the account-range phase
    coordinator ! StorageRangeCoordinator.StoragePeerAvailable(peer)
    // StorageCheckCompletion tick that arrives before any storage tasks
    coordinator ! StorageRangeCoordinator.StorageCheckCompletion

    // Neither PivotStateUnservable nor StorageRangeSyncComplete should be sent:
    // tasks.isEmpty → maybeRequestPivotRefresh() not called, isComplete=false (no sentinel)
    snapSyncController.expectNoMessage(300.millis)
  }

  // ── Fix 2: consecutiveTaskFailures reset on StoragePivotRefreshed ────────────
  // Verifies that a pivot refresh zeroes the consecutive failure counter, preventing
  // pivot-invalidated task failures (counted during AccountRange phase) from
  // triggering a premature ForceComplete during the subsequent ByteCode+Storage phase.
  // In Run 23 this counter reached 102-104 during AccountRange and triggered
  // StorageRangeSyncForceCompleted at 14:28:43, permanently blocking recovery.

  it should "reset consecutiveTaskFailures to 0 on StoragePivotRefreshed" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("reset-consec-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref
    )

    // Simulate failures accumulated during AccountRange phase (before storage phase begins)
    impl.consecutiveTaskFailures = 50

    val newStateRoot = kec256(ByteString("pivot-reset-root"))
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(newStateRoot))

    // BehaviorTestKit processes synchronously — counter must be 0 immediately after
    impl.consecutiveTaskFailures shouldBe 0
  }

  it should "not trigger ForceCompleteStorage when failures accumulated before a pivot are reset" taggedAs UnitTest in {
    // Regression: Run 23 had 102-104 consecutive failures from pivot-invalidated tasks.
    // The threshold is 100. Without the reset, those failures triggered ForceComplete during
    // AccountRange, permanently setting storagePhaseComplete=true before storage even started.
    // With the reset, a pivot refresh zeroes the counter so failures before and after a pivot
    // are counted independently — only a sustained run of 100 failures from one pivot epoch triggers.
    val stateRoot = kec256(ByteString("no-force-after-pivot-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref
    )

    // Accumulate 99 failures — one below the 100-failure force-complete threshold
    impl.consecutiveTaskFailures = 99

    // Pivot refresh (mirrors what happens when SNAPSyncController updates the pivot block)
    val newRoot = kec256(ByteString("mid-session-pivot"))
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(newRoot))

    // Counter is now 0. Set it to 99 again (simulating another near-threshold accumulation
    // after the pivot — still one below the threshold from this epoch).
    impl.consecutiveTaskFailures = 99

    // No ForceCompleteStorage should have been sent across either epoch
    snapSyncController.expectNoMessage(300.millis)
  }

  // ========================================
  // Flat-batch aggregator (issue #1165)
  // ========================================

  /** Helper: build the Impl synchronously (via `newImpl`/BehaviorTestKit) with an override EC and small threshold so
    * flat-batch behaviour is observable without spinning up the storage-writer-dispatcher. Returns the Impl (for
    * white-box field access), the BehaviorTestKit (for synchronous `kit.run(msg)` message processing), and the
    * controller probe.
    */
  private def newCoordWithFlatBatch(
      flatSlotStorage: FlatSlotStorage,
      threshold: Int,
      stateRootArg: ByteString = kec256(ByteString("flat-batch-test-root"))
  ): (
      StorageRangeCoordinatorImpl,
      BehaviorTestKit[StorageRangeCoordinator.Command],
      org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe[SNAPSyncController.Command]
  ) =
    val controller = testKit.createTestProbe[SNAPSyncController.Command]()
    // `parasitic` runs the flush Future + its onComplete callback inline, so the resulting
    // `FlatBatchFlushComplete` is already in the BehaviorTestKit self-inbox when the staging call returns.
    // `kit.runOne()` then processes it synchronously (decrementing inFlightFlatBatches).
    val (impl, kit) = newImpl(
      stateRoot = stateRootArg,
      flatSlotStorage = flatSlotStorage,
      snapSyncControllerRef = controller.ref,
      flatBatchEntryThreshold = threshold,
      flatBatchEcOverride = Some(scala.concurrent.ExecutionContext.parasitic)
    )
    (impl, kit, controller)

  /** Helper: synthesize an account-hash + slots payload of `slotsPerAccount` entries. */
  private def fakeContract(
      seed: Int,
      slotsPerAccount: Int
  ): (ByteString, mutable.ArrayBuffer[(ByteString, ByteString)]) =
    val accountHash = kec256(ByteString(s"acct-$seed"))
    val slots = mutable.ArrayBuffer.empty[(ByteString, ByteString)]
    var i = 0
    while i < slotsPerAccount do
      val slotHash = kec256(ByteString(s"slot-$seed-$i"))
      val slotValue = ByteString(s"value-$seed-$i".getBytes)
      slots += ((slotHash, slotValue))
      i += 1
    (accountHash, slots)

  // Drain all self-sent Commands sitting in the BehaviorTestKit's self-inbox (e.g. FlatBatchFlushComplete
  // produced by the parasitic flush, plus chained StorageCheckCompletion ticks), processing each on the Impl.
  private def drainSelf(kit: BehaviorTestKit[StorageRangeCoordinator.Command]): Unit =
    while kit.selfInbox().hasMessages do kit.runOne()

  it should "buffer small-contract slots in the accumulator without immediate commit" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, _, _) = newCoordWithFlatBatch(flatSlots, threshold = 100)

    val (accountHash, slots) = fakeContract(seed = 1, slotsPerAccount = 3)
    impl.stageFlatSlotChunk(accountHash, slots.toSeq)

    impl.pendingFlatBatchEntries shouldBe 3
    impl.pendingFlatBatchAccounts.size shouldBe 1
    impl.inFlightFlatBatches shouldBe 0

    // Nothing was committed — FlatSlotStorage is still empty for our keys.
    flatSlots.getSlot(accountHash, slots.head._1) shouldBe None
  }

  it should "flush exactly once when the threshold is crossed and persist all buffered slots" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, kit, _) = newCoordWithFlatBatch(flatSlots, threshold = 5)

    // Three contracts, 2 slots each = 6 total slots, crossing the 5-entry threshold.
    val contracts = (1 to 3).map(i => fakeContract(seed = i, slotsPerAccount = 2))
    contracts.foreach { case (h, s) => impl.stageFlatSlotChunk(h, s.toSeq) }

    // The parasitic flush already persisted the batch and enqueued FlatBatchFlushComplete; drain it.
    drainSelf(kit)
    impl.inFlightFlatBatches shouldBe 0

    // After flush, all 6 slots are durable.
    contracts.foreach { case (accountHash, slots) =>
      slots.foreach { case (slotHash, value) =>
        flatSlots.getSlot(accountHash, slotHash) shouldBe Some(value)
      }
    }

    // Accumulator was reset.
    impl.pendingFlatBatchAccounts shouldBe empty
    impl.pendingFlatBatchEntries shouldBe 0
  }

  it should "not trigger a flush when accumulator stays below threshold" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, _, _) = newCoordWithFlatBatch(flatSlots, threshold = 1000)

    val (accountHash, slots) = fakeContract(seed = 42, slotsPerAccount = 50)
    impl.stageFlatSlotChunk(accountHash, slots.toSeq)

    impl.pendingFlatBatchEntries shouldBe 50
    impl.inFlightFlatBatches shouldBe 0
    flatSlots.getSlot(accountHash, slots.head._1) shouldBe None
  }

  it should "flush remaining accumulator on ForceCompleteStorage" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, kit, controller) = newCoordWithFlatBatch(flatSlots, threshold = 1000)

    val (accountHash, slots) = fakeContract(seed = 99, slotsPerAccount = 4)
    impl.stageFlatSlotChunk(accountHash, slots.toSeq)
    impl.pendingFlatBatchEntries shouldBe 4

    kit.run(StorageRangeCoordinator.ForceCompleteStorage)

    drainSelf(kit)
    impl.inFlightFlatBatches shouldBe 0
    slots.foreach { case (slotHash, value) =>
      flatSlots.getSlot(accountHash, slotHash) shouldBe Some(value)
    }
    controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
  }

  it should "drop bookkeeping for FlatBatchFlushComplete from a stale state root" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, kit, _) = newCoordWithFlatBatch(flatSlots, threshold = 1000)

    impl.inFlightFlatBatches = 1
    val staleRoot = kec256(ByteString("a-stale-root"))

    kit.run(StorageRangeCoordinator.FlatBatchFlushComplete(staleRoot, entryCount = 7, elapsedMs = 5L))

    impl.inFlightFlatBatches shouldBe 0
  }

  it should "flush the accumulator before mutating stateRoot on StoragePivotRefreshed" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val oldRoot = kec256(ByteString("old-root"))
    val newRoot = kec256(ByteString("new-root"))
    val (impl, kit, _) = newCoordWithFlatBatch(flatSlots, threshold = 1000, stateRootArg = oldRoot)

    // Buffer some data while stateRoot == oldRoot.
    val (accountHash, slots) = fakeContract(seed = 7, slotsPerAccount = 4)
    impl.stageFlatSlotChunk(accountHash, slots.toSeq)
    impl.pendingFlatBatchEntries shouldBe 4

    // Pivot refresh: must commit the accumulator THEN advance the root.
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(newRoot))

    drainSelf(kit)
    impl.inFlightFlatBatches shouldBe 0

    // Data made it to disk despite the pivot refresh.
    slots.foreach { case (slotHash, value) =>
      flatSlots.getSlot(accountHash, slotHash) shouldBe Some(value)
    }
    impl.pendingFlatBatchAccounts shouldBe empty
  }

  it should "decrement in-flight count on FlatBatchFlushFailed and stay operational" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, kit, _) = newCoordWithFlatBatch(flatSlots, threshold = 1000)

    impl.inFlightFlatBatches = 2

    kit.run(
      StorageRangeCoordinator.FlatBatchFlushFailed(
        forStateRoot = kec256(ByteString("flat-batch-test-root")),
        entryCount = 11,
        error = "synthetic write failure"
      )
    )

    impl.inFlightFlatBatches shouldBe 1

    // Still operational: a progress query yields a reply via the typed replyTo probe.
    val probe = org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox[StorageRangeCoordinator.SyncStatistics]()
    kit.run(StorageRangeCoordinator.StorageGetProgress(probe.ref))
    probe.receiveMessage()
  }

  // -----------------------------------------------------------------------
  // StackTrie write-path (Step 4 of `snap-stacktrie-port` plan)
  // -----------------------------------------------------------------------
  // Verify the coordinator constructs and operates normally with the flag
  // enabled. The actual per-contract trie-building happens asynchronously on
  // `trieBuilderEc` (a separate thread pool); end-to-end verification of the
  // node emissions is exercised by the Sepolia test run that follows Step 5.

  it should "construct and accept lifecycle messages" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("storage-stacktrie-construct-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )

    coordinator should not be null

    // Smoke: accept the basic lifecycle messages without error.
    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! getProgress
    statusProbe.expectMessageType[StorageRangeCoordinator.SyncStatistics]

    testKit.stop(coordinator)
  }

  // ── Back-pressure on the pending storage-task queue ───────────────────────
  // Regression coverage for the sepolia OOM (May 13 2026): account-range
  // download produced storage tasks faster than peers could serve them, growing
  // the queue to ~2.8M entries before the JVM hit Xmx. The coordinator now emits
  // StorageBackpressureChanged(paused = true) when the queue crosses the
  // high-water mark, and StorageBackpressureChanged(paused = false) when it
  // drains below the low-water mark. SNAPSyncController forwards both to
  // AccountRangeCoordinator so account workers stop producing new tasks.
  it should "emit StorageBackpressureChanged when the pending queue crosses watermarks" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("backpressure-root"))
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    // Tiny watermarks so the test can drive the transition without enqueuing 100K tasks.
    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 8,
      maxInFlightRequests = 8,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref,
      backpressureHighWatermark = 5,
      backpressureLowWatermark = 2
    )

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)

    // Build a small batch of tasks, enough to push the queue to 5 entries.
    val tasks =
      (1 to 5).map(i =>
        StorageTask.createStorageTask(
          accountHash = kec256(ByteString(s"acct-$i")),
          storageRoot = kec256(ByteString(s"root-$i"))
        )
      )
    coordinator ! StorageRangeCoordinator.AddStorageTasks(tasks)

    // Crossing the high-water mark triggers a pause signal upward.
    snapSyncController.expectMessage(SNAPSyncController.StorageBackpressureChanged(paused = true))

    // Re-checking with the same depth must NOT emit another transition (no duplicate signals).
    coordinator ! StorageRangeCoordinator.StorageCheckCompletion
    snapSyncController.expectNoMessage(500.millis)
  }

  it should "release back-pressure once the queue drains below the low-water mark" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("backpressure-release-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()

    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref,
      backpressureHighWatermark = 5,
      backpressureLowWatermark = 2
    )

    kit.run(StorageRangeCoordinator.StartStorageRangeSync(stateRoot))

    // Drive across the high-water mark first.
    val tasks =
      (1 to 5).map(i =>
        StorageTask.createStorageTask(
          accountHash = kec256(ByteString(s"acct-$i")),
          storageRoot = kec256(ByteString(s"root-$i"))
        )
      )
    kit.run(StorageRangeCoordinator.AddStorageTasks(tasks))
    snapSyncController.expectMessage(SNAPSyncController.StorageBackpressureChanged(paused = true))

    // Drain the underlying queue to 2 entries (≤ low-water mark) and trigger a check.
    val q = impl.tasks
    while q.size > 2 do q.dequeue()

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    snapSyncController.expectMessage(SNAPSyncController.StorageBackpressureChanged(paused = false))
  }

  // ========================================
  // Spec 005 — Storage subtask parallelism
  // ========================================

  it should "start with empty accountSubtaskCounters (no subtask tracking before any response)" taggedAs UnitTest in {
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("subtask-init-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref
    )

    impl.accountSubtaskCounters shouldBe empty
    impl.completedAccountCount shouldBe 0L
  }

  it should "increment completedAccountCount only once when all subtasks for an account complete" taggedAs UnitTest in {
    val accountHash = kec256(ByteString("large-contract"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("subtask-complete-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref
    )

    // Simulate: 3 subtasks registered for a large-storage account
    impl.accountSubtaskCounters(accountHash) = (3, 0)
    impl.completedAccountCount shouldBe 0L

    // First subtask completes — still 2 remaining; count must NOT advance
    impl.recordSubtaskCompletion(accountHash)
    impl.completedAccountCount shouldBe 0L
    impl.accountSubtaskCounters.get(accountHash) shouldBe Some((3, 1))

    // Second subtask completes — 1 remaining
    impl.recordSubtaskCompletion(accountHash)
    impl.completedAccountCount shouldBe 0L
    impl.accountSubtaskCounters.get(accountHash) shouldBe Some((3, 2))

    // Third (final) subtask completes — all done; count advances and entry is removed
    impl.recordSubtaskCompletion(accountHash)
    impl.completedAccountCount shouldBe 1L
    impl.accountSubtaskCounters.get(accountHash) shouldBe None
  }

  it should "increment completedAccountCount directly (no subtasks) when no counter entry exists" taggedAs UnitTest in {
    val accountHash = kec256(ByteString("small-contract"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("subtask-nosplit-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref
    )

    // No subtask entry for this account — small contract, single task, no split
    impl.accountSubtaskCounters shouldBe empty

    impl.recordSubtaskCompletion(accountHash)
    impl.completedAccountCount shouldBe 1L
    impl.accountSubtaskCounters shouldBe empty
  }

  it should "handle independent subtask completions for two large-storage contracts without cross-contamination" taggedAs UnitTest in {
    val acctA = kec256(ByteString("contract-A"))
    val acctB = kec256(ByteString("contract-B"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("subtask-two-accts-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref
    )

    // Register 2 subtasks for A, 3 for B
    impl.accountSubtaskCounters(acctA) = (2, 0)
    impl.accountSubtaskCounters(acctB) = (3, 0)

    // Complete A subtask 1 → A not done; B not done
    impl.recordSubtaskCompletion(acctA)
    impl.completedAccountCount shouldBe 0L
    impl.accountSubtaskCounters.get(acctA) shouldBe Some((2, 1))

    // Complete B subtask 1 → nothing done
    impl.recordSubtaskCompletion(acctB)
    impl.completedAccountCount shouldBe 0L

    // Complete A subtask 2 → A done; count=1; B still incomplete
    impl.recordSubtaskCompletion(acctA)
    impl.completedAccountCount shouldBe 1L
    impl.accountSubtaskCounters.get(acctA) shouldBe None
    impl.accountSubtaskCounters.get(acctB).isDefined shouldBe true

    // Complete B subtasks 2 and 3 → B done; count=2
    impl.recordSubtaskCompletion(acctB)
    impl.recordSubtaskCompletion(acctB)
    impl.completedAccountCount shouldBe 2L
    impl.accountSubtaskCounters.get(acctB) shouldBe None
  }

  it should "bound per-account streaming trie memory across continuation responses" taggedAs UnitTest in {
    import com.chipprbots.ethereum.blockchain.sync.snap.SnapPathTrie
    import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
    import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.defaultByteArraySerializable
    import com.chipprbots.ethereum.mpt.PositionTestKit.ReferenceStore

    // Three "responses" of 1000 slots each, strictly ascending: the wire-level monotonicity that
    // `SNAPRequestTracker.validateStorageRanges` enforces. Big-endian keys, so that key order is numeric order.
    val slots = (0 until 3000).map { i =>
      val key = new Array[Byte](32)
      java.nio.ByteBuffer.wrap(key).putInt(28, i)
      key -> kec256(ByteString(s"slotvalue-$i")).toArray
    }

    /** The nodes written while the first `count` slots arrive, the nodes only the commit writes, and the root. */
    def streamed(count: Int): (Int, Int, ByteString) =
      var written = 0
      val trie = new SnapPathTrie(ByteString.empty, skipLeftBoundary = false, (_, _, _) => written += 1, _ => ())
      slots.take(count).foreach { case (key, value) => trie.update(key, value) }
      val whileStreaming = written
      val root = trie.commit()
      (whileStreaming, written - whileStreaming, root)

    // The trie holds a node until it is written, and writes it as soon as no later key can change it. So what it still
    // holds after each response is the path to its last key: at most one node a nibble, however many slots came before.
    Seq(1000, 2000, 3000).foreach { count =>
      withClue(s"after $count slots: ") {
        val (whileStreaming, held, root) = streamed(count)
        held should be <= 65
        whileStreaming should be >= count - 1 // every leaf but the last
        val reference = slots.take(count).foldLeft(MerklePatriciaTrie[Array[Byte], Array[Byte]](new ReferenceStore)) {
          case (trie, (key, value)) => trie.put(key, value)
        }
        root shouldBe ByteString(reference.getRootHash)
      }
    }
  }

  // ========================================
  // Storage-ordering gate (StackTrie "keys must be strictly ascending" crash fix)
  // ========================================
  //
  // Root cause: storageConcurrency (16) parallel subtask chunks for one large-storage account
  // share a single per-account StackTrie (pendingAccountTries, keyed only by accountHash) that
  // requires strictly-ascending inserts across the FULL account key space. Nothing in
  // dispatch/response handling guaranteed sibling chunk responses were PROCESSED back in range
  // order — requestNextRanges' acceptsNewAccount explicitly allows unlimited concurrent dispatch
  // once an account's trie exists, so a peer serving a higher sub-range could (and in the
  // 2026-09-27 Platåberget soak, reliably did) answer before a peer serving a lower one, tripping
  // StackTrie.update's `require` and crashing the actor (RestartSupervisor then restarted it with
  // empty in-memory task state).
  //
  // These tests drive the ordering gate (applyOrderedStorageChunk / drainOrderedStorageChunks /
  // applyReadyStorageChunk) directly via the white-box Impl, bypassing MerkleProofVerifier —
  // verification's "monotonic WITHIN one response" guarantee (MerkleProofVerifierSpec) is a
  // different property from "monotonic ACROSS sibling chunk responses", which is what these cover.

  private def slotKey(lastByte: Int): ByteString = ByteString(Array.fill(31)(0x00.toByte) :+ lastByte.toByte)

  it should "apply storageConcurrency-style parallel chunks fed out of range order without tripping the StackTrie ascending-order invariant" taggedAs UnitTest in {
    val accountHash = kec256(ByteString("scrambled-storage-account"))
    val storageRoot = kec256(ByteString("scrambled-storage-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("ordering-gate-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false // must build the real streaming trie to exercise StackTrie.update
    )
    val peer = PeerTestHelpers.createTestPeer("scrambled-storage-peer", testKit.createTestProbe[Any]().ref.toClassic)

    // Three disjoint, range-ascending chunks — mirrors StorageTask.createSubTasks' output shape for
    // a large-storage account split into parallel subtasks. Each is a one-shot response here (empty
    // proof ⇒ per SNAP spec that chunk's own range is fully served, no further continuation).
    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunk1 = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val chunk2 = StorageTask(accountHash, storageRoot, next = slotKey(0x40), last = slotKey(0xfe))

    // As if a prior (pre-split) response already established the cursor at chunk0's start, and the
    // split into 3 parallel subtasks was already registered (StorageRangeCoordinatorImpl.scala's
    // `createStorageSubTasks` call site does both together, atomically, when a response first needs
    // continuation).
    impl.accountSubtaskCounters(accountHash) = (3, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    // Feed the HIGHEST-range chunk first, then the two lower ones — the exact shape of the crash: a
    // faster peer answering a higher sub-range before a slower peer's lower sub-range lands.
    noException should be thrownBy {
      impl.applyOrderedStorageChunk(
        peer,
        chunk2,
        Seq(slotKey(0x50) -> ByteString("value-50"), slotKey(0x90) -> ByteString("value-90")),
        Seq.empty
      )
      impl.applyOrderedStorageChunk(peer, chunk0, Seq(slotKey(0x10) -> ByteString("value-10")), Seq.empty)
      impl.applyOrderedStorageChunk(peer, chunk1, Seq(slotKey(0x30) -> ByteString("value-30")), Seq.empty)
    }

    // chunk2 must have been buffered (not applied) until chunk0 and chunk1 landed, then drained
    // automatically once chunk1 completed the ascending run up to chunk2's start.
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty
    impl.storageTrieCursor.get(accountHash) shouldBe empty // account fully done ⇒ cursor cleared
    impl.accountSubtaskCounters.get(accountHash) shouldBe None // all 3 subtasks recorded complete
    impl.completedAccountCount shouldBe 1L
    impl.pendingAccountTries.get(accountHash) shouldBe empty // auto-committed on the final (range-highest) chunk
  }

  it should "buffer an out-of-order chunk and drain it once its predecessor lands, producing the same root as true in-order arrival" taggedAs UnitTest in {
    import com.chipprbots.ethereum.blockchain.sync.snap.TestTries

    val accountHash = kec256(ByteString("root-check-account"))
    val storageRoot = kec256(ByteString("root-check-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("ordering-gate-root-2")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )
    val peer = PeerTestHelpers.createTestPeer("root-check-peer", testKit.createTestProbe[Any]().ref.toClassic)

    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunk1 = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val chunk2 = StorageTask(accountHash, storageRoot, next = slotKey(0x40), last = slotKey(0xfe))
    val slots0 = Seq(slotKey(0x10) -> ByteString("value-10"))
    val slots1 = Seq(slotKey(0x30) -> ByteString("value-30"))
    val slots2 = Seq(slotKey(0x50) -> ByteString("value-50"), slotKey(0x90) -> ByteString("value-90"))

    // Registered as 4 subtasks but only 3 are ever fed — the account is deliberately left
    // "incomplete" so the shared trie is never auto-committed/removed, letting this test inspect it
    // directly afterward instead of racing the internal commit.
    impl.accountSubtaskCounters(accountHash) = (4, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    // Out-of-order arrival: chunk2 (highest range) before chunk0/chunk1.
    impl.applyOrderedStorageChunk(peer, chunk2, slots2, Seq.empty)
    impl.pendingOrderedChunks(accountHash) should have size 1 // buffered, not yet applied

    impl.applyOrderedStorageChunk(peer, chunk0, slots0, Seq.empty)
    impl.pendingOrderedChunks(accountHash) should have size 1 // chunk2 still waiting on chunk1

    impl.applyOrderedStorageChunk(peer, chunk1, slots1, Seq.empty)
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty // chunk2 drained once chunk1 landed

    // Trie is still open (4th subtask never arrived) — safe to commit it directly for inspection.
    val actualRoot = impl.pendingAccountTries(accountHash).commit()

    // Independently-built reference: the SAME slots inserted in TRUE ascending order.
    val reference = TestTries.rootOnly()
    (slots0 ++ slots1 ++ slots2).foreach { case (k, v) => reference.update(k.toArray, v.toArray) }
    val expectedRoot = reference.commit()

    actualRoot shouldEqual expectedRoot
  }

  it should "re-queue (not lose) buffered out-of-order storage chunks on StoragePivotRefreshed" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("prefresh-ordering-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref,
      deferredMerkleization = false
    )

    val accountHash = kec256(ByteString("prefresh-account"))
    val storageRoot = kec256(ByteString("prefresh-storage-root"))
    val chunkLo = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunkHi = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val peer = PeerTestHelpers.createTestPeer("prefresh-peer", testKit.createTestProbe[Any]().ref.toClassic)

    impl.accountSubtaskCounters(accountHash) = (2, 0)
    impl.storageTrieCursor(accountHash) = chunkLo.next

    // chunkHi arrives first and is buffered; chunkLo never arrives before the pivot refreshes.
    impl.applyOrderedStorageChunk(peer, chunkHi, Seq(slotKey(0x30) -> ByteString("value-30")), Seq.empty)
    impl.pendingOrderedChunks(accountHash) should have size 1

    impl.tasks.exists(_.next == chunkHi.next) shouldBe false // not yet in the retry queue

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("new-pivot-root"))))

    // The buffered chunk must be re-queued, not silently dropped.
    impl.tasks.exists(t => t.accountHash == accountHash && t.next == chunkHi.next) shouldBe true
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty

    // Re-derived cursor = the lowest surviving chunk's start (chunkHi is the only survivor here —
    // chunkLo was never buffered or active, so — like today's pre-fix trie discard — it is
    // abandoned rather than fabricated from nothing; healing reconciles).
    impl.storageTrieCursor.get(accountHash) shouldBe Some(chunkHi.next)
  }

  /** An account split in two, whose low range is still open, with the coordinator and a peer to answer for it. */
  private def splitAccount(name: String, high: Seq[(ByteString, ByteString)], low: Seq[(ByteString, ByteString)]) =
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString(s"$name-state")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )
    val reference = TestTries.rootOnly()
    (low ++ high).foreach { case (k, v) => reference.update(k.toArray, v.toArray) }
    val root = reference.commit()
    val account = kec256(ByteString(s"$name-account"))
    val chunkLo = StorageTask(account, root, next = slotKey(0x01), last = slotKey(0x1f))
    val chunkHi = StorageTask(account, root, next = slotKey(0x20), last = slotKey(0x3f))
    impl.accountSubtaskCounters(account) = (2, 0)
    impl.storageTrieCursor(account) = chunkLo.next
    val peer = PeerTestHelpers.createTestPeer(s"$name-peer", testKit.createTestProbe[Any]().ref.toClassic)
    (impl, kit, peer, chunkLo, chunkHi)

  it should "start again from a range that is still queued when a pivot refresh finds a higher one buffered" taggedAs UnitTest in {
    val low = Seq(slotKey(0x10) -> ByteString("value-10"))
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("queued-low", high, low)
    impl.tasks.enqueue(chunkLo)
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)
    impl.pendingOrderedChunks(chunkLo.accountHash) should have size 1

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("queued-low-pivot"))))

    impl.storageTrieCursor.get(chunkLo.accountHash) shouldBe Some(chunkLo.next)
    impl.tasks.map(_.next).toSet shouldBe Set(chunkLo.next, chunkHi.next)

    // Both are answered, the high one first. The account completes, with the root it claims.
    impl.tasks.clear()
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)
    impl.applyOrderedStorageChunk(peer, chunkLo, low, Seq.empty)
    impl.pendingOrderedChunks shouldBe empty
    impl.pendingAccountTries shouldBe empty
    impl.accountSubtaskCounters shouldBe empty
    impl.completedAccountCount shouldBe 1L
    impl.excludedRecorder.flush() shouldBe true
    excluded(chunkLo.accountHash) shouldBe None
  }

  it should "keep the range order across a pivot refresh when every open range is queued" taggedAs UnitTest in {
    val low = Seq(slotKey(0x10) -> ByteString("value-10"))
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("all-queued", high, low)
    impl.tasks.enqueueAll(Seq(chunkHi, chunkLo)) // the low one last, as a continuation is

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("all-queued-pivot"))))

    impl.storageTrieCursor.get(chunkLo.accountHash) shouldBe Some(chunkLo.next)
    impl.tasks.clear()
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)
    impl.pendingAccountTries shouldBe empty // buffered: it is not the first of this trie
    impl.applyOrderedStorageChunk(peer, chunkLo, low, Seq.empty)
    impl.completedAccountCount shouldBe 1L
    impl.pendingAccountTries shouldBe empty
  }

  it should "finish an account whose only work left is a buffered chunk, and leave the gap to healing" taggedAs UnitTest in {
    val low = Seq(slotKey(0x10) -> ByteString("value-10"))
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("stranded", high, low)
    impl.accountSubtaskCounters(chunkLo.accountHash) = (2, 1)
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)
    impl.pendingOrderedChunks(chunkLo.accountHash) should have size 1

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)

    impl.pendingOrderedChunks shouldBe empty
    impl.pendingAccountTries shouldBe empty
    impl.storageTrieCursor shouldBe empty
    impl.completedAccountCount shouldBe 1L
    impl.slotsDownloaded shouldBe 1L
    excluded(chunkLo.accountHash).map(_.reason) shouldBe
      Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch)
  }

  it should "record a rescued account whose chunk has no slots, drop its old trie, and end the phase" taggedAs UnitTest in {
    val low = Seq(slotKey(0x10) -> ByteString("value-10"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("stranded-empty", Seq.empty, low)
    val account = chunkLo.accountHash
    // The low range is served; the one after it was lost without being counted, and the last one proves an absence.
    impl.accountSubtaskCounters(account) = (3, 0)
    impl.applyOrderedStorageChunk(peer, chunkLo.copy(last = slotKey(0x11)), low, Seq.empty)
    impl.applyOrderedStorageChunk(peer, chunkHi, Seq.empty, Seq(ByteString("absence")))
    impl.pendingAccountTries.contains(account) shouldBe true
    impl.pendingOrderedChunks(account) should have size 1

    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    excluded(account) shouldBe None // the phase has not ended over the buffered chunk
    drainSelf(kit)

    impl.pendingOrderedChunks shouldBe empty
    impl.pendingAccountTries shouldBe empty
    impl.accountSubtaskCounters shouldBe empty
    impl.storageTrieCursor shouldBe empty
    excluded(account).map(e => (e.reason, e.claimedStorageRoot)) shouldBe
      Some((com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch, chunkHi.storageRoot))
    impl.isComplete shouldBe true
  }

  it should "move an account on over each gap between its buffered chunks" taggedAs UnitTest in {
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("stranded-gaps", high, Seq.empty)
    val account = chunkLo.accountHash
    val chunkTop = chunkHi.copy(next = slotKey(0x60), last = slotKey(0x7f))
    impl.accountSubtaskCounters(account) = (4, 1)
    impl.applyOrderedStorageChunk(peer, chunkTop, Seq(slotKey(0x70) -> ByteString("value-70")), Seq.empty)
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    impl.slotsDownloaded shouldBe 1L // the lowest one; the gap above it holds the other back
    impl.pendingOrderedChunks(account).keySet shouldBe Set(chunkTop.next)
    drainSelf(kit)

    impl.slotsDownloaded shouldBe 2L
    impl.pendingOrderedChunks shouldBe empty
    impl.pendingAccountTries shouldBe empty
    impl.accountSubtaskCounters shouldBe empty
    impl.trieNodeWrites shouldBe empty
    excluded(account) shouldBe defined
  }

  it should "not ask again, after a pivot refresh, for a range of an account it gave up on" taggedAs UnitTest in {
    val slots = Seq(slotKey(0x30) -> ByteString("v"))
    val (impl, kit, peer, chunkLo, _) = splitAccount("given-up-in-flight", slots, Seq.empty)
    val other = StorageTask.createStorageTask(kec256(ByteString("given-up-other")), kec256(ByteString("other-root")))
    impl.activeTasks(BigInt(900001)) = (peer, Seq(chunkLo), BigInt(1024))
    impl.activeTasks(BigInt(900002)) = (peer, Seq(other), BigInt(1024))
    impl.storageTrieCursor.clear()
    impl.abandonedAccounts += chunkLo.accountHash

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("given-up-pivot"))))

    impl.tasks.toList shouldBe List(other)
    impl.storageTrieCursor shouldBe empty
    impl.completedTaskCount shouldBe 1L
  }

  it should "go on downloading from a stranded chunk that does not reach the end of its range" taggedAs UnitTest in {
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("stranded-more", high, Seq.empty)
    impl.accountSubtaskCounters(chunkLo.accountHash) = (2, 1)
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq(ByteString("more-follows")))

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)

    impl.pendingOrderedChunks shouldBe empty
    impl.tasks.toList shouldBe List(chunkHi.copy(next = slotKey(0x31)))
    impl.storageTrieCursor.get(chunkLo.accountHash) shouldBe Some(slotKey(0x31))
    // Nothing is buffered any more, so a second check has nothing to rescue and asks for nothing twice.
    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    impl.tasks should have size 1
    impl.slotsDownloaded shouldBe 1L
  }

  it should "leave a buffered chunk alone while a range of any account can still be answered" taggedAs UnitTest in {
    val high = Seq(slotKey(0x30) -> ByteString("value-30"))
    val (impl, kit, peer, chunkLo, chunkHi) = splitAccount("not-stranded", high, Seq.empty)
    impl.applyOrderedStorageChunk(peer, chunkHi, high, Seq.empty)
    impl.tasks.enqueue(chunkLo)

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)

    impl.pendingOrderedChunks(chunkLo.accountHash) should have size 1
    impl.storageTrieCursor.get(chunkLo.accountHash) shouldBe Some(chunkLo.next)
  }

  it should "force-complete cleanly (StorageRangeSyncForceCompleted) even with a buffered out-of-order storage chunk pending" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("force-complete-ordering-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref,
      deferredMerkleization = false
    )

    val accountHash = kec256(ByteString("force-complete-account"))
    val storageRoot = kec256(ByteString("force-complete-storage-root"))
    val chunkLo = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunkHi = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val peer = PeerTestHelpers.createTestPeer("force-complete-peer", testKit.createTestProbe[Any]().ref.toClassic)

    impl.accountSubtaskCounters(accountHash) = (2, 0)
    impl.storageTrieCursor(accountHash) = chunkLo.next
    impl.applyOrderedStorageChunk(peer, chunkHi, Seq(slotKey(0x30) -> ByteString("value-30")), Seq.empty)
    impl.pendingOrderedChunks(accountHash) should have size 1

    kit.run(StorageRangeCoordinator.ForceCompleteStorage)

    // The existing "abandon and force-complete" recovery path must still fire cleanly — this is
    // what a controller detecting the "restarted empty" signature (SNAPSyncController's
    // StorageRestartedEmptyThreshold) actually triggers to avoid the silent stall.
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    // No buffered chunk, cursor, or trie is left behind — nothing to leak or double-apply if this
    // account's data is later re-synced.
    impl.pendingOrderedChunks shouldBe empty
    impl.storageTrieCursor shouldBe empty
    impl.pendingAccountTries shouldBe empty
  }

  // ── forge review follow-up: a legitimately-empty middle sub-range must not stall the account ──
  //
  // handleProofOfAbsence (servedCount==0, response.proof.nonEmpty, tasks.size==1 — always true for
  // a solo subtask/continuation chunk per isInitialRange batching) used to bypass the ordering gate
  // entirely: it marked the task done and returned without ever calling recordSubtaskCompletion or
  // advancing storageTrieCursor. A sparse multi-chunk account whose middle sub-range genuinely has
  // zero slots (a realistic, not rare, shape for large sparse contracts) could then never reach
  // accountSubtaskCounters' total, so completedAccountCount never advanced for it AND any
  // higher-range sibling already buffered behind that stuck cursor stayed buffered — until the
  // whole storage phase reported 0 pending/0 active and the (now 60s, see StorageRestartedEmptyThreshold)
  // force-complete fast path swept it up regardless. It never corrupted anything, but it defeated
  // this fix's purpose of resolving ordering WITHOUT falling back to force-complete.
  //
  // handleProofOfAbsence now delegates to applyOrderedStorageChunk with an empty slot set (see
  // StorageRangeCoordinator.scala) — these tests drive that exact call shape directly.

  it should "let a sparse account complete normally (no force-complete) when one middle sub-range is a legitimate proof-of-absence, arriving out of order" taggedAs UnitTest in {
    val accountHash = kec256(ByteString("sparse-empty-middle-account"))
    val storageRoot = kec256(ByteString("sparse-empty-middle-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("sparse-empty-middle-state-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )

    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    // chunk1 (the MIDDLE sub-range) is legitimately empty: a proof-of-absence response for
    // [chunk1.next, chunk1.last] — zero slots, non-empty proof — exactly what handleProofOfAbsence
    // routes here on a solo chunk request.
    val chunk1 = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val chunk2 = StorageTask(accountHash, storageRoot, next = slotKey(0x40), last = slotKey(0xfe))
    val absenceProof = Seq(ByteString(Array.fill(32)(0xab.toByte)))
    val peer = PeerTestHelpers.createTestPeer("sparse-empty-middle-peer", testKit.createTestProbe[Any]().ref.toClassic)

    impl.accountSubtaskCounters(accountHash) = (3, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    // Scrambled arrival: both non-first chunks (one empty, one with real slots) land before the
    // chunk that establishes the ascending run.
    noException should be thrownBy {
      impl.applyOrderedStorageChunk(peer, chunk2, Seq(slotKey(0x50) -> ByteString("value-50")), Seq.empty)
      impl.applyOrderedStorageChunk(peer, chunk1, Seq.empty, absenceProof) // proof-of-absence, out of order
      impl.applyOrderedStorageChunk(peer, chunk0, Seq(slotKey(0x10) -> ByteString("value-10")), Seq.empty)
    }

    // The empty middle chunk must count towards subtask completion like any other, and must not
    // leave itself or chunk2 stuck behind it.
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty
    impl.storageTrieCursor.get(accountHash) shouldBe empty
    impl.accountSubtaskCounters.get(accountHash) shouldBe None
    impl.completedAccountCount shouldBe 1L
    impl.pendingAccountTries.get(accountHash) shouldBe empty // auto-committed once all 3 landed
  }

  it should "produce the correct storage root when a sparse account's out-of-order middle sub-range is empty" taggedAs UnitTest in {
    import com.chipprbots.ethereum.blockchain.sync.snap.TestTries

    val accountHash = kec256(ByteString("sparse-empty-middle-root-check"))
    val storageRoot = kec256(ByteString("sparse-empty-middle-root-check-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("sparse-empty-middle-root-check-state")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )

    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunk1 = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f)) // empty
    val chunk2 = StorageTask(accountHash, storageRoot, next = slotKey(0x40), last = slotKey(0xfe))
    val slots0 = Seq(slotKey(0x10) -> ByteString("value-10"))
    val slots2 = Seq(slotKey(0x50) -> ByteString("value-50"))
    val absenceProof = Seq(ByteString(Array.fill(32)(0xab.toByte)))
    val peer =
      PeerTestHelpers.createTestPeer(
        "sparse-empty-middle-root-check-peer",
        testKit.createTestProbe[Any]().ref.toClassic
      )

    // Registered as 4 subtasks but only 3 are ever fed — deliberately left "incomplete" so the
    // shared trie is never auto-committed/removed, letting this test inspect it directly.
    impl.accountSubtaskCounters(accountHash) = (4, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    // The empty middle chunk arrives before EITHER of its neighbours.
    impl.applyOrderedStorageChunk(peer, chunk1, Seq.empty, absenceProof)
    impl.pendingOrderedChunks(accountHash) should have size 1

    impl.applyOrderedStorageChunk(peer, chunk2, slots2, Seq.empty)
    impl.pendingOrderedChunks(accountHash) should have size 2 // both still waiting on chunk0

    impl.applyOrderedStorageChunk(peer, chunk0, slots0, Seq.empty)
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty // both drained once chunk0 landed

    val actualRoot = impl.pendingAccountTries(accountHash).commit()

    // Reference: ONLY chunk0's and chunk2's slots (chunk1 contributes nothing), true ascending order.
    val reference = TestTries.rootOnly()
    (slots0 ++ slots2).foreach { case (k, v) => reference.update(k.toArray, v.toArray) }
    val expectedRoot = reference.commit()

    actualRoot shouldEqual expectedRoot
  }

  // ── forge review follow-up: boundary DUPLICATE (new == last, not just out-of-order) ──────────
  //
  // Platåberget soak, 2026-09-27 23:51:04: `StackTrie keys must be strictly ascending: last=X >=
  // new=X` — an EXACT repeat, not a reordering. SNAP/1's `startingHash` origin is documented as
  // inclusive; go-ethereum's own genTrie/stacktrie boundary handling anticipates a continuation or
  // sub-range response whose first key repeats the boundary this account's trie already has.
  // applyReadyStorageChunk now filters an exact (key, value) repeat before it ever reaches
  // `trie.update`, and rejects the whole response (peer penalty, retry) if the value differs under
  // that same key. (Verified red-before-green-after: temporarily removing the dedup guard makes
  // this test reproduce the exact `IllegalArgumentException` from the log.)

  it should "silently drop an exact repeat of the last-applied boundary slot instead of tripping StackTrie's ascending-order invariant" taggedAs UnitTest in {
    import com.chipprbots.ethereum.blockchain.sync.snap.TestTries

    val accountHash = kec256(ByteString("boundary-duplicate-account"))
    val storageRoot = kec256(ByteString("boundary-duplicate-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("boundary-duplicate-state-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false // must build the real streaming trie to exercise StackTrie.update
    )
    val peer = PeerTestHelpers.createTestPeer("boundary-duplicate-peer", testKit.createTestProbe[Any]().ref.toClassic)

    val boundaryKey = slotKey(0x1f)
    val boundaryValue = ByteString("value-boundary")

    // chunk0's response includes the boundary slot as its LAST entry — after this lands, the trie's
    // last-applied key/value is exactly (boundaryKey, boundaryValue).
    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = boundaryKey)
    // chunk1 is this account's continuation: per SNAP/1, its `next` is startingHash =
    // incrementHash32(boundaryKey) — but the crash's own evidence is a peer whose response
    // nonetheless RE-INCLUDES boundaryKey as chunk1's first slot (same value: an inclusive-origin
    // artifact, not corruption).
    val chunk1 =
      StorageTask(accountHash, storageRoot, next = StorageTask.incrementHash32(boundaryKey), last = slotKey(0xfe))

    // Registered as 3 subtasks but only 2 are ever fed — deliberately left "incomplete" so the
    // shared trie is never auto-committed/removed, letting this test inspect it directly.
    impl.accountSubtaskCounters(accountHash) = (3, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    val chunk0Slots = Seq(slotKey(0x10) -> ByteString("value-10"), boundaryKey -> boundaryValue)
    // chunk1's response repeats boundaryKey (same value) as its FIRST slot, then continues ascending
    // — exactly the shape of the crash: "last=X >= new=X" where X is the repeated boundary key.
    val chunk1Slots = Seq(boundaryKey -> boundaryValue, slotKey(0x50) -> ByteString("value-50"))

    noException should be thrownBy {
      impl.applyOrderedStorageChunk(peer, chunk0, chunk0Slots, Seq.empty)
      impl.applyOrderedStorageChunk(peer, chunk1, chunk1Slots, Seq.empty)
    }

    // Both chunks completed normally — the duplicate was dropped, not treated as a failure.
    impl.accountSubtaskCounters.get(accountHash) shouldBe Some((3, 2))
    impl.pendingOrderedChunks.get(accountHash) shouldBe empty

    // Trie is still open (3rd subtask never arrived) — safe to commit it directly for inspection.
    val actualRoot = impl.pendingAccountTries(accountHash).commit()

    // Reference: the TRUE deduplicated slot set (boundaryKey inserted ONCE, not twice), true
    // ascending order. If the duplicate had been inserted twice (or dropped along with a NEIGHBOUR),
    // this would not match.
    val reference = TestTries.rootOnly()
    val dedupedExpected = Seq(
      slotKey(0x10) -> ByteString("value-10"),
      boundaryKey -> boundaryValue,
      slotKey(0x50) -> ByteString("value-50")
    )
    dedupedExpected.foreach { case (k, v) => reference.update(k.toArray, v.toArray) }
    val expectedRoot = reference.commit()

    actualRoot shouldEqual expectedRoot
  }

  it should "reject (not silently accept) a boundary slot re-served with a DIFFERENT value under the same key" taggedAs UnitTest in {
    val accountHash = kec256(ByteString("boundary-mismatch-account"))
    val storageRoot = kec256(ByteString("boundary-mismatch-root"))
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("boundary-mismatch-state-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )
    val peer = PeerTestHelpers.createTestPeer("boundary-mismatch-peer", testKit.createTestProbe[Any]().ref.toClassic)

    val boundaryKey = slotKey(0x1f)
    val originalValue = ByteString("value-original")
    val mismatchedValue = ByteString("value-DIFFERENT")

    val chunk0 = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = boundaryKey)
    val chunk1 =
      StorageTask(accountHash, storageRoot, next = StorageTask.incrementHash32(boundaryKey), last = slotKey(0xfe))

    impl.accountSubtaskCounters(accountHash) = (2, 0)
    impl.storageTrieCursor(accountHash) = chunk0.next

    val chunk0Slots = Seq(slotKey(0x10) -> ByteString("value-10"), boundaryKey -> originalValue)
    // chunk1's response re-serves boundaryKey with a DIFFERENT value — inconsistent peer data.
    val chunk1Slots = Seq(boundaryKey -> mismatchedValue, slotKey(0x50) -> ByteString("value-50"))

    impl.applyOrderedStorageChunk(peer, chunk0, chunk0Slots, Seq.empty)
    val cursorAfterChunk0 = impl.storageTrieCursor(accountHash)
    val tasksBefore = impl.tasks.size

    noException should be thrownBy {
      impl.applyOrderedStorageChunk(peer, chunk1, chunk1Slots, Seq.empty)
    }

    // Rejected, not applied: chunk1's data never reached the trie, the cursor did not move past it,
    // subtask completion was not recorded, and the task is back in the retry queue.
    impl.storageTrieCursor(accountHash) shouldEqual cursorAfterChunk0
    impl.accountSubtaskCounters.get(accountHash) shouldBe Some((2, 1)) // only chunk0 recorded
    impl.completedAccountCount shouldBe 0L
    impl.tasks.size shouldBe tasksBefore + 1
    impl.tasks.exists(t => t.accountHash == accountHash && t.next == chunk1.next) shouldBe true
  }

  // ── forge review follow-up: bounded verification-failure retry (soak v6 tail livelock) ────────
  //
  // Platåberget soak v6, 2026-09-28: an account whose account-range record was fetched at an OLDER
  // pivot carries a stale `storageRoot` no peer can ever satisfy. Before this guard,
  // processServedTasks's verification-failure branch re-queued such a task unconditionally,
  // forever: soak evidence showed ~1245 identical batched responses over 25+ minutes, the same
  // handful of accounts re-failing every cycle with "complete-range hash mismatch" while `pending`
  // oscillated 1-33 without ever draining — a livelock in the storage phase's tail, invisible to
  // the (slot-count-based) stagnation watchdog because unrelated accounts kept completing and
  // resetting its clock. These tests drive `processServedTasks` directly (widened to
  // `private[actors]`) rather than through the full dispatch/response cycle, since what's under
  // test is the verification-failure branch's bookkeeping, not request/response correlation;
  // `activeTasks` is cleared after each call to mirror the production invariant that
  // `handleResponse` always removes its entry before `processServedTasks` runs.

  private def computeCompleteRangeRoot(slots: Seq[(ByteString, ByteString)]): ByteString =
    val t = TestTries.rootOnly()
    slots.foreach { case (k, v) => t.update(k.toArray, v.toArray) }
    t.commit()

  it should "drop an account to healing after maxStaleRootFailuresPerAccount consecutive complete-range verification failures spanning 2+ peers, and let the storage phase complete" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("kcap-state-root"))
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val (impl, kit) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = snapSyncController.ref,
      deferredMerkleization = true
    )

    val peerA = PeerTestHelpers.createTestPeer("kcap-peer-a", testKit.createTestProbe[Any]().ref.toClassic)
    val peerB = PeerTestHelpers.createTestPeer("kcap-peer-b", testKit.createTestProbe[Any]().ref.toClassic)

    val badAccountHash = kec256(ByteString("kcap-bad-account"))
    // Deliberately WRONG storageRoot: no slot data can ever produce a matching complete-range hash
    // — simulates an account record fetched at an older pivot whose real storage root has moved.
    val badStorageRoot = kec256(ByteString("kcap-bad-storage-root-stale"))
    val badTask = StorageTask.createStorageTask(badAccountHash, badStorageRoot)
    val badSlots = Seq(slotKey(0x10) -> ByteString("bad-value"))

    // processServedTasks unconditionally pipelines more work to the responding peer at its end
    // (dispatchIfPossible) — a just-re-queued retry can be immediately picked back up from `tasks`
    // into `activeTasks` before this helper returns. Clearing BOTH after every call keeps each
    // attempt self-contained (mirrors production: handleResponse always removes its activeTasks
    // entry before processServedTasks runs) without caring which of the two queues a retry
    // transiently landed in.
    def feedBadAttempt(peer: com.chipprbots.ethereum.network.Peer, reqId: Int): Unit =
      impl.processServedTasks(
        peer,
        Seq(badTask),
        BigInt(1024),
        StorageRanges(requestId = reqId, slots = Seq(badSlots), proof = Seq.empty),
        servedCount = 1
      )
      impl.tasks.clear()
      impl.activeTasks.clear()

    confirmRoot(impl, badTask)

    // Attempts 1-2: below K=3 — retried each time, not yet given up on.
    feedBadAttempt(peerA, 1)
    impl.staleRootFailuresByAccount(badAccountHash) should have size 1

    feedBadAttempt(peerB, 2)
    impl.staleRootFailuresByAccount(badAccountHash) should have size 2

    // Attempt 3: failures.size=3 >= K=3 AND distinctPeers=2 >= 2 -> give up, hand off to healing —
    // exactly the same "mark done, discard partial trie, do not re-queue" pattern
    // handleEmptyResponse already uses.
    feedBadAttempt(peerA, 3)
    impl.staleRootFailuresByAccount.get(badAccountHash) shouldBe None // cleared on give-up
    impl.pendingAccountTries.get(badAccountHash) shouldBe empty
    // Unlike attempts 1-2, a give-up must NOT re-queue: `tasks`/`activeTasks` were already cleared
    // by the helper above, so their emptiness here would be trivial — the meaningful proof that
    // nothing was re-queued is `staleRootFailuresByAccount` being gone (a give-up removes it; a
    // retry would have left it present, as attempts 1-2 show) combined with completion succeeding
    // below without this account ever answering again.

    // A second, healthy account completes normally in the same phase.
    val goodAccountHash = kec256(ByteString("kcap-good-account"))
    val goodSlots = Seq(slotKey(0x20) -> ByteString("good-value"))
    val goodStorageRoot = computeCompleteRangeRoot(goodSlots)
    val goodTask = StorageTask.createStorageTask(goodAccountHash, goodStorageRoot)
    impl.processServedTasks(
      peerA,
      Seq(goodTask),
      BigInt(1024),
      StorageRanges(requestId = 4, slots = Seq(goodSlots), proof = Seq.empty),
      servedCount = 1
    )
    impl.tasks.clear()
    impl.activeTasks.clear()
    // The good account's successful insertion sends its own progress message first.
    snapSyncController.expectMessageType[SNAPSyncController.ProgressStorageSlotsSynced]

    // Both accounts are resolved (one via healing hand-off, one normally) — the phase completes.
    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    drainSelf(kit) // NoMoreStorageTasks may itself trigger the flat-batch flush + FlatBatchFlushComplete
    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    drainSelf(kit)
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
  }

  // A re-queued task must re-request exactly the range that was served (the rejected response payload is not
  // carried: StorageTask has no slots/proof fields).
  it should "re-queue the same task range after a proof-verification failure" taggedAs UnitTest in {
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("requeue-payload-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true
    )
    val peer = PeerTestHelpers.createTestPeer("requeue-peer", testKit.createTestProbe[Any]().ref.toClassic)
    val accountHash = kec256(ByteString("requeue-account"))
    val task = StorageTask.createStorageTask(accountHash, kec256(ByteString("requeue-wrong-storage-root")))
    val slots = Seq(slotKey(0x10) -> ByteString("v10"), slotKey(0x11) -> ByteString("v11"))
    val proof = Seq(ByteString("proof-node-1"))

    impl.processServedTasks(
      peer,
      Seq(task),
      BigInt(1024),
      StorageRanges(requestId = 1, slots = Seq(slots), proof = proof),
      servedCount = 1
    )

    // dispatchIfPossible may already have moved the retry from `tasks` into `activeTasks`; check both.
    val requeued = (impl.tasks.toSeq ++ impl.activeTasks.values.flatMap(_._2)).filter(_.accountHash == accountHash)
    requeued should have size 1
    requeued.foreach { t =>
      t.copy(pending = false) shouldBe task
    }
  }

  it should "re-queue the buffered chunk's task range on StoragePivotRefreshed" taggedAs UnitTest in {
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("prefresh-payload-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false
    )
    val accountHash = kec256(ByteString("prefresh-payload-account"))
    val storageRoot = kec256(ByteString("prefresh-payload-storage-root"))
    val chunkLo = StorageTask(accountHash, storageRoot, next = slotKey(0x01), last = slotKey(0x1f))
    val chunkHi = StorageTask(accountHash, storageRoot, next = slotKey(0x20), last = slotKey(0x3f))
    val chunkHiSlots = Seq(slotKey(0x30) -> ByteString("value-30"))
    val peer = PeerTestHelpers.createTestPeer("prefresh-payload-peer", testKit.createTestProbe[Any]().ref.toClassic)

    impl.accountSubtaskCounters(accountHash) = (2, 0)
    impl.storageTrieCursor(accountHash) = chunkLo.next
    impl.applyOrderedStorageChunk(peer, chunkHi, chunkHiSlots, Seq(ByteString("p")))
    impl.pendingOrderedChunks(accountHash) should have size 1

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("new-pivot-root-2"))))

    val requeued = impl.tasks.filter(_.accountHash == accountHash)
    requeued should have size 1
    requeued.head shouldBe chunkHi.copy(pending = false)
  }

  it should "NOT drop an account that fails complete-range verification once and then succeeds" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("kcap-recovers-state-root"))
    val (impl, _) = newImpl(
      stateRoot = stateRoot,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true
    )
    val peerA = PeerTestHelpers.createTestPeer("kcap-recovers-peer-a", testKit.createTestProbe[Any]().ref.toClassic)

    val accountHash = kec256(ByteString("kcap-recovers-account"))
    val slots = Seq(slotKey(0x30) -> ByteString("eventual-value"))
    val realStorageRoot = computeCompleteRangeRoot(slots)
    // The FIRST attempt's response uses the wrong root (transient corruption / a peer momentarily
    // out of sync) — the second, with the correct root, succeeds.
    val wrongStorageRoot = kec256(ByteString("kcap-recovers-wrong-root"))

    val taskWithWrongRoot = StorageTask.createStorageTask(accountHash, wrongStorageRoot)
    impl.processServedTasks(
      peerA,
      Seq(taskWithWrongRoot),
      BigInt(1024),
      StorageRanges(requestId = 1, slots = Seq(slots), proof = Seq.empty),
      servedCount = 1
    )
    impl.staleRootFailuresByAccount(accountHash) should have size 1
    impl.activeTasks.clear()
    impl.tasks.clear()

    // Second attempt: correct root this time (e.g. the account record was refreshed) — succeeds.
    val taskWithRealRoot = StorageTask.createStorageTask(accountHash, realStorageRoot)
    impl.processServedTasks(
      peerA,
      Seq(taskWithRealRoot),
      BigInt(1024),
      StorageRanges(requestId = 2, slots = Seq(slots), proof = Seq.empty),
      servedCount = 1
    )

    // Success clears the failure history — this account is NOT on a path to being dropped.
    impl.staleRootFailuresByAccount.get(accountHash) shouldBe None
    impl.completedAccountCount shouldBe 1L
  }

  /** The account's record was already read at the current state root, and gave the root the task has: a failure is then
    * the replies' fault, and only the give-up rule is left.
    */
  private def confirmRoot(impl: StorageRangeCoordinatorImpl, task: StorageTask): Unit =
    impl.rootRefresh.settle(task.accountHash, task.storageRoot, Some(impl.stateRoot), ByteString.empty) shouldBe empty

  // ── forge review follow-ups on the K-cap ──────────────────────────────────────────────────────

  private def feedStaleRootAttempt(
      impl: StorageRangeCoordinatorImpl,
      peer: com.chipprbots.ethereum.network.Peer,
      task: StorageTask,
      reqId: Int,
      clearQueues: Boolean = true
  ): Unit =
    impl.processServedTasks(
      peer,
      Seq(task),
      BigInt(1024),
      StorageRanges(requestId = reqId, slots = Seq(Seq(slotKey(0x40) -> ByteString("v"))), proof = Seq.empty),
      servedCount = 1
    )
    if clearQueues then
      impl.tasks.clear()
      impl.activeTasks.clear()

  it should "NOT give up on an account whose repeated stale-root failures all come from ONE peer under ONE root" taggedAs UnitTest in {
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("kcap-single-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true
    )
    val peerA = PeerTestHelpers.createTestPeer("kcap-single-a", testKit.createTestProbe[Any]().ref.toClassic)
    val acct = kec256(ByteString("kcap-single-account"))
    val task = StorageTask.createStorageTask(acct, kec256(ByteString("kcap-single-stale-root")))
    confirmRoot(impl, task)
    (1 to 5).foreach(i => feedStaleRootAttempt(impl, peerA, task, i))
    // Past K=3 but no diversity: could be one bad peer, so the account is still being retried.
    impl.staleRootFailuresByAccount(acct) should have size 5
    impl.abandonedAccounts should not contain acct
  }

  it should "give up once failures span 2+ distinct roots, even from a single peer" taggedAs UnitTest in {
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("kcap-roots-1")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true
    )
    val peerA = PeerTestHelpers.createTestPeer("kcap-roots-a", testKit.createTestProbe[Any]().ref.toClassic)
    val acct = kec256(ByteString("kcap-roots-account"))
    val task = StorageTask.createStorageTask(acct, kec256(ByteString("kcap-roots-stale-root")))
    feedStaleRootAttempt(impl, peerA, task, 1)
    feedStaleRootAttempt(impl, peerA, task, 2)
    impl.abandonedAccounts should not contain acct
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("kcap-roots-2"))))
    confirmRoot(impl, task)
    feedStaleRootAttempt(impl, peerA, task, 3) // 3rd failure, 2nd distinct root, still ONE peer
    impl.abandonedAccounts should contain(acct)
    impl.staleRootFailuresByAccount.get(acct) shouldBe None
  }

  it should "keep stale-root failure history across StoragePivotRefreshed" taggedAs UnitTest in {
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("kcap-persist-1")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true
    )
    val peerA = PeerTestHelpers.createTestPeer("kcap-persist-a", testKit.createTestProbe[Any]().ref.toClassic)
    val acct = kec256(ByteString("kcap-persist-account"))
    val task = StorageTask.createStorageTask(acct, kec256(ByteString("kcap-persist-stale-root")))
    feedStaleRootAttempt(impl, peerA, task, 1)
    feedStaleRootAttempt(impl, peerA, task, 2)
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("kcap-persist-2"))))
    impl.staleRootFailuresByAccount(acct) should have size 2 // survived the refresh
  }

  it should "give up the WHOLE account on give-up: reset a live partial trie, drop queued sibling subtasks, ignore late sibling responses, no requeue" taggedAs UnitTest in {
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("kcap-live-trie")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = false // a real partial trie exists
    )
    val peerA = PeerTestHelpers.createTestPeer("kcap-live-a", testKit.createTestProbe[Any]().ref.toClassic)
    val peerB = PeerTestHelpers.createTestPeer("kcap-live-b", testKit.createTestProbe[Any]().ref.toClassic)
    val acct = kec256(ByteString("kcap-live-account"))
    val staleRoot = kec256(ByteString("kcap-live-stale-root"))

    // First response needs continuation: builds a live partial trie and splits into parallel subtasks.
    val seed = StorageTask.createStorageTask(acct, staleRoot)
    impl.applyOrderedStorageChunk(
      peerA,
      seed,
      Seq(slotKey(0x05) -> ByteString("v5")),
      Seq(ByteString(Array.fill(32)(0xab.toByte)))
    )
    impl.pendingAccountTries.contains(acct) shouldBe true
    impl.accountSubtaskCounters.contains(acct) shouldBe true
    val sub = impl.tasks.find(_.accountHash == acct).get
    impl.tasks.count(_.accountHash == acct) should be > 1

    confirmRoot(impl, sub)
    // 3 stale-root failures across 2 peers on ONE subtask (queues deliberately not cleared).
    feedStaleRootAttempt(impl, peerA, sub, 1, clearQueues = false)
    feedStaleRootAttempt(impl, peerB, sub, 2, clearQueues = false)
    feedStaleRootAttempt(impl, peerA, sub, 3, clearQueues = false)

    impl.abandonedAccounts should contain(acct)
    impl.pendingAccountTries.contains(acct) shouldBe false // partial trie reset
    impl.accountSubtaskCounters.contains(acct) shouldBe false // siblings do not each need K more failures
    impl.tasks.exists(_.accountHash == acct) shouldBe false // no requeue, siblings dropped
    impl.storageTrieCursor.contains(acct) shouldBe false

    // A late response for a sibling that was already in flight is ignored (not verified, not applied).
    val eventsBefore = impl.staleRootFailureEvents
    feedStaleRootAttempt(impl, peerB, sub, 4, clearQueues = false)
    impl.staleRootFailureEvents shouldBe eventsBefore
    impl.pendingAccountTries.contains(acct) shouldBe false
    impl.tasks.exists(_.accountHash == acct) shouldBe false
  }

  // ── Zombie coordinator (devnet-8, 2026-10-03) ─────────────────────────────
  // The tracker's request timers outlive the coordinator. [STORAGE-FORCE-COMPLETE] kept firing for 6+ minutes after
  // SNAP had completed and the coordinator had been stopped, because nothing cancelled the in-flight request timers.

  private def startWithOneRequestInFlight(requestTracker: SNAPRequestTracker) =
    val stateRoot = kec256(ByteString("zombie-root"))
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val snapSyncController = testKit.createTestProbe[SNAPSyncController.Command]()
    val peerProbe = testKit.createTestProbe[Any]()
    val peer = PeerTestHelpers.createTestPeer("storage-peer-zombie", peerProbe.ref.toClassic)
    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = requestTracker,
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      maxAccountsPerBatch = 1,
      maxInFlightRequests = 2,
      requestTimeout = 30.seconds,
      snapSyncController = snapSyncController.ref
    )
    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(
      Seq(StorageTask.createStorageTask(kec256(ByteString("zombie-account")), kec256(ByteString("zombie-storage"))))
    )
    coordinator ! StorageRangeCoordinator.StoragePeerAvailable(peer)
    networkPeerManager.expectMessageType[NetworkPeerManagerActor.SendMessageCmd]
    requestTracker.pendingCount shouldBe 1
    (coordinator, snapSyncController)

  it should "cancel its in-flight request timers when it stops" taggedAs UnitTest in {
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val (coordinator, _) = startWithOneRequestInFlight(requestTracker)
    testKit.stop(coordinator)
    requestTracker.pendingCount shouldBe 0
  }

  it should "cancel its in-flight request timers when it is force-completed" taggedAs UnitTest in {
    val requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler)
    val (coordinator, snapSyncController) = startWithOneRequestInFlight(requestTracker)
    coordinator ! StorageRangeCoordinator.ForceCompleteStorage
    snapSyncController.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    requestTracker.pendingCount shouldBe 0
    testKit.stop(coordinator)
  }

  // ── StorageRequestTimedOut mailbox path ───────────────────────────────────

  private def implWithOneRequestInFlight(requestTimeout: FiniteDuration = 30.seconds) =
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("timedout-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      maxAccountsPerBatch = 1,
      requestTimeout = requestTimeout
    )
    val peer = PeerTestHelpers.createTestPeer("timedout-peer", testKit.createTestProbe[Any]().ref.toClassic)
    val task = StorageTask.createStorageTask(kec256(ByteString("timedout-account")), kec256(ByteString("timedout-sr")))
    kit.run(StorageRangeCoordinator.AddStorageTasks(Seq(task)))
    kit.run(StorageRangeCoordinator.StoragePeerAvailable(peer))
    impl.activeTasks should have size 1
    (impl, kit, task, impl.activeTasks.keys.head)

  it should "requeue the task and count a failure when the tracker's timeout arrives through the mailbox" taggedAs UnitTest in {
    val (impl, kit, task, requestId) = implWithOneRequestInFlight()
    val failuresBefore = impl.consecutiveTaskFailures
    kit.run(StorageRangeCoordinator.StorageRequestTimedOut(requestId))
    impl.activeTasks.contains(requestId) shouldBe false
    // Requeued, and (the peer being available) immediately re-dispatched under a NEW request id.
    val requeued = impl.tasks.exists(_.accountHash == task.accountHash) ||
      impl.activeTasks.values.exists(_._2.exists(_.accountHash == task.accountHash))
    requeued shouldBe true
    impl.consecutiveTaskFailures shouldBe failuresBefore + 1
  }

  it should "drop a timeout and a late response for a request abandoned by force-complete" taggedAs UnitTest in {
    val (impl, kit, _, requestId) = implWithOneRequestInFlight()
    kit.run(StorageRangeCoordinator.ForceCompleteStorage)
    impl.activeTasks shouldBe empty
    val failures = impl.consecutiveTaskFailures
    val tasksBefore = impl.tasks.size
    kit.run(StorageRangeCoordinator.StorageRequestTimedOut(requestId))
    kit.run(
      StorageRangeCoordinator.StorageRangesResponseMsg(StorageRanges(requestId, slots = Seq.empty, proof = Seq.empty))
    )
    impl.consecutiveTaskFailures shouldBe failures
    impl.tasks.size shouldBe tasksBefore
    impl.activeTasks shouldBe empty
  }

  // ── A reply already in the mailbox beats its own timeout (Sepolia 2026-10-09) ──────────────────────────────
  // The coordinator was busy 20-95 s inside single responses; the tracker's 30 s timer expired requests whose replies
  // were already queued in the mailbox, so the replies were dropped as "No pending request" and the timeout messages
  // queued behind them demoted every peer at once. The timer now only enqueues StorageRequestTimedOut; the coordinator
  // decides in mailbox order. BehaviorTestKit queues the timer's self-send in `selfInbox` without running it, which
  // reproduces "busy actor, timer already fired" deterministically.

  // Waits until the tracker's timer has queued StorageRequestTimedOut(requestId) in the self-inbox. Other self-sends
  // queued meanwhile are dropped: these tests only drive the reply/timeout ordering.
  private def awaitTimerFired(kit: BehaviorTestKit[StorageRangeCoordinator.Command], requestId: BigInt): Unit =
    val timedOut = StorageRangeCoordinator.StorageRequestTimedOut(requestId)
    var seen = false
    eventually(timeout(Span(5000, Millis)), interval(Span(10, Millis))) {
      seen = seen || kit.selfInbox().receiveAll().contains(timedOut)
      seen shouldBe true
    }

  it should "accept a reply that reached the mailbox before its timeout message, without blaming the peer" taggedAs UnitTest in {
    val (impl, kit, _, requestId) = implWithOneRequestInFlight(requestTimeout = 50.millis)
    val peerId = impl.activeTasks(requestId)._1.id.value
    val failuresBefore = impl.consecutiveTaskFailures
    // The timer fired while the actor was "busy": StorageRequestTimedOut is queued, not yet run.
    awaitTimerFired(kit, requestId)

    // The reply was enqueued first, so it is processed first — and is NOT discarded as "No pending request".
    kit.run(
      StorageRangeCoordinator.StorageRangesResponseMsg(StorageRanges(requestId, slots = Seq.empty, proof = Seq.empty))
    )
    impl.activeTasks.contains(requestId) shouldBe false

    // The queued timeout then finds the request answered: no timeout strike, no task failure.
    kit.run(StorageRangeCoordinator.StorageRequestTimedOut(requestId))
    impl.peerHealth.consecutiveTimeouts(peerId) shouldBe 0
    impl.consecutiveTaskFailures shouldBe failuresBefore
  }

  it should "still time out a request whose timeout message is processed before any reply" taggedAs UnitTest in {
    val (impl, kit, _, requestId) = implWithOneRequestInFlight(requestTimeout = 50.millis)
    val peerId = impl.activeTasks(requestId)._1.id.value
    val failuresBefore = impl.consecutiveTaskFailures
    awaitTimerFired(kit, requestId)

    kit.run(StorageRangeCoordinator.StorageRequestTimedOut(requestId))
    impl.peerHealth.consecutiveTimeouts(peerId) shouldBe 1
    impl.consecutiveTaskFailures shouldBe failuresBefore + 1

    // A reply arriving after the timeout was decided is late: it is discarded and changes nothing.
    val tasksBefore = impl.tasks.size
    kit.run(
      StorageRangeCoordinator.StorageRangesResponseMsg(StorageRanges(requestId, slots = Seq.empty, proof = Seq.empty))
    )
    impl.peerHealth.consecutiveTimeouts(peerId) shouldBe 1
    impl.consecutiveTaskFailures shouldBe failuresBefore + 1
    impl.tasks.size shouldBe tasksBefore
  }

  it should "reset the consecutive task-failure count when a peer answers" taggedAs UnitTest in {
    val (impl, kit, _, requestId) = implWithOneRequestInFlight()
    impl.consecutiveTaskFailures = 99 // one short of force-complete
    // Proof-of-absence: a complete, served answer for the chunk.
    kit.run(
      StorageRangeCoordinator.StorageRangesResponseMsg(
        StorageRanges(requestId, slots = Seq.empty, proof = Seq(ByteString(Array.fill(32)(0xab.toByte))))
      )
    )
    impl.consecutiveTaskFailures shouldBe 0
  }

  // ── Peer health: penalised peers are skipped; probation peers get one slot (Sepolia 2026-10-07) ─────────────

  private def implWithTasks(n: Int) =
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("health-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      maxAccountsPerBatch = 1,
      maxInFlightRequests = 16
    )
    val tasks = (1 to n).map { i =>
      StorageTask.createStorageTask(kec256(ByteString("health-account-" + i)), kec256(ByteString("health-sr-" + i)))
    }
    kit.run(StorageRangeCoordinator.AddStorageTasks(tasks))
    (impl, kit)

  private def demote(impl: StorageRangeCoordinatorImpl, peerId: String): Unit =
    val now = System.currentTimeMillis()
    (1 to impl.peerHealth.timeoutThreshold).foreach(_ => impl.peerHealth.recordTimeout(peerId, now))
    impl.peerHealth.isPenalised(peerId, now) shouldBe true

  private def inFlightFor(impl: StorageRangeCoordinatorImpl, peerId: String): Int =
    impl.activeTasks.values.count(_._1.id.value == peerId)

  it should "not dispatch to a penalised peer on StoragePeerAvailable, but serve a healthy one with its full budget" taggedAs UnitTest in {
    val (impl, kit) = implWithTasks(8)
    val dead = PeerTestHelpers.createTestPeer("health-dead", testKit.createTestProbe[Any]().ref.toClassic)
    val live = PeerTestHelpers.createTestPeer("health-live", testKit.createTestProbe[Any]().ref.toClassic)
    demote(impl, dead.id.value)

    kit.run(StorageRangeCoordinator.StoragePeerAvailable(dead))
    inFlightFor(impl, dead.id.value) shouldBe 0

    kit.run(StorageRangeCoordinator.StoragePeerAvailable(live))
    inFlightFor(impl, live.id.value) shouldBe 5 // initialMaxInFlightPerPeer default

    // The redispatch path (eligible set + floor) also skips the penalised peer while a healthy one exists.
    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    inFlightFor(impl, dead.id.value) shouldBe 0
  }

  it should "probe a penalised peer with a single slot only when it is the only servable peer" taggedAs UnitTest in {
    val (impl, kit) = implWithTasks(8)
    val dead = PeerTestHelpers.createTestPeer("health-only", testKit.createTestProbe[Any]().ref.toClassic)
    demote(impl, dead.id.value)

    kit.run(StorageRangeCoordinator.StoragePeerAvailable(dead)) // registers the peer, no dispatch
    inFlightFor(impl, dead.id.value) shouldBe 0
    kit.run(StorageRangeCoordinator.StorageCheckCompletion) // floor: last-resort probe
    inFlightFor(impl, dead.id.value) shouldBe 1
    kit.run(StorageRangeCoordinator.StorageCheckCompletion) // still bounded to one slot, penalty kept
    inFlightFor(impl, dead.id.value) shouldBe 1
    impl.peerHealth.isPenalised(dead.id.value, System.currentTimeMillis()) shouldBe true
  }

  it should "lift timeout penalties on StoragePivotRefreshed but keep the level" taggedAs UnitTest in {
    val (impl, kit) = implWithTasks(2)
    demote(impl, "health-pivot")
    val level = impl.peerHealth.level("health-pivot")
    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("health-root-2"))))
    impl.peerHealth.isPenalised("health-pivot", System.currentTimeMillis()) shouldBe false
    impl.peerHealth.isOnProbation("health-pivot") shouldBe false
    impl.peerHealth.level("health-pivot") shouldBe level
  }

  // ── Storage-task completion markers: a resume re-queues only unfinished storage tasks ──

  private val doneRootArg = kec256(ByteString("done-marker-root"))
  private val doneSlots = Seq(slotKey(0x10) -> ByteString("value-10"), slotKey(0x30) -> ByteString("value-30"))

  private def doneMarkerFixture(
      recordStorageDone: Boolean = true,
      flatBatchEc: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic,
      flatBatchEntryThreshold: Int = 1000,
      dataSource: EphemDataSource = EphemDataSource()
  ): (
      StorageRangeCoordinatorImpl,
      BehaviorTestKit[StorageRangeCoordinator.Command],
      FlatSlotStorage,
      SnapStorageDoneStorage
  ) =
    val flatSlots = new FlatSlotStorage(dataSource)
    val (impl, kit) = newImpl(
      stateRoot = doneRootArg,
      flatSlotStorage = flatSlots,
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      flatBatchEntryThreshold = flatBatchEntryThreshold,
      flatBatchEcOverride = Some(flatBatchEc),
      deferredMerkleization = false, // production default: the storage trie is built and committed
      recordStorageDone = recordStorageDone
    )
    (impl, kit, flatSlots, new SnapStorageDoneStorage(flatSlots.dataSource))

  /** A flat-batch writer that runs nothing until told to: lets a test hold a batch "in flight". */
  final private class ManualEc extends scala.concurrent.ExecutionContext:
    private val queue = mutable.Queue.empty[Runnable]
    def execute(runnable: Runnable): Unit = queue.enqueue(runnable)
    def reportFailure(cause: Throwable): Unit = ()
    def runAll(): Unit = while queue.nonEmpty do queue.dequeue().run()

  private def storageRootOf(slots: Seq[(ByteString, ByteString)]): ByteString =
    val reference = TestTries.rootOnly()
    slots.foreach { case (k, v) => reference.update(k.toArray, v.toArray) }
    reference.commit()

  /** One whole-range response for a fresh account (empty proof ⇒ fully served): the account completes. */
  private def completeAccount(impl: StorageRangeCoordinatorImpl, account: ByteString, claimedRoot: ByteString): Unit =
    val peer = PeerTestHelpers.createTestPeer("done-marker-peer", testKit.createTestProbe[Any]().ref.toClassic)
    impl.applyOrderedStorageChunk(peer, StorageTask.createStorageTask(account, claimedRoot), doneSlots, Seq.empty)

  it should "make a completion marker durable only together with the account's flat slots" taggedAs UnitTest in {
    val (impl, kit, flatSlots, done) = doneMarkerFixture()
    val account = kec256(ByteString("done-account"))
    val root = storageRootOf(doneSlots)

    completeAccount(impl, account, root)
    impl.completedAccountCount shouldBe 1L
    // Its last slots are still buffered, so the marker waits on batch 1, the batch that will carry them.
    impl.pendingDoneMarkers.toSeq shouldBe Seq((account, root, 1L))
    // A crash at this point loses the marker together with the slots: the task is re-queued on resume, never skipped.
    done.isDone(account, root) shouldBe false
    flatSlots.getSlot(account, doneSlots.head._1) shouldBe None

    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers)
    drainSelf(kit)
    impl.pendingDoneMarkers shouldBe empty
    done.isDone(account, root) shouldBe true
    doneSlots.foreach { case (k, v) => flatSlots.getSlot(account, k) shouldBe Some(v) }
    done.isDone(account, kec256(ByteString("some-other-root"))) shouldBe false
  }

  it should "hold a completion marker back until the batch carrying the account's slots has committed" taggedAs UnitTest in {
    val writer = new ManualEc
    // Threshold 1: the account's slots go out in their own batch the moment they are staged, before the marker.
    val (impl, kit, flatSlots, done) = doneMarkerFixture(flatBatchEc = writer, flatBatchEntryThreshold = 1)
    val account = kec256(ByteString("done-account-inflight"))
    val root = storageRootOf(doneSlots)
    completeAccount(impl, account, root)
    impl.inFlightFlatBatches shouldBe 1 // batch 1 (the slots) submitted, not yet run

    // Batch 1 has not committed: the marker must not ride in any batch yet (a crash now loses the slots).
    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers)
    impl.pendingDoneMarkers should have size 1
    done.isDone(account, root) shouldBe false

    writer.runAll() // batch 1 commits; its FlatBatchFlushComplete lands in the inbox
    drainSelf(kit)
    impl.flatBatchesDoneThrough shouldBe 1L
    doneSlots.foreach { case (k, v) => flatSlots.getSlot(account, k) shouldBe Some(v) }
    done.isDone(account, root) shouldBe false

    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers) // the marker may ride now
    impl.pendingDoneMarkers shouldBe empty
    writer.runAll()
    drainSelf(kit)
    done.isDone(account, root) shouldBe true
  }

  /** An in-memory store whose writes can be made to fail, to drive a real flat-batch commit failure. */
  final private class FailingWritesDataSource extends EphemDataSource(Map.empty):
    @volatile var failWrites: Boolean = false
    override def update(
        dataSourceUpdates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]
    ): Unit =
      if failWrites then throw new java.io.IOException("synthetic write failure")
      else super.update(dataSourceUpdates)

  it should "never make a staged marker durable when the batch carrying it and the account's slots fails" taggedAs UnitTest in {
    val ds = new FailingWritesDataSource
    val (impl, kit, flatSlots, done) = doneMarkerFixture(dataSource = ds)
    val root = storageRootOf(doneSlots)
    val account = kec256(ByteString("done-account-failed-batch"))
    completeAccount(impl, account, root)
    impl.pendingDoneMarkers should have size 1 // staged; its slots are still buffered

    // The write batch (slots + marker) fails to commit.
    ds.failWrites = true
    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers)
    drainSelf(kit) // FlatBatchFlushFailed
    impl.doneMarkersDisabled shouldBe true
    impl.pendingDoneMarkers shouldBe empty
    ds.failWrites = false
    done.isDone(account, root) shouldBe false
    flatSlots.getSlot(account, doneSlots.head._1) shouldBe None

    // Later completions are not marked either: the failed batch's slots are gone for good.
    val later = kec256(ByteString("done-account-after-failed-batch"))
    completeAccount(impl, later, root)
    impl.pendingDoneMarkers shouldBe empty
    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers)
    drainSelf(kit)
    done.isDone(later, root) shouldBe false
  }

  it should "stop writing completion markers once a flat batch has failed" taggedAs UnitTest in {
    val (impl, kit, _, done) = doneMarkerFixture()
    val root = storageRootOf(doneSlots)
    val first = kec256(ByteString("done-account-before-failure"))
    completeAccount(impl, first, root)

    impl.inFlightFlatBatches = 1
    kit.run(StorageRangeCoordinator.FlatBatchFlushFailed(doneRootArg, entryCount = 2, error = "synthetic"))
    impl.doneMarkersDisabled shouldBe true
    impl.pendingDoneMarkers shouldBe empty

    val second = kec256(ByteString("done-account-after-failure"))
    completeAccount(impl, second, root)
    impl.pendingDoneMarkers shouldBe empty
    kit.run(StorageRangeCoordinator.FlushStorageDoneMarkers)
    drainSelf(kit)
    done.isDone(first, root) shouldBe false
    done.isDone(second, root) shouldBe false
  }

  it should "not mark an account whose computed storage root differs from the claimed one, nor when markers are off" taggedAs UnitTest in {
    val (impl, _, _, _) = doneMarkerFixture()
    completeAccount(impl, kec256(ByteString("done-account-mismatch")), kec256(ByteString("not-the-real-root")))
    impl.completedAccountCount shouldBe 1L
    impl.pendingDoneMarkers shouldBe empty

    val (off, _, _, _) = doneMarkerFixture(recordStorageDone = false)
    completeAccount(off, kec256(ByteString("done-account-off")), storageRootOf(doneSlots))
    off.completedAccountCount shouldBe 1L
    off.pendingDoneMarkers shouldBe empty
  }

  // ---- spec 022 T033: every decision that leaves an account incomplete is recorded durably as it is made ----------------

  private def excludedFixture(deferred: Boolean = false) =
    val controller = testKit.createTestProbe[SNAPSyncController.Command]()
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("excluded-state-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = controller.ref,
      deferredMerkleization = deferred
    )
    (impl, kit, controller)

  "A force-complete" should "record every account it abandons before it reports, whatever state its tasks were in" taggedAs UnitTest in {
    val (impl, kit, controller) = excludedFixture()
    val queued = kec256(ByteString("excluded-queued"))
    val queuedRoot = kec256(ByteString("excluded-queued-root"))
    val chunked = kec256(ByteString("excluded-chunked"))
    val partial = kec256(ByteString("excluded-partial"))
    kit.run(StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(queued, queuedRoot))))
    // A chunk waiting on an earlier sibling, in the ordering gate.
    impl.storageTrieCursor(chunked) = kec256(ByteString("excluded-earlier"))
    val peer = PeerTestHelpers.createTestPeer("excluded-peer", testKit.createTestProbe[Any]().ref.toClassic)
    val late = StorageTask
      .createStorageTask(chunked, kec256(ByteString("excluded-chunked-root")))
      .copy(next = kec256(ByteString("excluded-later")))
    impl.applyOrderedStorageChunk(peer, late, doneSlots, Seq.empty)
    // A trie with no task left in any queue.
    impl.pendingAccountTries(partial) = TestTries.rootOnly()

    kit.run(StorageRangeCoordinator.ForceCompleteStorage)

    controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    excluded(queued).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageAbandoned)
    excluded(queued).map(_.claimedStorageRoot) shouldBe Some(queuedRoot)
    excluded(chunked) shouldBe defined
    excluded(partial) shouldBe defined
  }

  it should "report nothing, keep its work and try again when the record cannot be written (P3)" taggedAs UnitTest in {
    val (impl, kit, controller) = excludedFixture()
    val account = kec256(ByteString("excluded-failed-write"))
    kit.run(
      StorageRangeCoordinator.AddStorageTasks(
        Seq(StorageTask.createStorageTask(account, kec256(ByteString("excluded-failed-write-root"))))
      )
    )
    progressSource.failSync = true
    try kit.run(StorageRangeCoordinator.ForceCompleteStorage)
    finally progressSource.failSync = false
    controller.expectNoMessage(50.millis)
    impl.tasks.map(_.accountHash) should contain(account)
    excluded(account) shouldBe None

    kit.run(StorageRangeCoordinator.ForceCompleteStorage) // the retry its timer sends
    controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    excluded(account) shouldBe defined
  }

  // Spec 022 review items 5, 6 and 7 (vault F2, F3, F4; beacon W-2; hunter W4).
  private def emptyAnswers(
      impl: StorageRangeCoordinatorImpl,
      batch: Seq[StorageTask],
      peerId: String,
      times: Int
  ): Unit =
    val peer = PeerTestHelpers.createTestPeer(peerId, testKit.createTestProbe[Any]().ref.toClassic)
    batch.foreach(confirmRoot(impl, _))
    (1 to times).foreach { i =>
      val response = StorageRanges(i, Seq.empty, Seq.empty)
      val job =
        new StorageRangeCoordinator.PendingResponse(i, 0L, peer, batch, BigInt(1024), response, 100L, System.nanoTime())
      job.ready = true
      impl.pendingResponses.enqueue(job)
      impl.drainProcessedResponses()
      impl.tasks.clear()
    }

  "One message's decisions" should "reach the disk under one fsync, when the message ends" taggedAs UnitTest in {
    val (impl, kit, _) = excludedFixture()
    val batch =
      (0 until 128).map(i =>
        StorageTask.createStorageTask(kec256(ByteString(s"excluded-batch-$i")), kec256(ByteString(s"r$i")))
      )
    emptyAnswers(impl, batch, "batch-peer", times = 4)
    val before = progressSource.syncs
    emptyAnswers(impl, batch, "batch-peer", times = 1) // the fifth empty answer: every task of the batch is skipped
    withClue("nothing is written inside the handler: ")(progressSource.syncs shouldBe before)
    impl.excludedRecorder.pending shouldBe true

    kit.run(StorageRangeCoordinator.StorageCheckCompletion)

    progressSource.syncs shouldBe before + 1
    batch.foreach(t => excluded(t.accountHash) shouldBe defined)
  }

  it should "survive a failed write: the handler does not throw, the phase waits, and the next message writes them" taggedAs UnitTest in {
    val (impl, kit, controller) = excludedFixture()
    val task =
      StorageTask.createStorageTask(kec256(ByteString("excluded-retry")), kec256(ByteString("excluded-retry-root")))
    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)

    progressSource.failSync = true
    try
      noException should be thrownBy emptyAnswers(impl, Seq(task), "retry-peer", times = 5)
      kit.run(StorageRangeCoordinator.StorageCheckCompletion) // its write fails, and it stays staged
      kit.isAlive shouldBe true
      impl.excludedRecorder.pending shouldBe true
      excluded(task.accountHash) shouldBe None

      kit.run(StorageRangeCoordinator.StorageCheckCompletion)
      withClue("no clean end of the phase over a decision not on disk: ") {
        controller.expectNoMessage(50.millis)
      }
    finally progressSource.failSync = false

    // The end of a message tries a failing store once a second.
    eventually(timeout(5.seconds)) {
      kit.run(StorageRangeCoordinator.StorageCheckCompletion)
      excluded(task.accountHash) shouldBe defined
    }
    impl.excludedRecorder.pending shouldBe false
    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
  }

  // Spec 022 review item 1 (hunter C1, vault F3): what a supervisor restart loses.
  private def supervised(
      controller: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      flatSlots: FlatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      recordStorageDone: Boolean = false
  ) =
    testKit.spawn(
      Behaviors
        .supervise(
          StorageRangeCoordinator(
            stateRoot = kec256(ByteString("excluded-restart-root")),
            networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]().ref,
            requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
            maxAccountsPerBatch = 8,
            maxInFlightRequests = 8,
            requestTimeout = 30.seconds,
            snapSyncController = controller,
            flatBatchEcOverride = Some(scala.concurrent.ExecutionContext.parasitic),
            stateIngest = ingestOver(flatSlots),
            recordStorageDone = recordStorageDone,
            recordExcluded = true
          )
        )
        // As the controller's spawn sites supervise it, with a shorter backoff.
        .onFailure[Throwable](
          org.apache.pekko.actor.typed.SupervisorStrategy
            .restartWithBackoff(1.millis, 10.millis, 0.0)
            .withMaxRestarts(3)
        )
    )

  /** A coordinator that has been through a supervisor restart whose record could not be written: what it held is gone.
    */
  private def restartedWithoutARecord(
      controller: org.apache.pekko.actor.typed.ActorRef[SNAPSyncController.Command],
      source: EphemDataSource,
      lost: StorageTask
  ) =
    val coordinator = supervised(controller, new FlatSlotStorage(source), recordStorageDone = true)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(lost))
    val alive = testKit.createTestProbe[StorageRangeCoordinator.SyncStatistics]()
    coordinator ! StorageRangeCoordinator.StorageGetProgress(alive.ref)
    alive.receiveMessage(30.seconds)
    progressSource.failSync = true
    try
      coordinator ! StorageRangeCoordinator.StorageGetProgress(null) // the handler throws: a supervisor restart
      coordinator ! StorageRangeCoordinator.StorageGetProgress(alive.ref) // answered by the new incarnation
      alive.receiveMessage(30.seconds)
    finally progressSource.failSync = false
    withClue("the restart's own record failed, so only the file has it: ")(excluded(lost.accountHash) shouldBe None)
    coordinator

  private def writeTaskFile(entries: Seq[(ByteString, ByteString)]): java.nio.file.Path =
    val file = java.nio.file.Files.createTempFile("excluded-task-file", ".bin")
    file.toFile.deleteOnExit()
    java.nio.file.Files.write(file, entries.flatMap { case (a, r) => (a ++ r).toArray }.toArray)
    file

  // Spec 022 round 2 review B (hunter W1): a restart, then a clean end of the phase, whose controller then wipes the markers.
  "A restarted coordinator" should "read the task file back before a clean end of the phase" taggedAs UnitTest in {
    val lost = StorageTask.createStorageTask(fileAccount("clean-lost"), fileRoot("clean-lost"))
    val finished = (fileAccount("clean-done"), fileRoot("clean-done"))
    val source = EphemDataSource()
    val appState = new AppStateStorage(source)
    val file = writeTaskFile(Seq(lost.accountHash -> lost.storageRoot, finished))
    appState.putSnapSyncStorageFilePath(file.toString).commit()
    new SnapStorageDoneStorage(source).markDone(Seq(finished)).commit()
    taskFilePointer = Some(appState)
    try
      val controller = testKit.createTestProbe[SNAPSyncController.Command]()
      val coordinator = restartedWithoutARecord(controller.ref, source, lost)
      coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
      controller.fishForMessage(30.seconds) {
        case SNAPSyncController.StorageRangeSyncComplete =>
          org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.complete
        case _ => org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.continueAndIgnore
      }
      withClue("durable before the clean end that wipes the markers: ") {
        excluded(lost.accountHash) shouldBe defined
      }
      excluded(finished._1) shouldBe None
    finally taskFilePointer = None
  }

  // B-080 (T061a): the same loss as above, ended by a force-complete instead of a clean end. The live run that was meant to
  // show this had no task file (PC2), and the other force-complete cases here run on a coordinator that was never given
  // the tasks, not on one that has been through a supervisor restart.
  it should "read the task file back at a force-complete too, and report it only once what the restart lost is durable" taggedAs UnitTest in {
    val lost = StorageTask.createStorageTask(fileAccount("forced-lost"), fileRoot("forced-lost"))
    val finished = (fileAccount("forced-done"), fileRoot("forced-done"))
    val source = EphemDataSource()
    val appState = new AppStateStorage(source)
    val file = writeTaskFile(Seq(lost.accountHash -> lost.storageRoot, finished))
    appState.putSnapSyncStorageFilePath(file.toString).commit()
    new SnapStorageDoneStorage(source).markDone(Seq(finished)).commit()
    taskFilePointer = Some(appState)
    try
      val controller = testKit.createTestProbe[SNAPSyncController.Command]()
      val coordinator = restartedWithoutARecord(controller.ref, source, lost)
      coordinator ! StorageRangeCoordinator.ForceCompleteStorage
      controller.fishForMessage(30.seconds) {
        case SNAPSyncController.StorageRangeSyncForceCompleted =>
          org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.complete
        case _ => org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.continueAndIgnore
      }
      withClue("durable before the force-complete is reported to the controller: ") {
        excluded(lost.accountHash).map(_.claimedStorageRoot) shouldBe Some(lost.storageRoot)
      }
      withClue("an account with its done marker was finished, and is not owed: ") {
        excluded(finished._1) shouldBe None
      }
    finally taskFilePointer = None
  }

  it should "wait for the task file's pointer: it is persisted just after the account phase's end reaches this actor" taggedAs UnitTest in {
    val lost = StorageTask.createStorageTask(fileAccount("late-pointer"), fileRoot("late-pointer"))
    val source = EphemDataSource()
    val appState = new AppStateStorage(source)
    val file = writeTaskFile(Seq(lost.accountHash -> lost.storageRoot))
    taskFilePointer = Some(appState)
    try
      val controller = testKit.createTestProbe[SNAPSyncController.Command]()
      val coordinator = restartedWithoutARecord(controller.ref, source, lost)
      coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
      var heard = Seq.empty[SNAPSyncController.Command]
      try while true do heard = heard :+ controller.receiveMessage(200.millis)
      catch case _: AssertionError => ()
      withClue("no clean end yet: ")(heard should not contain SNAPSyncController.StorageRangeSyncComplete)
      appState.putSnapSyncStorageFilePath(file.toString).commit()
      coordinator ! StorageRangeCoordinator.StorageCheckCompletion
      controller.fishForMessage(30.seconds) {
        case SNAPSyncController.StorageRangeSyncComplete =>
          org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.complete
        case _ => org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.continueAndIgnore
      }
      excluded(lost.accountHash) shouldBe defined
    finally taskFilePointer = None
  }

  // spec 022 T050a (vault, forge N-c): the wait is by the clock, not a count of the checks that happen to come.
  it should "not let a burst of checks use up the wait for the task file's pointer" taggedAs UnitTest in {
    val lost = StorageTask.createStorageTask(fileAccount("burst-pointer"), fileRoot("burst-pointer"))
    val source = EphemDataSource()
    val appState = new AppStateStorage(source)
    val file = writeTaskFile(Seq(lost.accountHash -> lost.storageRoot))
    taskFilePointer = Some(appState)
    try
      val controller = testKit.createTestProbe[SNAPSyncController.Command]()
      val coordinator = restartedWithoutARecord(controller.ref, source, lost)
      coordinator ! StorageRangeCoordinator.NoMoreStorageTasks
      (1 to 20).foreach(_ => coordinator ! StorageRangeCoordinator.StorageCheckCompletion)
      val alive = testKit.createTestProbe[StorageRangeCoordinator.SyncStatistics]()
      coordinator ! StorageRangeCoordinator.StorageGetProgress(alive.ref)
      alive.receiveMessage(30.seconds)
      var heard = Seq.empty[SNAPSyncController.Command]
      try while true do heard = heard :+ controller.receiveMessage(200.millis)
      catch case _: AssertionError => ()
      withClue("twenty checks in a moment are not two minutes: ") {
        heard should not contain SNAPSyncController.StorageRangeSyncComplete
      }
      appState.putSnapSyncStorageFilePath(file.toString).commit()
      coordinator ! StorageRangeCoordinator.StorageCheckCompletion
      controller.fishForMessage(30.seconds) {
        case SNAPSyncController.StorageRangeSyncComplete =>
          org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.complete
        case _ => org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes.continueAndIgnore
      }
      excluded(lost.accountHash) shouldBe defined
    finally taskFilePointer = None
  }

  it should "start the wait for the task file's pointer once, by a timer" taggedAs UnitTest in {
    val rig = new TaskFileRig(Nil, restartedIncarnation = true)
    try
      rig.appState.putSnapSyncStorageFilePath("").commit()
      rig.kit.retrieveAllEffects()
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      rig.kit.run(StorageRangeCoordinator.StorageCheckCompletion)
      rig.kit.run(StorageRangeCoordinator.StorageCheckCompletion)
      val timers = rig.kit.retrieveAllEffects().collect {
        case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t
      }
      timers.count(_.msg == StorageRangeCoordinator.TaskFilePointerWaitOver) shouldBe 1
      timers.find(_.msg == StorageRangeCoordinator.TaskFilePointerWaitOver).get.delay shouldBe
        com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedSweep.PointerWaitLimit
    finally taskFilePointer = None
  }

  // spec 022 T050a (vault W2, beacon 5a review): at about 0.8 ms a hash Sepolia's sweep takes about 3.5 h, and no cap on
  // the whole of it may call that hung. A chunk goes through, and the next read of the done markers waits on a gate.
  it should "not call a sweep hung while chunks keep finishing, and call it hung when they stop" taggedAs UnitTest in {
    val inSecondChunk = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    val thread = new java.util.concurrent.atomic.AtomicReference[Thread]()
    val offTheActor = new scala.concurrent.ExecutionContext:
      def execute(runnable: Runnable): Unit =
        val t = new Thread(runnable, "sweep-under-test")
        thread.set(t)
        t.start()
      def reportFailure(cause: Throwable): Unit = ()
    val reads = new java.util.concurrent.atomic.AtomicInteger(0)
    val gated = new EphemDataSource(Map.empty):
      override def multiGetOptimized(
          namespace: com.chipprbots.ethereum.db.dataSource.DataSource.Namespace,
          keys: Seq[Array[Byte]]
      ): Seq[Option[Array[Byte]]] =
        if reads.incrementAndGet() == 2 then
          inSecondChunk.countDown()
          release.await()
        super.multiGetOptimized(namespace, keys)
    // Exactly two chunks of the replay's size.
    val entries = (0 until 2 * com.chipprbots.ethereum.blockchain.sync.snap.GatedTaskFileReplay.DefaultChunkEntries)
      .map(i => fileAccount(s"slow-$i") -> fileRoot(s"slow-$i"))
    val rig = new TaskFileRig(entries, flatBatchEc = offTheActor, sourceOverride = Some(gated))
    try
      val before = reads.get()
      withClue("the rig's own reads: ")(before shouldBe 0)
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      val token = rig.kit
        .retrieveAllEffects()
        .collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t.msg }
        .collectFirst { case StorageRangeCoordinator.TaskFileSweepTimedOut(t) => t }
        .get
      inSecondChunk.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true

      rig.kit.run(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
      withClue("a chunk finished since the sweep began, so it goes on, and the watchdog looks again: ") {
        rig.kit
          .retrieveAllEffects()
          .collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t.msg } shouldBe
          Seq(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
      }
      drainSelf(rig.kit)
      rig.controller.expectNoMessage(50.millis)

      rig.kit.run(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    finally
      release.countDown()
      Option(thread.get()).foreach(_.join(30000))
      taskFilePointer = None
  }

  // A retry must not take the liveness timer's key: that timer is what brings any stalled coordinator back.
  it should "leave the periodic check running when the task file's accounts cannot be written at a clean end" taggedAs UnitTest in {
    val account = fileAccount("clean-store-failed")
    val rig = new TaskFileRig(Seq(account -> fileRoot("clean-store-failed")), restartedIncarnation = true)
    try
      rig.kit.retrieveAllEffects()
      progressSource.failSync = true
      try
        rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
        drainSelf(rig.kit)
      finally progressSource.failSync = false
      val timersStarted =
        rig.kit.retrieveAllEffects().collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] =>
          t.msg
        }
      timersStarted should not contain StorageRangeCoordinator.StorageCheckCompletion
      rig.controller.expectNoMessage(50.millis)

      rig.kit.run(StorageRangeCoordinator.StorageCheckCompletion) // the periodic one
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      excluded(account) shouldBe defined
    finally taskFilePointer = None
  }

  // Spec 022 round 2 review B, vault N2: storage-writer-dispatcher has one thread.
  "A healthy coordinator" should "not read the task file for a clean end of the phase" taggedAs UnitTest in {
    val rig = new TaskFileRig(Seq(fileAccount("healthy-clean") -> fileRoot("healthy-clean")))
    try
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      excluded(fileAccount("healthy-clean")) shouldBe None
    finally taskFilePointer = None
  }

  it should "not read the task file for a force-complete when it was given every task itself" taggedAs UnitTest in {
    val rig = new TaskFileRig(Seq(fileAccount("healthy-forced") -> fileRoot("healthy-forced")))
    try
      val queued = fileAccount("healthy-queued")
      rig.kit.run(
        StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(queued, fileRoot("queued"))))
      )
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(queued) shouldBe defined
      withClue("all it was given is in memory, so the file adds nothing: ") {
        excluded(fileAccount("healthy-forced")) shouldBe None
      }
    finally taskFilePointer = None
  }

  /** A task-file read that has begun and is stuck in its first chunk, on a thread of its own, until `finish()`. */
  final private class HungRead:
    val inRead = new java.util.concurrent.CountDownLatch(1)
    private val release = new java.util.concurrent.CountDownLatch(1)
    private val thread = new java.util.concurrent.atomic.AtomicReference[Thread]()
    val ec: scala.concurrent.ExecutionContext = new scala.concurrent.ExecutionContext:
      def execute(runnable: Runnable): Unit =
        val t = new Thread(runnable, "hung-sweep-under-test")
        thread.set(t)
        t.start()
      def reportFailure(cause: Throwable): Unit = ()
    val source: EphemDataSource = new EphemDataSource(Map.empty):
      override def multiGetOptimized(
          namespace: com.chipprbots.ethereum.db.dataSource.DataSource.Namespace,
          keys: Seq[Array[Byte]]
      ): Seq[Option[Array[Byte]]] =
        inRead.countDown()
        release.await()
        super.multiGetOptimized(namespace, keys)
    def finish(): Unit =
      release.countDown()
      Option(thread.get()).foreach(_.join(30000))

  /** Force-complete into a sweep that hangs, and take the watchdog's looks: the first gives no verdict, since the work
    * had not begun by a look before it, and the second calls it hung.
    */
  private def hangThenLook(rig: TaskFileRig, hung: HungRead): Unit =
    rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
    val token = rig.kit
      .retrieveAllEffects()
      .collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t.msg }
      .collectFirst { case StorageRangeCoordinator.TaskFileSweepTimedOut(t) => t }
      .get
    hung.inRead.await(30, java.util.concurrent.TimeUnit.SECONDS) shouldBe true
    rig.kit.run(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
    drainSelf(rig.kit)
    rig.controller.expectNoMessage(50.millis)
    rig.kit.run(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
    drainSelf(rig.kit)

  it should "treat a read of the task file that hangs as unreadable, and take no later answer" taggedAs UnitTest in {
    val hung = new HungRead
    val rig = new TaskFileRig(
      Seq(fileAccount("hung") -> fileRoot("hung")),
      flatBatchEc = hung.ec,
      sourceOverride = Some(hung.source)
    )
    try
      hangThenLook(rig, hung)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      hung.finish()
      drainSelf(rig.kit)
      rig.controller.expectNoMessage(50.millis)
    finally
      hung.finish()
      taskFilePointer = None
  }

  // spec 022 T050a (beacon F4): a sweep queued behind more than the watchdog's look of flat-batch writes was called hung
  // before it read anything, which costs a walk and a scan. Held here on an executor nothing has run.
  it should "not call a sweep hung that has not begun: the clock starts when the work starts" taggedAs UnitTest in {
    val ec = new com.chipprbots.ethereum.blockchain.sync.snap.actors.healing.ManualExecutionContext
    val account = fileAccount("queued-behind-writes")
    val rig = new TaskFileRig(Seq(account -> fileRoot("queued-behind-writes")), flatBatchEc = ec)
    try
      rig.appState.stampSnapHealInvariant().commit()
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      val token = rig.kit
        .retrieveAllEffects()
        .collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t.msg }
        .collectFirst { case StorageRangeCoordinator.TaskFileSweepTimedOut(t) => t }
        .get
      (1 to 3).foreach { _ =>
        rig.kit.run(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
        withClue("it goes on, and the watchdog looks again: ") {
          rig.kit
            .retrieveAllEffects()
            .collect { case t: org.apache.pekko.actor.testkit.typed.Effect.TimerScheduled[?] => t.msg } shouldBe
            Seq(StorageRangeCoordinator.TaskFileSweepTimedOut(token))
        }
        drainSelf(rig.kit)
        rig.controller.expectNoMessage(50.millis)
      }
      stillTrusted(rig)

      ec.runNext()
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(account) shouldBe defined
      stillTrusted(rig)
    finally taskFilePointer = None
  }

  it should "take nothing from a read a replaced incarnation started" taggedAs UnitTest in {
    val rig = new TaskFileRig(Seq(fileAccount("old-read") -> fileRoot("old-read")))
    try
      rig.kit.run(
        StorageRangeCoordinator.TaskFileSwept(
          -1L,
          com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedTaskFile.Outcome.Recorded(5L)
        )
      )
      withClue("it is not the read this one is waiting for: ")(rig.kit.selfInbox().hasMessages shouldBe false)
    finally taskFilePointer = None
  }

  it should "call a task file of another size than was recorded unreadable, and go on" taggedAs UnitTest in {
    val account = fileAccount("wrong-size")
    val rig = new TaskFileRig(Seq(account -> fileRoot("wrong-size")))
    try
      rig.appState.putSnapSyncStorageFileCount(Some(99L)).commit()
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(account) shouldBe None
    finally taskFilePointer = None
  }

  // spec 022 T050a, the user's decision of 2026-10-31: where the bookkeeping has lost something, the marker cannot stand.
  // The walk then covers it, and the node goes on.
  private def markedRig(
      entries: Seq[(ByteString, ByteString)],
      restarted: Boolean = false,
      recordStorageDone: Boolean = true
  ): TaskFileRig =
    val rig = new TaskFileRig(entries, recordStorageDone = recordStorageDone, restartedIncarnation = restarted)
    rig.appState.stampSnapHealInvariant().commit()
    rig

  private def lostTrackOn(rig: TaskFileRig, reasonSays: String) =
    rig.appState.hasSnapHealInvariant() shouldBe false
    rig.appState.getSnapCodeScanOwed().get should include(reasonSays)

  private def stillTrusted(rig: TaskFileRig) =
    rig.appState.hasSnapHealInvariant() shouldBe true
    rig.appState.getSnapCodeScanOwed() shouldBe None

  "A task file that cannot be read" should "withdraw the marker when it is the wrong size" taggedAs UnitTest in {
    val rig = markedRig(Seq(fileAccount("lost-size") -> fileRoot("lost-size")))
    try
      rig.appState.putSnapSyncStorageFileCount(Some(99L)).commit()
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      lostTrackOn(rig, "task file could not be read")
    finally taskFilePointer = None
  }

  it should "withdraw the marker when it is missing" taggedAs UnitTest in {
    val rig = markedRig(Seq(fileAccount("lost-file") -> fileRoot("lost-file")))
    try
      java.nio.file.Files.delete(rig.file)
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      lostTrackOn(rig, "task file could not be read")
    finally taskFilePointer = None
  }

  it should "withdraw the marker when the read hangs" taggedAs UnitTest in {
    val hung = new HungRead
    val rig = new TaskFileRig(
      Seq(fileAccount("lost-hung") -> fileRoot("lost-hung")),
      flatBatchEc = hung.ec,
      sourceOverride = Some(hung.source)
    )
    try
      rig.appState.stampSnapHealInvariant().commit()
      hangThenLook(rig, hung)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      lostTrackOn(rig, "hung")
    finally
      hung.finish()
      taskFilePointer = None
  }

  it should "withdraw the marker at a clean end after a restart, and end the phase" taggedAs UnitTest in {
    val rig = markedRig(Seq(fileAccount("lost-clean") -> fileRoot("lost-clean")), restarted = true)
    try
      java.nio.file.Files.delete(rig.file)
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      lostTrackOn(rig, "task file could not be read")
    finally taskFilePointer = None
  }

  it should "not end the phase while the withdrawal cannot be written, and end it once it can" taggedAs UnitTest in {
    val writesFail = new java.util.concurrent.atomic.AtomicBoolean(false)
    val failing = new EphemDataSource(Map.empty):
      override def updateSync(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
        if writesFail.get() then throw new RuntimeException("cannot write")
        super.updateSync(updates)
    val rig = new TaskFileRig(
      Seq(fileAccount("lost-write") -> fileRoot("lost-write")),
      restartedIncarnation = true,
      sourceOverride = Some(failing)
    )
    try
      rig.appState.stampSnapHealInvariant().commit()
      java.nio.file.Files.delete(rig.file)
      writesFail.set(true)
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      drainSelf(rig.kit)
      rig.controller.expectNoMessage(50.millis)
      rig.appState.hasSnapHealInvariant() shouldBe true

      writesFail.set(false)
      rig.kit.run(StorageRangeCoordinator.StorageCheckCompletion) // the periodic one
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      lostTrackOn(rig, "task file could not be read")
    finally taskFilePointer = None
  }

  it should "keep the marker when the read goes through" taggedAs UnitTest in {
    val rig = markedRig(Seq(fileAccount("read-ok") -> fileRoot("read-ok")), restarted = true)
    try
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      stillTrusted(rig)
    finally taskFilePointer = None
  }

  "A restarted coordinator with no task file" should "withdraw the marker once the wait for the pointer runs out, and end the phase" taggedAs UnitTest in {
    val rig = markedRig(Nil, restarted = true)
    try
      rig.appState.putSnapSyncStorageFilePath("").commit()
      rig.kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      drainSelf(rig.kit)
      withClue("the wait is on: ") {
        rig.controller.expectNoMessage(50.millis)
        stillTrusted(rig)
      }
      rig.kit.run(StorageRangeCoordinator.TaskFilePointerWaitOver)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncComplete)
      lostTrackOn(rig, "no task file")
    finally taskFilePointer = None
  }

  it should "withdraw the marker at a force-complete" taggedAs UnitTest in {
    val rig = markedRig(Nil, restarted = true)
    try
      rig.appState.putSnapSyncStorageFilePath("").commit()
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      lostTrackOn(rig, "no task file")
    finally taskFilePointer = None
  }

  "A restarted coordinator with no done markers" should "owe the scan at a force-complete, so a lazy hand-off cannot write storage complete over what it lost" taggedAs UnitTest in {
    val rig = markedRig(Nil, restarted = true, recordStorageDone = false)
    try
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      lostTrackOn(rig, "no done markers")
    finally taskFilePointer = None
  }

  it should "owe nothing when it has not restarted: it holds all it was given" taggedAs UnitTest in {
    val rig = markedRig(Nil, recordStorageDone = false)
    try
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      stillTrusted(rig)
    finally taskFilePointer = None
  }

  "A healthy coordinator with no task file" should "keep the marker at its own force-complete in the account phase: it lost nothing" taggedAs UnitTest in {
    val rig = markedRig(Nil)
    try
      rig.appState.putSnapSyncStorageFilePath("").commit()
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      stillTrusted(rig)
    finally taskFilePointer = None
  }

  // Spec 022 round 2 review C (hunter W3, vault N3): after a restart of the cycle every entry of the file reads as unfinished.
  it should "stop reading the task file when it stops" taggedAs UnitTest in {
    val ec = new com.chipprbots.ethereum.blockchain.sync.snap.actors.healing.ManualExecutionContext
    val entries = (0 until 10).map(i => fileAccount(s"cancel-$i") -> fileRoot(s"cancel-$i"))
    val rig = new TaskFileRig(entries, flatBatchEc = ec)
    try
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      rig.kit.signal(org.apache.pekko.actor.typed.PostStop)
      while ec.pending > 0 do ec.runNext()
      entries.foreach { case (account, _) => excluded(account) shouldBe None }
    finally taskFilePointer = None
  }

  "A supervisor restart" should "record what it is about to forget" taggedAs UnitTest in {
    val controller = testKit.createTestProbe[SNAPSyncController.Command]()
    val coordinator = supervised(controller.ref)
    val account = kec256(ByteString("excluded-restart"))
    val root = kec256(ByteString("excluded-restart-account-root"))
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(account, root)))
    coordinator ! StorageRangeCoordinator.StorageGetProgress(null) // the handler throws: a supervisor restart
    eventually(excluded(account).map(_.claimedStorageRoot) shouldBe Some(root))
  }

  final private class TaskFileRig(
      entries: Seq[(ByteString, ByteString)],
      recordStorageDone: Boolean = true,
      flatBatchEc: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.parasitic,
      restartedIncarnation: Boolean = false,
      sourceOverride: Option[EphemDataSource] = None
  ):
    val file: java.nio.file.Path = java.nio.file.Files.createTempFile("excluded-task-file", ".bin")
    file.toFile.deleteOnExit()
    java.nio.file.Files.write(file, entries.flatMap { case (a, r) => (a ++ r).toArray }.toArray)
    val controller: TestProbe[Command] = testKit.createTestProbe[SNAPSyncController.Command]()
    val source: EphemDataSource = sourceOverride.getOrElse(EphemDataSource())
    val appState = new AppStateStorage(source)
    appState.putSnapSyncStorageFilePath(file.toString).commit()
    taskFilePointer = Some(appState)
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("excluded-file-root")),
      flatSlotStorage = new FlatSlotStorage(source),
      snapSyncControllerRef = controller.ref,
      recordStorageDone = recordStorageDone,
      flatBatchEcOverride = Some(flatBatchEc),
      restartedIncarnation = restartedIncarnation
    )
    val done = new SnapStorageDoneStorage(source)

  private val fileAccount = (name: String) => kec256(ByteString(s"excluded-file-$name"))
  private val fileRoot = (name: String) => kec256(ByteString(s"excluded-file-root-$name"))

  "A force-complete" should "read what a restart lost back from the task file, minus the done markers" taggedAs UnitTest in {
    val zero = ByteString(new Array[Byte](32))
    val emptyRoot = ByteString(com.chipprbots.ethereum.mpt.MerklePatriciaTrie.EmptyRootHash)
    val rig = new TaskFileRig(
      Seq(
        fileAccount("done") -> fileRoot("done"),
        fileAccount("lost") -> fileRoot("lost"),
        zero -> fileRoot("zero"),
        fileAccount("empty") -> emptyRoot
      )
    )
    try
      rig.done.markDone(Seq(fileAccount("done") -> fileRoot("done"))).commit()

      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)

      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(fileAccount("lost")).map(_.claimedStorageRoot) shouldBe Some(fileRoot("lost"))
      excluded(fileAccount("done")) shouldBe None
      excluded(zero) shouldBe None
      excluded(fileAccount("empty")) shouldBe None
    finally taskFilePointer = None
  }

  it should "report nothing until the task file's accounts are written, and read it once" taggedAs UnitTest in {
    val rig = new TaskFileRig(Seq(fileAccount("retry") -> fileRoot("retry")))
    try
      progressSource.failSync = true
      try
        rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
        drainSelf(rig.kit)
        rig.controller.expectNoMessage(50.millis)
      finally progressSource.failSync = false

      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage) // what its retry timer sends, or the watchdog
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(fileAccount("retry")) shouldBe defined

      java.nio.file.Files.delete(rig.file)
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      withClue("a repeat after it acted does nothing: ")(rig.controller.expectNoMessage(50.millis))
    finally taskFilePointer = None
  }

  it should "go on without a task file that cannot be read: the walk still stands" taggedAs UnitTest in {
    val rig = new TaskFileRig(Nil)
    try
      java.nio.file.Files.delete(rig.file)
      val queued = fileAccount("queued")
      rig.kit.run(
        StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(queued, fileRoot("queued"))))
      )

      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)

      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(queued) shouldBe defined
    finally taskFilePointer = None
  }

  it should "not read the task file without done markers: it would name every account" taggedAs UnitTest in {
    val rig = new TaskFileRig(Seq(fileAccount("no-markers") -> fileRoot("no-markers")), recordStorageDone = false)
    try
      rig.kit.run(StorageRangeCoordinator.ForceCompleteStorage)
      drainSelf(rig.kit)
      rig.controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
      excluded(fileAccount("no-markers")) shouldBe None
    finally taskFilePointer = None
  }

  "A coordinator of a recovery actor" should "write nothing to the excluded set: nothing would read it (vault F4)" taggedAs UnitTest in {
    val controller = testKit.createTestProbe[SNAPSyncController.Command]()
    val (_, kit) = newImpl(
      stateRoot = kec256(ByteString("excluded-recovery-root")),
      flatSlotStorage = new FlatSlotStorage(EphemDataSource()),
      snapSyncControllerRef = controller.ref,
      recordExcluded = false
    )
    val account = kec256(ByteString("excluded-recovery"))
    kit.run(
      StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(account, kec256(ByteString("r")))))
    )
    kit.run(StorageRangeCoordinator.ForceCompleteStorage)
    controller.expectMessage(SNAPSyncController.StorageRangeSyncForceCompleted)
    excluded(account) shouldBe None
  }

  "A give-up" should "record the account as abandoned before it drops its tasks" taggedAs UnitTest in {
    val (impl, _, _) = excludedFixture(deferred = true)
    val account = kec256(ByteString("excluded-give-up"))
    val root = kec256(ByteString("excluded-give-up-root"))
    val task = StorageTask.createStorageTask(account, root)
    val peers = Seq("gu-a", "gu-b", "gu-a").map(id =>
      PeerTestHelpers.createTestPeer(id, testKit.createTestProbe[Any]().ref.toClassic)
    )
    confirmRoot(impl, task)
    peers.zipWithIndex.foreach { case (p, i) =>
      impl.processServedTasks(
        p,
        Seq(task),
        BigInt(1024),
        StorageRanges(requestId = i + 1, slots = Seq(Seq(slotKey(0x10) -> ByteString("bad-value"))), proof = Seq.empty),
        servedCount = 1
      )
      impl.tasks.clear()
      impl.activeTasks.clear()
    }
    impl.abandonedAccounts should contain(account)
    impl.excludedRecorder.flush() shouldBe true // the coordinator's, when the message ends
    excluded(account).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageAbandoned)
    excluded(account).map(_.claimedStorageRoot) shouldBe Some(root)
  }

  // spec 022 T050a, H1: no trie means nothing was written, whatever the response said. A non-empty claimed root is then
  // unverified, so no marker hides it from the sweep, and an excluded entry gives it to healing.
  private val absenceProof = Seq(ByteString(Array.fill(32)(0xab.toByte)))

  // An inbox, not a probe: the kit runs on this thread, so "not sent" can be read straight off it.
  private def trieLessFixture() =
    val controller = org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox[SNAPSyncController.Command]()
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, kit) = newImpl(
      stateRoot = kec256(ByteString("trie-less-state-root")),
      flatSlotStorage = flatSlots,
      snapSyncControllerRef = controller.ref,
      deferredMerkleization = false, // production default: the storage trie is built and committed
      recordStorageDone = true
    )
    val peer = PeerTestHelpers.createTestPeer("trie-less-peer", testKit.createTestProbe[Any]().ref.toClassic)
    (impl, kit, controller, peer, new SnapStorageDoneStorage(flatSlots.dataSource))

  "A completion with no trie" should "take a lone absence on a non-empty root as unverified: an excluded entry, no marker, and the phase still ends" taggedAs UnitTest in {
    val (impl, kit, controller, peer, done) = trieLessFixture()
    val account = kec256(ByteString("trie-less-lone-absence"))
    val root = kec256(ByteString("trie-less-lone-absence-root"))

    impl.applyOrderedStorageChunk(peer, StorageTask.createStorageTask(account, root), Seq.empty, absenceProof)
    // As the coordinator's message loop does at the end of every message.
    impl.excludedRecorder.flush() shouldBe true
    impl.flushPendingFlatBatch()

    impl.pendingDoneMarkers shouldBe empty
    done.isDone(account, root) shouldBe false
    excluded(account).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch)
    excluded(account).map(_.claimedStorageRoot) shouldBe Some(root)
    impl.completedAccountCount shouldBe 1L
    kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
    drainSelf(kit)
    controller.receiveAll() should contain(SNAPSyncController.StorageRangeSyncComplete)
  }

  it should "do so for a real response through the coordinator, and the phase still ends" taggedAs UnitTest in {
    val stateRoot = kec256(ByteString("trie-less-response-state-root"))
    val networkPeerManager = testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val controller = testKit.createTestProbe[SNAPSyncController.Command]()
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val account = kec256(ByteString("trie-less-response"))
    val root = kec256(ByteString("trie-less-response-root"))
    val coordinator = srcProps(
      stateRoot = stateRoot,
      networkPeerManager = networkPeerManager.ref,
      requestTracker = new SNAPRequestTracker()(using classicSystem.scheduler),
      flatSlotStorage = flatSlots,
      maxAccountsPerBatch = 1,
      maxInFlightRequests = 2,
      requestTimeout = 30.seconds,
      snapSyncController = controller.ref,
      initialMaxInFlightPerPeer = 1,
      deferredMerkleization = false,
      recordStorageDone = true,
      recordExcluded = true
    )
    val peer = PeerTestHelpers.createTestPeer("trie-less-response-peer", testKit.createTestProbe[Any]().ref.toClassic)

    coordinator ! StorageRangeCoordinator.StartStorageRangeSync(stateRoot)
    coordinator ! StorageRangeCoordinator.AddStorageTasks(Seq(StorageTask.createStorageTask(account, root)))
    coordinator ! StorageRangeCoordinator.StoragePeerAvailable(peer)
    val request = networkPeerManager
      .expectMessageType[NetworkPeerManagerActor.SendMessageCmd]
      .message
      .asInstanceOf[GetStorageRangesEnc]
      .underlyingMsg
    coordinator ! StorageRangeCoordinator.StorageRangesResponseMsg(
      StorageRanges(request.requestId, slots = Seq.empty, proof = absenceProof)
    )
    coordinator ! StorageRangeCoordinator.NoMoreStorageTasks

    controller.fishForMessage(5.seconds) {
      case SNAPSyncController.StorageRangeSyncComplete => FishingOutcomes.complete
      case _                                           => FishingOutcomes.continueAndIgnore
    }
    excluded(account).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch)
    new SnapStorageDoneStorage(flatSlots.dataSource).isDone(account, root) shouldBe false
  }

  it should "hold the phase's end until the excluded entry is durable" taggedAs UnitTest in {
    val (impl, kit, controller, peer, _) = trieLessFixture()
    val account = kec256(ByteString("trie-less-failed-write"))
    val root = kec256(ByteString("trie-less-failed-write-root"))

    impl.applyOrderedStorageChunk(peer, StorageTask.createStorageTask(account, root), Seq.empty, absenceProof)
    progressSource.failSync = true
    try
      impl.excludedRecorder.flush() shouldBe false
      kit.run(StorageRangeCoordinator.NoMoreStorageTasks)
      drainSelf(kit)
      controller.receiveAll() should not contain SNAPSyncController.StorageRangeSyncComplete
    finally progressSource.failSync = false
    impl.excludedRecorder.flush() shouldBe true
    excluded(account) shouldBe defined
    kit.run(StorageRangeCoordinator.StorageCheckCompletion)
    drainSelf(kit)
    controller.receiveAll() should contain(SNAPSyncController.StorageRangeSyncComplete)
  }

  it should "do the same when a pivot refresh wiped the account's trie and its last sub-range comes back empty" taggedAs UnitTest in {
    val (impl, kit, _, peer, done) = trieLessFixture()
    val account = kec256(ByteString("trie-less-refresh"))
    val root = kec256(ByteString("trie-less-refresh-root"))
    val lower = StorageTask(account, root, next = slotKey(0x01), last = slotKey(0x1f))
    val upper = StorageTask(account, root, next = slotKey(0x20), last = slotKey(0xfe))
    impl.accountSubtaskCounters(account) = (2, 0)
    impl.storageTrieCursor(account) = lower.next

    impl.applyOrderedStorageChunk(peer, lower, Seq(slotKey(0x10) -> ByteString("value-10")), Seq.empty)
    impl.pendingAccountTries.get(account) shouldBe defined

    kit.run(StorageRangeCoordinator.StoragePivotRefreshed(kec256(ByteString("trie-less-refresh-new-root"))))
    impl.pendingAccountTries.get(account) shouldBe None
    impl.accountSubtaskCounters.get(account) shouldBe Some((2, 1)) // what this route rests on: the refresh keeps these

    impl.applyOrderedStorageChunk(peer, upper, Seq.empty, absenceProof)
    impl.excludedRecorder.flush() shouldBe true
    impl.flushPendingFlatBatch()

    impl.accountSubtaskCounters.get(account) shouldBe None
    impl.pendingDoneMarkers shouldBe empty
    done.isDone(account, root) shouldBe false
    excluded(account).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch)
  }

  it should "still mark an account that claims no storage: the empty root is what no slots computes" taggedAs UnitTest in {
    val (impl, _, _, peer, _) = trieLessFixture()
    val account = kec256(ByteString("trie-less-empty-claim"))
    val emptyRoot = ByteString(MerklePatriciaTrie.EmptyRootHash)

    impl.applyOrderedStorageChunk(peer, StorageTask.createStorageTask(account, emptyRoot), Seq.empty, Seq.empty)

    impl.pendingDoneMarkers.map(m => (m._1, m._2)).toSeq shouldBe Seq((account, emptyRoot))
    impl.excludedRecorder.pending shouldBe false
    excluded(account) shouldBe None
  }

  it should "leave a sparse account's empty sub-range to the trie it already has, whose commit computes a real root" taggedAs UnitTest in {
    val (impl, _, _, peer, _) = trieLessFixture()
    val account = kec256(ByteString("trie-less-sparse"))
    val slots = Seq(slotKey(0x10) -> ByteString("value-10"))
    val root = storageRootOf(slots)
    val lower = StorageTask(account, root, next = slotKey(0x01), last = slotKey(0x1f))
    val upper = StorageTask(account, root, next = slotKey(0x20), last = slotKey(0xfe))
    impl.accountSubtaskCounters(account) = (2, 0)
    impl.storageTrieCursor(account) = lower.next

    impl.applyOrderedStorageChunk(peer, lower, slots, Seq.empty)
    impl.applyOrderedStorageChunk(peer, upper, Seq.empty, absenceProof)

    impl.pendingDoneMarkers.map(m => (m._1, m._2)).toSeq shouldBe Seq((account, root))
    impl.excludedRecorder.pending shouldBe false
    excluded(account) shouldBe None
  }

  it should "leave deferred merkleization as it is: no trie is built there, and the marker vouches for flat slots alone" taggedAs UnitTest in {
    val flatSlots = new FlatSlotStorage(EphemDataSource())
    val (impl, _) = newImpl(
      stateRoot = kec256(ByteString("trie-less-deferred-state-root")),
      flatSlotStorage = flatSlots,
      snapSyncControllerRef = testKit.createTestProbe[SNAPSyncController.Command]().ref,
      deferredMerkleization = true,
      recordStorageDone = true
    )
    val peer = PeerTestHelpers.createTestPeer("trie-less-deferred-peer", testKit.createTestProbe[Any]().ref.toClassic)
    val account = kec256(ByteString("trie-less-deferred"))
    val root = kec256(ByteString("trie-less-deferred-root"))

    impl.applyOrderedStorageChunk(peer, StorageTask.createStorageTask(account, root), Seq.empty, absenceProof)

    impl.pendingDoneMarkers.map(m => (m._1, m._2)).toSeq shouldBe Seq((account, root))
    excluded(account) shouldBe None
  }

  "A root mismatch" should "record the account: the computed trie is not the account's" taggedAs UnitTest in {
    val (impl, _, _, _) = doneMarkerFixture()
    val account = kec256(ByteString("excluded-mismatch"))
    val claimed = kec256(ByteString("excluded-mismatch-root"))
    completeAccount(impl, account, claimed)
    impl.excludedRecorder.flush() shouldBe true // the coordinator's, when the message ends
    excluded(account).map(_.reason) shouldBe Some(com.chipprbots.ethereum.db.storage.ExcludedReason.StorageRootMismatch)
    excluded(account).map(_.claimedStorageRoot) shouldBe Some(claimed)
  }

  it should "record nothing when the computed root matches" taggedAs UnitTest in {
    val (impl, _, _, _) = doneMarkerFixture()
    val account = kec256(ByteString("excluded-match"))
    completeAccount(impl, account, storageRootOf(doneSlots))
    excluded(account) shouldBe None
  }
