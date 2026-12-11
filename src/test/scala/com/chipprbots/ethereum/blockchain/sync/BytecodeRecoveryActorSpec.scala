package com.chipprbots.ethereum.blockchain.sync

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.StateValidator
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.db.cache.LruCache
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.CachedReferenceCountedStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.HeapEntry
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

/** Unit tests for BytecodeRecoveryActor covering all recovery paths. The actor downloads the gaps the combined scan
  * found; it has no scan of its own since B-217 (what the scan finds is `CombinedRecoveryScan*Spec`'s and
  * `RecoveryScansVerdictSpec`'s).
  *
  * T1: No missing bytecodes → immediate RecoveryComplete, flag committed. T2: Missing present → coordinator receives
  * StartByteCodeSync, completes normally, and nothing is settled before. T3: progress counts each message's count, once
  * (B-494). T4: Coordinator crashes mid-download → Terminated handler commits flag and fires RecoveryComplete. T5: No
  * peer/progress arrives within timeout → abandon fires, RecoveryComplete emitted.
  */
class BytecodeRecoveryActorSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers with Eventually:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

  private val fakeCodeHash: ByteString = ByteString(Array.fill[Byte](32)(0xaa.toByte))
  private val missingOne: Seq[ByteString] = Seq(fakeCodeHash)

  private def newConfig(abandonAfter: FiniteDuration = 10.minutes): SNAPSyncConfig =
    SNAPSyncConfig(storageRecoveryAbandonTimeout = abandonAfter)

  private def newStorages(): (StateStorage, AppStateStorage, EvmCodeStorage) =
    val ds = EphemDataSource()
    val nodeStorage = new NodeStorage(ds)
    val appStateStorage = new AppStateStorage(ds)
    val evmCodeStorage = new EvmCodeStorage(ds)
    val stateStorage = StateStorage(
      ArchivePruning,
      nodeStorage,
      new LruCache[NodeHash, HeapEntry](
        Config.inMemoryPruningNodeCacheConfig,
        Some(CachedReferenceCountedStorage.saveOnlyNotificationHandler(nodeStorage))
      )
    )
    (stateStorage, appStateStorage, evmCodeStorage)

  // The recovery actors take one `StateIngest` (spec 016 T060c, D-T060-2). They read only the stores below; any other
  // member fails loudly, so a test that reaches one is a change in what recovery reads.
  private def recoveryIngest(
      stateStorage: StateStorage,
      appStateStorage: AppStateStorage,
      evmCodeStorage: EvmCodeStorage
  ): StateIngest =
    new StateIngest:
      def appState: AppStateStorage = appStateStorage
      def stateTries: StateStorage = stateStorage
      def flatSlots: FlatSlotStorage = notReached("flatSlots")
      def pathNodes: Option[PathNodeStorage] = notReached("pathNodes")
      def bytecode: EvmCodeStorage = evmCodeStorage
      def chainReader: BlockchainReader = notReached("chainReader")
      def chainWriter: BlockchainWriter = notReached("chainWriter")
      def validatorFactory: MptStorage => StateValidator = notReached("validatorFactory")
      def durability: StateIngest.Durability = StateIngest.Durability.Default
      def trieStore(pivot: BigInt): MptStorage = notReached("trieStore")
      def snapProgress: SnapSyncProgressStorage = notReached("snapProgress")
      def storageDone: SnapStorageDoneStorage = notReached("storageDone")
      def bfsQueue: Option[BfsQueueStorage] = notReached("bfsQueue")
      def writes: OffActorWrites = OffActorWrites.Unwatched

  private def notReached(member: String): Nothing =
    throw new UnsupportedOperationException(s"recovery actor read StateIngest.$member")

  "BytecodeRecoveryActor" should
    "emit RecoveryComplete immediately and commit flag when no bytecodes are missing" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val syncController = TestProbe("syncController_t1")
      val networkPeerManager = TestProbe("networkPeerManager_t1")
      val (stateStorage, appStateStorage, evmCodeStorage) = newStorages()

      val actor: TypedActorRef[BytecodeRecoveryActor.Command] = testKit
        .spawn(
          BytecodeRecoveryActor.testApply(
            stateIngest = recoveryIngest(stateStorage, appStateStorage, evmCodeStorage),
            networkPeerManager = networkPeerManager.ref,
            syncController = syncController.ref.toTyped[Any],
            snapSyncConfig = newConfig(),
            missing = Seq.empty
          ),
          "bytecode-recovery-spec-t1"
        )

      syncController.expectMsg(3.seconds, BytecodeRecoveryActor.RecoveryComplete)
      appStateStorage.isBytecodeRecoveryDone() shouldBe true

      testKit.stop(actor)
    }

  it should
    "spawn coordinator, forward StartByteCodeSync, and emit RecoveryComplete on successful download" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val syncController = TestProbe("syncController_t2")
      val networkPeerManager = TestProbe("networkPeerManager_t2")
      val coordinatorProbe = TestProbe("coordinator_t2")
      val (stateStorage, appStateStorage, evmCodeStorage) = newStorages()

      val actor: TypedActorRef[BytecodeRecoveryActor.Command] = testKit
        .spawn(
          BytecodeRecoveryActor.testApply(
            stateIngest = recoveryIngest(stateStorage, appStateStorage, evmCodeStorage),
            networkPeerManager = networkPeerManager.ref,
            syncController = syncController.ref.toTyped[Any],
            snapSyncConfig = newConfig(),
            missing = missingOne,
            coordinatorForTesting = Some(coordinatorProbe.ref)
          ),
          "bytecode-recovery-spec-t2"
        )

      coordinatorProbe.expectMsgType[snap.actors.ByteCodeCoordinator.StartByteCodeSync](2.seconds)
      // The gap list is complete: the coordinator must be told, or it waits for more tasks and never announces completion.
      coordinatorProbe.expectMsg(2.seconds, snap.actors.ByteCodeCoordinator.NoMoreByteCodeTasks)
      // nothing is settled while the code is not there
      syncController.expectNoMessage(200.millis)
      appStateStorage.isBytecodeRecoveryDone() shouldBe false

      actor ! BytecodeRecoveryActor.ByteCodeDownloadComplete

      syncController.expectMsg(3.seconds, BytecodeRecoveryActor.RecoveryComplete)
      appStateStorage.isBytecodeRecoveryDone() shouldBe true

      testKit.stop(actor)
    }

  it should
    "count downloaded bytecodes by each progress message's count, once (B-494)" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val syncController = TestProbe("syncController_t3")
      val networkPeerManager = TestProbe("networkPeerManager_t3")
      val coordinatorProbe = TestProbe("coordinator_t3")
      val (stateStorage, appStateStorage, evmCodeStorage) = newStorages()
      val missingTen: Seq[ByteString] = (1 to 10).map(i => ByteString(Array.fill[Byte](32)(i.toByte)))

      val actor: TypedActorRef[BytecodeRecoveryActor.Command] = testKit
        .spawn(
          BytecodeRecoveryActor.testApply(
            stateIngest = recoveryIngest(stateStorage, appStateStorage, evmCodeStorage),
            networkPeerManager = networkPeerManager.ref,
            syncController = syncController.ref.toTyped[Any],
            snapSyncConfig = newConfig(),
            missing = missingTen,
            coordinatorForTesting = Some(coordinatorProbe.ref)
          ),
          "bytecode-recovery-spec-t3"
        )

      coordinatorProbe.expectMsgType[snap.actors.ByteCodeCoordinator.StartByteCodeSync](2.seconds)

      // logback-test.xml keeps the root at ERROR, which drops the actor's INFO progress line before LoggingTestKit can
      // see it; admit INFO for the actor's logger (its object's class) for this test only.
      val actorLogger = org.slf4j.LoggerFactory
        .getLogger(BytecodeRecoveryActor.getClass)
        .asInstanceOf[ch.qos.logback.classic.Logger]
      val previousLevel = actorLogger.getLevel
      actorLogger.setLevel(ch.qos.logback.classic.Level.INFO)
      try
        // One response carrying 3 codes is 3 of 10, not 1 (the message) nor 2 (the message counted twice).
        org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
          .info("BYTECODE-RECOVERY 30% — 3 / 10 bytecodes")
          .expect {
            actor ! BytecodeRecoveryActor.ByteCodeDownloadProgress(3L)
          }
        // The count accumulates: one more code is 4 of 10.
        org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
          .info("BYTECODE-RECOVERY 40% — 4 / 10 bytecodes")
          .expect {
            actor ! BytecodeRecoveryActor.ByteCodeDownloadProgress(1L)
          }
        syncController.expectNoMessage(100.millis)
      finally actorLogger.setLevel(previousLevel)

      testKit.stop(actor)
    }

  it should
    "emit RecoveryComplete when coordinator crashes unexpectedly (Terminated handler)" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val syncController = TestProbe("syncController_t4")
      val networkPeerManager = TestProbe("networkPeerManager_t4")
      val coordinatorProbe = TestProbe("coordinator_t4")
      val (stateStorage, appStateStorage, evmCodeStorage) = newStorages()

      val actor: TypedActorRef[BytecodeRecoveryActor.Command] = testKit
        .spawn(
          BytecodeRecoveryActor.testApply(
            stateIngest = recoveryIngest(stateStorage, appStateStorage, evmCodeStorage),
            networkPeerManager = networkPeerManager.ref,
            syncController = syncController.ref.toTyped[Any],
            snapSyncConfig = newConfig(),
            missing = missingOne,
            coordinatorForTesting = Some(coordinatorProbe.ref)
          ),
          "bytecode-recovery-spec-t4"
        )

      coordinatorProbe.expectMsgType[snap.actors.ByteCodeCoordinator.StartByteCodeSync](2.seconds)

      // Kill the coordinator — recovery actor watches it and should handle CoordinatorTerminated
      classicSystem.stop(coordinatorProbe.ref)

      syncController.expectMsg(5.seconds, BytecodeRecoveryActor.RecoveryComplete)
      appStateStorage.isBytecodeRecoveryDone() shouldBe true

      testKit.stop(actor)
    }

  it should
    "abandon and emit RecoveryComplete when no download progress arrives within the timeout" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val syncController = TestProbe("syncController_t5")
      val networkPeerManager = TestProbe("networkPeerManager_t5")
      val coordinatorProbe = TestProbe("coordinator_t5")
      val (stateStorage, appStateStorage, evmCodeStorage) = newStorages()

      val abandonAfter = 400.millis

      val actor: TypedActorRef[BytecodeRecoveryActor.Command] = testKit
        .spawn(
          BytecodeRecoveryActor.testApply(
            stateIngest = recoveryIngest(stateStorage, appStateStorage, evmCodeStorage),
            networkPeerManager = networkPeerManager.ref,
            syncController = syncController.ref.toTyped[Any],
            snapSyncConfig = newConfig(abandonAfter),
            missing = missingOne,
            coordinatorForTesting = Some(coordinatorProbe.ref)
          ),
          "bytecode-recovery-spec-t5"
        )

      coordinatorProbe.expectMsgType[snap.actors.ByteCodeCoordinator.StartByteCodeSync](2.seconds)

      // No ProgressBytecodesDownloaded → progressSeq stays 0 → CheckAbandon(0) fires and abandons
      syncController.expectMsg(abandonAfter * 4, BytecodeRecoveryActor.RecoveryComplete)
      appStateStorage.isBytecodeRecoveryDone() shouldBe true

      testKit.stop(actor)
    }
