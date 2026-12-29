package com.chipprbots.ethereum.blockchain.sync.snap.actors.account

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Path

import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.OffActorWrites
import com.chipprbots.ethereum.blockchain.sync.snap.AccountRangeTrie
import com.chipprbots.ethereum.blockchain.sync.snap.AccountTask
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SnapIntakeBudget
import com.chipprbots.ethereum.blockchain.sync.snap.SnapPathTrie
import com.chipprbots.ethereum.blockchain.sync.snap.SnapTrie
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator.AccountGetProgress
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator.StoreAccountChunk
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator.TrieFlushComplete
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator.TrieFlushFailed
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeCoordinator.WorkerRef
import com.chipprbots.ethereum.blockchain.sync.snap.actors.AccountRangeStats
import com.chipprbots.ethereum.blockchain.sync.snap.controller.StateIngest
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdateOptimized
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BfsQueueStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.SnapStorageDoneStorage
import com.chipprbots.ethereum.db.storage.SnapSyncProgressStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** A path-keyed node store that records the account-node paths the trie writes. */
private class RecordingPathNodeStorage extends PathNodeStorage(EphemDataSource()):
  val written: mutable.ArrayBuffer[Seq[Byte]] = mutable.ArrayBuffer.empty

  /** When set, a node write fails as a RocksDB write would (B-190). */
  var failWrites: Boolean = false

  /** How many updates each committed write held, in order. */
  val batches: mutable.ArrayBuffer[Int] = mutable.ArrayBuffer.empty

  private val pathOfKey: mutable.Map[Seq[Byte], Seq[Byte]] = mutable.Map.empty

  override def accountNodeUpsert(nibblePath: Array[Byte], rlp: Array[Byte]): DataSourceUpdateOptimized =
    val update = super.accountNodeUpsert(nibblePath, rlp)
    update.toUpsert.foreach { case (key, _) => pathOfKey(key.toSeq) = nibblePath.toSeq }
    update

  override def commitDirect(updates: Seq[DataUpdate]): Unit =
    if failWrites then throw new java.io.IOException("injected node write failure")
    batches += updates.size
    updates.foreach {
      case DataSourceUpdateOptimized(_, _, upserts) => written ++= upserts.map { case (key, _) => pathOfKey(key.toSeq) }
      case _                                        => ()
    }
    super.commitDirect(updates)

/** Everything `AccountTrieAssembly` needs, as a stub (spec 016 FR-016 (b), C-A3): its `AccountTrieAssemblyState`, the
  * coordinator's `AccountRangeEnv` (with a `StateIngest` whose only live member is `pathNodes`), and the
  * `AccountActivePeersApi`, `AccountTaskLifecycleApi`, `AccountProgressApi`, `AccountRangeCoreApi` and
  * `ContractTaskFilesApi` it calls. State is plain fields; the Api members record their calls. The context is a
  * `BehaviorTestKit`'s, so messages to `ctx.self` land in its self inbox.
  */
private[actors] class StubAccountTrieAssemblyState(
    val ctx: ActorContext[AccountRangeCoordinator.Command],
    val timers: TimerScheduler[AccountRangeCoordinator.Command],
    val networkPeerManager: ActorRef[NetworkPeerManagerActor.Command],
    val requestTracker: SNAPRequestTracker,
    val snapSyncController: ActorRef[SNAPSyncController.Command],
    pathNodeStore: Option[PathNodeStorage]
) extends AccountTrieAssemblyState
    with AccountRangeEnv
    with AccountActivePeersApi
    with AccountTaskLifecycleApi
    with AccountProgressApi
    with AccountRangeCoreApi
    with ContractTaskFilesApi:

  // AccountTrieAssemblyState
  var stateRoot: ByteString = ByteString(Array.fill[Byte](32)(7))
  val pendingTasks: mutable.PriorityQueue[AccountTask] =
    mutable.PriorityQueue.empty[AccountTask](using Ordering.by[AccountTask, BigInt](_.remainingKeyspace).reverse)
  val activeTasks: mutable.Map[BigInt, (AccountTask, WorkerRef, Peer)] = mutable.Map.empty
  val completedTasks: mutable.ArrayBuffer[AccountTask] = mutable.ArrayBuffer.empty
  val workers: mutable.ArrayBuffer[WorkerRef] = mutable.ArrayBuffer.empty
  var accountsDownloaded: Long = 0L
  val startTime: Long = 0L
  var consumedKeyspace: BigInt = BigInt(0)
  val storingTasks: mutable.Map[ByteString, AccountTask] = mutable.Map.empty
  val taskStackTries: mutable.Map[ByteString, SnapTrie] = mutable.Map.empty
  var trieFlushGeneration: Long = 0L
  val contractAccountsFile: Path = Path.of("contract-accounts.bin")
  val contractAccountsOut: BufferedOutputStream = new BufferedOutputStream(new ByteArrayOutputStream())
  var contractAccountsCount: Long = 0L
  val contractStorageFile: Path = Path.of("contract-storage.bin")
  val contractStorageOut: BufferedOutputStream = new BufferedOutputStream(new ByteArrayOutputStream())
  var contractStorageCount: Long = 0L
  val uniqueCodeHashesFile: Path = Path.of("unique-codehashes.bin")
  val uniqueCodeHashesOut: BufferedOutputStream = new BufferedOutputStream(new ByteArrayOutputStream())
  var uniqueCodeHashesCount: Long = 0L

  // AccountRangeEnv (ctx, timers, networkPeerManager, requestTracker, snapSyncController
  // are constructor vals)
  val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(classOf[StubAccountTrieAssemblyState])
  val futureLog: org.slf4j.Logger = log
  val concurrency: Int = 1
  val initialResponseBytesConfig: Int = 524288
  val minResponseBytesConfig: Int = 102400
  val intakeBudget: Option[SnapIntakeBudget] = None
  val resumeProgress: Map[ByteString, ByteString] = Map.empty
  def storageDone: Option[SnapStorageDoneStorage] =
    throw new UnsupportedOperationException("AccountTrieAssembly read storageDone")
  val stateIngest: StateIngest = new StateIngest:
    def appState: AppStateStorage = notReached("appState")
    def flatSlots: FlatSlotStorage = notReached("flatSlots")
    def pathNodes: Option[PathNodeStorage] = pathNodeStore
    def bytecode: EvmCodeStorage = notReached("bytecode")
    def chainReader: BlockchainReader = notReached("chainReader")
    def chainWriter: BlockchainWriter = notReached("chainWriter")
    def durability: StateIngest.Durability = StateIngest.Durability.Default
    def snapProgress: SnapSyncProgressStorage = notReached("snapProgress")
    def storageDone: SnapStorageDoneStorage = notReached("storageDone")
    def bfsQueue: Option[BfsQueueStorage] = notReached("bfsQueue")
    def writes: OffActorWrites = OffActorWrites.Unwatched

  private def notReached(member: String): Nothing =
    throw new UnsupportedOperationException(s"AccountTrieAssembly read StateIngest.$member")

  // AccountActivePeersApi
  def activePeerCount: Int = 0

  // AccountTaskLifecycleApi
  var redispatchCalls: Int = 0
  def tryRedispatchPendingTasks(): Unit = redispatchCalls += 1

  // AccountProgressApi
  val snapshots: mutable.ArrayBuffer[Boolean] = mutable.ArrayBuffer.empty

  /** Called at each snapshot, so that a test can see what was on disk by then. */
  var atSnapshot: () => Unit = () => ()
  def sendProgressSnapshot(durableRequested: Boolean = false): Unit =
    atSnapshot()
    snapshots += durableRequested

  // AccountRangeCoreApi
  val stats: AccountRangeStats = AccountRangeStats(1L, 2L, 3, 0, 0, 1.0, 4L, 5L)
  var stops: Int = 0
  def calculateProgress(): AccountRangeStats = stats
  def onStop(): Unit = stops += 1

  // ContractTaskFilesApi
  def readContractFile(filePath: Path, out: BufferedOutputStream, count: Long): Seq[(ByteString, ByteString)] =
    Seq.empty
  def readUniqueCodeHashes(): Seq[ByteString] = Seq.empty

/** Spec 016 C-A3 stub test (FR-016 (b), T064): `AccountTrieAssembly` mixed into a stub of its state interface, the
  * coordinator environment and the Apis it calls, inside a `BehaviorTestKit` so that the context is real. The cases
  * call the module's chunked store, per-range StackTrie, finalisation and `finalizing` bodies, which read and write
  * `AccountTrieAssemblyState` and write trie nodes to `stateIngest.pathNodes`.
  */
class AccountTrieAssemblySpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  /** The module on its stub, the kit that runs it, and the controller inbox it talks to. `finalizingBehavior` runs the
    * module's `finalizing` behaviour instead of a driver that calls `action`.
    */
  final private class Harness(
      noPositionStore: Boolean = false,
      finalizingBehavior: Boolean = false
  ):
    val controller: TestInbox[SNAPSyncController.Command] = TestInbox[SNAPSyncController.Command]()
    val pns: RecordingPathNodeStorage = new RecordingPathNodeStorage
    private val peerManager = TestInbox[NetworkPeerManagerActor.Command]()
    private val tracker = new SNAPRequestTracker()(using system.classicSystem.scheduler)
    private var action: () => Unit = () => ()
    private var captured: StubAccountTrieAssemblyState & AccountTrieAssembly = null
    val kit: BehaviorTestKit[AccountRangeCoordinator.Command] =
      BehaviorTestKit(Behaviors.setup[AccountRangeCoordinator.Command] { ctx =>
        Behaviors.withTimers { timers =>
          captured = new StubAccountTrieAssemblyState(
            ctx,
            timers,
            peerManager.ref,
            tracker,
            controller.ref,
            Option.unless(noPositionStore)(pns)
          ) with AccountTrieAssembly
          if finalizingBehavior then captured.finalizing()
          else
            Behaviors.receiveMessage { _ =>
              action()
              Behaviors.same
            }
        }
      })
    val module: StubAccountTrieAssemblyState & AccountTrieAssembly = captured

    /** Run `f` on the module while the kit processes a message, as the coordinator's arms do. */
    def call(f: StubAccountTrieAssemblyState & AccountTrieAssembly => Unit): Unit =
      action = () => f(module)
      kit.run(AccountRangeCoordinator.CheckCompletion)

    /** What the module sent to `ctx.self`. */
    def selfMessages(): Seq[AccountRangeCoordinator.Command] = kit.selfInbox().receiveAll()

  private def hash(last: Int): ByteString =
    ByteString(Array.fill[Byte](30)(0) ++ Array((last >> 8).toByte, last.toByte))

  private def accounts(n: Int): Seq[(ByteString, Account)] = (1 to n).map(i => hash(i) -> Account(nonce = UInt256(i)))

  /** The whole keyspace as one task, at the stub's state root, with its cursor past the stored accounts. */
  private def storedTask(m: StubAccountTrieAssemblyState, n: Int): AccountTask =
    AccountTask.createInitialTasks(m.stateRoot, 1).head.copy(next = hash(n + 1))

  "AccountTrieAssembly" should "store a partial response into the range's trie and re-queue the task" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 3)
    m.storingTasks(t.last) = t
    m.stateRoot = ByteString(Array.fill[Byte](32)(9))

    h.call(_.handleStoreAccountChunk(t, accounts(3), 3, storedSoFar = 0, isTaskRangeComplete = false))

    m.accountsDownloaded shouldBe 3L
    h.controller.receiveAll() shouldBe Seq(SNAPSyncController.ProgressAccountsSynced(3L))
    m.storingTasks shouldBe empty
    m.pendingTasks.dequeue() shouldBe t.copy(rootHash = m.stateRoot)
    m.redispatchCalls shouldBe 1
    m.snapshots.toSeq shouldBe Seq(false)
    m.taskStackTries.get(t.last).map(_.getClass) shouldBe Some(classOf[AccountRangeTrie[?]])
    m.completedTasks shouldBe empty
    h.selfMessages() shouldBe Seq(AccountRangeCoordinator.CheckCompletion)
  }

  it should "commit a completed range's trie to `stateIngest.pathNodes` and checkpoint durably" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 4)
    m.storingTasks(t.last) = t

    h.call(_.handleStoreAccountChunk(t, accounts(4), 4, storedSoFar = 0, isTaskRangeComplete = true))

    m.completedTasks.toSeq shouldBe Seq(t.copy(done = true))
    m.taskStackTries shouldBe empty
    h.pns.written should not be empty
    m.snapshots.toSeq shouldBe Seq(true)
    m.pendingTasks shouldBe empty
    m.storingTasks shouldBe empty
    h.selfMessages() shouldBe Seq(AccountRangeCoordinator.CheckCompletion)
  }

  it should "yield to the mailbox after a full chunk and keep the task in storing" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val all = accounts(2001)
    val t = storedTask(m, 2001)
    m.storingTasks(t.last) = t

    h.call(_.handleStoreAccountChunk(t, all, 2001, storedSoFar = 0, isTaskRangeComplete = true))

    m.accountsDownloaded shouldBe 2000L
    m.storingTasks.keySet shouldBe Set(t.last)
    m.completedTasks shouldBe empty
    m.snapshots shouldBe empty
    h.selfMessages() shouldBe Seq(StoreAccountChunk(t, all.drop(2000), 2001, 2000, isTaskRangeComplete = true))
  }

  it should "write a chunk's nodes in one batch before it yields (B-1244)" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val all = accounts(2001)
    val t = storedTask(m, 2001)
    m.storingTasks(t.last) = t

    h.call(_.handleStoreAccountChunk(t, all, 2001, storedSoFar = 0, isTaskRangeComplete = true))
    h.pns.batches should have size 1
    h.pns.batches.head should be > 1900

    h.call(_.handleStoreAccountChunk(t, all.drop(2000), 2001, storedSoFar = 2000, isTaskRangeComplete = true))
    withClue("the last chunk and the range's right boundary: ")(h.pns.batches.size should be <= 3)
    m.completedTasks.toSeq shouldBe Seq(t.copy(done = true))
  }

  it should "write a chunk's nodes before the cursor snapshot that vouches for them (B-1244)" taggedAs UnitTest in {
    Seq(false, true).foreach { rangeComplete =>
      val h = new Harness
      val m = h.module
      val t = storedTask(m, 300)
      m.storingTasks(t.last) = t
      val writtenAtSnapshot = mutable.ArrayBuffer.empty[Int]
      m.atSnapshot = () => writtenAtSnapshot += h.pns.written.size

      h.call(_.handleStoreAccountChunk(t, accounts(300), 300, storedSoFar = 0, isTaskRangeComplete = rangeComplete))

      withClue(s"rangeComplete=$rangeComplete: ") {
        writtenAtSnapshot should have size 1
        writtenAtSnapshot.head should be > 250
        withClue("nothing is written after it: ")(h.pns.written.size shouldBe writtenAtSnapshot.head)
      }
    }
  }

  it should "write a failed chunk's nodes with the deletes of a reset, or neither (B-1244)" taggedAs UnitTest in {
    val store = new RecordingPathNodeStorage
    val trie = batchedTrie(store, skipLeft = false)
    accounts(100).foreach { case (key, account) =>
      trie.update(key.toArray, Account.accountSerializer.toBytes(account))
    }
    store.failWrites = true
    a[java.io.IOException] should be thrownBy trie.flushEmitted()
    a[java.io.IOException] should be thrownBy trie.reset()
    store.batches shouldBe empty

    store.failWrites = false
    trie.flushEmitted()
    withClue("one batch, with the deletes after the nodes: ")(store.batches should have size 1)
    store.batches.head should be > store.written.size
  }

  private def batchedTrie(store: PathNodeStorage, skipLeft: Boolean): AccountRangeTrie[DataUpdate] =
    new AccountRangeTrie[DataUpdate](skipLeft, store.accountNodeUpsert, store.accountNodeRemoval, store.commitDirect)

  it should "store the same rows as one write per node, resumed or not (B-1244)" taggedAs UnitTest in {
    def rows(skipLeft: Boolean)(trieOf: PathNodeStorage => SnapTrie): Map[Seq[Byte], Seq[Byte]] =
      val source = EphemDataSource()
      val store = new PathNodeStorage(source)
      // What an earlier run left on the left boundary, for the resumed trie to delete.
      if skipLeft then (0 to 3).foreach(d => store.writeAccountNode(Array.fill[Byte](d)(0), Array[Byte](1, 2, 3)))
      val trie = trieOf(store)
      accounts(500).foreach { case (key, account) =>
        trie.update(key.toArray, Account.accountSerializer.toBytes(account))
      }
      trie.flushEmitted()
      accounts(700).drop(500).foreach { case (key, account) =>
        trie.update(key.toArray, Account.accountSerializer.toBytes(account))
      }
      trie.suspend()
      source.storage.map { case (key, value) => key.array().toSeq -> value.toSeq }.toMap

    Seq(false, true).foreach { skipLeft =>
      val single = rows(skipLeft)(store =>
        new SnapPathTrie(ByteString.empty, skipLeft, (p, _, b) => store.writeAccountNode(p, b), store.deleteAccountNode)
      )
      single should not be empty
      withClue(s"skipLeft=$skipLeft: ")(rows(skipLeft)(batchedTrie(_, skipLeft)) shouldBe single)
    }
  }

  it should "keep a failed batch and write it at the next flush (B-1244)" taggedAs UnitTest in {
    val store = new RecordingPathNodeStorage
    val trie = batchedTrie(store, skipLeft = false)
    accounts(100).foreach { case (key, account) =>
      trie.update(key.toArray, Account.accountSerializer.toBytes(account))
    }
    store.failWrites = true
    a[java.io.IOException] should be thrownBy trie.flushEmitted()
    store.written shouldBe empty

    store.failWrites = false
    trie.flushEmitted()
    store.batches should have size 1
    store.written should not be empty
    trie.flushEmitted()
    withClue("nothing is written twice: ")(store.batches should have size 1)
  }

  // B-190: a failed store is a local fault. The task's cursor is already past the response, so a re-queue would skip the
  // unstored accounts for good; the run stops instead and the controller restarts SNAP.
  private def assertStoppedOnStoreFault(h: Harness, t: AccountTask, firstUnstored: ByteString): Unit =
    val m = h.module
    withClue("kept as a range with work, its cursor back at the first account not stored (vault review): ")(
      m.storingTasks.toMap shouldBe Map(t.last -> t.copy(next = firstUnstored, pending = false, done = false))
    )
    withClue("not re-queued (its cursor is past the unstored accounts): ")(m.pendingTasks shouldBe empty)
    m.completedTasks shouldBe empty
    m.taskStackTries shouldBe empty
    h.selfMessages() shouldBe empty
    val failures = h.controller.receiveAll().collect { case f: SNAPSyncController.SnapStoreFaulted => f }
    failures.map(_.error) should have size 1
    failures.head.where should startWith("account range")

  it should "stop the account phase, not re-queue, when there is no position store (B-190)" taggedAs UnitTest in {
    val h = new Harness(noPositionStore = true)
    val m = h.module
    val t = storedTask(m, 2)
    m.storingTasks(t.last) = t

    h.call(_.handleStoreAccountChunk(t, accounts(2), 2, storedSoFar = 0, isTaskRangeComplete = true))

    m.accountsDownloaded shouldBe 0L
    assertStoppedOnStoreFault(h, t, hash(1))
  }

  it should "stop the account phase, not re-queue, when a node write fails (B-190)" taggedAs UnitTest in {
    val h = new Harness
    h.pns.failWrites = true
    val m = h.module
    val t = storedTask(m, 4)
    m.storingTasks(t.last) = t

    h.call(_.handleStoreAccountChunk(t, accounts(4), 4, storedSoFar = 0, isTaskRangeComplete = true))

    assertStoppedOnStoreFault(h, t, hash(1))
  }

  it should "leave a straggler after a partial store: the open trie of a range that ends on an empty response (B-525)" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 3)
    m.storingTasks(t.last) = t
    h.call(_.handleStoreAccountChunk(t, accounts(3), 3, storedSoFar = 0, isTaskRangeComplete = false))
    // The next response is empty with a proof: the range is complete, but no store follows, so no commit does either.
    m.taskStackTries.keySet shouldBe Set(t.last)
    withClue("its root is not written: ")(h.pns.written should not contain Seq.empty[Byte])
  }

  it should "commit and drop the open trie of a range completed by an empty response (B-525)" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 3)
    m.storingTasks(t.last) = t
    h.call(_.handleStoreAccountChunk(t, accounts(3), 3, storedSoFar = 0, isTaskRangeComplete = false))
    h.pns.written should not contain Seq.empty[Byte]

    m.commitCompletedTaskTrie(t) shouldBe true

    m.taskStackTries shouldBe empty
    h.pns.written should not be empty
    // Finalisation then finds nothing to commit late.
    m.finalizeTrie() shouldBe Right(m.stateRoot)
  }

  it should "report success for a range with no open trie, and leave the others alone (B-525)" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 3)
    val other =
      new SnapPathTrie(ByteString.empty, false, (path, _, blob) => h.pns.writeAccountNode(path, blob), _ => ())
    m.taskStackTries(hash(99)) = other

    m.commitCompletedTaskTrie(t) shouldBe true

    m.taskStackTries.keySet shouldBe Set(hash(99))
  }

  it should "stop the account phase, and not complete the range, when the commit at its empty end fails (B-525)" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val t = storedTask(m, 3)
    m.storingTasks(t.last) = t
    h.call(_.handleStoreAccountChunk(t, accounts(3), 3, storedSoFar = 0, isTaskRangeComplete = false))
    h.controller.receiveAll()
    h.pns.failWrites = true

    m.commitCompletedTaskTrie(t) shouldBe false

    m.taskStackTries shouldBe empty
    m.completedTasks shouldBe empty
    m.storingTasks.toMap shouldBe Map(t.last -> t.copy(pending = false, done = false))
    val failures = h.controller.receiveAll().collect { case f: SNAPSyncController.SnapStoreFaulted => f }
    failures should have size 1
  }

  it should "commit straggler StackTries on finalisation and report the pivot's root" taggedAs UnitTest in {
    val h = new Harness
    val m = h.module
    val straggler =
      new SnapPathTrie(ByteString.empty, false, (path, _, blob) => h.pns.writeAccountNode(path, blob), _ => ())
    accounts(2).foreach { case (k, a) => straggler.update(k.toArray, Account.accountSerializer.toBytes(a)) }
    m.taskStackTries(hash(99)) = straggler

    m.finalizeTrie() shouldBe Right(m.stateRoot)
    m.taskStackTries shouldBe empty
    h.pns.written should not be empty
  }

  it should "drop a stale finalisation result, answer queries, and report the current generation's result" taggedAs UnitTest in {
    val h = new Harness(finalizingBehavior = true)
    val m = h.module
    m.trieFlushGeneration = 2L
    val root = ByteString(Array.fill[Byte](32)(3))

    h.kit.run(TrieFlushComplete(1L, Right(root)))
    h.kit.run(TrieFlushFailed(1L, "stale"))
    h.kit.isAlive shouldBe true
    h.controller.receiveAll() shouldBe empty

    val progress = TestInbox[AccountRangeStats]()
    h.kit.run(AccountGetProgress(progress.ref))
    progress.receiveAll() shouldBe Seq(m.stats)

    h.kit.signal(PostStop)
    m.stops shouldBe 1

    h.kit.run(TrieFlushComplete(2L, Right(root)))
    h.controller.receiveAll() shouldBe Seq(
      SNAPSyncController.AccountTrieFinalized(root),
      SNAPSyncController.ProgressAccountsTrieFinalized
    )
    h.kit.isAlive shouldBe false
  }

  it should "report a failed finalisation of the current generation" taggedAs UnitTest in {
    val h = new Harness(finalizingBehavior = true)

    h.kit.run(TrieFlushFailed(0L, "boom"))

    h.controller.receiveAll() shouldBe Seq(SNAPSyncController.AccountTrieFinalizationFailed("boom"))
    h.kit.isAlive shouldBe false
  }
