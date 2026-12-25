package com.chipprbots.ethereum.blockchain.sync.snap.controller

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.Effect
import org.apache.pekko.actor.testkit.typed.scaladsl.BehaviorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.boundary

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.PeerListSupportNg
import com.chipprbots.ethereum.blockchain.sync.PivotHeaderBootstrap
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.HeaderChainCheck
import com.chipprbots.ethereum.blockchain.sync.snap.PosHeaderFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncConfig
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController.*
import com.chipprbots.ethereum.blockchain.sync.snap.SnapIntakeBudget
import com.chipprbots.ethereum.blockchain.sync.snap.StateValidator
import com.chipprbots.ethereum.blockchain.sync.snap.SyncProgressMonitor
import com.chipprbots.ethereum.consensus.pow.validators.PoWBlockHeaderValidator
import com.chipprbots.ethereum.db.components.EphemDataSourceComponent
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.UInt256
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.utils.Config.SyncConfig

/** Everything `PivotSelector` needs, as a stub (spec 016 FR-016 (b)): its `PivotSelectorState`, the hubs, the
  * environment, the phase flags and the callee Api traits. State is plain vars; the SNAP peers are a settable map; the
  * peer manager is a test inbox; the chain and app-state stores are ephemeral; the Api calls are recorded; the members
  * these tests never reach throw.
  */
private[snap] class StubPivotSelectorState(
    val ctx: ActorContext[SNAPSyncController.Command],
    val timers: TimerScheduler[SNAPSyncController.Command],
    val snapSyncConfig: SNAPSyncConfig,
    val networkPeerManager: ActorRef[NetworkPeerManagerActor.Command],
    chain: EphemBlockchainTestSetup & TestSyncConfig
) extends PivotSelectorState
    with SnapSharedState
    with SnapControllerEnv
    with PhaseFlags
    with PeerPoolApi
    with HandshakedPeersApi
    with BootstrapPeersApi
    with HealingApi
    with LifecycleApi
    with ShutdownApi
    with SnapStartApi
    with SyncingApi
    with AccountRangeStartApi
    with CoordinatorHandles
    with StagnationResetApi
    with PivotRefreshCommitApi:

  // PivotSelectorState
  var clPivotHint: Option[CLPivotHint] = None
  var clHintArrivedAtMs: Option[Long] = None
  var bootstrapRetryCount: Int = 0
  var posChain: Boolean = false
  def isPoSChain: Boolean = posChain
  var ttd: Option[BigInt] = None
  def terminalTotalDifficulty: Option[BigInt] = ttd
  var headerChainCheck: HeaderChainCheck = HeaderChainCheck.LinkOnly
  val bigIntReverseOrdering: Ordering[BigInt] = Ordering[BigInt].reverse
  def BootstrapCheckKey: String = "bootstrap-check"
  val forwardedPeerEvents: mutable.ArrayBuffer[Command] = mutable.ArrayBuffer.empty
  lazy val peerEventArms: PartialFunction[Command, Behavior[Command]] = { case FlushPeerDisconnects =>
    forwardedPeerEvents += FlushPeerDisconnects
    Behaviors.same
  }
  var minPivotHint: BigInt = BigInt(0)
  var pendingPivotRefresh: Option[(BigInt, String)] = None

  // SnapSharedState
  var pivotBlock: Option[BigInt] = None
  var stateRoot: Option[TrieRoot] = None
  var currentPhase: SyncPhase = SyncPhase.Idle
  def progressMonitor: SyncProgressMonitor = notUsed("progressMonitor")
  def requestTracker: SNAPRequestTracker = notUsed("requestTracker")

  // SnapControllerEnv (ctx, timers, snapSyncConfig and networkPeerManager are constructor vals)
  def syncConfig: SyncConfig = chain.syncConfig
  def asyncLog: org.slf4j.Logger = notUsed("asyncLog")
  val appStateStorage: AppStateStorage = chain.storagesInstance.storages.appStateStorage
  def stateStorage: StateStorage = notUsed("stateStorage")
  def evmCodeStorage: EvmCodeStorage = notUsed("evmCodeStorage")
  def flatSlotStorage: FlatSlotStorage = notUsed("flatSlotStorage")
  def validatorFactory: MptStorage => StateValidator = notUsed("validatorFactory")
  def snapValidationEc: ExecutionContext = notUsed("snapValidationEc")
  def blockchainReader: BlockchainReader = chain.blockchainReader
  def blockchainWriter: BlockchainWriter = chain.blockchainWriter
  def peerEventBus: ActorRef[PeerEventBusActor.Command] = notUsed("peerEventBus")
  var syncControllerRef: Option[ActorRef[SyncProtocol.SyncControllerReply]] = None
  def syncController: ActorRef[SyncProtocol.SyncControllerReply] =
    syncControllerRef.getOrElse(notUsed("syncController"))
  def childFactories: ChildFactories = notUsed("childFactories")
  def pathNodeStorageOpt: Option[PathNodeStorage] = None

  // StateIngest (spec 016 T055): forwards to the stores above, read on each call.
  val stateIngest: StateIngest = new ForwardingStateIngest(
    appStateStorage,
    stateStorage,
    flatSlotStorage,
    pathNodeStorageOpt,
    evmCodeStorage,
    blockchainReader,
    blockchainWriter,
    validatorFactory
  )

  // Callee Api traits
  var peers: Map[PeerId, PeerListSupportNg.PeerWithInfo] = Map.empty
  def peersToDownloadFrom: Map[PeerId, PeerListSupportNg.PeerWithInfo] = peers
  def calibratePivotTD(pivot: BlockHeader): Option[BigInt] = None
  def handshakedPeers: Map[PeerId, PeerListSupportNg.PeerWithInfo] = peers
  def handleHandshakedPeersBootstrapReactivity(peers: Map[Peer, PeerInfo]): Unit =
    notUsed("handleHandshakedPeersBootstrapReactivity")
  def evictNonSnapPeers(): Unit = notUsed("evictNonSnapPeers")
  def triggerHealingForMissingNodes(missingNodes: Seq[ByteString]): Unit = notUsed("triggerHealingForMissingNodes")
  var healingStarts: Int = 0
  def startStateHealing(): Unit = healingStarts += 1
  def reopenHealing(): Unit = ()
  def recordCriticalFailure(reason: String): Boolean = notUsed("recordCriticalFailure")
  val dormantEntries: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  def enterDormantMode(reason: String): Behavior[Command] =
    dormantEntries += reason
    Behaviors.same
  def restartSnapSync(reason: String): Behavior[Command] = notUsed("restartSnapSync")
  def onStop(): Unit = notUsed("onStop")
  var snapSyncStarts: Int = 0
  def startSnapSync(): Behavior[Command] =
    snapSyncStarts += 1
    Behaviors.same
  var syncingEntries: Int = 0
  def syncing(): Behavior[Command] =
    syncingEntries += 1
    Behaviors.same
  val accountRangeStarts: mutable.ArrayBuffer[TrieRoot] = mutable.ArrayBuffer.empty
  def startAccountRangeSync(rootHash: TrieRoot): Unit = accountRangeStarts += rootHash
  val stagnationResets: mutable.ArrayBuffer[StagnationWatchdog.ResetReason] = mutable.ArrayBuffer.empty
  def resetStagnationClocks(reason: StagnationWatchdog.ResetReason): Unit = stagnationResets += reason
  val pivotRefreshCommits: mutable.ArrayBuffer[(BigInt, BlockHeader, String)] = mutable.ArrayBuffer.empty
  def completePivotRefreshWithStateRoot(newPivotBlock: BigInt, newPivotHeader: BlockHeader, reason: String): Unit =
    pivotRefreshCommits += ((newPivotBlock, newPivotHeader, reason))

  // CoordinatorHandles (the ChainDownloader handle is real and empty, so `tell` is a no-op)
  def intakeBudget: SnapIntakeBudget = notUsed("intakeBudget")
  protected def stopChild(child: ActorRef[Nothing]): Unit = notUsed("stopChild")

  private def notUsed(what: String): Nothing =
    throw new UnsupportedOperationException(s"$what is not reached by PivotSelectorSpec")

/** Spec 016 M8 stub test (FR-016 (b), T050): `PivotSelector` mixed into a stub of its state interface, capabilities and
  * callee Api traits, inside a `BehaviorTestKit` so that `ctx.log` and the timers are real (timers are recorded as
  * effects). The bootstrap cases run `bootstrapping()` as the kit's own behaviour; the others run a module call while
  * the kit processes a message, as it would in the controller. Nothing waits on a clock: the bootstrap backoff is a
  * recorded timer, and the one wall-clock read (the CL hint's arrival time) is only checked against a fixed value the
  * test sets. The bootstrap completion reads and writes `bootstrapRetryCount`, `pivotBlock`, `stateRoot` and
  * `currentPhase`; the failure path reads and writes `bootstrapRetryCount`; the CL hint writes `clPivotHint` and
  * `clHintArrivedAtMs`.
  */
class PivotSelectorSpec extends AnyFlatSpec with Matchers:

  private val header: BlockHeader = Fixtures.Blocks.ValidBlock.header
  private val pivot: BigInt = header.number.value

  private class CountingDataSourceComponent(counting: com.chipprbots.ethereum.db.dataSource.EphemDataSource)
      extends EphemDataSourceComponent:
    override val dataSource: com.chipprbots.ethereum.db.dataSource.EphemDataSource = counting

  /** The module on its stub, the kit that runs it, and the peer manager inbox. */
  /** @param stepsWhileBootstrapping
    *   the module is in `bootstrapping`, and [[Harness.call]] still runs its function on the module (a message handled
    *   by `bootstrapping` first, then a step of the start that follows it)
    */
  final private class Harness(bootstrapping: Boolean = false, stepsWhileBootstrapping: Boolean = false):
    /** Counts the batches that reach the data source (a `DataSourceBatchUpdate.commit` is one). */
    val dataSourceBatches = new java.util.concurrent.atomic.AtomicInteger(0)
    private val countingDataSource = new com.chipprbots.ethereum.db.dataSource.EphemDataSource(Map.empty):
      override def update(updates: Seq[com.chipprbots.ethereum.db.dataSource.DataUpdate]): Unit =
        if updates.nonEmpty then dataSourceBatches.incrementAndGet()
        super.update(updates)
    val peerManager: TestInbox[NetworkPeerManagerActor.Command] = TestInbox[NetworkPeerManagerActor.Command]()
    val parent: TestInbox[SyncProtocol.SyncControllerReply] = TestInbox[SyncProtocol.SyncControllerReply]()
    private val chain = new EphemBlockchainTestSetup with TestSyncConfig:
      override lazy val storagesInstance
          : EphemDataSourceComponent & LocalPruningConfigBuilder & com.chipprbots.ethereum.db.components.Storages.DefaultStorages =
        // The class comes first in the linearization, so its `dataSource` is set before DefaultStorages builds the
        // stores from it (an `override val` in the anonymous class itself would be set after, and never used).
        new CountingDataSourceComponent(countingDataSource)
          with LocalPruningConfigBuilder
          with com.chipprbots.ethereum.db.components.Storages.DefaultStorages
          with com.chipprbots.ethereum.TestInstanceConfigProvider
    private var action: () => Unit = () => ()
    private var armed = false
    private var captured: StubPivotSelectorState & PivotSelector = null
    val kit: BehaviorTestKit[Command] = BehaviorTestKit(Behaviors.setup[Command] { ctx =>
      Behaviors.withTimers { timers =>
        captured = new StubPivotSelectorState(ctx, timers, SNAPSyncConfig(), peerManager.ref, chain) with PivotSelector
        captured.syncControllerRef = Some(parent.ref)
        if stepsWhileBootstrapping then
          val inner = org.apache.pekko.actor.typed.Behavior.start(captured.bootstrapping(), ctx)
          Behaviors.receive { (context, message) =>
            if armed then
              armed = false
              action()
            else
              val _ = org.apache.pekko.actor.typed.Behavior.interpretMessage(inner, context, message)
            Behaviors.same
          }
        else if bootstrapping then captured.bootstrapping()
        else
          Behaviors.receiveMessage { _ =>
            action()
            Behaviors.same
          }
      }
    })
    val module: StubPivotSelectorState & PivotSelector = captured

    /** Run `f` on the module while the kit processes a message. */
    def call(f: StubPivotSelectorState & PivotSelector => Unit): Unit =
      action = () => f(module)
      armed = true
      kit.run(PollHandshakedPeers)

    /** Run `startSnapSync`'s two pivot steps under a boundary of the core's type, as `startSnapSync` does: the Label
      * reaches the module's members as their `using` parameter. Yields true when both steps fell through.
      */
    def startSteps(): Boolean =
      var fellThrough = false
      call { m =>
        boundary[Behavior[Command]] {
          m.resumeInterruptedBootstrap()
          m.selectPivotAndStart()
          fellThrough = true
          Behaviors.same
        }
      }
      fellThrough

    def scheduledTimers(): Seq[(Any, Command, FiniteDuration)] =
      kit.retrieveAllEffects().collect { case t: Effect.TimerScheduled[?] =>
        (t.key, t.msg.asInstanceOf[Command], t.delay)
      }

    /** Stores a block 0 as the best block (B-656): its weight, and, with `withState`, its state (one account) as the
      * state the node holds, so that regular sync could build on it.
      */
    def storeHead(withState: Boolean = true): Block =
      val root = ByteString(
        MerklePatriciaTrie[Address, Account](chain.scratchState)(using
          Address.hashedAddressEncoder,
          Account.accountSerializer
        ).put(Address(1), Account(UInt256(0), UInt256(2))).getRootHash
      )
      val head = Block(Fixtures.Blocks.Genesis.header.copy(stateRoot = TrieRoot(root)), BlockBody.empty)
      val weight = ChainWeight.totalDifficultyOnly(head.header.difficulty.value)
      if withState then chain.holdState(head, weight)
      else chain.blockchainWriter.save(head, Nil, weight, saveAsBestBlock = true)
      head

  private def peer(id: String, best: BigInt, snap: Boolean = true): (PeerId, PeerListSupportNg.PeerWithInfo) =
    val p = Peer(PeerId(id), new InetSocketAddress("127.0.0.1", 1), TestInbox[PeerActor.Command]().ref, false)
    val status = RemoteStatus(
      capability = Capability.ETH68,
      networkId = 1,
      chainWeight = ChainWeight.zero,
      bestHash = ByteString("head"),
      genesisHash = ByteString("genesis"),
      supportsSnap = snap
    )
    val info =
      PeerInfo(status, ChainWeight.zero, forkAccepted = true, maxBlockNumber = best, bestBlockHash = status.bestHash)
    p.id -> PeerListSupportNg.PeerWithInfo(p, info)

  "PivotSelector" should "commit a fresh bootstrapped pivot, record it as the best block and start account sync" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.bootstrapRetryCount = 3
    h.module.appStateStorage.putSnapSyncBootstrapTarget(pivot).commit()
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(header)))

    h.module.bootstrapRetryCount shouldBe 0
    h.module.pivotBlock shouldBe Some(pivot)
    h.module.stateRoot shouldBe Some(header.stateRoot)
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe Some(pivot)
    h.module.appStateStorage.getSnapSyncStateRoot() shouldBe Some(header.stateRoot.value)
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.module.appStateStorage.getBestBlockNumber() shouldBe pivot
    h.module.blockchainReader.getBlockHeaderByHash(header.hash) shouldBe Some(header)
    h.module.currentPhase shouldBe SyncPhase.AccountRangeSync
    h.module.accountRangeStarts shouldBe Seq(header.stateRoot)
    h.module.healingStarts shouldBe 0
    h.module.syncingEntries shouldBe 1
    h.module.snapSyncStarts shouldBe 0
  }

  it should "go straight to healing on the fresh pivot when every download phase is complete" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.accountsComplete = true
    h.module.storagePhaseComplete = true
    h.module.bytecodePhaseComplete = true
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(header)))

    h.module.pivotBlock shouldBe Some(pivot)
    h.module.currentPhase shouldBe SyncPhase.StateHealing
    h.module.healingStarts shouldBe 1
    h.module.accountRangeStarts shouldBe empty
    h.module.syncingEntries shouldBe 1
  }

  it should "re-select the pivot rather than commit one the SNAP peers have moved far beyond" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.peers = Map(peer("ahead", pivot + 10_000))

    h.kit.run(BootstrapComplete(Some(header)))

    h.module.snapSyncStarts shouldBe 1
    h.module.pivotBlock shouldBe None
    h.module.stateRoot shouldBe None
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe None
    h.module.syncingEntries shouldBe 0
  }

  // B-310: the peers on another chain than the branch do not make the branch's pivot stale
  it should "judge a bootstrapped pivot's freshness without the peers found on another chain than the branch (B-310)" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage
      .putPivotOnBranch(
        com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch(pivot, ByteString(Array.fill[Byte](32)(0x21)))
      )
      .commit()
    h.module.peers = Map(peer("ahead", pivot + 10_000), peer("branch", pivot + 10))
    h.kit.run(PivotBootstrapFailed(PivotHeaderBootstrap.NoPeerOnTheBranch, Set(PeerId("ahead"))))
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(header)))

    // committed: the peer that is far ahead follows another chain
    h.module.snapSyncStarts shouldBe 0
    h.module.pivotBlock shouldBe Some(pivot)
  }

  it should "back off after a failed initial bootstrap and retry the start on RetrySnapSyncStart" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)

    h.kit.run(PivotBootstrapFailed("no header"))

    h.module.bootstrapRetryCount shouldBe 1
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 4.seconds))
    h.module.dormantEntries shouldBe empty

    h.kit.run(RetrySnapSyncStart)

    h.module.snapSyncStarts shouldBe 1
  }

  it should "forget the persisted bootstrap target when the bootstrap found no eligible peer after a rejected header" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage.putSnapSyncBootstrapTarget(BigInt(500)).commit()

    h.kit.run(PivotBootstrapFailed(PivotHeaderBootstrap.ExhaustedAfterRejection))

    // The next start chooses the target again from the peers that remain.
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.module.bootstrapRetryCount shouldBe 1
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 4.seconds))
  }

  // B-307 (forge): resumed, the same target asks the same peers of the other chain again
  it should "forget the persisted bootstrap target when every peer at its height was on another chain than the branch" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage.putSnapSyncBootstrapTarget(BigInt(500)).commit()

    h.kit.run(
      PivotBootstrapFailed(
        PivotHeaderBootstrap.NoPeerOnTheBranch,
        Set(com.chipprbots.ethereum.network.PeerId("on-the-other-chain"))
      )
    )

    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.module.bootstrapRetryCount shouldBe 1
  }

  it should "choose the next target without the peers the bootstrap found on another chain than the branch" taggedAs UnitTest in {
    val h = new Harness(stepsWhileBootstrapping = true)
    // a sync bound to a branch (only then is a peer held, B-310)
    h.module.appStateStorage
      .putPivotOnBranch(
        com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch(9_000, ByteString(Array.fill[Byte](32)(0x21)))
      )
      .commit()
    // the chain that was left is the longer: its peer's height would put the target above every peer of the branch
    h.module.peers = Map(peer("left", 20_000), peer("branch", 10_000))
    h.kit.run(PivotBootstrapFailed(PivotHeaderBootstrap.NoPeerOnTheBranch, Set(PeerId("left"))))
    h.parent.receiveAll()

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(StartRegularSyncBootstrap(BigInt(10_000 - 64)))
  }

  // B-310 (forge): the network best a refresh, a resume's drift and a roll's window are measured by
  it should "measure the network's best without the peers found on another chain than the branch (B-310)" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage
      .putPivotOnBranch(
        com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch(9_000, ByteString(Array.fill[Byte](32)(0x21)))
      )
      .commit()
    h.module.peers = Map(peer("left", 20_000), peer("branch", 10_000))
    h.module.currentNetworkBestFromSnapPeers() shouldBe Some(BigInt(20_000))

    h.kit.run(PivotBootstrapFailed(PivotHeaderBootstrap.NoPeerOnTheBranch, Set(PeerId("left"))))

    h.module.currentNetworkBestFromSnapPeers() shouldBe Some(BigInt(10_000))
    // and once the requirement has ended, every peer again
    h.module.appStateStorage.removePivotOnBranch().commit()
    h.module.currentNetworkBestFromSnapPeers() shouldBe Some(BigInt(20_000))
  }

  it should "keep the persisted bootstrap target after any other bootstrap failure" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage.putSnapSyncBootstrapTarget(BigInt(500)).commit()

    h.kit.run(PivotBootstrapFailed("no header"))

    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe Some(BigInt(500))
  }

  it should "give up into dormant mode on the tenth failed bootstrap, without another retry" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.bootstrapRetryCount = 9

    h.kit.run(PivotBootstrapFailed("no header"))

    h.module.bootstrapRetryCount shouldBe 10
    h.module.dormantEntries.size shouldBe 1
    h.module.dormantEntries.head should include("10 bootstrap retries")
    h.scheduledTimers() shouldBe empty
  }

  it should "buffer a CL head hint, stamp its arrival once and forward a known head number" taggedAs UnitTest in {
    val h = new Harness()
    val known = CLPivotHint(header.hash.value, Some(header))

    h.call(_.handleCLPivotHint(known))

    h.module.clPivotHint shouldBe Some(known)
    h.module.clHintArrivedAtMs shouldBe defined
    h.peerManager.receiveAll() shouldBe Seq(NetworkPeerManagerActor.UpdateClHeadCmd(pivot))

    h.module.clHintArrivedAtMs = Some(1L)
    h.call(_.handleCLPivotHint(known))

    h.module.clHintArrivedAtMs shouldBe Some(1L)
    h.peerManager.receiveAll() shouldBe Seq(NetworkPeerManagerActor.UpdateClHeadCmd(pivot))

    val byHash = CLPivotHint(ByteString("newer-head"), None)
    h.call(_.handleCLPivotHint(byHash))

    h.module.clPivotHint shouldBe Some(byHash)
    h.module.clHintArrivedAtMs should not be Some(1L)
    h.peerManager.hasMessages shouldBe false
  }

  it should "report the best block of the SNAP peers that have sent their status" taggedAs UnitTest in {
    val h = new Harness()
    h.module.peers = Map(peer("snap", 100), peer("no-status", 0), peer("eth-only", 500, snap = false))

    var best: Option[BigInt] = None
    h.call(m => best = m.currentNetworkBestFromSnapPeers())

    best shouldBe Some(BigInt(100))
  }

  it should "pass shared peer events to peerEventArms and report bootstrap progress as status" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.appStateStorage.putSnapSyncBootstrapTarget(pivot).commit()
    val replies = TestInbox[SyncProtocol.Status]()

    h.kit.run(FlushPeerDisconnects)
    h.kit.run(GetStatus(replies.ref))

    h.module.forwardedPeerEvents shouldBe Seq(FlushPeerDisconnects)
    replies.receiveAll() shouldBe Seq(
      SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(0, pivot), stateNodesProgress = None)
    )
  }

  // ── spec 016 M8c: startSnapSync's pivot steps and the RetryBootstrapAtBlock arm ────────────────────────────────

  it should "resume an interrupted header bootstrap and stop before pivot selection" taggedAs UnitTest in {
    val h = new Harness()
    h.module.appStateStorage.putSnapSyncBootstrapTarget(BigInt(500)).commit()

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(StartRegularSyncBootstrap(BigInt(500)))
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe Some(BigInt(500))
    h.module.bootstrapRetryCount shouldBe 0
    h.scheduledTimers() shouldBe empty
  }

  it should "clear a bootstrap target whose header is stored, then back off while no peer is visible" taggedAs UnitTest in {
    val h = new Harness()
    h.module.blockchainWriter.storeBlockHeader(header).commit()
    h.module.appStateStorage.putSnapSyncBootstrapTarget(pivot).commit()

    h.startSteps() shouldBe false

    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.parent.hasMessages shouldBe false
    h.module.bootstrapRetryCount shouldBe 1
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 4.seconds))
    h.module.pivotBlock shouldBe None
  }

  it should "take the SNAP peers' best block less the offset as the pivot and request its header" taggedAs UnitTest in {
    val h = new Harness()
    h.module.bootstrapRetryCount = 3
    h.module.peers = Map(peer("snap", 10_000), peer("eth-only", 20_000, snap = false))

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(StartRegularSyncBootstrap(BigInt(10_000 - 64)))
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe Some(BigInt(10_000 - 64))
    h.module.bootstrapRetryCount shouldBe 0
    h.module.pivotBlock shouldBe None
    h.module.syncingEntries shouldBe 0
  }

  it should "raise the network pivot to the MinPivotBlock hint" taggedAs UnitTest in {
    val h = new Harness()
    h.module.minPivotHint = BigInt(9_990)
    h.module.peers = Map(peer("snap", 10_000))

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(StartRegularSyncBootstrap(BigInt(9_990)))
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe Some(BigInt(9_990))
  }

  it should "start account sync from genesis when the SNAP peers report a chain below the offset" taggedAs UnitTest in {
    val h = new Harness()
    val genesis = Fixtures.Blocks.Genesis.header
    h.module.blockchainWriter.save(
      Block(genesis, BlockBody.empty),
      Nil,
      ChainWeight.totalDifficultyOnly(genesis.difficulty.value),
      saveAsBestBlock = true
    )
    h.module.peers = Map(peer("snap", 50))

    h.startSteps() shouldBe false

    h.module.pivotBlock shouldBe Some(BigInt(0))
    h.module.stateRoot shouldBe Some(genesis.stateRoot)
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe Some(BigInt(0))
    h.module.currentPhase shouldBe SyncPhase.AccountRangeSync
    h.module.accountRangeStarts shouldBe Seq(genesis.stateRoot)
    h.module.syncingEntries shouldBe 1
    h.parent.hasMessages shouldBe false
  }

  it should "take a known CL head as the pivot on a post-merge chain" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.bootstrapRetryCount = 2
    h.module.clPivotHint = Some(CLPivotHint(header.hash.value, Some(header)))
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()
    h.module.peers = Map(peer("snap", pivot + 10_000))

    h.startSteps() shouldBe false

    h.module.pivotBlock shouldBe Some(pivot)
    h.module.stateRoot shouldBe Some(header.stateRoot)
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe Some(pivot)
    h.module.bootstrapRetryCount shouldBe 0
    h.module.currentPhase shouldBe SyncPhase.AccountRangeSync
    h.module.accountRangeStarts shouldBe Seq(header.stateRoot)
    h.module.syncingEntries shouldBe 1
    h.parent.hasMessages shouldBe false
  }

  it should "wait for the CL on a post-merge chain with no hint, without selecting a pivot" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.peers = Map(peer("snap", 10_000))

    h.startSteps() shouldBe false

    h.module.clHintArrivedAtMs shouldBe defined
    h.module.bootstrapRetryCount shouldBe 1
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 5.seconds))
    h.parent.hasMessages shouldBe false
    h.module.pivotBlock shouldBe None
  }

  // ── Post-merge: the pivot is the CL head's, never a block number the peers name ─────────────────────────────────

  it should "not take the SNAP peers' best block on a post-merge chain once cl-wait-timeout passes with engine-api-required off" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.peers = Map(peer("snap", 10_000))
    h.module.syncConfig.engineApiRequired shouldBe false
    h.module.clHintArrivedAtMs =
      Some(System.currentTimeMillis() - (h.module.syncConfig.clWaitTimeout + 1.minute).toMillis)

    h.startSteps() shouldBe false

    h.parent.hasMessages shouldBe false
    h.module.pivotBlock shouldBe None
    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 5.seconds))
  }

  private val sepoliaTtd = BigInt("17000000000000000")

  it should "not commit a CL head that fails the post-merge header checks, and try again" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.headerChainCheck = new HeaderChainCheck.ProofOfStake(PosHeaderFixtures.sepoliaConfig, sepoliaTtd)
    val withNonce = PosHeaderFixtures.sepoliaRun.last.copy(nonce = ByteString(Array.fill[Byte](8)(1)))
    h.module.clPivotHint = Some(CLPivotHint(withNonce.hash.value, Some(withNonce)))

    h.startSteps() shouldBe false

    h.module.pivotBlock shouldBe None
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe None
    h.module.accountRangeStarts shouldBe empty
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 5.seconds))
  }

  it should "commit a real CL head that passes them, pinning its hash" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.headerChainCheck = new HeaderChainCheck.ProofOfStake(PosHeaderFixtures.sepoliaConfig, sepoliaTtd)
    val head = PosHeaderFixtures.sepoliaRun.last
    h.module.clPivotHint = Some(CLPivotHint(head.hash.value, Some(head)))
    h.module.blockchainWriter.storeChainWeight(head.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.startSteps() shouldBe false

    h.module.pivotBlock shouldBe Some(head.number.value)
    h.module.appStateStorage.getSnapSyncPivotHash() shouldBe Some(head.hash.value)
    h.module.accountRangeStarts shouldBe Seq(head.stateRoot)
  }

  it should "not resume a bootstrap target by number on a post-merge chain" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.appStateStorage.putSnapSyncBootstrapTarget(BigInt(500)).commit()

    h.startSteps() shouldBe false

    h.module.appStateStorage.getSnapSyncBootstrapTarget() shouldBe None
    h.parent.hasMessages shouldBe false
    h.scheduledTimers() shouldBe Seq(("bootstrap-check", RetrySnapSyncStart, 5.seconds))
  }

  it should "refresh from the CL head, not fetch a backtracked block by number, on a post-merge chain" taggedAs UnitTest in {
    val h = new Harness()
    h.module.posChain = true
    h.module.currentPhase = SyncPhase.AccountRangeSync

    h.call(m => m.retryBootstrapAtBlockArms(RetryBootstrapAtBlock(BigInt(777))))

    h.parent.hasMessages shouldBe false
    h.module.pendingPivotRefresh shouldBe None
    h.module.pivotRefreshCommits shouldBe empty
    h.kit.selfInbox().receiveAll() shouldBe Seq(RetryPivotRefresh)
  }

  it should "not judge a bootstrapped CL-anchored pivot by the SNAP peers' heights on a post-merge chain" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.posChain = true
    // A peer claims a head far beyond the staleness bound: on proof of work that re-selects the pivot.
    h.module.peers = Map(peer("snap", pivot + 1_000_000))
    val posPivot = header.copy(
      difficulty = Difficulty.Zero,
      nonce = ByteString(new Array[Byte](8)),
      ommersHash = com.chipprbots.ethereum.domain.BlockHash(BlockHeader.EmptyOmmers),
      extraFields = BlockHeader.HeaderExtraFields.HefEmpty
    )
    h.module.blockchainWriter.storeChainWeight(posPivot.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(posPivot)))

    h.module.snapSyncStarts shouldBe 0
    h.module.pivotBlock shouldBe Some(pivot)
  }

  it should "retry a backtracked bootstrap: header fetch when it is not stored, in-place commit when it is" taggedAs UnitTest in {
    val h = new Harness()
    h.module.currentPhase = SyncPhase.AccountRangeSync

    h.call(m => m.retryBootstrapAtBlockArms(RetryBootstrapAtBlock(BigInt(777))))

    h.module.pendingPivotRefresh shouldBe Some((BigInt(777), "backtracked pivot"))
    h.parent.receiveAll() shouldBe Seq(StartRegularSyncBootstrap(BigInt(777)))
    h.module.stagnationResets shouldBe Seq(StagnationWatchdog.ResetReason.BootstrapRetryAtBlock)
    h.module.pivotRefreshCommits shouldBe empty

    h.module.blockchainWriter.storeBlockHeader(header).commit()
    h.call(m => m.retryBootstrapAtBlockArms(RetryBootstrapAtBlock(pivot)))

    h.module.pivotRefreshCommits shouldBe Seq((pivot, header, "backtracked pivot (local header)"))
    h.parent.hasMessages shouldBe false
    h.module.stagnationResets.size shouldBe 1
  }

  it should "skip a backtracked bootstrap outside the download and healing phases" taggedAs UnitTest in {
    val h = new Harness()

    h.module.retryBootstrapAtBlockArms.isDefinedAt(RetryBootstrapAtBlock(BigInt(777))) shouldBe true
    h.module.retryBootstrapAtBlockArms.isDefinedAt(RetrySnapSyncStart) shouldBe false
    h.call(m => m.retryBootstrapAtBlockArms(RetryBootstrapAtBlock(BigInt(777))))

    h.module.pendingPivotRefresh shouldBe None
    h.parent.hasMessages shouldBe false
    h.module.stagnationResets shouldBe empty
    h.module.pivotRefreshCommits shouldBe empty
  }

  it should "record the pivot header, its chain weight and the best block in one batch (#1434)" taggedAs UnitTest in {
    val h = new Harness()
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()
    val before = h.dataSourceBatches.get()

    h.call(m => m.updateBestBlockForPivot(header, pivot))

    h.dataSourceBatches.get() - before shouldBe 1
    h.module.blockchainReader.getBlockHeaderByHash(header.hash) shouldBe Some(header)
    h.module.blockchainReader.getChainWeightByHash(header.hash).map(_.totalDifficulty.value) shouldBe Some(BigInt(7))
    h.module.appStateStorage.getBestBlockNumber() shouldBe pivot
  }

  // #1654: Platåberget (terminal TD 0, genesis difficulty 0). Every block's weight is the genesis weight; the rest of
  // the cascade stored the block-number proxy (`td = pivot`), or a peer estimate over a stale stored value.
  it should "store the genesis weight for the pivot on a chain that was PoS from genesis" taggedAs UnitTest in {
    val h = new Harness()
    val posGenesis = Fixtures.Blocks.Genesis.header.copy(difficulty = Difficulty.Zero)
    h.module.blockchainWriter
      .storeBlockHeader(posGenesis)
      .and(h.module.blockchainWriter.storeChainWeight(posGenesis.hash, ChainWeight.zero))
      .commit()
    val postMergePivot = header.copy(difficulty = Difficulty.Zero)
    // A stale value at the pivot (an earlier selection's proxy) is not kept either.
    h.module.blockchainWriter.storeChainWeight(postMergePivot.hash, ChainWeight.totalDifficultyOnly(pivot)).commit()
    h.module.ttd = Some(BigInt(0))

    h.call(m => m.updateBestBlockForPivot(postMergePivot, pivot))

    h.module.blockchainReader.getChainWeightByHash(postMergePivot.hash) shouldBe Some(ChainWeight.zero)
    h.module.appStateStorage.getBestBlockNumber() shouldBe pivot
  }

  it should "commit the pivot header's hash with its number and state root, in the same batch" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.blockchainWriter.storeChainWeight(header.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(header)))

    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe Some(pivot)
    h.module.appStateStorage.getSnapSyncPivotHash() shouldBe Some(header.hash.value)
  }

  it should "not commit a bootstrapped pivot header whose seal fails, on a proof-of-work chain, and re-select" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.headerChainCheck = new HeaderChainCheck.Validated(PoWBlockHeaderValidator, PowHeaderFixtures.mordorConfig)
    val badSeal = PowHeaderFixtures.fromGenesis(50).copy(nonce = ByteString(Array.fill(8)(1.toByte)))

    h.kit.run(BootstrapComplete(Some(badSeal)))

    h.module.snapSyncStarts shouldBe 1
    h.module.pivotBlock shouldBe None
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe None
    h.module.accountRangeStarts shouldBe empty
  }

  it should "commit a bootstrapped pivot header that passes the header-only rules on a proof-of-work chain" taggedAs UnitTest in {
    val h = new Harness(bootstrapping = true)
    h.module.headerChainCheck = new HeaderChainCheck.Validated(PoWBlockHeaderValidator, PowHeaderFixtures.mordorConfig)
    val real = PowHeaderFixtures.fromGenesis(50)
    h.module.blockchainWriter.storeChainWeight(real.hash, ChainWeight.totalDifficultyOnly(BigInt(7))).commit()

    h.kit.run(BootstrapComplete(Some(real)))

    h.module.snapSyncStarts shouldBe 0
    h.module.pivotBlock shouldBe Some(BigInt(50))
    h.module.appStateStorage.getSnapSyncPivotHash() shouldBe Some(real.hash.value)
  }

  // ── B-656: nothing to sync from (a private chain, a fresh private net) ──────────────────────────────────────────────

  private def peerInfo(td: BigInt, best: BigInt): PeerInfo =
    val status = RemoteStatus(
      capability = Capability.ETH68,
      networkId = 1,
      chainWeight = ChainWeight.totalDifficultyOnly(td),
      bestHash = ByteString("head"),
      genesisHash = ByteString("genesis")
    )
    PeerInfo(status, status.chainWeight, forkAccepted = true, maxBlockNumber = best, bestBlockHash = status.bestHash)

  it should "hand a node with no peer over to regular sync on its chain when the wait for peers ends (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    h.storeHead()
    h.module.bootstrapRetryCount = 9

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(Done)
    h.module.dormantEntries shouldBe empty
    h.scheduledTimers() shouldBe empty
    h.module.pivotBlock shouldBe None
    h.module.appStateStorage.getSnapSyncPivotBlock() shouldBe None
  }

  it should "hand over too when every peer is at the node's own height, as fresh nodes of a private net are (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    val head = h.storeHead()
    // a snap peer and one that serves no snap, both at block 0 with the head's total difficulty
    h.module.peers = Map(peer("snap-at-genesis", 0), peer("eth-at-genesis", 0, snap = false)).view.mapValues { p =>
      p.copy(peerInfo = peerInfo(head.header.difficulty.value, 0))
    }.toMap
    h.module.bootstrapRetryCount = 9

    h.startSteps() shouldBe false

    h.parent.receiveAll() shouldBe Seq(Done)
    h.module.dormantEntries shouldBe empty
  }

  it should "only back off before the wait for peers ends, as before (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    h.storeHead()
    h.module.bootstrapRetryCount = 3

    h.startSteps() shouldBe false

    h.parent.hasMessages shouldBe false
    h.module.bootstrapRetryCount shouldBe 4
    h.scheduledTimers().map(_._2) shouldBe Seq(RetrySnapSyncStart)
  }

  it should "keep waiting, dormant, while any peer is ahead, even one that serves no snap (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    h.storeHead()
    h.module.peers = Map(peer("eth-ahead", 10, snap = false))
    h.module.bootstrapRetryCount = 9

    h.startSteps() shouldBe false

    h.parent.hasMessages shouldBe false
    h.module.dormantEntries.size shouldBe 1
  }

  it should "keep waiting, dormant, when the node does not hold its head's state (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    h.storeHead(withState = false)
    h.module.bootstrapRetryCount = 9

    h.startSteps() shouldBe false

    h.parent.hasMessages shouldBe false
    h.module.dormantEntries.size shouldBe 1
  }

  it should "keep waiting, dormant, when the chain is known to be further on: a pivot floor or a bootstrap checkpoint (B-656)" taggedAs UnitTest in {
    val floored = new Harness()
    floored.storeHead()
    floored.module.minPivotHint = BigInt(10)
    floored.module.bootstrapRetryCount = 9

    floored.startSteps() shouldBe false

    floored.parent.hasMessages shouldBe false
    floored.module.dormantEntries.size shouldBe 1

    val checkpointed = new Harness()
    checkpointed.storeHead()
    checkpointed.module.appStateStorage
      .putBootstrapPivotBlock(BigInt(1_000_000), ByteString(Array.fill[Byte](32)(7)))
      .commit()
    checkpointed.module.bootstrapRetryCount = 9

    checkpointed.startSteps() shouldBe false

    checkpointed.parent.hasMessages shouldBe false
    checkpointed.module.dormantEntries.size shouldBe 1
  }

  it should "never hand over on a post-merge chain (B-656)" taggedAs UnitTest in {
    val h = new Harness()
    h.storeHead()
    h.module.posChain = true

    h.module.nothingToSnapFrom() shouldBe false
  }

  "PivotSelector.noPeerAhead" should "find no peer ahead with none, or with peers no higher and no heavier (B-656)" taggedAs UnitTest in {
    val heavy = Some(ChainWeight.totalDifficultyOnly(1000))
    PivotSelector.noPeerAhead(Nil, 5, heavy) shouldBe true
    PivotSelector.noPeerAhead(Seq(peerInfo(1000, 5), peerInfo(10, 0)), 5, heavy) shouldBe true
    // weight unknown (an eth/69 peer met at genesis): its height decides
    PivotSelector.noPeerAhead(Seq(peerInfo(0, 5)), 5, heavy) shouldBe true
  }

  it should "find a peer ahead by a higher block or by more total difficulty (B-656)" taggedAs UnitTest in {
    val heavy = Some(ChainWeight.totalDifficultyOnly(1000))
    PivotSelector.noPeerAhead(Seq(peerInfo(10, 6)), 5, heavy) shouldBe false
    PivotSelector.noPeerAhead(Seq(peerInfo(1001, 5)), 5, heavy) shouldBe false
    PivotSelector.noPeerAhead(Seq(peerInfo(0, 6)), 5, heavy) shouldBe false
    // no head weight: blocks alone
    PivotSelector.noPeerAhead(Seq(peerInfo(1_000_000, 5)), 5, None) shouldBe true
  }
