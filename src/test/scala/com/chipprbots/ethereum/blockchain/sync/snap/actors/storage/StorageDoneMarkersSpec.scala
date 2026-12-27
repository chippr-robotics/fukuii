package com.chipprbots.ethereum.blockchain.sync.snap.actors.storage

import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.OffActorWrites
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SnapIntakeBudget
import com.chipprbots.ethereum.blockchain.sync.snap.StorageTask
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator.DoneMarkersWritten
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.blockchain.sync.snap.heal.ExcludedRecorder
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** Everything `StorageDoneMarkers` needs, as a stub (spec 016 FR-016 (b), C-S3): its `StorageDoneMarkersState`, the
  * coordinator's `StorageRangeEnv` (with a `StateIngest` whose only live member is `flatSlots`) and the
  * `StorageTrieFlushApi` it calls in the ordered apply. State is plain fields; the trie-node flushes are counted, and
  * `onTrieFlush` lets a case observe the markers at the instant of a flush. The marker batch runs on
  * `ExecutionContext.parasitic`, so it commits, and its completion message reaches `self` (a `TestInbox`), before the
  * call returns. The core's markers-written arm is not here: a case that needs a batch to count as committed calls
  * `recordMarkersWritten` itself, as that arm does.
  */
private[actors] class StubStorageDoneMarkersState(
    val self: ActorRef[StorageRangeCoordinator.Command],
    flatSlotStore: FlatSlotStorage,
    recordStorageDone: Boolean
) extends StorageDoneMarkersState
    with StorageRangeEnv
    with StorageTrieFlushApi:

  // StorageDoneMarkersState
  var completedTaskCount: Long = 0L
  var inFlightMarkerBatches: Int = 0
  val storageDoneStorage: Option[SnapStorageDoneStorage] =
    Option.when(recordStorageDone)(new SnapStorageDoneStorage(flatSlotStore.dataSource))
  val pendingDoneMarkers: mutable.ArrayBuffer[(ByteString, ByteString)] = mutable.ArrayBuffer.empty
  var doneMarkersDisabled: Boolean = false
  var markerBatchSeq: Long = 0L
  val writerEc: ExecutionContext = ExecutionContext.parasitic

  // StorageRangeEnv (self is a constructor val)
  val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(classOf[StubStorageDoneMarkersState])
  def context: ActorContext[StorageRangeCoordinator.Command] = notReached("context")
  def networkPeerManager: ActorRef[NetworkPeerManagerActor.Command] = notReached("networkPeerManager")
  def requestTracker: SNAPRequestTracker = notReached("requestTracker")
  def snapSyncController: ActorRef[SNAPSyncController.Command] = notReached("snapSyncController")
  val maxAccountsPerBatch: Int = 4
  val maxInFlightRequests: Int = 10
  val requestTimeout: FiniteDuration = 30.seconds
  val configInitialResponseBytes: Int = 1048576
  val configMinResponseBytes: Int = 131072
  val deferredMerkleization: Boolean = true
  val maxConcurrentStorageAccounts: Int = 256
  val intakeBudget: Option[SnapIntakeBudget] = None
  val processing: StorageRangeCoordinator.ProcessingSettings = StorageRangeCoordinator.ProcessingSettings.Inline
  val snapProgressStorage: Option[SnapSyncProgressStorage] = None
  val excludedRecorder: ExcludedRecorder = new ExcludedRecorder(stateIngest.snapProgress, enabled = false, log)
  val stateIngest: StateIngest = new StateIngest:
    def appState: AppStateStorage = notReached("StateIngest.appState")
    def flatSlots: FlatSlotStorage = flatSlotStore
    def pathNodes: Option[PathNodeStorage] = notReached("StateIngest.pathNodes")
    def bytecode: EvmCodeStorage = notReached("StateIngest.bytecode")
    def chainReader: BlockchainReader = notReached("StateIngest.chainReader")
    def chainWriter: BlockchainWriter = notReached("StateIngest.chainWriter")
    def durability: StateIngest.Durability = StateIngest.Durability.Default
    def snapProgress: SnapSyncProgressStorage = notReached("StateIngest.snapProgress")
    def storageDone: SnapStorageDoneStorage = notReached("StateIngest.storageDone")
    def bfsQueue: Option[BfsQueueStorage] = notReached("StateIngest.bfsQueue")
    def writes: OffActorWrites = OffActorWrites.Unwatched

  // StorageTrieFlushApi (counted)
  var trieFlushes: Int = 0

  var onTrieFlush: () => Unit = () => ()

  def flushTrieNodeWrites(): Unit =
    onTrieFlush()
    trieFlushes += 1

  private def notReached(member: String): Nothing =
    throw new UnsupportedOperationException(s"StorageDoneMarkers read $member")

/** Spec 016 C-S3 stub test (FR-016 (b), T068): `StorageDoneMarkers` mixed into a stub of its state interface, the
  * coordinator environment and the trie-flush Api. The cases stage completion markers, write them and read them back
  * through `SnapStorageDoneStorage`, covering the spec 010 R2a rule: a marker is written after its account's trie
  * nodes.
  */
class StorageDoneMarkersSpec extends AnyFlatSpec with Matchers:

  private val AccountA = ByteString(Array.fill[Byte](32)(0x0a))
  private val AccountB = ByteString(Array.fill[Byte](32)(0x0b))
  private val RootA = ByteString(Array.fill[Byte](32)(0x1a))
  private val RootB = ByteString(Array.fill[Byte](32)(0x1b))

  /** A 32-byte slot key whose last byte is `b` (the rest zero). */
  private def key(b: Int): ByteString = ByteString(Array.fill[Byte](31)(0) :+ b.toByte)

  private def module(
      self: TestInbox[StorageRangeCoordinator.Command],
      store: FlatSlotStorage,
      recordStorageDone: Boolean = true
  ): StubStorageDoneMarkersState & StorageDoneMarkers =
    new StubStorageDoneMarkersState(self.ref, store, recordStorageDone) with StorageDoneMarkers

  "StorageDoneMarkers" should "write the staged markers in one batch, after the trie nodes, and no slot" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val source = EphemDataSource()
    val m = module(self, new FlatSlotStorage(source))
    def done: Seq[Boolean] =
      Seq(AccountA -> RootA, AccountB -> RootB).map((a, r) => m.storageDoneStorage.exists(_.isDone(a, r)))
    var doneAtTrieFlush = Seq.empty[Boolean]
    m.onTrieFlush = () => doneAtTrieFlush = done
    m.stageDoneMarker(AccountA, RootA)
    m.stageDoneMarker(AccountB, RootB)
    m.pendingDoneMarkers.toSeq shouldBe Seq(AccountA -> RootA, AccountB -> RootB)
    m.trieFlushes shouldBe 0
    done shouldBe Seq(false, false)

    m.flushDoneMarkers()
    m.trieFlushes shouldBe 1
    doneAtTrieFlush shouldBe Seq(false, false)
    done shouldBe Seq(true, true)
    m.pendingDoneMarkers shouldBe empty
    m.inFlightMarkerBatches shouldBe 1 // until the core has the message
    self.receiveAll() shouldBe Seq(DoneMarkersWritten(2, 1L))
    source
      .scanRange(Namespaces.FlatSlotNamespace, Array.emptyByteArray, Array.fill(65)(0xff.toByte))
      .size shouldBe 0
  }

  it should "flush the trie nodes but submit no batch when nothing is staged" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val m = module(self, new FlatSlotStorage(EphemDataSource()))
    m.flushDoneMarkers()

    m.trieFlushes shouldBe 1
    m.markerBatchSeq shouldBe 0L
    m.inFlightMarkerBatches shouldBe 0
    self.hasMessages shouldBe false
  }

  it should "take back an account's markers, staged and durable, and say when one may still be written" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val m = module(self, new FlatSlotStorage(EphemDataSource()))
    def done(account: ByteString, root: ByteString): Boolean = m.storageDoneStorage.exists(_.isDone(account, root))
    m.stageDoneMarker(AccountA, RootA)
    m.stageDoneMarker(AccountB, RootB)
    m.flushDoneMarkers()
    m.stageDoneMarker(AccountA, RootB)
    (done(AccountA, RootA), done(AccountB, RootB)) shouldBe ((true, true))

    withClue("batch 1 is not known to have committed: ")(m.forgetDoneMarkers(AccountA) shouldBe true)
    m.pendingDoneMarkers shouldBe empty
    (done(AccountA, RootA), done(AccountB, RootB)) shouldBe ((false, true))

    m.recordMarkersWritten(1L)
    m.forgetDoneMarkers(AccountA) shouldBe false
    m.forgetDoneMarkers(AccountB) shouldBe false
    done(AccountB, RootB) shouldBe false
  }

  it should "stage and write no marker when markers are off or disabled" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val off = module(self, new FlatSlotStorage(EphemDataSource()), recordStorageDone = false)
    off.stageDoneMarker(AccountA, RootA)
    off.pendingDoneMarkers shouldBe empty
    off.flushDoneMarkers()

    val disabled = module(self, new FlatSlotStorage(EphemDataSource()))
    disabled.doneMarkersDisabled = true
    disabled.stageDoneMarker(AccountA, RootA)
    disabled.pendingDoneMarkers shouldBe empty
    disabled.flushDoneMarkers()
    disabled.storageDoneStorage.exists(_.isDone(AccountA, RootA)) shouldBe false
    self.hasMessages shouldBe false
  }

  it should "count completed tasks" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val m = module(self, new FlatSlotStorage(EphemDataSource()))
    m.recordCompletedTask(StorageTask(AccountA, RootA, key(0), key(0x7f)))
    m.recordCompletedTask(StorageTask(AccountB, RootB, key(0), key(0x7f)))
    m.completedTaskCount shouldBe 2L
  }
