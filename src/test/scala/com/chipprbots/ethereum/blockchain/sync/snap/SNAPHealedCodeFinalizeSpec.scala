package com.chipprbots.ethereum.blockchain.sync.snap

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe as TypedTestProbe
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor.AutoPilot
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.compiletime.asMatchable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.Command
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.components.Storages
import com.chipprbots.ethereum.db.dataSource.DataSource
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.ExcludedAccount
import com.chipprbots.ethereum.db.storage.ExcludedReason
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.testing.Tags.*

/** SNAP must not claim bytecode recovery is done while the bytecode of healed accounts is missing. (Devnet-8 block
  * 318074: contracts created after the pivot arrived through healing, their code was never requested, and
  * `bytecodeRecoveryDone` was set regardless.) Spec 022 T037: a healing completion cannot reach finalisation with code
  * missing (`CodeDependencySpec`); only a lazy hand-off can, and that does not wait for it.
  *
  * Drives the same entry the lazy-heal handoff uses (`HealingRootUnservable` -> `completeSnapSync()`), as
  * `SNAPLazyHealAnchorSpec` does.
  */
class SNAPHealedCodeFinalizeSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = scaled(Span(10, Seconds)), interval = scaled(Span(50, Millis)))

  private val code = ByteString(Array[Byte](0x60, 0x00, 0x60, 0x00, 0xf3.toByte))
  private val codeHash = kec256(code)

  class Fixture(failExcludedRead: Boolean = false) extends EphemBlockchainTestSetup with TestSyncConfig:
    implicit override lazy val classicSystem: ActorSystem = SNAPHealedCodeFinalizeSpec.this.system.classicSystem

    // The synced batches, each as the keys it writes or removes.
    val syncedBatches: scala.collection.mutable.ArrayBuffer[Set[String]] = scala.collection.mutable.ArrayBuffer.empty

    // Runs at each read of a block's weight, which the hand-off makes after its sample and before it reads what is owed.
    @volatile var atWeightRead: () => Unit = () => ()

    /** The node's one database, recording its synced writes. */
    private trait RecordedSource extends EphemDataSourceComponent:
      override val dataSource: EphemDataSource =
        new EphemDataSource(Map.empty):
          override def get(namespace: DataSource.Namespace, key: DataSource.Key): Option[DataSource.Value] =
            if namespace == Namespaces.ChainWeightNamespace then atWeightRead()
            super.get(namespace, key)
          override def scanRangeLimit(
              namespace: DataSource.Namespace,
              fromKey: Array[Byte],
              toKeyExclusive: Array[Byte],
              limit: Int
          ): Iterator[(Array[Byte], Array[Byte])] =
            if failExcludedRead && namespace == Namespaces.AppStateNamespace then
              throw new RuntimeException("excluded set unreadable")
            else super.scanRangeLimit(namespace, fromKey, toKeyExclusive, limit)
          override def updateSync(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
            val keys = updates.flatMap {
              case com.chipprbots.ethereum.db.dataSource.DataSourceUpdate(_, removed, upserted) =>
                (removed ++ upserted.map(_._1)).map(k => new String(k.toArray, "UTF-8"))
              case _ => Nil
            }.toSet
            syncedBatches.synchronized(syncedBatches += keys)
            super.updateSync(updates)

    override lazy val storagesInstance
        : EphemDataSourceComponent & LocalPruningConfigBuilder & Storages.DefaultStorages =
      new EphemDataSourceComponent
        with RecordedSource
        with LocalPruningConfigBuilder
        with Storages.DefaultStorages
        with com.chipprbots.ethereum.TestInstanceConfigProvider

    val appStateStorage: AppStateStorage = storagesInstance.storages.appStateStorage
    val evmCodeStorage = storagesInstance.storages.evmCodeStorage
    private val pollsAnswered = new AtomicInteger(0)
    private val networkPeerManager: TestProbe = TestProbe()
    networkPeerManager.setAutoPilot(
      new AutoPilot:
        override def run(sender: ActorRef, msg: Any): AutoPilot =
          msg.asMatchable match
            case GetHandshakedPeersCmd(replyTo) =>
              replyTo ! HandshakedPeers(Map.empty)
              pollsAnswered.incrementAndGet()
            case _ => ()
          this
    )
    val parent: TypedTestProbe[SyncProtocol.SyncControllerReply] =
      testKit.createTestProbe[SyncProtocol.SyncControllerReply]()
    private val progressProbe = testKit.createTestProbe[SyncProgress]()

    val pivot: BigInt = BigInt(10_000)
    val root: ByteString = PlacedRoots.root(0x11)

    /** `marked`: a run with a standing marker, which owes no code scan. Without it the run is a repair run, and does.
      */
    def start(marked: Boolean = true): TypedActorRef[SNAPSyncController.Command] =
      if marked then appStateStorage.stampSnapHealInvariant().commit()
      val genesis = Fixtures.Blocks.Genesis.header
      blockchainWriter.save(
        Block(genesis, BlockBody.empty),
        Nil,
        ChainWeight.totalDifficultyOnly(genesis.difficulty.value),
        saveAsBestBlock = true
      )
      val header =
        UnifiedHandOff.windowBelow(this, genesis.copy(number = BlockNumber(pivot), stateRoot = TrieRoot(root)))
      blockchainWriter.storeBlock(Block(header, BlockBody.empty)).commit()
      appStateStorage
        .putSnapSyncAccountsComplete(true)
        .and(appStateStorage.putSnapSyncStorageComplete(true))
        .and(appStateStorage.putSnapSyncBytecodeComplete(true))
        .and(appStateStorage.putSnapSyncPivotBlock(pivot))
        .and(appStateStorage.putSnapSyncStateRoot(root))
        .commit()
      PlacedRoots.place(storagesInstance.storages.flatSlotStorage.dataSource, root)
      given ExecutionContext = system.executionContext
      val snap = testKit.spawn(
        SNAPSyncController(
          blockchainReader,
          blockchainWriter,
          appStateStorage,
          storagesInstance.storages.stateStorage,
          evmCodeStorage,
          storagesInstance.storages.flatSlotStorage,
          networkPeerManager.ref.toTyped[NetworkPeerManagerActor.Command],
          testKit.spawn(PeerEventBusActor.behavior()),
          syncConfig,
          SNAPSyncConfig(deferredMerkleization = false, movingRootDeltaHeal = true),
          system.classicSystem.scheduler,
          CacheBasedBlacklist.empty(100),
          parent.ref,
          // no real healer: over a present root and a standing marker it would call the heal complete before the test does
          childFactories = new RecordingChildFactories(testKit.createTestProbe[ChildSpawn]().ref),
          handoff = Some(UnifiedHandOff.over(this))
        )
      )
      eventually(pollsAnswered.get() should be >= 1)
      snap ! SNAPSyncController.Start
      snap

    def awaitFinalized(): Unit =
      parent.fishForMessage(10.seconds) {
        case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
        case SyncProtocol.HealingImpossible                        => FishingOutcomes.fail("finalisation aborted")
        case _                                                     => FishingOutcomes.continueAndIgnore
      }
      ()

    /** The hand-off is held for what the excluded set says, and tells the parent: nothing here fetches it later. */
    def awaitHeldForExcluded(readFailed: Boolean): Unit =
      parent.fishForMessage(10.seconds) {
        case SyncProtocol.HandoffHeldForExcluded(p, failed) if p == pivot && failed == readFailed =>
          FishingOutcomes.complete
        case SNAPSyncController.SnapSyncFinalized(_) => FishingOutcomes.fail("handed off with accounts left out")
        case _                                       => FishingOutcomes.continueAndIgnore
      }
      appStateStorage.isSnapSyncDone() shouldBe false
      appStateStorage.isStorageRecoveryDone() shouldBe false

    def awaitProcessed(snap: TypedActorRef[SNAPSyncController.Command]): Unit =
      snap ! SNAPSyncController.GetProgress(progressProbe.ref)
      progressProbe.receiveMessage(5.seconds)
      ()

  "SNAPSyncController" should
    "not hold a lazy hand-off for a healed account's bytecode: it finalises with bytecodeRecoveryDone UNSET, so the next " +
    "start's recovery scan fetches the missing code (spec 022 T037)" taggedAs UnitTest in (new Fixture:
      val snap: TypedActorRef[Command] = start()
      snap ! SNAPSyncController.HealedCodeHashes(Seq(ByteString(codeHash)))
      snap ! SNAPSyncController.HealingRootUnservable(root)

      parent.fishForMessage(10.seconds) {
        case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
        case _                                                     => FishingOutcomes.continueAndIgnore
      }
      appStateStorage.isSnapSyncDone() shouldBe true
      appStateStorage.isBytecodeRecoveryDone() shouldBe false
      appStateStorage.isStorageRecoveryDone() shouldBe true
    )

  it should "set bytecodeRecoveryDone at a lazy hand-off when the reported bytecode has been stored" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealedCodeHashes(Seq(ByteString(codeHash)))
    awaitProcessed(snap)
    evmCodeStorage.put(ByteString(codeHash), code).commit() // the bytecode coordinator stored it
    snap ! SNAPSyncController.HealingRootUnservable(root)

    parent.fishForMessage(10.seconds) {
      case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
      case SyncProtocol.HealingImpossible                        => FishingOutcomes.fail("finalisation aborted")
      case _                                                     => FishingOutcomes.continueAndIgnore
    }
    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe true

  it should "finalise immediately, with bytecodeRecoveryDone set, when healing reported no missing bytecode" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)

    parent.fishForMessage(10.seconds) {
      case SNAPSyncController.SnapSyncFinalized(p) if p == pivot => FishingOutcomes.complete
      case _                                                     => FishingOutcomes.continueAndIgnore
    }
    appStateStorage.isBytecodeRecoveryDone() shouldBe true

  // spec 022 review item 3 (vault F1, hunter W3, beacon N-3, forge F3): the set outlives finalisation, and each flag
  // claims only what its own kind of entry says.
  private def excluded(subject: ByteString, reason: ExcludedReason, dormant: Boolean = false): ExcludedAccount =
    ExcludedAccount(subject, reason, dormant = dormant)

  it should "leave bytecodeRecoveryDone UNSET for a code entry, set storageRecoveryDone, and keep the entry (spec 022 D5)" taggedAs UnitTest in new Fixture:
    val progress = new SnapSyncProgressStorage(appStateStorage.dataSource)
    val entry: ExcludedAccount = excluded(codeHash, ExcludedReason.CodeMissing)
    progress.recordExcluded(Seq(entry))
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    appStateStorage.isStorageRecoveryDone() shouldBe true
    progress.excludedPage(None, 10) shouldBe Seq(entry)

  // Left out: storage no block could fetch after the hand-off, so the hand-off waits for it instead of withholding a flag.
  it should "hold the hand-off for an account entry, set no recovery flag, and keep the entry (spec 022 D5)" taggedAs UnitTest in new Fixture:
    val progress = new SnapSyncProgressStorage(appStateStorage.dataSource)
    val entry: ExcludedAccount = excluded(codeHash, ExcludedReason.StorageAbandoned)
    progress.recordExcluded(Seq(entry))
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitHeldForExcluded(readFailed = false)

    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    progress.excludedPage(None, 10) shouldBe Seq(entry)

  it should "hold it for a dormant entry too: nothing has shown that account complete" taggedAs UnitTest in new Fixture:
    val progress = new SnapSyncProgressStorage(appStateStorage.dataSource)
    progress.recordExcluded(Seq(excluded(codeHash, ExcludedReason.StorageSkipped, dormant = true)))
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitHeldForExcluded(readFailed = false)

  // The user's decision, 2026-10-30: the code-only hand-off's end, as the controller sees it.
  it should "finalise on an abandonment with only code entries left: bytecodeRecoveryDone UNSET, the entries kept" taggedAs UnitTest in new Fixture:
    val progress = new SnapSyncProgressStorage(appStateStorage.dataSource)
    val entry: ExcludedAccount = excluded(codeHash, ExcludedReason.CodeMissing)
    progress.recordExcluded(Seq(entry))
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.StateHealingAbandoned
    awaitFinalized()

    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    appStateStorage.isStorageRecoveryDone() shouldBe true
    progress.excludedPage(None, 10) shouldBe Seq(entry)

  it should "set both flags with an empty set" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isStorageRecoveryDone() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe true

  it should "hold the hand-off, with neither recovery flag set, when the excluded set cannot be read (forge N3)" taggedAs UnitTest in new Fixture(
    failExcludedRead = true
  ):
    val snap: TypedActorRef[Command] = start()
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitHeldForExcluded(readFailed = true)

    appStateStorage.isBytecodeRecoveryDone() shouldBe false

  // spec 022 T050a, the user's decision of 2026-10-31: what no walk can vouch for is owed to the recovery scan.
  private val nopLog = org.slf4j.helpers.NOPLogger.NOP_LOGGER

  it should "withhold both recovery flags at the end of a repair run, and settle the debt there" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start(marked = false)
    appStateStorage.getSnapCodeScanOwed() shouldBe defined
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    appStateStorage.isStorageRecoveryDone() shouldBe false
    appStateStorage.getSnapCodeScanOwed() shouldBe None

  // forge W1: a failed task-file sweep is exactly the case where unfinished accounts were never recorded, so an empty
  // excluded set says nothing, and a lazy hand-off has no walk behind it.
  it should "withhold storageRecoveryDone with the owed key on a lazy hand-off and an empty excluded set" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
      .lostTrack(appStateStorage, "the task file could not be read", nopLog) shouldBe true
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    new SnapSyncProgressStorage(appStateStorage.dataSource).excludedPage(None, 10) shouldBe empty
    appStateStorage.isStorageRecoveryDone() shouldBe false

  it should "overwrite a storageRecoveryDone an earlier cycle left set, for the owed key" taggedAs UnitTest in new Fixture:
    appStateStorage.storageRecoveryDone().commit()
    val snap: TypedActorRef[Command] = start(marked = false)
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isStorageRecoveryDone() shouldBe false

  // lostTrack runs on other actors' threads, and the hand-off's batch clears the key: one that lands after the sample,
  // just before the batch is made, has to be seen.
  it should "see a lostTrack that lands late, after the sample of the hand-off" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    awaitProcessed(snap)
    val fired = new java.util.concurrent.atomic.AtomicBoolean(false)
    atWeightRead = () =>
      if fired.compareAndSet(false, true) then
        com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
          .lostTrack(appStateStorage, "a sweep hung, late", nopLog) shouldBe true
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    fired.get() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    appStateStorage.isStorageRecoveryDone() shouldBe false

  it should "overwrite a bytecodeRecoveryDone an earlier cycle left set: leaving it out would not withhold it" taggedAs UnitTest in new Fixture:
    appStateStorage.bytecodeRecoveryDone().commit()
    val snap: TypedActorRef[Command] = start(marked = false)
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isSnapSyncDone() shouldBe true
    appStateStorage.isBytecodeRecoveryDone() shouldBe false

  it should "withhold bytecodeRecoveryDone when a run with a standing marker loses track mid-run" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start()
    com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
      .lostTrack(appStateStorage, "a sweep hung", nopLog) shouldBe true
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isBytecodeRecoveryDone() shouldBe false
    appStateStorage.getSnapCodeScanOwed() shouldBe None

  it should "still withhold after a restart: the debt is durable, whatever the marker says by then" taggedAs UnitTest in new Fixture:
    val before: TypedActorRef[Command] = start()
    com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
      .lostTrack(appStateStorage, "a sweep hung", nopLog) shouldBe true
    testKit.stop(before)
    val after: TypedActorRef[Command] = start() // a clean walk stamped it again, say
    after ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    appStateStorage.isBytecodeRecoveryDone() shouldBe false

  it should "settle the debt in the one synced write of the done flags: no crash can lose it without the flag" taggedAs UnitTest in new Fixture:
    val snap: TypedActorRef[Command] = start(marked = false)
    snap ! SNAPSyncController.HealingRootUnservable(root)
    awaitFinalized()

    val theWrite: Seq[Set[String]] =
      syncedBatches.synchronized(syncedBatches.toSeq).filter(_.contains(AppStateStorage.Keys.SnapSyncDone))
    theWrite.size shouldBe 1
    theWrite.head should contain(AppStateStorage.Keys.BytecodeRecoveryDone)
    theWrite.head should contain(AppStateStorage.Keys.StorageRecoveryDone)
    theWrite.head should contain(AppStateStorage.Keys.SnapCodeScanOwed)

  "SNAPSyncController.bytecodeRecoveryComplete" should
    "be false after a force-completed bytecode phase, or while healed-account code is missing" taggedAs UnitTest in {
      SNAPSyncController.bytecodeRecoveryComplete(0, bytecodePhaseForceCompleted = false) shouldBe true
      SNAPSyncController.bytecodeRecoveryComplete(0, bytecodePhaseForceCompleted = true) shouldBe false
      SNAPSyncController.bytecodeRecoveryComplete(3, bytecodePhaseForceCompleted = false) shouldBe false
    }
